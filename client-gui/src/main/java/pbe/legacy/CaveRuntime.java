package pbe.legacy;

import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.TextField;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Array;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Automates daily dungeon / cave runs (Auto Hang động - tối đa 2 lần/ngày):
 * 1. Checks 2 scheduled hours per day (default 12:00, 19:00).
 * 2. Checks busy status before leaving farm map:
 *    - If busy at village (gear/trade) or PK negative (autoPkAmLevel/pkNegative):
 *      waits until finished, returns to farm map and resumes auto.
 *    - Once auto is running at farm map and time arrived: stops auto ('p'),
 *      remembers farm map, farm zone, and original auto command,
 *      then travels to Trường Haruna ('hr' / map 27).
 * 3. Assembly at Haruna:
 *    - Party leader checks online party members (from NST Auto nhóm / PhongGroup).
 *    - If any member is missing due to disconnect or busy finishing village/PK,
 *      waits up to 30 seconds for them to arrive.
 * 4. Opening and entering cave at NPC Kanata (sau trường):
 *    - Leader opens cave door according to leader's level (Hang 3x, 4x, 5x, 6x, 7x, 9x).
 *    - Members and leader enter cave.
 * 5. Fighting inside cave:
 *    - Starts Tàn Sát ('ts'). The engine automatically navigates through rooms via cG.c.
 *    - When the final room boss is defeated or cave countdown has ~10s remaining,
 *      turns off Tàn Sát ('p') to prevent unintentional actions.
 * 6. Rewards & Restoration:
 *    - Upon returning to Haruna (map 27), claims chest rewards at NPC Kanata.
 *    - Travels back to saved farm map, switches to saved zone, and restores farming auto.
 */
public final class CaveRuntime {
    private final LegacyEngine e;
    private volatile boolean enabled = false;
    private volatile String scheduleTimes = "12:00,19:00";
    private volatile boolean isLeader = false; // true = Trưởng nhóm, false = Thành viên / Tự động
    private volatile int roleMode = 0; // 0 = Tự động theo NST, 1 = Cố định Trưởng nhóm, 2 = Cố định Thành viên
    private volatile int maxWaitSeconds = 30; // Chờ thành viên tối đa 30s
    private volatile boolean running = false;
    private volatile String currentStep = "Chưa chạy";
    private volatile int cavesCompletedToday = 0;
    private volatile int lastDayChecked = -1;
    private final Set<String> triggeredToday = Collections.synchronizedSet(new HashSet<>());
    private volatile Thread executionThread;
    private volatile long runStartTime = 0;
    private volatile int startMessageIndex = 0;

    // State preserved during cave sequence
    private volatile int savedFarmMap = -1;
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";
    private volatile boolean pendingReturnToFarm = false;

    // Shared coordination state across sessions in the same VM
    private static final Map<String, CaveRuntime> ACTIVE_RUNTIMES = new ConcurrentHashMap<>();
    private static volatile long caveDoorOpenedTime = 0;
    private static volatile String activeLeaderName = "";
    private static volatile int activeCaveOption = -1;

    public CaveRuntime(LegacyEngine engine) {
        this.e = engine;
        loadSettings();
    }

    public boolean enabled() { return enabled; }
    public void setEnabled(boolean en) {
        this.enabled = en;
        saveSettings();
        e.notice("[HANG ĐỘNG] Tự động đi hang theo giờ (2 lần/ngày): " + (en ? "BẬT (" + scheduleTimes + ")" : "TẮT"));
    }

    public String scheduleTimes() { return scheduleTimes; }
    public void setScheduleTimes(String times) {
        this.scheduleTimes = times == null ? "12:00,19:00" : times.trim();
        saveSettings();
        e.notice("[HANG ĐỘNG] Đã đặt giờ đi hang động: " + scheduleTimes);
    }

    public boolean isLeader() { return roleMode == 1; }
    public void setLeader(boolean leader) {
        this.roleMode = leader ? 1 : 0;
        this.isLeader = leader;
        saveSettings();
        e.notice("[HANG ĐỘNG] Vai trò hang động: " + (leader ? "TRƯỞNG NHÓM (Mở cửa hang)" : "TỰ ĐỘNG THEO NST"));
    }

    public int roleMode() { return roleMode; }
    public void setRoleMode(int mode) {
        this.roleMode = Math.max(0, Math.min(2, mode));
        this.isLeader = (roleMode == 1);
        saveSettings();
        String desc = roleMode == 1 ? "TRƯỞNG NHÓM (Mở cửa hang)" : (roleMode == 2 ? "THÀNH VIÊN (Vào theo nhóm)" : "TỰ ĐỘNG THEO NST");
        e.notice("[HANG ĐỘNG] Đã đặt vai trò hang động: " + desc);
    }

    public int maxWaitSeconds() { return maxWaitSeconds; }
    public void setMaxWaitSeconds(int sec) {
        this.maxWaitSeconds = Math.max(5, Math.min(120, sec));
        saveSettings();
    }

    public boolean isRunning() { return running; }
    public String currentStep() { return currentStep; }
    public int cavesCompletedToday() { return cavesCompletedToday; }

    public synchronized void start() {
        if (running) {
            e.notice("[HANG ĐỘNG] Tiến trình hang động đang chạy.");
            return;
        }
        if (e.isClosed() || !e.ready()) {
            e.notice("[HANG ĐỘNG] Client chưa sẵn sàng.");
            return;
        }
        running = true;
        runStartTime = System.currentTimeMillis();
        startMessageIndex = e.messages().size();
        currentStep = "Khởi động tiến trình hang động";
        executionThread = new Thread(this::runSequence, "pbe-cave-" + System.currentTimeMillis());
        executionThread.setDaemon(true);
        executionThread.start();
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        currentStep = "Đã dừng bởi người dùng";
        if (executionThread != null) {
            executionThread.interrupt();
            executionThread = null;
        }
        try {
            e.command("p");
        } catch (Throwable ignored) {}
        e.notice("[HANG ĐỘNG] Đã dừng tiến trình hang động.");
    }

    private synchronized void startReturnThread() {
        if (running) return;
        running = true;
        currentStep = "Khôi phục về map farm sau khi kết nối lại";
        executionThread = new Thread(() -> {
            try {
                returnToOriginalFarm();
            } finally {
                pendingReturnToFarm = false;
                running = false;
            }
        }, "pbe-cave-return-" + System.currentTimeMillis());
        executionThread.setDaemon(true);
        executionThread.start();
    }

    /**
     * Checks schedule and busy conditions. Called on every gearTick / checkAuto50 tick.
     */
    public void checkSchedule() {
        if (!enabled || running || e.isClosed() || !e.ready()) return;
        try {
            // Register active runtime for party coordination
            LegacyEngine.LiveStats me = e.liveStats();
            if (me != null && !me.name().isEmpty()) {
                ACTIVE_RUNTIMES.put(me.name(), this);
            }

            // Nếu tài khoản kết nối lại và bị kẹt tại Haruna (map 27) sau khi đi hang:
            if (pendingReturnToFarm && me != null && me.mapId() == 27 && savedFarmMap > 0 && savedFarmMap != 27) {
                e.notice(String.format("[HANG ĐỘNG] Kết nối lại phát hiện nhân vật đang ở Haruna -> Thực hiện die về nơi lưu tọa độ để quay lại map treo %d khu %d!", savedFarmMap, savedFarmZone));
                startReturnThread();
                return;
            }

            ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Bangkok"));
            int currentDay = now.getDayOfYear();
            if (lastDayChecked != currentDay) {
                lastDayChecked = currentDay;
                cavesCompletedToday = 0;
                triggeredToday.clear();
                saveSettings();
            }

            if (cavesCompletedToday >= 2) return; // Đã đi đủ 2 lần hôm nay

            String currentTimeStr = String.format("%02d:%02d", now.getHour(), now.getMinute());
            List<String> list = parseTimeList(scheduleTimes);

            if (list.contains(currentTimeStr) && !triggeredToday.contains(currentTimeStr)) {
                // KIỂM TRA ĐIỀU KIỆN BẬN THEO YÊU CẦU:
                // Nếu đang bận tại làng (đập đồ/giao dịch) hoặc đang PK âm giữ cấp:
                // Chờ hoàn thành xong, quay lại map khu up ban đầu rồi mới kích hoạt!
                if (isBusyAtVillageOrPk()) {
                    return; // Vẫn đang bận làm việc -> đứng chờ, chưa ngắt ngang!
                }

                // Đã ở map farm và đang hoạt động bình thường -> Kích hoạt!
                triggeredToday.add(currentTimeStr);
                e.notice("[HANG ĐỘNG] Đã đến giờ đi hang động (" + currentTimeStr + ") -> Chuẩn bị về Trường Haruna!");
                start();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Checks if character is currently busy with village operations or negative PK.
     */
    public boolean isBusyAtVillageOrPk() {
        try {
            // 1. Đang lọc đồ, đập đồ riêng tại làng (thực sự đang trong tiến trình về làng hoặc bảo trì đồ)
            if (e.gear() != null && e.gear().isBusyWithVillage()) return true;
            // 2. Đang giao dịch trang bị
            if (e.trade() != null && e.trade().isTrading()) return true;
            // 3. Đang PK âm giữ cấp (đang chạy hoặc đang trong chu kỳ chết trừ exp)
            if (e.pkNegative() != null && e.isPkNegativeEnabled()) {
                LegacyEngine.LiveStats cur = e.liveStats();
                int trigger = e.autoPkAmLevel();
                if (trigger > 0 && cur != null && cur.level() >= trigger) {
                    // Nếu nhân vật đang trong quá trình hạ exp về 0
                    if (cur.exp() > 0 || e.isDead()) return true;
                }
            }
            // 4. Đang làm nhiệm vụ hằng ngày
            if (e.dailyQuest() != null && e.dailyQuest().isRunning()) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private List<String> parseTimeList(String raw) {
        if (raw == null || raw.isBlank()) return List.of("12:00", "19:00");
        List<String> result = new ArrayList<>();
        for (String p : raw.split("[,; ]+")) {
            String s = p.trim();
            if (s.matches("^\\d{1,2}:\\d{2}$")) {
                String[] parts = s.split(":");
                int h = Integer.parseInt(parts[0]), m = Integer.parseInt(parts[1]);
                if (h >= 0 && h <= 23 && m >= 0 && m <= 59) {
                    result.add(String.format("%02d:%02d", h, m));
                }
            }
        }
        return result.isEmpty() ? List.of("12:00", "19:00") : result;
    }

    /**
     * Determines whether this account is the party leader.
     * Checks explicit setting (isLeader), or NST auto party leader:
     * In NST Auto nhóm (Form E): A.b == 0 (Trưởng nhóm / Mời vào nhóm), A.b == 1 (Thành viên / Xin vào nhóm).
     * If A.b == 1 -> Member (false).
     * If A.b == 0 -> Check if A.a (String) matches me.name(), or party members in A.a (cv) are configured.
     */
    public boolean detectIsLeader() {
        if (roleMode == 1) return true; // Cố định Trưởng nhóm
        if (roleMode == 2) return false; // Cố định Thành viên
        try {
            // Check NST Auto nhóm: A.b (0 = Trưởng nhóm, 1 = Thành viên)
            Object bObj = e.field(null, "A", "b", int.class);
            if (bObj instanceof Integer nstRole) {
                if (nstRole == 1) {
                    return false; // Chắc chắn là thành viên ("Xin vào nhóm")
                }
                if (nstRole == 0) {
                    LegacyEngine.LiveStats me = e.liveStats();
                    String myName = me != null ? me.name() : "";

                    // 1. Kiểm tra danh sách thành viên trong NST Auto nhóm (A.a là Vector/cv):
                    List<String> party = getPartyMembers();
                    if (!myName.isEmpty()) {
                        for (String mem : party) {
                            if (mem.equalsIgnoreCase(myName)) {
                                return false; // Tên mình nằm trong danh sách thành viên được mời -> Mình là thành viên!
                            }
                        }
                    }

                    // 2. Kiểm tra trường String cấu hình trưởng nhóm A.a:
                    try {
                        String leaderName = (String) e.field(null, "A", "a", String.class);
                        if (leaderName != null && !leaderName.isBlank() && !myName.isEmpty()) {
                            if (leaderName.equalsIgnoreCase(myName)) {
                                return true;
                            } else {
                                return false;
                            }
                        }
                    } catch (Throwable ignored) {}

                    // 3. Nếu có danh sách thành viên và tên mình KHÔNG nằm trong đó -> Mình là trưởng nhóm mời họ
                    if (!party.isEmpty() && !myName.isEmpty()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Finds party members configured in NST Auto nhóm (PhongGroup).
     */
    @SuppressWarnings("unchecked")
    public List<String> getPartyMembers() {
        List<String> members = new ArrayList<>();
        try {
            Object cv = e.field(null, "A", "a", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object item : vec) {
                    if (item instanceof String name && !name.isBlank()) {
                        members.add(name);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return members;
    }

    /**
     * Main autonomous sequence for Cave / Dungeon run.
     */
    private void runSequence() {
        try {
            runStartTime = System.currentTimeMillis();
            startMessageIndex = e.messages().size();

            // 1. Lưu lại map farm, khu farm và lệnh auto ban đầu
            currentStep = "Lưu trạng thái farm ban đầu";
            LegacyEngine.LiveStats cur = e.liveStats();
            if (cur == null || cur.mapId() < 0) {
                e.notice("[HANG ĐỘNG] Không xác định được vị trí nhân vật hiện tại.");
                running = false;
                return;
            }
            int rMap = e.resumeMapId();
            int rZone = e.resumeZone();
            if (rMap > 0 && rMap != 27) {
                savedFarmMap = rMap;
                savedFarmZone = rZone >= 0 ? rZone : cur.zone();
            } else if (cur.mapId() != 27 && cur.mapId() > 0) {
                savedFarmMap = cur.mapId();
                savedFarmZone = cur.zone();
            } else {
                savedFarmMap = rMap > 0 ? rMap : cur.mapId();
                savedFarmZone = rZone >= 0 ? rZone : cur.zone();
            }
            savedFarmCommand = e.autoTaskCommand();
            if (savedFarmCommand == null || savedFarmCommand.isEmpty()) savedFarmCommand = "ts";

            e.notice(String.format("[HANG ĐỘNG] Bắt đầu tiến trình. Map farm: %d, Khu: %d, Lệnh: '%s'.",
                    savedFarmMap, savedFarmZone, savedFarmCommand));

            // Tắt auto farm hiện tại
            e.legacyCommand("p");
            Thread.sleep(400);

            // 2. Di chuyển về Trường Haruna (map 27) với hỗ trợ tự động hồi sinh nếu chết
            currentStep = "Đang chạy về Trường Haruna (map 27)";
            e.notice("[HANG ĐỘNG] Đang di chuyển về Trường Haruna...");
            if (!travelToHarunaWithRevive()) {
                e.notice("[HANG ĐỘNG] Không thể di chuyển đến Trường Haruna (map 27).");
                returnToOriginalFarm();
                running = false;
                return;
            }

            boolean amLeader = detectIsLeader();
            LegacyEngine.LiveStats me = e.liveStats();
            String myName = me != null ? me.name() : "";
            int myLevel = me != null ? me.level() : 0;
            boolean isSolo = isSoloCave(myLevel);

            if (isSolo) {
                // Hang 6x (Lv 60-69) là hang cá nhân đi 1 mình, không cần đợi ai cả
                e.notice(String.format("[HANG ĐỘNG] Nhân vật Lv %d đi Hang 6x (Hang cá nhân 1 mình) -> Tự động mở và vào hang ngay, không cần đợi nhóm!", myLevel));
                currentStep = "Hang 6x cá nhân: Mở cửa và vào hang";
                talkKanataOpenCave();
                Thread.sleep(1200);

            } else if (amLeader) {
                activeLeaderName = myName;
                caveDoorOpenedTime = 0;
                activeCaveOption = -1;
                // 3. Tập kết tại Trường Haruna & Trưởng nhóm kiểm tra thành viên
                currentStep = "Tập kết tại Haruna (Chờ thành viên nhóm)";
                e.notice("[HANG ĐỘNG] Vai trò: TRƯỞNG NHÓM. Đang kiểm tra các thành viên trong nhóm...");
                List<String> partyMembers = getPartyMembers();

                long disconnectDeadline = -1; // Chỉ đếm ngược khi có thành viên bị disconnect
                long maxWaitTotalDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(15);

                while (running && !e.isClosed() && System.currentTimeMillis() < maxWaitTotalDeadline) {
                    boolean allReady = true;
                    boolean hasBusyMember = false;
                    boolean hasDisconnectedMember = false;
                    String busyMemberName = "";
                    String discMemberName = "";

                    for (String member : partyMembers) {
                        if (member.equalsIgnoreCase(myName)) continue;
                        CaveRuntime memRuntime = ACTIVE_RUNTIMES.get(member);
                        if (memRuntime != null) {
                            LegacyEngine.LiveStats memStats = memRuntime.e.liveStats();
                            int memLevel = memStats != null ? memStats.level() : 0;
                            // Thành viên cấp 6x tự đi hang 6x một mình -> bỏ qua không cần đợi
                            if (isSoloCave(memLevel)) continue;

                            // 1. Kiểm tra thành viên có đang bận tại làng hoặc PK âm không
                            if (memRuntime.isBusyAtVillageOrPk()) {
                                hasBusyMember = true;
                                busyMemberName = member;
                                allReady = false;
                                break; // Chờ thành viên bận hoàn thành xong
                            }

                            // 2. Kiểm tra nếu thành viên chưa đến Trường Haruna (map 27)
                            if (memStats == null || memStats.mapId() != 27) {
                                if (memRuntime.e.isClosed() || !memRuntime.e.ready()) {
                                    hasDisconnectedMember = true;
                                    discMemberName = member;
                                    allReady = false;
                                } else {
                                    // Đang di chuyển về Haruna
                                    allReady = false;
                                }
                            }
                        } else {
                            // Thành viên không online / bị disconnect
                            hasDisconnectedMember = true;
                            discMemberName = member;
                            allReady = false;
                        }
                    }

                    if (allReady) {
                        e.notice("[HANG ĐỘNG] Tất cả thành viên trong nhóm đã có mặt đầy đủ tại Haruna!");
                        break;
                    }

                    if (hasBusyMember) {
                        // Thành viên đang làm việc ở làng hoặc PK âm -> Chờ đến khi họ xong, KHÔNG đếm 30s
                        disconnectDeadline = -1;
                        currentStep = "Chờ thành viên '" + busyMemberName + "' hoàn tất tại làng/PK âm";
                        Thread.sleep(1500);
                        continue;
                    }

                    if (hasDisconnectedMember) {
                        // Thành viên bị disconnect -> Bắt đầu đếm ngược tối đa 30s
                        if (disconnectDeadline < 0) {
                            disconnectDeadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(maxWaitSeconds);
                            e.notice(String.format("[HANG ĐỘNG] Thành viên '%s' bị disconnect -> Chờ tối đa %ds để kết nối lại...", discMemberName, maxWaitSeconds));
                        } else if (System.currentTimeMillis() >= disconnectDeadline) {
                            e.notice(String.format("[HANG ĐỘNG] Đã chờ thành viên disconnect quá %ds. Trưởng nhóm tiến hành mở cửa hang cho những người có mặt!", maxWaitSeconds));
                            break;
                        }
                        currentStep = String.format("Chờ thành viên disconnect (%ds)", Math.max(0, (int)((disconnectDeadline - System.currentTimeMillis()) / 1000)));
                        Thread.sleep(1000);
                        continue;
                    }

                    // Thành viên đang trên đường di chuyển về Haruna
                    currentStep = "Chờ thành viên di chuyển về Haruna";
                    Thread.sleep(1000);
                }

                // 4. Trưởng nhóm Mở cửa hang động tại NPC Kanata
                currentStep = "Mở cửa hang động tại NPC Kanata";
                talkKanataOpenCave();
                caveDoorOpenedTime = System.currentTimeMillis();
                Thread.sleep(1500);

            } else {
                e.notice("[HANG ĐỘNG] Vai trò: THÀNH VIÊN. Đang chờ trưởng nhóm mở cửa hang động (không gửi packet trước)...");
                currentStep = "Chờ trưởng nhóm mở cửa hang";
                // Thành viên chờ server thông báo trưởng nhóm đã mở cửa hang, tuyệt đối không spam packet
                long waitLeaderDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(8);
                while (running && !e.isClosed() && System.currentTimeMillis() < waitLeaderDeadline) {
                    if (isInCaveMap()) break;
                    if (isCaveDoorOpenedNotice()) {
                        e.notice("[HANG ĐỘNG] Server thông báo trưởng nhóm đã mở cửa hang! Bắt đầu vào hang...");
                        break;
                    }
                    Thread.sleep(1000);
                }
                // Delay ngẫu nhiên một chút trước khi vào để tránh tất cả thành viên gửi packet cùng 1 mili-giây
                Thread.sleep(200 + (long)(Math.random() * 400));
            }

            executeCaveFightAndReturn();

        } catch (InterruptedException ignored) {
            e.notice("[HANG ĐỘNG] Tiến trình bị ngắt.");
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi tiến trình hang động: " + t.getMessage());
        } finally {
            running = false;
        }
    }

    /**
     * Tiến trình chiến đấu trong hang động, nhận rương và khôi phục farm ban đầu.
     */
    private void executeCaveFightAndReturn() throws Exception {
        // 5. Vào hang động tại NPC Kanata (chậm rãi, có khoảng chờ 3s giữa các lần, tránh spam packet gây disconnect)
        currentStep = "Vào hang động";
        long enterDeadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(45);
        int enterAttempts = 0;
        while (running && !e.isClosed() && !isInCaveMap() && System.currentTimeMillis() < enterDeadline && enterAttempts < 6) {
            enterAttempts++;
            talkKanataEnterCave();
            long waitEnd = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < waitEnd && !isInCaveMap() && running && !e.isClosed()) {
                Thread.sleep(200);
            }
        }

        if (!isInCaveMap()) {
            e.notice("[HANG ĐỘNG] Không thể vào hang động. Kết thúc lượt.");
            returnToOriginalFarm();
            return;
        }

        // 6. Đã vào hang động -> Bật Tàn Sát ('ts')
        currentStep = "Chiến đấu trong hang động (Tàn sát)";
        e.notice("[HANG ĐỘNG] Đã vào hang động thành công! Bật Tàn sát.");
        e.command("ts");

        // 7. Giám sát trận đánh trong hang động
        // Tự động chuyển phòng qua cG.c, giám sát boss cuối hoặc thời gian còn ~10-15s
        long caveMaxDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(31);
        long countdownEndApprox = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(29) + TimeUnit.SECONDS.toMillis(45);
        boolean bossDefeated = false;

        while (running && !e.isClosed() && isInCaveMap() && System.currentTimeMillis() < caveMaxDeadline) {
            Thread.sleep(1000);

            if (e.isDead()) {
                e.reviveIfDead();
            }

            // Kiểm tra nếu gần hết giờ (còn tầm 10-15s trước khi hết 30 phút)
            if (System.currentTimeMillis() >= countdownEndApprox) {
                e.notice("[HANG ĐỘNG] Sắp hết thời gian đếm ngược (còn ~15s). Tắt tàn sát để chuẩn bị ra ngoài.");
                e.legacyCommand("p");
                break;
            }

            // Kiểm tra nếu đang ở phòng cuối và đã diệt xong Boss / Thủ lĩnh
            if (!bossDefeated && isFinalCaveRoom() && isRoomCleared()) {
                bossDefeated = true;
                e.notice("[HANG ĐỘNG] Đã tiêu diệt xong Thủ lĩnh / Boss hang động! Tắt tàn sát (p), đứng chờ ra ngoài.");
                e.legacyCommand("p");
            }
        }

        // Đảm bảo luôn tắt tàn sát trước khi ra ngoài
        e.legacyCommand("p");
        Thread.sleep(500);

        // 8. Chờ ra ngoài Trường Haruna (map 27)
        currentStep = "Chờ ra ngoài Haruna nhận thưởng";
        while (running && !e.isClosed() && isInCaveMap() && System.currentTimeMillis() < caveMaxDeadline) {
            Thread.sleep(1000);
        }

        // Khi ra khỏi hang, tắt auto thêm một lần nữa để tránh mở tiếp hoặc đánh quái nhầm
        e.legacyCommand("p");
        Thread.sleep(500);

        // Đảm bảo nhân vật đã về lại Haruna (map 27)
        if (e.liveStats() == null || e.liveStats().mapId() != 27) {
            travelToHarunaWithRevive();
        }

        // 9. Gặp NPC Kanata nhận phần thưởng rương hang động
        pendingReturnToFarm = true;
        currentStep = "Gặp NPC Kanata nhận rương hang động";
        e.notice("[HANG ĐỘNG] Đã ra khỏi hang. Đang gặp NPC Kanata để nhận rương hang động...");
        talkKanataClaimChest();
        Thread.sleep(2000);

        cavesCompletedToday++;
        saveSettings();
        e.notice(String.format("[HANG ĐỘNG] Đã hoàn thành lượt đi hang %d/2 hôm nay!", cavesCompletedToday));

        // 10. Khôi phục trạng thái up ban đầu (die về làng rồi gm ra bãi)
        returnToOriginalFarm();

        currentStep = "Hoàn tất lượt hang động";
        e.notice("[HANG ĐỘNG] Hoàn tất lượt đi hang động!");
    }

    /**
     * Quay xe lại Trường Haruna để vào hang động khi phát hiện thông báo trưởng nhóm mở hang.
     */
    private synchronized void startTurnaroundThread() {
        if (isInCaveMap()) return;
        if (executionThread != null && executionThread.isAlive()) {
            executionThread.interrupt();
        }
        pendingReturnToFarm = false;
        running = true;
        currentStep = "Quay xe về Haruna vào hang";
        executionThread = new Thread(() -> {
            try {
                e.legacyCommand("p");
                Thread.sleep(400);

                currentStep = "Quay xe: Chạy về Trường Haruna (map 27)";
                e.notice("[HANG ĐỘNG] Đang quay lại Trường Haruna để vào hang...");
                if (!travelToHarunaWithRevive()) {
                    e.notice("[HANG ĐỘNG] Không thể quay lại Trường Haruna.");
                    returnToOriginalFarm();
                    return;
                }
                executeCaveFightAndReturn();
            } catch (InterruptedException ignored) {
                e.notice("[HANG ĐỘNG] Tiến trình quay lại hang bị ngắt.");
            } catch (Throwable t) {
                e.notice("[HANG ĐỘNG] Lỗi quay lại hang: " + t.getMessage());
            } finally {
                running = false;
            }
        }, "pbe-cave-turnaround-" + System.currentTimeMillis());
        executionThread.setDaemon(true);
        executionThread.start();
    }

    /**
     * Di chuyển về Haruna (map 27) với cơ chế tự động hồi sinh nếu chết giữa đường.
     */
    public boolean travelToHarunaWithRevive() {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(90);
        while (running && !e.isClosed() && System.currentTimeMillis() < deadline) {
            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) return true;

            try {
                e.legacyCommand("hr");
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(27, -1)) return true;
            } catch (Throwable ignored) {}

            if (e.isDead()) {
                e.reviveIfDead();
                try { Thread.sleep(500); } catch (Throwable ignored) {}
            }
            cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) return true;

            try {
                e.legacyCommand("gm27");
            } catch (Throwable ignored) {}
            try {
                if (e.waitForLocation(27, -1)) return true;
            } catch (Throwable ignored) {}
        }
        var cur = e.liveStats();
        return cur != null && cur.mapId() == 27;
    }

    /**
     * Kiểm tra thông báo từ server xác nhận trưởng nhóm đã mở cửa hang động.
     * Quy tắc bắt buộc: Phải chứa ĐỦ CẢ 2 CỤM TỪ (không dùng phép HOẶC đơn lẻ):
     * 1. "đã mở cửa hang động sau trường cấp" (hoặc không dấu "da mo cua hang dong sau truong cap")
     * 2. "vào báo danh tại kanata" (hoặc không dấu "vao bao danh tai kanata")
     */
    public static boolean isServerCaveOpenNotice(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[hang động]") || lower.startsWith("[nvhn]") || lower.startsWith("[đập đồ")) {
            return false;
        }
        boolean phrase1 = lower.contains("đã mở cửa hang động sau trường cấp") || lower.contains("da mo cua hang dong sau truong cap");
        boolean phrase2 = lower.contains("vào báo danh tại kanata") || lower.contains("vao bao danh tai kanata");
        return phrase1 && phrase2;
    }

    /**
     * Nhận sự kiện thông báo thời gian thực từ máy chủ (LegacyEngine.onServerNotice).
     */
    public void onNotice(String text) {
        if (text == null) return;
        if (!isServerCaveOpenNotice(text)) return;

        long now = System.currentTimeMillis();
        caveDoorOpenedTime = now;

        // Parse cấp hang động
        try {
            java.util.regex.Matcher mat = java.util.regex.Pattern.compile("cấp\\s*(\\d+)").matcher(text.toLowerCase(Locale.ROOT));
            if (mat.find()) {
                int lvl = Integer.parseInt(mat.group(1));
                activeCaveOption = getCaveOptionIndexForLevel(lvl);
            }
        } catch (Throwable ignored) {}

        // Parse tên trưởng nhóm
        try {
            java.util.regex.Matcher lmat = java.util.regex.Pattern.compile("(?:server:\\s*)?([^:\\s]+)\\s+(?:đã|da)\\s+mở cửa hang").matcher(text.toLowerCase(Locale.ROOT));
            if (lmat.find()) {
                activeLeaderName = lmat.group(1);
            }
        } catch (Throwable ignored) {}

        // Nếu nhân vật là thành viên, chưa đi đủ 2 lượt hôm nay, và không ở trong hang
        if (enabled && cavesCompletedToday < 2 && !isInCaveMap() && !detectIsLeader()) {
            if (running) {
                // Nếu đang rút về hoặc đang tự sát về làng
                if (pendingReturnToFarm || currentStep.contains("Quay lại map treo") || currentStep.contains("Tự sát") || currentStep.contains("Chưa chạy")) {
                    e.notice("[HANG ĐỘNG] Nhận được thông báo trưởng nhóm mở hang! Hủy việc quay lại map treo -> Quay xe về Haruna vào hang ngay!");
                    startTurnaroundThread();
                }
            } else {
                // Nếu đang treo ở bãi farm hoặc vừa về map farm
                e.notice("[HANG ĐỘNG] Nhận được thông báo trưởng nhóm mở hang! Tạm dừng farm -> Di chuyển về Haruna vào hang ngay!");
                startTurnaroundThread();
            }
        }
    }

    /**
     * Kiểm tra xem trưởng nhóm đã mở cửa hang động chưa.
     */
    public boolean isCaveDoorOpenedNotice() {
        if (caveDoorOpenedTime >= runStartTime && (System.currentTimeMillis() - caveDoorOpenedTime) < TimeUnit.MINUTES.toMillis(5)) {
            return true;
        }
        List<String> msgs = e.messages();
        int from = Math.max(startMessageIndex, Math.max(0, msgs.size() - 40));
        for (int i = from; i < msgs.size(); i++) {
            String m = msgs.get(i);
            if (isServerCaveOpenNotice(m)) {
                if (activeCaveOption <= 0) {
                    try {
                        java.util.regex.Matcher mat = java.util.regex.Pattern.compile("cấp\\s*(\\d+)").matcher(m.toLowerCase(Locale.ROOT));
                        if (mat.find()) {
                            int lvl = Integer.parseInt(mat.group(1));
                            activeCaveOption = getCaveOptionIndexForLevel(lvl);
                        }
                    } catch (Throwable ignored) {}
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Tự sát (die) để trở về nơi lưu tọa độ gốc, sau đó gm ra map và khu đang treo để tiếp tục auto.
     */
    private void returnToOriginalFarm() {
        try {
            if (savedFarmMap <= 0 || savedFarmMap == 27) {
                e.notice(String.format("[HANG ĐỘNG] Không có map treo hợp lệ để quay lại (Map %d).", savedFarmMap));
                return;
            }
            currentStep = String.format("Tự sát về nơi lưu tọa độ để quay lại map treo %d", savedFarmMap);
            e.notice(String.format("[HANG ĐỘNG] Tự sát về nơi lưu tọa độ trước khi gm ra map treo %d khu %d...", savedFarmMap, savedFarmZone));

            // 1. Tự sát (die) để chết và hồi sinh về nơi lưu tọa độ gốc (làng)
            e.legacyCommand("die");
            Thread.sleep(800);
            e.reviveIfDead();
            Thread.sleep(600);

            // Kiểm tra: nếu vẫn còn ở Haruna (do disconnect hoặc lag chưa die), thử lại lệnh die
            var cur = e.liveStats();
            if (cur != null && cur.mapId() == 27) {
                e.notice("[HANG ĐỘNG] Nhân vật vẫn ở Haruna -> Thử lại lệnh die về làng...");
                e.legacyCommand("die");
                Thread.sleep(800);
                e.reviveIfDead();
                Thread.sleep(600);
            }

            // 2. Từ nơi lưu tọa độ gốc, gm ra map treo
            currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
            e.notice(String.format("[HANG ĐỘNG] Đang quay lại map treo %d, khu %d...", savedFarmMap, savedFarmZone));
            e.legacyCommand("gm" + savedFarmMap);
            if (!e.waitForLocation(savedFarmMap, -1)) {
                if (e.isDead()) {
                    e.reviveIfDead();
                    Thread.sleep(500);
                }
                e.notice(String.format("[HANG ĐỘNG] Thử lại quay về map treo %d...", savedFarmMap));
                e.legacyCommand("gm" + savedFarmMap);
                e.waitForLocation(savedFarmMap, -1);
            }

            // 3. Đổi khu và bật lại lệnh auto ban đầu
            if (e.liveStats() != null && e.liveStats().mapId() == savedFarmMap) {
                if (savedFarmZone >= 0) {
                    e.legacyCommand("k" + savedFarmZone);
                    e.waitForLocation(savedFarmMap, savedFarmZone);
                }
                Thread.sleep(500);
                e.command(savedFarmCommand);
                e.notice(String.format("[HANG ĐỘNG] Đã khôi phục tác vụ '%s' tại map %d khu %d!",
                        savedFarmCommand, savedFarmMap, savedFarmZone));
            } else {
                e.notice(String.format("[HANG ĐỘNG] Không thể quay lại map treo %d.", savedFarmMap));
            }
        } catch (Throwable ignored) {
        } finally {
            pendingReturnToFarm = false;
        }
    }

    /**
     * Checks if current character map is inside a cave.
     */
    public boolean isInCaveMap() {
        try {
            LegacyEngine.LiveStats cur = e.liveStats();
            if (cur != null && cur.mapId() >= 0) {
                return (Boolean) e.call(null, "cG", "d", boolean.class, new Class<?>[]{int.class}, cur.mapId());
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks if current map is the final boss room of the cave.
     */
    public boolean isFinalCaveRoom() {
        try {
            LegacyEngine.LiveStats cur = e.liveStats();
            if (cur != null && cur.mapId() >= 0) {
                int next = (Integer) e.call(null, "cG", "c", int.class, new Class<?>[]{int.class}, cur.mapId());
                // Final room has no next room (returns <= 0 or unchanged/special marker)
                return next == 306 || next <= 0;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks if all monsters in the current cave room are cleared.
     */
    public boolean isRoomCleared() {
        try {
            Object monsters = e.field(null, "bP", "d", e.type("cv"));
            if (monsters instanceof Vector<?> vec) {
                return vec.isEmpty();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Finds NPC Kanata template ID dynamically in current map, fallback to 0.
     */
    public int findKanataNpcId() {
        try {
            Object cv = e.field(null, "bP", "n", e.type("cv"));
            if (cv instanceof Vector<?> vec) {
                for (Object obj : vec) {
                    if (obj == null) continue;
                    Object be = e.field(obj, "cE", "a", e.type("be"));
                    if (be != null) {
                        String name = (String) e.field(be, "be", "a", String.class);
                        int templateId = (Integer) e.field(be, "be", "a", int.class);
                        if (name != null && (name.toLowerCase().contains("kanata") || name.toLowerCase().contains("sau trường") || templateId == 0)) {
                            return templateId;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0; // Standard Kanata template ID in NSO is 0
    }

    /**
     * Checks if this character runs a solo cave (Hang 6x: Level 60-69).
     * Hang 6x requires going alone, without waiting for any party members.
     */
    public static boolean isSoloCave(int level) {
        return level >= 60 && level <= 69;
    }

    /**
     * Returns cave index in NPC Kanata menu:
     * NPC Kanata -> Menu 2: "Hoạt động sau trường"
     * 0 = Nhận thưởng (Rương hang động)
     * 1 = Cấp 35 (Level 30-39)
     * 2 = Cấp 45 (Level 40-49)
     * 3 = Cấp 55 (Level 50-59)
     * 4 = Cấp 65 (Level 60-69)
     * 5 = Cấp 75 (Level 70-89)
     * 6 = Cấp 95 (Level 90+)
     */
    public int getCaveOptionIndexForLevel(int level) {
        if (level < 40) return 1;
        if (level < 50) return 2;
        if (level < 60) return 3;
        if (level < 70) return 4;
        if (level < 90) return 5;
        return 6;
    }

    /**
     * Party Leader opens cave door at NPC Kanata.
     * Clicks NPC Kanata (packet 40) -> Menu 2 (Hoạt động sau trường) -> Option caveOpt (Cấp hang).
     */
    public void talkKanataOpenCave() {
        try {
            int kanataId = findKanataNpcId();
            LegacyEngine.LiveStats cur = e.liveStats();
            int level = cur != null ? cur.level() : 40;
            int caveOpt = getCaveOptionIndexForLevel(level);

            // 1. Thử click option UI nếu menu NPC Kanata đang mở trên màn hình
            var screen = e.screen();
            if (screen != null && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String lbl = opts.get(i).label();
                    if (lbl != null) {
                        String lower = lbl.toLowerCase(Locale.ROOT);
                        if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            break;
                        }
                    }
                }
                screen = e.screen();
                if (screen != null && screen.options() != null && !screen.options().isEmpty()) {
                    opts = screen.options();
                    String targetLevelStr = String.valueOf(level / 10 * 10 + 5);
                    for (int i = 0; i < opts.size(); i++) {
                        String lbl = opts.get(i).label();
                        if (lbl != null && (lbl.contains(targetLevelStr) || lbl.contains(String.valueOf(level / 10) + "x"))) {
                            e.choose(screen.revision(), i, "");
                            caveDoorOpenedTime = System.currentTimeMillis();
                            activeCaveOption = caveOpt;
                            e.notice("[HANG ĐỘNG] Trưởng nhóm đã click mở cửa hang động (Cấp " + level + ", mục " + caveOpt + ").");
                            return;
                        }
                    }
                }
            }

            // 2. Gửi packet trực tiếp tương tác NPC Kanata
            e.submit(() -> {
                e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, kanataId);
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(400);

            e.submit(() -> {
                // Menu 2: Hoạt động sau trường, Option caveOpt: Cấp hang (1-6)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 2, caveOpt);
            }).get(5, TimeUnit.SECONDS);

            caveDoorOpenedTime = System.currentTimeMillis();
            activeCaveOption = caveOpt;
            e.notice("[HANG ĐỘNG] Trưởng nhóm đã yêu cầu mở cửa hang động (Cấp " + level + ", mục " + caveOpt + ").");
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi mở cửa hang: " + t.getMessage());
        }
    }

    /**
     * Member or leader enters cave at NPC Kanata.
     */
    public void talkKanataEnterCave() {
        try {
            int kanataId = findKanataNpcId();
            LegacyEngine.LiveStats cur = e.liveStats();
            int level = cur != null ? cur.level() : 40;
            int caveOpt = activeCaveOption > 0 ? activeCaveOption : getCaveOptionIndexForLevel(level);

            // 1. Thử click option UI nếu menu NPC Kanata đang mở trên màn hình
            var screen = e.screen();
            if (screen != null && screen.options() != null && !screen.options().isEmpty()) {
                List<LegacyEngine.Option> opts = screen.options();
                for (int i = 0; i < opts.size(); i++) {
                    String lbl = opts.get(i).label();
                    if (lbl != null) {
                        String lower = lbl.toLowerCase(Locale.ROOT);
                        if (lower.contains("hoạt động sau trường") || lower.contains("sau trường") || lower.contains("hang động")) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            break;
                        }
                    }
                }
                screen = e.screen();
                if (screen != null && screen.options() != null && !screen.options().isEmpty()) {
                    opts = screen.options();
                    String targetLevelStr = String.valueOf(level / 10 * 10 + 5);
                    for (int i = 0; i < opts.size(); i++) {
                        String lbl = opts.get(i).label();
                        if (lbl != null && (lbl.contains(targetLevelStr) || lbl.contains(String.valueOf(level / 10) + "x"))) {
                            e.choose(screen.revision(), i, "");
                            Thread.sleep(300);
                            return;
                        }
                    }
                }
            }

            // 2. Gửi packet trực tiếp tương tác NPC Kanata
            e.submit(() -> {
                e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, kanataId);
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(300);

            e.submit(() -> {
                // Vào hang động: Menu 2 (Hoạt động sau trường), Option caveOpt (Cấp hang)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 2, caveOpt);
            }).get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    /**
     * Claims cave rewards chest at NPC Kanata.
     */
    public void talkKanataClaimChest() {
        try {
            // Giãn cách thời gian giữa các tài khoản khi ra nhận thưởng để tránh disconnect do gửi đồng thời
            Thread.sleep(300 + (long)(Math.random() * 500));

            int kanataId = findKanataNpcId();
            e.submit(() -> {
                e.call(null, "bP", "e", void.class, new Class<?>[]{int.class}, kanataId);
            }).get(3, TimeUnit.SECONDS);

            Thread.sleep(400);

            e.submit(() -> {
                // Rương hang động tại Kanata: Menu 2 (Hoạt động sau trường), Option 0 (Nhận thưởng)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 2, 0);
            }).get(5, TimeUnit.SECONDS);

            // Chờ bảng review phần thưởng hiện lên từ server và bấm xác nhận Đồng ý / Nhận thưởng
            long dialogDeadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < dialogDeadline) {
                Thread.sleep(250);
                var screen = e.screen();
                if (screen != null && screen.options() != null && !screen.options().isEmpty()) {
                    List<LegacyEngine.Option> opts = screen.options();
                    for (int i = 0; i < opts.size(); i++) {
                        String txt = opts.get(i).label();
                        if (txt != null) {
                            String lower = txt.toLowerCase(Locale.ROOT);
                            if (lower.contains("đồng ý") || lower.contains("nhận") || lower.contains("chọn") || lower.contains("ok") || opts.size() == 1) {
                                final int chosenIdx = i;
                                e.choose(screen.revision(), chosenIdx, "");
                                e.notice("[HANG ĐỘNG] Đã xác nhận nhận phần thưởng rương hang động!");
                                return;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Settings UI Form.
     */
    public void settingsForm() {
        Form form = new Form("Cài đặt hang động");

        ChoiceGroup enableGroup = new ChoiceGroup("Tự động đi hang:", 1);
        enableGroup.append("Bật (Đi 2 lần/ngày theo giờ)", null);
        enableGroup.append("Tắt tự động", null);
        enableGroup.setSelectedIndex(enabled ? 0 : 1, true);
        form.append(enableGroup);

        TextField tfTimes = new TextField("Khung giờ đi hang (2 mốc: 12:00,19:00)", scheduleTimes, 100, 0);
        form.append(tfTimes);

        ChoiceGroup roleGroup = new ChoiceGroup("Vai trò đi hang:", 1);
        roleGroup.append("Tự động theo NST", null);
        roleGroup.append("Trưởng nhóm (Mở cửa hang)", null);
        roleGroup.append("Thành viên (Vào theo nhóm)", null);
        roleGroup.setSelectedIndex(roleMode, true);
        form.append(roleGroup);

        TextField tfWait = new TextField("Chờ thành viên (giây, tối đa 30s):", String.valueOf(maxWaitSeconds), 5, 2);
        form.append(tfWait);

        form.append("Tiến độ hôm nay: " + cavesCompletedToday + "/2 lượt. Trạng thái: " + currentStep);

        Command saveCmd = new Command("Lưu", 4, 0);
        Command cancelCmd = new Command("Quay lại", 2, 2);
        form.addCommand(saveCmd);
        form.addCommand(cancelCmd);

        form.setCommandListener((cmd, disp) -> {
            try {
                if (cmd == saveCmd) {
                    boolean newEnabled = enableGroup.isSelected(0);
                    String newTimes = tfTimes.getString().trim();
                    int roleIdx = roleGroup.getSelectedIndex();
                    int newWait = 30;
                    try { newWait = Integer.parseInt(tfWait.getString().trim()); } catch (Throwable ignored) {}

                    this.enabled = newEnabled;
                    this.scheduleTimes = newTimes.isEmpty() ? "12:00,19:00" : newTimes;
                    this.roleMode = roleIdx;
                    this.isLeader = (roleIdx == 1);
                    this.maxWaitSeconds = Math.max(5, Math.min(120, newWait));
                    saveSettings();
                    e.notice("[HANG ĐỘNG] Đã lưu cài đặt Auto Hang động thành công.");
                }
                e.rootMenu();
            } catch (Throwable t) {
                e.notice("[HANG ĐỘNG] Lỗi lưu form: " + t.getMessage());
            }
        });

        e.display(form);
    }

    public synchronized void loadSettings() {
        try {
            byte[] bytes = e.record("CaveSettings");
            if (bytes == null) return;
            Properties p = new Properties();
            p.load(new ByteArrayInputStream(bytes));
            if (p.containsKey("enabled")) enabled = Boolean.parseBoolean(p.getProperty("enabled"));
            if (p.containsKey("scheduleTimes")) scheduleTimes = p.getProperty("scheduleTimes");
            if (p.containsKey("roleMode")) {
                roleMode = Integer.parseInt(p.getProperty("roleMode"));
                isLeader = (roleMode == 1);
            } else if (p.containsKey("isLeader")) {
                isLeader = Boolean.parseBoolean(p.getProperty("isLeader"));
                roleMode = isLeader ? 1 : 0;
            }
            if (p.containsKey("maxWaitSeconds")) maxWaitSeconds = Integer.parseInt(p.getProperty("maxWaitSeconds"));
            if (p.containsKey("cavesCompletedToday")) cavesCompletedToday = Integer.parseInt(p.getProperty("cavesCompletedToday"));
            if (p.containsKey("lastDayChecked")) lastDayChecked = Integer.parseInt(p.getProperty("lastDayChecked"));
        } catch (Throwable ignored) {}
    }

    public synchronized void saveSettings() {
        try {
            Properties p = new Properties();
            p.setProperty("enabled", String.valueOf(enabled));
            p.setProperty("scheduleTimes", scheduleTimes != null ? scheduleTimes : "12:00,19:00");
            p.setProperty("roleMode", String.valueOf(roleMode));
            p.setProperty("isLeader", String.valueOf(isLeader));
            p.setProperty("maxWaitSeconds", String.valueOf(maxWaitSeconds));
            p.setProperty("cavesCompletedToday", String.valueOf(cavesCompletedToday));
            p.setProperty("lastDayChecked", String.valueOf(lastDayChecked));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            p.store(out, "Cave Settings");
            e.record("CaveSettings", out.toByteArray());
        } catch (Throwable ignored) {}
    }
}
