package pbe;

import java.io.*;
import java.net.*;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/** Credentials and SOCKS5 negotiation belong to one account, never a JVM-wide Authenticator. */
public record SocksProxy(String host, int port, String username, String password) {
    public static final class Failure extends IOException {
        private Failure(String message) { super(message); }
    }
    public SocksProxy {
        host = host.strip();
        if (host.isEmpty() || host.chars().anyMatch(Character::isWhitespace) || host.contains("/") || host.contains(":"))
            throw new IllegalArgumentException("Host proxy phải là IPv4 hoặc tên miền");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port proxy phải từ 1 đến 65535");
        int u = username.getBytes(StandardCharsets.UTF_8).length, p = password.getBytes(StandardCharsets.UTF_8).length;
        if (u > 255 || p > 255 || (u == 0) != (p == 0))
            throw new IllegalArgumentException("Proxy cần cả user và pass, mỗi giá trị tối đa 255 byte");
    }
    public static SocksProxy parse(String value) {
        if (value == null || value.isBlank()) return null;
        String[] fields = value.strip().split(":", 4);
        if (fields.length < 2) throw new IllegalArgumentException("Proxy: host:port, host:port:pass hoặc host:port:user:pass");
        int port;
        try { port = Integer.parseInt(fields[1]); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Port proxy không hợp lệ"); }
        String user = fields.length == 3 ? "proxyuser" : fields.length == 4 ? fields[2] : "";
        String pass = fields.length >= 3 ? fields[fields.length - 1] : "";
        if (fields.length >= 3 && (user.isEmpty() || pass.isEmpty()))
            throw new IllegalArgumentException("User/pass proxy không được trống");
        return new SocksProxy(fields[0], port, user, pass);
    }
    public String inputValue() { return host + ":" + port + (username.isEmpty() ? "" : ":" + username + ":" + password); }
    @Override public String toString() { return "SOCKS5 " + host + ":" + port + (username.isEmpty() ? "" : " (có xác thực)"); }

    public void connect(Socket socket, String target, int targetPort, int timeout) throws IOException {
        try {
            socket.connect(new InetSocketAddress(host, port), timeout);
            socket.setSoTimeout(timeout);
            handshake(new DataInputStream(socket.getInputStream()), new DataOutputStream(socket.getOutputStream()), target, targetPort);
            socket.setSoTimeout(0);
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException ignored) {}
            if (error instanceof IOException && error.getMessage() != null && error.getMessage().startsWith("Proxy SOCKS5"))
                throw new Failure(error.getMessage());
            throw new Failure("Kết nối proxy SOCKS5 thất bại (" + error.getClass().getSimpleName() + ")");
        }
    }

    public void connect(SocketChannel channel, String target, int targetPort, int timeout) throws IOException {
        connect(channel.socket(), target, targetPort, timeout);
    }

    private void handshake(DataInputStream in, DataOutputStream out, String target, int targetPort) throws IOException {
        int method = username.isEmpty() ? 0 : 2;
        out.write(new byte[]{5, 1, (byte)method}); out.flush();
        if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != method)
            throw new IOException("Proxy SOCKS5 không chấp nhận kiểu xác thực đã cấu hình");
        if (method == 2) {
            byte[] user = username.getBytes(StandardCharsets.UTF_8), secret = password.getBytes(StandardCharsets.UTF_8);
            try {
                out.writeByte(1); out.writeByte(user.length); out.write(user);
                out.writeByte(secret.length); out.write(secret); out.flush();
            } finally { java.util.Arrays.fill(secret, (byte)0); }
            if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0)
                throw new IOException("Proxy SOCKS5 từ chối user/pass");
        }
        // Resolve the game hostname at the proxy, not through the local DNS resolver.
        byte[] address = IDN.toASCII(target).getBytes(StandardCharsets.US_ASCII);
        if (address.length == 0 || address.length > 255) throw new IOException("Tên server quá dài cho SOCKS5");
        out.write(new byte[]{5, 1, 0, 3}); out.writeByte(address.length); out.write(address); out.writeShort(targetPort); out.flush();
        if (in.readUnsignedByte() != 5) throw new IOException("Phản hồi SOCKS5 không hợp lệ");
        int reply = in.readUnsignedByte();
        if (reply != 0) throw new IOException("Proxy SOCKS5 không kết nối được server (mã " + reply + ")");
        if (in.readUnsignedByte() != 0) throw new IOException("Phản hồi SOCKS5 không hợp lệ");
        int size = switch (in.readUnsignedByte()) {
            case 1 -> 4; case 4 -> 16; case 3 -> in.readUnsignedByte();
            default -> throw new IOException("Địa chỉ phản hồi SOCKS5 không hợp lệ");
        };
        in.readFully(new byte[size + 2]);
    }
}
