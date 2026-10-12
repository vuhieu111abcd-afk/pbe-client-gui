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
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    Properties p = new Properties(); p.load(reader);
                    if (!"1".equals(p.getProperty("schemaVersion"))) throw new IOException("Schema không hỗ trợ");
                    UUID id = UUID.fromString(p.getProperty("id"));
                    if (!file.getFileName().toString().equals(id + ".properties")) throw new IOException("ID không khớp file");
                    result.add(new Profile(id, p.getProperty("label"), p.getProperty("username"),
                        p.getProperty("host"), Integer.parseInt(p.getProperty("port")),
                        p.getProperty("character", ""), Boolean.parseBoolean(p.getProperty("reconnect")),
                        Integer.parseInt(p.getProperty("retries", "3")), Integer.parseInt(p.getProperty("serverId", "0"))));
                } catch (Exception e) { errors.add(file.getFileName() + ": cấu hình không hợp lệ"); }
            }
        }
        return result;
    }
    public void save(Profile profile) throws IOException {
        Properties p = new Properties();
        p.setProperty("schemaVersion", "1"); p.setProperty("id", profile.id().toString());
        p.setProperty("label", profile.label()); p.setProperty("username", profile.username());
        p.setProperty("host", profile.host()); p.setProperty("port", "" + profile.port());
        p.setProperty("character", profile.character()); p.setProperty("reconnect", "" + profile.reconnect());
        p.setProperty("retries", "" + profile.retries()); p.setProperty("serverId", "" + profile.serverId());
        Path temp = Files.createTempFile(directory, ".profile-", ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) { p.store(writer, "PBE account settings - no credentials"); }
            Path target = directory.resolve(profile.id() + ".properties");
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
    public void delete(UUID id) throws IOException { Files.deleteIfExists(directory.resolve(id + ".properties")); }
}
