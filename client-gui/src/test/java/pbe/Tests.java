package pbe;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;

public final class Tests {
    private static int assertions;
    private static void check(boolean value, String message) {
        assertions++; if (!value) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        codec(); profiles(); logs(); debugGui(); isolation(); templateCachingAndConcurrentSync();
        System.out.println("PASS · " + assertions + " assertions · codec, settings, redaction, concurrent sessions, lifecycle");
    }
    private static void codec() throws Exception {
        Protocol.Packet packet = Protocol.packet(1, out -> { out.writeShort(100); out.writeShort(200); });
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Protocol.write(new DataOutputStream(output), null, packet);
        check(Arrays.equals(output.toByteArray(), new byte[]{1,0,4,0,100,0,(byte)200}), "Golden movement frame");
        output.reset(); Protocol.write(new DataOutputStream(output), new Protocol.Cipher(new byte[]{1,2,3}), packet);
        check(Arrays.equals(output.toByteArray(), new byte[]{0,2,7,1,102,3,(byte)201}), "Independent known XOR vector");
        byte[] wire = output.toByteArray();
        InputStream fragmented = new ByteArrayInputStream(wire) {
            @Override public synchronized int read(byte[] b, int o, int n) { return super.read(b, o, Math.min(n, 1)); }
        };
        check(Arrays.equals(Protocol.read(new DataInputStream(fragmented), new Protocol.Cipher(new byte[]{1,2,3})).bytes(), packet.bytes()), "Fragmented TCP frame");
        for (int size : new int[]{0, 32767, 32768, 65535}) {
            output.reset();
            Protocol.Cipher encoder = new Protocol.Cipher(new byte[]{9,8,7}), decoder = new Protocol.Cipher(new byte[]{9,8,7});
            byte[] payload = new byte[size]; Arrays.fill(payload, (byte)123);
            Protocol.write(new DataOutputStream(output), encoder, new Protocol.Packet(-28,payload), true);
            Protocol.write(new DataOutputStream(output), encoder, packet, true);
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(output.toByteArray()));
            check(Arrays.equals(Protocol.read(input, decoder).bytes(), payload), "Frame boundary " + size);
            check(Arrays.equals(Protocol.read(input, decoder).bytes(), packet.bytes()), "Cipher continuity " + size);
        }
        byte[] exposed = packet.bytes(); exposed[0] ^= 0x7f;
        check(packet.bytes()[0] == 0, "Packet byte accessor keeps defensive-copy isolation");
        Protocol.Packet utf = Protocol.packet(1, out -> out.writeUTF("Tiếng Việt\u0000\uD83D\uDE00"));
        check(utf.reader().readUTF().equals("Tiếng Việt\u0000\uD83D\uDE00"), "Modified UTF-8");
        try {
            Protocol.read(new DataInputStream(new ByteArrayInputStream(new byte[]{1,0,4,0})), null);
            throw new AssertionError("Truncated frame accepted");
        } catch (EOFException expected) { assertions++; }
        try {
            Protocol.read(new DataInputStream(new ByteArrayInputStream(new byte[]{(byte)-32,1,127,127,127,127})), new Protocol.Cipher(new byte[]{0}));
            throw new AssertionError("Oversized frame accepted");
        } catch (IOException expected) { assertions++; }
        Protocol.Cipher a = Protocol.Cipher.handshake(new Protocol.Packet(-27, new byte[]{3,10,30,10}));
        output.reset(); Protocol.write(new DataOutputStream(output), a, packet);
        Protocol.Packet decoded = Protocol.read(new DataInputStream(new ByteArrayInputStream(output.toByteArray())), new Protocol.Cipher(new byte[]{10,20,30}));
        check(Arrays.equals(packet.bytes(), decoded.bytes()), "Handshake delta key");
    }
    private static void profiles() throws Exception {
        Path root = Files.createTempDirectory("pbe-settings-test");
        try {
            ProfileStore store = new ProfileStore(root);
            Profile a = new Profile(UUID.randomUUID(),"Tài khoản A","alpha","127.0.0.1",14444,"Ninja A",true,2,0);
            Profile b = new Profile(UUID.randomUUID(),"Tài khoản B","beta","localhost",15555,"",false,0,1);
            store.save(a); store.save(b);
            List<Profile> loaded = store.load();
            check(loaded.contains(a) && loaded.contains(b), "Independent UTF-8 profile roundtrip");
            Files.writeString(root.resolve("accounts/broken.properties"), "schemaVersion=999");
            check(store.load().size() == 2 && store.errors().size() == 1, "One corrupt profile does not erase others");
            String file = Files.readString(root.resolve("accounts/"+a.id()+".properties"));
            check(!file.toLowerCase(Locale.ROOT).contains("password"), "No password property");
            store.save(a.withPassword("fixture-secret"));
            Path secretPath = root.resolve("accounts/"+a.id()+".properties");
            file = Files.readString(secretPath);
            check(!file.toLowerCase(Locale.ROOT).contains("password") && !file.contains("fixture-secret"),
                "A non-empty session password is never persisted");
            check(store.load().stream().filter(p -> p.id().equals(a.id())).findFirst().orElseThrow().password().isEmpty(),
                "Reloaded profile has no game password");
            Files.writeString(secretPath, file + "\npassword=legacy-secret\n");
            store.load();
            check(!Files.readString(secretPath).toLowerCase(Locale.ROOT).contains("password"),
                "Loading a legacy profile scrubs its stored password");
        } finally { delete(root); }
    }
    private static void logs() throws Exception {
        PacketLog disabled = new PacketLog();
        Protocol.Packet packet = Protocol.packet(1, out -> out.writeInt(123));
        for (int i=0;i<1800;i++) { disabled.packet(1,"←",packet); disabled.event(1,"fixture"); }
        check(disabled.entries().isEmpty() && disabled.revision()==0,"Normal mode retains no packet or event log");
        PacketLog log = new PacketLog(true);
        log.packet(1,"→", Protocol.sub(-29,-127,out -> out.writeUTF("fixture-secret")));
        check(!log.entries().get(0).detail().contains("fixture-secret") && log.entries().get(0).detail().contains("ẩn"), "Credentials redacted before storage");
        for (int i=0;i<1800;i++) log.event(1,"fixture");
        check(log.entries().size()==1500, "Log ring bound");
    }
    private static void debugGui() throws Exception {
        Path root=Files.createTempDirectory("pbe-debug-gui");
        try {
            ProfileStore store=new ProfileStore(root);
            for(boolean debug:new boolean[]{false,true})try(SessionManager manager=new SessionManager(null,debug)) {
                AccountSession session=manager.add(profile("fixture",14444));
                session.log().event(1,"fixture");
                check(session.log().entries().size()==(debug?1:0),"Manager propagates debug mode to account");
                SwingUtilities.invokeAndWait(()->{
                    Gui.theme(); Gui gui=new Gui(manager,store,root);
                    try {
                        var field=Gui.class.getDeclaredField("tabs");field.setAccessible(true);
                        var tabs=(javax.swing.JTabbedPane)field.get(gui);
                        check((tabs.indexOfTab("Opcode · Debug")>=0)==debug,"Opcode tab exists only in debug mode");
                        check(tabs.indexOfTab("Menu client")>=0 && tabs.indexOfTab("Cài đặt")>=0,"Menus and settings remain available");
                    } catch(ReflectiveOperationException e){throw new AssertionError(e);}
                    finally {gui.shutdown();}
                });
            }
        } finally {delete(root);}
    }
    private static void await(BooleanSupplier condition, String description) throws Exception {
        long end=System.currentTimeMillis()+8000;
        while (!condition.getAsBoolean() && System.currentTimeMillis()<end) Thread.sleep(20);
        check(condition.getAsBoolean(), description);
    }
    private static void isolation() throws Exception {
        try (FixtureServer server = new FixtureServer(); SessionManager manager = new SessionManager()) {
            AccountSession a = manager.add(profile("alpha",server.port())), b = manager.add(profile("beta",server.port()));
            manager.connect(a,"fixture-secret".toCharArray()); manager.connect(b,"fixture-secret".toCharArray());
            await(() -> a.snapshot().state()==AccountSession.State.CHARACTERS && b.snapshot().state()==AccountSession.State.CHARACTERS,"Two concurrent authenticated sessions");
            a.selectCharacter(a.snapshot().generation(),"alpha"); b.selectCharacter(b.snapshot().generation(),"beta");
            await(() -> a.snapshot().state()==AccountSession.State.ONLINE && b.snapshot().state()==AccountSession.State.ONLINE,"Two independent characters online");
            check(a.snapshot().game().hp()==100 && b.snapshot().game().hp()==200,"Per-session model isolation");
            check(a.snapshot().game().notice().contains("Xin chào"), "Map chat uses int character ID plus UTF");
            check(a.log().entries().isEmpty()&&b.log().entries().isEmpty(),"Authenticated sessions collect no log by default");
            preview(manager);
            a.chat(a.snapshot().generation(),-23,"","hello map");
            a.chat(a.snapshot().generation(),-22,"beta","private hello");
            await(()->server.chats.size()==2,"Map and private chat arrive");
            check(server.chats.equals(List.of("alpha:-23::hello map","alpha:-22:beta:private hello")),"Chat opcode, recipient, payload and session match");
            try{a.chat(a.snapshot().generation(),-22,"","hello");throw new AssertionError("Empty recipient accepted");}catch(IllegalArgumentException expected){assertions++;}
            var before = a.snapshot(); long oldGeneration = before.generation();
            a.useItem(before.generation(),before.game().inventoryRevision(),0);
            await(() -> a.snapshot().game().bag().get(0).quantity()==2,"Server response updates A inventory");
            check(b.snapshot().game().bag().get(0).quantity()==3,"A item action does not mutate B");
            var p = a.profile();
            a.updateProfile(new Profile(p.id(),p.label(),p.username(),p.host(),p.port(),"alpha",true,1,0));
            check(!b.profile().reconnect(),"Settings isolation");
            a.disconnect(); check(b.snapshot().state()==AccountSession.State.ONLINE,"Disconnect A preserves B");
            manager.connect(a,"fixture-secret".toCharArray());
            await(() -> a.snapshot().state()==AccountSession.State.ONLINE,"A reconnect creates fresh state with preferred character");
            check(a.snapshot().generation()>oldGeneration && a.snapshot().game().bag().get(0).quantity()==3,"New generation and inventory");
            try {
                a.useItem(oldGeneration,before.game().inventoryRevision(),0);
                throw new AssertionError("Stale action accepted");
            } catch (IllegalStateException expected) { assertions++; }
            AccountSession duplicate = manager.add(profile("beta",server.port()));
            try { manager.connect(duplicate,"fixture-secret".toCharArray()); throw new AssertionError("Duplicate login accepted"); }
            catch (IllegalStateException expected) { assertions++; }
            AccountSession denied = manager.add(profile("denied",server.port()));
            manager.connect(denied,"fixture-secret".toCharArray());
            await(() -> denied.snapshot().state()==AccountSession.State.ATTENTION, "Authentication rejection is surfaced without retries");
            check(b.snapshot().state()==AccountSession.State.ONLINE, "Authentication failure does not disconnect B");
            AccountSession canceled = manager.add(profile("canceled",server.port()));
            manager.connect(canceled,"fixture-secret".toCharArray()); canceled.disconnect();
            Thread.sleep(1400);
            check(canceled.snapshot().state()==AccountSession.State.OFFLINE, "Cancel queued login remains offline");
            check(server.errors.isEmpty(),"Fixture server protocol validation: "+server.errors);
        }
    }
    private static void templateCachingAndConcurrentSync() throws Exception {
        Path root = Files.createTempDirectory("pbe-template-cache-test");
        String prevCacheDir = System.getProperty("pbe.cache.dir");
        System.setProperty("pbe.cache.dir", root.toString());
        try (FixtureServer server = new FixtureServer(); SessionManager manager = new SessionManager()) {
            int initialSharedBundles = GameState.sharedTemplateBundleCount();
            AccountSession first = manager.add(profile("alpha", server.port()));
            manager.connect(first, "fixture-secret".toCharArray());
            await(() -> first.snapshot().state() == AccountSession.State.CHARACTERS, "First session syncs templates");
            first.selectCharacter(first.snapshot().generation(), "alpha");
            await(() -> first.snapshot().state() == AccountSession.State.ONLINE, "First session enters ONLINE");
            check(server.templateRequests.get() == 4, "First session downloads all 4 templates once");
            check(first.snapshot().game().templates() == 1, "First session loads item templates");
            check(first.experiencePercent(150) == 2.5, "First session loads experience table");
            check(GameState.sharedTemplateBundleCount() == initialSharedBundles + 1,
                "First server version creates one shared immutable template bundle");

            // Connect 5 more accounts in parallel with the same server version -> must hit cache cleanly with 0 network template requests
            List<AccountSession> batch = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                String name = "batch" + i;
                AccountSession s = manager.add(new Profile(UUID.randomUUID(), name, name, "127.0.0.1", server.port(), name, true, 4, 0));
                batch.add(s);
                manager.connect(s, "fixture-secret".toCharArray());
            }
            await(() -> batch.stream().allMatch(s -> s.snapshot().state() == AccountSession.State.ONLINE),
                "All 5 subsequent parallel sessions reuse cached templates and enter ONLINE quickly");
            check(server.templateRequests.get() == 4, "Cached logins make 0 extra wire template requests, got " + server.templateRequests.get());
            check(batch.get(0).snapshot().game().templates() == 1 && batch.get(0).experiencePercent(150) == 2.5,
                "Cached session populates GameState templates and experienceRequirements");
            check(GameState.sharedTemplateBundleCount() == initialSharedBundles + 1,
                "Six accounts on one server version share one template bundle");

            // Server version bump invalidates old cache automatically
            server.templateVersion = 2;
            AccountSession updated = manager.add(profile("beta", server.port()));
            manager.connect(updated, "fixture-secret".toCharArray());
            await(() -> updated.snapshot().state() == AccountSession.State.CHARACTERS, "Version bump re-syncs from server");
            check(server.templateRequests.get() == 8, "Version bump triggers fresh 4-template download");
            check(GameState.sharedTemplateBundleCount() == initialSharedBundles + 2,
                "A server version bump gets an isolated shared template bundle");

            // Server -26 rejection during SYNCING fails immediately with server message instead of timing out at 40s
            server.rejectOnSyncForUser = "syncdeny";
            AccountSession syncRejected = manager.add(profile("syncdeny", server.port()));
            manager.connect(syncRejected, "fixture-secret".toCharArray());
            await(() -> syncRejected.snapshot().state() == AccountSession.State.ATTENTION
                    && syncRejected.snapshot().status().contains("Giới hạn IP"),
                "Server -26 rejection during SYNCING surfaces immediately");
            check(server.errors.isEmpty(), "Template cache fixture validation: " + server.errors);
        } finally {
            if (prevCacheDir == null) System.clearProperty("pbe.cache.dir");
            else System.setProperty("pbe.cache.dir", prevCacheDir);
            delete(root);
        }
    }
    private static Profile profile(String name,int port) {
        return new Profile(UUID.randomUUID(),name,name,"127.0.0.1",port,"",false,0,0);
    }
    private static void preview(SessionManager manager) throws Exception {
        String filename = System.getProperty("pbe.preview");
        if (filename == null) return;
        Path root = Files.createTempDirectory("pbe-preview-fixture");
        try {
            ProfileStore store = new ProfileStore(root);
            SwingUtilities.invokeAndWait(() -> {
                Gui.theme();
                Gui gui = new Gui(manager, store, root);
                gui.setSize(1360, 900); gui.addNotify(); Main.layout(gui);
                BufferedImage image = new BufferedImage(1360, 900, BufferedImage.TYPE_INT_RGB);
                Graphics2D graphics = image.createGraphics(); gui.printAll(graphics);
                graphics.setColor(new Color(160, 69, 30)); graphics.setFont(new Font("SansSerif", Font.BOLD, 12));
                graphics.drawString("DỮ LIỆU MÔ PHỎNG · 2 TÀI KHOẢN ĐỘC LẬP", 805, 879); graphics.dispose();
                try { ImageIO.write(image,"png",Path.of(filename).toFile()); }
                catch (IOException e) { throw new RuntimeException(e); }
                gui.shutdown(); gui.removeNotify();
            });
        } finally { delete(root); }
    }
    static void delete(Path root) throws IOException {
        try (var files=Files.walk(root)) { for (Path p:files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }
    static final class FixtureServer implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0,50,InetAddress.getLoopbackAddress());
        final List<String> errors = new CopyOnWriteArrayList<>();
        final List<String> chats = new CopyOnWriteArrayList<>();
        final List<Socket> clients = new CopyOnWriteArrayList<>();
        final ExecutorService pool = Executors.newCachedThreadPool();
        final AtomicInteger templateRequests = new AtomicInteger();
        volatile byte templateVersion = 1;
        volatile String rejectOnSyncForUser = "";
        volatile boolean closed;
        FixtureServer() throws IOException {
            pool.submit(() -> { while (!closed) try {
                Socket socket = server.accept(); clients.add(socket); pool.submit(() -> client(socket));
            } catch (IOException e) { if (!closed) errors.add("accept"); } });
        }
        int port() { return server.getLocalPort(); }
        void client(Socket socket) {
            try (socket) {
                DataInputStream in=new DataInputStream(socket.getInputStream());
                DataOutputStream out=new DataOutputStream(socket.getOutputStream());
                Protocol.Packet hello=Protocol.read(in,null);
                if (hello.command()!=-27 || hello.size()!=0) throw new IOException("Bad hello");
                byte[] key = new byte[]{(byte)(clients.indexOf(socket)+12),20,30};
                Protocol.write(out,null,new Protocol.Packet(-27,new byte[]{3,key[0],(byte)(key[0]^key[1]),(byte)(key[1]^key[2])}));
                Protocol.Cipher cipher=new Protocol.Cipher(key);
                String username=""; int quantity=3;
                while (!closed) {
                    Protocol.Packet packet=Protocol.read(in,cipher);
                    DataInputStream body=packet.reader(); int sub=Protocol.grouped(packet.command())?body.readByte():256;
                    Protocol.Packet response=null;
                    if(packet.command()==-29 && sub==-125) {
                        if (body.readByte()!=1 || body.readByte()!=1) throw new IOException("Bad client type");
                        body.readBoolean(); body.readInt(); body.readInt(); body.readBoolean(); body.readBoolean();
                        body.readUTF(); body.readInt(); body.readByte(); body.readByte(); body.readInt(); body.readUTF(); GameState.end(body);
                    } else if(packet.command()==-29 && sub==-127) {
                        username=body.readUTF();
                        if(!body.readUTF().equals("fixture-secret") || !body.readUTF().equals("2.5.1")) throw new IOException("Bad login");
                        body.readUTF(); body.readUTF(); body.readUTF(); body.readByte(); GameState.end(body);
                        response=username.equals("denied")
                            ? Protocol.packet(-26,o -> o.writeUTF("Sai thông tin đăng nhập"))
                            : Protocol.sub(-28,-123,o -> o.write(new byte[]{templateVersion,templateVersion,templateVersion,templateVersion}));
                    } else if(packet.command()==-28 && sub>=-122 && sub<=-119) {
                        templateRequests.incrementAndGet();
                        response=templates(sub, templateVersion);
                    }
                    else if(packet.command()==-28 && sub==-101) {
                        if(username.equals(rejectOnSyncForUser)) {
                            response=Protocol.packet(-26,o -> o.writeUTF("Giới hạn IP đăng nhập"));
                        } else {
                            final String name=username;
                            response=Protocol.sub(-28,-126,o -> {o.writeByte(1);o.writeByte(0);o.writeUTF(name);o.writeUTF("Kiếm");o.writeByte(10);for(int i=0;i<4;i++)o.writeShort(0);});
                        }
                    } else if(packet.command()==-28 && sub==-126) {
                        if(!body.readUTF().equals(username)) throw new IOException("Wrong character");
                        Protocol.write(out,cipher,me(username),true);
                        Protocol.write(out,cipher,zone(),true);
                        response=Protocol.packet(-23,o -> {o.writeInt(123456);o.writeUTF("Xin chào");});
                    } else if(packet.command()==11) {
                        if(body.readUnsignedByte()!=0)throw new IOException("Wrong slot");
                        final int n=--quantity; response=Protocol.packet(7,o -> {o.writeByte(0);o.writeShort(n);});
                    } else if(packet.command()==-23||packet.command()==-22) {
                        String recipient=packet.command()==-22?body.readUTF():"";String text=body.readUTF();GameState.end(body);
                        chats.add(username+":"+packet.command()+":"+recipient+":"+text);
                    } else throw new IOException("Unexpected "+packet.command()+"/"+sub);
                    if(response!=null)Protocol.write(out,cipher,response,true);
                }
            } catch(EOFException | SocketException expected) {}
            catch(Exception e) {errors.add(e.getClass().getSimpleName()+": "+e.getMessage());}
        }
        static Protocol.Packet templates(int sub, byte version) throws IOException {
            return Protocol.sub(-28,sub,o -> {
                o.writeByte(version);
                if(sub==-122){for(int i=0;i<5;i++)o.writeInt(0);o.writeByte(0);o.writeByte(2);o.writeLong(100);o.writeLong(2000);}
                if(sub==-121){o.writeByte(1);o.writeUTF("Làng");o.writeByte(0);o.writeShort(0);}
                if(sub==-119){o.writeByte(0);o.writeShort(1);o.writeByte(16);o.writeByte(2);o.writeUTF("Bình HP");o.writeUTF("Hồi HP");o.writeByte(1);o.writeShort(0);o.writeShort(0);o.writeBoolean(false);}
                if(sub==-120){o.writeByte(0);o.writeByte(0);}
            });
        }
        static Protocol.Packet me(String name) throws IOException {
            return Protocol.sub(-30,-127,o -> {
                o.writeInt(1);o.writeUTF("");o.writeByte(0);o.writeByte(0);o.writeShort(0);o.writeByte(4);o.writeUTF(name);o.writeByte(0);o.writeByte(0);
                o.writeInt(300);o.writeInt(name.equals("alpha")?100:200);o.writeInt(50);o.writeInt(40);o.writeLong(1000);o.writeLong(0);
                o.writeShort(0);o.writeShort(0);o.writeByte(1);o.writeShort(0);o.writeShort(0);o.writeShort(0);o.writeInt(0);o.writeInt(0);o.writeShort(0);o.writeByte(0);
                o.writeInt(100);o.writeInt(200);o.writeInt(3);o.writeByte(2);
                o.writeShort(0);o.writeBoolean(true);o.writeBoolean(false);o.writeShort(3);o.writeShort(-1);
                for(int i=0;i<16;i++)o.writeShort(-1);
            });
        }
        static Protocol.Packet zone() throws IOException {
            return Protocol.packet(-18,o -> {
                o.writeByte(1);o.writeByte(1);o.writeByte(1);o.writeByte(1);o.writeUTF("Làng");o.writeByte(0);o.writeShort(100);o.writeShort(200);
                for(int i=0;i<5;i++)o.writeByte(0);
            });
        }
        public void close() throws IOException {closed=true;server.close();for(Socket s:clients)s.close();pool.shutdownNow();}
    }
}
