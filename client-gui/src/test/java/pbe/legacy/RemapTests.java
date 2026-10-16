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
            System.out.println("PASS · "+checks+" remap assertions · dead farming, incomplete party, gear blocking, destination");
        } finally {
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
}
