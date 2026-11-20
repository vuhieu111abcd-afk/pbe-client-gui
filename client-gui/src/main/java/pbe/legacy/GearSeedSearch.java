package pbe.legacy;

import java.util.*;
import java.util.concurrent.*;

/** LCG 48-bit seed cracking & roll prediction for ninja school gear upgrading. */
final class GearSeedSearch implements AutoCloseable {
    private static final long MASK = (1L << 48) - 1, MULT = 0x5DEECE66DL, LIMIT = 1L << 48;
    private static final long SEARCH_LIMIT = 50_000_000L;
    private static final ThreadGroup SEARCH_GROUP = searchGroup();
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(256), r -> {
            Thread t = new Thread(SEARCH_GROUP, r, "pbe-gear-seed-search");
            t.setDaemon(true);
            t.setContextClassLoader(GearSeedSearch.class.getClassLoader());
            return t;
        });
    static { WORKER.allowCoreThreadTimeOut(true); }

    private static ThreadGroup searchGroup() {
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) root = root.getParent();
        return new ThreadGroup(root, "pbe-shared-gear-search");
    }

    record Observation(int percent, boolean success) {}
    record Match(long start, long end, long count, long seed, long state) {}
    public record AdvanceResult(boolean success, int skippedCount, List<Integer> skippedRolls, int consumedRoll) {}

    private final List<Observation> history = new ArrayList<>();
    private final List<Integer> rolls = new ArrayList<>();
    private Future<Match> job;
    private Match match;
    private int baitCount;
    private int lastSearchedSize = -1;
    private long start = 0, end = SEARCH_LIMIT;
    private long currentState;
    private boolean closed;
    private boolean failed;
    private String update = "";

    synchronized int size() { return history.size(); }
    synchronized int baitCount() { return baitCount; }
    synchronized boolean isCracked() { return match != null && match.count() == 1; }
    synchronized boolean isSearching() { return job != null && !job.isDone(); }
    synchronized boolean isFailed() { return failed; }
    synchronized long candidate() { return match != null ? match.seed() : -1; }
    synchronized long state() { return currentState; }

    synchronized String status() {
        if (match != null && match.count() == 1) {
            return "Đã chốt seed " + match.seed() + " · Tiếp theo: " + peekRolls(5);
        }
        if (isSearching()) {
            return "Đang tìm seed trong [" + start + ", " + end + ") (đã có " + history.size() + " quan sát, mồi: " + baitCount + ")...";
        }
        if (baitCount < 15) {
            return "Lượt mồi: " + baitCount + "/15 · quan sát: " + history.size();
        }
        return "Đang tìm seed trong [" + start + ", " + end + ") · lượt mồi: " + baitCount;
    }

    synchronized String takeUpdate() {
        String s = update;
        update = "";
        return s;
    }

    synchronized int peekRoll() {
        return rolls.isEmpty() ? -1 : rolls.get(0);
    }

    synchronized List<Integer> peekRolls(int n) {
        return new ArrayList<>(rolls.subList(0, Math.min(n, rolls.size())));
    }

    synchronized int prediction() {
        return peekRoll();
    }

    synchronized int consumePeekRoll() {
        if (rolls.isEmpty()) return -1;
        int r = rolls.remove(0);
        ensureRolls(15);
        return r;
    }

    private void ensureRolls(int minCount) {
        while (rolls.size() < minCount) {
            long[] draw = next(currentState);
            rolls.add((int) draw[0]);
            currentState = draw[1];
        }
    }

    private void populateRolls(long state) {
        rolls.clear();
        currentState = state;
        ensureRolls(20);
    }

    synchronized void observe(int percent, boolean success, boolean bait) {
        if (closed) throw new IllegalStateException("Seed search closed");
        if (percent < 0 || percent > 100) throw new IllegalArgumentException("Tỷ lệ ngoài 0..100");
        if (history.size() >= 512) throw new IllegalStateException("Đủ 512 kết quả trong một chuỗi; dừng để kiểm tra mô hình seed");
        history.add(new Observation(percent, success));
        if (bait) baitCount++;
        if (job != null) { job.cancel(true); job = null; }
        lastSearchedSize = -1;
        match = null;
        failed = false;
        rolls.clear();
    }

    synchronized AdvanceResult advanceRoll(int percent, boolean success) {
        if (rolls.isEmpty()) return new AdvanceResult(false, 0, List.of(), -1);

        // 1. Check exact match at index 0 (no desync)
        int roll0 = rolls.get(0);
        if ((roll0 < percent) == success) {
            rolls.remove(0);
            ensureRolls(15);
            return new AdvanceResult(true, 0, List.of(), roll0);
        }

        // 2. Check for desync (external Random call skipped rolls)
        int maxLookahead = Math.min(5, rolls.size());
        for (int k = 1; k < maxLookahead; k++) {
            int rollK = rolls.get(k);
            if ((rollK < percent) == success) {
                List<Integer> skipped = new ArrayList<>(rolls.subList(0, k));
                rolls.subList(0, k + 1).clear();
                ensureRolls(15);
                return new AdvanceResult(true, k, skipped, rollK);
            }
        }

        return new AdvanceResult(false, 0, List.of(), -1);
    }

    synchronized boolean ready() throws Exception {
        if (closed || failed) return false;
        if (match != null && match.count() == 1) return true; // Already cracked!
        if (baitCount < 15) return false; // Minimum 15 bait turns!

        if (job != null && job.isDone()) {
            Match result;
            try {
                result = job.get();
            } catch (CancellationException ce) {
                job = null;
                return false;
            } catch (Exception e) {
                job = null;
                failed = true;
                update = "Lỗi tìm kiếm seed: " + e.getMessage();
                return false;
            }
            job = null;
            lastSearchedSize = history.size();
            if (result.count() == 1) {
                match = result;
                populateRolls(match.state());
                update = "Đã tìm thấy đúng 1 seed trong 50M đầu: seed " + match.seed() + " (sau " + baitCount + " lượt mồi)! 10 số tiếp theo: " + peekRolls(10);
                return true;
            } else if (result.count() > 1) {
                if (baitCount < 20) {
                    match = null;
                    update = "Tìm thấy " + String.format(Locale.US, "%,d", result.count()) + " seed trong 50M đầu; cần mồi thêm lượt " + (baitCount + 1) + "/20";
                    return false;
                } else {
                    // Reached 20 attempts! Narrow down to first match
                    match = new Match(0, result.seed() + 1, 1, result.seed(), result.state());
                    populateRolls(match.state());
                    update = "Đạt 20 lượt mồi (còn " + String.format(Locale.US, "%,d", result.count()) + " seed); đã thu hẹp chọn seed " + result.seed() + "! 10 số tiếp theo: " + peekRolls(10);
                    return true;
                }
            } else {
                // count == 0 in [0, 50,000,000)
                update = "Không tìm thấy seed nào khớp trong 50M đầu (RNG server có thể bị nhiễu do lệnh Random khác) -> Cần mồi lại từ đầu!";
                match = null;
                failed = true;
                return false;
            }
        }

        if (job == null && (match == null || match.count() != 1)) {
            if (history.size() == lastSearchedSize) {
                return false;
            }
            List<Observation> snapshot = List.copyOf(history);
            long lo = start, hi = end;
            try {
                job = WORKER.submit(() -> search(snapshot, lo, hi));
            } catch (RejectedExecutionException busy) {
                return false;
            }
        }
        return false;
    }

    private static Match search(List<Observation> history, long start, long end) throws InterruptedException {
        long count = 0, first = -1, firstState = 0;
        int n = history.size();
        int[] percents = new int[n];
        boolean[] successes = new boolean[n];
        for (int i = 0; i < n; i++) {
            percents[i] = history.get(i).percent();
            successes[i] = history.get(i).success();
        }
        candidates: for (long seed = start; seed < end; seed++) {
            if ((seed & 131071) == 0 && Thread.currentThread().isInterrupted()) throw new InterruptedException();
            long state = (seed ^ MULT) & MASK;
            for (int i = 0; i < n; i++) {
                int bits, value;
                do {
                    state = (state * MULT + 11) & MASK;
                    bits = (int) (state >>> 17);
                    value = bits % 100;
                } while (bits - value + 99 < 0);
                if ((value < percents[i]) != successes[i]) continue candidates;
            }
            if (count++ == 0) {
                first = seed;
                firstState = state;
            }
        }
        return new Match(start, end, count, first, firstState);
    }

    private static long[] next(long state) {
        int bits, value;
        do {
            state = (state * MULT + 11) & MASK;
            bits = (int) (state >>> 17);
            value = bits % 100;
        } while (bits - value + 99 < 0);
        return new long[]{value, state};
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (job != null) {
            job.cancel(true);
            job = null;
        }
        history.clear();
        rolls.clear();
        baitCount = 0;
        match = null;
        failed = false;
        start = 0;
        end = SEARCH_LIMIT;
    }
}
