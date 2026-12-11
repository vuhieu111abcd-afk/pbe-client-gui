package pbe.legacy;

import pbe.Protocol;

import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.TextField;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Array;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Automates daily dungeon / cave runs (Auto Hang động - tối đa 2 lần/ngày):
 * 1. Checks 2 scheduled hours per day (default 12:00, 19:00).
 * 2. Checks busy status before leaving farm map:
 *    - If busy at village (gear/trade) or PK negative (autoPkAmLevel/pkNegative):
 *      waits until finished, returns to farm map and resumes auto.
 *    - Once auto is running at farm map and time arrived: stops auto ('p'),
 *      remembers farm map, farm zone, and original auto command,
 *      then travels to Trường Haruna ('hr' / map 27).
 * 3. Assembly at Haruna:
 *    - Party leader checks online party members (from NST Auto nhóm / PhongGroup).
 *    - If any member is missing due to disconnect or busy finishing village/PK,
 *      waits up to 30 seconds for them to arrive.
 * 4. Opening and entering cave at NPC Kanata (sau trường):
 *    - Leader opens cave door according to leader's level (Hang 3x, 4x, 5x, 6x, 7x, 9x).
 *    - Members and leader enter cave.
 * 5. Fighting inside cave:
 *    - Starts Tàn Sát ('ts'). The engine automatically navigates through rooms via cG.c.
 *    - When the final room boss is defeated or cave countdown has ~10s remaining,
 *      turns off Tàn Sát ('p') to prevent unintentional actions.
 * 6. Rewards & Restoration:
 *    - Upon returning to Haruna (map 27), claims chest rewards at NPC Kanata.
 *    - Travels back to saved farm map, switches to saved zone, and restores farming auto.
 */
public final class CaveRuntime {
    private final LegacyEngine e;
    private volatile boolean enabled = false;
    private volatile String scheduleTimes = "12:00,19:00";
    private volatile boolean isLeader = false; // true = Trưởng nhóm, false = Thành viên / Tự động
    private volatile int roleMode = 0; // 0 = Tự động theo NST, 1 = Cố định Trưởng nhóm, 2 = Cố định Thành viên
    private volatile int maxWaitSeconds = 30; // Chờ thành viên tối đa 30s
    private volatile boolean autoOpenChest = true; // Tự động mở rương sau nhận nếu > 5 ô trống
    private volatile boolean running = false;
    private volatile String currentStep = "Chưa chạy";
    private volatile int cavesCompletedToday = 0;
    private volatile int lastDayChecked = -1;
    private final Set<String> triggeredToday = Collections.synchronizedSet(new HashSet<>());
    private volatile Thread executionThread;
    private volatile long runStartTime = 0;
    private volatile int startMessageIndex = 0;
    private final java.util.concurrent.atomic.AtomicBoolean openingChests = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long lastPeriodicChestCheckAt = 0L;
    private volatile long lastScheduleCheckAt = 0L;
    private volatile String cachedScheduleRaw = null;
    private volatile List<String> cachedScheduleList = List.of("12:00", "19:00");
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Bangkok");
    private volatile Thread periodicChestThread;
    private volatile String lastBusyDelaySlot = "";

    // State preserved during cave sequence
    private volatile int savedFarmMap = -1;
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";
    private volatile boolean pendingReturnToFarm = false;
    private volatile boolean inCaveProgress = false;
    private volatile boolean capturingInitialFarm = false;

    // Shared coordination state across sessions in the same VM
    private static final Map<String, CaveRuntime> ACTIVE_RUNTIMES = new ConcurrentHashMap<>();
    private volatile String registeredName = "";
    private static volatile long caveDoorOpenedTime = 0;
    private static volatile String activeLeaderName = "";
    private static volatile int activeCaveOption = -1;

    public CaveRuntime(LegacyEngine engine) {
        this.e = engine;
        loadSettings();
    }

    public boolean enabled() { return enabled; }
    public void setEnabled(boolean en) {
        this.enabled = en;
        saveSettings();
        e.notice("[HANG ĐỘNG] Tự động đi hang theo giờ (2 lần/ngày): " + (en ? "BẬT (" + scheduleTimes + ")" : "TẮT"));
    }

    public String scheduleTimes() { return scheduleTimes; }
    public void setScheduleTimes(String times) {
        this.scheduleTimes = times == null ? "12:00,19:00" : times.trim();
        saveSettings();
        e.notice("[HANG ĐỘNG] Đã đặt giờ đi hang động: " + scheduleTimes);
    }

    public boolean isLeader() { return roleMode == 1; }
    public void setLeader(boolean leader) {
        this.roleMode = leader ? 1 : 0;
        this.isLeader = leader;
        saveSettings();
        e.notice("[HANG ĐỘNG] Vai trò hang động: " + (leader ? "TRƯỞNG NHÓM (Mở cửa hang)" : "TỰ ĐỘNG THEO NST"));
    }

    public int roleMode() { return roleMode; }
    public void setRoleMode(int mode) {
        this.roleMode = Math.max(0, Math.min(2, mode));
        this.isLeader = (roleMode == 1);
        saveSettings();
        String desc = roleMode == 1 ? "TRƯỞNG NHÓM (Mở cửa hang)" : (roleMode == 2 ? "THÀNH VIÊN (Vào theo nhóm)" : "TỰ ĐỘNG THEO NST");
        e.notice("[HANG ĐỘNG] Đã đặt vai trò hang động: " + desc);
    }

    public int maxWaitSeconds() { return maxWaitSeconds; }
    public void setMaxWaitSeconds(int sec) {
        this.maxWaitSeconds = Math.max(5, Math.min(120, sec));
        saveSettings();
    }

    public boolean autoOpenChest() { return autoOpenChest; }
    public void setAutoOpenChest(boolean auto) {
        this.autoOpenChest = auto;
        saveSettings();
        e.notice("[HANG ĐỘNG] Tự động mở rương sau nhận (> 5 ô trống): " + (auto ? "BẬT" : "TẮT"));
    }

    public boolean isRunning() { return running && !capturingInitialFarm; }
    public boolean inCaveProgress() { return inCaveProgress; }
    public void setInCaveProgress(boolean p) { this.inCaveProgress = p; saveSettings(); }
    public boolean pendingReturnToFarm() { return pendingReturnToFarm; }
    public int savedFarmMap() { return savedFarmMap; }
    public int savedFarmZone() { return savedFarmZone; }
    public String savedFarmCommand() { return savedFarmCommand; }
    public String currentStep() { return currentStep; }
    public int cavesCompletedToday() { return cavesCompletedToday; }

    public boolean shouldResumeOnReconnect() {
        return enabled && (inCaveProgress || pendingReturnToFarm);
    }

    public synchronized void resumeAfterReconnect() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        if (pendingReturnToFarm) {
            e.notice(String.format("[HANG ĐỘNG] Kết nối lại phát hiện pendingReturnToFarm=true -> Quay lại map treo %d khu %d!", savedFarmMap, savedFarmZone));
            startReturnThread();
            return;
        }
        if (inCaveProgress) {
            long elapsed = runStartTime > 0 ? (System.currentTimeMillis() - runStartTime) : 0;
            if (elapsed < TimeUnit.MINUTES.toMillis(70)) {
                e.notice("[HANG ĐỘNG] Mất mạng khi đang trong hang -> Đăng nhập lại. Di chuyển đến NPC Hang động theo cấp độ để vào lại hang tiếp tục chiến đấu!");
                startReenterThread();
            } else {
                e.notice("[HANG ĐỘNG] Thời gian phiên hang động đã quá hạn -> Kết thúc lượt trong hang, nhận rương và về bãi cày.");
                inCaveProgress = false;
                pendingReturnToFarm = true;
                saveSettings();
                startClaimAndReturnThread();
            }
        }
    }

    public synchronized void start() {
        if (running) {
            e.notice("[HANG ĐỘNG] Tiến trình hang động đang chạy.");
            return;
        }
        if (e.isClosed() || !e.ready()) {
            e.notice("[HANG ĐỘNG] Client chưa sẵn sàng.");
            return;
        }
        LegacyEngine.LiveStats cur = e.liveStats();
        if (cur == null || cur.mapId() < 0) {
            e.notice("[HANG ĐỘNG] Không xác định được vị trí nhân vật hiện tại.");
            return;
        }
        // Capture current farm state while isRunning() is still false so LegacyEngine cannot reflect stale CaveRuntime state back.
        captureInitialFarmState();
        running = true;
        runStartTime = System.currentTimeMillis();
        startMessageIndex = e.messages().size();
        saveSettings();
        currentStep = "Khởi động tiến trình hang động";
        executionThread = e.newThread("pbe-cave-" + System.currentTimeMillis(), this::runSequence);
        executionThread.start();
    }

    public synchronized void stopByUser() {
        resetTransientCaveRunState();
        saveSettings();
        if (!running) {
            e.notice("[HANG ĐỘNG] Đã xóa trạng thái dở dang hang động.");
            return;
        }
        running = false;
        currentStep = "Đã dừng bởi người dùng";
        if (executionThread != null) {
            executionThread.interrupt();
            executionThread = null;
        }
        try {
            e.legacyCommand("p");
        } catch (Throwable ignored) {}
        e.notice("[HANG ĐỘNG] Đã dừng tiến trình hang động.");
    }

    public synchronized void stop() {
        Thread pt = periodicChestThread;
        if (pt != null) {
            pt.interrupt();
            periodicChestThread = null;
        }
        if (!running) return;
        running = false;
        if (executionThread != null) {
            executionThread.interrupt();
            executionThread = null;
        }
        try {
            if (!e.isClosed()) e.legacyCommand("p");
        } catch (Throwable ignored) {}
    }

    synchronized void close() {
        stop();
        String prev = registeredName;
        if (!prev.isEmpty()) {
            ACTIVE_RUNTIMES.remove(prev, this);
        }
        ACTIVE_RUNTIMES.values().removeIf(r -> r == this);
        registeredName = "";
    }

    private synchronized void startReturnThread() {
        if (running) return;
        running = true;
        currentStep = "Khôi phục về map farm sau khi kết nối lại";
        executionThread = e.newThread("pbe-cave-return-" + System.currentTimeMillis(), () -> {
            try {
                long waitMap = System.currentTimeMillis() + 5000;
                while (!e.isClosed() && getMapId() < 0 && System.currentTimeMillis() < waitMap) {
                    Thread.sleep(200);
                }
                returnToOriginalFarm();
            } catch (Throwable ignored) {
            } finally {
                resetTransientCaveRunState();
                saveSettings();
                running = false;
            }
        });
        executionThread.start();
    }

    private synchronized void startClaimAndReturnThread() {
        if (running) return;
        running = true;
        currentStep = "Nhận rương và quay về bãi sau khi kết nối lại";
        executionThread = e.newThread("pbe-cave-claim-return-" + System.currentTimeMillis(), () -> {
            try {
                long waitMap = System.currentTimeMillis() + 5000;
                while (!e.isClosed() && getMapId() < 0 && System.currentTimeMillis() < waitMap) {
                    Thread.sleep(200);
                }
                if (getMapId() == 27 || travelToHarunaWithRevive()) {
                    talkKanataClaimChest();
                    cavesCompletedToday++;
                    saveSettings();
                }
                returnToOriginalFarm();
            } catch (Throwable ignored) {
            } finally {
                resetTransientCaveRunState();
                saveSettings();
                running = false;
            }
        });
        executionThread.start();
    }

    private synchronized void startReenterThread() {
        if (running) return;
        running = true;
        currentStep = "Vào lại hang động sau khi mất mạng";
        executionThread = e.newThread("pbe-cave-reenter-" + System.currentTimeMillis(), () -> {
            try {
                long waitMap = System.currentTimeMillis() + 5000;
                while (running && !e.isClosed() && getMapId() < 0 && System.currentTimeMillis() < waitMap) {
                    Thread.sleep(200);
                }
                if (!isInCaveMap() && getMapId() != 27) {
                    travelToHarunaWithRevive();
                }
                executeCaveFightAndReturn();
            } catch (Throwable t) {
                e.notice("[HANG ĐỘNG] Lỗi vào lại hang: " + t.getMessage());
                inCaveProgress = false;
                saveSettings();
                returnToOriginalFarm();
            } finally {
                running = false;
            }
        });
        executionThread.start();
    }

    /**
     * Checks schedule and busy conditions. Called on every gearTick / checkAuto50 tick.
     */
    public void checkSchedule() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        long nowMs = System.currentTimeMillis();
        long minInterval = (pendingReturnToFarm || inCaveProgress) ? 250L : 1000L;
        if (nowMs - lastScheduleCheckAt < minInterval) return;
        lastScheduleCheckAt = nowMs;
        try {
            ZonedDateTime now = ZonedDateTime.now(VN_ZONE);
            int currentDay = now.getDayOfYear();
            if (lastDayChecked != currentDay) {
                lastDayChecked = currentDay;
                cavesCompletedToday = 0;
                lastBusyDelaySlot = "";
                resetTransientCaveRunState();
                triggeredToday.clear();
                saveSettings();
            }

            // Register active runtime for party coordination without copying bag items
            String cachedChar = e.characterName();
            LegacyEngine.LiveStats me = (cachedChar.isEmpty() || pendingReturnToFarm || inCaveProgress)
                ? e.liveStatsLite() : null;
            String charName = (me != null && !me.name().isEmpty()) ? me.name() : cachedChar;
            if (!charName.isEmpty()) {
                String prev = registeredName;
                if (!prev.isEmpty() && !prev.equals(charName)) {
                    ACTIVE_RUNTIMES.remove(prev, this);
                }
                if (!charName.equals(prev)) {
                    registeredName = charName;
                    ACTIVE_RUNTIMES.put(charName, this);
                }
            }

            // Nếu tài khoản kết nối lại và đang chờ quay lại bãi gốc sau khi đi hang:
            if (pendingReturnToFarm && me != null && me.mapId() >= 0) {
                e.notice(String.format("[HANG ĐỘNG] Kết nối lại phát hiện pendingReturnToFarm=true -> Quay lại map treo %d khu %d!", savedFarmMap, savedFarmZone));
                startReturnThread();
                return;
            }

            // Đang trong hang mà mất mạng (theo workflow.svg: "lúc đăng nhập vào thì đứng ở trường hr không phải hang -> Di chuyển đến NPC Hang động theo cấp độ")
            if (inCaveProgress && me != null && me.mapId() >= 0) {
                long elapsed = runStartTime > 0 ? (nowMs - runStartTime) : 0;
                if (elapsed < TimeUnit.MINUTES.toMillis(70)) {
                    e.notice("[HANG ĐỘNG] Mất mạng khi đang trong hang -> Đăng nhập lại tại Trường Haruna. Di chuyển đến NPC Hang động theo cấp độ để vào lại hang tiếp tục chiến đấu!");
                    startReenterThread();
                    return;
                } else {
                    e.notice("[HANG ĐỘNG] Thời gian phiên hang động đã quá hạn -> Nhận rương và quay về bãi cày.");
                    inCaveProgress = false;
                    pendingReturnToFarm = true;
                    saveSettings();
                    startClaimAndReturnThread();
                    return;
                }
            }

            if (cavesCompletedToday >= 2) return; // Đã đi đủ 2 lần hôm nay

            int currentMinutes = now.getHour() * 60 + now.getMinute();
            List<String> list = parseTimeListCached(scheduleTimes);
            String matchedSlot = null;
            for (String t : list) {
                if (triggeredToday.contains(t)) continue;
                String[] parts = t.split(":");
                int schedMin = Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
                // Cửa sổ 15 phút để nếu đang bận dọn túi ở Kojin / PK âm lúc đúng giờ thì xong việc vẫn kịp đi hang
                if (currentMinutes >= schedMin && currentMinutes <= schedMin + 15) {
                    matchedSlot = t;
                    break;
                }
            }

            if (matchedSlot != null) {
                if (isBusyAtVillageOrPk()) {
                    if (!matchedSlot.equals(lastBusyDelaySlot)) {
                        lastBusyDelaySlot = matchedSlot;
                        e.notice(String.format("[HANG ĐỘNG] Đã đến giờ (%s) nhưng đang bận (%s) -> chờ xong trong cửa sổ 15 phút.",
                                matchedSlot, describeBusyReason()));
                    }
                    return; // Đang bận tại làng / PK âm / NVHN -> chờ xong rồi kích hoạt trong cửa sổ 15p!
                }

                lastBusyDelaySlot = "";
                triggeredToday.add(matchedSlot);
                saveSettings();
                e.notice("[HANG ĐỘNG] Đã đến giờ đi hang động (" + matchedSlot + ") -> Chuẩn bị về Trường Haruna!");
                start();
            }
        } catch (Throwable ignored) {}
    }

    private String describeBusyReason() {
        try {
            if (e.gear() != null && e.gear().isBusyWithVillage()) return "Đập đồ riêng tại làng";
            if (e.trade() != null && e.trade().isTrading()) return "Giao dịch";
            if (e.isPkNegativeActive()) return "Auto PK âm đang chạy";
            if (e.dailyQuest() != null && (e.dailyQuest().isRunning()
                    || e.dailyQuest().isInProgress()
                    || e.dailyQuest().pendingReturnToFarm())) return "NVHN";
        } catch (Throwable ignored) {}
        return "Bận khác";
    }

    /**
     * Checks if character is currently busy with village operations or active negative PK.
     */
    public boolean isBusyAtVillageOrPk() {
        try {
            // 1. Đang lọc đồ, đập đồ riêng tại làng
            if (e.gear() != null && e.gear().isBusyWithVillage()) return true;
            // 2. Đang giao dịch trang bị
            if (e.trade() != null && e.trade().isTrading()) return true;
            // 3. Đang PK âm giữ cấp (chỉ tính bận khi Task 's' thực sự đang chạy; không check cur.exp() > 0 vì aL.b là tổng EXP tích lũy luôn > 0)
            if (e.isPkNegativeActive()) return true;
            // 4. Đang làm nhiệm vụ hằng ngày
            if (e.dailyQuest() != null && (e.dailyQuest().isRunning()
                    || e.dailyQuest().isInProgress()
                    || e.dailyQuest().pendingReturnToFarm())) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private List<String> parseTimeList(String raw) {
        if (raw == null || raw.isBlank()) return List.of("12:00", "19:00");
        List<String> result = new ArrayList<>();
        for (String p : raw.split("[,; ]+")) {
            String s = p.trim();
            if (s.matches("^\\d{1,2}:\\d{2}$")) {
                String[] parts = s.split(":");
                int h = Integer.parseInt(parts[0]), m = Integer.parseInt(parts[1]);
                if (h >= 0 && h <= 23 && m >= 0 && m <= 59) {
                    result.add(String.format("%02d:%02d", h, m));
                }
            }
        }
        return result.isEmpty() ? List.of("12:00", "19:00") : result;
    }

    /**
     * Determines whether this account is the party leader.
     * Checks explicit setting (isLeader), or NST auto party leader:
     * In NST Auto nhóm (Form E): A.b == 0 (Trưởng nhóm / Mời vào nhóm), A.b == 1 (Thành viên / Xin vào nhóm).
     * If A.b == 1 -> Member (false).
     * If A.b == 0 -> Check if A.a (String) matches me.name(), or party members in A.a (cv) are configured.
     */
    public boolean detectIsLeader() {
        if (roleMode == 1) return true; // Cố định Trưởng nhóm
        if (roleMode == 2) return false; // Cố định Thành viên
        try {
            // Check NST Auto nhóm: A.b (0 = Trưởng nhóm, 1 = Thành viên)
            Object bObj = e.field(null, "A", "b", int.class);
            if (bObj instanceof Integer nstRole) {
                if (nstRole == 1) {
                    return false; // Chắc chắn là thành viên ("Xin vào nhóm")
                }
                if (nstRole == 0) {
                    LegacyEngine.LiveStats me = e.liveStats();
                    String myName = me != null ? me.name() : "";

                    // 1. Kiểm tra danh sách thành viên trong NST Auto nhóm (A.a là Vector/cv):
                    List<String> party = getPartyMembers();
                    if (!myName.isEmpty()) {
                        for (String mem : party) {
                            if (mem.equalsIgnoreCase(myName)) {
                                return false; // Tên mình nằm trong danh sách thành viên được mời -> Mình là thành viên!
                            }
                        }
                    }

                    // 2. Kiểm tra trường String cấu hình trưởng nhóm A.a:
                    try {
                        String leaderName = (String) e.field(null, "A", "a", String.class);
                        if (leaderName != null && !leaderName.isBlank() && !myName.isEmpty()) {
                            if (leaderName.equalsIgnoreCase(myName)) {
                                return true;
                            } else {
                                return false;
                            }
                        }
                    } catch (Throwable ignored) {}

                    // 3. Nếu có danh sách thành viên và tên mình KHÔNG nằm trong đó -> Mình là trưởng nhóm mời họ
                    if (!party.isEmpty() && !myName.isEmpty()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Finds party members configured in NST Auto nhóm (PhongGroup).
     */
    @SuppressWarnings("unchecked")
    public List<String> getPartyMembers() {
        List<String> members = new ArrayList<>();
        try {
            Object cv = e.field(null, "A", "a", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object item : vec) {
                    if (item instanceof String name && !name.isBlank()) {
                        members.add(name);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return members;
    }

    private void resetTransientCaveRunState() {
        inCaveProgress = false;
        pendingReturnToFarm = false;
        savedFarmMap = -1;
        savedFarmZone = -1;
        savedFarmCommand = "";
    }

    private void captureInitialFarmState() {
        if ((inCaveProgress || pendingReturnToFarm) && savedFarmMap > 0 && savedFarmMap != 27 && !isCaveMapId(savedFarmMap)) {
            return;
        }
        capturingInitialFarm = true;
        try {
            resetTransientCaveRunState();
            LegacyEngine.LiveStats cur = e.liveStats();
            int curMap = cur != null ? cur.mapId() : getMapId();
            int curZone = cur != null ? cur.zone() : 0;
            int rMap = e.resumeMapId();
            int rZone = e.resumeZone();
            if (rMap > 0 && rMap != 27 && !isCaveMapId(rMap) && !e.isVillage(rMap)) {
                savedFarmMap = rMap;
                savedFarmZone = rZone >= 0 ? rZone : curZone;
            } else if (curMap > 0 && curMap != 27 && !isCaveMapId(curMap) && !e.isVillage(curMap)) {
                savedFarmMap = curMap;
                savedFarmZone = curZone;
            } else if (e.gear() != null && e.gear().farmMap() > 0 && e.gear().farmMap() != 27 && !isCaveMapId(e.gear().farmMap())) {
                savedFarmMap = e.gear().farmMap();
                savedFarmZone = e.gear().farmZone() >= 0 ? e.gear().farmZone() : 20;
            } else if (rMap > 0 && rMap != 27 && !isCaveMapId(rMap)) {
                savedFarmMap = rMap;
                savedFarmZone = rZone >= 0 ? rZone : curZone;
            }
            String cmd = e.autoTaskCommand();
            if (cmd != null && !cmd.isEmpty()) savedFarmCommand = cmd;
            if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";
            saveSettings();
        } finally {
            capturingInitialFarm = false;
        }
    }

    /**
     * Main autonomous sequence for Cave / Dungeon run.
     */
    private void runSequence() {
        try {
            runStartTime = System.currentTimeMillis();
            startMessageIndex = e.messages().size();

            // 1. Lưu lại map farm, khu farm và lệnh auto ban đầu (đã capture trước khi running=true)
            currentStep = "Lưu trạng thái farm ban đầu";
            e.notice(String.format("[HANG ĐỘNG] Bắt đầu tiến trình. Map farm: %d, Khu: %d, Lệnh: '%s'.",
                    savedFarmMap, savedFarmZone, savedFarmCommand));

            // Tắt auto farm hiện tại
            e.legacyCommand("p");
            Thread.sleep(400);

            // 2. Di chuyển về Trường Haruna (map 27) với hỗ trợ tự động hồi sinh nếu chết
            currentStep = "Đang chạy về Trường Haruna (map 27)";
            e.notice("[HANG ĐỘNG] Đang di chuyển về Trường Haruna...");
            if (!travelToHarunaWithRevive()) {
                e.notice("[HANG ĐỘNG] Không thể di chuyển đến Trường Haruna (map 27).");
                returnToOriginalFarm();
                running = false;
                return;
            }

            boolean amLeader = detectIsLeader();
            LegacyEngine.LiveStats me = e.liveStats();
            String myName = me != null ? me.name() : "";
            int myLevel = me != null ? me.level() : 0;
            boolean isSolo = isSoloCave(myLevel);

            if (isSolo) {
                // Hang 6x (Lv 60-69) là hang cá nhân đi 1 mình, không cần đợi ai cả
                e.notice(String.format("[HANG ĐỘNG] Nhân vật Lv %d đi Hang 6x (Hang cá nhân 1 mình) -> Tự động mở và vào hang ngay, không cần đợi nhóm!", myLevel));
                currentStep = "Hang 6x cá nhân: Mở cửa và vào hang";
                talkKanataOpenCave();
                Thread.sleep(1200);

            } else if (amLeader) {
                activeLeaderName = myName;
                caveDoorOpenedTime = 0;
                activeCaveOption = -1;
                // 3. Tập kết tại Trường Haruna & Trưởng nhóm kiểm tra thành viên
                currentStep = "Tập kết tại Haruna (Chờ thành viên nhóm)";
                e.notice("[HANG ĐỘNG] Vai trò: TRƯỞNG NHÓM. Đang kiểm tra các thành viên trong nhóm...");
                List<String> partyMembers = getPartyMembers();

                long disconnectDeadline = -1; // Chỉ đếm ngược khi có thành viên bị disconnect
                long maxWaitTotalDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(7);

                while (running && !e.isClosed() && System.currentTimeMillis() < maxWaitTotalDeadline) {
                    boolean allReady = true;
                    boolean hasBusyMember = false;
                    boolean hasDisconnectedMember = false;
                    String busyMemberName = "";
                    String discMemberName = "";

                    for (String member : partyMembers) {
                        if (member.equalsIgnoreCase(myName)) continue;
                        CaveRuntime memRuntime = ACTIVE_RUNTIMES.get(member);
                        if (memRuntime != null) {
                            LegacyEngine.LiveStats memStats = memRuntime.e.liveStats();
                            int memLevel = memStats != null ? memStats.level() : 0;
                            // Thành viên cấp 6x tự đi hang 6x một mình -> bỏ qua không cần đợi
                            if (isSoloCave(memLevel)) continue;

                            // 1. Kiểm tra thành viên có đang bận tại làng hoặc PK âm không
                            if (memRuntime.isBusyAtVillageOrPk()) {
                                hasBusyMember = true;
                                busyMemberName = member;
                                allReady = false;
                                break; // Chờ thành viên bận hoàn thành xong
                            }

                            // 2. Kiểm tra nếu thành viên chưa đến Trường Haruna (map 27)
                            if (memStats == null || memStats.mapId() != 27) {
                                if (memRuntime.e.isClosed() || !memRuntime.e.ready()) {
                                    hasDisconnectedMember = true;
                                    discMemberName = member;
                                    allReady = false;
                                } else {
                                    // Đang di chuyển về Haruna
                                    allReady = false;
                                }
                            }
                        } else {
                            // Thành viên không online / bị disconnect
                            hasDisconnectedMember = true;
                            discMemberName = member;
                            allReady = false;
                        }
                    }

                    if (allReady) {
                        e.notice("[HANG ĐỘNG] Tất cả thành viên trong nhóm đã có mặt đầy đủ tại Haruna!");
                        break;
                    }

                    if (hasBusyMember) {
                        // Thành viên đang làm việc ở làng hoặc PK âm -> Chờ đến khi họ xong, KHÔNG đếm 30s
                        disconnectDeadline = -1;
                        currentStep = "Chờ thành viên '" + busyMemberName + "' hoàn tất tại làng/PK âm";
                        Thread.sleep(1500);
                        continue;
                    }

                    if (hasDisconnectedMember) {
                        // Thành viên bị disconnect -> Bắt đầu đếm ngược tối đa 30s
                        if (disconnectDeadline < 0) {
                            disconnectDeadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(maxWaitSeconds);
                            e.notice(String.format("[HANG ĐỘNG] Thành viên '%s' bị disconnect -> Chờ tối đa %ds để kết nối lại...", discMemberName, maxWaitSeconds));
                        } else if (System.currentTimeMillis() >= disconnectDeadline) {
                            e.notice(String.format("[HANG ĐỘNG] Đã chờ thành viên disconnect quá %ds. Trưởng nhóm tiến hành mở cửa hang cho những người có mặt!", maxWaitSeconds));
                            break;
                        }
                        currentStep = String.format("Chờ thành viên disconnect (%ds)", Math.max(0, (int)((disconnectDeadline - System.currentTimeMillis()) / 1000)));
                        Thread.sleep(1000);
                        continue;
                    }

                    // Thành viên đang trên đường di chuyển về Haruna
                    currentStep = "Chờ thành viên di chuyển về Haruna";
                    Thread.sleep(1000);
                }

                // 4. Trưởng nhóm Mở cửa hang động tại NPC Kanata
                currentStep = "Mở cửa hang động tại NPC Kanata";
                talkKanataOpenCave();
                caveDoorOpenedTime = System.currentTimeMillis();
                Thread.sleep(1500);

            } else {
                e.notice("[HANG ĐỘNG] Vai trò: THÀNH VIÊN. Đang chờ trưởng nhóm mở cửa hang động (không gửi packet trước)...");
                currentStep = "Chờ trưởng nhóm mở cửa hang";
                // Thành viên chờ server thông báo trưởng nhóm đã mở cửa hang, tuyệt đối không spam packet
                long waitLeaderDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(7);
                while (running && !e.isClosed() && System.currentTimeMillis() < waitLeaderDeadline) {
                    if (isInCaveMap()) break;
                    if (isCaveDoorOpenedNotice()) {
                        e.notice("[HANG ĐỘNG] Server thông báo trưởng nhóm đã mở cửa hang! Bắt đầu vào hang...");
                        break;
                    }
                    Thread.sleep(1000);
                }
                // Delay ngẫu nhiên một chút trước khi vào để tránh tất cả thành viên gửi packet cùng 1 mili-giây
                Thread.sleep(200 + (long)(Math.random() * 400));
            }

            executeCaveFightAndReturn();

        } catch (InterruptedException ignored) {
            e.notice("[HANG ĐỘNG] Tiến trình bị ngắt.");
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi tiến trình hang động: " + t.getMessage());
        } finally {
            running = false;
        }
    }

    /**
     * Tiến trình chiến đấu trong hang động, nhận rương và khôi phục farm ban đầu.
     */
    private void executeCaveFightAndReturn() throws Exception {
        boolean wasReentering = inCaveProgress;
        // 5. Vào hang động tại NPC Kanata (chậm rãi, có khoảng chờ 3s giữa các lần, tránh spam packet gây disconnect)
        currentStep = "Vào hang động";
        long enterDeadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(45);
        int enterAttempts = 0;
        while (running && !e.isClosed() && !isInCaveMap() && System.currentTimeMillis() < enterDeadline && enterAttempts < 6) {
            enterAttempts++;
            talkKanataEnterCave();
            long waitEnd = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < waitEnd && !isInCaveMap() && running && !e.isClosed()) {
                Thread.sleep(200);
            }
        }

        if (!running || e.isClosed()) {
            return;
        }

        if (!isInCaveMap()) {
            inCaveProgress = false;
            saveSettings();
            if (wasReentering) {
                e.notice("[HANG ĐỘNG] Hang động đã đóng trong lúc mất mạng -> Thử nhận rương tại Kanata trước khi về bãi gốc...");
                if (getMapId() == 27 || travelToHarunaWithRevive()) {
                    talkKanataClaimChest();
                    cavesCompletedToday++;
                    saveSettings();
                }
            } else {
                e.notice("[HANG ĐỘNG] Không thể vào hang động. Kết thúc lượt.");
            }
            returnToOriginalFarm();
            return;
        }

        // 6. Đã vào hang động -> Bật Tàn Sát ('ts') qua legacyCommand để không ghi đè resumeMapId bên ngoài!
        inCaveProgress = true;
        if (runStartTime <= 0) runStartTime = System.currentTimeMillis();
        saveSettings();
        currentStep = "Chiến đấu trong hang động (Tàn sát)";
        e.notice("[HANG ĐỘNG] Đã vào hang động thành công! Bật Tàn sát.");
        e.legacyCommand("ts");

        // 7. Giám sát trận đánh trong hang động
        // Tự động chuyển phòng qua cG.c, tiêu diệt quái/boss.
        // Hang động NSO có thời hạn tối đa 60 phút. Khi hoàn thành hang hoặc hết giờ,
        // máy chủ (server) sẽ TỰ ĐỘNG đưa tất cả nhân vật ra lại Trường Haruna (map 27).
        // TUYỆT ĐỐI KHÔNG tự ý dùng lệnh 'hr' hoặc thoát hang giữa chừng!
        long caveMaxDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(65);
        int harunaConfirmedSeconds = 0;
        int unknownOutsideSeconds = 0;
        long lastStatusNotice = System.currentTimeMillis();

        while (running && !e.isClosed() && System.currentTimeMillis() < caveMaxDeadline) {
            Thread.sleep(1000);

            if (e.isDead()) {
                e.reviveIfDead();
            }

            int curMap = getMapId();

            if (isCaveMapId(curMap)) {
                // Đang trong các phòng của hang động -> Tiếp tục đánh, reset các bộ đếm thoát hang
                harunaConfirmedSeconds = 0;
                unknownOutsideSeconds = 0;

                // Watchdog an toàn: nếu trong phòng hang mà task bị tắt thì bật lại ts
                if (!e.isDead()) {
                    try {
                        Object activeTask = e.field(null, "A", "a", e.type("c"));
                        if (activeTask == null) {
                            e.legacyCommand("ts");
                        }
                    } catch (Throwable ignored) {}
                }

                // Định kỳ mỗi 3 phút thông báo tiến trình đánh hang để người dùng theo dõi
                if (System.currentTimeMillis() - lastStatusNotice >= TimeUnit.MINUTES.toMillis(3)) {
                    lastStatusNotice = System.currentTimeMillis();
                    e.notice(String.format("[HANG ĐỘNG] Đang đánh quái trong hang (Map %d)...", curMap));
                }
            } else if (curMap == 27) {
                // Đang ở Trường Haruna. Server tự động đưa ra Haruna khi hoàn thành hang hoặc hết giờ.
                // Phải xác nhận liên tục ít nhất 5 giây để đảm bảo không phải do lag map
                harunaConfirmedSeconds++;
                if (harunaConfirmedSeconds >= 5) {
                    e.notice("[HANG ĐỘNG] Server đã kết thúc hang động và dịch chuyển nhân vật về Trường Haruna!");
                    break;
                }
            } else if (curMap > 0) {
                // Nhân vật ở một bản đồ khác (ví dụ bị chết văng về làng lưu tọa độ do server đá ra)
                unknownOutsideSeconds++;
                if (unknownOutsideSeconds >= 15) {
                    e.notice(String.format("[HANG ĐỘNG] Nhân vật đã ở ngoài hang (Map %d) liên tục 15s. Kết thúc lượt.", curMap));
                    break;
                }
            }
            // Nếu curMap == -1 (đang chuyển cửa giữa các phòng hang động), bỏ qua không đếm thoát hang
        }

        // QUAN TRỌNG: Nếu thoát vòng lặp do mất kết nối (e.isClosed()) hoặc bị dừng (stop),
        // PHẢI return ngay để giữ nguyên inCaveProgress = true phục vụ vào lại hang khi Reconnect!
        if (!running || e.isClosed()) {
            return;
        }

        // Tắt tàn sát khi đã ra khỏi hang
        e.legacyCommand("p");
        Thread.sleep(500);

        // Đảm bảo nhân vật có mặt tại Trường Haruna (map 27) để nhận rương
        // Nếu đã ở Haruna (curMap == 27), tuyệt đối không gọi travelToHarunaWithRevive() để tránh spam lệnh 'hr'
        if (getMapId() != 27) {
            e.notice("[HANG ĐỘNG] Đang di chuyển về Trường Haruna để kiểm tra và nhận rương...");
            travelToHarunaWithRevive();
        }
        if (!running || e.isClosed()) {
            return;
        }

        // 8. Thử vào lại hang 1 lần tại NPC Kanata để chắc chắn hang đã kết thúc / server từ chối / hết lượt
        currentStep = "Xác nhận kết thúc hang tại NPC Kanata";
        boolean ended = verifyCaveEndedAtKanata();
        if (!running || e.isClosed()) {
            return;
        }
        if (!ended && isInCaveMap()) {
            e.notice("[HANG ĐỘNG] Nhân vật vẫn vào lại được hang động -> Tiếp tục chiến đấu trong hang!");
            inCaveProgress = true;
            e.legacyCommand("ts");
            executeCaveFightAndReturn();
            return;
        }

        // 9. Gặp NPC Kanata nhận phần thưởng rương hang động
        inCaveProgress = false;
        pendingReturnToFarm = true;
        saveSettings();
        currentStep = "Gặp NPC Kanata nhận rương hang động";
        e.notice("[HANG ĐỘNG] Đã ra khỏi hang. Đang gặp NPC Kanata để nhận rương hang động...");
        talkKanataClaimChest();
        Thread.sleep(2000);

        cavesCompletedToday++;
        saveSettings();
        e.notice(String.format("[HANG ĐỘNG] Đã hoàn thành lượt đi hang %d/2 hôm nay!", cavesCompletedToday));

        // 10. Khôi phục trạng thái up ban đầu (die về làng rồi gm ra bãi)
        returnToOriginalFarm();

        currentStep = "Hoàn tất lượt hang động";
        e.notice("[HANG ĐỘNG] Hoàn tất lượt đi hang động!");
    }

    /**
     * Thử vào lại hang 1 lần tại NPC Kanata sau khi ra Haruna để kiểm tra chắc chắn
     * hang đã kết thúc / hết lượt trước khi nhận rương phần thưởng.
     */
    public boolean verifyCaveEndedAtKanata() {
        try {
            int beforeMsgCount = e.messages().size();
            moveToKanata();
            e.notice("[HANG ĐỘNG] Thử vào lại hang tại NPC Kanata để xác nhận trạng thái hang động...");
            talkKanataEnterCave();

            // Chờ phản hồi từ server trong 2.5 giây
            long waitEnd = System.currentTimeMillis() + 2500;
            String serverFeedback = null;
            while (System.currentTimeMillis() < waitEnd && !e.isClosed()) {
                Thread.sleep(250);
                if (isInCaveMap()) {
                    return false;
                }
                var screen = e.screen();
                if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen)) {
                    String title = screen.title();
                    if (title != null && !title.isEmpty()) {
                        serverFeedback = title.replace("\n", " ").trim();
                        if (screen.options() != null && !screen.options().isEmpty()) {
                            e.choose(screen.revision(), 0, "");
                        }
                        break;
                    }
                }
                List<String> msgs = e.messages();
                for (int i = beforeMsgCount; i < msgs.size(); i++) {
                    String m = msgs.get(i);
                    if (m != null && !m.startsWith("[HANG ĐỘNG]") && !m.startsWith("[PBE")) {
                        serverFeedback = m;
                        break;
                    }
                }
                if (serverFeedback != null) break;
            }

            if (serverFeedback != null) {
                e.notice(String.format("[HANG ĐỘNG] Server phản hồi: '%s' -> Xác nhận hang đã kết thúc!", serverFeedback));
            } else {
                e.notice("[HANG ĐỘNG] Không thể vào lại hang -> Xác nhận hang đã kết thúc.");
            }
            return true;
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi kiểm tra xác nhận hang: " + t.getMessage());
            return true;
        }
    }

    /**
     * Quay xe lại Trường Haruna để vào hang động khi phát hiện thông báo trưởng nhóm mở hang.
     */
    private synchronized void startTurnaroundThread() {
        if (isInCaveMap()) return;
        if (executionThread != null && executionThread.isAlive()) {
            executionThread.interrupt();
        }
        captureInitialFarmState();
        pendingReturnToFarm = false;
        runStartTime = System.currentTimeMillis();
        saveSettings();
        running = true;
        currentStep = "Quay xe về Haruna vào hang";
        executionThread = e.newThread("pbe-cave-turnaround-" + System.currentTimeMillis(), () -> {
            try {
                e.legacyCommand("p");
                Thread.sleep(400);

                currentStep = "Quay xe: Chạy về Trường Haruna (map 27)";
                e.notice("[HANG ĐỘNG] Đang quay lại Trường Haruna để vào hang...");
                if (!travelToHarunaWithRevive()) {
                    e.notice("[HANG ĐỘNG] Không thể quay lại Trường Haruna.");
                    returnToOriginalFarm();
                    return;
                }
                executeCaveFightAndReturn();
            } catch (InterruptedException ignored) {
                e.notice("[HANG ĐỘNG] Tiến trình quay lại hang bị ngắt.");
            } catch (Throwable t) {
                e.notice("[HANG ĐỘNG] Lỗi quay lại hang: " + t.getMessage());
            } finally {
                running = false;
            }
        });
        executionThread.start();
    }

    /**
     * Di chuyển về Haruna (map 27) với cơ chế tự động hồi sinh nếu chết giữa đường.
     */
    public boolean travelToHarunaWithRevive() {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(90);
        while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            if (getMapId() == 27) return true;

            try {
                e.legacyCommand("hr");
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(27, -1)) return true;
            } catch (Throwable ignored) {}

            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            if (getMapId() == 27) return true;

            try {
                e.legacyCommand("gm27");
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(27, -1)) return true;
            } catch (Throwable ignored) {}
        }
        return getMapId() == 27;
    }

    /**
     * Kiểm tra thông báo từ server xác nhận trưởng nhóm đã mở cửa hang động.
     * Quy tắc bắt buộc: Phải chứa ĐỦ CẢ 2 CỤM TỪ (không dùng phép HOẶC đơn lẻ):
     * 1. "đã mở cửa hang động sau trường cấp" (hoặc không dấu "da mo cua hang dong sau truong cap")
     * 2. "vào báo danh tại kanata" (hoặc không dấu "vao bao danh tai kanata")
     */
    public static boolean isServerCaveOpenNotice(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[hang động]") || lower.startsWith("[nvhn]") || lower.startsWith("[đập đồ")) {
            return false;
        }
        boolean phrase1 = lower.contains("đã mở cửa hang động sau trường cấp") || lower.contains("da mo cua hang dong sau truong cap");
        boolean phrase2 = lower.contains("vào báo danh tại kanata") || lower.contains("vao bao danh tai kanata");
        return phrase1 && phrase2;
    }

    /**
     * Nhận sự kiện thông báo thời gian thực từ máy chủ (LegacyEngine.onServerNotice).
     */
    public void onNotice(String text) {
        if (text == null) return;
        if (!isServerCaveOpenNotice(text)) return;

        long now = System.currentTimeMillis();
        caveDoorOpenedTime = now;

        // Parse cấp hang động
        try {
            java.util.regex.Matcher mat = java.util.regex.Pattern.compile("cấp\\s*(\\d+)").matcher(text.toLowerCase(Locale.ROOT));
            if (mat.find()) {
                int lvl = Integer.parseInt(mat.group(1));
                activeCaveOption = getCaveOptionIndexForLevel(lvl);
            }
        } catch (Throwable ignored) {}

        // Parse tên trưởng nhóm
        try {
            java.util.regex.Matcher lmat = java.util.regex.Pattern.compile("(?:server:\\s*)?([^:\\s]+)\\s+(?:đã|da)\\s+mở cửa hang").matcher(text.toLowerCase(Locale.ROOT));
            if (lmat.find()) {
                activeLeaderName = lmat.group(1);
            }
        } catch (Throwable ignored) {}

        // Nếu nhân vật là thành viên, chưa đi đủ 2 lượt hôm nay, và không ở trong hang
        if (enabled && cavesCompletedToday < 2 && !isInCaveMap() && !detectIsLeader()) {
            if (running) {
                // Nếu đang rút về hoặc đang tự sát về làng
                if (pendingReturnToFarm || currentStep.contains("Quay lại map treo") || currentStep.contains("Tự sát") || currentStep.contains("Chưa chạy")) {
                    e.notice("[HANG ĐỘNG] Nhận được thông báo trưởng nhóm mở hang! Hủy việc quay lại map treo -> Quay xe về Haruna vào hang ngay!");
                    startTurnaroundThread();
                }
            } else {
                // Nếu đang treo ở bãi farm hoặc vừa về map farm
                e.notice("[HANG ĐỘNG] Nhận được thông báo trưởng nhóm mở hang! Tạm dừng farm -> Di chuyển về Haruna vào hang ngay!");
                startTurnaroundThread();
            }
        }
    }

    /**
     * Kiểm tra xem trưởng nhóm đã mở cửa hang động chưa.
     */
    public boolean isCaveDoorOpenedNotice() {
        if (caveDoorOpenedTime >= runStartTime && (System.currentTimeMillis() - caveDoorOpenedTime) < TimeUnit.MINUTES.toMillis(5)) {
            return true;
        }
        List<String> msgs = e.messages();
        int from = Math.max(startMessageIndex, Math.max(0, msgs.size() - 40));
        for (int i = from; i < msgs.size(); i++) {
            String m = msgs.get(i);
            if (isServerCaveOpenNotice(m)) {
                if (activeCaveOption <= 0) {
                    try {
                        java.util.regex.Matcher mat = java.util.regex.Pattern.compile("cấp\\s*(\\d+)").matcher(m.toLowerCase(Locale.ROOT));
                        if (mat.find()) {
                            int lvl = Integer.parseInt(mat.group(1));
                            activeCaveOption = getCaveOptionIndexForLevel(lvl);
                        }
                    } catch (Throwable ignored) {}
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Tự sát (die) để trở về nơi lưu tọa độ gốc, sau đó gm ra map và khu đang treo để tiếp tục auto.
     */
    private void returnToOriginalFarm() {
        try {
            int targetMap = savedFarmMap;
            int targetZone = savedFarmZone;
            if (targetMap <= 0 || targetMap == 27 || isCaveMapId(targetMap)) {
                int rMap = e.resumeMapId();
                if (rMap > 0 && rMap != 27 && !isCaveMapId(rMap) && !e.isVillage(rMap)) {
                    targetMap = rMap;
                    targetZone = e.resumeZone() >= 0 ? e.resumeZone() : 20;
                } else if (e.gear() != null && e.gear().farmMap() > 0 && e.gear().farmMap() != 27 && !isCaveMapId(e.gear().farmMap())) {
                    targetMap = e.gear().farmMap();
                    targetZone = e.gear().farmZone() >= 0 ? e.gear().farmZone() : 20;
                }
                if (targetMap > 0 && targetMap != 27 && !isCaveMapId(targetMap)) {
                    savedFarmMap = targetMap;
                    savedFarmZone = targetZone;
                    saveSettings();
                    e.notice(String.format("[HANG ĐỘNG] Khôi phục bãi cày từ bộ nhớ dự phòng: Map %d, Khu %d.", targetMap, targetZone));
                } else {
                    e.notice(String.format("[HANG ĐỘNG] Cảnh báo: Không có map gốc hợp lệ để quay lại (savedFarmMap=%d) -> Giữ nguyên vị trí hiện tại.", savedFarmMap));
                    return;
                }
            }
            if (savedFarmCommand == null || savedFarmCommand.isEmpty()) {
                savedFarmCommand = "ts";
            }
            currentStep = String.format("Tự sát về nơi lưu tọa độ để quay lại map treo %d", savedFarmMap);
            e.notice(String.format("[HANG ĐỘNG] Tự sát về nơi lưu tọa độ trước khi gm ra map treo %d khu %d...", savedFarmMap, savedFarmZone));

            // 1. Tự sát (die) để chết và hồi sinh về nơi lưu tọa độ gốc (làng)
            e.legacyCommand("die");
            long dieDeadline = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < dieDeadline && !e.isClosed()) {
                if (e.isDead()) {
                    e.reviveIfDead();
                } else if (getMapId() != 27 && getMapId() > 0) {
                    // Đã hồi sinh về làng thành công
                    break;
                }
                Thread.sleep(500);
            }

            // Kiểm tra: nếu vẫn còn ở Haruna (do lag hoặc chưa die), thử lại lệnh die
            if (getMapId() == 27) {
                e.notice("[HANG ĐỘNG] Nhân vật vẫn ở Haruna -> Thử lại lệnh die về làng...");
                e.legacyCommand("die");
                Thread.sleep(1000);
                if (e.isDead()) {
                    e.reviveIfDead();
                    Thread.sleep(600);
                }
            }

            // Đảm bảo nhân vật đã sống lại hoàn toàn trước khi gm ra map treo
            for (int k = 0; k < 10 && e.isDead() && !e.isClosed(); k++) {
                e.reviveIfDead();
                Thread.sleep(500);
            }

            // 2. Từ nơi lưu tọa độ gốc, gm ra map treo
            currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
            e.notice(String.format("[HANG ĐỘNG] Đang quay lại map treo %d, khu %d...", savedFarmMap, savedFarmZone));
            long gmDeadline = System.currentTimeMillis() + 30000;
            while (getMapId() != savedFarmMap && System.currentTimeMillis() < gmDeadline && !e.isClosed()) {
                if (e.isDead()) {
                    e.reviveIfDead();
                    Thread.sleep(500);
                }
                e.legacyCommand("gm" + savedFarmMap);
                e.waitForLocation(savedFarmMap, -1);
                Thread.sleep(1000);
            }

            // 3. Đổi khu và bật lại lệnh auto ban đầu
            if (getMapId() == savedFarmMap) {
                int effectiveZone = savedFarmZone;
                if (savedFarmZone >= 0) {
                    if (!e.switchZoneWithRetry(savedFarmMap, savedFarmZone, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs, () -> !e.isClosed())) {
                        int curZone = e.currentZoneDirect();
                        if (curZone >= 0) {
                            effectiveZone = curZone;
                            e.notice(String.format("[HANG ĐỘNG] Chuyển khu %d thất bại sau 3 lần thử -> tiếp tục auto tại khu hiện tại %d!",
                                    savedFarmZone, curZone));
                        }
                    }
                }
                Thread.sleep(500);
                final int restoreZone = effectiveZone;
                final boolean fallbackApplied = savedFarmZone >= 0 && restoreZone != savedFarmZone;
                e.resumeLocation(savedFarmMap, savedFarmZone);
                e.resumeAutoTask(savedFarmCommand);
                e.submit(() -> e.invokeLegacyAutoCommand(savedFarmCommand, savedFarmMap, restoreZone, fallbackApplied)).get(10, TimeUnit.SECONDS);
                e.notice(String.format("[HANG ĐỘNG] Đã khôi phục tác vụ '%s' tại map %d khu %d!",
                        savedFarmCommand, savedFarmMap, restoreZone));
            } else {
                e.notice(String.format("[HANG ĐỘNG] Không thể quay lại map treo %d.", savedFarmMap));
            }
        } catch (Throwable ignored) {
        } finally {
            if (!e.isClosed()) {
                resetTransientCaveRunState();
                saveSettings();
            }
        }
    }

    /**
     * Lấy mapId hiện tại một cách trực tiếp từ cG.a, không qua liveStats (tránh lỗi transient null khi nhặt đồ trong combat).
     */
    public int getMapId() {
        try {
            Object val = e.field(null, "cG", "a", short.class);
            if (val instanceof Short s) return s.intValue();
            if (val instanceof Number n) return n.intValue();
        } catch (Throwable ignored) {}
        try {
            LegacyEngine.LiveStats cur = e.liveStatsLite();
            if (cur != null) return cur.mapId();
        } catch (Throwable ignored) {}
        return -1;
    }

    private List<String> parseTimeListCached(String raw) {
        if (Objects.equals(raw, cachedScheduleRaw)) {
            return cachedScheduleList;
        }
        List<String> parsed = List.copyOf(parseTimeList(raw));
        cachedScheduleList = parsed;
        cachedScheduleRaw = raw;
        return parsed;
    }

    /**
     * Kiểm tra mapId có thuộc các map hang động (3x - 9x) trong NSO hay không:
     * - Hang 3x: 91, 92, 93
     * - Hang 4x: 94, 95, 96, 97
     * - Hang 5x: 105, 106, 107, 108, 109
     * - Hang 6x: 114, 115, 116
     * - Hang 7x: 125, 126, 127, 128
     * - Hang 9x: 157, 158, 159
     */
    public static boolean isCaveMapId(int mapId) {
        if (mapId >= 91 && mapId <= 93) return true;
        if (mapId >= 94 && mapId <= 97) return true;
        if (mapId >= 105 && mapId <= 109) return true;
        if (mapId >= 114 && mapId <= 116) return true;
        if (mapId >= 125 && mapId <= 128) return true;
        if (mapId >= 157 && mapId <= 159) return true;
        return false;
    }

    /**
     * Checks if current character map is inside a cave.
     */
    public boolean isInCaveMap() {
        int mapId = getMapId();
        if (mapId < 0) return false;
        if (isCaveMapId(mapId)) return true;
        try {
            Object res = e.call(null, "cG", "d", boolean.class, new Class<?>[]{int.class}, mapId);
            if (res instanceof Boolean b && b) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks if current map is the final boss room of the cave.
     */
    public boolean isFinalCaveRoom() {
        int curMap = getMapId();
        if (curMap < 0 || !isCaveMapId(curMap)) return false;
        if (curMap == 93 || curMap == 97 || curMap == 109 || curMap == 116 || curMap == 128 || curMap == 159) {
            return true;
        }
        try {
            int next = (Integer) e.call(null, "cG", "c", int.class, new Class<?>[]{int.class}, curMap);
            return next <= 0;
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks if all monsters in the current cave room are cleared.
     */
    public boolean isRoomCleared() {
        try {
            Object monsters = e.field(null, "bP", "a", e.type("cv"));
            if (monsters instanceof Vector<?> vec) {
                return vec.isEmpty();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Finds NPC Kanata template ID dynamically in current map, fallback to 0.
     */
    public int findKanataNpcId() {
        try {
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                // Ưu tiên 1: Tìm theo tên NPC Kanata
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        String name = (String) e.field(be, "be", "a", String.class);
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (name != null && (name.toLowerCase(Locale.ROOT).contains("kanata") || name.toLowerCase(Locale.ROOT).contains("sau trường"))) {
                            return templateId;
                        }
                    }
                }
                // Ưu tiên 2: Tìm NPC có templateId == 0 (Kanata tiêu chuẩn)
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (templateId == 0) {
                            return 0;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0; // Standard Kanata template ID in NSO is 0
    }

    /**
     * Di chuyển sát lại NPC Kanata tại Trường Haruna (Map 27) trong phạm vi 30 pixels.
     * Cực kỳ quan trọng: Server NSO có cơ chế Distance Check, nếu đứng xa > 80 pixels
     * thì server sẽ bỏ qua hoặc từ chối packet tương tác mở menu / nhận thưởng!
     */
    public boolean moveToKanata() {
        try {
            int kanataId = findKanataNpcId();
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    Object npc = e.call(null, "bP", "b", e.type("cE"), new Class<?>[]{int.class}, kanataId);
                    if (npc == null) {
                        Object cv = e.field(null, "bP", "n", e.type("cv"));
                        if (cv instanceof Vector<?> vec) {
                            for (Object obj : vec) {
                                if (obj == null) continue;
                                Object be = e.field(obj, "cE", "a", e.type("be"));
                                if (be != null) {
                                    String name = (String) e.field(be, "be", "a", String.class);
                                    int templateId = (Integer) e.field(be, "be", "a", int.class);
                                    if (templateId == kanataId || (name != null && (name.toLowerCase(Locale.ROOT).contains("kanata") || name.toLowerCase(Locale.ROOT).contains("sau trường")))) {
                                        npc = obj;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    if (npc == null) {
                        future.complete(false);
                        return;
                    }
                    int nx = (Integer) e.field(npc, "aL", "a", int.class);
                    int ny = (Integer) e.field(npc, "aL", "b", int.class);
                    Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                    if (me != null) {
                        int px = (Integer) e.field(me, "aL", "a", int.class);
                        int py = (Integer) e.field(me, "aL", "b", int.class);
                        int dist = Math.max(Math.abs(px - nx), Math.abs(py - ny));
                        if (dist > 30) {
                            e.notice(String.format("[HANG ĐỘNG] Di chuyển tới Kanata: Player=(%d,%d) -> Kanata=(%d,%d) [kc: %dpx]", px, py, nx, ny, dist));
                        } else {
                            e.notice(String.format("[HANG ĐỘNG] Đồng bộ vị trí sát Kanata: Player=(%d,%d), Kanata=(%d,%d) [kc: %dpx]", px, py, nx, ny, dist));
                        }
                        Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                        if (service != null) {
                            try { e.call(service, "bK", "b", void.class, new Class<?>[]{int.class, int.class}, nx, ny); } catch (Throwable ignored) {}
                        }
                        try { e.call(null, "aL", "a", boolean.class, new Class<?>[]{int.class, int.class}, nx, ny); } catch (Throwable ignored) {}
                        e.set(me, "aL", "a", int.class, nx);
                        e.set(me, "aL", "b", int.class, ny);
                        try { e.set(me, "aL", "a", e.type("cE"), npc); } catch (Throwable ignored) {}
                        future.complete(true);
                        return;
                    }
                    future.complete(false);
                } catch (Throwable t) {
                    future.complete(false);
                }
            });
            boolean res = future.get(3, TimeUnit.SECONDS);
            if (res) {
                Thread.sleep(700);
            } else {
                Thread.sleep(200);
            }
            return res;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Nhận diện một vật phẩm có phải là Rương hang động (Rương may mắn 272, Rương tinh xảo 282, Rương ma quái 647...) hay không.
     */
    public static boolean isCaveChest(LegacyEngine.LiveItem item) {
        if (item == null) return false;
        int id = item.id();
        // 272 = Rương may mắn (Hang 3x, 4x), 282 = Rương tinh xảo (Hang 5x, 6x, 7x), 647 = Rương ma quái (Hang 9x)
        if (id == 272 || id == 282 || id == 647) {
            return true;
        }
        if (item.name() != null) {
            String name = item.name().toLowerCase(Locale.ROOT);
            if (name.contains("rương may mắn") || name.contains("rương tinh xảo")
                    || name.contains("rương ma quái") || name.contains("rương hang động")
                    || (name.contains("rương") && (name.contains("hang") || name.contains("may mắn") || name.contains("tinh xảo")))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Đếm tổng số lượng Rương hang động đang có trong hành trang (túi đồ).
     */
    public int countCaveChestsInBag() {
        try {
            LegacyEngine.LiveStats stats = e.liveStats();
            if (stats != null && stats.bag() != null) {
                int count = 0;
                for (LegacyEngine.LiveItem item : stats.bag()) {
                    if (item != null && isCaveChest(item)) {
                        count += Math.max(1, item.quantity());
                    }
                }
                return count;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    /**
     * Kiểm tra định kỳ (theo Menu 15 "Tự động -> Dùng rương hang động", mặc định 60 phút):
     * Nếu trong túi có rương hang động và đủ điều kiện rương còn > 5 ô trống thì tự động mở
     * cho đến khi <= 5 ô trống rồi dừng, chờ chu kỳ tiếp theo mới mở tiếp.
     */
    public void checkPeriodicChestOpening() {
        if (!e.periodicCaveChestEnabled() || e.isClosed() || !e.ready() || !e.isOnline()) return;
        if (openingChests.get() || running || isWaitingChestReward) return;
        long now = System.currentTimeMillis();
        if (now - lastPeriodicChestCheckAt < 1000L) return;
        lastPeriodicChestCheckAt = now;

        long intervalMs = Math.max(1, e.periodicCaveChestIntervalMinutes()) * 60_000L;
        long lastAttempt = e.lastPeriodicCaveChestAttemptAt();
        if (lastAttempt > 0 && now - lastAttempt < intervalMs) return;

        if (e.isDead()) return;
        if (e.dailyQuest() != null && e.dailyQuest().isRunning()) return;
        if (e.gear() != null && (e.gear().isBusyWithVillage() || e.gear().isPausingAuto())) return;
        if (e.trade() != null && (e.trade().isTrading() || e.trade().isPausingAuto())) return;
        var curScreen = e.screen();
        if (curScreen != null && (curScreen.form() != null || curScreen.inputOwner() != null)) return;

        int chests = countCaveChestsInBag();
        if (chests <= 0) return;

        Thread existing = periodicChestThread;
        if (existing != null && existing.isAlive()) return;

        e.setPeriodicCaveChestAttemptAt(now);
        Thread t = e.newThread("pbe-periodic-cave-chest-" + now, () -> {
            try {
                autoUseCaveChests();
            } finally {
                if (periodicChestThread == Thread.currentThread()) {
                    periodicChestThread = null;
                }
            }
        });
        periodicChestThread = t;
        t.start();
    }

    /**
     * Tự động sử dụng Rương hang động (Rương may mắn 272, Rương tinh xảo 282, Rương ma quái 647...)
     * Điều kiện: Chỉ sử dụng khi hành trang còn > 5 ô trống (freeSlots > 5).
     * Khi số ô trống <= 5, dừng lại ngay lập tức để tránh đầy túi.
     */
    public int autoUseCaveChests() {
        return e.withContext(this::autoUseCaveChestsInternal);
    }

    private int autoUseCaveChestsInternal() {
        if (!openingChests.compareAndSet(false, true)) {
            return 0;
        }
        int openedCount = 0;
        try {
            int initialChests = countCaveChestsInBag();
            if (initialChests <= 0) {
                return 0;
            }

            LegacyEngine.LiveStats initialStats = e.liveStats();
            int initBagCap = initialStats != null ? initialStats.bagCapacity() : 0;
            int initBagUsed = initialStats != null ? initialStats.bagUsed() : 0;
            int initFree = initBagCap - initBagUsed;

            if (initFree <= 5) {
                e.setPeriodicCaveChestAttemptAt(System.currentTimeMillis());
                String cooldownNote = e.periodicCaveChestEnabled()
                        ? String.format(" Chờ %d phút sau sẽ kiểm tra mở tiếp.", e.periodicCaveChestIntervalMinutes())
                        : "";
                e.notice(String.format("[HANG ĐỘNG] Hành trang chỉ còn %d ô trống (<= 5 ô trống, đã dùng %d/%d ô) -> Không mở %d rương để tránh đầy túi.%s",
                        initFree, initBagUsed, initBagCap, initialChests, cooldownNote));
                return 0;
            }

            e.notice(String.format("[HANG ĐỘNG] Tìm thấy %d rương hang động trong hành trang (%d ô trống). Bắt đầu tự động mở rương...",
                    initialChests, initFree));

            int maxIterations = 100;
            int lastTargetSlot = -1;
            int lastTargetQty = -1;
            int lastFreeSlots = -1;
            int consecutiveSlotFailures = 0;

            for (int iter = 0; iter < maxIterations && !e.isClosed(); iter++) {
                LegacyEngine.LiveStats stats = e.liveStats();
                if (stats == null || stats.bagCapacity() <= 0) {
                    break;
                }

                int bagCap = stats.bagCapacity();
                int bagUsed = stats.bagUsed();
                int freeSlots = bagCap - bagUsed;

                if (freeSlots <= 5) {
                    e.notice(String.format("[HANG ĐỘNG] Dừng mở rương: Hành trang chỉ còn %d ô trống (<= 5 ô trống, đã dùng %d/%d ô).",
                            freeSlots, bagUsed, bagCap));
                    break;
                }

                // Tìm rương hang động trong túi
                LegacyEngine.LiveItem targetChest = null;
                if (stats.bag() != null) {
                    for (LegacyEngine.LiveItem item : stats.bag()) {
                        if (item != null && isCaveChest(item)) {
                            targetChest = item;
                            break;
                        }
                    }
                }

                if (targetChest == null) {
                    // Đã dùng hết rương trong túi
                    break;
                }

                int slot = targetChest.slot();
                int qty = targetChest.quantity();
                if (slot == lastTargetSlot && qty == lastTargetQty && freeSlots == lastFreeSlots) {
                    consecutiveSlotFailures++;
                    if (consecutiveSlotFailures >= 3) {
                        e.notice(String.format("[HANG ĐỘNG] Thử mở rương tại ô %d không đổi trạng thái sau 3 lần. Tạm dừng mở rương.", slot));
                        break;
                    }
                } else {
                    lastTargetSlot = slot;
                    lastTargetQty = qty;
                    lastFreeSlots = freeSlots;
                    consecutiveSlotFailures = 0;
                }

                String chestName = targetChest.name() != null ? targetChest.name() : ("Rương #" + targetChest.id());
                e.notice(String.format("[HANG ĐỘNG] Mở %s tại ô %d (còn %d ô trống)...", chestName, slot, freeSlots));

                // Gửi lệnh dùng vật phẩm: bK.f(slot)
                final int fSlot = slot;
                e.submit(() -> {
                    try {
                        Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                        if (service != null) {
                            e.call(service, "bK", "f", void.class, new Class<?>[]{int.class}, fSlot);
                        }
                    } catch (Throwable t) {
                        e.notice("[HANG ĐỘNG] Lỗi gọi bK.f(" + fSlot + "): " + t.getMessage());
                    }
                });

                openedCount++;

                // Chờ server xử lý cập nhật túi đồ
                Thread.sleep(450);

                // Đóng dialog nếu có
                var screen = e.screen();
                if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen)) {
                    dismissDialogSafely(screen);
                }
            }

            int remainingChests = countCaveChestsInBag();
            if (remainingChests > 0) {
                e.setPeriodicCaveChestAttemptAt(System.currentTimeMillis());
            }
            if (openedCount > 0) {
                if (remainingChests == 0) {
                    e.notice(String.format("🎉 [HANG ĐỘNG] Đã mở thành công toàn bộ rương hang động (đã mở %d rương)!", openedCount));
                } else {
                    String cooldownNote = e.periodicCaveChestEnabled()
                            ? String.format(" Chờ %d phút sau mở tiếp.", e.periodicCaveChestIntervalMinutes())
                            : "";
                    e.notice(String.format("🎁 [HANG ĐỘNG] Đã mở %d rương hang động. Còn lại: %d rương (hành trang còn <= 5 ô trống).%s",
                            openedCount, remainingChests, cooldownNote));
                }
            }
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi trong quá trình tự động mở rương: " + t.getMessage());
        } finally {
            openingChests.set(false);
        }
        return openedCount;
    }

    private volatile boolean isRequestingKanataMenu = false;
    private volatile boolean isWaitingChestReward = false;
    private CompletableFuture<Integer> kanataMenuLatch = null;
    private volatile int cachedKanataMenuIndex = -1;

    public boolean isKanataFocused() {
        try {
            if (isRequestingKanataMenu) return true;
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            if (me != null) {
                Object focusNpc = e.field(me, "aL", "a", e.type("cE"));
                if (focusNpc != null) {
                    Object be = e.field(focusNpc, "cE", "a", e.type("be"));
                    if (be != null) {
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        return templateId == 0 || templateId == findKanataNpcId();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean beforeReceive(Protocol.Packet packet) {
        if (e.isClosed()) return true;
        if (packet.command() == 40) {
            // Chặn gói cmd 40 khi đang tương tác với Kanata để bytecode không tự auto-click menu 0
            if (isRequestingKanataMenu || isWaitingChestReward || isKanataFocused()) {
                parseKanataMenuPacket40(packet);
                return false;
            }
        }
        return true;
    }

    private void parseKanataMenuPacket40(Protocol.Packet packet) {
        try {
            var input = packet.reader();
            List<String> dynamicOptions = new ArrayList<>();
            while (input.available() > 0) {
                try {
                    String opt = input.readUTF();
                    if (opt != null) dynamicOptions.add(opt);
                } catch (java.io.EOFException e) {
                    break;
                }
            }

            int dynamicCount = dynamicOptions.size();
            e.notice(String.format("[HANG ĐỘNG] Nhận gói Opcode 40 từ Kanata (%d mục: %s)", dynamicCount, dynamicOptions));

            // Nếu server gửi menu cấp 2 khi đang chờ nhận rương
            if (isWaitingChestReward) {
                for (int i = 0; i < dynamicOptions.size(); i++) {
                    String opt = dynamicOptions.get(i).toLowerCase(Locale.ROOT);
                    if (opt.contains("nhận") || opt.contains("thưởng") || opt.contains("rương") || opt.contains("thành tích")) {
                        final int claimSubOpt = i;
                        e.notice(String.format("[HANG ĐỘNG] Server gửi sub-menu qua Opcode 40 -> Gửi chọn '%s' (optCode=%d)",
                                dynamicOptions.get(i), claimSubOpt));
                        final int kanataId = findKanataNpcId();
                        final int parentMenu = cachedKanataMenuIndex >= 0 ? cachedKanataMenuIndex : 2;
                        e.submit(() -> {
                            try {
                                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class},
                                        kanataId, parentMenu, claimSubOpt);
                            } catch (Throwable ignored) {}
                        });
                        return;
                    }
                }
            }

            int foundIdx = -1;
            // 1. Tìm xem "Hoạt động sau trường" có nằm trong danh sách động từ Opcode 40 không
            for (int i = 0; i < dynamicOptions.size(); i++) {
                String opt = dynamicOptions.get(i).toLowerCase(Locale.ROOT);
                if (opt.contains("hoạt động sau trường") || opt.contains("sau trường") || opt.contains("hang động") || opt.contains("nhận thưởng")) {
                    foundIdx = i;
                    break;
                }
            }

            // 2. Nếu không có trong danh sách động, tìm index tĩnh trong be.a của NPC Kanata
            if (foundIdx < 0) {
                int staticIdx = findStaticKanataCaveMenuIndex();
                if (staticIdx >= 0) {
                    foundIdx = dynamicCount + staticIdx;
                }
            }

            if (foundIdx < 0) {
                foundIdx = dynamicCount + 2;
            }

            cachedKanataMenuIndex = foundIdx;
            e.notice(String.format("[HANG ĐỘNG] Dò động thành công -> actIdx='Hoạt động sau trường' là %d", foundIdx));

            if (kanataMenuLatch != null && !kanataMenuLatch.isDone()) {
                kanataMenuLatch.complete(foundIdx);
            }
        } catch (Throwable t) {
            if (kanataMenuLatch != null && !kanataMenuLatch.isDone()) {
                kanataMenuLatch.complete(2);
            }
        }
    }

    public int resolveKanataMenuIndex() {
        // Kiểm tra screen trước
        try {
            var screen = e.screen();
            if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String lbl = opts.get(i).label();
                    if (lbl != null) {
                        String lower = lbl.toLowerCase(Locale.ROOT);
                        if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                            return i;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (cachedKanataMenuIndex >= 0) {
            return cachedKanataMenuIndex;
        }

        try {
            int kanataId = findKanataNpcId();
            kanataMenuLatch = new CompletableFuture<>();
            isRequestingKanataMenu = true;

            // Gửi Packet 40 (bK.h(kanataId)) để mở phiên tương tác NPC trên server
            e.submit(() -> {
                try {
                    Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                    if (service != null) {
                        e.call(service, "bK", "h", void.class, new Class<?>[]{int.class}, kanataId);
                    }
                } catch (Throwable ignored) {}
            });

            Integer idx = kanataMenuLatch.get(2000, TimeUnit.MILLISECONDS);
            if (idx != null && idx >= 0) {
                cachedKanataMenuIndex = idx;
                return cachedKanataMenuIndex;
            }
        } catch (Throwable ignored) {
        } finally {
            isRequestingKanataMenu = false;
        }

        int fallback = findStaticKanataCaveMenuIndex();
        if (fallback < 0) fallback = 2;
        cachedKanataMenuIndex = fallback;
        e.notice(String.format("[HANG ĐỘNG] Opcode 40 không phản hồi -> Dùng fallback: actIdx=%d", fallback));
        return fallback;
    }

    public int findStaticKanataCaveMenuIndex() {
        try {
            int kanataId = findKanataNpcId();
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (templateId == kanataId || templateId == 0) {
                            String[][] menus = (String[][]) e.field(be, "be", "a", String[][].class);
                            if (menus != null) {
                                for (int i = 0; i < menus.length; i++) {
                                    if (menus[i] != null && menus[i].length > 0) {
                                        e.notice(String.format("[HANG ĐỘNG] Kanata menu[%d]: %s", i, Arrays.toString(menus[i])));
                                        for (int j = 0; j < menus[i].length; j++) {
                                            String s = menus[i][j];
                                            if (s != null) {
                                                String lower = s.toLowerCase(Locale.ROOT);
                                                if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                                                    return i;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 2;
    }

    public int findKanataClaimSubOptionIndex(int actIdx) {
        try {
            int kanataId = findKanataNpcId();
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (templateId == kanataId || templateId == 0) {
                            String[][] menus = (String[][]) e.field(be, "be", "a", String[][].class);
                            if (menus != null) {
                                // 1. Thử tìm trong đúng hàng actIdx nếu hợp lệ
                                if (actIdx >= 0 && actIdx < menus.length && menus[actIdx] != null) {
                                    String[] row = menus[actIdx];
                                    for (int k = 1; k < row.length; k++) {
                                        if (row[k] != null) {
                                            String lower = row[k].toLowerCase(Locale.ROOT);
                                            if (lower.contains("nhận") || lower.contains("thưởng") || lower.contains("thành tích") || lower.contains("rương")) {
                                                e.notice(String.format("[HANG ĐỘNG] Khớp mục nhận thưởng '%s' ở subOption=%d (hàng actIdx=%d)", row[k], k - 1, actIdx));
                                                return k - 1;
                                            }
                                        }
                                    }
                                }
                                // 2. Nếu actIdx bị lệch (do dynamicCount), quét toàn bộ các hàng có title 'sau trường'/'hang động'
                                for (int i = 0; i < menus.length; i++) {
                                    String[] row = menus[i];
                                    if (row == null || row.length == 0) continue;
                                    String title = row[0] != null ? row[0].toLowerCase(Locale.ROOT) : "";
                                    if (title.contains("hoạt động sau trường") || title.contains("sau trường") || title.contains("hang động")) {
                                        for (int k = 1; k < row.length; k++) {
                                            if (row[k] != null) {
                                                String lower = row[k].toLowerCase(Locale.ROOT);
                                                if (lower.contains("nhận") || lower.contains("thưởng") || lower.contains("thành tích") || lower.contains("rương")) {
                                                    e.notice(String.format("[HANG ĐỘNG] Khớp mục nhận thưởng '%s' ở subOption=%d (quét hàng %d: %s)", row[k], k - 1, i, title));
                                                    return k - 1;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0; // Mặc định sub-option 0 là Nhận thưởng
    }

    /**
     * Quét chuỗi tìm index của menu cha "Hoạt động sau trường" tại NPC Kanata:
     * - Dò động qua resolveKanataMenuIndex().
     */
    public int findKanataCaveMenuIndex() {
        return resolveKanataMenuIndex();
    }

    /**
     * Checks if this character runs a solo cave (Hang 6x: Level 60-69).
     * Hang 6x requires going alone, without waiting for any party members.
     */
    public static boolean isSoloCave(int level) {
        return level >= 60 && level <= 69;
    }

    /**
     * Returns cave index in NPC Kanata menu:
     * NPC Kanata -> Menu 2: "Hoạt động sau trường"
     * 0 = Nhận thưởng (Rương hang động)
     * 1 = Cấp 35 (Level 30-39)
     * 2 = Cấp 45 (Level 40-49)
     * 3 = Cấp 55 (Level 50-59)
     * 4 = Cấp 65 (Level 60-69)
     * 5 = Cấp 75 (Level 70-89)
     * 6 = Cấp 95 (Level 90+)
     */
    public int getCaveOptionIndexForLevel(int level) {
        if (level < 40) return 1;
        if (level < 50) return 2;
        if (level < 60) return 3;
        if (level < 70) return 4;
        if (level < 90) return 5;
        return 6;
    }

    /**
     * Party Leader opens cave door at NPC Kanata.
     * Clicks NPC Kanata (packet 40) -> Menu (Hoạt động sau trường) -> Option caveOpt (Cấp hang).
     */
    public void talkKanataOpenCave() {
        try {
            int kanataId = findKanataNpcId();
            LegacyEngine.LiveStats cur = e.liveStats();
            int level = cur != null ? cur.level() : 40;
            int caveOpt = getCaveOptionIndexForLevel(level);

            moveToKanata();
            int actIdx = findKanataCaveMenuIndex();

            // 1. Thử click option UI nếu menu NPC Kanata đang mở trên màn hình
            var screen = e.screen();
            if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String lbl = opts.get(i).label();
                    if (lbl != null) {
                        String lower = lbl.toLowerCase(Locale.ROOT);
                        if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            break;
                        }
                    }
                }
                screen = e.screen();
                if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                    opts = screen.options();
                    String targetLevelStr = String.valueOf(level / 10 * 10 + 5);
                    for (int i = 0; i < opts.size(); i++) {
                        String lbl = opts.get(i).label();
                        if (lbl != null && (lbl.contains(targetLevelStr) || lbl.contains(String.valueOf(level / 10) + "x"))) {
                            e.choose(screen.revision(), i, "");
                            caveDoorOpenedTime = System.currentTimeMillis();
                            activeCaveOption = caveOpt;
                            e.notice("[HANG ĐỘNG] Trưởng nhóm đã click mở cửa hang động (Cấp " + level + ", mục " + caveOpt + ").");
                            return;
                        }
                    }
                }
            }

            // 2. Gửi packet trực tiếp bP.a — KHÔNG gọi bP.e vì cG.e() auto-click menu 0
            final int fActIdx = actIdx;
            e.submit(() -> {
                // Menu actIdx: Hoạt động sau trường, Option caveOpt: Cấp hang (1-6)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, fActIdx, caveOpt);
            }).get(5, TimeUnit.SECONDS);

            caveDoorOpenedTime = System.currentTimeMillis();
            activeCaveOption = caveOpt;
            e.notice("[HANG ĐỘNG] Trưởng nhóm đã yêu cầu mở cửa hang động (Cấp " + level + ", mục " + caveOpt + ").");
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi mở cửa hang: " + t.getMessage());
        }
    }

    /**
     * Member or leader enters cave at NPC Kanata.
     */
    public void talkKanataEnterCave() {
        try {
            int kanataId = findKanataNpcId();
            LegacyEngine.LiveStats cur = e.liveStats();
            int level = cur != null ? cur.level() : 40;
            int caveOpt = activeCaveOption > 0 ? activeCaveOption : getCaveOptionIndexForLevel(level);

            moveToKanata();
            int actIdx = findKanataCaveMenuIndex();

            // 1. Thử click option UI nếu menu NPC Kanata đang mở trên màn hình
            var screen = e.screen();
            if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String lbl = opts.get(i).label();
                    if (lbl != null) {
                        String lower = lbl.toLowerCase(Locale.ROOT);
                        if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            break;
                        }
                    }
                }
                screen = e.screen();
                if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                    opts = screen.options();
                    String targetLevelStr = String.valueOf(level / 10 * 10 + 5);
                    for (int i = 0; i < opts.size(); i++) {
                        String lbl = opts.get(i).label();
                        if (lbl != null && (lbl.contains(targetLevelStr) || lbl.contains(String.valueOf(level / 10) + "x"))) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            return;
                        }
                    }
                }
            }

            // 2. Gửi packet trực tiếp bP.a — KHÔNG gọi bP.e vì cG.e() auto-click menu 0
            final int fActIdx = actIdx;
            e.submit(() -> {
                // Vào hang động: Menu actIdx (Hoạt động sau trường), Option caveOpt (Cấp hang)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, fActIdx, caveOpt);
            }).get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    /**
     * Gặp NPC Kanata tại Trường Haruna để đánh giá thành tích và nhận rương hang động.
     * Quy trình chuẩn:
     * 1. moveToKanata() di chuyển sát NPC Kanata (< 30px)
     * 2. Gửi bP.e(kanataId) mở phiên menu
     * 3. Quét String tìm index menu "Hoạt động sau trường" (findKanataCaveMenuIndex)
     * 4. Gửi bP.a(kanataId, actIdx, 0) để nhận thưởng
     * 5. Chờ tính toán thành tích (tối đa 10s) -> Bấm xác nhận nhận thưởng trên bảng thành tích
     * 6. Sau 1s xác nhận, kiểm tra phản hồi từ server:
     *    - Nếu server gửi thông báo ("Bạn đã nhận được rương...") hoặc rương trong túi tăng -> thành công, tiếp tục workflow
     *    - Nếu chưa thấy thông báo / chưa có rương -> thử lại tối đa 3 lần.
     */
    public static boolean isBotInternalLog(String msg) {
        if (msg == null) return true;
        String trimmed = msg.trim();
        return trimmed.startsWith("[HANG ĐỘNG]")
                || trimmed.startsWith("[NVHN]")
                || trimmed.startsWith("[PBE")
                || trimmed.startsWith("[AS50]")
                || trimmed.startsWith("[GIAO DỊCH]")
                || trimmed.startsWith("[ĐẬP ĐỒ]")
                || trimmed.startsWith("🚀 [HANG ĐỘNG]")
                || trimmed.startsWith("🚀 [NVHN]");
    }

    public void dismissDialogSafely(LegacyEngine.Screen scr) {
        if (scr == null || scr.options() == null || scr.options().isEmpty()) return;
        List<LegacyEngine.Option> opts = scr.options();
        int closeOpt = -1;
        for (int i = 0; i < opts.size(); i++) {
            String lbl = opts.get(i).label();
            if (lbl != null) {
                String lower = lbl.toLowerCase(Locale.ROOT);
                if (lower.contains("đóng") || lower.contains("hủy") || lower.contains("quay lại") || lower.contains("thoát")) {
                    closeOpt = i;
                    break;
                }
            }
        }
        if (closeOpt < 0) closeOpt = 0;
        try {
            e.choose(scr.revision(), closeOpt, "");
        } catch (Throwable ignored) {}
    }

    public void received(Protocol.Packet packet) {
        if (e.isClosed()) return;
        if (packet.command() == 38 || packet.command() == 39) {
            try {
                var in = packet.reader();
                short npcId = in.readShort();
                String text = in.readUTF();
                int kanataId = findKanataNpcId();
                if (npcId == kanataId || npcId == 0) {
                    e.notice("[HANG ĐỘNG] Kanata phản hồi: " + text);
                    onKanataMessageReceived(text);
                }
            } catch (Throwable ignored) {}
        }
    }

    public void onServerDialog(String text, Object... commands) {
        if (text == null || text.isEmpty()) return;
        onKanataMessageReceived(text);
    }

    private volatile String latestKanataResponse = null;

    private void onKanataMessageReceived(String text) {
        if (text == null) return;
        latestKanataResponse = text;
    }

    /**
     * Gặp NPC Kanata tại Trường Haruna để đánh giá thành tích và nhận rương hang động.
     * Quy trình:
     * 1. moveToKanata() di chuyển sát NPC Kanata (< 30px)
     * 2. Quét String tìm index menu "Hoạt động sau trường" (findKanataCaveMenuIndex)
     * 3. Gửi bP.a(kanataId, actIdx, 0) để nhận thưởng
     * 4. Chờ tính toán thành tích (tối đa 8s) -> Bấm xác nhận nhận thưởng trên bảng thành tích (nếu có)
     * 5. Kiểm tra phản hồi thực sự từ server:
     *    - Rương trong túi tăng (countCaveChestsInBag()) HOẶC server chat xác nhận nhận được rương
     *    - Bỏ qua toàn bộ log nội bộ của bot
     *    - Nếu Kanata từ chối (đã nhận / chưa xong / đầy túi) thì dừng hoặc đóng an toàn, không báo thành công ảo!
     */
    public void talkKanataClaimChest() {
        talkKanataClaimChest(false);
    }

    public void talkKanataClaimChest(boolean manual) {
        e.withContext(() -> {
            talkKanataClaimChestInternal(manual);
            return null;
        });
    }

    private void talkKanataClaimChestInternal(boolean manual) {
        try {
            if (!manual) {
                // Giãn cách ngẫu nhiên 0.5s - 2.5s theo tên tài khoản để tránh tất cả các acc gửi đồng thời
                long stagger = (Math.abs(Objects.toString(e.characterName(), "").hashCode()) % 5) * 500L;
                Thread.sleep(500 + stagger);
            }

            e.reviveIfDead();

            if (getMapId() != 27) {
                e.notice("[HANG ĐỘNG] Nhân vật chưa ở Trường Haruna (map 27). Đang di chuyển về Haruna...");
                travelToHarunaWithRevive();
            }

            LegacyEngine.LiveStats stats = e.liveStats();
            if (stats != null && stats.bagCapacity() > 0 && stats.bagUsed() >= stats.bagCapacity()) {
                e.notice(String.format("[HANG ĐỘNG] CẢNH BÁO: Hành trang đã đầy (%d/%d ô). Vui lòng dọn túi nếu không nhận được rương!",
                        stats.bagUsed(), stats.bagCapacity()));
            }

            int kanataId = findKanataNpcId();
            int initialChests = countCaveChestsInBag();
            int maxAttempts = 3;
            boolean claimSuccess = false;

            for (int attempt = 1; attempt <= maxAttempts && !e.isClosed(); attempt++) {
                e.reviveIfDead();
                latestKanataResponse = null;
                int beforeMsgCount = e.messages().size();
                long revBefore = e.screen() != null ? e.screen().revision() : 0;

                // 1. Di chuyển sát lại NPC Kanata tại Haruna (< 30px)
                moveToKanata();

                // 2. Dò động menuIdx qua Opcode 40/63 hoặc tĩnh
                cachedKanataMenuIndex = -1;
                int actIdx = resolveKanataMenuIndex();
                if (actIdx < 0) actIdx = 2;
                int optCode = findKanataClaimSubOptionIndex(actIdx);

                e.notice(String.format("[HANG ĐỘNG] (Lần %d/%d) Bắt đầu chuỗi nhận thưởng Kanata (kanataId=%d, actIdx=%d, optCode=%d)...",
                        attempt, maxAttempts, kanataId, actIdx, optCode));

                // 3. Gửi chuỗi tương tác nhận thưởng chuẩn NSO:
                isWaitingChestReward = true;
                final int fActIdx = actIdx;
                final int fOptCode = optCode;
                try {
                    // Bước 3a: Gửi Packet 29 chọn Menu actIdx ("Hang động sau trường") để server mở sub-menu
                    e.submit(() -> {
                        try {
                            e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, fActIdx, 0);
                        } catch (Throwable t) {
                            e.notice("[HANG ĐỘNG] Lỗi gọi native bP.a mở menu hang động: " + t.getMessage());
                        }
                    }).get(3, TimeUnit.SECONDS);

                    Thread.sleep(350);

                    // Bước 3b: Gửi Packet 29 chọn subOption ("Nhận thưởng", thường là 0) để server gọi reviewDungeon()
                    e.submit(() -> {
                        try {
                            e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, fOptCode, 0);
                        } catch (Throwable t) {
                            e.notice("[HANG ĐỘNG] Lỗi gọi native bP.a chọn nhận thưởng: " + t.getMessage());
                        }
                    }).get(3, TimeUnit.SECONDS);

                    Thread.sleep(350);

                    // Bước 3c: Gửi Packet REWARD_PB (Opcode -82) qua bK.E() để server gọi rewardDungeon() phát rương vào hành trang
                    e.submit(() -> {
                        try {
                            Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                            if (service != null) {
                                e.call(service, "bK", "E", void.class, new Class<?>[0]);
                            }
                        } catch (Throwable t) {
                            e.notice("[HANG ĐỘNG] Lỗi gọi bK.E() nhận rương: " + t.getMessage());
                        }
                    }).get(3, TimeUnit.SECONDS);

                    e.notice(String.format("[HANG ĐỘNG] (Lần %d/%d) Đã gửi chuỗi lệnh nhận thưởng (Menu %d -> Sub %d -> REWARD_PB). Đang chờ phản hồi...",
                            attempt, maxAttempts, fActIdx, fOptCode));

                    // 4. Chờ server tính toán thành tích và hiển thị kết quả (tối đa 8s)
                    long calcDeadline = System.currentTimeMillis() + 8000;
                    boolean boardClicked = false;
                    boolean permanentRejection = false;
                    String rejectionReason = null;

                    while (System.currentTimeMillis() < calcDeadline && !e.isClosed()) {
                        Thread.sleep(250);

                        // 4a. Kiểm tra túi đồ trước: nếu số lượng rương tăng -> thành công ngay lập tức!
                        int currentChests = countCaveChestsInBag();
                        if (currentChests > initialChests) {
                            claimSuccess = true;
                            e.notice(String.format("🚀 [HANG ĐỘNG] Đã nhận thành công Rương hang động vào hành trang (Tổng: %d rương)!", currentChests));
                            break;
                        }

                        // 4b. Kiểm tra hộp thoại từ server (chỉ xử lý screen mới sau revBefore)
                        var bScreen = e.screen();
                        if (bScreen != null && bScreen.revision() > revBefore && !DailyQuestRuntime.isClientRootMenu(bScreen)) {
                            String title = bScreen.title();
                            String lowerTitle = title != null ? title.toLowerCase(Locale.ROOT) : "";
                            List<LegacyEngine.Option> opts = bScreen.options();

                            // Kiểm tra xem đây có phải là hộp thoại từ chối / lỗi không
                            boolean isRejection = lowerTitle.contains("chưa hoàn thành")
                                    || lowerTitle.contains("đã nhận thưởng")
                                    || lowerTitle.contains("đã nhận rồi")
                                    || lowerTitle.contains("không đủ chỗ")
                                    || lowerTitle.contains("hành trang")
                                    || lowerTitle.contains("đầy túi")
                                    || lowerTitle.contains("không có quyền")
                                    || lowerTitle.contains("không thể nhận");

                            if (isRejection) {
                                rejectionReason = title != null ? title.replace("\n", " ").trim() : "Bị từ chối";
                                e.notice("[HANG ĐỘNG] Kanata từ chối: " + rejectionReason);
                                dismissDialogSafely(bScreen);
                                revBefore = bScreen.revision();
                                if (lowerTitle.contains("đã nhận") || lowerTitle.contains("chưa hoàn thành") || lowerTitle.contains("không có quyền")) {
                                    permanentRejection = true;
                                }
                                break;
                            }

                            // Kiểm tra xem có phải bảng thành tích hang động không
                            boolean isAchievementBoard = lowerTitle.contains("thành tích")
                                    || lowerTitle.contains("đánh giá")
                                    || lowerTitle.contains("kết quả")
                                    || lowerTitle.contains("điểm")
                                    || lowerTitle.contains("hang động")
                                    || lowerTitle.contains("hoàn thành")
                                    || lowerTitle.contains("thời gian")
                                    || lowerTitle.contains("rương")
                                    || lowerTitle.contains("thưởng")
                                    || lowerTitle.contains("chúc mừng");

                            if (opts != null && !opts.isEmpty()) {
                                int bestOpt = -1;
                                for (int i = 0; i < opts.size(); i++) {
                                    String lbl = opts.get(i).label();
                                    if (lbl != null) {
                                        String lower = lbl.toLowerCase(Locale.ROOT);
                                        if (lower.contains("nhận") || lower.contains("đồng ý") || lower.contains("xác nhận")
                                                || lower.contains("chọn") || lower.contains("ok") || lower.contains("tiếp tục")) {
                                            bestOpt = i;
                                            break;
                                        }
                                    }
                                }
                                if (bestOpt < 0 && opts.size() == 1 && isAchievementBoard) {
                                    String singleLbl = opts.get(0).label() != null ? opts.get(0).label().toLowerCase(Locale.ROOT) : "";
                                    if (!singleLbl.contains("đóng") && !singleLbl.contains("hủy") && !singleLbl.contains("thoát")) {
                                        bestOpt = 0;
                                    }
                                }

                                if (bestOpt >= 0 && !boardClicked) {
                                    String chosenLabel = opts.get(bestOpt).label();
                                    e.choose(bScreen.revision(), bestOpt, "");
                                    e.notice(String.format("[HANG ĐỘNG] Đã nhận được bảng thành tích (%s) -> Bấm '%s' để nhận rương!",
                                            title != null ? title.replace("\n", " ").trim() : "Thành tích", chosenLabel));
                                    revBefore = bScreen.revision();
                                    boardClicked = true;
                                    // Gửi lại bK.E() một lần nữa sau khi bấm bảng thành tích
                                    e.submit(() -> {
                                        try {
                                            Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                                            if (service != null) {
                                                e.call(service, "bK", "E", void.class, new Class<?>[0]);
                                            }
                                        } catch (Throwable ignored) {}
                                    });
                                }
                            }
                        }

                        // 4c. Kiểm tra tin nhắn server gửi về (loại trừ log bot nội bộ)
                        List<String> curMsgs = e.messages();
                        for (int mIdx = Math.max(0, beforeMsgCount); mIdx < curMsgs.size(); mIdx++) {
                            String raw = curMsgs.get(mIdx);
                            if (isBotInternalLog(raw)) continue;
                            String m = raw.toLowerCase(Locale.ROOT);
                            if (m.contains("chưa hoàn thành") || m.contains("đã nhận thưởng") || m.contains("hành trang không đủ") || m.contains("đầy túi")) {
                                rejectionReason = raw;
                                e.notice("[HANG ĐỘNG] Kanata phản hồi: " + raw);
                                if (m.contains("đã nhận") || m.contains("chưa hoàn thành")) {
                                    permanentRejection = true;
                                }
                                break;
                            }
                            if ((m.contains("rương") && (m.contains("hang") || m.contains("may mắn") || m.contains("tinh xảo") || m.contains("ma quái")))
                                    || m.contains("nhận được rương")
                                    || m.contains("phần thưởng hang động")
                                    || (m.contains("nhận được") && m.contains("rương"))) {
                                claimSuccess = true;
                                e.notice("🚀 [HANG ĐỘNG] Server xác nhận: " + raw);
                                break;
                            }
                        }

                        // 4d. Kiểm tra nếu có phản hồi qua Opcode 38/39 hoặc dialog
                        if (latestKanataResponse != null) {
                            String resp = latestKanataResponse;
                            String lowerResp = resp.toLowerCase(Locale.ROOT);
                            if (lowerResp.contains("chưa hoàn thành") || lowerResp.contains("đã nhận thưởng") || lowerResp.contains("hành trang không đủ") || lowerResp.contains("đầy túi")) {
                                rejectionReason = resp;
                                if (lowerResp.contains("đã nhận") || lowerResp.contains("chưa hoàn thành")) {
                                    permanentRejection = true;
                                }
                            }
                        }

                        if (claimSuccess || permanentRejection) break;
                    }

                    if (claimSuccess) break;

                    if (permanentRejection) {
                        e.notice("[HANG ĐỘNG] Dừng nhận thưởng do Kanata từ chối: " + rejectionReason);
                        break;
                    }
                } finally {
                    isWaitingChestReward = false;
                }

                // Nếu sau thời gian chờ chưa có rương và chưa hết lần thử -> Thử lại
                if (attempt < maxAttempts) {
                    e.notice(String.format("[HANG ĐỘNG] Chưa nhận được rương từ Kanata sau lần %d/%d. Đang thử lại...", attempt, maxAttempts));
                    Thread.sleep(1000);
                }
            }

            if (!claimSuccess) {
                e.notice("[HANG ĐỘNG] Đã hoàn tất kiểm tra nhưng chưa nhận được rương tại Kanata. Kết thúc phiên nhận thưởng.");
            } else {
                e.notice("[HANG ĐỘNG] Đã hoàn tất phiên nhận thưởng tại NPC Kanata.");
            }

            // Tự động sử dụng rương nếu có trong hành trang và thỏa mãn điều kiện ô trống (> 5 ô)
            if (autoOpenChest) {
                autoUseCaveChests();
            }
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi nhận thưởng tại NPC Kanata: " + t.getMessage());
        }
    }

    /**
     * Settings UI Form.
     */
    public void settingsForm() {
        Form form = new Form("Cài đặt hang động");

        ChoiceGroup enableGroup = new ChoiceGroup("Tự động đi hang:", 1);
        enableGroup.append("Bật (Đi 2 lần/ngày theo giờ)", null);
        enableGroup.append("Tắt tự động", null);
        enableGroup.setSelectedIndex(enabled ? 0 : 1, true);
        form.append(enableGroup);

        TextField tfTimes = new TextField("Khung giờ đi hang (2 mốc: 12:00,19:00)", scheduleTimes, 100, 0);
        form.append(tfTimes);

        ChoiceGroup roleGroup = new ChoiceGroup("Vai trò đi hang:", 1);
        roleGroup.append("Tự động theo NST", null);
        roleGroup.append("Trưởng nhóm (Mở cửa hang)", null);
        roleGroup.append("Thành viên (Vào theo nhóm)", null);
        roleGroup.setSelectedIndex(roleMode, true);
        form.append(roleGroup);

        TextField tfWait = new TextField("Chờ thành viên (giây, tối đa 30s):", String.valueOf(maxWaitSeconds), 5, 2);
        form.append(tfWait);

        ChoiceGroup chestGroup = new ChoiceGroup("Tự động mở rương sau nhận:", 1);
        chestGroup.append("Bật (Mở khi còn > 5 ô trống)", null);
        chestGroup.append("Tắt tự động mở", null);
        chestGroup.setSelectedIndex(autoOpenChest ? 0 : 1, true);
        form.append(chestGroup);

        form.append("Tiến độ hôm nay: " + cavesCompletedToday + "/2 lượt. Trạng thái: " + currentStep);

        Command saveCmd = new Command("Lưu", 4, 0);
        Command cancelCmd = new Command("Quay lại", 2, 2);
        form.addCommand(saveCmd);
        form.addCommand(cancelCmd);

        form.setCommandListener((cmd, disp) -> {
            try {
                if (cmd == saveCmd) {
                    boolean newEnabled = enableGroup.isSelected(0);
                    String newTimes = tfTimes.getString().trim();
                    int roleIdx = roleGroup.getSelectedIndex();
                    int newWait = 30;
                    try { newWait = Integer.parseInt(tfWait.getString().trim()); } catch (Throwable ignored) {}
                    boolean newAutoOpen = chestGroup.isSelected(0);

                    this.enabled = newEnabled;
                    this.scheduleTimes = newTimes.isEmpty() ? "12:00,19:00" : newTimes;
                    this.roleMode = roleIdx;
                    this.isLeader = (roleIdx == 1);
                    this.maxWaitSeconds = Math.max(5, Math.min(120, newWait));
                    this.autoOpenChest = newAutoOpen;
                    saveSettings();
                    e.notice("[HANG ĐỘNG] Đã lưu cài đặt Auto Hang động thành công.");
                }
                e.rootMenu();
            } catch (Throwable t) {
                e.notice("[HANG ĐỘNG] Lỗi lưu form: " + t.getMessage());
            }
        });

        e.display(form);
    }

    public synchronized void loadSettings() {
        try {
            byte[] bytes = e.record("CaveSettings");
            if (bytes == null) return;
            Properties p = new Properties();
            p.load(new ByteArrayInputStream(bytes));
            if (p.containsKey("enabled")) enabled = Boolean.parseBoolean(p.getProperty("enabled"));
            if (p.containsKey("scheduleTimes")) scheduleTimes = p.getProperty("scheduleTimes");
            if (p.containsKey("roleMode")) {
                roleMode = Integer.parseInt(p.getProperty("roleMode"));
                isLeader = (roleMode == 1);
            } else if (p.containsKey("isLeader")) {
                isLeader = Boolean.parseBoolean(p.getProperty("isLeader"));
                roleMode = isLeader ? 1 : 0;
            }
            if (p.containsKey("maxWaitSeconds")) maxWaitSeconds = Integer.parseInt(p.getProperty("maxWaitSeconds"));
            if (p.containsKey("autoOpenChest")) autoOpenChest = Boolean.parseBoolean(p.getProperty("autoOpenChest"));
            if (p.containsKey("cavesCompletedToday")) cavesCompletedToday = Integer.parseInt(p.getProperty("cavesCompletedToday"));
            if (p.containsKey("lastDayChecked")) lastDayChecked = Integer.parseInt(p.getProperty("lastDayChecked"));
            if (p.containsKey("inCaveProgress")) inCaveProgress = Boolean.parseBoolean(p.getProperty("inCaveProgress"));
            if (p.containsKey("savedFarmMap")) savedFarmMap = Integer.parseInt(p.getProperty("savedFarmMap"));
            if (p.containsKey("savedFarmZone")) savedFarmZone = Integer.parseInt(p.getProperty("savedFarmZone"));
            if (p.containsKey("savedFarmCommand")) savedFarmCommand = p.getProperty("savedFarmCommand");
            if (p.containsKey("pendingReturnToFarm")) pendingReturnToFarm = Boolean.parseBoolean(p.getProperty("pendingReturnToFarm"));
            if (!inCaveProgress && !pendingReturnToFarm) {
                savedFarmMap = -1;
                savedFarmZone = -1;
                savedFarmCommand = "";
            }
            if (p.containsKey("runStartTime")) runStartTime = Long.parseLong(p.getProperty("runStartTime"));
            if (p.containsKey("triggeredToday")) {
                triggeredToday.clear();
                String raw = p.getProperty("triggeredToday", "").trim();
                if (!raw.isEmpty()) {
                    for (String s : raw.split(",")) {
                        if (!s.isBlank()) triggeredToday.add(s.trim());
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public synchronized void saveSettings() {
        try {
            Properties p = new Properties();
            p.setProperty("enabled", String.valueOf(enabled));
            p.setProperty("scheduleTimes", scheduleTimes != null ? scheduleTimes : "12:00,19:00");
            p.setProperty("roleMode", String.valueOf(roleMode));
            p.setProperty("isLeader", String.valueOf(isLeader));
            p.setProperty("maxWaitSeconds", String.valueOf(maxWaitSeconds));
            p.setProperty("autoOpenChest", String.valueOf(autoOpenChest));
            p.setProperty("cavesCompletedToday", String.valueOf(cavesCompletedToday));
            p.setProperty("lastDayChecked", String.valueOf(lastDayChecked));
            p.setProperty("inCaveProgress", String.valueOf(inCaveProgress));
            p.setProperty("savedFarmMap", String.valueOf(savedFarmMap));
            p.setProperty("savedFarmZone", String.valueOf(savedFarmZone));
            p.setProperty("savedFarmCommand", savedFarmCommand != null ? savedFarmCommand : "ts");
            p.setProperty("pendingReturnToFarm", String.valueOf(pendingReturnToFarm));
            p.setProperty("runStartTime", String.valueOf(runStartTime));
            synchronized (triggeredToday) {
                p.setProperty("triggeredToday", String.join(",", triggeredToday));
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            p.store(out, "Cave Settings");
            e.record("CaveSettings", out.toByteArray());
        } catch (Throwable ignored) {}
    }
}
