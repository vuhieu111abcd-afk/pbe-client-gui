package pbe;

import java.util.UUID;

public record Profile(UUID id, String label, String username, String host, int port,
                      String character, boolean reconnect, int retries, int serverId, SocksProxy proxy) {
    public Profile(UUID id, String label, String username, String host, int port,
                   String character, boolean reconnect, int retries, int serverId) {
        this(id, label, username, host, port, character, reconnect, retries, serverId, null);
    }
    public Profile withProxy(SocksProxy value) {
        return new Profile(id, label, username, host, port, character, reconnect, retries, serverId, value);
    }
    public Profile {
        if (id == null) throw new IllegalArgumentException("Thiếu ID tài khoản");
        label = label.strip(); username = username.strip(); host = host.strip(); character = character.strip();
        if (label.isEmpty() || host.isEmpty()) throw new IllegalArgumentException("Tên hiển thị và server không được trống");
        if (port < 1 || port > 65535 || retries < 0 || retries > 10 || serverId < 0 || serverId > 127)
            throw new IllegalArgumentException("Port / số lần thử / server ID không hợp lệ");
    }
    public static Profile blank() {
        return new Profile(UUID.randomUUID(), "Tài khoản mới", "", "nj4.teamobi.com", 14444, "", false, 3, 0);
    }
}
