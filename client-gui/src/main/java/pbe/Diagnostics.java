package pbe;

import java.io.*;
import java.util.*;

final class Diagnostics {
    static void live(String[] args) throws Exception {
        if (args.length < 4) throw new IllegalArgumentException("--live host port username [--enter]");
        char[] password;
        Console console = System.console();
        if (console != null) password = console.readPassword("Mật khẩu (không lưu): ");
        else {
            // Never accept a password as a command-line argument.
            String line = new BufferedReader(new InputStreamReader(System.in)).readLine();
            if (line == null) throw new IOException("Cần mật khẩu qua stdin");
            password = line.toCharArray();
        }
        if(Arrays.asList(args).contains("--legacy"))System.setProperty("pbe.legacy.passive","true");
        Profile profile = new Profile(UUID.randomUUID(), "Live test", args[3], args[1], Integer.parseInt(args[2]), "", false, 0, 0);
        try (SessionManager manager = new SessionManager(Arrays.asList(args).contains("--legacy") ? java.nio.file.Path.of(System.getProperty("pbe.data", "/private/tmp/pbe-live-logic")) : null, true)) {
            AccountSession session = manager.add(profile);
            manager.connect(session, password); Arrays.fill(password, '\0');
            long lastLog = 0, deadline = System.currentTimeMillis() + 90_000;
            AccountSession.State previous = null;
            boolean enter = Arrays.asList(args).contains("--enter");
            long onlineSince = 0;
            while (System.currentTimeMillis() < deadline) {
                AccountSession.Snapshot snapshot = session.snapshot();
                if (snapshot.state() != previous) {
                    System.out.println(snapshot.state() + ": " + snapshot.status()); previous = snapshot.state();
                }
                for (PacketLog.Entry e : session.log().entries()) {
                    if (e.sequence() <= lastLog) continue;
                    System.out.println(e.direction() + " " + e.name() + " cmd=" + e.command() + "/" + e.sub() + " bytes=" + e.length()
                        + (e.direction().equals("•") ? " " + e.detail() : ""));
                    lastLog = e.sequence();
                }
                if (snapshot.state() == AccountSession.State.CHARACTERS) {
                    System.out.println("Character count: " + snapshot.game().characters().size());
                    if (enter && !snapshot.game().characters().isEmpty()) {
                        System.out.println("Entering the first listed character for receive-only smoke test");
                        session.selectCharacter(snapshot.generation(), snapshot.game().characters().get(0).name());
                        enter = false;
                    } else break;
                }
                if (snapshot.state() == AccountSession.State.ONLINE) {
                    if (onlineSince == 0) {
                        onlineSince = System.currentTimeMillis();
                        System.out.println("ONLINE: character and map loaded; inventory slots=" + snapshot.game().bag().size());
                    }
                    if (System.currentTimeMillis() - onlineSince >= 5000) break;
                }
                if (snapshot.state() == AccountSession.State.ATTENTION) break;
                Thread.sleep(200);
            }
            if(session.legacy()!=null && session.snapshot().state()==AccountSession.State.ONLINE){
                session.legacy().awaitIdle();
                boolean same=session.snapshot().game().name().equals(session.legacy().characterName());
                System.out.println("LEGACY_MODEL_MATCH: "+same+"; original sends suppressed for diagnostic");
                if(!same)throw new IOException("Original character model mismatch");
            }
            System.out.println("RESULT: " + session.snapshot().state());
        } finally { Arrays.fill(password, '\0'); }
    }
}
