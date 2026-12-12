package pbe.legacy;

import pbe.Protocol;
import java.io.*;
import java.lang.invoke.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.jar.*;
import java.util.regex.*;
import javax.microedition.lcdui.*;

/** Isolated per-account state running on a shared ClassLoader and shared thread pools. */
public final class LegacyEngine implements AutoCloseable {
    public record Option(String label, Object handle) {}
    public record Screen(long revision, String title, List<Option> options, Object form, Object inputOwner, int inputType, String value) {}
    public record LiveItem(int slot, int id, String name, int quantity, boolean locked, int upgrade) {}
    public record LiveStats(String name, String clan, String school, int level, long exp,
                            int hp, int maxHp, int mp, int maxMp,
                            int coin, int yen, int gold,
                            String map, int mapId, int zone, int x, int y,
                            int bagUsed, int bagCapacity, String activity, List<LiveItem> bag) {}
    private static final Set<String> SETTINGS = Set.of("isApk","nstconnect","Nsotien_kichyen","PKamMenuMode","PhongGroup","PhongSetting","Phongpkam","SettingCave","SettingPK","SettingPKam","autoBuffCfg","autoDan","autoOnOff","autoPt","autodan","autohd","autohd_lbhd","delay_tele","filterMode","filterModeSchema","hc_hlct","hsl","isCuuSat","isShowTL","loc_nhom","nextmap","phongVT","phongdcvt","settingSkill","show_dcvt","speedAll","speedGame","tele_quai","time_lat_hinh","time_tele_1","toiUu");
    private static final ConcurrentHashMap<String,byte[]> CLASS_BYTES = new ConcurrentHashMap<>();
    private static final Map<String,byte[]> BUNDLE = bundle();
    private static final ClassLoader SHARED_LOADER = createSharedLoader();
    private static final VarHandle INIT_BYTES = MethodHandles.arrayElementVarHandle(byte[].class);
    private static final Constructor<?> PBE_STATE_CTOR;
    private static final Method PBE_CLINIT_METHOD;
    private static final Map<String,Integer> CLINIT_IDS;
    private static final Map<String,Field> STATE_FIELDS;
    private static final Map<String,Field> SHARED_STATICS;
    private static final Map<Field,String> REVERSE_STATE_FIELDS;
    private static final Field[] VISUAL_QUEUE_FIELDS;
    private record StaticSlot(Field field, boolean onState, int clsClinitId, int ownerClinitId, Class<?> type) {}
    private record InstanceSlot(Field field, Class<?> type) {}
    private record MethodSlot(Method method, int clinitId, Class<?> returnType, Class<?>[] paramTypes) {}
    private static final Map<String,Class<?>> TYPE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> STATIC_SLOT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> INSTANCE_SLOT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, Object>> METHOD_SLOT_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> TRANSIENT_LEGACY_RECORDS = Set.of(
        "vjNJlink",
        "vjdata","vjmap","vjskill","vjskillnhanban","vjitem",
        "vjdataVersion","vjmapVersion","vjskillVersion","vjitemVersion"
    );
    private static final String[] DATA_TEMPLATE_RECORDS = {
        "vjnj_arrow", "vjnj_effect", "vjnj_image", "vjnj_part", "vjnj_skill"
    };
    private record CachedTemplate(Map<String,Object> fields, Map<String,byte[]> records) {}
    private static final int MAX_TEMPLATE_CACHE = 16;
    private static final Map<TemplateKey,CachedTemplate> TEMPLATE_CACHE =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<TemplateKey,CachedTemplate> eldest) {
                return size() > MAX_TEMPLATE_CACHE;
            }
        });
    private static final ThreadPoolExecutor LEGACY_WORKERS = createSharedPool("pbe-legacy-worker", 8, 16);
    private static final ThreadPoolExecutor LEGACY_RECEIVERS = createSharedPool("pbe-legacy-receive", 4, 12);
    private static final ScheduledThreadPoolExecutor WORLD_TICK_SCHEDULER = createSharedScheduler("pbe-world-tick", 6);

    static {
        try {
            Class<?> stateCls = Class.forName("pbe.legacy.PbeState", true, SHARED_LOADER);
            PBE_STATE_CTOR = stateCls.getConstructor();
            Class<?> clinitCls = Class.forName("pbe.legacy.PbeClinit", true, SHARED_LOADER);
            PBE_CLINIT_METHOD = clinitCls.getMethod("init", int.class);
            byte[] metaRaw = CLASS_BYTES.remove("pbe/legacy/pbe-state-meta.txt");
            if (metaRaw == null) throw new IOException("Missing pbe-state-meta.txt");
            Map<String,Integer> clinits = new HashMap<>();
            Map<String,Field> sFields = new HashMap<>();
            Map<String,Field> shared = new HashMap<>();
            Map<Field,String> rev = new LinkedHashMap<>();
            for (String line : new String(metaRaw, java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t");
                if ("C".equals(parts[0])) {
                    clinits.put(parts[1], Integer.parseInt(parts[2]));
                } else if ("F".equals(parts[0])) {
                    Field f = stateCls.getDeclaredField(parts[4]);
                    f.setAccessible(true);
                    sFields.put(parts[1] + '#' + parts[2] + '#' + fdToJavaName(parts[3]), f);
                    rev.put(f, parts[1] + '.' + parts[2]);
                } else if ("S".equals(parts[0])) {
                    Class<?> owner = Class.forName(parts[1], false, SHARED_LOADER);
                    String javaType = fdToJavaName(parts[3]);
                    for (Field f : owner.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers()) && f.getName().equals(parts[2]) && f.getType().getName().equals(javaType)) {
                            f.setAccessible(true);
                            shared.put(parts[1] + '#' + parts[2] + '#' + javaType, f);
                            break;
                        }
                    }
                }
            }
            CLINIT_IDS = Collections.unmodifiableMap(clinits);
            STATE_FIELDS = Collections.unmodifiableMap(sFields);
            SHARED_STATICS = Collections.unmodifiableMap(shared);
            REVERSE_STATE_FIELDS = Collections.unmodifiableMap(rev);
            VISUAL_QUEUE_FIELDS = new Field[] {
                sFields.get("bP#a#cv"), sFields.get("bP#p#cv"), sFields.get("bP#q#cv"), sFields.get("bP#r#cv"), sFields.get("bP#s#cv"),
                sFields.get("bH#a#cv"), sFields.get("bT#a#cv"), sFields.get("cc#a#cv"), sFields.get("cf#a#cv"),
                sFields.get("bP#b#cv"), sFields.get("bP#l#cv"),
                sFields.get("an#a#cv"), sFields.get("an#b#cv"), sFields.get("an#c#cv"), sFields.get("an#d#cv")
            };
        } catch (Throwable e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private record TemplateKey(int sub, int length, String sha256) {}

    private static ClassLoader createSharedLoader() {
        return new ClassLoader(LegacyEngine.class.getClassLoader()) {
            @Override
            protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> c = findLoadedClass(name);
                if (c != null) {
                    if (resolve) resolveClass(c);
                    return c;
                }
                String path = name.replace('.', '/') + ".class";
                if (!CLASS_BYTES.containsKey(path)) return super.loadClass(name, resolve);
                c = findClass(name);
                if (resolve) resolveClass(c);
                return c;
            }
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = CLASS_BYTES.remove(name.replace('.', '/') + ".class");
                if (bytes == null) throw new ClassNotFoundException(name);
                return defineClass(name, bytes, 0, bytes.length);
            }
            @Override
            public InputStream getResourceAsStream(String name) {
                byte[] b = BUNDLE.get(name);
                return b == null ? super.getResourceAsStream(name) : new ByteArrayInputStream(b);
            }
        };
    }

    private static ThreadPoolExecutor createSharedPool(String prefix, int core, int max) {
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(core, max, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, prefix + '-' + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static ScheduledThreadPoolExecutor createSharedScheduler(String prefix, int core) {
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(core, r -> {
            Thread t = new Thread(r, prefix + '-' + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        exec.setKeepAliveTime(30L, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static String fdToJavaName(String fd) {
        return switch (fd) {
            case "I" -> "int";
            case "Z" -> "boolean";
            case "B" -> "byte";
            case "C" -> "char";
            case "S" -> "short";
            case "J" -> "long";
            case "F" -> "float";
            case "D" -> "double";
            default -> fd.startsWith("[") ? fd.replace('/', '.') : fd.substring(1, fd.length() - 1).replace('/', '.');
        };
    }

    private final class SerialMailbox {
        private final Executor pool;
        private final int capacity;
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>(8);
        private boolean scheduled;
        private boolean shutdown;
        SerialMailbox(Executor pool, int capacity) { this.pool = pool; this.capacity = capacity; }
        void execute(Runnable task) {
            boolean dispatch = false;
            synchronized (queue) {
                if (shutdown || queue.size() >= capacity) throw new RejectedExecutionException("Mailbox full or closed");
                queue.addLast(task);
                if (!scheduled) { scheduled = true; dispatch = true; }
            }
            if (dispatch) {
                try { pool.execute(this::drain); }
                catch (RejectedExecutionException e) { synchronized (queue) { scheduled = false; } throw e; }
            }
        }
        private void drain() {
            inFlightTasks.incrementAndGet();
            LegacyEngine prev = Bridge.bind(LegacyEngine.this);
            try {
                while (true) {
                    Runnable next;
                    synchronized (queue) {
                        if (shutdown || closed || queue.isEmpty()) { queue.clear(); scheduled = false; return; }
                        next = queue.removeFirst();
                    }
                    try { next.run(); } catch (Throwable ignored) {}
                }
            } finally {
                Bridge.unbind(prev);
                inFlightTasks.decrementAndGet();
            }
        }
        CompletableFuture<Void> awaitEmpty() {
            CompletableFuture<Void> f = new CompletableFuture<>();
            execute(() -> f.complete(null));
            return f;
        }
        void shutdownNow() { synchronized (queue) { shutdown = true; queue.clear(); } }
    }

    final PbeStateBase state;
    private final SerialMailbox worker;
    private final SerialMailbox receiver;
    private final Consumer<String> fatal;
    private final Consumer<Protocol.Packet> outgoing;
    private final Consumer<String> events;
    private final Path root;
    private final Map<String,byte[]> records = new ConcurrentHashMap<>();
    private final Set<Thread> activeThreads = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicInteger inFlightTasks = new java.util.concurrent.atomic.AtomicInteger();
    private volatile ScheduledFuture<?> worldTickFuture;
    private volatile ScheduledFuture<?> watchTickFuture;
    private volatile Method worldTickMethod;
    private volatile Method watchTickMethod;
    private volatile Object canvasInstance;
    private volatile Screen screen = new Screen(0,"Menu client",List.of(),null,null,0,"");
    public volatile boolean closed;
    private volatile boolean ready;
    private final ArrayDeque<String> messages=new ArrayDeque<>();
    private final java.util.concurrent.atomic.AtomicLong revision=new java.util.concurrent.atomic.AtomicLong();
    private Object controller;
    private volatile boolean ticking;
    private volatile String activity="Chưa có tác vụ", characterName="";
    private volatile long stateAt;
    private final java.util.concurrent.atomic.AtomicLong pendingBytes=new java.util.concurrent.atomic.AtomicLong();
    private volatile IOException settingFailure;
    private volatile Auto50Runtime auto50;
    private volatile GearRuntime gear;
    private volatile TradeRuntime trade;
    private volatile DailyQuestRuntime dailyQuest;
    private volatile CaveRuntime cave;
    private final PkNegativeRuntime pkNegative=new PkNegativeRuntime(this);
    private Runnable auto50Reconnect;
    private volatile Runnable gearReconnect;
    private volatile boolean resumeAuto50;
    private volatile Runnable scheduledReconnect;
    private volatile String resumeTaskCommand = "";
    private volatile boolean resumePkNegative;
    private volatile int autoPkAmLevel;
    private volatile int pkAttackMapId = -1;
    private volatile int pkAttackZone = -1;
    private volatile int resumeMapId=-1,resumeZone=-1;
    private volatile boolean resuming;
    private volatile boolean resumeComplete;
    private volatile boolean periodicCaveChestEnabled;
    private volatile int periodicCaveChestIntervalMinutes = 60;
    private volatile long lastPeriodicCaveChestAttemptAt;
    private static final String[] COMPACT_PREFIXES = {"tsnx", "tsx", "tsn", "ts", "gm", "nm", "kts", "k"};
    private static final Pattern EXPLICIT_MONSTER_PATTERN = Pattern.compile("^(tsnx|tsx)(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final int LOGIC_QUEUE_CAPACITY = 512;
    private static final int RECEIVER_QUEUE_CAPACITY = 2048;
    private static final Pattern ZONE_COOLDOWN_PATTERN = Pattern.compile("(\\d+)\\s*(?:giây|s\\b)", Pattern.CASE_INSENSITIVE);
    volatile long positiveHpStuckDeadMs = 3_000L;
    volatile long partyReviveWaitTimeoutMs = 3_000L;
    volatile long zoneSwitchWaitMs = 4_500L;
    volatile long zoneSwitchRetryDelayMs = 4_000L;
    volatile long nativeZoneInitialGraceMs = 4_000L;
    volatile int nativeZoneMaxRetries = 3;
    private final Object autoRecoveryLock = new Object();
    private final Object goMapLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong goMapGeneration = new java.util.concurrent.atomic.AtomicLong();
    private volatile Thread activeGoMapThread;
    private volatile int activeGoMapDepth = 0;
    private volatile long explicitGoMapResetGen = 0L;
    private volatile int lastGoMapFailedTarget = -1;
    private volatile int consecutiveGoMapFailures = 0;
    private volatile long zoneCooldownUntilMs;
    private volatile long positiveHpDeadStatusSinceMs;
    private volatile long partyReviveWaitSinceMs;
    private volatile long nextForcedVillageReviveAtMs;
    private volatile int preferredFarmMap = -1;
    private volatile int preferredFarmZone = -1;
    private volatile boolean zoneFallbackActive;
    private volatile boolean remapCyclePendingZoneRetry;
    private volatile boolean sawNonTargetFarmState;
    private volatile long nativeZoneMismatchSinceMs;
    private volatile int nativeZoneRetryAttempts;
    private volatile long nextNativeZoneRetryAtMs;
    private volatile long lastAutoRecoveryCheckAt;
    private volatile long lastPartySanitizeAt;
    private volatile long lastPkAmCheckAt;
    private volatile long lastVisualDrainAt;
    public LegacyEngine(Path root, Consumer<Protocol.Packet> outgoing, Consumer<String> events) {
        this(root,outgoing,events,events);
    }
    public LegacyEngine(Path root, Consumer<Protocol.Packet> outgoing, Consumer<String> events, Consumer<String> fatal) {
        this.root=root; this.outgoing=outgoing; this.events=events; this.fatal=fatal;
        try {
            this.state = (PbeStateBase) PBE_STATE_CTOR.newInstance();
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot allocate legacy state", e);
        }
        this.worker = new SerialMailbox(LEGACY_WORKERS, LOGIC_QUEUE_CAPACITY);
        this.receiver = new SerialMailbox(LEGACY_RECEIVERS, RECEIVER_QUEUE_CAPACITY);
    }
    private static Map<String,byte[]> bundle() {
        Map<String,byte[]> result=new HashMap<>();
        try(InputStream raw=LegacyEngine.class.getResourceAsStream("/legacy/headless.jar")) {
            if(raw==null)throw new IOException("Missing headless.jar");
            try(JarInputStream jar=new JarInputStream(raw)) {
                JarEntry entry;
                while((entry=jar.getNextJarEntry())!=null) {
                    if(entry.isDirectory())continue;
                    String name=entry.getName();
                    byte[] bytes=jar.readAllBytes();
                    if(name.endsWith(".class")||"pbe/legacy/pbe-state-meta.txt".equals(name))CLASS_BYTES.put(name,bytes);
                    else result.put(name,bytes);
                }
            }
        }catch(IOException e){throw new ExceptionInInitializerError(e);}
        return Collections.unmodifiableMap(result);
    }
    void ensureInit(int clsId) {
        if (clsId < 0) return;
        byte[] flags = state.pbeInit;
        if ((byte) INIT_BYTES.getAcquire(flags, clsId) == (byte) 2) return;
        synchronized (state) {
            if (flags[clsId] != 0) return;
            flags[clsId] = 1;
            try {
                LegacyEngine prev = Bridge.bind(this);
                try {
                    PBE_CLINIT_METHOD.invoke(null, clsId);
                } finally {
                    Bridge.unbind(prev);
                }
                INIT_BYTES.setRelease(flags, clsId, (byte) 2);
            } catch (Throwable t) {
                flags[clsId] = 0;
                if (t instanceof InvocationTargetException ite && ite.getCause() != null) t = ite.getCause();
                if (t instanceof Error err) throw err;
                if (t instanceof RuntimeException re) throw re;
                throw new IllegalStateException("PbeClinit failed for #" + clsId, t);
            }
        }
    }
    private void ensureClassInit(String name) {
        Integer clsId = CLINIT_IDS.get(name);
        if (clsId != null) ensureInit(clsId);
    }
    void registerThread(Thread t) { if (t != null) activeThreads.add(t); }
    void unregisterThread(Thread t) { if (t != null) activeThreads.remove(t); }
    void onLegacyUncaught(Throwable error) {
        if (!closed && !(error instanceof Bridge.EngineClosed)) events.accept("Logic: " + error.getClass().getSimpleName());
    }
    public CompletableFuture<Void> initialize() { return initialize("",14444,0); }
    public CompletableFuture<Void> initialize(String host,int port,int serverId) {
        return submit(()->{
            System.setProperty("microedition.platform","Headless");
            set(null,"nso.GameMidlet","a",String.class,host);
            set(null,"nso.GameMidlet","a",int.class,port);
            set(null,"nso.GameMidlet","b",byte.class,(byte)serverId);
            type("nso.GameMidlet").getConstructor().newInstance();
            call(null,"a","a",void.class,new Class<?>[0]);
            controller=call(null,"bH","a",type("bH"),new Class<?>[0]);
            // Keep all image effects off; geometry and original automation remain available.
            call(null,"A","a",void.class,new Class<?>[]{boolean.class},true);
            // Initialize map geometry class for this account before publishing ready=true.
            type("cG");
            loadExtras();gear=new GearRuntime(this);trade=new TradeRuntime(this);dailyQuest=new DailyQuestRuntime(this);cave=new CaveRuntime(this);ready=true;rootMenuNow();notice("Menu client gốc đã sẵn sàng; không có bộ vẽ game");
        });
    }
    public CompletableFuture<Void> submit(Throwing work) {
        CompletableFuture<Void> result=new CompletableFuture<>();
        if(closed){result.completeExceptionally(new IllegalStateException("Phiên đã đóng"));return result;}
        try {worker.execute(()->{try{if(closed)throw new IllegalStateException("Phiên đã đóng");settingFailure=null;work.run();if(settingFailure!=null)throw settingFailure;refreshInput();refreshState();result.complete(null);}
            catch(Throwable e){Throwable cause=e instanceof InvocationTargetException&&e.getCause()!=null?e.getCause():e;if(!closed&&!(cause instanceof Bridge.EngineClosed)){events.accept("Menu/lệnh: "+cause.getClass().getSimpleName()+": "+Objects.toString(cause.getMessage(),""));}result.completeExceptionally(cause);}});}
        catch(RejectedExecutionException e){result.completeExceptionally(e);}
        return result;
    }
    @FunctionalInterface public interface Throwing {void run()throws Exception;}
    public InputStream resource(String name){byte[] b=BUNDLE.get(name);return b==null?null:new ByteArrayInputStream(b);}
    static byte[] bundleResource(String name){return BUNDLE.get(name);}
    private static int clinitIdOf(String name) {
        Integer id = CLINIT_IDS.get(name);
        return id != null ? id : -1;
    }
    private static boolean sameParams(Class<?>[] a, Class<?>[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }
    public Class<?> type(String name)throws ClassNotFoundException{
        Class<?> c=TYPE_CACHE.get(name);
        if(c==null){c=Class.forName(name,true,SHARED_LOADER);TYPE_CACHE.putIfAbsent(name,c);}
        ensureClassInit(name);
        return c;
    }
    private Method cachedMethod(String cls,String name,Class<?> result,Class<?>... args)throws Exception {
        ConcurrentHashMap<String, Object> byName = METHOD_SLOT_CACHE.get(cls);
        if (byName != null) {
            Object entry = byName.get(name);
            if (entry instanceof MethodSlot s) {
                if (s.returnType() == result && sameParams(s.paramTypes(), args)) {
                    ensureInit(s.clinitId());
                    return s.method();
                }
            } else if (entry instanceof MethodSlot[] arr) {
                for (MethodSlot s : arr) {
                    if (s.returnType() == result && sameParams(s.paramTypes(), args)) {
                        ensureInit(s.clinitId());
                        return s.method();
                    }
                }
            }
        }
        Method found = null;
        for (Method m : type(cls).getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getReturnType() == result && Arrays.equals(m.getParameterTypes(), args)) {
                m.setAccessible(true);
                found = m;
                break;
            }
        }
        if (found == null) throw new NoSuchMethodException(cls + "." + name + " -> " + result);
        MethodSlot newSlot = new MethodSlot(found, clinitIdOf(cls), result, args.length == 0 ? new Class<?>[0] : args.clone());
        ConcurrentHashMap<String, Object> targetMap = byName != null ? byName : METHOD_SLOT_CACHE.computeIfAbsent(cls, k -> new ConcurrentHashMap<>());
        targetMap.compute(name, (k, existing) -> {
            if (existing == null) return newSlot;
            if (existing instanceof MethodSlot s) {
                return (s.returnType() == newSlot.returnType() && sameParams(s.paramTypes(), newSlot.paramTypes()))
                    ? s : new MethodSlot[] { s, newSlot };
            }
            MethodSlot[] arr = (MethodSlot[]) existing;
            for (MethodSlot s : arr) {
                if (s.returnType() == newSlot.returnType() && sameParams(s.paramTypes(), newSlot.paramTypes())) return arr;
            }
            MethodSlot[] next = Arrays.copyOf(arr, arr.length + 1);
            next[arr.length] = newSlot;
            return next;
        });
        return found;
    }
    public Object make(String cls) throws Exception {
        boolean needBind = Bridge.currentOrNull() != this;
        LegacyEngine prev = needBind ? Bridge.bind(this) : null;
        try {
            Constructor<?> c = type(cls).getDeclaredConstructor();
            c.setAccessible(true);
            return c.newInstance();
        } finally {
            if (needBind) Bridge.unbind(prev);
        }
    }
    public Object call(Object target,String cls,String name,Class<?> result,Class<?>[] args,Object... values)throws Exception {
        boolean needBind = Bridge.currentOrNull() != this;
        LegacyEngine prev = needBind ? Bridge.bind(this) : null;
        try {
            return cachedMethod(cls,name,result,args).invoke(target,values);
        } finally {
            if (needBind) Bridge.unbind(prev);
        }
    }
    private Field resolveInstanceField(String cls,String name,Class<?> kind)throws Exception {
        ConcurrentHashMap<String, Object> byName = INSTANCE_SLOT_CACHE.get(cls);
        if (byName != null) {
            Object entry = byName.get(name);
            if (entry instanceof InstanceSlot s) {
                if (s.type() == kind) return s.field();
            } else if (entry instanceof InstanceSlot[] arr) {
                for (InstanceSlot s : arr) {
                    if (s.type() == kind) return s.field();
                }
            }
        }
        Field found = null;
        for (Field f : type(cls).getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getName().equals(name) && f.getType() == kind) {
                f.setAccessible(true);
                found = f;
                break;
            }
        }
        if (found == null) throw new NoSuchFieldException(cls + "." + name + ":" + kind);
        InstanceSlot newSlot = new InstanceSlot(found, kind);
        ConcurrentHashMap<String, Object> targetMap = byName != null ? byName : INSTANCE_SLOT_CACHE.computeIfAbsent(cls, k -> new ConcurrentHashMap<>());
        targetMap.compute(name, (k, existing) -> {
            if (existing == null) return newSlot;
            if (existing instanceof InstanceSlot s) {
                return s.type() == kind ? s : new InstanceSlot[] { s, newSlot };
            }
            InstanceSlot[] arr = (InstanceSlot[]) existing;
            for (InstanceSlot s : arr) {
                if (s.type() == kind) return arr;
            }
            InstanceSlot[] next = Arrays.copyOf(arr, arr.length + 1);
            next[arr.length] = newSlot;
            return next;
        });
        return found;
    }
    private StaticSlot resolveStaticSlot(String cls, String name, Class<?> kind) throws Exception {
        ConcurrentHashMap<String, Object> byName = STATIC_SLOT_CACHE.get(cls);
        if (byName != null) {
            Object entry = byName.get(name);
            if (entry instanceof StaticSlot s) {
                if (s.type() == kind) {
                    ensureInit(s.clsClinitId());
                    if (s.onState()) ensureInit(s.ownerClinitId());
                    return s;
                }
            } else if (entry instanceof StaticSlot[] arr) {
                for (StaticSlot s : arr) {
                    if (s.type() == kind) {
                        ensureInit(s.clsClinitId());
                        if (s.onState()) ensureInit(s.ownerClinitId());
                        return s;
                    }
                }
            }
        }
        String typeName = kind.getName();
        int clsClinitId = clinitIdOf(cls);
        Class<?> cur = type(cls);
        StaticSlot resolved = null;
        while (cur != null && cur != Object.class) {
            String cname = cur.getName();
            String key = cname + '#' + name + '#' + typeName;
            Field sf = STATE_FIELDS.get(key);
            if (sf != null) {
                int ownerClinitId = clinitIdOf(cname);
                ensureInit(ownerClinitId);
                resolved = new StaticSlot(sf, true, clsClinitId, ownerClinitId, kind);
                break;
            }
            Field sh = SHARED_STATICS.get(key);
            if (sh != null) {
                resolved = new StaticSlot(sh, false, clsClinitId, -1, kind);
                break;
            }
            cur = cur.getSuperclass();
        }
        if (resolved == null) throw new NoSuchFieldException(cls + "." + name);
        final StaticSlot newSlot = resolved;
        ConcurrentHashMap<String, Object> targetMap = byName != null ? byName : STATIC_SLOT_CACHE.computeIfAbsent(cls, k -> new ConcurrentHashMap<>());
        targetMap.compute(name, (k, existing) -> {
            if (existing == null) return newSlot;
            if (existing instanceof StaticSlot s) {
                return s.type() == kind ? s : new StaticSlot[] { s, newSlot };
            }
            StaticSlot[] arr = (StaticSlot[]) existing;
            for (StaticSlot s : arr) {
                if (s.type() == kind) return arr;
            }
            StaticSlot[] next = Arrays.copyOf(arr, arr.length + 1);
            next[arr.length] = newSlot;
            return next;
        });
        return newSlot;
    }
    public Object field(Object target,String cls,String name,Class<?> kind)throws Exception {
        boolean needBind = Bridge.currentOrNull() != this;
        LegacyEngine prev = needBind ? Bridge.bind(this) : null;
        try {
            if(target==null){
                StaticSlot slot=resolveStaticSlot(cls,name,kind);
                return slot.field().get(slot.onState()?state:null);
            }
            return resolveInstanceField(cls,name,kind).get(target);
        } finally {
            if (needBind) Bridge.unbind(prev);
        }
    }
    public void set(Object target,String cls,String name,Class<?> kind,Object value)throws Exception {
        boolean needBind = Bridge.currentOrNull() != this;
        LegacyEngine prev = needBind ? Bridge.bind(this) : null;
        try {
            if(target==null){
                StaticSlot slot=resolveStaticSlot(cls,name,kind);
                slot.field().set(slot.onState()?state:null,value);
                return;
            }
            resolveInstanceField(cls,name,kind).set(target,value);
        } finally {
            if (needBind) Bridge.unbind(prev);
        }
    }
    private void refreshInput()throws Exception {
        Screen s=screen;
        if(s.inputOwner()!=null){Object text=field(s.inputOwner(),"ch","a",type("cn"));String value=(String)call(text,"cn","a",String.class,new Class<?>[0]);
            screen=new Screen(revision.incrementAndGet(),s.title(),s.options(),null,s.inputOwner(),s.inputType(),value);}
    }
    private String describeTask(Object task) {
        if (task == null) return "Chưa có tác vụ auto";
        try {
            return Objects.toString(task.toString(), "Chưa có tác vụ auto");
        } catch (Throwable ignored) {
            try {
                if (type("v").isInstance(task)) {
                    int mId = (Integer) field(task, "v", "f", int.class);
                    boolean grp = Boolean.TRUE.equals(field(task, "c", "a", boolean.class));
                    return (grp ? "Tàn sát nhóm" : "Tàn sát") + (mId >= 0 ? " id " + mId : "");
                }
            } catch (Throwable ignored2) {}
            return task.getClass().getSimpleName();
        }
    }
    private void refreshState()throws Exception {
        if(!ready)return;
        checkAutoPkAmLevelIfDue();
        if(auto50!=null)auto50.refresh();
        Object task=field(null,"A","a",type("c"));activity=describeTask(task);
        Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);characterName=Objects.toString(field(me,"aL","a",String.class),"");stateAt=System.currentTimeMillis();
    }
    public <T> T withContext(Supplier<T> work) {
        LegacyEngine prev = Bridge.bind(this);
        try {
            return work.get();
        } finally {
            Bridge.unbind(prev);
        }
    }
    <T> T withEngineClassLoader(Supplier<T> work) {
        return withContext(work);
    }
    public Runnable wrapContext(Runnable task) {
        return () -> {
            Thread self = Thread.currentThread();
            registerThread(self);
            LegacyEngine prev = Bridge.bind(this);
            try {
                if (!closed) task.run();
            } catch (Bridge.EngineClosed ignored) {
            } catch (Throwable error) {
                onLegacyUncaught(error);
            } finally {
                Bridge.unbind(prev);
                unregisterThread(self);
            }
        };
    }
    public Thread newThread(String name, Runnable task) {
        Thread thread = new Thread(wrapContext(task), name);
        thread.setDaemon(true);
        return thread;
    }
    public static ScheduledFuture<?> scheduleSharedTick(Runnable task, long initialDelayMs, long periodMs) {
        return WORLD_TICK_SCHEDULER.scheduleWithFixedDelay(task, initialDelayMs, periodMs, TimeUnit.MILLISECONDS);
    }
    public ScheduledFuture<?> scheduleTick(Runnable task, long delayMs) {
        return WORLD_TICK_SCHEDULER.schedule(() -> {
            if (closed) return;
            inFlightTasks.incrementAndGet();
            LegacyEngine prev = Bridge.bind(this);
            try {
                if (!closed) task.run();
            } catch (Bridge.EngineClosed ignored) {
            } catch (Throwable error) {
                if (!closed) onLegacyUncaught(error);
            } finally {
                Bridge.unbind(prev);
                inFlightTasks.decrementAndGet();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }
    private void startGroupThread(String name, Runnable task) {
        newThread(name, task).start();
    }
    public LiveStats liveStats() { return liveStats(true); }
    /** Như liveStats() nhưng không dựng danh sách túi đồ (bag rỗng, bagUsed vẫn đúng). Dùng cho log/giám sát định kỳ. */
    public LiveStats liveStatsLite() { return liveStats(false); }
    private LiveStats liveStats(boolean withBag) {
        if(!ready||closed)return null;
        return withEngineClassLoader(() -> {
            if(!ready||closed)return null;
            checkAutoPkAmLevelIfDue();
            try {
                Object task=field(null,"A","a",type("c"));
                String act=describeTask(task);
                activity=act;
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me==null)return null;
                String name=Objects.toString(field(me,"aL","a",String.class),"");
                if(!name.isEmpty())characterName=name;
                String clan=Objects.toString(field(me,"aL","b",String.class),"");
                Object nClass=field(me,"aL","a",type("bd"));
                String school=nClass!=null?Objects.toString(field(nClass,"bd","a",String.class),""):"";
                int level=(Integer)field(me,"aL","n",int.class);
                long exp=(Long)field(me,"aL","b",long.class);
                int hp=(Integer)field(me,"aL","q",int.class);
                int maxHp=(Integer)field(me,"aL","s",int.class);
                int mp=(Integer)field(me,"aL","o",int.class);
                int maxMp=(Integer)field(me,"aL","p",int.class);
                int coin=(Integer)field(me,"aL","V",int.class);
                int yen=(Integer)field(me,"aL","X",int.class);
                int gold=(Integer)field(me,"aL","Y",int.class);
                int x=(Integer)field(me,"aL","a",int.class);
                int y=(Integer)field(me,"aL","b",int.class);
                String map=Objects.toString(field(null,"cG","b",String.class),"");
                int mapId=(Short)field(null,"cG","a",short.class);
                int zone=(Byte)field(null,"cG","b",byte.class);
                Object[] rawBag=(Object[])field(me,"aL","a",type("[LaS;"));
                int bagCapacity=rawBag!=null?rawBag.length:0;
                List<LiveItem> bag=new ArrayList<>();
                int liteCount=0;
                if(rawBag!=null&&!withBag){for(Object o:rawBag)if(o!=null)liteCount++;}
                if(rawBag!=null&&withBag){
                    for(int i=0;i<rawBag.length;i++){
                        Object item=rawBag[i];
                        if(item==null)continue;
                        Object tpl=field(item,"aS","a",type("aV"));
                        int itemId=tpl!=null?(Short)field(tpl,"aV","a",short.class):-1;
                        String itemName=tpl!=null?Objects.toString(field(tpl,"aV","a",String.class),"Vật phẩm #"+itemId):"Vật phẩm";
                        int qty=Math.max(1,(Integer)field(item,"aS","d",int.class));
                        boolean locked=(Boolean)field(item,"aS","a",boolean.class);
                        int upgrade=(Integer)field(item,"aS","f",int.class);
                        bag.add(new LiveItem(i,itemId,itemName,qty,locked,upgrade));
                    }
                }
                return new LiveStats(name,clan,school,level,exp,hp,maxHp,mp,maxMp,coin,yen,gold,map,mapId,zone,x,y,(withBag?bag.size():liteCount),bagCapacity,act,List.copyOf(bag));
            }catch(Exception|Bridge.EngineClosed e){
                return null;
            }
        });
    }
    public String activity(){
        if(ready&&!closed){
            withEngineClassLoader(() -> {
                if(!ready||closed)return null;
                try{
                    if(trade!=null&&trade.isPausingAuto()){
                        activity="Đang giao dịch chia sẻ trang bị";
                    } else if(gear!=null&&gear.isPausingAuto()){
                        activity=gear.isReturningToVillage()?"Đang về làng dọn đồ/đập đồ":
                                 (gear.isReturningToFarm()?"Đang quay lại bãi quái":"Đang xử lý tại làng");
                    } else {
                        Object task=field(null,"A","a",type("c"));
                        activity=describeTask(task);
                    }
                }catch(Exception|Bridge.EngineClosed ignored){}
                return null;
            });
        }
        return activity;
    }
    public String characterName(){return characterName;}
    /** Lệnh chẩn đoán RAM: liệt kê các trường state (mảng/Vector/Map) lớn nhất của tài khoản và bảng dùng chung. */
    public List<String> memScan(){
        record Row(long bytes,String text){}
        List<Row> rows=new ArrayList<>();
        int scanned=0;
        for(var entry:REVERSE_STATE_FIELDS.entrySet()){
            scanned++;
            try{
                Object v=entry.getKey().get(state);if(v==null)continue;
                Map<String,Integer> kinds=new TreeMap<>();
                long[] w=weigh(v,0,kinds);
                if(w[0]<32&&w[1]<16384)continue;
                StringBuilder k=new StringBuilder();
                kinds.entrySet().stream().sorted((a,b)->b.getValue()-a.getValue()).limit(3).forEach(e->k.append(' ').append(e.getKey()).append('x').append(e.getValue()));
                rows.add(new Row(w[1],String.format("%s : %s | %d phần tử | ~%d KB |%s",entry.getValue(),entry.getKey().getType().getSimpleName(),w[0],w[1]/1024,k)));
            }catch(Throwable ignored){}
        }
        for(var entry:SHARED_STATICS.entrySet()){
            try{
                Object v=entry.getValue().get(null);if(v==null)continue;
                Map<String,Integer> kinds=new TreeMap<>();
                long[] w=weigh(v,0,kinds);
                if(w[0]<32&&w[1]<16384)continue;
                StringBuilder k=new StringBuilder();
                kinds.entrySet().stream().sorted((a,b)->b.getValue()-a.getValue()).limit(3).forEach(e->k.append(' ').append(e.getKey()).append('x').append(e.getValue()));
                rows.add(new Row(w[1],String.format("[shared] %s : %s | %d phần tử | ~%d KB |%s",entry.getKey(),entry.getValue().getType().getSimpleName(),w[0],w[1]/1024,k)));
            }catch(Throwable ignored){}
        }
        rows.sort((a,b)->Long.compare(b.bytes(),a.bytes()));
        List<String> out=new ArrayList<>();
        out.add("Đã quét "+scanned+" trường state; top field theo dung lượng ước tính:");
        for(int i=0;i<Math.min(30,rows.size());i++)out.add(String.format("%2d. %s",i+1,rows.get(i).text()));
        return out;
    }
    /** {số phần tử, byte ước tính}; kinds đếm loại phần tử trực tiếp của mảng/tập hợp. Chỉ ước lượng, không chính xác tuyệt đối. */
    private static long[] weigh(Object v,int depth,Map<String,Integer> kinds){
        Class<?> k=v.getClass();
        if(k==byte[].class)return new long[]{((byte[])v).length,((byte[])v).length};
        if(k==boolean[].class)return new long[]{((boolean[])v).length,((boolean[])v).length};
        if(k==short[].class)return new long[]{((short[])v).length,2L*((short[])v).length};
        if(k==char[].class)return new long[]{((char[])v).length,2L*((char[])v).length};
        if(k==int[].class)return new long[]{((int[])v).length,4L*((int[])v).length};
        if(k==float[].class)return new long[]{((float[])v).length,4L*((float[])v).length};
        if(k==long[].class)return new long[]{((long[])v).length,8L*((long[])v).length};
        if(k==double[].class)return new long[]{((double[])v).length,8L*((double[])v).length};
        Iterable<?> items=null;long count=0;long fixed=0;
        if(v instanceof Object[] arr){List<Object> l=new ArrayList<>(arr.length);for(Object o:arr)if(o!=null)l.add(o);items=l;count=arr.length;fixed=8L*arr.length;}
        else if(v instanceof Collection<?> col){try{List<Object> l=new ArrayList<>(col);items=l;count=l.size();fixed=8L*count;}catch(RuntimeException e){return new long[]{0,0};}}
        else if(v instanceof Map<?,?> map){try{List<Object> l=new ArrayList<>(map.values());items=l;count=l.size();fixed=48L*count;}catch(RuntimeException e){return new long[]{0,0};}}
        else return new long[]{1,16};
        long bytes=fixed;
        for(Object o:items){
            kinds.merge(o.getClass().getSimpleName(),1,Integer::sum);
            if(depth<2&&(o instanceof Object[]||o instanceof Collection||o instanceof Map||o.getClass().isArray()))bytes+=weigh(o,depth+1,new TreeMap<>())[1];
            else bytes+=o.getClass().isArray()?weigh(o,depth+1,new TreeMap<>())[1]:32;
        }
        return new long[]{count,bytes};
    }
    public Screen screen(){return screen;}
    public boolean ready(){return ready&&!closed;}
    public boolean isOnline(){return ticking&&!closed;}
    public PbeStateBase state(){return state;}
    ClassLoader sharedLoader(){return SHARED_LOADER;}
    public CompletableFuture<Void> rootMenu(){return submit(this::rootMenuNow);}
    public CompletableFuture<Void> nstMenu(){return submit(()->call(null,"m","h",void.class,new Class<?>[0]));}
    public synchronized List<String> messages(){return List.copyOf(messages);}
    public void onServerNotice(String text){synchronized(this){messages.addLast(text);while(messages.size()>60)messages.removeFirst();}trackServerNotice(text);if(gear!=null)gear.onNotice(text);if(trade!=null)trade.onServerNotice(text);if(cave!=null)cave.onNotice(text);}
    private void trackServerNotice(String text){
        if(text==null||text.isEmpty())return;
        String lower=text.toLowerCase(Locale.ROOT);
        if((lower.contains("chọn khu")||lower.contains("chuyển khu"))&&(lower.contains("sau")||lower.contains("chờ"))){
            Matcher m=ZONE_COOLDOWN_PATTERN.matcher(lower);
            if(m.find()){
                try{
                    long secs=Long.parseLong(m.group(1));
                    if(secs>0&&secs<=120){
                        zoneCooldownUntilMs=Math.max(zoneCooldownUntilMs,System.currentTimeMillis()+secs*1000L+300L);
                    }
                }catch(NumberFormatException ignored){}
            }
        }
        if(lower.contains("chờ hồi sinh")&&partyReviveWaitSinceMs==0L){
            partyReviveWaitSinceMs=System.currentTimeMillis();
        }
    }
    void notice(String text){onServerNotice(text);events.accept(text);}
    public CompletableFuture<Void> taskMenu(){return submit(()->call(null,"m","d",void.class,new Class<?>[0]));}
    private void rootMenuNow()throws Exception {
        call(null,"m","a",void.class,new Class<?>[0]);
        List<Option> options=new ArrayList<>(screen.options());
        options.add(new Option("Menu Auto50",(Throwing)()->auto50().menu()));
        options.add(new Option("Đập đồ riêng · Lọc và nâng trang bị",(Throwing)()->gear.settings()));
        options.add(new Option("Giao dịch · Chia sẻ trang bị",(Throwing)()->trade.settings()));
        options.add(new Option("Nhiệm vụ hằng ngày · Tự động làm theo giờ",(Throwing)()->dailyQuest.settingsForm()));
        options.add(new Option("Auto Hang động · Đi 2 lần theo giờ",(Throwing)()->cave.settingsForm()));
        customMenu("Menu client",options);
    }
    public CompletableFuture<Void> dailyQuestMenu(){return submit(()->dailyQuest.settingsForm());}
    public DailyQuestRuntime dailyQuest(){return dailyQuest;}
    public CompletableFuture<Void> caveMenu(){return submit(()->cave.settingsForm());}
    public CaveRuntime cave(){return cave;}
    void customMenu(String title,List<Option> options){screen=new Screen(revision.incrementAndGet(),title,List.copyOf(options),null,null,0,"");}
    synchronized Auto50Runtime auto50()throws Exception {if(auto50==null)auto50=new Auto50Runtime(this);return auto50;}
    public CompletableFuture<Void> auto50Menu(){return submit(()->auto50().menu());}
    public void startAuto50()throws Exception{auto50().start();}
    public CompletableFuture<Void> gearMenu(){return submit(()->gear.settings());}
    public CompletableFuture<Void> tradeMenu(){return submit(()->trade.settings());}
    public void checkItemUse(int slot){
        try{if(gear!=null&&!gear.allowPacket(Protocol.packet(11,out->out.writeByte(slot))))throw new IllegalStateException("Đồ mồi đang được bảo vệ");}
        catch(RuntimeException ex){throw ex;}catch(Exception ex){throw new IllegalStateException("Không kiểm tra được đồ mồi",ex);}
    }
    public GearRuntime gear(){return gear;}
    public TradeRuntime trade(){return trade;}
    PkNegativeRuntime pkNegative(){return pkNegative;}
    public boolean auto50Running(){return auto50!=null&&auto50.running();}
    public boolean auto50ResumePending(){return resumeAuto50;}
    public void auto50Reconnect(Runnable callback,boolean resume){auto50Reconnect=callback;resumeAuto50=resume;}
    public void gearReconnect(Runnable callback){gearReconnect=callback;}
    public void requestGearReconnect(){Runnable callback=gearReconnect;if(callback!=null)callback.run();}
    public void scheduledReconnect(Runnable callback){scheduledReconnect=callback;}
    void scheduledDisconnect(){Runnable callback=scheduledReconnect;if(callback!=null)callback.run();}
    public boolean isVillage(int map){
        if(map<0)return false;
        if(map==10||map==17||map==22||map==32||map==38||map==43||map==48
            ||map==1||map==27||map==72||map==24||map==31)return true;
        if(closed)return false;
        return withEngineClassLoader(() -> {
            try{
                return (Boolean)call(null,"cG","a",boolean.class,new Class<?>[]{int.class},map)
                    ||(Boolean)call(null,"cG","c",boolean.class,new Class<?>[]{int.class},map);
            }catch(Exception|Bridge.EngineClosed e){
                return false;
            }
        });
    }
    public String autoTaskCommand(){
        // Native PK temporarily owns A.a; the farming task is still stored in s.b.
        try {
            boolean caveActive=cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect());
            if(caveActive){
                String cCmd=cave.savedFarmCommand();
                if(cCmd!=null&&!cCmd.isEmpty())return cCmd;
                return resumeTaskCommand.isEmpty()?"ts":resumeTaskCommand;
            }
            boolean dqActive=dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm());
            if(dqActive){
                String actCmd=dailyQuest.savedActiveCommand();
                if(actCmd!=null&&!actCmd.isEmpty())return actCmd;
                return resumeTaskCommand.isEmpty()?"ts":resumeTaskCommand;
            }
            Object task=farmingTask();
            if(task!=null) {
                if(resumeTaskCommand.isEmpty()) {
                    if(type("w").isInstance(task)) {
                        resumeTaskCommand="ak";
                    } else {
                        int monster=(Integer)field(task,"v","f",int.class);
                        boolean group=(Boolean)field(task,"c","a",boolean.class);
                        resumeTaskCommand=monster<0?(group?"tsn":"ts"):(group?"tsnx ":"tsx ")+monster;
                    }
                }
                captureFarmingLocation(task);
            } else if((dailyQuest==null||!dailyQuest.isRunning())&&gear!=null&&gear.isPausingAuto()){
                if(gear.farmMap()>=0&&!isVillage(gear.farmMap())&&!CaveRuntime.isCaveMapId(gear.farmMap())){
                    resumeMapId=gear.farmMap();
                    resumeZone=gear.farmZone()>=0?gear.farmZone():20;
                }
                if(!gear.farmCommand().isEmpty()&&!"auto50 on".equals(gear.farmCommand())){
                    resumeTaskCommand=gear.farmCommand();
                }
            }
        } catch(Exception ignored) { /* Keep the previously captured command during login/teardown. */ }
        return resumeTaskCommand;
    }
    public String resumeTaskCommand(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())){
            String cCmd=cave.savedFarmCommand();
            if(cCmd!=null&&!cCmd.isEmpty())return cCmd;
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())){
            String actCmd=dailyQuest.savedActiveCommand();
            if(actCmd!=null&&!actCmd.isEmpty())return actCmd;
        }
        return resumeTaskCommand;
    }
    private Object farmingTask()throws Exception {
        if(!ready||closed)return null;
        Object task=field(null,"A","a",type("c"));
        if(type("s").isInstance(task))task=field(null,"s","b",type("c"));
        return (type("v").isInstance(task)||type("w").isInstance(task))?task:null;
    }
    private void captureFarmingLocation(Object task)throws Exception {
        if((cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect()))
            ||(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())))return;
        int map=(Integer)field(task,"c","a",int.class),zone=(Integer)field(task,"c","b",int.class);
        if(zoneFallbackActive&&preferredFarmMap>=0&&map==preferredFarmMap&&preferredFarmZone>=0){
            resumeMapId=preferredFarmMap;resumeZone=preferredFarmZone;
            return;
        }
        if(map>=0&&zone>=0&&!isVillage(map)&&!CaveRuntime.isCaveMapId(map)){
            resumeMapId=map;resumeZone=zone;
            preferredFarmMap=map;preferredFarmZone=zone;
        } else if(resumeMapId>=0&&resumeZone>=0&&!isVillage(resumeMapId)&&!CaveRuntime.isCaveMapId(resumeMapId)){
            set(task,"c","a",int.class,resumeMapId);
            set(task,"c","b",int.class,resumeZone);
        } else if(map>=0&&zone>=0&&!CaveRuntime.isCaveMapId(map)){
            if(resumeMapId<0||resumeZone<0){resumeMapId=map;resumeZone=zone;}
        }
    }
    public boolean pkNegativeResumePending(){
        if(resumePkNegative)return true;
        try{return ready&&!closed&&type("s").isInstance(field(null,"A","a",type("c")));}
        catch(Exception ignored){return false;}
    }
    public boolean isPkNegativeActive(){
        if(closed||!ready)return false;
        try{
            Object current=field(null,"A","a",type("c"));
            if(current!=null&&type("s").isInstance(current))return true;
        }catch(Exception ignored){}
        return pkNegativeResumePending();
    }
    public void resumePkNegative(boolean resume){resumePkNegative=resume;}
    public int autoPkAmLevel(){return autoPkAmLevel;}
    public int pkAttackMapId(){return pkAttackMapId;}
    public int pkAttackZone(){return pkAttackZone;}
    public void setPkAttackLocation(int mapId, int zone) {
        if(mapId<-1||mapId>9999)throw new IllegalArgumentException("ID map đánh PK không hợp lệ [-1..9999]: "+mapId);
        if(zone<-1||zone>999)throw new IllegalArgumentException("Khu đánh PK không hợp lệ [-1..999]: "+zone);
        pkAttackMapId=mapId;
        pkAttackZone=zone;
        try{saveExtras();}catch(Exception ignored){}
        String mapDesc=mapId>=0?("Map "+mapId):"Theo ID map PK (Menu ab)";
        String zoneDesc=zone>=0?("Khu "+zone):"Theo Khu chờ pk (Menu ab)";
        notice("PK âm: Đã cài đặt đi đánh tăng hiếu chiến -> "+mapDesc+", "+zoneDesc);
    }
    public boolean isPkNegativeEnabled(){
        if(closed||!ready)return false;
        try{return Boolean.TRUE.equals(field(null,"A","k",boolean.class));}
        catch(Exception ignored){return false;}
    }
    public void setPkNegative(boolean enable) {
        try{set(null,"A","k",boolean.class,enable);}catch(Exception ignored){}
        try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",enable?1:-1);}
        catch(Throwable ignored){}
        notice(enable?"Bật giữ lv và pk âm":"Tắt giữ lv và pk âm");
    }
    public void togglePkNegative() {
        setPkNegative(!isPkNegativeEnabled());
    }
    public void setAutoPkAmLevel(int level) {
        if(level<0||level>130)throw new IllegalArgumentException("Cấp độ không hợp lệ [0..130]: "+level);
        autoPkAmLevel=level;
        try{saveExtras();}catch(Exception ignored){}
        if(level>0){
            try{
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me!=null){
                    int currentLevel=(Integer)field(me,"aL","n",int.class);
                    if(currentLevel>=level){
                        set(null,"A","k",boolean.class,true);
                        try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",1);}
                        catch(Throwable ignored){}
                        notice("PK âm: Nhân vật hiện tại cấp "+currentLevel+" (>= "+level+") -> Đã bật PK âm giữ cấp!");
                    } else {
                        set(null,"A","k",boolean.class,false);
                        try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",-1);}
                        catch(Throwable ignored){}
                        notice("PK âm: Cài đặt tự động bật khi đạt cấp "+level+". Hiện tại cấp "+currentLevel+" -> Tắt PK âm để up cấp.");
                    }
                }
            }catch(Throwable ignored){}
        } else {
            notice("PK âm: Đã tắt tự động bật theo cấp (0). Trạng thái PK âm hiện tại: "+(isPkNegativeEnabled()?"BẬT":"TẮT"));
        }
    }
    public void checkAutoPkAmLevelIfDue(){
        if(!ready||closed||autoPkAmLevel<=0)return;
        long now=System.currentTimeMillis();
        if(now-lastPkAmCheckAt<1_000L)return;
        lastPkAmCheckAt=now;
        checkAutoPkAmLevel();
    }
    public void checkAutoPkAmLevel(){
        if(!ready||closed)return;
        int trigger=autoPkAmLevel;
        if(trigger<=0)return;
        try{
            Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
            if(me==null)return;
            int level=(Integer)field(me,"aL","n",int.class);
            if(level>=trigger){
                boolean isPkAm=isPkNegativeEnabled();
                if(!isPkAm){
                    set(null,"A","k",boolean.class,true);
                    try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",1);}
                    catch(Throwable ignored){}
                    notice("PK âm: Nhân vật đã đạt cấp "+level+" (>= "+trigger+") -> Tự động bật PK âm giữ cấp!");
                }
            }
        }catch(Throwable ignored){}
    }
    public boolean autoTaskRunning(){
        if(closed||!ready)return false;
        if(dailyQuest!=null&&(dailyQuest.isRunning()||dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm()))return true;
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect()))return true;
        if(trade!=null&&trade.isPausingAuto())return true;
        if(gear!=null&&gear.isPausingAuto())return true;
        try{return field(null,"A","a",type("c"))!=null;}catch(Exception ignored){return !resumeTaskCommand.isEmpty();}
    }
    public boolean isResuming(){return resuming;}
    public boolean isResumeComplete(){return resumeComplete;}
    public boolean periodicCaveChestEnabled(){return periodicCaveChestEnabled;}
    public int periodicCaveChestIntervalMinutes(){return periodicCaveChestIntervalMinutes;}
    public long lastPeriodicCaveChestAttemptAt(){return lastPeriodicCaveChestAttemptAt;}
    public void setPeriodicCaveChestAttemptAt(long timestamp){lastPeriodicCaveChestAttemptAt=timestamp;try{saveExtras();}catch(Exception ignored){}}
    public boolean isDead() {
        if(!ready||closed)return false;
        try {
            Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
            if(me==null)return false;
            int maxHp=(Integer)field(me,"aL","s",int.class);
            int status=(Integer)field(me,"aL","f",int.class);
            int hp=(Integer)field(me,"aL","q",int.class);
            if(status==14||status==5)return true;
            return maxHp>0&&hp<=0;
        } catch(Exception ignored){
            return false;
        }
    }
    public boolean isClosed(){return closed;}
    void reviveIfDead() {
        try {
            if(recoverStuckDeadStatusIfPositiveHp(true))return;
            if(isDead()){
                markRemapCycleIfFarming();
                notice("Nhân vật đang kiệt sức; thực hiện hồi sinh trước khi trở lại bản đồ");
                submit(()->{
                    try{call(null,"c","h",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                    try {
                        call(null,"c","a",void.class,new Class<?>[]{boolean.class},false);
                    } catch(Throwable t){
                        try{Bridge.revive(false);}catch(Throwable ignored){}
                    }
                }).get(2,TimeUnit.SECONDS);
                long reviveDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
                while(!closed&&isDead()&&System.nanoTime()<reviveDeadline){
                    if(recoverStuckDeadStatusIfPositiveHp(true))break;
                    Thread.sleep(100);
                }
            }
        } catch(Exception ignored){}
    }
    int currentMapIdDirect(){
        if(!ready||closed)return -1;
        try{return (Short)field(null,"cG","a",short.class);}catch(Exception ignored){return -1;}
    }
    int currentZoneDirect(){
        if(!ready||closed)return -1;
        try{return (Byte)field(null,"cG","b",byte.class);}catch(Exception ignored){return -1;}
    }
    private void resetNativeZoneRetryState(){
        nativeZoneMismatchSinceMs=0L;
        nativeZoneRetryAttempts=0;
        nextNativeZoneRetryAtMs=0L;
    }
    private void markRemapCycleIfFarming(){
        try{
            if(farmingTask()!=null&&preferredFarmMap>=0&&!isVillage(preferredFarmMap)&&preferredFarmZone>=0){
                remapCyclePendingZoneRetry=true;
            }
        }catch(Exception ignored){}
    }
    boolean recoverStuckDeadStatusIfPositiveHp(boolean immediate){
        if(!ready||closed)return false;
        synchronized(autoRecoveryLock){
            try{
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me==null)return false;
                int hp=(Integer)field(me,"aL","q",int.class);
                int maxHp=(Integer)field(me,"aL","s",int.class);
                int status=(Integer)field(me,"aL","f",int.class);
                if(hp>0&&(status==14||status==5)){
                    long now=System.currentTimeMillis();
                    if(positiveHpDeadStatusSinceMs==0L)positiveHpDeadStatusSinceMs=now;
                    if(!immediate&&now-positiveHpDeadStatusSinceMs<positiveHpStuckDeadMs)return false;
                    set(me,"aL","f",int.class,1);
                    try{call(null,"c","h",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                    positiveHpDeadStatusSinceMs=0L;
                    partyReviveWaitSinceMs=0L;
                    notice("HP đã > 0 ("+hp+") nhưng trạng thái kẹt ("+status+") -> ép sống lại (aL.f=1, c.h()) để tiếp tục auto");
                    return true;
                }
                positiveHpDeadStatusSinceMs=0L;
                if(hp>0)partyReviveWaitSinceMs=0L;
            }catch(Exception ignored){}
            return false;
        }
    }
    boolean beforeNativeRevive(boolean waitForParty){
        if(closed||!ready)return false;
        synchronized(autoRecoveryLock){
            try{
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me==null)return false;
                int hp=(Integer)field(me,"aL","q",int.class);
                int status=(Integer)field(me,"aL","f",int.class);
                long now=System.currentTimeMillis();
                if(hp>0){
                    partyReviveWaitSinceMs=0L;
                    if(status==14||status==5){
                        if(!recoverStuckDeadStatusIfPositiveHp(false)){
                            try{call(null,"c","h",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                        }
                        return true;
                    }
                    return false;
                }
                positiveHpDeadStatusSinceMs=0L;
                markRemapCycleIfFarming();
                boolean waitingFlag=Boolean.TRUE.equals(call(null,"c","d",boolean.class,new Class<?>[0]));
                if(waitForParty&&(waitingFlag||partyReviveWaitSinceMs>0L)){
                    if(partyReviveWaitSinceMs==0L){
                        partyReviveWaitSinceMs=now;
                    } else if(now-partyReviveWaitSinceMs>=partyReviveWaitTimeoutMs){
                        if(now>=nextForcedVillageReviveAtMs){
                            nextForcedVillageReviveAtMs=now+3_000L;
                            notice("Chờ hồi sinh quá "+(partyReviveWaitTimeoutMs/1000L)+"s (HP="+hp+") -> bỏ chờ PT, hồi sinh về làng để Remap/NVHN chạy lại");
                            call(null,"c","h",void.class,new Class<?>[0]);
                            call(null,"c","pbeOriginalRevive",void.class,new Class<?>[]{boolean.class},false);
                        }
                        return true;
                    }
                }
            }catch(Throwable ignored){}
            return false;
        }
    }
    void afterNativeRevive(){
        try{
            boolean waitingFlag=Boolean.TRUE.equals(call(null,"c","d",boolean.class,new Class<?>[0]));
            if(waitingFlag&&partyReviveWaitSinceMs==0L){
                partyReviveWaitSinceMs=System.currentTimeMillis();
            } else if(!waitingFlag&&!isDead()){
                partyReviveWaitSinceMs=0L;
            }
        }catch(Throwable ignored){}
    }
    private void forceVillageReviveNow()throws Exception{
        Throwing reviveAction=()->{
            call(null,"c","h",void.class,new Class<?>[0]);
            Object bk=call(null,"bK","a",type("bK"),new Class<?>[0]);
            if(bk!=null){
                call(bk,"bK","j",void.class,new Class<?>[0]);
            }
        };
        if(Bridge.currentOrNull()==this){
            reviveAction.run();
        } else {
            submit(reviveAction).get(2,TimeUnit.SECONDS);
        }
    }
    void superviseAutoRecovery(){
        if(closed||!ready)return;
        synchronized(autoRecoveryLock){
            try{
                if(recoverStuckDeadStatusIfPositiveHp(false))return;
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me==null)return;
                int hp=(Integer)field(me,"aL","q",int.class);
                int status=(Integer)field(me,"aL","f",int.class);
                long now=System.currentTimeMillis();
                if(hp<=0&&(status==14||status==5)){
                    markRemapCycleIfFarming();
                    boolean waitingFlag=Boolean.TRUE.equals(call(null,"c","d",boolean.class,new Class<?>[0]));
                    if(waitingFlag||partyReviveWaitSinceMs>0L){
                        if(partyReviveWaitSinceMs==0L){
                            partyReviveWaitSinceMs=now;
                        } else if(now-partyReviveWaitSinceMs>=partyReviveWaitTimeoutMs&&now>=nextForcedVillageReviveAtMs){
                            nextForcedVillageReviveAtMs=now+3_000L;
                            notice("Chờ hồi sinh quá "+(partyReviveWaitTimeoutMs/1000L)+"s (HP="+hp+") -> bỏ chờ PT, hồi sinh về làng để Remap/NVHN chạy lại");
                            forceVillageReviveNow();
                            return;
                        }
                    }
                    return;
                }
                partyReviveWaitSinceMs=0L;
                if(resuming)return;
                if((dailyQuest!=null&&(dailyQuest.isRunning()||dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm()))
                    ||(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect()))
                    ||(gear!=null&&gear.isPausingAuto())){
                    resetNativeZoneRetryState();
                    return;
                }
                Object task=farmingTask();
                if(task==null){resetNativeZoneRetryState();return;}
                int taskMap=(Integer)field(task,"c","a",int.class);
                int taskZone=(Integer)field(task,"c","b",int.class);
                int curMap=currentMapIdDirect();
                int curZone=currentZoneDirect();
                if(taskMap>=0&&taskZone>=0&&!isVillage(taskMap)&&!CaveRuntime.isCaveMapId(taskMap)){
                    if(preferredFarmMap<0){
                        preferredFarmMap=taskMap;
                        preferredFarmZone=(resumeMapId==taskMap&&resumeZone>=0)?resumeZone:taskZone;
                    }
                    if(curMap>=0&&(isVillage(curMap)||curMap!=taskMap)){
                        sawNonTargetFarmState=true;
                    }
                }
                if(curMap==taskMap&&taskMap>=0&&!isVillage(curMap)&&!CaveRuntime.isCaveMapId(curMap)){
                    if(remapCyclePendingZoneRetry||sawNonTargetFarmState){
                        remapCyclePendingZoneRetry=false;
                        sawNonTargetFarmState=false;
                        if(zoneFallbackActive&&preferredFarmZone>=0&&taskMap==preferredFarmMap&&curZone!=preferredFarmZone){
                            notice("Remap trở lại map "+taskMap+" -> thử chuyển lại khu mục tiêu "+preferredFarmZone);
                            set(task,"c","b",int.class,preferredFarmZone);
                            try{call(null,"c","i",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                            taskZone=preferredFarmZone;
                            zoneFallbackActive=false;
                            resetNativeZoneRetryState();
                        }
                    }
                    if(curZone>=0&&taskZone>=0){
                        if(curZone==taskZone){
                            resetNativeZoneRetryState();
                            if(preferredFarmZone>=0&&curZone==preferredFarmZone){
                                zoneFallbackActive=false;
                            }
                        } else {
                            if(nativeZoneMismatchSinceMs==0L){
                                nativeZoneMismatchSinceMs=now;
                                nativeZoneRetryAttempts=0;
                                nextNativeZoneRetryAtMs=now+nativeZoneInitialGraceMs;
                                return;
                            }
                            if(now>=nextNativeZoneRetryAtMs&&now>=zoneCooldownUntilMs){
                                if(nativeZoneRetryAttempts>=nativeZoneMaxRetries){
                                    notice("Chuyển khu thất bại sang khu "+taskZone+" sau "+nativeZoneMaxRetries+" lần thử -> gán khu hiện tại "+curZone+" để auto");
                                    preferredFarmMap=taskMap;
                                    preferredFarmZone=taskZone;
                                    zoneFallbackActive=true;
                                    set(task,"c","b",int.class,curZone);
                                    try{call(null,"c","i",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                                    resetNativeZoneRetryState();
                                } else {
                                    nativeZoneRetryAttempts++;
                                    notice("Đang thử chuyển khu "+curZone+" -> "+taskZone+" (lần "+nativeZoneRetryAttempts+"/"+nativeZoneMaxRetries+")...");
                                    nextNativeZoneRetryAtMs=now+Math.max(zoneSwitchRetryDelayMs,20L);
                                    try{call(null,"A","f",boolean.class,new Class<?>[]{String.class},"k"+taskZone);}catch(Throwable ignored){}
                                }
                            }
                        }
                    }
                } else {
                    resetNativeZoneRetryState();
                }
            }catch(Throwable ignored){}
        }
    }
    boolean switchZoneWithRetry(int expectedMapId,int targetZone,int maxAttempts,long waitPerAttemptMs,long retryDelayMs,BooleanSupplier keepRunning)throws InterruptedException{
        if(targetZone<0)return true;
        int attempts=Math.max(1,maxAttempts);
        for(int attempt=1;attempt<=attempts&&!closed&&keepRunning.getAsBoolean();attempt++){
            if(isDead())reviveIfDead();
            int curMap=currentMapIdDirect();
            int curZone=currentZoneDirect();
            if(curZone==targetZone&&(expectedMapId<0||curMap==expectedMapId))return true;
            if(expectedMapId>=0&&curMap>=0&&curMap!=expectedMapId)return false;
            long cdWaitEnd=Math.min(zoneCooldownUntilMs,System.currentTimeMillis()+15_000L);
            while(!closed&&keepRunning.getAsBoolean()&&System.currentTimeMillis()<cdWaitEnd){
                if(isDead())reviveIfDead();
                if(currentZoneDirect()==targetZone&&(expectedMapId<0||currentMapIdDirect()==expectedMapId))return true;
                if(expectedMapId>=0&&currentMapIdDirect()>=0&&currentMapIdDirect()!=expectedMapId)return false;
                Thread.sleep(Math.min(200L,Math.max(50L,cdWaitEnd-System.currentTimeMillis())));
            }
            if(closed||!keepRunning.getAsBoolean())break;
            try{legacyCommand("k"+targetZone);}catch(Throwable ignored){}
            long pollDeadline=System.currentTimeMillis()+Math.max(200L,waitPerAttemptMs);
            while(!closed&&keepRunning.getAsBoolean()&&System.currentTimeMillis()<pollDeadline){
                if(isDead())reviveIfDead();
                curMap=currentMapIdDirect();
                curZone=currentZoneDirect();
                if(curZone==targetZone&&(expectedMapId<0||curMap==expectedMapId))return true;
                if(expectedMapId>=0&&curMap>=0&&curMap!=expectedMapId)return false;
                Thread.sleep(Math.min(200L,Math.max(50L,pollDeadline-System.currentTimeMillis())));
            }
            curMap=currentMapIdDirect();
            curZone=currentZoneDirect();
            if(curZone==targetZone&&(expectedMapId<0||curMap==expectedMapId))return true;
            if(expectedMapId>=0&&curMap>=0&&curMap!=expectedMapId)return false;
            if(attempt<attempts){
                long betweenDelay=Math.max(retryDelayMs,Math.max(0L,zoneCooldownUntilMs-System.currentTimeMillis()));
                long betweenEnd=System.currentTimeMillis()+Math.min(betweenDelay,15_000L);
                while(!closed&&keepRunning.getAsBoolean()&&System.currentTimeMillis()<betweenEnd){
                    if(currentZoneDirect()==targetZone&&(expectedMapId<0||currentMapIdDirect()==expectedMapId))return true;
                    Thread.sleep(Math.min(200L,Math.max(50L,betweenEnd-System.currentTimeMillis())));
                }
            }
        }
        int finalMap=currentMapIdDirect();
        int finalZone=currentZoneDirect();
        return finalZone==targetZone&&(expectedMapId<0||finalMap==expectedMapId);
    }
    private boolean isPkNegativeCompleted() {
        try {
            Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
            if(me==null)return false;
            long debt=(Long)field(me,"aL","c",long.class);
            long[] experience=(long[])field(null,"bP","a",long[].class);
            int level=(Integer)field(me,"aL","n",int.class);
            if(experience!=null&&level>=0&&level<experience.length&&experience[level]>0){
                return debt>0&&debt*100/experience[level]>15;
            }
        } catch(Exception ignored){}
        return false;
    }
    public void resumeAutoTask(String command){resumeTaskCommand=command==null?"":command.strip();}
    public void resumeLocation(int mapId,int zone){resumeMapId=mapId;resumeZone=zone;}
    public int resumeMapId(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())&&cave.savedFarmMap()>0){
            return cave.savedFarmMap();
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())&&dailyQuest.savedActiveMap()>0){
            return dailyQuest.savedActiveMap();
        }
        if((resumeMapId<0||isVillage(resumeMapId)||CaveRuntime.isCaveMapId(resumeMapId))
                &&gear!=null&&gear.farmMap()>=0&&!isVillage(gear.farmMap())&&!CaveRuntime.isCaveMapId(gear.farmMap())){
            return gear.farmMap();
        }
        if(CaveRuntime.isCaveMapId(resumeMapId))return -1;
        return resumeMapId;
    }
    int preferredZoneForMap(int mapId,int fallbackZone){
        if(mapId>=0&&zoneFallbackActive&&preferredFarmMap==mapId&&preferredFarmZone>=0){
            return preferredFarmZone;
        }
        return fallbackZone;
    }
    public int resumeZone(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())&&cave.savedFarmZone()>=0){
            return cave.savedFarmZone();
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())&&dailyQuest.savedActiveZone()>=0){
            return dailyQuest.savedActiveZone();
        }
        if(zoneFallbackActive&&preferredFarmMap>=0&&preferredFarmZone>=0
                &&(resumeMapId<0||resumeMapId==preferredFarmMap)){
            return preferredFarmZone;
        }
        if(resumeZone<0&&gear!=null&&gear.farmZone()>=0){
            return gear.farmZone();
        }
        return resumeZone;
    }
    public int savedActiveMap(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())&&cave.savedFarmMap()>0){
            return cave.savedFarmMap();
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())){
            return dailyQuest.savedActiveMap();
        }
        return resumeMapId();
    }
    public int savedActiveZone(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())&&cave.savedFarmZone()>=0){
            return cave.savedFarmZone();
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())){
            return dailyQuest.savedActiveZone();
        }
        return resumeZone();
    }
    public String savedActiveCommand(){
        if(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())){
            String cCmd=cave.savedFarmCommand();
            if(cCmd!=null&&!cCmd.isEmpty())return cCmd;
        }
        if(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm())){
            return dailyQuest.savedActiveCommand();
        }
        return resumeTaskCommand();
    }
    private volatile boolean partyConfigSanitized=false;
    @SuppressWarnings("unchecked")
    public void sanitizeAutoPartyConfig(){
        try{
            Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
            String myName=me!=null?Objects.toString(field(me,"aL","a",String.class),"").trim():"";
            int role=(Integer)field(null,"A","b",int.class);
            String leaderField=(String)field(null,"A","a",String.class);
            Vector<Object> vec=(Vector<Object>)field(null,"A","a",type("cv"));
            boolean changed=false;
            if(role==0){
                if(!myName.isEmpty()&&!myName.equals(leaderField)){
                    set(null,"A","a",String.class,myName);
                    changed=true;
                }
                if(vec!=null){
                    List<String> cleaned=new ArrayList<>(5);
                    for(Object item:vec.toArray()){
                        if(!(item instanceof String s)){changed=true;continue;}
                        String trimmed=s.trim();
                        if(trimmed.isEmpty()){changed=true;continue;}
                        if(!trimmed.equals(s))changed=true;
                        if(!myName.isEmpty()&&trimmed.equalsIgnoreCase(myName)){changed=true;continue;}
                        boolean duplicate=false;
                        for(String ex:cleaned){if(ex.equalsIgnoreCase(trimmed)){duplicate=true;break;}}
                        if(duplicate||cleaned.size()>=5){changed=true;continue;}
                        cleaned.add(trimmed);
                    }
                    if(changed){
                        vec.removeAllElements();
                        for(String m:cleaned)vec.addElement(m);
                    }
                }
            } else if(role==1){
                if(leaderField!=null){
                    String trimmed=leaderField.trim();
                    String normalized=trimmed.isEmpty()?null:trimmed;
                    if(!Objects.equals(leaderField,normalized)){
                        set(null,"A","a",String.class,normalized);
                        changed=true;
                    }
                }
                if(vec!=null&&!vec.isEmpty()){
                    vec.removeAllElements();
                    changed=true;
                }
            }
            if(changed){
                try{call(null,"A","C",void.class,new Class<?>[0]);}catch(Throwable ignored){}
            }
            if(!myName.isEmpty())partyConfigSanitized=true;
        }catch(Throwable ignored){}
    }
    void reconnectAuto50(){if(auto50Reconnect==null)throw new IllegalStateException("Phiên này không hỗ trợ đăng nhập lại");auto50Reconnect.run();}
    void checkAuto50(){
        long now=System.currentTimeMillis();
        if(!partyConfigSanitized&&now-lastPartySanitizeAt>=1_000L){
            lastPartySanitizeAt=now;
            sanitizeAutoPartyConfig();
        }
        if(now-lastAutoRecoveryCheckAt>=250L){
            lastAutoRecoveryCheckAt=now;
            superviseAutoRecovery();
        }
        if(auto50!=null)auto50.checkActive();
        if(gear!=null)try{gear.checkActive();}catch(RuntimeException|Error ex){throw ex;}catch(Exception ex){throw new IllegalStateException(ex);}
        if(cave!=null){
            if(cave.shouldResumeOnReconnect()&&!cave.isRunning()){cave.resumeAfterReconnect();}
            else{cave.checkSchedule();}
            cave.checkPeriodicChestOpening();
        }
        if(dailyQuest!=null&&(cave==null||(!cave.isRunning()&&!cave.shouldResumeOnReconnect()))){
            if(dailyQuest.shouldResumeOnReconnect()&&!dailyQuest.isRunning()){dailyQuest.resumeAfterReconnect();}
            else{dailyQuest.checkSchedule();}
        }
    }
    void sendAuto50(Protocol.Packet packet){if(!closed){
        try{if(gear!=null&&!gear.allowPacket(packet))return;}catch(Exception ex){throw new IllegalStateException("Không kiểm tra được bảo vệ đồ mồi",ex);}
        if(auto50!=null)auto50.sending(packet);if(gear!=null)gear.sending(packet);outgoing.accept(packet);
    }}
    private Option option(Object command)throws Exception {return new Option((String)field(command,"bZ","a",String.class),command);}
    void menu(Object vector) {
        try {List<Option> items=new ArrayList<>();for(Object cmd:(Vector<?>)vector)items.add(option(cmd));screen=new Screen(revision.incrementAndGet(),"Menu client",List.copyOf(items),null,null,0,"");}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    void input(Object owner,String text,Object command,int type) {try {screen=new Screen(revision.incrementAndGet(),text,List.of(option(command)),null,owner,type,"");}catch(Exception e){throw new IllegalStateException(e);}}
    void dialog(String text,Object... commands) {if(gear!=null)gear.onNotice(text);if(dailyQuest!=null&&dailyQuest.isRunning())dailyQuest.onServerDialog(text,commands);if(cave!=null)cave.onServerDialog(text,commands);if(Arrays.stream(commands).allMatch(Objects::isNull)){notice(text);return;}try {List<Option> items=new ArrayList<>();for(Object c:commands)if(c!=null)items.add(option(c));screen=new Screen(revision.incrementAndGet(),text,List.copyOf(items),null,null,0,"");}catch(Exception e){throw new IllegalStateException(e);}}
    void display(Displayable form) {
        if(form instanceof Form f&&"Menu pk âm kinh nghiệm".equals(f.title)){
            enhancePkNegativeForm(f);
        }
        screen=new Screen(revision.incrementAndGet(),form.title,List.of(),form,null,0,"");
    }
    public CompletableFuture<Void> choose(long rev,int index,String input) {return submit(()->{
        Screen s=screen;if(s.revision()!=rev)throw new IllegalStateException("Menu đã thay đổi, chọn lại");
        Object previousTask=field(null,"A","a",type("c"));
        if(s.inputOwner()!=null){Object text=field(s.inputOwner(),"ch","a",type("cn"));call(text,"cn","a",void.class,new Class<?>[]{String.class},input);}
        try {
            Object menuUi = field(null, "a", "a", type("ci"));
            if (menuUi != null) {
                set(menuUi, "ci", "a", int.class, index);
            }
        } catch (Throwable ignored) {}
        Object selected=s.options().get(index).handle();
        if(selected instanceof Throwing action){action.run();captureAutoStart(previousTask,-1,null);return;}
        int code=(Integer)field(selected,"bZ","a",int.class);
        if(code==1100068){autoForm();return;}
        if(code==118||code==119){itemListForm(code==119);return;}
        call(selected,"bZ","a",void.class,new Class<?>[0]);
        captureAutoStart(previousTask,code,selected);
        if(screen.revision()==rev&&code!=88820)rootMenuNow();saveExtras();
    });}
    private static final String[] AUTO_FIELDS={"k","l","m","n","M","K","L","N","O","P","Q","R","J","I","S","F","H","B","C","D","E","G","W","X","A","Y","T","U","V"};
    private static final String[] AUTO_LABELS={"Dùng HP","Dùng MP","Dùng thức ăn","Dùng chiêu hỗ trợ","Nhặt yên","Nhặt HP, MP","Nhặt đá","Luyện đá","Nhặt trang bị","Nhặt VP nhiệm vụ","Nhặt SVC","Remap","Auto mua thức ăn","Tự sát hết MP","Auto reconnect (dùng cài đặt hồ sơ)","Chuyển map hết boss","Săn TATL","Đánh quái thường","Đánh tinh anh","Đánh thủ lĩnh","Né PK","Đánh theo nhóm","Luyện TTTT","Luyện TTTC","Auto cổ lệnh","Auto mua cổ lệnh","Dùng phân thân","Cộng tiềm năng","Cộng kỹ năng"};
    private void autoForm()throws Exception {
        Form form=new Form("Tự động — cài đặt nhân vật");
        ChoiceGroup flags=new ChoiceGroup("Tùy chọn",2);
        for(int i=0;i<AUTO_FIELDS.length;i++){if(i==14)continue;int flag=flags.append(AUTO_LABELS[i],null);flags.setSelectedIndex(flag,(Boolean)field(null,"aL",AUTO_FIELDS[i],boolean.class));}
        form.append(flags);
        String[] numeric={"ae","af","ag","aq","ar","as","at"};
        String[] labels={"HP dưới (%)","MP dưới (%)","Cấp thức ăn","Cấp HP/MP nhặt","Cấp đá nhặt","Cấp luyện đá","Cấp trang bị nhặt"};
        TextField[] inputs=new TextField[numeric.length];
        for(int i=0;i<inputs.length;i++){inputs[i]=new TextField(labels[i],String.valueOf(field(null,"aL",numeric[i],int.class)),5,2);form.append(inputs[i]);}
        ChoiceGroup caveChestFlag=new ChoiceGroup("Mở rương hang động định kỳ",2);
        int chestIdx=caveChestFlag.append("Dùng rương hang động (mở khi > 5 ô trống)",null);
        caveChestFlag.setSelectedIndex(chestIdx,periodicCaveChestEnabled);
        form.append(caveChestFlag);
        TextField caveChestInterval=new TextField("Chu kỳ mở rương hang động (phút)",String.valueOf(periodicCaveChestIntervalMinutes),5,2);
        form.append(caveChestInterval);
        form.append("Reconnect được điều khiển tại Cài đặt hồ sơ của tài khoản. Các tùy chọn còn lại chạy bằng logic client gốc.");
        Command save=new Command("Lưu",4,0),cancel=new Command("Quay lại",2,0);form.addCommand(save);form.addCommand(cancel);
        form.setCommandListener((cmd,d)->{try{
            if(cmd==save){int[] values=new int[inputs.length];for(int i=0;i<values.length;i++){values[i]=Integer.parseInt(inputs[i].value);if(values[i]<0||values[i]>10000||(i<2&&values[i]>100))throw new IllegalArgumentException("Giá trị ngoài giới hạn: "+labels[i]);}
                String rawInterval=caveChestInterval.value==null?"":caveChestInterval.value.trim();
                int intervalMinutes=rawInterval.isEmpty()?60:Integer.parseInt(rawInterval);
                if(intervalMinutes<1||intervalMinutes>1440)throw new IllegalArgumentException("Giá trị ngoài giới hạn: Chu kỳ mở rương hang động (1-1440 phút)");
                for(int i=0;i<AUTO_FIELDS.length;i++)if(i!=14)set(null,"aL",AUTO_FIELDS[i],boolean.class,flags.isSelected(i>14?i-1:i));
                for(int i=0;i<values.length;i++)set(null,"aL",numeric[i],int.class,values[i]);call(null,"x","b",void.class,new Class<?>[0]);
                boolean enablePeriodicChest=caveChestFlag.isSelected(0);
                if(enablePeriodicChest&&!periodicCaveChestEnabled)lastPeriodicCaveChestAttemptAt=0L;
                periodicCaveChestEnabled=enablePeriodicChest;
                periodicCaveChestIntervalMinutes=intervalMinutes;
                saveExtras();
                notice("Đã lưu cài đặt Tự động");}
            rootMenuNow();
        }catch(Exception e){throw new IllegalArgumentException(e.getMessage(),e);}});display(form);
    }
    private void itemListForm(boolean pickup)throws Exception {
        short[] ids=(short[])field(null,"A",pickup?"b":"a",short[].class);
        Form form=new Form(pickup?"Item Nhặt":"Item Del");
        form.append("Danh sách ID vật phẩm, cách nhau bằng dấu cách (tối đa "+ids.length+"). Để trống để xóa danh sách.");
        StringJoiner value=new StringJoiner(" ");for(short id:ids)if(id>=0)value.add(String.valueOf(id));
        TextField text=new TextField("ID vật phẩm",value.toString(),1000,0);form.append(text);
        form.append("Tra ID trong túi đồ hoặc template vật phẩm ở bảng opcode. Lưu danh sách không tự dùng hay vứt vật phẩm.");
        Command save=new Command("Lưu",4,0),cancel=new Command("Quay lại",2,0);form.addCommand(save);form.addCommand(cancel);
        form.setCommandListener((cmd,d)->{try{if(cmd==save){LinkedHashSet<Short> values=new LinkedHashSet<>();if(!text.value.isBlank())for(String v:text.value.trim().split("[ ,;]+")){short id=Short.parseShort(v);if(id<0)throw new IllegalArgumentException("ID không âm");values.add(id);}if(values.size()>ids.length)throw new IllegalArgumentException("Danh sách quá dài");Arrays.fill(ids,(short)-1);int i=0;for(short id:values)ids[i++]=id;call(null,"x","b",void.class,new Class<?>[0]);notice("Đã lưu "+form.title);}rootMenuNow();}catch(Exception e){throw new IllegalArgumentException(e.getMessage(),e);}});display(form);
    }
    public CompletableFuture<Void> command(String text) {return submit(()->{
        if(!ready)throw new IllegalStateException("Logic chưa sẵn sàng");
        if(text.isBlank()||text.length()>250)throw new IllegalArgumentException("Lệnh trống hoặc quá dài");
        String command=text.trim().toLowerCase(Locale.ROOT);
        if (command.startsWith("gm ") && command.length() > 3) {
            command = "gm" + command.substring(3).trim();
        } else if (command.startsWith("k ") && command.length() > 2) {
            command = "k" + command.substring(2).trim();
        } else if (command.startsWith("nm ") && command.length() > 3) {
            command = "nm" + command.substring(3).trim();
        }
        if(command.startsWith("pkam")){
            String[] parts=command.split("\\s+",2);
            if(parts.length==1){togglePkNegative();return;}
            String sub=parts[1].strip();
            if(sub.equals("on")){setPkNegative(true);return;}
            if(sub.equals("off")){setAutoPkAmLevel(0);setPkNegative(false);return;}
            String[] toks=sub.split("\\s+");
            if(toks.length>=2&&(toks[0].equals("hunt")||toks[0].equals("map"))){
                try{
                    int mapId=Integer.parseInt(toks[1]);
                    int zone=toks.length>=3?Integer.parseInt(toks[2]):pkAttackZone;
                    setPkAttackLocation(mapId,zone);
                    return;
                }catch(NumberFormatException ignored){}
            }
            if(toks.length==2&&(toks[0].equals("zone")||toks[0].equals("khu"))){
                try{
                    int zone=Integer.parseInt(toks[1]);
                    setPkAttackLocation(pkAttackMapId,zone);
                    return;
                }catch(NumberFormatException ignored){}
            }
            try{
                int level=Integer.parseInt(sub);
                setAutoPkAmLevel(level);
                return;
            }catch(NumberFormatException ignored){}
        }
        if(command.startsWith("nvhn")){
            String[] parts=command.split("\\s+",2);
            if(parts.length==1){
                if(dailyQuest!=null)dailyQuest.settingsForm();
                return;
            }
            String sub=parts[1].strip();
            if(sub.equals("start")||sub.equals("run")){if(dailyQuest!=null)dailyQuest.start();return;}
            if(sub.equals("stop")){if(dailyQuest!=null)dailyQuest.stopByUser();return;}
            if(sub.equals("on")){if(dailyQuest!=null)dailyQuest.setEnabled(true);return;}
            if(sub.equals("off")){if(dailyQuest!=null)dailyQuest.setEnabled(false);return;}
            if(sub.startsWith("time ")){if(dailyQuest!=null)dailyQuest.setScheduleTimes(sub.substring(5).strip());return;}
            if(sub.equals("menu")){if(dailyQuest!=null)dailyQuest.settingsForm();return;}
        }
        if(command.startsWith("cave")||command.startsWith("hd")){
            String[] parts=command.split("\\s+",2);
            if(parts.length==1){
                if(cave!=null)cave.settingsForm();
                return;
            }
            String sub=parts[1].strip();
            if(sub.equals("start")||sub.equals("run")){if(cave!=null)cave.start();return;}
            if(sub.equals("stop")){if(cave!=null)cave.stopByUser();return;}
            if(sub.equals("on")){if(cave!=null)cave.setEnabled(true);return;}
            if(sub.equals("off")){if(cave!=null)cave.setEnabled(false);return;}
            if(sub.startsWith("time ")){if(cave!=null)cave.setScheduleTimes(sub.substring(5).strip());return;}
            if(sub.equals("menu")){if(cave!=null)cave.settingsForm();return;}
            if(sub.equals("leader")||sub.equals("lead")){if(cave!=null)cave.setLeader(true);return;}
            if(sub.equals("member")||sub.equals("mem")){if(cave!=null)cave.setLeader(false);return;}
            if(sub.equals("claim")||sub.equals("nhanthuong")){
                if(cave!=null){
                    startGroupThread("manual-claim-chest",()->{
                        try {
                            notice("[HANG ĐỘNG] Bắt đầu nhận thưởng tại NPC Kanata...");
                            cave.talkKanataClaimChest(true);
                        }catch(Throwable t){
                            notice("[HANG ĐỘNG] Lỗi nhận thưởng: "+t.getMessage());
                        }
                    });
                    return;
                }
            }
            if(sub.equals("moruong")||sub.equals("usechest")||sub.equals("openchest")){
                if(cave!=null){
                    startGroupThread("manual-open-chest",()->{
                        try {
                            cave.autoUseCaveChests();
                        }catch(Throwable t){
                            notice("[HANG ĐỘNG] Lỗi mở rương: "+t.getMessage());
                        }
                    });
                    return;
                }
            }
        }
        if(command.equals("nhanthuong")||command.equals("claimchest")||command.equals("nhanthuonghd")){
            if(cave!=null){
                startGroupThread("manual-claim-chest",()->{
                    try {
                        notice("[HANG ĐỘNG] Bắt đầu nhận thưởng tại NPC Kanata...");
                        cave.talkKanataClaimChest(true);
                    }catch(Throwable t){
                        notice("[HANG ĐỘNG] Lỗi nhận thưởng: "+t.getMessage());
                    }
                });
                return;
            } else {
                notice("[HANG ĐỘNG] Cave module chưa khởi tạo!");
                return;
            }
        }
        if(command.equals("moruong")||command.equals("usechest")||command.equals("openchest")){
            if(cave!=null){
                startGroupThread("manual-open-chest",()->{
                    try {
                        cave.autoUseCaveChests();
                    }catch(Throwable t){
                        notice("[HANG ĐỘNG] Lỗi mở rương: "+t.getMessage());
                    }
                });
                return;
            } else {
                notice("[HANG ĐỘNG] Cave module chưa khởi tạo!");
                return;
            }
        }
        if(command.equals("dapdo")){gear.settings();return;}
        if(command.equals("giaodich")||command.equals("gd")){trade.settings();return;}
        if(command.equals("giaodich on")||command.equals("gd on")){trade.configure(true);return;}
        if(command.equals("giaodich off")||command.equals("gd off")){trade.configure(false);return;}
        if(command.equals("chodo")){trade.startManualChodoTest(false);return;}
        if(command.equals("chodo any")){trade.startManualChodoTest(true);return;}
        if(command.equals("chodo off")||command.equals("chodo stop")){trade.stopManualChodoTest();return;}
        if(command.equals("nhando")){trade.enableChodoReceiveTest(false);return;}
        if(command.equals("nhando any")){trade.enableChodoReceiveTest(true);return;}
        if(command.equals("nhando off")||command.equals("nhando stop")){trade.stopManualChodoTest();return;}
        if(command.equals("as50")){
            boolean wasRunning=auto50Running();
            auto50().toggle();
            if(!wasRunning&&auto50Running()){
                resumeTaskCommand="";resumePkNegative=false;
                resumeMapId=-1;resumeZone=-1;
            } else if(wasRunning&&!auto50Running()&&field(null,"A","a",type("c"))==null){
                resumeMapId=-1;resumeZone=-1;
            }
            return;
        }
        if(command.equals("auto50")||command.equals("cd50")){auto50().settings();return;}
        if(command.equals("auto50 on")){
            auto50().start();
            resumeTaskCommand="";resumePkNegative=false;
            resumeMapId=-1;resumeZone=-1;
            return;
        }
        if(command.equals("auto50 off")){if(auto50!=null)auto50.stop();if(field(null,"A","a",type("c"))==null){resumeMapId=-1;resumeZone=-1;}return;}
        if(command.equals("p")&&gear!=null)gear.cancelReturn();
        String commandText=normalizeLegacyCommand(text);
        boolean specialActive=(dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm()))
            ||(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect()));
        int explicitTravelTarget=parseExplicitGoMapTarget(commandText);
        if(explicitTravelTarget>=0){
            cancelActiveGoMap(true);
            if(!specialActive){
                try{
                    Object task=farmingTask();
                    if(task!=null){
                        int taskMap=(Integer)field(task,"c","a",int.class);
                        if(taskMap>=0&&taskMap!=explicitTravelTarget){
                            try{call(null,"A","f",boolean.class,new Class<?>[]{String.class},"p");}catch(Throwable ignored){}
                            try{set(null,"A","a",type("c"),null);}catch(Throwable ignored){}
                            try{set(null,"s","b",type("c"),null);}catch(Throwable ignored){}
                            resumeTaskCommand="";resumePkNegative=false;
                            resumeMapId=-1;resumeZone=-1;
                            preferredFarmMap=-1;preferredFarmZone=-1;
                            zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
                        }
                    }
                }catch(Exception ignored){}
            }
        }
        Object previous=field(null,"A","a",type("c"));
        boolean handled=invokeLegacyAutoCommand(commandText,-1,-1,false);
        if(!handled)throw new IllegalArgumentException("Client gốc không nhận lệnh này");
        int manualZone=parseZoneCommand(commandText);
        if(manualZone>=0){
            if(resumeMapId>=0)resumeZone=manualZone;
            if(preferredFarmMap>=0)preferredFarmZone=manualZone;
            zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
        }
        Object current=field(null,"A","a",type("c"));
        if(current==null){
            if(!specialActive&&(gear==null||!gear.isPausingAuto())){
                resumeTaskCommand="";resumePkNegative=false;
                if(!auto50Running()){
                    resumeMapId=-1;resumeZone=-1;
                    preferredFarmMap=-1;preferredFarmZone=-1;
                    zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
                }
            }
        } else if(!specialActive&&(current!=previous||resumeTaskCommand.isEmpty())){
            resumeTaskCommand=commandText;
            resumeMapId=-1;resumeZone=-1;
            preferredFarmMap=-1;preferredFarmZone=-1;
            zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
            captureAutoLocation();
        }
        if(command.equals("t")||command.startsWith("t ")||command.equals("sn"))sanitizeAutoPartyConfig();
        notice("Đã xử lý lệnh: "+text);saveExtras();
    });}
    private void captureAutoStart(Object previousTask,int menuCode,Object selected)throws Exception{
        if((dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm()))
            ||(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())))return;
        Object current=field(null,"A","a",type("c"));
        if(current!=null&&current!=previousTask){
            String command=menuAutoCommand(menuCode,selected,current);
            if(command!=null)resumeTaskCommand=command;
            else if(type("w").isInstance(current))resumeTaskCommand="ak";
            resumeMapId=-1;resumeZone=-1;
            preferredFarmMap=-1;preferredFarmZone=-1;
            zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
            captureAutoLocation();
        }
        else if(current==null&&!auto50Running()&&(gear==null||!gear.isPausingAuto())){
            resumeTaskCommand="";resumePkNegative=false;resumeMapId=-1;resumeZone=-1;
            preferredFarmMap=-1;preferredFarmZone=-1;zoneFallbackActive=false;remapCyclePendingZoneRetry=false;resetNativeZoneRetryState();
        }
    }
    private String menuAutoCommand(int menuCode,Object selected,Object current)throws Exception{
        if(menuCode==107)return "ts";
        if(menuCode!=108)return null;
        if(current!=null&&type("v").isInstance(current)){
            try{
                int monsterId=(Integer)field(current,"v","f",int.class);
                if(monsterId>=0)return "tsx "+monsterId;
            }catch(Throwable ignored){}
        }
        Object target=field(selected,"bZ","a",Object.class);
        try{
            int monsterId=((Number)field(target,"bq","a",short.class)).intValue();
            if(monsterId>=0)return "tsx "+monsterId;
        }catch(Throwable ignored){}
        Object monsters=field(null,"cd_0","a",type("[Lbq;"));
        int count=Array.getLength(monsters);
        for(int i=0;i<count;i++)if(Array.get(monsters,i)==target)return "tsx "+i;
        return null;
    }
    private void captureAutoLocation(){
        if((dailyQuest!=null&&(dailyQuest.isInProgress()||dailyQuest.pendingReturnToFarm()))
            ||(cave!=null&&(cave.isRunning()||cave.shouldResumeOnReconnect())))return;
        if(auto50Running()||resumeAuto50){
            resumeMapId=-1;resumeZone=-1;
            return;
        }
        LiveStats current=liveStatsLite();
        int curMap=current!=null?current.mapId():-1;
        int curZone=current!=null?current.zone():-1;
        boolean curIsNonFarm=isVillage(curMap)||CaveRuntime.isCaveMapId(curMap);
        try{
            Object task=farmingTask();
            if(task!=null){
                int map=(Integer)field(task,"c","a",int.class),zone=(Integer)field(task,"c","b",int.class);
                if(zoneFallbackActive&&preferredFarmMap>=0&&map==preferredFarmMap&&preferredFarmZone>=0){
                    resumeMapId=preferredFarmMap;resumeZone=preferredFarmZone;
                    return;
                }
                if(map>=0&&zone>=0&&!isVillage(map)&&!CaveRuntime.isCaveMapId(map)){
                    resumeMapId=map;resumeZone=zone;
                    preferredFarmMap=map;preferredFarmZone=zone;
                } else if(resumeMapId>=0&&!isVillage(resumeMapId)&&!CaveRuntime.isCaveMapId(resumeMapId)){
                    set(task,"c","a",int.class,resumeMapId);
                    if(resumeZone>=0)set(task,"c","b",int.class,resumeZone);
                } else if(map>=0&&zone>=0&&!CaveRuntime.isCaveMapId(map)){
                    resumeMapId=map;resumeZone=zone;
                } else if(curMap>=0&&curZone>=0&&!curIsNonFarm){
                    resumeMapId=curMap;resumeZone=curZone;
                    preferredFarmMap=curMap;preferredFarmZone=curZone;
                    set(task,"c","a",int.class,curMap);
                    set(task,"c","b",int.class,curZone);
                } else if(curMap>=0&&curZone>=0&&!CaveRuntime.isCaveMapId(curMap)){
                    resumeMapId=curMap;resumeZone=curZone;
                }
                return;
            }
        }catch(Exception ignored){}
        if(curMap>=0&&curZone>=0&&!CaveRuntime.isCaveMapId(curMap)&&(!curIsNonFarm||resumeMapId<0)){
            resumeMapId=curMap;resumeZone=curZone;
            if(!curIsNonFarm){preferredFarmMap=curMap;preferredFarmZone=curZone;}
        }
    }
    public CompletableFuture<Void> formAction(long rev, Displayable form, Command command, Runnable edit) {
        return submit(()->{
            if(screen.revision()!=rev||screen.form()!=form)throw new IllegalStateException("Form đã thay đổi");
            edit.run();
            if(form instanceof Form f&&"Menu pk âm kinh nghiệm".equals(f.title)){
                syncPkNegativeForm(f);
            }
            form.listener.commandAction(command,form);
            if(form instanceof Form f&&"Menu pk âm kinh nghiệm".equals(f.title)){
                postSavePkNegativeForm();
            } else if(form instanceof Form f&&"Auto nhóm".equals(f.title)){
                sanitizeAutoPartyConfig();
            }
            if(screen.revision()==rev)display(form);
        });
    }
    private void enhancePkNegativeForm(Form f){
        boolean hasAutoLevel=false,hasAttackMap=false,hasAttackZone=false;
        for(Object item:f.items){
            if(item instanceof TextField tf&&tf.label!=null){
                if(tf.label.contains("Cấp tự động"))hasAutoLevel=true;
                else if(tf.label.contains("ID map đánh tăng hiếu chiến"))hasAttackMap=true;
                else if(tf.label.contains("Khu đánh tăng hiếu chiến"))hasAttackZone=true;
            }
        }
        if(!hasAutoLevel)f.append(new TextField("Cấp tự động bật PK âm (0 = tắt)",String.valueOf(autoPkAmLevel),5,2));
        if(!hasAttackMap)f.append(new TextField("ID map đánh tăng hiếu chiến (-1 = map PK)",String.valueOf(pkAttackMapId),6,2));
        if(!hasAttackZone)f.append(new TextField("Khu đánh tăng hiếu chiến (-1 = Khu chờ pk)",String.valueOf(pkAttackZone),5,2));
    }
    private void syncPkNegativeForm(Form f){
        boolean changed=false;
        for(Object item:f.items){
            if(!(item instanceof TextField tf)||tf.label==null)continue;
            try{
                String v=tf.getString().trim();
                if(tf.label.contains("Cấp tự động")){
                    int target=v.isEmpty()?0:Integer.parseInt(v);
                    if(target>=0&&target<=130){
                        autoPkAmLevel=target;
                        changed=true;
                    }
                } else if(tf.label.contains("ID map đánh tăng hiếu chiến")){
                    int target=v.isEmpty()?-1:Integer.parseInt(v);
                    if(target<0)target=-1;
                    if(target>=-1&&target<=9999){
                        pkAttackMapId=target;
                        changed=true;
                    }
                } else if(tf.label.contains("Khu đánh tăng hiếu chiến")){
                    int target=v.isEmpty()?-1:Integer.parseInt(v);
                    if(target<0)target=-1;
                    if(target>=-1&&target<=999){
                        pkAttackZone=target;
                        changed=true;
                    }
                }
            }catch(Throwable ignored){}
        }
        if(changed){
            try{saveExtras();}catch(Throwable ignored){}
        }
    }
    private void postSavePkNegativeForm(){
        if(pkAttackMapId>=0||pkAttackZone>=0){
            String mapDesc=pkAttackMapId>=0?("Map "+pkAttackMapId):"Theo map PK";
            String zoneDesc=pkAttackZone>=0?("Khu "+pkAttackZone):"Theo Khu chờ pk";
            notice("PK âm: Đi đánh tăng hiếu chiến tại "+mapDesc+", "+zoneDesc+" (tìm người <= cấp mình - 20)");
        }
        if(autoPkAmLevel>0){
            try{
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me!=null){
                    int level=(Integer)field(me,"aL","n",int.class);
                    if(level<autoPkAmLevel){
                        set(null,"A","k",boolean.class,false);
                        try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",-1);}
                        catch(Throwable ignored){}
                        notice("PK âm: Cài đặt tự động bật khi đạt cấp "+autoPkAmLevel+". Hiện tại cấp "+level+" -> Tắt PK âm để up cấp.");
                    } else {
                        set(null,"A","k",boolean.class,true);
                        try{call(null,"bG","a",void.class,new Class<?>[]{String.class,int.class},"Phongpkam",1);}
                        catch(Throwable ignored){}
                        notice("PK âm: Nhân vật hiện tại cấp "+level+" (>= "+autoPkAmLevel+") -> Đã bật PK âm giữ cấp!");
                    }
                }
            }catch(Throwable ignored){}
        }
    }
    public CompletableFuture<Void> itemChanged(long rev,Form form,Item item,Runnable edit) {
        return submit(()->{if(screen.revision()!=rev||screen.form()!=form)throw new IllegalStateException("Form đã thay đổi");edit.run();if(form.itemListener!=null){form.itemListener.itemStateChanged(item);display(form);}});
    }
    private void drainVisualQueuesIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastVisualDrainAt < 500L) return;
        lastVisualDrainAt = now;
        drainVisualQueues();
    }
    private void drainVisualQueues() {
        for (Field f : VISUAL_QUEUE_FIELDS) {
            if (f == null) continue;
            try {
                if (f.get(state) instanceof Vector<?> vec) {
                    if (!vec.isEmpty()) vec.removeAllElements();
                    if (vec.capacity() > 64) vec.trimToSize();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static final String[][] DATA_TEMPLATE_FIELDS = {
        {"bP","a","B"},
        {"bP","a","[[B"}, {"bP","b","[[B"}, {"bP","a","[J"},
        {"bP","a","[I"}, {"bP","b","[I"}, {"bP","c","[I"}, {"bP","d","[I"}, {"bP","e","[I"},
        {"bP","f","[I"}, {"bP","g","[I"}, {"bP","h","[I"}, {"bP","i","[I"}, {"bP","j","[I"},
        {"am","a","[Lbo;"}, {"bP","a","[LaF;"}, {"bP","a","[Lap;"}, {"bP","a","[Lai;"}, {"bP","a","[Lay;"}
    };
    private static final String[][] MAP_TEMPLATE_FIELDS = {
        {"bP","b","B"}, {"cG","a","[Ljava/lang/String;"}, {"cE","a","[Lbe;"}, {"cD","a","[Lbq;"}
    };
    private static final String[][] SKILL_TEMPLATE_FIELDS = {
        {"bP","c","B"}, {"bP","a","[Lbr;"}, {"bP","a","[Lbd;"}, {"bk","a","Lcy;"}
    };
    private static final String[][] ITEM_TEMPLATE_FIELDS = {
        {"bP","d","B"}, {"bP","a","[Lbp;"}, {"aW","a","Lcy;"}
    };

    private static String[][] templateSpec(int sub) {
        return switch (sub) {
            case -122 -> DATA_TEMPLATE_FIELDS;
            case -121 -> MAP_TEMPLATE_FIELDS;
            case -120 -> SKILL_TEMPLATE_FIELDS;
            case -119 -> ITEM_TEMPLATE_FIELDS;
            default -> null;
        };
    }

    private static TemplateKey templateKey(int sub, byte[] pktBytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(pktBytes);
            return new TemplateKey(sub, pktBytes.length, HexFormat.of().formatHex(digest));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean applyCachedTemplate(int sub, TemplateKey key) {
        String[][] spec = templateSpec(sub);
        if (spec == null || key == null) return false;
        CachedTemplate cached = TEMPLATE_CACHE.get(key);
        if (cached == null) return false;
        Map<String,Object> values = cached.fields();
        for (String[] def : spec) {
            Field f = STATE_FIELDS.get(def[0] + '#' + def[1] + '#' + fdToJavaName(def[2]));
            Object val = values.get(def[0] + '#' + def[1] + '#' + def[2]);
            if (f != null && val != null) {
                if (sub == -122 && "bP".equals(def[0]) && "a".equals(def[1]) && ("[Lap;".equals(def[2]) || "[Lai;".equals(def[2]) || "[Lay;".equals(def[2]))) {
                    ensureClassInit("bP");
                } else {
                    ensureClassInit(def[0]);
                }
                try { f.set(state, val); } catch (IllegalAccessException ignored) {}
            }
        }
        if (!cached.records().isEmpty()) {
            records.putAll(cached.records());
        }
        return true;
    }

    private void cacheParsedTemplates(int sub, TemplateKey key) {
        String[][] spec = templateSpec(sub);
        if (spec == null || key == null) return;
        Map<String,Object> snapshot = new HashMap<>(spec.length * 2);
        for (String[] def : spec) {
            Field f = STATE_FIELDS.get(def[0] + '#' + def[1] + '#' + fdToJavaName(def[2]));
            if (f != null) {
                try {
                    Object val = f.get(state);
                    if (val != null) snapshot.put(def[0] + '#' + def[1] + '#' + def[2], val);
                } catch (IllegalAccessException ignored) {}
            }
        }
        Map<String,byte[]> recSnapshot = Collections.emptyMap();
        if (sub == -122) {
            Map<String,byte[]> recs = new HashMap<>(DATA_TEMPLATE_RECORDS.length * 2);
            for (String recName : DATA_TEMPLATE_RECORDS) {
                byte[] bytes = records.get(recName);
                if (bytes != null) recs.put(recName, bytes);
            }
            if (!recs.isEmpty()) recSnapshot = Collections.unmodifiableMap(recs);
        }
        if (!snapshot.isEmpty() || !recSnapshot.isEmpty()) {
            TEMPLATE_CACHE.put(key, new CachedTemplate(Collections.unmodifiableMap(snapshot), recSnapshot));
        }
    }

    private void finalizeCachedTemplatesIfReady() throws Exception {
        byte e = (Byte) field(null, "bP", "e", byte.class);
        byte a = (Byte) field(null, "bP", "a", byte.class);
        byte f = (Byte) field(null, "bP", "f", byte.class);
        byte b = (Byte) field(null, "bP", "b", byte.class);
        byte g = (Byte) field(null, "bP", "g", byte.class);
        byte c = (Byte) field(null, "bP", "c", byte.class);
        byte h = (Byte) field(null, "bP", "h", byte.class);
        byte d = (Byte) field(null, "bP", "d", byte.class);
        if (e == a && f == b && g == c && h == d) {
            call(null, "bP", "a", type("bP"), new Class<?>[0]);
            if (field(null, "bP", "a", type("[Lap;")) == null && records.containsKey("vjnj_effect")) {
                call(null, "bP", "i", void.class, new Class<?>[0]);
            }
            if (field(null, "bP", "a", type("[Lai;")) == null && records.containsKey("vjnj_arrow")) {
                call(null, "bP", "j", void.class, new Class<?>[0]);
            }
            if (field(null, "bP", "a", type("[Lay;")) == null && records.containsKey("vjnj_skill")
                    && field(null, "bP", "a", type("[Lbd;")) != null) {
                call(null, "bP", "k", void.class, new Class<?>[0]);
            }
        }
    }

    public void receive(Protocol.Packet packet) {
        if(closed)return;
        if(pendingBytes.addAndGet(packet.size())>16*1024*1024){pendingBytes.addAndGet(-packet.size());fatal.accept("Dữ liệu chờ xử lý vượt 16 MB");return;}
        try { receiver.execute(()->{
            try {
                if(closed)return;
                if(trade!=null&&!trade.beforeReceive(packet))return;
                if(gear!=null&&!gear.beforeReceive(packet))return;
                if(dailyQuest!=null&&!dailyQuest.beforeReceive(packet))return;
                if(cave!=null&&!cave.beforeReceive(packet))return;
                Protocol.Packet pkt=gear!=null?gear.normalizeIncoming(packet):packet;
                byte[] raw=pkt.bytes();
                int sub = (pkt.command()==-28 && raw.length>0) ? raw[0] : 256;
                TemplateKey tplKey = (sub==-122||sub==-121||sub==-120||sub==-119) ? templateKey(sub, raw) : null;
                boolean templateReused = tplKey != null && applyCachedTemplate(sub, tplKey);
                if (!templateReused) {
                    Object msg=type("by").getConstructor(byte.class,byte[].class).newInstance((byte)pkt.command(),raw);
                    call(controller,"bH","a",void.class,new Class<?>[]{type("by")},msg);
                    if (tplKey != null) {
                        cacheParsedTemplates(sub, tplKey);
                    }
                } else {
                    finalizeCachedTemplatesIfReady();
                }
                drainVisualQueuesIfDue();
                if(auto50!=null)auto50.received(pkt);
                if(gear!=null)gear.received(pkt);
                if(trade!=null)trade.received(pkt);
                if(dailyQuest!=null)dailyQuest.received(pkt);
                if(cave!=null)cave.received(pkt);
                if(System.currentTimeMillis()-stateAt>1000 || (packet.command()==-30&&packet.sub()==-127))refreshState();
            }catch(Bridge.EngineClosed ignored){if(!closed)fatal.accept("Logic phiên bị đóng bất ngờ");}
            catch(Exception|LinkageError e){if(!closed)fatal.accept("Logic không đọc được opcode "+packet.command()+"/"+packet.sub()+" ("+e.getClass().getSimpleName()+")");}
            finally{pendingBytes.addAndGet(-packet.size());}
        }); }catch(RejectedExecutionException e){pendingBytes.addAndGet(-packet.size());if(!closed)fatal.accept("Hàng đợi nhận của logic client đầy");}
    }
    private void scheduleNextWorldTick(long delayMs) {
        if (closed || !ticking) return;
        long minDelay = activeGoMapThread != null ? 45L : 80L;
        worldTickFuture = WORLD_TICK_SCHEDULER.schedule(this::runWorldTick, Math.max(minDelay, Math.min(250L, delayMs)), TimeUnit.MILLISECONDS);
    }
    private void runWorldTick() {
        if (closed || !ticking) return;
        inFlightTasks.incrementAndGet();
        LegacyEngine prev = Bridge.bind(this);
        try {
            if (closed || !ticking) return;
            checkAuto50();
            drainVisualQueuesIfDue();
            long nextDelay = (Long) worldTickMethod.invoke(canvasInstance);
            if (nextDelay >= 0 && !closed && ticking) {
                scheduleNextWorldTick(nextDelay);
            }
        } catch (Bridge.EngineClosed ignored) {
        } catch (Throwable error) {
            Throwable cause = error instanceof InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : error;
            if (!closed && !(cause instanceof Bridge.EngineClosed)) {
                onLegacyUncaught(cause);
                scheduleNextWorldTick(250L);
            }
        } finally {
            Bridge.unbind(prev);
            inFlightTasks.decrementAndGet();
        }
    }
    private void runWatchTick() {
        if (closed || !ticking) return;
        inFlightTasks.incrementAndGet();
        LegacyEngine prev = Bridge.bind(this);
        try {
            if (closed || !ticking) return;
            boolean keep = (Boolean) watchTickMethod.invoke(null);
            if (!keep) {
                ScheduledFuture<?> wf = watchTickFuture;
                if (wf != null) wf.cancel(false);
            }
        } catch (Bridge.EngineClosed ignored) {
        } catch (Throwable error) {
            Throwable cause = error instanceof InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : error;
            if (!closed && !(cause instanceof Bridge.EngineClosed)) onLegacyUncaught(cause);
        } finally {
            Bridge.unbind(prev);
            inFlightTasks.decrementAndGet();
        }
    }
    public void online(){
        if(closed)return;
        try{receiver.execute(()->submit(()->{
        if(ticking)return;ticking=true;
        sanitizeAutoPartyConfig();
        call(null,"A","pbeWatchInit",void.class,new Class<?>[0]);
        set(null,"a","k",boolean.class,true);
        Object conn=call(null,"bD","a",type("bD"),new Class<?>[0]);set(conn,"bD","a",boolean.class,true);
        Object canvas=field(null,"a","a",type("a"));
        canvasInstance=canvas;
        worldTickMethod=cachedMethod("a","pbeTick",long.class);
        watchTickMethod=cachedMethod("A","pbeWatchTick",boolean.class);
        scheduleNextWorldTick(50L);
        watchTickFuture=WORLD_TICK_SCHEDULER.scheduleWithFixedDelay(this::runWatchTick,2000L,2000L,TimeUnit.MILLISECONDS);
        if((dailyQuest!=null&&dailyQuest.shouldResumeOnReconnect())||(cave!=null&&cave.shouldResumeOnReconnect())){
            resumePkNegative=false;
            try{set(null,"A","a",type("c"),null);}catch(Throwable ignored){}
            try{set(null,"s","b",type("c"),null);}catch(Throwable ignored){}
            try{set(null,"cG","c",boolean.class,false);}catch(Throwable ignored){}
        }
        if(trade!=null)trade.onOnline();
        if(resumeAuto50||!resumeTaskCommand.isEmpty()||(cave!=null&&cave.shouldResumeOnReconnect())||(dailyQuest!=null&&dailyQuest.shouldResumeOnReconnect()))resumeAutomation();
        }));}catch(RejectedExecutionException e){if(!closed)fatal.accept("Không khởi động được logic phiên");}
    }
    private void resumeAutomation(){
        resuming=true;
        resumeComplete=false;
        if(gear!=null)gear.resetKojinBlocked();
        Thread thread=newThread("pbe-auto-resume",()->{
            try{
                if(cave!=null&&cave.shouldResumeOnReconnect()){
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                    while(!closed&&System.nanoTime()<deadline){
                        LiveStats cur=liveStatsLite();
                        if(cur!=null&&cur.mapId()>=0)break;
                        Thread.sleep(250);
                    }
                    reviveIfDead();
                    cave.resumeAfterReconnect();
                    resumeComplete=true;
                    return;
                }
                if(dailyQuest!=null&&dailyQuest.shouldResumeOnReconnect()){
                    resumePkNegative=false;
                    dailyQuest.forceStopAllAutoTasks();
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                    while(!closed&&System.nanoTime()<deadline){
                        LiveStats cur=liveStatsLite();
                        if(cur!=null&&cur.mapId()>=0)break;
                        Thread.sleep(250);
                    }
                    dailyQuest.forceStopAllAutoTasks();
                    reviveIfDead();
                    dailyQuest.resumeAfterReconnect();
                    resumeComplete=true;
                    return;
                }
                if(resumeAuto50){
                    reviveIfDead();
                    if(gear!=null&&gear.isPausingAuto()){
                        notice("Đang tạm hoãn bật lại Auto50 để hoàn tất xử lý trang bị tại làng...");
                        resumeComplete=true;
                        return;
                    }
                    submit(()->{
                        auto50().start();
                        resumeAuto50=false;
                        resumeComplete=true;
                    }).get(10,TimeUnit.SECONDS);
                    return;
                }
                if(gear!=null&&gear.isPausingAuto()){
                    notice("Đang tạm hoãn bật lại tác vụ auto để hoàn tất xử lý trang bị tại làng...");
                    resumeComplete=true;
                    return;
                }
                final int targetMap = resumeMapId;
                final int targetZone = resumeZone;
                int chosenZone = targetZone;
                if(targetMap>=0&&targetZone>=0){
                    LiveStats current=null;
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                    while(!closed&&System.nanoTime()<deadline){
                        current=liveStatsLite();
                        if(current!=null&&current.mapId()>=0)break;
                        Thread.sleep(250);
                    }
                    if(current==null||current.mapId()<0){notice("Chưa khôi phục auto: không đọc được vị trí nhân vật sau đăng nhập lại");return;}
                    reviveIfDead();
                    current=liveStatsLite();
                    if(current!=null&&current.mapId()!=targetMap){
                        notice("Đang trở lại map "+targetMap+", khu "+targetZone+" trước khi bật auto");
                        if(!legacyCommand("gm"+targetMap)){
                            notice("Client không nhận lệnh chuyển map gm; tiếp tục chuyển bằng tác vụ auto");
                        } else {
                            waitForLocation(targetMap,-1);
                        }
                    }
                    current=liveStatsLite();
                    if(current!=null&&current.mapId()==targetMap&&current.zone()!=targetZone){
                        notice("Đang trở lại khu "+targetZone+" trước khi bật auto");
                        if(!switchZoneWithRetry(targetMap,targetZone,3,zoneSwitchWaitMs,zoneSwitchRetryDelayMs,()->!closed)){
                            int curZone=currentZoneDirect();
                            int curMap=currentMapIdDirect();
                            if(curZone>=0&&(curMap<0||curMap==targetMap)){
                                chosenZone=curZone;
                                notice("Chuyển khu thất bại sang khu "+targetZone+" sau 3 lần thử -> giữ khu hiện tại "+chosenZone+" (task.b="+chosenZone+") để auto");
                            }
                        }
                    }
                }
                final int effectiveZone = chosenZone;
                submit(()->{
                    if(!resumeTaskCommand.isEmpty()){
                        String command=normalizeLegacyCommand(resumeTaskCommand);
                        if("auto50 on".equalsIgnoreCase(command)||"auto50".equalsIgnoreCase(command)||"as50".equalsIgnoreCase(command)){
                            auto50().start();
                            return;
                        }
                        if(targetMap>=0&&targetZone>=0){
                            preferredFarmMap=targetMap;
                            preferredFarmZone=targetZone;
                        }
                        boolean fallbackApplied=targetZone>=0&&effectiveZone>=0&&effectiveZone!=targetZone;
                        boolean handled=invokeLegacyAutoCommand(command,targetMap,effectiveZone,fallbackApplied);
                        if(!handled){notice("Không khôi phục được tác vụ auto đã lưu: "+command);return;}
                        if(resumePkNegative){
                            if(isPkNegativeCompleted()){
                                resumePkNegative=false;
                                notice("PK âm đã đạt mức yêu cầu (>15% kinh nghiệm âm); tiếp tục tàn sát");
                            } else {
                                Object curTask=field(null,"A","a",type("c"));
                                if(curTask!=null&&!type("s").isInstance(curTask)){
                                    if(targetMap>=0&&effectiveZone>=0){
                                        set(curTask,"c","a",int.class,targetMap);
                                        set(curTask,"c","b",int.class,effectiveZone);
                                    }
                                    Object pk=type("s").getConstructor().newInstance();
                                    set(null,"s","b",type("c"),curTask);
                                    call(pk,"s","n",void.class,new Class<?>[0]);
                                    call(null,"A","a",void.class,new Class<?>[]{type("c")},pk);
                                }
                                resumePkNegative=false;
                            }
                        }
                    }
                    resumeComplete=true;
                }).get(10,TimeUnit.SECONDS);
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(Exception e){if(!closed)notice("Không khôi phục được auto sau khi đăng nhập lại: "+Objects.toString(e.getMessage(),e.getClass().getSimpleName()));}
            finally{resuming=false;}
        });
        thread.start();
    }
    static String normalizeLegacyCommand(String cmd) {
        if (cmd == null) return "";
        String s = cmd.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        for (String prefix : COMPACT_PREFIXES) {
            if (lower.startsWith(prefix) && s.length() > prefix.length()
                    && Character.isWhitespace(s.charAt(prefix.length()))) {
                String arg = s.substring(prefix.length()).trim();
                if (!arg.isEmpty()) {
                    boolean numeric = prefix.startsWith("ts") || prefix.equals("kts");
                    if (!numeric || isAsciiDigits(arg)) {
                        return prefix + arg;
                    }
                }
                break;
            }
        }
        return s;
    }
    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }
    static int parseExplicitMonsterId(String normalizedCmd) {
        if (normalizedCmd == null) return -1;
        Matcher m = EXPLICIT_MONSTER_PATTERN.matcher(normalizedCmd.trim());
        if (!m.matches()) return -1;
        try {
            return Integer.parseInt(m.group(2));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
    private static int parseZoneCommand(String normalizedCmd) {
        if (normalizedCmd == null) return -1;
        String lower = normalizedCmd.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("k") || lower.length() <= 1) return -1;
        String arg = lower.substring(1);
        if (!isAsciiDigits(arg)) return -1;
        try {
            return Integer.parseInt(arg);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
    private static int parseExplicitGoMapTarget(String normalizedCmd){
        if(normalizedCmd==null)return -1;
        String lower=normalizedCmd.trim().toLowerCase(Locale.ROOT);
        if(lower.startsWith("gm")&&lower.length()>2){
            String arg=lower.substring(2).trim();
            if(isAsciiDigits(arg)){
                try{return Integer.parseInt(arg);}catch(NumberFormatException ignored){}
            }
        }
        return switch(lower){
            case "hr"->27;
            case "hs"->1;
            case "ht"->72;
            case "ck"->38;
            case "kj"->10;
            case "tn"->22;
            default->-1;
        };
    }
    void clearFailedMapEdges(){
        try{
            Object edgeMap=field(null,"cG","a",Hashtable.class);
            if(edgeMap instanceof Hashtable<?,?> table)table.clear();
        }catch(Throwable ignored){}
        try{
            Object cdMap=field(null,"cG","b",Hashtable.class);
            if(cdMap instanceof Hashtable<?,?> table)table.clear();
        }catch(Throwable ignored){}
        try{
            set(null,"cG","c",boolean.class,false);
            set(null,"cG","D",int.class,0);
            set(null,"cG","C",int.class,-1);
            set(null,"cG","b",long.class,0L);
        }catch(Throwable ignored){}
    }
    void cancelActiveGoMap(boolean clearEdges){
        long gen=goMapGeneration.incrementAndGet();
        if(clearEdges){
            explicitGoMapResetGen=gen;
            clearFailedMapEdges();
        }
        try{
            set(null,"cG","a",boolean.class,false);
            set(null,"cG","o",int.class,-1);
            set(null,"cG","c",boolean.class,false);
            call(null,"cG","j",void.class,new Class<?>[0]);
        }catch(Throwable ignored){}
    }
    boolean isGoMapActiveFor(int targetMap){
        if(closed||!ready||targetMap<0)return false;
        try{
            boolean running=Boolean.TRUE.equals(field(null,"cG","a",boolean.class));
            int target=(Integer)field(null,"cG","o",int.class);
            return running&&target==targetMap;
        }catch(Throwable ignored){
            return false;
        }
    }
    boolean goMap(int targetMap){
        if(closed)return false;
        Thread current=Thread.currentThread();
        if(activeGoMapThread==current){
            try{
                activeGoMapDepth++;
                return Boolean.TRUE.equals(call(null,"cG","pbeOriginalGoMap",boolean.class,new Class<?>[]{int.class},targetMap));
            }catch(Exception ex){
                return false;
            }finally{
                activeGoMapDepth=Math.max(0,activeGoMapDepth-1);
            }
        }
        long myGen=goMapGeneration.incrementAndGet();
        if(activeGoMapThread!=null){
            try{
                set(null,"cG","a",boolean.class,false);
                call(null,"cG","j",void.class,new Class<?>[0]);
            }catch(Throwable ignored){}
        }
        synchronized(goMapLock){
            if(closed||myGen!=goMapGeneration.get()){
                return false;
            }
            if(currentMapIdDirect()==targetMap){
                try{
                    set(null,"cG","a",boolean.class,false);
                    set(null,"cG","o",int.class,-1);
                }catch(Throwable ignored){}
                lastGoMapFailedTarget=-1;
                consecutiveGoMapFailures=0;
                return true;
            }
            if(explicitGoMapResetGen>=myGen||(lastGoMapFailedTarget==targetMap&&consecutiveGoMapFailures>=1)){
                clearFailedMapEdges();
            }
            activeGoMapThread=current;
            activeGoMapDepth=1;
            boolean ok=false;
            try{
                ok=Boolean.TRUE.equals(call(null,"cG","pbeOriginalGoMap",boolean.class,new Class<?>[]{int.class},targetMap));
                return ok;
            }catch(Exception ex){
                return false;
            }finally{
                activeGoMapDepth=0;
                activeGoMapThread=null;
                try{
                    set(null,"cG","a",boolean.class,false);
                    set(null,"cG","o",int.class,-1);
                    set(null,"cG","c",boolean.class,false);
                }catch(Throwable ignored){}
                if(ok&&currentMapIdDirect()==targetMap){
                    lastGoMapFailedTarget=-1;
                    consecutiveGoMapFailures=0;
                }else{
                    lastGoMapFailedTarget=targetMap;
                    consecutiveGoMapFailures++;
                    clearFailedMapEdges();
                }
            }
        }
    }
    void npcMenu(int npcId,int menuIndex,int subIndex){
        if(closed)return;
        if(npcId!=7){
            try{
                call(null,"bP","pbeOriginalNpcMenu",void.class,new Class<?>[]{int.class,int.class,int.class},npcId,menuIndex,subIndex);
            }catch(Exception ignored){}
            return;
        }
        int beforeMap=currentMapIdDirect();
        for(int attempt=0;attempt<2&&!closed;attempt++){
            try{
                Object npc=null;
                long waitNpcDeadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(1200);
                while(!closed&&System.nanoTime()<waitNpcDeadline){
                    npc=call(null,"bP","b",type("cE"),new Class<?>[]{int.class},npcId);
                    if(npc!=null)break;
                    Thread.sleep(100);
                }
                if(npc==null)return;
                int curMap=currentMapIdDirect();
                if(beforeMap>=0&&curMap>=0&&curMap!=beforeMap)return;
                int npcX=(Integer)field(npc,"aL","a",int.class);
                int npcY=(Integer)field(npc,"aL","b",int.class);
                call(null,"aL","a",boolean.class,new Class<?>[]{int.class,int.class},npcX,npcY);
                Thread.sleep(150);
                if(closed)return;
                curMap=currentMapIdDirect();
                if(beforeMap>=0&&curMap>=0&&curMap!=beforeMap)return;
                Object me=call(null,"aL","a",type("aL"),new Class<?>[0]);
                if(me!=null)set(me,"aL","a",type("cE"),npc);
                Object net=call(null,"bK","a",type("bK"),new Class<?>[0]);
                if(net!=null)call(net,"bK","a",void.class,new Class<?>[]{byte.class,int.class,int.class,int.class},(byte)0,npcId,menuIndex,subIndex);
                long mapDeadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(1800);
                while(!closed&&System.nanoTime()<mapDeadline){
                    int nowMap=currentMapIdDirect();
                    if(beforeMap>=0&&nowMap>=0&&nowMap!=beforeMap)return;
                    if(!Boolean.TRUE.equals(field(null,"cG","a",boolean.class)))return;
                    Thread.sleep(100);
                }
            }catch(InterruptedException ex){
                Thread.currentThread().interrupt();
                return;
            }catch(Exception ignored){}
        }
    }
    static boolean isGroupMonsterCommand(String normalizedCmd) {
        return normalizedCmd != null && normalizedCmd.trim().toLowerCase(Locale.ROOT).startsWith("tsnx");
    }
    boolean invokeLegacyAutoCommand(String rawCmd, int targetMapId, int targetZone, boolean fallbackApplied) throws Exception {
        String normalized = normalizeLegacyCommand(rawCmd);
        if (normalized.isEmpty()) return false;
        int curMap = currentMapIdDirect();
        int effectiveMap = targetMapId >= 0 ? targetMapId : curMap;
        int monsterId = parseExplicitMonsterId(normalized);
        boolean group = isGroupMonsterCommand(normalized);

        boolean handled;
        if (monsterId >= 0) {
            try {
                if (Boolean.TRUE.equals(field(null, "A", "z", boolean.class))) {
                    set(null, "A", "z", boolean.class, false);
                    call(null, "A", "a", void.class, new Class<?>[]{String.class}, "Tắt auto giữ kết nối");
                }
            } catch (Throwable ignored) {}
            boolean allowStart = true;
            if (group) {
                boolean isLeader = false;
                try {
                    Vector<?> party = (Vector<?>) field(null, "bP", "d", type("cv"));
                    Object me = call(null, "aL", "a", type("aL"), new Class<?>[0]);
                    if (party != null && !party.isEmpty() && me != null) {
                        int leaderId = (Integer) field(party.firstElement(), "bf", "a", int.class);
                        int myId = (Integer) field(me, "aL", "h", int.class);
                        isLeader = leaderId == myId;
                    }
                } catch (Throwable ignored) {}
                if (!isLeader) {
                    try { call(null, "A", "a", void.class, new Class<?>[]{String.class}, "Chưa có nhóm hoặc ko phải nhóm trưởng"); } catch (Throwable ignored) {}
                    allowStart = false;
                }
            }
            if (allowStart && effectiveMap >= 0) {
                boolean applied = (Boolean) call(null, "A", "a", boolean.class, new Class<?>[]{int.class, int.class}, monsterId, effectiveMap);
                if (applied) {
                    Object task = field(null, "A", "a", type("c"));
                    if (task != null && group) {
                        set(task, "c", "a", boolean.class, true);
                        if (type("v").isInstance(task)) {
                            set(task, "v", "d", boolean.class, true);
                        }
                        try { call(null, "A", "d", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
                        try { call(null, "A", "a", void.class, new Class<?>[]{String.class}, "Tàn sát nhóm id " + monsterId); } catch (Throwable ignored) {}
                    } else {
                        try { call(null, "A", "a", void.class, new Class<?>[]{String.class}, "Tàn sát quái id " + monsterId); } catch (Throwable ignored) {}
                    }
                }
            }
            handled = true;
        } else {
            if (parseExplicitGoMapTarget(normalized) >= 0) {
                cancelActiveGoMap(true);
            }
            handled = (Boolean) call(null, "A", "f", boolean.class, new Class<?>[]{String.class}, normalized);
        }
        Object task = farmingTask();
        if (task != null) {
            if (targetMapId >= 0) {
                set(task, "c", "a", int.class, targetMapId);
            }
            if (targetZone >= 0) {
                set(task, "c", "b", int.class, targetZone);
                try { call(null, "c", "i", void.class, new Class<?>[0]); } catch (Throwable ignored) {}
            }
        }
        if (fallbackApplied && targetZone >= 0) {
            if (targetMapId >= 0 && resumeMapId == targetMapId && resumeZone >= 0 && resumeZone != targetZone) {
                preferredFarmMap = targetMapId;
                preferredFarmZone = resumeZone;
            } else {
                if (preferredFarmMap < 0 && targetMapId >= 0) preferredFarmMap = targetMapId;
                if (preferredFarmZone < 0 && resumeZone >= 0) preferredFarmZone = resumeZone;
            }
            zoneFallbackActive = preferredFarmZone >= 0 && preferredFarmZone != targetZone;
            remapCyclePendingZoneRetry = false;
            resetNativeZoneRetryState();
        }
        return handled;
    }
    boolean legacyCommand(String command)throws Exception{
        CompletableFuture<Boolean> future=new CompletableFuture<>();
        submit(()->{
            try {
                future.complete(invokeLegacyAutoCommand(command,-1,-1,false));
            } catch(Throwable t){future.completeExceptionally(t);}
        });
        return future.get(10,TimeUnit.SECONDS);
    }
    boolean waitForLocation(int mapId,int zone)throws InterruptedException{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
        int lastMap=-1;
        boolean sawWalk=false;
        while(!closed&&System.nanoTime()<deadline){
            if (isDead()) {
                reviveIfDead();
            }
            LiveStats current=liveStatsLite();
            if(current!=null){
                if(current.mapId()!=lastMap){
                    lastMap=current.mapId();
                    deadline=Math.max(deadline,System.nanoTime()+TimeUnit.SECONDS.toNanos(25));
                }
                if(current.mapId()==mapId&&(zone<0||current.zone()==zone))return true;
            }
            if(zone<0){
                try{
                    int walkTarget=(Integer)field(null,"cG","o",int.class);
                    if(walkTarget==mapId)sawWalk=true;
                    else if(sawWalk&&walkTarget==-1)break;
                }catch(Exception ignored){}
            }
            Thread.sleep(250);
        }
        LiveStats finalStats=liveStatsLite();
        return finalStats!=null&&finalStats.mapId()==mapId&&(zone<0||finalStats.zone()==zone);
    }

    /** Captures a one-line diagnostic snapshot when auto combat stalls at the same position and EXP. */
    public void probeStallDiagnostics(String mapName, int mapId, int zone, int x, int y, Consumer<String> onResult) {
        if (onResult == null) return;
        if (closed || !ready) {
            onResult.accept("");
            return;
        }
        submit(() -> {
            String diag = "";
            try {
                Object task = field(null, "A", "a", type("c"));
                if (task != null) {
                    Object me = call(null, "aL", "a", type("aL"), new Class<?>[0]);
                    Object target = me != null ? field(me, "aL", "a", type("cD")) : null;
                    String targetInfo = "null";
                    if (target != null) {
                        short mId = (Short) field(target, "cD", "a", short.class);
                        int tpl = (Integer) field(target, "cD", "k", int.class);
                        int gx = (Integer) field(target, "cD", "g", int.class);
                        int gy = (Integer) field(target, "cD", "h", int.class);
                        int hp = (Integer) field(target, "cD", "a", int.class);
                        targetInfo = String.format("#%d(tpl=%d,gh=(%d,%d),hp=%d)", mId, tpl, gx, gy, hp);
                    }
                    int mobCount = -1;
                    try {
                        Object vMob = field(null, "bP", "m", type("cv"));
                        if (vMob instanceof Vector<?> vec) mobCount = vec.size();
                    } catch (Throwable ignored) {}
                    boolean frozen = false;
                    try { frozen = (Boolean) call(null, "aL", "h", boolean.class, new Class<?>[0]); } catch (Throwable ignored) {}
                    int mask = -1;
                    try { mask = (Integer) call(null, "cG", "a", int.class, new Class<?>[]{int.class, int.class}, x, y); } catch (Throwable ignored) {}
                    String xReason = "";
                    try {
                        Object r = field(null, "X", "a", String.class);
                        if (r != null) xReason = r.toString();
                    } catch (Throwable ignored) {}
                    boolean avoidPlayer = false;
                    try { avoidPlayer = (Boolean) field(null, "aL", "E", boolean.class); } catch (Throwable ignored) {}
                    int rangeLimit = -1;
                    try { rangeLimit = (Integer) field(null, "A", "n", int.class); } catch (Throwable ignored) {}
                    diag = String.format(
                        "[CHẨN ĐOÁN ĐỨNG YÊN 20s] Map=%s(ID:%d) Khu=%d xy=(%d,%d) mask=%d | task=%s | target=%s | mobs=%d | frozen6_18=%s | avoid=%s | range=%d | X=%s",
                        mapName, mapId, zone, x, y, mask,
                        describeTask(task), targetInfo, mobCount, frozen, avoidPlayer, rangeLimit, xReason);
                }
            } finally {
                onResult.accept(diag);
            }
        }).whenComplete((v, err) -> {
            if (err != null) onResult.accept("");
        });
    }
    void send(Object message) {
        try {int cmd=(Byte)field(message,"by","a",byte.class);byte[] bytes=(byte[])call(message,"by","a",byte[].class,new Class<?>[0]);
            if(bytes==null)bytes=new byte[0];
            // Native session exclusively owns login, templates and character selection.
            if(cmd==-27||cmd==-29)return;
            // Party chat packet (Opcode -20): drop to guarantee no group orders cross the socket.
            if(cmd==-20)return;
            if(cmd==-28&&bytes.length>0&&Set.of(-127,-126,-122,-121,-120,-119,-101).contains((int)bytes[0]))return;
            sendAuto50(new Protocol.Packet(cmd,bytes));
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    private void saveExtras()throws Exception {
        Properties p=new Properties();
        for(String key:List.of("q","n"))p.setProperty("A.int."+key,String.valueOf(field(null,"A",key,int.class)));
        p.setProperty("A.bool.b",String.valueOf(field(null,"A","b",boolean.class)));
        for(String key:List.of("a","b","e","f","g"))p.setProperty("ac."+key,String.valueOf(field(null,"ac",key,boolean.class)));
        p.setProperty("autoPkAmLevel",String.valueOf(autoPkAmLevel));
        p.setProperty("pkAttackMapId",String.valueOf(pkAttackMapId));
        p.setProperty("pkAttackZone",String.valueOf(pkAttackZone));
        p.setProperty("periodicCaveChestEnabled",String.valueOf(periodicCaveChestEnabled));
        p.setProperty("periodicCaveChestIntervalMinutes",String.valueOf(periodicCaveChestIntervalMinutes));
        p.setProperty("lastPeriodicCaveChestAttemptAt",String.valueOf(lastPeriodicCaveChestAttemptAt));
        ByteArrayOutputStream out=new ByteArrayOutputStream();p.store(out,"Headless menu settings");record("GuiExtras",out.toByteArray());
    }
    private void loadExtras()throws Exception {
        byte[] bytes=record("GuiExtras");if(bytes==null)return;Properties p=new Properties();p.load(new ByteArrayInputStream(bytes));
        for(String key:List.of("q","n"))if(p.containsKey("A.int."+key))set(null,"A",key,int.class,Integer.parseInt(p.getProperty("A.int."+key)));
        if(p.containsKey("A.bool.b"))set(null,"A","b",boolean.class,Boolean.parseBoolean(p.getProperty("A.bool.b")));
        for(String key:List.of("a","b","e","f","g"))if(p.containsKey("ac."+key))set(null,"ac",key,boolean.class,Boolean.parseBoolean(p.getProperty("ac."+key)));
        if(p.containsKey("autoPkAmLevel"))autoPkAmLevel=Integer.parseInt(p.getProperty("autoPkAmLevel"));
        if(p.containsKey("pkAttackMapId"))pkAttackMapId=Integer.parseInt(p.getProperty("pkAttackMapId"));
        if(p.containsKey("pkAttackZone"))pkAttackZone=Integer.parseInt(p.getProperty("pkAttackZone"));
        if(p.containsKey("periodicCaveChestEnabled"))periodicCaveChestEnabled=Boolean.parseBoolean(p.getProperty("periodicCaveChestEnabled"));
        if(p.containsKey("periodicCaveChestIntervalMinutes"))periodicCaveChestIntervalMinutes=Math.max(1,Math.min(1440,Integer.parseInt(p.getProperty("periodicCaveChestIntervalMinutes"))));
        if(p.containsKey("lastPeriodicCaveChestAttemptAt"))lastPeriodicCaveChestAttemptAt=Long.parseLong(p.getProperty("lastPeriodicCaveChestAttemptAt"));
    }
    public void flush() {
        try { saveExtras(); } catch(Exception ignored) {}
    }
    public synchronized void reloadRecords() {
        records.clear();
        try { loadExtras(); } catch(Exception ignored) {}
    }
    public synchronized byte[] record(String name) {
        byte[] b=records.get(name);
        if(b==null&&persistent(name))try {Path f=recordPath(name);if(Files.exists(f)&&Files.size(f)<=1_000_000){b=Files.readAllBytes(f);if(!"GearBaitHistory".equals(name))records.put(name,b);}}catch(IOException e){events.accept("Không đọc được cài đặt client: "+name);}
        if(b==null)return null;
        return b.clone();
    }
    public synchronized void record(String name,byte[] value)throws IOException {
        if(closed)throw new IOException("Engine closed");
        if(value!=null&&value.length>8_000_000)throw new IOException("Record too large");
        if(TRANSIENT_LEGACY_RECORDS.contains(name))return;
        if(value==null)records.remove(name);
        else if(!"GearBaitHistory".equals(name))records.put(name,value.clone());
        if(persistent(name)) try {Files.createDirectories(root);Path path=recordPath(name);if(value==null)Files.deleteIfExists(path);else {Path temp=Files.createTempFile(root,"setting-",".tmp");try{Files.write(temp,value);Files.move(temp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}finally{Files.deleteIfExists(temp);}}}catch(IOException e){settingFailure=new IOException("Không lưu được cài đặt client: "+name,e);notice(settingFailure.getMessage());throw settingFailure;}
    }
    public long nextScheduledOnDelayMillis(){
        try{
            byte[] bytes=record("vjautoOnOff");if(bytes==null)return -1;
            String[] fields=new String(bytes,java.nio.charset.StandardCharsets.UTF_8).split(";",-1);
            if(fields.length<4||!fields[0].equals("v2")||!fields[1].equals("1"))return -1;
            java.time.ZonedDateTime now=java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Bangkok"));
            java.time.ZonedDateTime next=null;
            for(String entry:fields[3].split(",")){
                String[] hm=entry.trim().split(":",-1);if(hm.length!=2)continue;
                int hour=Integer.parseInt(hm[0]),minute=Integer.parseInt(hm[1]);
                if(hour<0||hour>23||minute<0||minute>59)continue;
                java.time.ZonedDateTime candidate=now.toLocalDate().atTime(hour,minute).atZone(now.getZone());
                if(!candidate.isAfter(now))candidate=candidate.plusDays(1);
                if(next==null||candidate.isBefore(next))next=candidate;
            }
            return next==null?-1:Math.max(1000,java.time.Duration.between(now,next).toMillis());
        }catch(Exception ex){return -1;}
    }
    private boolean persistent(String name){return Set.of("blockList","grList","pkList","iuList","GuiExtras","GearSettings","GearBaitHistory","TradeSettings","DailyQuestSettings","CaveSettings","autoOnOff","vjvjAs50Cfg","vjAs50St").contains(name)||(name.startsWith("vj")&&SETTINGS.contains(name.substring(2)));}
    private Path recordPath(String name){return root.resolve(Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".bin");}
    public void awaitIdle()throws Exception {receiver.awaitEmpty().get(10,TimeUnit.SECONDS);submit(()->{}).get(10,TimeUnit.SECONDS);}
    public int threadCount(){return activeThreads.size()+inFlightTasks.get();}
    @Override public void close(){closed=true;ready=false;ticking=false;ScheduledFuture<?> wf=worldTickFuture;if(wf!=null)wf.cancel(false);ScheduledFuture<?> wtf=watchTickFuture;if(wtf!=null)wtf.cancel(false);if(cave!=null)cave.close();if(dailyQuest!=null)dailyQuest.stop();if(trade!=null)trade.close();if(gear!=null)gear.close();worker.shutdownNow();receiver.shutdownNow();for(Thread t:activeThreads)t.interrupt();records.clear();screen=new Screen(revision.incrementAndGet(),"Phiên đã đóng",List.of(),null,null,0,"");}
}
