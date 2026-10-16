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
        for(var field:e.type(cls).getDeclaredFields())if(field.getName().equals(name)&&field.getType()==type){field.setAccessible(true);field.set(target,value);return;}
        throw new NoSuchFieldException(cls+"."+name);
    }
    private static void location(LegacyEngine e,int map,int zone)throws Exception {
        legacySet(e,null,"cG","a",short.class,(short)map);legacySet(e,null,"cG","b",byte.class,(byte)zone);
    }
    private static Object legacyGet(LegacyEngine e,Object target,String cls,String name,Class<?> type)throws Exception {
        for(var field:e.type(cls).getDeclaredFields())if(field.getName().equals(name)&&field.getType()==type){field.setAccessible(true);return field.get(target);}
        throw new NoSuchFieldException(cls+"."+name);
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
            Object pk=first.type("s").getConstructor().newInstance();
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
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-auto-reconnect");
        try(LegacyEngine e=new LegacyEngine(root.resolve("pk"),p->{},s->{})) {
            e.initialize().get(10,TimeUnit.SECONDS);
            location(e,52,23);e.command("ts").get(10,TimeUnit.SECONDS);
            // Model native PK taking over immediately after auto starts, with missing command metadata.
            Object farming=legacyGet(e,null,"A","a",e.type("c"));
            Object pk=e.type("s").getConstructor().newInstance();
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
        } finally {
            try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}
        }
        System.out.println("PASS · "+checks+" auto reconnect assertions");
    }
}
