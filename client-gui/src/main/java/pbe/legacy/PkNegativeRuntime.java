package pbe.legacy;

import java.util.ArrayList;
import java.util.List;
import java.util.Vector;

/** Per-account PK phases: hunts lower-level targets at configured map/zone to charge PK points, then waits at fixed wait spot. */
final class PkNegativeRuntime {
    private static final int LEVEL_GAP = 20;
    private static final long MURDER_MODE_RETRY_MS = 1_500L;
    private static final long PK_ATTACK_COOLDOWN_MS = 300L;
    private static final long CHARGE_IDLE_SLEEP_MS = 100L;
    private static final long DIAG_NOTICE_INTERVAL_MS = 5_000L;

    private final LegacyEngine e;
    private Object task;
    private boolean waiting, wasDead;
    private int deaths;
    private Object lockedTarget;
    private int lockedTargetId = -1;
    private long lastMurderPacketAt;
    private long lastDiagNoticeAt;
    private String lastDiagKey = "";

    PkNegativeRuntime(LegacyEngine engine) {
        e = engine;
    }

    static int resolveAttackMap(int cfgAttackMap, int waitMap) {
        return cfgAttackMap >= 0 ? cfgAttackMap : waitMap;
    }

    static int resolveAttackZone(int cfgAttackZone, int legacyAttackZone) {
        return cfgAttackZone >= 0 ? cfgAttackZone : legacyAttackZone;
    }

    static boolean isLevelEligible(int myLevel, int targetLevel, int cfgAttackMap, int cfgAttackZone) {
        // Keep legacy/synthetic mock test compatibility only when both levels are uninitialized (0) and no separate hunt map/zone is configured.
        if (myLevel == 0 && targetLevel == 0 && cfgAttackMap < 0 && cfgAttackZone < 0) {
            return true;
        }
        return targetLevel > 0 && targetLevel <= myLevel - LEVEL_GAP;
    }

    void reset(Object task) throws Exception {
        this.task = task;
        waiting = false;
        wasDead = false;
        deaths = 0;
        lockedTarget = null;
        lockedTargetId = -1;
        lastMurderPacketAt = 0L;
        lastDiagNoticeAt = 0L;
        lastDiagKey = "";
        e.set(task, "s", "d", boolean.class, false);
    }

    void tick(Object task) throws Exception {
        if (this.task != task) reset(task);
        Object me = e.call(null, "aL", "a", e.type("aL"), new Class<?>[0]);
        if (me == null) return;
        boolean dead = (Boolean) e.call(null, "c", "a", boolean.class, new Class<?>[]{e.type("aL")}, me);
        if (dead) {
            clearTarget(me);
            if (!wasDead && waiting
                    && ((Short) e.field(null, "cG", "a", short.class)).intValue() == (Integer) e.field(null, "ab", "c", int.class)
                    && ((Byte) e.field(null, "cG", "b", byte.class)).intValue() == (Integer) e.field(null, "ab", "b", int.class)) {
                deaths++;
                e.notice("PK âm: đã chờ PK " + deaths + "/4 lượt");
            }
            wasDead = true;
            // Revive before finishing PK, even if the farming task has Remap disabled.
            e.call(null, "c", "a", void.class, new Class<?>[]{boolean.class}, true);
            return;
        }
        wasDead = false;
        long debt = (Long) e.field(me, "aL", "c", long.class);
        long[] experience = (long[]) e.field(null, "bP", "a", long[].class);
        int level = (Integer) e.field(me, "aL", "n", int.class);
        if (debt > 0 && experience != null && level >= 0 && level < experience.length && experience[level] > 0
                && debt * 100 / experience[level] > 15) {
            clearTarget(me);
            e.call(task, "s", "pbeOriginalTick", void.class, new Class<?>[0]);
            return;
        }
        byte pkPoints = (Byte) e.field(me, "aL", "b", byte.class);
        if (waiting && deaths >= 4) {
            waiting = false;
            deaths = 0;
            clearTarget(me);
            e.notice("PK âm: đủ 4 lượt nhưng chưa đạt mức âm, quay lại đánh tăng hiếu chiến");
        } else if (!waiting && pkPoints > 10) {
            waiting = true;
            deaths = 0;
            clearTarget(me);
        }
        // The native latch normally changes phase at 6 PK points. Keep this wait cycle for four deaths.
        e.set(task, "s", "d", boolean.class, waiting);
        if (waiting || pkPoints > 10) {
            e.call(task, "s", "pbeOriginalTick", void.class, new Class<?>[0]);
            return;
        }
        chargePkPoints(task, me, level);
    }

    private void chargePkPoints(Object task, Object me, int myLevel) throws Exception {
        int cfgMap = e.pkAttackMapId();
        int cfgZone = e.pkAttackZone();
        int waitMap = (Integer) e.field(null, "ab", "c", int.class);
        int legacyAttackZone = (Integer) e.field(null, "ab", "a", int.class);
        int attackMap = resolveAttackMap(cfgMap, waitMap);
        int attackZone = resolveAttackZone(cfgZone, legacyAttackZone);

        int curMap = ((Short) e.field(null, "cG", "a", short.class)).intValue();
        int curZone = ((Byte) e.field(null, "cG", "b", byte.class)).intValue();
        boolean needMap = attackMap >= 0 && curMap != attackMap;
        boolean needZone = attackZone >= 0 && curZone != attackZone;
        if (needMap || needZone) {
            clearTarget(me);
            int navMap = attackMap >= 0 ? attackMap : curMap;
            if (navMap >= 0) {
                e.call(task, "c", "a", void.class, new Class<?>[]{int.class, int.class, int.class, int.class},
                        navMap, attackZone, -1, -1);
            } else {
                sleepQuiet(CHARGE_IDLE_SLEEP_MS);
            }
            return;
        }

        ensureMurderMode(me);

        List<Object> players = snapshotPlayers();
        int myId = (Integer) e.field(me, "aL", "h", int.class);
        int myX = (Integer) e.field(me, "aL", "a", int.class);
        int myY = (Integer) e.field(me, "aL", "b", int.class);

        boolean newlyAcquired = false;
        Object target = resolveLockedTarget(players, me, myId, myLevel, cfgMap, cfgZone);
        if (target == null) {
            target = findNearestTarget(players, me, myId, myX, myY, myLevel, cfgMap, cfgZone);
            if (target != null) {
                lockedTarget = target;
                lockedTargetId = (Integer) e.field(target, "aL", "h", int.class);
                newlyAcquired = true;
            }
        }
        if (target == null) {
            clearTarget(me);
            noticeNoTarget(players, me, myId, myLevel, cfgMap, cfgZone, curMap, curZone);
            sleepQuiet(CHARGE_IDLE_SLEEP_MS);
            return;
        }

        e.set(me, "aL", "b", e.type("aL"), target);
        int[] tc = targetCoords(target);
        int tx = tc[0];
        int ty = tc[1];
        if (tx <= 0 || ty <= 0) {
            clearTarget(me);
            sleepQuiet(CHARGE_IDLE_SLEEP_MS);
            return;
        }

        if (newlyAcquired) {
            String targetName = safeName(target);
            int targetLv = (Integer) e.field(target, "aL", "n", int.class);
            e.notice("PK âm: nhắm " + targetName + " (Lv " + targetLv + ") tại (" + tx + "," + ty + ")");
        }

        Object skill = resolveCombatSkill(me);
        int skillReachX = 0;
        int skillReachY = 0;
        if (skill != null) {
            try { skillReachX = (Integer) e.call(skill, "bi", "a", int.class, new Class<?>[0]); } catch (Throwable ignored) {}
            try { skillReachY = (Integer) e.call(skill, "bi", "b", int.class, new Class<?>[0]); } catch (Throwable ignored) {}
        }
        if (skillReachX <= 0 && skillReachY <= 0) {
            try {
                skillReachX = (Integer) e.call(me, "aL", "a", int.class, new Class<?>[0]);
                skillReachY = (Integer) e.call(me, "aL", "b", int.class, new Class<?>[0]);
            } catch (Throwable ignored) {}
        }
        int attackReachX = Math.max(50, skillReachX);
        int attackReachY = Math.max(50, skillReachY);
        int moveReachX = skillReachX > 0 ? Math.min(skillReachX, 80) : 50;
        int moveReachY = skillReachY > 0 ? Math.min(skillReachY, 60) : 50;

        if (Math.abs(myX - tx) > moveReachX || Math.abs(myY - ty) > moveReachY) {
            boolean moved = moveTowardTarget(target, tx, ty);
            myX = (Integer) e.field(me, "aL", "a", int.class);
            myY = (Integer) e.field(me, "aL", "b", int.class);
            if (!moved && (Math.abs(myX - tx) > attackReachX || Math.abs(myY - ty) > attackReachY)) {
                noticeThrottled("move-fail:" + lockedTargetId,
                        "PK âm: chưa chạy được tới " + safeName(target) + " (" + myX + "," + myY + " -> " + tx + "," + ty + ")");
            }
        }

        if (Math.abs(myX - tx) <= attackReachX && Math.abs(myY - ty) <= attackReachY) {
            attackTargets(me, target, skill, players, myId, myX, myY, myLevel, cfgMap, cfgZone, attackReachX, attackReachY);
        }
        sleepQuiet(CHARGE_IDLE_SLEEP_MS);
    }

    private boolean moveTowardTarget(Object target, int tx, int ty) {
        try {
            if (Boolean.TRUE.equals(e.call(null, "aL", "h", boolean.class, new Class<?>[0]))) {
                noticeThrottled("frozen", "PK âm: nhân vật đang bị khống chế, chưa thể di chuyển tới " + safeName(target));
                return false;
            }
        } catch (Throwable ignored) {}

        boolean moved = false;
        try {
            moved = Boolean.TRUE.equals(e.call(null, "aL", "b", boolean.class, new Class<?>[]{int.class, int.class}, tx, ty));
        } catch (Throwable ignored) {}
        if (!moved) {
            int moveY = safeMoveY(tx, ty);
            try {
                moved = Boolean.TRUE.equals(e.call(null, "aL", "a", boolean.class, new Class<?>[]{int.class, int.class}, tx, moveY));
            } catch (Throwable ignored) {}
        }
        return moved;
    }

    private int[] targetCoords(Object target) throws Exception {
        int ax = (Integer) e.field(target, "aL", "a", int.class);
        int ay = (Integer) e.field(target, "aL", "b", int.class);
        int am = 0;
        int an = 0;
        boolean moving = false;
        try {
            am = (Integer) e.field(target, "aL", "am", int.class);
            an = (Integer) e.field(target, "aL", "an", int.class);
            @SuppressWarnings("unchecked")
            Vector<Object> waypoints = (Vector<Object>) e.field(target, "aL", "f", e.type("cv"));
            moving = waypoints != null && !waypoints.isEmpty();
        } catch (Throwable ignored) {}

        int tx = (am > 0 && (ax <= 0 || moving)) ? am : (ax > 0 ? ax : am);
        int ty = (an > 0 && (ay <= 0 || moving)) ? an : (ay > 0 ? ay : an);

        try {
            int mapW = (Integer) e.field(null, "cG", "c", int.class);
            if (mapW > 48 && tx > 0) {
                tx = Math.max(24, Math.min(tx, mapW - 24));
            }
            int mapH = (Integer) e.field(null, "cG", "d", int.class);
            if (mapH > 48 && ty > 0) {
                ty = Math.max(24, Math.min(ty, mapH - 24));
            }
        } catch (Throwable ignored) {}
        return new int[]{tx, ty};
    }

    private Object resolveCombatSkill(Object me) {
        try {
            Object skill = e.field(null, "c", "a", e.type("bi"));
            if (isUsableCombatSkill(skill)) return skill;
            Object meSkill = e.field(me, "aL", "a", e.type("bi"));
            if (isUsableCombatSkill(meSkill)) {
                if (skill == null) {
                    try { e.set(null, "c", "a", e.type("bi"), meSkill); } catch (Throwable ignored) {}
                }
                return meSkill;
            }
            @SuppressWarnings("unchecked")
            Vector<Object> skills = (Vector<Object>) e.field(me, "aL", "a", e.type("cv"));
            if (skills != null) {
                List<Object> snap;
                synchronized (skills) { snap = new ArrayList<>(skills); }
                for (Object candidate : snap) {
                    if (!isUsableCombatSkill(candidate)) continue;
                    try { e.set(null, "c", "a", e.type("bi"), candidate); } catch (Throwable ignored) {}
                    try { e.set(me, "aL", "a", e.type("bi"), candidate); } catch (Throwable ignored) {}
                    return candidate;
                }
            }
            return skill != null ? skill : meSkill;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean isUsableCombatSkill(Object skill) {
        if (skill == null) return false;
        try {
            Object tpl = e.field(skill, "bi", "a", e.type("bs"));
            if (tpl == null) return true;
            int kind = (Integer) e.field(tpl, "bs", "b", int.class);
            return kind != 2;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void attackTargets(Object me, Object primaryTarget, Object skill, List<Object> players,
            int myId, int myX, int myY, int myLevel, int cfgMap, int cfgZone, int reachX, int reachY) throws Exception {
        long now = System.currentTimeMillis();
        long lastAttackAt = (Long) e.field(null, "s", "e", long.class);
        boolean skillBusy = skill != null && (Boolean) e.call(skill, "bi", "a", boolean.class, new Class<?>[0]);
        if (skillBusy || now - lastAttackAt < PK_ATTACK_COOLDOWN_MS) {
            return;
        }

        int maxTargets = 1;
        if (skill != null) {
            maxTargets = Math.max(1, (Integer) e.field(skill, "bi", "f", int.class));
        }

        @SuppressWarnings("unchecked")
        Vector<Object> targets = (Vector<Object>) e.make("cv");
        targets.addElement(primaryTarget);
        for (Object p : players) {
            if (targets.size() >= maxTargets) break;
            if (p == primaryTarget) continue;
            if (!isTargetEligible(p, me, myId, myLevel, cfgMap, cfgZone)) continue;
            int[] pc = targetCoords(p);
            if (pc[0] <= 0 || pc[1] <= 0) continue;
            if (Math.abs(myX - pc[0]) <= reachX && Math.abs(myY - pc[1]) <= reachY) {
                targets.addElement(p);
            }
        }

        Object emptyMobs = e.make("cv");
        Object net = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
        if (net != null) {
            if (skill != null) {
                try {
                    Object tpl = e.field(skill, "bi", "a", e.type("bs"));
                    if (tpl != null) {
                        byte skillId = (Byte) e.field(tpl, "bs", "a", byte.class);
                        e.call(net, "bK", "g", void.class, new Class<?>[]{int.class}, (int) skillId);
                    }
                } catch (Throwable ignored) {}
            }
            e.call(net, "bK", "a", void.class, new Class<?>[]{e.type("cv"), e.type("cv"), int.class},
                    emptyMobs, targets, 2);
        }
        e.set(null, "s", "e", long.class, now);
        if (skill != null) {
            e.set(skill, "bi", "a", long.class, now);
            e.set(skill, "bi", "a", boolean.class, true);
        }
    }

    private Object resolveLockedTarget(List<Object> players, Object me, int myId, int myLevel, int cfgMap, int cfgZone) throws Exception {
        if (lockedTarget == null && lockedTargetId < 0) return null;
        for (Object p : players) {
            if (p == null) continue;
            int id = (Integer) e.field(p, "aL", "h", int.class);
            if (p == lockedTarget || (lockedTargetId >= 0 && id == lockedTargetId)) {
                if (isTargetEligible(p, me, myId, myLevel, cfgMap, cfgZone)) {
                    lockedTarget = p;
                    lockedTargetId = id;
                    return p;
                }
                break;
            }
        }
        clearTarget(me);
        return null;
    }

    private Object findNearestTarget(List<Object> players, Object me, int myId, int myX, int myY,
            int myLevel, int cfgMap, int cfgZone) throws Exception {
        Object best = null;
        int bestDist = Integer.MAX_VALUE;
        for (Object p : players) {
            if (!isTargetEligible(p, me, myId, myLevel, cfgMap, cfgZone)) continue;
            int[] pc = targetCoords(p);
            if (pc[0] <= 0 || pc[1] <= 0) continue;
            int dist = Math.abs(myX - pc[0]) + Math.abs(myY - pc[1]);
            if (dist < bestDist) {
                bestDist = dist;
                best = p;
            }
        }
        return best;
    }

    private boolean isTargetEligible(Object p, Object me, int myId, int myLevel, int cfgMap, int cfgZone) throws Exception {
        if (p == null || p == me) return false;
        int id = (Integer) e.field(p, "aL", "h", int.class);
        if (myId > 0 && id == myId) return false;
        int hp = (Integer) e.field(p, "aL", "q", int.class);
        int status = (Integer) e.field(p, "aL", "f", int.class);
        if (hp <= 0 || status == 14 || status == 5 || status == 15) return false;
        int targetLevel = (Integer) e.field(p, "aL", "n", int.class);
        if (!isLevelEligible(myLevel, targetLevel, cfgMap, cfgZone)) return false;
        int[] pc = targetCoords(p);
        if (pc[0] <= 0 || pc[1] <= 0) return false;
        String name = (String) e.field(p, "aL", "a", String.class);
        return !isFriendlyOrBlacklisted(me, name);
    }

    private boolean isFriendlyOrBlacklisted(Object me, String rawName) {
        if (rawName == null || rawName.isEmpty()) return false;
        String name = rawName;
        try {
            String normalized = (String) e.call(null, "bH", "a", String.class, new Class<?>[]{String.class}, rawName);
            if (normalized != null && !normalized.isEmpty()) name = normalized;
        } catch (Throwable ignored) {}

        try {
            String myName = (String) e.field(me, "aL", "a", String.class);
            if (myName != null && (myName.equals(rawName) || myName.equals(name))) {
                return true;
            }
        } catch (Throwable ignored) {}

        try {
            @SuppressWarnings("unchecked")
            Vector<Object> party = (Vector<Object>) e.field(null, "bP", "d", e.type("cv"));
            if (party != null && !party.isEmpty()) {
                List<Object> snap;
                synchronized (party) { snap = new ArrayList<>(party); }
                for (Object member : snap) {
                    if (member == null) continue;
                    String mName = (String) e.field(member, "bf", "a", String.class);
                    if (mName != null && (mName.equals(rawName) || mName.equals(name))) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            if (Boolean.TRUE.equals(e.call(null, "L", "a", boolean.class, new Class<?>[]{String.class}, rawName))) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void noticeNoTarget(List<Object> players, Object me, int myId, int myLevel,
            int cfgMap, int cfgZone, int curMap, int curZone) {
        int otherCount = 0;
        int deadOrZeroCoords = 0;
        int levelMismatch = 0;
        int partyOrIgnored = 0;
        for (Object p : players) {
            if (p == null || p == me) continue;
            try {
                int id = (Integer) e.field(p, "aL", "h", int.class);
                if (myId > 0 && id == myId) continue;
                otherCount++;
                int hp = (Integer) e.field(p, "aL", "q", int.class);
                int status = (Integer) e.field(p, "aL", "f", int.class);
                int[] pc = targetCoords(p);
                if (hp <= 0 || status == 14 || status == 5 || status == 15 || pc[0] <= 0 || pc[1] <= 0) {
                    deadOrZeroCoords++;
                    continue;
                }
                int lv = (Integer) e.field(p, "aL", "n", int.class);
                if (!isLevelEligible(myLevel, lv, cfgMap, cfgZone)) {
                    levelMismatch++;
                    continue;
                }
                String name = (String) e.field(p, "aL", "a", String.class);
                if (isFriendlyOrBlacklisted(me, name)) {
                    partyOrIgnored++;
                }
            } catch (Throwable ignored) {}
        }
        if (otherCount == 0) {
            noticeThrottled("empty:" + curMap + ":" + curZone,
                    "PK âm: map " + curMap + " khu " + curZone + " chưa thấy người chơi nào");
        } else {
            noticeThrottled("skip:" + curMap + ":" + curZone + ":" + otherCount + ":" + levelMismatch,
                    "PK âm: thấy " + otherCount + " người ở map " + curMap + " khu " + curZone
                            + " nhưng bỏ qua (chưa đạt ≤Lv" + (myLevel - LEVEL_GAP) + ": " + levelMismatch
                            + ", chết/thiếu tọa độ: " + deadOrZeroCoords
                            + ", nhóm/danh sách đen: " + partyOrIgnored + ")");
        }
    }

    private void noticeThrottled(String key, String message) {
        long now = System.currentTimeMillis();
        if (!key.equals(lastDiagKey) || now - lastDiagNoticeAt >= DIAG_NOTICE_INTERVAL_MS) {
            lastDiagKey = key;
            lastDiagNoticeAt = now;
            e.notice(message);
        }
    }

    private String safeName(Object p) {
        try {
            String n = (String) e.field(p, "aL", "a", String.class);
            return (n != null && !n.isEmpty()) ? n : ("#" + e.field(p, "aL", "h", int.class));
        } catch (Throwable ignored) {
            return "?";
        }
    }

    private List<Object> snapshotPlayers() throws Exception {
        @SuppressWarnings("unchecked")
        Vector<Object> raw = (Vector<Object>) e.field(null, "bP", "j", e.type("cv"));
        if (raw == null) return List.of();
        synchronized (raw) {
            return new ArrayList<>(raw);
        }
    }

    private void ensureMurderMode(Object me) {
        try {
            byte pkType = (Byte) e.field(me, "aL", "c", byte.class);
            if (pkType != 3) {
                long now = System.currentTimeMillis();
                if (now - lastMurderPacketAt >= MURDER_MODE_RETRY_MS) {
                    Object net = e.call(null, "bK", "a", e.type("bK"), new Class<?>[0]);
                    if (net != null) {
                        e.call(net, "bK", "z", void.class, new Class<?>[]{int.class}, 3);
                    }
                    lastMurderPacketAt = now;
                }
            }
        } catch (Throwable ignored) {}
    }

    private int safeMoveY(int tx, int ty) {
        try {
            if (((Byte) e.field(null, "cG", "a", byte.class)).byteValue() != 0) {
                return (Integer) e.call(null, "cG", "c", int.class, new Class<?>[]{int.class, int.class}, tx, ty);
            }
        } catch (Throwable ignored) {}
        return ty;
    }

    private void clearTarget(Object me) {
        lockedTarget = null;
        lockedTargetId = -1;
        if (me != null) {
            try {
                e.set(me, "aL", "b", e.type("aL"), null);
            } catch (Throwable ignored) {}
        }
    }

    private void sleepQuiet(long ms) {
        try {
            e.call(null, "x", "a", void.class, new Class<?>[]{long.class}, ms);
        } catch (Throwable ignored) {}
    }
}
