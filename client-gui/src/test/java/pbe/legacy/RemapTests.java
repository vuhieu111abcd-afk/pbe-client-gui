package pbe.legacy;

import pbe.Protocol;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Native farming death handling, including partially loaded party members. */
public final class RemapTests {
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static void run(LegacyEngine e,LegacyEngine.Throwing action)throws Exception{e.submit(action).get(10,TimeUnit.SECONDS);}
    private static void revive(LegacyEngine e,Object task,List<Protocol.Packet> packets)throws Exception {
        packets.clear();
        CompletableFuture<Void> tick=e.submit(()->e.call(task,"v","m",void.class,new Class<?>[0]));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(!tick.isDone()&&packets.stream().noneMatch(p->p.command()==-9)&&System.nanoTime()<deadline)Thread.sleep(10);
        if(tick.isDone())tick.get(10,TimeUnit.SECONDS);
        check(packets.stream().anyMatch(p->p.command()==-9),"Dead farming task requests return to village");
        while(!tick.isDone()&&!Boolean.TRUE.equals(e.field(null,"cG","b",boolean.class))&&System.nanoTime()<deadline)Thread.sleep(10);
        e.call(null,"cG","j",void.class,new Class<?>[0]);
        tick.get(10,TimeUnit.SECONDS);
    }
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-remap-test");
        List<Protocol.Packet> packets=new CopyOnWriteArrayList<>();
        try(LegacyEngine e=new LegacyEngine(root,packets::add,s->{})) {
            e.initialize().get(10,TimeUnit.SECONDS);
            Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
            Object task=e.type("v").getConstructor().newInstance();
            e.set(null,"A","a",e.type("c"),task);
            e.set(task,"c","a",int.class,66);e.set(task,"c","b",int.class,18);
            e.set(null,"cG","a",short.class,(short)52);e.set(null,"cG","b",byte.class,(byte)23);
            e.set(me,"aL","h",int.class,101);e.set(me,"aL","q",int.class,0);e.set(me,"aL","f",int.class,14);
            e.set(null,"A","o",boolean.class,false);
            e.set(null,"aL","R",boolean.class,false);
            run(e,()->e.call(task,"v","m",void.class,new Class<?>[0]));
            check(packets.stream().noneMatch(p->p.command()==-9),"Remap off respects the configured choice");
            e.set(null,"aL","R",boolean.class,true);
            revive(e,task,packets);
            Object member=e.type("bf").getConstructor(int.class,byte.class,String.class,boolean.class)
                .newInstance(202,(byte)6,"fixture-party",false);
            Object teammate=e.type("aL").getConstructor().newInstance();
            e.set(teammate,"aL","q",int.class,100);
            e.set(teammate,"aL","a",e.type("bd"),null);
            e.set(member,"bf","a",e.type("aL"),teammate);
            @SuppressWarnings("unchecked") Vector<Object> party=(Vector<Object>)e.field(null,"bP","d",e.type("cv"));
            party.add(member);e.set(null,"aL","G",boolean.class,true);
            revive(e,task,packets);
            check(e.field(null,"A","a",e.type("c"))==task,"Revival preserves the current farming task");
            check((Integer)e.field(task,"c","a",int.class)==66&&(Integer)e.field(task,"c","b",int.class)==18,"Revival preserves the farming destination rather than the death location");
            check((Boolean)e.field(null,"aL","G",boolean.class),"Fallback preserves the party healing preference");
            Object school=e.type("bd").getConstructor().newInstance();
            e.set(school,"bd","a",int.class,6);e.set(teammate,"aL","a",e.type("bd"),school);
            e.call(null,"c","h",void.class,new Class<?>[0]);packets.clear();
            run(e,()->e.call(task,"v","m",void.class,new Class<?>[0]));
            check(packets.stream().noneMatch(p->p.command()==-9),"Valid healer still gets the native healing wait");
            e.set(null,"c","e",long.class,System.currentTimeMillis()-3000);
            revive(e,task,packets);
            packets.clear();run(e,()->e.call(task,"v","m",void.class,new Class<?>[0]));
            check(packets.stream().noneMatch(p->p.command()==-9),"Revival retries retain native packet throttling");
            e.set(null,"c","f",long.class,System.currentTimeMillis()-4000);
            revive(e,task,packets);
            e.gear().configure(true,10000);
            var blocked=GearRuntime.class.getDeclaredField("blocked");blocked.setAccessible(true);blocked.setBoolean(e.gear(),true);
            var toWear=GearRuntime.class.getDeclaredField("toWear");toWear.setAccessible(true);
            Object heldItem=e.type("aS").getConstructor().newInstance();toWear.set(e.gear(),heldItem);
            run(e,()->check(!Bridge.gearTick(),"Blocked gear cannot prevent native death handling"));
            e.set(me,"aL","q",int.class,100);e.set(me,"aL","f",int.class,1);
            run(e,()->check(Bridge.gearTick(),"Living characters still respect the gear transaction safeguard"));
            toWear.set(e.gear(),null);
            run(e,()->check(!Bridge.gearTick(),"Living characters do not freeze when gear is blocked without unequipped gear"));
            blocked.setBoolean(e.gear(),false);
            Class<?> actionType=Class.forName("pbe.legacy.GearRuntime$Action");
            Object action=Arrays.stream(actionType.getEnumConstants()).filter(v->v.toString().equals("UPGRADE")).findFirst().orElseThrow();
            var constructor=Class.forName("pbe.legacy.GearRuntime$Pending").getDeclaredConstructor(actionType,Object.class,int.class);
            constructor.setAccessible(true);Object transaction=constructor.newInstance(action,null,0);
            var pending=GearRuntime.class.getDeclaredField("pending");pending.setAccessible(true);pending.set(e.gear(),transaction);
            var nextTick=GearRuntime.class.getDeclaredField("nextTick");nextTick.setAccessible(true);nextTick.setLong(e.gear(),System.currentTimeMillis()+10000);
            e.set(me,"aL","q",int.class,0);e.set(me,"aL","f",int.class,14);
            run(e,()->check(!Bridge.gearTick(),"Pending upgrade cannot prevent native death handling"));
            check(pending.get(e.gear())==transaction,"Death does not discard an unacknowledged gear transaction");

            // --- Recovery tests for stuck HP>0 status 14/5, stuck party revive wait, tsx normalization & zone fallback ---
            // 1) Command normalization + explicit A.a(monsterId, mapId) so tsx/tsnx never hit Bù nhìn id 0
            check("tsx45".equals(LegacyEngine.normalizeLegacyCommand("tsx 45")), "normalizeLegacyCommand strips space in tsx");
            check("tsnx45".equals(LegacyEngine.normalizeLegacyCommand("TSNX  45")), "normalizeLegacyCommand strips space in tsnx");
            check("ts10".equals(LegacyEngine.normalizeLegacyCommand("ts 10")), "normalizeLegacyCommand strips space in ts");
            check("tsn10".equals(LegacyEngine.normalizeLegacyCommand("tsn 10")), "normalizeLegacyCommand strips space in tsn");
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 0);
            e.set(me, "aL", "q", int.class, 150);
            e.set(me, "aL", "s", int.class, 200);
            e.set(me, "aL", "f", int.class, 1);
            e.command("tsx 45").get(10, TimeUnit.SECONDS);
            Object tsxTask = e.field(null, "A", "a", e.type("c"));
            check(tsxTask != null && e.type("v").isInstance(tsxTask), "tsx 45 creates farming task");
            check((Integer) e.field(tsxTask, "v", "f", int.class) == 45, "tsx 45 preserves monster template id 45 (never 0 Bù nhìn)");
            check((Integer) e.field(tsxTask, "c", "a", int.class) == 67, "tsx 45 binds exact current map 67");

            // 2) HP > 0 with status == 14/5 recovers without sending -9 back to village
            e.positiveHpStuckDeadMs = 60L;
            e.set(me, "aL", "q", int.class, 160);
            e.set(me, "aL", "f", int.class, 14);
            packets.clear();
            run(e, () -> e.call(tsxTask, "v", "m", void.class, new Class<?>[0]));
            check(packets.stream().noneMatch(p -> p.command() == -9), "HP>0 with transient status 14 must not send -9 to village");
            Thread.sleep(80L);
            e.superviseAutoRecovery();
            check((Integer) e.field(me, "aL", "f", int.class) == 1 && !e.isDead(), "Stuck HP>0 status 14 resets to aL.f=1 after threshold");
            e.set(me, "aL", "q", int.class, 160);
            e.set(me, "aL", "f", int.class, 5);
            packets.clear();
            e.reviveIfDead();
            check((Integer) e.field(me, "aL", "f", int.class) == 1, "reviveIfDead recovers HP>0 status 5 immediately without -9");
            check(packets.stream().noneMatch(p -> p.command() == -9), "reviveIfDead sends no -9 when HP>0");

            // 3) HP <= 0 genuinely stuck in Cho hoi sinh past partyReviveWaitTimeoutMs (default 3s) forces village revive (-9)
            check(e.partyReviveWaitTimeoutMs == 3_000L, "Default partyReviveWaitTimeoutMs is 3s");
            e.partyReviveWaitTimeoutMs = 100L;
            e.set(me, "aL", "q", int.class, 0);
            e.set(me, "aL", "f", int.class, 14);
            e.set(null, "aL", "G", boolean.class, true);
            e.call(null, "c", "h", void.class, new Class<?>[0]);
            packets.clear();
            run(e, () -> e.call(tsxTask, "v", "m", void.class, new Class<?>[0]));
            check(packets.stream().noneMatch(p -> p.command() == -9), "Before party timeout still waits for healer");
            Thread.sleep(130L);
            packets.clear();
            e.superviseAutoRecovery();
            check(packets.stream().anyMatch(p -> p.command() == -9), "Stuck HP<=0 past partyReviveWaitTimeoutMs forces village revive (-9)");

            // 4) Native zone-switch failure falls back to currentZone, then retries target zone on next death/remap
            e.set(me, "aL", "q", int.class, 180);
            e.set(me, "aL", "f", int.class, 1);
            e.call(null, "c", "h", void.class, new Class<?>[0]);
            e.nativeZoneInitialGraceMs = 30L;
            e.zoneSwitchRetryDelayMs = 25L;
            e.nativeZoneMaxRetries = 2;
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 0);
            e.resumeLocation(67, 18);
            run(e, () -> e.invokeLegacyAutoCommand("tsx 45", 67, 18, false));
            Object zoneTask = e.field(null, "A", "a", e.type("c"));
            e.set(zoneTask, "c", "b", int.class, 18);
            e.superviseAutoRecovery();
            Thread.sleep(40L);
            for (int i = 0; i < 4; i++) {
                e.superviseAutoRecovery();
                Thread.sleep(35L);
            }
            check((Integer) e.field(zoneTask, "c", "b", int.class) == 0, "Failed zone switch falls back task.c.b to currentZone 0");
            check(e.messages().stream().anyMatch(m -> m.contains("Chuyển khu thất bại sang khu 18")), "Logs failure on zone fallback");
            // Simulate death/remap cycle -> must retry zone 18 again before falling back to 0
            e.set(null, "cG", "a", short.class, (short) 10);
            e.superviseAutoRecovery();
            e.set(null, "cG", "a", short.class, (short) 67);
            e.set(null, "cG", "b", byte.class, (byte) 0);
            e.superviseAutoRecovery();
            check((Integer) e.field(zoneTask, "c", "b", int.class) == 18, "Next remap cycle restores target zone 18 to retry before fallback");

            // 5) DailyQuestRuntime startFarmingMonster sets monster template ID & fallback zone switching works
            e.zoneSwitchWaitMs = 50L;
            e.zoneSwitchRetryDelayMs = 20L;
            var sqzMethod = DailyQuestRuntime.class.getDeclaredMethod(
                    "switchToQuestZoneOrFallback", int.class, int.class, String.class, java.util.function.BooleanSupplier.class);
            sqzMethod.setAccessible(true);
            int dqEffective = (Integer) sqzMethod.invoke(e.dailyQuest(), 67, 18, "Test NVHN", (java.util.function.BooleanSupplier) () -> true);
            check(dqEffective == 0, "DailyQuestRuntime zone switch failure falls back to current zone 0");
            check(e.messages().stream().anyMatch(m -> m.contains("[NVHN] Test NVHN: chuyển khu 18 thất bại")), "DailyQuestRuntime logs zone failure");
            var sfmMethod = DailyQuestRuntime.class.getDeclaredMethod("startFarmingMonster", int.class, int.class, int.class);
            sfmMethod.setAccessible(true);
            sfmMethod.invoke(e.dailyQuest(), 45, 67, dqEffective);
            Object dqTask = e.field(null, "A", "a", e.type("c"));
            check((Integer) e.field(dqTask, "v", "f", int.class) == 45 && (Integer) e.field(dqTask, "c", "b", int.class) == 0,
                    "DailyQuestRuntime locks monster 45 (never Bù nhìn 0) in fallback zone 0");

            System.out.println("PASS · "+checks+" remap assertions · dead farming, incomplete party, gear blocking, destination");
        } finally {
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
}
