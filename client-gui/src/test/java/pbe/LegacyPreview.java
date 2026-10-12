package pbe;

import pbe.legacy.LegacyEngine;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import javax.swing.*;
import javax.imageio.ImageIO;

/** Offline visual fixture. No sockets; original menu and forms with simulated account cards. */
public final class LegacyPreview {
    public static void main(String[] args)throws Exception {
        System.setProperty("java.awt.headless","true");Path root=Files.createTempDirectory("pbe-menu-preview");
        ProfileStore store=new ProfileStore(root);
        try(SessionManager manager=new SessionManager()){
            for(String name:java.util.List.of("Tài khoản chính","Tài khoản phụ")){
                Profile p=new Profile(UUID.randomUUID(),name,"demo-"+manager.all().size(),"nj4.teamobi.com",14444,"",false,0,0);AccountSession account=manager.add(p);
                LegacyEngine engine=new LegacyEngine(root.resolve(p.id().toString()),packet->{},s->{});engine.initialize().get(10,TimeUnit.SECONDS);
                Class<?> runClass=Class.forName("pbe.AccountSession$Run");Constructor<?> ctor=runClass.getDeclaredConstructors()[0];ctor.setAccessible(true);Object run=ctor.newInstance(1L,p,new char[0]);
                set(runClass,run,"legacy",engine);set(AccountSession.class,account,"run",run);set(AccountSession.class,account,"generation",1L);set(AccountSession.class,account,"state",AccountSession.State.ONLINE);
            }
            SwingUtilities.invokeAndWait(()->{
                Gui.theme();Gui gui=new Gui(manager,store,root);gui.setSize(1440,960);gui.addNotify();Main.layout(gui);
                try{render(gui,args[0]);}catch(Exception e){throw new RuntimeException(e);}finally{gui.shutdown();gui.removeNotify();}
            });
            LegacyEngine engine=manager.all().get(0).legacy();engine.command("hd").get(10,TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{
                Gui gui=new Gui(manager,store,root);gui.setSize(1440,960);gui.addNotify();Main.layout(gui);
                try{render(gui,args[1]);}catch(Exception e){throw new RuntimeException(e);}finally{gui.shutdown();gui.removeNotify();}
            });
        }finally{Tests.delete(root);}
    }
    private static void set(Class<?> type,Object target,String name,Object value)throws Exception {Field f=type.getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    private static void render(Gui gui,String path)throws Exception {
        BufferedImage image=new BufferedImage(gui.getWidth(),gui.getHeight(),BufferedImage.TYPE_INT_RGB);Graphics2D g=image.createGraphics();gui.printAll(g);g.setColor(new Color(160,69,30));g.drawString("DỮ LIỆU TÀI KHOẢN MÔ PHỎNG · MENU / FORM TỪ JAR GỐC",800,944);g.dispose();ImageIO.write(image,"png",Path.of(path).toFile());
    }
}
