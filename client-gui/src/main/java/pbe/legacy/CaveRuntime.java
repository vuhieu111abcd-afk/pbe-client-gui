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
    private volatile int maxWaitSeconds = 30; // Chờ thành viên tối đa 30s
    private volatile boolean running = false;
    private volatile String currentStep = "Chưa chạy";
    private volatile int cavesCompletedToday = 0;
    private volatile int lastDayChecked = -1;
    private final Set<String> triggeredToday = Collections.synchronizedSet(new HashSet<>());
    private volatile Thread executionThread;

    // State preserved during cave sequence
    private volatile int savedFarmMap = -1;
    private volatile int savedFarmZone = -1;
    private volatile String savedFarmCommand = "";

    // Shared coordination state across sessions in the same VM
    private static final Map<String, CaveRuntime> ACTIVE_RUNTIMES = new ConcurrentHashMap<>();
    private static volatile long caveDoorOpenedTime = 0;
    private static volatile String activeLeaderName = "";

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

    public boolean isLeader() { return isLeader; }
    public void setLeader(boolean leader) {
        this.isLeader = leader;
        saveSettings();
        e.notice("[HANG ĐỘNG] Vai trò hang động: " + (leader ? "TRƯỞNG NHÓM (Mở cửa hang)" : "THÀNH VIÊN (Vào theo nhóm)"));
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
            // 1. Đang lọc đồ, đập đồ riêng tại làng
            if (e.gear() != null && e.gear().isPausingAuto()) return true;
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
     * Checks explicit setting, or NST auto party leader (A.t == 0 or matching A.a).
     */
    public boolean detectIsLeader() {
        if (isLeader) return true;
        try {
            // Check NST Auto nhóm setting in A.class
            int nstRole = (Integer) e.field(null, "A", "t", int.class);
            if (nstRole == 0) return true; // 0 = Trưởng nhóm trong Form D
            String leaderName = (String) e.field(null, "A", "a", String.class);
            LegacyEngine.LiveStats me = e.liveStats();
            if (me != null && leaderName != null && !leaderName.isEmpty() && leaderName.equalsIgnoreCase(me.name())) {
                return true;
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
            // 1. Lưu lại map farm, khu farm và lệnh auto ban đầu
            currentStep = "Lưu trạng thái farm ban đầu";
            LegacyEngine.LiveStats cur = e.liveStats();
            if (cur == null || cur.mapId() < 0) {
                e.notice("[HANG ĐỘNG] Không xác định được vị trí nhân vật hiện tại.");
                running = false;
                return;
            }
            savedFarmMap = e.resumeMapId() >= 0 ? e.resumeMapId() : cur.mapId();
            savedFarmZone = e.resumeZone() >= 0 ? e.resumeZone() : cur.zone();
            savedFarmCommand = e.autoTaskCommand();
            if (savedFarmCommand.isEmpty()) savedFarmCommand = "ts";

            e.notice(String.format("[HANG ĐỘNG] Bắt đầu tiến trình. Map farm: %d, Khu: %d, Lệnh: '%s'.",
                    savedFarmMap, savedFarmZone, savedFarmCommand));

            // Tắt auto farm hiện tại
            e.legacyCommand("p");
            Thread.sleep(400);

            // 2. Di chuyển về Trường Haruna (map 27)
            currentStep = "Đang chạy về Trường Haruna (map 27)";
            e.notice("[HANG ĐỘNG] Đang di chuyển về Trường Haruna...");
            e.legacyCommand("hr");
            if (!e.waitForLocation(27, -1)) {
                e.legacyCommand("gm 27");
                if (!e.waitForLocation(27, -1)) {
                    e.notice("[HANG ĐỘNG] Không thể di chuyển đến Trường Haruna (map 27).");
                    running = false;
                    return;
                }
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
                Thread.sleep(1500);
                talkKanataEnterCave();
                Thread.sleep(2000);

            } else if (amLeader) {
                activeLeaderName = myName;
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
                e.notice("[HANG ĐỘNG] Vai trò: THÀNH VIÊN. Đang chờ trưởng nhóm mở cửa hang động...");
                // Thành viên chờ trưởng nhóm mở cửa hang
                long waitLeaderDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(3);
                while (running && !e.isClosed() && System.currentTimeMillis() < waitLeaderDeadline) {
                    if (caveDoorOpenedTime > 0 && (System.currentTimeMillis() - caveDoorOpenedTime) < TimeUnit.MINUTES.toMillis(2)) {
                        break;
                    }
                    // Kiểm tra nếu nhân vật đã vào hang
                    if (isInCaveMap()) break;
                    Thread.sleep(1000);
                }
            }

            // 5. Vào hang động tại NPC Kanata
            currentStep = "Vào hang động";
            talkKanataEnterCave();
            Thread.sleep(2000);

            // Chờ nhân vật vào map hang
            long enterDeadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30);
            while (running && !e.isClosed() && System.currentTimeMillis() < enterDeadline) {
                if (isInCaveMap()) break;
                talkKanataEnterCave();
                Thread.sleep(2000);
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
            // Tự động chuyển phòng qua cG.c, giám sát boss cuối hoặc thời gian còn ~10s
            long caveMaxDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(30);
            long countdownEndApprox = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(29) + TimeUnit.SECONDS.toMillis(50);

            while (running && !e.isClosed() && isInCaveMap() && System.currentTimeMillis() < caveMaxDeadline) {
                Thread.sleep(1000);

                if (e.isDead()) {
                    e.reviveIfDead();
                }

                // Kiểm tra nếu gần hết giờ (còn tầm 10s trước khi hết 30 phút)
                if (System.currentTimeMillis() >= countdownEndApprox) {
                    e.notice("[HANG ĐỘNG] Sắp hết thời gian đếm ngược (còn ~10s). Tắt tàn sát để tránh mở tiếp.");
                    e.legacyCommand("p");
                    break;
                }

                // Kiểm tra nếu đang ở phòng cuối và đã diệt xong Boss / Thủ lĩnh
                if (isFinalCaveRoom() && isRoomCleared()) {
                    e.notice("[HANG ĐỘNG] Đã tiêu diệt xong Thủ lĩnh / Boss hang động! Tắt tàn sát.");
                    e.legacyCommand("p");
                    break;
                }
            }

            // Tắt auto tàn sát trong hang
            e.legacyCommand("p");
            Thread.sleep(500);

            // 8. Chờ ra ngoài Trường Haruna (map 27)
            currentStep = "Chờ ra ngoài Haruna nhận thưởng";
            long exitDeadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2);
            while (running && !e.isClosed() && isInCaveMap() && System.currentTimeMillis() < exitDeadline) {
                Thread.sleep(1000);
            }

            // Đảm bảo nhân vật đã về lại Haruna (map 27)
            if (!e.waitForLocation(27, -1)) {
                e.legacyCommand("hr");
                e.waitForLocation(27, -1);
            }

            // 9. Gặp NPC Kanata nhận phần thưởng rương hang động
            currentStep = "Gặp NPC Kanata nhận rương hang động";
            e.notice("[HANG ĐỘNG] Đã ra khỏi hang. Đang gặp NPC Kanata để nhận rương hang động...");
            talkKanataClaimChest();
            Thread.sleep(2000);

            cavesCompletedToday++;
            saveSettings();
            e.notice(String.format("[HANG ĐỘNG] Đã hoàn thành lượt đi hang %d/2 hôm nay!", cavesCompletedToday));

            // 10. Khôi phục trạng thái up ban đầu
            returnToOriginalFarm();

            currentStep = "Hoàn tất lượt hang động";
            e.notice("[HANG ĐỘNG] Hoàn tất lượt đi hang động!");

        } catch (InterruptedException ignored) {
            e.notice("[HANG ĐỘNG] Tiến trình bị ngắt.");
        } catch (Throwable t) {
            e.notice("[HANG ĐỘNG] Lỗi tiến trình hang động: " + t.getMessage());
        } finally {
            running = false;
        }
    }

    private void returnToOriginalFarm() {
        try {
            currentStep = String.format("Quay lại map treo ban đầu: Map %d, Khu %d", savedFarmMap, savedFarmZone);
            e.notice(String.format("[HANG ĐỘNG] Đang quay lại map treo %d, khu %d...", savedFarmMap, savedFarmZone));
            e.legacyCommand("gm " + savedFarmMap);
            if (e.waitForLocation(savedFarmMap, -1)) {
                e.legacyCommand("k " + savedFarmZone);
                e.waitForLocation(savedFarmMap, savedFarmZone);
                Thread.sleep(500);
                e.command(savedFarmCommand);
                e.notice(String.format("[HANG ĐỘNG] Đã khôi phục tác vụ '%s' tại map %d khu %d!",
                        savedFarmCommand, savedFarmMap, savedFarmZone));
            }
        } catch (Throwable ignored) {}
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
     * Finds NPC Kanata template ID dynamically in current map, fallback to 31.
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
                        if (name != null && (name.toLowerCase().contains("kanata") || name.toLowerCase().contains("sau trường") || templateId == 31)) {
                            return templateId;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 31; // Standard Kanata template ID in NSO
    }

    /**
     * Checks if this character runs a solo cave (Hang 6x: Level 60-69).
     * Hang 6x requires going alone, without waiting for any party members.
     */
    public static boolean isSoloCave(int level) {
        return level >= 60 && level <= 69;
    }

    /**
     * Returns cave index according to leader level:
     * 0 = Hang 3x (30-39)
     * 1 = Hang 4x (40-49)
     * 2 = Hang 5x (50-59)
     * 3 = Hang 6x (60-69)
     * 4 = Hang 7x (70-89)
     * 5 = Hang 9x (90+)
     */
    public int getCaveOptionIndexForLevel(int level) {
        if (level < 40) return 0;
        if (level < 50) return 1;
        if (level < 60) return 2;
        if (level < 70) return 3;
        if (level < 90) return 4;
        return 5;
    }

    /**
     * Party Leader opens cave door at NPC Kanata.
     */
    public void talkKanataOpenCave() {
        try {
            int kanataId = findKanataNpcId();
            LegacyEngine.LiveStats cur = e.liveStats();
            int level = cur != null ? cur.level() : 40;
            int caveOpt = getCaveOptionIndexForLevel(level);

            e.submit(() -> {
                // bP.a(npcTemplateId, menuIndex, optionIndex)
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 0, caveOpt);
            }).get(5, TimeUnit.SECONDS);
            e.notice("[HANG ĐỘNG] Trưởng nhóm đã yêu cầu mở cửa hang động (Cấp " + level + ").");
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
            e.submit(() -> {
                // Vào hang động thường là menu 0, option 0 hoặc option 1
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 0, 0);
            }).get(5, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    /**
     * Claims cave rewards chest at NPC Kanata.
     */
    public void talkKanataClaimChest() {
        try {
            int kanataId = findKanataNpcId();
            e.submit(() -> {
                // Rương hang động tại Kanata
                e.call(null, "bP", "a", void.class, new Class<?>[]{int.class, int.class, int.class}, kanataId, 1, 0);
            }).get(5, TimeUnit.SECONDS);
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
        roleGroup.setSelectedIndex(isLeader ? 1 : 0, true);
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
                    boolean newLeader = roleIdx == 1;
                    int newWait = 30;
                    try { newWait = Integer.parseInt(tfWait.getString().trim()); } catch (Throwable ignored) {}

                    this.enabled = newEnabled;
                    this.scheduleTimes = newTimes.isEmpty() ? "12:00,19:00" : newTimes;
                    this.isLeader = newLeader;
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
            if (p.containsKey("isLeader")) isLeader = Boolean.parseBoolean(p.getProperty("isLeader"));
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
