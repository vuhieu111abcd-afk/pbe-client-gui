package pbe;

import pbe.legacy.LegacyEngine;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Benchmarks offline and simulated online memory + OS VmRSS across up to 100 LegacyEngine instances. */
public final class MemoryBenchmark {
    private static String procStatusLine(String key) {
        try {
            Path p = Path.of("/proc/self/status");
            if (!Files.exists(p)) return "N/A";
            for (String line : Files.readAllLines(p)) {
                if (line.startsWith(key + ":")) return line.substring(key.length() + 1).trim();
            }
        } catch (IOException ignored) {}
        return "N/A";
    }

    private static void measure(String phase, List<WeakReference<LegacyEngine>> refs) throws Exception {
        System.gc(); Thread.sleep(250); System.gc(); Thread.sleep(250);
        var memory = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long meta = ManagementFactory.getMemoryPoolMXBeans().stream()
            .filter(p -> p.getName().contains("Metaspace"))
            .mapToLong(p -> p.getUsage().getUsed()).sum();
        long code = ManagementFactory.getMemoryPoolMXBeans().stream()
            .filter(p -> p.getName().contains("CodeHeap") || p.getName().contains("Code Cache"))
            .mapToLong(p -> p.getUsage().getUsed()).sum();
        System.out.printf(Locale.ROOT,
            "%s: heap %.2f MiB, committed %.2f MiB, metaspace %.2f MiB, codecache %.2f MiB, VmRSS %s, VmHWM %s, threads %d, retained %d%n",
            phase, memory.getUsed() / 1048576., memory.getCommitted() / 1048576.,
            meta / 1048576., code / 1048576.,
            procStatusLine("VmRSS"), procStatusLine("VmHWM"),
            ManagementFactory.getThreadMXBean().getThreadCount(),
            refs.stream().filter(r -> r.get() != null).count());
    }

    private static Protocol.Packet templateDataPacket() throws Exception {
        // -28 / -122: DATA_VERSION matching bH.d(DataInputStream) & GameState.parseExperienceRequirements
        return Protocol.sub(-28, -122, out -> {
            out.writeByte(1); // vData
            byte[] blob = new byte[512];
            for (int i = 0; i < 5; i++) { // nj_arrow, nj_effect, nj_image, nj_part, nj_skill
                out.writeInt(blob.length);
                out.write(blob);
            }
            out.writeByte(10); // map item frame groups
            for (int g = 0; g < 10; g++) {
                out.writeByte(4);
                for (int k = 0; k < 4; k++) { out.writeByte(k); out.writeByte(g); }
            }
            out.writeByte(100); // exp table length
            for (int i = 0; i < 100; i++) out.writeLong(1000L * (i + 1) * (i + 1));
            for (int a = 0; a < 10; a++) { // bP.a..j int[] tables
                out.writeByte(12);
                for (int k = 0; k < 12; k++) out.writeInt((a + 1) * 100 + k);
            }
            out.writeByte(10); // bo[] am.a
            for (int i = 0; i < 10; i++) {
                out.writeByte(i);
                out.writeByte(1);
                out.writeUTF("Effect-" + i);
                out.writeShort(20 + i);
            }
        });
    }

    private static Protocol.Packet templateMapPacket(int mobCount) throws Exception {
        // -28 / -121: MAP_VERSION matching bH.c(DataInputStream) & GameState.parseMaps
        return Protocol.sub(-28, -121, out -> {
            out.writeByte(1); // vMap
            out.writeByte(120); // map names
            for (int i = 0; i < 120; i++) out.writeUTF("Map-" + i);
            out.writeByte(40); // NPC templates
            for (int i = 0; i < 40; i++) {
                out.writeUTF("NPC-" + i);
                out.writeShort(10 + i);
                out.writeShort(11 + i);
                out.writeShort(12 + i);
                out.writeByte(2);
                for (int g = 0; g < 2; g++) {
                    out.writeByte(2);
                    out.writeUTF("Menu-" + i + "-" + g + "-0");
                    out.writeUTF("Menu-" + i + "-" + g + "-1");
                }
            }
            int mobs = Math.min(240, mobCount);
            out.writeShort(mobs); // mob templates
            for (int i = 0; i < mobs; i++) {
                out.writeByte(0);
                out.writeUTF("Mob-" + i + "-quai-vat");
                out.writeInt(5000 + i * 100);
                out.writeByte(2);
                out.writeByte(1);
            }
        });
    }

    private static Protocol.Packet templateSkillPacket() throws Exception {
        // -28 / -120: SKILL_VERSION
        return Protocol.sub(-28, -120, out -> {
            out.writeByte(1); // vSkill
            out.writeByte(60); // skill options
            for (int i = 0; i < 60; i++) out.writeUTF("Skill option +" + i);
            out.writeByte(6); // classes (nClass)
            for (int c = 0; c < 6; c++) {
                out.writeUTF("Class-" + c);
                out.writeByte(8);
                for (int s = 0; s < 8; s++) {
                    out.writeByte(c * 10 + s);
                    out.writeUTF("Skill-" + c + "-" + s + "-description-text");
                    out.writeByte(5);
                    out.writeShort(100 + s);
                    out.writeByte(1);
                    out.writeUTF("Desc-" + s);
                    out.writeByte(3); // levels
                    for (int lv = 0; lv < 3; lv++) {
                        out.writeShort(lv);
                        out.writeByte(lv + 1);
                        out.writeShort(10 + lv * 5);
                        out.writeInt(500);
                        out.writeShort(200);
                        out.writeByte(1);
                        out.writeShort(2);
                        out.writeShort(3);
                        out.writeShort(100);
                        out.writeShort(20);
                        out.writeByte(1);
                        out.writeByte(0); // 0 skill options
                    }
                }
            }
        });
    }

    private static Protocol.Packet templateItemPacket(int itemCount) throws Exception {
        // -28 / -119: ITEM_VERSION
        return Protocol.sub(-28, -119, out -> {
            out.writeByte(1); // vItem
            out.writeByte(80); // item option templates
            for (int i = 0; i < 80; i++) {
                out.writeUTF("Item option #" + i + " +val");
                out.writeByte(i % 4);
            }
            out.writeShort(itemCount);
            for (int i = 0; i < itemCount; i++) {
                out.writeByte(i % 27); // type
                out.writeByte(i % 6);  // gender
                out.writeUTF("Vat pham mau so " + i + " dac biet");
                out.writeUTF("Mo ta chi tiet vat pham so " + i);
                out.writeByte(Math.min(100, (i % 90) + 1)); // level
                out.writeShort(1000 + i);
                out.writeShort(2000 + i);
                out.writeBoolean(i % 3 == 0);
            }
        });
    }

    private static Protocol.Packet noticePacket(String msg) throws Exception {
        return Protocol.packet(-26, out -> out.writeUTF(msg));
    }

    private static void setupCharacterState(LegacyEngine e, int index) throws Exception {
        e.submit(() -> {
            Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
            e.set(me, "aL", "a", String.class, "Hero" + index);
            e.set(me, "aL", "h", int.class, 1000 + index);
            e.set(me, "aL", "n", int.class, 50);
            e.set(me, "aL", "q", int.class, 5000);
            e.set(me, "aL", "s", int.class, 5000);
            e.set(me, "aL", "a", int.class, 240 + (index % 100));
            e.set(me, "aL", "b", int.class, 360);
            short mapId = (short) (22 + (index % 5));
            e.set(null, "cG", "a", short.class, mapId);
            e.set(null, "cG", "b", byte.class, (byte) (index % 20));
            e.set(null, "cG", "b", String.class, "Map " + mapId);
            e.call(null, "cG", "f", void.class, new Class<?>[0]);
        }).get(10, TimeUnit.SECONDS);
    }

    private static void add(Path root, List<LegacyEngine> engines, List<WeakReference<LegacyEngine>> refs) throws Exception {
        LegacyEngine engine = new LegacyEngine(root.resolve("account-" + engines.size()), p -> {}, s -> {});
        engines.add(engine);
        engine.initialize().get(20, TimeUnit.SECONDS);
        refs.add(new WeakReference<>(engine));
    }

    private static void runOnlineBenchmark(int count, int cycles) throws Exception {
        Path root = Files.createTempDirectory("pbe-online-memory-benchmark");
        List<LegacyEngine> engines = new ArrayList<>();
        List<WeakReference<LegacyEngine>> refs = new ArrayList<>();
        try {
            Protocol.Packet pData = templateDataPacket();
            Protocol.Packet pMap = templateMapPacket(120);
            Protocol.Packet pSkill = templateSkillPacket();
            Protocol.Packet pItem = templateItemPacket(650);
            measure("online-baseline", refs);
            for (int i = 0; i < count; i++) {
                LegacyEngine engine = new LegacyEngine(root.resolve("online-" + i), p -> {}, s -> {});
                engines.add(engine);
                refs.add(new WeakReference<>(engine));
                engine.initialize().get(20, TimeUnit.SECONDS);
                engine.receive(pData);
                engine.receive(pMap);
                engine.receive(pSkill);
                engine.receive(pItem);
                engine.awaitIdle();
                setupCharacterState(engine, i);
                engine.online();
                if (i == 0 || i == 9 || i == 49 || i == count - 1) {
                    measure((i + 1) + " online", refs);
                }
            }
            for (int cycle = 1; cycle <= cycles; cycle++) {
                for (int i = 0; i < engines.size(); i++) {
                    LegacyEngine e = engines.get(i);
                    for (int k = 0; k < 5; k++) {
                        e.receive(noticePacket("Thong bao cycle=" + cycle + " msg=" + k + " acc=" + i));
                    }
                    // Simulate map/zone switches, mob spawns, and visual effect bursts
                    int idx = i;
                    int cyc = cycle;
                    e.submit(() -> {
                        try {
                            short mapId = (short) (22 + ((idx + cyc) % 8));
                            e.set(null, "cG", "a", short.class, mapId);
                            e.set(null, "cG", "b", byte.class, (byte) ((idx + cyc) % 24));
                            e.call(null, "cG", "f", void.class, new Class<?>[0]);
                            @SuppressWarnings("unchecked") Vector<Object> mobs = (Vector<Object>) e.field(null, "bP", "m", e.type("cv"));
                            if (mobs != null) {
                                mobs.clear();
                                for (int m = 0; m < 15; m++) mobs.add(e.make("cD"));
                            }
                            @SuppressWarnings("unchecked") Vector<Object> effects = (Vector<Object>) e.field(null, "bP", "p", e.type("cv"));
                            if (effects != null) {
                                for (int fx = 0; fx < 30; fx++) effects.add(new Object());
                            }
                        } catch (Exception ignored) {}
                    });
                }
                for (LegacyEngine e : engines) e.awaitIdle();
                Thread.sleep(400);
                // Reconnect 10 accounts on every 2nd cycle to verify zero retained leaks across reconnects
                if (cycle % 2 == 0 && count >= 10) {
                    for (int r = 0; r < 10; r++) {
                        int slot = ((cycle / 2 - 1) * 10 + r) % count;
                        engines.get(slot).close();
                        LegacyEngine replacement = new LegacyEngine(root.resolve("online-" + slot), p -> {}, s -> {});
                        engines.set(slot, replacement);
                        refs.add(new WeakReference<>(replacement));
                        replacement.initialize().get(20, TimeUnit.SECONDS);
                        replacement.receive(pData);
                        replacement.receive(pMap);
                        replacement.receive(pSkill);
                        replacement.receive(pItem);
                        replacement.awaitIdle();
                        setupCharacterState(replacement, slot);
                        replacement.online();
                    }
                }
                measure("online-cycle-" + cycle, refs);
            }
            if (!engines.isEmpty()) {
                engines.get(0).submit(() -> {
                    for (String line : engines.get(0).memScan()) System.out.println("  [memScan] " + line);
                }).get(10, TimeUnit.SECONDS);
            }
            engines.forEach(LegacyEngine::close);
            engines.clear();
            Thread.sleep(500);
            measure("online-closed", refs);
            long retained = refs.stream().filter(r -> r.get() != null).count();
            if (retained != 0) throw new AssertionError("Closed online engines retained: " + retained);
        } finally {
            engines.forEach(LegacyEngine::close);
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "online".equalsIgnoreCase(args[0])) {
            int count = args.length > 1 ? Integer.parseInt(args[1]) : 100;
            int cycles = args.length > 2 ? Integer.parseInt(args[2]) : 6;
            runOnlineBenchmark(count, cycles);
            return;
        }
        int count = args.length == 0 ? 100 : Integer.parseInt(args[0]);
        if (count < 1 || count > 100) throw new IllegalArgumentException("Use 1..100 offline engines");
        Path root = Files.createTempDirectory("pbe-memory-benchmark");
        List<LegacyEngine> engines = new ArrayList<>();
        List<WeakReference<LegacyEngine>> refs = new ArrayList<>();
        try {
            measure("baseline", refs);
            for (int i = 1; i <= count; i++) {
                add(root, engines, refs);
                if (i == 1 || i == 10 || i == 50 || i == count) measure(i + " initialized", refs);
            }
            engines.forEach(LegacyEngine::close); engines.clear(); Thread.sleep(500);
            measure("closed", refs);
            if (refs.stream().anyMatch(r -> r.get() != null)) throw new AssertionError("Closed engines retained");
        } finally {
            engines.forEach(LegacyEngine::close);
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
