package pbe;

import javax.swing.*;
import javax.swing.border.*;
import javax.swing.table.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

final class Gui extends JPanel {
    static final Color BG = new Color(242, 245, 247), INK = new Color(26, 43, 56), MUTED = new Color(104, 119, 132);
    static final Color GREEN = new Color(0, 116, 97), LINE = new Color(223, 229, 233);
    private final SessionManager manager;
    private final ProfileStore store;
    private final Path dataRoot;
    private final ExecutorService files = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pbe-files"); t.setDaemon(true); return t;
    });
    private final Map<UUID, char[]> secrets = new HashMap<>();
    private final Set<UUID> checked = new HashSet<>();
    private final AccountTable accounts = new AccountTable();
    private final JTable accountTable = table(accounts);
    private final JLabel title = label("Chọn một tài khoản", 24, INK), subtitle = label("Mỗi tài khoản · một kết nối riêng", 13, MUTED);
    private final JLabel status = label("NGOẠI TUYẾN", 12, GREEN), counts = label("0 tài khoản", 12, MUTED);
    private final JLabel health = label("—", 23, INK), mana = label("—", 23, INK), place = label("—", 19, INK), money = label("—", 19, INK);
    private final JLabel notice = label("Thêm tài khoản để bắt đầu.", 13, MUTED);
    private final JTextArea overview = area(), packetDetail = area(), settingsSummary = area();
    private final JComboBox<GameState.CharacterInfo> character = new JComboBox<>();
    private final JButton login = button("Đăng nhập", true), disconnect = button("Ngắt", false), choose = button("Vào nhân vật", true);
    private final JButton use = button("Dùng vật phẩm đã chọn", true), skillButton = button("Chọn kỹ năng", true), npcButton = button("Mở menu NPC", true);
    private final DefaultTableModel bagModel = model("Ô túi", "Vật phẩm", "SL", "Khóa", "Nâng cấp", "Hạn dùng", "ID vật phẩm");
    private final DefaultTableModel skillModel = model("ID", "Kỹ năng", "Cấp", "MP", "Hồi chiêu (ms)");
    private final DefaultTableModel entityModel = model("ID", "Loại", "Tên", "X", "Y", "HP");
    private final DefaultTableModel logModel = model("Thời gian", "Chiều", "Lệnh", "Tên", "Byte");
    private final JTable bagTable = table(bagModel), skillTable = table(skillModel), entityTable = table(entityModel), logTable = table(logModel);
    private final JPanel menuPanel = new JPanel();
    private final JTextField opcodeFilter = new JTextField(18);
    private final JCheckBox pauseLog = new JCheckBox("Tạm dừng hiển thị");
    private final LegacyPanel legacyPanel=new LegacyPanel();
    private final JTabbedPane tabs = new JTabbedPane();
    private JComponent opcodePanel;
    private final javax.swing.Timer refresh;
    private AccountSession selected;
    private AccountSession.Snapshot shown;
    private Object bagKey, skillKey, entityKey, characterKey;
    private long logRevision = -1, menuRevision = -1, shownGeneration = -1;
    private List<PacketLog.Entry> displayedLog = List.of();

    static void theme() {
        try { UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName()); } catch (Exception ignored) {}
        Font font = new Font("SansSerif", Font.PLAIN, 13);
        for (Object key : Collections.list(UIManager.getDefaults().keys())) if (UIManager.get(key) instanceof Font) UIManager.put(key, font);
        UIManager.put("Panel.background", BG); UIManager.put("Label.foreground", INK);
        UIManager.put("Table.selectionBackground", new Color(221, 239, 234));
        UIManager.put("Table.selectionForeground", INK); UIManager.put("Table.gridColor", LINE);
        UIManager.put("TabbedPane.selected", Color.WHITE); UIManager.put("TabbedPane.contentAreaColor", Color.WHITE);
    }
    Gui(SessionManager manager, ProfileStore store, Path root) {
        this.manager = manager; this.store = store; this.dataRoot = root;
        for (AccountSession s : manager.all()) {
            if (s.profile().password() != null && !s.profile().password().isEmpty()) {
                secrets.put(s.profile().id(), s.profile().password().toCharArray());
            }
        }
        setLayout(new BorderLayout(18, 18)); setBorder(new EmptyBorder(22, 24, 18, 24));
        add(header(), BorderLayout.NORTH);
        JPanel center = new JPanel(new BorderLayout(18, 0));
        center.add(sidebar(), BorderLayout.WEST); center.add(detail(), BorderLayout.CENTER);
        add(center, BorderLayout.CENTER);
        JPanel footer = new JPanel(new BorderLayout());
        footer.add(label("PBE DESKTOP   /   Protocol 2.5.1   /   Mật khẩu chỉ giữ trong bộ nhớ", 11, MUTED), BorderLayout.WEST);
        footer.add(counts, BorderLayout.EAST); add(footer, BorderLayout.SOUTH);
        accountTable.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) selectAccount(); });
        login.addActionListener(e -> { if (selected != null) login(selected); });
        disconnect.addActionListener(e -> { if (selected != null) selected.disconnect(); });
        choose.addActionListener(e -> {
            if (selected == null || shown == null) return;
            GameState.CharacterInfo ch = (GameState.CharacterInfo)character.getSelectedItem();
            if (ch != null) perform(() -> selected.selectCharacter(shown.generation(), ch.name()));
        });
        use.addActionListener(e -> useItem());
        skillButton.addActionListener(e -> {
            if (selected == null || shown == null || skillTable.getSelectedRow() < 0) return;
            int row = skillTable.convertRowIndexToModel(skillTable.getSelectedRow());
            int id = (Integer)skillModel.getValueAt(row, 0);
            perform(() -> selected.selectSkill(shown.generation(), id));
        });
        npcButton.addActionListener(e -> {
            if (selected == null || shown == null || entityTable.getSelectedRow() < 0) return;
            int row = entityTable.convertRowIndexToModel(entityTable.getSelectedRow());
            if (!entityModel.getValueAt(row, 1).equals("NPC")) { error("Chọn một dòng NPC."); return; }
            int id = (Integer)entityModel.getValueAt(row, 0);
            perform(() -> selected.openNpc(shown.generation(), id));
        });
        logTable.getSelectionModel().addListSelectionListener(e -> packetSelection());
        opcodeFilter.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { logRevision = -1; }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { logRevision = -1; }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { logRevision = -1; }
        });
        if (!manager.all().isEmpty()) accountTable.setRowSelectionInterval(0, 0);
        if (!store.errors().isEmpty()) notice.setText(String.join(" · ", store.errors()));
        refresh = new javax.swing.Timer(500, e -> update()); refresh.start(); update();
    }
    private JComponent header() {
        JPanel panel = new JPanel(new BorderLayout());
        JPanel brand = new JPanel(new GridLayout(2, 1, 0, 4));
        brand.add(label("PBE / CLIENT MANAGER", 25, INK));
        brand.add(label("Một nơi quản lý tài khoản, nhân vật và kết nối của bạn.", 13, MUTED));
        panel.add(brand, BorderLayout.WEST);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 5));
        JButton add = button("+ Tài khoản", true), connect = button("Đăng nhập mục chọn", false), stop = button("Ngắt mục chọn", false);
        add.addActionListener(e -> edit(null));
        connect.addActionListener(e -> manager.all().stream().filter(s -> checked.contains(s.profile().id()) && !s.active()).forEach(this::login));
        stop.addActionListener(e -> manager.all().stream().filter(s -> checked.contains(s.profile().id())).forEach(AccountSession::disconnect));
        actions.add(add); actions.add(connect); actions.add(stop); panel.add(actions, BorderLayout.EAST); return panel;
    }
    private JComponent sidebar() {
        JPanel panel = card(); panel.setPreferredSize(new Dimension(318, 0)); panel.setLayout(new BorderLayout(0, 12));
        JPanel heading = new JPanel(new BorderLayout()); heading.setOpaque(false);
        heading.add(label("TÀI KHOẢN", 12, MUTED), BorderLayout.WEST);
        JButton all = button("Chọn tất cả", false); all.addActionListener(e -> {
            checked.clear(); for (AccountSession s : manager.all()) checked.add(s.profile().id()); accounts.fireTableDataChanged();
        });
        heading.add(all, BorderLayout.EAST); panel.add(heading, BorderLayout.NORTH);
        accountTable.setRowHeight(48); accountTable.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        accountTable.getColumnModel().getColumn(0).setMaxWidth(30);
        accountTable.getColumnModel().getColumn(1).setPreferredWidth(120);
        accountTable.getColumnModel().getColumn(2).setPreferredWidth(110);
        panel.add(scroll(accountTable), BorderLayout.CENTER);
        JPanel bottom = new JPanel(new GridLayout(0, 1, 0, 8)); bottom.setOpaque(false);
        JButton edit = button("Sửa hồ sơ đang xem", false), delete = button("Xóa hồ sơ", false);
        edit.addActionListener(e -> { if (selected != null) edit(selected); });
        delete.addActionListener(e -> removeSelected());
        bottom.add(edit); bottom.add(delete);
        bottom.add(label("Checkbox: chọn để thao tác hàng loạt", 11, MUTED));
        bottom.add(label("Dòng tô sáng: tài khoản đang xem", 11, MUTED));
        panel.add(bottom, BorderLayout.SOUTH); return panel;
    }
    private JComponent detail() {
        JPanel panel = new JPanel(new BorderLayout(0, 16));
        JPanel top = new JPanel(new BorderLayout(0, 16));
        JPanel identity = card(); identity.setLayout(new BorderLayout());
        JPanel text = new JPanel(new GridLayout(2, 1, 0, 5)); text.setOpaque(false); text.add(title); text.add(subtitle);
        identity.add(text, BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0)); actions.setOpaque(false);
        actions.add(status); actions.add(login); actions.add(disconnect); identity.add(actions, BorderLayout.EAST);
        top.add(identity, BorderLayout.NORTH);
        JPanel cards = new JPanel(new GridLayout(1, 4, 12, 0));
        cards.add(metric("SINH LỰC", health, "HP / tối đa")); cards.add(metric("NỘI LỰC", mana, "MP / tối đa"));
        cards.add(metric("VỊ TRÍ", place, "Bản đồ · khu")); cards.add(metric("TÀI SẢN", money, "Xu · yên · lượng"));
        top.add(cards, BorderLayout.CENTER); panel.add(top, BorderLayout.NORTH);
        JPanel overviewPanel = content();
        JPanel selection = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0)); selection.setOpaque(false);
        character.setPreferredSize(new Dimension(260, 34)); selection.add(character); selection.add(choose);
        overviewPanel.add(selection, BorderLayout.NORTH); overviewPanel.add(scroll(overview), BorderLayout.CENTER);
        tabs.addTab("Menu client", legacyPanel);
        tabs.addTab("Tổng quan", overviewPanel);
        tabs.addTab("Túi đồ", withAction(bagTable, use, "Dùng đúng ô túi, kể cả khi bảng đã được sắp xếp."));
        tabs.addTab("Kỹ năng", withAction(skillTable, skillButton, "Chọn kỹ năng của nhân vật đang xem."));
        tabs.addTab("Map / NPC", withAction(entityTable, npcButton, "Đối tượng từ lần tải map gần nhất; thao tác phụ thuộc kiểm tra của server."));
        JPanel dialogue = content(); menuPanel.setLayout(new BoxLayout(menuPanel, BoxLayout.Y_AXIS)); menuPanel.setBackground(Color.WHITE);
        dialogue.add(scroll(menuPanel), BorderLayout.CENTER);
        dialogue.add(label("Menu của riêng tài khoản đang xem. Chọn một NPC để bắt đầu.", 12, MUTED), BorderLayout.SOUTH);
        tabs.addTab("Hội thoại", dialogue);
        if (manager.debug()) { opcodePanel = packetPanel(); tabs.addTab("Opcode · Debug", opcodePanel); }
        JPanel settings = content(); settings.add(scroll(settingsSummary), BorderLayout.CENTER);
        JButton settingsEdit = button("Sửa cài đặt tài khoản này", true);
        settingsEdit.addActionListener(e -> { if (selected != null) edit(selected); });
        settings.add(settingsEdit, BorderLayout.SOUTH); tabs.addTab("Cài đặt", settings);
        panel.add(tabs, BorderLayout.CENTER);
        notice.setBorder(new EmptyBorder(3, 4, 3, 4)); panel.add(notice, BorderLayout.SOUTH); return panel;
    }
    private JComponent packetPanel() {
        JPanel panel = content();
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0)); controls.setOpaque(false);
        controls.add(label("Lọc opcode / tên", 12, MUTED)); controls.add(opcodeFilter);
        pauseLog.setOpaque(false); controls.add(pauseLog);
        JButton export = button("Xuất log đã che", false); export.addActionListener(e -> exportLog()); controls.add(export);
        panel.add(controls, BorderLayout.NORTH);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, scroll(logTable), scroll(packetDetail));
        split.setResizeWeight(.72); split.setDividerLocation(270); split.setBorder(null); panel.add(split, BorderLayout.CENTER);
        return panel;
    }
    private JComponent withAction(JTable table, JButton action, String note) {
        JPanel panel = content(); panel.add(scroll(table), BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout(12, 0)); bottom.setOpaque(false);
        bottom.add(label(note, 11, MUTED), BorderLayout.CENTER); bottom.add(action, BorderLayout.EAST);
        panel.add(bottom, BorderLayout.SOUTH); return panel;
    }
    private void selectAccount() {
        int row = accountTable.getSelectedRow();
        List<AccountSession> list = manager.all();
        AccountSession next = row >= 0 && row < list.size() ? list.get(row) : null;
        if (selected == next) return;
        selected = next; shown = null; shownGeneration = -1; logRevision = menuRevision = -1;
        bagKey = skillKey = entityKey = characterKey = null;
        packetDetail.setText(""); updateDetail();
    }
    private void update() {
        int row = accountTable.getSelectedRow();
        if (accounts.getRowCount() > 0) accounts.fireTableRowsUpdated(0, accounts.getRowCount()-1);
        if (row >= 0 && row < accounts.getRowCount()) accountTable.getSelectionModel().setSelectionInterval(row, row);
        long online = manager.all().stream().filter(s -> s.state() == AccountSession.State.ONLINE).count();
        counts.setText(online + " online / " + manager.all().size() + " tài khoản");
        updateDetail();
    }
    private void updateDetail() {
        AccountSession.Snapshot current = selected==null?null:selected.snapshot();
        legacyPanel.bind(selected,current);
        boolean has = selected != null;
        login.setEnabled(has && !selected.active()); disconnect.setEnabled(has && selected.active());
        if (!has) {
            title.setText("Chọn một tài khoản"); subtitle.setText("Bấm + Tài khoản để thêm hồ sơ đầu tiên.");
            status.setText("SẴN SÀNG"); health.setText("—"); mana.setText("—"); place.setText("—"); money.setText("—");
            overview.setText("Chào mừng đến PBE Client Manager\n\n• Thêm nhiều tài khoản với cấu hình riêng.\n• Chọn một dòng để xem nhân vật và menu client.\n• Đánh dấu checkbox để đăng nhập hoặc ngắt nhiều phiên.\n\nMật khẩu không được lưu vào file.\nCác phiên tiếp tục chạy khi bạn chuyển tab hoặc tài khoản.");
            choose.setEnabled(false); use.setEnabled(false); skillButton.setEnabled(false); npcButton.setEnabled(false);
            character.removeAllItems(); bagModel.setRowCount(0); skillModel.setRowCount(0); entityModel.setRowCount(0);
            logModel.setRowCount(0); displayedLog = List.of(); packetDetail.setText(""); settingsSummary.setText("");
            menuPanel.removeAll(); menuPanel.revalidate(); menuPanel.repaint();
            return;
        }
        AccountSession.State previousState=shown==null?null:shown.state();
        shown = current;
        if(shown.state()==AccountSession.State.CHARACTERS&&previousState!=shown.state())tabs.setSelectedIndex(1);
        if(shown.state()==AccountSession.State.ONLINE&&previousState==AccountSession.State.ENTERING&&tabs.getSelectedIndex()==1)tabs.setSelectedIndex(0);
        var g = shown.game(); var p = shown.profile();
        if (shownGeneration != shown.generation()) {
            shownGeneration = shown.generation(); bagKey = skillKey = entityKey = characterKey = null; menuRevision = -1;
        }
        title.setText(p.label()); subtitle.setText(p.username() + "  ·  " + p.host() + ":" + p.port() + "  ·  Phiên #" + shown.generation());
        status.setText(shown.state().label.toUpperCase(Locale.ROOT));
        status.setForeground(shown.state() == AccountSession.State.ATTENTION ? new Color(177, 76, 37) : GREEN);
        health.setText(g.characterReady() ? g.hp() + " / " + g.maxHp() : "—");
        mana.setText(g.characterReady() ? g.mp() + " / " + g.maxMp() : "—");
        place.setText(g.map().isEmpty() ? "—" : g.map() + " · " + g.zone());
        money.setText(g.characterReady() ? g.coin() + " / " + g.yen() + " / " + g.gold() : "—");
        notice.setText(shown.status()); notice.setToolTipText(shown.status());
        boolean online = shown.state() == AccountSession.State.ONLINE;
        choose.setEnabled(shown.state() == AccountSession.State.CHARACTERS && !g.characters().isEmpty());
        use.setEnabled(online && g.inventoryReady()); skillButton.setEnabled(online && !g.skills().isEmpty());
        npcButton.setEnabled(online && g.mapReady());
        if (!Objects.equals(characterKey, g.characters())) {
            character.removeAllItems(); for (var c : g.characters()) character.addItem(c); characterKey = g.characters();
        }
        if (!Objects.equals(bagKey, g.bag())) {
            Object key = selectedValue(bagTable, 0); bagModel.setRowCount(0);
            for (var item : g.bag()) bagModel.addRow(new Object[]{item.slot(), item.name(), item.quantity(), item.locked() ? "Có" : "Không", item.upgrade(), item.expires() ? "Có" : "—", item.id()});
            restoreSelection(bagTable, key); bagKey = g.bag();
        }
        if (!Objects.equals(skillKey, g.skills())) {
            skillModel.setRowCount(0);
            for (var skill : g.skills()) skillModel.addRow(new Object[]{skill.id(), skill.name(), skill.point(), skill.mana(), skill.cooldown()});
            skillKey = g.skills();
        }
        if (!Objects.equals(entityKey, g.entities())) {
            entityModel.setRowCount(0);
            for (var entity : g.entities()) entityModel.addRow(new Object[]{entity.id(), entity.kind(), entity.name(), entity.x(), entity.y(), entity.hp()});
            entityKey = g.entities();
        }
        if (menuRevision != g.menuRevision()) {
            menuPanel.removeAll();
            if (g.menu().isEmpty()) menuPanel.add(label("Chưa có menu từ server.", 14, MUTED));
            AccountSession target = selected; long generation = shown.generation(), revision = g.menuRevision();
            for (int i = 0; i < g.menu().size(); i++) {
                final int index = i;
                JButton choice = button(g.menu().get(i), false); choice.setAlignmentX(Component.LEFT_ALIGNMENT);
                choice.addActionListener(e -> perform(() -> target.chooseMenu(generation, revision, index)));
                menuPanel.add(choice); menuPanel.add(Box.createVerticalStrut(8));
            }
            menuRevision = g.menuRevision(); menuPanel.revalidate(); menuPanel.repaint();
        }
        setTextIfChanged(overview, "NHÂN VẬT\n\nTên: " + value(g.name()) + "\nGia tộc: " + value(g.clan()) + "\nKinh nghiệm: " + (g.characterReady() ? g.exp() : "—")
            + "\nVị trí: " + (g.mapReady() ? g.x() + ", " + g.y() : "—")
            + "\n\nKẾT NỐI\n\n" + shown.status() + "\nGói nhận / gửi: " + shown.received() + " / " + shown.sent()
            + "\nItem templates: " + g.templates() + "\nTúi đồ: " + (g.inventoryReady() ? "Đã tải" : "Chưa sẵn sàng")
            + "\n\nTHÔNG BÁO SERVER\n\n" + value(g.notice()));
        setTextIfChanged(settingsSummary, "CÀI ĐẶT RIÊNG CỦA " + p.label() + "\n\nServer: " + p.host() + ":" + p.port()
            + "\nUsername: " + p.username() + "\nNhân vật ưu tiên: " + value(p.character())
            + "\nTự kết nối lại: " + (p.reconnect() && p.retries() > 0 ? "Bật · " + Math.min(3, p.retries()) + " lượt đầu nhanh, sau đó 5 phút/lần" : "Tắt")
            + "\nServer ID: " + p.serverId() + "\nProtocol: 2.5.1\n\nCấu hình kết nối mới áp dụng ở lần đăng nhập tiếp theo."
            + "\nCấu hình các tài khoản khác không bị thay đổi.\n\nMật khẩu chỉ giữ trong bộ nhớ, không lưu trên ổ đĩa."
            + "\nThư mục dữ liệu:\n" + dataRoot);
        if (manager.debug() && tabs.getSelectedComponent() == opcodePanel && !pauseLog.isSelected()
                && selected.log().revision() != logRevision) refreshLog();
    }
    private void refreshLog() {
        String query = opcodeFilter.getText().strip().toLowerCase(Locale.ROOT);
        displayedLog = selected.log().entries().stream().filter(e -> query.isEmpty()
            || (e.name() + " " + e.command() + "/" + e.sub()).toLowerCase(Locale.ROOT).contains(query)).toList();
        logModel.setRowCount(0);
        DateTimeFormatter time = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
        for (var e : displayedLog) logModel.addRow(new Object[]{time.format(e.time()), e.direction(),
            e.command() == 256 ? "—" : e.command() + (e.sub() == 256 ? "" : "/" + e.sub()), e.name(), e.length()});
        logRevision = selected.log().revision();
    }
    private void packetSelection() {
        int row = logTable.getSelectedRow();
        if (row < 0) return;
        row = logTable.convertRowIndexToModel(row);
        if (row >= displayedLog.size()) return;
        var e = displayedLog.get(row);
        packetDetail.setText(e.name() + "  ·  Phiên #" + e.generation() + "  ·  #" + e.sequence()
            + "\n\n" + e.detail() + "\n\nTên opcode chỉ là đối chiếu source; gói chưa có decoder vẫn được ghi nhận.");
        packetDetail.setCaretPosition(0);
    }
    private void login(AccountSession session) {
        char[] secret = secrets.get(session.profile().id());
        if (secret == null || secret.length == 0) {
            if (session.profile().password() != null && !session.profile().password().isEmpty()) {
                secret = session.profile().password().toCharArray();
                secrets.put(session.profile().id(), secret);
            }
        }
        if (secret == null || secret.length == 0) {
            JPasswordField field = new JPasswordField(22);
            if (JOptionPane.showConfirmDialog(this, field, "Mật khẩu · " + session.profile().label(), JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            secret = field.getPassword(); field.setText(""); secrets.put(session.profile().id(), secret);
            Profile updated = session.profile().withPassword(new String(secret));
            session.updateProfile(updated);
            files.execute(() -> { try { store.save(updated); } catch (Exception ignored) {} });
        }
        char[] value = secret;
        perform(() -> manager.connect(session, value));
    }
    private void useItem() {
        if (selected == null || shown == null || bagTable.getSelectedRow() < 0) return;
        int row = bagTable.convertRowIndexToModel(bagTable.getSelectedRow()), slot = (Integer)bagModel.getValueAt(row, 0);
        AccountSession target = selected; long gen = shown.generation(), revision = shown.game().inventoryRevision();
        if (JOptionPane.showConfirmDialog(this, "Dùng " + bagModel.getValueAt(row, 1) + " ở ô " + slot + "\nTài khoản: "
                + target.profile().label(), "Dùng vật phẩm", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION)
            perform(() -> target.useItem(gen, revision, slot));
    }
    private void edit(AccountSession session) {
        Profile p = session == null ? Profile.blank() : session.profile();
        JTextField label = new JTextField(p.label()), user = new JTextField(p.username()), host = new JTextField(p.host());
        JTextField preferred = new JTextField(p.character());
        JPasswordField password = new JPasswordField();
        JPasswordField proxy = new JPasswordField(p.proxy() == null ? "" : p.proxy().inputValue());
        proxy.setToolTipText("SOCKS5: host:port:pass (user proxyuser) hoặc host:port:user:pass. Lưu cùng hồ sơ; trống để bỏ proxy. Áp dụng lần kết nối tới.");
        JSpinner port = new JSpinner(new SpinnerNumberModel(p.port(), 1, 65535, 1));
        JSpinner retry = new JSpinner(new SpinnerNumberModel(p.retries(), 0, 10, 1));
        JSpinner server = new JSpinner(new SpinnerNumberModel(p.serverId(), 0, 127, 1));
        JCheckBox reconnect = new JCheckBox("Tự kết nối lại khi lỗi mạng", p.reconnect());
        JComboBox<String> cloneSource = new JComboBox<>();
        List<AccountSession> allAccounts = manager.all();
        if (session == null && !allAccounts.isEmpty()) {
            cloneSource.addItem("— Không sao chép (mặc định) —");
            for (AccountSession s : allAccounts) cloneSource.addItem(s.profile().label() + " (" + s.profile().username() + ")");
            cloneSource.addActionListener(e -> {
                int idx = cloneSource.getSelectedIndex();
                if (idx > 0) {
                    AccountSession src = allAccounts.get(idx - 1);
                    host.setText(src.profile().host());
                    port.setValue(src.profile().port());
                    reconnect.setSelected(src.profile().reconnect());
                    retry.setValue(src.profile().retries());
                    server.setValue(src.profile().serverId());
                }
            });
        }
        JPanel form = new JPanel(new GridLayout(0, 2, 10, 12)); form.setPreferredSize(new Dimension(650, 430));
        List<Object[]> fieldList = new ArrayList<>();
        if (session == null && !allAccounts.isEmpty()) {
            fieldList.add(new Object[]{"Sao chép cài đặt từ", cloneSource});
        }
        fieldList.addAll(List.of(
            new Object[]{"Tên hiển thị", label}, new Object[]{"Username", user}, new Object[]{"Mật khẩu (trống: giữ trong bộ nhớ)", password},
            new Object[]{"Server", host}, new Object[]{"Port", port}, new Object[]{"Proxy SOCKS5 (lưu; host:port:user:pass)", proxy}, new Object[]{"Nhân vật ưu tiên (không bắt buộc)", preferred},
            new Object[]{"Kết nối lại", reconnect}, new Object[]{"Số lần thử tối đa", retry}, new Object[]{"Server ID trong gói login", server}
        ));
        for (Object[] field : fieldList) { form.add(new JLabel((String)field[0])); form.add((Component)field[1]); }
        if (JOptionPane.showConfirmDialog(this, form, session == null ? "Thêm tài khoản" : "Cài đặt · " + p.label(),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        try {
            int cloneIdx = cloneSource.getSelectedIndex();
            AccountSession cloneSrc = (session == null && cloneIdx > 0) ? allAccounts.get(cloneIdx - 1) : null;
            UUID cloneSrcId = cloneSrc != null ? cloneSrc.profile().id() : null;
            char[] secret = password.getPassword(); password.setText("");
            Profile updated = new Profile(p.id(), label.getText(), user.getText(), host.getText(), (Integer)port.getValue(),
                preferred.getText(), reconnect.isSelected(), (Integer)retry.getValue(), (Integer)server.getValue(),
                SocksProxy.parse(new String(proxy.getPassword())),
                secret.length > 0 ? new String(secret) : p.password());
            files.execute(() -> {
                try {
                    if (cloneSrcId != null) {
                        manager.cloneSettings(cloneSrcId, updated.id());
                    }
                    store.save(updated);
                    SwingUtilities.invokeLater(() -> {
                        AccountSession target = session == null ? manager.add(updated) : session;
                        if (session != null) target.updateProfile(updated);
                        if (secret.length > 0) {
                            char[] old = secrets.put(updated.id(), secret);
                            if (old != null) Arrays.fill(old, '\0');
                        }
                        accounts.fireTableDataChanged();
                        int index = manager.all().indexOf(target); accountTable.setRowSelectionInterval(index, index);
                        selectAccount();
                    });
                } catch (IOException ex) {
                    Arrays.fill(secret, '\0'); SwingUtilities.invokeLater(() -> error("Không lưu được cấu hình: " + ex.getClass().getSimpleName()));
                }
            });
        } catch (RuntimeException ex) { error(ex.getMessage()); }
    }
    private void removeSelected() {
        AccountSession target = selected;
        if (target == null) return;
        if (target.active()) { error("Ngắt tài khoản trước khi xóa hồ sơ."); return; }
        if (JOptionPane.showConfirmDialog(this, "Xóa hồ sơ " + target.profile().label() + "?", "Xóa hồ sơ",
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        files.execute(() -> {
            try {
                store.delete(target.profile().id());
                SwingUtilities.invokeLater(() -> {
                    manager.remove(target.profile().id()); checked.remove(target.profile().id());
                    char[] secret = secrets.remove(target.profile().id()); if (secret != null) Arrays.fill(secret, '\0');
                    selected = null; accounts.fireTableDataChanged();
                    if (accounts.getRowCount() > 0) accountTable.setRowSelectionInterval(0, 0);
                    update();
                });
            } catch (IOException ex) { SwingUtilities.invokeLater(() -> error("Không xóa được cấu hình")); }
        });
    }
    private void exportLog() {
        if (selected == null) return;
        List<PacketLog.Entry> entries = selected.log().entries();
        JFileChooser chooser = new JFileChooser(); chooser.setSelectedFile(new File("pbe-session.log"));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path file = chooser.getSelectedFile().toPath();
        if (Files.exists(file) && JOptionPane.showConfirmDialog(this, "Ghi đè file log đã có?", "Xuất log",
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        files.execute(() -> {
            try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                for (var e : entries) {
                    writer.write(e.time() + " gen=" + e.generation() + " " + e.direction() + " " + e.name() + " " + e.length() + "B " + e.detail());
                    writer.newLine();
                }
            } catch (IOException ex) { SwingUtilities.invokeLater(() -> error("Không xuất được log")); }
        });
    }
    void shutdown() {
        refresh.stop(); files.shutdown();
        secrets.values().forEach(s -> Arrays.fill(s, '\0')); secrets.clear();
    }
    @FunctionalInterface private interface Operation { void run() throws Exception; }
    private void perform(Operation op) { try { op.run(); } catch (Exception e) { error(e.getMessage()); } }
    private void error(String text) { JOptionPane.showMessageDialog(this, text, "PBE Client", JOptionPane.INFORMATION_MESSAGE); }
    private static String value(String text) { return text.isEmpty() ? "—" : text; }
    private static void setTextIfChanged(JTextArea area, String text) { if (!area.getText().equals(text)) area.setText(text); }
    private static Object selectedValue(JTable table, int column) {
        int row = table.getSelectedRow(); return row < 0 ? null : table.getModel().getValueAt(table.convertRowIndexToModel(row), column);
    }
    private static void restoreSelection(JTable table, Object key) {
        if (key == null) return;
        for (int i = 0; i < table.getModel().getRowCount(); i++)
            if (Objects.equals(table.getModel().getValueAt(i, 0), key)) { int row = table.convertRowIndexToView(i); table.setRowSelectionInterval(row, row); return; }
    }
    private final class AccountTable extends AbstractTableModel {
        public int getRowCount() { return manager == null ? 0 : manager.all().size(); }
        public int getColumnCount() { return 4; }
        public String getColumnName(int c) { return new String[]{"", "Tài khoản", "IP", "Trạng thái"}[c]; }
        public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }
        public boolean isCellEditable(int row, int c) { return c == 0; }
        public Object getValueAt(int row, int c) {
            var s = manager.all().get(row);
            if (c == 0) return checked.contains(s.profile().id());
            if (c == 1) return s.profile().label();
            if (c == 2) return s.profile().proxy() != null ? s.profile().proxy().host() : HeadlessCli.getMyIp();
            return s.state().label;
        }
        public void setValueAt(Object value, int row, int c) {
            UUID id = manager.all().get(row).profile().id();
            if (Boolean.TRUE.equals(value)) checked.add(id); else checked.remove(id);
            fireTableCellUpdated(row, c);
        }
    }
    private static DefaultTableModel model(String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override public boolean isCellEditable(int r, int c) { return false; }
            @Override public Class<?> getColumnClass(int c) { return getRowCount() > 0 && getValueAt(0,c) != null ? getValueAt(0,c).getClass() : Object.class; }
        };
    }
    private static JTable table(TableModel model) {
        JTable table = new JTable(model); table.setRowHeight(34); table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0)); table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true); table.setBackground(Color.WHITE);
        table.getTableHeader().setBackground(new Color(235, 241, 243));
        table.getTableHeader().setForeground(MUTED); table.getTableHeader().setPreferredSize(new Dimension(0, 36));
        if (model instanceof DefaultTableModel) table.setAutoCreateRowSorter(true);
        return table;
    }
    private static JScrollPane scroll(Component component) {
        JScrollPane pane = new JScrollPane(component); pane.setBorder(new LineBorder(LINE));
        pane.getViewport().setBackground(Color.WHITE); return pane;
    }
    private static JPanel card() {
        JPanel panel = new JPanel(); panel.setBackground(Color.WHITE);
        panel.setBorder(new CompoundBorder(new LineBorder(LINE), new EmptyBorder(16, 16, 16, 16))); return panel;
    }
    private static JPanel content() {
        JPanel panel = new JPanel(new BorderLayout(12, 14)); panel.setBackground(Color.WHITE);
        panel.setBorder(new EmptyBorder(18, 18, 18, 18)); return panel;
    }
    private static JComponent metric(String name, JLabel value, String detail) {
        JPanel panel = card(); panel.setLayout(new BorderLayout(0, 10)); panel.setPreferredSize(new Dimension(100, 120));
        panel.add(label(name, 11, MUTED), BorderLayout.NORTH); panel.add(value, BorderLayout.CENTER);
        panel.add(label(detail, 11, MUTED), BorderLayout.SOUTH); return panel;
    }
    private static JLabel label(String text, int size, Color color) {
        JLabel label = new JLabel(text); label.setFont(new Font("SansSerif", size >= 19 ? Font.BOLD : Font.PLAIN, size));
        label.setForeground(color); return label;
    }
    private static JTextArea area() {
        JTextArea area = new JTextArea(); area.setEditable(false); area.setLineWrap(true); area.setWrapStyleWord(true);
        area.setMargin(new Insets(18, 18, 18, 18)); area.setFont(new Font("SansSerif", Font.PLAIN, 14));
        area.setForeground(INK); area.setBackground(Color.WHITE); return area;
    }
    private static JButton button(String title, boolean primary) {
        JButton button = new JButton(title); button.setFocusPainted(false); button.setOpaque(true);
        button.setBackground(primary ? GREEN : Color.WHITE); button.setForeground(primary ? Color.WHITE : INK);
        button.setBorder(new CompoundBorder(new LineBorder(primary ? GREEN : LINE), new EmptyBorder(9, 12, 9, 12)));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)); return button;
    }
}
