package pbe;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import javax.imageio.ImageIO;
import javax.swing.*;

public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--live")) { Diagnostics.live(args); return; }
        boolean debug = java.util.Arrays.stream(args).anyMatch(a -> a.equals("debug") || a.equals("--debug"));
        if(debug)System.setProperty("pbe.auto50.debug","true");
        String[] options = java.util.Arrays.stream(args).filter(a -> !a.equals("debug") && !a.equals("--debug")).toArray(String[]::new);
        boolean preview = options.length > 0 && options[0].equals("--preview");
        boolean guiMode = java.util.Arrays.stream(args).anyMatch(a -> a.equals("--gui") || a.equals("gui"));
        if (!guiMode && !preview) {
            HeadlessCli.start(args);
            return;
        }
        if (preview) System.setProperty("java.awt.headless", "true");
        Gui.theme();
        Path root = Path.of(System.getProperty("pbe.data", Path.of(System.getProperty("user.home"), ".pbe-client").toString()));
        ProfileStore store = new ProfileStore(root);
        SessionManager manager = new SessionManager(root, debug);
        for (Profile profile : store.load()) manager.add(profile);
        Runtime.getRuntime().addShutdownHook(new Thread(manager::close));
        SwingUtilities.invokeAndWait(() -> {
            try {
                Gui gui = new Gui(manager, store, root);
                if (preview) {
                    gui.setSize(1360, 900); gui.addNotify(); layout(gui);
                    BufferedImage image = new BufferedImage(1360, 900, BufferedImage.TYPE_INT_RGB);
                    Graphics2D graphics = image.createGraphics(); gui.printAll(graphics); graphics.dispose();
                    ImageIO.write(image, "png", Path.of(options.length > 1 ? options[1] : "preview.png").toFile());
                    gui.shutdown(); gui.removeNotify(); manager.close();
                } else {
                    JFrame frame = new JFrame("PBE · Quản lý nhiều tài khoản");
                    frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
                    frame.setContentPane(gui); frame.setSize(1360, 900); frame.setMinimumSize(new Dimension(1050, 720));
                    frame.setLocationRelativeTo(null);
                    frame.addWindowListener(new java.awt.event.WindowAdapter() {
                        @Override public void windowClosing(java.awt.event.WindowEvent e) {
                            gui.shutdown(); manager.close(); frame.dispose(); System.exit(0);
                        }
                    });
                    frame.setVisible(true);
                }
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }
    static void layout(Container container) {
        container.doLayout();
        for (Component child : container.getComponents()) if (child instanceof Container nested) layout(nested);
    }
}
