package pbe.legacy;

import pbe.Protocol;
import javax.microedition.lcdui.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

public final class DailyQuestTests {
    private static int checks;
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Running DailyQuestTests...");
        testNearestVillageMapping();
        testScheduleTimeParsing();

        Path tempDir = Files.createTempDirectory("pbe-daily-quest-test-");
        try {
            testSettingsPersistenceAndCommands(tempDir);
            testFormInteraction(tempDir);
            testRikuNpcIdAndExhaustion(tempDir);
            testReconnectAndResumePersistence(tempDir);
            testPastScheduleTimeAutoStart(tempDir);
            testClientDailyQuestCountSync(tempDir);
            testYieldToDailyQuest(tempDir);
            testClientRootMenuExclusion(tempDir);
            testTwoLayerSavedActiveAndFreshStart(tempDir);
            testDynamicOpcode40AndRikudouFeedback(tempDir);
            testStaleProfileIsolationGoMapAndYields(tempDir);
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }

        System.out.println("DailyQuestTests: " + checks + " checks passed successfully.");
    }

    private static void testNearestVillageMapping() {
        check(DailyQuestRuntime.findNearestVillage(1) == 1, "Village 1 mapped to 1");
        check(DailyQuestRuntime.findNearestVillage(5) == 1, "Map 5 mapped to 1");
        check(DailyQuestRuntime.findNearestVillage(10) == 10, "Village 10 mapped to 10");
        check(DailyQuestRuntime.findNearestVillage(14) == 10, "Map 14 mapped to 10");
        check(DailyQuestRuntime.findNearestVillage(17) == 17, "Village 17 mapped to 17");
        check(DailyQuestRuntime.findNearestVillage(20) == 17, "Map 20 mapped to 17");
        check(DailyQuestRuntime.findNearestVillage(22) == 22, "School 22 mapped to 22");
        check(DailyQuestRuntime.findNearestVillage(25) == 22, "Map 25 mapped to 22");
        check(DailyQuestRuntime.findNearestVillage(27) == 27, "School 27 mapped to 27");
        check(DailyQuestRuntime.findNearestVillage(30) == 27, "Map 30 mapped to 27");
        check(DailyQuestRuntime.findNearestVillage(32) == 32, "School 32 mapped to 32");
        check(DailyQuestRuntime.findNearestVillage(35) == 32, "Map 35 mapped to 32");
        check(DailyQuestRuntime.findNearestVillage(40) == 38, "Map 40 mapped to 38");
        check(DailyQuestRuntime.findNearestVillage(45) == 43, "Map 45 mapped to 43");
        check(DailyQuestRuntime.findNearestVillage(50) == 48, "Map 50 mapped to 48");
        check(DailyQuestRuntime.findNearestVillage(60) == 72, "Map 60 mapped to 72");
    }

    private static void testScheduleTimeParsing() throws Exception {
        Path tempDir = Files.createTempDirectory("pbe-dq-parse-");
        try (LegacyEngine e = new LegacyEngine(tempDir, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            var parseMethod = DailyQuestRuntime.class.getDeclaredMethod("parseTimeList", String.class);
            parseMethod.setAccessible(true);

            @SuppressWarnings("unchecked")
            List<String> list1 = (List<String>) parseMethod.invoke(dq, "06:00");
            check(list1.size() == 1 && list1.contains("06:00"), "Parse single time");

            @SuppressWarnings("unchecked")
            List<String> list2 = (List<String>) parseMethod.invoke(dq, "06:00, 12:30; 18:45  21:00");
            check(list2.size() == 4 && list2.contains("06:00") && list2.contains("12:30") && list2.contains("18:45") && list2.contains("21:00"), "Parse multiple times with mixed delimiters");

            @SuppressWarnings("unchecked")
            List<String> list3 = (List<String>) parseMethod.invoke(dq, "invalid, 25:00, 10:99, 7:05");
            check(list3.size() == 1 && list3.contains("07:05"), "Filter invalid times and format with leading zero");

            @SuppressWarnings("unchecked")
            List<String> list4 = (List<String>) parseMethod.invoke(dq, "");
            check(list4.size() == 1 && list4.contains("06:00"), "Empty string defaults to 06:00");
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void testSettingsPersistenceAndCommands(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        // 1. Khởi tạo engine lần đầu, thiết lập cấu hình và test các lệnh command("nvhn ...")
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();
            check(dq != null, "DailyQuestRuntime initialized");
            check(!dq.enabled(), "Initially disabled");
            check(dq.questZone() == 18, "Default quest zone is 18");

            // Test commands
            e.command("nvhn on").get(5, TimeUnit.SECONDS);
            check(dq.enabled(), "nvhn on enables daily quest");

            e.command("nvhn time 07:15,19:45").get(5, TimeUnit.SECONDS);
            check("07:15,19:45".equals(dq.scheduleTimes()), "nvhn time updates schedule times");

            dq.setQuestZone(15);
            dq.setCustomHomeVillage(22);
            check(dq.questZone() == 15, "Quest zone updated to 15");
            check(dq.customHomeVillage() == 22, "Custom home village set to 22");

            e.command("nvhn off").get(5, TimeUnit.SECONDS);
            check(!dq.enabled(), "nvhn off disables daily quest");

            // Re-enable to test persistence
            e.command("nvhn on").get(5, TimeUnit.SECONDS);
            check(dq.enabled(), "Re-enabled before engine close");
        }

        // 2. Mở lại engine từ cùng thư mục để kiểm tra tính bền vững (RMS / RecordStore persistence)
        try (LegacyEngine e2 = new LegacyEngine(root, packets::add, notices::add)) {
            e2.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq2 = e2.dailyQuest();
            check(dq2 != null, "DailyQuestRuntime loaded on restart");
            check(dq2.enabled(), "Persisted enabled flag");
            check("07:15,19:45".equals(dq2.scheduleTimes()), "Persisted schedule times");
            check(dq2.questZone() == 15, "Persisted quest zone");
            check(dq2.customHomeVillage() == 22, "Persisted custom home village");
        }
    }

    private static void testFormInteraction(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            // Mở form cài đặt
            dq.settingsForm();
            LegacyEngine.Screen screen = e.screen();
            check(screen != null && "Cài đặt Nhiệm vụ hằng ngày".equals(screen.title()), "Daily quest settings form opened");
            check(screen.form() instanceof Form, "Form object exists");

            Form form = (Form) screen.form();
            check(form.items.size() >= 4, "Form has at least 4 items");

            ChoiceGroup enableChoice = (ChoiceGroup) form.items.get(0);
            TextField timeField = (TextField) form.items.get(1);
            TextField zoneField = (TextField) form.items.get(2);
            TextField homeField = (TextField) form.items.get(3);

            // Giả lập thay đổi trường trong Form
            enableChoice.setSelectedIndex(0, false);
            timeField.setString("05:30");
            zoneField.setString("14");
            homeField.setString("10");

            // Bấm lệnh "Lưu" (Command.OK)
            Command saveCmd = form.commands.stream()
                    .filter(c -> c.label.startsWith("Lưu"))
                    .findFirst()
                    .orElseThrow();

            e.formAction(screen.revision(), form, saveCmd, () -> {}).get(5, TimeUnit.SECONDS);
            e.awaitIdle();

            // Kiểm tra runtime nhận giá trị đã lưu
            check(!dq.enabled(), "Form saved enabled = false");
            check("05:30".equals(dq.scheduleTimes()), "Form saved scheduleTimes = 05:30");
            check(dq.questZone() == 14, "Form saved questZone = 14");
            check(dq.customHomeVillage() == 10, "Form saved customHomeVillage = 10");
        }
    }

    private static void testRikuNpcIdAndExhaustion(Path root) throws Exception {
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            check(dq.findRikuNpcId() == 25, "NPC Riku fallback ID is 25");
            check(dq.findDailyQuestMenuIndex() == 1, "Default NVHN menu index is 1");
            check(dq.findRikuQuestMenuIndex() == 1, "Default findRikuQuestMenuIndex is 1");

            // Test quét String động NPC menu
            e.customMenu("Menu Rikudou", List.of(
                    new LegacyEngine.Option("Tải Avatar Musik:", null),
                    new LegacyEngine.Option("NV mỗi ngày", null),
                    new LegacyEngine.Option("NV Truy bắt Tà Thú", null),
                    new LegacyEngine.Option("Chiến trường", null)
            ));
            check(dq.findRikuQuestMenuIndex() == 1, "findRikuQuestMenuIndex accurately picks index 1 for NV mỗi ngày");

            // Test popup tải Avatar Musik bị dismiss
            e.customMenu("Tải Avatar Musik:. Bạn có đồng ý không?", List.of(
                    new LegacyEngine.Option("Tải game", null),
                    new LegacyEngine.Option("Không", null)
            ));
            check(dq.dismissStuckDialogs(), "dismissStuckDialogs dismisses Avatar Musik prompt");

            check(!dq.isDailyQuestsExhausted(), "Initially not exhausted");

            e.notice("Hôm nay con đã làm hết nhiệm vụ ta giao rồi!");
            check(dq.isDailyQuestsExhausted(), "Detects exhausted message");

            // Kiểm tra tương tác native bP.a tới NPC Rikudou (không mở UI dialog, không gây disconnect)
            check(dq.chooseRikudouSubOption("nhận"), "chooseRikudouSubOption nhận executes without error");
            check(dq.chooseRikudouSubOption("hoàn thành"), "chooseRikudouSubOption hoàn thành executes without error");
            check(dq.chooseRikudouSubOption("đi làm"), "chooseRikudouSubOption đi làm executes without error");
        }
    }

    private static void testReconnectAndResumePersistence(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        // 1. Giả lập một phiên đang chạy NVHN và lưu trạng thái vào RMS
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            e.command("nvhn on").get(5, TimeUnit.SECONDS);

            // Giả lập trạng thái đã lưu khi đang chạy NVHN tại bãi treo 67 khu 18
            var inProgField = DailyQuestRuntime.class.getDeclaredField("inProgress");
            inProgField.setAccessible(true);
            inProgField.setBoolean(dq, true);

            var sMapField = DailyQuestRuntime.class.getDeclaredField("savedFarmMap");
            sMapField.setAccessible(true);
            sMapField.setInt(dq, 67);

            var sZoneField = DailyQuestRuntime.class.getDeclaredField("savedFarmZone");
            sZoneField.setAccessible(true);
            sZoneField.setInt(dq, 18);

            var sCmdField = DailyQuestRuntime.class.getDeclaredField("savedFarmCommand");
            sCmdField.setAccessible(true);
            sCmdField.set(dq, "ts");

            var sHomeField = DailyQuestRuntime.class.getDeclaredField("savedHomeMap");
            sHomeField.setAccessible(true);
            sHomeField.setInt(dq, 72);

            dq.saveSettings();

            check(dq.isInProgress(), "inProgress is true");
            check(dq.savedFarmMap() == 67, "savedFarmMap is 67");
            check(dq.savedFarmZone() == 18, "savedFarmZone is 18");
            check("ts".equals(dq.savedFarmCommand()), "savedFarmCommand is ts");
            check(dq.savedHomeMap() == 72, "savedHomeMap is 72");

            // Kiểm tra LegacyEngine được bảo vệ không ghi đè lệnh auto và tọa độ bãi treo
            check(e.resumeMapId() == 67, "LegacyEngine.resumeMapId returns savedFarmMap 67");
            check(e.resumeZone() == 18, "LegacyEngine.resumeZone returns savedFarmZone 18");
            check("ts".equals(e.resumeTaskCommand()), "LegacyEngine.resumeTaskCommand returns savedFarmCommand ts");
            check(e.autoTaskRunning(), "autoTaskRunning is true when inProgress");
        }

        // 2. Mở lại engine mới (giả lập reconnect sau khi bị ngắt kết nối)
        try (LegacyEngine e2 = new LegacyEngine(root, packets::add, notices::add)) {
            e2.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq2 = e2.dailyQuest();

            check(dq2.isInProgress(), "inProgress restored from settings");
            check(dq2.shouldResumeOnReconnect(), "shouldResumeOnReconnect restored");
            check(dq2.savedFarmMap() == 67, "savedFarmMap 67 restored");
            check(dq2.savedFarmZone() == 18, "savedFarmZone 18 restored");
            check("ts".equals(dq2.savedFarmCommand()), "savedFarmCommand ts restored");
            check(dq2.savedHomeMap() == 72, "savedHomeMap 72 restored");

            check(e2.resumeMapId() == 67, "e2.resumeMapId is protected as 67");
            check(e2.resumeZone() == 18, "e2.resumeZone is protected as 18");
            check("ts".equals(e2.resumeTaskCommand()), "e2.resumeTaskCommand is protected as ts");

            // Ngắt engine / đóng socket (stop) -> inProgress vẫn phải giữ nguyên true để phục vụ reconnect
            dq2.stop();
            check(dq2.isInProgress(), "stop() preserves inProgress for reconnect");
            check(dq2.shouldResumeOnReconnect(), "shouldResumeOnReconnect remains true after stop()");

            // Test doneToday flag
            check(!dq2.doneToday(), "doneToday initially false");
            dq2.setDoneToday(true);
            check(dq2.doneToday(), "doneToday updated to true");
            check(!dq2.shouldResumeOnReconnect(), "shouldResumeOnReconnect false when doneToday is true");
            dq2.setDoneToday(false);

            // Dừng NVHN bằng lệnh người dùng (stopByUser) -> inProgress mới reset về false
            dq2.stopByUser();
            check(!dq2.isInProgress(), "stopByUser() resets inProgress");
            check(!dq2.shouldResumeOnReconnect(), "shouldResumeOnReconnect false after stopByUser()");
        }
    }

    private static void testPastScheduleTimeAutoStart(Path root) throws Exception {
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            dq.setEnabled(true);
            dq.setDoneToday(false);
            dq.setScheduleTimes("00:01"); // Giờ sớm trong ngày (chắc chắn đã qua)

            // checkSchedule phát hiện đã qua giờ cài đặt và chưa doneToday -> tự kích hoạt
            dq.checkSchedule();
            check(dq.isInProgress(), "inProgress becomes true when past schedule time and not doneToday");

            dq.stopByUser();
            check(!dq.isInProgress(), "inProgress false after stopByUser");

            // Khi doneToday = true (Rikudou báo hết NV hôm nay) -> checkSchedule không kích hoạt nữa
            dq.setDoneToday(true);
            dq.checkSchedule();
            check(!dq.isInProgress(), "Does not start when doneToday is true");
            check(!dq.isRunning(), "Does not run when doneToday is true");

            // Khi n.f = 21 (client báo hết NV hôm nay) -> checkSchedule cũng không kích hoạt
            dq.setDoneToday(false);
            e.set(null, "n", "f", int.class, 21);
            dq.checkSchedule();
            check(!dq.isInProgress(), "Does not start when n.f >= 21 (exhausted)");
            e.set(null, "n", "f", int.class, 0);
        }
    }

    private static void testClientDailyQuestCountSync(Path root) throws Exception {
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            // 1. Kiểm tra đọc n.f từ client memory
            e.set(null, "n", "f", int.class, 12);
            check(dq.getClientDailyQuestCount() == 12, "Reads n.f = 12 from client memory");
            check(dq.syncQuestCount() >= 12, "syncQuestCount syncs questsCompletedToday to at least 12");
            check(dq.questsCompletedToday() >= 12, "questsCompletedToday reflects synced count");

            // 2. n.f >= 21 đánh dấu máy chủ thông báo hết 20 NV
            e.set(null, "n", "f", int.class, 21);
            check(dq.getClientDailyQuestCount() == 20, "n.f >= 21 maps to 20 quests completed");
            check(dq.isDailyQuestsExhausted(), "isDailyQuestsExhausted returns true when n.f is 21");

            // 3. Reset lại 0
            e.set(null, "n", "f", int.class, 0);
            var qCountField = DailyQuestRuntime.class.getDeclaredField("questsCompletedToday");
            qCountField.setAccessible(true);
            qCountField.setInt(dq, 0);
            check(dq.getClientDailyQuestCount() == 0, "Reads n.f = 0");
        }
    }

    private static void testYieldToDailyQuest(Path root) throws Exception {
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            // 1. Khi disabled -> shouldYieldToDailyQuest() = false
            dq.setEnabled(false);
            check(!dq.shouldYieldToDailyQuest(), "Disabled NVHN does not yield");

            // 2. Khi enabled + inProgress -> shouldYieldToDailyQuest() = true
            dq.setEnabled(true);
            var inProgField = DailyQuestRuntime.class.getDeclaredField("inProgress");
            inProgField.setAccessible(true);
            inProgField.setBoolean(dq, true);
            check(dq.shouldYieldToDailyQuest(), "Enabled + inProgress NVHN yields");

            // 3. Khi doneToday = true hoặc n.f = 21 -> shouldYieldToDailyQuest() = false
            dq.setDoneToday(true);
            check(!dq.shouldYieldToDailyQuest(), "doneToday NVHN does not yield");

            // 4. Reset doneToday và test schedule time passed
            dq.setDoneToday(false);
            inProgField.setBoolean(dq, false);
            dq.setScheduleTimes("00:00"); // 00:00 always passed during day
            check(dq.shouldYieldToDailyQuest(), "Scheduled time passed yields to NVHN");

            // 5. Schedule time in future (23:59) -> does not yield (assuming not running at 23:59)
            dq.setScheduleTimes("23:59");
            var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
            if (now.getHour() < 23) {
                check(!dq.shouldYieldToDailyQuest(), "Future schedule time does not yield");
            }
        }
    }

    private static void testClientRootMenuExclusion(Path root) throws Exception {
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);

            // 1. Initial screen is root client menu -> isClientRootMenu must be true
            LegacyEngine.Screen rootScreen = e.screen();
            check(DailyQuestRuntime.isClientRootMenu(rootScreen), "Root client menu detected as client root");

            // 2. Form screen -> isClientRootMenu must be true
            Form form = new Form("Cài đặt");
            LegacyEngine.Screen formScreen = new LegacyEngine.Screen(100, "Cài đặt", List.of(), form, null, 0, "");
            check(DailyQuestRuntime.isClientRootMenu(formScreen), "Form screen detected as client root");

            // 3. NPC Rikudou menu -> isClientRootMenu must be false
            List<LegacyEngine.Option> npcOpts = List.of(
                    new LegacyEngine.Option("Avatar Musik", (LegacyEngine.Throwing) () -> {}),
                    new LegacyEngine.Option("NV mỗi ngày", (LegacyEngine.Throwing) () -> {})
            );
            LegacyEngine.Screen npcScreen = new LegacyEngine.Screen(101, "Rikudou", npcOpts, null, null, 0, "");
            check(!DailyQuestRuntime.isClientRootMenu(npcScreen), "NPC Rikudou menu not client root");

            // 4. Submenu -> isClientRootMenu must be false
            List<LegacyEngine.Option> subOpts = List.of(
                    new LegacyEngine.Option("Nhận", (LegacyEngine.Throwing) () -> {}),
                    new LegacyEngine.Option("Hủy", (LegacyEngine.Throwing) () -> {}),
                    new LegacyEngine.Option("Hoàn thành", (LegacyEngine.Throwing) () -> {}),
                    new LegacyEngine.Option("Đi làm nhiệm vụ", (LegacyEngine.Throwing) () -> {})
            );
            LegacyEngine.Screen subScreen = new LegacyEngine.Screen(102, "Nhiệm vụ", subOpts, null, null, 0, "");
            check(!DailyQuestRuntime.isClientRootMenu(subScreen), "NPC submenu not client root");

            // 5. Check findDailyQuestMenuIndex with rootScreen -> falls back to 1, doesn't match root menu option 19
            DailyQuestRuntime dq = e.dailyQuest();
            check(dq.findDailyQuestMenuIndex() == 1, "findDailyQuestMenuIndex ignores root menu and returns 1");
        }
    }

    private static void testTwoLayerSavedActiveAndFreshStart(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "two-layer-");
        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();
            dq.setEnabled(true);

            var inProgField = DailyQuestRuntime.class.getDeclaredField("inProgress");
            inProgField.setAccessible(true);
            var sMapField = DailyQuestRuntime.class.getDeclaredField("savedFarmMap");
            sMapField.setAccessible(true);
            var sZoneField = DailyQuestRuntime.class.getDeclaredField("savedFarmZone");
            sZoneField.setAccessible(true);
            var sCmdField = DailyQuestRuntime.class.getDeclaredField("savedFarmCommand");
            sCmdField.setAccessible(true);
            var qMapField = DailyQuestRuntime.class.getDeclaredField("currentQuestMap");
            qMapField.setAccessible(true);
            var qZoneField = DailyQuestRuntime.class.getDeclaredField("currentQuestZone");
            qZoneField.setAccessible(true);
            var qCmdField = DailyQuestRuntime.class.getDeclaredField("savedNvhnCommand");
            qCmdField.setAccessible(true);
            var farmingField = DailyQuestRuntime.class.getDeclaredField("isFarmingQuest");
            farmingField.setAccessible(true);

            // Tầng 1: Bãi gốc 67 K20 ts
            e.resumeLocation(67, 20);
            e.resumeAutoTask("ts");
            inProgField.setBoolean(dq, true);
            sMapField.setInt(dq, 67);
            sZoneField.setInt(dq, 20);
            sCmdField.set(dq, "ts");

            check(e.savedActiveMap() == 67, "Layer 1 active map is 67 when currentQuestMap == -1");
            check(e.savedActiveZone() == 20, "Layer 1 active zone is 20 when currentQuestMap == -1");
            check("ts".equals(e.savedActiveCommand()), "Layer 1 active command is ts");

            // Tầng 2: Đang đánh quái NV tại Map 45 K18 tsx 12
            qMapField.setInt(dq, 45);
            qZoneField.setInt(dq, 18);
            qCmdField.set(dq, "tsx 12");
            farmingField.setBoolean(dq, true);
            dq.saveSettings();

            check(e.savedActiveMap() == 45, "Layer 2 active map switches to quest map 45");
            check(e.savedActiveZone() == 18, "Layer 2 active zone switches to quest zone 18");
            check("tsx 12".equals(e.savedActiveCommand()), "Layer 2 active command switches to tsx 12");
            check(e.resumeMapId() == 45, "resumeMapId reflects Layer 2 quest map 45 while farming quest");
            check("tsx 12".equals(e.resumeTaskCommand()), "resumeTaskCommand reflects tsx 12 while farming quest");

            // Khi xong quest hiện tại (reset Tầng 2) -> tự lùi về Tầng 1
            qMapField.setInt(dq, -1);
            qZoneField.setInt(dq, -1);
            qCmdField.set(dq, "");
            farmingField.setBoolean(dq, false);
            check(e.savedActiveMap() == 67, "Reverts to Layer 1 savedFarmMap 67 after quest mob done");
            check("ts".equals(e.savedActiveCommand()), "Reverts to Layer 1 savedFarmCommand ts");

            // Khi sang ngày mới / bắt đầu mới (inProgress = false nhưng savedFarmMap cũ = 67 vẫn còn trong RMS):
            // resumingFromReconnect phải = false để cập nhật lại bãi mới thay vì nhảy nhầm vào nhánh die Reconnect!
            inProgField.setBoolean(dq, false);
            var resumeFlag = DailyQuestRuntime.class.getDeclaredField("resumingFromReconnect");
            resumeFlag.setAccessible(true);
            dq.start();
            check(!resumeFlag.getBoolean(dq), "Fresh start with savedFarmMap > 0 does NOT set resumingFromReconnect");
            dq.stopByUser();

            // Kiểm tra tự động reset qua 00:00 ngày mới (kể cả khi treo xuyên đêm không reconnect, RAM còn lưu n.f = 21 & chat cũ)
            dq.setDoneToday(true);
            e.set(null, "n", "f", int.class, 21);
            e.notice("Hôm nay con đã làm hết nhiệm vụ ta giao rồi!");
            check(dq.doneToday(), "doneToday is true before midnight");
            check(dq.isDailyQuestsExhausted(), "Exhausted before midnight");

            // Giả lập lastDayChecked là của ngày hôm qua -> bước qua 00:00
            var dayField = DailyQuestRuntime.class.getDeclaredField("lastDayChecked");
            dayField.setAccessible(true);
            dayField.setInt(dq, 2025001);
            dq.checkMidnightReset();
            e.awaitIdle();

            check(!dq.doneToday(), "doneToday automatically resets to false at 00:00");
            check(!dq.isDailyQuestsExhausted(), "Stale n.f=21 and yesterday's chat messages are cleared at 00:00");

            // Kiểm tra Reconnect khi inProgress = true:
            // 1) Kể cả khi enabled = false (bấm Chạy ngay / nvhn start bằng tay), shouldResumeOnReconnect vẫn phải = true (không rơi về ts thường!)
            dq.setEnabled(false);
            inProgField.setBoolean(dq, true);
            check(dq.shouldResumeOnReconnect(), "shouldResumeOnReconnect is true when inProgress=true even if schedule enabled=false");

            // 2) forceStopAllAutoTasks() phải xóa sạch luồng ts (A.a), s.b, cG.c và cờ PK âm để không kéo nhân vật rời khỏi Haruna sau khi die
            e.command("ts").get(5, TimeUnit.SECONDS);
            e.resumePkNegative(true);
            e.set(null, "cG", "c", boolean.class, true);
            check(e.field(null, "A", "a", e.type("c")) != null, "Precondition: A.a has ts task before forceStop");
            dq.forceStopAllAutoTasks();
            check(e.field(null, "A", "a", e.type("c")) == null, "forceStopAllAutoTasks clears A.a (ts task)");
            check(e.field(null, "s", "b", e.type("c")) == null, "forceStopAllAutoTasks clears s.b");
            check(!Boolean.TRUE.equals(e.field(null, "cG", "c", boolean.class)), "forceStopAllAutoTasks cancels active gm cG.c");
            check(!e.pkNegativeResumePending(), "forceStopAllAutoTasks clears resumePkNegative");
            dq.stopByUser();

            // Kiểm tra 3 lỗi thực tế từ log:
            // (A) aL.J mặc định = 0 lúc login không được làm getClientRemainingQuests() báo sai = 0!
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            if (me != null) {
                e.set(me, "aL", "n", int.class, 65);
                e.set(me, "aL", "a", String.class, "hjeuvu1");
                e.set(me, "aL", "J", int.class, 0); // Mặc định lúc login gói ME_LOAD_ALL chưa có aL.J
            }
            e.set(null, "n", "f", int.class, 0);
            check(dq.getClientRemainingQuests() == -1, "Default aL.J=0 on login does NOT falsely report 0 remaining quests");
            check(!dq.isDailyQuestsExhausted(), "Default aL.J=0 on login does NOT falsely trigger exhausted");

            // (B) returnToOriginalFarm() khi farmRestored=true tuyệt đối không để pendingReturnToFarm=true gây chạy 2 vòng về làng 38!
            var farmRestoredField = DailyQuestRuntime.class.getDeclaredField("farmRestored");
            farmRestoredField.setAccessible(true);
            var pendingReturnField = DailyQuestRuntime.class.getDeclaredField("pendingReturnToFarm");
            pendingReturnField.setAccessible(true);
            farmRestoredField.setBoolean(dq, true);
            pendingReturnField.setBoolean(dq, true);
            dq.returnToOriginalFarm();
            check(!dq.pendingReturnToFarm(), "returnToOriginalFarm clears pendingReturnToFarm even if farmRestored is already true");

            // (C) sanitizeAutoPartyConfig: khi A.b = 0 (Trưởng nhóm), đồng bộ A.a(String)=myName và cắt gọn tối đa 5 thành viên (nhóm 6 người tính cả trưởng nhóm)
            e.set(null, "A", "b", int.class, 0);
            e.set(null, "A", "a", String.class, "accCloneCuOffline");
            @SuppressWarnings("unchecked")
            Vector<Object> partyVec = (Vector<Object>) e.field(null, "A", "a", e.type("cv"));
            partyVec.removeAllElements();
            partyVec.addElement("hjeuvu1"); // Trùng tên trưởng nhóm -> loại
            partyVec.addElement(" hjeuvu2 ");
            partyVec.addElement("hjeuvu3");
            partyVec.addElement("lv20full4");
            partyVec.addElement("quatbuff51");
            partyVec.addElement("duuccivg");
            partyVec.addElement("accOfflineThu6"); // Thành viên thứ 6 thừa -> phải cắt bỏ vì nhóm chỉ có 6 người tính cả trưởng nhóm (5 thành viên)!
            e.sanitizeAutoPartyConfig();
            check("hjeuvu1".equals(e.field(null, "A", "a", String.class)), "sanitizeAutoPartyConfig syncs hidden leader name A.a(String) to hjeuvu1");
            check(partyVec.size() == 5, "sanitizeAutoPartyConfig caps party member list to max 5 members (6 including leader)");
            check("hjeuvu2".equals(partyVec.get(0)) && "duuccivg".equals(partyVec.get(4)), "sanitizeAutoPartyConfig keeps exact 5 trimmed valid members");
            check(!partyVec.contains("accOfflineThu6") && !partyVec.contains("hjeuvu1"), "sanitizeAutoPartyConfig removes 6th hidden member and self");
        }
    }

    private static void testDynamicOpcode40AndRikudouFeedback(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "dq-feedback-");
        List<String> notices = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            var runField = DailyQuestRuntime.class.getDeclaredField("running");
            runField.setAccessible(true);
            runField.setBoolean(dq, true);

            var reqField = DailyQuestRuntime.class.getDeclaredField("isRequestingRikuMenu");
            reqField.setAccessible(true);
            reqField.setBoolean(dq, true);

            // 1. Test Opcode 40 with 1 advertisement item -> consumed (returns false), menuIdx = 1 (1 + 0)
            boolean consumed1 = !dq.beforeReceive(Protocol.packet(40, out -> out.writeUTF("Tải Avatar Musik:")));
            check(consumed1, "Opcode 40 for Rikudou is intercepted and consumed (returns false)");
            check(dq.resolveRikuMenuIndex() == 1, "Opcode 40 with 1 ad computes menuIdx = 1");

            // Reset cached
            var cacheField = DailyQuestRuntime.class.getDeclaredField("cachedRikuMenuIndex");
            cacheField.setAccessible(true);
            cacheField.setInt(dq, -1);

            // 2. Test Opcode 40 with 0 ad items -> NEVER picks 0 (Tải Avatar Musik:), stays safely at >= 1
            boolean consumed2 = !dq.beforeReceive(Protocol.packet(40, out -> {}));
            check(consumed2, "Opcode 40 with 0 ads is intercepted");
            check(dq.findStaticRikuQuestMenuIndex() == -1,
                    "findStaticRikuQuestMenuIndex returns -1 when Rikudou be.a has no NV mỗi ngày row");
            check(dq.resolveRikuMenuIndex() == 1,
                    "Opcode 40 with 0 ads never picks menuIdx=0 (falls back safely to menuIdx=1)");

            // Late Opcode 40 (0 items) arriving after fallback/probe menuIdx=2 must NOT clobber cachedRikuMenuIndex!
            cacheField.setInt(dq, 2);
            reqField.setBoolean(dq, false);
            dq.beforeReceive(Protocol.packet(40, out -> {}));
            check(cacheField.getInt(dq) == 2,
                    "Late Opcode 40 (0 items) does not overwrite existing menuIdx=2");

            // Bad feedback probing: hitting Avatar Musik or Chỉ có nhóm trưởng rotates menuIdx 1 -> 2 -> 3
            var consumeMethod = DailyQuestRuntime.class.getDeclaredMethod("consumeBadRikuMenuFeedback", int.class);
            consumeMethod.setAccessible(true);
            cacheField.setInt(dq, 1);
            dq.onRikudouMessageReceived("Chỉ có nhóm trưởng mới được nhận nhiệm vụ. Con không phải là nhóm trưởng.");
            boolean switched1 = (Boolean) consumeMethod.invoke(dq, 1);
            check(switched1 && cacheField.getInt(dq) == 2,
                    "Feedback 'Chỉ có nhóm trưởng' on menuIdx=1 rotates probe to menuIdx=2");
            dq.onRikudouMessageReceived("Tải Avatar Musik:. Bạn có đồng ý không?");
            boolean switched2 = (Boolean) consumeMethod.invoke(dq, 2);
            check(switched2 && cacheField.getInt(dq) == 3,
                    "Feedback 'Tải Avatar Musik' on menuIdx=2 rotates probe to menuIdx=3");

            // Reset cached
            cacheField.setInt(dq, -1);

            // 3. Test Opcode 40 with direct "NV mỗi ngày" at index 1 -> computes 1
            reqField.setBoolean(dq, true);
            boolean consumed3 = !dq.beforeReceive(Protocol.packet(40, out -> {
                out.writeUTF("Sự kiện");
                out.writeUTF("NV mỗi ngày");
            }));
            check(consumed3, "Opcode 40 with direct NV mỗi ngày is intercepted");
            check(dq.resolveRikuMenuIndex() == 1, "Opcode 40 with direct NV mỗi ngày picks index 1");

            // 4. Test Opcode 38 (NPC speech popup) logged as Rikudou phản hồi
            dq.received(Protocol.packet(38, out -> {
                out.writeShort(25);
                out.writeUTF("Hôm nay con đã hoàn thành hết nhiệm vụ ta giao rồi!");
            }));
            check(notices.stream().anyMatch(n -> n.contains("Rikudou phản hồi:") && n.contains("hoàn thành hết")),
                    "Opcode 38 NPC speech logged as Rikudou phản hồi");

            // 5. Test Opcode 39 (NPC speech popup with type byte) logged as Rikudou phản hồi
            dq.received(Protocol.packet(39, out -> {
                out.writeShort(25);
                out.writeUTF("Con chưa đủ cấp độ 20 để nhận nhiệm vụ");
                out.writeByte(0);
            }));
            check(notices.stream().anyMatch(n -> n.contains("Rikudou phản hồi:") && n.contains("chưa đủ cấp độ 20")),
                    "Opcode 39 NPC speech logged as Rikudou phản hồi");

            // 6. Test onServerDialog and Opcode 38/39 log genuine NPC feedback, suppress global Avatar Musik:: song marquee
            notices.clear();
            e.customMenu("Hộp thoại NPC", List.of(
                    new LegacyEngine.Option("Đóng", null)
            ));
            dq.onServerDialog("Avatar Musik:: Nơi Này Có Anh, Love is...");
            dq.received(Protocol.packet(38, out -> {
                out.writeShort(25);
                out.writeUTF("Avatar Musik:: Nơi Này Có Anh, Love is...");
            }));
            check(notices.stream().noneMatch(n -> n.contains("Rikudou phản hồi:") && n.contains("Avatar Musik::")),
                    "Global Avatar Musik:: music marquee is NOT logged via dialog or Opcode 38");
            dq.onServerDialog("Con chưa hoàn thành nhiệm vụ trước!");
            check(notices.stream().anyMatch(n -> n.contains("Rikudou phản hồi:") && n.contains("chưa hoàn thành")),
                    "onServerDialog logs Rikudou phản hồi");

            // 7. Test delayed quest assignment response during receiveQuestWithRetry() (acc6 scenario)
            var exFlag = DailyQuestRuntime.class.getDeclaredField("rikudouExhaustedOrIneligible");
            exFlag.setAccessible(true);
            exFlag.setBoolean(dq, false);
            var exReasonField = DailyQuestRuntime.class.getDeclaredField("exhaustedReason");
            exReasonField.setAccessible(true);
            exReasonField.set(dq, "");
            dq.setReceiveTimingsForTest(180L, 60L, 600L);
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            e.submit(() -> {
                e.set(null, "cG", "a", short.class, (short) 27);
                e.set(me, "aL", "q", int.class, 100);
                e.set(me, "aL", "s", int.class, 100);
                if (e.field(null, "bP", "a", e.type("[Lap;")) == null) {
                    e.set(null, "bP", "a", e.type("[Lap;"), java.lang.reflect.Array.newInstance(e.type("ap"), 30));
                }
            }).get(2, TimeUnit.SECONDS);
            Object questVec = e.field(me, "aL", "e", e.type("cv"));
            ((Vector<?>) questVec).clear();
            Thread delayedServer = new Thread(() -> {
                try {
                    Thread.sleep(480);
                    dq.onRikudouMessageReceived("Đây là lần nhận nhiệm vụ thứ 1 trong ngày hôm nay. Mỗi ngày được nhận tối đa 20 lần con nhé.");
                    Thread.sleep(160);
                    e.receive(Protocol.packet(96, o -> {
                        o.writeByte(0);
                        o.writeInt(0);
                        o.writeInt(20);
                        o.writeUTF("Tieu diet Oc sen");
                        o.writeUTF("Tai Nui Ontake");
                        o.writeByte(48);
                        o.writeByte(68);
                    }));
                } catch (Throwable ignored) {}
            }, "test-delayed-quest-packet");
            delayedServer.start();
            boolean delayedReceived = dq.receiveQuestWithRetry();
            delayedServer.join(3000);
            check(delayedReceived && dq.getDailyQuest() != null,
                    "receiveQuestWithRetry picks up delayed Opcode 38 + Opcode 96 quest instead of failing after 5 tries");
            ((Vector<?>) questVec).clear();

            // 7. Test safe dialog dismissal: does NOT click OK on non-quest dialogs
            e.customMenu("Hộp thoại lạ", List.of(
                    new LegacyEngine.Option("Xác nhận", null),
                    new LegacyEngine.Option("Hủy", null)
            ));
            check(dq.dismissSafeDialogOptions(), "dismissSafeDialogOptions picks Hủy rather than blind Xác nhận");
        }
    }

    @SuppressWarnings("unchecked")
    private static void testStaleProfileIsolationGoMapAndYields(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "dq-regression-");
        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            DailyQuestRuntime dq = e.dailyQuest();

            // Prepare current farm profile at Map 67 Khu 18 running 'ts' (like after Cave return)
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 18);
            e.command("ts").get(5, TimeUnit.SECONDS);
            e.resumeLocation(67, 18);
            e.resumeAutoTask("ts");

            // Inject stale yesterday quest/farm state into DailyQuestRuntime fields before a fresh start
            var inProgField = DailyQuestRuntime.class.getDeclaredField("inProgress");
            inProgField.setAccessible(true);
            var sMapField = DailyQuestRuntime.class.getDeclaredField("savedFarmMap");
            sMapField.setAccessible(true);
            var sZoneField = DailyQuestRuntime.class.getDeclaredField("savedFarmZone");
            sZoneField.setAccessible(true);
            var sCmdField = DailyQuestRuntime.class.getDeclaredField("savedFarmCommand");
            sCmdField.setAccessible(true);
            var qMapField = DailyQuestRuntime.class.getDeclaredField("currentQuestMap");
            qMapField.setAccessible(true);
            var qZoneField = DailyQuestRuntime.class.getDeclaredField("currentQuestZone");
            qZoneField.setAccessible(true);
            var qCmdField = DailyQuestRuntime.class.getDeclaredField("savedNvhnCommand");
            qCmdField.setAccessible(true);

            inProgField.setBoolean(dq, false);
            dq.setDoneToday(false);
            sMapField.setInt(dq, 16);
            sZoneField.setInt(dq, 18);
            sCmdField.set(dq, "tsx 47");
            qMapField.setInt(dq, 16);
            qZoneField.setInt(dq, 18);
            qCmdField.set(dq, "tsx 47");

            // 1. Fresh NVHN start captures genuine Layer 1 (Map 67 Khu 18 'ts', LTD 38), never stale Map 16 / 'tsx 47'
            dq.start();
            check(dq.savedFarmMap() == 67, "Fresh start captures real farm map 67 instead of stale 16");
            check(dq.savedFarmZone() == 18, "Fresh start captures real farm zone 18");
            check("ts".equals(dq.savedFarmCommand()), "Fresh start captures real command 'ts' instead of stale 'tsx 47'");
            check(dq.savedHomeMap() == 72, "Default nearest village for Map 67 is Map 72");
            check(dq.currentQuestMap() == -1 && "".equals(dq.savedNvhnCommand()),
                    "Fresh start clears stale currentQuestMap and savedNvhnCommand");

            // Running autoTaskCommand() during NVHN quest task must not overwrite LegacyEngine.resumeTaskCommand
            e.submit(() -> {
                Object questTask = e.type("v").getConstructor().newInstance();
                e.set(questTask, "v", "f", int.class, 47);
                e.set(questTask, "c", "a", int.class, 16);
                e.set(null, "A", "a", e.type("c"), questTask);
            }).get(5, TimeUnit.SECONDS);
            qMapField.setInt(dq, 16);
            qZoneField.setInt(dq, 18);
            qCmdField.set(dq, "tsx 47");
            String activeCmd = e.autoTaskCommand();
            check("tsx 47".equals(activeCmd), "autoTaskCommand reports active quest command while NVHN is running");
            e.submit(() -> e.set(null, "A", "a", e.type("c"), null)).get(5, TimeUnit.SECONDS);
            dq.stopByUser();

            // Verify raw LegacyEngine resume command remains 'ts' (unaffected by quest's tsx 47)
            inProgField.setBoolean(dq, false);
            var pendingReturnField = DailyQuestRuntime.class.getDeclaredField("pendingReturnToFarm");
            pendingReturnField.setAccessible(true);
            pendingReturnField.setBoolean(dq, false);
            check("ts".equals(e.resumeTaskCommand()), "LegacyEngine Layer 1 resumeTaskCommand stayed 'ts'");

            // 2. forceStopAllAutoTasks clears A.a, s.b, aL.R, cG.c, cG.a, cG.o and yields Gear/Trade navigation
            e.command("ts").get(5, TimeUnit.SECONDS);
            e.set(null, "aL", "R", boolean.class, true);
            e.set(null, "cG", "c", boolean.class, true);
            e.set(null, "cG", "a", boolean.class, true);
            e.set(null, "cG", "o", int.class, 67);
            var retVillageField = GearRuntime.class.getDeclaredField("returningToVillage");
            retVillageField.setAccessible(true);
            var retFarmField = GearRuntime.class.getDeclaredField("returningToFarm");
            retFarmField.setAccessible(true);
            var inMaintField = GearRuntime.class.getDeclaredField("inVillageMaintenance");
            inMaintField.setAccessible(true);
            var gearFarmMapField = GearRuntime.class.getDeclaredField("farmMap");
            gearFarmMapField.setAccessible(true);
            gearFarmMapField.setInt(e.gear(), 67);
            retVillageField.setBoolean(e.gear(), true);
            retFarmField.setBoolean(e.gear(), true);
            inMaintField.setBoolean(e.gear(), true);

            dq.forceStopAllAutoTasks();
            check(e.field(null, "A", "a", e.type("c")) == null, "forceStopAllAutoTasks clears A.a");
            check(e.field(null, "s", "b", e.type("c")) == null, "forceStopAllAutoTasks clears s.b");
            check(!Boolean.TRUE.equals(e.field(null, "aL", "R", boolean.class)), "forceStopAllAutoTasks turns off native remap aL.R");
            check(!Boolean.TRUE.equals(e.field(null, "cG", "c", boolean.class)), "forceStopAllAutoTasks clears cG.c");
            check(!Boolean.TRUE.equals(e.field(null, "cG", "a", boolean.class)), "forceStopAllAutoTasks clears cG.a");
            check((Integer) e.field(null, "cG", "o", int.class) == -1, "forceStopAllAutoTasks resets cG.o to -1");
            check(!e.gear().isReturningToVillage() && !e.gear().isReturningToFarm(),
                    "forceStopAllAutoTasks clears GearRuntime village/farm return flags");

            // pendingReturnToFarm suppresses GearRuntime pause and marks Cave busy
            pendingReturnField.setBoolean(dq, true);
            retVillageField.setBoolean(e.gear(), true);
            inMaintField.setBoolean(e.gear(), true);
            check(!e.gear().isPausingAuto(), "GearRuntime.isPausingAuto yields when dq.pendingReturnToFarm is true");
            check(e.cave().isBusyAtVillageOrPk(), "CaveRuntime.isBusyAtVillageOrPk respects dq.pendingReturnToFarm");
            pendingReturnField.setBoolean(dq, false);
            e.gear().cancelReturn();

            // 3. goMap/cancelActiveGoMap clears poisoned cG.a failed-edge cache (preventing Map 66 detour) & explicit gm stops conflicting ts
            Hashtable<Object, Object> failedEdges = (Hashtable<Object, Object>) e.field(null, "cG", "a", Hashtable.class);
            failedEdges.put("38-67", 2);
            e.set(null, "cG", "B", int.class, 67);
            e.set(null, "cG", "o", int.class, 67);
            e.set(null, "cG", "a", boolean.class, true);
            check(e.isGoMapActiveFor(67), "isGoMapActiveFor reports true while cG.a=true and cG.o=67");

            e.cancelActiveGoMap(true);
            check(failedEdges.isEmpty(), "cancelActiveGoMap(true) clears poisoned cG.a failed edges");
            check(!e.isGoMapActiveFor(67), "cancelActiveGoMap stops active target check");
            check((Integer) e.field(null, "cG", "o", int.class) == -1, "cancelActiveGoMap resets cG.o to -1");

            // Explicitly reaching target map via goMap clears edges and resets cG.o
            failedEdges.put("22-38", 2);
            e.set(null, "cG", "a", short.class, (short) 38);
            check(e.goMap(38), "goMap returns true when already on target map 38");
            check((Integer) e.field(null, "cG", "o", int.class) == -1, "goMap resets cG.o on completion");

            // Explicit gm command to different map stops conflicting farming task
            e.set(null, "cG", "a", short.class, (short) 67);
            e.command("ts").get(5, TimeUnit.SECONDS);
            check(e.field(null, "A", "a", e.type("c")) != null, "Precondition: ts task running at map 67");
            e.command("gm38").get(5, TimeUnit.SECONDS);
            check(e.field(null, "A", "a", e.type("c")) == null, "Explicit gm38 stops conflicting ts task for map 67");
            e.cancelActiveGoMap(true);
        }
    }
}
