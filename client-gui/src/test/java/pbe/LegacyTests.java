package pbe;

import pbe.legacy.*;
import javax.microedition.lcdui.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Executes the real original bytecode, with no network or game renderer. */
public final class LegacyTests {
    private static int checks;
    private static void check(boolean yes,String message){checks++;if(!yes)throw new AssertionError(message);}
    private static void waitFor(CompletableFuture<Void> f)throws Exception{f.get(10,TimeUnit.SECONDS);}
    private static int option(LegacyEngine e,String prefix){for(int i=0;i<e.screen().options().size();i++)if(e.screen().options().get(i).label().startsWith(prefix))return i;throw new AssertionError("Missing "+prefix);}
    private static void choose(LegacyEngine e,String prefix)throws Exception{waitFor(e.choose(e.screen().revision(),option(e,prefix),""));}
    private static Form form(LegacyEngine e){check(e.screen().form() instanceof Form,"Expected native form: "+e.screen().title());return (Form)e.screen().form();}
    private static void save(LegacyEngine e,String prefix)throws Exception{Form f=form(e);Command cmd=f.commands.stream().filter(c->c.label.startsWith(prefix)).findFirst().orElseThrow();waitFor(e.formAction(e.screen().revision(),f,cmd,()->{}));e.awaitIdle();}
    private static java.lang.ref.WeakReference<ClassLoader> closedLoader(Path root)throws Exception {
        try(LegacyEngine engine=new LegacyEngine(root,p->{},s->{})) {
            waitFor(engine.initialize());
            var activeField=CaveRuntime.class.getDeclaredField("ACTIVE_RUNTIMES");activeField.setAccessible(true);
            @SuppressWarnings("unchecked") var active=(Map<String,CaveRuntime>)activeField.get(null);
            active.put("closed-loader-"+root.getFileName(),engine.cave());
            return new java.lang.ref.WeakReference<>(engine.type("A").getClassLoader());
        }
    }
    private static void unloading(Path root)throws Exception {
        var reference=closedLoader(root);
        long deadline=System.currentTimeMillis()+5000;
        while(reference.get()!=null && System.currentTimeMillis()<deadline){System.gc();Thread.sleep(100);}
        check(reference.get()==null,"Closed account classloader and original static state can be collected");
    }
    public static void main(String[]args)throws Exception{
        Path root=Files.createTempDirectory("pbe-legacy-tests");List<Protocol.Packet> aPackets=new CopyOnWriteArrayList<>(),bPackets=new CopyOnWriteArrayList<>();List<String> errors=new CopyOnWriteArrayList<>();
        LegacyEngine a=new LegacyEngine(root.resolve("A"),aPackets::add,s->{},errors::add),b=new LegacyEngine(root.resolve("B"),bPackets::add,s->{},errors::add);
        try {
            waitFor(a.initialize());waitFor(b.initialize());
            check(a.screen().options().size()==21,"Full original main menu plus Auto50, gear, trade, daily quest and cave settings");
            choose(a,"Auto Hang động");check(form(a).title.toLowerCase(java.util.Locale.ROOT).contains("hang động"),"Cave settings form opens from main menu");
            waitFor(a.rootMenu());
            choose(a,"Nhiệm vụ hằng ngày");check(form(a).title.contains("Nhiệm vụ"),"Daily quest settings form opens from main menu");
            waitFor(a.rootMenu());
            choose(a,"Giao dịch");check(form(a).title.contains("Giao dịch"),"Trade settings form opens from main menu");
            waitFor(a.rootMenu());
            check(a.type("A")!=b.type("A"),"Same named original classes isolated per account");
            check(aPackets.isEmpty()&&bPackets.isEmpty(),"Initializing menus sends no network requests");
            choose(a,"KC Nhặt");check(a.screen().value().equals("150"),"Original prompt default preserved");
            waitFor(a.choose(a.screen().revision(),0,"321"));waitFor(b.rootMenu());
            check(a.screen().options().stream().anyMatch(o->o.label().equals("KC Nhặt: 321")),"Original input callback applies value");
            check(b.screen().options().stream().anyMatch(o->o.label().equals("KC Nhặt: 150")),"A setting does not change B");
            long old=a.screen().revision();waitFor(a.nstMenu());
            try{waitFor(a.choose(old,0,""));throw new AssertionError("Stale menu accepted");}catch(ExecutionException expected){checks++;}
            check(a.screen().options().size()==13,"Full original NST menu");
            for(String label:List.of("PK Âm","PK Người","List PK","List Không PK","Kích Yên","Cài Skill","Auto nhóm","Auto buff","ON/OFF")) {
                waitFor(a.nstMenu());choose(a,label);check(a.screen().form() instanceof Form,"Native form works: "+label);
            }
            waitFor(a.command("hd"));check(form(a).title.contains("hang động"),"hd opens original cave form");
            waitFor(a.command("cd"));check(form(a).title.contains("PK"),"cd opens original PK form");
            waitFor(a.command("ky"));Form ky=form(a);TextField hp=(TextField)ky.items.stream().filter(x->x instanceof TextField).findFirst().orElseThrow();
            waitFor(a.formAction(a.screen().revision(),ky,ky.commands.get(0),()->hp.setString("43")));a.awaitIdle();
            waitFor(b.command("ky"));check(((TextField)form(b).items.stream().filter(x->x instanceof TextField).findFirst().orElseThrow()).value.equals("60"),"Form settings isolated");
            waitFor(a.rootMenu());choose(a,"Tự động");Form auto=form(a);
            check(((ChoiceGroup)auto.items.get(0)).values.size()==28,"All original auto options except account-owned reconnect");
            TextField threshold=(TextField)auto.items.get(1);waitFor(a.formAction(a.screen().revision(),auto,auto.commands.get(0),()->threshold.setString("37")));a.awaitIdle();
            waitFor(a.rootMenu());choose(a,"Item Nhặt");Form pickup=form(a);TextField ids=(TextField)pickup.items.get(1);
            waitFor(a.formAction(a.screen().revision(),pickup,pickup.commands.get(0),()->ids.setString("1 2 9")));a.awaitIdle();
            waitFor(a.rootMenu());choose(a,"Chặn Spam");save(a,"Thêm");Form add=form(a);TextField name=(TextField)add.items.get(0);
            waitFor(a.formAction(a.screen().revision(),add,add.commands.stream().filter(c->c.label.equals("OK")).findFirst().orElseThrow(),()->name.setString("blocked-ninja")));a.awaitIdle();save(a,"Xong");
            check(a.record("blockList")!=null,"Direct RMS list persisted");
            waitFor(a.taskMenu());check(a.screen().options().size()==8,"Original auto level task menu");
            waitFor(a.rootMenu());choose(a,"Tàn sát");choose(a,"Tàn sát all");
            check(a.autoTaskCommand().equals("ts"),"Starting Tàn sát from the native menu records a reconnect command");
            waitFor(a.command("p"));check(a.messages().stream().anyMatch(t->t.contains("p")),"Stop command dispatched");
            int count=aPackets.size();try{waitFor(a.command("not-a-command"));throw new AssertionError("Unknown command accepted");}catch(ExecutionException expected){checks++;}
            check(aPackets.size()==count,"Unknown command is never sent as public chat");
            waitFor(a.submit(()->{
                Object service=a.call(null,"bK","a",a.type("bK"),new Class<?>[0]);
                a.call(service,"bK","c",void.class,new Class<?>[]{String.class},"fixture chat");
            }));
            check(aPackets.get(aPackets.size()-1).command()==-23&&aPackets.get(aPackets.size()-1).reader().readUTF().equals("fixture chat"),"Original service routes outgoing packet to A");
            check(bPackets.isEmpty(),"A packet never uses B sender");
            a.record("vjpass","not-persisted".getBytes());
            // Start a real legacy task thread and prove close terminates it without affecting B.
            waitFor(a.submit(()->a.call(null,"A","n",void.class,new Class<?>[0])));
            a.close();long deadline=System.currentTimeMillis()+3000;while(a.threadCount()>0&&System.currentTimeMillis()<deadline)Thread.sleep(25);
            check(a.threadCount()==0,"All A workers and original threads stop");check(b.ready(),"B remains ready when A closes");
            try(LegacyEngine restored=new LegacyEngine(root.resolve("A"),p->{},s->{})){
                waitFor(restored.initialize());check(restored.record("vjpass")==null,"Password RMS not persisted");
                check(restored.screen().options().stream().anyMatch(o->o.label().equals("KC Nhặt: 321")),"Extra settings survive reconnect");
                waitFor(restored.command("ky"));check(((TextField)form(restored).items.stream().filter(x->x instanceof TextField).findFirst().orElseThrow()).value.equals("43"),"Original form setting survives reconnect");
                waitFor(restored.rootMenu());choose(restored,"Tự động");check(((TextField)form(restored).items.get(1)).value.equals("37"),"Auto numeric setting survives reconnect");
                waitFor(restored.rootMenu());choose(restored,"Item Nhặt");check(((TextField)form(restored).items.get(1)).value.equals("1 2 9"),"Pickup list survives reconnect");
                check(new String(restored.record("blockList")).contains("blocked-ninja"),"Direct RMS list survives reconnect");
            }
            CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
            CompletableFuture<Void> blocked=b.submit(()->{started.countDown();if(!release.await(4,TimeUnit.SECONDS))throw new AssertionError("Action timeout");});
            check(started.await(1,TimeUnit.SECONDS),"Action worker occupied");
            try{b.receive(Protocol.packet(-26,o->o.writeUTF("fixture-parallel-message")));
                long until=System.currentTimeMillis()+2500;while(b.messages().stream().noneMatch(m->m.contains("fixture-parallel-message"))&&System.currentTimeMillis()<until)Thread.sleep(20);
                check(b.messages().stream().anyMatch(m->m.contains("fixture-parallel-message")),"Network decode continues while an original action waits");
            }finally{release.countDown();}waitFor(blocked);
            check(errors.isEmpty(),"No fatal engine error");
            check(javax.microedition.lcdui.Image.class.getDeclaredFields().length==2,"Headless image holds only width and height");
            unloading(root.resolve("unloading"));
            System.out.println("PASS · "+checks+" legacy assertions · menus, original callbacks, forms, commands, persistence, isolation, thread shutdown");
        }finally{a.close();b.close();try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
