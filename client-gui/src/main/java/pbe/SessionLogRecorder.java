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
    private static final int MAX_HEAD_LINES = 150;
    private static final int MAX_TAIL_LINES = 2350;
    private static final int MAX_DIAG_LINES = 300;
    private static final long FLUSH_INTERVAL_MS = 1500L;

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

    private final Path logFile;
    private final String startedAt;
    private final List<String> sessionNotes = new ArrayList<>();
    private final Deque<LogLine> diagnostics = new ArrayDeque<>();
    private LogLine lastDiagnostic = null;
    private final Map<UUID, AccountEntry> accounts = new LinkedHashMap<>();
    private final Object lock = new Object();
    private boolean dirty = true;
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
            Profile p = session.profile();
            AccountEntry existing = accounts.get(p.id());
            if (existing == null) {
                accounts.put(p.id(), new AccountEntry(session));
                dirty = true;
            } else {
                existing.label = p.label();
                existing.username = p.username();
            }
        }
        flushIfDirty(true);
    }

    public void removeAccount(UUID id) {
        if (id == null) return;
        synchronized (lock) {
            if (accounts.remove(id) != null) {
                dirty = true;
            }
        }
        flushIfDirty(true);
    }

    public void addNote(String note, Collection<AccountSession> targets) {
        String clean = sanitizeLine(note);
        if (clean.isEmpty()) return;
        String now = TIME_FMT.format(ZonedDateTime.now(VN_ZONE));
        synchronized (lock) {
            sessionNotes.add("[" + now + "] " + clean);
            if (targets != null) {
                for (AccountSession s : targets) {
                    if (s == null) continue;
                    AccountEntry entry = accounts.computeIfAbsent(s.profile().id(), k -> new AccountEntry(s));
                    entry.append(now, "[NOTE] " + clean);
                }
            }
            dirty = true;
        }
        flushNow();
    }

    public void log(AccountSession session, String message, boolean immediate) {
        if (session == null) return;
        String clean = sanitizeLine(message);
        if (clean.isEmpty()) return;
        String now = TIME_FMT.format(ZonedDateTime.now(VN_ZONE));
        synchronized (lock) {
            if (closed) return;
            Profile p = session.profile();
            AccountEntry entry = accounts.computeIfAbsent(p.id(), k -> new AccountEntry(session));
            entry.label = p.label();
            entry.username = p.username();
            entry.append(now, clean);
            dirty = true;
        }
        flushIfDirty(immediate);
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
        }
        flushIfDirty(false);
    }

    public void flushIfDirty() {
        flushIfDirty(false);
    }

    private void flushIfDirty(boolean immediate) {
        if (logFile == null) return;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (!dirty) return;
            if (!immediate && now - lastFlushAt < FLUSH_INTERVAL_MS) return;
        }
        flushNow();
    }

    public void flushNow() {
        if (logFile == null) return;
        String content;
        synchronized (lock) {
            content = renderLocked();
            dirty = false;
            lastFlushAt = System.currentTimeMillis();
        }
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

    private String renderLocked() {
        StringBuilder sb = new StringBuilder(4096);
        String updatedAt = DT_FMT.format(Instant.now().atZone(VN_ZONE));
        sb.append("================================================================================\n");
        sb.append("PBE HEADLESS SESSION LOG\n");
        sb.append("Bắt đầu phiên : ").append(startedAt).append(" (Asia/Bangkok)\n");
        sb.append("Cập nhật cuối : ").append(updatedAt).append('\n');
        sb.append("Số tài khoản  : ").append(accounts.size()).append('\n');
        if (sessionNotes.isEmpty()) {
            sb.append("Ghi chú phiên : (Chưa có — dùng '\\note <nội dung>' khi cần)\n");
        } else {
            sb.append("Ghi chú phiên :\n");
            for (String note : sessionNotes) {
                sb.append("  - ").append(note).append('\n');
            }
        }
        sb.append("================================================================================\n");

        if (!diagnostics.isEmpty()) {
            sb.append("\n=== [CHẨN ĐOÁN LEGACY / HỆ THỐNG] ===\n");
            for (LogLine line : diagnostics) {
                sb.append(line.format()).append('\n');
            }
        }

        if (accounts.isEmpty()) {
            sb.append("\n(Chưa có tài khoản nào trong phiên này.)\n");
            return sb.toString();
        }

        for (AccountEntry entry : accounts.values()) {
            sb.append('\n').append(formatAccountHeader(entry)).append('\n');
            if (entry.head.isEmpty() && entry.tail.isEmpty()) {
                sb.append("(Chưa phát sinh log)\n");
                continue;
            }
            for (LogLine line : entry.head) {
                sb.append(line.format()).append('\n');
            }
            if (entry.droppedCount > 0) {
                sb.append("... (đã cắt bớt ").append(entry.droppedCount).append(" dòng giữa phiên) ...\n");
            }
            for (LogLine line : entry.tail) {
                sb.append(line.format()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String formatAccountHeader(AccountEntry entry) {
        AccountSession.Snapshot snap = entry.session.snapshot();
        Profile p = snap.profile();
        String label = p != null ? p.label() : entry.label;
        String username = p != null ? p.username() : entry.username;
        String state = snap.state().name();
        String charName = "—";
        String mapText = "—";
        String autoText = "—";

        try {
            var engine = entry.session.legacy();
            var live = (engine != null && engine.ready()) ? engine.liveStats() : null;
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
            if (autoText.equals("—") && engine != null && engine.ready()) {
                autoText = engine.activity();
            }
        } catch (Throwable ignored) {}

        return String.format("=== [TÀI KHOẢN: %s (%s) | Trạng thái: %s | Nhân vật: %s | Vị trí: %s | Auto: %s] ===",
            label, username, state, charName, mapText, autoText);
    }

    private static String sanitizeLine(String text) {
        if (text == null) return "";
        return text.replace('\r', ' ').replace('\n', ' ').trim();
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            dirty = true;
        }
        flushNow();
    }
}
