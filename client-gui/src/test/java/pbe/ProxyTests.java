package pbe;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

public final class ProxyTests {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static void await(BooleanSupplier condition, String message) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!condition.getAsBoolean() && System.nanoTime()<end) Thread.sleep(20);
        check(condition.getAsBoolean(),message);
    }
    public static void main(String[] args) throws Exception {
        persistence(); sessions();
        System.out.println("PASS · "+checks+" proxy assertions · persistence, auth, routing, isolation, reconnect, rejection");
    }
    private static void persistence() throws Exception {
        check(SocksProxy.parse("")==null,"Blank proxy keeps direct connection");
        check(SocksProxy.parse("localhost:1080:secret").username().equals("proxyuser"),"Shorthand uses screenshot username");
        SocksProxy proxy=SocksProxy.parse("localhost:1080:custom:secret:with:colon");
        check(proxy.password().equals("secret:with:colon"),"Explicit username permits colons in password");
        for(String invalid:List.of("host","host:nope:u:secret","host:0","host:65536","host:1080:","host:1080::secret","http://host:1080","host:1080:u:"+"a".repeat(256))) {
            try { SocksProxy.parse(invalid); throw new AssertionError("Invalid proxy accepted"); }
            catch(IllegalArgumentException expected) { check(!expected.getMessage().contains("secret"),"Invalid input errors do not echo credentials"); }
        }
        Path root=Files.createTempDirectory("pbe-proxy-test");
        try {
            ProfileStore store=new ProfileStore(root);
            Profile a=Profile.blank().withProxy(proxy), b=Profile.blank();
            store.save(a); store.save(b);
            check(new ProfileStore(root).load().containsAll(List.of(a,b)),"Profiles reload with separate proxy and direct settings");
            check(!a.toString().contains("secret:with:colon"),"Profile string redacts secret");
            Path file=root.resolve("accounts/"+a.id()+".properties");
            check(Files.readString(file).contains("schemaVersion=2"),"Older clients cannot silently open proxy profiles as direct accounts");
            if(Files.getFileStore(file).supportsFileAttributeView("posix"))
                check(Files.getPosixFilePermissions(file).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),"Saved proxy readable by owner only");
            store.save(a.withProxy(null));check(store.load().stream().filter(p->p.id().equals(a.id())).findFirst().orElseThrow().proxy()==null,"Turning proxy off removes saved secret");
            store.save(a);store.delete(a.id());check(store.load().equals(List.of(b))&&!Files.exists(file),"Deleting account removes proxy from disk");
            try(var files=Files.list(file.getParent())){check(files.count()==1,"Atomic save leaves no secret temp files");}
        } finally { Tests.delete(root); }
    }
    private static Profile profile(String user,int port,SocksProxy proxy) {
        return new Profile(UUID.randomUUID(),user,user,"game.test.invalid",port,"",false,0,0,proxy);
    }
    private static void sessions() throws Exception {
        try(Tests.FixtureServer game=new Tests.FixtureServer(); Fixture a=new Fixture(game,"user-a","secret-a",1);
            Fixture b=new Fixture(game,"user-b","secret-b",4);Fixture noAuth=new Fixture(game,"","",3);
            SessionManager manager=new SessionManager()) {
            AccountSession sa=manager.add(profile("alpha",game.port(),a.config())), sb=manager.add(profile("beta",game.port(),b.config()));
            manager.connect(sa,"fixture-secret".toCharArray());manager.connect(sb,"fixture-secret".toCharArray());
            await(()->sa.state()==AccountSession.State.CHARACTERS&&sb.state()==AccountSession.State.CHARACTERS,"Two accounts authenticate through their own proxies");
            check(a.targets.equals(List.of("game.test.invalid:"+game.port()))&&b.targets.equals(a.targets),"Unresolvable game hostname is sent to each proxy without local lookup");
            sa.selectCharacter(sa.snapshot().generation(),"alpha");sb.selectCharacter(sb.snapshot().generation(),"beta");
            await(()->sa.state()==AccountSession.State.ONLINE&&sb.state()==AccountSession.State.ONLINE,"Game protocol continues through both tunnels");
            sa.disconnect();check(sb.state()==AccountSession.State.ONLINE,"Disconnect one proxy leaves other session online");
            manager.connect(sa,"fixture-secret".toCharArray());
            await(()->sa.state()==AccountSession.State.CHARACTERS&&a.targets.size()==2,"Reconnect uses same stored account proxy");
            AccountSession directMethod=manager.add(profile("guest",game.port(),noAuth.config()));manager.connect(directMethod,"fixture-secret".toCharArray());
            await(()->directMethod.state()==AccountSession.State.CHARACTERS,"No-auth proxy and domain reply framing work");
            int count=game.clients.size();
            // A direct connection here would succeed: rejection must not fall back to it.
            Profile deniedProfile=new Profile(UUID.randomUUID(),"bad","bad","127.0.0.1",game.port(),"",false,0,0,
                new SocksProxy("127.0.0.1",a.port(),"user-a","wrong-secret"));
            AccountSession denied=manager.add(deniedProfile);manager.connect(denied,"fixture-secret".toCharArray());
            await(()->denied.state()==AccountSession.State.ATTENTION,"Proxy authentication failure is surfaced");
            check(game.clients.size()==count&&denied.snapshot().status().contains("Proxy SOCKS5"),"Rejected proxy never falls back to direct IP");
            check(!denied.snapshot().toString().contains("wrong-secret"),"Failure status never leaks proxy password");
            try(Socket socket=new Socket(Proxy.NO_PROXY)) {
                a.config().connect(socket,"reject.test.invalid",game.port(),1000);
                throw new AssertionError("Rejected CONNECT accepted");
            } catch(SocksProxy.Failure expected) { check(expected.getMessage().contains("mã 5"),"CONNECT rejection surfaced without game handshake"); }
            check(a.errors.isEmpty()&&b.errors.isEmpty()&&noAuth.errors.isEmpty()&&game.errors.isEmpty(),"Proxy and game fixture validation clean");
        }
    }
    private static final class Fixture implements AutoCloseable {
        final ServerSocket server=new ServerSocket(0,50,InetAddress.getLoopbackAddress());
        final ExecutorService pool=Executors.newCachedThreadPool();
        final List<Socket> clients=new CopyOnWriteArrayList<>();
        final List<String> targets=new CopyOnWriteArrayList<>(),errors=new CopyOnWriteArrayList<>();
        final Tests.FixtureServer game;final String user,pass;final int addressType;volatile boolean closed;
        Fixture(Tests.FixtureServer game,String user,String pass,int addressType)throws IOException {
            this.game=game;this.user=user;this.pass=pass;this.addressType=addressType;
            pool.submit(()->{while(!closed)try{Socket socket=server.accept();clients.add(socket);pool.submit(()->serve(socket));}catch(IOException e){if(!closed)errors.add("accept");}});
        }
        int port(){return server.getLocalPort();}
        SocksProxy config(){return new SocksProxy("127.0.0.1",port(),user,pass);}
        String text(DataInputStream in)throws IOException {byte[] bytes=new byte[in.readUnsignedByte()];in.readFully(bytes);return new String(bytes,StandardCharsets.UTF_8);}
        void send(DataOutputStream out,byte[] bytes)throws IOException {for(byte value:bytes){out.writeByte(value);out.flush();}}
        void serve(Socket socket) {
            try(socket) {
                socket.setSoTimeout(5000);
                DataInputStream in=new DataInputStream(socket.getInputStream());DataOutputStream out=new DataOutputStream(socket.getOutputStream());
                int method=user.isEmpty()?0:2;
                if(in.readUnsignedByte()!=5||in.readUnsignedByte()!=1||in.readUnsignedByte()!=method)throw new IOException("greeting");
                send(out,new byte[]{5,(byte)method});
                if(method==2) {
                    if(in.readUnsignedByte()!=1)throw new IOException("auth version");
                    boolean valid=text(in).equals(user)&text(in).equals(pass);
                    send(out,new byte[]{1,(byte)(valid?0:1)});if(!valid)return;
                }
                if(in.readUnsignedByte()!=5||in.readUnsignedByte()!=1||in.readUnsignedByte()!=0||in.readUnsignedByte()!=3)throw new IOException("connect");
                String host=text(in);int port=in.readUnsignedShort();
                if(host.equals("reject.test.invalid")){send(out,new byte[]{5,5});return;}
                if(!host.equals("game.test.invalid")||port!=game.port())throw new IOException("wrong target");
                targets.add(host+":"+port);
                send(out,new byte[]{5,0,0,(byte)addressType});
                if(addressType==3)send(out,new byte[]{3,'f','o','o'});else send(out,new byte[addressType==1?4:16]);
                send(out,new byte[]{0,0});socket.setSoTimeout(0);game.clients.add(socket);game.client(socket);
            } catch(Exception e){if(!closed)errors.add(e.getClass().getSimpleName()+":"+e.getMessage());}
        }
        public void close()throws IOException {closed=true;server.close();for(Socket socket:clients)socket.close();pool.shutdownNow();}
    }
}
