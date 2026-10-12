package pbe;

import pbe.legacy.LegacyEngine;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Offline initialized menus only: no sockets, server templates, world ticks or Swing window. */
public final class MemoryBenchmark {
    private static void measure(String phase, List<WeakReference<ClassLoader>> loaders)throws Exception {
        System.gc();Thread.sleep(300);System.gc();Thread.sleep(300);
        var memory=ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long meta=ManagementFactory.getMemoryPoolMXBeans().stream().filter(p->p.getName().contains("Metaspace"))
            .mapToLong(p->p.getUsage().getUsed()).sum();
        System.out.printf(Locale.ROOT,"%s: heap %.2f MiB, committed %.2f MiB, metaspace %.2f MiB, threads %d, retained loaders %d%n",
            phase,memory.getUsed()/1048576.,memory.getCommitted()/1048576.,meta/1048576.,
            ManagementFactory.getThreadMXBean().getThreadCount(),loaders.stream().filter(r->r.get()!=null).count());
    }
    private static void add(Path root, List<LegacyEngine> engines, List<WeakReference<ClassLoader>> loaders)throws Exception {
        LegacyEngine engine=new LegacyEngine(root.resolve("account-"+engines.size()),p->{},s->{});
        engines.add(engine);engine.initialize().get(20,TimeUnit.SECONDS);
        loaders.add(new WeakReference<>(engine.type("A").getClassLoader()));
    }
    public static void main(String[] args)throws Exception {
        int count=args.length==0?100:Integer.parseInt(args[0]);
        if(count<1||count>100)throw new IllegalArgumentException("Use 1..100 offline engines");
        Path root=Files.createTempDirectory("pbe-memory-benchmark");
        List<LegacyEngine> engines=new ArrayList<>();
        List<WeakReference<ClassLoader>> loaders=new ArrayList<>();
        try {
            System.out.println("OFFLINE ONLY; RSS includes other memory. This does not test 100 online accounts.");
            measure("baseline",loaders);
            for(int i=1;i<=count;i++) {
                add(root,engines,loaders);
                if(i==1||i==10||i==50||i==count)measure(i+" initialized",loaders);
            }
            engines.forEach(LegacyEngine::close);engines.clear();Thread.sleep(500);
            measure("closed",loaders);
            if(loaders.stream().anyMatch(r->r.get()!=null))throw new AssertionError("Closed loaders retained");
        } finally {
            engines.forEach(LegacyEngine::close);
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
        }
    }
}
