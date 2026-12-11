package pbe;

import pbe.legacy.LegacyEngine;
import pbe.legacy.DailyQuestRuntime;
import pbe.legacy.CaveRuntime;
import javax.microedition.lcdui.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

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
    private volatile boolean allSelected;
    // Only used while dispatching a command; the watcher retains the real selection.
    private AccountSession commandTarget;
    private volatile boolean running = true;

    // Per-account tracking for asynchronous events, notices, and menu popups
    private final Map<UUID, AccountSession.State> lastStates = new ConcurrentHashMap<>();
    private final Map<UUID, String> lastNotices = new ConcurrentHashMap<>();
    private final Map<UUID, Long> onlineGenerations = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> everOnline = new ConcurrentHashMap<>();
    private volatile long lastScreenRevision = -1;
    private volatile long lastMenuRevision = -1;
    private volatile boolean liveMessages = false;
    private final ConcurrentLinkedQueue<String> liveMessagesQueue = new ConcurrentLinkedQueue<>();
    private final SessionLogRecorder recorder;
    private final Set<UUID> loginCycleLogged = ConcurrentHashMap.newKeySet();
    private final Map<UUID, StallTracker> stallTrackers = new ConcurrentHashMap<>();

    private static final class StallTracker {
        int mapId = -1;
        int zone = -1;
        int x = Integer.MIN_VALUE;
        int y = Integer.MIN_VALUE;
        long exp = -1L;
        long unchangedSince = 0L;
        long lastDiagAt = 0L;
        volatile boolean probing = false;
    }

    private void onNewNotice(AccountSession session, String text) {
        if (!liveMessages || SessionLogRecorder.isIgnoredBroadcastOrPublicChat(text)) return;
        if (!allSelected && session != selected) return;
        String prefix = allSelected ? "[" + session.profile().label() + "] " : "";
        while (liveMessagesQueue.size() > 500) liveMessagesQueue.poll();
        liveMessagesQueue.add(prefix + text);
    }

    private void onRecordNotice(AccountSession session, String text) {
        if (text == null || text.isBlank()) return;
        boolean urgent = text.startsWith("[NVHN]")
            || text.startsWith("[Đập đồ")
            || text.startsWith("[HANG ĐỘNG]")
            || text.startsWith("[Giao dịch]")
            || text.startsWith("Server:");
        recorder.log(session, text, urgent);
    }

    private static volatile String detectedMyIp = null;

    public static String getMyIp() {
        if (detectedMyIp != null && !detectedMyIp.isBlank()) return detectedMyIp;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && !host.isBlank() && !host.startsWith("127.")) {
                            detectedMyIp = host;
                            break;
                        }
                    }
                }
                if (detectedMyIp != null) break;
            }
        } catch (Throwable ignored) {}
        return (detectedMyIp != null && !detectedMyIp.isBlank()) ? detectedMyIp : "127.0.0.1";
    }

    public static void resolveMyPublicIpAsync() {
        Thread t = new Thread(() -> {
            String[] providers = {
                "https://api.ipify.org",
                "https://checkip.amazonaws.com",
                "https://icanhazip.com"
            };
            for (String urlStr : providers) {
                try {
                    URI uri = URI.create(urlStr);
                    HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(2000);
                    conn.setRequestMethod("GET");
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String ip = r.readLine();
                        if (ip != null && !ip.isBlank() && ip.trim().matches("^[0-9a-fA-F.:]+$")) {
                            detectedMyIp = ip.trim();
                            break;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, "pbe-ip-resolver");
        t.setDaemon(true);
        t.start();
    }

    public HeadlessCli(SessionManager manager, ProfileStore store, Path root) {
        this(manager, store, root, System.out);
    }

    public HeadlessCli(SessionManager manager, ProfileStore store, Path root, PrintStream out) {
        this(manager, store, root, out, root != null ? root.resolve("session-log.txt") : null);
    }

    public HeadlessCli(SessionManager manager, ProfileStore store, Path root, PrintStream out, Path logFile) {
        this.manager = manager;
        this.store = store;
        this.root = root;
        this.reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        this.out = out;
        this.recorder = new SessionLogRecorder(logFile, manager.all());
        this.manager.registerResource(this.recorder);
        resolveMyPublicIpAsync();
        for (AccountSession s : manager.all()) {
            lastStates.put(s.profile().id(), s.state());
            s.addNoticeListener(msg -> onNewNotice(s, msg));
            s.addLogListener(msg -> onRecordNotice(s, msg));
            if (s.profile().password() != null && !s.profile().password().isEmpty()) {
                secrets.put(s.profile().id(), s.profile().password().toCharArray());
            }
        }
    }

    public static void start(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        boolean debug = Arrays.stream(args).anyMatch(a -> a.equals("debug") || a.equals("--debug"));
        PrintStream terminalOut = System.out;
        PrintStream terminalErr = System.err;

        Path root = Path.of(System.getProperty("pbe.data", Path.of(System.getProperty("user.home"), ".pbe-client").toString()));
        Path logFile = Path.of(System.getProperty("pbe.session.log", "session-log.txt")).toAbsolutePath();
        ProfileStore store = new ProfileStore(root);
        SessionManager manager = new SessionManager(root, debug);
        for (Profile p : store.load()) manager.add(p);

        HeadlessCli cli = new HeadlessCli(manager, store, root, terminalOut, logFile);
        System.setOut(createLegacySystemOutStream(cli.recorder, debug ? terminalOut : null));
        System.setErr(createLegacySystemOutStream(cli.recorder, debug ? terminalErr : null));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { cli.recorder.close(); } catch (Exception ignored) {}
            try { manager.close(); } catch (Exception ignored) {}
        }));

        try {
            cli.run();
        } finally {
            try { cli.recorder.close(); } catch (Exception ignored) {}
            System.setOut(terminalOut);
            System.setErr(terminalErr);
        }
    }

    private static PrintStream createLegacySystemOutStream(SessionLogRecorder recorder, PrintStream teeOut) {
        OutputStream sink = new OutputStream() {
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);

            @Override
            public synchronized void write(int b) {
                if (teeOut != null) teeOut.write(b);
                if (b == '\n') {
                    flushLine();
                } else if (b != '\r') {
                    buf.write(b);
                    if (buf.size() > 2048) flushLine();
                }
            }

            @Override
            public synchronized void write(byte[] b, int off, int len) {
                if (teeOut != null) teeOut.write(b, off, len);
                for (int i = 0; i < len; i++) {
                    byte c = b[off + i];
                    if (c == '\n') {
                        flushLine();
                    } else if (c != '\r') {
                        buf.write(c);
                        if (buf.size() > 2048) flushLine();
                    }
                }
            }

            @Override
            public synchronized void flush() {
                if (teeOut != null) teeOut.flush();
            }

            private void flushLine() {
                if (buf.size() == 0) return;
                String line = buf.toString(StandardCharsets.UTF_8).trim();
                buf.reset();
                if (line.isEmpty() || line.startsWith("GET UPDATE_")
                        || line.startsWith("at ")
                        || line.contains("cD.a(short, byte, byte)")
                        || line.contains("ArrayIndexOutOfBoundsException: 0 >= 0")) return;
                if (line.contains("[goMap]") || line.contains("[RESUME]")
                        || line.contains("Không thể") || line.contains("Không đủ")
                        || line.contains("Hiếu chiến") || line.contains("APSAT")
                        || line.contains("NGOAI TAM") || line.contains("CHON khong")
                        || line.contains("Exception") || line.contains("Error")) {
                    recorder.logSystemDiagnostic(line);
                }
            }
        };
        return new PrintStream(sink, true, StandardCharsets.UTF_8);
    }

    public void run() {
        printBanner();
        List<AccountSession> all = manager.all();
        if (!all.isEmpty()) {
            selected = all.get(0);
            out.printf("Đang có %d tài khoản. Tự động chọn: [0] %s (%s)%n",
                all.size(), selected.profile().label(), selected.profile().username());
            handleAccountsList();
        } else {
            out.println("Chưa có tài khoản nào. Dùng '\\add <tên> <user> [pass]' để thêm tài khoản.");
        }
        if (recorder.logFile() != null) {
            out.printf("📝 Log phiên này sẽ ghi đè & lưu tại: %s (gõ '\\note <nội dung>' để ghi chú).%n", recorder.logFile());
        }
        out.println("Gõ '\\help' xem danh sách lệnh, '\\login <tên/số>' để đăng nhập, '\\status' để xem tổng quan.");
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
        recorder.close();
        manager.close();
    }

    private String getPrompt() {
        if (allSelected) return "[PBE: ALL (" + manager.all().size() + " tài khoản)]> ";
        AccountSession cur = selected;
        if (cur == null) {
            return "[PBE: Chưa chọn]> ";
        }
        AccountSession.Summary sum = cur.summary();
        Profile p = sum.profile();
        AccountSession.State state = sum.state();
        if (state == AccountSession.State.ONLINE && !sum.charName().isEmpty()) {
            return String.format("[PBE: %s · %s (ONLINE)]> ", p.label(), sum.charName());
        }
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
        long lastStallCheckAt = System.currentTimeMillis();
        long lastFlushCheckAt = lastStallCheckAt;
        while (running) {
            try {
                Thread.sleep(250);
                long now = System.currentTimeMillis();
                boolean reprintPrompt = false;

                // 0. Drain and print real-time live messages
                if (liveMessages && !liveMessagesQueue.isEmpty()) {
                    String msg;
                    while ((msg = liveMessagesQueue.poll()) != null) {
                        out.println(msg);
                        reprintPrompt = true;
                    }
                }

                boolean runStallCheck = now - lastStallCheckAt >= 10_000L;
                if (runStallCheck) {
                    lastStallCheckAt = now;
                }

                // 1. Check state changes across ALL sessions (login & reconnect collapsed into clean 2-line lifecycle)
                for (AccountSession session : manager.all()) {
                    UUID id = session.profile().id();
                    AccountSession.State quickState = session.state();
                    AccountSession.State prevState = lastStates.get(id);

                    if (prevState != quickState || quickState == AccountSession.State.CHARACTERS) {
                        AccountSession.Snapshot snap = session.snapshot();

                        if (prevState != snap.state()) {
                            lastStates.put(id, snap.state());
                            if (prevState != null) {
                                if (isLoginPhase(snap) && loginCycleLogged.add(id)) {
                                    String reason = snap.state() == AccountSession.State.RETRY_WAIT
                                        ? extractDisconnectReason(snap.status()) : "";
                                    out.println();
                                    out.printf("[%s] Đang đăng nhập%n", session.profile().label());
                                    recorder.log(session, reason.isEmpty()
                                        ? "Đang đăng nhập"
                                        : "Đang đăng nhập (reconnect: " + reason + ")", true);
                                    reprintPrompt = true;
                                } else if (snap.state() == AccountSession.State.RETRY_WAIT) {
                                    recorder.log(session, "Thử kết nối lại: " + snap.status(), false);
                                } else if (shouldPrintTransition(snap)) {
                                    out.println();
                                    printStateTransition(session, snap);
                                    reprintPrompt = true;
                                }
                            }
                        }

                        // Tự động vào nhân vật ngay khi tải xong danh sách nhân vật
                        if (snap.state() == AccountSession.State.CHARACTERS) {
                            List<GameState.CharacterInfo> chars = snap.game().characters();
                            if (!chars.isEmpty()) {
                                String configuredChar = session.profile().character();
                                String targetChar = (configuredChar.isEmpty() || chars.stream().noneMatch(c -> c.name().equalsIgnoreCase(configuredChar)))
                                    ? chars.get(0).name()
                                    : chars.stream().filter(c -> c.name().equalsIgnoreCase(configuredChar)).findFirst().map(GameState.CharacterInfo::name).orElse(chars.get(0).name());
                                try {
                                    session.selectCharacter(snap.generation(), targetChar);
                                    if (!targetChar.equals(session.profile().character())) {
                                        Profile updated = session.profile().withCharacter(targetChar);
                                        session.updateProfile(updated);
                                        try { store.save(updated); } catch (Exception ignored) {}
                                    }
                                } catch (Exception e) {
                                    recorder.log(session, "Lỗi tự động chọn nhân vật: " + e.getMessage(), true);
                                }
                            }
                        }
                    }

                    if (runStallCheck && quickState == AccountSession.State.ONLINE) {
                        checkAutoStall(session, id);
                    }
                }

                // 2. Check active menus/forms for the currently selected session
                AccountSession current = allSelected ? null : selected;
                if (current != null) {
                    long menuRev = current.menuRevision();
                    if (menuRev != lastMenuRevision) {
                        lastMenuRevision = menuRev;
                        if (!current.npcMenu().isEmpty()) {
                            out.println();
                            printNpcMenu(current.snapshot().game(), out);
                            reprintPrompt = true;
                        }
                    }

                    // Legacy client menu / form popup (only when ONLINE)
                    LegacyEngine engine = current.legacy();
                    if (current.state() == AccountSession.State.ONLINE && engine != null && engine.ready()) {
                        LegacyEngine.Screen s = engine.screen();
                        if (s != null && s.revision() != lastScreenRevision) {
                            lastScreenRevision = s.revision();
                            if (hasDisplayableContent(s)) {
                                out.println();
                                printScreen(s, out);
                                reprintPrompt = true;
                            }
                        }
                    }
                }

                if (now - lastFlushCheckAt >= 10_000L) {
                    lastFlushCheckAt = now;
                    recorder.flushIfDirty();
                }

                if (reprintPrompt && running) {
                    out.print(getPrompt());
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {}
        }
    }

    private static boolean isLoginPhase(AccountSession.Snapshot snap) {
        return switch (snap.state()) {
            case QUEUED, CONNECTING, HANDSHAKING, AUTHENTICATING, SYNCING, RETRY_WAIT -> true;
            case ENTERING -> !snap.status().equals("Đang chuyển bản đồ");
            default -> false;
        };
    }

    private static String extractDisconnectReason(String status) {
        if (status == null || status.isBlank()) return "";
        int dot = status.indexOf(" · ");
        return (dot > 0 ? status.substring(0, dot) : status).trim();
    }

    private boolean shouldPrintTransition(AccountSession.Snapshot snap) {
        if (isLoginPhase(snap)) return false;
        if (snap.state() == AccountSession.State.ENTERING) return false;
        if (snap.state() == AccountSession.State.CHARACTERS) {
            return snap.game().characters().isEmpty();
        }
        if (snap.state() == AccountSession.State.ONLINE) {
            Long previous = onlineGenerations.put(snap.profile().id(), snap.generation());
            return previous == null || previous.longValue() != snap.generation();
        }
        return true;
    }

    private void printStateTransition(AccountSession session, AccountSession.Snapshot snap) {
        Profile p = snap.profile();
        AccountSession.State st = snap.state();
        switch (st) {
            case CHARACTERS -> {
                printCharacterSelection(snap);
                recorder.log(session, "Chưa có nhân vật trong tài khoản", true);
            }
            case ONLINE -> {
                loginCycleLogged.remove(p.id());
                everOnline.put(p.id(), true);
                LegacyEngine engine = session.legacy();
                if (engine != null && engine.screen() != null && !allSelected && session == selected) {
                    // Sync initial root menu revision so it only pops up when user invokes \menu or a command
                    lastScreenRevision = engine.screen().revision();
                }
                GameState.View g = snap.game();
                LegacyEngine.LiveStats live = (engine != null && engine.ready() && engine.isOnline()) ? engine.liveStatsLite() : null;
                String charName = (live != null && !live.name().isEmpty()) ? live.name() : g.name();
                String mapName = (live != null && !live.map().isEmpty()) ? live.map() : g.map();
                int mapId = live != null ? live.mapId() : -1;
                int zone = live != null ? live.zone() : g.zone();
                String mapDisplay = mapName.isEmpty() ? "—" : mapName;
                out.printf("[%s] Đã vào nhân vật '%s' | Map: %s (Khu %d)%n",
                    p.label(), charName, mapDisplay, zone);
                recorder.log(session, String.format("Đã vào nhân vật '%s' | Map: %s (ID: %d, Khu %d)",
                    charName, mapDisplay, mapId, zone), true);
            }
            case ATTENTION -> {
                loginCycleLogged.remove(p.id());
                out.printf("[%s] ❌ Lỗi: %s%n", p.label(), snap.status());
                recorder.log(session, "❌ Dừng kết nối: " + snap.status(), true);
                if (!Boolean.TRUE.equals(everOnline.get(p.id()))) {
                    // Clear cached password if login failed before ever reaching ONLINE so user can re-enter password
                    secrets.remove(p.id());
                }
            }
            case OFFLINE -> {
                loginCycleLogged.remove(p.id());
                out.printf("[%s] Đã ngắt kết nối.%n", p.label());
                recorder.log(session, "Đã ngắt kết nối", true);
            }
            default -> {}
        }
    }

    private void checkAutoStall(AccountSession session, UUID profileId) {
        LegacyEngine engine = session.legacy();
        if (engine == null || !engine.ready() || !engine.autoTaskRunning()) return;
        LegacyEngine.LiveStats live = engine.liveStatsLite();
        if (live == null || live.hp() <= 0 || live.mapId() <= 0 || engine.isVillage(live.mapId())) {
            stallTrackers.remove(profileId);
            return;
        }
        String act = live.activity() == null ? "" : live.activity();
        String lowerAct = act.toLowerCase(Locale.ROOT);
        if (!lowerAct.contains("tàn sát") && !lowerAct.contains("ts") && !lowerAct.contains("auto")) {
            stallTrackers.remove(profileId);
            return;
        }
        if ((engine.gear() != null && engine.gear().isPausingAuto())
                || (engine.trade() != null && engine.trade().isPausingAuto())) {
            return;
        }
        StallTracker st = stallTrackers.computeIfAbsent(profileId, k -> new StallTracker());
        long now = System.currentTimeMillis();
        if (st.mapId != live.mapId() || st.zone != live.zone() || st.x != live.x() || st.y != live.y() || st.exp != live.exp()) {
            st.mapId = live.mapId();
            st.zone = live.zone();
            st.x = live.x();
            st.y = live.y();
            st.exp = live.exp();
            st.unchangedSince = now;
            return;
        }
        if (st.probing || now - st.unchangedSince < 20_000L || now - st.lastDiagAt < 60_000L) return;
        st.probing = true;
        st.lastDiagAt = now;
        engine.probeStallDiagnostics(live.map(), live.mapId(), live.zone(), live.x(), live.y(), diag -> {
            st.probing = false;
            if (diag != null && !diag.isEmpty()) {
                recorder.log(session, diag, true);
            }
        });
    }

    private boolean hasDisplayableContent(LegacyEngine.Screen s) {
        if (s == null) return false;
        if (s.form() != null) return true;
        if (s.inputOwner() != null) return true;
        return !s.options().isEmpty();
    }

    private void handleInput(String raw) {
        String input=raw.strip();
        if(input.startsWith("\\")||input.startsWith("/"))input=input.substring(1).strip();
        String[] parts=input.split("\\s+",2);
        String cmd=parts[0].toLowerCase(Locale.ROOT);
        String args=parts.length>1?parts[1].strip():"";
        if(allSelected) {
            if(cmd.equals("proxy") || (Set.of("del","delete","remove").contains(cmd)&&args.isBlank())) {
                out.println("Dùng '\\select <tên/số>' để chọn riêng tài khoản trước khi đổi proxy hoặc xóa hồ sơ.");
                return;
            }
            boolean broadcast=switch(cmd) {
                case "help","h","?","acc","accounts","list","ls","select","sel","add",
                     "del","delete","remove","messages","msg","oms","offmessages","offmsg",
                     "note","exit","quit","q" -> false;
                case "login","logout","disconnect","disc","status","stat","st" -> args.isBlank();
                default -> true;
            };
            if(broadcast) {
                List<AccountSession> targets=manager.all();
                if(targets.isEmpty())out.println("Chưa có tài khoản nào. Dùng '\\add' để thêm tài khoản.");
                for(AccountSession target:targets) {
                    commandTarget=target;
                    try {
                        out.printf("[%s]%n",target.profile().label());
                        handleSingleInput(raw);
                    } catch(Exception error) {
                        out.printf("Lỗi [%s]: %s%n",target.profile().label(),error.getMessage());
                    } finally {commandTarget=null;}
                }
                return;
            }
        }
        handleSingleInput(raw);
    }

    private AccountSession commandSession() { return commandTarget!=null?commandTarget:selected; }

    private void handleSingleInput(String raw) {
        String input = raw.strip();
        boolean hadPrefix = input.startsWith("\\") || input.startsWith("/");
        if (hadPrefix) {
            input = input.substring(1).strip();
        }

        // Smart handling when user enters a plain number (0, 1, 2, ...)
        if (!hadPrefix && raw.matches("^\\d+$")) {
            handleNumericShortcut(raw);
            return;
        }

        String[] parts = input.split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String args = parts.length > 1 ? parts[1].strip() : "";

        switch (cmd) {
            case "help", "h", "?" -> handleHelp();
            case "status", "stat", "st" -> handleStatus(args);
            case "memscan" -> handleMemScan(args);
            case "acc", "accounts", "list", "ls" -> handleAccountsList();
            case "select", "sel" -> handleSelectAccount(args);
            case "add" -> handleAddAccount(args);
            case "clone" -> handleClone(args);
            case "proxy" -> handleProxy(args);
            case "del", "delete", "remove" -> handleDeleteAccount(args);
            case "login" -> handleLogin(args);
            case "logout", "disconnect", "disc" -> handleLogout(args);
            case "char", "character" -> handleSelectCharacter(args);
            case "menu" -> handleOpenRootMenu();
            case "nst" -> handleOpenNstMenu();
            case "auto50" -> handleOpenAuto50Menu();
            case "dapdo" -> handleGameCommand("dapdo");
            case "nhanthuong", "claimchest" -> handleGameCommand("nhanthuong");
            case "moruong", "usechest", "openchest" -> handleGameCommand("moruong");
            case "messages", "msg" -> handleOpenLiveMessages(args);
            case "oms", "offmessages", "offmsg" -> handleCloseLiveMessages();
            case "note" -> handleNote(args);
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
            case "use", "useitem", "item" -> handleUseItem(args);
            case "skills", "skill" -> handleSkills();
            case "pkam" -> handlePkNegative(args);
            case "nvhn" -> handleDailyQuest(args);
            case "cave", "hd" -> handleCave(args);
            case "zone", "khu" -> handleZone(args);
            case "chat" -> handleChat(args);
            case "cmd" -> handleGameCommand(args);
            case "exit", "quit", "q" -> {
                running = false;
                out.println("Thoát chương trình...");
            }
            default -> {
                // If an input dialog is currently waiting for a value, or if it's a known original game command
                if (!hadPrefix && isInputPromptActive()) {
                    handleChoose("0 " + raw);
                } else if (isGameCommand(cmd)) {
                    recordCommandLog(input);
                    handleGameCommand(input);
                } else {
                    out.printf("Lệnh không rõ: '%s'. Gõ '\\help' để xem danh sách lệnh.%n", raw);
                }
            }
        }
    }

    private void recordCommandLog(String commandText) {
        AccountSession target = commandSession();
        if (target == null || commandText == null || commandText.isBlank()) return;
        recorder.log(target, "[LỆNH] " + commandText.strip(), false);
    }

    private void handleNote(String args) {
        if (args == null || args.isBlank()) {
            out.printf("📝 File log phiên hiện tại: %s%n",
                recorder.logFile() != null ? recorder.logFile() : "(Không ghi file)");
            List<String> notes = recorder.notes();
            if (notes.isEmpty()) {
                out.println("ℹ️ Chưa có ghi chú nào. Dùng '\\note <nội dung>' để thêm ghi chú vào file log.");
            } else {
                out.println("--- Ghi chú trong phiên ---");
                for (String n : notes) out.println("  • " + n);
            }
            return;
        }
        List<AccountSession> targets = allSelected ? manager.all()
            : (selected != null ? List.of(selected) : manager.all());
        recorder.addNote(args, targets);
        out.printf("📝 Đã ghi note vào log phiên: %s%n", args.trim());
    }

    private boolean isInputPromptActive() {
        AccountSession selected=commandSession();
        if (selected == null || selected.state() != AccountSession.State.ONLINE) return false;
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready()) return false;
        LegacyEngine.Screen s = engine.screen();
        return s != null && s.inputOwner() != null;
    }

    private void handleNumericShortcut(String numberStr) {
        AccountSession selected=commandSession();
        if (selected != null) {
            AccountSession.State st = selected.state();
            if (st == AccountSession.State.CHARACTERS) {
                handleSelectCharacter(numberStr);
                return;
            }
            if (st == AccountSession.State.ONLINE) {
                // If an input prompt is active (e.g. KC Nhặt), typing a number submits that number as input!
                if (isInputPromptActive()) {
                    handleChoose("0 " + numberStr);
                } else {
                    handleChoose(numberStr);
                }
                return;
            }
        }

        // When OFFLINE / not in character or menu selection, treat number as selecting account index
        List<AccountSession> all = commandTarget!=null?List.of():manager.all();
        try {
            int idx = Integer.parseInt(numberStr);
            if (idx >= 0 && idx < all.size()) {
                handleSelectAccount(numberStr);
                out.println("👉 Gõ '\\login' để đăng nhập tài khoản này.");
                return;
            }
        } catch (NumberFormatException ignored) {}

        out.println("Tài khoản chưa đăng nhập. Gõ '\\login' để kết nối hoặc '\\acc' để xem danh sách tài khoản.");
    }

    private boolean isGameCommand(String cmd) {
        Set<String> prefixes = Set.of(
            "ts", "tsn", "tsx", "tsnx", "p", "e", "hd", "cd", "ky",
            "as10", "as20", "a20k", "a20t", "a20u", "a20c", "a20d", "a20q",
            "nv49", "nv53", "nv55", "gm", "k", "nm", "npc", "layall", "catall",
            "lay", "cat", "autopk", "att", "anv", "boss", "aboss", "ask",
            "akn3", "hlct", "adan", "cs", "ln", "ktko", "akn", "f", "bux",
            "s", "pt", "gd", "chodo", "nhando", "nhan", "ltd", "locdo", "hsl", "ak", "dck",
            "ta", "kts", "ait", "dcvt", "avt", "dvt", "x", "pkam", "nvhn", "cave", "a",
            "nhanthuong", "claimchest", "moruong", "usechest", "openchest",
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
              \\select all             : Chọn tất cả; lệnh login, gm<N>, ts, p... áp dụng từng tài khoản.
              \\add <tên> <user> [pass] [host] [port] [nhân_vật] [clone <tài_khoản_gốc>] [--proxy host:port:user:pass]: Thêm hồ sơ, có thể clone cài đặt.
              \\clone <tài_khoản_gốc> <tài_khoản_đích>: Sao chép cài đặt (menu, lọc/nhặt đồ, PK âm, Auto50, đập đồ, On/Off, reconnect).
              \\proxy [host:port:user:pass|off]: Xem/đổi proxy tài khoản đang chọn; lưu qua lần mở app.
              \\del <tên/số>           : Xóa hồ sơ tài khoản.
              \\login [tên/số/all]     : Đăng nhập tài khoản (tự động chuyển sang điều khiển tài khoản đó).
              \\logout [tên/số/all]    : Ngắt kết nối tài khoản đang chọn (hoặc tất cả).
              \\char <số/tên_nhân_vật> : Chọn nhân vật để vào game (hoặc gõ thẳng số 0, 1...).

            LỆNH XEM THÔNG TIN & TRẠNG THÁI:
              \\status [tên/số]        : Xem chi tiết: Tên NV, HP, MP, Map, Khu, Tọa độ, Tiền, Auto...
              \\bag                    : Xem danh sách vật phẩm trong túi đồ.
              \\use <số_ô_slot>        : Dùng vật phẩm trong túi đồ.
              \\skills                 : Xem danh sách kỹ năng hiện có.
              \\pkam [cấp/on/off]     : Cài đặt / xem trạng thái PK âm (vd: \\pkam 49 tự bật khi lên Lv 49).
              \\nvhn [start/stop/...]  : Tự động làm 20 nhiệm vụ hằng ngày theo khung giờ đã đặt.
              \\cave [start/stop/...]  : Tự động đi hang động (2 lần/ngày) theo 2 khung giờ đã đặt.
              \\zone [số_khu]          : Xem danh sách khu hoặc đổi sang khu chỉ định.
              \\chat <kênh> <nội dung> : Gửi chat (map, pm <người>, world, group, clan).

            LỆNH MENU & FORM (TỰ ĐỘNG XỔ OPTION):
              \\menu                   : Mở Menu chính client (A.a).
              \\nst                    : Mở Menu NST (A.h).
              \\auto50                 : Mở Menu Auto50 trong cùng phiên PBE.
              \\dapdo                  : Lọc đồ, nâng theo giới hạn trang bị và luyện 3 viên đá.
              \\messages (hoặc \\msg)   : Bật theo dõi thông báo / log thời gian thực (real-time).
              \\oms (hoặc \\offmsg)     : Tắt chế độ theo dõi log real-time.
              \\note [nội dung]        : Ghi chú vào file log phiên (hoặc xem vị trí file log).
              \\tasks                  : Mở Menu nhiệm vụ Auto 10 / 20.
              \\npc [id]               : Xem danh sách NPC hoặc mở menu của NPC trong bản đồ.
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

    private void handleOpenLiveMessages(String args) {
        if (args.equalsIgnoreCase("off") || args.equalsIgnoreCase("stop") || args.equalsIgnoreCase("tat") || args.equalsIgnoreCase("tắt")) {
            handleCloseLiveMessages();
            return;
        }
        liveMessages = true;
        liveMessagesQueue.clear();
        AccountSession cur = commandSession();
        if (allSelected) {
            out.println("================================================================================");
            out.println("🟢 [LIVE LOG: BẬT] Đang phát log real-time của TẤT CẢ tài khoản.");
            out.println("👉 Gõ 'oms' (hoặc '\\oms') để dừng xem log.");
            out.println("================================================================================");
            return;
        }
        if (cur == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        LegacyEngine engine = cur.legacy();
        if (engine != null && engine.ready() && cur.state() == AccountSession.State.ONLINE) {
            List<String> history = engine.messages();
            if (!history.isEmpty()) {
                int count = 25;
                if (!args.isBlank()) {
                    try { count = Integer.parseInt(args.trim()); } catch (NumberFormatException ignored) {}
                }
                out.println("--- Thông báo gần nhất ---");
                int start = Math.max(0, history.size() - count);
                for (int i = start; i < history.size(); i++) {
                    String line = history.get(i);
                    if (!SessionLogRecorder.isIgnoredBroadcastOrPublicChat(line)) {
                        out.println(line);
                    }
                }
            }
        }
        out.println("--------------------------------------------------------------------------------");
        out.printf("🟢 [LIVE LOG: BẬT] Đang phát log real-time của [%s]. Gõ 'oms' để tắt.%n", cur.profile().label());
        out.println("--------------------------------------------------------------------------------");
    }

    private void handleCloseLiveMessages() {
        if (!liveMessages) {
            out.println("ℹ️ Chế độ xem log real-time hiện đang TẮT. Gõ 'messages' để bật.");
            return;
        }
        liveMessages = false;
        liveMessagesQueue.clear();
        out.println("🔴 [LIVE LOG: TẮT] Đã dừng xem log real-time. (Gõ 'messages' khi cần xem lại).");
    }

    /** Chẩn đoán RAM: in các static field lớn nhất của engine. Chỉ đọc, dùng khi acc đã online. */
    private void handleMemScan(String arg) {
        AccountSession target = resolveSession(arg);
        if (target == null) { out.println("Chưa chọn tài khoản. Dùng '\\select <tên/số>' hoặc '\\memscan <tên/số>'."); return; }
        LegacyEngine engine = target.legacy();
        if (engine == null || !engine.ready()) { out.println("Tài khoản chưa có engine sẵn sàng (chưa đăng nhập?)."); return; }
        for (String line : engine.memScan()) out.println(line);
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
        LegacyEngine.LiveStats live = (engine != null && engine.ready()) ? engine.liveStats() : null;
        boolean hasLiveChar = live != null && !live.name().isEmpty();

        out.println("================================================================================");
        out.printf(" [TỔNG QUAN TÀI KHOẢN: %s]%n", p.label());
        out.printf(" Username: %-16s | Server: %s:%d (ID: %d) | Phiên: #%d%n",
            p.username(), p.host(), p.port(), p.serverId(), snap.generation());
        String ipDisplay = p.proxy() != null ? ("Proxy (" + p.proxy().host() + ")") : ("IP máy (" + getMyIp() + ")");
        out.printf(" IP mạng            : %s%n", ipDisplay);
        out.printf(" Trạng thái kết nối : %s (%s)%n", snap.state().label, snap.status());
        out.println("--------------------------------------------------------------------------------");

        if (hasLiveChar || g.characterReady()) {
            String name = hasLiveChar ? live.name() : g.name();
            int level = (hasLiveChar && live.level() > 0) ? live.level() : getCharacterLevel(g);
            String school = (hasLiveChar && !live.school().isEmpty()) ? live.school() : getCharacterSchool(g);
            String clan = hasLiveChar ? live.clan() : g.clan();
            long exp = hasLiveChar ? live.exp() : g.exp();
            String mapName = (hasLiveChar && !live.map().isEmpty()) ? live.map() : g.map();
            String mapDisplay = mapName.isEmpty() ? "Chưa xác định"
                : (hasLiveChar && live.mapId() >= 0 ? String.format("%s (ID: %d)", mapName, live.mapId()) : mapName);
            int zone = hasLiveChar ? live.zone() : g.zone();
            int x = hasLiveChar ? live.x() : g.x();
            int y = hasLiveChar ? live.y() : g.y();
            int hp = hasLiveChar ? live.hp() : g.hp();
            int maxHp = hasLiveChar ? live.maxHp() : g.maxHp();
            int mp = hasLiveChar ? live.mp() : g.mp();
            int maxMp = hasLiveChar ? live.maxMp() : g.maxMp();
            int coin = hasLiveChar ? live.coin() : g.coin();
            int yen = hasLiveChar ? live.yen() : g.yen();
            int gold = hasLiveChar ? live.gold() : g.gold();

            out.printf(" Nhân vật    : %-16s | Cấp độ: Lv %-3d | Phái: %s%n",
                name, level, school);
            double progress = target.experiencePercent(exp);
            String progressText = Double.isNaN(progress) ? "chưa có mốc cấp kế tiếp"
                : String.format(Locale.ROOT, "%.2f%% lên cấp", progress);
            out.printf(" Gia tộc     : %-16s | Kinh nghiệm: %,d (%s)%n",
                clan.isEmpty() ? "Không có" : clan, exp, progressText);
            out.printf(" Vị trí      : Map: %s (Khu: %d) | Tọa độ: (X: %d, Y: %d)%n",
                mapDisplay, zone, x, y);
            out.printf(" Sinh lực    : HP: %,d / %,d (%d%%) | MP: %,d / %,d (%d%%)%n",
                hp, maxHp, percent(hp, maxHp),
                mp, maxMp, percent(mp, maxMp));
            out.printf(" Tiền tệ     : Xu: %,d  |  Yên: %,d  |  Lượng: %,d%n",
                coin, yen, gold);
            if (hasLiveChar && live.bagCapacity() > 0) {
                out.printf(" Túi đồ      : %d/%d ô (Đã tải) | Kỹ năng: %d chiêu%n",
                    live.bagUsed(), live.bagCapacity(), g.skills().size());
            } else {
                out.printf(" Túi đồ      : %d món (%s) | Kỹ năng: %d chiêu%n",
                    g.bag().size(), g.inventoryReady() ? "Đã tải" : "Chưa sẵn sàng", g.skills().size());
            }
        } else {
            out.println(" Chưa vào nhân vật.");
        }

        String activity = live != null ? live.activity()
            : ((engine != null && engine.ready()) ? engine.activity() : "Chưa có tác vụ");
        out.printf(" Tác vụ Auto : %s%n", activity);
        if (engine != null && engine.ready()) {
            boolean pkOn = engine.isPkNegativeEnabled();
            int autoLv = engine.autoPkAmLevel();
            String pkStatus = pkOn ? "🟢 BẬT" : "🔴 TẮT";
            if (autoLv > 0) {
                pkStatus += String.format(" (Tự bật khi đạt Lv %d)", autoLv);
            }
            out.printf(" Auto PK âm  : %s%n", pkStatus);
        }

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
            printNpcMenu(g, out);
        }

        // If client menu or form is open, show it
        if (snap.state() == AccountSession.State.ONLINE && engine != null && engine.ready()) {
            LegacyEngine.Screen s = engine.screen();
            if (hasDisplayableContent(s)) {
                printScreen(s, out);
            }
        }
    }

    private void printCharacterSelection(AccountSession.Snapshot snap) {
        List<GameState.CharacterInfo> chars = snap.game().characters();
        out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        out.printf("║ DANH SÁCH NHÂN VẬT — %-55s ║%n", snap.profile().label() + " (" + snap.profile().username() + ")");
        out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
        if (chars.isEmpty()) {
            out.println("║  (Tài khoản chưa tạo nhân vật nào trên server này)                           ║");
            out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
        } else {
            for (int i = 0; i < chars.size(); i++) {
                GameState.CharacterInfo c = chars.get(i);
                String info = String.format("%-18s (Lv %-3d · Phái: %s)", c.name(), c.level(), c.school());
                out.printf("║  [%d] %-71s ║%n", i, info);
            }
            out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
            out.printf("👉 Gõ số [0..%d] (hoặc '\\char <số/tên>') để vào nhân vật.%n", chars.size() - 1);
        }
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

        out.println("STT | TÊN HỒ SƠ        | USERNAME         | IP              | TRẠNG THÁI    | NHÂN VẬT         | HP/MP         | MAP (KHU)");
        out.println("----+------------------+------------------+-----------------+---------------+------------------+---------------+------------");
        for (int i = 0; i < list.size(); i++) {
            AccountSession s = list.get(i);
            AccountSession.Snapshot snap = s.snapshot();
            GameState.View g = snap.game();
            LegacyEngine engine = s.legacy();
            LegacyEngine.LiveStats live = (engine != null && engine.ready()) ? engine.liveStats() : null;
            boolean hasLive = live != null && !live.name().isEmpty();
            String isCurrent = (allSelected || s == selected) ? "*" : " ";
            String charName = hasLive ? live.name() : (g.characterReady() ? g.name() : "—");
            String hpmp = hasLive ? (live.hp() + "/" + live.mp()) : (g.characterReady() ? (g.hp() + "/" + g.mp()) : "—");
            String mapName = (hasLive && !live.map().isEmpty()) ? live.map() : g.map();
            int zone = hasLive ? live.zone() : g.zone();
            String place = mapName.isEmpty() ? "—" : (mapName + " (" + zone + ")");
            String ip = (snap.profile().proxy() != null && !snap.profile().proxy().host().isEmpty())
                ? snap.profile().proxy().host()
                : getMyIp();

            out.printf("%s%2d | %-16s | %-16s | %-15s | %-13s | %-16s | %-13s | %s%n",
                isCurrent, i,
                snap.profile().label(),
                snap.profile().username(),
                ip,
                snap.state().name(),
                charName,
                hpmp,
                place);
        }
        out.println("(*: Tài khoản đang chọn điều khiển — gõ số STT hoặc '\\select <STT>' để chuyển)");
    }

    private void handleSelectAccount(String arg) {
        if(arg.equalsIgnoreCase("all")) {
            allSelected=true;
            out.printf("Đã chọn tất cả %d tài khoản. Lệnh tiếp theo áp dụng cho từng tài khoản; dùng '\\select <tên/số>' để chọn riêng.%n",manager.all().size());
            return;
        }
        AccountSession target = resolveSession(arg);
        if (target == null) {
            out.println("Không tìm thấy tài khoản. Gõ '\\acc' để xem danh sách.");
            return;
        }
        selectSessionInternal(target);
        out.printf("Đã chuyển sang điều khiển: %s (%s) — Trạng thái: %s%n",
            target.profile().label(), target.profile().username(), target.state().label);
        if (target.state() == AccountSession.State.CHARACTERS) {
            printCharacterSelection(target.snapshot());
        }
    }

    private void selectSessionInternal(AccountSession target) {
        allSelected=false;
        selected = target;
        AccountSession.Snapshot snap = target.snapshot();
        lastMenuRevision = snap.game().menuRevision();
        LegacyEngine engine = target.legacy();
        lastScreenRevision = (engine != null && engine.screen() != null) ? engine.screen().revision() : -1;
        lastStates.put(target.profile().id(), snap.state());
    }

    private AccountSession resolveSession(String arg) {
        if (arg == null || arg.isBlank()) return commandSession();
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
        if (args == null || args.isBlank()) {
            out.println("Cú pháp: \\add <tên_hồ_sơ> <username> [password] [host] [port] [nhân_vật] [clone <tài_khoản_gốc>] [--proxy host:port:user:pass]");
            return;
        }

        SocksProxy proxy = null;
        String raw = args.trim();
        int proxyIdx = raw.indexOf("--proxy");
        if (proxyIdx >= 0 && (proxyIdx == 0 || Character.isWhitespace(raw.charAt(proxyIdx - 1)))) {
            String after = raw.substring(proxyIdx + 7).stripLeading();
            String[] proxyTokens = after.split("\\s+", 2);
            if (proxyTokens.length == 0 || proxyTokens[0].isBlank()) {
                out.println("Thiếu địa chỉ proxy sau --proxy");
                return;
            }
            try {
                proxy = SocksProxy.parse(proxyTokens[0]);
            } catch (IllegalArgumentException e) {
                out.println(e.getMessage());
                return;
            }
            if (proxy == null) {
                out.println("Thiếu địa chỉ proxy sau --proxy");
                return;
            }
            String before = raw.substring(0, proxyIdx).trim();
            String remainder = proxyTokens.length > 1 ? proxyTokens[1].trim() : "";
            raw = (before + " " + remainder).trim();
        }

        List<String> tokens = new ArrayList<>(Arrays.asList(raw.split("\\s+")));
        if (tokens.isEmpty() || tokens.get(0).isBlank()) {
            out.println("Cú pháp: \\add <tên_hồ_sơ> <username> [password] [host] [port] [nhân_vật] [clone <tài_khoản_gốc>] [--proxy host:port:user:pass]");
            return;
        }

        String cloneSource = null;
        for (int i = 2; i < tokens.size(); i++) {
            if (tokens.get(i).equalsIgnoreCase("clone")) {
                if (i + 1 >= tokens.size()) {
                    out.println("Thiếu tên tài khoản nguồn sau 'clone'. Cú pháp: \\add <tên> <user> [pass] [host] [port] [nhân_vật] clone <tài_khoản_gốc>");
                    return;
                }
                cloneSource = tokens.get(i + 1);
                tokens.remove(i + 1);
                tokens.remove(i);
                break;
            }
        }

        AccountSession sourceSession = null;
        if (cloneSource != null) {
            sourceSession = resolveSession(cloneSource);
            if (sourceSession == null) {
                out.printf("Không tìm thấy tài khoản nguồn '%s' để clone cài đặt.%n", cloneSource);
                return;
            }
        }

        if (tokens.size() < 2) {
            out.println("Cần ít nhất tên hồ sơ và username. Cú pháp: \\add <tên> <username>");
            return;
        }
        if (tokens.size() > 6 || tokens.contains("--proxy") || tokens.stream().anyMatch(t -> t.equalsIgnoreCase("clone"))) {
            out.println("Cú pháp: \\add <tên> <user> [pass] [host] [port] [nhân_vật] [clone <tài_khoản_gốc>] [--proxy host:port:user:pass]");
            return;
        }

        String label = tokens.get(0);
        String username = tokens.get(1);
        char[] pass = tokens.size() > 2 && !tokens.get(2).equals("-") ? tokens.get(2).toCharArray() : new char[0];

        String defaultHost = sourceSession != null ? sourceSession.profile().host() : "nj4.teamobi.com";
        int defaultPort = sourceSession != null ? sourceSession.profile().port() : 14444;

        String host = tokens.size() > 3 && !tokens.get(3).equals("-") ? tokens.get(3) : defaultHost;
        int port = defaultPort;
        if (tokens.size() > 4 && !tokens.get(4).equals("-")) {
            try { port = Integer.parseInt(tokens.get(4)); }
            catch (NumberFormatException e) { out.println("Port server không hợp lệ"); return; }
        }

        String character = tokens.size() > 5 && !tokens.get(5).equals("-") ? tokens.get(5) : "";

        boolean reconnect = sourceSession != null ? sourceSession.profile().reconnect() : true;
        int retries = sourceSession != null ? sourceSession.profile().retries() : 4;
        int serverId = sourceSession != null ? sourceSession.profile().serverId() : 0;

        try {
            UUID newId = UUID.randomUUID();
            int clonedFiles = 0;
            if (sourceSession != null) {
                clonedFiles = manager.cloneSettings(sourceSession.profile().id(), newId);
            }

            Profile p = new Profile(newId, label, username, host, port, character, reconnect, retries, serverId, proxy, pass.length > 0 ? new String(pass) : "");
            store.save(p);
            AccountSession s = manager.add(p);
            lastStates.put(p.id(), s.state());
            s.addNoticeListener(msg -> onNewNotice(s, msg));
            s.addLogListener(msg -> onRecordNotice(s, msg));
            recorder.registerAccount(s);
            if (pass.length > 0) secrets.put(p.id(), pass);
            selectSessionInternal(s);

            if (sourceSession != null) {
                out.printf("Đã thêm tài khoản '%s' (%s) và clone toàn bộ cài đặt từ '%s' (%d tệp: menu, lọc/nhặt đồ, PK âm, Auto50, đập đồ, On/Off, reconnect). Lưu cấu hình thành công.%n",
                    label, username, sourceSession.profile().label(), clonedFiles);
            } else {
                out.printf("Đã thêm và chọn tài khoản '%s' (%s). Lưu cấu hình thành công.%n", label, username);
            }
        } catch (Exception e) {
            out.printf("Lỗi thêm tài khoản: %s%n", e.getMessage());
        }
    }

    private void handleClone(String args) {
        if (args == null || args.isBlank()) {
            out.println("Cú pháp: \\clone <tài_khoản_gốc> <tài_khoản_đích>");
            return;
        }
        String[] parts = args.trim().split("\\s+");
        if (parts.length < 2) {
            out.println("Cú pháp: \\clone <tài_khoản_gốc> <tài_khoản_đích>");
            return;
        }
        AccountSession src = resolveSession(parts[0]);
        if (src == null) {
            out.printf("Không tìm thấy tài khoản nguồn '%s'. Gõ '\\acc' để xem danh sách.%n", parts[0]);
            return;
        }
        AccountSession dst = resolveSession(parts[1]);
        if (dst == null) {
            out.printf("Không tìm thấy tài khoản đích '%s'. Gõ '\\acc' để xem danh sách.%n", parts[1]);
            return;
        }
        if (src == dst) {
            out.println("Tài khoản nguồn và tài khoản đích trùng nhau.");
            return;
        }
        try {
            int count = manager.cloneSettings(src.profile().id(), dst.profile().id());
            Profile updated = new Profile(dst.profile().id(), dst.profile().label(), dst.profile().username(),
                dst.profile().host(), dst.profile().port(), dst.profile().character(),
                src.profile().reconnect(), src.profile().retries(), src.profile().serverId(),
                dst.profile().proxy(), dst.profile().password());
            store.save(updated);
            dst.updateProfile(updated);
            out.printf("Đã clone cài đặt từ '%s' sang '%s' (%d tệp: menu, lọc/nhặt đồ, PK âm, Auto50, đập đồ, On/Off, reconnect). Lưu cấu hình thành công.%n",
                src.profile().label(), dst.profile().label(), count);
        } catch (Exception e) {
            out.printf("Lỗi clone cài đặt: %s%n", e.getMessage());
        }
    }

    private void handleProxy(String args) {
        AccountSession target = selected;
        if (target == null) { out.println("Chọn tài khoản bằng \\select trước"); return; }
        if (args.isBlank()) {
            out.println("Proxy: " + (target.profile().proxy() == null ? "kết nối trực tiếp" : target.profile().proxy())); return;
        }
        try {
            SocksProxy proxy = args.equalsIgnoreCase("off") ? null : SocksProxy.parse(args);
            Profile updated = target.profile().withProxy(proxy);
            store.save(updated); target.updateProfile(updated);
            out.println("Đã lưu proxy cho " + updated.label() + ". Áp dụng từ lần kết nối tiếp theo.");
        } catch (IOException | IllegalArgumentException e) { out.println("Không lưu được proxy: " + e.getMessage()); }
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
            lastStates.remove(id);
            lastNotices.remove(id);
            everOnline.remove(id);
            onlineGenerations.remove(id);
            loginCycleLogged.remove(id);
            stallTrackers.remove(id);
            recorder.removeAccount(id);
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
                if (!s.active()) loginSingle(s, false);
            }
            return;
        }

        // Allow \login <acc> [password]
        String[] parts = arg.trim().split("\\s+", 2);
        String targetArg = parts[0];
        String inlinePass = parts.length > 1 ? parts[1] : "";

        AccountSession target = resolveSession(targetArg);
        if (target == null) {
            out.println("Không tìm thấy tài khoản. Gõ '\\acc' để xem danh sách.");
            return;
        }
        if (!inlinePass.isEmpty()) {
            secrets.put(target.profile().id(), inlinePass.toCharArray());
            Profile updated = target.profile().withPassword(inlinePass);
            target.updateProfile(updated);
            try { store.save(updated); } catch (Exception ignored) {}
        }
        // Automatically switch selected to the account being logged in!
        if(commandTarget==null)selectSessionInternal(target);
        loginSingle(target, true);
    }

    private void loginSingle(AccountSession s, boolean isSelected) {
        if (s.active()) {
            out.printf("Tài khoản '%s' (%s) đang ở trạng thái: %s.%n",
                s.profile().label(), s.profile().username(), s.state().label);
            if (s.state() == AccountSession.State.CHARACTERS) {
                printCharacterSelection(s.snapshot());
            }
            return;
        }
        char[] pass = secrets.get(s.profile().id());
        if (pass == null || pass.length == 0) {
            if (s.profile().password() != null && !s.profile().password().isEmpty()) {
                pass = s.profile().password().toCharArray();
                secrets.put(s.profile().id(), pass);
            }
        }
        if (pass == null || pass.length == 0) {
            Console console = System.console();
            if (console != null) {
                pass = console.readPassword("Nhập mật khẩu cho %s (%s): ", s.profile().label(), s.profile().username());
            } else {
                out.printf("Nhập mật khẩu cho %s (%s): ", s.profile().label(), s.profile().username());
                out.flush();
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
            Profile updated = s.profile().withPassword(new String(pass));
            s.updateProfile(updated);
            try { store.save(updated); } catch (Exception ignored) {}
        }
        boolean markedLogin = loginCycleLogged.add(s.profile().id());
        try {
            everOnline.put(s.profile().id(), false);
            manager.connect(s, pass);
            if (markedLogin) {
                out.printf("[%s] Đang đăng nhập%n", s.profile().label());
                recorder.log(s, "Đang đăng nhập", true);
            }
        } catch (Exception e) {
            if (markedLogin) loginCycleLogged.remove(s.profile().id());
            out.printf("Lỗi đăng nhập: %s%n", e.getMessage());
            recorder.log(s, "❌ Lỗi đăng nhập: " + e.getMessage(), true);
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
        AccountSession selected=commandSession();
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
        // Allow selecting by index or by name (case-insensitive)
        String targetName = name.strip();
        try {
            int idx = Integer.parseInt(targetName);
            if (idx >= 0 && idx < chars.size()) {
                targetName = chars.get(idx).name();
            } else {
                out.printf("Chỉ số nhân vật không hợp lệ. Chọn từ [0..%d].%n", chars.size() - 1);
                return;
            }
        } catch (NumberFormatException ignored) {
            for (GameState.CharacterInfo c : chars) {
                if (c.name().equalsIgnoreCase(targetName)) {
                    targetName = c.name();
                    break;
                }
            }
        }

        try {
            selected.selectCharacter(snap.generation(), targetName);
            if (!targetName.equals(selected.profile().character())) {
                Profile updated = selected.profile().withCharacter(targetName);
                selected.updateProfile(updated);
                try { store.save(updated); } catch (Exception ignored) {}
            }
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
                pauseBriefly(200);
                LegacyEngine.Screen s = engine.screen();
                if (s != null) {
                    lastScreenRevision = s.revision();
                    out.println();
                    printScreen(s, out);
                    out.print(getPrompt());
                    out.flush();
                }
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
                pauseBriefly(200);
                LegacyEngine.Screen s = engine.screen();
                if (s != null) {
                    lastScreenRevision = s.revision();
                    out.println();
                    printScreen(s, out);
                    out.print(getPrompt());
                    out.flush();
                }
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
                pauseBriefly(200);
                LegacyEngine.Screen s = engine.screen();
                if (s != null) {
                    lastScreenRevision = s.revision();
                    out.println();
                    printScreen(s, out);
                    out.print(getPrompt());
                    out.flush();
                }
            }
        });
    }

    private void handleOpenAuto50Menu() {
        LegacyEngine engine=getReadyEngine();if(engine==null)return;
        engine.auto50Menu().whenComplete((v,error)->{
            if(error!=null)out.println("Lỗi mở Auto50: "+error.getMessage());
            else {LegacyEngine.Screen screen=engine.screen();lastScreenRevision=screen.revision();printScreen(screen,out);}
            out.print(getPrompt());out.flush();
        });
    }

    private void handleChoose(String arg) {
        AccountSession selected=commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }

        AccountSession.Snapshot snap = selected.snapshot();
        if (snap.state() == AccountSession.State.CHARACTERS) {
            handleSelectCharacter(arg);
            return;
        }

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
            out.println("Hiện không có menu hay tùy chọn nào đang mở. Gõ '\\menu', '\\nst', hoặc '\\tasks' để mở menu.");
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
                out.printf("%nKhông thực hiện được: %s%n%s", err.getMessage(), getPrompt());
                out.flush();
            } else {
                pauseBriefly(200);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != s.revision() && hasDisplayableContent(next)) {
                    lastScreenRevision = next.revision();
                    out.println();
                    printScreen(next, out);
                } else {
                    out.println("\nĐã thực hiện xong tùy chọn.");
                }
                out.print(getPrompt());
                out.flush();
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
        printScreen(s, out);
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
        String value = parts[1].equals("\"\"")?"":parts[1];

        try {
            if (fieldCode.startsWith("c")) {
                int cIdx = Integer.parseInt(fieldCode.substring(1));
                ChoiceField choice = findChoiceField(f,cIdx);
                if (choice == null) {
                    out.println("Không tìm thấy tùy chọn ChoiceGroup với mã này.");
                    return;
                }
                ChoiceGroup cg=choice.group();int index=choice.index();
                boolean enable = parseBoolean(value);
                if(cg.type!=2&&!enable)throw new IllegalArgumentException("Nhóm chọn một: hãy bật lựa chọn khác");
                engine.itemChanged(s.revision(),f,cg,()->cg.setSelectedIndex(index,enable)).get(10,TimeUnit.SECONDS);
                out.printf("Đã đặt [%s] %s -> %s%n", fieldCode, cg.values.get(index), enable ? "BẬT" : "TẮT");
            } else if (fieldCode.startsWith("t")) {
                int tIdx = Integer.parseInt(fieldCode.substring(1));
                TextField tf = findTextField(f, tIdx);
                if (tf == null) {
                    out.println("Không tìm thấy ô nhập TextField với mã này.");
                    return;
                }
                engine.itemChanged(s.revision(),f,tf,()->tf.setString(value)).get(10,TimeUnit.SECONDS);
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
            ChoiceField choice=findChoiceField(f,cIdx);
            if (choice == null) {
                out.println("Không tìm thấy tùy chọn ChoiceGroup với mã này.");
                return;
            }
            ChoiceGroup cg=choice.group();int index=choice.index();
            boolean enable=cg.type!=2||!cg.isSelected(index);
            engine.itemChanged(s.revision(),f,cg,()->cg.setSelectedIndex(index,enable)).get(10,TimeUnit.SECONDS);
            out.printf("Đã đặt [%s] %s -> %s%n", fieldCode, cg.values.get(index), enable ? "BẬT" : "TẮT");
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
                out.printf("%nLỗi thực hiện lệnh form: %s%n%s", err.getMessage(), getPrompt());
                out.flush();
            } else {
                pauseBriefly(200);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != s.revision() && hasDisplayableContent(next)) {
                    lastScreenRevision = next.revision();
                    out.println();
                    printScreen(next, out);
                } else {
                    out.println("\nĐã xử lý xong form.");
                }
                out.print(getPrompt());
                out.flush();
            }
        });
    }

    private void handleGameCommand(String text) {
        LegacyEngine engine = getReadyEngine();
        if (engine == null) return;
        String label=commandSession().profile().label();
        if (text.isBlank()) {
            out.println("Lệnh rỗng.");
            return;
        }

        out.printf("[%s] Gửi lệnh client: '%s'...%n", label, text);
        long oldRev = engine.screen() != null ? engine.screen().revision() : -1;

        engine.command(text).whenComplete((v, err) -> {
            if (err != null) {
                out.printf("%n[%s] Không thực hiện được lệnh '%s': %s%n%s", label, text, err.getMessage(), getPrompt());
                out.flush();
            } else {
                out.printf("%n✅ [%s] Lệnh '%s' đã được xử lý thành công.%n", label, text);
                pauseBriefly(250);
                LegacyEngine.Screen next = engine.screen();
                if (next != null && next.revision() != oldRev && hasDisplayableContent(next)) {
                    lastScreenRevision = next.revision();
                    printScreen(next, out);
                }
                out.print(getPrompt());
                out.flush();
            }
        });
    }

    private void handleNpc(String arg) {
        AccountSession selected=commandSession();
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
        AccountSession selected=commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        LegacyEngine engine = selected.legacy();
        LegacyEngine.LiveStats live = (engine != null && engine.ready()) ? engine.liveStats() : null;
        if (live != null && live.bagCapacity() > 0) {
            List<LegacyEngine.LiveItem> items = live.bag();
            out.printf("--- TÚI ĐỒ NHÂN VẬT (%d/%d ô) ---%n", items.size(), live.bagCapacity());
            out.println("SLOT | TÊN VẬT PHẨM                   | SỐ LƯỢNG | KHÓA  | CẤP | ID");
            out.println("-----+--------------------------------+----------+-------+-----+------");
            for (LegacyEngine.LiveItem item : items) {
                out.printf("%4d | %-30s | %8d | %-5s | +%-2d | %d%n",
                    item.slot(), item.name(), item.quantity(),
                    item.locked() ? "Có" : "Không", item.upgrade(), item.id());
            }
            out.println("👉 Dùng '\\use <slot>' để sử dụng vật phẩm.");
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
        AccountSession selected=commandSession();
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
        AccountSession selected=commandSession();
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

    private void handlePkNegative(String args) {
        AccountSession selected = commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready() || selected.state() != AccountSession.State.ONLINE) {
            out.printf("Tài khoản '%s' chưa vào nhân vật.%n", selected.profile().label());
            return;
        }
        String label = selected.profile().label();
        String text = args.trim();

        if (text.isEmpty()) {
            boolean enabled = engine.isPkNegativeEnabled();
            int trigger = engine.autoPkAmLevel();
            int atkMap = engine.pkAttackMapId();
            int atkZone = engine.pkAttackZone();
            LegacyEngine.LiveStats live = engine.liveStats();
            int curLevel = live != null ? live.level() : 0;

            out.printf("[%s] === CÀI ĐẶT PK ÂM (GIỮ CẤP) ===%n", label);
            out.printf("  Trạng thái PK âm       : %s%n", enabled ? "🟢 ĐANG BẬT" : "🔴 ĐANG TẮT");
            if (trigger > 0) {
                out.printf("  Cấp tự động bật PK âm  : Lv %d (Nhân vật hiện tại: Lv %d%s)%n",
                    trigger, curLevel, curLevel >= trigger ? " -> ĐÃ BẬT PK ÂM" : " -> Đang up cấp");
            } else {
                out.printf("  Cấp tự động bật PK âm  : Chưa cài đặt (0 = Tắt)%n");
            }
            out.printf("  Map/Khu đánh tăng HC   : %s, %s (chọn người <= cấp mình - 20)%n",
                atkMap >= 0 ? ("Map " + atkMap) : "Theo ID map PK (Menu ab)",
                atkZone >= 0 ? ("Khu " + atkZone) : "Theo Khu chờ pk (Menu ab)");
            out.println("👉 Cú pháp:");
            out.println("  \\pkam <cấp>           : Cài cấp tự động bật (vd: '\\pkam 49')");
            out.println("  \\pkam hunt <map> [khu]: Cài map & khu đi đánh tăng hiếu chiến (-1 = theo Menu ab)");
            out.println("  \\pkam zone <khu>      : Cài khu đi đánh tăng hiếu chiến (-1 = theo Khu chờ pk)");
            out.println("  \\pkam on / off / 0    : Bật / Tắt PK âm / Tắt tự động bật theo cấp");
            out.println("  \\cmd a                : Mở bảng cài đặt tọa độ chờ PK & map/khu đánh (Form ab)");
            return;
        }

        if (text.equalsIgnoreCase("on")) {
            try {
                engine.setPkNegative(true);
                out.printf("✅ [%s] Đã bật PK âm giữ cấp ngay lập tức.%n", label);
            } catch (Exception e) {
                out.printf("❌ [%s] Lỗi bật PK âm: %s%n", label, e.getMessage());
            }
            return;
        }

        if (text.equalsIgnoreCase("off")) {
            try {
                engine.setAutoPkAmLevel(0);
                engine.setPkNegative(false);
                out.printf("✅ [%s] Đã tắt PK âm và tắt tự động bật theo cấp.%n", label);
            } catch (Exception e) {
                out.printf("❌ [%s] Lỗi tắt PK âm: %s%n", label, e.getMessage());
            }
            return;
        }

        String[] parts = text.split("\\s+");
        if (parts.length >= 2 && (parts[0].equalsIgnoreCase("hunt") || parts[0].equalsIgnoreCase("map"))) {
            try {
                int mapId = Integer.parseInt(parts[1]);
                int zone = parts.length >= 3 ? Integer.parseInt(parts[2]) : engine.pkAttackZone();
                engine.setPkAttackLocation(mapId, zone);
                out.printf("✅ [%s] Đã cài đặt đánh tăng hiếu chiến -> %s, %s.%n",
                    label,
                    mapId >= 0 ? ("Map " + mapId) : "Theo map PK",
                    zone >= 0 ? ("Khu " + zone) : "Theo Khu chờ pk");
            } catch (Exception e) {
                out.printf("❌ [%s] Lỗi cài đặt map/khu đánh PK: %s%n", label, e.getMessage());
            }
            return;
        }
        if (parts.length == 2 && (parts[0].equalsIgnoreCase("zone") || parts[0].equalsIgnoreCase("khu"))) {
            try {
                int zone = Integer.parseInt(parts[1]);
                engine.setPkAttackLocation(engine.pkAttackMapId(), zone);
                out.printf("✅ [%s] Đã cài đặt khu đánh tăng hiếu chiến -> %s.%n",
                    label, zone >= 0 ? ("Khu " + zone) : "Theo Khu chờ pk");
            } catch (Exception e) {
                out.printf("❌ [%s] Lỗi cài đặt khu đánh PK: %s%n", label, e.getMessage());
            }
            return;
        }

        try {
            int level = Integer.parseInt(text);
            if (level < 0 || level > 130) {
                out.println("Cấp độ không hợp lệ [0..130].");
                return;
            }
            engine.setAutoPkAmLevel(level);
            if (level == 0) {
                out.printf("✅ [%s] Đã tắt tự động bật PK âm theo cấp (0).%n", label);
            } else {
                LegacyEngine.LiveStats live = engine.liveStats();
                int curLevel = live != null ? live.level() : 0;
                if (curLevel >= level) {
                    out.printf("✅ [%s] Đã cài đặt tự động bật PK âm = Lv %d. Nhân vật hiện tại Lv %d >= %d -> ĐÃ BẬT PK ÂM!%n",
                        label, level, curLevel, level);
                } else {
                    out.printf("✅ [%s] Đã cài đặt tự động bật PK âm = Lv %d. Nhân vật hiện tại Lv %d -> Đang up cấp (đến Lv %d sẽ tự động bật).%n",
                        label, level, curLevel, level);
                }
            }
        } catch (NumberFormatException e) {
            out.println("Cú pháp không hợp lệ. Gõ '\\pkam' để xem hướng dẫn hoặc '\\pkam <cấp>' (ví dụ: '\\pkam 49').");
        }
    }

    private void handleDailyQuest(String text) {
        AccountSession selected = commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready()) {
            out.println("Tài khoản chưa vào game (chưa khởi tạo LegacyEngine).");
            return;
        }
        DailyQuestRuntime dq = engine.dailyQuest();
        if (dq == null) {
            out.println("Tính năng Nhiệm vụ hằng ngày chưa sẵn sàng.");
            return;
        }

        String label = selected.profile().label();
        if (text == null || text.isBlank()) {
            out.printf("[%s] === NHIỆM VỤ HẰNG NGÀY (20 LƯỢT/NGÀY) ===%n", label);
            out.printf("  Tự động chạy theo giờ  : %s%n", dq.enabled() ? "🟢 BẬT" : "🔴 TẮT");
            out.printf("  Giờ chạy tự động       : %s (Giờ VN - Asia/Bangkok)%n", dq.scheduleTimes());
            out.printf("  Khu làm nhiệm vụ       : Khu %d%n", dq.questZone());
            out.printf("  Làng LTD khôi phục     : %s%n", dq.customHomeVillage() > 0 ? ("Map " + dq.customHomeVillage()) : "Tự động theo map treo");
            out.printf("  Trạng thái hiện tại    : %s (%s)%n", dq.isRunning() ? "🏃 ĐANG CHẠY" : "⏹ ĐÃ DỪNG", dq.currentStep());
            out.printf("  Tiến độ hôm nay        : %d/20 nhiệm vụ%n", dq.questsCompletedToday());
            out.println("👉 Cú pháp:");
            out.println("  \\nvhn start           : Chạy tiến trình làm nhiệm vụ hằng ngày ngay lập tức");
            out.println("  \\nvhn stop            : Dừng tiến trình làm nhiệm vụ");
            out.println("  \\nvhn on              : Bật tự động chạy theo khung giờ đã đặt");
            out.println("  \\nvhn off             : Tắt tự động chạy theo giờ");
            out.println("  \\nvhn time <HH:mm>    : Cài đặt giờ chạy (vd: '\\nvhn time 06:00' hoặc '06:00,12:00')");
            out.println("  \\nvhn zone <số_khu>   : Cài đặt khu làm NV (mặc định khu 18)");
            out.println("  \\nvhn menu            : Mở bảng Form cài đặt NVHN");
            return;
        }

        String sub = text.trim();
        if (sub.equalsIgnoreCase("start") || sub.equalsIgnoreCase("run")) {
            dq.start();
            out.printf("🚀 [%s] Đã khởi động chuỗi 20 nhiệm vụ hằng ngày!%n", label);
        } else if (sub.equalsIgnoreCase("stop")) {
            dq.stop();
            out.printf("⏹ [%s] Đã dừng tiến trình nhiệm vụ hằng ngày.%n", label);
        } else if (sub.equalsIgnoreCase("on")) {
            dq.setEnabled(true);
            out.printf("✅ [%s] Đã BẬT tự động làm nhiệm vụ hằng ngày theo giờ (%s).%n", label, dq.scheduleTimes());
        } else if (sub.equalsIgnoreCase("off")) {
            dq.setEnabled(false);
            out.printf("❌ [%s] Đã TẮT tự động làm nhiệm vụ hằng ngày theo giờ.%n", label);
        } else if (sub.toLowerCase(Locale.ROOT).startsWith("time ")) {
            String timeStr = sub.substring(5).strip();
            dq.setScheduleTimes(timeStr);
            out.printf("⏰ [%s] Đã cài đặt khung giờ làm NVHN: %s%n", label, dq.scheduleTimes());
        } else if (sub.toLowerCase(Locale.ROOT).startsWith("zone ")) {
            try {
                int z = Integer.parseInt(sub.substring(5).strip());
                dq.setQuestZone(z);
                out.printf("🗺 [%s] Đã cài đặt khu làm NVHN: Khu %d%n", label, dq.questZone());
            } catch (NumberFormatException e) {
                out.println("Số khu không hợp lệ. Ví dụ: '\\nvhn zone 18'");
            }
        } else if (sub.equalsIgnoreCase("menu")) {
            engine.dailyQuestMenu();
            out.printf("[%s] Đang mở Form cài đặt Nhiệm vụ hằng ngày... Gõ '\\form' để xem form.%n", label);
        } else {
            out.println("Lệnh không hợp lệ. Gõ '\\nvhn' để xem hướng dẫn cú pháp.");
        }
    }

    private void handleCave(String text) {
        AccountSession selected = commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return;
        }
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready()) {
            out.println("Tài khoản chưa vào game (chưa khởi tạo LegacyEngine).");
            return;
        }
        CaveRuntime cave = engine.cave();
        if (cave == null) {
            out.println("Tính năng Auto Hang động chưa sẵn sàng.");
            return;
        }

        String label = selected.profile().label();
        if (text == null || text.isBlank()) {
            out.printf("[%s] === AUTO HANG ĐỘNG (2 LẦN/NGÀY) ===%n", label);
            out.printf("  Tự động đi hang theo giờ : %s%n", cave.enabled() ? "🟢 BẬT" : "🔴 TẮT");
            out.printf("  2 khung giờ đi hang      : %s (Giờ VN - Asia/Bangkok)%n", cave.scheduleTimes());
            out.printf("  Vai trò đi hang          : %s%n", cave.detectIsLeader() ? "👑 TRƯỞNG NHÓM (Mở cửa hang)" : "🤝 THÀNH VIÊN (Vào theo nhóm)");
            out.printf("  Thời gian chờ thành viên : Tối đa %d giây%n", cave.maxWaitSeconds());
            out.printf("  Trạng thái hiện tại      : %s (%s)%n", cave.isRunning() ? "🏃 ĐANG CHẠY" : "⏹ ĐÃ DỪNG", cave.currentStep());
            out.printf("  Tiến độ hôm nay          : %d/2 lượt hang%n", cave.cavesCompletedToday());
            out.println("👉 Cú pháp:");
            out.println("  \\cave start             : Chạy tiến trình đi hang động ngay lập tức");
            out.println("  \\cave stop              : Dừng tiến trình hang động");
            out.println("  \\cave on                : Bật tự động đi hang theo 2 khung giờ");
            out.println("  \\cave off               : Tắt tự động đi hang theo giờ");
            out.println("  \\cave time <H1,H2>      : Cài đặt 2 mốc giờ (vd: '\\cave time 12:00,19:00')");
            out.println("  \\cave leader            : Đặt vai trò Trưởng nhóm (Mở cửa hang)");
            out.println("  \\cave member            : Đặt vai trò Thành viên (Vào theo nhóm)");
            out.println("  \\cave wait <giây>       : Cài đặt thời gian chờ tối đa (vd: '\\cave wait 30')");
            out.println("  \\cave menu              : Mở bảng Form cài đặt Hang động");
            return;
        }

        String sub = text.trim();
        if (sub.equalsIgnoreCase("start") || sub.equalsIgnoreCase("run")) {
            cave.start();
            out.printf("🚀 [%s] Đã khởi động tiến trình Hang động!%n", label);
        } else if (sub.equalsIgnoreCase("stop")) {
            cave.stop();
            out.printf("⏹ [%s] Đã dừng tiến trình Hang động.%n", label);
        } else if (sub.equalsIgnoreCase("on")) {
            cave.setEnabled(true);
            out.printf("✅ [%s] Đã BẬT tự động đi hang động theo giờ (%s).%n", label, cave.scheduleTimes());
        } else if (sub.equalsIgnoreCase("off")) {
            cave.setEnabled(false);
            out.printf("❌ [%s] Đã TẮT tự động đi hang động theo giờ.%n", label);
        } else if (sub.toLowerCase(Locale.ROOT).startsWith("time ")) {
            String timeStr = sub.substring(5).strip();
            cave.setScheduleTimes(timeStr);
            out.printf("⏰ [%s] Đã cài đặt 2 khung giờ đi hang: %s%n", label, cave.scheduleTimes());
        } else if (sub.equalsIgnoreCase("leader") || sub.equalsIgnoreCase("lead")) {
            cave.setLeader(true);
            out.printf("👑 [%s] Đã chuyển vai trò sang: TRƯỞNG NHÓM (Sẽ mở cửa hang tại NPC Kanata).%n", label);
        } else if (sub.equalsIgnoreCase("member") || sub.equalsIgnoreCase("mem")) {
            cave.setLeader(false);
            out.printf("🤝 [%s] Đã chuyển vai trò sang: THÀNH VIÊN (Sẽ vào hang theo trưởng nhóm).%n", label);
        } else if (sub.toLowerCase(Locale.ROOT).startsWith("wait ")) {
            try {
                int sec = Integer.parseInt(sub.substring(5).strip());
                cave.setMaxWaitSeconds(sec);
                out.printf("⏱ [%s] Đã đặt thời gian chờ thành viên: %d giây.%n", label, cave.maxWaitSeconds());
            } catch (NumberFormatException e) {
                out.println("Số giây không hợp lệ. Ví dụ: '\\cave wait 30'");
            }
        } else if (sub.equalsIgnoreCase("menu")) {
            engine.caveMenu();
            out.printf("[%s] Đang mở Form cài đặt Hang động... Gõ '\\form' để xem form.%n", label);
        } else if (sub.equalsIgnoreCase("claim") || sub.equalsIgnoreCase("nhanthuong")) {
            new Thread(() -> {
                try {
                    out.printf("🎁 [%s] Bắt đầu nhận thưởng tại NPC Kanata...%n", label);
                    cave.talkKanataClaimChest(true);
                } catch (Throwable t) {
                    out.printf("❌ [%s] Lỗi nhận thưởng: %s%n", label, t.getMessage());
                }
            }, "cli-claim-chest").start();
        } else if (sub.equalsIgnoreCase("moruong") || sub.equalsIgnoreCase("usechest") || sub.equalsIgnoreCase("openchest")) {
            new Thread(() -> {
                try {
                    out.printf("🎁 [%s] Bắt đầu tự động mở rương hang động...%n", label);
                    cave.autoUseCaveChests();
                } catch (Throwable t) {
                    out.printf("❌ [%s] Lỗi mở rương: %s%n", label, t.getMessage());
                }
            }, "cli-open-chest").start();
        } else {
            out.println("Lệnh không hợp lệ. Gõ '\\cave' để xem hướng dẫn cú pháp.");
        }
    }

    private void handleZone(String arg) {
        AccountSession selected=commandSession();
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
        AccountSession selected=commandSession();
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
        printScreen(s, System.out);
    }

    public static void printScreen(LegacyEngine.Screen s, PrintStream out) {
        if (s == null) return;

        if (s.form() instanceof Form f) {
            printForm(s, f, out);
            return;
        } else if (s.form() instanceof TextBox tb) {
            printTextBox(s, tb, out);
            return;
        }

        if (s.inputOwner() != null) {
            out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
            out.printf("║ NHẬP DỮ LIỆU: %-62s ║%n", s.title());
            out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
            out.printf("║ Giá trị hiện tại: %-58s ║%n", s.value());
            out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
            out.println("👉 Nhập giá trị mới trực tiếp (hoặc '\\choose 0 <giá_trị>').");
            return;
        }

        if (!s.options().isEmpty()) {
            out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
            out.printf("║ MENU CLIENT: %-63s ║%n", s.title());
            out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
            List<LegacyEngine.Option> list = s.options();
            for (int i = 0; i < list.size(); i++) {
                out.printf("║  [%2d] %-70s ║%n", i, list.get(i).label());
            }
            out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
            out.printf("👉 Gõ số thứ tự [0..%d] (hoặc '\\choose <số>') để chọn.%n", list.size() - 1);
        }
    }

    private static void printForm(LegacyEngine.Screen s, Form f, PrintStream out) {
        out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        out.printf("║ FORM CÀI ĐẶT: %-62s ║%n", f.title);
        out.println("╠══════════════════════════════════════════════════════════════════════════════╣");

        int textCount = 0,choiceCount=0;
        ChoiceGroup choiceGroup = null;

        for (Object item : f.items) {
            if (item instanceof ChoiceGroup cg) {
                choiceGroup = cg;
                out.printf("║ --- %-72s ║%n", cg.label);
                for (int i = 0; i < cg.values.size(); i++) {
                    boolean sel = cg.isSelected(i);
                    out.printf("║   [c%-2d] %-48s : [%s] ║%n",
                        choiceCount++, cg.values.get(i), sel ? "x BẬT" : "  TẮT");
                }
            } else if (item instanceof TextField tf) {
                out.printf("║   [t%-2d] %-48s : %-15s ║%n",
                    textCount++, tf.label, tf.value);
            } else if (item instanceof String str) {
                out.printf("║   • %-72s ║%n", str);
            }
        }

        out.println("╠──────────────────────────────────────────────────────────────────────────────╣");
        out.println("║ LỆNH THỰC HIỆN:                                                              ║");
        for (int i = 0; i < f.commands.size(); i++) {
            Command cmd = f.commands.get(i);
            out.printf("║   [cmd%d] %-68s ║%n", i, cmd.label);
        }
        out.println("╚══════════════════════════════════════════════════════════════════════════════╝");

        out.println("👉 CÁCH CHỈNH SỬA & LƯU FORM:");
        if (choiceGroup != null) {
            out.println("   • Đổi tùy chọn: '\\set c0 on' / '\\set c0 off' (hoặc '\\toggle c0')");
        }
        if (textCount > 0) {
            out.println("   • Điền thông số: '\\set t0 <giá_trị>' (ví dụ: \\set t0 50)");
        }
        out.println("   • Lưu lại      : '\\save' (hoặc '\\submit Lưu')");
        out.println("   • Quay lại     : '\\cancel' (hoặc '\\submit Quay lại')");
    }

    private static void printTextBox(LegacyEngine.Screen s, TextBox tb, PrintStream out) {
        out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        out.printf("║ TEXT BOX: %-66s ║%n", tb.title);
        out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
        out.printf("║ Nội dung: %-66s ║%n", tb.value);
        out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
        out.println("👉 Sửa nội dung: '\\set t0 <nội_dung>' rồi '\\save'.");
    }

    public static void printNpcMenu(GameState.View g) {
        printNpcMenu(g, System.out);
    }

    public static void printNpcMenu(GameState.View g, PrintStream out) {
        List<String> menu = g.menu();
        if (menu.isEmpty()) return;

        out.println("╔══════════════════════════════════════════════════════════════════════════════╗");
        out.println("║ MENU NPC TỪ SERVER                                                           ║");
        out.println("╠══════════════════════════════════════════════════════════════════════════════╣");
        for (int i = 0; i < menu.size(); i++) {
            out.printf("║  [%2d] %-70s ║%n", i, menu.get(i));
        }
        out.println("╚══════════════════════════════════════════════════════════════════════════════╝");
        out.printf("👉 Gõ số thứ tự [0..%d] (hoặc '\\choose <số>') để chọn.%n", menu.size() - 1);
    }

    record ChoiceField(ChoiceGroup group,int index){}
    static ChoiceField findChoiceField(Form f,int index) {
        if(index<0)return null;
        for (Object item : f.items) {
            if (item instanceof ChoiceGroup cg) {if(index<cg.values.size())return new ChoiceField(cg,index);index-=cg.values.size();}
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
        AccountSession selected=commandSession();
        if (selected == null) {
            out.println("Chưa chọn tài khoản.");
            return null;
        }
        LegacyEngine engine = selected.legacy();
        if (engine == null || !engine.ready() || selected.state() != AccountSession.State.ONLINE) {
            out.printf("Tài khoản '%s' chưa vào nhân vật (trạng thái hiện tại: %s).%n",
                selected.profile().label(), selected.state().label);
            return null;
        }
        return engine;
    }

    private void pauseBriefly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException ignored) {}
    }
}
