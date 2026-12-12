package pbe.legacy;

import pbe.Protocol;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Exercises the original PK task at the death/experience boundary without a server. */
public final class PkRecoveryTests {
    private static int checks;
    private static void check(boolean condition,String message){checks++;if(!condition)throw new AssertionError(message);}
    private static void tick(LegacyEngine e,Object pk)throws Exception {
        e.submit(()->e.call(pk,"s","m",void.class,new Class<?>[0])).get(10,TimeUnit.SECONDS);
    }
    private static void revive(LegacyEngine e,Object pk,List<Protocol.Packet> packets)throws Exception {
        packets.clear();
        CompletableFuture<Void> tick=e.submit(()->e.call(pk,"s","m",void.class,new Class<?>[0]));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(!tick.isDone()&&packets.stream().noneMatch(p->p.command()==-9)&&System.nanoTime()<deadline)Thread.sleep(10);
        check(packets.stream().anyMatch(p->p.command()==-9),"PK death requests revival");
        while(!tick.isDone()&&!Boolean.TRUE.equals(e.field(null,"cG","b",boolean.class))&&System.nanoTime()<deadline)Thread.sleep(10);
        e.call(null,"cG","j",void.class,new Class<?>[0]);
        tick.get(10,TimeUnit.SECONDS);
    }
    private static boolean attacks(List<Protocol.Packet> packets) {
        return packets.stream().anyMatch(p->p.command()==61&&Arrays.equals(p.bytes(),new byte[]{0,0,0,42}));
    }
    private static void cycles(Path root)throws Exception {
        List<Protocol.Packet> packets=new CopyOnWriteArrayList<>();
        List<String> messages=new CopyOnWriteArrayList<>();
        try(LegacyEngine e=new LegacyEngine(root,packets::add,messages::add)) {
            e.initialize().get(10,TimeUnit.SECONDS);
            Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
            Object pk=e.make("s");
            Object farming=e.make("v");
            e.set(null,"s","b",e.type("c"),farming);
            e.set(null,"A","a",e.type("c"),pk);
            e.set(null,"bP","a",long[].class,new long[]{1000});
            e.set(me,"aL","n",int.class,0);e.set(me,"aL","c",long.class,0L);
            e.set(me,"aL","a",int.class,100);e.set(me,"aL","b",int.class,216);
            Object bag=java.lang.reflect.Array.newInstance(e.type("aS"),20);
            e.set(me,"aL","a",bag.getClass(),bag);
            e.set(null,"A","o",boolean.class,false);
            e.set(null,"ab","a",int.class,20);e.set(null,"ab","b",int.class,23);
            e.set(null,"ab","c",int.class,2);e.set(null,"cG","a",short.class,(short)2);
            e.set(null,"ab","d",int.class,100);e.set(null,"ab","e",int.class,216);
            Object skill=e.make("bi");
            e.set(skill,"bi","f",int.class,1);e.set(null,"c","a",e.type("bi"),skill);
            e.set(me,"aL","a",e.type("bi"),skill);
            Object enemy=e.make("aL");
            e.set(enemy,"aL","h",int.class,42);e.set(enemy,"aL","q",int.class,100);
            e.set(enemy,"aL","a",int.class,100);e.set(enemy,"aL","b",int.class,216);
            @SuppressWarnings("unchecked") Vector<Object> players=(Vector<Object>)e.field(null,"bP","j",e.type("cv"));
            players.add(enemy);
            for(int round=0;round<2;round++) {
                e.set(me,"aL","q",int.class,100);e.set(me,"aL","f",int.class,0);
                e.set(me,"aL","b",byte.class,(byte)11);e.set(null,"cG","b",byte.class,(byte)23);
                e.set(null,"A","l",long.class,System.currentTimeMillis());
                tick(e,pk);
                for(int death=1;death<=4;death++) {
                    e.set(null,"cG","b",byte.class,(byte)23);
                    e.set(me,"aL","q",int.class,0);e.set(me,"aL","f",int.class,14);
                    e.set(me,"aL","b",byte.class,(byte)0);
                    revive(e,pk,packets);
                    if(death==1)revive(e,pk,packets);
                    check(messages.stream().filter(s->s.contains("đã chờ PK")).count()==round*4+death,"Repeated ticks of one corpse count only once");
                    e.set(me,"aL","q",int.class,100);e.set(me,"aL","f",int.class,0);
                    e.set(null,"cG","b",byte.class,(byte)20);e.set(null,"s","e",long.class,0L);
                    packets.clear();tick(e,pk);
                    check(attacks(packets)==(death==4),"Recharge attacks only after four waiting deaths, round="+round+", death="+death);
                }
            }
            // Restarting the reusable native task must discard a partially completed waiting cycle.
            e.set(me,"aL","b",byte.class,(byte)11);e.set(null,"cG","b",byte.class,(byte)23);tick(e,pk);
            e.submit(()->e.call(pk,"s","n",void.class,new Class<?>[0])).get(10,TimeUnit.SECONDS);
            e.set(me,"aL","b",byte.class,(byte)0);e.set(null,"cG","b",byte.class,(byte)20);
            e.set(null,"s","e",long.class,0L);packets.clear();tick(e,pk);
            check(attacks(packets),"Starting PK again resets the waiting phase on the same task instance");
            long counted=messages.stream().filter(s->s.contains("đã chờ PK")).count();
            e.set(me,"aL","q",int.class,0);e.set(me,"aL","f",int.class,14);revive(e,pk,packets);
            check(messages.stream().filter(s->s.contains("đã chờ PK")).count()==counted,"Dying while charging PK does not consume a waiting turn");
            e.set(me,"aL","q",int.class,100);e.set(me,"aL","f",int.class,0);
            // Sufficient negative experience ends PK before four waiting deaths.
            e.set(me,"aL","b",byte.class,(byte)11);e.set(null,"cG","b",byte.class,(byte)23);tick(e,pk);
            e.set(me,"aL","q",int.class,0);e.set(me,"aL","f",int.class,14);revive(e,pk,packets);
            e.set(me,"aL","c",long.class,150L);
            e.set(me,"aL","q",int.class,100);e.set(me,"aL","f",int.class,0);tick(e,pk);
            check(e.field(null,"A","a",e.type("c"))==pk,"Exactly 15% debt keeps the native completion threshold");
            e.set(me,"aL","c",long.class,160L);tick(e,pk);
            check(e.field(null,"A","a",e.type("c"))==farming,"Finish as soon as negative experience exceeds 15%, without waiting for four deaths");
        }
    }
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-pk-recovery");
        try {
            for(long debt:new long[]{100,160}) {
                List<Protocol.Packet> packets=new CopyOnWriteArrayList<>();
                try(LegacyEngine e=new LegacyEngine(root.resolve("debt-"+debt),packets::add,s->{})) {
                    e.initialize().get(10,TimeUnit.SECONDS);
                    Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
                    Object pk=e.make("s");
                    Object farming=e.make("v");
                    e.set(null,"bP","a",long[].class,new long[]{1000});
                    e.set(me,"aL","n",int.class,0);
                    e.set(me,"aL","c",long.class,debt);
                    e.set(me,"aL","q",int.class,0);
                    e.set(me,"aL","f",int.class,14);
                    e.set(null,"aL","R",boolean.class,false);
                    e.set(null,"A","o",boolean.class,false);
                    e.set(farming,"c","a",int.class,66);
                    e.set(farming,"c","b",int.class,18);
                    e.set(null,"s","b",e.type("c"),farming);
                    e.set(null,"A","a",e.type("c"),pk);
                    CompletableFuture<Void> tick=e.submit(()->e.call(pk,"s","m",void.class,new Class<?>[0]));
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                    while(!tick.isDone()&&packets.stream().noneMatch(p->p.command()==-9)&&System.nanoTime()<deadline)Thread.sleep(10);
                    check(packets.stream().anyMatch(p->p.command()==-9),"Dead PK task requests revival even at debt="+debt+" with Remap disabled");
                    // Wake the native map wait as a server map acknowledgement would.
                    while(!tick.isDone()&&!Boolean.TRUE.equals(e.field(null,"cG","b",boolean.class))&&System.nanoTime()<deadline)Thread.sleep(10);
                    e.call(null,"cG","j",void.class,new Class<?>[0]);
                    tick.get(10,TimeUnit.SECONDS);
                    check(e.field(null,"A","a",e.type("c"))==pk,"Keep the PK task until the character revives");
                    if(debt>150) {
                        e.set(me,"aL","q",int.class,100);
                        e.set(me,"aL","f",int.class,0);
                        e.submit(()->e.call(pk,"s","m",void.class,new Class<?>[0])).get(10,TimeUnit.SECONDS);
                        check(e.field(null,"A","a",e.type("c"))==farming,"Restore the previous farming task after revival and PK completion");
                        check((Integer)e.field(farming,"c","a",int.class)==66&&(Integer)e.field(farming,"c","b",int.class)==18,"Preserve the farming map and zone");
                    }
                }
            }
            cycles(root.resolve("cycles"));
            resumeThresholds(root.resolve("resume-thresholds"));
            autoTriggerTests(root.resolve("auto-trigger"));
            huntSeparateMapLevelGapAndTargetSwitchTests(root.resolve("hunt-separate"));
            nullPartyWaypointsAndSkillFallbackTests(root.resolve("hunt-edge"));
            cmd3PlayerDiscoveryAcrossTemplateCacheAccountsTest(root.resolve("cmd3-cache"));
            System.out.println("PASS · "+checks+" PK recovery assertions · revival, four-death cycles, reset, farming target, hunt map/zone, level gap & cmd3 discovery");
        } finally {
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    private static void resumeThresholds(Path root)throws Exception {
        try(LegacyEngine e=new LegacyEngine(root.resolve("above-15"),p->{},s->{})){
            e.initialize().get(10,TimeUnit.SECONDS);
            Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
            e.set(null,"bP","a",long[].class,new long[]{1000});
            e.set(me,"aL","n",int.class,0);
            e.set(me,"aL","c",long.class,160L);
            e.set(me,"aL","q",int.class,100);
            e.set(me,"aL","s",int.class,100);
            e.set(me,"aL","f",int.class,0);
            e.set(null,"cG","a",short.class,(short)52);
            e.set(null,"cG","b",byte.class,(byte)23);
            e.resumeAutoTask("ts");
            e.resumeLocation(52,23);
            e.resumePkNegative(true);

            var resumeMethod=LegacyEngine.class.getDeclaredMethod("resumeAutomation");
            resumeMethod.setAccessible(true);
            resumeMethod.invoke(e);

            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(!e.isResumeComplete()&&System.nanoTime()<deadline)Thread.sleep(20);

            check(e.isResumeComplete(),"Resume complete when debt > 15%");
            check(!e.pkNegativeResumePending(),"PK negative pending flag is cleared when debt > 15%");
            Object activeTask=e.field(null,"A","a",e.type("c"));
            check(activeTask!=null&&e.type("v").isInstance(activeTask),"Active task is farming task directly when debt > 15%");
        }
        try(LegacyEngine e=new LegacyEngine(root.resolve("below-15"),p->{},s->{})){
            e.initialize().get(10,TimeUnit.SECONDS);
            Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
            e.set(null,"bP","a",long[].class,new long[]{1000});
            e.set(me,"aL","n",int.class,0);
            e.set(me,"aL","c",long.class,100L);
            e.set(me,"aL","q",int.class,100);
            e.set(me,"aL","s",int.class,100);
            e.set(me,"aL","f",int.class,0);
            e.set(null,"cG","a",short.class,(short)52);
            e.set(null,"cG","b",byte.class,(byte)23);
            e.resumeAutoTask("ts");
            e.resumeLocation(52,23);
            e.resumePkNegative(true);

            var resumeMethod=LegacyEngine.class.getDeclaredMethod("resumeAutomation");
            resumeMethod.setAccessible(true);
            resumeMethod.invoke(e);

            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(!e.isResumeComplete()&&System.nanoTime()<deadline)Thread.sleep(20);

            check(e.isResumeComplete(),"Resume complete when debt <= 15%");
            Object activeTask=e.field(null,"A","a",e.type("c"));
            check(activeTask!=null&&e.type("s").isInstance(activeTask),"Active task is wrapped in PK task when debt <= 15%");
            Object s_b=e.field(null,"s","b",e.type("c"));
            check(s_b!=null&&e.type("v").isInstance(s_b),"Underlying farming task is preserved in s.b when debt <= 15%");
            check((Integer)e.field(s_b,"c","a",int.class)==52,"Underlying task map is 52");
            check((Integer)e.field(s_b,"c","b",int.class)==23,"Underlying task zone is 23");
        }
    }
    private static void autoTriggerTests(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> messages = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root.resolve("trigger"), packets::add, messages::add)) {
            e.initialize().get(10, TimeUnit.SECONDS);
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            e.set(me, "aL", "n", int.class, 45);

            // Initially auto level is 0 and PK negative is false
            check(e.autoPkAmLevel() == 0, "Default auto PK am level is 0");
            check(!e.isPkNegativeEnabled(), "Default PK negative is disabled");

            // Set auto level to 49 for character at level 45
            e.setAutoPkAmLevel(49);
            check(e.autoPkAmLevel() == 49, "Auto level set to 49");
            check(!e.isPkNegativeEnabled(), "Character at lv 45 (< 49) keeps PK negative disabled to level up");
            check(messages.stream().anyMatch(m -> m.contains("Cài đặt tự động bật khi đạt cấp 49") && m.contains("Tắt PK âm")),
                "Notice emitted when auto level set below current level");

            // Character advances to level 48 (still < 49)
            e.set(me, "aL", "n", int.class, 48);
            e.checkAutoPkAmLevel();
            check(!e.isPkNegativeEnabled(), "Character at lv 48 (< 49) still has PK negative disabled");

            // Character reaches level 49 -> Auto triggers PK âm!
            e.set(me, "aL", "n", int.class, 49);
            e.checkAutoPkAmLevel();
            check(e.isPkNegativeEnabled(), "Character reaching lv 49 automatically activates PK negative");
            check(messages.stream().anyMatch(m -> m.contains("đã đạt cấp 49") && m.contains("Tự động bật PK âm giữ cấp")),
                "Notice emitted upon automatic activation at level 49");

            // Test command pkam off disables both
            e.command("pkam off").get(10, TimeUnit.SECONDS);
            check(!e.isPkNegativeEnabled(), "Command 'pkam off' disables PK negative");
            check(e.autoPkAmLevel() == 0, "Command 'pkam off' resets auto level trigger to 0");

            // Test command pkam 49 when already level 49
            e.command("pkam 49").get(10, TimeUnit.SECONDS);
            check(e.autoPkAmLevel() == 49, "Command 'pkam 49' sets auto level to 49");
            check(e.isPkNegativeEnabled(), "Command 'pkam 49' on lv 49 character immediately activates PK negative");

            // Test persistence across reload
            e.flush();
        }

        // Re-open engine on same root to verify persistence
        try (LegacyEngine e2 = new LegacyEngine(root.resolve("trigger"), packets::add, messages::add)) {
            e2.initialize().get(10, TimeUnit.SECONDS);
            check(e2.autoPkAmLevel() == 49, "Auto PK am level persists across restart/re-init");
        }

        // Test Form ab enhancement with [t6]
        try (LegacyEngine e3 = new LegacyEngine(root.resolve("form-ab"), packets::add, messages::add)) {
            e3.initialize().get(10, TimeUnit.SECONDS);
            e3.setAutoPkAmLevel(49);
            // Open form ab
            e3.command("a").get(10, TimeUnit.SECONDS);
            LegacyEngine.Screen s = e3.screen();
            check(s != null && s.form() != null, "Form ab is opened");
            javax.microedition.lcdui.Form f = (javax.microedition.lcdui.Form) s.form();
            check("Menu pk âm kinh nghiệm".equals(f.title), "Form ab title matches");
            boolean foundTf = false;
            for (Object item : f.items) {
                if (item instanceof javax.microedition.lcdui.TextField tf && tf.label != null && tf.label.contains("Cấp tự động")) {
                    foundTf = true;
                    check("49".equals(tf.getString()), "Enhanced form field has initial value 49");
                    break;
                }
            }
            check(foundTf, "Form ab contains enhanced TextField for auto level");
        }
    }

    private static boolean attacksTarget(List<Protocol.Packet> packets, int targetId) {
        return packets.stream().anyMatch(p ->
            p.command() == 61 && p.bytes().length == 4
                && java.nio.ByteBuffer.wrap(p.bytes()).getInt() == targetId);
    }

    private static void huntSeparateMapLevelGapAndTargetSwitchTests(Path root) throws Exception {
        check(PkNegativeRuntime.isLevelEligible(50, 30, 72, 5), "Level 30 is eligible for Lv 50 attacker (gap == 20)");
        check(PkNegativeRuntime.isLevelEligible(50, 15, 72, 5), "Level 15 is eligible for Lv 50 attacker (gap > 20)");
        check(!PkNegativeRuntime.isLevelEligible(50, 31, 72, 5), "Level 31 is rejected for Lv 50 attacker (gap < 20)");
        check(!PkNegativeRuntime.isLevelEligible(50, 0, 72, 5), "Level 0 unloaded player is rejected");
        check(PkNegativeRuntime.resolveAttackMap(72, 2) == 72, "Configured attack map overrides wait map");
        check(PkNegativeRuntime.resolveAttackMap(-1, 2) == 2, "Unset attack map falls back to wait map");
        check(PkNegativeRuntime.resolveAttackZone(5, 20) == 5, "Configured attack zone overrides legacy zone");
        check(PkNegativeRuntime.resolveAttackZone(-1, 20) == 20, "Unset attack zone falls back to legacy zone");

        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> messages = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root.resolve("sim"), packets::add, messages::add)) {
            e.initialize().get(10, TimeUnit.SECONDS);
            e.command("pkam hunt 72 5").get(10, TimeUnit.SECONDS);
            check(e.pkAttackMapId() == 72 && e.pkAttackZone() == 5, "Command 'pkam hunt 72 5' sets attack map & zone");

            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            Object pk = e.make("s");
            e.set(null, "A", "a", e.type("c"), pk);
            long[] expTable = new long[100];
            expTable[50] = 1000;
            e.set(null, "bP", "a", long[].class, expTable);
            e.set(me, "aL", "h", int.class, 1);
            e.set(me, "aL", "n", int.class, 50);
            e.set(me, "aL", "c", long.class, 0L);
            e.set(me, "aL", "b", byte.class, (byte) 0);
            e.set(me, "aL", "q", int.class, 100);
            e.set(me, "aL", "f", int.class, 0);
            e.set(me, "aL", "a", int.class, 100);
            e.set(me, "aL", "b", int.class, 216);
            Object bag = java.lang.reflect.Array.newInstance(e.type("aS"), 20);
            e.set(me, "aL", "a", bag.getClass(), bag);

            // Wait spot (map 2, waitZone 23, 100, 216) vs separate hunt spot (map 72, zone 5).
            e.set(null, "ab", "a", int.class, 20);
            e.set(null, "ab", "b", int.class, 23);
            e.set(null, "ab", "c", int.class, 2);
            e.set(null, "ab", "d", int.class, 100);
            e.set(null, "ab", "e", int.class, 216);
            e.set(null, "cG", "a", short.class, (short) 72);
            e.set(null, "cG", "b", byte.class, (byte) 5);

            Object skill = e.make("bi");
            e.set(skill, "bi", "f", int.class, 1);
            e.set(null, "c", "a", e.type("bi"), skill);
            e.set(me, "aL", "a", e.type("bi"), skill);

            Object tooHigh = e.make("aL");
            e.set(tooHigh, "aL", "h", int.class, 101);
            e.set(tooHigh, "aL", "n", int.class, 35);
            e.set(tooHigh, "aL", "q", int.class, 100);
            e.set(tooHigh, "aL", "a", int.class, 100);
            e.set(tooHigh, "aL", "b", int.class, 216);

            Object lowA = e.make("aL");
            e.set(lowA, "aL", "h", int.class, 102);
            e.set(lowA, "aL", "n", int.class, 30);
            e.set(lowA, "aL", "q", int.class, 100);
            e.set(lowA, "aL", "a", int.class, 260);
            e.set(lowA, "aL", "b", int.class, 216);

            Object lowB = e.make("aL");
            e.set(lowB, "aL", "h", int.class, 103);
            e.set(lowB, "aL", "n", int.class, 20);
            e.set(lowB, "aL", "q", int.class, 100);
            e.set(lowB, "aL", "a", int.class, 500);
            e.set(lowB, "aL", "b", int.class, 216);

            @SuppressWarnings("unchecked")
            Vector<Object> players = (Vector<Object>) e.field(null, "bP", "j", e.type("cv"));
            players.add(tooHigh);
            players.add(lowA);
            players.add(lowB);

            e.set(null, "s", "e", long.class, 0L);
            packets.clear();
            tick(e, pk);
            check((Integer) e.field(me, "aL", "a", int.class) == 260, "Attacker moves to nearest qualifying target lowA");
            check(packets.stream().anyMatch(p -> p.command() == -30 && p.bytes().length >= 1 && p.bytes()[0] == -93),
                    "Do Sat mode requested when charging PK");
            check(attacksTarget(packets, 102), "Nearest <= myLevel-20 target (102) is attacked");
            check(!attacksTarget(packets, 101), "Target within 20 levels (101, lv 35) is skipped");
            check(!attacksTarget(packets, 103), "Farther qualifying target (103) is not targeted before 102");

            // Target 102 leaves map/zone -> switch immediately to 103.
            players.remove(lowA);
            e.set(null, "s", "e", long.class, 0L);
            packets.clear();
            tick(e, pk);
            check((Integer) e.field(me, "aL", "a", int.class) == 500, "Attacker switches and moves to next target lowB when lowA leaves zone");
            check(attacksTarget(packets, 103), "Next qualifying target (103) is attacked after 102 leaves");

            // Target 103 dies & unloaded Lv0 player ignored -> switch to 104.
            e.set(lowB, "aL", "q", int.class, 0);
            e.set(lowB, "aL", "f", int.class, 14);
            Object unloaded = e.make("aL");
            e.set(unloaded, "aL", "h", int.class, 105);
            e.set(unloaded, "aL", "n", int.class, 0);
            e.set(unloaded, "aL", "q", int.class, 100);
            e.set(unloaded, "aL", "a", int.class, 450);
            e.set(unloaded, "aL", "b", int.class, 216);
            Object lowC = e.make("aL");
            e.set(lowC, "aL", "h", int.class, 104);
            e.set(lowC, "aL", "n", int.class, 10);
            e.set(lowC, "aL", "q", int.class, 100);
            e.set(lowC, "aL", "a", int.class, 460);
            e.set(lowC, "aL", "b", int.class, 216);
            players.add(unloaded);
            players.add(lowC);
            e.set(null, "s", "e", long.class, 0L);
            packets.clear();
            tick(e, pk);
            check(attacksTarget(packets, 104), "Switches to target 104 when 103 dies");
            check(!attacksTarget(packets, 105), "Ignores player with unloaded level 0");

            // High PK points (> 10) -> transition back to wait spot (map 2, waitZone 23, 100, 216).
            e.set(me, "aL", "b", byte.class, (byte) 11);
            e.set(null, "cG", "a", short.class, (short) 2);
            e.set(null, "cG", "b", byte.class, (byte) 23);
            e.set(null, "s", "e", long.class, 0L);
            packets.clear();
            tick(e, pk);
            check(Boolean.TRUE.equals(e.field(pk, "s", "d", boolean.class)), "High PK points transition task to waiting phase");
            check((Integer) e.field(me, "aL", "a", int.class) == 100, "Waiting phase moves back to fixed wait X=100");
            check(packets.stream().noneMatch(p -> p.command() == 61), "Waiting phase does not attack players");

            // Check Form ab enhanced fields and GuiExtras persistence.
            e.command("a").get(10, TimeUnit.SECONDS);
            LegacyEngine.Screen s = e.screen();
            javax.microedition.lcdui.Form f = (javax.microedition.lcdui.Form) s.form();
            boolean hasMapTf = false, hasZoneTf = false;
            for (Object item : f.items) {
                if (item instanceof javax.microedition.lcdui.TextField tf && tf.label != null) {
                    if (tf.label.contains("ID map đánh tăng hiếu chiến")) {
                        hasMapTf = true;
                        check("72".equals(tf.getString()), "Form ab displays configured hunt map 72");
                    } else if (tf.label.contains("Khu đánh tăng hiếu chiến")) {
                        hasZoneTf = true;
                        check("5".equals(tf.getString()), "Form ab displays configured hunt zone 5");
                    }
                }
            }
            check(hasMapTf && hasZoneTf, "Form ab exposes hunt map and hunt zone TextFields");
            e.flush();
        }

        try (LegacyEngine reloaded = new LegacyEngine(root.resolve("sim"), packets::add, messages::add)) {
            reloaded.initialize().get(10, TimeUnit.SECONDS);
            check(reloaded.pkAttackMapId() == 72 && reloaded.pkAttackZone() == 5, "PK hunt map & zone persist across reload");
        }
    }

    private static void nullPartyWaypointsAndSkillFallbackTests(Path root) throws Exception {
        List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
        List<String> messages = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root.resolve("edge"), packets::add, messages::add)) {
            e.initialize().get(10, TimeUnit.SECONDS);
            e.command("pkam hunt 72 5").get(10, TimeUnit.SECONDS);

            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            Object pk = e.make("s");
            e.set(null, "A", "a", e.type("c"), pk);
            e.set(null, "bP", "a", long[].class, new long[]{1000});
            e.set(me, "aL", "h", int.class, 1);
            e.set(me, "aL", "a", String.class, "Attacker");
            e.set(me, "aL", "n", int.class, 50);
            e.set(me, "aL", "c", long.class, 0L);
            e.set(me, "aL", "b", byte.class, (byte) 0);
            e.set(me, "aL", "q", int.class, 100);
            e.set(me, "aL", "f", int.class, 0);
            e.set(me, "aL", "a", int.class, 100);
            e.set(me, "aL", "b", int.class, 216);
            Object bag = java.lang.reflect.Array.newInstance(e.type("aS"), 20);
            e.set(me, "aL", "a", bag.getClass(), bag);

            e.set(null, "cG", "a", short.class, (short) 72);
            e.set(null, "cG", "b", byte.class, (byte) 5);

            // Party contains a null-name bf entry (would crash A.d(name) inside A.run()).
            @SuppressWarnings("unchecked")
            Vector<Object> party = (Vector<Object>) e.field(null, "bP", "d", e.type("cv"));
            Object badPartyMember = e.submit(() -> e.type("bf")
                    .getDeclaredConstructor(int.class, byte.class, String.class, boolean.class)
                    .newInstance(999, (byte) 0, null, false)).get(10, TimeUnit.SECONDS);
            party.add(badPartyMember);

            // Leave c.a and me.a:bi null; supply a buff skill + offensive skill in me.a:cv (skill list).
            e.set(null, "c", "a", e.type("bi"), null);
            e.set(me, "aL", "a", e.type("bi"), null);
            Object buffTpl = e.make("bs");
            e.set(buffTpl, "bs", "a", byte.class, (byte) 31);
            e.set(buffTpl, "bs", "b", int.class, 2);
            Object buffSkill = e.make("bi");
            e.set(buffSkill, "bi", "a", e.type("bs"), buffTpl);
            e.set(buffSkill, "bi", "f", int.class, 1);

            Object atkTpl = e.make("bs");
            e.set(atkTpl, "bs", "a", byte.class, (byte) 17);
            e.set(atkTpl, "bs", "b", int.class, 0);
            Object atkSkill = e.make("bi");
            e.set(atkSkill, "bi", "a", e.type("bs"), atkTpl);
            e.set(atkSkill, "bi", "d", int.class, 80);
            e.set(atkSkill, "bi", "e", int.class, 60);
            e.set(atkSkill, "bi", "f", int.class, 1);

            @SuppressWarnings("unchecked")
            Vector<Object> skills = (Vector<Object>) e.field(me, "aL", "a", e.type("cv"));
            skills.add(buffSkill);
            skills.add(atkSkill);

            // Moving target: lagged animated coords (180,216) vs authoritative cmd-1 coords (420,216) with pending waypoint.
            Object movingTarget = e.make("aL");
            e.set(movingTarget, "aL", "h", int.class, 202);
            e.set(movingTarget, "aL", "a", String.class, "LowTarget");
            e.set(movingTarget, "aL", "n", int.class, 25);
            e.set(movingTarget, "aL", "q", int.class, 100);
            e.set(movingTarget, "aL", "a", int.class, 180);
            e.set(movingTarget, "aL", "b", int.class, 216);
            e.set(movingTarget, "aL", "am", int.class, 420);
            e.set(movingTarget, "aL", "an", int.class, 216);
            e.submit(() -> e.call(movingTarget, "aL", "a", void.class, new Class<?>[]{int.class, int.class}, 420, 216))
                    .get(10, TimeUnit.SECONDS);

            @SuppressWarnings("unchecked")
            Vector<Object> players = (Vector<Object>) e.field(null, "bP", "j", e.type("cv"));
            players.add(movingTarget);

            e.set(null, "s", "e", long.class, 0L);
            packets.clear();
            tick(e, pk);

            check((Integer) e.field(me, "aL", "a", int.class) == 420,
                    "Attacker navigates to authoritative cmd-1 am/an coords (420) even with null party entry");
            check(packets.stream().anyMatch(p -> p.command() == 41 && p.bytes().length == 2
                    && java.nio.ByteBuffer.wrap(p.bytes()).getShort() == 17),
                    "Offensive skill ID 17 selected via cmd 41 (skipping buff skill 31)");
            check(attacksTarget(packets, 202), "Target 202 attacked after resolving skill and moving to (420,216)");
        }
    }

    private static byte[] buildSubPacket(int sub, ThrowingDataWriter writer) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(baos)) {
            out.writeByte(sub);
            writer.write(out);
        }
        return baos.toByteArray();
    }

    private static byte[] buildBytesPacket(ThrowingDataWriter writer) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(baos)) {
            writer.write(out);
        }
        return baos.toByteArray();
    }

    @FunctionalInterface
    private interface ThrowingDataWriter {
        void write(java.io.DataOutputStream out) throws Exception;
    }

    private static void writeBlob(java.io.DataOutputStream out, byte[] blob) throws Exception {
        out.writeInt(blob.length);
        out.write(blob);
    }

    private static byte[] buildMinimalCmd3Player(int id, String name, int level, int x, int y) throws Exception {
        return buildBytesPacket(out -> {
            out.writeInt(id);
            out.writeUTF("");
            out.writeBoolean(false);
            out.writeByte(0);
            out.writeByte(0);
            out.writeByte(0);
            out.writeShort(0);
            out.writeUTF(name);
            out.writeInt(100);
            out.writeInt(100);
            out.writeByte(level);
            out.writeShort(1);
            out.writeShort(1);
            out.writeShort(1);
            out.writeByte(-1);
            out.writeShort(x);
            out.writeShort(y);
            out.writeShort(0);
            out.writeShort(0);
            out.writeByte(0);
            out.writeBoolean(false);
            out.writeBoolean(false);
            for (int i = 0; i < 4; i++) out.writeShort(-1);
            for (int i = 0; i < 10; i++) out.writeShort(0);
            out.writeShort(0);
        });
    }

    private static void feedStartupTemplatesAndSelectChar(LegacyEngine e,
            byte[] p123, byte[] p122, byte[] p121, byte[] p120, byte[] p119, byte[] p126) throws Exception {
        e.receive(new Protocol.Packet(-28, p123));
        e.receive(new Protocol.Packet(-28, p122));
        e.receive(new Protocol.Packet(-28, p121));
        e.receive(new Protocol.Packet(-28, p120));
        e.receive(new Protocol.Packet(-28, p119));
        e.receive(new Protocol.Packet(-28, p126));
        e.awaitIdle();
    }

    private static void cmd3PlayerDiscoveryAcrossTemplateCacheAccountsTest(Path root) throws Exception {
        byte[] njArrow = buildBytesPacket(out -> out.writeShort(0));
        byte[] njEffect = buildBytesPacket(out -> {
            out.writeShort(142);
            for (int i = 0; i < 142; i++) {
                out.writeShort(i);
                out.writeByte(0);
            }
        });
        byte[] njImage = buildBytesPacket(out -> out.writeShort(0));
        byte[] njPart = buildBytesPacket(out -> out.writeShort(0));
        byte[] njSkill = buildBytesPacket(out -> out.writeShort(0));

        byte[] p123 = buildSubPacket(-123, out -> {
            out.writeByte(1);
            out.writeByte(1);
            out.writeByte(1);
            out.writeByte(1);
        });
        byte[] p122 = buildSubPacket(-122, out -> {
            out.writeByte(1);
            writeBlob(out, njArrow);
            writeBlob(out, njEffect);
            writeBlob(out, njImage);
            writeBlob(out, njPart);
            writeBlob(out, njSkill);
            out.writeByte(0);
            out.writeByte(0);
            for (int i = 0; i < 10; i++) out.writeByte(0);
            out.writeByte(0);
        });
        byte[] p121 = buildSubPacket(-121, out -> {
            out.writeByte(1);
            out.writeByte(1);
            out.writeUTF("Map test");
            out.writeByte(0);
            out.writeShort(0);
        });
        byte[] p120 = buildSubPacket(-120, out -> {
            out.writeByte(1);
            out.writeByte(0);
            out.writeByte(1);
            out.writeUTF("Class0");
            out.writeByte(0);
        });
        byte[] p119 = buildSubPacket(-119, out -> {
            out.writeByte(1);
            out.writeByte(0);
            out.writeShort(0);
        });
        byte[] p126 = buildSubPacket(-126, out -> out.writeByte(0));
        byte[] cmd3 = buildMinimalCmd3Player(777, "TargetLow", 25, 340, 216);

        for (int accountIdx = 1; accountIdx <= 2; accountIdx++) {
            List<Protocol.Packet> packets = new CopyOnWriteArrayList<>();
            List<String> messages = new CopyOnWriteArrayList<>();
            try (LegacyEngine e = new LegacyEngine(root.resolve("acc" + accountIdx), packets::add, messages::add)) {
                e.initialize().get(10, TimeUnit.SECONDS);
                Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
                e.set(me, "aL", "h", int.class, accountIdx);
                e.set(me, "aL", "a", String.class, "Attacker" + accountIdx);

                feedStartupTemplatesAndSelectChar(e, p123, p122, p121, p120, p119, p126);

                check(e.field(null, "bP", "a", e.type("[Lap;")) != null,
                        "Account " + accountIdx + " populates bP.a:[Lap; effects from nj_effect");
                check(e.field(null, "bP", "a", e.type("[Lai;")) != null,
                        "Account " + accountIdx + " populates bP.a:[Lai; arrows from nj_arrow");
                check(e.field(null, "bP", "a", e.type("[Lay;")) != null,
                        "Account " + accountIdx + " populates bP.a:[Lay; skills from nj_skill");
                check(e.field(null, "bP", "a", e.type("[LaF;")) != null,
                        "Account " + accountIdx + " populates bP.a:[LaF; parts from nj_part");

                e.receive(new Protocol.Packet(3, cmd3));
                e.awaitIdle();

                @SuppressWarnings("unchecked")
                Vector<Object> players = (Vector<Object>) e.field(null, "bP", "j", e.type("cv"));
                check(players.size() == 1,
                        "Account " + accountIdx + " parses cmd 3 visible player into bP.j instead of dropping via NPE");
                Object parsed = players.get(0);
                check((Integer) e.field(parsed, "aL", "h", int.class) == 777
                        && (Integer) e.field(parsed, "aL", "n", int.class) == 25
                        && (Integer) e.field(parsed, "aL", "a", int.class) == 340,
                        "Account " + accountIdx + " cmd 3 player carries id=777, lv=25, x=340");

                e.command("pkam hunt 23 0").get(10, TimeUnit.SECONDS);
                Object pk = e.make("s");
                e.set(null, "A", "a", e.type("c"), pk);
                e.set(null, "bP", "a", long[].class, new long[]{1000});
                e.set(me, "aL", "n", int.class, 50);
                e.set(me, "aL", "c", long.class, 0L);
                e.set(me, "aL", "b", byte.class, (byte) 0);
                e.set(me, "aL", "q", int.class, 100);
                e.set(me, "aL", "f", int.class, 0);
                e.set(me, "aL", "a", int.class, 100);
                e.set(me, "aL", "b", int.class, 216);
                Object bag = java.lang.reflect.Array.newInstance(e.type("aS"), 20);
                e.set(me, "aL", "a", bag.getClass(), bag);
                e.set(null, "cG", "a", short.class, (short) 23);
                e.set(null, "cG", "b", byte.class, (byte) 0);
                Object skill = e.make("bi");
                e.set(skill, "bi", "f", int.class, 1);
                e.set(null, "c", "a", e.type("bi"), skill);
                e.set(me, "aL", "a", e.type("bi"), skill);

                e.set(null, "s", "e", long.class, 0L);
                packets.clear();
                tick(e, pk);
                check((Integer) e.field(me, "aL", "a", int.class) == 340,
                        "Account " + accountIdx + " attacker moves to cmd-3 target x=340");
                check(attacksTarget(packets, 777),
                        "Account " + accountIdx + " attacker sends cmd 61 against cmd-3 target 777");
            }
        }
    }
}
