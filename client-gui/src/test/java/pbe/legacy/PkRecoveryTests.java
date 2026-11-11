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
            Object pk=e.type("s").getConstructor().newInstance();
            Object farming=e.type("v").getConstructor().newInstance();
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
            Object skill=e.type("bi").getConstructor().newInstance();
            e.set(skill,"bi","f",int.class,1);e.set(null,"c","a",e.type("bi"),skill);
            e.set(me,"aL","a",e.type("bi"),skill);
            Object enemy=e.type("aL").getConstructor().newInstance();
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
                    Object pk=e.type("s").getConstructor().newInstance();
                    Object farming=e.type("v").getConstructor().newInstance();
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
            System.out.println("PASS · "+checks+" PK recovery assertions · revival, four-death cycles, reset, farming target");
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
}
