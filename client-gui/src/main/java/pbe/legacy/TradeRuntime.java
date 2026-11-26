package pbe.legacy;

import pbe.Protocol;
import java.io.*;
import java.lang.reflect.Array;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.microedition.lcdui.*;

/**
 * Tự động giao dịch chia sẻ trang bị dư đủ dòng (4 dòng thường + 2 dòng kích ẩn, không khóa)
 * cho người chơi đang thiếu trong cùng khu up.
 */
public final class TradeRuntime {
    public enum State {
        IDLE,
        COLLECTING_REPLIES,
        SENDER_TRAVEL_TO_BUYER,
        SENDER_WAIT_PARTNER_ARRIVE,
        SENDER_WAIT_TRADE_OPEN,
        WAIT_PARTNER_LOCK_FIRST,
        RECEIVER_WAIT_INVITE,
        RECEIVER_WAIT_TRADE_OPEN,
        WAIT_BOTH_LOCKED,
        WAIT_5S_BEFORE_CONFIRM,
        WAIT_TRADE_COMPLETE,
        RETURNING_TO_FARM
    }

    public record OfferInfo(int id, int kind, int level, int gender, int sys, String name) {}

    private record TemplateMeta(int id, int kind, int level, int gender, int sys, String name) {}

    private static final String RECORD = "TradeSettings";
    private static final Map<Integer, TemplateMeta> KNOWN_TEMPLATES = new ConcurrentHashMap<>();
    private static final Pattern OFFER_ID_PATTERN = Pattern.compile("\\((\\d+)\\)");
    private static final Pattern CHODO_OFFER_PATTERN = Pattern.compile(
        "(?i)(?:b[aá]n|cho)\\s*(?:đ[oồ]|do).*?\\bid\\s*\\(?\\s*(\\d+)\\s*\\)?"
    );
    private static final Pattern CHODO_BUY_PATTERN = Pattern.compile(
        "(?i)c[aầ]n\\s*mua.*?(?:id\\s*\\(?\\s*(\\d+)\\s*\\)?).*?(?:t[aạ]i|giao\\s*d[iị]ch\\s*t[aạ]i)?\\s*(-?\\d+)\\s*[-\\s]+(-?\\d+)\\s*[-\\s]+(-?\\d+)\\s*[:,]\\s*(-?\\d+)"
    );
    private static final Pattern COORD_PATTERN = Pattern.compile(
        "(?i)to[aạ]\\s*đ[oộ]\\s*giao\\s*d[iị]ch\\s*:\\s*map\\s*(-?\\d+)\\s*khu\\s*(-?\\d+)\\s*\\(\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*\\)"
    );

    private final LegacyEngine e;
    private volatile boolean enabled;
    private volatile boolean giveEnabled = true;
    private volatile boolean receiveEnabled = true;

    private volatile State state = State.IDLE;
    private volatile boolean isSender;
    private volatile String partnerName = "";
    private volatile int partnerCharId = -1;
    private volatile Object activeOfferItem;
    private volatile int activeOfferSlot = -1;
    private volatile int rendezvousMap = -1;
    private volatile int rendezvousZone = -1;
    private volatile int rendezvousX = -1;
    private volatile int rendezvousY = -1;
    private volatile long stateStartedAt;
    private volatile long bothLockedAt;
    private volatile long collectWindowMs = 2500L;
    private volatile long lockWaitMs = 5050L;
    private volatile long tradeTimeoutMs = 20000L;

    // Saved farming auto state while paused for trading
    private volatile boolean pausedAutoForTrade;
    private volatile int savedFarmMap = -1;
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";

    // Receiver pending acceptance state
    private volatile String pendingAcceptedSender;
    private volatile OfferInfo pendingAcceptedOffer;
    private volatile long pendingAcceptedAt;
    private volatile Object[] stagedPartnerItems;

    // Sender per-item broadcast tracking
    private static final class SurplusOfferState {
        final Set<String> messagedPlayers = new LinkedHashSet<>();
        final Set<String> acceptors = new LinkedHashSet<>();
        final Set<String> rejectors = new LinkedHashSet<>();
        long firstOfferSentAt;
        long lastOfferSentAt;
    }

    private final Map<Object, SurplusOfferState> surplusStates = new IdentityHashMap<>();
    private int lastBroadcastMap = -1;
    private int lastBroadcastZone = -1;
    private long nextTick;
    private final java.util.concurrent.atomic.AtomicBoolean inTick = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile Thread pauseTicker;
    private volatile boolean chodoActive;
    private volatile boolean chodoAllowAny;
    private volatile boolean chodoPendingLockWaitPartner;
    private volatile int chodoTargetItemId = -1;
    private final Set<Integer> chodoOfferedIds = ConcurrentHashMap.newKeySet();
    private volatile Thread chodoWorker;
    private volatile long chodoInspectWaitMs = 3500L;
    private volatile long chodoFriendWaitMs = 1500L;
    private volatile long chodoPmDelayMs = 250L;
    private volatile long nextAutoInspectAt;
    private final Object tradeLock = new Object();

    TradeRuntime(LegacyEngine e) throws Exception {
        this.e = e;
        byte[] saved = e.record(RECORD);
        if (saved != null) {
            try (var in = new DataInputStream(new ByteArrayInputStream(saved))) {
                int version = in.readInt();
                if (version >= 1) {
                    enabled = in.readBoolean();
                    giveEnabled = in.readBoolean();
                    receiveEnabled = in.readBoolean();
                }
            } catch (Exception ignored) {}
        }
    }

    public boolean enabled() { return enabled; }
    public boolean giveEnabled() { return enabled && giveEnabled; }
    public boolean receiveEnabled() { return enabled && receiveEnabled; }
    public State state() { return state; }
    public String partnerName() { return partnerName; }

    public void setTimingsForTest(long collectMs, long lockMs, long timeoutMs) {
        this.collectWindowMs = Math.max(0L, collectMs);
        this.lockWaitMs = Math.max(0L, lockMs);
        this.tradeTimeoutMs = Math.max(1000L, timeoutMs);
    }

    public void setChodoTimingsForTest(long inspectWaitMs, long friendWaitMs, long pmDelayMs) {
        this.chodoInspectWaitMs = Math.max(0L, inspectWaitMs);
        this.chodoFriendWaitMs = Math.max(0L, friendWaitMs);
        this.chodoPmDelayMs = Math.max(0L, pmDelayMs);
    }

    public boolean chodoActive() { return chodoActive; }

    public boolean isTrading() {
        return state != State.IDLE && state != State.COLLECTING_REPLIES;
    }

    public boolean isPausingAuto() {
        if (!enabled) return false;
        if (pausedAutoForTrade || isTrading()) {
            if (!e.closed) ensurePauseTicker();
            return true;
        }
        return false;
    }

    private void ensurePauseTicker() {
        if (!e.isOnline()) return;
        Thread cur = pauseTicker;
        if (cur != null && cur.isAlive()) return;
        synchronized (this) {
            if (!e.isOnline()) return;
            if (pauseTicker != null && pauseTicker.isAlive()) return;
            pauseTicker = new Thread(e.group(), () -> {
                while (!e.closed && enabled && isPausingAuto()) {
                    try {
                        tick();
                    } catch (Throwable ignored) {}
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ex) {
                        break;
                    }
                }
            }, "pbe-trade-pause-ticker");
            pauseTicker.setDaemon(true);
            pauseTicker.setContextClassLoader(e.loader());
            pauseTicker.start();
        }
    }

    void close() {
        Thread t = pauseTicker;
        if (t != null) t.interrupt();
        Thread cw = chodoWorker;
        if (cw != null) cw.interrupt();
    }

    private void saveSettings() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(1);
            out.writeBoolean(enabled);
            out.writeBoolean(giveEnabled);
            out.writeBoolean(receiveEnabled);
        }
        e.record(RECORD, bytes.toByteArray());
    }

    public void configure(boolean on, boolean give, boolean receive) throws Exception {
        this.enabled = on && (give || receive);
        this.giveEnabled = give && this.enabled;
        this.receiveEnabled = receive && this.enabled;
        if (!this.enabled) {
            cancelActiveTrade("Đã tắt menu Giao dịch");
            surplusStates.clear();
        }
        saveSettings();
        e.notice(this.enabled
            ? ("Giao dịch: đã bật [Cho đồ dư 4+2: " + (this.giveEnabled ? "Bật" : "Tắt")
                + ", Nhận đồ thiếu: " + (this.receiveEnabled ? "Bật" : "Tắt") + "]")
            : "Giao dịch: đã tắt");
    }

    public void settings() {
        Form f = new Form("Giao dịch · Chia sẻ trang bị");
        ChoiceGroup modes = new ChoiceGroup("Chế độ hoạt động", 2, new String[]{
            "Bật tự động giao dịch trang bị",
            "Tự nhắn tin cho đồ dư (đủ 4 dòng thường + 2 kích ẩn, không khóa)",
            "Tự nhận đồ còn thiếu khi có người trong khu nhắn"
        }, null);
        modes.setSelectedIndex(0, enabled);
        modes.setSelectedIndex(1, giveEnabled);
        modes.setSelectedIndex(2, receiveEnabled);
        f.append(modes);

        f.append("Quy trình hoạt động:\n"
            + "1. Khi nhặt được trang bị không khóa đủ 4 dòng thường + 2 dòng kích ẩn mà nhân vật không cần dùng, bot tự nhắn tin riêng cho toàn bộ người chơi trong khu up (và nhắn luôn cho người mới vào khu nếu đồ chưa ai lấy).\n"
            + "2. Người chơi bật tính năng này nếu đang thiếu món đó sẽ tự động rep 'accept', nếu không cần sẽ rep 'reject'.\n"
            + "3. Ưu tiên chọn người nhận: (1) Cùng nhóm (ngẫu nhiên nếu nhiều người) -> (2) Bạn bè / Thù địch -> (3) Người khác.\n"
            + "4. Cả 2 tạm tắt auto, hẹn gặp cạnh Cột khu (NPC 13), mời giao dịch -> đặt đồ không khóa -> cả 2 bấm Khóa -> chờ đủ 5 giây -> bấm Đồng ý -> tự bật lại auto ở đúng Map & Khu đã lưu.");

        Command save = new Command("Lưu", 4, 0), back = new Command("Quay lại", 2, 0);
        f.addCommand(save);
        f.addCommand(back);
        f.setCommandListener((c, d) -> {
            try {
                if (c == save) {
                    boolean master = modes.isSelected(0);
                    boolean give = modes.isSelected(1);
                    boolean rec = modes.isSelected(2);
                    if (master && !give && !rec) {
                        give = true;
                        rec = true;
                    }
                    configure(master, give, rec);
                }
                e.rootMenu();
            } catch (Exception ex) {
                throw new IllegalArgumentException(ex.getMessage(), ex);
            }
        });
        e.display(f);
    }

    // --- Reflection helpers ---
    private Object player() throws Exception { return e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]); }
    private Object activeTask() throws Exception { return e.field(null, "A", "a", e.type("c")); }
    private Object service() throws Exception { return e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]); }
    private Object get(Object o, String cls, String name, Class<?> type) throws Exception { return e.field(o, cls, name, type); }
    private int number(Object o, String cls, String name) throws Exception { return (Integer) get(o, cls, name, int.class); }
    private boolean flag(Object o, String cls, String name) throws Exception { return (Boolean) get(o, cls, name, boolean.class); }
    private Object template(Object item) throws Exception { return get(item, "aS", "a", e.type("aV")); }
    private int id(Object item) throws Exception { return (Short) get(template(item), "aV", "a", short.class); }
    private int kind(Object item) throws Exception { return (Byte) get(template(item), "aV", "a", byte.class); }
    private int itemLevel(Object item) throws Exception {
        return item == null || template(item) == null ? 0 : (Byte) get(template(item), "aV", "c", byte.class);
    }
    private int itemGender(Object item) throws Exception {
        return item == null || template(item) == null ? 2 : (Byte) get(template(item), "aV", "b", byte.class);
    }
    private Object[] items(Object me, String name) throws Exception {
        return (Object[]) get(me, "aL", name, e.type("[LaS;"));
    }

    String displayItemName(Object item) {
        if (item == null) return "Trang bị";
        try {
            Object tpl = template(item);
            int itemId = id(item);
            if (tpl != null) {
                String raw = (String) get(tpl, "aV", "a", String.class);
                if (raw != null && !raw.isBlank()) {
                    String trimmed = raw.trim();
                    if (trimmed.endsWith("(" + itemId + ")")) return trimmed;
                    return trimmed + " (" + itemId + ")";
                }
            }
            return "Trang bị (" + itemId + ")";
        } catch (Exception ex) {
            return "Trang bị";
        }
    }

    private void registerTemplateMeta(Object item) {
        if (item == null) return;
        try {
            Object tpl = template(item);
            if (tpl == null) return;
            int itemId = id(item);
            int k = kind(item);
            int lvl = itemLevel(item);
            int gender = itemGender(item);
            int sys = number(item, "aS", "e");
            String name = displayItemName(item);
            KNOWN_TEMPLATES.put(itemId, new TemplateMeta(itemId, k, lvl, gender, sys, name));
            try {
                Object existing = e.call(null, "aW", "a", e.type("aV"), new Class<?>[]{short.class}, (short) itemId);
                if (existing == null) {
                    e.call(null, "aW", "a", void.class, new Class<?>[]{e.type("aV")}, tpl);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /**
     * Kiểm tra vũ khí (kind == 1) có đúng môn phái / hệ của nhân vật hay không.
     */
    boolean isWeaponForMySchool(Object me, int itemId, int itemSys, String itemName) throws Exception {
        Object school = get(me, "aL", "a", e.type("bd"));
        int cls = school == null ? 0 : number(school, "bd", "a");
        if (cls <= 0) return true;

        if (itemName != null && !itemName.isEmpty()) {
            String lower = itemName.toLowerCase(Locale.ROOT);
            int nameCls = 0;
            if (lower.contains("kiếm") || lower.contains("kiem")) nameCls = 1;
            else if (lower.contains("tiêu") || lower.contains("tieu")) nameCls = 2;
            else if (lower.contains("kunai")) nameCls = 3;
            else if (lower.contains("cung")) nameCls = 4;
            else if (lower.contains("đao") || lower.contains("dao")) nameCls = 5;
            else if (lower.contains("quạt") || lower.contains("quat")) nameCls = 6;
            if (nameCls > 0) {
                return nameCls == cls;
            }
        }

        try {
            int[] weapons = (int[]) get(null, "Auto50Gear", "w", int[].class);
            if (weapons != null) {
                for (int c = 1; c < weapons.length; c++) {
                    if (weapons[c] == itemId) {
                        return c == cls;
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (itemSys > 0) {
            if ((cls == 1 || cls == 2) && itemSys != 1) return false;
            if ((cls == 3 || cls == 4) && itemSys != 2) return false;
            if ((cls == 5 || cls == 6) && itemSys != 3) return false;
        }
        return true;
    }

    boolean isCompatibleWithChar(Object me, int itemId, int kind, int gender, int sys, String name) throws Exception {
        if (kind < 0 || kind > 9) return false;
        int myGender = number(me, "aL", "i");
        if ((gender == 0 || gender == 1) && gender != myGender) return false;
        if (kind == 1 && !isWeaponForMySchool(me, itemId, sys, name)) return false;
        return true;
    }

    /**
     * Kiểm tra nhân vật có đang CẦN món đồ này để mặc hay không.
     * Nếu trả về false cho một món đồ 4+2 không khóa trong túi -> đó là đồ dư để đem giao dịch.
     */
    public boolean needsItemInBag(Object me, Object item) throws Exception {
        if (me == null || item == null || template(item) == null) return false;
        int k = kind(item);
        if (k < 0 || k > 9) return false;
        int itemId = id(item);
        int lvl = itemLevel(item);
        int gender = itemGender(item);
        int sys = number(item, "aS", "e");
        String name = displayItemName(item);

        if (!isCompatibleWithChar(me, itemId, k, gender, sys, name)) {
            return false;
        }
        int myLevel = number(me, "aL", "n");
        if (myLevel < lvl) {
            return false;
        }

        GearRuntime gear = e.gear();
        Object[] worn = items(me, "c");
        Object current = (worn != null && k < worn.length) ? worn[k] : null;
        if (current != null && flag(current, "aS", "c") && gear.hasSufficientOptions(current)) {
            int cLvl = itemLevel(current);
            int cOpts = gear.optionCount(current);
            int cUpg = number(current, "aS", "f");
            int iOpts = gear.optionCount(item);
            boolean betterThanWorn = (lvl > cLvl) || (lvl == cLvl && iOpts > cOpts && cUpg < 9);
            if (!betterThanWorn) {
                return false;
            }
        }

        // Nếu đang chưa mặc hoặc mặc đồ yếu hơn, kiểm tra xem trong túi có món khác cùng loại tốt hơn hẳn (hoặc bằng nhưng đứng trước) không
        Object[] bag = items(me, "a");
        if (bag != null) {
            int mySlot = gear.exactBagSlot(me, item);
            for (int i = 0; i < bag.length; i++) {
                Object other = bag[i];
                if (other == null || other == item || kind(other) != k) continue;
                if (!flag(other, "aS", "c") || !gear.hasSufficientOptions(other)) continue;
                if (!isCompatibleWithChar(me, id(other), k, itemGender(other), number(other, "aS", "e"), displayItemName(other))) continue;
                int oLvl = itemLevel(other);
                if (myLevel < oLvl) continue;
                int oOpts = gear.optionCount(other);
                int iOpts = gear.optionCount(item);
                if (oLvl > lvl || (oLvl == lvl && oOpts > iOpts) || (oLvl == lvl && oOpts == iOpts && mySlot >= 0 && i < mySlot)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Kiểm tra món đồ trong túi có phải là trang bị dư (4 dòng thường + 2 kích ẩn, không khóa, mình không cần) không.
     */
    public boolean isSurplusGear(Object me, Object item) throws Exception {
        if (me == null || item == null || template(item) == null) return false;
        GearRuntime gear = e.gear();
        if (gear == null || gear.isBaitItem(me, item)) return false;
        int k = kind(item);
        if (k < 0 || k > 9) return false;
        // Phải là đồ KHÔNG KHÓA
        if (flag(item, "aS", "a")) return false;
        // Đã kiểm tra chỉ số và đủ 4 dòng thường + 2 dòng kích ẩn
        if (!flag(item, "aS", "c") || !gear.hasSufficientOptions(item)) return false;
        registerTemplateMeta(item);
        // Bản thân không cần dùng món này
        return !needsItemInBag(me, item);
    }

    /**
     * Kiểm tra phía người nhận (Receiver) có đang thiếu món đồ được nhắn trong tin nhắn không.
     */
    public boolean needsOfferedItem(Object me, OfferInfo offer) throws Exception {
        if (me == null || offer == null) return false;
        GearRuntime gear = e.gear();
        if (gear == null) return false;
        if (gear.free(me) < 1) return false;
        if (!isCompatibleWithChar(me, offer.id, offer.kind, offer.gender, offer.sys, offer.name)) {
            return false;
        }
        int myLevel = number(me, "aL", "n");
        if (myLevel < offer.level) {
            return false;
        }

        Object[] worn = items(me, "c");
        Object current = (worn != null && offer.kind >= 0 && offer.kind < worn.length) ? worn[offer.kind] : null;
        if (current != null && flag(current, "aS", "c") && gear.hasSufficientOptions(current)) {
            int cLvl = itemLevel(current);
            if (cLvl >= offer.level) {
                return false;
            }
        }

        Object[] bag = items(me, "a");
        if (bag != null) {
            for (Object b : bag) {
                if (b == null || template(b) == null || kind(b) != offer.kind) continue;
                if (!flag(b, "aS", "c") || !gear.hasSufficientOptions(b)) continue;
                if (!isCompatibleWithChar(me, id(b), offer.kind, itemGender(b), number(b, "aS", "e"), displayItemName(b))) continue;
                if (itemLevel(b) >= offer.level && myLevel >= itemLevel(b)) {
                    return false;
                }
            }
        }
        return true;
    }

    public String formatOfferMessage(Object item) {
        registerTemplateMeta(item);
        return "Mình có " + displayItemName(item);
    }

    public OfferInfo parseOfferMessage(String text) {
        if (text == null) return null;
        String trimmed = text.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        Matcher chodoMatcher = CHODO_OFFER_PATTERN.matcher(trimmed);
        if (chodoMatcher.find()) {
            try {
                int itemId = Integer.parseInt(chodoMatcher.group(1));
                OfferInfo fromTpl = resolveOfferById(itemId, trimmed);
                if (fromTpl != null) return fromTpl;
            } catch (NumberFormatException ignored) {}
        }
        if (!lower.startsWith("mình có ") && !lower.startsWith("minh co ") && !lower.startsWith("t có ") && !lower.startsWith("t co ")) {
            return null;
        }
        int itemId = -1;
        Matcher m = OFFER_ID_PATTERN.matcher(trimmed);
        while (m.find()) {
            try {
                itemId = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        if (itemId >= 0) {
            OfferInfo fromTpl = resolveOfferById(itemId, trimmed);
            if (fromTpl != null) return fromTpl;
        }
        // Fallback: tìm theo tên trong KNOWN_TEMPLATES
        for (TemplateMeta meta : KNOWN_TEMPLATES.values()) {
            String baseName = meta.name.replaceAll("\\s*\\(\\d+\\)$", "").trim().toLowerCase(Locale.ROOT);
            if (!baseName.isEmpty() && lower.contains(baseName)) {
                ensureLocalItemTemplate(meta);
                return new OfferInfo(meta.id, meta.kind, meta.level, meta.gender, meta.sys, meta.name);
            }
        }
        return null;
    }

    private static boolean isChodoOfferFormat(String text) {
        return text != null && CHODO_OFFER_PATTERN.matcher(text.trim()).find();
    }

    private void ensureLocalItemTemplate(TemplateMeta meta) {
        if (meta == null) return;
        try {
            Object existing = e.call(null, "aW", "a", e.type("aV"), new Class<?>[]{short.class}, (short) meta.id);
            if (existing == null) {
                Object tpl = e.type("aV").getConstructor(
                    short.class, byte.class, byte.class, String.class, String.class,
                    byte.class, short.class, short.class, boolean.class
                ).newInstance(
                    (short) meta.id, (byte) meta.kind, (byte) meta.gender,
                    meta.name, "", (byte) meta.level, (short) 0, (short) -1, false
                );
                e.call(null, "aW", "a", void.class, new Class<?>[]{e.type("aV")}, tpl);
            }
        } catch (Throwable ignored) {}
    }

    private OfferInfo resolveOfferById(int itemId, String rawMessage) {
        try {
            Object tpl = e.call(null, "aW", "a", e.type("aV"), new Class<?>[]{short.class}, (short) itemId);
            if (tpl != null) {
                int k = (Byte) get(tpl, "aV", "a", byte.class);
                int gender = (Byte) get(tpl, "aV", "b", byte.class);
                int lvl = (Byte) get(tpl, "aV", "c", byte.class);
                String name = (String) get(tpl, "aV", "a", String.class);
                TemplateMeta cached = KNOWN_TEMPLATES.get(itemId);
                int sys = cached != null ? cached.sys : inferWeaponSys(itemId, name);
                return new OfferInfo(itemId, k, lvl, gender, sys, name != null ? name : rawMessage);
            }
        } catch (Throwable ignored) {}

        TemplateMeta meta = KNOWN_TEMPLATES.get(itemId);
        if (meta != null) {
            ensureLocalItemTemplate(meta);
            return new OfferInfo(meta.id, meta.kind, meta.level, meta.gender, meta.sys, meta.name);
        }
        return null;
    }

    private int inferWeaponSys(int itemId, String name) {
        if (name != null) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("kiếm") || lower.contains("tiêu")) return 1;
            if (lower.contains("kunai") || lower.contains("cung")) return 2;
            if (lower.contains("đao") || lower.contains("quạt")) return 3;
        }
        try {
            int[] weapons = (int[]) get(null, "Auto50Gear", "w", int[].class);
            if (weapons != null) {
                for (int c = 1; c < weapons.length; c++) {
                    if (weapons[c] == itemId) {
                        return (c == 1 || c == 2) ? 1 : (c == 3 || c == 4) ? 2 : 3;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    // --- Zone, Party, Friend & Enemy Lookup ---

    @SuppressWarnings("unchecked")
    List<String> playersInZone() {
        List<String> names = new ArrayList<>();
        try {
            Object me = player();
            String myName = me != null ? Objects.toString(get(me, "aL", "a", String.class), "") : "";
            Vector<Object> vChar = (Vector<Object>) get(null, "bP", "j", e.type("cv"));
            if (vChar != null) {
                for (Object ch : vChar.toArray()) {
                    if (ch == null) continue;
                    String n = Objects.toString(get(ch, "aL", "a", String.class), "").trim();
                    if (!n.isEmpty() && !n.equals(myName) && !names.contains(n)) {
                        names.add(n);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return names;
    }

    @SuppressWarnings("unchecked")
    Object findCharInZone(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            Vector<Object> vChar = (Vector<Object>) get(null, "bP", "j", e.type("cv"));
            if (vChar != null) {
                Object caseMatch = null;
                for (Object ch : vChar.toArray()) {
                    if (ch == null) continue;
                    String n = Objects.toString(get(ch, "aL", "a", String.class), "").trim();
                    if (name.equals(n)) return ch;
                    if (caseMatch == null && name.equalsIgnoreCase(n)) caseMatch = ch;
                }
                if (caseMatch != null) return caseMatch;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    List<String> collectFriendsAndEnemies() {
        Set<String> result = new LinkedHashSet<>();
        try {
            Object me = player();
            String myName = me != null ? Objects.toString(get(me, "aL", "a", String.class), "").trim() : "";
            for (String fieldName : new String[]{"f", "h", "i"}) {
                Vector<Object> vec = (Vector<Object>) get(null, "bP", fieldName, e.type("cv"));
                if (vec == null) continue;
                for (Object entry : vec.toArray()) {
                    if (entry == null) continue;
                    String n = Objects.toString(get(entry, "aR", "a", String.class), "").trim();
                    if (!n.isEmpty() && !n.equalsIgnoreCase(myName)) {
                        result.add(n);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    Object findCharByIdInZone(int charId) {
        try {
            Vector<Object> vChar = (Vector<Object>) get(null, "bP", "j", e.type("cv"));
            if (vChar != null) {
                for (Object ch : vChar.toArray()) {
                    if (ch == null) continue;
                    if (number(ch, "aL", "h") == charId) return ch;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    int findCharIdInZone(String name) {
        Object ch = findCharInZone(name);
        if (ch == null) return -1;
        try {
            return number(ch, "aL", "h");
        } catch (Throwable ignored) {
            return -1;
        }
    }

    @SuppressWarnings("unchecked")
    public boolean isPartyMember(String playerName) {
        if (playerName == null || playerName.isEmpty()) return false;
        try {
            Vector<Object> vParty = (Vector<Object>) get(null, "bP", "d", e.type("cv"));
            if (vParty != null) {
                for (Object member : vParty.toArray()) {
                    if (member == null) continue;
                    String n = Objects.toString(get(member, "bf", "a", String.class), "").trim();
                    if (playerName.equals(n)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @SuppressWarnings("unchecked")
    public boolean isFriendOrEnemy(String playerName) {
        if (playerName == null || playerName.isEmpty()) return false;
        try {
            for (String fieldName : new String[]{"f", "h", "i"}) {
                Vector<Object> vec = (Vector<Object>) get(null, "bP", fieldName, e.type("cv"));
                if (vec != null) {
                    for (Object entry : vec.toArray()) {
                        if (entry == null) continue;
                        String n = Objects.toString(get(entry, "aR", "a", String.class), "").trim();
                        if (playerName.equals(n)) return true;
                    }
                }
            }
            if ((Boolean) e.call(null, "K", "a", boolean.class, new Class<?>[]{String.class}, playerName)) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Chọn người nhận theo đúng thứ tự ưu tiên:
     * 1. Cùng nhóm (nếu nhiều người cùng nhóm accept -> chọn ngẫu nhiên 1 người)
     * 2. Bạn bè hoặc Thù địch (ngẫu nhiên nếu nhiều người)
     * 3. Người chơi khác ngoài danh sách bạn bè/thù địch/nhóm
     */
    public String selectRecipient(Collection<String> acceptors) {
        if (acceptors == null || acceptors.isEmpty()) return null;
        List<String> inZone = playersInZone();
        List<String> pool = new ArrayList<>();
        for (String acc : acceptors) {
            if (acc != null && !acc.isBlank() && (inZone.isEmpty() || inZone.contains(acc))) {
                pool.add(acc);
            }
        }
        if (pool.isEmpty()) return null;

        List<String> tier1Party = new ArrayList<>();
        List<String> tier2FriendEnemy = new ArrayList<>();
        List<String> tier3Others = new ArrayList<>();

        for (String candidate : pool) {
            if (isPartyMember(candidate)) {
                tier1Party.add(candidate);
            } else if (isFriendOrEnemy(candidate)) {
                tier2FriendEnemy.add(candidate);
            } else {
                tier3Others.add(candidate);
            }
        }

        List<String> chosenTier = !tier1Party.isEmpty()
            ? tier1Party
            : (!tier2FriendEnemy.isEmpty() ? tier2FriendEnemy : tier3Others);
        int idx = ThreadLocalRandom.current().nextInt(chosenTier.size());
        return chosenTier.get(idx);
    }

    // --- Safe Spot (Cột khu - NPC 13) & Movement ---

    @SuppressWarnings("unchecked")
    int[] findSafeSpotNearZoneColumn() {
        try {
            Object npc13 = e.call(null, "bP", "b", e.type("cE"), new Class<?>[]{int.class}, 13);
            if (npc13 == null) {
                Vector<Object> npcs = (Vector<Object>) get(null, "bP", "n", e.type("cv"));
                if (npcs != null) {
                    for (Object npc : npcs.toArray()) {
                        if (npc == null) continue;
                        Object tpl = get(npc, "cE", "a", e.type("be"));
                        if (tpl != null && number(tpl, "be", "a") == 13) {
                            npc13 = npc;
                            break;
                        }
                    }
                }
            }
            if (npc13 != null) {
                int nx = number(npc13, "aL", "a");
                int ny = number(npc13, "aL", "b");
                return new int[]{nx, ny};
            }
        } catch (Throwable ignored) {}

        try {
            Object me = player();
            if (me != null) {
                return new int[]{number(me, "aL", "a"), number(me, "aL", "b")};
            }
        } catch (Throwable ignored) {}
        return new int[]{100, 100};
    }

    private void movePlayerTo(int targetX, int targetY) {
        try {
            Object me = player();
            if (me == null) return;
            try { e.call(service(), "bK", "b", void.class, new Class<?>[]{int.class, int.class}, targetX, targetY); } catch (Throwable ignored) {}
            try { e.call(null, "aL", "a", boolean.class, new Class<?>[]{int.class, int.class}, targetX, targetY); } catch (Throwable ignored) {}
            e.set(me, "aL", "a", int.class, targetX);
            e.set(me, "aL", "b", int.class, targetY);
        } catch (Throwable ignored) {}
    }

    private void sendPrivateMessage(String toPlayer, String message) throws Exception {
        if (toPlayer == null || toPlayer.isBlank() || message == null || message.isBlank()) return;
        e.call(service(), "bK", "a", void.class, new Class<?>[]{String.class, String.class}, toPlayer, message);
    }

    // --- Pause & Resume Farming Auto ---

    private void saveAndPauseAuto(String reason) {
        try {
            int curMap = (Short) get(null, "cG", "a", short.class);
            int curZone = (Byte) get(null, "cG", "b", byte.class);
            Object task = activeTask();
            boolean isAuto50 = e.auto50Running();
            if (!isAuto50 && task != null) {
                try { isAuto50 = e.type("Auto50Task").isInstance(task); } catch (Throwable ignored) {}
            }
            if (!pausedAutoForTrade) {
                savedFarmMap = curMap >= 0 ? curMap : e.resumeMapId();
                savedFarmZone = curZone >= 0 ? curZone : (e.resumeZone() >= 0 ? e.resumeZone() : 20);
                if (isAuto50) {
                    savedFarmCommand = "auto50 on";
                } else {
                    String cmd = e.autoTaskCommand();
                    if (cmd != null && !cmd.isEmpty()) savedFarmCommand = cmd;
                    else if (!e.resumeTaskCommand().isEmpty()) savedFarmCommand = e.resumeTaskCommand();
                    else if (task != null) savedFarmCommand = "ts";
                    else savedFarmCommand = "";
                }
                if (savedFarmMap >= 0 && savedFarmZone >= 0) {
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                }
                if (!savedFarmCommand.isEmpty()) {
                    e.resumeAutoTask(savedFarmCommand);
                }
            }
            pausedAutoForTrade = true;
            if (isAuto50) {
                try { e.auto50().stop(); } catch (Throwable ignored) {}
            }
            try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "p"); } catch (Throwable ignored) {}
            try { e.set(null, "A", "a", e.type("c"), null); } catch (Throwable ignored) {}
            ensurePauseTicker();
            e.notice("[Giao dịch] Tạm dừng auto tại Map " + savedFarmMap + " Khu " + savedFarmZone + " để " + reason);
        } catch (Throwable ignored) {}
    }

    private void finishTradeAndResumeAuto() {
        state = State.IDLE;
        isSender = false;
        partnerName = "";
        partnerCharId = -1;
        activeOfferItem = null;
        activeOfferSlot = -1;
        chodoPendingLockWaitPartner = false;
        chodoTargetItemId = -1;
        pendingAcceptedSender = null;
        pendingAcceptedOffer = null;
        stagedPartnerItems = null;
        bothLockedAt = 0L;

        if (!pausedAutoForTrade) return;
        pausedAutoForTrade = false;
        String cmd = savedFarmCommand;
        int targetMap = savedFarmMap;
        int targetZone = savedFarmZone;
        savedFarmCommand = "";
        savedFarmMap = -1;
        savedFarmZone = -1;

        if (cmd == null || cmd.isEmpty()) {
            cmd = e.resumeTaskCommand();
        }
        if (cmd == null || cmd.isEmpty()) return;

        try {
            int curMap = (Short) get(null, "cG", "a", short.class);
            int curZone = (Byte) get(null, "cG", "b", byte.class);
            if (targetMap >= 0 && curMap != targetMap) {
                try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "gm" + targetMap); } catch (Throwable ignored) {}
            }
            int effectiveZone = targetZone;
            if (targetZone >= 0 && curMap == targetMap && curZone != targetZone) {
                try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "k" + targetZone); } catch (Throwable ignored) {}
            }
            if ("auto50 on".equalsIgnoreCase(cmd) || "auto50".equalsIgnoreCase(cmd) || "as50".equalsIgnoreCase(cmd)) {
                e.startAuto50();
            } else {
                e.invokeLegacyAutoCommand(cmd, targetMap, effectiveZone, false);
            }
            e.notice("[Giao dịch] Đã bật lại auto (" + cmd + ") tại Map " + (targetMap >= 0 ? targetMap : curMap) + " Khu " + (targetZone >= 0 ? targetZone : curZone));
        } catch (Throwable ignored) {}
    }

    private void cancelActiveTrade(String reason) {
        try {
            boolean tradeOpen = flag(null, "bP", "h");
            if (tradeOpen || isTrading()) {
                try {
                    e.call(service(), "bK", tradeOpen ? "h" : "g", void.class, new Class<?>[0]);
                } catch (Throwable ignored) {}
                Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                if (bp != null) {
                    try { e.call(bp, "bP", "s", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        if (reason != null && !reason.isEmpty()) {
            e.notice("[Giao dịch] Hủy phiên giao dịch: " + reason);
        }
        finishTradeAndResumeAuto();
    }

    // --- Incoming Packet & Private Message Handlers ---

    boolean beforeReceive(Protocol.Packet packet) throws Exception {
        if (!enabled || packet == null) return true;
        int cmd = packet.command();

        // Intercept incoming trade invite (opcode 43) when expecting invite from sender
        if (cmd == 43 && packet.size() >= 4) {
            int inviterId = packet.reader().readInt();
            Object inviter = findCharByIdInZone(inviterId);
            String inviterName = inviter != null ? Objects.toString(get(inviter, "aL", "a", String.class), "").trim() : "";
            boolean expected = (state == State.RECEIVER_WAIT_INVITE)
                && (partnerCharId == inviterId || (!partnerName.isEmpty() && partnerName.equalsIgnoreCase(inviterName)) || inviter == null);
            if (expected) {
                Object me = player();
                if (me != null && inviter != null) {
                    try { e.set(me, "aL", "a", e.type("aL"), inviter); } catch (Throwable ignored) {}
                }
                partnerCharId = inviterId;
                state = State.RECEIVER_WAIT_TRADE_OPEN;
                stateStartedAt = System.currentTimeMillis();
                e.call(service(), "bK", "l", void.class, new Class<?>[]{int.class}, inviterId);
                e.notice("[Giao dịch] Chấp nhận lời mời giao dịch từ " + (!partnerName.isEmpty() ? partnerName : ("ID " + inviterId)));
                return false;
            }
        }

        // Capture partner's offered items in bP.C right before opcode 58 clears bP.C
        if (cmd == 58) {
            try {
                Object[] cTray = (Object[]) get(null, "bP", "C", e.type("[LaS;"));
                if (cTray != null) {
                    stagedPartnerItems = cTray.clone();
                }
            } catch (Throwable ignored) {}
        }
        return true;
    }

    void received(Protocol.Packet packet) throws Exception {
        if (!enabled || packet == null) return;
        int cmd = packet.command();

        if (cmd == -22) {
            try {
                DataInputStream in = packet.reader();
                String from = in.readUTF();
                String msg = in.readUTF();
                onPrivateMessage(from, msg);
            } catch (Throwable ignored) {}
            return;
        }

        if (cmd == 37) {
            // Trade UI opened (bP.h == true)
            synchronized (tradeLock) {
                try {
                    DataInputStream in = packet.reader();
                    String openedPartner = in.readUTF();
                    if (partnerName.isEmpty() && openedPartner != null) {
                        partnerName = openedPartner.trim();
                    }
                } catch (Throwable ignored) {}
                if (isSender && chodoPendingLockWaitPartner) {
                    Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                    int partnerLock = bp != null ? number(bp, "bP", "x") : 0;
                    if (partnerLock >= 1) {
                        lockTradeItems();
                    } else {
                        state = State.WAIT_PARTNER_LOCK_FIRST;
                        stateStartedAt = System.currentTimeMillis();
                        e.notice("[chodo] Khung giao dịch đã mở với " + partnerName + " -> Đang chờ " + partnerName + " bấm Khóa giao dịch trước...");
                    }
                } else if (state == State.SENDER_WAIT_TRADE_OPEN || state == State.RECEIVER_WAIT_TRADE_OPEN || isTrading()) {
                    lockTradeItems();
                }
            }
            return;
        }

        if (cmd == 45) {
            // Partner locked trade items (bP.a().x = 1)
            synchronized (tradeLock) {
                if (state == State.WAIT_PARTNER_LOCK_FIRST) {
                    Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                    int partnerLock = bp != null ? number(bp, "bP", "x") : 0;
                    if (partnerLock >= 1) {
                        e.notice("[chodo] " + partnerName + " đã bấm Khóa giao dịch -> Bỏ đúng món id" + chodoTargetItemId + " vào ô và Khóa!");
                        lockTradeItems();
                        return;
                    }
                }
                checkBothLocked();
            }
            return;
        }

        if (cmd == 58) {
            // Trade completed successfully!
            onTradeCompleted();
            return;
        }

        if (cmd == 57) {
            // Trade cancelled/closed by server or partner
            if (isTrading()) {
                e.notice("[Giao dịch] Giao dịch đã đóng/hủy từ phía server");
                finishTradeAndResumeAuto();
            }
        }
    }

    public void onPrivateMessage(String sender, String message) throws Exception {
        if (!enabled || sender == null || message == null) return;
        String from = sender.trim();
        String text = message.trim();
        if (from.isEmpty() || text.isEmpty()) return;

        Object me = player();
        if (me == null) return;
        String myName = Objects.toString(get(me, "aL", "a", String.class), "").trim();
        if (from.equals(myName)) return;

        // 1. Kiểm tra nếu là phản hồi "accept" hoặc "reject" cho món đồ mình đang rao
        if (giveEnabled && (text.equalsIgnoreCase("accept") || text.equalsIgnoreCase("reject"))) {
            if (activeOfferItem != null) {
                SurplusOfferState st = surplusStates.get(activeOfferItem);
                if (st != null) {
                    if (text.equalsIgnoreCase("accept")) {
                        st.acceptors.add(from);
                        st.rejectors.remove(from);
                        e.notice("[Giao dịch] Nhận phản hồi accept từ " + from);
                    } else {
                        st.rejectors.add(from);
                        st.acceptors.remove(from);
                        e.notice("[Giao dịch] Nhận phản hồi reject từ " + from);
                    }
                    // Nếu tất cả những người đã nhắn trong khu đều đã phản hồi -> xử lý ngay không cần chờ hết cửa sổ
                    if (state == State.COLLECTING_REPLIES && allZonePlayersReplied(st)) {
                        decideRecipientAndStartRendezvous(me, st);
                    }
                }
            }
            return;
        }

        // 2. Kiểm tra nếu là tin nhắn hỏi mua theo chế độ test chodo ("t cần mua đồ dcs id(123) giao dịch tại 37-18-220:345")
        Matcher buyMatcher = CHODO_BUY_PATTERN.matcher(text);
        if ((chodoActive || (enabled && giveEnabled)) && buyMatcher.find()) {
            int reqId = Integer.parseInt(buyMatcher.group(1));
            int mapId = Integer.parseInt(buyMatcher.group(2));
            int zoneId = Integer.parseInt(buyMatcher.group(3));
            int tx = Integer.parseInt(buyMatcher.group(4));
            int ty = Integer.parseInt(buyMatcher.group(5));
            synchronized (tradeLock) {
                if (isTrading() && !from.equalsIgnoreCase(partnerName)) {
                    e.notice("[chodo] Bỏ qua yêu cầu mua id" + reqId + " từ " + from + " vì đang giao dịch với " + partnerName);
                    return;
                }
                int foundSlot = findUnlockedBagSlotForChodo(me, reqId);
                if (foundSlot < 0) {
                    e.notice("[chodo] Không còn món đồ không khóa id" + reqId + " trong hành trang để giao dịch với " + from);
                    return;
                }
                Object[] bag = items(me, "a");
                Object matchItem = bag[foundSlot];
                startChodoSenderTravel(from, foundSlot, matchItem, reqId, mapId, zoneId, tx, ty);
            }
            return;
        }

        // 3. Kiểm tra nếu là tin nhắn báo tọa độ giao dịch từ người cho đồ
        Matcher coordMatcher = COORD_PATTERN.matcher(text);
        if (receiveEnabled && coordMatcher.find()) {
            if (isTrading() && !from.equalsIgnoreCase(partnerName)) return;
            if (pendingAcceptedSender != null && !pendingAcceptedSender.equalsIgnoreCase(from)) return;
            int mapId = Integer.parseInt(coordMatcher.group(1));
            int zoneId = Integer.parseInt(coordMatcher.group(2));
            int tx = Integer.parseInt(coordMatcher.group(3));
            int ty = Integer.parseInt(coordMatcher.group(4));

            isSender = false;
            chodoPendingLockWaitPartner = false;
            partnerName = from;
            partnerCharId = findCharIdInZone(from);
            rendezvousMap = mapId;
            rendezvousZone = zoneId;
            rendezvousX = tx;
            rendezvousY = ty;

            saveAndPauseAuto("chạy tới tọa độ (" + tx + "," + ty + ") nhận đồ từ " + from);
            movePlayerTo(tx, ty);
            state = State.RECEIVER_WAIT_INVITE;
            stateStartedAt = System.currentTimeMillis();
            e.notice("[Giao dịch] Đã nhận tọa độ từ " + from + " -> Di chuyển tới (" + tx + "," + ty + ") chờ mời giao dịch");
            return;
        }

        // 4. Kiểm tra nếu là tin nhắn rao đồ dư ("Mình có <Tên món> (<ID>)" hoặc "bán đồ dcs id<id> quan tâm ib")
        OfferInfo offer = parseOfferMessage(text);
        if (offer != null && receiveEnabled) {
            boolean chodoOffer = isChodoOfferFormat(text);
            if (isTrading()) {
                if (!chodoOffer) sendPrivateMessage(from, "reject");
                return;
            }
            boolean needs = needsOfferedItem(me, offer) || (chodoOffer && chodoAllowAny && e.gear() != null && e.gear().free(me) >= 1);
            if (needs) {
                pendingAcceptedSender = from;
                pendingAcceptedOffer = offer;
                pendingAcceptedAt = System.currentTimeMillis();
                if (chodoOffer) {
                    int curMap = (Short) get(null, "cG", "a", short.class);
                    int curZone = (Byte) get(null, "cG", "b", byte.class);
                    int curX = number(me, "aL", "a");
                    int curY = number(me, "aL", "b");
                    isSender = false;
                    chodoPendingLockWaitPartner = false;
                    partnerName = from;
                    partnerCharId = findCharIdInZone(from);
                    rendezvousMap = curMap;
                    rendezvousZone = curZone;
                    rendezvousX = curX;
                    rendezvousY = curY;
                    saveAndPauseAuto("đứng chờ " + from + " tới Map " + curMap + " Khu " + curZone + " giao dịch id" + offer.id);
                    state = State.RECEIVER_WAIT_INVITE;
                    stateStartedAt = System.currentTimeMillis();
                    String buyReply = "t cần mua đồ dcs id" + offer.id + " giao dịch tại " + curMap + "-" + curZone + "-" + curX + ":" + curY;
                    sendPrivateMessage(from, buyReply);
                    e.notice("[Giao dịch] Đang thiếu " + offer.name + " -> Nhắn mua tới " + from + ": \"" + buyReply + "\"");
                } else {
                    sendPrivateMessage(from, "accept");
                    e.notice("[Giao dịch] Đang thiếu " + offer.name + " -> Tự động trả lời accept cho " + from);
                }
            } else {
                if (!chodoOffer) {
                    sendPrivateMessage(from, "reject");
                    e.notice("[Giao dịch] Không cần " + offer.name + " -> Tự động trả lời reject cho " + from);
                } else {
                    e.notice("[Giao dịch] Bỏ qua tin rao id" + offer.id + " (" + offer.name + ") từ " + from + ": nhân vật không cần/chưa đủ điều kiện mặc");
                }
            }
        }
    }

    private boolean allZonePlayersReplied(SurplusOfferState st) {
        if (st == null || st.messagedPlayers.isEmpty()) return false;
        List<String> inZone = playersInZone();
        for (String p : st.messagedPlayers) {
            if (!inZone.isEmpty() && !inZone.contains(p)) continue;
            if (!st.acceptors.contains(p) && !st.rejectors.contains(p)) {
                return false;
            }
        }
        return true;
    }

    private void decideRecipientAndStartRendezvous(Object me, SurplusOfferState st) throws Exception {
        if (activeOfferItem == null || st == null) {
            state = State.IDLE;
            return;
        }
        int bSlot = e.gear().exactBagSlot(me, activeOfferItem);
        if (bSlot < 0) bSlot = e.gear().bagSlot(me, activeOfferItem);
        if (bSlot < 0 || !isSurplusGear(me, activeOfferItem)) {
            activeOfferItem = null;
            state = State.IDLE;
            return;
        }

        String winner = selectRecipient(st.acceptors);
        if (winner == null) {
            // Chưa có ai nhận -> giữ nguyên danh sách đã nhắn để nếu có người mới vào khu sẽ nhắn tiếp
            state = State.IDLE;
            return;
        }

        String tierLabel = isPartyMember(winner)
            ? "Ưu tiên 1 (Cùng nhóm)"
            : (isFriendOrEnemy(winner) ? "Ưu tiên 2 (Bạn bè/Thù địch)" : "Ưu tiên 3 (Người khác)");

        int curMap = (Short) get(null, "cG", "a", short.class);
        int curZone = (Byte) get(null, "cG", "b", byte.class);
        int[] safeSpot = findSafeSpotNearZoneColumn();

        isSender = true;
        partnerName = winner;
        partnerCharId = findCharIdInZone(winner);
        activeOfferSlot = bSlot;
        rendezvousMap = curMap;
        rendezvousZone = curZone;
        rendezvousX = safeSpot[0];
        rendezvousY = safeSpot[1];

        saveAndPauseAuto("giao dịch " + displayItemName(activeOfferItem) + " cho " + winner);
        movePlayerTo(rendezvousX, rendezvousY);

        String coordMsg = "Toạ độ giao dịch: Map " + curMap + " Khu " + curZone + " (" + rendezvousX + "," + rendezvousY + ")";
        sendPrivateMessage(winner, coordMsg);
        state = State.SENDER_WAIT_PARTNER_ARRIVE;
        stateStartedAt = System.currentTimeMillis();
        e.notice("[Giao dịch] Chọn người nhận: " + winner + " [" + tierLabel + "] -> Hẹn giao dịch cạnh Cột khu (" + rendezvousX + "," + rendezvousY + ")");
    }

    private void lockTradeItems() throws Exception {
        Object me = player();
        if (me == null) return;
        Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
        Object[] tray = (Object[]) Array.newInstance(e.type("aS"), 12);

        if (isSender) {
            int slot = activeOfferItem != null ? e.gear().exactBagSlot(me, activeOfferItem) : -1;
            if (slot < 0 && activeOfferItem != null) slot = e.gear().bagSlot(me, activeOfferItem);
            if (slot < 0 && chodoTargetItemId >= 0) slot = findUnlockedBagSlotForChodo(me, chodoTargetItemId);
            Object[] bag = items(me, "a");
            if (slot < 0 || bag == null || slot >= bag.length || bag[slot] == null || flag(bag[slot], "aS", "a")) {
                cancelActiveTrade("Món đồ dư không còn ở trạng thái không khóa trong túi");
                return;
            }
            Object itemToTrade = bag[slot];
            activeOfferItem = itemToTrade;
            activeOfferSlot = slot;
            e.set(itemToTrade, "aS", "c", int.class, slot);
            tray[0] = itemToTrade;
            bag[slot] = null; // Tách khỏi túi vào khay bP.B; nếu hủy (opcode 57) bP.s() sẽ tự trả lại bag[slot]
            e.set(null, "bP", "B", tray.getClass(), tray);
            e.set(bp, "bP", "y", int.class, 0);
            e.call(service(), "bK", "a", void.class, new Class<?>[]{int.class, tray.getClass()}, 0, tray);
            e.set(bp, "bP", "w", int.class, 1);
            state = State.WAIT_BOTH_LOCKED;
            stateStartedAt = System.currentTimeMillis();
            e.notice("[Giao dịch] Đã đặt " + displayItemName(itemToTrade) + " (Slot " + slot + ") và bấm Khóa giao dịch");
        } else {
            e.set(null, "bP", "B", tray.getClass(), tray);
            e.set(bp, "bP", "y", int.class, 0);
            e.call(service(), "bK", "a", void.class, new Class<?>[]{int.class, tray.getClass()}, 0, tray);
            e.set(bp, "bP", "w", int.class, 1);
            state = State.WAIT_BOTH_LOCKED;
            stateStartedAt = System.currentTimeMillis();
            e.notice("[Giao dịch] Đã bấm Khóa giao dịch (chờ nhận trang bị từ " + partnerName + ")");
        }
        checkBothLocked();
    }

    private void checkBothLocked() throws Exception {
        Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
        if (bp == null) return;
        int myLock = number(bp, "bP", "w");
        int partnerLock = number(bp, "bP", "x");
        if (myLock >= 1 && partnerLock >= 1 && state == State.WAIT_BOTH_LOCKED) {
            bothLockedAt = System.currentTimeMillis();
            state = State.WAIT_5S_BEFORE_CONFIRM;
            stateStartedAt = bothLockedAt;
            e.notice("[Giao dịch] Cả 2 bên đã khóa giao dịch -> Chờ 5 giây trước khi bấm Đồng ý...");
        }
    }

    private void onTradeCompleted() throws Exception {
        Object me = player();
        if (isSender) {
            if (activeOfferItem != null) {
                surplusStates.remove(activeOfferItem);
            }
            e.notice("[Giao dịch] Đã giao dịch thành công trang bị cho " + partnerName + "!");
        } else {
            // Nếu trong môi trường test chưa gửi gói cập nhật túi đồ riêng trước opcode 58, đồng bộ món từ khay bP.C vào túi
            if (me != null && stagedPartnerItems != null) {
                Object[] bag = items(me, "a");
                if (bag != null) {
                    for (Object receivedItem : stagedPartnerItems) {
                        if (receivedItem == null || template(receivedItem) == null) continue;
                        int rId = id(receivedItem);
                        boolean alreadyInBag = false;
                        for (Object b : bag) {
                            if (b != null && template(b) != null && id(b) == rId) {
                                alreadyInBag = true;
                                break;
                            }
                        }
                        if (!alreadyInBag) {
                            for (int i = 0; i < bag.length; i++) {
                                if (bag[i] == null) {
                                    e.set(receivedItem, "aS", "c", int.class, i);
                                    e.set(receivedItem, "aS", "k", int.class, 3);
                                    if (get(receivedItem, "aS", "a", e.type("cv")) == null) {
                                        e.set(receivedItem, "aS", "a", e.type("cv"), e.type("cv").getConstructor().newInstance());
                                    }
                                    TemplateMeta meta = KNOWN_TEMPLATES.get(rId);
                                    if (meta != null && number(receivedItem, "aS", "e") == 0 && meta.sys > 0) {
                                        e.set(receivedItem, "aS", "e", int.class, meta.sys);
                                    }
                                    bag[i] = receivedItem;
                                    break;
                                }
                            }
                        }
                    }
                }
            }
            e.notice("[Giao dịch] Đã nhận trang bị thành công từ " + partnerName + "!");
        }
        finishTradeAndResumeAuto();
    }

    // --- Main Periodic Tick ---

    boolean tick() throws Exception {
        if (!enabled) return false;
        if (!inTick.compareAndSet(false, true)) return false;
        try {
            Object me = player();
            if (me == null) return false;
            if (e.gear() != null && (e.gear().isReturningToVillage() || e.gear().isReturningToFarm())) {
                return false;
            }
            long now = System.currentTimeMillis();

            // Timeout cho pendingAcceptedSender nếu người rao đã chọn người khác
            if (pendingAcceptedSender != null && !isTrading() && now - pendingAcceptedAt > 10000L) {
                pendingAcceptedSender = null;
                pendingAcceptedOffer = null;
            }

            // Xử lý các trạng thái đang giao dịch
            if (isTrading()) {
                long effectiveTimeout = switch (state) {
                    case SENDER_TRAVEL_TO_BUYER -> Math.max(tradeTimeoutMs, 90_000L);
                    case WAIT_PARTNER_LOCK_FIRST, RECEIVER_WAIT_INVITE ->
                        chodoActive ? Math.max(tradeTimeoutMs, 60_000L) : tradeTimeoutMs;
                    default -> tradeTimeoutMs;
                };
                if (now - stateStartedAt > effectiveTimeout) {
                    cancelActiveTrade("Quá thời gian chờ (" + (effectiveTimeout / 1000) + "s)");
                    return false;
                }
                switch (state) {
                    case SENDER_TRAVEL_TO_BUYER -> {
                        return true;
                    }
                    case SENDER_WAIT_PARTNER_ARRIVE -> {
                        movePlayerTo(rendezvousX, rendezvousY);
                        Object partner = findCharInZone(partnerName);
                        if (partner != null) {
                            int px = number(partner, "aL", "a");
                            int py = number(partner, "aL", "b");
                            int mx = number(me, "aL", "a");
                            int my = number(me, "aL", "b");
                            if ((Math.abs(px - mx) > 72 || Math.abs(py - my) > 72) && chodoPendingLockWaitPartner) {
                                rendezvousX = px;
                                rendezvousY = py;
                                movePlayerTo(px, py);
                                mx = px;
                                my = py;
                            }
                            if (Math.abs(px - mx) <= 72 && Math.abs(py - my) <= 72) {
                                int cid = number(partner, "aL", "h");
                                partnerCharId = cid;
                                try { e.set(me, "aL", "a", e.type("aL"), partner); } catch (Throwable ignored) {}
                                e.call(service(), "bK", "s", void.class, new Class<?>[]{int.class}, cid);
                                state = State.SENDER_WAIT_TRADE_OPEN;
                                stateStartedAt = now;
                                e.notice("[Giao dịch] Đã bấm vào " + partnerName + " (ID: " + cid + ") và gửi mời Giao dịch");
                            }
                        }
                        return true;
                    }
                    case RECEIVER_WAIT_INVITE -> {
                        movePlayerTo(rendezvousX, rendezvousY);
                        return true;
                    }
                    case SENDER_WAIT_TRADE_OPEN, RECEIVER_WAIT_TRADE_OPEN -> {
                        if (flag(null, "bP", "h")) {
                            if (isSender && chodoPendingLockWaitPartner) {
                                Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                                int partnerLock = bp != null ? number(bp, "bP", "x") : 0;
                                if (partnerLock >= 1) {
                                    lockTradeItems();
                                } else {
                                    state = State.WAIT_PARTNER_LOCK_FIRST;
                                    stateStartedAt = now;
                                    e.notice("[chodo] Khung giao dịch đã mở -> Chờ " + partnerName + " bấm Khóa trước...");
                                }
                            } else {
                                lockTradeItems();
                            }
                        }
                        return true;
                    }
                    case WAIT_PARTNER_LOCK_FIRST -> {
                        Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                        int partnerLock = bp != null ? number(bp, "bP", "x") : 0;
                        if (partnerLock >= 1) {
                            lockTradeItems();
                        }
                        return true;
                    }
                    case WAIT_BOTH_LOCKED -> {
                        checkBothLocked();
                        return true;
                    }
                    case WAIT_5S_BEFORE_CONFIRM -> {
                        if (now - bothLockedAt >= lockWaitMs) {
                            Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                            e.call(service(), "bK", "i", void.class, new Class<?>[0]);
                            if (bp != null) e.set(bp, "bP", "w", int.class, 2);
                            state = State.WAIT_TRADE_COMPLETE;
                            stateStartedAt = now;
                            e.notice("[Giao dịch] Đã chờ đủ 5 giây -> Bấm Đồng ý giao dịch!");
                        }
                        return true;
                    }
                    case WAIT_TRADE_COMPLETE -> {
                        if (!flag(null, "bP", "h")) {
                            finishTradeAndResumeAuto();
                            return false;
                        }
                        return true;
                    }
                    default -> {
                        return true;
                    }
                }
            }

            // Khi đang ở trạng thái IDLE hoặc COLLECTING_REPLIES:
            int curMap = (Short) get(null, "cG", "a", short.class);
            int curZone = (Byte) get(null, "cG", "b", byte.class);
            if (curMap != lastBroadcastMap || curZone != lastBroadcastZone) {
                lastBroadcastMap = curMap;
                lastBroadcastZone = curZone;
                surplusStates.clear();
            }

            // Đăng ký metadata cho các trang bị đang mặc và trong túi
            Object[] worn = items(me, "c");
            if (worn != null) {
                for (Object w : worn) if (w != null) registerTemplateMeta(w);
            }
            Object[] bag = items(me, "a");
            if (bag != null) {
                for (Object b : bag) if (b != null) registerTemplateMeta(b);
            }

            if (!giveEnabled) {
                return false;
            }
            autoInspectNextUnlockedBagItem(me, now);
            if (chodoActive || e.isVillage(curMap)) {
                return false;
            }

            // Nếu đang thu thập phản hồi (COLLECTING_REPLIES)
            if (state == State.COLLECTING_REPLIES && activeOfferItem != null) {
                SurplusOfferState st = surplusStates.get(activeOfferItem);
                if (st == null || e.gear().bagSlot(me, activeOfferItem) < 0 || !isSurplusGear(me, activeOfferItem)) {
                    activeOfferItem = null;
                    state = State.IDLE;
                } else {
                    // Nếu có người mới vào khu trong lúc đang gom phản hồi -> nhắn luôn cho người mới!
                    broadcastToNewZonePlayers( activeOfferItem, st);
                    if (allZonePlayersReplied(st) || (now - st.lastOfferSentAt >= collectWindowMs)) {
                        decideRecipientAndStartRendezvous(me, st);
                        return isTrading();
                    }
                    return false;
                }
            }

            // Quét túi đồ tìm trang bị dư (4 dòng thường + 2 dòng kích ẩn, không khóa, mình không cần)
            if (bag == null) return false;
            List<String> zonePlayers = playersInZone();
            if (zonePlayers.isEmpty()) return false;

            for (Object item : bag) {
                if (!isSurplusGear(me, item)) continue;
                SurplusOfferState st = surplusStates.computeIfAbsent(item, k -> new SurplusOfferState());
                boolean sentAny = broadcastToNewZonePlayers(item, st);
                if (sentAny) {
                    activeOfferItem = item;
                    state = State.COLLECTING_REPLIES;
                    if (collectWindowMs == 0L && allZonePlayersReplied(st)) {
                        decideRecipientAndStartRendezvous(me, st);
                    }
                    break;
                }
            }
            return isTrading();
        } finally {
            inTick.set(false);
        }
    }

    private boolean broadcastToNewZonePlayers(Object item, SurplusOfferState st) throws Exception {
        List<String> zonePlayers = playersInZone();
        if (zonePlayers.isEmpty()) return false;
        String offerMsg = formatOfferMessage(item);
        long now = System.currentTimeMillis();
        boolean sent = false;
        for (String playerName : zonePlayers) {
            if (!st.messagedPlayers.contains(playerName)) {
                st.messagedPlayers.add(playerName);
                if (st.firstOfferSentAt == 0L) st.firstOfferSentAt = now;
                st.lastOfferSentAt = now;
                sendPrivateMessage(playerName, offerMsg);
                e.notice("[Giao dịch] Nhắn tin cho " + playerName + ": \"" + offerMsg + "\"");
                sent = true;
            }
        }
        return sent;
    }

    // --- Manual Chodo Test Flow & Auto Inspect ---

    private void autoInspectNextUnlockedBagItem(Object me, long now) {
        if (now < nextAutoInspectAt) return;
        try {
            Object[] bag = items(me, "a");
            if (bag == null) return;
            for (int i = 0; i < bag.length; i++) {
                Object it = bag[i];
                if (it == null || template(it) == null) continue;
                int k = kind(it);
                if (k < 0 || k > 9 || flag(it, "aS", "a") || flag(it, "aS", "c")) continue;
                e.set(it, "aS", "k", int.class, 3);
                e.set(it, "aS", "c", int.class, i);
                e.call(service(), "bK", "c", void.class, new Class<?>[]{int.class, int.class}, 3, i);
                nextAutoInspectAt = now + 250L;
                return;
            }
        } catch (Throwable ignored) {}
    }

    private void inspectUnlockedItems(Object me, boolean includeBox, long maxWaitMs) throws Exception {
        record PendingInspect(Object item, int uiType, int slot) {}
        List<PendingInspect> pendingList = new ArrayList<>();
        String[] arrays = includeBox ? new String[]{"a", "b"} : new String[]{"a"};
        int[] uiTypes = includeBox ? new int[]{3, 4} : new int[]{3};
        for (int a = 0; a < arrays.length; a++) {
            Object[] arr = items(me, arrays[a]);
            if (arr == null) continue;
            int uiType = uiTypes[a];
            for (int i = 0; i < arr.length; i++) {
                Object it = arr[i];
                if (it == null || template(it) == null) continue;
                int k = kind(it);
                if (k < 0 || k > 9) continue;
                if (flag(it, "aS", "a") || flag(it, "aS", "c")) continue;
                e.set(it, "aS", "k", int.class, uiType);
                e.set(it, "aS", "c", int.class, i);
                e.call(service(), "bK", "c", void.class, new Class<?>[]{int.class, int.class}, uiType, i);
                pendingList.add(new PendingInspect(it, uiType, i));
                if (maxWaitMs > 0) Thread.sleep(60L);
            }
        }
        if (pendingList.isEmpty() || maxWaitMs <= 0) return;
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (!e.closed && System.currentTimeMillis() < deadline) {
            boolean allDone = true;
            for (PendingInspect p : pendingList) {
                if (!flag(p.item, "aS", "c")) {
                    allDone = false;
                    break;
                }
            }
            if (allDone) break;
            Thread.sleep(100L);
        }
    }

    private int findUnlockedBagSlotForChodo(Object me, int requestedItemId) throws Exception {
        Object[] bag = items(me, "a");
        if (bag == null) return -1;
        int fallbackSlot = -1;
        for (int i = 0; i < bag.length; i++) {
            Object it = bag[i];
            if (it == null || template(it) == null) continue;
            int k = kind(it);
            if (k < 0 || k > 9 || flag(it, "aS", "a") || id(it) != requestedItemId) continue;
            if (isSurplusGear(me, it)) return i;
            if ((chodoAllowAny || chodoOfferedIds.contains(requestedItemId)) && fallbackSlot < 0) {
                fallbackSlot = i;
            }
        }
        return fallbackSlot;
    }

    public void enableChodoReceiveTest(boolean allowAny) throws Exception {
        this.enabled = true;
        this.giveEnabled = true;
        this.receiveEnabled = true;
        this.chodoAllowAny = allowAny;
        this.chodoActive = true;
        saveSettings();
        Object me = player();
        int curMap = (Short) get(null, "cG", "a", short.class);
        int curZone = (Byte) get(null, "cG", "b", byte.class);
        int curX = me != null ? number(me, "aL", "a") : 0;
        int curY = me != null ? number(me, "aL", "b") : 0;
        e.notice(String.format("[chodo/nhando] Sẵn sàng nhận tin rao 'bán đồ dcs id<id> quan tâm ib' tại %d-%d-%d:%d%s",
            curMap, curZone, curX, curY, allowAny ? " (chế độ any)" : ""));
    }

    public void stopManualChodoTest() throws Exception {
        this.chodoActive = false;
        this.chodoAllowAny = false;
        this.chodoPendingLockWaitPartner = false;
        this.chodoTargetItemId = -1;
        this.chodoOfferedIds.clear();
        Thread worker = chodoWorker;
        if (worker != null && worker.isAlive()) worker.interrupt();
        if (isTrading()) {
            cancelActiveTrade("Tắt chế độ test chodo");
        }
        e.notice("[chodo] Đã tắt chế độ test chodo.");
    }

    public void startManualChodoTest(boolean allowAny) throws Exception {
        this.enabled = true;
        this.giveEnabled = true;
        this.receiveEnabled = true;
        this.chodoActive = true;
        this.chodoAllowAny = allowAny;
        this.chodoOfferedIds.clear();
        saveSettings();
        Thread prev = chodoWorker;
        if (prev != null && prev.isAlive()) prev.interrupt();
        if (isTrading()) cancelActiveTrade("Khởi động lại lệnh chodo");

        Thread t = new Thread(e.group(), () -> {
            try {
                runManualChodoScanAndBroadcast(allowAny);
            } catch (InterruptedException ignored) {
            } catch (Throwable err) {
                if (!e.closed) e.notice("[chodo] Lỗi thực thi chodo: " + err.getMessage());
            }
        }, "pbe-trade-chodo");
        t.setDaemon(true);
        t.setContextClassLoader(e.loader());
        chodoWorker = t;
        t.start();
    }

    private void runManualChodoScanAndBroadcast(boolean allowAny) throws Exception {
        Object me = player();
        if (me == null) {
            e.notice("[chodo] Nhân vật chưa sẵn sàng.");
            return;
        }
        e.notice("[chodo] Bắt đầu quét chỉ số trang bị không khóa, không dùng tới..." + (allowAny ? " (chế độ chodo any)" : ""));
        inspectUnlockedItems(me, true, chodoInspectWaitMs);

        Object[] bag = items(me, "a");
        Map<Integer, String> offers = new LinkedHashMap<>();
        GearRuntime gear = e.gear();
        if (bag != null) {
            for (int i = 0; i < bag.length; i++) {
                Object it = bag[i];
                if (it == null || template(it) == null) continue;
                int k = kind(it);
                if (k < 0 || k > 9) continue;
                int itemId = id(it);
                String name = displayItemName(it);
                boolean locked = flag(it, "aS", "a");
                boolean loaded = flag(it, "aS", "c");
                int opts = gear != null ? gear.optionCount(it) : 0;
                boolean suff = loaded && gear != null && gear.hasSufficientOptions(it);
                if (locked) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): đang khóa", i, name, itemId));
                    continue;
                }
                if (!loaded && !allowAny) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): chưa tải được chỉ số từ server", i, name, itemId));
                    continue;
                }
                if (gear != null && gear.isBaitItem(me, it)) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): đồ mồi", i, name, itemId));
                    continue;
                }
                boolean needed = needsItemInBag(me, it);
                if (needed) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): nhân vật đang cần dùng", i, name, itemId));
                    continue;
                }
                if (!suff && !allowAny) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): mới có %d dòng, chưa đủ 4+2 (dùng 'chodo any' để test luôn món này)", i, name, itemId, opts));
                    continue;
                }
                registerTemplateMeta(it);
                offers.putIfAbsent(itemId, name);
                e.notice(String.format("[chodo] ĐẠT | Slot %d | %s | id=%d | Lv%d | options=%d | 4+2=%s",
                    i, name, itemId, itemLevel(it), opts, suff));
            }
        }

        // Kiểm tra thêm rương đồ NPC (aL.b) nếu đã được mở để nhắc người dùng
        Object[] box = items(me, "b");
        if (box != null) {
            int boxSurplus = 0;
            for (int i = 0; i < box.length; i++) {
                Object it = box[i];
                if (it == null || template(it) == null) continue;
                int k = kind(it);
                if (k < 0 || k > 9 || flag(it, "aS", "a")) continue;
                boolean ok = flag(it, "aS", "c") && gear != null && (allowAny || gear.hasSufficientOptions(it)) && !needsItemInBag(me, it);
                if (ok) {
                    boxSurplus++;
                    e.notice(String.format("[chodo] Rương NPC Slot %d có %s (id=%d) -> hãy chuyển ra Hành trang để giao dịch!", i, displayItemName(it), id(it)));
                }
            }
            if (boxSurplus > 0 && offers.isEmpty()) {
                e.notice("[chodo] Hành trang trống món đạt chuẩn, có " + boxSurplus + " món nằm trong Rương NPC (aL.b).");
            }
        }

        if (offers.isEmpty()) {
            e.notice("[chodo] Không tìm thấy trang bị không khóa & không dùng tới phù hợp trong hành trang.");
            return;
        }

        // Tải danh sách bạn bè (-85) và kẻ thù (-84) mới nhất từ server
        try { e.call(service(), "bK", "t", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
        try { e.call(service(), "bK", "u", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
        if (chodoFriendWaitMs > 0) Thread.sleep(chodoFriendWaitMs);

        List<String> targets = collectFriendsAndEnemies();
        if (targets.isEmpty()) {
            e.notice("[chodo] Danh sách bạn bè và kẻ thù đang trống — chưa gửi được tin nhắn rao. (Bạn cần kết bạn hoặc thêm kẻ thù giữa 2 acc trước khi chạy chodo)");
            return;
        }

        e.notice("[chodo] Tìm thấy " + targets.size() + " người trong DS bạn bè/kẻ thù: " + String.join(", ", targets));
        chodoOfferedIds.addAll(offers.keySet());
        for (Map.Entry<Integer, String> entry : offers.entrySet()) {
            int itemId = entry.getKey();
            String msg = "bán đồ dcs id" + itemId + " quan tâm ib";
            for (String target : targets) {
                if (!chodoActive || e.closed) return;
                sendPrivateMessage(target, msg);
                e.notice("[chodo] Đã gửi tới [" + target + "]: \"" + msg + "\"");
                if (chodoPmDelayMs > 0) Thread.sleep(chodoPmDelayMs);
            }
        }
        e.notice("[chodo] Đã nhắn xong toàn bộ DS bạn bè/kẻ thù -> Đang chờ tin nhắn mua 't cần mua đồ dcs id<id> giao dịch tại <map>-<khu>-<x>:<y>'...");
    }

    private void startChodoSenderTravel(String buyerName, int slot, Object item, int reqId,
                                        int mapId, int zoneId, int tx, int ty) {
        isSender = true;
        partnerName = buyerName;
        partnerCharId = findCharIdInZone(buyerName);
        activeOfferItem = item;
        activeOfferSlot = slot;
        chodoTargetItemId = reqId;
        chodoPendingLockWaitPartner = true;
        rendezvousMap = mapId;
        rendezvousZone = zoneId;
        rendezvousX = tx;
        rendezvousY = ty;
        state = State.SENDER_TRAVEL_TO_BUYER;
        stateStartedAt = System.currentTimeMillis();

        saveAndPauseAuto("di chuyển tới Map " + mapId + " Khu " + zoneId + " (" + tx + "," + ty + ") giao dịch với " + buyerName);
        e.notice(String.format("[chodo] Nhận IB mua id%d từ %s -> Chạy tới Map %d Khu %d (%d:%d)...",
            reqId, buyerName, mapId, zoneId, tx, ty));

        Thread t = new Thread(e.group(), () -> {
            try {
                for (int attempt = 1; attempt <= 2 && !e.closed && state == State.SENDER_TRAVEL_TO_BUYER; attempt++) {
                    if (e.currentMapIdDirect() == mapId) break;
                    e.notice("[chodo] Đang chạy gm" + mapId + " (lượt " + attempt + "/2)...");
                    try { e.legacyCommand("gm" + mapId); } catch (Throwable ignored) {}
                    e.waitForLocation(mapId, -1);
                }
                if (e.closed || state != State.SENDER_TRAVEL_TO_BUYER) return;
                if (e.currentMapIdDirect() != mapId) {
                    cancelActiveTrade("Không thể gm tới Map " + mapId);
                    return;
                }
                if (e.currentZoneDirect() != zoneId) {
                    e.notice("[chodo] Đã tới Map " + mapId + " -> Chuyển sang Khu " + zoneId + "...");
                    boolean switched = e.switchZoneWithRetry(mapId, zoneId, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs,
                        () -> !e.closed && state == State.SENDER_TRAVEL_TO_BUYER);
                    if (!switched && e.currentZoneDirect() != zoneId) {
                        cancelActiveTrade("Không chuyển được vào Khu " + zoneId + " tại Map " + mapId);
                        return;
                    }
                }
                if (e.closed || state != State.SENDER_TRAVEL_TO_BUYER) return;
                if (chodoFriendWaitMs > 0) Thread.sleep(Math.min(600L, chodoFriendWaitMs));
                movePlayerTo(tx, ty);
                synchronized (tradeLock) {
                    if (state != State.SENDER_TRAVEL_TO_BUYER) return;
                    state = State.SENDER_WAIT_PARTNER_ARRIVE;
                    stateStartedAt = System.currentTimeMillis();
                }
                e.notice(String.format("[chodo] Đã tới Map %d Khu %d tọa độ (%d,%d) -> Tìm '%s' và mời giao dịch...",
                    mapId, zoneId, tx, ty, buyerName));
            } catch (InterruptedException ignored) {
            } catch (Throwable err) {
                if (!e.closed && state == State.SENDER_TRAVEL_TO_BUYER) {
                    cancelActiveTrade("Lỗi khi đi tới chỗ " + buyerName + ": " + err.getMessage());
                }
            }
        }, "pbe-chodo-travel");
        t.setDaemon(true);
        t.setContextClassLoader(e.loader());
        chodoWorker = t;
        t.start();
    }
}
