package pbe;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Lightweight live memory diagnostics; unlike MemoryBenchmark this reads the running online process. */
final class MemoryDiagnostics {
    private MemoryDiagnostics() {}

    static String report(int accounts) {
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long heapCommitted = runtime.totalMemory();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        long metaspaceUsed = 0, metaspaceCommitted = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (!pool.getName().contains("Metaspace")) continue;
            metaspaceUsed += pool.getUsage().getUsed();
            metaspaceCommitted += pool.getUsage().getCommitted();
        }
        var classes = ManagementFactory.getClassLoadingMXBean();
        var threads = ManagementFactory.getThreadMXBean();
        StringBuilder out = new StringBuilder(512);
        out.append("=== LIVE MEMORY · ").append(accounts).append(" tài khoản ===\n");
        out.append("RSS hiện tại       : ").append(mib(processRss())).append("  (toàn tiến trình)\n");
        out.append("RSS đỉnh (VmHWM)   : ").append(mib(processPeakRss())).append('\n');
        out.append("Heap used/committed: ").append(mib(heapUsed)).append(" / ").append(mib(heapCommitted))
            .append("  · max ").append(mib(runtime.maxMemory())).append('\n');
        out.append("Metaspace          : ").append(mib(metaspaceUsed)).append(" / ").append(mib(metaspaceCommitted))
            .append(" used/committed\n");
        out.append("Non-heap committed : ").append(mib(nonHeap.getCommitted())).append('\n');
        out.append("Classes            : ").append(classes.getLoadedClassCount()).append(" loaded · ")
            .append(classes.getUnloadedClassCount()).append(" unloaded\n");
        out.append("Threads            : ").append(threads.getThreadCount()).append(" · shared template bundles: ")
            .append(GameState.sharedTemplateBundleCount()).append('\n');
        out.append("RSS gồm heap + metaspace + stack/native + JVM; không chỉ là heap. ")
            .append("Dùng '\\memory gc' để so sánh sau full GC; RSS có thể không giảm ngay dù object đã được giải phóng.");
        return out.toString();
    }

    static String summary(int accounts) {
        Runtime runtime = Runtime.getRuntime();
        long metaspace = ManagementFactory.getMemoryPoolMXBeans().stream()
            .filter(pool -> pool.getName().contains("Metaspace"))
            .mapToLong(pool -> pool.getUsage().getUsed()).sum();
        return String.format(Locale.ROOT,
            "[MEMORY] acc=%d rss=%s heapUsed=%s heapCommitted=%s metaspace=%s classes=%d unloaded=%d threads=%d templateBundles=%d",
            accounts, mib(processRss()), mib(runtime.totalMemory() - runtime.freeMemory()),
            mib(runtime.totalMemory()), mib(metaspace),
            ManagementFactory.getClassLoadingMXBean().getLoadedClassCount(),
            ManagementFactory.getClassLoadingMXBean().getUnloadedClassCount(),
            ManagementFactory.getThreadMXBean().getThreadCount(), GameState.sharedTemplateBundleCount());
    }

    private static String mib(long bytes) {
        return bytes < 0 ? "N/A" : String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0);
    }

    private static long processRss() { return procStatusKb("VmRSS:"); }
    private static long processPeakRss() { return procStatusKb("VmHWM:"); }

    private static long procStatusKb(String key) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (!line.startsWith(key)) continue;
                String value = line.substring(key.length()).trim();
                int space = value.indexOf(' ');
                long kb = Long.parseLong(space < 0 ? value : value.substring(0, space));
                return kb * 1024L;
            }
        } catch (IOException | RuntimeException ignored) {}
        return -1;
    }
}
