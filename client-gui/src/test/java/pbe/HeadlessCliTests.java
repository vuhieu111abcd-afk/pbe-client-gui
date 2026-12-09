package pbe;

import pbe.legacy.LegacyEngine;
import javax.microedition.lcdui.*;
import java.io.*;
import java.lang.reflect.Field;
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
        testMapTransitionsAndExperience();
        testMenuAndFormPrinting();
        testAuto50FormEditing();
        testCliInteraction();
        testSelectAll();
        testCloneAccountAndSettings();
        testPasswordAndAutoCharacterLogin();
        testSessionLogFileAndCleanTransitions();
        testSessionLogFiltersPublicAndSpamChatPackets();
        testConcurrentReceiveAndFlushNeverDeadlocks();
        testLegacyStderrNoiseSuppressed();
        System.out.println("PASS · " + checks + " headless CLI assertions · status, menus, forms, options, commands");
    }

    private static void testMapTransitionsAndExperience() throws Exception {
        GameState game = new GameState();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(bytes);
        data.writeByte(1);
        for (int i=0;i<5;i++) { data.writeInt(3); data.write(new byte[3]); }
        data.writeByte(1); data.writeByte(2); data.writeInt(0);
        data.writeByte(3); data.writeLong(0); data.writeLong(100); data.writeLong(200);
        game.readExperienceRequirements(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        check(game.experiencePercent(150)==25.0, "Experience subtracts earlier levels before computing percent");
        check(game.experiencePercent(100)==0.0, "New level starts at zero percent");
        check(Double.isNaN(game.experiencePercent(300)), "Missing next level is not a fabricated percent");
        check(Profile.blank().reconnect(), "New GUI profiles reconnect by default");
        check(Profile.blank().retries()==4, "New GUI profiles allow four reconnect attempts");
        Path root=Files.createTempDirectory("pbe-cli-transition-test");
        try(SessionManager manager=new SessionManager(root)) {
            HeadlessCli cli=new HeadlessCli(manager,new ProfileStore(root),root);
            var filter=HeadlessCli.class.getDeclaredMethod("shouldPrintTransition",AccountSession.Snapshot.class);
            filter.setAccessible(true);
            Profile profile=Profile.blank();
            check((boolean)filter.invoke(cli,new AccountSession.Snapshot(profile,1,AccountSession.State.ONLINE,"",game.view(),0,0,0)), "First ONLINE is shown");
            check(!(boolean)filter.invoke(cli,new AccountSession.Snapshot(profile,1,AccountSession.State.ENTERING,"Đang chuyển bản đồ",game.view(),0,0,0)), "Map transition is silent");
            check(!(boolean)filter.invoke(cli,new AccountSession.Snapshot(profile,1,AccountSession.State.ONLINE,"",game.view(),0,0,0)), "Map arrival is silent");
            check((boolean)filter.invoke(cli,new AccountSession.Snapshot(profile,2,AccountSession.State.ONLINE,"",game.view(),0,0,0)), "Reconnected ONLINE is shown");
        } finally { deleteRecursive(root); }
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

            captured.reset();
            var memory = HeadlessCli.class.getDeclaredMethod("handleMemory", String.class);
            memory.setAccessible(true);
            memory.invoke(cli, "");
            output = captured.toString(StandardCharsets.UTF_8);
            check(output.contains("LIVE MEMORY · 1 tài khoản") && output.contains("RSS hiện tại")
                    && output.contains("Heap used/committed") && output.contains("Metaspace"),
                "Live memory command reports process and JVM memory");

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

    private static void testAuto50FormEditing() throws Exception {
        Path root=Files.createTempDirectory("pbe-cli-auto50-test");
        PrintStream originalOut=System.out;
        ByteArrayOutputStream captured=new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured,true,StandardCharsets.UTF_8));
        try(SessionManager manager=new SessionManager(root)){
            Profile profile=new Profile(UUID.randomUUID(),"Auto50 test","fixture","localhost",14444,"",false,0,0);
            AccountSession session=manager.add(profile);
            LegacyEngine engine=new LegacyEngine(root.resolve("engine"),p->{},s->{});
            engine.initialize().get(10,TimeUnit.SECONDS);
            // Inject an online session without opening any network connection.
            Class<?> runType=Class.forName("pbe.AccountSession$Run");
            var constructor=runType.getDeclaredConstructor(long.class,Profile.class,char[].class);constructor.setAccessible(true);
            Object run=constructor.newInstance(0L,profile,new char[0]);
            setField(run,"legacy",engine);setField(session,"run",run);setField(session,"state",AccountSession.State.ONLINE);
            HeadlessCli cli=new HeadlessCli(manager,new ProfileStore(root),root);setField(cli,"selected",session);
            engine.command("cd50").get(10,TimeUnit.SECONDS);
            Form form=(Form)engine.screen().form();
            HeadlessCli.printScreen(engine.screen());
            check(captured.toString(StandardCharsets.UTF_8).contains("[c13] Quạt"),"CLI assigns unique IDs across both choice groups");
            check(HeadlessCli.findChoiceField(form,9).group()==form.items.get(1),"c9 targets school group, not flags");
            check(HeadlessCli.findChoiceField(form,-1)==null&&HeadlessCli.findChoiceField(form,14)==null,"Choice bounds checked");
            var set=HeadlessCli.class.getDeclaredMethod("handleSetFormField",String.class);set.setAccessible(true);
            set.invoke(cli,"c9 on");
            check(((ChoiceGroup)form.items.get(1)).getSelectedIndex()==1,"CLI selects Tiêu through second group");
            List<TextField> texts=form.items.stream().filter(i->i instanceof TextField).map(i->(TextField)i).toList();
            check(texts.get(2).getString().equals("3")&&texts.get(3).getString().equals("7"),"CLI fires school listener to update stat weights");
            set.invoke(cli,"c9 off");check(((ChoiceGroup)form.items.get(1)).getSelectedIndex()==1,"Single-choice selection cannot be unset");
            set.invoke(cli,"t4 \"\"");check(texts.get(4).getString().isEmpty(),"CLI can clear optional skill rule");
            var toggle=HeadlessCli.class.getDeclaredMethod("handleToggleFormField",String.class);toggle.setAccessible(true);
            toggle.invoke(cli,"c13");check(((ChoiceGroup)form.items.get(1)).getSelectedIndex()==5,"Toggle selects school in second group");
            set.invoke(cli,"t5 54321");
            var save=HeadlessCli.class.getDeclaredMethod("handleSaveForm");save.setAccessible(true);save.invoke(cli);
            engine.command("cd50").get(10,TimeUnit.SECONDS);form=(Form)engine.screen().form();
            check(((ChoiceGroup)form.items.get(1)).getSelectedIndex()==5,"CLI saves selected school");
            texts=form.items.stream().filter(i->i instanceof TextField).map(i->(TextField)i).toList();
            check(texts.get(4).getString().isEmpty()&&texts.get(5).getString().equals("54321"),"CLI saves empty skill rule and yen reserve");

            var handle=HeadlessCli.class.getDeclaredMethod("handleInput",String.class);handle.setAccessible(true);
            handle.invoke(cli,"\\auto50");engine.awaitIdle();
            check("Menu Auto50".equals(engine.screen().title())&&!engine.auto50Running(),"Bare auto50 command opens the menu without starting the task");
            handle.invoke(cli,"auto50 on");engine.awaitIdle();
            check(engine.auto50Running(),"auto50 on reaches the engine instead of only opening the menu");
            handle.invoke(cli,"auto50 off");engine.awaitIdle();
            check(!engine.auto50Running(),"auto50 off stops the real Auto50 task");
            handle.invoke(cli,"as50");engine.awaitIdle();
            check(engine.auto50Running(),"as50 remains a recognized toggle command");
            handle.invoke(cli,"auto50 off");engine.awaitIdle();
            setField(engine.dailyQuest(),"inProgress",true);handle.invoke(cli,"\\nvhn stop");
            check(!engine.dailyQuest().isInProgress(),"CLI nvhn stop is a user stop and clears reconnect resume state");
            engine.cave().setInCaveProgress(true);handle.invoke(cli,"\\cave stop");
            check(!engine.cave().inCaveProgress(),"CLI cave stop is a user stop and clears reconnect resume state");

            captured.reset();
            handle.invoke(cli,"\\messages");
            check(captured.toString(StandardCharsets.UTF_8).contains("Đã lưu cài đặt Auto50"),"CLI exposes native notices without opcode logging");
            Field liveField = HeadlessCli.class.getDeclaredField("liveMessages");
            liveField.setAccessible(true);
            check(liveField.getBoolean(cli), "messages command activates real-time live log mode");
            Field queueField = HeadlessCli.class.getDeclaredField("liveMessagesQueue");
            queueField.setAccessible(true);
            ConcurrentLinkedQueue<?> queue = (ConcurrentLinkedQueue<?>) queueField.get(cli);
            session.dispatchNotice("Đập đồ riêng: thử nghiệm live log");
            check(queue.contains("Đập đồ riêng: thử nghiệm live log"), "New notice is enqueued in real-time when live mode is active");
            handle.invoke(cli, "oms");
            check(!liveField.getBoolean(cli), "oms command disables real-time live log mode");
            check(queue.isEmpty(), "oms command clears pending live messages queue");
            session.dispatchNotice("Đập đồ riêng: tin nhắn sau khi tắt");
            check(queue.isEmpty(), "Notices are suppressed from live queue when live mode is off");

            // Model reaching ONLINE after a reconnect, then explicitly stopping Auto50.
            var gameField=runType.getDeclaredField("game");gameField.setAccessible(true);
            GameState game=(GameState)gameField.get(run);game.characterReady=true;game.mapReady=true;
            setField(engine,"ticking",true); // No world threads needed for this lifecycle test.
            setField(session,"resumeAuto50",true);engine.auto50Reconnect(()->{},true);
            var online=AccountSession.class.getDeclaredMethod("onlineIfReady",runType);online.setAccessible(true);online.invoke(session,run);
            var resume=AccountSession.class.getDeclaredField("resumeAuto50");resume.setAccessible(true);
            check(!resume.getBoolean(session)&&engine.auto50ResumePending(),"ONLINE consumes session resume flag while engine retains pending start");
            engine.auto50Reconnect(()->{},false);
            engine.command("as50").get(10,TimeUnit.SECONDS);

            // Verify real-time \status reads directly from LegacyEngine (0ms delay) even when GameState is stale
            engine.submit(() -> {
                Object me = engine.call(null, "aL", "a", engine.type("aL"), new Class<?>[0]);
                setLegacyField(engine, me, "aL", "a", String.class, "LiveHero");
                setLegacyField(engine, me, "aL", "n", int.class, 48);
                setLegacyField(engine, me, "aL", "b", long.class, 9876543L);
                setLegacyField(engine, me, "aL", "q", int.class, 3210);
                setLegacyField(engine, me, "aL", "s", int.class, 5000);
                setLegacyField(engine, me, "aL", "o", int.class, 1200);
                setLegacyField(engine, me, "aL", "p", int.class, 2000);
                setLegacyField(engine, me, "aL", "a", int.class, 777);
                setLegacyField(engine, me, "aL", "b", int.class, 888);
                setLegacyField(engine, null, "cG", "b", String.class, "Làng Tone");
                setLegacyField(engine, null, "cG", "a", short.class, (short) 22);
                setLegacyField(engine, null, "cG", "b", byte.class, (byte) 7);
            }).get(10, TimeUnit.SECONDS);
            captured.reset();
            handle.invoke(cli, "\\status");
            String liveOut = captured.toString(StandardCharsets.UTF_8);
            check(liveOut.contains("LiveHero") && liveOut.contains("Lv 48"), "Status reflects live character name and level immediately");
            check(liveOut.contains("Làng Tone (ID: 22) (Khu: 7)") && liveOut.contains("(X: 777, Y: 888)"), "Status reflects live map, zone, and X/Y coordinates immediately");
            check(liveOut.contains("3,210 / 5,000") || liveOut.contains("3.210 / 5.000"), "Status reflects live HP/MaxHP immediately");

            engine.command("p").get(10,TimeUnit.SECONDS);
            var fail=AccountSession.class.getDeclaredMethod("fail",runType,String.class,boolean.class);fail.setAccessible(true);fail.invoke(session,run,"fixture disconnect",true);
            check(!resume.getBoolean(session),"A stopped Auto50 is not resurrected by a later recoverable disconnect");
        }finally{System.setOut(originalOut);deleteRecursive(root);}
    }

    private static void setLegacyField(LegacyEngine engine, Object target, String cls, String name, Class<?> kind, Object value) throws Exception {
        for (var f : engine.type(cls).getDeclaredFields()) {
            if (f.getName().equals(name) && f.getType() == kind) {
                f.setAccessible(true);
                f.set(target, value);
                return;
            }
        }
        throw new NoSuchFieldException(cls + "." + name);
    }

    private static void testSelectAll() throws Exception {
        Path root=Files.createTempDirectory("pbe-cli-all-test");
        ByteArrayOutputStream captured=new ByteArrayOutputStream();
        try(SessionManager manager=new SessionManager(root)) {
            HeadlessCli cli=new HeadlessCli(manager,new ProfileStore(root),root,new PrintStream(captured,true,StandardCharsets.UTF_8));
            var input=HeadlessCli.class.getDeclaredMethod("handleInput",String.class);input.setAccessible(true);
            var prompt=HeadlessCli.class.getDeclaredMethod("getPrompt");prompt.setAccessible(true);
            input.invoke(cli,"\\select all");input.invoke(cli,"ts");
            check(captured.toString(StandardCharsets.UTF_8).contains("Chưa có tài khoản"),"Empty ALL selection is handled");
            AccountSession offline=manager.add(new Profile(UUID.randomUUID(),"Offline","offline","localhost",14444,"",false,0,0));
            List<LegacyEngine> engines=new ArrayList<>();
            Class<?> runType=Class.forName("pbe.AccountSession$Run");
            var constructor=runType.getDeclaredConstructor(long.class,Profile.class,char[].class);constructor.setAccessible(true);
            for(int i=1;i<=2;i++) {
                Profile profile=new Profile(UUID.randomUUID(),"Bot"+i,"user"+i,"localhost",14444,"Hero"+i,false,0,0);
                AccountSession session=manager.add(profile);
                LegacyEngine engine=new LegacyEngine(root.resolve("engine"+i),p->{},s->{});
                engine.initialize().get(10,TimeUnit.SECONDS);engines.add(engine);
                Object run=constructor.newInstance(0L,profile,new char[0]);
                setField(run,"legacy",engine);setField(session,"run",run);setField(session,"state",AccountSession.State.ONLINE);
                setLegacyField(engine,null,"cG","a",short.class,(short)22);
                setLegacyField(engine,null,"cG","b",byte.class,(byte)i);
            }
            input.invoke(cli,"/select ALL");
            check(prompt.invoke(cli).toString().contains("ALL (3"),"Prompt shows ALL and saved account count");
            input.invoke(cli,"ts");
            for(LegacyEngine engine:engines)engine.awaitIdle();
            check(engines.stream().allMatch(e->e.autoTaskCommand().equals("ts")),"Bare ts reaches every online account after an offline account");
            check(engines.get(0).resumeZone()==1&&engines.get(1).resumeZone()==2,"Bulk auto preserves each account's farming zone");
            check(captured.toString(StandardCharsets.UTF_8).contains("'Offline' chưa vào nhân vật"),"Offline game command reports its account");
            input.invoke(cli,"\\gm22");
            for(LegacyEngine engine:engines)engine.awaitIdle();
            check(engines.stream().allMatch(e->e.messages().contains("Đã xử lý lệnh: gm22")),"Prefixed gm<N> reaches both native engines");
            input.invoke(cli,"\\cmd p");
            for(LegacyEngine engine:engines)engine.awaitIdle();
            check(engines.stream().noneMatch(LegacyEngine::autoTaskRunning),"Explicit cmd stops auto on all accounts");
            input.invoke(cli,"\\status");
            String output=captured.toString(StandardCharsets.UTF_8);
            check(output.contains("TỔNG QUAN TÀI KHOẢN: Offline")&&output.contains("TỔNG QUAN TÀI KHOẢN: Bot1")&&output.contains("TỔNG QUAN TÀI KHOẢN: Bot2"),"Status includes all selected accounts");
            input.invoke(cli,"ky");for(LegacyEngine engine:engines)engine.awaitIdle();
            input.invoke(cli,"\\set t0 43");input.invoke(cli,"\\save");
            for(LegacyEngine engine:engines)engine.awaitIdle();
            input.invoke(cli,"ky");for(LegacyEngine engine:engines)engine.awaitIdle();
            check(engines.stream().allMatch(e->((Form)e.screen().form()).items.stream().filter(x->x instanceof TextField).map(x->(TextField)x).findFirst().orElseThrow().value.equals("43")),"Bulk forms edit and save each engine's own settings");
            input.invoke(cli,"\\del");
            check(manager.all().size()==3,"Bare delete cannot accidentally delete a stale individual selection in ALL mode");
            input.invoke(cli,"\\select Bot1");input.invoke(cli,"ts");
            for(LegacyEngine engine:engines)engine.awaitIdle();
            check(!prompt.invoke(cli).toString().contains("ALL")&&engines.get(0).autoTaskRunning()&&!engines.get(1).autoTaskRunning(),"Selecting an account exits ALL and commands stay isolated");
            input.invoke(cli,"\\select all");input.invoke(cli,"\\logout");
            check(manager.all().stream().allMatch(s->s.state()==AccountSession.State.OFFLINE),"Bare logout disconnects all selected accounts");
            var secretsField=HeadlessCli.class.getDeclaredField("secrets");secretsField.setAccessible(true);
            @SuppressWarnings("unchecked") Map<UUID,char[]> secrets=(Map<UUID,char[]>)secretsField.get(cli);
            for(AccountSession session:manager.all())secrets.put(session.profile().id(),("fixture-"+session.profile().username()).toCharArray());
            // Keep every connection queued so this test never opens a network socket.
            setField(manager,"nextLoginAt",System.currentTimeMillis()+60000);
            input.invoke(cli,"\\login");
            check(manager.all().stream().allMatch(s->s.state()==AccountSession.State.QUEUED),"Bare login queues all saved accounts");
            var runField=AccountSession.class.getDeclaredField("run");runField.setAccessible(true);
            var passField=runType.getDeclaredField("password");passField.setAccessible(true);
            for(AccountSession session:manager.all())check(Arrays.equals((char[])passField.get(runField.get(session)),secrets.get(session.profile().id())),"Bulk login uses the account's own password");
            check(prompt.invoke(cli).toString().contains("ALL (3"),"Bulk login preserves ALL mode");
            long generation=offline.snapshot().generation();input.invoke(cli,"\\login");
            check(offline.snapshot().generation()==generation,"Bulk login does not restart an already active session");
            captured.reset();input.invoke(cli,"\\status Bot2");
            check(captured.toString(StandardCharsets.UTF_8).contains("TỔNG QUAN TÀI KHOẢN: Bot2")&&!captured.toString(StandardCharsets.UTF_8).contains("TỔNG QUAN TÀI KHOẢN: Bot1"),"Explicit status target overrides ALL");
        } finally {deleteRecursive(root);}
    }

    private static void setField(Object object,String name,Object value)throws Exception {
        var field=object.getClass().getDeclaredField(name);field.setAccessible(true);field.set(object,value);
    }

    private static void testCliInteraction() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-interact-test");
        try {
            ProfileStore store = new ProfileStore(root);
            SessionManager manager = new SessionManager(root);

            // Feed commands via simulated stdin
            String inputLines = String.join("\n",
                "\\add Bot1 testuser1 secret123 --proxy 127.0.0.1:1080:proxy-test-secret",
                "\\add Bot2 testuser2 secret456 nj3.teamobi.com 14444 Hero2",
                "\\proxy 127.0.0.1:1081:custom:second-proxy-secret",
                "\\proxy",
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
                List<Profile> saved = store.load();
                check(saved.stream().allMatch(Profile::reconnect), "New CLI profiles persist reconnect enabled");
                check(saved.stream().allMatch(p->p.retries()==4), "New CLI profiles persist four reconnect attempts");
                check(saved.stream().anyMatch(p->p.label().equals("Bot2") && p.character().equals("Hero2") && p.host().equals("nj3.teamobi.com")), "Add persists preferred character alongside server and proxy");
                check(saved.stream().anyMatch(p->p.label().equals("Bot1") && p.proxy().username().equals("proxyuser") && p.proxy().password().equals("proxy-test-secret")), "Add command persists shorthand proxy");
                check(saved.stream().anyMatch(p->p.label().equals("Bot2") && p.proxy().username().equals("custom") && p.proxy().port()==1081), "Proxy command edits only selected account");
                check(!output.contains("proxy-test-secret") && !output.contains("second-proxy-secret"), "CLI status/help never prints proxy secrets");
            } finally {
                System.setOut(originalOut);
                manager.close();
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testCloneAccountAndSettings() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-clone-test");
        try {
            ProfileStore store = new ProfileStore(root);
            SessionManager manager = new SessionManager(root);

            // 1. Setup source profile acc1 with custom settings
            UUID acc1Id = UUID.randomUUID();
            Profile p1 = new Profile(acc1Id, "acc1", "user1", "nj3.teamobi.com", 14444, "Ninja1", false, 7, 3);
            store.save(p1);
            manager.add(p1);

            Path acc1Settings = root.resolve("client-settings").resolve(acc1Id.toString());
            Files.createDirectories(acc1Settings);

            // Mock saved settings in acc1: menu, lọc đồ, Auto50, đập đồ, PK âm, On/Off
            Map<String, byte[]> savedSettings = Map.of(
                "GuiExtras", "mock-gui-extras-speed-35".getBytes(StandardCharsets.UTF_8),
                "iuList", "mock-iu-list-items".getBytes(StandardCharsets.UTF_8),
                "vjvjAs50Cfg", "mock-auto50-config".getBytes(StandardCharsets.UTF_8),
                "GearSettings", "mock-gear-settings".getBytes(StandardCharsets.UTF_8),
                "vjPhongpkam", "mock-pk-negative-config".getBytes(StandardCharsets.UTF_8),
                "autoOnOff", "mock-auto-on-off".getBytes(StandardCharsets.UTF_8)
            );
            for (var entry : savedSettings.entrySet()) {
                String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)) + ".bin";
                Files.write(acc1Settings.resolve(encoded), entry.getValue());
            }

            // 2. Feed CLI commands: clone via \add, clone with proxy, \clone between existing accounts
            String inputLines = String.join("\n",
                "\\add acc5 user5 pass5 nj3.teamobi.com 14444 TenNhanVat clone acc1",
                "\\add acc6 user6 pass6 nj3.teamobi.com 14444 TenNhanVat6 clone acc1 --proxy 127.0.0.1:1080:testuser:testpass",
                "\\add acc2 user2 pass2",
                "\\clone acc1 acc2",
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
                check(output.contains("Đã thêm tài khoản 'acc5' (user5) và clone toàn bộ cài đặt từ 'acc1'"), "CLI \\add with clone acc1 succeeded");
                check(output.contains("Đã thêm tài khoản 'acc6' (user6) và clone toàn bộ cài đặt từ 'acc1'"), "CLI \\add with clone and proxy succeeded");
                check(output.contains("Đã clone cài đặt từ 'acc1' sang 'acc2'"), "CLI \\clone acc1 acc2 succeeded");

                // Check acc5 profile and settings
                AccountSession s5 = manager.all().stream().filter(s -> s.profile().label().equals("acc5")).findFirst().orElseThrow();
                check(!s5.profile().reconnect(), "acc5 cloned reconnect=false from acc1");
                check(s5.profile().retries() == 7, "acc5 cloned retries=7 from acc1");
                check(s5.profile().serverId() == 3, "acc5 cloned serverId=3 from acc1");
                check(s5.profile().proxy() == null, "acc5 has no proxy (not cloned from source)");
                check(s5.profile().character().equals("TenNhanVat"), "acc5 has preferred character");

                Path acc5Settings = root.resolve("client-settings").resolve(s5.profile().id().toString());
                check(Files.exists(acc5Settings), "acc5 client-settings directory created");
                for (var entry : savedSettings.entrySet()) {
                    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)) + ".bin";
                    Path file = acc5Settings.resolve(encoded);
                    check(Files.exists(file), "acc5 cloned setting file " + entry.getKey());
                    check(Arrays.equals(Files.readAllBytes(file), entry.getValue()), "acc5 setting content matches for " + entry.getKey());
                }

                // Check acc6 profile has proxy configured
                AccountSession s6 = manager.all().stream().filter(s -> s.profile().label().equals("acc6")).findFirst().orElseThrow();
                check(s6.profile().proxy() != null, "acc6 has proxy");
                check(s6.profile().proxy().username().equals("testuser") && s6.profile().proxy().password().equals("testpass"), "acc6 proxy credentials saved");
                check(!s6.profile().reconnect(), "acc6 cloned reconnect=false from acc1");

                // Check acc2 profile has cloned settings
                AccountSession s2 = manager.all().stream().filter(s -> s.profile().label().equals("acc2")).findFirst().orElseThrow();
                Path acc2Settings = root.resolve("client-settings").resolve(s2.profile().id().toString());
                check(Files.exists(acc2Settings), "acc2 client-settings directory created by \\clone");
                for (var entry : savedSettings.entrySet()) {
                    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)) + ".bin";
                    Path file = acc2Settings.resolve(encoded);
                    check(Files.exists(file), "acc2 cloned setting file " + entry.getKey());
                    check(Arrays.equals(Files.readAllBytes(file), entry.getValue()), "acc2 setting content matches for " + entry.getKey());
                }

                // Independence test: modifying acc5 does not affect acc1
                String extraEncoded = Base64.getUrlEncoder().withoutPadding().encodeToString("GuiExtras".getBytes(StandardCharsets.UTF_8)) + ".bin";
                Files.write(acc5Settings.resolve(extraEncoded), "modified-acc5-extras".getBytes(StandardCharsets.UTF_8));
                check(Arrays.equals(Files.readAllBytes(acc1Settings.resolve(extraEncoded)), savedSettings.get("GuiExtras")), "acc1 settings untouched when acc5 modified");

                // Persistence across restarts test
                ProfileStore store2 = new ProfileStore(root);
                List<Profile> reloaded = store2.load();
                check(reloaded.size() == 4, "All 4 profiles persisted across restarts");
                Profile reloadedAcc5 = reloaded.stream().filter(p -> p.label().equals("acc5")).findFirst().orElseThrow();
                check(!reloadedAcc5.reconnect() && reloadedAcc5.retries() == 7 && reloadedAcc5.serverId() == 3, "Reloaded acc5 preserves cloned reconnect and retries");
                check(reloadedAcc5.proxy() == null, "Reloaded acc5 has no proxy");
                Profile reloadedAcc6 = reloaded.stream().filter(p -> p.label().equals("acc6")).findFirst().orElseThrow();
                check(reloadedAcc6.proxy() != null && reloadedAcc6.proxy().username().equals("testuser"), "Reloaded acc6 preserves proxy");
            } finally {
                System.setOut(originalOut);
                manager.close();
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testPasswordAndAutoCharacterLogin() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-auto-login-test");
        try {
            ProfileStore store = new ProfileStore(root);
            SessionManager manager = new SessionManager(root);

            // 1. Thêm tài khoản qua CLI \add có điền mật khẩu fixture-secret nhưng chưa điền nhân vật
            String addScript = String.join("\n",
                "\\add bot_auto bot_auto fixture-secret",
                "\\exit",
                ""
            );
            ByteArrayInputStream in1 = new ByteArrayInputStream(addScript.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            System.setIn(in1);
            PrintStream origOut = System.out;
            System.setOut(new PrintStream(out1, true, StandardCharsets.UTF_8));
            try {
                HeadlessCli cli1 = new HeadlessCli(manager, store, root);
                cli1.run();
            } finally {
                System.setOut(origOut);
                manager.close();
            }

            // Mật khẩu chỉ tồn tại trong RAM, không được lưu bền vững vào profile.
            List<Profile> savedProfiles = store.load();
            check(savedProfiles.size() == 1, "Profile created");
            Profile p = savedProfiles.get(0);
            check("bot_auto".equals(p.label()), "Label matches");
            check(p.password().isEmpty(), "Password is not persisted into profile properties");
            check(p.character().isEmpty(), "Character initially empty");

            // 2. Khởi động lại CLI; password phải được nhập lại cho phiên mới.
            SessionManager manager2 = new SessionManager(root);
            ProfileStore store2 = new ProfileStore(root);
            for (Profile sp : store2.load()) manager2.add(sp);

            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            System.setOut(new PrintStream(out2, true, StandardCharsets.UTF_8));
            try {
                HeadlessCli cli2 = new HeadlessCli(manager2, store2, root);

                // Giữ connection ở QUEUED để không mở socket mạng
                setField(manager2, "nextLoginAt", System.currentTimeMillis() + 60000);

                var inputMethod = HeadlessCli.class.getDeclaredMethod("handleInput", String.class);
                inputMethod.setAccessible(true);
                inputMethod.invoke(cli2, "\\login 0 fixture-secret");

                AccountSession session = manager2.all().get(0);
                check(session.state() == AccountSession.State.QUEUED, "Account queued login with an explicitly supplied session password");

                var runField = AccountSession.class.getDeclaredField("run");
                runField.setAccessible(true);
                Object runObj = runField.get(session);
                var passField = runObj.getClass().getDeclaredField("password");
                passField.setAccessible(true);
                char[] usedPass = (char[]) passField.get(runObj);
                check(Arrays.equals(usedPass, "fixture-secret".toCharArray()), "Login uses the explicitly supplied in-memory password");

                // 3. Giả lập khi server trả danh sách nhân vật (State.CHARACTERS)
                var gameField = runObj.getClass().getDeclaredField("game");
                gameField.setAccessible(true);
                GameState game = (GameState) gameField.get(runObj);
                var charsField = GameState.class.getDeclaredField("characters");
                charsField.setAccessible(true);
                charsField.set(game, List.of(new GameState.CharacterInfo("HeroAuto", "Kiếm", 20)));

                var setStateMethod = AccountSession.class.getDeclaredMethod("setState", AccountSession.State.class, String.class);
                setStateMethod.setAccessible(true);
                setStateMethod.invoke(session, AccountSession.State.CHARACTERS, "Chọn nhân vật");

                // Kích hoạt một vòng quét trong watchLoop
                var watchMethod = HeadlessCli.class.getDeclaredMethod("watchLoop");
                // Chạy 1 tick của watchLoop logic
                List<GameState.CharacterInfo> chars = session.snapshot().game().characters();
                check(!chars.isEmpty() && "HeroAuto".equals(chars.get(0).name()), "Characters mock loaded");

                // Kiểm tra auto-select trong handleSelectCharacter
                var selectCharMethod = HeadlessCli.class.getDeclaredMethod("handleSelectCharacter", String.class);
                selectCharMethod.setAccessible(true);
                selectCharMethod.invoke(cli2, "HeroAuto");

                // Kiểm tra tên nhân vật đã được tự động lưu vào profile
                List<Profile> updatedProfiles = store2.load();
                Profile updated = updatedProfiles.get(0);
                check("HeroAuto".equals(updated.character()), "Character was automatically updated and persisted into profile");
                check(updated.password().isEmpty(), "Password remains absent after character settings are saved");
            } finally {
                System.setOut(origOut);
                manager2.close();
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testSessionLogFileAndCleanTransitions() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-session-log-test");
        Path logFile = root.resolve("session-log.txt");
        try {
            // 1. Ghi log phiên cũ để kiểm tra phiên mới phải xóa dữ liệu cũ & ghi đè
            Files.writeString(logFile, "OLD_SESSION_STALE_DATA_SHOULD_BE_DELETED\n", StandardCharsets.UTF_8);

            ProfileStore store = new ProfileStore(root);
            Profile acc1 = new Profile(UUID.randomUUID(), "acc5", "lv20full4", "localhost", 14444, "lv20full4", true, 4, 0);
            store.save(acc1);

            ByteArrayOutputStream cliOutBytes = new ByteArrayOutputStream();
            PrintStream cliOut = new PrintStream(cliOutBytes, true, StandardCharsets.UTF_8);

            try (SessionManager manager = new SessionManager(root)) {
                AccountSession s = manager.add(acc1);
                HeadlessCli cli = new HeadlessCli(manager, store, root, cliOut, logFile);

                // Xác nhận file log đã được ghi đè sạch ngay khi mở phiên mới
                String initialContent = Files.readString(logFile, StandardCharsets.UTF_8);
                check(!initialContent.contains("OLD_SESSION_STALE_DATA_SHOULD_BE_DELETED"),
                    "Starting a new session overwrites previous session-log.txt");
                check(initialContent.contains("acc5 (lv20full4)"),
                    "Session log contains account header for acc5");

                // 2. Bật ghi note bằng \note khi chưa bật \messages
                var inputMethod = HeadlessCli.class.getDeclaredMethod("handleInput", String.class);
                inputMethod.setAccessible(true);
                inputMethod.invoke(cli, "\\note Kiem tra NVHN map 16");

                // 3. Mô phỏng quá trình login nhiều bước + vào nhân vật + reconnect lặp lại 3 lần
                Class<?> runType = Class.forName("pbe.AccountSession$Run");
                var runCtor = runType.getDeclaredConstructor(long.class, Profile.class, char[].class);
                runCtor.setAccessible(true);
                Object run1 = runCtor.newInstance(1L, acc1, new char[0]);
                var gameField = runType.getDeclaredField("game");
                gameField.setAccessible(true);
                GameState game1 = (GameState) gameField.get(run1);
                game1.name = "lv20full4";
                game1.map = "Sông Bang";
                game1.zone = 0;
                game1.characterReady = true;
                game1.mapReady = true;

                setField(s, "run", run1);
                setField(s, "generation", 1L);

                // Giả lập login cycle qua watchLoop state handler: QUEUED -> CONNECTING -> SYNCING -> ENTERING -> ONLINE (gen 1)
                var isLoginPhase = HeadlessCli.class.getDeclaredMethod("isLoginPhase", AccountSession.Snapshot.class);
                isLoginPhase.setAccessible(true);
                var shouldPrint = HeadlessCli.class.getDeclaredMethod("shouldPrintTransition", AccountSession.Snapshot.class);
                shouldPrint.setAccessible(true);
                var printTrans = HeadlessCli.class.getDeclaredMethod("printStateTransition", AccountSession.class, AccountSession.Snapshot.class);
                printTrans.setAccessible(true);
                var loginCycleField = HeadlessCli.class.getDeclaredField("loginCycleLogged");
                loginCycleField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Set<UUID> loginCycle = (Set<UUID>) loginCycleField.get(cli);
                var recorderField = HeadlessCli.class.getDeclaredField("recorder");
                recorderField.setAccessible(true);
                SessionLogRecorder recorder = (SessionLogRecorder) recorderField.get(cli);

                // Lần đăng nhập đầu tiên: chỉ được phép phát sinh 1 dòng Đang đăng nhập + 1 dòng Đã vào nhân vật
                for (AccountSession.State st : List.of(
                        AccountSession.State.QUEUED,
                        AccountSession.State.CONNECTING,
                        AccountSession.State.HANDSHAKING,
                        AccountSession.State.AUTHENTICATING,
                        AccountSession.State.SYNCING,
                        AccountSession.State.ENTERING)) {
                    var snap = new AccountSession.Snapshot(acc1, 1L, st, "step", game1.view(), 0, 0, 0);
                    check((boolean) isLoginPhase.invoke(null, snap), st + " is treated as login phase");
                    check(!(boolean) shouldPrint.invoke(cli, snap), st + " intermediate transition is suppressed");
                    if (loginCycle.add(acc1.id())) {
                        cliOut.printf("[%s] Đang đăng nhập%n", acc1.label());
                        recorder.log(s, "Đang đăng nhập", true);
                    }
                }
                var onlineSnap1 = new AccountSession.Snapshot(acc1, 1L, AccountSession.State.ONLINE, "Đã vào lv20full4", game1.view(), 0, 0, 0);
                check((boolean) shouldPrint.invoke(cli, onlineSnap1), "First ONLINE is shown");
                printTrans.invoke(cli, s, onlineSnap1);

                // Đang treo (KHÔNG bật \messages): gửi thông báo NVHN + lặp thông báo + world chat + server alert
                s.dispatchNotice("[NVHN] Chọn 'Đi làm nhiệm vụ' tại Rikudou (Tiêu diệt 20 con tại Map 16)...");
                s.dispatchNotice("Né");
                s.dispatchNotice("Né");
                s.dispatchNotice("Server: Hành trang không đủ chỗ");
                // Mô phỏng chat thế giới (-21) qua onServerNotice không nên bị record, hoặc dispatchNotice(msg, false)
                var dispatchPrivate = AccountSession.class.getDeclaredMethod("dispatchNotice", String.class, boolean.class);
                dispatchPrivate.setAccessible(true);
                dispatchPrivate.invoke(s, "RandomPlayer: rao ban acc", false);

                // Mô phỏng reconnect 3 lần (RETRY_WAIT -> QUEUED -> RETRY_WAIT -> QUEUED -> CONNECTING -> ONLINE gen 2)
                for (int retry = 1; retry <= 3; retry++) {
                    var retrySnap = new AccountSession.Snapshot(acc1, 1L, AccountSession.State.RETRY_WAIT,
                        "Server đóng kết nối · thử lại nhanh lần " + retry + "/4 sau 7s", game1.view(), 0, 0, 0);
                    if (loginCycle.add(acc1.id())) {
                        cliOut.printf("[%s] Đang đăng nhập%n", acc1.label());
                        recorder.log(s, "Đang đăng nhập (reconnect: Server đóng kết nối)", true);
                    }
                    check(!(boolean) shouldPrint.invoke(cli, retrySnap), "RETRY_WAIT does not spam printStateTransition");
                    var qSnap = new AccountSession.Snapshot(acc1, 1L + retry, AccountSession.State.QUEUED, "Chờ kết nối", game1.view(), 0, 0, 0);
                    check(!loginCycle.add(acc1.id()), "Subsequent QUEUED during reconnect stays collapsed");
                    check(!(boolean) shouldPrint.invoke(cli, qSnap), "Subsequent QUEUED is silent");
                }
                var onlineSnap2 = new AccountSession.Snapshot(acc1, 2L, AccountSession.State.ONLINE, "Đã vào lv20full4", game1.view(), 0, 0, 0);
                check((boolean) shouldPrint.invoke(cli, onlineSnap2), "ONLINE after reconnect is shown");
                printTrans.invoke(cli, s, onlineSnap2);

                recorder.close();

                String terminalText = cliOutBytes.toString(StandardCharsets.UTF_8);
                int loginTerminalCount = terminalText.split("\\[acc5\\] Đang đăng nhập", -1).length - 1;
                int onlineTerminalCount = terminalText.split("\\[acc5\\] Đã vào nhân vật", -1).length - 1;
                check(loginTerminalCount == 2, "Terminal shows exactly 2 'Đang đăng nhập' lines (1 login + 1 reconnect cycle), got " + loginTerminalCount);
                check(onlineTerminalCount == 2, "Terminal shows exactly 2 'Đã vào nhân vật' lines (1 login + 1 reconnect), got " + onlineTerminalCount);
                check(!terminalText.contains("[NVHN] Chọn 'Đi làm nhiệm vụ'"), "Terminal stays clean from background notices when \\messages is OFF");

                String fileText = Files.readString(logFile, StandardCharsets.UTF_8);
                check(fileText.contains("Kiem tra NVHN map 16"), "Session log records user \\note");
                check(fileText.contains("TÀI KHOẢN: acc5 (lv20full4)"), "Session log groups logs under account label and username");
                int fileLoginCount = fileText.split("Đang đăng nhập", -1).length - 1;
                int fileOnlineCount = fileText.split("Đã vào nhân vật", -1).length - 1;
                check(fileLoginCount == 2, "Session log collapses login+reconnect into 2 'Đang đăng nhập' lines, got " + fileLoginCount);
                check(fileOnlineCount == 2, "Session log records 2 'Đã vào nhân vật' lines, got " + fileOnlineCount);
                check(fileText.contains("[NVHN] Chọn 'Đi làm nhiệm vụ' tại Rikudou"), "Session log records background NVHN notices when \\messages is OFF");
                check(fileText.contains("Server: Hành trang không đủ chỗ"), "Session log records server notices when \\messages is OFF");
                check(fileText.contains("Né (x2)"), "Session log collapses consecutive duplicate notices");
                check(!fileText.contains("RandomPlayer: rao ban acc"), "Session log filters noisy public player chat");

                // 4. Mở phiên mới lần nữa trên cùng file -> dữ liệu phiên cũ phải bị xóa sạch
                cliOutBytes.reset();
                HeadlessCli cli2 = new HeadlessCli(manager, store, root, cliOut, logFile);
                String restartedText = Files.readString(logFile, StandardCharsets.UTF_8);
                check(!restartedText.contains("Kiem tra NVHN map 16") && !restartedText.contains("[NVHN] Chọn 'Đi làm nhiệm vụ'"),
                    "Restarting a new session wipes old session logs before recording new ones");
                var r2Field = HeadlessCli.class.getDeclaredField("recorder");
                r2Field.setAccessible(true);
                ((SessionLogRecorder) r2Field.get(cli2)).close();
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testSessionLogFiltersPublicAndSpamChatPackets() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-chat-filter-test");
        Path logFile = root.resolve("session-log.txt");
        try {
            ProfileStore store = new ProfileStore(root);
            Profile acc = new Profile(UUID.randomUUID(), "acc1", "hjeuvua7", "localhost", 14444, "hjeuvu1", true, 4, 0);
            store.save(acc);

            PrintStream silentOut = new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
            try (SessionManager manager = new SessionManager(root)) {
                AccountSession s = manager.add(acc);
                List<String> liveSeen = Collections.synchronizedList(new ArrayList<>());
                s.addNoticeListener(liveSeen::add);
                HeadlessCli cli = new HeadlessCli(manager, store, root, silentOut, logFile);

                Class<?> runType = Class.forName("pbe.AccountSession$Run");
                var runCtor = runType.getDeclaredConstructor(long.class, Profile.class, char[].class);
                runCtor.setAccessible(true);
                Object run = runCtor.newInstance(1L, acc, new char[0]);
                setField(s, "run", run);
                setField(s, "generation", 1L);

                var receiveMethod = AccountSession.class.getDeclaredMethod("receive", runType, Protocol.Packet.class, List.class);
                receiveMethod.setAccessible(true);
                var dispatchPrivate = AccountSession.class.getDeclaredMethod("dispatchNotice", String.class, boolean.class);
                dispatchPrivate.setAccessible(true);
                Class<?> pendingType = Class.forName("pbe.AccountSession$PendingNotice");
                Field msgField = pendingType.getDeclaredField("message");
                Field recField = pendingType.getDeclaredField("recordToLog");
                msgField.setAccessible(true);
                recField.setAccessible(true);

                List<Protocol.Packet> packets = List.of(
                    // Map chat (-23), World chat (-21), Party (-20), Clan (-19) -> excluded from session log
                    Protocol.packet(-23, o -> { o.writeInt(777); o.writeUTF("ai ban xu ko"); }),
                    Protocol.packet(-21, o -> { o.writeUTF("WorldSpammer"); o.writeUTF("ban luong sll"); }),
                    Protocol.packet(-20, o -> { o.writeUTF("PartyMember"); o.writeUTF("di hang dong nao"); }),
                    Protocol.packet(-19, o -> { o.writeUTF("ClanMember"); o.writeUTF("online ko ae"); }),
                    // Ad bots abusing private PM (-22) + random stranger chat -> excluded from session log
                    Protocol.packet(-22, o -> { o.writeUTF("chanlewinu"); o.writeUTF("UyW: + Bán Xu tự động trên wed ( taphoa.ninja )"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("cxxxx11"); o.writeUTF("@74: Nsolive,net - web dctk lay ket qua csvk"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("okvqnn5834"); o.writeUTF("KO4: + Bán Expxe6x 150k/500lv + SHop bán đồ ttts, tttt"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("RandomPlayer"); o.writeUTF("alo ban oi cho xin it yen"); }),
                    // Server broadcast marquee & genuine server alert
                    Protocol.packet(-25, o -> o.writeUTF("Avatar Musik:: Nơi Này Có Anh, Love is...")),
                    Protocol.packet(-24, o -> o.writeUTF("Hành trang không đủ chỗ")),
                    // Menu 18 auto-trade handshakes via -22 -> preserved in session log
                    Protocol.packet(-22, o -> { o.writeUTF("hjeuvu2"); o.writeUTF("bán đồ dcs id141 quan tâm ib"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("i need id141"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("hjeuvu2"); o.writeUTF("xin chúc mừng id141"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("id141 67-18-120:180"); }),
                    Protocol.packet(-22, o -> { o.writeUTF("hjeuvu2"); o.writeUTF("về làng kojin 10-20 id141"); })
                );

                for (Protocol.Packet p : packets) {
                    List<Object> pending = new ArrayList<>();
                    receiveMethod.invoke(s, run, p, pending);
                    for (Object n : pending) {
                        dispatchPrivate.invoke(s, (String) msgField.get(n), (boolean) recField.get(n));
                    }
                }

                var recorderField = HeadlessCli.class.getDeclaredField("recorder");
                recorderField.setAccessible(true);
                ((SessionLogRecorder) recorderField.get(cli)).close();

                String fileText = Files.readString(logFile, StandardCharsets.UTF_8);
                check(!fileText.contains("Nhân vật #777: ai ban xu ko"), "Map chat (-23) omitted from session log");
                check(!fileText.contains("WorldSpammer: ban luong sll"), "World chat (-21) omitted from session log");
                check(!fileText.contains("PartyMember: di hang dong nao"), "Party chat (-20) omitted from session log");
                check(!fileText.contains("ClanMember: online ko ae"), "Clan chat (-19) omitted from session log");
                check(!fileText.contains("chanlewinu:"), "Ad-bot PM spam chanlewinu omitted from session log");
                check(!fileText.contains("cxxxx11:"), "Ad-bot PM spam Nsolive omitted from session log");
                check(!fileText.contains("okvqnn5834:"), "Ad-bot PM spam SHop bán đồ omitted from session log");
                check(!fileText.contains("RandomPlayer:"), "Unsolicited stranger PM omitted from session log");
                check(!fileText.contains("Avatar Musik::"), "Avatar Musik marquee omitted from session log");
                check(fileText.contains("Server: Hành trang không đủ chỗ"), "Genuine server alert kept in session log");
                check(fileText.contains("hjeuvu2: bán đồ dcs id141 quan tâm ib"), "Trade offer PM kept in session log");
                check(fileText.contains("hjeuvu1: i need id141"), "Trade request PM kept in session log");
                check(fileText.contains("hjeuvu2: xin chúc mừng id141"), "Trade winner PM kept in session log");
                check(fileText.contains("hjeuvu1: id141 67-18-120:180"), "Trade coordinates PM kept in session log");
                check(fileText.contains("hjeuvu2: về làng kojin 10-20 id141"), "Trade Kojin fallback PM kept in session log");
                check(liveSeen.stream().noneMatch(m -> m.contains("WorldSpammer: ban luong sll")),
                    "World chat excluded from live notice listeners as well");
                check(liveSeen.stream().noneMatch(m -> m.contains("chanlewinu:")),
                    "Ad-bot private chat excluded from live notice listeners as well");
                check(liveSeen.stream().anyMatch(m -> m.contains("hjeuvu1: i need id141")),
                    "Menu 18 trade PM still reaches live notice listeners");
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testConcurrentReceiveAndFlushNeverDeadlocks() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-deadlock-test-");
        Path logFile = root.resolve("session-log.txt");
        try {
            ProfileStore store = new ProfileStore(root);
            List<Profile> profiles = List.of(
                new Profile(UUID.randomUUID(), "acc6", "user6", "localhost", 14444, "char6", true, 4, 0),
                new Profile(UUID.randomUUID(), "acc5", "user5", "localhost", 14444, "char5", true, 4, 0,
                    SocksProxy.parse("127.0.0.1:1080"), "pass"),
                new Profile(UUID.randomUUID(), "acc1", "user1", "localhost", 14444, "char1", true, 4, 0)
            );
            for (Profile p : profiles) store.save(p);

            PrintStream silentOut = new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
            try (SessionManager manager = new SessionManager(root)) {
                List<AccountSession> sessions = new ArrayList<>();
                for (Profile p : profiles) sessions.add(manager.add(p));
                HeadlessCli cli = new HeadlessCli(manager, store, root, silentOut, logFile);

                var recorderField = HeadlessCli.class.getDeclaredField("recorder");
                recorderField.setAccessible(true);
                SessionLogRecorder recorder = (SessionLogRecorder) recorderField.get(cli);

                var inputMethod = HeadlessCli.class.getDeclaredMethod("handleInput", String.class);
                inputMethod.setAccessible(true);

                ExecutorService pool = Executors.newFixedThreadPool(4);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>();

                // Thread 1: hammer dispatchNotice WHILE holding session monitor (the classic lock-inversion hazard)
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 400; i++) {
                        AccountSession s = sessions.get(i % sessions.size());
                        synchronized (s) {
                            s.dispatchNotice("Server: Hành trang " + i);
                        }
                    }
                    return null;
                }));

                // Thread 2: hammer flushNow() + flushIfDirty() which reads session.snapshot() across all accounts
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        recorder.flushIfDirty();
                        recorder.flushNow();
                    }
                    return null;
                }));

                // Thread 3: hammer `acc` (handleAccountsList) concurrently
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 200; i++) {
                        inputMethod.invoke(cli, "acc");
                    }
                    return null;
                }));

                start.countDown();
                for (Future<?> f : futures) {
                    f.get(8, TimeUnit.SECONDS);
                }
                pool.shutdownNow();
                recorder.close();

                String text = Files.readString(logFile, StandardCharsets.UTF_8);
                check(text.contains("TÀI KHOẢN: acc5 (user5)"), "Concurrent stress run preserves acc5 section");
                check(text.contains("Server: Hành trang 399") || text.contains("Server: Hành trang"),
                    "Concurrent stress run records notices without deadlock");
            }
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testLegacyStderrNoiseSuppressed() throws Exception {
        Path root = Files.createTempDirectory("pbe-cli-stderr-filter-");
        Path logFile = root.resolve("session-log.txt");
        try (SessionLogRecorder recorder = new SessionLogRecorder(logFile, List.of())) {
            var factory = HeadlessCli.class.getDeclaredMethod("createLegacySystemOutStream", SessionLogRecorder.class, PrintStream.class);
            factory.setAccessible(true);
            PrintStream errStream = (PrintStream) factory.invoke(null, recorder, null);
            errStream.println("GET UPDATE_ITEM 32 bytes");
            errStream.println("java.lang.NullPointerException: Cannot invoke \"cD.a(short, byte, byte)\" because \"<local8>.b\" is null");
            errStream.println("\tat bH.a(Unknown Source)");
            errStream.println("[goMap] Map=Thung lũng Taira(ID:16)");
            errStream.println("java.lang.IllegalStateException: unexpected fatal state");
            recorder.close();

            String logText = Files.readString(logFile, StandardCharsets.UTF_8);
            check(!logText.contains("GET UPDATE_ITEM"), "Noise GET UPDATE_ITEM excluded from diagnostics");
            check(!logText.contains("cD.a(short, byte, byte)"), "Cosmetic pet NPE cD.a excluded from diagnostics");
            check(!logText.contains("at bH.a"), "Stack frame lines excluded from diagnostics");
            check(logText.contains("[goMap] Map=Thung lũng Taira(ID:16)"), "Useful [goMap] diagnostic kept");
            check(logText.contains("IllegalStateException: unexpected fatal state"), "Genuine Exception line kept in diagnostics");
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
