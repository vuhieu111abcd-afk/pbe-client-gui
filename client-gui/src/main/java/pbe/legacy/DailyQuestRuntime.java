package pbe.legacy;

import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.TextField;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Array;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
    private volatile String currentStep = "Chưa chạy";
    private volatile int questsCompletedToday = 0;
    private volatile int lastDayChecked = -1;
    private final Set<String> triggeredToday = Collections.synchronizedSet(new HashSet<>());
    private volatile Thread executionThread;

    // State preserved during quest sequence
    private volatile int savedFarmMap = -1;
    // Tầng 1: Gốc (Root Farm Profile)
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";
    private volatile int savedHomeMap = -1;
    private volatile boolean farmRestored = false;
    private volatile int startMessageIndex = 0;

    // Tầng 2: Tạm thời cho từng nhiệm vụ (Current Quest Profile)
    private volatile int currentQuestMap = -1;
    private volatile int currentQuestZone = -1;
    private volatile boolean isFarmingQuest = false;

    public int currentQuestMap() { return currentQuestMap; }
    public int currentQuestZone() { return currentQuestZone; }
    public boolean isFarmingQuest() { return isFarmingQuest; }

    public DailyQuestRuntime(LegacyEngine engine) {
        this.e = engine;
        loadSettings();
    }

    public boolean enabled() { return enabled; }
    public void setEnabled(boolean en) {
        this.enabled = en;
        saveSettings();
        e.notice("[NVHN] Tự động làm nhiệm vụ theo giờ: " + (en ? "BẬT (" + scheduleTimes + ")" : "TẮT"));
    }

    public String scheduleTimes() { return scheduleTimes; }
    public void setScheduleTimes(String times) {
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
    public String currentStep() { return currentStep; }
    public int questsCompletedToday() { return questsCompletedToday; }
    public int savedFarmMap() { return savedFarmMap; }
    public int savedFarmZone() { return savedFarmZone; }
    public String savedFarmCommand() { return savedFarmCommand; }
    public int savedHomeMap() { return savedHomeMap; }

    public boolean shouldResumeOnReconnect() {
        return enabled && inProgress && questsCompletedToday < 20;
    }

    public synchronized void resumeAfterReconnect() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        if (questsCompletedToday >= 20 || isDailyQuestsExhausted()) {
            inProgress = false;
            saveSettings();
            return;
        }
        e.notice(String.format("[NVHN] Đăng nhập lại thành công -> Tiếp tục làm nhiệm vụ hằng ngày (%d/20)!", questsCompletedToday));
        start();
    }

    public synchronized void start() {
        if (running) {
            e.notice("[NVHN] Tiến trình làm nhiệm vụ hằng ngày đang chạy.");
            return;
        }
        if (e.isClosed() || !e.ready()) {
            e.notice("[NVHN] Client chưa sẵn sàng.");
            return;
        }
        try {
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Bangkok"));
            int currentDay = now.getDayOfYear();
            if (lastDayChecked != currentDay) {
                lastDayChecked = currentDay;
                questsCompletedToday = 0;
                inProgress = false;
                triggeredToday.clear();
                saveSettings();
            }
        } catch (Throwable ignored) {}
        running = true;
        inProgress = true;
        saveSettings();
        currentStep = "Khởi động tiến trình";
        executionThread = new Thread(this::runSequence, "pbe-daily-quest-" + System.currentTimeMillis());
        executionThread.setDaemon(true);
        executionThread.setContextClassLoader(e.loader());
        executionThread.start();
    }

    public synchronized void stopByUser() {
        if (!running && !inProgress) return;
        running = false;
        inProgress = false;
        isFarmingQuest = false;
        currentQuestMap = -1;
        currentQuestZone = -1;
        currentStep = "Đã dừng bởi người dùng";
        if (executionThread != null) {
            executionThread.interrupt();
            try {
                executionThread.join(500);
            } catch (Throwable ignored) {}
            executionThread = null;
        }
        saveSettings();
        try {
            e.command("p");
        } catch (Throwable ignored) {}
        e.notice("[NVHN] Đã dừng tiến trình làm nhiệm vụ hằng ngày.");
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        isFarmingQuest = false;
        currentQuestMap = -1;
        currentQuestZone = -1;
        if (executionThread != null) {
            executionThread.interrupt();
            try {
                executionThread.join(500);
            } catch (Throwable ignored) {}
            executionThread = null;
        }
        try {
            e.command("p");
        } catch (Throwable ignored) {}
    }

    public void checkSchedule() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        try {
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Bangkok"));
            int currentDay = now.getDayOfYear();
            if (lastDayChecked != currentDay) {
                lastDayChecked = currentDay;
                questsCompletedToday = 0;
                inProgress = false;
                triggeredToday.clear();
                saveSettings();
            }

            int remaining = getClientRemainingQuests();
            if (remaining == 0 || questsCompletedToday >= 20 || isDailyQuestsExhausted()) {
                if (inProgress) {
                    inProgress = false;
                    saveSettings();
                }
                return;
            }

            // Trường hợp 1: Tiến trình đang dở dang (inProgress = true) -> Tiếp tục luôn
            if (inProgress) {
                e.notice(String.format("[NVHN] Tiếp tục tiến trình dở dang (còn %d/20 nhiệm vụ)...",
                        remaining > 0 ? remaining : (20 - questsCompletedToday)));
                start();
                return;
            }

            // Trường hợp 2: Kiểm tra đến giờ hoặc đã qua giờ làm NV chưa (chưa đến bỏ qua)
            int currentMinutes = now.getHour() * 60 + now.getMinute();
            List<String> list = parseTimeList(scheduleTimes);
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
                int remDisplay = remaining > 0 ? remaining : (20 - questsCompletedToday);
                e.notice(String.format("[NVHN] Đã đến/qua giờ cài đặt (%s) và hôm nay còn %d/20 nhiệm vụ -> Bắt đầu làm nhiệm vụ!",
                        matchedTime, remDisplay));
                start();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Kiểm tra xem Nhiệm vụ hằng ngày có đang chạy, đang dở dang hoặc đã đến/qua giờ chạy mà chưa xong 20 NV:
     * - enabled = true
     * - Chưa hoàn thành 20 NV hôm nay (còn > 0 và !isDailyQuestsExhausted)
     * - Đang chạy (running), hoặc dở dang (inProgress), hoặc thời gian hiện tại đã đến / qua giờ hẹn (scheduleTimes)
     */
    public boolean shouldYieldToDailyQuest() {
        if (!enabled) return false;
        syncQuestCount();
        int remaining = getClientRemainingQuests();
        if (remaining == 0 || questsCompletedToday >= 20 || isDailyQuestsExhausted()) return false;
        if (running || inProgress) return true;

        try {
            var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
            int currentMinutes = now.getHour() * 60 + now.getMinute();
            List<String> list = parseTimeList(scheduleTimes);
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

    private void runSequence() {
        farmRestored = false;
        startMessageIndex = e.messages().size();
        try {
            // 1. Capture current farming state
            currentStep = "Lưu trạng thái farm ban đầu";
            LegacyEngine.LiveStats cur = e.liveStats();
            if (cur == null || cur.mapId() < 0) {
                e.notice("[NVHN] Không xác định được vị trí nhân vật hiện tại.");
                running = false;
                return;
            }
            if (!inProgress || savedFarmMap < 0) {
                int resumeMap = e.resumeMapId();
                int resumeZone = e.resumeZone();
                if (resumeMap >= 0 && resumeMap != 27) {
                    savedFarmMap = resumeMap;
                    savedFarmZone = resumeZone >= 0 ? resumeZone : (cur != null ? cur.zone() : 0);
                } else if (cur != null && cur.mapId() != 27) {
                    savedFarmMap = cur.mapId();
                    savedFarmZone = cur.zone();
                } else {
                    if (savedFarmMap < 0) savedFarmMap = (cur != null ? cur.mapId() : 27);
                    if (savedFarmZone < 0) savedFarmZone = (cur != null ? cur.zone() : 0);
                }
                String cmd = e.autoTaskCommand();
                if (cmd != null && !cmd.isEmpty()) savedFarmCommand = cmd;
                if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";

                if (customHomeVillage > 0) {
                    savedHomeMap = customHomeVillage;
                } else if (savedHomeMap <= 0) {
                    savedHomeMap = findNearestVillage(savedFarmMap);
                }
                if (!running) return;
                inProgress = true;
                saveSettings();
            }
            if (!running) return;

            e.notice(String.format("[NVHN] Bắt đầu chuỗi NVHN. Map treo: %d, Khu: %d, Lệnh: '%s', Làng LTD gốc: %d.",
                    savedFarmMap, savedFarmZone, savedFarmCommand, savedHomeMap));

            // Stop farming auto
            e.legacyCommand("p");
            Thread.sleep(400);

            // 2. Travel to Trường Haruna (map 27) với cơ chế tự hồi sinh nếu chết giữa đường
            currentStep = "Đang chạy về Trường Haruna (map 27)";
            e.notice("[NVHN] Đang di chuyển về Trường Haruna...");
            if (!travelToHarunaWithRevive()) {
                e.notice("[NVHN] Không thể di chuyển đến Trường Haruna (map 27).");
                returnToOriginalFarm();
                running = false;
                return;
            }

            // 3. Save temporary respawn point via LTD at Haruna
            currentStep = "Lưu tọa độ tạm thời tại Haruna";
            e.legacyCommand("ltd");
            Thread.sleep(1000);
            e.notice("[NVHN] Đã lưu tọa độ tạm thời tại Trường Haruna.");

            // 4. Quest loop (làm đến khi hết nhiệm vụ theo sơ đồ)
            while (running && !e.isClosed()) {
                // 4.1 Luôn đảm bảo nhân vật còn sống và đang ở tại Trường Haruna
                if (!ensureAtHarunaAlive()) {
                    e.notice("[NVHN] Không thể đảm bảo nhân vật còn sống tại Trường Haruna (map 27).");
                    break;
                }

                // 4.2 Đồng bộ số lượng nhiệm vụ từ client / server (x/20)
                syncQuestCount();
                if (isDailyQuestsExhausted()) {
                    e.notice(String.format("[NVHN] Đã hoàn thành hết nhiệm vụ hôm nay (%d/20)!", questsCompletedToday));
                    break;
                }

                Object quest = getDailyQuest();

                // 4.3 NẾU NHIỆM VỤ HIỆN TẠI ĐÃ ĐỦ QUÁI (chưa trả) -> BẤM 'HOÀN THÀNH' TRƯỚC!
                if (quest != null) {
                    int qTarget = (Integer) e.field(quest, "bm", "c", int.class);
                    int qDone = (Integer) e.field(quest, "bm", "b", int.class);
                    if (qDone >= qTarget) {
                        currentStep = String.format("Trả nhiệm vụ đã xong (%d/%d)", qDone, qTarget);
                        e.notice(String.format("[NVHN] Nhiệm vụ hiện tại đã đủ quái (%d/%d) -> Bấm 'NV mỗi ngày' -> 'Hoàn thành' để trả nhiệm vụ...", qDone, qTarget));
                        boolean turnedIn = completeQuestWithRetry();
                        if (turnedIn) {
                            syncQuestCount();
                            saveSettings();
                            e.notice(String.format("[NVHN] Đã trả thành công nhiệm vụ (%d/20 đã xong) -> Tiếp tục nhận NV mới!", questsCompletedToday));
                            if (isDailyQuestsExhausted()) break;
                        } else {
                            e.notice("[NVHN] Chưa trả được nhiệm vụ -> Thử lại...");
                        }
                        continue;
                    }
                }

                // 4.4 NẾU CHƯA CÓ NHIỆM VỤ -> BẤM 'NV MỖI NGÀY' -> 'NHẬN'
                if (quest == null) {
                    currentStep = String.format("Nhận nhiệm vụ mới (%d/20 đã xong)", questsCompletedToday);
                    e.notice(String.format("[NVHN] Chưa có nhiệm vụ -> Bấm 'NV mỗi ngày' -> 'Nhận' nhiệm vụ mới..."));
                    boolean received = receiveQuestWithRetry();
                    if (!received) {
                        syncQuestCount();
                        if (isDailyQuestsExhausted()) {
                            e.notice("[NVHN] NPC thông báo: Con đã hoàn thành hết nhiệm vụ ta giao, quay lại vào ngày mai!");
                            questsCompletedToday = 20;
                            saveSettings();
                            break;
                        }
                        e.notice("[NVHN] Chưa nhận được nhiệm vụ mới -> Thử lại...");
                        continue;
                    }
                    quest = getDailyQuest();
                    if (quest == null) {
                        if (isDailyQuestsExhausted()) {
                            questsCompletedToday = 20;
                            saveSettings();
                            break;
                        }
                        continue;
                    }
                }

                // 4.5 Lúc này chắc chắn quest != null và qDone < qTarget: Bấm 'NV mỗi ngày' -> 'Đi làm nhiệm vụ'
                int qMap = (Integer) e.field(quest, "bm", "e", int.class);
                int qMonster = (Integer) e.field(quest, "bm", "d", int.class);
                int qTarget = (Integer) e.field(quest, "bm", "c", int.class);
                int qDone = (Integer) e.field(quest, "bm", "b", int.class);
                String monsterName = getMonsterName(qMonster);

                e.notice(String.format("[NVHN] Nhiệm vụ %d/20: Tiêu diệt %d con %s (ID: %d) tại Map %d (Đã xong: %d/%d).",
                        questsCompletedToday + 1, qTarget, monsterName, qMonster, qMap, qDone, qTarget));

                // Bấm vào 'Đi làm nhiệm vụ' để đến map làm NV
                currentStep = String.format("Chọn 'Đi làm nhiệm vụ' để đến Map %d (%s)", qMap, monsterName);
                e.notice("[NVHN] Bấm chọn 'Đi làm nhiệm vụ' tại Rikudou...");
                talkNpcGoQuestMap();
                Thread.sleep(1200);

                // Đảm bảo đến đúng map làm nhiệm vụ (kèm cơ chế tự hồi sinh nếu ngã gục)
                if (!travelToMapWithRevive(qMap)) {
                    e.notice("[NVHN] Không thể di chuyển đến map nhiệm vụ: " + qMap);
                    break;
                }

                // 4.6 Chuyển sang khu nhiệm vụ (mặc định khu 18)
                int targetZone = questZone;
                boolean switched = false;
                currentStep = "Đổi sang Khu " + targetZone;
                e.notice(String.format("[NVHN] Đã đến map %d. Đang chuyển sang khu %d...", qMap, targetZone));

                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        e.legacyCommand("k" + targetZone);
                    } catch (Throwable ignored) {}

                    long zoneDeadline = System.currentTimeMillis() + 10000;
                    while (System.currentTimeMillis() < zoneDeadline) {
                        Thread.sleep(500);
                        var zCur = e.liveStats();
                        if (zCur != null && zCur.zone() == targetZone) {
                            switched = true;
                            break;
                        }
                    }
                    if (switched) {
                        e.notice(String.format("[NVHN] Đã chuyển thành công sang khu %d!", targetZone));
                        break;
                    } else {
                        if (attempt < 3) {
                            e.notice(String.format("[NVHN] Chưa chuyển được khu %d (lần %d/3). Chờ hết cooldown server 10s trước khi thử lại...", targetZone, attempt));
                        } else {
                            e.notice(String.format("[NVHN] Đã thử 3 lần không chuyển được khu %d -> Tiếp tục bật tàn sát tại khu hiện tại.", targetZone));
                        }
                    }
                }
                Thread.sleep(500);

                // 4.7 Bắt đầu Tàn Sát quái nhiệm vụ (ts<n>) tại Tầng 2
                currentStep = String.format("Tàn sát %s (%d/%d) tại Map %d", monsterName, qDone, qTarget, qMap);
                currentQuestMap = qMap;
                currentQuestZone = targetZone;
                isFarmingQuest = true;

                // Bật Remap của game để khi chết tự động hồi sinh và quay lại Map & Khu làm nhiệm vụ
                try { e.set(null, "aL", "R", boolean.class, true); } catch (Throwable ignored) {}
                e.resumeLocation(qMap, targetZone);

                startFarmingMonster(qMonster, qMap, targetZone);

                // 4.8 Vòng lặp theo dõi tiến độ tiêu diệt quái & kiểm tra hành trang
                long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(20);
                while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(1000);

                    Object curQ = getDailyQuest();
                    if (curQ == null) break;
                    int curCount = (Integer) e.field(curQ, "bm", "b", int.class);
                    if (curCount >= qTarget) {
                        e.notice(String.format("[NVHN] Đã hoàn thành mục tiêu %d/%d con %s! Tự sát về Haruna trả NV.",
                                curCount, qTarget, monsterName));
                        break;
                    }

                    // Nếu nhân vật chết: hỗ trợ bấm hồi sinh về làng Haruna (nếu game chưa kịp tự hồi sinh).
                    // Sau đó native Remap (aL.R = true) của client sẽ tự động điều khiển nhân vật chạy bộ trở lại map và khu làm nhiệm vụ!
                    // Tuyệt đối không can thiệp lệnh gm, k, hay ts đè lên trong lúc nhân vật đang chết hoặc đang chạy bộ remap!
                    if (e.isDead()) {
                        e.reviveIfDead();
                    }

                    // Watchdog an toàn: Chỉ khi nhân vật ĐÃ ĐẾN ĐÚNG MAP NHIỆM VỤ mà task tàn sát bị tắt (task == null), mới bật lại
                    var live = e.liveStats();
                    if (live != null && live.mapId() == qMap && !e.isDead() && live.hp() > 0) {
                        try {
                            Object activeTask = e.field(null, "A", "a", e.type("c"));
                            if (activeTask == null) {
                                startFarmingMonster(qMonster, qMap, targetZone);
                            }
                        } catch (Throwable ignored) {}
                    }

                    // Nếu trong quá trình ts hành trang <= 5 ô trống thì về Kojin (map 10) chuyển Khu 20 đập đồ / bán đồ
                    int free = freeBagSlots();
                    if (free <= 5) {
                        e.notice(String.format("[NVHN] Hành trang còn %d ô trống (<= 5) -> Tắt auto 'p', về Làng Kojin (map 10) chuyển Khu 20 để đập đồ / bán đồ...", free));
                        e.legacyCommand("p");
                        Thread.sleep(400);

                        currentStep = "Về Làng Kojin chuyển Khu 20 dọn túi";
                        if (travelToMapWithRevive(10)) {
                            // Chuyển sang Khu 20 tại Làng Kojin (retry 3 lần, mỗi lần 6s)
                            boolean switchedK20 = false;
                            for (int attempt = 1; attempt <= 3; attempt++) {
                                try {
                                    e.legacyCommand("k20");
                                } catch (Throwable ignored) {}

                                long kDeadline = System.currentTimeMillis() + 10000;
                                while (System.currentTimeMillis() < kDeadline) {
                                    Thread.sleep(500);
                                    var zCur = e.liveStats();
                                    if (zCur != null && zCur.mapId() == 10 && zCur.zone() == 20) {
                                        switchedK20 = true;
                                        break;
                                    }
                                }
                                if (switchedK20) {
                                    e.notice("[NVHN] Đã vào Làng Kojin Khu 20 thành công!");
                                    break;
                                } else {
                                    if (attempt < 3) {
                                        e.notice(String.format("[NVHN] Chưa chuyển được Khu 20 tại Kojin (lần %d/3). Chờ hết cooldown server 10s trước khi thử lại...", attempt));
                                    } else {
                                        e.notice("[NVHN] Đã thử 3 lần chưa vào được Khu 20 tại Kojin.");
                                    }
                                }
                            }

                            // Chờ GearRuntime xử lý đập đồ nhanh / bán đồ (chỉ chạy khi ở Map 10 Khu 20)
                            if (switchedK20) {
                                currentStep = "Xử lý đập đồ / dọn túi tại Kojin Khu 20";
                                e.notice("[NVHN] Đang xử lý đập đồ nhanh / bán đồ tại Kojin Khu 20...");
                                long gearWaitDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5);
                                while (running && !e.isClosed() && System.currentTimeMillis() < gearWaitDeadline) {
                                    Thread.sleep(1000);
                                    if (e.gear() == null || (!e.gear().isPausingAuto() && !e.gear().isInVillageMaintenance())) {
                                        break;
                                    }
                                }
                            }

                            // Sau khi xong việc ở Kojin: Kiểm tra xem NVHN có còn làm tiếp hay đã dừng/hoàn thành
                            if (!shouldYieldToDailyQuest()) {
                                e.notice("[NVHN] Đã xong việc tại Kojin và không còn trong thời gian làm NVHN (hoặc đã xong) -> Trở về map treo ban đầu.");
                                returnToOriginalFarm();
                                return;
                            }

                            // Sau khi xong việc: Tự sát (die) để lập tức hồi sinh về Trường Haruna
                            currentStep = "Tự sát về Haruna sau khi xử lý đồ";
                            e.notice("[NVHN] Đã xong việc tại Kojin -> Tự sát (die) để hồi sinh về Trường Haruna tiếp tục nhiệm vụ...");
                            e.legacyCommand("die");
                            long dieWait = System.currentTimeMillis() + 5000;
                            while (running && !e.isClosed() && System.currentTimeMillis() < dieWait) {
                                if (e.isDead()) break;
                                var st = e.liveStats();
                                if (st != null && st.mapId() == 27 && st.hp() > 0) break;
                                Thread.sleep(250);
                            }
                            if (e.isDead()) {
                                e.reviveIfDead();
                                long reviveWait = System.currentTimeMillis() + 5000;
                                while (running && !e.isClosed() && System.currentTimeMillis() < reviveWait) {
                                    var st = e.liveStats();
                                    if (!e.isDead() && st != null && st.hp() > 0) break;
                                    Thread.sleep(250);
                                }
                            }
                            Thread.sleep(500);
                            ensureAtHarunaAlive();

                            // Kiểm tra nếu quái nhiệm vụ đã đủ thì dừng để trả NV
                            Object checkQ = getDailyQuest();
                            if (checkQ != null) {
                                int cCount = (Integer) e.field(checkQ, "bm", "b", int.class);
                                if (cCount >= qTarget) {
                                    e.notice(String.format("[NVHN] Quái nhiệm vụ đã đủ %d/%d! Tiếp tục trả nhiệm vụ.", cCount, qTarget));
                                    break;
                                }
                            }

                            e.notice("[NVHN] Quay lại map nhiệm vụ " + qMap + "...");
                            travelToMapWithRevive(qMap);
                            e.legacyCommand("k" + targetZone);
                            Thread.sleep(500);
                            startFarmingMonster(qMonster, qMap, targetZone);
                        }
                    }
                }

                // Dừng auto quái & kết thúc giai đoạn farm quest Tầng 2
                isFarmingQuest = false;
                currentQuestMap = -1;
                currentQuestZone = -1;
                e.legacyCommand("p");
                Thread.sleep(300);

                // 4.9 Tự sát ('die') để lập tức hồi sinh về Haruna (nơi đã lưu tọa độ 'ltd' tạm thời) để trả NV
                currentStep = "Tự sát về Haruna trả NV";
                e.notice("[NVHN] Đã hoàn thành quái nhiệm vụ -> Tự sát (die) để hồi sinh về Trường Haruna trả NV...");
                e.legacyCommand("die");
                long dieWait = System.currentTimeMillis() + 5000;
                while (running && !e.isClosed() && System.currentTimeMillis() < dieWait) {
                    if (e.isDead()) break;
                    var st = e.liveStats();
                    if (st != null && st.mapId() == 27 && st.hp() > 0) break;
                    Thread.sleep(250);
                }
                if (e.isDead()) {
                    e.reviveIfDead();
                    long reviveWait = System.currentTimeMillis() + 5000;
                    while (running && !e.isClosed() && System.currentTimeMillis() < reviveWait) {
                        var st = e.liveStats();
                        if (!e.isDead() && st != null && st.hp() > 0) break;
                        Thread.sleep(250);
                    }
                }
                Thread.sleep(500);
                ensureAtHarunaAlive();

                // 4.10 Trả nhiệm vụ tại NPC Rikudou (có retry và kiểm tra xác nhận hoàn thành)
                currentStep = "Gặp NPC hoàn thành nhiệm vụ";
                boolean turnedIn = completeQuestWithRetry();
                if (turnedIn) {
                    syncQuestCount();
                    saveSettings();
                    e.notice(String.format("[NVHN] Đã hoàn thành nhiệm vụ (%d/20 đã xong) -> Tiếp tục nhận NV mới!", questsCompletedToday));
                } else {
                    e.notice("[NVHN] Chưa xác nhận được hoàn thành nhiệm vụ -> Sẽ kiểm tra và trả lại ở vòng lặp tiếp theo.");
                }

                if (isDailyQuestsExhausted()) {
                    e.notice("[NVHN] Đã hết nhiệm vụ hôm nay!");
                    break;
                }
            }

            // 5. Khi xong chuỗi NVHN: Đánh dấu đã hoàn thành hôm nay, tắt vòng lặp NVHN, chạy về map đã lưu trong cài đặt bằng gm<n>, đến nơi ltd lại, và resume map/khu và lệnh ts ban đầu
            if (running && !e.isClosed() && isDailyQuestsExhausted()) {
                questsCompletedToday = 20;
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
            if (!e.isClosed() && (questsCompletedToday >= 20 || isDailyQuestsExhausted())) {
                returnToOriginalFarm();
            }
            running = false;
        }
    }

    /**
     * Lấy số lượng nhiệm vụ hằng ngày CÒN LẠI (.../20) trực tiếp từ thông tin nhân vật:
     * - 20/20: còn 20 NV chưa làm
     * - 10/20: còn 10 NV chưa làm
     * - 0/20: hết nhiệm vụ hôm nay -> dừng trigger
     */
    public int getClientRemainingQuests() {
        try {
            var stats = e.liveStats();
            if (stats != null && stats.level() > 0) {
                Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                if (me != null) {
                    Object val = e.field(me, "aL", "J", int.class);
                    if (val instanceof Integer count && count >= 0 && count <= 20) {
                        return count;
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            var stats = e.liveStats();
            if (stats != null && stats.level() > 0) {
                Object bpMe = e.field(null, "bP", "a", e.type("aL"));
                if (bpMe != null) {
                    Object val = e.field(bpMe, "aL", "J", int.class);
                    if (val instanceof Integer count && count >= 0 && count <= 20) {
                        return count;
                    }
                }
            }
        } catch (Throwable ignored) {}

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

            e.notice(String.format("[NVHN] Đang trả nhiệm vụ tại Rikudou (lần %d/3)...", attempt));
            talkNpcCompleteQuest();

            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(400); } catch (Throwable ignored) {}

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

    public boolean receiveQuestWithRetry() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (!ensureAtHarunaAlive()) return false;
            if (isDailyQuestsExhausted()) return false;

            e.notice(String.format("[NVHN] Đang nhận nhiệm vụ tại Rikudou (lần %d/3)...", attempt));
            talkNpcReceiveQuest();

            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(400); } catch (Throwable ignored) {}
                if (getDailyQuest() != null) {
                    return true;
                }
                if (isDailyQuestsExhausted()) {
                    return false;
                }
            }
        }
        return getDailyQuest() != null;
    }

    /**
     * Di chuyển đến map chỉ định với cơ chế tự động hồi sinh nếu chết giữa đường.
     */
    public boolean travelToMapWithRevive(int targetMap) {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(90);
        while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == targetMap) return true;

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
            cur = e.liveStats();
            if (cur != null && cur.mapId() == targetMap) return true;

            try {
                e.legacyCommand("gm" + targetMap);
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(targetMap, -1)) return true;
            } catch (Throwable ignored) {}
        }
        var cur = e.liveStats();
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
        if (farmRestored) return;
        if (e.isClosed()) return;
        farmRestored = true;
        inProgress = false;
        isFarmingQuest = false;
        currentQuestMap = -1;
        currentQuestZone = -1;
        saveSettings();
        try {
            int homeMap = (customHomeVillage > 0) ? customHomeVillage : savedHomeMap;

            // 1. Khôi phục lại nơi lưu tọa độ tại làng gốc (homeMap):
            // Lưu ý: Không dùng lệnh "die" tại Haruna vì lúc này tọa độ đang lưu ở Haruna (die sẽ chỉ hồi sinh tại Haruna).
            // Thay vào đó, di chuyển về làng gốc bằng travelToMapWithRevive(homeMap), sau đó chat "ltd".
            if (homeMap > 0 && homeMap != 27) {
                var cur = e.liveStats();
                if (cur == null || cur.mapId() != homeMap) {
                    currentStep = String.format("Quay lại làng lưu tọa độ gốc (%d) để LTD", homeMap);
                    e.notice(String.format("[NVHN] Đang quay lại làng lưu tọa độ gốc %d để khôi phục tọa độ...", homeMap));
                    if (!travelToMapWithRevive(homeMap)) {
                        e.notice(String.format("[NVHN] Cảnh báo: Không thể di chuyển đến làng gốc %d.", homeMap));
                    }
                }
                if (e.liveStats() != null && e.liveStats().mapId() == homeMap) {
                    e.legacyCommand("ltd");
                    Thread.sleep(1000);
                    e.notice("[NVHN] Đã lưu lại tọa độ gốc tại làng " + homeMap + " thành công.");
                }
            }

            // 2. Quay lại map treo ban đầu
            if (savedFarmMap > 0 && savedFarmMap != 27) {
                currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
                e.notice(String.format("[NVHN] Đang quay lại map treo %d, khu %d...", savedFarmMap, savedFarmZone));
                if (!travelToMapWithRevive(savedFarmMap)) {
                    e.notice(String.format("[NVHN] Cảnh báo: Không thể di chuyển đến map treo %d.", savedFarmMap));
                }
                if (e.liveStats() != null && e.liveStats().mapId() == savedFarmMap) {
                    if (savedFarmZone >= 0) {
                        e.legacyCommand("k" + savedFarmZone);
                        e.waitForLocation(savedFarmMap, savedFarmZone);
                    }
                    Thread.sleep(500);
                    e.resumeLocation(savedFarmMap, savedFarmZone);
                    e.command(savedFarmCommand);
                    e.notice(String.format("[NVHN] Đã khôi phục tác vụ '%s' tại map %d khu %d!",
                            savedFarmCommand, savedFarmMap, savedFarmZone));
                } else {
                    e.notice(String.format("[NVHN] Không thể quay lại map treo %d.", savedFarmMap));
                }
            }
        } catch (Throwable t) {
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
                (o.label().startsWith("Tàn sát") || o.label().contains("Auto50") || o.label().contains("Đập đồ riêng") || o.label().contains("Giao dịch")));
    }

    public int findDailyQuestMenuIndex() {
        try {
            var screen = e.screen();
            if (screen != null && !isClientRootMenu(screen) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String text = opts.get(i).label();
                    if (text == null) continue;
                    String lower = text.toLowerCase();
                    if (lower.contains("nv mỗi ngày") || lower.contains("mỗi ngày") || lower.contains("moi ngay")) {
                        return i;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 1; // Mặc định là mục 1 (trên máy chủ có sự kiện Avatar Musik tại mục 0)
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
                        future.complete(false);
                        return;
                    }
                    int nx = (Integer) e.field(npc, "aL", "a", int.class);
                    int ny = (Integer) e.field(npc, "aL", "b", int.class);
                    Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                    if (me != null) {
                        int px = (Integer) e.field(me, "aL", "a", int.class);
                        int py = (Integer) e.field(me, "aL", "b", int.class);
                        if (Math.abs(px - nx) > 30 || Math.abs(py - ny) > 30) {
                            Object service = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                            if (service != null) {
                                try { e.call(service, "bK", "b", void.class, new Class<?>[]{int.class, int.class}, nx, ny); } catch (Throwable ignored) {}
                            }
                            try { e.call(null, "aL", "a", boolean.class, new Class<?>[]{int.class, int.class}, nx, ny); } catch (Throwable ignored) {}
                            e.set(me, "aL", "a", int.class, nx);
                            e.set(me, "aL", "b", int.class, ny);
                        }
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
            Thread.sleep(300);
            return res;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean handleConfirmDialog() {
        try {
            var s = e.screen();
            if (s != null && !isClientRootMenu(s) && s.options() != null && !s.options().isEmpty()) {
                for (int i = 0; i < s.options().size(); i++) {
                    String lbl = s.options().get(i).label();
                    if (lbl != null) {
                        String l = lbl.toLowerCase().trim();
                        if (l.equals("có") || l.equals("đồng ý") || l.equals("ok") || l.equals("xác nhận") || l.equals("hoàn thành")) {
                            e.choose(s.revision(), i, "");
                            return true;
                        }
                    }
                }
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
     * Tương tác trực tiếp với NPC Rikudou theo chuẩn native của client gốc (y hệt cG.e() và n.m()):
     * - optCode = 0: Nhận NV (bP.a(25, 1, 0))
     * - optCode = 2: Hoàn thành NV (bP.a(25, 1, 2))
     * - optCode = 3: Đi làm NV (bP.a(25, 1, 3))
     *
     * Cơ chế này gọi trực tiếp bP.a(25, 1, optCode) trong worker thread của engine:
     * - Tự động định vị NPC 25 trong map Haruna
     * - Cập nhật tọa độ và mục tiêu vào nhân vật
     * - Gửi gói tin Packet 29 (bK.a((byte)0, 25, 1, optCode))
     * - Hoàn toàn không mở UI dialog (không gọi bP.e), không gọi e.choose và không gọi handleConfirmDialog.
     * Nhờ đó hoạt động 100% độc lập, không phụ thuộc vào việc tài khoản có đang được select trên GUI/CLI hay không,
     * và hoàn toàn không bị lỗi Server đóng kết nối (disconnect).
     */
    public boolean chooseRikudouSubOption(String subOptionName) {
        try {
            int rikuId = findRikuNpcId();
            int menuIdx = 1; // "NV mỗi ngày" luôn là menu 1 tại NPC Rikudou theo chuẩn NSO (cG.e và n.m)
            int optCode = (subOptionName.contains("nhận") || subOptionName.contains("nhan")) ? 0
                    : ((subOptionName.contains("hoàn thành") || subOptionName.contains("hoan thanh")) ? 2 : 3);

            // 1. Di chuyển sát đến NPC Rikudou tại Haruna trước khi gửi gói tin
            moveToRikudou();

            // 2. Gửi lệnh native bP.a (Packet 29)
            e.submit(() -> {
                try {
                    e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, menuIdx, optCode);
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
        if (questsCompletedToday >= 20) return true;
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

    private void startFarmingMonster(int monsterId, int mapId, int zone) {
        try {
            int level = findMonsterLevel(monsterId);
            if (level > 0) {
                e.notice(String.format("[NVHN] Khóa mục tiêu và tàn sát quái nhiệm vụ (ID: %d, Lv: %d) tại Map %d: 'ts%d'...",
                        monsterId, level, mapId, level));
                e.legacyCommand("ts" + level);
            } else {
                e.notice(String.format("[NVHN] Khóa mục tiêu và tàn sát quái nhiệm vụ theo ID (ID: %d) tại Map %d: 'tsx %d'...",
                        monsterId, mapId, monsterId));
                e.legacyCommand("tsx " + monsterId);
            }
            Thread.sleep(250);

            // Đảm bảo khóa chính xác template ID quái và map trên engine
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            e.submit(() -> {
                try {
                    Object res = e.call(null, "A", "a", boolean.class, new Class<?>[]{int.class, int.class}, monsterId, mapId);
                    future.complete(Boolean.TRUE.equals(res));
                } catch (Throwable t) {
                    future.complete(false);
                }
            });
            try {
                future.get(2, TimeUnit.SECONDS);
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
            p.setProperty("savedFarmMap", String.valueOf(savedFarmMap));
            p.setProperty("savedFarmZone", String.valueOf(savedFarmZone));
            p.setProperty("savedFarmCommand", savedFarmCommand != null ? savedFarmCommand : "ts");
            p.setProperty("savedHomeMap", String.valueOf(savedHomeMap));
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
            if (p.containsKey("savedFarmMap")) savedFarmMap = Integer.parseInt(p.getProperty("savedFarmMap"));
            if (p.containsKey("savedFarmZone")) savedFarmZone = Integer.parseInt(p.getProperty("savedFarmZone"));
            if (p.containsKey("savedFarmCommand")) savedFarmCommand = p.getProperty("savedFarmCommand");
            if (p.containsKey("savedHomeMap")) savedHomeMap = Integer.parseInt(p.getProperty("savedHomeMap"));
        } catch (Throwable ignored) {}
    }
}
