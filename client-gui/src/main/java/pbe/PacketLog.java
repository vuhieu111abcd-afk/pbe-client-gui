package pbe;

import java.time.*;
import java.util.*;

public final class PacketLog {
    public record Entry(long sequence, Instant time, long generation, String direction,
                        int command, int sub, int length, String name, String detail) {}
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private final boolean enabled;
    private long sequence;
    public PacketLog() { this(false); }
    public PacketLog(boolean enabled) { this.enabled = enabled; }
    public synchronized long revision() { return sequence; }
    public synchronized List<Entry> entries() { return List.copyOf(entries); }
    public synchronized void event(long generation, String message) {
        if (!enabled) return;
        add(new Entry(++sequence, Instant.now(), generation, "•", 256, 256, 0, "Trạng thái", message));
    }
    public synchronized void packet(long generation, String direction, Protocol.Packet packet) {
        if (!enabled) return;
        boolean secret = packet.command() == -27 || packet.command() == -29;
        byte[] bytes = packet.bytesInternal();
        String hex = secret ? "[Đã ẩn toàn bộ payload xác thực / khóa]"
            : HexFormat.ofDelimiter(" ").formatHex(bytes, 0, Math.min(bytes.length, 192))
                + (bytes.length > 192 ? " … (chỉ giữ 192 byte đầu)" : "");
        add(new Entry(++sequence, Instant.now(), generation, direction, packet.command(), packet.sub(),
            packet.size(), name(packet.command(), packet.sub()), hex));
    }
    private void add(Entry entry) { entries.addLast(entry); while (entries.size() > 1500) entries.removeFirst(); }
    public static String name(int cmd, int sub) {
        if (cmd == -29) return sub == -127 ? "LOGIN" : sub == -125 ? "CLIENT_INFO" : "NOT_LOGIN";
        if (cmd == -28) return switch (sub) {
            case -123 -> "UPDATE_VERSION"; case -122 -> "UPDATE_DATA"; case -121 -> "UPDATE_MAP";
            case -120 -> "UPDATE_SKILL"; case -119 -> "UPDATE_ITEM"; case -126 -> "SELECT_PLAYER";
            case -101 -> "CLIENT_OK"; default -> "NOT_MAP / " + sub;
        };
        if (cmd == -30) return switch (sub) {
            case -127 -> "ME_LOAD_ALL"; case -122 -> "ME_LOAD_HP"; case -121 -> "ME_LOAD_MP";
            default -> "SUB_COMMAND / " + sub;
        };
        return switch (cmd) {
            case -27 -> "HANDSHAKE"; case -26 -> "SERVER_DIALOG"; case -25 -> "SERVER_ALERT";
            case -22 -> "CHAT_PRIVATE"; case -21 -> "CHAT_SERVER"; case -20 -> "CHAT_PARTY"; case -19 -> "CHAT_CLAN";
            case -24 -> "SERVER_MESSAGE"; case -23 -> "CHAT_MAP"; case -18 -> "MAP_INFO";
            case 1 -> "PLAYER_MOVE"; case 7 -> "BAG_REFRESH"; case 8 -> "BAG_ADD";
            case 9 -> "BAG_QUANTITY"; case 10 -> "BAG_CLEAR"; case 11 -> "ITEM_USE";
            case 28 -> "ZONE_CHANGE"; case 29 -> "MENU"; case 40 -> "OPEN_UI_MENU";
            case 41 -> "SKILL_SELECT"; case 63 -> "OPEN_UI_NEWMENU";
            default -> "Chưa giải mã (" + cmd + ")";
        };
    }
}
