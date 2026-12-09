package pbe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Records a clean, per-account session log into a single .txt file for each run-headless.sh session.
 * Overwrites any previous session log immediately at startup and flushes updates atomically.
 */
public final class SessionLogRecorder implements AutoCloseable {
    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Bangkok");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_HEAD_LINES = 100;
    private static final int MAX_TAIL_LINES = 300;
    private static final int MAX_SESSION_NOTES = 200;
    private static final int MAX_DIAG_LINES = 300;
    private static final long FLUSH_INTERVAL_MS = 10_000L;

    private static final class LogLine {
        final String time;
        final String text;
        int count = 1;

        LogLine(String time, String text) {
            this.time = time;
            this.text = text;
        }

        String format() {
            return count > 1
                ? "[" + time + "] " + text + " (x" + count + ")"
                : "[" + time + "] " + text;
        }
    }

    private static final class AccountEntry {
        final AccountSession session;
        final UUID id;
        String label;
        String username;
        final List<LogLine> head = new ArrayList<>();
        final Deque<LogLine> tail = new ArrayDeque<>();
        int droppedCount = 0;
        LogLine lastLine = null;

        AccountEntry(AccountSession session) {
            this.session = session;
            Profile p = session.profile();
            this.id = p.id();
            this.label = p.label();
            this.username = p.username();
        }

        void append(String time, String message) {
            if (lastLine != null && lastLine.text.equals(message)) {
                lastLine.count++;
                return;
            }
            LogLine entry = new LogLine(time, message);
            lastLine = entry;
            if (head.size() < MAX_HEAD_LINES) {
                head.add(entry);
            } else {
                tail.addLast(entry);
                if (tail.size() > MAX_TAIL_LINES) {
                    tail.removeFirst();
                    droppedCount++;
                }
            }
        }
    }

    private static final class AccountRenderEntry {
        final AccountSession session;
        final String fallbackLabel;
        final String fallbackUsername;
        final List<String> lines;
        final int droppedCount;

        AccountRenderEntry(AccountEntry entry) {
            this.session = entry.session;
            this.fallbackLabel = entry.label;
            this.fallbackUsername = entry.username;
            this.droppedCount = entry.droppedCount;
            List<String> copy = new ArrayList<>(entry.head.size() + entry.tail.size());
            for (LogLine l : entry.head) copy.add(l.format());
            for (LogLine l : entry.tail) copy.add(l.format());
            this.lines = List.copyOf(copy);
        }
    }

    private static final class RenderSnapshot {
        final List<String> notes;
        final List<String> diagnosticLines;
        final List<AccountRenderEntry> accounts;

        RenderSnapshot(List<String> notes, List<String> diagnosticLines, List<AccountRenderEntry> accounts) {
            this.notes = notes;
            this.diagnosticLines = diagnosticLines;
            this.accounts = accounts;
        }
    }

    private final Path logFile;
    private final String startedAt;
    private final List<String> sessionNotes = new ArrayList<>();
    private final Deque<LogLine> diagnostics = new ArrayDeque<>();
    private LogLine lastDiagnostic = null;
    private final Map<UUID, AccountEntry> accounts = new LinkedHashMap<>();
    // Guards only in-memory buffers/flags; never invoke external sessions, engines, or file I/O while holding lock.
    private final Object lock = new Object();
    // Serializes snapshot rendering and atomic file writes outside `lock`.
    private final Object ioLock = new Object();
    private final Thread flusher;
    private boolean dirty = true;
    private boolean flushRequested = false;
    private long lastFlushAt = 0L;
    private boolean closed = false;

    public SessionLogRecorder(Path logFile, Collection<AccountSession> initialAccounts) {
        this.logFile = logFile;
        this.startedAt = DT_FMT.format(ZonedDateTime.now(VN_ZONE));
        if (initialAccounts != null) {
            for (AccountSession s : initialAccounts) {
                if (s != null) {
                    accounts.put(s.profile().id(), new AccountEntry(s));
                }
            }
        }
        flushNow();
        if (logFile != null) {
            Thread t = new Thread(this::flushLoop, "pbe-session-log-flusher");
            t.setDaemon(true);
            t.start();
            this.flusher = t;
        } else {
            this.flusher = null;
        }
    }

    public Path logFile() {
        return logFile;
    }

    public List<String> notes() {
        synchronized (lock) {
            return List.copyOf(sessionNotes);
        }
    }

    public void registerAccount(AccountSession session) {
        if (session == null) return;
        synchronized (lock) {
            if (closed) return;
            Profile p = session.profile();
            AccountEntry existing = accounts.get(p.id());
            if (existing == null) {
                accounts.put(p.id(), new AccountEntry(session));
                dirty = true;
                flushRequested = true;
            } else {
                existing.label = p.label();
                existing.username = p.username();
            }
            lock.notifyAll();
        }
    }

    public void removeAccount(UUID id) {
        if (id == null) return;
        synchronized (lock) {
            if (closed) return;
            if (accounts.remove(id) != null) {
                dirty = true;
                flushRequested = true;
                lock.notifyAll();
            }
        }
    }

    public void addNote(String note, Collection<AccountSession> targets) {
        String clean = sanitizeLine(note);
        if (clean.isEmpty()) return;
        String now = TIME_FMT.format(ZonedDateTime.now(VN_ZONE));
        synchronized (lock) {
            if (closed) return;
            if (sessionNotes.size() >= MAX_SESSION_NOTES) sessionNotes.remove(0);
            sessionNotes.add("[" + now + "] " + clean);
            if (targets != null) {
                for (AccountSession s : targets) {
                    if (s == null) continue;
                    AccountEntry entry = accounts.computeIfAbsent(s.profile().id(), k -> new AccountEntry(s));
                    entry.append(now, "[NOTE] " + clean);
                }
            }
            dirty = true;
            flushRequested = true;
            lock.notifyAll();
        }
        flushNow();
    }

    public void log(AccountSession session, String message, boolean immediate) {
        if (session == null) return;
        String clean = sanitizeLine(message);
        if (clean.isEmpty() || shouldIgnoreNotice(clean)) return;
        String now = TIME_FMT.format(ZonedDateTime.now(VN_ZONE));
        synchronized (lock) {
            if (closed) return;
            Profile p = session.profile();
            AccountEntry entry = accounts.computeIfAbsent(p.id(), k -> new AccountEntry(session));
            entry.label = p.label();
            entry.username = p.username();
            entry.append(now, clean);
            dirty = true;
            if (immediate) flushRequested = true;
            lock.notifyAll();
        }
    }

    public void logSystemDiagnostic(String line) {
        String clean = sanitizeLine(line);
        if (clean.isEmpty()) return;
        String now = TIME_FMT.format(ZonedDateTime.now(VN_ZONE));
        synchronized (lock) {
            if (closed) return;
            if (lastDiagnostic != null && lastDiagnostic.text.equals(clean)) {
                lastDiagnostic.count++;
            } else {
                LogLine entry = new LogLine(now, clean);
                lastDiagnostic = entry;
                diagnostics.addLast(entry);
                if (diagnostics.size() > MAX_DIAG_LINES) {
                    diagnostics.removeFirst();
                }
            }
            dirty = true;
            lock.notifyAll();
        }
    }

    public void flushIfDirty() {
        if (logFile == null) return;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (closed || !dirty) return;
            if (!flushRequested && now - lastFlushAt >= FLUSH_INTERVAL_MS) {
                flushRequested = true;
                lock.notifyAll();
            }
        }
    }

    private void flushLoop() {
        while (true) {
            synchronized (lock) {
                while (!closed) {
                    long now = System.currentTimeMillis();
                    // urgent notices wake the flusher but are coalesced into the same bounded interval;
                    // explicit flushNow(), notes and close still write immediately.
                    if (dirty && now - lastFlushAt >= FLUSH_INTERVAL_MS) break;
                    long waitMs = dirty ? Math.max(50L, FLUSH_INTERVAL_MS - (now - lastFlushAt)) : 5000L;
                    try {
                        lock.wait(waitMs);
                    } catch (InterruptedException e) {
                        if (closed) return;
                    }
                }
                if (closed) return;
            }
            try {
                flushNow();
            } catch (Throwable ignored) {}
        }
    }

    public void flushNow() {
        flushInternal(false);
    }

    private void flushInternal(boolean allowWhenClosed) {
        if (logFile == null) return;
        synchronized (ioLock) {
            RenderSnapshot snapshot;
            synchronized (lock) {
                if (closed && !allowWhenClosed) return;
                snapshot = captureSnapshotLocked();
                dirty = false;
                flushRequested = false;
                lastFlushAt = System.currentTimeMillis();
            }
            String content = render(snapshot);
            writeAtomically(content);
        }
    }

    private RenderSnapshot captureSnapshotLocked() {
        List<String> notesCopy = List.copyOf(sessionNotes);
        List<String> diagCopy = new ArrayList<>(diagnostics.size());
        for (LogLine line : diagnostics) {
            diagCopy.add(line.format());
        }
        List<AccountRenderEntry> accountCopies = new ArrayList<>(accounts.size());
        for (AccountEntry entry : accounts.values()) {
            accountCopies.add(new AccountRenderEntry(entry));
        }
        return new RenderSnapshot(notesCopy, List.copyOf(diagCopy), List.copyOf(accountCopies));
    }

    private void writeAtomically(String content) {
        try {
            Path parent = logFile.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = logFile.resolveSibling(logFile.getFileName().toString() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, logFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException fallback) {
                Files.move(tmp, logFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            try {
                Files.writeString(logFile, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            } catch (IOException ignoredAlso) {}
        }
    }

    private String render(RenderSnapshot snapshot) {
        StringBuilder sb = new StringBuilder(4096);
        String updatedAt = DT_FMT.format(Instant.now().atZone(VN_ZONE));
        sb.append("================================================================================\n");
        sb.append("PBE HEADLESS SESSION LOG\n");
        sb.append("Bắt đầu phiên : ").append(startedAt).append(" (Asia/Bangkok)\n");
        sb.append("Cập nhật cuối : ").append(updatedAt).append('\n');
        sb.append("Số tài khoản  : ").append(snapshot.accounts.size()).append('\n');
        if (snapshot.notes.isEmpty()) {
            sb.append("Ghi chú phiên : (Chưa có — dùng '\\note <nội dung>' khi cần)\n");
        } else {
            sb.append("Ghi chú phiên :\n");
            for (String note : snapshot.notes) {
                sb.append("  - ").append(note).append('\n');
            }
        }
        sb.append("================================================================================\n");

        if (!snapshot.diagnosticLines.isEmpty()) {
            sb.append("\n=== [CHẨN ĐOÁN LEGACY / HỆ THỐNG] ===\n");
            for (String line : snapshot.diagnosticLines) {
                sb.append(line).append('\n');
            }
        }

        if (snapshot.accounts.isEmpty()) {
            sb.append("\n(Chưa có tài khoản nào trong phiên này.)\n");
            return sb.toString();
        }

        for (AccountRenderEntry entry : snapshot.accounts) {
            sb.append('\n').append(formatAccountHeader(entry)).append('\n');
            if (entry.lines.isEmpty()) {
                sb.append("(Chưa phát sinh log)\n");
                continue;
            }
            int limitHead = Math.min(MAX_HEAD_LINES, entry.lines.size());
            for (int i = 0; i < limitHead; i++) {
                sb.append(entry.lines.get(i)).append('\n');
            }
            if (entry.droppedCount > 0) {
                sb.append("... (đã cắt bớt ").append(entry.droppedCount).append(" dòng giữa phiên) ...\n");
            }
            for (int i = limitHead; i < entry.lines.size(); i++) {
                sb.append(entry.lines.get(i)).append('\n');
            }
        }
        return sb.toString();
    }

    private static String formatAccountHeader(AccountRenderEntry entry) {
        String label = entry.fallbackLabel;
        String username = entry.fallbackUsername;
        String state = "UNKNOWN";
        String charName = "—";
        String mapText = "—";
        String autoText = "—";

        try {
            AccountSession.Snapshot snap = entry.session.snapshot();
            Profile p = snap.profile();
            if (p != null) {
                label = p.label();
                username = p.username();
            }
            state = snap.state().name();
            var engine = entry.session.legacy();
            var live = (snap.state() == AccountSession.State.ONLINE && engine != null && engine.ready() && engine.isOnline())
                ? engine.liveStatsLite() : null;
            if (live != null && !live.name().isEmpty()) {
                charName = live.name() + " (Lv " + live.level() + ")";
                mapText = (live.map().isEmpty() ? "Map" : live.map()) + " [ID:" + live.mapId()
                    + ", Khu:" + live.zone() + ", xy=(" + live.x() + "," + live.y() + ")]";
                autoText = live.activity();
            } else if (snap.game().characterReady()) {
                charName = snap.game().name();
                if (!snap.game().map().isEmpty()) {
                    mapText = snap.game().map() + " [Khu:" + snap.game().zone() + "]";
                }
            }
            if (autoText.equals("—") && snap.state() == AccountSession.State.ONLINE && engine != null && engine.ready() && engine.isOnline()) {
                autoText = engine.activity();
            }
        } catch (Throwable ignored) {}

        return String.format("=== [TÀI KHOẢN: %s (%s) | Trạng thái: %s | Nhân vật: %s | Vị trí: %s | Auto: %s] ===",
            label, username, state, charName, mapText, autoText);
    }

    /** Returns true when a notice is public map chat or noisy global music marquee spam. */
    public static boolean isIgnoredBroadcastOrPublicChat(String text) {
        String clean = sanitizeLine(text);
        if (clean.isEmpty()) return true;
        String lower = clean.toLowerCase(Locale.ROOT);
        return (lower.contains("avatar musik::") && !lower.contains("đồng ý"))
            || clean.matches("^Nhân vật #\\d+:.*");
    }

    private static boolean shouldIgnoreNotice(String clean) {
        return isIgnoredBroadcastOrPublicChat(clean);
    }

    private static String sanitizeLine(String text) {
        if (text == null) return "";
        return text.replace('\r', ' ').replace('\n', ' ').trim();
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            dirty = true;
            flushRequested = true;
            lock.notifyAll();
        }
        if (flusher != null) {
            flusher.interrupt();
            try {
                flusher.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        flushInternal(true);
    }
}
