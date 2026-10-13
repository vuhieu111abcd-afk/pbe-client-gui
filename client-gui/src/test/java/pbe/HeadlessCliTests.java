package pbe;

import pbe.legacy.LegacyEngine;
import javax.microedition.lcdui.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class HeadlessCliTests {
    private static int checks;
    private static void check(boolean yes, String message) {
        checks++;
        if (!yes) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        testStatusOutput();
        testMenuAndFormPrinting();
        testCliInteraction();
        System.out.println("PASS · " + checks + " headless CLI assertions · status, menus, forms, options, commands");
    }

    private static void testStatusOutput() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            Path root = Files.createTempDirectory("pbe-cli-status-test");
            ProfileStore store = new ProfileStore(root);
            Profile p = new Profile(UUID.randomUUID(), "AccTest", "user1", "nj4.teamobi.com", 14444, "NinjaA", false, 3, 0);
            store.save(p);

            SessionManager manager = new SessionManager(root);
            AccountSession s = manager.add(p);

            HeadlessCli cli = new HeadlessCli(manager, store, root);
            // Select account and test status output
            var method = HeadlessCli.class.getDeclaredMethod("handleStatus", String.class);
            method.setAccessible(true);
            var selField = HeadlessCli.class.getDeclaredField("selected");
            selField.setAccessible(true);
            selField.set(cli, s);

            method.invoke(cli, "");
            String output = captured.toString(StandardCharsets.UTF_8);
            check(output.contains("TỔNG QUAN TÀI KHOẢN: AccTest"), "Status header displays profile label");
            check(output.contains("Username: user1"), "Status displays username");
            check(output.contains("nj4.teamobi.com:14444"), "Status displays host and port");
            check(output.contains("Trạng thái kết nối"), "Status displays connection state");

            manager.close();
            deleteRecursive(root);
        } finally {
            System.setOut(originalOut);
        }
    }

    private static void testMenuAndFormPrinting() throws Exception {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            // 1. Test Standard Menu Options printing
            LegacyEngine.Screen menuScreen = new LegacyEngine.Screen(
                1, "Menu chính",
                List.of(
                    new LegacyEngine.Option("Tự động", new Object()),
                    new LegacyEngine.Option("Tiện ích", new Object()),
                    new LegacyEngine.Option("Tàn sát", new Object())
                ),
                null, null, 0, ""
            );
            HeadlessCli.printScreen(menuScreen);
            String menuOut = captured.toString(StandardCharsets.UTF_8);
            check(menuOut.contains("MENU CLIENT: Menu chính"), "Menu title printed");
            check(menuOut.contains("[ 0] Tự động"), "Menu option 0 printed");
            check(menuOut.contains("[ 1] Tiện ích"), "Menu option 1 printed");
            check(menuOut.contains("[ 2] Tàn sát"), "Menu option 2 printed");

            // 2. Test Form printing
            captured.reset();
            Form form = new Form("Tự động — cài đặt nhân vật");
            ChoiceGroup flags = new ChoiceGroup("Tùy chọn", 2);
            flags.append("Dùng HP", null);
            flags.append("Dùng MP", null);
            flags.setSelectedIndex(0, true);
            flags.setSelectedIndex(1, false);
            form.append(flags);
            form.append(new TextField("HP dưới (%)", "50", 5, 2));
            form.addCommand(new Command("Lưu", 4, 0));
            form.addCommand(new Command("Quay lại", 2, 0));

            LegacyEngine.Screen formScreen = new LegacyEngine.Screen(2, form.title, List.of(), form, null, 0, "");
            HeadlessCli.printScreen(formScreen);
            String formOut = captured.toString(StandardCharsets.UTF_8);
            check(formOut.contains("FORM CÀI ĐẶT: Tự động — cài đặt nhân vật"), "Form title printed");
            check(formOut.contains("[c0 ] Dùng HP") && formOut.contains("[x BẬT]"), "ChoiceGroup item 0 checked");
            check(formOut.contains("[c1 ] Dùng MP") && formOut.contains("[  TẮT]"), "ChoiceGroup item 1 unchecked");
            check(formOut.contains("[t0 ] HP dưới (%)") && formOut.contains("50"), "TextField printed");
            check(formOut.contains("[cmd0] Lưu") && formOut.contains("[cmd1] Quay lại"), "Form commands printed");

            // 3. Test NPC Menu printing
            captured.reset();
            GameState state = new GameState();
            state.menu = List.of("Nói chuyện", "Cửa hàng", "Rương đồ");
            HeadlessCli.printNpcMenu(state.view());
            String npcOut = captured.toString(StandardCharsets.UTF_8);
            check(npcOut.contains("MENU NPC TỪ SERVER"), "NPC menu header printed");
            check(npcOut.contains("[ 0] Nói chuyện"), "NPC option 0 printed");
            check(npcOut.contains("[ 1] Cửa hàng"), "NPC option 1 printed");
            check(npcOut.contains("[ 2] Rương đồ"), "NPC option 2 printed");
        } finally {
            System.setOut(originalOut);
        }
    }

    private static void testCliInteraction() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-interact-test");
        try {
            ProfileStore store = new ProfileStore(root);
            SessionManager manager = new SessionManager(root);

            // Feed commands via simulated stdin
            String inputLines = String.join("\n",
                "\\add Bot1 testuser1 secret123",
                "\\add Bot2 testuser2 secret456",
                "0",
                "\\acc",
                "\\status",
                "\\help",
                "\\exit",
                ""
            );
            ByteArrayInputStream in = new ByteArrayInputStream(inputLines.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            System.setIn(in);
            PrintStream originalOut = System.out;
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));

            try {
                HeadlessCli cli = new HeadlessCli(manager, store, root);
                cli.run();

                String output = out.toString(StandardCharsets.UTF_8);
                check(output.contains("Bot1") && output.contains("Lưu cấu hình thành công"), "CLI \\add command succeeded");
                check(output.contains("Đã chuyển sang điều khiển: Bot1"), "Plain number 0 selects account 0 when offline");
                check(output.contains("Bot1") && output.contains("testuser1"), "CLI \\acc lists added profile");
                check(output.contains("[TỔNG QUAN TÀI KHOẢN: Bot1]"), "CLI \\status ran for selected profile");
                check(output.contains("DANH SÁCH LỆNH HEADLESS"), "CLI \\help displayed help text");
            } finally {
                System.setOut(originalOut);
                manager.close();
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void deleteRecursive(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
