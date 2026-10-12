package pbe;

import pbe.legacy.LegacyEngine;
import javax.microedition.lcdui.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Headless CLI Console for PBE Client Manager.
 * Designed for lightweight, VPS and multi-account automation without Swing GUI.
 */
public final class HeadlessCli {
    private final SessionManager manager;
    private final ProfileStore store;
    private final Path root;
    private final Map<UUID, char[]> secrets = new ConcurrentHashMap<>();
    private final BufferedReader reader;
    private final PrintStream out;
    private volatile AccountSession selected;
    private volatile boolean running = true;

    // Track revisions to automatically show menus as they change
    private volatile long lastScreenRevision = -1;
    private volatile long lastMenuRevision = -1;
    private volatile AccountSession.State lastState = null;
    private volatile String lastNotice = "";

    public HeadlessCli(SessionManager manager, ProfileStore store, Path root) {
        this.manager = manager;
        this.store = store;
        this.root = root;
        this.reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        this.out = System.out;
    }

    public static void start(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        boolean debug = Arrays.stream(args).anyMatch(a -> a.equals("debug") || a.equals("--debug"));
        Path root = Path.of(System.getProperty("pbe.data", Path.of(System.getProperty("user.home"), ".pbe-client").toString()));
        ProfileStore store = new ProfileStore(root);
        SessionManager manager = new SessionManager(root, debug);
        for (Profile p : store.load()) manager.add(p);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { manager.close(); } catch (Exception ignored) {}
        }));

        HeadlessCli cli = new HeadlessCli(manager, store, root);
        cli.run();
    }

    public void run() {
        printBanner();
        List<AccountSession> all = manager.all();
        if (!all.isEmpty()) {
            selected = all.get(0);
            out.printf("Tự động chọn tài khoản đầu tiên: %s%n", selected.profile().label());
        } else {
            out.println("Chưa có tài khoản nào. Dùng '\\add <tên> <user>' để thêm tài khoản.");
        }
        out.println("Gõ '\\help' để xem danh sách lệnh, '\\status' để xem tổng quan.");
        out.println();

        // Background monitor for asynchronous events, notices, and menu popups
        Thread watcher = new Thread(this::watchLoop, "pbe-cli-watcher");
        watcher.setDaemon(true);
        watcher.start();

        while (running) {
            try {
                String prompt = getPrompt();
                out.print(prompt);
                out.flush();

                String line = reader.readLine();
                if (line == null) {
                    // EOF reached
                    break;
                }
                line = line.strip();
                if (line.isEmpty()) continue;

                handleInput(line);
            } catch (IOException e) {
                out.printf("Lỗi đọc lệnh: %s%n", e.getMessage());
                break;
            } catch (Exception e) {
                out.printf("Lỗi: %s%n", e.getMessage());
            }
        }

        out.println("Đang tắt PBE Headless Client...");
        manager.close();
    }

    private String getPrompt() {
        if (selected == null) {
            return "[PBE: Chưa chọn]> ";
        }
        Profile p = selected.profile();
        AccountSession.State state = selected.state();
        return String.format("[PBE: %s (%s)]> ", p.label(), state.name());
    }

    private void printBanner() {
        out.println("================================================================================");
        out.println("       PBE CLIENT MANAGER — CHẾ ĐỘ HEADLESS CLI TỐI ƯU CHO VPS                 ");
        out.println("================================================================================");
        out.println(" Tiết kiệm tối đa RAM & CPU: Không tải giao diện đồ họa Swing.");
        out.println(" Hỗ trợ quản lý nhiều tài khoản, tự động xổ menu và tùy chọn khi dùng lệnh.");
        out.println("================================================================================");
    }

    private void watchLoop() {
        while (running) {
            try {
                Thread.sleep(300);
                AccountSession current = selected;
                if (current == null) continue;

                AccountSession.Snapshot snap = current.snapshot();
                // Check state change
                if (snap.state() != lastState) {
                    AccountSession.State old = lastState;
                    lastState = snap.state();
                    if (old != null) {
                        out.printf("%n[THÔNG BÁO] %s đổi trạng thái: %s (%s)%n%s",
                            snap.profile().label(), snap.state().label, snap.status(), getPrompt());
                        out.flush();
                        if (snap.state() == AccountSession.State.CHARACTERS) {
                            printCharacterSelection(snap);
                            out.print(getPrompt());
                            out.flush();
                        }
                    }
                }

                // Check server notice
                if (!snap.game().notice().isEmpty() && !snap.game().notice().equals(lastNotice)) {
                    lastNotice = snap.game().notice();
                    out.printf("%n[SERVER NOTICE] %s%n%s", lastNotice, getPrompt());
                    out.flush();
                }

                // Check server NPC menu popup
                if (snap.game().menuRevision() != lastMenuRevision) {
                    lastMenuRevision = snap.game().menuRevision();
                    if (!snap.game().menu().isEmpty()) {
                        out.println();
                        printNpcMenu(snap.game());
                        out.print(getPrompt());
                        out.flush();
                    }
                }

                // Check legacy engine screen / menu popup
                LegacyEngine engine = current.legacy();
                if (engine != null && engine.ready()) {
                    LegacyEngine.Screen s = engine.screen();
                    if (s != null && s.revision() != lastScreenRevision) {
                        lastScreenRevision = s.revision();
                        if (hasDisplayableContent(s)) {
                            out.println();
                            printScreen(s);
                            out.print(getPrompt());
                            out.flush();
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {}
        }
    }

    private boolean hasDisplayableContent(LegacyEngine.Screen s) {
        if (s == null) return false;
        if (s.form() != null) return true;
        if (s.inputOwner() != null) return true;
        return !s.options().isEmpty();
    }

    private void handleInput(String raw) {
        String input = raw.strip();
        if (input.startsWith("\\") || input.startsWith("/")) {
            input = input.substring(1).strip();
        }

        String[] parts = input.split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String args = parts.length > 1 ? parts[1].strip() : "";

        // Check if user entered a direct number for choosing active menu option
        if (raw.matches("^\\d+$")) {
            handleChoose(raw);
            return;
        }

        switch (cmd) {
            case "help", "h", "?" -> handleHelp();
            case "status", "stat", "st" -> handleStatus(args);
            case "acc", "accounts", "list", "ls" -> handleAccountsList();
            case "select", "use", "sel" -> handleSelectAccount(args);
            case "add" -> handleAddAccount(args);
            case "del", "delete", "remove" -> handleDeleteAccount(args);
            case "login" -> handleLogin(args);
            case "logout", "disconnect", "disc" -> handleLogout(args);
            case "char", "character" -> handleSelectCharacter(args);
            case "menu" -> handleOpenRootMenu();
            case "nst" -> handleOpenNstMenu();
            case "tasks", "task", "auto" -> handleOpenTaskMenu();
            case "choose", "ch", "opt" -> handleChoose(args);
            case "form" -> handleShowForm();
            case "set" -> handleSetFormField(args);
            case "toggle", "tog" -> handleToggleFormField(args);
            case "submit" -> handleSubmitForm(args);
            case "save" -> handleSaveForm();
            case "cancel", "back" -> handleCancelForm();
            case "npc" -> handleNpc(args);
            case "bag", "inv", "inventory" -> handleBag();
            case "useitem", "item" -> handleUseItem(args);
            case "skills", "skill" -> handleSkills();
            case "zone", "khu" -> handleZone(args);
            case "chat" -> handleChat(args);
            case "cmd" -> handleGameCommand(args);
            case "exit", "quit", "q" -> {
                running = false;
                out.println("Thoát chương trình...");
            }
            default -> {
                // Check if it's a known original game command (ts, p, hd, cd, ky, etc.)
                if (isGameCommand(cmd)) {
                    handleGameCommand(raw);
                } else {
                    out.printf("Lệnh không rõ: '%s'. Gõ '\\help' để xem danh sách lệnh.%n", raw);
                }
            }
        }
    }

    private boolean isGameCommand(String cmd) {
        Set<String> prefixes = Set.of(
            "ts", "tsn", "tsx", "tsnx", "p", "e", "hd", "cd", "ky",
            "as10", "as20", "a20k", "a20t", "a20u", "a20c", "a20d", "a20q",
            "nv49", "nv53", "nv55", "gm", "k", "nm", "npc", "layall", "catall",
            "lay", "cat", "autopk", "att", "anv", "boss", "aboss", "ask",
            "akn3", "hlct", "adan", "cs", "ln", "ktko", "akn", "f", "bux",
            "s", "pt", "gd", "nhan", "ltd", "locdo", "hsl", "ak", "dck",
            "ta", "kts", "ait", "dcvt", "avt", "dvt", "x", "pkam", "a",
            "atpk", "atn", "atb", "v", "t", "cn", "sn", "cy", "clv",
            "b", "n", "c", "d", "u", "l", "r", "fz", "bang", "fs",
            "bangs", "fb", "bangb", "pbang", "g", "die", "hs", "hr",
            "oz", "kj", "sz", "tn", "lc", "ck", "eg", "os", "mnvp"
        );
        for (String p : prefixes) {
            if (cmd.startsWith(p)) return true;
        }
        return false;
    }

    // =========================================================================
    // COMMAND HANDLERS
    // =========================================================================

    private void handleHelp() {
        out.println("""
            ============================= DANH SÁCH LỆNH HEADLESS =============================
            LỆNH QUẢN LÝ TÀI KHOẢN:
              \\acc                    : Xem danh sách tất cả tài khoản và trạng thái tóm tắt.
              \\select <tên/số>        : Chọn tài khoản để điều khiển (ví dụ: \\select 0 hoặc \\select Acc1).
              \\add <tên> <user> [pass]: Thêm hồ sơ tài khoản mới.
              \\del <tên/số>           : Xóa hồ sơ tài khoản.
              \\login [tên/all]        : Đăng nhập tài khoản đang chọn (hoặc tất cả).
              \\logout [tên/all]       : Ngắt kết nối tài khoản đang chọn (hoặc tất cả).
              \\char <tên_nhân_vật>    : Chọn nhân vật để vào game (khi ở bước CHARACTERS).

            LỆNH XEM THÔNG TIN & TRẠNG THÁI:
              \\status [tên/số]        : Xem chi tiết: Tên NV, HP, MP, Map, Khu, Tọa độ, Tiền, Auto...
              \\bag                    : Xem danh sách vật phẩm trong túi đồ.
              \\use <số_ô_slot>        : Dùng vật phẩm trong túi đồ.
              \\skills                 : Xem danh sách kỹ năng hiện có.
              \\zone [số_khu]          : Xem danh sách khu hoặc đổi sang khu chỉ định.
              \\chat <kênh> <nội dung> : Gửi chat (map, pm <người>, world, group, clan).

            LỆNH MENU & FORM (TỰ ĐỘNG XỔ OPTION):
              \\menu                   : Mở Menu chính client (A.a).
              \\nst                    : Mở Menu NST (A.h).
              \\tasks                  : Mở Menu nhiệm vụ Auto 10 / 20.
              \\npc [id]               : Mở menu của NPC trong bản đồ.
              \\choose <số> [input]    : Chọn option trong menu (hoặc gõ thẳng số 0, 1, 2...).
              \\form                   : Xem lại Form đang mở.
              \\set <c0/t0> <giá trị>  : Chỉnh sửa trường trong form (vd: \\set c0 on, \\set t0 50).
              \\toggle <c0/c1>         : Đảo bật/tắt tùy chọn boolean trong form.
              \\save                   : Bấm nút Lưu của form.
              \\cancel                 : Bấm nút Quay lại / Hủy của form.
              \\submit <cmd0/Lưu>      : Thực hiện lệnh bất kỳ của form.

            LỆNH GAME GỐC (PBE72_X1 - GÕ TRỰC TIẾP HOẶC DÙNG \\cmd <lệnh>):
              ts, tsn, tsx             : Tàn sát quái (ts: thường, tsn: né boss, tsx: quái tinh anh).
              p hoặc e                 : Tắt auto / dừng mọi tác vụ.
              hd, cd, ky               : Mở form cài đặt Hang động, PK người, Kích yên.
              as10, as20, a20k...      : Auto nhiệm vụ danh vọng / hằng ngày.
              gm <id_map>, k <id_khu>  : Chuyển bản đồ, chuyển khu tự động.
              layall, catall           : Lấy hết / Cất hết đồ vào rương.
            ==================================================================================
            """);
    }

    private void handleStatus(String arg) {
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Chưa chọn tài khoản. Dùng '\\acc' xem danh sách và '\\select <tên/số>' để chọn.");
            return;
        }

        AccountSession.Snapshot snap = target.snapshot();
        Profile p = snap.profile();
        GameState.View g = snap.game();
        LegacyEngine engine = target.legacy();

        out.println("================================================================================");
        out.printf(" [TỔNG QUAN TÀI KHOẢN: %s]%n", p.label());
        out.printf(" Username: %-16s | Server: %s:%d (ID: %d) | Phiên: #%d%n",
            p.username(), p.host(), p.port(), p.serverId(), snap.generation());
        out.printf(" Trạng thái kết nối : %s (%s)%n", snap.state().label, snap.status());
        out.println("--------------------------------------------------------------------------------");

        if (g.characterReady()) {
            out.printf(" Nhân vật    : %-16s | Cấp độ: Lv %-3d | Phái: %s%n",
                g.name(), getCharacterLevel(g), getCharacterSchool(g));
            out.printf(" Gia tộc     : %-16s | Kinh nghiệm: %,d%n",
                g.clan().isEmpty() ? "Không có" : g.clan(), g.exp());
            out.printf(" Vị trí      : Map: %s (Khu: %d) | Tọa độ: (X: %d, Y: %d)%n",
                g.map().isEmpty() ? "Chưa xác định" : g.map(), g.zone(), g.x(), g.y());
            out.printf(" Sinh lực    : HP: %,d / %,d (%d%%) | MP: %,d / %,d (%d%%)%n",
                g.hp(), g.maxHp(), percent(g.hp(), g.maxHp()),
                g.mp(), g.maxMp(), percent(g.mp(), g.maxMp()));
            out.printf(" Tiền tệ     : Xu: %,d  |  Yên: %,d  |  Lượng: %,d%n",
                g.coin(), g.yen(), g.gold());
            out.printf(" Túi đồ      : %d món (%s) | Kỹ năng: %d chiêu%n",
                g.bag().size(), g.inventoryReady() ? "Đã tải" : "Chưa sẵn sàng", g.skills().size());
        } else {
            out.println(" Chưa vào nhân vật.");
        }

        String activity = (engine != null && engine.ready()) ? engine.activity() : "Chưa có tác vụ";
        out.printf(" Tác vụ Auto : %s%n", activity);

        if (!g.notice().isEmpty()) {
            out.printf(" Thông báo sv: %s%n", g.notice());
        }
        out.println("================================================================================");

        // If in character selection state, list characters
        if (snap.state() == AccountSession.State.CHARACTERS) {
            printCharacterSelection(snap);
        }

        // If NPC menu is open, show it
        if (!g.menu().isEmpty()) {
            printNpcMenu(g);
        }

        // If client menu or form is open, show it
        if (engine != null && engine.ready()) {
            LegacyEngine.Screen s = engine.screen();
            if (hasDisplayableContent(s)) {
                printScreen(s);
            }
        }
    }

    private void printCharacterSelection(AccountSession.Snapshot snap) {
        List<GameState.CharacterInfo> chars = snap.game().characters();
        out.println("--- DANH SÁCH NHÂN VẬT SẴN CÓ ---");
        if (chars.isEmpty()) {
            out.println(" (Đang tải danh sách nhân vật từ server...)");
        } else {
            for (int i = 0; i < chars.size(); i++) {
                GameState.CharacterInfo c = chars.get(i);
                out.printf("  [%d] %-15s (Lv %-2d · Phái: %s)%n", i, c.name(), c.level(), c.school());
            }
            out.println("👉 Gõ: '\\char <tên_nhân_vật>' để vào game.");
        }
        out.println("---------------------------------");
    }

    private int percent(int current, int max) {
        if (max <= 0) return 0;
        return (int) Math.min(100, Math.max(0, ((long) current * 100) / max));
    }

    private int getCharacterLevel(GameState.View g) {
        return g.characters().stream().filter(c -> c.name().equals(g.name())).map(GameState.CharacterInfo::level).findFirst().orElse(0);
    }

    private String getCharacterSchool(GameState.View g) {
        return g.characters().stream().filter(c -> c.name().equals(g.name())).map(GameState.CharacterInfo::school).findFirst().orElse("Chưa rõ");
    }

    private void handleAccountsList() {
        List<AccountSession> list = manager.all();
        if (list.isEmpty()) {
            out.println("Chưa có tài khoản nào. Dùng '\\add <tên> <username>' để thêm.");
            return;
        }

        out.println("STT | TÊN HỒ SƠ        | USERNAME         | TRẠNG THÁI    | NHÂN VẬT         | HP/MP         | MAP (KHU)");
        out.println("----+------------------+------------------+---------------+------------------+---------------+------------");
        for (int i = 0; i < list.size(); i++) {
            AccountSession s = list.get(i);
            AccountSession.Snapshot snap = s.snapshot();
            GameState.View g = snap.game();
            String isCurrent = (s == selected) ? "*" : " ";
            String hpmp = g.characterReady() ? (g.hp() + "/" + g.mp()) : "—";
            String place = g.map().isEmpty() ? "—" : (g.map() + " (" + g.zone() + ")");

            out.printf("%s%2d | %-16s | %-16s | %-13s | %-16s | %-13s | %s%n",
                isCurrent, i,
                snap.profile().label(),
                snap.profile().username(),
                snap.state().name(),
                g.characterReady() ? g.name() : "—",
                hpmp,
                place);
        }
        out.println("(*: Tài khoản đang chọn điều khiển)");
    }

    private void handleSelectAccount(String arg) {
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Không tìm thấy tài khoản. Gõ '\\acc' để xem danh sách.");
            return;
        }
        selected = target;
        lastScreenRevision = -1;
        lastMenuRevision = -1;
        lastState = selected.state();
        out.printf("Đã chọn điều khiển: %s (%s)%n", target.profile().label(), target.profile().username());
    }

    private AccountSession resolveSession(String arg) {
        if (arg == null || arg.isBlank()) return selected;
        List<AccountSession> all = manager.all();
        // Check if numeric index
        try {
            int idx = Integer.parseInt(arg.trim());
            if (idx >= 0 && idx < all.size()) return all.get(idx);
        } catch (NumberFormatException ignored) {}

        // Match by label or username or ID
        for (AccountSession s : all) {
            if (s.profile().label().equalsIgnoreCase(arg) ||
                s.profile().username().equalsIgnoreCase(arg) ||
                s.profile().id().toString().equalsIgnoreCase(arg)) {
                return s;
            }
        }
        return null;
    }

    private void handleAddAccount(String args) {
        if (args.isBlank()) {
            out.println("Cú pháp: \\add <tên_hồ_sơ> <username> [password] [host] [port]");
            return;
        }
        String[] parts = args.split("\\s+");
        if (parts.length < 2) {
            out.println("Cần ít nhất tên hồ sơ và username. Cú pháp: \\add <tên> <username>");
            return;
        }
        String label = parts[0];
        String username = parts[1];
        char[] pass = parts.length > 2 && !parts[2].isBlank() ? parts[2].toCharArray() : new char[0];
        String host = parts.length > 3 ? parts[3] : "nj4.teamobi.com";
        int port = 14444;
        if (parts.length > 4) {
            try { port = Integer.parseInt(parts[4]); } catch (Exception ignored) {}
        }

        Profile p = new Profile(UUID.randomUUID(), label, username, host, port, "", false, 3, 0);
        try {
            store.save(p);
            AccountSession s = manager.add(p);
            if (pass.length > 0) secrets.put(p.id(), pass);
            if (selected == null) selected = s;
            out.printf("Đã thêm tài khoản '%s' (%s). Lưu cấu hình thành công.%n", label, username);
        } catch (Exception e) {
            out.printf("Lỗi thêm tài khoản: %s%n", e.getMessage());
        }
    }

    private void handleDeleteAccount(String arg) {
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Không tìm thấy tài khoản cần xóa.");
            return;
        }
        UUID id = target.profile().id();
        try {
            manager.remove(id);
            store.delete(id);
            secrets.remove(id);
            if (selected == target) {
                List<AccountSession> remain = manager.all();
                selected = remain.isEmpty() ? null : remain.get(0);
            }
            out.printf("Đã xóa tài khoản '%s'.%n", target.profile().label());
        } catch (Exception e) {
            out.printf("Lỗi xóa tài khoản: %s%n", e.getMessage());
        }
    }

    private void handleLogin(String arg) {
        if ("all".equalsIgnoreCase(arg.trim())) {
            for (AccountSession s : manager.all()) {
                if (!s.active()) loginSingle(s);
            }
            return;
        }
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Chưa chọn tài khoản để đăng nhập.");
            return;
        }
        loginSingle(target);
    }

    private void loginSingle(AccountSession s) {
        if (s.active()) {
            out.printf("Tài khoản '%s' đang hoạt động (%s).%n", s.profile().label(), s.state().label);
            return;
        }
        char[] pass = secrets.get(s.profile().id());
        if (pass == null || pass.length == 0) {
            Console console = System.console();
            if (console != null) {
                pass = console.readPassword("Nhập mật khẩu cho %s (%s): ", s.profile().label(), s.profile().username());
            } else {
                out.printf("Nhập mật khẩu cho %s (%s): ", s.profile().label(), s.profile().username());
                try {
                    String line = reader.readLine();
                    pass = line != null ? line.toCharArray() : new char[0];
                } catch (IOException e) {
                    pass = new char[0];
                }
            }
            if (pass == null || pass.length == 0) {
                out.println("Hủy đăng nhập do chưa nhập mật khẩu.");
                return;
            }
            secrets.put(s.profile().id(), pass);
        }
        try {
            manager.connect(s, pass);
            out.printf("Đã bắt đầu kết nối '%s'...%n", s.profile().label());
        } catch (Exception e) {
            out.printf("Lỗi đăng nhập: %s%n", e.getMessage());
        }
    }

    private void handleLogout(String arg) {
        if ("all".equalsIgnoreCase(arg.trim())) {
            for (AccountSession s : manager.all()) s.disconnect();
            out.println("Đã ngắt kết nối toàn bộ tài khoản.");
            return;
        }
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        target.disconnect();
        out.printf("Đã ngắt kết nối '%s'.%n", target.profile().label());
    }

    private void handleSelectCharacter(String name) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        AccountSession.Snapshot snap = selected.snapshot();
        if (snap.state() != AccountSession.State.CHARACTERS) {
            out.printf("Tài khoản đang ở trạng thái '%s', không phải màn chọn nhân vật.%n", snap.state().label);
            return;
        }
        List<GameState.CharacterInfo> chars = snap.game().characters();
        if (name.isBlank()) {
            printCharacterSelection(snap);
            return;
        }
        // Allow selecting by index or by name
        String targetName = name;
        try {
            int idx = Integer.parseInt(name.trim());
            if (idx >= 0 && idx < chars.size()) {
                targetName = chars.get(idx).name();
            }
        } catch (NumberFormatException ignored) {}

        try {
            selected.selectCharacter(snap.generation(), targetName);
            out.printf("Đang vào nhân vật: %s...%n", targetName);
        } catch (Exception e) {
            out.printf("Lỗi chọn nhân vật: %s%n", e.getMessage());
        }
    }

    // =========================================================================
    // MENU & FORM DISPLAY AND INTERACTION
    // =========================================================================

    private void handleOpenRootMenu() {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        out.println("Đang mở Menu chính client...");
        engine.rootMenu().whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Lỗi mở Menu chính: %s%n", err.getMessage());
            } else {
                pauseBriefly(250);
                printScreen(engine.screen());
            }
        });
    }

    private void handleOpenNstMenu() {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        out.println("Đang mở Menu NST...");
        engine.nstMenu().whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Lỗi mở Menu NST: %s%n", err.getMessage());
            } else {
                pauseBriefly(250);
                printScreen(engine.screen());
            }
        });
    }

    private void handleOpenTaskMenu() {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        out.println("Đang mở Menu Auto 10 / 20...");
        engine.taskMenu().whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Lỗi mở Menu Auto: %s%n", err.getMessage());
            } else {
                pauseBriefly(250);
                printScreen(engine.screen());
            }
        });
    }

    private void handleChoose(String arg) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }

        AccountSession.Snapshot snap = selected.snapshot();
        GameState.View g = snap.game();

        // Check if server NPC menu is active
        if (!g.menu().isEmpty()) {
            try {
                int index = Integer.parseInt(arg.trim().split("\\s+")[0]);
                if (index < 0 || index >= g.menu().size()) {
                    out.printf("Chỉ số không hợp lệ. Vui lòng chọn trong khoảng [0..%d].%n", g.menu().size() - 1);
                    return;
                }
                out.printf("Đã chọn mục NPC [%d]: %s%n", index, g.menu().get(index));
                selected.chooseMenu(snap.generation(), g.menuRevision(), index);
                return;
            } catch (NumberFormatException e) {
                out.println("Cú pháp: \\choose <số_thứ_tự>");
                return;
            } catch (Exception e) {
                out.printf("Lỗi chọn menu NPC: %s%n", e.getMessage());
                return;
            }
        }

        // Check legacy client menu / options
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;

        LegacyEngine.Screen s = engine.screen();
        if (s == null || (s.options().isEmpty() && s.inputOwner() == null)) {
            out.println("Hiện không có menu hay tùy chọn nào đang mở.");
            return;
        }

        String[] parts = arg.trim().split("\\s+", 2);
        int index;
        String text = parts.length > 1 ? parts[1] : "";
        try {
            index = Integer.parseInt(parts[0]);
        } catch (NumberFormatException e) {
            out.println("Cú pháp: \\choose <số_thứ_tự> [chuỗi_nhập_nếu_cần]");
            return;
        }

        if (index < 0 || index >= s.options().size()) {
            out.printf("Chỉ số ngoài phạm vi [0..%d].%n", s.options().size() - 1);
            return;
        }

        String label = s.options().get(index).label();
        out.printf("Đang thực hiện tùy chọn [%d]: %s...%n", index, label);

        engine.choose(s.revision(), index, text).whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Không thực hiện được: %s%n", err.getMessage());
            } else {
                pauseBriefly(250);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != s.revision() && hasDisplayableContent(next)) {
                    printScreen(next);
                } else {
                    out.println("Đã thực hiện xong tùy chọn.");
                }
            }
        });
    }

    private void handleShowForm() {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        LegacyEngine.Screen s = engine.screen();
        if (s == null || s.form() == null) {
            out.println("Không có Form nào đang mở.");
            return;
        }
        printScreen(s);
    }

    private void handleSetFormField(String args) {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        LegacyEngine.Screen s = engine.screen();
        if (s == null || !(s.form() instanceof Form f)) {
            out.println("Không có Form nào đang mở để chỉnh sửa.");
            return;
        }

        String[] parts = args.trim().split("\\s+", 2);
        if (parts.length < 2) {
            out.println("Cú pháp: \\set <mã_trường> <giá_trị> (Ví dụ: \\set c0 on, \\set t0 50)");
            return;
        }
        String fieldCode = parts[0].toLowerCase(Locale.ROOT);
        String value = parts[1];

        try {
            if (fieldCode.startsWith("c")) {
                int cIdx = Integer.parseInt(fieldCode.substring(1));
                ChoiceGroup cg = findChoiceGroup(f);
                if (cg == null || cIdx < 0 || cIdx >= cg.values.size()) {
                    out.println("Không tìm thấy tùy chọn ChoiceGroup với mã này.");
                    return;
                }
                boolean enable = parseBoolean(value);
                cg.setSelectedIndex(cIdx, enable);
                out.printf("Đã đặt [%s] %s -> %s%n", fieldCode, cg.values.get(cIdx), enable ? "BẬT" : "TẮT");
            } else if (fieldCode.startsWith("t")) {
                int tIdx = Integer.parseInt(fieldCode.substring(1));
                TextField tf = findTextField(f, tIdx);
                if (tf == null) {
                    out.println("Không tìm thấy ô nhập TextField với mã này.");
                    return;
                }
                tf.setString(value);
                out.printf("Đã đặt [%s] %s -> '%s'%n", fieldCode, tf.label, value);
            } else {
                out.println("Mã trường không hợp lệ. Dùng 'c0', 'c1'... cho tùy chọn hoặc 't0', 't1'... cho ô nhập.");
            }
        } catch (Exception e) {
            out.printf("Lỗi cài đặt giá trị: %s%n", e.getMessage());
        }
    }

    private void handleToggleFormField(String args) {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        LegacyEngine.Screen s = engine.screen();
        if (s == null || !(s.form() instanceof Form f)) {
            out.println("Không có Form nào đang mở.");
            return;
        }
        String fieldCode = args.trim().toLowerCase(Locale.ROOT);
        if (!fieldCode.startsWith("c")) {
            out.println("Cú pháp: \\toggle <c0/c1/...>");
            return;
        }
        try {
            int cIdx = Integer.parseInt(fieldCode.substring(1));
            ChoiceGroup cg = findChoiceGroup(f);
            if (cg == null || cIdx < 0 || cIdx >= cg.values.size()) {
                out.println("Không tìm thấy tùy chọn ChoiceGroup với mã này.");
                return;
            }
            boolean current = cg.isSelected(cIdx);
            cg.setSelectedIndex(cIdx, !current);
            out.printf("Đã đảo [%s] %s -> %s%n", fieldCode, cg.values.get(cIdx), !current ? "BẬT" : "TẮT");
        } catch (Exception e) {
            out.printf("Lỗi toggle: %s%n", e.getMessage());
        }
    }

    private void handleSaveForm() {
        handleSubmitForm("save");
    }

    private void handleCancelForm() {
        handleSubmitForm("cancel");
    }

    private void handleSubmitForm(String cmdName) {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        LegacyEngine.Screen s = engine.screen();
        if (s == null || s.form() == null) {
            out.println("Không có Form nào đang mở để gửi.");
            return;
        }
        Displayable d = (Displayable) s.form();
        if (d.commands.isEmpty()) {
            out.println("Form này không có lệnh nào.");
            return;
        }

        Command targetCmd = null;
        String query = cmdName.trim().toLowerCase(Locale.ROOT);

        // If command index like cmd0, cmd1
        if (query.startsWith("cmd")) {
            try {
                int idx = Integer.parseInt(query.substring(3));
                if (idx >= 0 && idx < d.commands.size()) targetCmd = d.commands.get(idx);
            } catch (Exception ignored) {}
        }

        if (targetCmd == null) {
            if (query.equals("save") || query.equals("lưu") || query.equals("ok")) {
                targetCmd = d.commands.stream()
                    .filter(c -> c.label.equalsIgnoreCase("Lưu") || c.label.equalsIgnoreCase("OK"))
                    .findFirst().orElse(d.commands.get(0));
            } else if (query.equals("cancel") || query.equals("quay lại") || query.equals("hủy")) {
                targetCmd = d.commands.stream()
                    .filter(c -> c.label.contains("Quay lại") || c.label.contains("Hủy"))
                    .findFirst().orElse(d.commands.get(d.commands.size() - 1));
            } else {
                for (Command c : d.commands) {
                    if (c.label.equalsIgnoreCase(query)) { targetCmd = c; break; }
                }
            }
        }

        if (targetCmd == null) {
            out.printf("Không nhận diện được lệnh '%s'. Danh sách lệnh có sẵn trong form:%n", cmdName);
            for (int i = 0; i < d.commands.size(); i++) {
                out.printf("  [cmd%d] %s%n", i, d.commands.get(i).label);
            }
            return;
        }

        out.printf("Đang thực hiện lệnh form [%s]...%n", targetCmd.label);
        Command finalCmd = targetCmd;
        engine.formAction(s.revision(), d, finalCmd, () -> {}).whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Lỗi thực hiện lệnh form: %s%n", err.getMessage());
            } else {
                pauseBriefly(250);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != s.revision() && hasDisplayableContent(next)) {
                    printScreen(next);
                } else {
                    out.println("Đã xử lý xong form.");
                }
            }
        });
    }

    private void handleGameCommand(String text) {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        if (text.isBlank()) {
            out.println("Lệnh rỗng.");
            return;
        }

        out.printf("Gửi lệnh client: '%s'...%n", text);
        long oldRev = engine.screen() != null ? engine.screen().revision() : -1;

        engine.command(text).whenComplete((v, err) -> {
            if (err != null) {
                out.printf("Không thực hiện được lệnh '%s': %s%n", text, err.getMessage());
            } else {
                out.printf("Lệnh '%s' đã được xử lý thành công.%n", text);
                pauseBriefly(300);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != oldRev && hasDisplayableContent(next)) {
                    // Automatically pop up menu / form if command opened one!
                    printScreen(next);
                }
            }
        });
    }

    private void handleNpc(String arg) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        AccountSession.Snapshot snap = selected.snapshot();
        GameState.View g = snap.game();

        if (arg.isBlank()) {
            // List NPCs in map
            List<GameState.Entity> npcs = g.entities().stream().filter(e -> e.kind().equals("NPC")).toList();
            out.printf("--- DANH SÁCH NPC TRONG BẢN ĐỒ (%s) ---%n", g.map());
            if (npcs.isEmpty()) {
                out.println(" Không tìm thấy NPC nào trong tầm nhìn của bản đồ.");
            } else {
                for (GameState.Entity npc : npcs) {
                    out.printf("  [ID: %2d] %-20s | Tọa độ: (%d, %d)%n", npc.id(), npc.name(), npc.x(), npc.y());
                }
                out.println("👉 Dùng '\\npc <id>' để tương tác mở menu NPC.");
            }
            return;
        }

        try {
            int npcId = Integer.parseInt(arg.trim());
            out.printf("Đang mở menu NPC #%d...%n", npcId);
            selected.openNpc(snap.generation(), npcId);
            // Resulting menu will be printed automatically by watcher!
        } catch (NumberFormatException e) {
            out.println("Cú pháp: \\npc [id_npc]");
        } catch (Exception e) {
            out.printf("Lỗi mở NPC: %s%n", e.getMessage());
        }
    }

    private void handleBag() {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        GameState.View g = selected.snapshot().game();
        if (!g.inventoryReady()) {
            out.println("Túi đồ chưa được tải xong hoặc đang bị khóa.");
            return;
        }

        List<GameState.Item> items = g.bag();
        out.printf("--- TÚI ĐỒ NHÂN VẬT (%d vật phẩm) ---%n", items.size());
        out.println("SLOT | TÊN VẬT PHẨM                   | SỐ LƯỢNG | KHÓA  | CẤP | ID");
        out.println("-----+--------------------------------+----------+-------+-----+------");
        for (GameState.Item item : items) {
            out.printf("%4d | %-30s | %8d | %-5s | +%-2d | %d%n",
                item.slot(), item.name(), item.quantity(),
                item.locked() ? "Có" : "Không", item.upgrade(), item.id());
        }
        out.println("👉 Dùng '\\use <slot>' để sử dụng vật phẩm.");
    }

    private void handleUseItem(String arg) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        if (arg.isBlank()) {
            out.println("Cú pháp: \\use <số_ô_slot>");
            return;
        }
        try {
            int slot = Integer.parseInt(arg.trim());
            AccountSession.Snapshot snap = selected.snapshot();
            selected.useItem(snap.generation(), snap.game().inventoryRevision(), slot);
            out.printf("Đã gửi yêu cầu dùng vật phẩm ở ô slot %d.%n", slot);
        } catch (NumberFormatException e) {
            out.println("Slot phải là số nguyên.");
        } catch (Exception e) {
            out.printf("Lỗi dùng vật phẩm: %s%n", e.getMessage());
        }
    }

    private void handleSkills() {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        GameState.View g = selected.snapshot().game();
        List<GameState.Skill> skills = g.skills();
        out.printf("--- DANH SÁCH KỸ NĂNG (%d chiêu) ---%n", skills.size());
        out.println("ID   | TÊN KỸ NĂNG                    | ĐIỂM | MANA | COOLDOWN (ms)");
        out.println("-----+--------------------------------+------+------+---------------");
        for (GameState.Skill s : skills) {
            out.printf("%4d | %-30s | %4d | %4d | %d%n",
                s.id(), s.name(), s.point(), s.mana(), s.cooldown());
        }
    }

    private void handleZone(String arg) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        if (arg.isBlank()) {
            GameState.View g = selected.snapshot().game();
            out.printf("Khu hiện tại: %d trong bản đồ '%s'.%n", g.zone(), g.map());
            out.println("Danh sách các khu:");
            for (GameState.Zone z : g.zones()) {
                out.printf("  Khu %2d: %2d người chơi%n", z.id(), z.players());
            }
            out.println("👉 Dùng '\\zone <số_khu>' để đổi khu.");
            return;
        }
        try {
            int zone = Integer.parseInt(arg.trim());
            handleGameCommand("k" + zone);
        } catch (NumberFormatException e) {
            out.println("Số khu phải là số nguyên.");
        }
    }

    private void handleChat(String args) {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        String[] parts = args.trim().split("\\s+", 3);
        if (parts.length < 2) {
            out.println("Cú pháp: \\chat <kênh> [người_nhận] <nội dung>");
            out.println("Các kênh: map, world (thế giới), group (nhóm), clan (gia tộc), pm <tên> <nội dung>");
            return;
        }
        String ch = parts[0].toLowerCase(Locale.ROOT);
        int channelCode;
        String recipient = "";
        String text;

        if (ch.equals("pm") || ch.equals("riêng")) {
            if (parts.length < 3) {
                out.println("Chat riêng cần người nhận: \\chat pm <tên_người_nhận> <nội dung>");
                return;
            }
            channelCode = -22;
            recipient = parts[1];
            text = parts[2];
        } else {
            text = args.substring(parts[0].length()).strip();
            channelCode = switch (ch) {
                case "map" -> -23;
                case "world", "tg" -> -21;
                case "group", "nhom", "pt" -> -20;
                case "clan", "bang" -> -19;
                default -> -23;
            };
        }

        try {
            AccountSession.Snapshot snap = selected.snapshot();
            selected.chat(snap.generation(), channelCode, recipient, text);
            out.println("Đã gửi tin nhắn chat vào hàng đợi.");
        } catch (Exception e) {
            out.printf("Lỗi gửi chat: %s%n", e.getMessage());
        }
    }

    // =========================================================================
    // MENU & FORM PRINTING HELPERS
    // =========================================================================

    public static void printScreen(LegacyEngine.Screen s) {
        if (s == null) return;

        if (s.form() instanceof Form f) {
            printForm(s, f);
            return;
        } else if (s.form() instanceof TextBox tb) {
            printTextBox(s, tb);
            return;
        }

        if (s.inputOwner() != null) {
            System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
            System.out.printf("║ NHẬP DỮ LIỆU: %-62s ║%n", s.title());
            System.out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
            System.out.printf("║ Giá trị hiện tại: %-58s ║%n", s.value());
            System.out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
            System.out.println("👉 Nhập giá trị mới: '\\choose 0 <giá_trị>' (hoặc gõ luôn giá trị mới).");
            return;
        }

        if (!s.options().isEmpty()) {
            System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
            System.out.printf("║ MENU CLIENT: %-63s ║%n", s.title());
            System.out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
            List<LegacyEngine.Option> list = s.options();
            for (int i = 0; i < list.size(); i++) {
                System.out.printf("║  [%2d] %-70s ║%n", i, list.get(i).label());
            }
            System.out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
            System.out.printf("👉 Gõ số thứ tự [0..%d] (hoặc '\\choose <số>') để chọn.%n", list.size() - 1);
        }
    }

    private static void printForm(LegacyEngine.Screen s, Form f) {
        System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        System.out.printf("║ FORM CÀI ĐẶT: %-62s ║%n", f.title);
        System.out.println("╠══════════════════════════════════════════════════════════════════════════════╣");

        int textCount = 0;
        ChoiceGroup choiceGroup = null;

        for (Object item : f.items) {
            if (item instanceof ChoiceGroup cg) {
                choiceGroup = cg;
                System.out.printf("║ --- %-72s ║%n", cg.label);
                for (int i = 0; i < cg.values.size(); i++) {
                    boolean sel = cg.isSelected(i);
                    System.out.printf("║   [c%-2d] %-48s : [%s] ║%n",
                        i, cg.values.get(i), sel ? "x BẬT" : "  TẮT");
                }
            } else if (item instanceof TextField tf) {
                System.out.printf("║   [t%-2d] %-48s : %-15s ║%n",
                    textCount++, tf.label, tf.value);
            } else if (item instanceof String str) {
                System.out.printf("║   • %-72s ║%n", str);
            }
        }

        System.out.println("╠──────────────────────────────────────────────────────────────────────────────╣");
        System.out.println("║ LỆNH THỰC HIỆN:                                                              ║");
        for (int i = 0; i < f.commands.size(); i++) {
            Command cmd = f.commands.get(i);
            System.out.printf("║   [cmd%d] %-68s ║%n", i, cmd.label);
        }
        System.out.println("╚══════════════════════════════════════════════════════════════════════════════╝");

        System.out.println("👉 CÁCH CHỈNH SỬA & LƯU FORM:");
        if (choiceGroup != null) {
            System.out.println("   • Đổi tùy chọn: '\\set c0 on' / '\\set c0 off' (hoặc '\\toggle c0')");
        }
        if (textCount > 0) {
            System.out.println("   • Điền thông số: '\\set t0 <giá_trị>' (ví dụ: \\set t0 50)");
        }
        System.out.println("   • Lưu lại      : '\\save' (hoặc '\\submit Lưu')");
        System.out.println("   • Quay lại     : '\\cancel' (hoặc '\\submit Quay lại')");
    }

    private static void printTextBox(LegacyEngine.Screen s, TextBox tb) {
        System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        System.out.printf("║ TEXT BOX: %-66s ║%n", tb.title);
        System.out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
        System.out.printf("║ Nội dung: %-66s ║%n", tb.value);
        System.out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
        System.out.println("👉 Sửa nội dung: '\\set t0 <nội_dung>' rồi '\\save'.");
    }

    public static void printNpcMenu(GameState.View g) {
        List<String> menu = g.menu();
        if (menu.isEmpty()) return;

        System.out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        System.out.println("║ MENU NPC TỪ SERVER                                                           ║");
        System.out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
        for (int i = 0; i < menu.size(); i++) {
            System.out.printf("║  [%2d] %-70s ║%n", i, menu.get(i));
        }
        System.out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
        System.out.printf("👉 Gõ số thứ tự [0..%d] (hoặc '\\choose <số>') để chọn.%n", menu.size() - 1);
    }

    private ChoiceGroup findChoiceGroup(Form f) {
        for (Object item : f.items) {
            if (item instanceof ChoiceGroup cg) return cg;
        }
        return null;
    }

    private TextField findTextField(Form f, int index) {
        int count = 0;
        for (Object item : f.items) {
            if (item instanceof TextField tf) {
                if (count == index) return tf;
                count++;
            }
        }
        return null;
    }

    private boolean parseBoolean(String val) {
        String s = val.strip().toLowerCase(Locale.ROOT);
        return s.equals("on") || s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("bật") || s.equals("bat");
    }

    private LegacyEngine getReadyEngine() {
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return null;
        }
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready()) {
            out.printf("Logic client của '%s' chưa sẵn sàng (cần đăng nhập và vào nhân vật).%n",
                selected.profile().label());
            return null;
        }
        return engine;
    }

    private void pauseBriefly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException ignored) {}
    }
}
