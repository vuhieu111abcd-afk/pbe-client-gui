package pbe.legacy;

import pbe.Protocol;
import javax.microedition.lcdui.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

public final class CaveTests {
    private static int checks;
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Running CaveTests...");
        testCaveLevelMapping();
        testScheduleTimeParsing();

        Path tempDir = Files.createTempDirectory("pbe-cave-test-");
        try {
            testSettingsPersistenceAndCommands(tempDir);
            testFormInteraction(tempDir);
            testKanataClaimRewardFlow(tempDir);
            testKanataClaimRejectionAndBotLogFilter(tempDir);
            testAutoUseCaveChestsWithFreeSlotsCondition(tempDir);
            testPeriodicCaveChestFromAutoMenu(tempDir.resolve("periodic-chest"));
            testVerifyCaveEndedFlow(tempDir);
            testCaveReconnectAndResumeProtection(tempDir);
            testCaveCloseReleasesOnlyItsRegistration(tempDir.resolve("close-registration"));
            testCaveCapturesFreshFarmAfterPreviousRun(tempDir);
            testScheduleNotBlockedByPkAmLevelWithPositiveTotalExp(tempDir);
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }

        System.out.println("CaveTests: " + checks + " checks passed successfully.");
    }

    private static void testCaveLevelMapping() throws Exception {
        Path tempDir = Files.createTempDirectory("pbe-cave-map-");
        try (LegacyEngine e = new LegacyEngine(tempDir, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            check(cave.getCaveOptionIndexForLevel(30) == 1, "Level 30 -> Hang 3x");
            check(cave.getCaveOptionIndexForLevel(39) == 1, "Level 39 -> Hang 3x");
            check(cave.getCaveOptionIndexForLevel(40) == 2, "Level 40 -> Hang 4x");
            check(cave.getCaveOptionIndexForLevel(49) == 2, "Level 49 -> Hang 4x");
            check(cave.getCaveOptionIndexForLevel(50) == 3, "Level 50 -> Hang 5x");
            check(cave.getCaveOptionIndexForLevel(59) == 3, "Level 59 -> Hang 5x");
            check(cave.getCaveOptionIndexForLevel(60) == 4, "Level 60 -> Hang 6x");
            check(cave.getCaveOptionIndexForLevel(69) == 4, "Level 69 -> Hang 6x");
            check(cave.getCaveOptionIndexForLevel(70) == 5, "Level 70 -> Hang 7x");
            check(cave.getCaveOptionIndexForLevel(89) == 5, "Level 89 -> Hang 7x");
            check(cave.getCaveOptionIndexForLevel(90) == 6, "Level 90 -> Hang 9x");
            check(cave.getCaveOptionIndexForLevel(120) == 6, "Level 120 -> Hang 9x");

            check(!CaveRuntime.isSoloCave(30), "Level 30 is not solo cave");
            check(!CaveRuntime.isSoloCave(59), "Level 59 is not solo cave");
            check(CaveRuntime.isSoloCave(60), "Level 60 is solo cave 6x");
            check(CaveRuntime.isSoloCave(65), "Level 65 is solo cave 6x");
            check(CaveRuntime.isSoloCave(69), "Level 69 is solo cave 6x");
            check(!CaveRuntime.isSoloCave(70), "Level 70 is not solo cave");

            check(cave.findKanataNpcId() == 0, "NPC Kanata fallback ID is 0");

            // Test strict 2-phrase requirement for Cave Door Open Notice
            check(!CaveRuntime.isServerCaveOpenNotice(null), "Null notice rejected");
            check(!CaveRuntime.isServerCaveOpenNotice(""), "Empty notice rejected");
            check(!CaveRuntime.isServerCaveOpenNotice("[HANG ĐỘNG] Trưởng nhóm đã yêu cầu mở cửa hang động (Cấp 45, mục 2)."), "Client internal log rejected");
            check(!CaveRuntime.isServerCaveOpenNotice("ai đi hang động sau trường không"), "Single phrase rejected");
            check(!CaveRuntime.isServerCaveOpenNotice("vào báo danh tại Kanata đi ae"), "Phrase 2 alone rejected");
            check(!CaveRuntime.isServerCaveOpenNotice("đã mở cửa hang động sau trường cấp 45"), "Phrase 1 alone rejected");
            check(CaveRuntime.isServerCaveOpenNotice("Server: hjeuvu1 đã mở cửa hang động sau trường cấp 45, vào báo danh tại Kanata."), "Server notice with BOTH phrases accepted");
            check(CaveRuntime.isServerCaveOpenNotice("hjeuvu1 da mo cua hang dong sau truong cap 45, vao bao danh tai kanata"), "Unaccented notice with BOTH phrases accepted");

            check(!cave.isCaveDoorOpenedNotice(), "Initially cave door notice not received");
            e.notice("Server: hjeuvu1 đã mở cửa hang động sau trường cấp 45, vào báo danh tại Kanata.");
            check(cave.isCaveDoorOpenedNotice(), "Live server notice detected");

            // Test NST auto leader vs member detection
            cave.setRoleMode(2); // Cố định Thành viên
            check(!cave.detectIsLeader(), "detectIsLeader returns false when roleMode == 2 (Member)");

            cave.setRoleMode(1); // Cố định Trưởng nhóm
            check(cave.detectIsLeader(), "detectIsLeader returns true when roleMode == 1 (Leader)");

            cave.setRoleMode(0); // Tự động theo NST
            e.set(null, "A", "b", int.class, 1); // 1 = Xin vào nhóm (Member)
            check(!cave.detectIsLeader(), "detectIsLeader returns false when NST A.b == 1 (Member)");

            e.set(null, "A", "b", int.class, 0); // 0 = Mời vào nhóm
            cave.setLeader(true);
            check(cave.detectIsLeader(), "detectIsLeader returns true when isLeader explicitly configured");
            cave.setRoleMode(0);

            // Test GearRuntime pause during cave run
            GearRuntime gear = e.gear();
            check(gear != null, "GearRuntime exists");
            check(!gear.isBusyWithVillage(), "Initially gear not busy with village");

            // Test cave map identification
            check(CaveRuntime.isCaveMapId(91), "Map 91 is cave 3x");
            check(CaveRuntime.isCaveMapId(93), "Map 93 is cave 3x");
            check(CaveRuntime.isCaveMapId(94), "Map 94 is cave 4x");
            check(CaveRuntime.isCaveMapId(97), "Map 97 is cave 4x");
            check(CaveRuntime.isCaveMapId(105), "Map 105 is cave 5x");
            check(CaveRuntime.isCaveMapId(109), "Map 109 is cave 5x");
            check(CaveRuntime.isCaveMapId(114), "Map 114 is cave 6x");
            check(CaveRuntime.isCaveMapId(116), "Map 116 is cave 6x");
            check(CaveRuntime.isCaveMapId(125), "Map 125 is cave 7x");
            check(CaveRuntime.isCaveMapId(128), "Map 128 is cave 7x");
            check(CaveRuntime.isCaveMapId(157), "Map 157 is cave 9x");
            check(CaveRuntime.isCaveMapId(159), "Map 159 is cave 9x");
            check(!CaveRuntime.isCaveMapId(27), "Map 27 (Haruna) is not cave map");
            check(!CaveRuntime.isCaveMapId(22), "Map 22 (Làng Tone) is not cave map");
            check(!CaveRuntime.isCaveMapId(67), "Map 67 is not cave map");

            // Test getMapId and isInCaveMap
            e.set(null, "cG", "a", short.class, (short) 94);
            check(cave.getMapId() == 94, "getMapId returns 94");
            check(cave.isInCaveMap(), "isInCaveMap returns true for map 94");
            check(!cave.isFinalCaveRoom(), "Map 94 is not final cave room");

            e.set(null, "cG", "a", short.class, (short) 97);
            check(cave.getMapId() == 97, "getMapId returns 97");
            check(cave.isInCaveMap(), "isInCaveMap returns true for map 97");
            check(cave.isFinalCaveRoom(), "Map 97 is final cave room for 4x");

            e.set(null, "cG", "a", short.class, (short) 27);
            check(cave.getMapId() == 27, "getMapId returns 27");
            check(!cave.isInCaveMap(), "isInCaveMap returns false for map 27");
            check(!cave.isFinalCaveRoom(), "Map 27 is not final cave room");
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void testScheduleTimeParsing() throws Exception {
        Path tempDir = Files.createTempDirectory("pbe-cave-parse-");
        try (LegacyEngine e = new LegacyEngine(tempDir, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            var parseMethod = CaveRuntime.class.getDeclaredMethod("parseTimeList", String.class);
            parseMethod.setAccessible(true);

            @SuppressWarnings("unchecked")
            List<String> list1 = (List<String>) parseMethod.invoke(cave, "12:00,19:00");
            check(list1.size() == 2 && list1.contains("12:00") && list1.contains("19:00"), "Parse 2 default times");

            @SuppressWarnings("unchecked")
            List<String> list2 = (List<String>) parseMethod.invoke(cave, "11:30; 18:45");
            check(list2.size() == 2 && list2.contains("11:30") && list2.contains("18:45"), "Parse with semicolon delimiter");

            @SuppressWarnings("unchecked")
            List<String> list3 = (List<String>) parseMethod.invoke(cave, "bad, 28:00, 7:05");
            check(list3.size() == 1 && list3.contains("07:05"), "Filter invalid and format with leading zeros");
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

        // 1. Khởi tạo engine lần đầu, cấu hình và kiểm tra commands
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();
            check(cave != null, "CaveRuntime initialized");
            check(!cave.enabled(), "Initially disabled");
            check("12:00,19:00".equals(cave.scheduleTimes()), "Default schedule times is 12:00,19:00");
            check(cave.maxWaitSeconds() == 30, "Default max wait seconds is 30s");

            // Test commands
            e.command("cave on").get(5, TimeUnit.SECONDS);
            check(cave.enabled(), "cave on enables auto cave");

            e.command("cave time 11:00,18:30").get(5, TimeUnit.SECONDS);
            check("11:00,18:30".equals(cave.scheduleTimes()), "cave time updates 2 hours");

            e.command("cave leader").get(5, TimeUnit.SECONDS);
            check(cave.isLeader(), "cave leader sets leader role");

            e.command("cave member").get(5, TimeUnit.SECONDS);
            check(!cave.isLeader(), "cave member sets member role");

            cave.setMaxWaitSeconds(25);
            check(cave.maxWaitSeconds() == 25, "maxWaitSeconds set to 25");

            e.command("hd off").get(5, TimeUnit.SECONDS);
            check(!cave.enabled(), "hd off disables auto cave");

            // Re-enable for persistence testing
            e.command("hd on").get(5, TimeUnit.SECONDS);
            cave.setLeader(true);
        }

        // 2. Mở lại engine từ cùng thư mục để kiểm tra tính bền vững (RMS CaveSettings)
        try (LegacyEngine e2 = new LegacyEngine(root, packets::add, notices::add)) {
            e2.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave2 = e2.cave();
            check(cave2 != null, "CaveRuntime reloaded on restart");
            check(cave2.enabled(), "Persisted enabled flag");
            check("11:00,18:30".equals(cave2.scheduleTimes()), "Persisted schedule times");
            check(cave2.isLeader(), "Persisted leader role");
            check(cave2.maxWaitSeconds() == 25, "Persisted max wait seconds");

            // Test inCaveProgress persistence
            check(!cave2.inCaveProgress(), "inCaveProgress initially false");
            cave2.setInCaveProgress(true);
            check(cave2.inCaveProgress(), "inCaveProgress updated to true");
            cave2.setInCaveProgress(false);
        }
    }

    private static void testFormInteraction(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Mở form cài đặt
            cave.settingsForm();
            LegacyEngine.Screen screen = e.screen();
            check(screen != null && "Cài đặt hang động".equals(screen.title()), "Cave settings form opened");
            check(screen.form() instanceof Form, "Form object exists");

            Form form = (Form) screen.form();
            check(form.items.size() >= 4, "Form has 4 items");

            ChoiceGroup enableChoice = (ChoiceGroup) form.items.get(0);
            TextField timesField = (TextField) form.items.get(1);
            ChoiceGroup roleChoice = (ChoiceGroup) form.items.get(2);
            TextField waitField = (TextField) form.items.get(3);

            // Giả lập thay đổi giá trị trong Form
            enableChoice.setSelectedIndex(0, false);
            timesField.setString("10:00,17:00");
            roleChoice.setSelectedIndex(1, true); // Leader
            waitField.setString("20");

            // Bấm lệnh "Lưu" (Command.OK)
            Command saveCmd = form.commands.stream()
                    .filter(c -> c.label.startsWith("Lưu"))
                    .findFirst()
                    .orElseThrow();

            e.formAction(screen.revision(), form, saveCmd, () -> {}).get(5, TimeUnit.SECONDS);
            e.awaitIdle();

            // Kiểm tra runtime nhận giá trị đã lưu
            check(!cave.enabled(), "Form saved enabled = false");
            check("10:00,17:00".equals(cave.scheduleTimes()), "Form saved scheduleTimes = 10:00,17:00");
            check(cave.isLeader(), "Form saved isLeader = true");
            check(cave.maxWaitSeconds() == 20, "Form saved maxWaitSeconds = 20");
        }
    }

    private static void testKanataClaimRewardFlow(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Set screen with NPC Kanata root menu
            e.customMenu("Menu Kanata", List.of(
                    new LegacyEngine.Option("Nói chuyện", null),
                    new LegacyEngine.Option("Hoạt động sau trường", null)
            ));
            check(cave.findKanataCaveMenuIndex() == 1, "findKanataCaveMenuIndex dynamic detection");

            // Start claim in background thread
            Thread claimThread = new Thread(() -> cave.talkKanataClaimChest());
            claimThread.start();

            // Wait a bit, then simulate server calculation delay and display achievement board dialog
            Thread.sleep(1200);
            e.customMenu("Bảng thành tích hang động", List.of(
                    new LegacyEngine.Option("Nhận thưởng", null)
            ));
            Thread.sleep(300);
            e.onServerNotice("Bạn đã nhận được rương hang động!");

            claimThread.join(10000);
            check(!claimThread.isAlive(), "Claim thread finished");
            boolean sawAchievement = notices.stream().anyMatch(n -> n.contains("bảng thành tích"));
            check(sawAchievement, "Claim detected achievement board and clicked reward");
            boolean serverConfirmed = notices.stream().anyMatch(n -> n.contains("Server xác nhận"));
            check(serverConfirmed, "Server confirmed receipt of chest");
        }
    }

    private static void testKanataClaimRejectionAndBotLogFilter(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        // Test 1: Bot internal log filter
        check(CaveRuntime.isBotInternalLog("[HANG ĐỘNG] Lần 1/3: Đang nhận rương"), "Internal [HANG ĐỘNG] log identified");
        check(CaveRuntime.isBotInternalLog("[NVHN] Di chuyển..."), "Internal [NVHN] log identified");
        check(CaveRuntime.isBotInternalLog("[PBE: acc1] Online"), "Internal [PBE] log identified");
        check(CaveRuntime.isBotInternalLog("🚀 [HANG ĐỘNG] Đã nhận thành công"), "Internal rocket log identified");
        check(!CaveRuntime.isBotInternalLog("Bạn nhận được Rương hang động 4x"), "Server chest notice NOT treated as internal log");
        check(!CaveRuntime.isBotInternalLog("Server: Nhóm này không còn tồn tại"), "Server notice NOT treated as internal log");

        // Test 2: Error dialog with [Đóng] does not trigger claim success
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            Thread claimThread = new Thread(() -> cave.talkKanataClaimChest(true));
            claimThread.start();

            // Simulate Kanata displaying rejection dialog with [Đóng]
            Thread.sleep(600);
            e.customMenu("Hôm nay bạn đã nhận thưởng rồi!", List.of(
                    new LegacyEngine.Option("Đóng", null)
            ));

            claimThread.join(8000);
            check(!claimThread.isAlive(), "Rejection claim thread finished promptly");
            boolean rejectedNotice = notices.stream().anyMatch(n -> n.contains("Kanata từ chối") || n.contains("Dừng nhận thưởng do Kanata từ chối"));
            check(rejectedNotice, "Rejection captured and logged without false claim success");
            boolean falseSuccess = notices.stream().anyMatch(n -> n.contains("Server xác nhận: [HANG ĐỘNG]"));
            check(!falseSuccess, "No false self-log confirmation");
        }

        // Test 3: Command "nhanthuong" triggers claim thread
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            e.command("nhanthuong").get(5, TimeUnit.SECONDS);
            Thread.sleep(500);
            boolean sawNhanThuong = notices.stream().anyMatch(n -> n.contains("Bắt đầu nhận thưởng tại NPC Kanata"));
            check(sawNhanThuong, "Command nhanthuong triggers manual chest claim flow");
        }
    }

    private static void testVerifyCaveEndedFlow(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Set player at Haruna (Map 27)
            e.resumeLocation(27, 0);

            // Giả lập server gửi tin nhắn thông báo hết lượt khi thử vào lại hang
            CompletableFuture<Boolean> verifyFuture = CompletableFuture.supplyAsync(() -> cave.verifyCaveEndedAtKanata());
            Thread.sleep(500);

            // Giả lập server gửi tin nhắn
            e.onServerNotice("Kanata: Hôm nay bạn đã hết lượt đi hang động!");

            boolean ended = verifyFuture.get(5, TimeUnit.SECONDS);
            check(ended, "verifyCaveEndedAtKanata returns true when cave ended");
            boolean noticed = notices.stream().anyMatch(n -> n.contains("Hôm nay bạn đã hết lượt đi hang động") || n.contains("Xác nhận hang đã kết thúc"));
            check(noticed, "verifyCaveEndedAtKanata captured server feedback notice");
        }
    }

    private static void testCaveReconnectAndResumeProtection(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "cave-reconnect-");
        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, m -> {})) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Giả lập đang treo ở Map 67 K20 lệnh ts rồi vào hang (Map 91)
            e.resumeLocation(67, 20);
            e.resumeAutoTask("ts");
            cave.setEnabled(true);

            var sMapField = CaveRuntime.class.getDeclaredField("savedFarmMap");
            sMapField.setAccessible(true);
            sMapField.setInt(cave, 67);
            var sZoneField = CaveRuntime.class.getDeclaredField("savedFarmZone");
            sZoneField.setAccessible(true);
            sZoneField.setInt(cave, 20);
            var sCmdField = CaveRuntime.class.getDeclaredField("savedFarmCommand");
            sCmdField.setAccessible(true);
            sCmdField.set(cave, "ts");

            cave.setInCaveProgress(true);
            check(cave.shouldResumeOnReconnect(), "shouldResumeOnReconnect is true when enabled + inCaveProgress");
            check(e.autoTaskRunning(), "autoTaskRunning is true while cave shouldResumeOnReconnect");
            check(e.resumeMapId() == 67, "resumeMapId protected as 67 during cave");
            check(e.savedActiveMap() == 67, "savedActiveMap protected as 67 during cave");

            // Giả lập resumeLocation bị gán nhầm ID phòng hang 91 -> resumeMapId vẫn phải chặn CaveMapId
            e.resumeLocation(91, 0);
            check(e.resumeMapId() == 67, "Cave room 91 never leaks through resumeMapId while inCaveProgress");

            // Khi ngắt kết nối (stop) -> inCaveProgress VẪN giữ nguyên true để vào lại hang sau reconnect
            cave.stop();
            check(cave.inCaveProgress(), "cave.stop() preserves inCaveProgress for reconnect");
            check(cave.shouldResumeOnReconnect(), "shouldResumeOnReconnect survives cave.stop()");
        }

        // Mở lại engine mới (giả lập sau khi reconnect)
        try (LegacyEngine e2 = new LegacyEngine(subRoot, p -> {}, m -> {})) {
            e2.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave2 = e2.cave();
            check(cave2.inCaveProgress(), "inCaveProgress reloaded true on reconnect");
            check(cave2.shouldResumeOnReconnect(), "shouldResumeOnReconnect true on reconnect");
            check(cave2.savedFarmMap() == 67, "savedFarmMap 67 reloaded on reconnect");
            check(e2.resumeMapId() == 67, "e2.resumeMapId returns savedFarmMap 67 on reconnect");

            // Khi người dùng gõ 'cave stop' -> stopByUser() mới xóa inCaveProgress
            e2.command("cave stop").get(5, TimeUnit.SECONDS);
            check(!cave2.inCaveProgress(), "cave stop (stopByUser) clears inCaveProgress");
            check(!cave2.shouldResumeOnReconnect(), "shouldResumeOnReconnect false after cave stop");
            check(cave2.savedFarmMap() == -1, "cave stop clears savedFarmMap");
            check(cave2.savedFarmZone() == -1, "cave stop clears savedFarmZone");
            check("".equals(cave2.savedFarmCommand()), "cave stop clears savedFarmCommand");
        }
    }

    @SuppressWarnings("unchecked")
    private static void testCaveCloseReleasesOnlyItsRegistration(Path root) throws Exception {
        var activeField = CaveRuntime.class.getDeclaredField("ACTIVE_RUNTIMES");
        activeField.setAccessible(true);
        Map<String, CaveRuntime> active = (Map<String, CaveRuntime>) activeField.get(null);
        LegacyEngine a = new LegacyEngine(root.resolve("a"), p -> {}, m -> {});
        try (LegacyEngine b = new LegacyEngine(root.resolve("b"), p -> {}, m -> {})) {
            a.initialize().get(5, TimeUnit.SECONDS);
            b.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime caveA = a.cave(), caveB = b.cave();
            active.put("close-test-a", caveA);
            active.put("close-test-b", caveB);
            a.close();
            check(active.values().stream().noneMatch(runtime -> runtime == caveA),
                "Closing cave A removes its strong engine reference even when already stopped");
            check(active.get("close-test-b") == caveB,
                "Closing cave A preserves cave B party coordination");
        } finally {
            a.close();
            active.remove("close-test-a");
            active.remove("close-test-b");
        }
    }

    private static void testCaveCapturesFreshFarmAfterPreviousRun(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "cave-stale-farm-");
        List<String> notices = new CopyOnWriteArrayList<>();

        // 1. Giả lập CaveSettings.bin từ lượt đi hang trước còn sót savedFarmMap=16, savedFarmCommand='tsx 47'
        try (LegacyEngine eSeed = new LegacyEngine(subRoot, p -> {}, m -> {})) {
            eSeed.initialize().get(5, TimeUnit.SECONDS);
            java.util.Properties p = new java.util.Properties();
            p.setProperty("enabled", "true");
            p.setProperty("scheduleTimes", "03:30");
            p.setProperty("cavesCompletedToday", "1");
            p.setProperty("inCaveProgress", "false");
            p.setProperty("pendingReturnToFarm", "false");
            p.setProperty("savedFarmMap", "16");
            p.setProperty("savedFarmZone", "18");
            p.setProperty("savedFarmCommand", "tsx 47");
            var out = new java.io.ByteArrayOutputStream();
            p.store(out, "Stale cave state");
            eSeed.record("CaveSettings", out.toByteArray());
        }

        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Khi loadSettings() nạp file cũ không dở dang (!inCaveProgress && !pendingReturnToFarm) -> phải dọn sạch cache cũ
            check(cave.savedFarmMap() == -1, "loadSettings clears stale savedFarmMap when cave is not in progress");
            check(cave.savedFarmZone() == -1, "loadSettings clears stale savedFarmZone when cave is not in progress");
            check("".equals(cave.savedFarmCommand()), "loadSettings clears stale savedFarmCommand when cave is not in progress");

            // 2. Người dùng chuyển tay sang Map 67 Khu 18 bật 'ts', đồng thời tiêm lại cache cũ (16 / 18 / 'tsx 47') trong RAM
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 18);
            e.command("ts").get(5, TimeUnit.SECONDS);
            e.resumeLocation(67, 18);
            e.resumeAutoTask("ts");

            var sMapField = CaveRuntime.class.getDeclaredField("savedFarmMap");
            sMapField.setAccessible(true);
            sMapField.setInt(cave, 16);
            var sZoneField = CaveRuntime.class.getDeclaredField("savedFarmZone");
            sZoneField.setAccessible(true);
            sZoneField.setInt(cave, 18);
            var sCmdField = CaveRuntime.class.getDeclaredField("savedFarmCommand");
            sCmdField.setAccessible(true);
            sCmdField.set(cave, "tsx 47");

            // Gọi cave.start() giống checkSchedule() lúc 03:30: phải capture đúng 67 / 18 / 'ts', không tự đọc lại 16 / 'tsx 47'
            cave.start();
            long deadline = System.currentTimeMillis() + 3000;
            while (notices.stream().noneMatch(n -> n.contains("[HANG ĐỘNG] Bắt đầu tiến trình.")) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            check(cave.savedFarmMap() == 67, "Cave start captures real farm map 67 instead of stale 16");
            check(cave.savedFarmZone() == 18, "Cave start captures real farm zone 18");
            check("ts".equals(cave.savedFarmCommand()), "Cave start captures real command 'ts' instead of stale 'tsx 47'");
            check(notices.stream().anyMatch(n -> n.contains("Map farm: 67, Khu: 18, Lệnh: 'ts'")),
                    "Start log prints captured Map 67, Khu 18, Lệnh 'ts'");

            cave.stopByUser();
            check(cave.savedFarmMap() == -1 && cave.savedFarmZone() == -1 && "".equals(cave.savedFarmCommand()),
                    "stopByUser clears captured farm state after interrupting run");

            // 3. Qua 00:00 ngày mới trên checkSchedule() cũng phải dọn sạch savedFarm* còn sót
            sMapField.setInt(cave, 16);
            sZoneField.setInt(cave, 18);
            sCmdField.set(cave, "tsx 47");
            var lastDayField = CaveRuntime.class.getDeclaredField("lastDayChecked");
            lastDayField.setAccessible(true);
            lastDayField.setInt(cave, -1);
            int nonMatchingHour = (java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Bangkok")).getHour() + 12) % 24;
            cave.setScheduleTimes(String.format("%02d:00", nonMatchingHour));
            cave.setEnabled(true);
            cave.checkSchedule();
            check(cave.cavesCompletedToday() == 0, "Midnight checkSchedule resets cavesCompletedToday");
            check(cave.savedFarmMap() == -1 && cave.savedFarmZone() == -1 && "".equals(cave.savedFarmCommand()),
                    "Midnight checkSchedule clears stale savedFarm fields");
        }
    }

    private static void testScheduleNotBlockedByPkAmLevelWithPositiveTotalExp(Path root) throws Exception {
        Path subRoot = Files.createTempDirectory(root, "cave-pkam-");
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(subRoot, p -> {}, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Giả lập nhân vật Lv 49, tích lũy EXP tổng (aL.b) > 0, đang bật autoPkAmLevel = 49 (giống acc1..acc6 ngày 03/12)
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 18);
            e.set(me, "aL", "n", int.class, 49);
            e.set(me, "aL", "b", long.class, 15_000_000L);
            e.set(me, "aL", "q", int.class, 1000);
            e.set(me, "aL", "s", int.class, 1000);
            e.command("ts").get(5, TimeUnit.SECONDS);
            e.resumeLocation(67, 18);
            e.resumeAutoTask("ts");

            e.setAutoPkAmLevel(49);
            check(e.isPkNegativeEnabled(), "PK am flag A.k enabled at trigger level 49");
            check(!e.isPkNegativeActive(), "PK am task 's' is NOT actively running during normal farm");
            check(!cave.isBusyAtVillageOrPk(), "Lv 49 with normal positive total EXP must NOT block cave schedule");

            // Ngay cả khi vừa kiệt sức ở bãi cày thường (không phải task 's') cũng không chặn isBusyAtVillageOrPk()
            e.set(me, "aL", "q", int.class, 0);
            e.set(me, "aL", "f", int.class, 14);
            check(!cave.isBusyAtVillageOrPk(), "Transient death on farm map without active task 's' must NOT block cave");
            e.set(me, "aL", "q", int.class, 1000);
            e.set(me, "aL", "f", int.class, 1);

            java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Bangkok"));
            java.time.ZonedDateTime slotTime = (now.getHour() == 0 && now.getMinute() == 0) ? now : now.minusMinutes(1);
            String slot = String.format("%02d:%02d", slotTime.getHour(), slotTime.getMinute());
            cave.setScheduleTimes(slot);
            cave.setEnabled(true);

            // 1. Khi Task 's' thực sự đang chạy -> phải trì hoãn (chỉ log 1 lần) và không đánh dấu đã chạy xong slot
            Object pkTask = e.type("s").getConstructor().newInstance();
            e.submit(() -> e.set(null, "A", "a", e.type("c"), pkTask)).get(5, TimeUnit.SECONDS);
            check(e.isPkNegativeActive(), "Active task 's' makes isPkNegativeActive true");
            check(cave.isBusyAtVillageOrPk(), "Active task 's' defers cave schedule cleanly");

            notices.clear();
            cave.checkSchedule();
            cave.checkSchedule();
            long busyNotices = notices.stream().filter(n -> n.contains("Auto PK âm đang chạy")).count();
            check(busyNotices == 1, "Deferral logs exactly once per delayed slot");
            check(!cave.isRunning(), "Cave did not start while task 's' was active");

            // 2. Khi Task 's' xong (trở về farm 'ts') dù vẫn Lv 49 & A.k=true & aL.b > 0 -> checkSchedule kích hoạt đi hang ngay!
            e.submit(() -> e.set(null, "A", "a", e.type("c"), null)).get(5, TimeUnit.SECONDS);
            e.command("ts").get(5, TimeUnit.SECONDS);
            cave.checkSchedule();

            long deadline = System.currentTimeMillis() + 3000;
            while (notices.stream().noneMatch(n -> n.contains("[HANG ĐỘNG] Bắt đầu tiến trình.")) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            check(notices.stream().anyMatch(n -> n.contains("[HANG ĐỘNG] Đã đến giờ đi hang động (" + slot + ")")),
                    "Scheduled cave triggers at Lv 49 once task 's' is inactive");
            check(cave.savedFarmMap() == 67 && cave.savedFarmZone() == 18 && "ts".equals(cave.savedFarmCommand()),
                    "Cave captures 67 / 18 / 'ts' cleanly on scheduled start");

            cave.stopByUser();
            Thread.sleep(50);
        }
    }

    private static Object make(LegacyEngine e, String cls) throws Exception {
        var c = e.type(cls).getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    private static Object createTestItem(LegacyEngine e, int id, String name, int slot, int qty) throws Exception {
        Object item = make(e, "aS");
        Object tpl = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                .newInstance((short) id, (byte) 0, (byte) 1, name, "", (byte) 30, (short) 0, (short) 0, false);
        e.set(item, "aS", "a", e.type("aV"), tpl);
        e.set(item, "aS", "c", int.class, slot);
        e.set(item, "aS", "d", int.class, qty);
        e.set(item, "aS", "f", int.class, 0);
        e.set(item, "aS", "a", boolean.class, false);
        return item;
    }

    private static void testAutoUseCaveChestsWithFreeSlotsCondition(Path root) throws Exception {
        // 1. Kiểm tra nhận diện Rương hang động
        LegacyEngine.LiveItem chest3x = new LegacyEngine.LiveItem(0, 272, "Rương may mắn", 1, false, 0);
        LegacyEngine.LiveItem chest5x = new LegacyEngine.LiveItem(1, 282, "Rương tinh xảo", 2, false, 0);
        LegacyEngine.LiveItem chest9x = new LegacyEngine.LiveItem(2, 647, "Rương ma quái", 1, false, 0);
        LegacyEngine.LiveItem chestCustomName = new LegacyEngine.LiveItem(3, 999, "Rương hang động 4x", 1, false, 0);
        LegacyEngine.LiveItem normalItem = new LegacyEngine.LiveItem(4, 12, "Yên", 1000, false, 0);

        check(CaveRuntime.isCaveChest(chest3x), "ID 272 recognized as cave chest");
        check(CaveRuntime.isCaveChest(chest5x), "ID 282 recognized as cave chest");
        check(CaveRuntime.isCaveChest(chest9x), "ID 647 recognized as cave chest");
        check(CaveRuntime.isCaveChest(chestCustomName), "Name 'Rương hang động' recognized as cave chest");
        check(!CaveRuntime.isCaveChest(normalItem), "Item ID 12 not treated as cave chest");

        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            CaveRuntime cave = e.cave();

            // Setup player bag with 30 slots: 25 items used -> exactly 5 free slots
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            Object[] bag = (Object[]) java.lang.reflect.Array.newInstance(e.type("aS"), 30);
            for (int i = 0; i < 25; i++) {
                int itemId = (i == 0) ? 272 : 12; // Slot 0 là rương hang động 272
                String itemName = (i == 0) ? "Rương may mắn" : "Yên";
                bag[i] = createTestItem(e, itemId, itemName, i, 1);
            }
            e.set(me, "aL", "a", bag.getClass(), bag);

            // Kiểm tra: 5 ô trống (<= 5) -> Dừng không mở rương
            int opened = cave.autoUseCaveChests();
            check(opened == 0, "autoUseCaveChests did not open any chests when free slots <= 5");
            boolean noticedBagFullWarning = notices.stream().anyMatch(n -> n.contains("<= 5 ô trống"));
            check(noticedBagFullWarning, "Warning notice logged when bag has <= 5 free slots");

            // Giải phóng 1 ô -> còn 6 ô trống (> 5 ô trống) -> Có thể mở rương
            bag[24] = null;
            e.set(me, "aL", "a", bag.getClass(), bag);

            // Chạy autoUseCaveChests: phải gửi opcode 11 (bK.f)
            opened = cave.autoUseCaveChests();
            check(opened > 0, "autoUseCaveChests opened chest when free slots > 5");
            boolean sentItemUseOpcode = packets.stream().anyMatch(p -> p.command() == 11);
            check(sentItemUseOpcode, "Opcode 11 (ITEM_USE) sent to use chest");

            // Kiểm tra lệnh chat "moruong"
            e.command("moruong").get(5, TimeUnit.SECONDS);
            Thread.sleep(400);
            check(cave.autoOpenChest(), "autoOpenChest setting is true by default");
        }
    }

    private static void testPeriodicCaveChestFromAutoMenu(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> notices = new CopyOnWriteArrayList<>();

        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            check(!e.periodicCaveChestEnabled(), "Periodic cave chest is OFF by default");
            check(e.periodicCaveChestIntervalMinutes() == 60, "Default periodic chest interval is 60 minutes");

            // Mở Menu 15 "Tự động" và bật "Dùng rương hang động"
            e.rootMenu().get(5, TimeUnit.SECONDS);
            int autoIdx = -1;
            for (int i = 0; i < e.screen().options().size(); i++) {
                if (e.screen().options().get(i).label().startsWith("Tự động")) {
                    autoIdx = i;
                    break;
                }
            }
            check(autoIdx >= 0, "Root menu contains 'Tự động'");
            e.choose(e.screen().revision(), autoIdx, "").get(5, TimeUnit.SECONDS);

            Form autoForm = (Form) e.screen().form();
            check(autoForm != null && "Tự động — cài đặt nhân vật".equals(autoForm.title), "Auto form opened from Menu");
            check(((ChoiceGroup) autoForm.items.get(0)).values.size() == 28, "Original 28 choices preserved");
            ChoiceGroup chestGroup = (ChoiceGroup) autoForm.items.get(8);
            TextField chestIntervalField = (TextField) autoForm.items.get(9);
            check(chestGroup.values.get(0).contains("Dùng rương hang động"), "Menu 15 contains cave chest toggle");
            check("60".equals(chestIntervalField.value), "Menu 15 periodic interval defaults to 60 minutes");

            Command saveCmd = autoForm.commands.stream().filter(c -> "Lưu".equals(c.label)).findFirst().orElseThrow();
            e.formAction(e.screen().revision(), autoForm, saveCmd, () -> {
                chestGroup.setSelectedIndex(0, true);
                chestIntervalField.setString("60");
            }).get(5, TimeUnit.SECONDS);
            e.awaitIdle();

            check(e.periodicCaveChestEnabled(), "Saving Menu 15 enables periodic cave chest");
            check(e.periodicCaveChestIntervalMinutes() == 60, "Saving Menu 15 stores 60-minute interval");
        }

        // Reload engine -> cài đặt trong GuiExtras phải giữ nguyên
        packets.clear();
        notices.clear();
        try (LegacyEngine e = new LegacyEngine(root, packets::add, notices::add)) {
            e.initialize().get(5, TimeUnit.SECONDS);
            check(e.periodicCaveChestEnabled(), "Periodic cave chest setting survives reconnect");
            check(e.periodicCaveChestIntervalMinutes() == 60, "Periodic cave chest 60-minute interval survives reconnect");

            var tickingField = LegacyEngine.class.getDeclaredField("ticking");
            tickingField.setAccessible(true);
            tickingField.set(e, true);

            CaveRuntime cave = e.cave();
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            Object[] bag = (Object[]) java.lang.reflect.Array.newInstance(e.type("aS"), 30);
            for (int i = 0; i < 25; i++) {
                int itemId = (i == 0) ? 272 : 12; // 25 ô đã dùng -> còn 5 ô trống (<= 5)
                String itemName = (i == 0) ? "Rương may mắn" : "Yên";
                bag[i] = createTestItem(e, itemId, itemName, i, 1);
            }
            e.set(me, "aL", "a", bag.getClass(), bag);

            // Đang <= 5 ô trống: gọi kiểm tra định kỳ -> dừng không mở, chờ 60 phút
            cave.checkPeriodicChestOpening();
            long deadline = System.currentTimeMillis() + 2000;
            while (notices.stream().noneMatch(n -> n.contains("Chờ 60 phút sau")) && System.currentTimeMillis() < deadline) {
                Thread.sleep(30);
            }
            check(packets.stream().noneMatch(p -> p.command() == 11), "No chest opened while <= 5 free slots");
            check(notices.stream().anyMatch(n -> n.contains("Chờ 60 phút sau")), "Cooldown wait notice logged when <= 5 free slots");
            check(e.lastPeriodicCaveChestAttemptAt() > 0, "Attempt timestamp recorded to enforce 60-minute wait");

            // Giải phóng 1 ô (6 ô trống) NHƯNG chưa đủ 60 phút -> chưa mở ngay
            bag[24] = null;
            e.set(me, "aL", "a", bag.getClass(), bag);
            Thread.sleep(1050);
            cave.checkPeriodicChestOpening();
            Thread.sleep(250);
            check(packets.stream().noneMatch(p -> p.command() == 11), "Does not re-open before 60 minutes elapse");

            // Giả lập đã trôi qua 60 phút -> tự động mở rương tiếp
            e.setPeriodicCaveChestAttemptAt(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(60) - 1000L);
            Thread.sleep(1050);
            cave.checkPeriodicChestOpening();
            long openDeadline = System.currentTimeMillis() + 3000;
            while (packets.stream().noneMatch(p -> p.command() == 11) && System.currentTimeMillis() < openDeadline) {
                Thread.sleep(30);
            }
            check(packets.stream().anyMatch(p -> p.command() == 11), "Opens chest automatically once 60 minutes elapse and > 5 free slots");
        }
    }
}
