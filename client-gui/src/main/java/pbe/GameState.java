package pbe;

import java.io.*;
import java.util.*;

/** Owned by one connection; accessed under its AccountSession monitor. */
final class GameState {
    record CharacterInfo(String name, String school, int level) { @Override public String toString() { return name + " · Lv " + level + " · " + school; } }
    record ItemTemplate(int id, int type, String name, String description, int level, int icon) {
        boolean upgraded(boolean initial) { return type <= 15 || type == 34 || (initial && type >= 29 && type <= 33); }
    }
    record Item(int slot, int id, String name, int quantity, boolean locked, boolean expires, int upgrade, int type) {}
    record Skill(int id, int templateId, String name, int point, int mana, int cooldown) {}
    record Entity(int id, String kind, String name, int x, int y, int hp) {}
    record Zone(int id, int players, int groups) {}
    record View(String name, String clan, int hp, int maxHp, int mp, int maxMp, long exp,
                int coin, int yen, int gold, String map, int zone, int x, int y,
                boolean characterReady, boolean mapReady, boolean inventoryReady, long inventoryRevision,
                List<CharacterInfo> characters, List<Item> bag, List<Skill> skills, List<Entity> entities,
                List<Zone> zones, List<String> menu, long menuRevision, String notice, int templates) {}
    record MapTemplates(Map<Integer, String> npcs, Map<Integer, String> mobs) {}
    Map<Integer, ItemTemplate> items = Map.of();
    Map<Integer, Skill> skillTemplates = Map.of();
    Map<Integer, String> npcs = Map.of(), mobs = Map.of();
    List<CharacterInfo> characters = List.of();
    final TreeMap<Integer, Item> bag = new TreeMap<>();
    List<Skill> skills = List.of();
    List<Entity> entities = List.of();
    List<Zone> zones = List.of();
    List<String> menu = List.of();
    String name = "", clan = "", map = "", notice = "";
    int hp, maxHp, mp, maxMp, coin, yen, gold, zone, x, y, bagCapacity, charId;
    long exp, inventoryRevision, menuRevision;
    private long[] experienceRequirements = new long[0];
    boolean characterReady, mapReady, inventoryReady;

    View view() {
        return new View(name, clan, hp, maxHp, mp, maxMp, exp, coin, yen, gold, map, zone, x, y,
            characterReady, mapReady, inventoryReady, inventoryRevision, characters, List.copyOf(bag.values()),
            skills, entities, zones, menu, menuRevision, notice, items.size());
    }
    static void end(DataInputStream in) throws IOException {
        if (in.available() != 0) throw new IOException("Schema còn " + in.available() + " byte chưa hiểu");
    }
    static long[] parseExperienceRequirements(DataInputStream in) throws IOException {
        in.readUnsignedByte(); // Data version.
        for (int i = 0; i < 5; i++) {
            int size = in.readInt();
            if (size < 0 || size > in.available()) throw new IOException("Invalid resource size");
            in.skipNBytes(size);
        }
        int groups = in.readUnsignedByte();
        for (int i = 0; i < groups; i++) in.skipNBytes(in.readUnsignedByte() * 2L);
        long[] requirements = new long[in.readUnsignedByte()];
        for (int i = 0; i < requirements.length; i++) {
            requirements[i] = in.readLong();
            if (requirements[i] < 0) throw new IOException("Invalid experience requirement");
        }
        return requirements;
        // Remaining upgrade tables are consumed by the legacy engine.
    }
    void readExperienceRequirements(DataInputStream in) throws IOException {
        applyExperienceRequirements(parseExperienceRequirements(in));
    }
    void applyExperienceRequirements(long[] requirements) {
        experienceRequirements = requirements == null ? new long[0] : requirements;
    }

    double experiencePercent(long total) {
        if (total < 0) return Double.NaN;
        long remaining = total;
        for (long required : experienceRequirements) {
            if (remaining < required) return remaining * 100.0 / required;
            remaining -= required;
        }
        return Double.NaN;
    }

    static Map<Integer, ItemTemplate> parseItems(DataInputStream in) throws IOException {
        in.readUnsignedByte();
        int options = in.readUnsignedByte();
        for (int i = 0; i < options; i++) { in.readUTF(); in.readByte(); }
        int count = in.readUnsignedShort();
        Map<Integer, ItemTemplate> result = new HashMap<>();
        for (int id = 0; id < count; id++) {
            int type = in.readUnsignedByte(); in.readByte();
            String name = in.readUTF(), description = in.readUTF();
            int level = in.readUnsignedByte(), icon = in.readUnsignedShort();
            in.readShort(); in.readBoolean();
            result.put(id, new ItemTemplate(id, type, name, description, level, icon));
        }
        end(in);
        return Map.copyOf(result);
    }
    void readItems(DataInputStream in) throws IOException {
        applyItems(parseItems(in));
    }
    void applyItems(Map<Integer, ItemTemplate> parsed) {
        items = parsed == null ? Map.of() : parsed;
    }
    static MapTemplates parseMaps(DataInputStream in) throws IOException {
        in.readUnsignedByte();
        int count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) in.readUTF();
        Map<Integer, String> names = new HashMap<>(), mobNames = new HashMap<>();
        count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) {
            names.put(i, in.readUTF()); in.readShort(); in.readShort(); in.readShort();
            int groups = in.readUnsignedByte();
            for (int j = 0; j < groups; j++) {
                int n = in.readUnsignedByte();
                for (int k = 0; k < n; k++) in.readUTF();
            }
        }
        count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            in.readByte(); mobNames.put(i, in.readUTF()); in.readInt(); in.readByte(); in.readByte();
        }
        end(in);
        return new MapTemplates(Map.copyOf(names), Map.copyOf(mobNames));
    }
    void readMaps(DataInputStream in) throws IOException {
        applyMaps(parseMaps(in));
    }
    void applyMaps(MapTemplates parsed) {
        if (parsed == null) {
            npcs = Map.of();
            mobs = Map.of();
        } else {
            npcs = parsed.npcs();
            mobs = parsed.mobs();
        }
    }
    static Map<Integer, Skill> parseSkills(DataInputStream in) throws IOException {
        in.readUnsignedByte();
        int options = in.readUnsignedByte();
        for (int i = 0; i < options; i++) in.readUTF();
        Map<Integer, Skill> result = new HashMap<>();
        int classes = in.readUnsignedByte();
        for (int c = 0; c < classes; c++) {
            in.readUTF(); int count = in.readUnsignedByte();
            for (int t = 0; t < count; t++) {
                int template = in.readUnsignedByte(); String name = in.readUTF();
                in.readByte(); in.readByte(); in.readShort(); in.readUTF();
                int levels = in.readUnsignedByte();
                for (int l = 0; l < levels; l++) {
                    int id = in.readUnsignedShort(), point = in.readUnsignedByte();
                    in.readByte(); int mana = in.readUnsignedShort(), cooldown = in.readInt();
                    in.readShort(); in.readShort(); in.readByte();
                    int n = in.readUnsignedByte();
                    for (int i = 0; i < n; i++) { in.readShort(); in.readByte(); }
                    result.put(id, new Skill(id, template, name, point, mana, cooldown));
                }
            }
        }
        end(in);
        return Map.copyOf(result);
    }
    void readSkills(DataInputStream in) throws IOException {
        applySkills(parseSkills(in));
    }
    void applySkills(Map<Integer, Skill> parsed) {
        skillTemplates = parsed == null ? Map.of() : parsed;
    }
    void readCharacters(DataInputStream in) throws IOException {
        int count = in.readUnsignedByte();
        List<CharacterInfo> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            in.readByte(); String name = in.readUTF(), school = in.readUTF(); int level = in.readUnsignedByte();
            for (int j = 0; j < 4; j++) in.readShort();
            result.add(new CharacterInfo(name, school, level));
        }
        end(in); characters = List.copyOf(result);
    }
    Item readItem(DataInputStream in, int slot, boolean initial) throws IOException {
        int id = in.readShort();
        if (id == -1) return null;
        ItemTemplate t = items.get(id);
        if (t == null) throw new IOException("Thiếu item template " + id);
        boolean lock = in.readBoolean();
        int upgrade = t.upgraded(initial) ? in.readUnsignedByte() : 0;
        boolean expires = in.readBoolean(); int quantity = in.readUnsignedShort();
        return new Item(slot, id, t.name, quantity, lock, expires, upgrade, t.type);
    }
    void readMe(DataInputStream in) throws IOException {
        int id = in.readInt();
        String clanName = in.readUTF(); if (!clanName.isEmpty()) in.readByte();
        in.readByte(); in.readByte(); in.readShort(); in.readByte();
        String charName = in.readUTF(); in.readByte(); in.readByte();
        int maxH = in.readInt(), h = in.readInt(), maxM = in.readInt(), m = in.readInt();
        long experience = in.readLong(); in.readLong(); in.readShort(); in.readShort(); in.readByte();
        in.readShort(); in.readShort(); in.readShort(); in.readInt(); in.readInt(); in.readShort();
        int count = in.readUnsignedByte();
        List<Skill> owned = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int skillId = in.readUnsignedShort();
            Skill skill = skillTemplates.get(skillId);
            if (skill == null) throw new IOException("Thiếu skill template " + skillId);
            owned.add(skill);
        }
        int xu = in.readInt(), lockedCoin = in.readInt(), luong = in.readInt();
        int capacity = in.readUnsignedByte();
        TreeMap<Integer, Item> inventory = new TreeMap<>();
        for (int slot = 0; slot < capacity; slot++) {
            Item item = readItem(in, slot, true); if (item != null) inventory.put(slot, item);
        }
        // The remaining equipment/fashion fields are not needed by the current panels.
        // The prefix is committed only after the entire inventory has been decoded.
        charId = id; name = charName; clan = clanName; maxHp = maxH; hp = h; maxMp = maxM; mp = m;
        exp = experience; coin = xu; yen = lockedCoin; gold = luong; skills = List.copyOf(owned);
        bagCapacity = capacity; bag.clear(); bag.putAll(inventory);
        characterReady = true; inventoryReady = true; inventoryRevision++;
    }
    void readZone(DataInputStream in) throws IOException {
        in.readByte(); in.readByte(); in.readByte(); in.readByte();
        String title = in.readUTF(); int zoneId = in.readUnsignedByte(), px = in.readShort(), py = in.readShort();
        int count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) for (int j = 0; j < 4; j++) in.readShort();
        List<Entity> result = new ArrayList<>();
        count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < 5; j++) in.readBoolean();
            int template = in.readUnsignedShort(); in.readByte(); int health = in.readInt();
            in.readByte(); in.readInt(); int ex = in.readShort(), ey = in.readShort();
            in.readByte(); in.readByte(); in.readBoolean();
            result.add(new Entity(i, "Quái", mobs.getOrDefault(template, "Mob #" + template), ex, ey, health));
        }
        count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) { in.readUTF(); in.readShort(); in.readShort(); }
        count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) {
            in.readByte(); int ex = in.readShort(), ey = in.readShort(), id = in.readUnsignedByte();
            result.add(new Entity(id, "NPC", npcs.getOrDefault(id, "NPC #" + id), ex, ey, 0));
        }
        count = in.readUnsignedByte();
        for (int i = 0; i < count; i++) {
            int id = in.readUnsignedShort(), template = in.readUnsignedShort(), ex = in.readShort(), ey = in.readShort();
            ItemTemplate item = items.get(template);
            result.add(new Entity(id, "Vật phẩm", item == null ? "#" + template : item.name, ex, ey, 0));
        }
        // Some server variants append map rendering metadata; it does not affect this panel.
        map = title; zone = zoneId; x = px; y = py; entities = List.copyOf(result); mapReady = true;
        menu = List.of(); menuRevision++;
    }
    void updateBag(int command, DataInputStream in) throws IOException {
        int slot = in.readUnsignedByte();
        if (slot >= bagCapacity) throw new IOException("Ô túi ngoài phạm vi");
        if (command == 8) {
            Item item = readItem(in, slot, false); end(in);
            if (item != null) bag.put(slot, item);
        } else if (command == 10) {
            end(in); bag.remove(slot);
        } else {
            int quantity = in.readUnsignedShort(); end(in);
            Item old = bag.get(slot);
            if (old == null) throw new IOException("Ô túi chưa có dữ liệu");
            if (command == 9) quantity += old.quantity;
            if (quantity == 0) bag.remove(slot);
            else bag.put(slot, new Item(slot, old.id, old.name, quantity, old.locked, old.expires, old.upgrade, old.type));
        }
        inventoryRevision++;
    }
}
