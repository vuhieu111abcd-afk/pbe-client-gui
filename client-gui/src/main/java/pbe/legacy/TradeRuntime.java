package pbe.legacy;

import pbe.Protocol;
import java.io.*;
import java.lang.reflect.Array;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;
import javax.microedition.lcdui.*;

/**
 * Tự động cho/nhận trang bị dư đủ dòng (4 dòng thường + 2 dòng kích ẩn, không khóa)
 * qua danh sách Bạn bè & Thù địch đang online (Menu 18).
 */
public final class TradeRuntime {
    public enum State {
        IDLE,
        COLLECTING_REPLIES,
        SENDER_TRAVEL_TO_BUYER,
        SENDER_WAIT_PARTNER_ARRIVE,
        SENDER_WAIT_TRADE_OPEN,
        WAIT_PARTNER_LOCK_FIRST,
        SENDER_WAIT_NEXT_COORDS,
        RECEIVER_WAIT_INVITE,
        RECEIVER_WAIT_TRADE_OPEN,
        WAIT_BOTH_LOCKED,
        WAIT_5S_BEFORE_CONFIRM,
        WAIT_TRADE_COMPLETE,
        RETURNING_TO_FARM
    }

    public record OfferInfo(int id, int kind, int level, int gender, int sys, String name) {}

    private record TemplateMeta(int id, int kind, int level, int gender, int sys, String name) {}

    private static final class PendingWinner {
        final String winnerName;
        final int itemId;
        final Object itemRef;
        final long chosenAt;
        volatile long lastNotifyAt;
        volatile int notifyCount;

        PendingWinner(String winnerName, int itemId, Object itemRef, long chosenAt) {
            this.winnerName = winnerName;
            this.itemId = itemId;
            this.itemRef = itemRef;
            this.chosenAt = chosenAt;
            this.lastNotifyAt = chosenAt;
            this.notifyCount = 1;
        }
    }

    private record QueuedTradeJob(String partnerName, int itemId, Object itemRef, int mapId, int zoneId, int x, int y, long enqueuedAt) {}

    private record WantedRequest(String senderName, OfferInfo offer, long sentAt) {}

    private static final class ActiveOffer {
        final int itemId;
        final Object itemRef;
        final Set<String> sentTo = ConcurrentHashMap.newKeySet();
        final Set<String> needers = ConcurrentHashMap.newKeySet();
        final long sentAt;
        volatile long firstNeedAt;
        volatile long collectDeadline;

        ActiveOffer(int itemId, Object itemRef, Collection<String> targets, long sentAt, long collectDeadline) {
            this.itemId = itemId;
            this.itemRef = itemRef;
            this.sentTo.addAll(targets);
            this.sentAt = sentAt;
            this.collectDeadline = collectDeadline;
        }
    }

    private static final String RECORD = "TradeSettings";
    private static final Map<Integer, TemplateMeta> KNOWN_TEMPLATES = new ConcurrentHashMap<>();

    private static final Pattern OFFER_ID_PATTERN = Pattern.compile("\\((\\d+)\\)");
    private static final Pattern CHODO_OFFER_PATTERN = Pattern.compile(
        "(?i)(?:b[aá]n|cho)\\s*(?:đ[oồ]|do).*?\\bid\\s*\\(?\\s*(\\d+)\\s*\\)?"
    );
    private static final Pattern I_NEED_PATTERN = Pattern.compile(
        "(?i)\\bi\\s*need\\s*(?:id\\s*\\(?\\s*(\\d+)\\s*\\)?|(\\d+))"
    );
    private static final Pattern CONGRATS_PATTERN = Pattern.compile(
        "(?i)xin\\s*ch[uú]c\\s*m[uừ]ng(?:\\s*id\\s*\\(?\\s*(\\d+)\\s*\\)?)?"
    );
    private static final Pattern GOOD_LUCK_PATTERN = Pattern.compile("(?i)^good\\s*luck\\b");
    private static final Pattern KOJIN_FALLBACK_PATTERN = Pattern.compile(
        "(?i)(?:kojin|10\\s*-\\s*20).*?\\bid\\s*\\(?\\s*(\\d+)\\s*\\)?"
    );
    private static final Pattern CHODO_BUY_PATTERN = Pattern.compile(
        "(?i)(?:c[aầ]n\\s*mua.*?)?\\bid\\s*\\(?\\s*(\\d+)\\s*\\)?[^\\d]{0,40}?(\\d+)\\s*[-\\s]+(\\d+)\\s*[-\\s]+(\\d+)\\s*[:,]\\s*(\\d+)"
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
    private volatile int chodoTargetItemId = -1;
    private volatile int activeReceiverItemId = -1;
    private volatile int rendezvousMap = -1;
    private volatile int rendezvousZone = -1;
    private volatile int rendezvousX = -1;
    private volatile int rendezvousY = -1;
    private volatile long stateStartedAt;
    private volatile long bothLockedAt;
    private volatile boolean kojinFallbackTried;
    private volatile boolean receiverTravelingToKojin;

    // Configurable timings (overridden in unit tests)
    private volatile long collectWindowMs = 10_000L;
    private volatile long lockWaitMs = 5050L;
    private volatile long tradeTimeoutMs = 120_000L;
    private volatile long receiverWaitInviteTimeoutMs = 180_000L;
    private volatile long partnerArriveTimeoutMs = 180_000L;
    private volatile long kojinArriveTimeoutMs = 180_000L;
    private volatile long winnerCoordTimeoutMs = 300_000L;
    private volatile long nextWinnerWaitMs = 30_000L;
    private volatile long unwantedReofferCooldownMs = 1L * 60L * 60L * 1000L;
    private volatile long reofferAfterCancelDelayMs = 2_000L;
    private volatile long friendRefreshIntervalMs = 20_000L;
    private volatile long chodoInspectWaitMs = 3500L;
    private volatile long chodoFriendWaitMs = 1500L;
    private volatile long chodoPmDelayMs = 1500L;

    // Saved farming auto state (Level 2 savedActive / Level 1 savedFarm)
    private volatile boolean pausedAutoForTrade;
    private volatile int savedFarmMap = -1;
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";

    // Sender & Receiver multi-item tracking
    private final Map<Integer, ActiveOffer> activeOffers = new ConcurrentHashMap<>();
    private final Map<Integer, PendingWinner> pendingWinners = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<QueuedTradeJob> pendingSellerQueue = new ConcurrentLinkedQueue<>();
    private final Map<Object, Long> itemOfferNotBefore = new IdentityHashMap<>();
    private final Map<String, Long> offlinePmUntil = new ConcurrentHashMap<>();
    private final Map<String, Long> notFriendPmUntil = new ConcurrentHashMap<>();
    private final Object itemCooldownLock = new Object();
    private final Map<Integer, WantedRequest> wantedRequests = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Integer> pendingReceiverWins = new ConcurrentLinkedQueue<>();
    private volatile Object[] stagedPartnerItems;
    private volatile Object[] lastCooldownPruneBag;
    private volatile String lastBroadcastPmTarget = "";
    private volatile long lastBroadcastPmAt;

    // Friend/Enemy refresh & online tracking
    private volatile long lastFriendRefreshRequestedAt;
    private volatile long lastScanAt;
    private volatile long nextAutoInspectAt;
    private volatile long lastCachePruneAt;

    // Background ticker & worker threads
    private final AtomicBoolean inTick = new AtomicBoolean();
    private volatile java.util.concurrent.ScheduledFuture<?> tradeTicker;
    private volatile Thread activeWorker;
    private volatile Thread broadcastThread;

    // Manual chodo / nhando test mode flags
    private volatile boolean chodoActive;
    private volatile boolean chodoSellerActive;
    private volatile boolean chodoAllowAny;
    private volatile boolean chodoPendingLockWaitPartner;
    private final Set<Integer> chodoOfferedIds = ConcurrentHashMap.newKeySet();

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
        if (enabled) {
            giveEnabled = true;
            receiveEnabled = true;
        }
    }

    public boolean enabled() { return enabled; }
    public boolean giveEnabled() { return enabled && giveEnabled; }
    public boolean receiveEnabled() { return enabled && receiveEnabled; }
    public State state() { return state; }
    public String partnerName() { return partnerName; }
    public boolean chodoActive() { return chodoActive; }
    public int queuedTradesCount() { return pendingSellerQueue.size(); }

    public void setTimingsForTest(long collectMs, long lockMs, long timeoutMs) {
        this.collectWindowMs = Math.max(0L, collectMs);
        this.lockWaitMs = Math.max(0L, lockMs);
        this.tradeTimeoutMs = Math.max(1000L, timeoutMs);
        this.partnerArriveTimeoutMs = Math.max(1000L, timeoutMs);
        this.kojinArriveTimeoutMs = Math.max(1000L, timeoutMs);
        this.chodoFriendWaitMs = 0L;
        this.chodoPmDelayMs = 0L;
        this.reofferAfterCancelDelayMs = 0L;
    }

    public void setReceiverWaitTimeoutForTest(long waitMs) {
        this.receiverWaitInviteTimeoutMs = Math.max(100L, waitMs);
    }

    public void setWinnerCoordTimeoutForTest(long coordMs, long nextWaitMs) {
        this.winnerCoordTimeoutMs = Math.max(100L, coordMs);
        this.nextWinnerWaitMs = Math.max(0L, nextWaitMs);
    }

    public void setChodoTimingsForTest(long inspectWaitMs, long friendWaitMs, long pmDelayMs) {
        this.chodoInspectWaitMs = Math.max(0L, inspectWaitMs);
        this.chodoFriendWaitMs = Math.max(0L, friendWaitMs);
        this.chodoPmDelayMs = Math.max(0L, pmDelayMs);
    }

    public void setUnwantedCooldownForTest(long cooldownMs) {
        this.unwantedReofferCooldownMs = Math.max(0L, cooldownMs);
    }

    public boolean isTrading() {
        return state != State.IDLE && state != State.COLLECTING_REPLIES;
    }

    public boolean isPausingAuto() {
        if (!enabled) return false;
        if (pausedAutoForTrade || isTrading()) {
            if (!e.closed) ensureBackgroundTicker();
            return true;
        }
        return false;
    }

    void onOnline() {
        if (enabled && !e.closed) {
            ensureBackgroundTicker();
        }
    }

    private void ensureBackgroundTicker() {
        if (!e.isOnline() || !enabled || e.closed) return;
        var cur = tradeTicker;
        if (cur != null && !cur.isDone()) return;
        synchronized (this) {
            if (!e.isOnline() || !enabled || e.closed) return;
            if (tradeTicker != null && !tradeTicker.isDone()) return;
            scheduleTradeTick(25L);
        }
    }

    private void scheduleTradeTick(long delayMs) {
        if (e.closed || !enabled || !e.isOnline()) return;
        tradeTicker = e.scheduleTick(() -> {
            if (e.closed || !enabled || !e.isOnline()) return;
            try {
                tick();
            } catch (Throwable ignored) {}
            if (!e.closed && enabled && e.isOnline()) {
                long sleepMs = (pausedAutoForTrade || isTrading() || !activeOffers.isEmpty()) ? 150L : 400L;
                synchronized (this) {
                    if (!e.closed && enabled && e.isOnline()) {
                        scheduleTradeTick(sleepMs);
                    }
                }
            }
        }, delayMs);
    }

    void close() {
        var t = tradeTicker;
        if (t != null) t.cancel(false);
        tradeTicker = null;
        Thread w = activeWorker;
        if (w != null) w.interrupt();
        Thread b = broadcastThread;
        if (b != null) b.interrupt();
        clearTradeQueues();
        stagedPartnerItems = null;
        activeOfferItem = null;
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

    public void configure(boolean on) throws Exception {
        configure(on, on, on);
    }

    public void configure(boolean on, boolean give, boolean receive) throws Exception {
        boolean active = on && (give || receive);
        this.enabled = active;
        this.giveEnabled = active;
        this.receiveEnabled = active;
        if (!this.enabled) {
            cancelActiveTrade("Đã tắt Menu Giao dịch");
            clearTradeQueues();
            var t = tradeTicker;
            if (t != null) t.cancel(false);
            tradeTicker = null;
        } else {
            ensureBackgroundTicker();
        }
        saveSettings();
        e.notice(this.enabled
            ? "Giao dịch (Menu 18): ĐÃ BẬT — luôn lắng nghe cho/nhận đồ Bạn bè & Thù địch"
            : "Giao dịch (Menu 18): ĐÃ TẮT");
    }

    public void settings() {
        Form f = new Form("Giao dịch · Chia sẻ trang bị");
        ChoiceGroup modes = new ChoiceGroup("Chế độ hoạt động", 2, new String[]{
            "Bật tự động cho/nhận đồ (Bạn bè & Thù địch)"
        }, null);
        modes.setSelectedIndex(0, enabled);
        f.append(modes);

        f.append("Quy trình tự động (bật 1 nút — chạy nền & an toàn):\n"
            + "1. Khi có đồ đủ option 1 (>= 4 dòng) + option 2 (>= 2 dòng kích ẩn, không tính kích cấp độ), không khóa và mình không dùng (KHÔNG ở Hang động), bot nhắn 1 lần cho Bạn bè/Thù địch thực sự online: \"bán đồ dcs id<id> quan tâm ib\" và giữ trạng thái chờ phản hồi tối đa 1 tiếng (không tự hủy kèo sau 20s; món mới nhặt được rao ngay).\n"
            + "2. Người thiếu/đồ chưa đủ chỉ số tự động trả lời \"i need id<id>\" (vẫn auto bình thường).\n"
            + "3. Sau khi có người đầu tiên nhắn cần, bot gom thêm vài giây rồi chọn ngẫu nhiên 1 người nhắn \"xin chúc mừng id<id>\", các người còn lại nhận \"good luck\" và tiếp tục auto.\n"
            + "4. Người trúng dừng auto chạy ra Cột khu (NPC 13) gửi tọa độ và chờ tối đa 3–5 phút. Nếu nhiều món cùng lúc, người cho giao dịch lần lượt từng người (hoặc hẹn về Làng Kojin Map 10 Khu 20 nếu không sang map được). Nếu không thấy đối tác sẽ tự hủy và rao lại món đồ.");

        Command save = new Command("Lưu", 4, 0), back = new Command("Quay lại", 2, 0);
        f.addCommand(save);
        f.addCommand(back);
        f.setCommandListener((c, d) -> {
            try {
                if (c == save) {
                    boolean on = modes.isSelected(0);
                    configure(on);
                }
                e.rootMenu();
            } catch (Exception ex) {
                throw new IllegalArgumentException(ex.getMessage(), ex);
            }
        });
        e.display(f);
    }

    private void clearTradeQueues() {
        Thread b = broadcastThread;
        if (b != null && b.isAlive()) b.interrupt();
        activeOffers.clear();
        pendingWinners.clear();
        pendingSellerQueue.clear();
        synchronized (itemCooldownLock) {
            itemOfferNotBefore.clear();
        }
        offlinePmUntil.clear();
        notFriendPmUntil.clear();
        lastBroadcastPmTarget = "";
        lastBroadcastPmAt = 0L;
        lastCooldownPruneBag = null;
        wantedRequests.clear();
        pendingReceiverWins.clear();
        chodoOfferedIds.clear();
    }

    private void setItemCooldown(Object item, long untilMs) {
        if (item == null) return;
        synchronized (itemCooldownLock) {
            itemOfferNotBefore.put(item, untilMs);
        }
    }

    private void removeItemCooldown(Object item) {
        if (item == null) return;
        synchronized (itemCooldownLock) {
            itemOfferNotBefore.remove(item);
        }
    }

    private boolean isItemOnCooldown(Object item, long now) {
        if (item == null) return false;
        synchronized (itemCooldownLock) {
            Long until = itemOfferNotBefore.get(item);
            if (until == null) return false;
            if (now >= until) {
                itemOfferNotBefore.remove(item);
                return false;
            }
            return true;
        }
    }

    private void pruneStaleItemCooldowns(Object[] bag, long now) {
        synchronized (itemCooldownLock) {
            boolean bagReloaded = (lastCooldownPruneBag != null && bag != null && bag != lastCooldownPruneBag);
            Map<Object, Long> reboundEntries = new IdentityHashMap<>();
            Iterator<Map.Entry<Object, Long>> it = itemOfferNotBefore.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Object, Long> en = it.next();
                if (now >= en.getValue()) {
                    it.remove();
                    continue;
                }
                if (bag != null && bag.length > 0 && en.getKey() != activeOfferItem) {
                    boolean inBag = false;
                    for (Object b : bag) {
                        if (b == en.getKey()) {
                            inBag = true;
                            break;
                        }
                    }
                    if (!inBag) {
                        Object replacement = bagReloaded ? findReboundBagItem(en.getKey(), bag, reboundEntries) : null;
                        it.remove();
                        if (replacement != null) {
                            reboundEntries.put(replacement, en.getValue());
                        }
                    }
                }
            }
            if (!reboundEntries.isEmpty()) {
                itemOfferNotBefore.putAll(reboundEntries);
            }
            lastCooldownPruneBag = bag;
        }
    }

    private Object findReboundBagItem(Object oldRef, Object[] bag, Map<Object, Long> reboundEntries) {
        if (oldRef == null || bag == null) return null;
        try {
            if (template(oldRef) == null) return null;
            int oldId = id(oldRef);
            int oldKind = kind(oldRef);
            int oldUpg = number(oldRef, "aS", "f");
            for (Object b : bag) {
                if (b == null || template(b) == null || itemOfferNotBefore.containsKey(b) || reboundEntries.containsKey(b)) {
                    continue;
                }
                if (id(b) == oldId && kind(b) == oldKind && number(b, "aS", "f") == oldUpg) {
                    return b;
                }
            }
        } catch (Throwable ignored) {}
        return null;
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

    // --- Gear Compatibility & Surplus/Need Detection ---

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
     * Nếu trả về false cho một món đồ 4+2 không khóa trong túi -> đó là đồ dư để đem cho.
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
        if (flag(item, "aS", "a")) return false; // Phải không khóa
        if (!flag(item, "aS", "c") || !gear.hasSufficientOptions(item)) return false;
        registerTemplateMeta(item);
        return !needsItemInBag(me, item);
    }

    /**
     * Kiểm tra phía người nhận (Receiver): món này mình chưa có trên người hoặc món trên người chưa đủ chỉ số (hoặc cấp thấp hơn).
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
                if (chodoAllowAny) {
                    return new OfferInfo(itemId, -1, 1, 2, 0, "Trang bị (" + itemId + ")");
                }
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
            if (chodoAllowAny) {
                return new OfferInfo(itemId, -1, 1, 2, 0, "Trang bị (" + itemId + ")");
            }
        }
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

    /** Returns true when a private message matches the Menu 18 auto-trade handshake. */
    public static boolean isTradeProtocolMessage(String message) {
        if (message == null) return false;
        String trimmed = message.trim();
        if (trimmed.isEmpty()) return false;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (CHODO_OFFER_PATTERN.matcher(trimmed).find()
                || I_NEED_PATTERN.matcher(trimmed).find()
                || CONGRATS_PATTERN.matcher(trimmed).find()
                || GOOD_LUCK_PATTERN.matcher(trimmed).find()
                || KOJIN_FALLBACK_PATTERN.matcher(trimmed).find()
                || CHODO_BUY_PATTERN.matcher(trimmed).find()
                || COORD_PATTERN.matcher(trimmed).find()
                || lower.contains("hiện tại không online")) {
            return true;
        }
        return (lower.startsWith("mình có ") || lower.startsWith("minh co ")
                || lower.startsWith("t có ") || lower.startsWith("t co "))
            && OFFER_ID_PATTERN.matcher(trimmed).find();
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

    // --- Zone, Online Friend & Enemy Lookup ---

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

    /**
     * Thu thập danh sách Bạn bè (bP.f) và Thù địch (bP.i) THỰC SỰ ONLINE (chỉ aR.a == 3 theo client bP).
     */
    @SuppressWarnings("unchecked")
    public List<String> collectOnlineFriendsAndEnemies() {
        Set<String> result = new LinkedHashSet<>();
        long now = System.currentTimeMillis();
        offlinePmUntil.entrySet().removeIf(en -> now >= en.getValue());
        notFriendPmUntil.entrySet().removeIf(en -> now >= en.getValue());
        try {
            Object me = player();
            String myName = me != null ? Objects.toString(get(me, "aL", "a", String.class), "").trim() : "";
            for (String fieldName : new String[]{"f", "i"}) {
                Vector<Object> vec = (Vector<Object>) get(null, "bP", fieldName, e.type("cv"));
                if (vec == null) continue;
                for (Object entry : vec.toArray()) {
                    if (entry == null) continue;
                    String n = Objects.toString(get(entry, "aR", "a", String.class), "").trim();
                    byte status = (Byte) get(entry, "aR", "a", byte.class);
                    String key = n.toLowerCase(Locale.ROOT);
                    if (!n.isEmpty() && !n.equalsIgnoreCase(myName) && status == 3
                            && !offlinePmUntil.containsKey(key)
                            && !notFriendPmUntil.containsKey(key)) {
                        result.add(n);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return List.copyOf(result);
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

    // --- Cave & Busy Exclusion Gates ---

    private boolean isCaveBlocked(int curMap) {
        if (e.cave() != null && (e.cave().isRunning() || e.cave().shouldResumeOnReconnect())) {
            return true;
        }
        return CaveRuntime.isCaveMapId(curMap);
    }

    private boolean isBusyOtherWork(Object me) {
        try {
            int curMap = (Short) get(null, "cG", "a", short.class);
            if (isCaveBlocked(curMap)) return true;
            if (e.dailyQuest() != null && (e.dailyQuest().isRunning()
                    || e.dailyQuest().isInProgress()
                    || e.dailyQuest().pendingReturnToFarm())) return true;
            if (e.gear() != null && (e.gear().isBusyWithVillage() || e.gear().isPausingAuto())) return true;
            if (e.isPkNegativeActive()) return true;
            if (me != null) {
                boolean dead = (Boolean) e.call(null, "c", "a", boolean.class, new Class<?>[]{e.type("aL")}, me);
                if (dead || number(me, "aL", "q") <= 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Yields travel, wait, and farm-return states when DailyQuest takes over or finishes. */
    public void yieldToDailyQuest() {
        synchronized (tradeLock) {
            boolean windowOpen = false;
            try { windowOpen = flag(null, "bP", "h"); } catch (Throwable ignored) {}
            boolean inActiveWindow = windowOpen && (state == State.SENDER_WAIT_TRADE_OPEN
                    || state == State.WAIT_PARTNER_LOCK_FIRST
                    || state == State.RECEIVER_WAIT_TRADE_OPEN
                    || state == State.WAIT_BOTH_LOCKED
                    || state == State.WAIT_5S_BEFORE_CONFIRM
                    || state == State.WAIT_TRADE_COMPLETE);
            if (!inActiveWindow && (state == State.RETURNING_TO_FARM
                    || state == State.SENDER_TRAVEL_TO_BUYER
                    || state == State.SENDER_WAIT_PARTNER_ARRIVE
                    || state == State.SENDER_WAIT_NEXT_COORDS
                    || state == State.RECEIVER_WAIT_INVITE
                    || state == State.SENDER_WAIT_TRADE_OPEN
                    || state == State.RECEIVER_WAIT_TRADE_OPEN
                    || state == State.COLLECTING_REPLIES)) {
                state = State.IDLE;
                resetCurrentTradeFields();
            }
            if (!inActiveWindow) {
                pendingSellerQueue.clear();
                pendingReceiverWins.clear();
                pendingWinners.clear();
                activeOffers.clear();
            }
            pausedAutoForTrade = false;
            clearSavedFarm();
        }
    }

    // --- Pause & Resume Farming Auto (2-Layer savedActive) ---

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
                String cmd;
                if (isAuto50) {
                    cmd = "auto50 on";
                } else {
                    String activeCmd = e.autoTaskCommand();
                    if (activeCmd != null && !activeCmd.isEmpty()) cmd = activeCmd;
                    else if (task != null) cmd = "ts";
                    else if (!e.savedActiveCommand().isEmpty() && (e.dailyQuest() != null && e.dailyQuest().isInProgress())) {
                        cmd = e.savedActiveCommand();
                    } else {
                        cmd = "";
                    }
                }
                int targetMap = curMap;
                int targetZone = curZone;
                if (!cmd.isEmpty() && (targetMap < 0 || e.isVillage(targetMap) || CaveRuntime.isCaveMapId(targetMap))) {
                    int activeMap = e.savedActiveMap();
                    if (activeMap >= 0 && !e.isVillage(activeMap) && !CaveRuntime.isCaveMapId(activeMap)) {
                        targetMap = activeMap;
                        targetZone = e.savedActiveZone() >= 0 ? e.savedActiveZone() : 20;
                    }
                } else if (task != null && targetMap >= 0) {
                    try {
                        int taskMap = (Integer) get(task, "c", "a", int.class);
                        int taskZone = (Integer) get(task, "c", "b", int.class);
                        if (taskMap == targetMap && taskZone >= 0) targetZone = taskZone;
                    } catch (Throwable ignored) {}
                }
                targetZone = e.preferredZoneForMap(targetMap, targetZone);
                savedFarmMap = targetMap;
                savedFarmZone = targetZone >= 0 ? targetZone : 20;
                savedFarmCommand = cmd;
                if (savedFarmMap >= 0 && savedFarmZone >= 0 && !savedFarmCommand.isEmpty() && !e.isVillage(savedFarmMap)) {
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                    e.resumeAutoTask(savedFarmCommand);
                }
            }
            pausedAutoForTrade = true;
            if (isAuto50) {
                try { e.auto50().stop(); } catch (Throwable ignored) {}
            }
            try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "p"); } catch (Throwable ignored) {}
            try { e.set(null, "A", "a", e.type("c"), null); } catch (Throwable ignored) {}
            ensureBackgroundTicker();
            e.notice("[Giao dịch] Tạm dừng auto tại Map " + savedFarmMap + " Khu " + savedFarmZone + " để " + reason);
        } catch (Throwable ignored) {}
    }

    private void resetCurrentTradeFields() {
        isSender = false;
        partnerName = "";
        partnerCharId = -1;
        activeOfferItem = null;
        activeOfferSlot = -1;
        chodoPendingLockWaitPartner = false;
        chodoTargetItemId = -1;
        activeReceiverItemId = -1;
        kojinFallbackTried = false;
        receiverTravelingToKojin = false;
        stagedPartnerItems = null;
        bothLockedAt = 0L;
    }

    private void finishTradeStep(boolean allowQueue) {
        boolean wasSender = isSender;
        resetCurrentTradeFields();

        if (allowQueue) {
            if (!wasSender) {
                Integer nextWinId = pendingReceiverWins.poll();
                if (nextWinId != null) {
                    activeReceiverItemId = nextWinId;
                    isSender = false;
                    state = State.RECEIVER_WAIT_INVITE;
                    stateStartedAt = System.currentTimeMillis();
                    e.notice("[Giao dịch] Tiếp tục đứng ở điểm hẹn chờ mời giao dịch món id" + nextWinId + "...");
                    return;
                }
            }

            if (tryStartNextQueuedJob()) {
                return;
            }

            if (wasSender && hasFreshPendingWinner(System.currentTimeMillis())) {
                state = State.SENDER_WAIT_NEXT_COORDS;
                stateStartedAt = System.currentTimeMillis();
                e.notice("[Giao dịch] Đã xong lượt -> Chờ người trúng kế tiếp gửi tọa độ...");
                return;
            }
        }

        returnToSavedFarm();
    }

    private boolean hasFreshPendingWinner(long now) {
        Iterator<Map.Entry<Integer, PendingWinner>> it = pendingWinners.entrySet().iterator();
        boolean hasFresh = false;
        while (it.hasNext()) {
            PendingWinner pw = it.next().getValue();
            if (now - pw.chosenAt > winnerCoordTimeoutMs) {
                it.remove();
                if (winnerCoordTimeoutMs >= 60_000L) {
                    e.notice("[Giao dịch] Hết thời gian chờ tọa độ từ " + pw.winnerName + " (id" + pw.itemId + ")");
                }
            } else {
                hasFresh = true;
                if (winnerCoordTimeoutMs >= 60_000L && pw.notifyCount < 3 && now - pw.lastNotifyAt >= 20_000L) {
                    pw.notifyCount++;
                    pw.lastNotifyAt = now;
                    try {
                        sendPrivateMessage(pw.winnerName, "xin chúc mừng id" + pw.itemId);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return hasFresh;
    }

    private boolean tryStartNextQueuedJob() {
        try {
            Object me = player();
            if (me == null) return false;
            int curMap = (Short) get(null, "cG", "a", short.class);
            if (isCaveBlocked(curMap)) {
                pendingSellerQueue.clear();
                return false;
            }
            while (!pendingSellerQueue.isEmpty()) {
                QueuedTradeJob job = pendingSellerQueue.poll();
                if (job == null) continue;
                if (System.currentTimeMillis() - job.enqueuedAt > receiverWaitInviteTimeoutMs) {
                    e.notice("[Giao dịch] Bỏ qua lượt chờ id" + job.itemId + " với " + job.partnerName + " vì đã quá 3 phút.");
                    removeItemCooldown(job.itemRef);
                    continue;
                }
                int slot = resolveBagSlotForTrade(me, job.itemId, job.itemRef);
                if (slot < 0) {
                    e.notice("[Giao dịch] Món id" + job.itemId + " không còn không khóa trong túi để giao dịch tiếp với " + job.partnerName);
                    continue;
                }
                Object[] bag = items(me, "a");
                startSenderTravelToBuyer(job.partnerName, slot, bag[slot], job.itemId, job.mapId, job.zoneId, job.x, job.y);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void clearSavedFarm() {
        savedFarmCommand = "";
        savedFarmMap = -1;
        savedFarmZone = -1;
    }

    private void returnToSavedFarm() {
        state = State.IDLE;
        if (!pausedAutoForTrade) {
            return;
        }
        String cmd = savedFarmCommand;
        int targetMap = savedFarmMap;
        int targetZone = savedFarmZone;
        if ((targetMap < 0 || e.isVillage(targetMap) || CaveRuntime.isCaveMapId(targetMap))
                && e.savedActiveMap() >= 0 && !e.isVillage(e.savedActiveMap()) && !CaveRuntime.isCaveMapId(e.savedActiveMap())) {
            targetMap = e.savedActiveMap();
            targetZone = e.savedActiveZone();
        }
        if (cmd == null || cmd.isEmpty()) {
            cmd = e.savedActiveCommand();
        }

        if (cmd == null || cmd.isEmpty()) {
            clearSavedFarm();
            pausedAutoForTrade = false;
            return;
        }

        final String resumeCmd = cmd;
        final int finalMap = targetMap;
        final int finalZone = targetZone;
        try {
            int curMap = (Short) get(null, "cG", "a", short.class);
            int curZone = (Byte) get(null, "cG", "b", byte.class);
            if (!e.isOnline() || finalMap < 0 || (curMap == finalMap && (finalZone < 0 || curZone == finalZone))) {
                clearSavedFarm();
                pausedAutoForTrade = false;
                if (!e.isOnline() && finalZone >= 0 && curMap == finalMap && curZone != finalZone) {
                    try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "k" + finalZone); } catch (Throwable ignored) {}
                }
                startFarmAutoNow(resumeCmd, finalMap, finalZone, false);
                return;
            }

            state = State.RETURNING_TO_FARM;
            stateStartedAt = System.currentTimeMillis();
            Thread t = e.newThread("pbe-trade-return", () -> {
                try {
                    if (finalMap >= 0 && e.currentMapIdDirect() != finalMap) {
                        e.notice("[Giao dịch] Hoàn tất giao dịch -> Quay về Map " + finalMap + " Khu " + finalZone + "...");
                        travelToMap(finalMap, () -> !e.closed && state == State.RETURNING_TO_FARM);
                    }
                    if (e.closed || state != State.RETURNING_TO_FARM) return;
                    int effZone = finalZone;
                    if (finalZone >= 0 && e.currentMapIdDirect() == finalMap && e.currentZoneDirect() != finalZone) {
                        boolean switched = e.switchZoneWithRetry(finalMap, finalZone, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs,
                            () -> !e.closed && state == State.RETURNING_TO_FARM);
                        if (!switched) {
                            int actualZone = e.currentZoneDirect();
                            if (actualZone >= 0) effZone = actualZone;
                        }
                    }
                    if (e.closed || state != State.RETURNING_TO_FARM) return;
                    synchronized (tradeLock) {
                        clearSavedFarm();
                        pausedAutoForTrade = false;
                        state = State.IDLE;
                    }
                    if (!isCaveBlocked(e.currentMapIdDirect())) {
                        boolean fallbackApplied = finalZone >= 0 && effZone >= 0 && effZone != finalZone;
                        if (finalMap >= 0 && finalZone >= 0 && !e.isVillage(finalMap)) {
                            e.resumeLocation(finalMap, finalZone);
                        }
                        startFarmAutoNow(resumeCmd, finalMap, effZone, fallbackApplied);
                    }
                } catch (InterruptedException ignored) {
                } catch (Throwable ignored) {
                    synchronized (tradeLock) {
                        clearSavedFarm();
                        pausedAutoForTrade = false;
                        state = State.IDLE;
                    }
                }
            });
            activeWorker = t;
            t.start();
        } catch (Throwable ignored) {
            clearSavedFarm();
            pausedAutoForTrade = false;
            state = State.IDLE;
        }
    }

    private boolean travelToMap(int targetMap, java.util.function.BooleanSupplier keepRunning) throws InterruptedException {
        if (targetMap < 0) return false;
        if (e.currentMapIdDirect() == targetMap) return true;
        if (!e.isOnline()) {
            try { e.legacyCommand("gm" + targetMap); } catch (Throwable ignored) {}
            return e.currentMapIdDirect() == targetMap;
        }
        for (int attempt = 1; attempt <= 2 && !e.closed && keepRunning.getAsBoolean(); attempt++) {
            if (e.currentMapIdDirect() == targetMap) return true;
            try { e.legacyCommand("gm" + targetMap); } catch (Throwable ignored) {}
            long start = System.currentTimeMillis();
            boolean sawWalk = false;
            int lastMap = e.currentMapIdDirect();
            long deadline = start + 25_000L;
            while (!e.closed && keepRunning.getAsBoolean() && System.currentTimeMillis() < deadline) {
                if (e.isDead()) {
                    try { e.reviveIfDead(); } catch (Throwable ignored) {}
                }
                int curMap = e.currentMapIdDirect();
                if (curMap == targetMap) return true;
                if (curMap != lastMap) {
                    lastMap = curMap;
                    deadline = Math.max(deadline, System.currentTimeMillis() + 20_000L);
                }
                try {
                    int walkTarget = (Integer) get(null, "cG", "o", int.class);
                    if (walkTarget == targetMap) {
                        sawWalk = true;
                    } else if (sawWalk && walkTarget == -1) {
                        break;
                    } else if (!sawWalk && System.currentTimeMillis() - start >= 2_500L && curMap == lastMap) {
                        // Không khởi động được đường đi tới map đích
                        break;
                    }
                } catch (Throwable ignored) {}
                Thread.sleep(200L);
            }
            if (e.currentMapIdDirect() == targetMap) return true;
        }
        return e.currentMapIdDirect() == targetMap;
    }

    private boolean switchToZone(int targetMap, int targetZone, java.util.function.BooleanSupplier keepRunning) throws InterruptedException {
        if (targetZone < 0) return true;
        if (e.currentMapIdDirect() == targetMap && e.currentZoneDirect() == targetZone) return true;
        if (!e.isOnline()) {
            try { e.legacyCommand("k" + targetZone); } catch (Throwable ignored) {}
            return e.currentMapIdDirect() == targetMap && e.currentZoneDirect() == targetZone;
        }
        return e.switchZoneWithRetry(targetMap, targetZone, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs, keepRunning)
            || (e.currentMapIdDirect() == targetMap && e.currentZoneDirect() == targetZone);
    }

    private void startFarmAutoNow(String cmd, int targetMap, int targetZone, boolean fallbackApplied) {
        try {
            if ("auto50 on".equalsIgnoreCase(cmd) || "auto50".equalsIgnoreCase(cmd) || "as50".equalsIgnoreCase(cmd)) {
                e.startAuto50();
            } else {
                e.invokeLegacyAutoCommand(cmd, targetMap, targetZone, fallbackApplied);
            }
            int curMap = (Short) get(null, "cG", "a", short.class);
            int curZone = (Byte) get(null, "cG", "b", byte.class);
            e.notice("[Giao dịch] Đã bật lại auto (" + cmd + ") tại Map " + (targetMap >= 0 ? targetMap : curMap)
                + " Khu " + (targetZone >= 0 ? targetZone : curZone));
        } catch (Throwable ignored) {}
    }

    private void cancelActiveTrade(String reason) {
        cancelActiveTrade(reason, false);
    }

    private void cancelActiveTrade(String reason, boolean reofferItem) {
        int cancelledItemId = isSender ? chodoTargetItemId : -1;
        Object cancelledItem = isSender ? activeOfferItem : null;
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
        if (reofferItem && cancelledItemId >= 0) {
            scheduleItemReoffer(cancelledItemId, cancelledItem, reofferAfterCancelDelayMs);
        }
        if (reason != null && !reason.isEmpty()) {
            e.notice("[Giao dịch] Hủy phiên giao dịch: " + reason);
        }
        finishTradeStep(true);
    }

    private void scheduleItemReoffer(int itemId, Object itemRef, long delayMs) {
        if (itemId < 0) return;
        activeOffers.remove(itemId);
        pendingWinners.remove(itemId);
        if (itemRef == null) return;
        if (delayMs <= 0L) {
            removeItemCooldown(itemRef);
        } else {
            setItemCooldown(itemRef, System.currentTimeMillis() + delayMs);
        }
    }

    // --- Incoming Packet & Private Message Handlers ---

    boolean beforeReceive(Protocol.Packet packet) throws Exception {
        if (!enabled || packet == null) return true;
        int cmd = packet.command();

        if (cmd == 43 && packet.size() >= 4) {
            int inviterId = packet.reader().readInt();
            Object inviter = findCharByIdInZone(inviterId);
            String inviterName = inviter != null ? Objects.toString(get(inviter, "aL", "a", String.class), "").trim() : "";
            boolean expected = (state == State.RECEIVER_WAIT_INVITE)
                && (partnerCharId == inviterId
                    || inviter == null
                    || (!partnerName.isEmpty() && (inviterName.isEmpty() || partnerName.equalsIgnoreCase(inviterName))));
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

        if (cmd == 42) {
            lastScanAt = 0L; // Cho phép quét & rao ngay sau khi server trả chỉ số món đồ vừa nhặt
            return;
        }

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
                        e.notice("[Giao dịch] Khung giao dịch đã mở với " + partnerName + " -> Đang chờ " + partnerName + " bấm Khóa trước...");
                    }
                } else if (state == State.SENDER_WAIT_TRADE_OPEN || state == State.RECEIVER_WAIT_TRADE_OPEN || isTrading()) {
                    lockTradeItems();
                }
            }
            return;
        }

        if (cmd == 45) {
            synchronized (tradeLock) {
                if (state == State.WAIT_PARTNER_LOCK_FIRST) {
                    Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
                    int partnerLock = bp != null ? number(bp, "bP", "x") : 0;
                    if (partnerLock >= 1) {
                        e.notice("[Giao dịch] " + partnerName + " đã bấm Khóa -> Bỏ món id" + chodoTargetItemId + " vào ô và Khóa!");
                        lockTradeItems();
                        return;
                    }
                }
                checkBothLocked();
            }
            return;
        }

        if (cmd == 58) {
            onTradeCompleted();
            return;
        }

        if (cmd == 57) {
            if (isTrading()) {
                boolean shouldReoffer = isSender;
                int cid = chodoTargetItemId;
                Object cItem = activeOfferItem;
                if (shouldReoffer && cid >= 0) {
                    scheduleItemReoffer(cid, cItem, reofferAfterCancelDelayMs);
                }
                e.notice("[Giao dịch] Giao dịch đã đóng/hủy từ phía server");
                finishTradeStep(true);
            }
        }
    }

    void onServerNotice(String text) {
        if (!enabled || text == null || text.isBlank()) return;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = lastBroadcastPmTarget;
        long now = System.currentTimeMillis();
        if (target == null || target.isEmpty() || now - lastBroadcastPmAt > 2500L) return;
        String key = target.toLowerCase(Locale.ROOT);
        if (lower.contains("chưa kết bạn") || lower.contains("không thể gửi tin nhắn")) {
            notFriendPmUntil.put(key, now + Math.max(300_000L, unwantedReofferCooldownMs));
        } else if (lower.contains("hiện tại không online") || lower.contains("người chơi này không online")) {
            offlinePmUntil.put(key, now + 600_000L);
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
        if (from.equalsIgnoreCase(myName)) return;

        int curMap = (Short) get(null, "cG", "a", short.class);
        if (curMap >= 0 && isCaveBlocked(curMap)) {
            return; // Không xử lý cho/nhận đồ khi đang đi Hang động
        }

        if (text.toLowerCase(Locale.ROOT).contains("hiện tại không online")) {
            offlinePmUntil.put(from.toLowerCase(Locale.ROOT), System.currentTimeMillis() + 600_000L);
            return;
        }

        // 1. Sender nhận phản hồi "i need id<id>" từ bạn bè/thù địch cần đồ
        Matcher needMatcher = I_NEED_PATTERN.matcher(text);
        if (needMatcher.find()) {
            String g1 = needMatcher.group(1);
            String g2 = needMatcher.group(2);
            int reqId = Integer.parseInt(g1 != null ? g1 : g2);
            ActiveOffer offer = activeOffers.get(reqId);
            if (offer != null) {
                synchronized (offer) {
                    offer.needers.add(from);
                    if (offer.firstNeedAt == 0L) {
                        long now = System.currentTimeMillis();
                        offer.firstNeedAt = now;
                        offer.collectDeadline = Math.min(offer.collectDeadline, now + collectWindowMs);
                    }
                }
                e.notice("[Giao dịch] " + from + " cần món id" + reqId + " (đang gom: " + offer.needers.size() + " người)");
            } else if (pendingWinners.containsKey(reqId) || chodoTargetItemId == reqId) {
                sendPrivateMessage(from, "good luck");
            }
            return;
        }

        // 2. Receiver nhận tin "good luck" (không trúng) -> bỏ qua và tiếp tục auto bình thường
        if (GOOD_LUCK_PATTERN.matcher(text).find()) {
            wantedRequests.entrySet().removeIf(en -> en.getValue().senderName.equalsIgnoreCase(from));
            e.notice("[Giao dịch] Món đồ từ " + from + " đã được trao cho người khác (good luck) -> Tiếp tục auto.");
            return;
        }

        // 3. Receiver nhận tin "xin chúc mừng [id<id>]" -> Dừng auto, chạy về Cột khu, gửi tọa độ id<id> map-khu-x:y
        Matcher congratsMatcher = CONGRATS_PATTERN.matcher(text);
        if (congratsMatcher.find()) {
            handleWinnerNotification(me, curMap, from, congratsMatcher.group(1));
            return;
        }

        // 4. Receiver nhận báo hẹn về Làng Kojin (Map 10 Khu 20) khi người cho không sang được map của mình
        Matcher kojinMatcher = KOJIN_FALLBACK_PATTERN.matcher(text);
        if (kojinMatcher.find()) {
            int kItemId = Integer.parseInt(kojinMatcher.group(1));
            if (state == State.RECEIVER_WAIT_INVITE && !isSender && from.equalsIgnoreCase(partnerName)) {
                startReceiverTravelToKojin(from, kItemId);
            }
            return;
        }

        // 5. Sender nhận tọa độ "id<id> <map>-<khu>-<x>:<y>" -> Giao dịch ngay hoặc xếp hàng chờ lượt kế tiếp
        Matcher buyMatcher = CHODO_BUY_PATTERN.matcher(text);
        if (!isChodoOfferFormat(text) && buyMatcher.find()) {
            handleBuyerCoordinatesMessage(me, from, buyMatcher);
            return;
        }

        // 6. Receiver nghe tin rao đồ dư ("bán đồ dcs id<id> quan tâm ib" hoặc "Mình có ... (<id>)")
        OfferInfo offer = parseOfferMessage(text);
        if (offer != null && receiveEnabled) {
            boolean chodoOffer = isChodoOfferFormat(text);
            if (isTrading()) {
                return;
            }
            boolean hasFreeSlot = e.gear() != null && e.gear().free(me) >= 1;
            boolean baseNeeds = needsOfferedItem(me, offer);
            boolean needs = baseNeeds || (chodoAllowAny && hasFreeSlot);
            if (!needs) {
                if (chodoOffer && chodoAllowAny && !hasFreeSlot) {
                    e.notice("[nhando any] Bỏ qua tin rao id" + offer.id + " từ " + from + ": hành trang đầy (cần >= 1 ô trống)");
                }
                return;
            }

            if (chodoActive && chodoOffer) {
                // Chế độ test 'nhando' / 'nhando any': trả lời thẳng tọa độ như luồng test
                pauseReceiverMoveColumnAndReplyCoords(me, from, offer.id, offer.name, !baseNeeds && chodoAllowAny);
            } else {
                // Luồng Menu 18 chính thức: nhắn 'i need id<id>' trước và vẫn tiếp tục auto bình thường!
                wantedRequests.put(offer.id, new WantedRequest(from, offer, System.currentTimeMillis()));
                String needMsg = "i need id" + offer.id;
                sendPrivateMessage(from, needMsg);
                e.notice("[Giao dịch] Thiếu " + offer.name + " -> Nhắn tới " + from + ": \"" + needMsg + "\" (vẫn giữ auto)");
            }
        }
    }

    private void handleWinnerNotification(Object me, int curMap, String from, String explicitIdStr) throws Exception {
        int wonId = -1;
        if (explicitIdStr != null) {
            try { wonId = Integer.parseInt(explicitIdStr); } catch (NumberFormatException ignored) {}
        }
        WantedRequest req = wonId >= 0 ? wantedRequests.remove(wonId) : null;
        if (req == null && wonId < 0) {
            WantedRequest latest = null;
            int latestId = -1;
            for (var en : wantedRequests.entrySet()) {
                if (en.getValue().senderName.equalsIgnoreCase(from)) {
                    if (latest == null || en.getValue().sentAt > latest.sentAt) {
                        latest = en.getValue();
                        latestId = en.getKey();
                    }
                }
            }
            if (latest != null) {
                wonId = latestId;
                req = wantedRequests.remove(latestId);
            }
        }
        if (wonId < 0) return;
        String itemName = req != null ? req.offer.name : ("Trang bị (" + wonId + ")");

        if (isTrading()) {
            if (!isSender && from.equalsIgnoreCase(partnerName) && state == State.RECEIVER_WAIT_INVITE) {
                pendingReceiverWins.offer(wonId);
                String reply = "id" + wonId + " " + curMap + "-" + rendezvousZone + "-" + rendezvousX + ":" + rendezvousY;
                sendPrivateMessage(from, reply);
                e.notice("[Giao dịch] Trúng thêm " + itemName + " từ " + from + " -> Xếp hàng chờ tại điểm hẹn: \"" + reply + "\"");
            }
            return;
        }
        pauseReceiverMoveColumnAndReplyCoords(me, from, wonId, itemName, false);
    }

    private void pauseReceiverMoveColumnAndReplyCoords(Object me, String from, int itemId, String itemName, boolean anyMode) throws Exception {
        int curMap = (Short) get(null, "cG", "a", short.class);
        int curZone = (Byte) get(null, "cG", "b", byte.class);
        int[] safeSpot = findSafeSpotNearZoneColumn();

        saveAndPauseAuto("chạy về Cột khu (" + safeSpot[0] + "," + safeSpot[1] + ") nhận id" + itemId + " từ " + from);
        movePlayerTo(safeSpot[0], safeSpot[1]);

        isSender = false;
        chodoPendingLockWaitPartner = false;
        kojinFallbackTried = false;
        receiverTravelingToKojin = false;
        partnerName = from;
        partnerCharId = findCharIdInZone(from);
        activeReceiverItemId = itemId;
        rendezvousMap = curMap;
        rendezvousZone = curZone;
        rendezvousX = safeSpot[0];
        rendezvousY = safeSpot[1];
        state = State.RECEIVER_WAIT_INVITE;
        stateStartedAt = System.currentTimeMillis();

        String buyReply = "id" + itemId + " " + curMap + "-" + curZone + "-" + safeSpot[0] + ":" + safeSpot[1];
        sendPrivateMessage(from, buyReply);
        String prefix = anyMode ? "[nhando any] Nhận đồ bất kỳ " : "[Giao dịch] Trúng đồ ";
        e.notice(prefix + itemName + " -> Về Cột khu (" + safeSpot[0] + "," + safeSpot[1] + ") & nhắn tọa độ tới " + from + ": \"" + buyReply + "\"");
    }

    private void handleBuyerCoordinatesMessage(Object me, String from, Matcher buyMatcher) throws Exception {
        int reqId = Integer.parseInt(buyMatcher.group(1));
        int mapId = Integer.parseInt(buyMatcher.group(2));
        int zoneId = Integer.parseInt(buyMatcher.group(3));
        int tx = Integer.parseInt(buyMatcher.group(4));
        int ty = Integer.parseInt(buyMatcher.group(5));

        PendingWinner pw = pendingWinners.get(reqId);
        boolean validWinner = (pw != null && pw.winnerName.equalsIgnoreCase(from)) || chodoSellerActive;
        if (!validWinner) {
            return;
        }
        pendingWinners.remove(reqId);

        synchronized (tradeLock) {
            if (isTrading() && isSender && from.equalsIgnoreCase(partnerName) && chodoTargetItemId == reqId) {
                if (kojinFallbackTried && mapId == 10 && zoneId == 20) {
                    rendezvousX = tx;
                    rendezvousY = ty;
                }
                return;
            }
            Object preferredItem = pw != null ? pw.itemRef : null;
            int foundSlot = resolveBagSlotForTrade(me, reqId, preferredItem);
            if (foundSlot < 0) {
                e.notice("[Giao dịch] Không còn món không khóa id" + reqId + " trong hành trang cho " + from);
                return;
            }
            Object[] bag = items(me, "a");
            Object matchItem = bag[foundSlot];
            if (isTrading()) {
                if (state == State.RETURNING_TO_FARM) {
                    Thread w = activeWorker;
                    if (w != null && w.isAlive()) w.interrupt();
                } else {
                    pendingSellerQueue.offer(new QueuedTradeJob(from, reqId, matchItem, mapId, zoneId, tx, ty, System.currentTimeMillis()));
                    e.notice("[Giao dịch] Đang bận với " + partnerName + " -> Xếp hàng giao dịch id" + reqId + " cho " + from + " (hàng đợi: " + pendingSellerQueue.size() + ")");
                    return;
                }
            }
            startSenderTravelToBuyer(from, foundSlot, matchItem, reqId, mapId, zoneId, tx, ty);
        }
    }

    private void startReceiverTravelToKojin(String senderName, int itemId) {
        receiverTravelingToKojin = true;
        rendezvousMap = 10;
        rendezvousZone = 20;
        stateStartedAt = System.currentTimeMillis();
        e.notice("[Giao dịch] " + senderName + " không sang được map -> Chạy về Làng Kojin (Map 10 Khu 20) để giao dịch id" + itemId);

        if (!e.isOnline()) {
            // Test mode: caller/test updates map state directly or expects immediate ready flag
            receiverTravelingToKojin = false;
            return;
        }

        Thread prev = activeWorker;
        if (prev != null && prev.isAlive()) prev.interrupt();
        Thread t = e.newThread("pbe-trade-kojin-buyer", () -> {
            try {
                for (int attempt = 1; attempt <= 2 && !e.closed && state == State.RECEIVER_WAIT_INVITE; attempt++) {
                    if (e.currentMapIdDirect() == 10) break;
                    try { e.legacyCommand("gm10"); } catch (Throwable ignored) {}
                    e.waitForLocation(10, -1);
                }
                if (e.closed || state != State.RECEIVER_WAIT_INVITE) return;
                if (e.currentMapIdDirect() == 10 && e.currentZoneDirect() != 20) {
                    e.switchZoneWithRetry(10, 20, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs,
                        () -> !e.closed && state == State.RECEIVER_WAIT_INVITE);
                }
                if (e.closed || state != State.RECEIVER_WAIT_INVITE) return;
                int[] kojinSpot = findSafeSpotNearZoneColumn();
                synchronized (tradeLock) {
                    rendezvousMap = 10;
                    rendezvousZone = 20;
                    rendezvousX = kojinSpot[0];
                    rendezvousY = kojinSpot[1];
                    receiverTravelingToKojin = false;
                }
                movePlayerTo(kojinSpot[0], kojinSpot[1]);
                e.notice("[Giao dịch] Đã có mặt tại Làng Kojin (10-20) Cột khu (" + kojinSpot[0] + "," + kojinSpot[1] + ") chờ " + senderName);
            } catch (InterruptedException ignored) {
            } catch (Throwable ignored) {
                receiverTravelingToKojin = false;
            }
        });
        activeWorker = t;
        t.start();
    }

    // --- Trade Locking & Completion ---

    private void lockTradeItems() throws Exception {
        Object me = player();
        if (me == null) return;
        Object bp = e.call(null, "bP", "a", e.type("bP"), new Class<?>[0]);
        Object[] tray = (Object[]) Array.newInstance(e.type("aS"), 12);

        if (isSender) {
            int slot = activeOfferItem != null ? e.gear().exactBagSlot(me, activeOfferItem) : -1;
            if (slot < 0 && activeOfferItem != null) slot = e.gear().bagSlot(me, activeOfferItem);
            if (slot < 0 && chodoTargetItemId >= 0) slot = findUnlockedBagSlotForTrade(me, chodoTargetItemId);
            Object[] bag = items(me, "a");
            if (slot < 0 || bag == null || slot >= bag.length || bag[slot] == null || flag(bag[slot], "aS", "a")) {
                cancelActiveTrade("Món đồ không còn ở trạng thái không khóa trong túi");
                return;
            }
            Object itemToTrade = bag[slot];
            activeOfferItem = itemToTrade;
            activeOfferSlot = slot;
            e.set(itemToTrade, "aS", "c", int.class, slot);
            tray[0] = itemToTrade;
            bag[slot] = null;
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
            e.notice("[Giao dịch] Đã bấm Khóa giao dịch (chờ " + partnerName + " bỏ đồ & khóa)");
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
                removeItemCooldown(activeOfferItem);
            }
            if (chodoTargetItemId >= 0) {
                activeOffers.remove(chodoTargetItemId);
            }
            e.notice("[Giao dịch] Đã giao dịch thành công " + (chodoTargetItemId >= 0 ? ("id" + chodoTargetItemId) : "trang bị") + " cho " + partnerName + "!");
        } else {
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
        finishTradeStep(true);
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
            pruneTradeCachesIfDue(now);
            int curMap = (Short) get(null, "cG", "a", short.class);

            // 1. Khi đang thực hiện hoặc chờ giao dịch
            if (isTrading()) {
                return tickActiveTrade(me, curMap, now);
            }

            // Không thực hiện cho/nhận đồ khi đang đi Hang động hoặc bận việc khác
            if (isCaveBlocked(curMap)) {
                activeOffers.clear();
                pendingWinners.clear();
                return false;
            }
            if (isBusyOtherWork(me)) {
                return false;
            }

            if (e.gear() != null) {
                e.gear().syncGearCachesNow(me);
            }

            // Đăng ký metadata trang bị đang mặc & trong túi
            Object[] worn = items(me, "c");
            if (worn != null) {
                for (Object w : worn) if (w != null) registerTemplateMeta(w);
            }
            Object[] bag = items(me, "a");
            if (bag != null) {
                for (Object b : bag) if (b != null) registerTemplateMeta(b);
            }

            // Quét chỉ số các trang bị không khóa chưa load xong
            autoInspectNextUnlockedBagItem(me, now);

            // Nếu đang ở chế độ test thủ công 'chodo' / 'nhando', không tự spam broadcast Menu 18
            if (chodoActive) {
                return false;
            }

            // 2. Xử lý các phiên gom phản hồi "i need id<id>" đã hết cửa sổ thu thập
            resolveExpiredOffers(me, now);
            hasFreshPendingWinner(now);

            // 3. Cho phép rao đồ mới nhặt ngay cả khi món cũ đang chờ phản hồi thụ động trong 1 tiếng;
            // chỉ tạm chờ nếu đang có phiên chọn người thắng / hàng đợi giao dịch / luồng gửi tin rao đang chạy
            Thread b = broadcastThread;
            if ((b != null && b.isAlive()) || !pendingWinners.isEmpty() || !pendingSellerQueue.isEmpty() || hasOfferWithNeeders()) {
                return false;
            }
            scanAndBroadcastSurplusToOnlineRoster(me, bag, now);
            return isTrading();
        } finally {
            inTick.set(false);
        }
    }

    private void pruneTradeCachesIfDue(long now) {
        if (now - lastCachePruneAt < 30_000L) return;
        lastCachePruneAt = now;
        offlinePmUntil.entrySet().removeIf(en -> now >= en.getValue());
        notFriendPmUntil.entrySet().removeIf(en -> now >= en.getValue());
        wantedRequests.entrySet().removeIf(en -> now - en.getValue().sentAt() > 15L * 60_000L);
    }

    private boolean tickActiveTrade(Object me, int curMap, long now) throws Exception {
        if (state == State.RETURNING_TO_FARM) {
            if (now - stateStartedAt > 90_000L) {
                synchronized (tradeLock) {
                    pausedAutoForTrade = false;
                    state = State.IDLE;
                }
            }
            return true;
        }
        if (state == State.SENDER_WAIT_NEXT_COORDS) {
            if (now - stateStartedAt >= nextWinnerWaitMs || !hasFreshPendingWinner(now)) {
                finishTradeStep(true);
                return isTrading();
            }
            return true;
        }

        long effectiveTimeout = switch (state) {
            case SENDER_TRAVEL_TO_BUYER -> Math.max(tradeTimeoutMs, 90_000L);
            case RECEIVER_WAIT_INVITE -> receiverWaitInviteTimeoutMs;
            case SENDER_WAIT_PARTNER_ARRIVE -> kojinFallbackTried ? kojinArriveTimeoutMs : partnerArriveTimeoutMs;
            case WAIT_PARTNER_LOCK_FIRST, WAIT_BOTH_LOCKED -> Math.max(tradeTimeoutMs, 60_000L);
            default -> tradeTimeoutMs;
        };
        if (now - stateStartedAt > effectiveTimeout) {
            boolean reoffer = isSender && (state == State.SENDER_WAIT_PARTNER_ARRIVE
                || state == State.SENDER_WAIT_TRADE_OPEN
                || state == State.WAIT_PARTNER_LOCK_FIRST
                || state == State.WAIT_BOTH_LOCKED
                || state == State.WAIT_5S_BEFORE_CONFIRM);
            cancelActiveTrade("Quá thời gian chờ (" + (effectiveTimeout / 1000) + "s)", reoffer);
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
                if (!receiverTravelingToKojin) {
                    movePlayerTo(rendezvousX, rendezvousY);
                }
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
                            e.notice("[Giao dịch] Khung giao dịch đã mở -> Chờ " + partnerName + " bấm Khóa trước...");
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
                    finishTradeStep(true);
                    return false;
                }
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    private boolean hasOfferWithNeeders() {
        for (ActiveOffer o : activeOffers.values()) {
            if (!o.needers.isEmpty()) return true;
        }
        return false;
    }

    private void scanAndBroadcastSurplusToOnlineRoster(Object me, Object[] bag, long now) throws Exception {
        if (bag == null) return;

        // Throttled check
        if (lastScanAt > 0 && now - lastScanAt < 500L && chodoPmDelayMs > 0L) {
            return;
        }
        lastScanAt = now;

        // Refresh online friend/enemy snapshot if due
        if (lastFriendRefreshRequestedAt == 0L || now - lastFriendRefreshRequestedAt >= friendRefreshIntervalMs) {
            lastFriendRefreshRequestedAt = now;
            try { e.call(service(), "bK", "t", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
            try { e.call(service(), "bK", "u", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
            if (chodoFriendWaitMs > 0L) {
                return; // Chờ phản hồi -85/-84 non-blocking rồi quét ở tick kế tiếp
            }
        }
        if (chodoFriendWaitMs > 0L && now - lastFriendRefreshRequestedAt < chodoFriendWaitMs) {
            return;
        }

        pruneStaleItemCooldowns(bag, now);

        List<String> onlineTargets = collectOnlineFriendsAndEnemies();
        if (onlineTargets.isEmpty()) {
            return;
        }

        Map<Integer, Object> candidates = new LinkedHashMap<>();
        for (Object item : bag) {
            if (!isSurplusGear(me, item)) continue;
            int itemId = id(item);
            if (activeOffers.containsKey(itemId) || pendingWinners.containsKey(itemId)) continue;
            if (isItemOnCooldown(item, now)) continue;
            if (candidates.containsKey(itemId)) continue; // Rao mỗi itemId 1 món mỗi lượt
            candidates.put(itemId, item);
        }

        if (candidates.isEmpty()) return;

        List<String[]> queuedBroadcastPms = new ArrayList<>();
        for (Map.Entry<Integer, Object> en : candidates.entrySet()) {
            int itemId = en.getKey();
            Object item = en.getValue();
            String msg = "bán đồ dcs id" + itemId + " quan tâm ib";
            long offerNow = System.currentTimeMillis();
            long passiveDeadline = offerNow + unwantedReofferCooldownMs;
            activeOffers.put(itemId, new ActiveOffer(itemId, item, onlineTargets, offerNow, passiveDeadline));
            setItemCooldown(item, passiveDeadline);
            e.notice("[Giao dịch] Rao món " + displayItemName(item) + " tới " + onlineTargets.size()
                + " bạn bè/thù địch online -> Chờ phản hồi 'i need id" + itemId + "' (giới hạn 1 tiếng)...");
            if (!e.isOnline() || chodoPmDelayMs <= 0L) {
                for (String target : onlineTargets) {
                    sendBroadcastPm(target, msg);
                }
            } else {
                for (String target : onlineTargets) {
                    queuedBroadcastPms.add(new String[]{String.valueOf(itemId), target, msg});
                }
            }
        }

        if (!queuedBroadcastPms.isEmpty()) {
            Thread b = e.newThread("pbe-trade-broadcast", () -> {
                long gap = Math.max(50L, chodoPmDelayMs);
                for (int i = 0; i < queuedBroadcastPms.size(); i++) {
                    if (e.closed || !enabled) break;
                    String[] entry = queuedBroadcastPms.get(i);
                    int idVal = Integer.parseInt(entry[0]);
                    if (!activeOffers.containsKey(idVal) || pendingWinners.containsKey(idVal)) continue;
                    String target = entry[1];
                    String targetKey = target.toLowerCase(Locale.ROOT);
                    if (offlinePmUntil.containsKey(targetKey) || notFriendPmUntil.containsKey(targetKey)) continue;
                    try {
                        sendBroadcastPm(target, entry[2]);
                        if (i + 1 < queuedBroadcastPms.size()) {
                            Thread.sleep(gap);
                        }
                    } catch (InterruptedException ex) {
                        break;
                    } catch (Throwable ignored) {}
                }
            });
            broadcastThread = b;
            b.start();
        }
    }

    private void sendBroadcastPm(String target, String message) throws Exception {
        lastBroadcastPmTarget = target;
        lastBroadcastPmAt = System.currentTimeMillis();
        sendPrivateMessage(target, message);
    }

    private void resolveExpiredOffers(Object me, long now) throws Exception {
        if (activeOffers.isEmpty()) return;
        if (e.gear() != null) e.gear().syncGearCachesNow(me);
        List<Integer> ids = new ArrayList<>(activeOffers.keySet());
        for (int itemId : ids) {
            ActiveOffer offer = activeOffers.get(itemId);
            if (offer == null) continue;
            boolean allReplied = !offer.sentTo.isEmpty() && offer.needers.size() >= offer.sentTo.size();
            if (!allReplied && now < offer.collectDeadline) continue;

            int slot = resolveBagSlotForTrade(me, itemId, offer.itemRef);
            if (slot < 0) {
                int uninspectedSlot = !offer.needers.isEmpty() ? findUninspectedBagSlotById(me, itemId) : -1;
                if (uninspectedSlot >= 0 && now - offer.collectDeadline < 8_000L) {
                    if (now >= nextAutoInspectAt) {
                        try {
                            Object[] bag = items(me, "a");
                            if (bag != null && uninspectedSlot < bag.length && bag[uninspectedSlot] != null) {
                                e.set(bag[uninspectedSlot], "aS", "k", int.class, 3);
                                e.set(bag[uninspectedSlot], "aS", "c", int.class, uninspectedSlot);
                                e.call(service(), "bK", "c", void.class, new Class<?>[]{int.class, int.class}, 3, uninspectedSlot);
                                nextAutoInspectAt = now + 400L;
                            }
                        } catch (Throwable ignored) {}
                    }
                    continue;
                }
                activeOffers.remove(itemId);
                removeItemCooldown(offer.itemRef);
                e.notice("[Giao dịch] Hủy rao id" + itemId + ": không còn trang bị không khóa hợp lệ trong túi.");
                continue;
            }
            activeOffers.remove(itemId);
            if (offer.needers.isEmpty()) {
                removeItemCooldown(offer.itemRef);
                e.notice("[Giao dịch] Hết 1 tiếng chờ phản hồi id" + itemId
                    + " (chưa có ai cần) -> Sẵn sàng rao lại lượt mới.");
                continue;
            }

            Object[] bag = items(me, "a");
            Object resolvedRef = (bag != null && slot < bag.length && bag[slot] != null) ? bag[slot] : offer.itemRef;
            List<String> pool = new ArrayList<>(offer.needers);
            int winIdx = ThreadLocalRandom.current().nextInt(pool.size());
            String winner = pool.get(winIdx);
            pendingWinners.put(itemId, new PendingWinner(winner, itemId, resolvedRef, now));

            sendPrivateMessage(winner, "xin chúc mừng id" + itemId);
            for (String other : pool) {
                if (!other.equalsIgnoreCase(winner)) {
                    sendPrivateMessage(other, "good luck");
                }
            }
            e.notice("[Giao dịch] Chọn ngẫu nhiên " + winner + " (" + pool.size() + " người cần id" + itemId
                + ") -> Gửi 'xin chúc mừng' & 'good luck' cho " + (pool.size() - 1) + " người còn lại.");
        }
    }

    // --- Manual Chodo / Nhando Test Flow & Auto Inspect ---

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

    private int resolveBagSlotForTrade(Object me, int requestedItemId, Object preferredItem) throws Exception {
        if (preferredItem != null) {
            int exact = e.gear().exactBagSlot(me, preferredItem);
            if (exact >= 0 && !flag(preferredItem, "aS", "a") && id(preferredItem) == requestedItemId) {
                if (isSurplusGear(me, preferredItem) || chodoAllowAny || chodoOfferedIds.contains(requestedItemId)) {
                    return exact;
                }
            }
        }
        return findUnlockedBagSlotForTrade(me, requestedItemId);
    }

    private int findUnlockedBagSlotForTrade(Object me, int requestedItemId) throws Exception {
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

    private int findUninspectedBagSlotById(Object me, int requestedItemId) {
        try {
            Object[] bag = items(me, "a");
            if (bag == null) return -1;
            for (int i = 0; i < bag.length; i++) {
                Object it = bag[i];
                if (it == null || template(it) == null) continue;
                int k = kind(it);
                if (k < 0 || k > 9 || flag(it, "aS", "a") || flag(it, "aS", "c")) continue;
                if (id(it) == requestedItemId) return i;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    public void enableChodoReceiveTest(boolean allowAny) throws Exception {
        if (isTrading()) cancelActiveTrade("Khởi động lại lệnh nhando");
        wantedRequests.clear();
        this.enabled = true;
        this.giveEnabled = true;
        this.receiveEnabled = true;
        this.chodoAllowAny = allowAny;
        this.chodoSellerActive = false;
        this.chodoActive = true;
        saveSettings();
        ensureBackgroundTicker();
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
        this.chodoSellerActive = false;
        this.chodoAllowAny = false;
        this.chodoPendingLockWaitPartner = false;
        this.chodoTargetItemId = -1;
        this.chodoOfferedIds.clear();
        Thread worker = activeWorker;
        if (worker != null && worker.isAlive()) worker.interrupt();
        if (isTrading()) {
            cancelActiveTrade("Tắt chế độ test chodo");
        }
        e.notice("[chodo] Đã tắt chế độ test chodo/nhando.");
    }

    public void startManualChodoTest(boolean allowAny) throws Exception {
        this.enabled = true;
        this.giveEnabled = true;
        this.receiveEnabled = true;
        this.chodoActive = true;
        this.chodoSellerActive = true;
        this.chodoAllowAny = allowAny;
        this.chodoOfferedIds.clear();
        saveSettings();
        ensureBackgroundTicker();
        Thread prev = activeWorker;
        if (prev != null && prev.isAlive()) prev.interrupt();
        if (isTrading()) cancelActiveTrade("Khởi động lại lệnh chodo");

        Thread t = e.newThread("pbe-trade-chodo", () -> {
            try {
                runManualChodoScanAndBroadcast(allowAny);
            } catch (InterruptedException ignored) {
            } catch (Throwable err) {
                if (!e.closed) e.notice("[chodo] Lỗi thực thi chodo: " + err.getMessage());
            }
        });
        activeWorker = t;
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
                int op1 = (loaded && gear != null) ? gear.normalOptionCount(it) : 0;
                int op2 = (loaded && gear != null) ? gear.hiddenOptionCount(it) : 0;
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
                if (needsItemInBag(me, it)) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): nhân vật đang cần dùng", i, name, itemId));
                    continue;
                }
                if (!suff && !allowAny) {
                    e.notice(String.format("[chodo] Bỏ qua Slot %d | %s (id=%d): mới có %d op1 + %d op2 (tổng %d dòng gồm kích cấp), chưa đủ 4+2 (dùng 'chodo any' để test luôn món này)", i, name, itemId, op1, op2, opts));
                    continue;
                }
                registerTemplateMeta(it);
                offers.putIfAbsent(itemId, name);
                e.notice(String.format("[chodo] ĐẠT | Slot %d | %s | id=%d | Lv%d | op1=%d | op2=%d | tổng=%d dòng | 4+2=%s",
                    i, name, itemId, itemLevel(it), op1, op2, opts, suff));
            }
        }

        if (offers.isEmpty()) {
            e.notice("[chodo] Không tìm thấy trang bị không khóa & không dùng tới phù hợp trong hành trang.");
            return;
        }

        try { e.call(service(), "bK", "t", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
        try { e.call(service(), "bK", "u", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
        if (chodoFriendWaitMs > 0) Thread.sleep(chodoFriendWaitMs);

        List<String> targets = collectOnlineFriendsAndEnemies();
        if (targets.isEmpty()) {
            e.notice("[chodo] Không có bạn bè/thù địch nào đang online — chưa gửi tin nhắn rao.");
            return;
        }

        e.notice("[chodo] Tìm thấy " + targets.size() + " bạn bè/thù địch online: " + String.join(", ", targets));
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
        e.notice("[chodo] Đã nhắn xong -> Chờ tin nhắn mua dạng 'id<id> <map>-<khu>-<x>:<y>'...");
    }

    private void startSenderTravelToBuyer(String buyerName, int slot, Object item, int reqId,
                                          int mapId, int zoneId, int tx, int ty) {
        synchronized (tradeLock) {
            isSender = true;
            partnerName = buyerName;
            partnerCharId = findCharIdInZone(buyerName);
            activeOfferItem = item;
            activeOfferSlot = slot;
            chodoTargetItemId = reqId;
            chodoPendingLockWaitPartner = true;
            kojinFallbackTried = false;
            rendezvousMap = mapId;
            rendezvousZone = zoneId;
            rendezvousX = tx;
            rendezvousY = ty;
            state = State.SENDER_TRAVEL_TO_BUYER;
            stateStartedAt = System.currentTimeMillis();
        }

        saveAndPauseAuto("di chuyển tới Map " + mapId + " Khu " + zoneId + " (" + tx + "," + ty + ") giao dịch với " + buyerName);
        e.notice(String.format("[Giao dịch] Nhận tọa độ từ %s (id%d) -> Di chuyển tới Map %d Khu %d (%d:%d)...",
            buyerName, reqId, mapId, zoneId, tx, ty));

        Thread prev = activeWorker;
        if (prev != null && prev.isAlive() && prev != Thread.currentThread()) prev.interrupt();

        Thread t = e.newThread("pbe-trade-travel", () -> {
            try {
                boolean needKojinFallback = CaveRuntime.isCaveMapId(mapId);
                if (!needKojinFallback) {
                    e.notice("[Giao dịch] Đang chạy gm" + mapId + " tới chỗ " + buyerName + "...");
                    if (!travelToMap(mapId, () -> !e.closed && state == State.SENDER_TRAVEL_TO_BUYER)) {
                        needKojinFallback = true;
                    } else if (!switchToZone(mapId, zoneId, () -> !e.closed && state == State.SENDER_TRAVEL_TO_BUYER)) {
                        needKojinFallback = true;
                    }
                }

                if (e.closed || state != State.SENDER_TRAVEL_TO_BUYER) return;

                if (needKojinFallback) {
                    kojinFallbackTried = true;
                    e.notice(String.format("[Giao dịch] Không tới được Map %d Khu %d -> Báo %s hẹn gặp ở Làng Kojin (Map 10 Khu 20)!",
                        mapId, zoneId, buyerName));
                    try {
                        sendPrivateMessage(buyerName, "về làng kojin 10-20 id" + reqId);
                    } catch (Throwable ignored) {}

                    if (!travelToMap(10, () -> !e.closed && state == State.SENDER_TRAVEL_TO_BUYER)) {
                        cancelActiveTrade("Không thể di chuyển tới Map " + mapId + " lẫn Làng Kojin (Map 10)", true);
                        return;
                    }
                    if (!switchToZone(10, 20, () -> !e.closed && state == State.SENDER_TRAVEL_TO_BUYER)) {
                        cancelActiveTrade("Không thể vào Làng Kojin Khu 20", true);
                        return;
                    }
                    if (e.closed || state != State.SENDER_TRAVEL_TO_BUYER) return;
                    if (chodoFriendWaitMs > 0) Thread.sleep(Math.min(600L, chodoFriendWaitMs));
                    int[] kojinSpot = findSafeSpotNearZoneColumn();
                    synchronized (tradeLock) {
                        if (state != State.SENDER_TRAVEL_TO_BUYER) return;
                        rendezvousMap = 10;
                        rendezvousZone = 20;
                        rendezvousX = kojinSpot[0];
                        rendezvousY = kojinSpot[1];
                        state = State.SENDER_WAIT_PARTNER_ARRIVE;
                        stateStartedAt = System.currentTimeMillis();
                    }
                    movePlayerTo(kojinSpot[0], kojinSpot[1]);
                    e.notice("[Giao dịch] Đã tới Làng Kojin (10-20) Cột khu (" + kojinSpot[0] + "," + kojinSpot[1] + ") -> Đợi " + buyerName + "...");
                    return;
                }

                if (chodoFriendWaitMs > 0) Thread.sleep(Math.min(600L, chodoFriendWaitMs));
                movePlayerTo(tx, ty);
                synchronized (tradeLock) {
                    if (state != State.SENDER_TRAVEL_TO_BUYER) return;
                    state = State.SENDER_WAIT_PARTNER_ARRIVE;
                    stateStartedAt = System.currentTimeMillis();
                }
                e.notice(String.format("[Giao dịch] Đã tới Map %d Khu %d (%d,%d) -> Tìm '%s' và mời giao dịch...",
                    mapId, zoneId, tx, ty, buyerName));
            } catch (InterruptedException ignored) {
            } catch (Throwable err) {
                if (!e.closed && state == State.SENDER_TRAVEL_TO_BUYER) {
                    cancelActiveTrade("Lỗi khi đi tới chỗ " + buyerName + ": " + err.getMessage(), true);
                }
            }
        });
        activeWorker = t;
        t.start();
    }
}
