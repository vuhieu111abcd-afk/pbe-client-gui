package pbe;

import pbe.legacy.LegacyEngine;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Reconnect handoff without live sockets: farming, interrupted PK, failed logins and repeated reconnects. */
public final class AutoReconnectTests {
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static Object get(Object object,String name)throws Exception {
        var field=object.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(object);
    }
    private static void set(Object object,String name,Object value)throws Exception {
        var field=object.getClass().getDeclaredField(name);field.setAccessible(true);field.set(object,value);
    }
    private static void legacySet(LegacyEngine e,Object target,String cls,String name,Class<?> type,Object value)throws Exception {
        e.set(target,cls,name,type,value);
    }
    private static void location(LegacyEngine e,int map,int zone)throws Exception {
        legacySet(e,null,"cG","a",short.class,(short)map);legacySet(e,null,"cG","b",byte.class,(byte)zone);
    }
    private static Object legacyGet(LegacyEngine e,Object target,String cls,String name,Class<?> type)throws Exception {
        return e.field(target,cls,name,type);
    }
    private static void restore(LegacyEngine e)throws Exception {
        var method=LegacyEngine.class.getDeclaredMethod("resumeAutomation");method.setAccessible(true);method.invoke(e);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!e.autoTaskRunning()&&System.nanoTime()<end)Thread.sleep(10);
        e.awaitIdle();check(e.autoTaskRunning(),"Restored engine starts an auto task");
    }
    private static Object attach(AccountSession session,LegacyEngine e,long generation)throws Exception {
        Class<?> runType=Class.forName("pbe.AccountSession$Run");
        var constructor=runType.getDeclaredConstructor(long.class,Profile.class,char[].class);constructor.setAccessible(true);
        Object run=constructor.newInstance(generation,session.profile(),"fixture-secret".toCharArray());
        set(run,"legacy",e);set(session,"run",run);set(session,"generation",generation);
        set(session,"password","fixture-secret".toCharArray());set(session,"state",AccountSession.State.ENTERING);
        return run;
    }
    private static void fail(AccountSession session,Object run)throws Exception {
        var method=AccountSession.class.getDeclaredMethod("fail",run.getClass(),String.class,boolean.class);method.setAccessible(true);
        method.invoke(session,run,"fixture disconnect",true);
        ScheduledFuture<?> retry=(ScheduledFuture<?>)get(session,"retry");if(retry!=null)retry.cancel(false);
    }
    private static void lifecycle(Path root)throws Exception {
        try(SessionManager manager=new SessionManager(root)) {
            Profile profile=new Profile(UUID.randomUUID(),"Fixture","fixture","localhost",14444,"",true,4,0);
            AccountSession session=manager.add(profile);
            LegacyEngine first=new LegacyEngine(root.resolve("first"),p->{},s->{});
            first.initialize().get(10,TimeUnit.SECONDS);location(first,52,23);
            first.command("ts").get(10,TimeUnit.SECONDS);
            Object farming=legacyGet(first,null,"A","a",first.type("c"));
            Object pk=first.make("s");
            legacySet(first,null,"s","b",first.type("c"),farming);legacySet(first,null,"A","a",first.type("c"),pk);
            location(first,28,2);
            Object run=attach(session,first,1);((GameState)get(run,"game")).name="FixtureHero";
            fail(session,run);
            check(get(session,"resumeTaskCommand").equals("ts")&&(Boolean)get(session,"resumePkNegative"),"Disconnect captures both farming and unfinished PK");
            check((Integer)get(session,"resumeMapId")==52&&(Integer)get(session,"resumeZone")==23,"Disconnect preserves the original farming map and zone");
            check(get(session,"auto50Character").equals("FixtureHero"),"Farming reconnect remembers a manually selected character");
            for(int i=0;i<2;i++) {
                LegacyEngine retryEngine=new LegacyEngine(root.resolve("retry"+i),p->{},s->{});
                retryEngine.resumeAutoTask((String)get(session,"resumeTaskCommand"));
                retryEngine.resumePkNegative((Boolean)get(session,"resumePkNegative"));
                retryEngine.resumeLocation((Integer)get(session,"resumeMapId"),(Integer)get(session,"resumeZone"));
                retryEngine.initialize().get(10,TimeUnit.SECONDS);
                run=attach(session,retryEngine,i+2);fail(session,run);
            }
            check(session.state()==AccountSession.State.RETRY_WAIT&&(Boolean)get(session,"resumePkNegative")&&get(session,"resumeTaskCommand").equals("ts"),"Two failed logins retain the full recovery intent");
            LegacyEngine restored=new LegacyEngine(root.resolve("restored"),p->{},s->{});
            restored.resumeAutoTask((String)get(session,"resumeTaskCommand"));
            restored.resumePkNegative((Boolean)get(session,"resumePkNegative"));
            restored.resumeLocation((Integer)get(session,"resumeMapId"),(Integer)get(session,"resumeZone"));
            restored.initialize().get(10,TimeUnit.SECONDS);location(restored,52,23);
            run=attach(session,restored,4);
            GameState game=(GameState)get(run,"game");game.name="FixtureHero";game.characterReady=true;game.mapReady=true;
            set(restored,"ticking",true); // Keep this fixture free of combat/world threads.
            var online=AccountSession.class.getDeclaredMethod("onlineIfReady",run.getClass());online.setAccessible(true);online.invoke(session,run);
            restored.awaitIdle();restore(restored);
            check((Integer)get(session,"attempts")==0,"Successful ONLINE restores all four retry attempts");
            check(restored.pkNegativeResumePending(),"Reconnect resumes unfinished PK even before checking the experience trigger");
            Object saved=legacyGet(restored,null,"s","b",restored.type("c"));
            check(saved!=null&&(Integer)legacyGet(restored,saved,"c","a",int.class)==52&&(Integer)legacyGet(restored,saved,"c","b",int.class)==23,"Resumed PK retains a farming task with the original destination");
            fail(session,run);
            check(get(session,"resumeTaskCommand").equals("ts")&&(Boolean)get(session,"resumePkNegative")&&session.snapshot().status().contains("7s"),"A second disconnect still recovers auto and starts a fresh retry sequence");
            session.disconnect();
            check(get(session,"resumeTaskCommand").equals("")&&!(Boolean)get(session,"resumePkNegative"),"Explicit logout clears recovery intent");
        }
    }
    private static void multiDisconnectPkScenario(Path root) throws Exception {
        try (SessionManager manager = new SessionManager(root)) {
            Profile profile = new Profile(UUID.randomUUID(), "acc4", "hjeuvua10", "nj3.teamobi.com", 14444, "lv20full4", true, 4, 0);
            AccountSession session = manager.add(profile);

            // Phiên #1: Bắt đầu ts tại Map 52 Khu 23, chuyển sang PK âm tại Map 28 Khu 2
            LegacyEngine first = new LegacyEngine(root.resolve("first"), p -> {}, s -> {});
            first.initialize().get(10, TimeUnit.SECONDS);
            location(first, 52, 23);
            first.command("ts").get(10, TimeUnit.SECONDS);
            Object farming = legacyGet(first, null, "A", "a", first.type("c"));
            Object pk = first.make("s");
            legacySet(first, null, "s", "b", first.type("c"), farming);
            legacySet(first, null, "A", "a", first.type("c"), pk);
            location(first, 28, 2);
            Object run1 = attach(session, first, 1);
            ((GameState) get(run1, "game")).name = "lv20full4";
            fail(session, run1);
            check(get(session, "resumeTaskCommand").equals("ts"), "Phiên #1 saves ts command");
            check((Boolean) get(session, "resumePkNegative"), "Phiên #1 saves PK negative flag");
            check((Integer) get(session, "resumeMapId") == 52 && (Integer) get(session, "resumeZone") == 23, "Phiên #1 preserves original Map 52 Khu 23, not PK Map 28 Khu 2");

            // Phiên #2: Reconnect trung gian bị disconnect tại ENTERING / online trước khi hoàn tất
            LegacyEngine second = new LegacyEngine(root.resolve("second"), p -> {}, s -> {});
            second.resumeAutoTask((String) get(session, "resumeTaskCommand"));
            second.resumePkNegative((Boolean) get(session, "resumePkNegative"));
            second.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
            second.initialize().get(10, TimeUnit.SECONDS);
            location(second, 27, 0);
            Object run2 = attach(session, second, 2);
            ((GameState) get(run2, "game")).name = "lv20full4";
            ((GameState) get(run2, "game")).characterReady = true;
            ((GameState) get(run2, "game")).mapReady = true;
            var onlineMethod = AccountSession.class.getDeclaredMethod("onlineIfReady", run2.getClass());
            onlineMethod.setAccessible(true);
            onlineMethod.invoke(session, run2);
            fail(session, run2);
            check(get(session, "resumeTaskCommand").equals("ts"), "Phiên #2 disconnect does not lose ts command");
            check((Boolean) get(session, "resumePkNegative"), "Phiên #2 disconnect does not lose PK negative flag");
            check((Integer) get(session, "resumeMapId") == 52 && (Integer) get(session, "resumeZone") == 23, "Phiên #2 disconnect retains Map 52 Khu 23");

            // Phiên #3: Vào ONLINE tại Map 27 Khu 0, tự động gm 52 và k23, khôi phục ts
            LegacyEngine third = new LegacyEngine(root.resolve("third"), p -> {}, s -> {});
            third.resumeAutoTask((String) get(session, "resumeTaskCommand"));
            third.resumePkNegative((Boolean) get(session, "resumePkNegative"));
            third.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
            third.initialize().get(10, TimeUnit.SECONDS);
            location(third, 27, 0);
            Object run3 = attach(session, third, 3);
            GameState game3 = (GameState) get(run3, "game");
            game3.name = "lv20full4";
            game3.characterReady = true;
            game3.mapReady = true;

            ScheduledExecutorService sim = Executors.newSingleThreadScheduledExecutor();
            sim.scheduleWithFixedDelay(() -> {
                try {
                    int map = ((Short) legacyGet(third, null, "cG", "a", short.class)).intValue();
                    if (map == 27) {
                        location(third, 52, 0);
                    } else if (map == 52) {
                        int zone = ((Byte) legacyGet(third, null, "cG", "b", byte.class)).intValue();
                        if (zone == 0) location(third, 52, 23);
                    }
                } catch (Exception ignored) {}
            }, 30, 30, TimeUnit.MILLISECONDS);

            var resumeMethod = LegacyEngine.class.getDeclaredMethod("resumeAutomation");
            resumeMethod.setAccessible(true);
            resumeMethod.invoke(third);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!third.isResumeComplete() && System.nanoTime() < deadline) Thread.sleep(50);
            sim.shutdownNow();

            check(third.isResumeComplete(), "Third engine completes resume automation");
            check(third.autoTaskRunning(), "Auto task is running on third engine");
            Object s_b = legacyGet(third, null, "s", "b", third.type("c"));
            check(s_b != null, "Underlying farming task is preserved in s.b");
            check((Integer) legacyGet(third, s_b, "c", "a", int.class) == 52, "Underlying task map is 52");
            check((Integer) legacyGet(third, s_b, "c", "b", int.class) == 23, "Underlying task zone is 23");
        }
    }
    private static void fiveMinuteMaintenanceRetryScenario(Path root) throws Exception {
        try (SessionManager manager = new SessionManager(root)) {
            Profile profile = new Profile(UUID.randomUUID(), "MaintAcc", "maintuser", "localhost", 14444, "HeroMaint", true, 4, 0);
            AccountSession session = manager.add(profile);
            var failMethod = AccountSession.class.getDeclaredMethod("fail", session.getClass().getDeclaredClasses()[2].getName().endsWith("Run")
                ? session.getClass().getDeclaredClasses()[2]
                : Arrays.stream(AccountSession.class.getDeclaredClasses()).filter(c -> c.getSimpleName().equals("Run")).findFirst().orElseThrow(),
                String.class, boolean.class);
            failMethod.setAccessible(true);

            LegacyEngine first = new LegacyEngine(root.resolve("m0"), p -> {}, s -> {});
            first.initialize().get(10, TimeUnit.SECONDS);
            location(first, 67, 20);
            first.command("ts").get(10, TimeUnit.SECONDS);
            Object run = attach(session, first, 1);
            GameState g0 = (GameState) get(run, "game");
            g0.name = "HeroMaint";
            g0.characterReady = true;
            g0.mapReady = true;
            set(first, "ticking", true);
            var online = AccountSession.class.getDeclaredMethod("onlineIfReady", run.getClass());
            online.setAccessible(true);
            online.invoke(session, run);

            // 3 lượt đầu thử nhanh: 7s, 9s, 13s
            String[] expectedFast = {"7s", "9s", "13s"};
            for (int i = 0; i < 3; i++) {
                LegacyEngine eng = (i == 0) ? first : new LegacyEngine(root.resolve("fast" + i), p -> {}, s -> {});
                if (i > 0) {
                    eng.resumeAutoTask((String) get(session, "resumeTaskCommand"));
                    eng.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
                    eng.initialize().get(10, TimeUnit.SECONDS);
                    run = attach(session, eng, i + 1);
                }
                failMethod.invoke(session, run, "Máy chủ đang bảo trì", false);
                ScheduledFuture<?> r = (ScheduledFuture<?>) get(session, "retry");
                if (r != null) r.cancel(false);
                check(session.state() == AccountSession.State.RETRY_WAIT, "Fast retry #" + (i + 1) + " stays in RETRY_WAIT");
                check(session.snapshot().status().contains(expectedFast[i]), "Fast retry #" + (i + 1) + " uses " + expectedFast[i]);
            }

            // Từ lượt 4 trở đi (ví dụ lượt 4 và lượt 5 khi mất mạng dài / bảo trì): chuyển sang mỗi 5 phút / lần, KHÔNG dừng ở ATTENTION
            for (int attempt = 4; attempt <= 5; attempt++) {
                LegacyEngine eng = new LegacyEngine(root.resolve("slow" + attempt), p -> {}, s -> {});
                eng.resumeAutoTask((String) get(session, "resumeTaskCommand"));
                eng.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
                eng.initialize().get(10, TimeUnit.SECONDS);
                run = attach(session, eng, attempt);
                failMethod.invoke(session, run, "Máy chủ đang bảo trì", false);
                ScheduledFuture<?> r = (ScheduledFuture<?>) get(session, "retry");
                long delaySec = r != null ? r.getDelay(TimeUnit.SECONDS) : -1;
                if (r != null) r.cancel(false);
                check(session.state() == AccountSession.State.RETRY_WAIT, "Attempt #" + attempt + " keeps retrying in RETRY_WAIT");
                check(session.snapshot().status().contains("5 phút"), "Attempt #" + attempt + " reports 5-minute retry interval");
                check(delaySec >= 295 && delaySec <= 300, "Attempt #" + attempt + " schedules ~300s (5 minutes) delay, got " + delaySec);
                check("ts".equals(get(session, "resumeTaskCommand")) && (Integer) get(session, "resumeMapId") == 67,
                    "Attempt #" + attempt + " preserves saved farm Map 67 and ts command");
            }

            // Khi login lại thành công -> attempts reset về 0, và lần mất mạng kế tiếp lại bắt đầu từ 3 lượt nhanh (7s)!
            LegacyEngine backOnline = new LegacyEngine(root.resolve("back-online"), p -> {}, s -> {});
            backOnline.resumeAutoTask((String) get(session, "resumeTaskCommand"));
            backOnline.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
            backOnline.initialize().get(10, TimeUnit.SECONDS);
            location(backOnline, 67, 20);
            run = attach(session, backOnline, 10);
            GameState gBack = (GameState) get(run, "game");
            gBack.name = "HeroMaint";
            gBack.characterReady = true;
            gBack.mapReady = true;
            set(backOnline, "ticking", true);
            online.invoke(session, run);
            backOnline.awaitIdle();
            check((Integer) get(session, "attempts") == 0, "Login success resets attempts back to 0");

            fail(session, run);
            check(session.state() == AccountSession.State.RETRY_WAIT && session.snapshot().status().contains("lần 1/3 sau 7s"),
                "Next disconnect after recovery restarts from fast retry 1/3 (7s)");
            session.disconnect();
        }
    }
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-auto-reconnect");
        try(LegacyEngine e=new LegacyEngine(root.resolve("pk"),p->{},s->{})) {
            e.initialize().get(10,TimeUnit.SECONDS);
            location(e,52,23);e.command("ts").get(10,TimeUnit.SECONDS);
            // Model native PK taking over immediately after auto starts, with missing command metadata.
            Object farming=legacyGet(e,null,"A","a",e.type("c"));
            Object pk=e.make("s");
            legacySet(e,null,"s","b",e.type("c"),farming);legacySet(e,null,"A","a",e.type("c"),pk);
            location(e,28,2);e.resumeAutoTask("");e.resumeLocation(-1,-1);
            check(e.autoTaskCommand().equals("ts"),"PK reconnect recovers the underlying farming command");
            check(e.resumeMapId()==52&&e.resumeZone()==23,"PK reconnect takes the farming destination, not the PK map");
            check(e.pkNegativeResumePending(),"Interrupted PK is marked for recovery");
            e.command("p").get(10,TimeUnit.SECONDS);
            check(e.autoTaskCommand().isEmpty()&&!e.pkNegativeResumePending(),"Stopping auto does not recover a stale farming task from s.b");
            location(e,52,23);e.resumeAutoTask("ts");e.resumeLocation(52,23);restore(e);
            check(e.autoTaskCommand().equals("ts"),"Replaying auto retains the command for subsequent disconnects");
            lifecycle(root.resolve("lifecycle"));
            multiDisconnectPkScenario(root.resolve("multi-disconnect"));
            fiveMinuteMaintenanceRetryScenario(root.resolve("five-min-retry"));
            temporaryLockFiveMinuteRetryScenario(root.resolve("temp-lock-retry"));
            tsxResumeAndZoneFallbackScenario(root.resolve("tsx-zone-fallback"));
            burstReceiveWithoutQueueFullScenario(root.resolve("burst-receive"));
            cgPreloadAndCrossLoaderSafetyScenario(root.resolve("cg-preload"));
            queuedWatchdogAndGateTimeoutRecoveryScenario(root.resolve("queued-recovery"));
        } finally {
            try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
        }
        System.out.println("PASS · "+checks+" auto reconnect assertions");
    }

    private static void tsxResumeAndZoneFallbackScenario(Path root) throws Exception {
        Files.createDirectories(root);
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, s -> {})) {
            e.initialize().get(10, TimeUnit.SECONDS);
            location(e, 67, 0);
            for (String fName : new String[]{"zoneSwitchWaitMs", "zoneSwitchRetryDelayMs"}) {
                var fld = LegacyEngine.class.getDeclaredField(fName);
                fld.setAccessible(true);
                fld.setLong(e, fName.equals("zoneSwitchWaitMs") ? 60L : 25L);
            }
            e.resumeAutoTask("tsx 45");
            e.resumeLocation(67, 18);
            restore(e);
            Object task = legacyGet(e, null, "A", "a", e.type("c"));
            check(task != null && e.type("v").isInstance(task), "tsx 45 resume restores farming task");
            check((Integer) legacyGet(e, task, "v", "f", int.class) == 45, "Resumed tsx 45 locks monster template id 45 (never Bù nhìn 0)");
            check((Integer) legacyGet(e, task, "c", "a", int.class) == 67, "Resumed tsx 45 restores map 67 (never X=-)");
            check((Integer) legacyGet(e, task, "c", "b", int.class) == 0, "Failed zone switch during resume assigns task.c.b=0 (currentZone) instead of stalling at zone 18");
            check(e.resumeZone() == 18, "Preferred resumeZone 18 remains preserved for future remaps");
            check(e.messages().stream().anyMatch(m -> m.contains("Chuyển khu thất bại sang khu 18")), "Resume zone fallback logs failure");
        }
    }

    private static void burstReceiveWithoutQueueFullScenario(Path root) throws Exception {
        Files.createDirectories(root);
        List<String> fatals = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, s -> {}, fatals::add)) {
            e.initialize().get(10, TimeUnit.SECONDS);
            // Burst > 512 packets in tight succession while logic receive drains cleanly; must not false-disconnect.
            Protocol.Packet benign = Protocol.packet(-24, out -> out.writeUTF("burst-ping"));
            for (int i = 0; i < 1200; i++) {
                e.receive(benign);
            }
            e.awaitIdle();
            check(fatals.isEmpty(), "1200-packet burst does not falsely overflow logic receive queue: " + fatals);
        }
    }

    private static void cgPreloadAndCrossLoaderSafetyScenario(Path root) throws Exception {
        Files.createDirectories(root);
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> fatals = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root, p -> {}, events::add, fatals::add)) {
            e.initialize().get(10, TimeUnit.SECONDS);
            // Invoke liveStats/activity/isVillage from an unrelated AppClassLoader before any map/online packet arrives.
            ClassLoader saved = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(AutoReconnectTests.class.getClassLoader());
            try {
                check(!e.isVillage(67) && e.isVillage(10), "isVillage resolves safely across unrelated ContextClassLoader");
                LegacyEngine.LiveStats stats = e.liveStats();
                check(stats != null && stats.mapId() == 0, "liveStats reads pre-initialized cG without poisoning ClassLoader");
                check(e.activity() != null, "activity reads safely across unrelated ContextClassLoader");
            } finally {
                Thread.currentThread().setContextClassLoader(saved);
            }
            // Now invoke submit() touching cG directly on engine worker thread: must NOT throw NoClassDefFoundError.
            e.submit(() -> {
                String map = Objects.toString(legacyGet(e, null, "cG", "b", String.class), "");
                check(map != null, "cG static fields remain usable on pbe-logic-events");
            }).get(5, TimeUnit.SECONDS);
            e.receive(Protocol.packet(-18, out -> {
                out.writeByte(67); out.writeByte(0); out.writeByte(0); out.writeByte(0);
                out.writeUTF("Nui Ontake"); out.writeByte(0);
            }));
            e.awaitIdle();
            check(events.stream().noneMatch(m -> m.contains("NoClassDefFoundError")), "No cG initialization error in events: " + events);
            check(fatals.isEmpty(), "No fatal error after cross-loader queries: " + fatals);

            // Also verify SessionLogRecorder does not touch liveStats while QUEUED, keeping cG clean.
            try (SessionManager manager = new SessionManager(root.resolve("mgr"));
                 SessionLogRecorder recorder = new SessionLogRecorder(root.resolve("session-log.txt"), List.of())) {
                Profile p = new Profile(UUID.randomUUID(), "accTest", "userTest", "localhost", 14444, "", true, 4, 0);
                AccountSession s = manager.add(p);
                attach(s, e, 1L);
                set(s, "state", AccountSession.State.QUEUED);
                recorder.registerAccount(s);
                recorder.flushNow();
                String rendered = java.nio.file.Files.readString(root.resolve("session-log.txt"));
                check(rendered.contains("Trạng thái: QUEUED"), "SessionLogRecorder formats QUEUED header cleanly without poisoning engine");
            }
        }
    }

    private static void queuedWatchdogAndGateTimeoutRecoveryScenario(Path root) throws Exception {
        Files.createDirectories(root);
        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "test-queued-sched");
            t.setDaemon(true);
            return t;
        });
        Semaphore singlePermit = new Semaphore(1, true);
        singlePermit.acquire(); // Exhaust gate to force QUEUED stall.
        try (AccountSession session = new AccountSession(
                new Profile(UUID.randomUUID(), "accQ", "userQ", "127.0.0.1", 1, "Hero", true, 4, 0),
                sched, singlePermit, root.resolve("accq"))) {
            session.loginGateTimeoutMs = 150L;
            session.queuedTimeoutMs = 5_000L;
            session.watchdogIntervalMs = 25L;
            session.connect("secret".toCharArray());
            long deadline = System.currentTimeMillis() + 3_000L;
            while (session.state() != AccountSession.State.RETRY_WAIT && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            check(session.state() == AccountSession.State.RETRY_WAIT,
                "Exhausted loginGate breaks out of QUEUED into RETRY_WAIT instead of hanging forever, got " + session.state());
            check(session.snapshot().status().contains("Hàng chờ kết nối"),
                "QUEUED timeout records clear gate reason: " + session.snapshot().status());
        } finally {
            singlePermit.release();
        }
        // Now verify watchdog itself breaks a QUEUED stall even before loginGateTimeoutMs elapses.
        singlePermit.acquire();
        try (AccountSession watched = new AccountSession(
                new Profile(UUID.randomUUID(), "accW", "userW", "127.0.0.1", 1, "Hero", true, 4, 0),
                sched, singlePermit, root.resolve("accw"))) {
            watched.loginGateTimeoutMs = 5_000L;
            watched.queuedTimeoutMs = 80L;
            watched.watchdogIntervalMs = 25L;
            watched.connect("secret".toCharArray());
            long deadline = System.currentTimeMillis() + 3_000L;
            while (watched.state() != AccountSession.State.RETRY_WAIT && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            check(watched.state() == AccountSession.State.RETRY_WAIT,
                "Watchdog recovers stalled QUEUED phase into RETRY_WAIT, got " + watched.state());
            check(watched.snapshot().status().contains("Chờ kết nối"),
                "Watchdog QUEUED timeout reports step name cleanly: " + watched.snapshot().status());
        } finally {
            singlePermit.release();
            sched.shutdownNow();
        }
    }

    private static void temporaryLockFiveMinuteRetryScenario(Path root) throws Exception {
        String modLagLock = "Tài khoản của bạn đang bị khoá do sử dụng phiên bản mod gây lag máy chủ. Bạn chỉ có thể đăng nhập lại sau 229s";
        check(AccountSession.isTemporaryLockError(modLagLock), "Mod/lag cooldown message is recognized as temporary lock");
        check(!AccountSession.isFatalAuthError(modLagLock), "Temporary mod/lag lock is NOT treated as fatal despite mentioning 'phiên bản' and 'bị khoá'");
        check(AccountSession.isTemporaryLockError("Tài khoản đang bị khóa, vui lòng thử lại sau 10 phút"), "10-minute lock message is recognized as temporary lock");
        check(!AccountSession.isFatalAuthError("Tài khoản tạm khoá 5 phút"), "Explicit temporary lock is non-fatal");

        check(!AccountSession.isTemporaryLockError("Tài khoản của bạn đã bị khóa vĩnh viễn"), "Permanent ban is not temporary");
        check(AccountSession.isFatalAuthError("Tài khoản của bạn đã bị khóa vĩnh viễn"), "Permanent ban remains fatal");
        check(AccountSession.isFatalAuthError("Tài khoản của bạn đã bị khóa"), "Unqualified lock without cooldown remains fatal");
        check(AccountSession.isFatalAuthError("Vui lòng tải phiên bản mới"), "Actual version mismatch remains fatal");
        check(AccountSession.isFatalAuthError("Sai thông tin đăng nhập"), "Wrong password remains fatal");

        try (SessionManager manager = new SessionManager(root)) {
            Profile profile = new Profile(UUID.randomUUID(), "LockAcc", "lockuser", "localhost", 14444, "HeroLock", true, 4, 0);
            AccountSession session = manager.add(profile);

            var failMethod = AccountSession.class.getDeclaredMethod("fail",
                Arrays.stream(AccountSession.class.getDeclaredClasses()).filter(c -> c.getSimpleName().equals("Run")).findFirst().orElseThrow(),
                String.class, boolean.class);
            failMethod.setAccessible(true);

            // Even on attempt #1 (everOnline=false), receiving a temporary lock message must schedule a 5-minute check (not 7s fast retry, not ATTENTION).
            LegacyEngine first = new LegacyEngine(root.resolve("lock1"), p -> {}, s -> {});
            first.initialize().get(10, TimeUnit.SECONDS);
            location(first, 67, 20);
            first.command("ts").get(10, TimeUnit.SECONDS);
            Object run = attach(session, first, 1);
            set(session, "state", AccountSession.State.AUTHENTICATING);
            failMethod.invoke(session, run, modLagLock, !AccountSession.isFatalAuthError(modLagLock));
            ScheduledFuture<?> r1 = (ScheduledFuture<?>) get(session, "retry");
            long delay1 = r1 != null ? r1.getDelay(TimeUnit.SECONDS) : -1;
            if (r1 != null) r1.cancel(false);
            check(session.state() == AccountSession.State.RETRY_WAIT, "Temporary lock on attempt #1 enters RETRY_WAIT instead of ATTENTION");
            check(delay1 >= 295 && delay1 <= 300, "Temporary lock immediately schedules ~300s (5 minutes) wait, got " + delay1);
            check("ts".equals(get(session, "resumeTaskCommand")) && (Integer) get(session, "resumeMapId") == 67,
                "Temporary lock preserves farming resume intent");

            // Simulate repeated 5-minute lock checks (e.g., 10-minute lock across attempts #2 and #3) before finally unlocking.
            for (int attempt = 2; attempt <= 3; attempt++) {
                LegacyEngine retryEng = new LegacyEngine(root.resolve("lock" + attempt), p -> {}, s -> {});
                retryEng.resumeAutoTask((String) get(session, "resumeTaskCommand"));
                retryEng.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
                retryEng.initialize().get(10, TimeUnit.SECONDS);
                run = attach(session, retryEng, attempt);
                set(session, "state", AccountSession.State.AUTHENTICATING);
                failMethod.invoke(session, run, modLagLock, !AccountSession.isFatalAuthError(modLagLock));
                ScheduledFuture<?> r = (ScheduledFuture<?>) get(session, "retry");
                long delay = r != null ? r.getDelay(TimeUnit.SECONDS) : -1;
                if (r != null) r.cancel(false);
                check(session.state() == AccountSession.State.RETRY_WAIT, "Temporary lock attempt #" + attempt + " keeps checking in RETRY_WAIT");
                check(delay >= 295 && delay <= 300, "Temporary lock attempt #" + attempt + " keeps 5-minute interval, got " + delay);
            }

            // Once unlocked, entering ONLINE resets attempts to 0 and recovers automation.
            LegacyEngine unlocked = new LegacyEngine(root.resolve("unlocked"), p -> {}, s -> {});
            unlocked.resumeAutoTask((String) get(session, "resumeTaskCommand"));
            unlocked.resumeLocation((Integer) get(session, "resumeMapId"), (Integer) get(session, "resumeZone"));
            unlocked.initialize().get(10, TimeUnit.SECONDS);
            location(unlocked, 67, 20);
            run = attach(session, unlocked, 4);
            GameState g = (GameState) get(run, "game");
            g.name = "HeroLock";
            g.characterReady = true;
            g.mapReady = true;
            set(unlocked, "ticking", true);
            var online = AccountSession.class.getDeclaredMethod("onlineIfReady", run.getClass());
            online.setAccessible(true);
            online.invoke(session, run);
            unlocked.awaitIdle();
            check(session.state() == AccountSession.State.ONLINE && (Integer) get(session, "attempts") == 0,
                "Unlocking and entering ONLINE succeeds and resets attempts");

            // Fresh session encountering recoverable network EOF during AUTHENTICATING also retries rather than stopping at ATTENTION.
            session.disconnect();
            LegacyEngine fresh = new LegacyEngine(root.resolve("fresh"), p -> {}, s -> {});
            fresh.initialize().get(10, TimeUnit.SECONDS);
            Object freshRun = attach(session, fresh, 5);
            set(session, "everOnline", false);
            set(session, "state", AccountSession.State.AUTHENTICATING);
            failMethod.invoke(session, freshRun, "Server đóng kết nối", true);
            ScheduledFuture<?> rf = (ScheduledFuture<?>) get(session, "retry");
            if (rf != null) rf.cancel(false);
            check(session.state() == AccountSession.State.RETRY_WAIT, "Fresh login socket drop during AUTHENTICATING retries in RETRY_WAIT");
            session.disconnect();
        }
    }
}
