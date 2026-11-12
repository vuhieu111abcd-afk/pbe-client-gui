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
    public String currentStep() { return currentStep; }
    public int questsCompletedToday() { return questsCompletedToday; }
    public int savedFarmMap() { return savedFarmMap; }
    public int savedFarmZone() { return savedFarmZone; }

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
                triggeredToday.clear();
                saveSettings();
            }
        } catch (Throwable ignored) {}
        running = true;
        currentStep = "Khởi động tiến trình";
        executionThread = new Thread(this::runSequence, "pbe-daily-quest-" + System.currentTimeMillis());
        executionThread.setDaemon(true);
        executionThread.start();
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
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

    public void checkSchedule() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        try {
            ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Bangkok"));
            int currentDay = now.getDayOfYear();
            if (lastDayChecked != currentDay) {
                lastDayChecked = currentDay;
                questsCompletedToday = 0;
                triggeredToday.clear();
                saveSettings();
            }
            String currentTimeStr = String.format("%02d:%02d", now.getHour(), now.getMinute());
            List<String> list = parseTimeList(scheduleTimes);
            if (list.contains(currentTimeStr) && !triggeredToday.contains(currentTimeStr)) {
                triggeredToday.add(currentTimeStr);
                e.notice("[NVHN] Đã đến giờ cài đặt (" + currentTimeStr + ") -> Tự động bắt đầu làm nhiệm vụ hằng ngày!");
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
            savedFarmCommand = e.autoTaskCommand();
            if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";

            if (customHomeVillage > 0) {
                savedHomeMap = customHomeVillage;
            } else {
                savedHomeMap = findNearestVillage(savedFarmMap);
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

                // 5. Travel to quest map
                currentStep = String.format("Di chuyển đến Map %d (%s)", qMap, monsterName);
                e.legacyCommand("gm" + qMap);
                if (!e.waitForLocation(qMap, -1)) {
                    // Thử lại 1 lần nếu bị chết dọc đường
                    if (e.isDead()) {
                        e.reviveIfDead();
                        Thread.sleep(500);
                    }
                    e.legacyCommand("gm" + qMap);
                    if (!e.waitForLocation(qMap, -1)) {
                        e.notice("[NVHN] Không thể di chuyển đến map nhiệm vụ: " + qMap);
                        break;
                    }
                }

                // 6. Switch to quest zone (default 18)
                currentStep = "Đổi sang Khu " + questZone;
                e.legacyCommand("k" + questZone);
                e.waitForLocation(qMap, questZone);
                Thread.sleep(500);

                // 7. Start Tàn Sát on target monster
                currentStep = String.format("Tàn sát %s (%d/%d) tại Map %d Khu %d",
                        monsterName, qDone, qTarget, qMap, questZone);
                startFarmingMonster(qMonster, qMap, questZone);

                // 8. Monitor quest progress
                long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(15);
                while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(1000);

                    // Cho phép Menu 17 (đập đồ/dọn đồ tại làng) xử lý nếu được trigger
                    if (e.gear() != null && e.gear().isPausingAuto()) {
                        currentStep = "Đang tạm dừng để đập đồ/dọn đồ tại làng (Menu 17)";
                        Thread.sleep(1500);
                        continue;
                    }

                    Object curQ = getDailyQuest();
                    if (curQ == null) break;
                    int curCount = (Integer) e.field(curQ, "bm", "b", int.class);
                    if (curCount >= qTarget) {
                        e.notice(String.format("[NVHN] Đã hoàn thành mục tiêu %d/%d con %s! Tự sát về Haruna trả NV.",
                                curCount, qTarget, monsterName));
                        break;
                    }
                    if (e.isDead()) {
                        e.reviveIfDead();
                        LegacyEngine.LiveStats deadCur = e.liveStats();
                        if (deadCur != null && deadCur.mapId() == 27) {
                            e.legacyCommand("gm" + qMap);
                            e.waitForLocation(qMap, -1);
                            e.legacyCommand("k" + questZone);
                            e.waitForLocation(qMap, questZone);
                            startFarmingMonster(qMonster, qMap, questZone);
                        }
                    }
                }

                // Stop auto
                e.legacyCommand("p");
                Thread.sleep(300);

                // 9. Tự sát ('die') để về nơi lưu tọa độ gốc, sau đó quay lại Haruna trả NV
                currentStep = "Tự sát về nơi lưu tọa độ rồi về Haruna trả NV";
                e.notice("[NVHN] Tự sát về nơi lưu tọa độ...");
                e.legacyCommand("die");
                Thread.sleep(800);
                e.reviveIfDead();
                Thread.sleep(600);

                currentStep = "Di chuyển về Haruna trả NV";
                e.notice("[NVHN] Đang di chuyển về Trường Haruna để trả nhiệm vụ...");
                if (!travelToHarunaWithRevive()) {
                    e.notice("[NVHN] Không thể di chuyển đến Haruna để trả NV.");
                    break;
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
            returnToOriginalFarm();
            running = false;
        }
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
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) return true;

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
            cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) return true;

            try {
                e.legacyCommand("gm27");
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(27, -1)) return true;
            } catch (Throwable ignored) {}
        }
        var cur = e.liveStats();
        return cur != null && cur.mapId() == 27;
    }

    /**
     * Quay lại map lưu tọa độ gốc để LTD lại, sau đó gm ra map và khu đang treo để tiếp tục auto.
     */
    public void returnToOriginalFarm() {
        if (farmRestored) return;
        farmRestored = true;
        try {
            int homeMap = (customHomeVillage > 0) ? customHomeVillage : savedHomeMap;

            // 1. Nếu đang ở Haruna (map 27), tự sát để lập tức hồi sinh về làng lưu tọa độ gốc
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) {
                currentStep = "Tự sát về nơi lưu tọa độ gốc để quay lại map farm";
                e.notice(String.format("[NVHN] Tự sát về nơi lưu tọa độ gốc %d trước khi ra map...", homeMap));
                e.legacyCommand("die");
                Thread.sleep(800);
                e.reviveIfDead();
                Thread.sleep(600);
            }

            if (homeMap > 0 && homeMap != 27) {
                cur = e.liveStats();
                if (cur == null || cur.mapId() != homeMap) {
                    currentStep = String.format("Quay lại map lưu tọa độ gốc (%d) để LTD", homeMap);
                    e.notice(String.format("[NVHN] Đang quay lại map lưu tọa độ gốc %d để lưu tọa độ lại...", homeMap));
                    e.legacyCommand("gm" + homeMap);
                    if (!e.waitForLocation(homeMap, -1)) {
                        if (e.isDead()) {
                            e.reviveIfDead();
                            Thread.sleep(500);
                        }
                        e.notice(String.format("[NVHN] Thử lại quay về map lưu tọa độ gốc %d...", homeMap));
                        e.legacyCommand("gm" + homeMap);
                        e.waitForLocation(homeMap, -1);
                    }
                }
                if (e.liveStats() != null && e.liveStats().mapId() == homeMap) {
                    e.legacyCommand("ltd");
                    Thread.sleep(800);
                    e.notice("[NVHN] Đã lưu lại tọa độ tại map gốc " + homeMap + ".");
                }
            }

            if (savedFarmMap > 0 && savedFarmMap != 27) {
                currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
                e.notice(String.format("[NVHN] Đang quay lại map treo %d, khu %d...", savedFarmMap, savedFarmZone));
                e.legacyCommand("gm" + savedFarmMap);
                if (!e.waitForLocation(savedFarmMap, -1)) {
                    if (e.isDead()) {
                        e.reviveIfDead();
                        Thread.sleep(500);
                    }
                    e.notice(String.format("[NVHN] Thử lại quay về map treo %d...", savedFarmMap));
                    e.legacyCommand("gm" + savedFarmMap);
                    e.waitForLocation(savedFarmMap, -1);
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
            return e.submit(() -> e.call(null, "aL", "a", e.type("bm"), new Class<?>[]{int.class}, 0)).get(5, TimeUnit.SECONDS);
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

    public void talkNpcReceiveQuest() {
        try {
            int rikuId = findRikuNpcId();
            e.submit(() -> {
                e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, rikuId);
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(500);
            int menuIdx = findDailyQuestMenuIndex();

            e.submit(() -> {
                // Nhận NV hằng ngày: Menu menuIdx (NV mỗi ngày), Option 0 (Nhận)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, menuIdx, 0);
            }).get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    public void talkNpcCompleteQuest() {
        try {
            int rikuId = findRikuNpcId();
            e.submit(() -> {
                e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, rikuId);
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(500);
            int menuIdx = findDailyQuestMenuIndex();

            e.submit(() -> {
                // Hoàn thành NV hằng ngày: Menu menuIdx (NV mỗi ngày), Option 2 (Hoàn thành)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, menuIdx, 2);
            }).get(5, TimeUnit.SECONDS);

            Thread.sleep(500);
            if (getDailyQuest() != null) {
                // Thử thêm Option 0 (Trả nhiệm vụ) nếu server định nghĩa là mục 0
                e.submit(() -> {
                    e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, rikuId, menuIdx, 0);
                }).get(5, TimeUnit.SECONDS);
            }
        } catch (Throwable ignored) {}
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
        } catch (Throwable ignored) {}
    }
}
