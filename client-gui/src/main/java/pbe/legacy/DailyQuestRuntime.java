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
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";
    private volatile int savedHomeMap = -1;
    private volatile boolean farmRestored = false;
    private volatile int startMessageIndex = 0;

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
        executionThread.start();
    }

    public synchronized void stopByUser() {
        if (!running && !inProgress) return;
        running = false;
        inProgress = false;
        saveSettings();
        currentStep = "Đã dừng bởi người dùng";
        if (executionThread != null) {
            executionThread.interrupt();
            executionThread = null;
        }
        try {
            e.command("p");
        } catch (Throwable ignored) {}
        e.notice("[NVHN] Đã dừng tiến trình làm nhiệm vụ hằng ngày.");
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        if (executionThread != null) {
            executionThread.interrupt();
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

            if (questsCompletedToday >= 20 || isDailyQuestsExhausted()) {
                if (inProgress) {
                    inProgress = false;
                    saveSettings();
                }
                return;
            }

            // Trường hợp 1: Tiến trình đang dở dang (inProgress = true) -> Tiếp tục luôn
            if (inProgress) {
                e.notice(String.format("[NVHN] Tiếp tục tiến trình dở dang (%d/20 nhiệm vụ)...", questsCompletedToday));
                start();
                return;
            }

            // Trường hợp 2: Đang không làm nhưng đã đến hoặc đã qua giờ cài đặt làm NVHN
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
                e.notice(String.format("[NVHN] Đã đến/qua giờ cài đặt (%s) và hôm nay chưa xong 20 NV (hiện tại: %d/20) -> Bắt đầu làm nhiệm vụ!",
                        matchedTime, questsCompletedToday));
                start();
            }
        } catch (Throwable ignored) {}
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
                inProgress = true;
                saveSettings();
            }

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

            // 4. Quest loop (up to 20 quests)
            while (running && !e.isClosed()) {
                currentStep = "Gặp NPC nhận nhiệm vụ";
                Object quest = getDailyQuest();
                if (quest == null) {
                    for (int attempt = 1; attempt <= 3; attempt++) {
                        talkNpcReceiveQuest();
                        Thread.sleep(1500);
                        quest = getDailyQuest();
                        if (quest != null || isDailyQuestsExhausted()) break;
                    }
                }

                if (quest == null || isDailyQuestsExhausted()) {
                    e.notice("[NVHN] Không còn nhiệm vụ hằng ngày nào để nhận hôm nay!");
                    break;
                }

                int qMap = (Integer) e.field(quest, "bm", "e", int.class);
                int qMonster = (Integer) e.field(quest, "bm", "d", int.class);
                int qTarget = (Integer) e.field(quest, "bm", "c", int.class);
                int qDone = (Integer) e.field(quest, "bm", "b", int.class);
                String monsterName = getMonsterName(qMonster);

                e.notice(String.format("[NVHN] Nhiệm vụ %d/20: Tiêu diệt %d con %s (ID: %d) tại Map %d (Đã xong: %d/%d).",
                        questsCompletedToday + 1, qTarget, monsterName, qMonster, qMap, qDone, qTarget));

                // 5. Bấm vào 'Đi làm nhiệm vụ' để đến map làm NV
                currentStep = String.format("Chọn 'Đi làm nhiệm vụ' để đến Map %d (%s)", qMap, monsterName);
                e.notice("[NVHN] Bấm chọn 'Đi làm nhiệm vụ' tại Rikudou...");
                talkNpcGoQuestMap();
                Thread.sleep(1000);

                // Đảm bảo đến đúng map làm nhiệm vụ (kèm cơ chế tự hồi sinh nếu ngã gục)
                if (!travelToMapWithRevive(qMap)) {
                    e.notice("[NVHN] Không thể di chuyển đến map nhiệm vụ: " + qMap);
                    break;
                }

                // 6. Switch to quest zone (default 18, retry every 6s up to 3 times)
                int targetZone = questZone;
                boolean switched = false;
                currentStep = "Đổi sang Khu " + targetZone;
                e.notice(String.format("[NVHN] Đã đến map %d. Đang chuyển sang khu %d...", qMap, targetZone));

                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        e.legacyCommand("k" + targetZone);
                    } catch (Throwable ignored) {}

                    long zoneDeadline = System.currentTimeMillis() + 6000;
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
                            e.notice(String.format("[NVHN] Chưa chuyển được khu %d (lần %d/3). Thử lại sau 6s...", targetZone, attempt));
                        } else {
                            e.notice(String.format("[NVHN] Đã thử 3 lần không chuyển được khu %d -> Tiếp tục bật tàn sát tại khu hiện tại.", targetZone));
                        }
                    }
                }
                Thread.sleep(500);

                // 7. Start Tàn Sát on target monster (ts<n>)
                currentStep = String.format("Tàn sát %s (%d/%d) tại Map %d", monsterName, qDone, qTarget, qMap);
                startFarmingMonster(qMonster, qMap, targetZone);

                // 8. Monitor quest progress & rương đồ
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

                    // Kiểm tra nếu nhân vật chết
                    if (e.isDead()) {
                        e.reviveIfDead();
                        LegacyEngine.LiveStats deadCur = e.liveStats();
                        if (deadCur != null && deadCur.mapId() == 27) {
                            travelToMapWithRevive(qMap);
                            e.legacyCommand("k" + targetZone);
                            Thread.sleep(500);
                            startFarmingMonster(qMonster, qMap, targetZone);
                        }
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

                                long kDeadline = System.currentTimeMillis() + 6000;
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
                                        e.notice(String.format("[NVHN] Chưa chuyển được Khu 20 tại Kojin (lần %d/3). Thử lại sau 6s...", attempt));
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
                                    if ((e.gear() == null || !e.gear().isPausingAuto()) && freeBagSlots() > 5) {
                                        break;
                                    }
                                }
                            }

                            // Sau khi xong việc: Tự sát (die) để lập tức hồi sinh về Trường Haruna
                            currentStep = "Tự sát về Haruna sau khi xử lý đồ";
                            e.notice("[NVHN] Đã xong việc tại Kojin -> Tự sát (die) để hồi sinh về Trường Haruna tiếp tục nhiệm vụ...");
                            e.legacyCommand("die");
                            Thread.sleep(800);
                            e.reviveIfDead();
                            Thread.sleep(600);

                            var curAfterDie = e.liveStats();
                            if (curAfterDie == null || curAfterDie.mapId() != 27) {
                                travelToHarunaWithRevive();
                            }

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

                // Stop auto
                e.legacyCommand("p");
                Thread.sleep(300);

                // 9. Tự sát ('die') để lập tức hồi sinh về Haruna (nơi đã lưu tọa độ 'ltd' tạm thời) để trả NV
                currentStep = "Tự sát về Haruna trả NV";
                e.notice("[NVHN] Đã hoàn thành quái nhiệm vụ -> Tự sát (die) để hồi sinh về Trường Haruna trả NV...");
                e.legacyCommand("die");
                Thread.sleep(800);
                e.reviveIfDead();
                Thread.sleep(600);

                var curAfterDie = e.liveStats();
                if (curAfterDie == null || curAfterDie.mapId() != 27) {
                    currentStep = "Di chuyển về Haruna trả NV";
                    e.notice("[NVHN] Chưa về Haruna -> Đang di chuyển về Trường Haruna để trả nhiệm vụ...");
                    if (!travelToHarunaWithRevive()) {
                        e.notice("[NVHN] Không thể di chuyển đến Haruna để trả NV.");
                        break;
                    }
                } else {
                    e.notice("[NVHN] Đã hồi sinh về Trường Haruna thành công.");
                }

                // 10. Turn in quest
                currentStep = "Gặp NPC hoàn thành nhiệm vụ";
                talkNpcCompleteQuest();
                Thread.sleep(1500);
                questsCompletedToday++;
                saveSettings();
                e.notice(String.format("[NVHN] Đã hoàn thành nhiệm vụ %d/20!", questsCompletedToday));

                if (questsCompletedToday >= 20) {
                    e.notice("[NVHN] Đã đủ 20/20 nhiệm vụ hôm nay!");
                    break;
                }
            }

            // 11. Return to original home village & farm map
            returnToOriginalFarm();

            currentStep = "Hoàn tất chuỗi nhiệm vụ hôm nay";
            e.notice("[NVHN] Hoàn tất chuỗi nhiệm vụ hằng ngày!");

        } catch (InterruptedException ignored) {
            e.notice("[NVHN] Tiến trình bị ngắt.");
        } catch (Throwable t) {
            e.notice("[NVHN] Lỗi tiến trình: " + t.getMessage());
        } finally {
            if (questsCompletedToday >= 20 || isDailyQuestsExhausted()) {
                returnToOriginalFarm();
            }
            running = false;
        }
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
        farmRestored = true;
        inProgress = false;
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

    public int findDailyQuestMenuIndex() {
        try {
            var screen = e.screen();
            if (screen != null && "Menu client".equals(screen.title()) && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String text = opts.get(i).label();
                    if (text == null) continue;
                    String lower = text.toLowerCase();
                    if (lower.contains("nv mỗi ngày") || lower.contains("mỗi ngày")) {
                        return i;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 1; // Mặc định là mục 1 (trên máy chủ có sự kiện Avatar Musik tại mục 0)
    }

    public int freeBagSlots() {
        try {
            if (e.gear() != null) {
                CompletableFuture<Integer> future = new CompletableFuture<>();
                e.submit(() -> {
                    try {
                        Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                        future.complete(e.gear().free(me));
                    } catch (Throwable t) {
                        future.complete(30);
                    }
                });
                return future.get(2, TimeUnit.SECONDS);
            }
        } catch (Throwable ignored) {}
        return 30;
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
     * Tương tác với NPC Rikudou tại Haruna:
     * 1. Bấm vào Rikudou -> hiện ra các option (Tải Avatar Musik, NV mỗi ngày, ...)
     * 2. Chọn vào option 'NV mỗi ngày' (hoặc 'mỗi ngày' / 'hằng ngày')
     * 3. Hiện ra submenu: Nhận, Hủy, Hoàn thành, Đi làm nhiệm vụ
     * 4. Chọn đúng option con cần thiết ('nhận' / 'hoàn thành' / 'đi làm')
     */
    public boolean chooseRikudouSubOption(String subOptionName) {
        try {
            int rikuId = findRikuNpcId();
            int menuIdx = findDailyQuestMenuIndex();
            int optCode = (subOptionName.contains("nhận") || subOptionName.contains("nhan")) ? 0
                    : ((subOptionName.contains("hoàn thành") || subOptionName.contains("hoan thanh")) ? 2 : 3);

            // 1. Kiểm tra xem trên màn hình đã có sẵn submenu hay menu client chưa
            var currentScreen = e.screen();
            boolean clickedSubOption = false;

            if (currentScreen != null && currentScreen.options() != null && !currentScreen.options().isEmpty()) {
                for (int i = 0; i < currentScreen.options().size(); i++) {
                    String lbl = currentScreen.options().get(i).label();
                    if (lbl != null && isMatchingSubOption(lbl, subOptionName)) {
                        e.choose(currentScreen.revision(), i, "");
                        clickedSubOption = true;
                        e.notice(String.format("[NVHN] Đã chọn trực tiếp '%s' tại submenu.", lbl));
                        break;
                    }
                }
            }

            if (!clickedSubOption) {
                // Mở đối thoại với Rikudou
                e.submit(() -> {
                    e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, rikuId);
                }).get(3, TimeUnit.SECONDS);

                // Chờ menu chính xuất hiện (chứa mục "NV mỗi ngày")
                long deadline = System.currentTimeMillis() + 3000;
                LegacyEngine.Screen firstScreen = null;
                int dailyQuestMenuIdx = -1;

                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(200);
                    var s = e.screen();
                    if (s != null && s.options() != null && !s.options().isEmpty()) {
                        for (int i = 0; i < s.options().size(); i++) {
                            String lbl = s.options().get(i).label();
                            if (lbl != null) {
                                String lower = lbl.toLowerCase();
                                if (lower.contains("nv mỗi ngày") || lower.contains("mỗi ngày") || lower.contains("hằng ngày")) {
                                    firstScreen = s;
                                    dailyQuestMenuIdx = i;
                                    break;
                                }
                            }
                        }
                        if (dailyQuestMenuIdx >= 0) break;
                    }
                }

                if (dailyQuestMenuIdx >= 0 && firstScreen != null) {
                    long prevRev = firstScreen.revision();
                    // Bấm chọn mục "NV mỗi ngày" trên menu client
                    e.choose(firstScreen.revision(), dailyQuestMenuIdx, "");
                    menuIdx = dailyQuestMenuIdx;

                    // Chờ submenu hiện lên (Nhận / Hủy / Hoàn thành / Đi làm nhiệm vụ)
                    long subDeadline = System.currentTimeMillis() + 3000;
                    while (System.currentTimeMillis() < subDeadline) {
                        Thread.sleep(200);
                        var s = e.screen();
                        if (s != null && s.revision() != prevRev && s.options() != null && !s.options().isEmpty()) {
                            for (int i = 0; i < s.options().size(); i++) {
                                String lbl = s.options().get(i).label();
                                if (lbl != null && isMatchingSubOption(lbl, subOptionName)) {
                                    e.choose(s.revision(), i, "");
                                    clickedSubOption = true;
                                    e.notice(String.format("[NVHN] Đã chọn '%s' tại submenu NPC Rikudou.", lbl));
                                    break;
                                }
                            }
                            if (clickedSubOption) break;
                        }
                    }
                }
            }

            // Nếu chưa bấm được qua menu UI thì gửi gói bP.a (Packet 29) trực tiếp làm fallback
            if (!clickedSubOption) {
                final int fMenuIdx = menuIdx;
                e.submit(() -> {
                    e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, fMenuIdx, optCode);
                }).get(3, TimeUnit.SECONDS);
            }

            // Đóng menu NPC còn sót lại trên màn hình để tránh kẹt trạng thái hội thoại
            Thread.sleep(300);
            try { e.rootMenu(); } catch (Throwable ignored) {}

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
        List<String> all = e.messages();
        int from = Math.min(startMessageIndex, all.size());
        for (int i = from; i < all.size(); i++) {
            String msg = all.get(i);
            if (msg.contains("Hôm nay con đã làm hết nhiệm vụ")
                    || msg.contains("làm hết nhiệm vụ ta giao")
                    || msg.contains("hoàn thành hết nhiệm vụ")
                    || msg.contains("đã làm hết nhiệm vụ")
                    || msg.contains("hết nhiệm vụ hôm nay")
                    || msg.contains("hết nhiệm vụ")) {
                return true;
            }
        }
        try {
            var screen = e.screen();
            if (screen != null && screen.title() != null) {
                String text = screen.title();
                if (text.contains("Hôm nay con đã làm hết nhiệm vụ")
                        || text.contains("làm hết nhiệm vụ ta giao")
                        || text.contains("hoàn thành hết nhiệm vụ")
                        || text.contains("đã làm hết nhiệm vụ")
                        || text.contains("hết nhiệm vụ hôm nay")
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

    private void startFarmingMonster(int monsterId, int mapId, int zone) {
        try {
            e.submit(() -> {
                e.call(null, "A", "a", boolean.class, new Class<?>[]{int.class, int.class, int.class, int.class}, monsterId, mapId, zone, 0);
            }).get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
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
