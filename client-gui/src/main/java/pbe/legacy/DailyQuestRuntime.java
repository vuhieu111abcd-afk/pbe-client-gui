package pbe.legacy;

import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.TextField;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.lang.reflect.Array;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import pbe.Protocol;

/**
 * Automates daily quests (Nhiệm vụ hằng ngày / phụ tuyến - 20 lượt/ngày):
 * 1. Pauses farming, remembers farm map, farm zone, and original home village.
 * 2. Travels to Trường Haruna (map 27) and saves temporary return location via 'ltd'.
 * 3. Interacts with NPC Thầy Riku (ID 25) at Haruna to receive quest.
 * 4. Travels to quest map via 'gm', switches to designated zone (default 18).
 * 5. Uses standard Tàn Sát task targeting quest monster until target count reached.
 *    (Gear filtering, đập đồ riêng, PK negative continue to operate normally).
 * 6. Self-destructs ('die') to instantly revive at Haruna, turns in quest to NPC 25.
 * 7. Repeats up to 20 quests until today's quests are exhausted.
 * 8. Returns to original home village, re-saves 'ltd', returns to farm map/zone,
 *    and resumes the original farming auto command.
 */
public final class DailyQuestRuntime {
    private final LegacyEngine e;
    private volatile boolean enabled = false;
    private volatile String scheduleTimes = "06:00";
    private volatile int questZone = 18;
    private volatile int customHomeVillage = 0; // 0 = auto-detect nearest village
    private volatile boolean running = false;
    private volatile boolean inProgress = false;
    private volatile boolean doneToday = false;
    private volatile boolean harunaLtdSaved = false;
    private volatile boolean pendingReturnToFarm = false;
    private volatile boolean resumingFromReconnect = false;
    private volatile String currentStep = "Chưa chạy";
    private volatile int questsCompletedToday = 0;
    private volatile int lastDayChecked = -1;
    private final Set<String> triggeredToday = Collections.synchronizedSet(new HashSet<>());
    private volatile Thread executionThread;
    private volatile long suppressedByUserUntilMs = 0L;
    private volatile long lastScheduleCheckAt = 0L;
    private volatile String cachedScheduleRaw = null;
    private volatile List<String> cachedScheduleList = List.of("06:00");

    // State preserved during quest sequence
    private volatile int savedFarmMap = -1;
    // Tầng 1: Gốc (Root Farm Profile)
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";
    private volatile int savedHomeMap = -1;
    private volatile boolean savedRemapEnabled = true;
    private volatile boolean farmRestored = false;
    private volatile int startMessageIndex = 0;

    // Tầng 2: Tạm thời cho từng nhiệm vụ (Current Quest Profile)
    private volatile int currentQuestMap = -1;
    private volatile int currentQuestZone = -1;
    private volatile String savedNvhnCommand = "";
    private volatile boolean isFarmingQuest = false;

    // Dò menuIdx động qua Opcode 40 & Bắt phản hồi từ Rikudou
    private volatile int cachedRikuMenuIndex = -1;
    private volatile CompletableFuture<Integer> rikuMenuLatch = null;
    private volatile boolean isRequestingRikuMenu = false;
    private volatile boolean rikudouExhaustedOrIneligible = false;
    private volatile String exhaustedReason = "";
    private volatile String rikuBadMenuFeedback = null;
    private volatile boolean rikuQuestAssignedOrPendingSync = false;
    private volatile boolean loggedRikuStaticMenus = false;
    private volatile long receiveAttemptWaitMs = 3200L;
    private volatile long receiveRetryGapMs = 1000L;
    private volatile long receiveFinalGraceMs = 2500L;

    public int currentQuestMap() { return currentQuestMap; }
    public int currentQuestZone() { return currentQuestZone; }
    public int savedNvhnMap() { return currentQuestMap; }
    public int savedNvhnZone() { return currentQuestZone; }
    public String savedNvhnCommand() { return savedNvhnCommand; }
    public boolean isFarmingQuest() { return isFarmingQuest; }
    public boolean harunaLtdSaved() { return harunaLtdSaved; }
    public boolean pendingReturnToFarm() { return pendingReturnToFarm; }

    public int savedActiveMap() {
        return (inProgress && currentQuestMap > 0) ? currentQuestMap : savedFarmMap;
    }
    public int savedActiveZone() {
        return (inProgress && currentQuestMap > 0 && currentQuestZone >= 0) ? currentQuestZone : savedFarmZone;
    }
    public String savedActiveCommand() {
        return (inProgress && currentQuestMap > 0 && savedNvhnCommand != null && !savedNvhnCommand.isEmpty())
                ? savedNvhnCommand : savedFarmCommand;
    }

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private static int currentDayKey(ZonedDateTime now) {
        return now.getYear() * 1000 + now.getDayOfYear();
    }

    public DailyQuestRuntime(LegacyEngine engine) {
        this.e = engine;
        this.lastDayChecked = currentDayKey(ZonedDateTime.now(VN_ZONE));
        loadSettings();
    }

    public boolean enabled() { return enabled; }
    public void setEnabled(boolean en) {
        this.suppressedByUserUntilMs = 0L;
        this.enabled = en;
        saveSettings();
        e.notice("[NVHN] Tự động làm nhiệm vụ theo giờ: " + (en ? "BẬT (" + scheduleTimes + ")" : "TẮT"));
    }

    public String scheduleTimes() { return scheduleTimes; }
    public void setScheduleTimes(String times) {
        this.suppressedByUserUntilMs = 0L;
        this.scheduleTimes = times == null ? "06:00" : times.trim();
        saveSettings();
        e.notice("[NVHN] Đã đặt giờ làm nhiệm vụ hằng ngày: " + scheduleTimes);
    }

    public int questZone() { return questZone; }
    public void setQuestZone(int zone) {
        this.questZone = Math.max(0, Math.min(30, zone));
        saveSettings();
    }

    public int customHomeVillage() { return customHomeVillage; }
    public void setCustomHomeVillage(int mapId) {
        this.customHomeVillage = Math.max(0, mapId);
        saveSettings();
    }

    public boolean isRunning() { return running; }
    public boolean running() { return running; }
    public boolean isInProgress() { return inProgress; }
    public boolean doneToday() { return doneToday; }
    public void setDoneToday(boolean done) {
        this.doneToday = done;
        this.lastDayChecked = currentDayKey(ZonedDateTime.now(VN_ZONE));
        saveSettings();
    }

    /**
     * Tự động kiểm tra khi bước qua 00:00 ngày mới (giờ Việt Nam):
     * Reset doneToday = false và xóa bộ nhớ đệm nhiệm vụ ngày cũ (n.f = 21, aL.J = 0) trong RAM client
     * để tài khoản treo xuyên đêm không cần reconnect vẫn tự động đi làm NVHN vào sáng hôm sau.
     */
    public ZonedDateTime checkMidnightReset() {
        ZonedDateTime now = ZonedDateTime.now(VN_ZONE);
        int todayKey = currentDayKey(now);
        if (lastDayChecked != todayKey) {
            boolean crossedDay = lastDayChecked > 0;
            lastDayChecked = todayKey;
            doneToday = false;
            questsCompletedToday = 0;
            if (!running) {
                inProgress = false;
                harunaLtdSaved = false;
                pendingReturnToFarm = false;
                isFarmingQuest = false;
                currentQuestMap = -1;
                currentQuestZone = -1;
                savedNvhnCommand = "";
                savedFarmMap = -1;
                savedFarmZone = -1;
                savedFarmCommand = "";
                savedHomeMap = -1;
                farmRestored = false;
            }
            triggeredToday.clear();
            startMessageIndex = e.messages().size();
            if (crossedDay) {
                try {
                    e.submit(() -> {
                        try { e.set(null, "n", "f", int.class, 0); } catch (Throwable ignored) {}
                    });
                } catch (Throwable ignored) {}
                e.notice("[NVHN] Đã qua 00:00 ngày mới -> Tự động reset doneToday = false!");
            }
            saveSettings();
        }
        return now;
    }
    public String currentStep() { return currentStep; }
    public int questsCompletedToday() { return questsCompletedToday; }
    public int savedFarmMap() { return savedFarmMap; }
    public int savedFarmZone() { return savedFarmZone; }
    public String savedFarmCommand() { return savedFarmCommand; }
    public int savedHomeMap() { return savedHomeMap; }

    public boolean shouldResumeOnReconnect() {
        return (inProgress && !doneToday) || pendingReturnToFarm;
    }

    /**
     * Tạm dừng triệt để mọi tác vụ auto ('p', xóa A.a, s.b, hủy luồng chạy map cG.c và cờ PK âm)
     * để nhân vật tuyệt đối không tự chạy đi map treo sau khi hồi sinh ở Haruna.
     */
    public void forceStopAllAutoTasks() {
        try {
            e.resumePkNegative(false);
            if (e.gear() != null) {
                e.gear().yieldToDailyQuest();
            }
            if (e.trade() != null) {
                e.trade().yieldToDailyQuest();
            }
            e.submit(() -> {
                try {
                    if (e.auto50Running() && e.auto50() != null) {
                        e.auto50().stop();
                    }
                } catch (Throwable ignored) {}
                try { e.call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, "p"); } catch (Throwable ignored) {}
                try { e.set(null, "A", "a", e.type("c"), null); } catch (Throwable ignored) {}
                try { e.set(null, "s", "b", e.type("c"), null); } catch (Throwable ignored) {}
                try { e.set(null, "aL", "R", boolean.class, false); } catch (Throwable ignored) {}
                try { e.set(null, "cG", "c", boolean.class, false); } catch (Throwable ignored) {}
                e.cancelActiveGoMap(false);
            }).get(3, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    private void resetTransientQuestRunState() {
        isFarmingQuest = false;
        currentQuestMap = -1;
        currentQuestZone = -1;
        savedNvhnCommand = "";
        harunaLtdSaved = false;
        pendingReturnToFarm = false;
        savedFarmMap = -1;
        savedFarmZone = -1;
        savedFarmCommand = "";
        savedHomeMap = -1;
        farmRestored = false;
    }

    /**
     * Captures Layer 1 farm map, zone, command and home village BEFORE setting inProgress=true
     * so LegacyEngine never reflects stale DailyQuest settings back into savedFarm*.
     */
    private void captureInitialFarmProfile() {
        inProgress = false;
        resetTransientQuestRunState();
        try {
            Object remapVal = e.field(null, "aL", "R", boolean.class);
            if (remapVal instanceof Boolean b) {
                savedRemapEnabled = b;
            }
        } catch (Throwable ignored) {
            savedRemapEnabled = true;
        }
        LegacyEngine.LiveStats cur = e.liveStats();
        int curMap = cur != null ? cur.mapId() : -1;
        int curZone = cur != null ? cur.zone() : -1;
        int resumeMap = e.resumeMapId();
        int resumeZone = e.resumeZone();
        if (resumeMap > 0 && resumeMap != 27 && !CaveRuntime.isCaveMapId(resumeMap) && !e.isVillage(resumeMap)) {
            savedFarmMap = resumeMap;
            savedFarmZone = resumeZone >= 0 ? resumeZone : curZone;
        } else if (curMap > 0 && curMap != 27 && !CaveRuntime.isCaveMapId(curMap) && !e.isVillage(curMap)) {
            savedFarmMap = curMap;
            savedFarmZone = curZone;
        } else if (e.gear() != null && e.gear().farmMap() > 0 && e.gear().farmMap() != 27
                && !CaveRuntime.isCaveMapId(e.gear().farmMap()) && !e.isVillage(e.gear().farmMap())) {
            savedFarmMap = e.gear().farmMap();
            savedFarmZone = e.gear().farmZone() >= 0 ? e.gear().farmZone() : 20;
        } else if (resumeMap > 0 && resumeMap != 27 && !CaveRuntime.isCaveMapId(resumeMap)) {
            savedFarmMap = resumeMap;
            savedFarmZone = resumeZone >= 0 ? resumeZone : curZone;
        } else if (curMap > 0) {
            savedFarmMap = curMap;
            savedFarmZone = curZone;
        }
        String cmd = e.autoTaskCommand();
        if (cmd != null && !cmd.isEmpty()) savedFarmCommand = cmd;
        if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";
        if (savedFarmMap > 0) {
            savedHomeMap = (customHomeVillage > 0) ? customHomeVillage : findNearestVillage(savedFarmMap);
        }
    }

    public synchronized void resumeAfterReconnect() {
        if (running || e.isClosed() || !e.ready()) return;
        if (e.cave() != null && (e.cave().isRunning() || e.cave().shouldResumeOnReconnect())) return;
        forceStopAllAutoTasks();
        if (pendingReturnToFarm && !inProgress) {
            e.notice("[NVHN] Kết nối lại khi đang dở bước khôi phục bãi gốc -> Tạm dừng auto 'p', tiếp tục về làng gốc ltd và ra bãi cày!");
            running = true;
            farmRestored = false;
            executionThread = e.newThread("pbe-daily-quest-return-" + System.currentTimeMillis(), () -> {
                try {
                    long waitMap = System.currentTimeMillis() + 5000;
                    while (!e.isClosed() && (e.liveStats() == null || e.liveStats().mapId() < 0) && System.currentTimeMillis() < waitMap) {
                        Thread.sleep(200);
                    }
                    forceStopAllAutoTasks();
                    returnToOriginalFarm();
                } catch (Throwable ignored) {
                } finally {
                    running = false;
                }
            });
            executionThread.start();
            return;
        }
        if (doneToday) {
            inProgress = false;
            if (harunaLtdSaved && savedFarmMap > 0) {
                pendingReturnToFarm = true;
                saveSettings();
                resumeAfterReconnect();
            } else {
                harunaLtdSaved = false;
                saveSettings();
            }
            return;
        }
        e.notice("[NVHN] Kết nối lại khi inProgress=true -> Tạm dừng auto ('p'), tự sát ('die') hồi sinh về Haruna rồi kiểm tra trạng thái NPC Rikudou!");
        startInternal(true);
    }

    public synchronized void start() {
        suppressedByUserUntilMs = 0L;
        startInternal(inProgress && savedFarmMap > 0);
    }

    private synchronized void startInternal(boolean isReconnect) {
        if (running) {
            e.notice("[NVHN] Tiến trình làm nhiệm vụ hằng ngày đang chạy.");
            return;
        }
        if (e.isClosed() || !e.ready()) {
            e.notice("[NVHN] Client chưa sẵn sàng.");
            return;
        }
        try {
            int prevDay = lastDayChecked;
            checkMidnightReset();
            if (prevDay != lastDayChecked) {
                isReconnect = false;
            }
        } catch (Throwable ignored) {}
        boolean resumeRun = isReconnect && (inProgress || pendingReturnToFarm) && savedFarmMap > 0;
        this.resumingFromReconnect = resumeRun;
        if (!resumeRun) {
            captureInitialFarmProfile();
        }
        running = true;
        inProgress = true;
        saveSettings();
        currentStep = "Khởi động tiến trình";
        executionThread = e.newThread("pbe-daily-quest-" + System.currentTimeMillis(), this::runSequence);
        executionThread.start();
    }

    private synchronized void startScheduledIfDue(boolean reconnect) {
        if (!enabled || running || doneToday || e.isClosed() || !e.ready()) return;
        if (System.currentTimeMillis() < suppressedByUserUntilMs) return;
        if (getClientRemainingQuests() == 0 || isDailyQuestsExhausted()) return;
        if (reconnect && !inProgress) return;
        startInternal(reconnect);
    }

    public void stopByUser() {
        Thread toJoin;
        synchronized (this) {
            suppressedByUserUntilMs = System.currentTimeMillis() + 5_000L;
            if (!running && !inProgress && !pendingReturnToFarm) return;
            running = false;
            inProgress = false;
            harunaLtdSaved = false;
            pendingReturnToFarm = false;
            resumingFromReconnect = false;
            isFarmingQuest = false;
            currentQuestMap = -1;
            currentQuestZone = -1;
            savedNvhnCommand = "";
            cachedRikuMenuIndex = -1;
            rikudouExhaustedOrIneligible = false;
            exhaustedReason = "";
            currentStep = "Đã dừng bởi người dùng";
            toJoin = executionThread;
            executionThread = null;
            saveSettings();
        }
        if (toJoin != null) {
            toJoin.interrupt();
            try {
                toJoin.join(1000);
            } catch (Throwable ignored) {}
        }
        try {
            if (!e.isClosed()) e.command("p");
        } catch (Throwable ignored) {}
        e.notice("[NVHN] Đã dừng tiến trình làm nhiệm vụ hằng ngày.");
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        if (executionThread != null) {
            executionThread.interrupt();
            try {
                executionThread.join(500);
            } catch (Throwable ignored) {}
            executionThread = null;
        }
        try {
            if (!e.isClosed()) e.legacyCommand("p");
        } catch (Throwable ignored) {}
    }

    private boolean isBusyWithOtherActivity() {
        try {
            if (e.cave() != null && (e.cave().isRunning() || e.cave().shouldResumeOnReconnect())) return true;
            if (e.isPkNegativeActive()) return true;
            if (e.trade() != null && e.trade().isTrading()) return true;
            if (e.gear() != null && e.gear().isBusyWithVillage()) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public void checkSchedule() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        long nowMs = System.currentTimeMillis();
        if (nowMs < suppressedByUserUntilMs) return;
        long minInterval = (pendingReturnToFarm || inProgress) ? 250L : 1000L;
        if (nowMs - lastScheduleCheckAt < minInterval) return;
        lastScheduleCheckAt = nowMs;
        try {
            ZonedDateTime now = checkMidnightReset();

            if (pendingReturnToFarm && !inProgress) {
                resumeAfterReconnect();
                return;
            }

            int remaining = getClientRemainingQuests();
            if (doneToday || remaining == 0 || isDailyQuestsExhausted()) {
                if (inProgress) {
                    inProgress = false;
                    doneToday = true;
                    if (harunaLtdSaved && savedFarmMap > 0) {
                        pendingReturnToFarm = true;
                        saveSettings();
                        resumeAfterReconnect();
                    } else {
                        harunaLtdSaved = false;
                        saveSettings();
                    }
                }
                return;
            }

            // Nếu đang bận đi Hang động / PK âm / Giao dịch thì chờ xong mới chạy tiếp
            if (isBusyWithOtherActivity()) {
                return;
            }

            // Trường hợp 1: Tiến trình đang dở dang (inProgress = true) -> Tiếp tục luôn
            if (inProgress) {
                e.notice("[NVHN] Tiếp tục tiến trình dở dang (inProgress=true)...");
                startScheduledIfDue(true);
                return;
            }

            // Trường hợp 2: Kiểm tra đến giờ NVHN (5. Đến giờ NVHN 06:00 - Done today = false?)
            int currentMinutes = now.getHour() * 60 + now.getMinute();
            List<String> list = parseTimeListCached(scheduleTimes);
            boolean timeReachedOrPassed = false;
            String matchedTime = "";
            for (String t : list) {
                String[] parts = t.split(":");
                int h = Integer.parseInt(parts[0]), m = Integer.parseInt(parts[1]);
                int scheduledMinutes = h * 60 + m;
                if (currentMinutes >= scheduledMinutes) {
                    timeReachedOrPassed = true;
                    matchedTime = t;
                    break;
                }
            }

            if (timeReachedOrPassed) {
                e.notice(String.format("[NVHN] Đã đến/qua giờ cài đặt (%s) và hôm nay chưa xong NVHN (doneToday=false) -> Bắt đầu làm nhiệm vụ!",
                        matchedTime));
                startScheduledIfDue(false);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Kiểm tra xem Nhiệm vụ hằng ngày có đang chạy, đang dở dang hoặc đã đến/qua giờ chạy mà chưa xong:
     */
    public boolean shouldYieldToDailyQuest() {
        if (!enabled) return false;
        ZonedDateTime now = checkMidnightReset();
        int remaining = getClientRemainingQuests();
        if (doneToday || remaining == 0 || isDailyQuestsExhausted()) return false;
        if (running || inProgress) return true;

        try {
            int currentMinutes = now.getHour() * 60 + now.getMinute();
            List<String> list = parseTimeListCached(scheduleTimes);
            for (String t : list) {
                String[] parts = t.split(":");
                int h = Integer.parseInt(parts[0]), m = Integer.parseInt(parts[1]);
                int scheduledMinutes = h * 60 + m;
                if (currentMinutes >= scheduledMinutes) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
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

    private List<String> parseTimeList(String raw) {
        if (raw == null || raw.isBlank()) return List.of("06:00");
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
        return result.isEmpty() ? List.of("06:00") : result;
    }

    public static int findNearestVillage(int map) {
        if (map < 0) return 27;
        if (map == 10 || map == 17 || map == 22 || map == 32 || map == 38 || map == 43 || map == 48
                || map == 1 || map == 27 || map == 72 || map == 24 || map == 31) return map;
        if (map >= 1 && map <= 8) return 1;
        if (map >= 9 && map <= 16) return 10;
        if (map >= 17 && map <= 21) return 17;
        if (map >= 22 && map <= 26) return 22;
        if (map >= 27 && map <= 31) return 27;
        if (map >= 32 && map <= 37) return 32;
        if (map >= 38 && map <= 42) return 38;
        if (map >= 43 && map <= 47) return 43;
        if (map >= 48 && map <= 56) return 48;
        if (map >= 57 && map <= 73) return 72;
        return 10;
    }

    public void dieToHaruna() {
        try {
            currentStep = "Tạm dừng auto & tự sát về Haruna";
            forceStopAllAutoTasks();
            e.notice("[NVHN] Đã tắt auto ('p') -> Gửi lệnh 'die' tự sát để hồi sinh về Trường Haruna...");
            e.legacyCommand("die");
            long dieWait = System.currentTimeMillis() + 4000;
            while (running && !e.isClosed() && !e.isDead() && System.currentTimeMillis() < dieWait) {
                Thread.sleep(200);
            }
            if (e.isDead()) {
                e.reviveIfDead();
                long reviveWait = System.currentTimeMillis() + 5000;
                while (running && !e.isClosed() && System.currentTimeMillis() < reviveWait) {
                    var st = e.liveStats();
                    if (!e.isDead() && st != null && st.hp() > 0) break;
                    Thread.sleep(200);
                }
            }
            forceStopAllAutoTasks();
            Thread.sleep(500);
            ensureAtHarunaAlive();
            forceStopAllAutoTasks();
        } catch (Throwable ignored) {}
    }

    private void clearBagAtKojin() throws InterruptedException {
        currentStep = "Về Làng Kojin chuyển Khu 20 dọn túi";
        if (!travelToMapWithRevive(10)) return;
        for (int attempt = 1; attempt <= 3 && running && !e.isClosed(); attempt++) {
            var zCheck = e.liveStats();
            if (zCheck != null && zCheck.mapId() == 10 && zCheck.zone() == 20) break;
            try { e.legacyCommand("k20"); } catch (Throwable ignored) {}
            long kDeadline = System.currentTimeMillis() + 10000;
            while (running && !e.isClosed() && System.currentTimeMillis() < kDeadline) {
                Thread.sleep(500);
                var zCur = e.liveStats();
                if (zCur != null && zCur.mapId() == 10 && zCur.zone() == 20) break;
            }
            var zCur = e.liveStats();
            if (zCur != null && zCur.mapId() == 10 && zCur.zone() == 20) break;
        }

        currentStep = "Gặp Kenshinto bán rác / luyện đá / đập đồ";
        if (e.gear() != null) e.gear().triggerKojinMaintenance();
        Thread.sleep(1500);
        long gearWaitDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3);
        while (running && !e.isClosed() && System.currentTimeMillis() < gearWaitDeadline) {
            if (e.gear() == null || !e.gear().hasPendingKojinWork()) {
                break;
            }
            Thread.sleep(500);
        }
    }

    private long computeAccountStaggerMs() {
        try {
            var st = e.liveStats();
            if (st == null || st.level() <= 0) return 0L; // Không làm chậm môi trường unit test offline
            String name = st.name();
            if (name == null || name.isEmpty()) name = e.characterName();
            if (name == null || name.isEmpty()) return 0L;
            return (Math.abs(name.hashCode()) % 6) * 900L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private void runSequence() {
        farmRestored = false;
        startMessageIndex = e.messages().size();
        cachedRikuMenuIndex = -1;
        rikudouExhaustedOrIneligible = false;
        exhaustedReason = "";
        rikuBadMenuFeedback = null;
        rikuQuestAssignedOrPendingSync = false;
        loggedRikuStaticMenus = false;
        try {
            synchronized (this) {
                if (!running) return;
            }
            if (!resumingFromReconnect) {
                forceStopAllAutoTasks();
            }
            if (!running) return;
            long initStagger = computeAccountStaggerMs();
            if (initStagger > 0 && !resumingFromReconnect) {
                Thread.sleep(initStagger);
            }
            if (!running) return;
            // 1. Capture current farming state (Tầng 1 Bất Biến)
            currentStep = "Lưu trạng thái farm ban đầu";
            LegacyEngine.LiveStats cur = e.liveStats();
            long waitPos = System.currentTimeMillis() + 5000;
            while (running && !e.isClosed() && (cur == null || cur.mapId() < 0) && System.currentTimeMillis() < waitPos) {
                Thread.sleep(200);
                cur = e.liveStats();
            }
            if (!running) return;
            if (cur == null || cur.mapId() < 0) {
                e.notice("[NVHN] Không xác định được vị trí nhân vật hiện tại.");
                synchronized (this) {
                    running = false;
                    if (!resumingFromReconnect) {
                        inProgress = false;
                        saveSettings();
                    }
                }
                return;
            }

            boolean isReconnectRun = resumingFromReconnect;
            resumingFromReconnect = false;

            if (!isReconnectRun || savedFarmMap <= 0) {
                synchronized (this) {
                    if (!running) return;
                    if (savedFarmMap <= 0) {
                        captureInitialFarmProfile();
                    }
                    if (savedFarmMap <= 0) {
                        savedFarmMap = cur.mapId();
                        savedFarmZone = cur.zone();
                    }
                    if (savedFarmZone < 0) {
                        savedFarmZone = cur.zone();
                    }
                    if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";

                    savedHomeMap = (customHomeVillage > 0) ? customHomeVillage : findNearestVillage(savedFarmMap);
                    harunaLtdSaved = false;
                    inProgress = true;
                    saveSettings();
                }

                e.notice(String.format("[NVHN] Bắt đầu chuỗi NVHN. Map gốc: %d, Khu: %d, Lệnh: '%s', Làng LTD gốc: %d.",
                        savedFarmMap, savedFarmZone, savedFarmCommand, savedHomeMap));

                // Tắt toàn bộ auto ('p', Remap, Auto50, Đập đồ riêng, Giao dịch, goMap cũ) -> Chạy bộ về Trường Haruna (Map 27)
                forceStopAllAutoTasks();
                Thread.sleep(400);

                currentStep = "Đang chạy về Trường Haruna (map 27)";
                e.notice("[NVHN] Đang di chuyển về Trường Haruna...");
                if (!travelToHarunaWithRevive()) {
                    e.notice("[NVHN] Không thể di chuyển đến Trường Haruna (map 27).");
                    returnToOriginalFarm();
                    running = false;
                    return;
                }

                // Chat 'ltd' tại Haruna: Lưu điểm hồi sinh tạm thời
                currentStep = "Lưu tọa độ tạm thời tại Haruna (ltd)";
                e.legacyCommand("ltd");
                // Chờ đủ 2 giây để server chắc chắn lưu xong điểm hồi sinh Haruna trước khi tự sát
                Thread.sleep(2000);
                harunaLtdSaved = true;
                saveSettings();
                e.notice("[NVHN] Đã lưu tọa độ tạm thời tại Trường Haruna (ltd) -> Tự sát hồi sinh để reset trạng thái trước khi gặp Rikudou...");

                // Reset sạch state + tọa độ tại Haruna giống hệt luồng trả NV / reconnect
                dieToHaruna();
                if (!running || e.isClosed()) return;
                ensureAtHarunaAlive();
                moveToRikudou();
                Thread.sleep(500);
            } else if (!harunaLtdSaved) {
                // Rớt mạng trên đường về Haruna khi chưa kịp lưu ltd -> Tạm dừng auto 'p', chạy về Haruna và lưu ltd trước!
                e.notice("[NVHN] Kết nối lại khi chưa kịp lưu ltd tại Haruna -> Tạm dừng auto ('p'), di chuyển về Haruna và chat 'ltd'...");
                forceStopAllAutoTasks();
                Thread.sleep(300);
                if (!travelToHarunaWithRevive()) {
                    e.notice("[NVHN] Không thể di chuyển đến Trường Haruna (map 27).");
                    running = false;
                    return;
                }
                forceStopAllAutoTasks();
                currentStep = "Lưu tọa độ tạm thời tại Haruna (ltd)";
                e.legacyCommand("ltd");
                // Chờ đủ 2 giây để server chắc chắn lưu xong điểm hồi sinh Haruna trước khi tự sát
                Thread.sleep(2000);
                harunaLtdSaved = true;
                saveSettings();
                e.notice("[NVHN] Đã lưu tọa độ tạm thời tại Trường Haruna (ltd) -> Tự sát hồi sinh để reset trạng thái trước khi gặp Rikudou...");

                // Reset sạch state + tọa độ tại Haruna giống hệt luồng trả NV / reconnect
                dieToHaruna();
                if (!running || e.isClosed()) return;
                ensureAtHarunaAlive();
                moveToRikudou();
                Thread.sleep(500);
            } else {
                // Nhánh Reconnect chuẩn: Tạm dừng toàn bộ auto ('p') -> die hồi sinh đứng ở Haruna -> mới kiểm tra trạng thái NPC Rikudou!
                isFarmingQuest = false;
                currentQuestMap = -1;
                currentQuestZone = -1;
                savedNvhnCommand = "";
                saveSettings();
                forceStopAllAutoTasks();
                Thread.sleep(300);
                // Nếu rớt mạng ngay trong lò đập đồ Kojin mà túi vẫn <= 5 ô thì dọn nốt tại Kojin K20 trước khi die về Haruna
                if (cur.mapId() == 10 && freeBagSlots() <= 5 && e.gear() != null && e.gear().canClearBagAtVillage()) {
                    e.notice("[NVHN] Đăng nhập lại tại Làng Kojin khi túi còn đầy (<= 5 ô) -> Dọn túi tại Kojin K20 trước khi về Haruna...");
                    clearBagAtKojin();
                }
                if (!running || e.isClosed()) return;
                e.notice("[NVHN] Kết nối lại khi inProgress=true -> Đã tạm dừng auto ('p'), thực hiện 'die' hồi sinh về Haruna để gặp Rikudou!");
                dieToHaruna();
                if (!running || e.isClosed()) return;
                ensureAtHarunaAlive();
                moveToRikudou();
                Thread.sleep(500);
            }

            long noSellBagCooldownUntil = 0;

            // 4. Quest loop (theo đúng sơ đồ workflow.svg tại NPC Rikudou)
            while (running && !e.isClosed()) {
                // Đảm bảo nhân vật còn sống và đang ở tại Trường Haruna
                if (!ensureAtHarunaAlive()) {
                    e.notice("[NVHN] Không thể đảm bảo nhân vật còn sống tại Trường Haruna (map 27).");
                    break;
                }

                syncQuestCount();

                Object quest = getDailyQuest();

                // Nhánh Rikudou: nếu đã hoàn thành nv nhưng chưa trả -> Chọn 'Hoàn Thành' tại Rikudou
                if (quest != null) {
                    int qTarget = (Integer) e.field(quest, "bm", "c", int.class);
                    int qDone = (Integer) e.field(quest, "bm", "b", int.class);
                    if (qDone >= qTarget) {
                        // Nếu túi còn 0 ô trống thì phải dọn túi ở Kojin trước để nhận thưởng NV
                        if (freeBagSlots() <= 0 && e.gear() != null && e.gear().canClearBagAtVillage()) {
                            clearBagAtKojin();
                            dieToHaruna();
                        }
                        currentStep = String.format("Trả nhiệm vụ đã xong (%d/%d)", qDone, qTarget);
                        e.notice(String.format("[NVHN] Nhiệm vụ hiện tại đã đủ quái (%d/%d) -> Chọn 'Hoàn thành' tại Rikudou...", qDone, qTarget));
                        completeQuestWithRetry();
                        syncQuestCount();
                        saveSettings();
                        e.notice("[NVHN] Đã trả NV -> Quay lại kiểm tra trạng thái tại Rikudou!");
                        continue;
                    }
                }

                // Nhánh Rikudou: nếu chưa có nv hoặc chưa xong nv -> bấm Nhận NV
                if (quest == null) {
                    currentStep = "Bấm Nhận NV tại Rikudou";
                    e.notice("[NVHN] Chưa có nhiệm vụ -> Bấm 'Nhận NV' tại Rikudou...");
                    boolean received = receiveQuestWithRetry();
                    if (!received) {
                        if (!running || e.isClosed()) break;
                        syncQuestCount();
                        if (rikudouExhaustedOrIneligible) {
                            e.notice("[NVHN] Dừng chuỗi NVHN hôm nay: " + exhaustedReason);
                        } else {
                            e.notice("[NVHN] Nhận nhiệm vụ hằng ngày thất bại sau 5 lần thử!");
                        }
                        inProgress = false;
                        doneToday = true;
                        pendingReturnToFarm = true;
                        saveSettings();
                        break;
                    }
                    quest = getDailyQuest();
                    if (quest == null) {
                        if (!running || e.isClosed()) break;
                        if (rikudouExhaustedOrIneligible) {
                            e.notice("[NVHN] Dừng chuỗi NVHN hôm nay: " + exhaustedReason);
                        } else {
                            e.notice("[NVHN] Nhận nhiệm vụ hằng ngày thất bại sau 5 lần thử!");
                        }
                        inProgress = false;
                        doneToday = true;
                        pendingReturnToFarm = true;
                        saveSettings();
                        break;
                    }
                    // Kiểm tra lại: nếu quest vừa đồng bộ về đã đủ quái thì quay lại đầu vòng lặp để bấm Hoàn Thành ngay!
                    int checkTarget = (Integer) e.field(quest, "bm", "c", int.class);
                    int checkDone = (Integer) e.field(quest, "bm", "b", int.class);
                    if (checkDone >= checkTarget) {
                        continue;
                    }
                }

                // Nhận được nv mới, hoặc nv cũ vẫn còn -> Chọn 'Đi làm nhiệm vụ' tại Rikudou
                int qMap = (Integer) e.field(quest, "bm", "e", int.class);
                int qMonster = (Integer) e.field(quest, "bm", "d", int.class);
                int qTarget = (Integer) e.field(quest, "bm", "c", int.class);
                int qDone = (Integer) e.field(quest, "bm", "b", int.class);
                String monsterName = getMonsterName(qMonster);

                currentStep = String.format("Chọn 'Đi làm nhiệm vụ' để đến Map %d (%s)", qMap, monsterName);
                e.notice(String.format("[NVHN] Chọn 'Đi làm nhiệm vụ' tại Rikudou (Tiêu diệt %d con %s tại Map %d)...",
                        qTarget, monsterName, qMap));
                talkNpcGoQuestMap();
                Thread.sleep(1200);

                // Dịch chuyển đến Map NV (qMap)
                if (!travelToMapWithRevive(qMap)) {
                    e.notice("[NVHN] Không thể di chuyển đến map nhiệm vụ: " + qMap);
                    if (running && !e.isClosed()) dieToHaruna();
                    continue;
                }

                // Chuyển Khu 18 (thử 3 lần, thất bại thì giữ khu hiện tại để đánh tiếp)
                int targetZone = questZone;
                currentStep = "Đổi sang Khu " + targetZone;
                e.notice(String.format("[NVHN] Đã đến map %d. Đang chuyển sang khu %d...", qMap, targetZone));

                int effectiveZone = switchToQuestZoneOrFallback(qMap, targetZone, "Nhận map NVHN", () -> running && !e.isClosed());
                Thread.sleep(500);

                // Đọc ID quái bm.d -> Bật tsx <id> khóa duy nhất quái NV -> Lưu map nvhn & Layer 2 Active
                currentStep = String.format("Tàn sát %s (%d/%d) tại Map %d", monsterName, qDone, qTarget, qMap);
                currentQuestMap = qMap;
                currentQuestZone = effectiveZone;
                isFarmingQuest = true;

                // Native Remap aL.R = true
                try { e.set(null, "aL", "R", boolean.class, true); } catch (Throwable ignored) {}

                startFarmingMonster(qMonster, qMap, effectiveZone);

                // VÒNG LẶP TÀN SÁT (của tầng 2 quyết định hoạt động)
                boolean questMobCompleted = false;
                boolean needZoneRetryAfterDeath = false;
                long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(20);
                while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(1000);

                    Object curQ = getDailyQuest();
                    if (curQ == null) break;
                    int curCount = (Integer) e.field(curQ, "bm", "b", int.class);

                    // Hoạt động D: Đã đủ số quái yêu cầu
                    if (curCount >= qTarget) {
                        questMobCompleted = true;
                        e.notice(String.format("[NVHN] Hoạt động D: Đã đủ số quái yêu cầu (%d/%d con %s)! Tắt auto 'p' -> Gửi 'die' tự sát.",
                                curCount, qTarget, monsterName));
                        break;
                    }

                    // Nếu nhân vật đang trong chu kỳ PK âm (Task 's') thì để Task 's' tự xử lý chết 4 lượt & quay lại savedActive!
                    if (e.isPkNegativeActive()) {
                        continue;
                    }

                    // Hoạt động 1: Quái đánh chết -> Tự hồi sinh (Remap aL.R = true tự chạy bộ ra lại qMap)
                    if (e.isDead()) {
                        needZoneRetryAfterDeath = true;
                        e.reviveIfDead();
                        continue;
                    }

                    // Watchdog: Đảm bảo sau chết/Remap vẫn thử chuyển khu mục tiêu; nếu thất bại thì giữ khu hiện tại
                    var live = e.liveStats();
                    if (live != null && live.mapId() != qMap) {
                        needZoneRetryAfterDeath = true;
                    } else if (live != null && live.mapId() == qMap && !e.isDead() && live.hp() > 0) {
                        if (needZoneRetryAfterDeath) {
                            needZoneRetryAfterDeath = false;
                            int afterDeathZone = switchToQuestZoneOrFallback(qMap, targetZone, "Sau chết/Remap", () -> running && !e.isClosed());
                            currentQuestZone = afterDeathZone;
                            startFarmingMonster(qMonster, qMap, afterDeathZone);
                        } else {
                            try {
                                Object activeTask = e.field(null, "A", "a", e.type("c"));
                                if (activeTask == null) {
                                    startFarmingMonster(qMonster, qMap, currentQuestZone >= 0 ? currentQuestZone : targetZone);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }

                    // Hoạt động 2: Hành trang đầy <= 5 ô trống -> Về Kojin (Map 10, K20) dọn túi
                    int free = freeBagSlots();
                    if (free <= 5 && System.currentTimeMillis() >= noSellBagCooldownUntil
                            && e.gear() != null && e.gear().canClearBagAtVillage()) {
                        e.notice(String.format("[NVHN] Hành trang còn %d ô trống (<= 5) -> Tắt auto 'p', về Làng Kojin K20 đập đồ / bán đồ...", free));
                        e.legacyCommand("p");
                        Thread.sleep(400);

                        clearBagAtKojin();
                        if (!running || e.isClosed()) break;

                        if (freeBagSlots() <= 5) {
                            // Túi toàn đồ khóa / không bán được -> tránh lặp đi lặp lại về Kojin liên tục
                            noSellBagCooldownUntil = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3);
                        }

                        // Kiểm tra nếu quái đã đủ trong lúc chuẩn bị về làng thì ra trả NV luôn
                        Object recheckQ = getDailyQuest();
                        if (recheckQ != null && (Integer) e.field(recheckQ, "bm", "b", int.class) >= qTarget) {
                            questMobCompleted = true;
                            break;
                        }

                        // Chạy về map/khu command từ tầng 2 tầng quyết định hoạt động (savedActive: qMap K18)
                        e.notice(String.format("[NVHN] Hành trang đã xử lý xong -> Quay lại savedActive (Map %d, Khu %d, '%s')...",
                                qMap, targetZone, savedNvhnCommand));
                        if (!travelToMapWithRevive(qMap)) {
                            // Fallback an toàn: die về Haruna rồi để Rikudou dịch chuyển ra qMap
                            dieToHaruna();
                            talkNpcGoQuestMap();
                            Thread.sleep(1200);
                            travelToMapWithRevive(qMap);
                        }
                        if (running && !e.isClosed()) {
                            int effectiveAfterKojin = switchToQuestZoneOrFallback(qMap, targetZone, "Quay lại từ Làng Kojin", () -> running && !e.isClosed());
                            currentQuestZone = effectiveAfterKojin;
                            Thread.sleep(300);
                            try { e.set(null, "aL", "R", boolean.class, true); } catch (Throwable ignored) {}
                            startFarmingMonster(qMonster, qMap, effectiveAfterKojin);
                        }
                    }
                }

                // QUAN TRỌNG: Nếu thoát vòng lặp do mất kết nối hoặc dừng bởi người dùng thì giữ nguyên trạng thái Tầng 2!
                if (!running || e.isClosed()) {
                    break;
                }

                // Kết thúc giai đoạn farm quest Tầng 2 -> Tắt auto 'p' -> Gửi lệnh 'die' tự sát
                isFarmingQuest = false;
                currentQuestMap = -1;
                currentQuestZone = -1;
                savedNvhnCommand = "";
                saveSettings();
                e.legacyCommand("p");
                Thread.sleep(300);

                // Gửi lệnh 'die' tự sát -> hồi sinh về Haruna
                dieToHaruna();
                if (!running || e.isClosed()) break;

                // Nếu đã đủ số quái: Gặp Rikudou bấm 'Hoàn thành' trả NV (KHÔNG tăng đếm thủ công số nv!)
                if (questMobCompleted) {
                    currentStep = "Gặp Rikudou bấm 'Hoàn thành' trả NV";
                    completeQuestWithRetry();
                    syncQuestCount();
                    saveSettings();
                    Thread.sleep(400);
                }
            }

            // Khi xong chuỗi NVHN (hết NV nhận sau 5 lần thử hoặc doneToday):
            // -> inProgress = false, Done today = true (reset 00:00)
            // -> gm savedHomeMap hoặc setting trong cài đặt, về đến nơi chat ltd để lưu lại toạ độ ban đầu
            // -> Quay lại savedFarm, gõ lại lệnh farmCommand
            if (running && !e.isClosed() && !farmRestored && (doneToday || pendingReturnToFarm)) {
                inProgress = false;
                doneToday = true;
                pendingReturnToFarm = true;
                saveSettings();
                returnToOriginalFarm();
                currentStep = "Hoàn tất chuỗi nhiệm vụ hôm nay";
                e.notice("[NVHN] Hoàn tất chuỗi nhiệm vụ hằng ngày!");
            }

        } catch (InterruptedException ignored) {
            e.notice("[NVHN] Tiến trình bị ngắt.");
        } catch (Throwable t) {
            e.notice("[NVHN] Lỗi tiến trình: " + t.getMessage());
        } finally {
            if (!farmRestored && !e.isClosed() && (doneToday || pendingReturnToFarm)) {
                inProgress = false;
                doneToday = true;
                pendingReturnToFarm = true;
                saveSettings();
                returnToOriginalFarm();
            }
            running = false;
        }
    }

    /**
     * Lấy số lượng nhiệm vụ hằng ngày CÒN LẠI (.../20) từ biến đếm chuẩn n.f khi tương tác Rikudou:
     * (Tuyệt đối KHÔNG đọc aL.J vì gói ME_LOAD_ALL lúc login không gửi aL.J khiến aL.J mặc định = 0!)
     */
    public int getClientRemainingQuests() {
        try {
            Object nf = e.field(null, "n", "f", int.class);
            if (nf instanceof Integer count) {
                if (count >= 21) {
                    return 0;
                } else if (count > 0 && count <= 20) {
                    return 20 - count;
                }
            }
        } catch (Throwable ignored) {}

        return -1;
    }

    /**
     * Lấy số lượng nhiệm vụ hằng ngày đã hoàn thành (x/20):
     */
    public int getClientDailyQuestCount() {
        int remaining = getClientRemainingQuests();
        if (remaining >= 0) {
            return 20 - remaining;
        }
        try {
            Object nf = e.field(null, "n", "f", int.class);
            if (nf instanceof Integer count && count >= 0 && count <= 20) {
                return count;
            }
        } catch (Throwable ignored) {}
        return questsCompletedToday;
    }

    public int syncQuestCount() {
        int clientCount = getClientDailyQuestCount();
        if (clientCount >= 0) {
            if (clientCount > questsCompletedToday) {
                questsCompletedToday = clientCount;
                saveSettings();
            }
        }
        return questsCompletedToday;
    }

    /**
     * Đảm bảo nhân vật còn sống và ở tại Trường Haruna (map 27).
     */
    public boolean ensureAtHarunaAlive() {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(45);
        while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
            if (e.isDead()) {
                e.reviveIfDead();
                long rWait = System.currentTimeMillis() + 4000;
                while (running && !e.isClosed() && e.isDead() && System.currentTimeMillis() < rWait) {
                    try { Thread.sleep(200); } catch (Throwable ignored) {}
                }
            }
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == 27 && !e.isDead() && cur.hp() > 0) {
                return true;
            }
            if (!e.isDead()) {
                travelToHarunaWithRevive();
            }
            try { Thread.sleep(600); } catch (Throwable ignored) {}
        }
        var cur = e.liveStats();
        return cur != null && cur.mapId() == 27 && !e.isDead();
    }

    public boolean completeQuestWithRetry() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (!ensureAtHarunaAlive()) return false;

            int free = freeBagSlots();
            if (free <= 0) {
                e.notice("[NVHN] Cảnh báo: Hành trang đầy (0 ô trống), server có thể từ chối trả thưởng nhiệm vụ!");
            }

            moveToRikudou();

            int oldClientCount = getClientDailyQuestCount();
            Object qBefore = getDailyQuest();
            int oldTarget = -1;
            int oldDone = -1;
            try {
                if (qBefore != null) {
                    oldTarget = (Integer) e.field(qBefore, "bm", "c", int.class);
                    oldDone = (Integer) e.field(qBefore, "bm", "b", int.class);
                }
            } catch (Throwable ignored) {}
            int msgIndexBefore = e.messages().size();

            dismissStuckDialogs();
            rikuBadMenuFeedback = null;
            e.notice(String.format("[NVHN] Đang trả nhiệm vụ tại Rikudou (lần %d/3)...", attempt));
            talkNpcCompleteQuest();

            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(400); } catch (Throwable ignored) {}
                if (consumeBadRikuMenuFeedback(attempt)) {
                    break;
                }
                handleConfirmDialog();

                Object qAfter = getDailyQuest();
                if (qAfter == null) {
                    return true;
                }
                try {
                    int newTarget = (Integer) e.field(qAfter, "bm", "c", int.class);
                    int newDone = (Integer) e.field(qAfter, "bm", "b", int.class);
                    if (newDone < newTarget && (newTarget != oldTarget || newDone != oldDone)) {
                        return true;
                    }
                } catch (Throwable ignored) {}

                int newClientCount = getClientDailyQuestCount();
                if (newClientCount > oldClientCount && newClientCount > 0) {
                    return true;
                }

                List<String> msgs = e.messages();
                for (int i = Math.max(0, msgIndexBefore); i < msgs.size(); i++) {
                    String m = msgs.get(i).toLowerCase();
                    if (m.contains("hoàn thành nhiệm vụ") || m.contains("nhận được") || m.contains("kinh nghiệm") || m.contains("xu") || m.contains("yên")) {
                        return true;
                    }
                }
            }
        }
        Object qFinal = getDailyQuest();
        if (qFinal == null) return true;
        try {
            int fTarget = (Integer) e.field(qFinal, "bm", "c", int.class);
            int fDone = (Integer) e.field(qFinal, "bm", "b", int.class);
            return fDone < fTarget;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean consumeBadRikuMenuFeedback(int probeAttempt) {
        String bad = rikuBadMenuFeedback;
        if (bad == null) return false;
        rikuBadMenuFeedback = null;
        int cur = cachedRikuMenuIndex > 0 ? cachedRikuMenuIndex : 1;
        int next = nextRikuMenuCandidate(cur);
        cachedRikuMenuIndex = next;
        dismissSafeDialogOptions();
        e.notice(String.format("[NVHN] menuIdx=%d chưa nhận được NV (phản hồi: '%s') -> Dò sang menuIdx=%d (lần %d)",
                cur, bad, next, probeAttempt));
        return true;
    }

    public void setReceiveTimingsForTest(long attemptWaitMs, long retryGapMs, long finalGraceMs) {
        this.receiveAttemptWaitMs = Math.max(50L, attemptWaitMs);
        this.receiveRetryGapMs = Math.max(0L, retryGapMs);
        this.receiveFinalGraceMs = Math.max(0L, finalGraceMs);
    }

    public boolean receiveQuestWithRetry() {
        String lastBadFeedback = "";
        for (int attempt = 1; attempt <= 5; attempt++) {
            if (!running || e.isClosed()) return false;
            if (getDailyQuest() != null) return true;
            if (rikudouExhaustedOrIneligible) {
                e.notice("[NVHN] Rikudou từ chối cấp NV: " + exhaustedReason);
                return false;
            }
            if (!ensureAtHarunaAlive()) return false;

            dismissSafeDialogOptions();
            rikuBadMenuFeedback = null;
            rikuQuestAssignedOrPendingSync = false;

            moveToRikudou();

            e.notice(String.format("[NVHN] Đang nhận nhiệm vụ tại Rikudou (lần %d/5)...", attempt));
            talkNpcReceiveQuest();

            boolean switchedMenu = false;
            boolean extendedForAssignedNotice = false;
            long deadline = System.currentTimeMillis() + receiveAttemptWaitMs;
            while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(150); } catch (Throwable ignored) {}
                if (rikudouExhaustedOrIneligible) {
                    e.notice("[NVHN] Rikudou từ chối cấp NV: " + exhaustedReason);
                    return false;
                }
                String pendingBad = rikuBadMenuFeedback;
                if (pendingBad != null) {
                    lastBadFeedback = pendingBad;
                    if (consumeBadRikuMenuFeedback(attempt)) {
                        switchedMenu = true;
                        break;
                    }
                }
                handleConfirmDialog();
                if (getDailyQuest() != null) {
                    return true;
                }
                // If Rikudou already confirmed quest assignment/existing active quest (cmd 38),
                // allow Packet 96 (bm) extra time to land instead of hammering duplicate requests.
                if (rikuQuestAssignedOrPendingSync && !extendedForAssignedNotice) {
                    extendedForAssignedNotice = true;
                    deadline = Math.max(deadline, System.currentTimeMillis() + Math.min(2500L, receiveAttemptWaitMs));
                }
            }

            if (attempt < 5 && running && !e.isClosed()) {
                long gap = switchedMenu ? Math.min(300L, receiveRetryGapMs) : receiveRetryGapMs;
                if (gap > 0) {
                    try { Thread.sleep(gap); } catch (Throwable ignored) {}
                }
                if (getDailyQuest() != null) return true;
            }
        }
        if (running && !e.isClosed() && getDailyQuest() == null && !rikudouExhaustedOrIneligible && receiveFinalGraceMs > 0) {
            long graceDeadline = System.currentTimeMillis() + receiveFinalGraceMs;
            while (running && !e.isClosed() && System.currentTimeMillis() < graceDeadline) {
                try { Thread.sleep(150); } catch (Throwable ignored) {}
                if (rikudouExhaustedOrIneligible) {
                    e.notice("[NVHN] Rikudou từ chối cấp NV: " + exhaustedReason);
                    return false;
                }
                handleConfirmDialog();
                if (getDailyQuest() != null) {
                    return true;
                }
            }
        }
        if (getDailyQuest() == null && !lastBadFeedback.isEmpty()) {
            e.notice("[NVHN] Không nhận được NVHN qua các menu đã thử (phản hồi cuối: " + lastBadFeedback + ")");
        }
        return getDailyQuest() != null;
    }

    /**
     * Di chuyển đến map chỉ định với cơ chế tự động hồi sinh nếu chết giữa đường.
     */
    public boolean travelToMapWithRevive(int targetMap) {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(90);
        while ((running || pendingReturnToFarm) && !e.isClosed() && System.currentTimeMillis() < deadline) {
            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            var cur = e.liveStatsLite();
            if (cur != null && cur.mapId() == targetMap) return true;

            try { e.cancelActiveGoMap(true); } catch (Throwable ignored) {}
            if (targetMap == 27) {
                try {
                    e.legacyCommand("hr");
                } catch (Throwable ignored) {}
                try {
                    if (e.waitForLocation(27, -1)) return true;
                } catch (Throwable ignored) {}
            }

            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            cur = e.liveStatsLite();
            if (cur != null && cur.mapId() == targetMap) return true;

            try {
                e.cancelActiveGoMap(true);
                e.legacyCommand("gm" + targetMap);
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(targetMap, -1)) return true;
            } catch (Throwable ignored) {}
        }
        var cur = e.liveStatsLite();
        return cur != null && cur.mapId() == targetMap;
    }

    /**
     * Di chuyển về Haruna (map 27) với cơ chế tự động hồi sinh nếu chết giữa đường.
     */
    public boolean travelToHarunaWithRevive() {
        return travelToMapWithRevive(27);
    }

    /**
     * Khi xong chuỗi NVHN: Quay lại làng lưu tọa độ gốc để LTD lại, sau đó gm ra map và khu đang treo để tiếp tục auto.
     */
    public void returnToOriginalFarm() {
        if (farmRestored) {
            if (!e.isClosed() && pendingReturnToFarm) {
                pendingReturnToFarm = false;
                saveSettings();
            }
            return;
        }
        if (e.isClosed()) return;
        farmRestored = true;
        inProgress = false;
        isFarmingQuest = false;
        currentQuestMap = -1;
        currentQuestZone = -1;
        savedNvhnCommand = "";
        cachedRikuMenuIndex = -1;
        rikudouExhaustedOrIneligible = false;
        exhaustedReason = "";
        rikuBadMenuFeedback = null;
        rikuQuestAssignedOrPendingSync = false;
        loggedRikuStaticMenus = false;
        saveSettings();
        String restoreCmd = (savedFarmCommand != null && !savedFarmCommand.isEmpty()) ? savedFarmCommand : "ts";
        try {
            forceStopAllAutoTasks();
            long stagger = computeAccountStaggerMs();
            if (stagger > 0) {
                Thread.sleep(stagger / 2);
            }
            forceStopAllAutoTasks();
            int homeMap = (customHomeVillage > 0) ? customHomeVillage : savedHomeMap;

            // 1. Khôi phục lại nơi lưu tọa độ tại làng gốc (homeMap):
            if (homeMap > 0 && homeMap != 27) {
                for (int round = 1; round <= 2 && !e.isClosed(); round++) {
                    var cur = e.liveStats();
                    if (cur != null && cur.mapId() == homeMap) break;
                    forceStopAllAutoTasks();
                    currentStep = String.format("Quay lại làng lưu tọa độ gốc (%d) để LTD", homeMap);
                    e.notice(String.format("[NVHN] Đang quay lại làng lưu tọa độ gốc %d để khôi phục tọa độ (lần %d/2, savedHome=%d, custom=%d, savedFarm=%d)...",
                            homeMap, round, savedHomeMap, customHomeVillage, savedFarmMap));
                    if (travelToMapWithRevive(homeMap)) break;
                    e.notice(String.format("[NVHN] Cảnh báo: Không thể di chuyển đến làng gốc %d (lần %d/2).", homeMap, round));
                    if (round == 1 && !e.isClosed()) {
                        Thread.sleep(1000);
                    }
                }
                if (e.isClosed()) {
                    farmRestored = false;
                    saveSettings();
                    return;
                }
                if (e.liveStats() != null && e.liveStats().mapId() == homeMap) {
                    e.legacyCommand("ltd");
                    Thread.sleep(1000);
                    harunaLtdSaved = false;
                    saveSettings();
                    e.notice("[NVHN] Đã lưu lại tọa độ gốc tại làng " + homeMap + " thành công.");
                }
            }

            // 2. Quay lại map treo ban đầu (savedFarm)
            if (savedFarmMap > 0 && savedFarmMap != 27 && !CaveRuntime.isCaveMapId(savedFarmMap)) {
                forceStopAllAutoTasks();
                var preReturn = e.liveStats();
                int preMap = preReturn != null ? preReturn.mapId() : -1;
                currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
                e.notice(String.format("[NVHN] Đang quay lại map treo %d, khu %d (cur=%d, resumeMap=%d, cmd='%s')...",
                        savedFarmMap, savedFarmZone, preMap, e.resumeMapId(), restoreCmd));
                if (!travelToMapWithRevive(savedFarmMap)) {
                    e.notice(String.format("[NVHN] Cảnh báo: Không thể di chuyển đến map treo %d.", savedFarmMap));
                }
                if (e.isClosed()) {
                    farmRestored = false;
                    saveSettings();
                    return;
                }
                if (e.liveStats() != null && e.liveStats().mapId() == savedFarmMap) {
                    int restoreZone = savedFarmZone;
                    if (savedFarmZone >= 0 && e.liveStats().zone() != savedFarmZone) {
                        restoreZone = switchToQuestZoneOrFallback(savedFarmMap, savedFarmZone, "Quay lại bãi treo",
                                () -> (running || pendingReturnToFarm) && !e.isClosed());
                        Thread.sleep(500);
                    }
                    Thread.sleep(500);
                    pendingReturnToFarm = false;
                    harunaLtdSaved = false;
                    saveSettings();
                    try { e.set(null, "aL", "R", boolean.class, savedRemapEnabled); } catch (Throwable ignored) {}
                    final int finalZone = restoreZone;
                    final boolean fallbackApplied = savedFarmZone >= 0 && finalZone >= 0 && finalZone != savedFarmZone;
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                    e.resumeAutoTask(restoreCmd);
                    e.submit(() -> e.invokeLegacyAutoCommand(restoreCmd, savedFarmMap, finalZone, fallbackApplied))
                            .get(10, TimeUnit.SECONDS);
                    e.notice(String.format("[NVHN] Đã khôi phục tác vụ '%s' tại map %d khu %d!",
                            restoreCmd, savedFarmMap, finalZone));
                } else {
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                    e.resumeAutoTask(restoreCmd);
                    e.notice(String.format("[NVHN] Không thể quay lại map treo %d.", savedFarmMap));
                }
            }
            if (!e.isClosed()) {
                pendingReturnToFarm = false;
                if (savedFarmMap > 0 && savedFarmMap != 27 && !CaveRuntime.isCaveMapId(savedFarmMap)) {
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                    e.resumeAutoTask(restoreCmd);
                }
                if (e.liveStats() != null && (homeMap <= 0 || homeMap == 27 || e.liveStats().mapId() == homeMap || !harunaLtdSaved)) {
                    harunaLtdSaved = false;
                }
                try { e.set(null, "aL", "R", boolean.class, savedRemapEnabled); } catch (Throwable ignored) {}
                saveSettings();
            } else {
                farmRestored = false;
                saveSettings();
            }
        } catch (Throwable t) {
            if (e.isClosed()) {
                farmRestored = false;
                saveSettings();
            }
            e.notice("[NVHN] Lỗi khi quay lại map treo: " + t.getMessage());
        }
    }

    public int findRikuNpcId() {
        try {
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        String name = (String) e.field(be, "be", "a", String.class);
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (name != null && (name.toLowerCase().contains("riku") || templateId == 25)) {
                            return templateId;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 25; // Standard Rikudou template ID in NSO is 25
    }

    private static boolean isDailyQuestMenuLabel(String label) {
        if (label == null || label.isBlank()) return false;
        String lower = label.toLowerCase(Locale.ROOT);
        if (lower.contains("tà thú") || lower.contains("ta thu")
                || lower.contains("avatar") || lower.contains("quảng cáo")) {
            return false;
        }
        return lower.contains("nv mỗi ngày") || lower.contains("nhiệm vụ mỗi ngày")
                || lower.contains("nv hằng ngày") || lower.contains("nhiệm vụ hằng ngày")
                || lower.contains("mỗi ngày") || lower.contains("hằng ngày");
    }

    private static boolean isBadRikuMenuFeedbackText(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("tải avatar musik")
                || (lower.contains("avatar musik:") && lower.contains("đồng ý"))
                || (lower.contains("nhóm trưởng") && lower.contains("nhận nhiệm vụ"))
                || lower.contains("không phải là nhóm trưởng");
    }

    private static int nextRikuMenuCandidate(int current) {
        if (current <= 0 || current >= 3) return 1;
        return current + 1; // 1 -> 2 -> 3 -> 1 (bỏ qua 0 vì 0 luôn là Tải Avatar Musik trên PBE)
    }

    private String[][] readRikuStaticMenus() {
        try {
            int rikuId = findRikuNpcId();
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be == null) continue;
                    int templateId = (Integer) e.field(be, "be", "a", int.class);
                    if (templateId == rikuId) {
                        String[][] menus = (String[][]) e.field(be, "be", "a", String[][].class);
                        if (menus != null && !loggedRikuStaticMenus) {
                            loggedRikuStaticMenus = true;
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < menus.length; i++) {
                                if (i > 0) sb.append(", ");
                                sb.append("[").append(i).append("]=")
                                        .append(menus[i] != null ? Arrays.toString(menus[i]) : "null");
                            }
                            e.notice("[NVHN] Rikudou be.a menus: " + sb);
                        }
                        return menus;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Quét chuỗi tìm index của menu "NV hằng ngày" / "NV mỗi ngày" tại NPC Rikudou:
     * - Ưu tiên 1: Quét từ e.screen().options() nếu menu UI đang mở trực tiếp từ server.
     * - Ưu tiên 2: Quét mảng be.a (String[][] menu) trong bộ nhớ RAM client.
     *   Lưu ý: Trong JAR gốc của client, Rikudou có "NV mỗi ngày" ở index 0,
     *   nhưng trên server thực tế, server chèn thêm mục [0] "Tải Avatar Musik:",
     *   nên index trên server bị dời đi 1 vị trí (offset +1). Do đó nếu match mục i trong JAR thì server là Math.max(1, i + 1).
     * Fallback mặc định là 1 nếu không tìm thấy (Mục 0 luôn là "Tải Avatar Musik:").
     */
    public int findRikuQuestMenuIndex() {
        // 1. Quét từ UI screen nếu menu đang mở trực tiếp từ server
        try {
            var screen = e.screen();
            if (screen != null && !DailyQuestRuntime.isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    if (isDailyQuestMenuLabel(opts.get(i).label())) {
                        return i;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 2. Quét từ bộ nhớ RAM của NPC Rikudou (cE.a hoặc npc.be.a)
        String[][] menus = readRikuStaticMenus();
        if (menus != null) {
            for (int i = 0; i < menus.length; i++) {
                if (menus[i] != null) {
                    for (String s : menus[i]) {
                        if (isDailyQuestMenuLabel(s)) {
                            // Offset +1 vì server luôn dành mục [0] cho "Tải Avatar Musik:"
                            return Math.max(1, i + 1);
                        }
                    }
                }
            }
        }

        return 1; // Fallback chuẩn trên server NSO là 1 ([1] NV mỗi ngày, mục 0 là quảng cáo)
    }

    public boolean isRikudouFocused() {
        try {
            if (isRequestingRikuMenu) return true;
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            if (me != null) {
                Object focusNpc = e.field(me, "aL", "a", e.type("cE"));
                if (focusNpc != null) {
                    Object be = e.field(focusNpc, "cE", "a", e.type("be"));
                    if (be != null) {
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        return templateId == 25 || templateId == findRikuNpcId();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean beforeReceive(Protocol.Packet packet) {
        if (!running || e.isClosed()) return true;
        if (packet.command() == 40) {
            // Chặn gói cmd 40 khi đang mở menu Rikudou để bytecode không auto-click "Tải Avatar Musik:"
            if (isRequestingRikuMenu || isRikudouFocused()) {
                parseRikuMenuPacket40(packet);
                return false;
            }
        }
        return true;
    }

    private void parseRikuMenuPacket40(Protocol.Packet packet) {
        try {
            var input = packet.reader();
            List<String> dynamicOptions = new ArrayList<>();
            while (input.available() > 0) {
                try {
                    String opt = input.readUTF();
                    if (opt != null) dynamicOptions.add(opt);
                } catch (EOFException e) {
                    break;
                }
            }

            int dynamicCount = dynamicOptions.size();
            int foundIdx = -1;
            boolean matchedDynamic = false;

            // 1. Tìm xem "NV mỗi ngày" có nằm trong danh sách động từ Opcode 40 không
            for (int i = 0; i < dynamicOptions.size(); i++) {
                if (isDailyQuestMenuLabel(dynamicOptions.get(i))) {
                    foundIdx = i;
                    matchedDynamic = true;
                    break;
                }
            }

            // 2. Nếu không có trong danh sách động, tìm index tĩnh trong be.a của NPC Rikudou.
            // Lưu ý: Trên PBE ngay cả khi Opcode 40 trả 0 mục động [], server vẫn giữ menuIdx=0 là "Tải Avatar Musik:",
            // nên nếu dynamicCount == 0 và chưa match trực tiếp trong dynamicOptions thì phải dùng >= 1 (staticIdx + 1).
            if (foundIdx < 0) {
                int staticIdx = findStaticRikuQuestMenuIndex();
                if (staticIdx >= 0) {
                    foundIdx = (dynamicCount > 0) ? (dynamicCount + staticIdx) : Math.max(1, staticIdx + 1);
                }
            }

            if (foundIdx < 0 || (foundIdx == 0 && !matchedDynamic)) {
                foundIdx = Math.max(1, dynamicCount);
            }

            boolean shouldUpdateCache = isRequestingRikuMenu || cachedRikuMenuIndex < 0;
            if (shouldUpdateCache) {
                cachedRikuMenuIndex = foundIdx;
            }
            e.notice(String.format("[NVHN] Nhận gói Opcode 40 (%d mục động: %s) -> menuIdx='NV mỗi ngày' là %d%s",
                    dynamicCount, dynamicOptions, foundIdx,
                    shouldUpdateCache ? "" : (" (giữ cached=" + cachedRikuMenuIndex + ")")));

            if (rikuMenuLatch != null && !rikuMenuLatch.isDone()) {
                rikuMenuLatch.complete(foundIdx);
            }
        } catch (Throwable t) {
            if (rikuMenuLatch != null && !rikuMenuLatch.isDone()) {
                rikuMenuLatch.complete(1);
            }
        }
    }

    public int findStaticRikuQuestMenuIndex() {
        String[][] menus = readRikuStaticMenus();
        if (menus != null) {
            for (int i = 0; i < menus.length; i++) {
                if (menus[i] != null) {
                    for (String s : menus[i]) {
                        if (isDailyQuestMenuLabel(s)) {
                            return i;
                        }
                    }
                }
            }
        }
        return -1;
    }

    public int resolveRikuMenuIndex() {
        if (cachedRikuMenuIndex >= 0) {
            return cachedRikuMenuIndex;
        }
        try {
            int rikuId = findRikuNpcId();
            rikuMenuLatch = new CompletableFuture<>();
            isRequestingRikuMenu = true;

            // Gửi Packet 40 (bK.h(rikuId))
            e.submit(() -> {
                try {
                    Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                    if (service != null) {
                        e.call(service, "bK", "h", void.class, new Class<?>[]{int.class}, rikuId);
                    }
                } catch (Throwable ignored) {}
            });

            Integer idx = rikuMenuLatch.get(1500, TimeUnit.MILLISECONDS);
            if (idx != null && idx >= 0) {
                cachedRikuMenuIndex = idx;
                e.notice(String.format("[NVHN] Đã dò động menuIdx của Rikudou: menuIdx=%d", cachedRikuMenuIndex));
                return cachedRikuMenuIndex;
            }
        } catch (Throwable ignored) {
        } finally {
            isRequestingRikuMenu = false;
        }

        int fallback = findRikuQuestMenuIndex();
        cachedRikuMenuIndex = fallback;
        e.notice(String.format("[NVHN] Opcode 40 không phản hồi -> Dùng fallback: menuIdx=%d", fallback));
        return fallback;
    }

    private static boolean isNoiseMusicMarquee(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.startsWith("avatar musik::") && !lower.contains("đồng ý");
    }

    public void received(Protocol.Packet packet) {
        if (!running || e.isClosed()) return;
        if (packet.command() == 38 || packet.command() == 39) {
            try {
                var in = packet.reader();
                short npcId = in.readShort();
                String text = in.readUTF();
                if ((npcId == 25 || npcId == findRikuNpcId()) && !isNoiseMusicMarquee(text)) {
                    e.notice("[NVHN] Rikudou phản hồi: " + text);
                    onRikudouMessageReceived(text);
                }
            } catch (Throwable ignored) {}
        }
    }

    public void onServerDialog(String text, Object... commands) {
        if (text == null || text.isEmpty()) return;
        if (!isNoiseMusicMarquee(text)) {
            e.notice("[NVHN] Rikudou phản hồi: " + text);
            onRikudouMessageReceived(text);
        }
        dismissSafeDialogOptions();
    }

    public void onRikudouMessageReceived(String text) {
        if (text == null || text.isEmpty()) return;
        if (isBadRikuMenuFeedbackText(text)) {
            rikuBadMenuFeedback = text;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("đây là lần nhận nhiệm vụ thứ")
                || lower.contains("day la lan nhan nhiem vu thu")
                || lower.contains("nhiệm vụ lần trước ta giao")
                || lower.contains("nhiem vu lan truoc ta giao")) {
            rikuQuestAssignedOrPendingSync = true;
        }
        if (lower.contains("làm hết nhiệm vụ")
                || lower.contains("hoàn thành hết nhiệm vụ")
                || lower.contains("hết nhiệm vụ ta giao")
                || lower.contains("hết nhiệm vụ hôm nay")
                || lower.contains("quay lại vào ngày mai")
                || lower.contains("quay lại ngày mai")
                || lower.contains("mai hãy quay lại")
                || lower.contains("ngày mai hãy quay lại")
                || lower.contains("20/20")
                || lower.contains("chưa đủ cấp")
                || lower.contains("level 20")
                || lower.contains("cấp 20")
                || lower.contains("chưa đủ trình độ")
                || lower.contains("chưa đủ điều kiện")
                || lower.contains("nhiệm vụ chính tuyến")
                || lower.contains("nhiệm vụ trước")) {
            rikudouExhaustedOrIneligible = true;
            exhaustedReason = text;
        }
    }

    public Object getDailyQuest() {
        try {
            CompletableFuture<Object> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    future.complete(e.call(null, "aL", "a", e.type("bm"), new Class<?>[]{int.class}, 0));
                } catch (Throwable t) {
                    future.complete(null);
                }
            });
            return future.get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isClientRootMenu(LegacyEngine.Screen s) {
        if (s == null) return false;
        if (s.form() != null) return true;
        List<LegacyEngine.Option> opts = s.options();
        if (opts == null || opts.isEmpty()) return false;
        return opts.stream().anyMatch(o -> o.label() != null &&
                (o.label().startsWith("Tàn sát") || o.label().contains("Auto50") || o.label().contains("Đập đồ riêng")
                        || o.label().contains("Giao dịch") || o.label().contains("Auto Hang động")));
    }

    public int findDailyQuestMenuIndex() {
        return findRikuQuestMenuIndex();
    }

    public int freeBagSlots() {
        try {
            CompletableFuture<Integer> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    Object free = e.call(null, "A", "a", int.class, new Class<?>[0]);
                    if (free instanceof Integer count) {
                        future.complete(count);
                        return;
                    }
                } catch (Throwable ignored) {}
                if (e.gear() != null) {
                    try {
                        Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                        future.complete(e.gear().free(me));
                        return;
                    } catch (Throwable ignored) {}
                }
                future.complete(30);
            });
            return future.get(2, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            return 30;
        }
    }

    public boolean moveToRikudou() {
        try {
            int rikuId = findRikuNpcId();
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    Object npc = e.call(null, "bP", "b", e.type("cE"), new Class<?>[]{int.class}, rikuId);
                    if (npc == null) {
                        Object cv = e.field(null, "bP", "n", e.type("cv"));
                        if (cv instanceof Vector<?> vec) {
                            for (Object obj : vec) {
                                if (obj == null) continue;
                                Object be = e.field(obj, "cE", "a", e.type("be"));
                                if (be != null) {
                                    String name = (String) e.field(be, "be", "a", String.class);
                                    int templateId = (Integer) e.field(be, "be", "a", int.class);
                                    if (templateId == rikuId || (name != null && name.toLowerCase(Locale.ROOT).contains("riku"))) {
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
                        Object focused = null;
                        try { focused = e.field(me, "aL", "a", e.type("cE")); } catch (Throwable ignored) {}
                        if (px == nx && py == ny && focused == npc) {
                            future.complete(false); // already positioned & focused on Rikudou; avoid duplicate move packet/sleep
                            return;
                        }
                        int dist = Math.max(Math.abs(px - nx), Math.abs(py - ny));
                        if (dist > 30) {
                            e.notice(String.format("[NVHN] Di chuyển tới Rikudou: Player=(%d,%d) -> Rikudou=(%d,%d) [kc: %dpx]", px, py, nx, ny, dist));
                        } else {
                            e.notice(String.format("[NVHN] Đồng bộ vị trí sát Rikudou: Player=(%d,%d), Rikudou=(%d,%d) [kc: %dpx]", px, py, nx, ny, dist));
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
            boolean moved = future.get(3, TimeUnit.SECONDS);
            Thread.sleep(moved ? 700 : 120);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean dismissSafeDialogOptions() {
        try {
            var s = e.screen();
            if (s != null && !isClientRootMenu(s) && s.options() != null && !s.options().isEmpty()) {
                for (int i = 0; i < s.options().size(); i++) {
                    String lbl = s.options().get(i).label();
                    if (lbl != null) {
                        String l = lbl.toLowerCase(Locale.ROOT).trim();
                        if (l.equals("không") || l.equals("khong") || l.equals("no")
                                || l.equals("hủy") || l.equals("huy") || l.equals("cancel")
                                || l.equals("đóng") || l.equals("dong") || l.equals("close")) {
                            e.choose(s.revision(), i, "");
                            Thread.sleep(200);
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean dismissStuckDialogs() {
        return dismissSafeDialogOptions();
    }

    public boolean handleConfirmDialog() {
        try {
            var s = e.screen();
            if (s != null && !isClientRootMenu(s) && s.options() != null && !s.options().isEmpty()) {
                String title = s.title() != null ? s.title().toLowerCase(Locale.ROOT) : "";

                // Ghi nhận nếu server phản hồi lý do từ chối
                if (s.title() != null && !s.title().isEmpty()) {
                    onRikudouMessageReceived(s.title());
                }

                // Nếu là dialog quảng cáo Avatar Musik hoặc Rikudou từ chối -> Đóng an toàn
                if (title.contains("avatar") || title.contains("musik") || title.contains("tải game") || title.contains("tai game")
                        || rikudouExhaustedOrIneligible) {
                    dismissSafeDialogOptions();
                    return false;
                }

                // Chỉ bấm "Có" / "Đồng ý" / "OK" nếu tiêu đề liên quan đến xác nhận nhiệm vụ
                boolean isQuestConfirm = title.contains("nhiệm vụ") || title.contains("nv") || title.contains("nhận") || title.contains("hoàn thành");
                if (isQuestConfirm) {
                    for (int i = 0; i < s.options().size(); i++) {
                        String lbl = s.options().get(i).label();
                        if (lbl != null) {
                            String l = lbl.toLowerCase(Locale.ROOT).trim();
                            if (l.equals("có") || l.equals("co") || l.equals("đồng ý") || l.equals("dong y")
                                    || l.equals("ok") || l.equals("xác nhận") || l.equals("xac nhan") || l.equals("hoàn thành") || l.equals("hoan thanh")) {
                                e.choose(s.revision(), i, "");
                                return true;
                            }
                        }
                    }
                }

                // Hộp thoại lạ khác -> Đóng an toàn (không bấm bừa Có / OK)
                dismissSafeDialogOptions();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean isMatchingSubOption(String label, String subOptionName) {
        if (label == null) return false;
        String lower = label.toLowerCase();
        String target = subOptionName.toLowerCase();
        if (target.contains("nhận") || target.contains("nhan")) {
            return lower.contains("nhận") || lower.contains("nhan");
        } else if (target.contains("hoàn thành") || target.contains("hoan thanh")) {
            return lower.contains("hoàn thành") || lower.contains("hoan thanh") || lower.contains("hoàn tất");
        } else if (target.contains("đi làm") || target.contains("di lam") || target.contains("nhiệm vụ")) {
            return lower.contains("đi làm") || lower.contains("di lam") || lower.contains("làm nv");
        }
        return lower.contains(target);
    }

    /**
     * Tương tác trực tiếp với NPC Rikudou:
     * 1. Di chuyển sát NPC Rikudou tại Haruna (< 30px)
     * 2. Dò động menuIdx qua Opcode 40 cho từng acc (chặn bH.a tự click quảng cáo)
     * 3. Gửi lệnh native bP.a (Packet 29) TRỰC TIẾP
     *
     * optCode mapping:
     *    - optCode = 0: Nhận NV (bP.a(rikuId, menuIdx, 0))
     *    - optCode = 2: Hoàn thành NV (bP.a(rikuId, menuIdx, 2))
     *    - optCode = 3: Đi làm NV (bP.a(rikuId, menuIdx, 3))
     */
    public boolean chooseRikudouSubOption(String subOptionName) {
        try {
            int rikuId = findRikuNpcId();
            int optCode = (subOptionName.contains("nhận") || subOptionName.contains("nhan")) ? 0
                    : ((subOptionName.contains("hoàn thành") || subOptionName.contains("hoan thanh")) ? 2 : 3);

            // 1. Dọn dẹp dialog kẹt an toàn nếu có
            dismissSafeDialogOptions();

            // 2. Di chuyển sát đến NPC Rikudou tại Haruna trước khi gửi gói tin
            moveToRikudou();

            // 3. Dò động menuIdx qua Opcode 40 cho từng acc
            int menuIdx = resolveRikuMenuIndex();
            if (menuIdx < 0) menuIdx = findRikuQuestMenuIndex();
            if (menuIdx < 0) menuIdx = 1;

            e.notice(String.format("[NVHN] chooseRikudouSubOption: rikuId=%d, menuIdx=%d, optCode=%d, action='%s'",
                    rikuId, menuIdx, optCode, subOptionName));

            // 4. Gửi lệnh native bP.a TRỰC TIẾP (Packet 29)
            final int fMenuIdx = menuIdx;
            e.submit(() -> {
                try {
                    e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, fMenuIdx, optCode);
                } catch (Throwable t) {
                    e.notice("[NVHN] Lỗi gọi native bP.a tới Rikudou: " + t.getMessage());
                }
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(300);
            return true;
        } catch (Throwable t) {
            e.notice("[NVHN] Lỗi tương tác NPC Rikudou: " + t.getMessage());
            return false;
        }
    }

    public void talkNpcReceiveQuest() {
        chooseRikudouSubOption("nhận");
    }

    public void talkNpcGoQuestMap() {
        chooseRikudouSubOption("đi làm");
    }

    public void talkNpcCompleteQuest() {
        chooseRikudouSubOption("hoàn thành");
    }

    public boolean isDailyQuestsExhausted() {
        if (doneToday) return true;
        int remaining = getClientRemainingQuests();
        if (remaining == 0) return true;

        try {
            Object nf = e.field(null, "n", "f", int.class);
            if (nf instanceof Integer count && count >= 21) {
                return true;
            }
        } catch (Throwable ignored) {}

        List<String> all = e.messages();
        int from = Math.max(startMessageIndex, all.size() > 50 ? all.size() - 50 : 0);
        for (int i = from; i < all.size(); i++) {
            String msg = all.get(i).toLowerCase();
            if (msg.contains("làm hết nhiệm vụ")
                    || msg.contains("hoàn thành hết nhiệm vụ")
                    || msg.contains("hết nhiệm vụ ta giao")
                    || msg.contains("hết nhiệm vụ hôm nay")
                    || msg.contains("quay lại vào ngày mai")
                    || msg.contains("quay lại ngày mai")
                    || msg.contains("mai hãy quay lại")
                    || msg.contains("ngày mai hãy quay lại")
                    || msg.contains("hết nhiệm vụ")) {
                return true;
            }
        }
        try {
            var screen = e.screen();
            if (screen != null && screen.title() != null) {
                String text = screen.title().toLowerCase();
                if (text.contains("làm hết nhiệm vụ")
                        || text.contains("hoàn thành hết nhiệm vụ")
                        || text.contains("hết nhiệm vụ ta giao")
                        || text.contains("hết nhiệm vụ hôm nay")
                        || text.contains("quay lại vào ngày mai")
                        || text.contains("quay lại ngày mai")
                        || text.contains("mai hãy quay lại")
                        || text.contains("ngày mai hãy quay lại")
                        || text.contains("hết nhiệm vụ")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private String getMonsterName(int monsterId) {
        String name = "Quái " + monsterId;
        try {
            Object array = e.field(null, "cD", "a", e.type("[Lbq;"));
            if (array != null && monsterId >= 0 && monsterId < Array.getLength(array)) {
                Object bq = Array.get(array, monsterId);
                if (bq != null) {
                    name = Objects.toString(e.field(bq, "bq", "a", String.class), name);
                }
            }
        } catch (Throwable ignored) {}
        return name;
    }

    public int findMonsterLevel(int monsterId) {
        try {
            CompletableFuture<Integer> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    Object cv = e.field(null, "bP", "m", e.type("cv"));
                    if (cv instanceof Vector<?> vec) {
                        for (Object obj : vec) {
                            if (obj == null) continue;
                            int k = (Integer) e.field(obj, "cD", "k", int.class);
                            if (k == monsterId) {
                                short level = (Short) e.field(obj, "cD", "c", short.class);
                                if (level > 0) {
                                    future.complete((int) level);
                                    return;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                future.complete(-1);
            });
            return future.get(2, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private int switchToQuestZoneOrFallback(int expectedMap, int preferredZone, String context,
                                            java.util.function.BooleanSupplier keepRunning) throws InterruptedException {
        if (preferredZone < 0) return -1;
        if (e.switchZoneWithRetry(expectedMap, preferredZone, 3, e.zoneSwitchWaitMs, e.zoneSwitchRetryDelayMs, keepRunning)) {
            return preferredZone;
        }
        int curMap = e.currentMapIdDirect();
        int curZone = e.currentZoneDirect();
        if (curZone >= 0 && (curMap < 0 || curMap == expectedMap)) {
            e.notice(String.format("[NVHN] %s: chuyển khu %d thất bại sau 3 lần thử -> giữ khu hiện tại %d (task.b=%d) để đánh tiếp!",
                    context, preferredZone, curZone, curZone));
            try {
                Object activeTask = e.field(null, "A", "a", e.type("c"));
                if (activeTask != null) {
                    e.set(activeTask, "c", "b", int.class, curZone);
                    e.call(null, "c", "i", void.class, new Class<?>[0]);
                }
            } catch (Throwable ignored) {}
            return curZone;
        }
        return preferredZone;
    }

    private void startFarmingMonster(int monsterId, int mapId, int zone) {
        try {
            // Luôn lưu lệnh khóa theo ID template quái (tsx <id>) để không bao giờ bị tụt về 'Tàn sát all' khi quái chưa kịp hồi sinh
            savedNvhnCommand = "tsx " + monsterId;
            e.notice(String.format("[NVHN] Khóa mục tiêu quái nhiệm vụ theo ID bm.d=%d tại Map %d Khu %d: 'tsx %d'...",
                    monsterId, mapId, zone, monsterId));
            saveSettings();
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    future.complete(e.invokeLegacyAutoCommand("tsx" + monsterId, mapId, zone, false));
                } catch (Throwable t) {
                    future.complete(false);
                }
            });
            try {
                future.get(5, TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            e.notice("[NVHN] Lỗi bật tàn sát: " + t.getMessage());
        }
    }

    public void settingsForm() {
        Form form = new Form("Cài đặt Nhiệm vụ hằng ngày");
        ChoiceGroup enableGroup = new ChoiceGroup("Tự động chạy theo lịch", 1);
        enableGroup.append("Bật tự động theo giờ", null);
        enableGroup.append("Tắt tự động", null);
        enableGroup.setSelectedIndex(enabled ? 0 : 1, true);
        form.append(enableGroup);

        TextField tfTime = new TextField("Giờ làm NV (VD: 06:00 hoặc 06:00,12:00)", scheduleTimes, 100, 0);
        form.append(tfTime);

        TextField tfZone = new TextField("Khu làm nhiệm vụ (Mặc định: 18)", String.valueOf(questZone), 5, 2);
        form.append(tfZone);

        TextField tfVillage = new TextField("Làng lưu tọa độ gốc (0 = Tự động)", String.valueOf(customHomeVillage), 5, 2);
        form.append(tfVillage);

        form.append("Tiến độ hôm nay: " + questsCompletedToday + "/20 nhiệm vụ. Trạng thái: " + currentStep);

        Command saveCmd = new Command("Lưu", 4, 0);
        Command runCmd = new Command("Chạy ngay", 1, 1);
        Command cancelCmd = new Command("Quay lại", 2, 2);
        form.addCommand(saveCmd);
        form.addCommand(runCmd);
        form.addCommand(cancelCmd);

        form.setCommandListener((cmd, d) -> {
            try {
                if (cmd == saveCmd || cmd == runCmd) {
                    boolean newEn = enableGroup.isSelected(0);
                    String newTimes = tfTime.getString().trim();
                    int newZone = 18;
                    try { newZone = Integer.parseInt(tfZone.getString().trim()); } catch (Throwable ignored) {}
                    int newVillage = 0;
                    try { newVillage = Integer.parseInt(tfVillage.getString().trim()); } catch (Throwable ignored) {}

                    this.enabled = newEn;
                    this.scheduleTimes = newTimes.isEmpty() ? "06:00" : newTimes;
                    this.questZone = Math.max(0, Math.min(30, newZone));
                    this.customHomeVillage = Math.max(0, newVillage);
                    saveSettings();
                    e.notice("[NVHN] Đã lưu cài đặt Nhiệm vụ hằng ngày.");

                    if (cmd == runCmd) {
                        start();
                    }
                }
                e.rootMenu();
            } catch (Throwable t) {
                e.notice("[NVHN] Lỗi lưu form: " + t.getMessage());
            }
        });

        e.display(form);
    }

    public synchronized void saveSettings() {
        try {
            Properties p = new Properties();
            p.setProperty("enabled", String.valueOf(enabled));
            p.setProperty("scheduleTimes", scheduleTimes != null ? scheduleTimes : "06:00");
            p.setProperty("questZone", String.valueOf(questZone));
            p.setProperty("customHomeVillage", String.valueOf(customHomeVillage));
            p.setProperty("questsCompletedToday", String.valueOf(questsCompletedToday));
            p.setProperty("lastDayChecked", String.valueOf(lastDayChecked));
            p.setProperty("inProgress", String.valueOf(inProgress));
            p.setProperty("doneToday", String.valueOf(doneToday));
            p.setProperty("harunaLtdSaved", String.valueOf(harunaLtdSaved));
            p.setProperty("pendingReturnToFarm", String.valueOf(pendingReturnToFarm));
            p.setProperty("isFarmingQuest", String.valueOf(isFarmingQuest));
            p.setProperty("savedFarmMap", String.valueOf(savedFarmMap));
            p.setProperty("savedFarmZone", String.valueOf(savedFarmZone));
            p.setProperty("savedFarmCommand", savedFarmCommand != null ? savedFarmCommand : "ts");
            p.setProperty("savedHomeMap", String.valueOf(savedHomeMap));
            p.setProperty("savedRemapEnabled", String.valueOf(savedRemapEnabled));
            p.setProperty("savedNvhnCommand", savedNvhnCommand != null ? savedNvhnCommand : "");
            p.setProperty("currentQuestMap", String.valueOf(currentQuestMap));
            p.setProperty("currentQuestZone", String.valueOf(currentQuestZone));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            p.store(out, "Daily Quest Settings");
            e.record("DailyQuestSettings", out.toByteArray());
        } catch (Throwable ignored) {}
    }

    public synchronized void loadSettings() {
        try {
            byte[] bytes = e.record("DailyQuestSettings");
            if (bytes == null) return;
            Properties p = new Properties();
            p.load(new ByteArrayInputStream(bytes));
            if (p.containsKey("enabled")) enabled = Boolean.parseBoolean(p.getProperty("enabled"));
            if (p.containsKey("scheduleTimes")) scheduleTimes = p.getProperty("scheduleTimes");
            if (p.containsKey("questZone")) questZone = Integer.parseInt(p.getProperty("questZone"));
            if (p.containsKey("customHomeVillage")) customHomeVillage = Integer.parseInt(p.getProperty("customHomeVillage"));
            if (p.containsKey("questsCompletedToday")) questsCompletedToday = Integer.parseInt(p.getProperty("questsCompletedToday"));
            if (p.containsKey("lastDayChecked")) lastDayChecked = Integer.parseInt(p.getProperty("lastDayChecked"));
            if (p.containsKey("inProgress")) inProgress = Boolean.parseBoolean(p.getProperty("inProgress"));
            if (p.containsKey("doneToday")) doneToday = Boolean.parseBoolean(p.getProperty("doneToday"));
            if (p.containsKey("harunaLtdSaved")) harunaLtdSaved = Boolean.parseBoolean(p.getProperty("harunaLtdSaved"));
            if (p.containsKey("pendingReturnToFarm")) pendingReturnToFarm = Boolean.parseBoolean(p.getProperty("pendingReturnToFarm"));
            if (p.containsKey("isFarmingQuest")) isFarmingQuest = Boolean.parseBoolean(p.getProperty("isFarmingQuest"));
            if (p.containsKey("savedFarmMap")) savedFarmMap = Integer.parseInt(p.getProperty("savedFarmMap"));
            if (p.containsKey("savedFarmZone")) savedFarmZone = Integer.parseInt(p.getProperty("savedFarmZone"));
            if (p.containsKey("savedFarmCommand")) savedFarmCommand = p.getProperty("savedFarmCommand");
            if (p.containsKey("savedHomeMap")) savedHomeMap = Integer.parseInt(p.getProperty("savedHomeMap"));
            if (p.containsKey("savedRemapEnabled")) savedRemapEnabled = Boolean.parseBoolean(p.getProperty("savedRemapEnabled"));
            if (p.containsKey("savedNvhnCommand")) savedNvhnCommand = p.getProperty("savedNvhnCommand");
            if (p.containsKey("currentQuestMap")) currentQuestMap = Integer.parseInt(p.getProperty("currentQuestMap"));
            if (p.containsKey("currentQuestZone")) currentQuestZone = Integer.parseInt(p.getProperty("currentQuestZone"));
        } catch (Throwable ignored) {}
    }
}
