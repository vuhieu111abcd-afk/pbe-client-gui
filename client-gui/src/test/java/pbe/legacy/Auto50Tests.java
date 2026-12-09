package pbe.legacy;

import pbe.Protocol;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.microedition.lcdui.*;

/** Runs imported bytecode on the PBE world without connecting to a game server. */
public final class Auto50Tests {
    private static int checks;
    private static void check(boolean condition,String message){checks++;if(!condition)throw new AssertionError(message);}
    private static void waitFor(CompletableFuture<Void> future)throws Exception{future.get(15,TimeUnit.SECONDS);}
    private static Object make(LegacyEngine e,String cls)throws Exception {return e.make(cls);}
    private static Object me(LegacyEngine e)throws Exception{return e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);}
    private static Form settings(LegacyEngine e)throws Exception{waitFor(e.command("cd50"));return (Form)e.screen().form();}
    private static List<TextField> inputs(Form f){return f.items.stream().filter(x->x instanceof TextField).map(x->(TextField)x).toList();}
    private static void save(LegacyEngine e,Form f)throws Exception{waitFor(e.formAction(e.screen().revision(),f,f.commands.get(0),()->{}));}
    private static Object item(LegacyEngine e,int slot,int id,int type,int count)throws Exception {
        Object item=make(e,"aS");
        Object template=e.withContext(()->{
            try{
                return e.type("aV").getConstructor(short.class,byte.class,byte.class,String.class,String.class,byte.class,short.class,short.class,boolean.class)
                    .newInstance((short)id,(byte)type,(byte)0,"fixture","",(byte)1,(short)0,(short)0,true);
            }catch(Exception ex){throw new RuntimeException(ex);}
        });
        e.set(item,"aS","a",e.type("aV"),template);e.set(item,"aS","c",int.class,slot);e.set(item,"aS","d",int.class,count);
        return item;
    }
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-auto50-tests");List<Protocol.Packet> packets=new CopyOnWriteArrayList<>(),other=new CopyOnWriteArrayList<>();List<String> errors=new CopyOnWriteArrayList<>();
        try(LegacyEngine a=new LegacyEngine(root.resolve("A"),packets::add,s->{},errors::add);LegacyEngine b=new LegacyEngine(root.resolve("B"),other::add,s->{},errors::add)){
            waitFor(a.initialize());waitFor(b.initialize());
            check(a.screen().options().stream().anyMatch(o->o.label().equals("Menu Auto50")),"Auto50 added to PBE menu");
            waitFor(a.nstMenu());check(a.screen().options().size()==13,"PBE NST menu preserved");
            waitFor(a.auto50Menu());check(a.screen().options().size()==3,"Auto50 controls exposed");
            Form form=settings(a);ChoiceGroup flags=(ChoiceGroup)form.items.get(0),school=(ChoiceGroup)form.items.get(1);
            check(flags.values.size()==8&&school.values.size()==6,"All original Auto50 options and schools");
            waitFor(a.itemChanged(a.screen().revision(),form,school,()->school.setSelectedIndex(1,true)));
            check(inputs(form).get(2).getString().equals("3")&&inputs(form).get(3).getString().equals("7"),"School applies original default weights");
            flags.setSelectedIndex(0,false);flags.setSelectedIndex(3,false);inputs(form).get(5).setString("54321");save(a,form);
            check(a.record("vjvjAs50Cfg")!=null,"Native Auto50 config persisted");
            Form otherForm=settings(b);check(((ChoiceGroup)otherForm.items.get(0)).isSelected(0),"Account B options isolated");
            check(inputs(otherForm).get(5).getString().equals("10000"),"Account B yen reserve isolated");
            form=settings(a);inputs(form).get(4).setString("invalid");
            try{save(a,form);throw new AssertionError("Bad skill rule accepted");}catch(ExecutionException expected){checks++;}
            check(a.screen().form()==form,"Invalid settings keep form open");
            check(a.field(null,"Auto50Config","bS",String.class).equals("10-10,15,25;30-30,35,40;50-50,60"),"Invalid rule restores original parser state");
            check(a.type("Auto50Task").getSuperclass()==a.type("c"),"Auto50 extends PBE task scheduler");
            check(a.type("Auto50Task").getClassLoader()==a.type("aL").getClassLoader(),"One shared PBE world/classloader per account");
            check(a.type("Auto50Config")==b.type("Auto50Config")&&a.state()!=b.state(),"Static Auto50 config isolated across accounts");
            waitFor(a.submit(()->{
                Object player=me(a);Object bag=Array.newInstance(a.type("aS"),20);Object book=item(a,7,1001,24,1);Array.set(bag,7,book);a.set(player,"aL","a",bag.getClass(),bag);a.set(player,"aL","n",int.class,15);
                Object support=make(a,"Auto50Config");a.call(support,"Auto50Config","as_a",void.class,new Class<?>[]{a.type("aL"),int.class,int.class},player,1001,10);
            }));
            Protocol.Packet use=packets.stream().filter(p->p.command()==11).findFirst().orElseThrow();
            check(Arrays.equals(use.bytes(),new byte[]{7}),"Native book use uses PBE bag slot and existing sender");
            check(other.isEmpty(),"Native Auto50 actions never send through B");
            packets.clear();
            waitFor(a.submit(()->{
                Object service=a.call(null,"bK","a",a.type("bK"),new Class<?>[0]);
                Auto50Bridge.sell(service,7,3);Auto50Bridge.npcOption(service,25,2);
            }));
            check(packets.get(0).command()==14&&Arrays.equals(packets.get(0).bytes(),new byte[]{7,0,0,0,3}),"Sell adapter matches PBE count encoding");
            check(packets.get(1).command()==47&&Arrays.equals(packets.get(1).bytes(),new byte[]{25,2}),"NPC option encoding preserved");
            waitFor(a.submit(()->{
                Object player=me(a);a.set(player,"aL","a",a.type("bd"),make(a,"bd"));
                a.set(player,"aL","a",Array.newInstance(a.type("aS"),20).getClass(),Array.newInstance(a.type("aS"),20));
                a.set(player,"aL","n",int.class,50);a.set(player,"aL","j",int.class,33);
                a.set(null,"aL","U",boolean.class,true);
            }));
            waitFor(a.command("auto50 on"));check(a.auto50Running()&&a.activity().contains("50"),"Start installs original level-50 task");
            waitFor(a.submit(()->Auto50Bridge.tick(a.field(null,"A","a",a.type("c")))));
            check(!a.auto50Running(),"Original completion condition stops Auto50 at level 50 after task 32");
            check((Boolean)a.field(null,"aL","U",boolean.class),"Stop restores PBE settings altered by Auto50");
            check(a.messages().stream().noneMatch(s->s.contains("EXCEPTION:")),"Native task tick completed without linkage/runtime errors");
            waitFor(a.command("as50"));check(a.auto50Running(),"as50 toggles on");waitFor(a.command("p"));check(!a.auto50Running(),"Existing PBE stop command also stops Auto50");
            waitFor(a.command("as50"));
            Auto50Runtime runtime=a.auto50();
            Field execution=Auto50Runtime.class.getDeclaredField("executing");execution.setAccessible(true);
            @SuppressWarnings("unchecked") ThreadLocal<Object> active=(ThreadLocal<Object>)execution.get(runtime);
            Object task=a.field(null,"A","a",a.type("c"));
            waitFor(a.submit(()->{
                active.set(task);
                try{
                    runtime.sending(Protocol.packet(11,out->out.writeByte(7)));
                    runtime.received(Protocol.packet(-30,out->out.writeByte(-1)));
                    check(!runtime.waitResponse(1),"Unrelated character updates do not acknowledge item actions");
                    runtime.received(Protocol.packet(11,out->{}));
                    check(runtime.waitResponse(1),"Response received before wait is retained");
                    runtime.sending(Protocol.sub(-30,-109,out->{}));
                    runtime.received(Protocol.sub(-30,-108,out->{}));
                    check(!runtime.waitResponse(1),"Grouped opcodes require matching subcommand");
                    runtime.received(Protocol.sub(-30,-109,out->{}));
                    check(runtime.waitResponse(1),"Matching grouped response completes wait");
                }finally{active.remove();}
            }));
            CountDownLatch waiting=new CountDownLatch(1);
            CompletableFuture<Throwable> cancelled=new CompletableFuture<>();
            Thread waiter=new Thread(()->{
                pbe.legacy.LegacyEngine prev=pbe.legacy.Bridge.bind(a);
                active.set(task);
                try{runtime.sending(Protocol.packet(11,out->{}));waiting.countDown();runtime.waitResponse(10000);cancelled.complete(null);}
                catch(Throwable error){cancelled.complete(error);}
                finally{active.remove();pbe.legacy.Bridge.unbind(prev);}
            },"auto50-test-wait");
            waiter.setDaemon(true);waiter.setContextClassLoader(a.type("Auto50Task").getClassLoader());waiter.start();
            check(waiting.await(2,TimeUnit.SECONDS),"Native worker begins response wait");
            waitFor(a.command("p"));waitFor(a.command("as50"));
            check(cancelled.get(2,TimeUnit.SECONDS) instanceof Auto50Bridge.Cancelled,"Stopping and restarting cancels old task's wait");
            waitFor(a.command("p"));
            check(b.ready()&&other.isEmpty(),"Stopping A leaves B untouched");
            try(LegacyEngine restored=new LegacyEngine(root.resolve("A"),p->{},s->{})){
                waitFor(restored.initialize());Form loaded=settings(restored);check(!((ChoiceGroup)loaded.items.get(0)).isSelected(0),"Options survive reconnect/restart");
                check(((ChoiceGroup)loaded.items.get(1)).getSelectedIndex()==1&&inputs(loaded).get(5).getString().equals("54321"),"Class and yen reserve survive reconnect/restart");

                // Test Auto50 reconnect at arbitrary map (e.g. Map 32 Khu 0) without forcing map 52
                restored.resumeAutoTask("ts");
                restored.resumeLocation(52,23);
                waitFor(restored.command("as50"));
                check(restored.resumeMapId()==-1&&restored.resumeZone()==-1,"Auto50 clears stale resume map and zone");
                check(restored.autoTaskCommand().isEmpty(),"Auto50 clears stale resumeTaskCommand");
                restored.auto50Reconnect(()->{},true);
                Method resumeMethod=LegacyEngine.class.getDeclaredMethod("resumeAutomation");
                resumeMethod.setAccessible(true);
                resumeMethod.invoke(restored);
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(!restored.isResumeComplete()&&System.nanoTime()<deadline)Thread.sleep(50);
                check(restored.isResumeComplete(),"Auto50 completes resume immediately without map travel");
                check(restored.auto50Running(),"Auto50 is running on current map without forcing gm52 or k23");
            }
            check(errors.isEmpty(),"No fatal engine errors");
            System.out.println("PASS · "+checks+" Auto50 assertions · original task, PBE world, protocol, options, isolation, persistence");
        }finally{try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
