package pbe;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class ProfileStore {
    private final Path directory;
    private final List<String> errors = new ArrayList<>();
    public ProfileStore(Path root) throws IOException {
        directory = root.resolve("accounts");
        Files.createDirectories(directory);
    }
    public List<String> errors() { return List.copyOf(errors); }
    public List<Profile> load() throws IOException {
        List<Profile> result = new ArrayList<>();
        errors.clear();
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".properties")).sorted().toList()) {
                try {
                    Properties p = new Properties();
                    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { p.load(reader); }
                    String schema = p.getProperty("schemaVersion");
                    if (!"1".equals(schema) && !"2".equals(schema)) throw new IOException("Schema không hỗ trợ");
                    if ("2".equals(schema) && p.getProperty("proxy", "").isBlank()) throw new IOException("Thiếu proxy đã cấu hình");
                    UUID id = UUID.fromString(p.getProperty("id"));
                    if (!file.getFileName().toString().equals(id + ".properties")) throw new IOException("ID không khớp file");
                    Profile profile = new Profile(id, p.getProperty("label"), p.getProperty("username"),
                        p.getProperty("host"), Integer.parseInt(p.getProperty("port")),
                        p.getProperty("character", ""), Boolean.parseBoolean(p.getProperty("reconnect")),
                        Integer.parseInt(p.getProperty("retries", "4")), Integer.parseInt(p.getProperty("serverId", "0")),
                        SocksProxy.parse(p.getProperty("proxy", "")), "");
                    result.add(profile);
                    // Migrate older profiles without ever reading the old game secret into memory.
                    if (p.containsKey("password")) save(profile);
                } catch (Exception e) { errors.add(file.getFileName() + ": cấu hình không hợp lệ"); }
            }
        }
        return result;
    }
    public void save(Profile profile) throws IOException {
        Properties p = new Properties();
        // Older clients must reject proxy profiles, not silently log in using a direct connection.
        p.setProperty("schemaVersion", profile.proxy() == null ? "1" : "2"); p.setProperty("id", profile.id().toString());
        p.setProperty("label", profile.label()); p.setProperty("username", profile.username());
        p.setProperty("host", profile.host()); p.setProperty("port", "" + profile.port());
        p.setProperty("character", profile.character()); p.setProperty("reconnect", "" + profile.reconnect());
        p.setProperty("retries", "" + profile.retries()); p.setProperty("serverId", "" + profile.serverId());
        if (profile.proxy() != null) p.setProperty("proxy", profile.proxy().inputValue());
        // Game passwords are session-only secrets and must never be persisted.
        Path temp = Files.createTempFile(directory, ".profile-", ".tmp");
        try {
            if (Files.getFileStore(temp).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) { p.store(writer, "PBE account settings - may contain proxy credentials; no game secrets"); }
            Path target = directory.resolve(profile.id() + ".properties");
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
    public void delete(UUID id) throws IOException { Files.deleteIfExists(directory.resolve(id + ".properties")); }
}
