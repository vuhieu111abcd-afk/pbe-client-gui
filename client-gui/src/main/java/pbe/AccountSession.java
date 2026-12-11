package pbe;

import java.io.*;
import pbe.legacy.LegacyEngine;
import pbe.legacy.TradeRuntime;
import java.net.*;
import java.nio.channels.SocketChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class AccountSession implements AutoCloseable {
    public enum State {
        OFFLINE("Ngoại tuyến"), QUEUED("Chờ kết nối"), CONNECTING("Đang kết nối"),
        HANDSHAKING("Nhận khóa"), AUTHENTICATING("Đăng nhập"), SYNCING("Đồng bộ dữ liệu"),
        CHARACTERS("Chọn nhân vật"), ENTERING("Vào nhân vật"), ONLINE("Đang online"),
        RETRY_WAIT("Chờ kết nối lại"), ATTENTION("Cần xử lý");
        public final String label;
        State(String label) { this.label = label; }
    }
    public record Snapshot(Profile profile, long generation, State state, String status,
                           GameState.View game, long received, long sent, long lastReceived) {}
    public record Summary(Profile profile, long generation, State state, String status,
                          String charName, String map, int zone, boolean characterReady,
                          boolean mapReady, long menuRevision) {}
    @FunctionalInterface private interface Action { Protocol.Packet create(GameState game) throws IOException; }
    private static final int MAX_OUTGOING_QUEUE = 1024;
    private static final ThreadPoolExecutor CONNECT_POOL = createConnectPool();
    private static ThreadPoolExecutor createConnectPool() {
        var counter = new AtomicInteger();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(6, 6, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "pbe-connect-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }
    private static final class Run {
        final long generation;
        final Profile profile;
        final char[] password;
        final ArrayDeque<Action> outgoing = new ArrayDeque<>(4);
        final GameState game = new GameState();
        final Set<Integer> pending = new HashSet<>();
        final Map<Integer,Integer> versions = new HashMap<>();
        volatile SocketChannel channel;
        volatile NioSocketMux.Handle mux;
        volatile ScheduledFuture<?> watch;
        volatile ScheduledFuture<?> delayedStart;
        volatile Future<?> connectFuture;
        volatile LegacyEngine legacy;
        volatile boolean stopped;
        volatile long writingSince;
        Protocol.Cipher cipher;
        boolean permit;
        long phaseSince = System.currentTimeMillis();
        int npc;
        boolean itemPending;
        Run(long generation, Profile profile, char[] password) {
            this.generation = generation; this.profile = profile; this.password = password.clone();
        }
    }
    private Profile profile;
    private final java.nio.file.Path dataRoot;
    private final ScheduledExecutorService scheduler;
    private final Semaphore loginGate;
    private final PacketLog log;
    private State state = State.OFFLINE;
    private String status = "Sẵn sàng";
    private Run run;
    private long generation, sent, received, lastReceived;
    private int attempts;
    private char[] password = new char[0];
    private ScheduledFuture<?> retry;
    private boolean closed;
    private boolean resumeAuto50;
    private boolean resumePkNegative;
    private boolean everOnline;
    private String resumeTaskCommand="";
    private int resumeMapId=-1,resumeZone=-1;
    private long lastAuto50Reconnect;
    private String auto50Character="";
    volatile long loginGateTimeoutMs = 30_000L;
    volatile long engineInitTimeoutMs = 30_000L;
    volatile long queuedTimeoutMs = 70_000L;
    volatile long connectingTimeoutMs = 25_000L;
    volatile long handshakeTimeoutMs = 40_000L;
    volatile long watchdogIntervalMs = 1_000L;
    public AccountSession(Profile profile, ScheduledExecutorService scheduler, Semaphore loginGate) {
        this(profile,scheduler,loginGate,null);
    }
    public AccountSession(Profile profile, ScheduledExecutorService scheduler, Semaphore loginGate, java.nio.file.Path dataRoot) {
        this(profile,scheduler,loginGate,dataRoot,false);
    }
    public AccountSession(Profile profile, ScheduledExecutorService scheduler, Semaphore loginGate, java.nio.file.Path dataRoot, boolean debug) {
        this.profile = profile; this.scheduler = scheduler; this.loginGate = loginGate; this.dataRoot=dataRoot;
        log = new PacketLog(debug);
    }
    public synchronized Profile profile() { return profile; }
    synchronized Profile connectionProfile() { return run != null && active() ? run.profile : profile; }
    public synchronized void updateProfile(Profile value) {
        if (!value.id().equals(profile.id())) throw new IllegalArgumentException("Account ID mismatch");
        profile = value;
        if (!profile.reconnect() && state == State.RETRY_WAIT) disconnect();
        if (dataRoot != null) {
            try { new ProfileStore(dataRoot).save(profile); } catch (Throwable ignored) {}
        }
    }
    public PacketLog log() { return log; }
    private final CopyOnWriteArrayList<Consumer<String>> noticeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<String>> logListeners = new CopyOnWriteArrayList<>();
    public void addNoticeListener(Consumer<String> listener) { if (listener != null) noticeListeners.add(listener); }
    public void removeNoticeListener(Consumer<String> listener) { if (listener != null) noticeListeners.remove(listener); }
    public void addLogListener(Consumer<String> listener) { if (listener != null) logListeners.add(listener); }
    public void removeLogListener(Consumer<String> listener) { if (listener != null) logListeners.remove(listener); }
    public void dispatchNotice(String message) { dispatchNotice(message, true); }
    private void dispatchNotice(String message, boolean recordToLog) {
        if (message == null) return;
        // Skip public chat, unsolicited ad-bot PMs, and music marquees from both live CLI feed and session logs.
        if (!recordToLog || SessionLogRecorder.isIgnoredBroadcastOrPublicChat(message)) return;
        for (Consumer<String> l : noticeListeners) {
            try { l.accept(message); } catch (Throwable ignored) {}
        }
        for (Consumer<String> l : logListeners) {
            try { l.accept(message); } catch (Throwable ignored) {}
        }
    }
    public synchronized State state() { return state; }
    public synchronized Snapshot snapshot() {
        return new Snapshot(profile, generation, state, status,
            run == null ? new GameState().view() : run.game.view(), received, sent, lastReceived);
    }
    public synchronized Summary summary() {
        if (run == null) {
            return new Summary(profile, generation, state, status, "", "", 0, false, false, 0L);
        }
        GameState g = run.game;
        return new Summary(profile, generation, state, status, g.name, g.map, g.zone, g.characterReady, g.mapReady, g.menuRevision);
    }
    public synchronized long menuRevision() {
        return run == null ? 0L : run.game.menuRevision;
    }
    public synchronized List<String> npcMenu() {
        return run == null ? List.of() : run.game.menu;
    }
    public synchronized boolean active() {
        return state != State.OFFLINE && state != State.ATTENTION;
    }
    public synchronized void connect(char[] secret) { connect(secret, 0); }
    synchronized void connect(char[] secret, long delayMillis) {
        if (closed || active()) throw new IllegalStateException("Phiên đang hoạt động");
        if (profile.username().isBlank() || secret.length == 0) throw new IllegalArgumentException("Nhập tài khoản và mật khẩu");
        Arrays.fill(password, '\0'); password = secret.clone(); attempts = 0;
        everOnline=false;resumeAuto50=false;resumePkNegative=false;resumeTaskCommand="";resumeMapId=-1;resumeZone=-1;auto50Character="";lastAuto50Reconnect=0;
        String passStr = new String(secret);
        if (profile.password().isEmpty() || !profile.password().equals(passStr)) {
            updateProfile(profile.withPassword(passStr));
        }
        start(delayMillis);
    }
    private synchronized void start() { start(0); }
    private synchronized void start(long delayMillis) {
        if (closed) return;
        Run next = new Run(++generation, profile, password);
        run = next; sent = received = lastReceived = 0;
        setState(State.QUEUED, "Chờ lượt kết nối");
        next.phaseSince = System.currentTimeMillis() + Math.max(0L, delayMillis);
        next.watch = scheduler.scheduleAtFixedRate(() -> watchdog(next), watchdogIntervalMs, watchdogIntervalMs, TimeUnit.MILLISECONDS);
        if (delayMillis > 0) {
            next.delayedStart = scheduler.schedule(() -> submitConnect(next), delayMillis, TimeUnit.MILLISECONDS);
        } else {
            submitConnect(next);
        }
    }
    private void submitConnect(Run next) {
        synchronized (this) {
            if (!current(next)) return;
        }
        next.connectFuture = CONNECT_POOL.submit(() -> {
            try { network(next); }
            catch (Throwable error) {
                synchronized (this) {
                    if (current(next)) fail(next, "Lỗi luồng kết nối (" + error.getClass().getSimpleName() + ")", true);
                }
            }
        });
    }
    private boolean current(Run value) { return run == value && !value.stopped && !closed; }
    private void setState(State value, String detail) {
        state = value; status = detail;
        if (run != null) run.phaseSince = System.currentTimeMillis();
        log.event(generation, value.label + " · " + detail);
    }
    private void network(Run c) {
        boolean handedOff = false;
        try {
            synchronized (this) {
                if (!current(c)) return;
                c.phaseSince = System.currentTimeMillis();
            }
            if (!loginGate.tryAcquire(loginGateTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new IOException("Hàng chờ kết nối đang bận, thử lại sau");
            }
            synchronized(this){if(!current(c)){loginGate.release();return;}c.permit=true;}
            if (dataRoot != null) {
                LegacyEngine engine;
                synchronized(this) {
                    if(!current(c))return;
                    c.legacy=new LegacyEngine(dataRoot.resolve("client-settings").resolve(c.profile.id().toString()),
                        packet -> { if(Boolean.getBoolean("pbe.legacy.passive"))return; synchronized(this) { if(current(c))try {enqueue(c,game->packet);}catch(IOException e){fail(c,"Hàng đợi logic đầy",true);} } },
                        message -> { log.event(c.generation,message); dispatchNotice(message); },
                        message -> { synchronized(this){if(current(c))fail(c,message,true);} });
                    engine = c.legacy;
                    engine.auto50Reconnect(()->scheduler.execute(()->restartAuto50(c)),resumeAuto50);
                    engine.gearReconnect(()->scheduler.execute(()->restartGearSync(c)));
                    engine.resumeAutoTask(resumeTaskCommand);
                    engine.resumePkNegative(resumePkNegative);
                    engine.resumeLocation(resumeMapId,resumeZone);
                    engine.scheduledReconnect(()->scheduler.execute(()->scheduledReconnect(c)));
                }
                try { engine.initialize(c.profile.host(),c.profile.port(),c.profile.serverId()).get(engineInitTimeoutMs,TimeUnit.MILLISECONDS); }
                catch(ExecutionException|TimeoutException e){throw new IOException("Không khởi tạo được logic client",e);}
            }
            SocketChannel channel;
            synchronized (this) {
                if (!current(c)) return;
                setState(State.CONNECTING, c.profile.host() + ":" + c.profile.port()
                    + (c.profile.proxy() == null ? "" : " qua " + c.profile.proxy()));
                channel = SocketChannel.open();
                c.channel = channel;
            }
            if (c.profile.proxy() == null) channel.socket().connect(new InetSocketAddress(c.profile.host(), c.profile.port()), 10_000);
            else c.profile.proxy().connect(channel, c.profile.host(), c.profile.port(), 10_000);
            if (Thread.currentThread().isInterrupted()) {
                try { channel.close(); } catch (IOException ignored) {}
                return;
            }
            channel.socket().setTcpNoDelay(true);
            channel.socket().setKeepAlive(true);
            channel.configureBlocking(false);
            synchronized (this) {
                if (!current(c)) {
                    try { channel.close(); } catch (IOException ignored) {}
                    return;
                }
                setState(State.HANDSHAKING, "Đang nhận khóa của phiên");
                c.mux = NioSocketMux.SHARED.register(channel, muxHandler(c));
                enqueue(c, game -> Protocol.packet(-27, out -> {}));
                handedOff = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            synchronized (this) {
                if (current(c)) fail(c, networkError(e), true);
            }
        } catch (Throwable error) {
            synchronized (this) {
                if (current(c)) fail(c, "Lỗi kết nối (" + error.getClass().getSimpleName() + ")", true);
            }
        } finally {
            if (!handedOff) {
                Arrays.fill(c.password, '\0');
                synchronized (this) {
                    if (c.watch != null) c.watch.cancel(false);
                    releasePermit(c);
                }
                closeSocket(c);
            }
        }
    }
    private NioSocketMux.Handler muxHandler(Run c) {
        return new NioSocketMux.Handler() {
            @Override
            public void onPacket(Protocol.Packet packet) throws IOException {
                List<PendingNotice> pendingNotices;
                LegacyEngine legacyRef;
                synchronized (AccountSession.this) {
                    if (!current(c)) return;
                    received++; lastReceived = System.currentTimeMillis();
                    log.packet(c.generation, "←", packet);
                    if (c.cipher == null) {
                        if (packet.command() != -27) throw new IOException("Expected handshake -27");
                        c.cipher = Protocol.Cipher.handshake(packet);
                        if (c.mux != null) c.mux.setCipher(c.cipher);
                        setState(State.AUTHENTICATING, "Gửi thông tin client 2.5.1");
                        sendAuthPackets(c);
                        return;
                    }
                    legacyRef = c.legacy;
                    pendingNotices = new ArrayList<>(1);
                    try {
                        if (c.legacy != null) c.legacy.receive(packet);
                        receive(c, packet, pendingNotices);
                    } catch (LinkageError | pbe.legacy.Bridge.EngineClosed e) {
                        fail(c, "Lỗi logic xử lý gói tin (" + e.getClass().getSimpleName() + ")", true);
                        return;
                    } catch (IOException | RuntimeException e) {
                        String reason = "Không tương thích payload " + packet.command() + "/" + packet.sub()
                            + " (" + e.getClass().getSimpleName() + ")";
                        boolean essential = state == State.AUTHENTICATING || state == State.SYNCING
                            || packet.command() == -18 || (packet.command() == -30 && packet.sub() == -127);
                        if (essential) { fail(c, reason, false); return; }
                        else {
                            if (packet.command() >= 7 && packet.command() <= 22) c.game.inventoryReady = false;
                            log.event(c.generation, reason + " · bỏ qua frame này, không suy đoán dữ liệu");
                        }
                    }
                }
                for (PendingNotice n : pendingNotices) {
                    dispatchNotice(n.message(), n.recordToLog());
                    if (legacyRef != null && !legacyRef.isClosed()) {
                        legacyRef.onServerNotice(n.message());
                    }
                }
            }
            @Override
            public byte[] pollOutgoingFrame() throws IOException {
                while (true) {
                    Action action;
                    synchronized (c.outgoing) {
                        if (c.stopped || c.outgoing.isEmpty()) return null;
                        action = c.outgoing.removeFirst();
                    }
                    synchronized (AccountSession.this) {
                        if (!current(c)) return null;
                        Protocol.Packet packet;
                        try { packet = action.create(c.game); }
                        catch (IllegalArgumentException | IllegalStateException e) {
                            log.event(c.generation, e.getMessage()); continue;
                        }
                        byte[] encoded = Protocol.encode(c.cipher, packet);
                        sent++; log.packet(c.generation, "→", packet);
                        return encoded;
                    }
                }
            }
            @Override
            public void onWriteStallChanged(long writingSince) {
                c.writingSince = writingSince;
            }
            @Override
            public void onError(Throwable error) {
                synchronized (AccountSession.this) {
                    if (current(c)) fail(c, networkError(error), true);
                }
            }
        };
    }
    private void sendAuthPackets(Run c) throws IOException {
        enqueue(c, game -> Protocol.sub(-29, -125, out -> {
            out.writeByte(1); out.writeByte(1); out.writeBoolean(false);
            out.writeInt(240); out.writeInt(320); out.writeBoolean(true); out.writeBoolean(false);
            out.writeUTF("Nokia"); out.writeByte(0); out.writeInt(0);
            out.writeByte(0); out.writeInt(0); out.writeUTF("0");
        }));
        enqueue(c, game -> {
            Protocol.Packet packet = Protocol.sub(-29, -127, out -> {
                out.writeUTF(c.profile.username()); out.writeUTF(new String(c.password));
                out.writeUTF("2.5.1"); out.writeUTF(""); out.writeUTF("");
                out.writeUTF(c.profile.id().toString()); out.writeByte(c.profile.serverId());
            });
            Arrays.fill(c.password, '\0');
            return packet;
        });
    }
    private static String networkError(Throwable e) {
        if (e instanceof SocksProxy.Failure) return e.getMessage();
        if (e instanceof UnknownHostException) return "Không phân giải được tên server";
        if (e instanceof SocketTimeoutException) return "Kết nối quá thời hạn";
        if (e instanceof EOFException) return "Server đóng kết nối";
        if (e instanceof ConnectException) return "Không kết nối được server";
        String msg = e.getMessage();
        if (msg != null && (msg.startsWith("Không khởi tạo được") || msg.startsWith("Hàng chờ kết nối"))) return msg;
        return "Kết nối bị ngắt (" + e.getClass().getSimpleName() + ")";
    }
    private synchronized void watchdog(Run c) {
        if (!current(c)) return;
        long now = System.currentTimeMillis();
        long elapsed = now - c.phaseSince;
        if (c.writingSince > 0 && now - c.writingSince > 15_000) {
            fail(c, "Gửi dữ liệu quá thời hạn", true);
            return;
        }
        long limitMs = switch (state) {
            case QUEUED -> queuedTimeoutMs;
            case CONNECTING -> connectingTimeoutMs;
            case HANDSHAKING, AUTHENTICATING, SYNCING, ENTERING -> handshakeTimeoutMs;
            default -> -1L;
        };
        if (limitMs > 0 && elapsed > limitMs) {
            String subDetail = (status != null && !status.isBlank()) ? " (" + status + ")" : "";
            String serverHint = (c.game.notice != null && !c.game.notice.isBlank()) ? " · Server: " + c.game.notice : "";
            fail(c, "Quá thời hạn ở bước " + state.label + subDetail + serverHint, true);
        }
    }
    private void enqueue(Run c, Action action) throws IOException {
        if (c.stopped) return;
        synchronized (c.outgoing) {
            if (c.outgoing.size() >= MAX_OUTGOING_QUEUE) throw new IOException("Hàng đợi gửi đầy");
            c.outgoing.addLast(action);
        }
        NioSocketMux.Handle h = c.mux;
        if (h != null) h.requestWrite();
    }
    private void releasePermit(Run c) {
        if (c.permit) { c.permit = false; loginGate.release(); }
    }
    private static void closeSocket(Run c) {
        if (c.channel != null) try { c.channel.close(); } catch (IOException ignored) {}
    }
    private void stopRun(Run c) {
        c.stopped = true;
        if (c.watch != null) { c.watch.cancel(false); c.watch = null; }
        if (c.delayedStart != null) { c.delayedStart.cancel(false); c.delayedStart = null; }
        if (c.connectFuture != null) { c.connectFuture.cancel(true); c.connectFuture = null; }
        if (c.legacy != null) { c.legacy.close(); c.legacy = null; }
        if (c.mux != null) { c.mux.close(); c.mux = null; }
        closeSocket(c);
        c.channel = null;
        c.cipher = null;
        c.pending.clear();
        c.versions.clear();
        c.game.items = Map.of();
        c.game.skillTemplates = Map.of();
        c.game.npcs = Map.of();
        c.game.mobs = Map.of();
        c.game.entities = List.of();
        c.game.zones = List.of();
        c.game.menu = List.of();
        synchronized (c.outgoing) { c.outgoing.clear(); }
        Arrays.fill(c.password, '\0');
        releasePermit(c);
    }
    private static final java.util.regex.Pattern RETRY_AFTER_DURATION_PATTERN =
        java.util.regex.Pattern.compile("sau\\s+(\\d+)\\s*(s|sec|giây|giay|p|phút|phut|m|min|h|giờ|gio)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    static boolean isTemporaryLockError(String reason) {
        if (reason == null || reason.isBlank()) return false;
        String lower = reason.toLowerCase(Locale.ROOT);
        if (lower.contains("vĩnh viễn") || lower.contains("vinh vien")) return false;
        if (lower.contains("đăng nhập lại sau") || lower.contains("dang nhap lai sau")
                || lower.contains("chỉ có thể đăng nhập") || lower.contains("chi co the dang nhap")
                || lower.contains("thử lại sau") || lower.contains("thu lai sau")
                || lower.contains("tạm khoá") || lower.contains("tạm khóa") || lower.contains("tam khoa")
                || lower.contains("tạm thời bị khoá") || lower.contains("tạm thời bị khóa")
                || lower.contains("gây lag") || lower.contains("gay lag")) {
            return true;
        }
        boolean mentionsLock = lower.contains("bị khóa") || lower.contains("bị khoá") || lower.contains("bi khoa");
        return mentionsLock && RETRY_AFTER_DURATION_PATTERN.matcher(lower).find();
    }

    static boolean isFatalAuthError(String reason) {
        if (reason == null) return false;
        if (isTemporaryLockError(reason)) return false;
        String lower = reason.toLowerCase(Locale.ROOT);
        if (lower.contains("bảo trì") || lower.contains("bao tri")) return false;
        return lower.contains("mật khẩu") || lower.contains("mat khau")
            || lower.contains("không chính xác") || lower.contains("khong chinh xac")
            || lower.contains("sai thông tin") || lower.contains("sai thong tin")
            || lower.contains("phiên bản") || lower.contains("phien ban")
            || lower.contains("không tồn tại") || lower.contains("khong ton tai")
            || lower.contains("bị khóa") || lower.contains("bi khoa")
            || lower.contains("bị khoá");
    }
    private void fail(Run c, String reason, boolean recoverable) {
        if (!current(c)) return;
        boolean autoWasRunning=resumeAuto50||!resumeTaskCommand.isEmpty()||c.legacy!=null
            &&(c.legacy.auto50Running()||c.legacy.auto50ResumePending()||c.legacy.autoTaskRunning()||c.legacy.isResuming());
        boolean shouldReconnect=(recoverable||autoWasRunning||everOnline)&&!isFatalAuthError(reason);
        resumeAuto50=shouldReconnect&&profile.character().equals(c.profile.character())
            &&(resumeAuto50||c.legacy!=null&&(c.legacy.auto50Running()||c.legacy.auto50ResumePending()
                ||(c.legacy.gear()!=null&&c.legacy.gear().isPausingAuto()&&"auto50 on".equals(c.legacy.gear().farmCommand()))));
        if(resumeAuto50){
            resumeTaskCommand="";resumePkNegative=false;
            resumeMapId=-1;resumeZone=-1;
        } else if(shouldReconnect&&c.legacy!=null&&!c.legacy.auto50Running()){
            String task=c.legacy.autoTaskCommand();
            if(!task.isEmpty())resumeTaskCommand=task;
            else if(c.legacy.ready()&&!c.legacy.isResuming()&&!c.legacy.autoTaskRunning()&&(c.legacy.gear()==null||!c.legacy.gear().isPausingAuto()))resumeTaskCommand="";
            if(c.legacy.isResumeComplete()){
                resumePkNegative=c.legacy.pkNegativeResumePending();
            } else {
                resumePkNegative=resumePkNegative||c.legacy.pkNegativeResumePending();
            }
            if(resumeTaskCommand.isEmpty())resumePkNegative=false;
        }
        if(shouldReconnect&&!resumeAuto50)captureResumeLocation(c);
        if(resumeTaskCommand.isEmpty()&&!resumeAuto50&&(c.legacy==null||c.legacy.gear()==null||!c.legacy.gear().isPausingAuto())){resumeMapId=-1;resumeZone=-1;}
        if(shouldReconnect&&!c.game.name.isEmpty())auto50Character=c.game.name;
        stopRun(c);
        boolean sameIdentity = profile.username().equals(c.profile.username()) && profile.host().equals(c.profile.host())
            && profile.port() == c.profile.port() && profile.serverId() == c.profile.serverId();
        if (shouldReconnect && sameIdentity && profile.reconnect() && profile.retries() > 0 && password.length > 0) {
            int fastLimit = Math.min(3, profile.retries());
            int attemptNo = ++attempts;
            long delaySeconds;
            String waitDetail;
            if (isTemporaryLockError(reason)) {
                delaySeconds = 300; // Tài khoản tạm khóa -> kiểm tra lại mỗi 5 phút rồi tự đăng nhập lại
                waitDetail = reason + " · tài khoản tạm khoá, thử lại sau 5 phút (lần #" + attemptNo + ")";
            } else if (attemptNo <= fastLimit) {
                delaySeconds = Math.min(30, 2 << (attemptNo - 1)) + 5;
                waitDetail = reason + " · thử lại nhanh lần " + attemptNo + "/" + fastLimit + " sau " + delaySeconds + "s";
            } else {
                delaySeconds = 300; // Cứ mỗi 5 phút login lại 1 lần
                waitDetail = reason + " · hết " + fastLimit + " lượt đầu, thử lại sau 5 phút (lần #" + attemptNo + ")";
            }
            setState(State.RETRY_WAIT, waitDetail);
            retry = scheduler.schedule(() -> {
                synchronized (this) {
                    if (!closed && run == c && state == State.RETRY_WAIT) start();
                }
            }, delaySeconds, TimeUnit.SECONDS);
        } else setState(State.ATTENTION, reason);
    }
    public synchronized void disconnect() {
        everOnline=false;
        resumeAuto50=false;
        resumePkNegative=false;
        resumeTaskCommand="";
        auto50Character="";
        resumeMapId=-1;resumeZone=-1;
        if (retry != null) retry.cancel(false);
        if (run != null) stopRun(run);
        Arrays.fill(password, '\0'); password = new char[0];
        setState(State.OFFLINE, "Đã ngắt; dữ liệu hiển thị là lần nhận cuối");
    }
    @Override public synchronized void close() { disconnect(); closed = true; }

    private synchronized void restartAuto50(Run c) {
        if(!current(c)||c.legacy==null||!c.legacy.auto50Running())return;
        boolean sameIdentity=profile.username().equals(c.profile.username())&&profile.host().equals(c.profile.host())
            &&profile.port()==c.profile.port()&&profile.serverId()==c.profile.serverId()&&profile.character().equals(c.profile.character());
        if(!sameIdentity||password.length==0){fail(c,"Auto50: thông tin tài khoản đã đổi, cần đăng nhập lại",false);return;}
        long now=System.currentTimeMillis();
        if(now-lastAuto50Reconnect<60000){fail(c,"Auto50 yêu cầu đăng nhập lại quá nhanh; dừng để kiểm tra cộng điểm",false);return;}
        lastAuto50Reconnect=now;resumeAuto50=true;resumeTaskCommand="";resumePkNegative=false;resumeMapId=-1;resumeZone=-1;
        auto50Character=c.game.name;stopRun(c);
        setState(State.RETRY_WAIT,"Auto50: đăng nhập lại để đồng bộ điểm");
        retry=scheduler.schedule(()->{synchronized(this){if(!closed&&run==c&&state==State.RETRY_WAIT)start();}},3,TimeUnit.SECONDS);
    }

    private volatile long lastGearReconnect;
    private synchronized void restartGearSync(Run c) {
        if(!current(c)||c.legacy==null)return;
        boolean sameIdentity=profile.username().equals(c.profile.username())&&profile.host().equals(c.profile.host())
            &&profile.port()==c.profile.port()&&profile.serverId()==c.profile.serverId();
        if(!sameIdentity||password.length==0)return;
        long now=System.currentTimeMillis();
        if(now-lastGearReconnect<30000)return;
        lastGearReconnect=now;
        String task=c.legacy.autoTaskCommand();
        if(!task.isEmpty())resumeTaskCommand=task;
        else if(c.legacy.gear()!=null&&!c.legacy.gear().farmCommand().isEmpty())resumeTaskCommand=c.legacy.gear().farmCommand();
        captureResumeLocation(c);
        if(!c.game.name.isEmpty())auto50Character=c.game.name;
        log.event(c.generation,"Đập đồ riêng: kết nối lại để đồng bộ túi đồ");
        stopRun(c);
        setState(State.RETRY_WAIT,"Đập đồ riêng: kết nối lại sau 3s để đồng bộ túi đồ");
        retry=scheduler.schedule(()->{synchronized(this){if(!closed&&run==c&&state==State.RETRY_WAIT)start();}},3,TimeUnit.SECONDS);
    }

    private synchronized void scheduledReconnect(Run c) {
        if(!current(c)||c.legacy==null)return;
        long delay=c.legacy.nextScheduledOnDelayMillis();
        if(delay<0){fail(c,"Lịch Auto On-Off đã ngắt kết nối nhưng không tìm thấy giờ ON hợp lệ",false);return;}
        resumeAuto50=c.legacy.auto50Running()||c.legacy.auto50ResumePending()
            ||(c.legacy.gear()!=null&&c.legacy.gear().isPausingAuto()&&"auto50 on".equals(c.legacy.gear().farmCommand()));
        if(resumeAuto50){
            resumeTaskCommand="";resumePkNegative=false;
            resumeMapId=-1;resumeZone=-1;
        } else {
            String task=c.legacy.autoTaskCommand();
            if(!task.isEmpty())resumeTaskCommand=task;
            if(c.legacy.isResumeComplete()){
                resumePkNegative=c.legacy.pkNegativeResumePending();
            } else {
                resumePkNegative=resumePkNegative||c.legacy.pkNegativeResumePending();
            }
            if(resumeTaskCommand.isEmpty())resumePkNegative=false;
            captureResumeLocation(c);
            if(resumeTaskCommand.isEmpty()){resumeMapId=-1;resumeZone=-1;}
        }
        if((resumeAuto50||!resumeTaskCommand.isEmpty())&&!c.game.name.isEmpty())auto50Character=c.game.name;
        stopRun(c);
        long seconds=Math.max(1,(delay+999)/1000);
        setState(State.RETRY_WAIT,"Lịch Auto On-Off: sẽ kết nối lại sau "+seconds+" giây và khôi phục auto");
        retry=scheduler.schedule(()->{synchronized(this){if(!closed&&run==c&&state==State.RETRY_WAIT)start();}},delay,TimeUnit.MILLISECONDS);
    }

    private void captureResumeLocation(Run c) {
        if(c.legacy==null||resumeAuto50)return;
        int mapId=c.legacy.resumeMapId(),zone=c.legacy.resumeZone();
        if((mapId<0||c.legacy.isVillage(mapId)||pbe.legacy.CaveRuntime.isCaveMapId(mapId))&&c.legacy.gear()!=null&&c.legacy.gear().farmMap()>=0&&!c.legacy.isVillage(c.legacy.gear().farmMap())&&!pbe.legacy.CaveRuntime.isCaveMapId(c.legacy.gear().farmMap())){
            mapId=c.legacy.gear().farmMap();
            zone=c.legacy.gear().farmZone();
        }
        if(mapId>=0&&zone>=0&&!c.legacy.isVillage(mapId)&&!pbe.legacy.CaveRuntime.isCaveMapId(mapId)){resumeMapId=mapId;resumeZone=zone;}
    }

    public synchronized double experiencePercent(long total) {
        return run == null ? Double.NaN : run.game.experiencePercent(total);
    }

    private record PendingNotice(String message, boolean recordToLog) {}

    private void receive(Run c, Protocol.Packet packet, List<PendingNotice> pendingNotices) throws IOException {
        DataInputStream in = packet.reader();
        int cmd = packet.command(), sub = Protocol.grouped(cmd) ? in.readByte() : 256;
        GameState g = c.game;
        if (cmd == -28 && sub == -123) {
            if (state != State.AUTHENTICATING) return;
            for (int id = -122; id <= -119; id++) c.versions.put(id, in.readUnsignedByte());
            c.pending.addAll(c.versions.keySet());
            setState(State.SYNCING, "Tải data / map / skill / item");
            int cachedCount = 0;
            for (int id = -122; id <= -119; id++) {
                byte[] cached = loadCachedTemplate(c.profile, id, c.versions.get(id));
                if (cached != null) {
                    try {
                        DataInputStream cachedIn = new DataInputStream(new ByteArrayInputStream(cached, 1, cached.length - 1));
                        applyTemplatePayload(c.profile, g, id, c.versions.get(id), cached, cachedIn);
                        if (c.legacy != null) c.legacy.receive(new Protocol.Packet(-28, cached));
                        c.pending.remove(id);
                        cachedCount++;
                    } catch (IOException | RuntimeException corrupt) {
                        deleteCachedTemplate(c.profile, id);
                    }
                }
            }
            for (int id = -122; id <= -119; id++) {
                if (c.pending.contains(id)) {
                    final int request = id;
                    enqueue(c, game -> Protocol.sub(-28, request, out -> {}));
                }
            }
            if (c.pending.isEmpty()) {
                c.phaseSince = System.currentTimeMillis();
                status = "Đã nạp cache 4/4 nhóm dữ liệu · chờ danh sách nhân vật";
                enqueue(c, game -> Protocol.sub(-28, -101, out -> {}));
            } else if (cachedCount > 0) {
                status = "Đã nạp cache " + cachedCount + "/4 · đang tải phần còn lại";
            }
        } else if (cmd == -28 && sub >= -122 && sub <= -119 && state == State.SYNCING) {
            if (!c.pending.contains(sub)) return;
            in.mark(packet.size());
            int version = in.readUnsignedByte(); in.reset();
            if (version != c.versions.get(sub)) throw new IOException("Data version mismatch");
            byte[] raw = packet.bytes();
            applyTemplatePayload(c.profile, g, sub, version, raw, in);
            saveCachedTemplate(c.profile, sub, raw);
            c.pending.remove(sub); c.phaseSince = System.currentTimeMillis();
            if (c.pending.isEmpty()) {
                status = "Đã nhận 4/4 nhóm dữ liệu · chờ danh sách nhân vật";
                enqueue(c, game -> Protocol.sub(-28, -101, out -> {}));
            } else {
                status = "Đã nhận " + (4 - c.pending.size()) + "/4 nhóm dữ liệu";
            }
        } else if (cmd == -28 && sub == -126) {
            g.readCharacters(in); releasePermit(c);
            setState(State.CHARACTERS, g.characters.isEmpty() ? "Chưa có nhân vật" : "Chọn nhân vật để vào game");
            String preferred=!auto50Character.isEmpty()?auto50Character:c.profile.character();
            if (!preferred.isEmpty() && g.characters.stream().anyMatch(ch -> ch.name().equals(preferred)))
                selectCharacter(c.generation, preferred);
        } else if (cmd == -30 && sub == -127) {
            g.readMe(in); onlineIfReady(c);
        } else if (cmd == -18) {
            g.readZone(in); onlineIfReady(c);
        } else if (cmd == -30 && sub == -122) { int value = in.readInt(); GameState.end(in); g.hp = value; }
        else if (cmd == -30 && sub == -121) { int value = in.readInt(); GameState.end(in); g.mp = value; }
        else if (cmd == -30 && sub == -72) { int value = in.readInt(); GameState.end(in); g.gold = value; }
        else if (cmd == -30 && sub == -123) {
            int coin = in.readInt(), yen = in.readInt(), gold = in.readInt(), hp = in.readInt(), mp = in.readInt();
            in.readByte(); GameState.end(in);
            g.coin = coin; g.yen = yen; g.gold = gold; g.hp = hp; g.mp = mp;
        }
        else if (cmd == -8 || cmd == 95 || (cmd == -30 && sub == -71)) {
            int delta = in.readInt(); GameState.end(in);
            if (cmd == -8) g.yen += delta; else if (cmd == 95) g.coin += delta; else g.gold += delta;
        }
        else if (cmd >= 7 && cmd <= 10 && g.characterReady) { g.updateBag(cmd, in); c.itemPending = false; }
        else if (cmd == 11 && g.inventoryReady) {
            int slot = in.readUnsignedByte(); in.readByte(); int maxHp = in.readInt(), maxMp = in.readInt();
            in.readShort(); in.readShort(); GameState.end(in);
            GameState.Item item = g.bag.get(slot);
            if (item != null) {
                if (item.type() <= 15 || item.quantity() <= 1) g.bag.remove(slot);
                else g.bag.put(slot, new GameState.Item(slot, item.id(), item.name(), item.quantity()-1,
                    item.locked(), item.expires(), item.upgrade(), item.type()));
                g.inventoryRevision++;
            }
            g.maxHp = maxHp; g.maxMp = maxMp; c.itemPending = false;
            if (item != null && item.type() <= 15) {
                g.inventoryReady = false;
                log.event(c.generation, "Đổi trang bị: cần tải lại nhân vật để xác nhận đầy đủ các ô túi.");
            }
        } else if (cmd == 63 || cmd == 40) {
            List<String> choices = new ArrayList<>();
            while (in.available() > 0) choices.add(in.readUTF());
            g.menu = List.copyOf(choices); g.menuRevision++;
        } else if (cmd == 36) {
            int count = in.readUnsignedByte(); List<GameState.Zone> zones = new ArrayList<>();
            for (int i = 0; i < count; i++) zones.add(new GameState.Zone(i, in.readUnsignedByte(), in.readUnsignedByte()));
            GameState.end(in); g.zones = List.copyOf(zones);
        } else if (cmd == -26 || cmd == -24 || cmd == -25) {
            String message = in.readUTF();
            if (cmd == -25 && in.available() > 0) message += ": " + in.readUTF();
            g.notice = message;
            log.event(c.generation, "Server: " + message);
            pendingNotices.add(new PendingNotice("Server: " + message, true));
            if (cmd == -26 && (state == State.HANDSHAKING || state == State.AUTHENTICATING || state == State.SYNCING)) {
                fail(c, message, !isFatalAuthError(message));
            } else if (cmd == -26) {
                c.itemPending = false;
            }
        } else if (cmd == -23) {
            int characterId = in.readInt(); String message = in.readUTF(); GameState.end(in);
            g.notice = "Nhân vật #" + characterId + ": " + message; log.event(c.generation, g.notice);
            pendingNotices.add(new PendingNotice(g.notice, false));
        } else if (cmd == -22 || cmd == -21 || cmd == -20 || cmd == -19) {
            String sender = in.readUTF(), message = in.readUTF();
            GameState.end(in);
            g.notice = sender + ": " + message; log.event(c.generation, g.notice);
            // Exclude public world/party/clan chat and unsolicited/ad-bot PMs from session-log.txt;
            // keep only Menu 18 auto-trade handshake PMs while forwarding all chat to live listeners.
            pendingNotices.add(new PendingNotice(g.notice, cmd == -22 && TradeRuntime.isTradeProtocolMessage(message)));
        } else if (cmd == -16 || cmd == -17) {
            g.mapReady = false; g.entities = List.of(); g.menu = List.of(); g.menuRevision++;
            setState(State.ENTERING, "Đang chuyển bản đồ");
        } else if (g.inventoryReady && (cmd == 13 || cmd == 14 || cmd == 15 || cmd == 16 || cmd == 17
                || cmd == 18 || cmd == 19 || cmd == 20 || cmd == 21 || cmd == 22
                || (cmd == -30 && sub == -107))) {
            g.inventoryReady = false;
            log.event(c.generation, "Túi đồ đã thay đổi qua luồng chưa hỗ trợ; tạm khóa thao tác đồ cho tới lần tải nhân vật tiếp theo.");
        }
    }
    private void onlineIfReady(Run c) {
        if (c.game.characterReady && c.game.mapReady) {
            attempts=0;
            everOnline=true;
            if (!c.game.name.isEmpty()) auto50Character=c.game.name;
            releasePermit(c); setState(State.ONLINE, "Đã vào " + c.game.name);
            if(c.legacy!=null){c.legacy.online();resumeAuto50=false;}
        }
    }
    private Run require(long expected, State required) {
        if (run == null || !current(run) || generation != expected || state != required)
            throw new IllegalStateException("Phiên đã thay đổi hoặc chưa sẵn sàng");
        return run;
    }
    public synchronized LegacyEngine legacy() { return run==null?null:run.legacy; }
    public synchronized void chat(long expected, int channel, String recipient, String text) throws IOException {
        Run c=require(expected,State.ONLINE);
        if(text.isBlank() || text.length()>120)throw new IllegalArgumentException("Nội dung từ 1 đến 120 ký tự");
        if(!Set.of(-23,-22,-21,-20,-19).contains(channel))throw new IllegalArgumentException("Kênh chat không hợp lệ");
        if(channel==-22&&recipient.isBlank())throw new IllegalArgumentException("Nhập người nhận");
        enqueue(c,game->Protocol.packet(channel,out->{if(channel==-22)out.writeUTF(recipient);out.writeUTF(text);}));
    }
    public synchronized void selectCharacter(long expected, String name) throws IOException {
        Run c = require(expected, State.CHARACTERS);
        if (c.game.characters.stream().noneMatch(ch -> ch.name().equals(name))) throw new IllegalArgumentException("Không tìm thấy nhân vật");
        setState(State.ENTERING, "Đang vào " + name);
        enqueue(c, game -> Protocol.sub(-28, -126, out -> out.writeUTF(name)));
    }
    public synchronized void useItem(long expected, long revision, int slot) throws IOException {
        Run c = require(expected, State.ONLINE);
        enqueue(c, game -> {
            if (state != State.ONLINE || !game.inventoryReady || game.inventoryRevision != revision || !game.bag.containsKey(slot))
                throw new IllegalStateException("Túi đồ đã đổi; hãy chọn lại vật phẩm");
            if (c.itemPending) throw new IllegalStateException("Đang chờ phản hồi dùng vật phẩm trước đó");
            if (c.legacy != null) c.legacy.checkItemUse(slot);
            c.itemPending = true; game.inventoryRevision++;
            return Protocol.packet(11, out -> out.writeByte(slot));
        });
    }
    public synchronized void selectSkill(long expected, int id) throws IOException {
        Run c = require(expected, State.ONLINE);
        enqueue(c, game -> {
            GameState.Skill skill = game.skills.stream().filter(s -> s.id() == id).findFirst()
                .orElseThrow(() -> new IllegalStateException("Kỹ năng không còn tồn tại"));
            return Protocol.packet(41, out -> out.writeShort(skill.templateId()));
        });
    }
    public synchronized void openNpc(long expected, int id) throws IOException {
        Run c = require(expected, State.ONLINE);
        enqueue(c, game -> {
            if (!game.mapReady || game.entities.stream().noneMatch(e -> e.kind().equals("NPC") && e.id() == id))
                throw new IllegalStateException("NPC không còn trong map");
            c.npc = id; game.menu = List.of(); game.menuRevision++;
            return Protocol.packet(40, out -> out.writeShort(id));
        });
    }
    public synchronized void chooseMenu(long expected, long revision, int index) throws IOException {
        Run c = require(expected, State.ONLINE);
        enqueue(c, game -> {
            if (game.menuRevision != revision || index < 0 || index >= game.menu.size())
                throw new IllegalStateException("Menu đã thay đổi");
            game.menu = List.of(); game.menuRevision++;
            return Protocol.packet(29, out -> { out.writeByte(0); out.writeByte(c.npc); out.writeByte(index); out.writeByte(0); });
        });
    }
    public synchronized void flushSettings() {
        Run current = run;
        if (current != null && current.legacy != null) current.legacy.flush();
    }
    public synchronized void reloadSettings() {
        Run current = run;
        if (current != null && current.legacy != null) current.legacy.reloadRecords();
    }

    private record TemplateKey(String host, int port, int serverId, int sub, int version, int length, String sha256) {}
    private static final int MAX_SHARED_TEMPLATES = 64;
    private static final Map<TemplateKey, Object> SHARED_TEMPLATES =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<TemplateKey, Object> eldest) {
                return size() > MAX_SHARED_TEMPLATES;
            }
        });

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyTemplatePayload(Profile p, GameState g, int sub, int version, byte[] rawBytes, DataInputStream in) throws IOException {
        TemplateKey key = p != null && rawBytes != null
            ? new TemplateKey(p.host().toLowerCase(Locale.ROOT), p.port(), p.serverId(), sub, version, rawBytes.length, sha256Hex(rawBytes))
            : null;
        Object cached = key != null ? SHARED_TEMPLATES.get(key) : null;
        switch (sub) {
            case -122 -> {
                long[] reqs = cached instanceof long[] arr ? arr : GameState.parseExperienceRequirements(in);
                if (key != null && cached == null) SHARED_TEMPLATES.put(key, reqs);
                g.applyExperienceRequirements(reqs);
            }
            case -121 -> {
                GameState.MapTemplates maps = cached instanceof GameState.MapTemplates mt ? mt : GameState.parseMaps(in);
                if (key != null && cached == null) SHARED_TEMPLATES.put(key, maps);
                g.applyMaps(maps);
            }
            case -120 -> {
                Map<Integer, GameState.Skill> skills = cached instanceof Map<?, ?> m ? (Map<Integer, GameState.Skill>) m : GameState.parseSkills(in);
                if (key != null && cached == null) SHARED_TEMPLATES.put(key, skills);
                g.applySkills(skills);
            }
            case -119 -> {
                Map<Integer, GameState.ItemTemplate> items = cached instanceof Map<?, ?> m ? (Map<Integer, GameState.ItemTemplate>) m : GameState.parseItems(in);
                if (key != null && cached == null) SHARED_TEMPLATES.put(key, items);
                g.applyItems(items);
            }
            default -> throw new IOException("Unknown data category");
        }
    }

    private Path templateCachePath(Profile p, int sub) {
        if (p == null) return null;
        Path base = dataRoot != null ? dataRoot.resolve("template-cache")
            : (System.getProperty("pbe.cache.dir") != null ? Path.of(System.getProperty("pbe.cache.dir")) : null);
        if (base == null) return null;
        String safeHost = p.host().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
        String file = safeHost + "_" + p.port() + "_s" + p.serverId() + "_sub" + (-sub) + ".bin";
        return base.resolve(file);
    }

    private byte[] loadCachedTemplate(Profile p, int sub, int expectedVersion) {
        Path path = templateCachePath(p, sub);
        if (path == null) return null;
        try {
            if (!Files.isRegularFile(path)) return null;
            long size = Files.size(path);
            if (size < 2 || size > Protocol.MAX_FRAME) return null;
            byte[] bytes = Files.readAllBytes(path);
            if (bytes.length < 2 || bytes[0] != (byte) sub || (bytes[1] & 0xFF) != expectedVersion) {
                return null;
            }
            return bytes;
        } catch (IOException e) {
            return null;
        }
    }

    private void saveCachedTemplate(Profile p, int sub, byte[] rawBytes) {
        Path path = templateCachePath(p, sub);
        if (path == null || rawBytes == null || rawBytes.length < 2) return;
        Path tmp = null;
        try {
            Files.createDirectories(path.getParent());
            tmp = Files.createTempFile(path.getParent(), path.getFileName().toString() + ".", ".tmp");
            Files.write(tmp, rawBytes);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException fallback) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    private void deleteCachedTemplate(Profile p, int sub) {
        Path path = templateCachePath(p, sub);
        if (path != null) {
            try { Files.deleteIfExists(path); } catch (IOException ignored) {}
        }
    }
}
