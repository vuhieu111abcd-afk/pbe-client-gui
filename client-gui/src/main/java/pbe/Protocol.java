package pbe;

import java.io.*;
import java.util.Arrays;

/** Wire format verified against Session.java and the original bD/bz bytecode. */
public final class Protocol {
    public static final int MAX_FRAME = 8 * 1024 * 1024;
    private Protocol() {}
    @FunctionalInterface public interface Body { void write(DataOutputStream out) throws IOException; }
    public record Packet(int command, byte[] bytes) {
        /** Takes ownership of bytes; callers must not mutate the array after constructing the packet. */
        public Packet { command = (byte) command; bytes = java.util.Objects.requireNonNull(bytes, "bytes"); }
        @Override public byte[] bytes() { return bytes.clone(); }
        /** Internal read-only hot path. Never mutate the returned array; use bytes() when ownership is needed. */
        public byte[] bytesInternal() { return bytes; }
        public DataInputStream reader() { return new DataInputStream(new ByteArrayInputStream(bytes)); }
        public int sub() { return grouped(command) && bytes.length > 0 ? bytes[0] : 256; }
        public int size() { return bytes.length; }
    }
    public static boolean grouped(int cmd) { return cmd == -29 || cmd == -28 || cmd == -30 || cmd == -109; }
    public static Packet packet(int command, Body body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) { body.write(out); }
        return new Packet(command, bytes.toByteArray());
    }
    public static Packet sub(int group, int command, Body body) throws IOException {
        return packet(group, out -> { out.writeByte(command); body.write(out); });
    }
    public static final class Cipher {
        private final byte[] key;
        private int readIndex, writeIndex;
        public Cipher(byte[] key) {
            if (key.length == 0 || key.length > 127) throw new IllegalArgumentException("Invalid key length");
            this.key = key.clone();
        }
        int read(int b) { int v = (b ^ key[readIndex]) & 255; readIndex = (readIndex + 1) % key.length; return v; }
        int write(int b) { int v = (b ^ key[writeIndex]) & 255; writeIndex = (writeIndex + 1) % key.length; return v; }
        public static Cipher handshake(Packet packet) throws IOException {
            if (packet.command != -27) throw new IOException("Expected handshake -27");
            DataInputStream in = packet.reader();
            int count = in.readUnsignedByte();
            if (count == 0 || count > 127 || in.available() < count) throw new IOException("Invalid handshake");
            byte[] key = in.readNBytes(count);
            for (int i = 1; i < count; i++) key[i] ^= key[i - 1];
            Cipher cipher = new Cipher(key);
            Arrays.fill(key, (byte) 0);
            return cipher;
        }
    }
    public static Packet read(DataInputStream in, Cipher cipher) throws IOException {
        int cmd = readByte(in, cipher);
        long length;
        if ((byte)cmd == -32) {
            if (cipher == null) throw new IOException("Large frame before handshake");
            cmd = readByte(in, cipher);
            length = 0;
            for (int i = 0; i < 4; i++) length = (length << 8) | readByte(in, cipher);
        } else {
            length = (readByte(in, cipher) << 8) | readByte(in, cipher);
        }
        if (length > MAX_FRAME) throw new IOException("Frame exceeds " + MAX_FRAME + " bytes");
        byte[] payload = new byte[(int)length];
        in.readFully(payload);
        if (cipher != null) for (int i = 0; i < payload.length; i++) payload[i] = (byte)cipher.read(payload[i]);
        return new Packet(cmd, payload);
    }
    private static int readByte(DataInputStream in, Cipher cipher) throws IOException {
        int b = in.readUnsignedByte();
        return cipher == null ? b : cipher.read(b);
    }
    public static void write(DataOutputStream out, Cipher cipher, Packet packet) throws IOException {
        write(out, cipher, packet, false);
    }
    // Large frames are emitted only by the fixture server, never by the client.
    static void write(DataOutputStream out, Cipher cipher, Packet packet, boolean server) throws IOException {
        int n = packet.size();
        boolean large = server && n > 32767;
        if ((!server && n > 65535) || n > MAX_FRAME) throw new IOException("Outgoing frame too large");
        if (large && cipher == null) throw new IOException("Large frame before handshake");
        writeByte(out, cipher, large ? -32 : packet.command);
        if (large) {
            writeByte(out, cipher, packet.command);
            for (int shift = 24; shift >= 0; shift -= 8) writeByte(out, cipher, n >> shift);
        } else {
            writeByte(out, cipher, n >> 8);
            writeByte(out, cipher, n);
        }
        for (byte b : packet.bytes) writeByte(out, cipher, b);
        out.flush();
    }
    private static void writeByte(DataOutputStream out, Cipher cipher, int value) throws IOException {
        out.writeByte(cipher == null ? value : cipher.write(value));
    }
}
