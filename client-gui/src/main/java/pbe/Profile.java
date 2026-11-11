package pbe;

import java.util.UUID;

public record Profile(UUID id, String label, String username, String host, int port,
                      String character, boolean reconnect, int retries, int serverId, SocksProxy proxy, String password) {
    public Profile(UUID id, String label, String username, String host, int port,
                   String character, boolean reconnect, int retries, int serverId, SocksProxy proxy) {
        this(id, label, username, host, port, character, reconnect, retries, serverId, proxy, "");
    }
    public Profile(UUID id, String label, String username, String host, int port,
                   String character, boolean reconnect, int retries, int serverId) {
        this(id, label, username, host, port, character, reconnect, retries, serverId, null, "");
    }
    public Profile withProxy(SocksProxy value) {
        return new Profile(id, label, username, host, port, character, reconnect, retries, serverId, value, password);
    }
    public Profile withPassword(String value) {
        return new Profile(id, label, username, host, port, character, reconnect, retries, serverId, proxy, value != null ? value : "");
    }
    public Profile withCharacter(String value) {
        return new Profile(id, label, username, host, port, value != null ? value.strip() : "", reconnect, retries, serverId, proxy, password);
    }
    public Profile {
        if (id == null) throw new IllegalArgumentException("Thiếu ID tài khoản");
        label = label.strip(); username = username.strip(); host = host.strip(); character = character.strip();
        password = password != null ? password : "";
        if (label.isEmpty() || host.isEmpty()) throw new IllegalArgumentException("Tên hiển thị và server không được trống");
        if (port < 1 || port > 65535 || retries < 0 || retries > 10 || serverId < 0 || serverId > 127)
            throw new IllegalArgumentException("Port / số lần thử / server ID không hợp lệ");
    }
    public static Profile blank() {
        return new Profile(UUID.randomUUID(), "Tài khoản mới", "", "nj4.teamobi.com", 14444, "", true, 4, 0, null, "");
    }
}
