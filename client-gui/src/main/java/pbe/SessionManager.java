package pbe;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class SessionManager implements AutoCloseable {
    private final Map<UUID, AccountSession> sessions = new LinkedHashMap<>();
    private final ScheduledExecutorService scheduler = createScheduler();
    private static ScheduledExecutorService createScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "pbe-scheduler"); t.setDaemon(true); return t;
        });
        exec.setKeepAliveTime(30L, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }
    private final Semaphore gate = new Semaphore(8, true);
    private long nextLoginAt;
    private final java.nio.file.Path dataRoot;
    private final boolean debug;
    private final List<AutoCloseable> resources = new ArrayList<>();
    public SessionManager() { this(null); }
    public SessionManager(java.nio.file.Path root) { this(root, false); }
    public SessionManager(java.nio.file.Path root, boolean debug) { dataRoot=root; this.debug=debug; }
    public synchronized void registerResource(AutoCloseable resource) { if (resource != null) resources.add(resource); }
    public boolean debug() { return debug; }
    public java.nio.file.Path dataRoot() { return dataRoot; }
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
        nextLoginAt = startAt + 200;
    }
    public synchronized int cloneSettings(UUID sourceId, UUID targetId) throws IOException {
        if (sourceId.equals(targetId)) return 0;
        AccountSession source = sessions.get(sourceId);
        if (source != null) source.flushSettings();

        if (dataRoot == null) return 0;
        Path clientSettingsDir = dataRoot.resolve("client-settings");
        Path sourceDir = clientSettingsDir.resolve(sourceId.toString());
        Path targetDir = clientSettingsDir.resolve(targetId.toString());
        Files.createDirectories(targetDir);
        if (!Files.exists(sourceDir)) return 0;
        int count = 0;
        try (var stream = Files.list(sourceDir)) {
            for (Path file : stream.filter(f -> Files.isRegularFile(f) && !f.getFileName().toString().endsWith(".tmp")).toList()) {
                Files.copy(file, targetDir.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                count++;
            }
        }
        AccountSession target = sessions.get(targetId);
        if (target != null) target.reloadSettings();
        return count;
    }
    @Override public synchronized void close() {
        sessions.values().forEach(AccountSession::close); scheduler.shutdownNow();
        for (AutoCloseable r : resources) {
            try { r.close(); } catch (Throwable ignored) {}
        }
        resources.clear();
    }
}
