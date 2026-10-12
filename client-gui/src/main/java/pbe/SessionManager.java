package pbe;

import java.util.*;
import java.util.concurrent.*;

public final class SessionManager implements AutoCloseable {
    private final Map<UUID, AccountSession> sessions = new LinkedHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "pbe-scheduler"); t.setDaemon(true); return t;
    });
    private final Semaphore gate = new Semaphore(2, true);
    private long nextLoginAt;
    private final java.nio.file.Path dataRoot;
    private final boolean debug;
    public SessionManager() { this(null); }
    public SessionManager(java.nio.file.Path root) { this(root, false); }
    public SessionManager(java.nio.file.Path root, boolean debug) { dataRoot=root; this.debug=debug; }
    public boolean debug() { return debug; }
    public synchronized AccountSession add(Profile p) {
        if (sessions.containsKey(p.id())) throw new IllegalArgumentException("Trùng ID hồ sơ");
        AccountSession s = new AccountSession(p, scheduler, gate, dataRoot, debug); sessions.put(p.id(), s); return s;
    }
    public synchronized List<AccountSession> all() { return List.copyOf(sessions.values()); }
    public synchronized void remove(UUID id) { AccountSession s = sessions.remove(id); if (s != null) s.close(); }
    public synchronized void connect(AccountSession s, char[] password) {
        for (AccountSession other : sessions.values())
            if (other != s && other.active() && other.connectionProfile().username().equals(s.profile().username())
                    && other.connectionProfile().host().equalsIgnoreCase(s.profile().host()))
                throw new IllegalStateException("Tài khoản này đang hoạt động ở một hồ sơ khác trên server");
        long now = System.currentTimeMillis(), startAt = Math.max(now, nextLoginAt);
        s.connect(password, startAt - now);
        nextLoginAt = startAt + 1200;
    }
    @Override public synchronized void close() {
        sessions.values().forEach(AccountSession::close); scheduler.shutdownNow();
    }
}
