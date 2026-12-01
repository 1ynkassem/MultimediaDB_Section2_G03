import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.List;
import java.util.*;

/** MDIP guided desktop application (Java 17). */
public final class MDIPDesktopGUI extends JFrame {

    private static final int IMAGE_SIZE = 640;
    private static final double TRUST_THRESHOLD = 0.60;
    private static final Color NAVY = new Color(27, 34, 56);
    private static final Color PURPLE = new Color(83, 60, 158);
    private static final Color INK = new Color(37, 43, 63);
    private static final String FONT = "SansSerif";
    private static final int MAX_LOG_LINES = 2000;
    private static final int TRIM_TO_LINES = 1700;

    private final Path root = findRoot();
    private final Path database = root.resolve("java_code/database/mdip.sqlite");
    private final JTabbedPane tabs = new JTabbedPane();
    private final JTextArea log = new JTextArea();
    private final JLabel progress = new JLabel("Ready");
    private final JProgressBar progressBar = new JProgressBar();
    private final List<JButton> trackedButtons = new ArrayList<>();

    private final JLabel fileInfo = text("No image selected");
    private final JLabel filePreview = preview();
    private final JLabel detectInfo = text("Choose an image in Step 1.");
    private final JLabel sourceInfo = text("No verified clean source selected.");
    private final JLabel attackInfo = text("No attack attempted.");
    private final JLabel diagnosisInfo = text("No image diagnosed yet.");
    private final JLabel restoreInfo = text("Preview restoration before saving.");
    private final JLabel libraryPreview = preview();
    private final JLabel libraryInfo = text("Select a record in the table.");

    private final JTextField targetField = new JTextField("cat", 14);
    private final JTextField searchField = new JTextField(18);
    private final JComboBox<Reference> referenceBox = new JComboBox<>();
    private final JComboBox<String> attackMethodBox = new JComboBox<>(new String[]{"ifgsm", "targeted-noise"});

    // V5 default 4/255: at 8/255 the I-FGSM pattern became visible in flat areas (snow, grey letterbox bars)
    // in the cross-test, while 4/255 still flipped YOLO on 3/3 tested sources (PSNR ~45 dB, SSIM ~0.98).
    private final JSpinner epsilonSpinner =
            new JSpinner(new SpinnerNumberModel(4, 1, 8, 1));
    private final JSpinner stepsSpinner =
            new JSpinner(new SpinnerNumberModel(10, 1, 100, 1));

    private final JComboBox<String> filterBox = new JComboBox<>(
            new String[]{
                    "All", "clean", "poisoned", "restored",
                    "FLAGGED", "REVIEW", "NOT_FLAGGED", "INCONCLUSIVE"
            }
    );

    private final DefaultTableModel model = new DefaultTableModel(
            new String[]{
                    "ID", "Status", "Actual/stored label",
                    "YOLO top", "Confidence", "Diagnosis",
                    "Parent", "Label source"
            }, 0
    ) {
        @Override
        public boolean isCellEditable(int r, int c) {
            return false;
        }

        @Override
        public Class<?> getColumnClass(int c) {
            return c == 0 ? Long.class : String.class;
        }
    };

    private final JTable table = new JTable(model);
    private final TableRowSorter<DefaultTableModel> sorter =
            new TableRowSorter<>(model);

    // Only accessed on the Swing event-dispatch thread.
    private boolean refreshingLibrary;

    private volatile Path chosenImage;
    private volatile long cleanId = -1;
    private volatile long poisonedId = -1;
    private volatile long lastAttackId = -1;
    // Access preview state only on the Swing event-dispatch thread.
    private long previewImageId = -1;
    private MDIPAdaptiveRecovery.Result previewResult;
    private JButton saveRecoveryButton;
    private volatile boolean running = false;

    private record Prediction(
            String label,
            double confidence
    ) {}

    private record Reference(
            long id,
            String label,
            double confidence
    ) {
        @Override
        public String toString() {
            return String.format(
                    Locale.US,
                    "Image %d - %s (%.1f%%)",
                    id,
                    label,
                    confidence * 100
            );
        }
    }

    @FunctionalInterface
    private interface Job {
        void execute() throws Exception;
    }

    // =====================================================
    // HELP BUTTON
    // =====================================================

    private static final class HelpButton extends JButton {

        HelpButton(String title, String what, String clicks, String expect) {
            super("?");
            setFocusable(false);
            setMargin(new Insets(1, 7, 1, 7));
            setFont(getFont().deriveFont(Font.BOLD));
            setToolTipText("Help: " + title);

            addActionListener(e -> {
                String html = "<html><body style='width:380px'>"
                        + "<h3>" + title + "</h3>"
                        + "<b>What this does</b><br>" + what + "<br><br>"
                        + "<b>What to click</b><br>" + clicks + "<br><br>"
                        + "<b>What to expect</b><br>" + expect
                        + "</body></html>";

                JOptionPane.showMessageDialog(
                        SwingUtilities.getWindowAncestor(this),
                        new JLabel(html),
                        "Help: " + title,
                        JOptionPane.INFORMATION_MESSAGE
                );
            });
        }
    }

    // =====================================================
    // STARTUP
    // =====================================================

    public MDIPDesktopGUI() throws Exception {

        super("MDIP | Guided Image Security Workflow");

        // V5: a fresh clone or a deleted database starts with an empty, fully migrated schema
        // (idempotent; existing databases are only upgraded with backward-compatible migrations).
        MDIPDatabase.main(new String[]{"migrate"});
        if (!Files.isRegularFile(database)) {
            throw new IOException(
                    "Database not found: " + database
            );
        }
        initializeAuditTable();

        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(1100, 760));
        setSize(1420, 900);
        setLocationRelativeTo(null);
        setLayout(new BorderLayout());

        buildInterface();
        refreshLibrary();
    }

    public static void main(String[] args) {

        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(
                        UIManager.getSystemLookAndFeelClassName()
                );

                new MDIPDesktopGUI().setVisible(true);

            } catch (Exception e) {
                JOptionPane.showMessageDialog(
                        null,
                        describe(e),
                        "MDIP startup",
                        JOptionPane.ERROR_MESSAGE
                );
            }
        });
    }

    private static Path findRoot() {

        for (
                Path p = Path.of("")
                        .toAbsolutePath()
                        .normalize();

                p != null;

                p = p.getParent()
        ) {
            if (Files.isRegularFile(
                    p.resolve("java_code/pom.xml")
            )) {
                return p;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    // =====================================================
    // ERROR MESSAGE HELPER
    // =====================================================

    private static String describe(Throwable t) {

        Throwable current = t;

        while (
                current.getCause() != null
                        && current.getCause() != current
        ) {
            current = current.getCause();
        }

        String message = current.getMessage();

        return (message == null || message.isBlank())
                ? current.getClass().getSimpleName()
                : message;
    }

    // =====================================================
    // MAIN INTERFACE
    // =====================================================

    private void buildInterface() {

        JPanel header = new JPanel(new BorderLayout());
        header.setBackground(NAVY);
        header.setBorder(
                new EmptyBorder(17, 23, 17, 23)
        );

        JLabel name = new JLabel(
                "MDIP   |   GUIDED MULTIMEDIA WORKFLOW"
        );

        name.setForeground(Color.WHITE);
        name.setFont(
                new Font(FONT, Font.BOLD, 21)
        );
        header.add(name, BorderLayout.WEST);

        JLabel tech = new JLabel(
                "YOLOv8  |  Java  |  SQLite  |  CBIR"
        );
        tech.setForeground(new Color(215, 208, 238));
        header.add(tech, BorderLayout.EAST);

        add(header, BorderLayout.NORTH);

        tabs.setFont(
                new Font(FONT, Font.BOLD, 14)
        );

        tabs.addTab("1  Choose file", choosePage());
        tabs.addTab("2  Detect & save", detectPage());
        tabs.addTab("3  Attack", attackPage());
        tabs.addTab("4  Diagnose", diagnosisPage());
        tabs.addTab("5  Restore", restorationPage());
        tabs.addTab("6  Library / CBIR", libraryPage());

        log.setEditable(false);
        log.setFont(
                new Font(Font.MONOSPACED, Font.PLAIN, 12)
        );
        log.setBackground(new Color(25, 30, 45));
        log.setForeground(new Color(238, 240, 247));
        log.setBorder(
                new EmptyBorder(10, 12, 10, 12)
        );

        JPanel output = new JPanel(new BorderLayout());
        output.setBackground(NAVY);

        JLabel caption = new JLabel("   EXECUTION LOG");
        caption.setForeground(Color.WHITE);

        output.add(caption, BorderLayout.NORTH);
        output.add(new JScrollPane(log), BorderLayout.CENTER);

        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setOpaque(false);

        progress.setForeground(Color.WHITE);
        progress.setBorder(
                new EmptyBorder(5, 10, 5, 10)
        );

        progressBar.setIndeterminate(false);
        progressBar.setVisible(false);
        progressBar.setPreferredSize(new Dimension(160, 14));

        statusBar.add(progress, BorderLayout.CENTER);
        statusBar.add(progressBar, BorderLayout.EAST);

        output.add(statusBar, BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                tabs,
                output
        );

        split.setResizeWeight(0.73);
        split.setDividerLocation(610);
        split.setBorder(null);

        add(split, BorderLayout.CENTER);

        append(
                "Start at Step 1. Weak YOLO predictions " +
                        "(below 60%) will NOT become trusted labels."
        );
    }

    // =====================================================
    // STEP 1 - CHOOSE IMAGE
    // =====================================================

    private JPanel choosePage() {

        JPanel p = page(
                "STEP 1 - CHOOSE AN IMAGE",
                "Select a JPG or PNG from the file picker. " +
                        "No image path or class name needs to be typed.",
                "Picks a photo from your computer to bring into MDIP.",
                "Click CHOOSE IMAGE FILE, pick a JPG or PNG, then "
                        + "click NEXT: DETECT WITH YOLO.",
                "A preview of your photo and its pixel size."
        );

        addRow(
                p,
                action(
                        "1. CHOOSE IMAGE FILE",
                        true,
                        this::chooseImage
                )
        );

        addRow(p, fileInfo);
        addRow(p, filePreview);

        addRow(
                p,
                action(
                        "NEXT: DETECT WITH YOLO",
                        false,
                        () -> {
                            if (chosenImage == null) {
                                alert("Choose an image first.");
                                return;
                            }

                            tabs.setSelectedIndex(1);
                        }
                )
        );

        return scroll(p);
    }

    // =====================================================
    // STEP 2 - DETECT AND SAVE
    // =====================================================

    private JPanel detectPage() {

        JPanel p = page(
                "STEP 2 - DETECT & SAVE",
                "YOLO detects the object. Predictions below " +
                        "60% remain UNKNOWN. Even high scores require " +
                        "visual confirmation.",
                "Saves your chosen photo into the database and runs "
                        + "YOLO on it once.",
                "Click RUN YOLO + SAVE IMAGE, then open Library to "
                        + "confirm the actual label.",
                "A new image ID, YOLO's guess and its confidence."
        );

        addRow(
                p,
                action(
                        "2. RUN YOLO + SAVE IMAGE",
                        true,
                        this::ingest
                )
        );

        addRow(p, detectInfo);

        addRow(
                p,
                text(
                        "After detection, open Library and click " +
                                "CONFIRM ACTUAL LABEL before using a new " +
                                "image as an attack source."
                )
        );

        addRow(
                p,
                action(
                        "GO TO LIBRARY TO VERIFY",
                        false,
                        () -> {
                            refreshLibrary(cleanId > 0 ? cleanId : null, cleanId > 0);
                            tabs.setSelectedIndex(5);
                        }
                )
        );

        return scroll(p);
    }

    // =====================================================
    // STEP 3 - ATTACK
    // =====================================================


    // Read-only visualization. No detector calls, database writes or submission exports.
    private void showNoiseVisualization() {
        try {
            if (cleanId <= 0) {
                alert("Choose a clean source in Library first.");
                return;
            }
            final long source = cleanId;
            final BufferedImage original = ImageIO.read(imagePath(source).toFile());
            if (original == null) throw new IOException("Cannot read original image.");
            BufferedImage candidate = null;
            long attackId = -1;
            // Use only an attack with recorded lineage to the current source.
            try (Connection db = connect(); PreparedStatement ps = db.prepareStatement(
                    "SELECT poisoned_image_id FROM guided_attack_runs WHERE source_image_id=? ORDER BY id DESC LIMIT 1")) {
                ps.setLong(1, source);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) attackId = rs.getLong(1);
                }
            }
            if (attackId > 0) candidate = ImageIO.read(imagePath(attackId).toFile());
            final BufferedImage attacked = candidate != null && candidate.getWidth() == original.getWidth()
                    && candidate.getHeight() == original.getHeight() ? candidate : null;
            JComboBox<String> mode = new JComboBox<>(new String[]{"Visible uniform noise (preview only)",
                    "Amplified absolute difference (latest recorded attack)"});
            JSlider strength = new JSlider(1, 64, 32);
            strength.setMajorTickSpacing(16); strength.setPaintTicks(true);
            JComboBox<Integer> gain = new JComboBox<>(new Integer[]{1, 5, 10, 20});
            gain.setSelectedItem(10);
            JLabel left = new JLabel("Original", SwingConstants.CENTER);
            JLabel right = new JLabel("Preview", SwingConstants.CENTER);
            left.setVerticalTextPosition(SwingConstants.BOTTOM); left.setHorizontalTextPosition(SwingConstants.CENTER);
            right.setVerticalTextPosition(SwingConstants.BOTTOM); right.setHorizontalTextPosition(SwingConstants.CENTER);
            left.setIcon(new ImageIcon(original.getScaledInstance(340, 340, Image.SCALE_SMOOTH)));
            JLabel info = new JLabel();
            JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
            controls.add(mode); controls.add(new JLabel("Noise amplitude:")); controls.add(strength);
            controls.add(new JLabel("Difference gain:")); controls.add(gain);
            JPanel pictures = new JPanel(new GridLayout(1, 2, 12, 0));
            pictures.add(left); pictures.add(right);
            Runnable refresh = () -> {
                boolean diff = mode.getSelectedIndex() == 1;
                strength.setEnabled(!diff); gain.setEnabled(diff);
                if (diff && attacked == null) {
                    right.setIcon(null); right.setText("No aligned recorded attack for this source");
                    info.setText("Select a source with a recorded attack of matching dimensions."); return;
                }
                int amplitude = strength.getValue();
                int multiplier = (Integer) gain.getSelectedItem();
                Random random = new Random(42);
                BufferedImage out = new BufferedImage(original.getWidth(), original.getHeight(), BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < out.getHeight(); y++) {
                    for (int x = 0; x < out.getWidth(); x++) {
                        int a = original.getRGB(x, y), b = diff ? attacked.getRGB(x, y) : 0;
                        int rgb = 0;
                        for (int shift : new int[]{16, 8, 0}) {
                            int v = (a >> shift) & 255;
                            int value = diff ? Math.abs(v - ((b >> shift) & 255)) * multiplier
                                    : v + random.nextInt(2 * amplitude + 1) - amplitude;
                            rgb |= Math.max(0, Math.min(255, value)) << shift;
                        }
                        out.setRGB(x, y, rgb);
                    }
                }
                right.setIcon(new ImageIcon(out.getScaledInstance(340, 340, Image.SCALE_SMOOTH)));
                right.setText(diff ? "Absolute difference x" + multiplier : "Visible noise preview");
                info.setText(diff ? "Display gain only; stored attacked pixels unchanged."
                        : "Uniform noise amplitude " + amplitude + "/255; seed 42; not an attack result.");
            };
            mode.addActionListener(e -> refresh.run());
            strength.addChangeListener(e -> { if (!strength.getValueIsAdjusting()) refresh.run(); });
            gain.addActionListener(e -> refresh.run());
            JPanel panel = new JPanel(new BorderLayout(8, 8));
            panel.add(controls, BorderLayout.NORTH); panel.add(pictures, BorderLayout.CENTER);
            JPanel footer = new JPanel(new GridLayout(2, 1));
            footer.add(info); footer.add(new JLabel("DEMO ONLY: no inference, no database writes, no submission export."));
            panel.add(footer, BorderLayout.SOUTH);
            refresh.run();
            JOptionPane.showMessageDialog(this, panel, "Noise visualization - source " + source, JOptionPane.PLAIN_MESSAGE);
        } catch (Exception e) {
            alert("Noise visualization: " + describe(e));
        }
    }

    private JPanel attackPage() {

        JPanel p = page(
                "STEP 3 - REFERENCE-GUIDED ATTACK",
                "Use a correctly recognized, visually confirmed " +
                        "clean source and a trusted target reference.",
                "Creates a poisoned copy of your clean source so YOLO "
                        + "sees the target class while a human still sees "
                        + "the original object.",
                "1) Pick a clean source in Library. 2) Type a target "
                        + "class and click FIND ELIGIBLE TARGET "
                        + "REFERENCES. 3) Pick a reference. 4) Set "
                        + "epsilon and iterations. 5) Click RUN GUIDED "
                        + "ATTACK.",
                "A new poisoned image ID, whether the target label "
                        + "was reached above threshold, and the "
                        + "confidences recorded."
        );

        addRow(p, sourceInfo);
        addRow(p, text("Target class:"), targetField);

        addRow(
                p,
                action(
                        "FIND ELIGIBLE TARGET REFERENCES",
                        false,
                        this::findReferences
                )
        );

        addRow(
                p,
                text("Reference image:"),
                referenceBox
        );

        addRow(p, text("Attack method:"), attackMethodBox);
        addRow(p, text("I-FGSM: gradient-based. Targeted noise: uniform random candidates. Neither guarantees success."));

        addRow(
                p,
                text("Epsilon (1-8, PDF recommends 2-8):"),
                epsilonSpinner,
                text("Iterations / noise trials (1-100):"),
                stepsSpinner
        );

        addRow(
                p,
                action(
                        "3. RUN GUIDED ATTACK",
                        true,
                        this::attack
                )
        );

        addRow(p, attackInfo);
        addRow(p, action("VISIBLE NOISE / DIFFERENCE MAP (DEMO ONLY)", false,
                this::showNoiseVisualization));


        addRow(
                p,
                action(
                        "NEXT: DIAGNOSE",
                        false,
                        this::diagnoseLastAttacked
                )
        );

        return scroll(p);
    }

    // =====================================================
    // STEP 4 - DIAGNOSIS
    // =====================================================

    private JPanel diagnosisPage() {

        JPanel p = page(
                "STEP 4 - AUTOMATIC DIAGNOSIS",
                "Diagnoses ANY image, not only one you just attacked. " +
                        "Uses trusted visual similarity and YOLO " +
                        "detection mismatch. REVIEW is a valid outcome.",
                "Decides whether an image looks poisoned, using "
                        + "CBIR plus YOLO signals, and suggests the "
                        + "next step.",
                "Select an image in the Library tab, come back here, "
                        + "and click DIAGNOSE SELECTED IMAGE. Or use "
                        + "DIAGNOSE LAST ATTACKED IMAGE.",
                "A verdict (FLAGGED, NOT_FLAGGED, REVIEW or "
                        + "INCONCLUSIVE) and an offer to go to Restore "
                        + "or Attack next."
        );

        addRow(p, diagnosisInfo);

        addRow(
                p,
                action(
                        "4. DIAGNOSE SELECTED LIBRARY IMAGE",
                        true,
                        () -> runDiagnosis(selectedIdOrNull())
                ),

                action(
                        "DIAGNOSE LAST ATTACKED IMAGE",
                        false,
                        this::diagnoseLastAttacked
                )
        );

        addRow(
                p,
                action(
                        "NEXT: PREVIEW RESTORATION",
                        false,
                        () -> {
                            if (poisonedId <= 0) {
                                alert(
                                        "Choose a poisoned image first."
                                );
                                return;
                            }

                            tabs.setSelectedIndex(4);
                        }
                )
        );

        return scroll(p);
    }

    private void diagnoseLastAttacked() {
        if (running) return;
        long id = lastAttackId;
        if (id <= 0) {
            try (Connection db = connect();
                 Statement st = db.createStatement();
                 ResultSet rs = st.executeQuery("SELECT g.poisoned_image_id FROM guided_attack_runs g " +
                         "JOIN images i ON i.id=g.poisoned_image_id WHERE i.status='poisoned' " +
                         "ORDER BY g.id DESC LIMIT 1")) {
                if (rs.next()) id = rs.getLong(1);
            } catch (Exception e) { alert(describe(e)); return; }
        }
        if (id <= 0) { alert("No recorded attacked image. Run an attack first."); return; }
        lastAttackId = id;
        poisonedId = id;
        updateWorkflowLabels();
        refreshLibrary(id, true);
        tabs.setSelectedIndex(3);
        runDiagnosis(id);
    }

    private Long selectedIdOrNull() {

        try {
            return selectedId();

        } catch (Exception e) {
            return null;
        }
    }

    private void runDiagnosis(Long idOrNull) {

        if (idOrNull == null) {
            alert(
                    "Select an image in the Library tab first, "
                            + "or run an attack."
            );
            return;
        }

        if (running) return;
        long id = idOrNull;
        try {
            if ("poisoned".equalsIgnoreCase(imageStatus(id))) {
                poisonedId = id;
                updateWorkflowLabels();
            }
        } catch (Exception e) { alert(describe(e)); return; }
        diagnosisInfo.setText("Diagnosing image " + id + "...");

        runJob(
                "Diagnosis",

                () -> MDIPDiagnosis.main(
                        new String[]{
                                "diagnose",
                                Long.toString(id)
                        }
                ),

                () -> showDiagnosisResult(id)
        );
    }

    private void showDiagnosisResult(long id) {

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(
                                "SELECT verdict, reason FROM diagnoses " +
                                        "WHERE image_id=? " +
                                        "ORDER BY id DESC LIMIT 1"
                        )
        ) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    diagnosisInfo.setText(
                            "Image " + id + ": no diagnosis saved."
                    );
                    return;
                }

                String verdict = rs.getString(1);

                String reason = rs.getString(2);
                boolean knownPoison = "poisoned".equalsIgnoreCase(imageStatus(id));
                diagnosisInfo.setText("Image " + id + " | stored status: " +
                        (knownPoison ? "POISONED" : imageStatus(id)) +
                        " | independent diagnosis: " + verdict);
                diagnosisInfo.setToolTipText(reason);
                if (knownPoison) {
                    poisonedId = id;
                    updateWorkflowLabels();
                    refreshLibrary(id, true);
                    if (confirmRoute("Image " + id + " is stored as poisoned.\n" +
                            "Independent diagnosis: " + verdict + "\n" + reason +
                            "\n\nContinue to restoration?")) {
                        tabs.setSelectedIndex(4);
                    }
                } else {
                    routeVerdict(id, verdict);
                }
            }

        } catch (Exception e) {
            diagnosisInfo.setText(describe(e));
        }
    }

    private void routeVerdict(long id, String verdict) {

        String v = verdict == null
                ? ""
                : verdict.trim().toUpperCase(Locale.ROOT);

        switch (v) {

            case "FLAGGED" -> {

                if (
                        confirmRoute(
                                "Image " + id + " looks poisoned. " +
                                        "Go to Restore now?"
                        )
                ) {
                    poisonedId = id;
                    updateWorkflowLabels();
                    tabs.setSelectedIndex(4);
                }
            }

            case "NOT_FLAGGED" -> {
                try {
                    if (!"clean".equalsIgnoreCase(imageStatus(id))) {
                        alert("No anomaly detected in this run. This does not automatically change historical image status; review the record in the library.");
                        return;
                    }
                } catch(Exception e) { alert(describe(e)); return; }

                if (
                        confirmRoute(
                                "Image " + id + " looks genuine. " +
                                        "Use it as the clean source " +
                                        "for a new attack?"
                        )
                ) {
                    cleanId = id;
                    poisonedId = -1;
                    updateWorkflowLabels();
                    tabs.setSelectedIndex(2);
                }
            }

            default -> alert(
                    "Diagnosis: " + v + ". Inspect the image " +
                            "manually; see the execution log for " +
                            "the full reasoning."
            );
        }
    }

    private boolean confirmRoute(String message) {

        return JOptionPane.showConfirmDialog(
                this,
                message,
                "MDIP",
                JOptionPane.YES_NO_OPTION
        ) == JOptionPane.YES_OPTION;
    }

    // =====================================================
    // STEP 5 - RESTORATION
    // =====================================================

    private JPanel restorationPage() {

        JPanel p = page(
                "STEP 5 - DEFENSIVE RESTORATION",
                "Compare all eight filters. Save only when " +
                        "the original detected class is recovered.",
                "Tries Gaussian and median filters on a poisoned "
                        + "image and keeps the one that restores "
                        + "the original YOLO label.",
                "Click PREVIEW ALL EIGHT FILTERS first. If a filter "
                        + "recovers the image, click SAVE ONLY "
                        + "VERIFIED RECOVERY to keep it.",
                "RECOVERED or NOT RECOVERED, the chosen filter, "
                        + "and the before/after confidences."
        );

        addRow(p, restoreInfo);

        addRow(
                p,
                action(
                        "5. PREVIEW ALL EIGHT FILTERS",
                        true,
                        () -> restore(false)
                )
        );

        saveRecoveryButton = action("SAVE ONLY VERIFIED RECOVERY", false, () -> {
            if (confirmRoute("Save the verified recovery for image " + poisonedId + "?")) {
                restore(true);
            }
        });
        saveRecoveryButton.setEnabled(false);
        addRow(p, saveRecoveryButton);

        addRow(
                p,
                action(
                        "REVIEW RESULTS IN LIBRARY",
                        false,
                        () -> {
                            refreshLibrary();
                            tabs.setSelectedIndex(5);
                        }
                )
        );

        return scroll(p);
    }

    // =====================================================
    // STEP 6 - LIBRARY AND CBIR
    // =====================================================

    private JPanel libraryPage() {

        JPanel p = page(
                "STEP 6 - LIBRARY, LABEL REVIEW & CBIR",
                "The actual class and YOLO prediction appear " +
                        "in separate columns. Review the photograph " +
                        "before confirming it.",
                "Browse every image, filter by status or diagnosis, "
                        + "confirm labels, and search by image or text.",
                "Click a row to preview it. Use the buttons below "
                        + "to confirm a label, rerun YOLO, or send the "
                        + "image to Attack, Diagnose, or Restore.",
                "A filtered table and a preview of the selected image."
        );

        addRow(
                p,
                text("Filter:"),
                filterBox,
                text("Search:"),
                searchField,

                action(
                        "APPLY FILTER",
                        false,
                        this::applyFilter
                ),

                action(
                        "REFRESH",
                        false,
                        this::refreshLibrary
                )
        );

        table.setRowSorter(sorter);
        table.setRowHeight(31);

        table.setSelectionMode(
                ListSelectionModel.SINGLE_SELECTION
        );

        table.setFont(
                new Font(FONT, Font.PLAIN, 13)
        );

        table.getTableHeader().setFont(
                new Font(FONT, Font.BOLD, 12)
        );

        table.getSelectionModel().addListSelectionListener(
                e -> {
                    if (!e.getValueIsAdjusting() && !refreshingLibrary) {
                        showSelection();
                    }
                }
        );

        JScrollPane tablePane = new JScrollPane(table);

        tablePane.setPreferredSize(
                new Dimension(1200, 250)
        );

        tablePane.setMaximumSize(
                new Dimension(Integer.MAX_VALUE, 270)
        );

        p.add(tablePane);

        addRow(p, libraryInfo);
        addRow(p, libraryPreview);

        addRow(
                p,

                action(
                        "RECHECK SELECTED WITH YOLO",
                        false,
                        this::recheckSelected
                ),

                action(
                        "CONFIRM ACTUAL LABEL",
                        true,
                        this::confirmActualLabel
                )
        );

        addRow(
                p,

                action(
                        "USE AS CLEAN SOURCE",
                        false,
                        () -> selectWorkflow(true)
                ),

                action(
                        "USE AS POISONED IMAGE",
                        false,
                        () -> selectWorkflow(false)
                ),

                action(
                        "DIAGNOSE SELECTED",
                        false,
                        () -> {
                            try {
                                runDiagnosis(selectedId());
                                tabs.setSelectedIndex(3);

                            } catch (Exception e) {
                                alert(describe(e));
                            }
                        }
                )
        );

        addRow(
                p,

                action(
                        "CBIR: FIND SIMILAR",
                        false,
                        this::searchSimilar
                ),

                action(
                        "SEARCH BY TEXT",
                        false,
                        this::searchText
                ),

                action(
                        "SHOW LINEAGE",
                        false,
                        this::showLineage
                ),

                action(
                        "SHOW ATTACK & FILTER LOGS",
                        false,
                        this::showLogs
                )
        );

        // V5: unannotated submission images in <repo>/images with the doctor's file names.
        addRow(
                p,
                action("EXPORT ORIGINAL IMAGE", false,
                        () -> exportSelected(MDIPImageExporter.Kind.ORIGINAL)),
                action("EXPORT ATTACKED IMAGE", false,
                        () -> exportSelected(MDIPImageExporter.Kind.ATTACKED)),
                action("EXPORT REPAIRED IMAGE", false,
                        () -> exportSelected(MDIPImageExporter.Kind.REPAIRED))
        );
        addRow(
                p,
                action("EXPORT EXPERIMENT", false, this::exportExperiment),
                action("EXPORT ALL VERIFIED EXPERIMENTS", false, () -> runExport(
                        "Export all verified experiments", () -> MDIPImageExporter.exportAllVerified(false))),
                action("OPEN SUBMISSION IMAGES FOLDER", false, this::openSubmissionFolder)
        );

        addRow(
                p,

                action(
                        "DATABASE AUDIT",
                        false,
                        () -> runJob(
                                "Database audit",
                                () -> MDIPBenchmark.main(
                                        new String[]{"audit"}
                                ),
                                null
                        )
                ),

                action(
                        "SYNC DESCRIPTORS",
                        false,
                        () -> runJob(
                                "Descriptor sync",
                                () -> MDIPDescriptorStore.main(
                                        new String[]{"sync"}
                                ),
                                null
                        )
                ),

                action(
                        "READ-ONLY SELF TEST",
                        false,
                        this::selfTest
                )
        );

        return scroll(p);
    }

    // =====================================================
    // IMAGE FILE PICKER
    // =====================================================

    private void chooseImage() {

        Path start = root.resolve("java_code/database/clean");

        JFileChooser chooser = new JFileChooser(
                Files.isDirectory(start)
                        ? start.toFile()
                        : root.toFile()
        );

        chooser.setDialogTitle(
                "Choose a JPG or PNG image"
        );

        chooser.setFileSelectionMode(
                JFileChooser.FILES_ONLY
        );

        chooser.setAcceptAllFileFilterUsed(false);

        chooser.setFileFilter(
                new FileNameExtensionFilter(
                        "Image files",
                        "png",
                        "jpg",
                        "jpeg",
                        "bmp"
                )
        );

        if (
                chooser.showOpenDialog(this)
                        != JFileChooser.APPROVE_OPTION
        ) {
            return;
        }

        Path candidate =
                chooser.getSelectedFile()
                        .toPath()
                        .toAbsolutePath();

        // An approved replacement clears the previous selection, even when unreadable.
        chosenImage = null;
        fileInfo.setText("No valid image selected");
        filePreview.setIcon(null);
        filePreview.setText("Image preview");
        detectInfo.setText("Choose a valid image in Step 1.");

        try {

            BufferedImage image =
                    ImageIO.read(candidate.toFile());

            if (image == null) {
                throw new IOException(
                        "Unsupported image file"
                );
            }

            chosenImage = candidate;

            fileInfo.setText(
                    "Selected " +
                            candidate.getFileName() +
                            " (" +
                            image.getWidth() +
                            "x" +
                            image.getHeight() +
                            ")"
            );

            showPreview(
                    filePreview,
                    candidate,
                    450,
                    280
            );

            detectInfo.setText(
                    "Ready to detect: " +
                            candidate.getFileName()
            );

            append(
                    "Selected: " +
                            candidate.getFileName()
            );

            tabs.setSelectedIndex(1);

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    // =====================================================
    // PREPARE 640x640 RGB IMAGE
    // =====================================================

    private Path prepare640(
            Path original
    ) throws Exception {

        BufferedImage src =
                ImageIO.read(original.toFile());

        if (src == null) {
            throw new IOException(
                    "Unreadable picture: " + original
            );
        }

        BufferedImage output = new BufferedImage(
                IMAGE_SIZE,
                IMAGE_SIZE,
                BufferedImage.TYPE_INT_RGB
        );

        Graphics2D g = output.createGraphics();

        try {

            g.setColor(
                    new Color(114, 114, 114)
            );

            g.fillRect(
                    0,
                    0,
                    IMAGE_SIZE,
                    IMAGE_SIZE
            );

            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR
            );

            double factor = Math.min(
                    (double) IMAGE_SIZE / src.getWidth(),
                    (double) IMAGE_SIZE / src.getHeight()
            );

            int w = Math.max(
                    1,
                    (int) Math.round(
                            src.getWidth() * factor
                    )
            );

            int h = Math.max(
                    1,
                    (int) Math.round(
                            src.getHeight() * factor
                    )
            );

            g.drawImage(
                    src,
                    (IMAGE_SIZE - w) / 2,
                    (IMAGE_SIZE - h) / 2,
                    w,
                    h,
                    null
            );

        } finally {
            g.dispose();
        }

        Path folder =
                root.resolve("java_code/database/gui_prepared");

        Files.createDirectories(folder);

        Path destination = folder.resolve(
                "upload_" +
                        UUID.randomUUID() +
                        "_640.png"
        );

        if (
                !ImageIO.write(
                        output,
                        "png",
                        destination.toFile()
                )
        ) {
            throw new IOException(
                    "PNG writer missing"
            );
        }

        return destination;
    }

    // =====================================================
    // DETECT, INGEST, AND RECORD LABEL CONFIDENCE
    // =====================================================

    private void ingest() {

        if (chosenImage == null) {
            alert(
                    "Select an image in Step 1 first."
            );
            return;
        }

        Path original = chosenImage;

        runJob(
                "YOLO detect, save and assess label reliability",

                () -> {

                    long before = maxImageId();

                    Path prepared = prepare640(original);

                    MDIPAutoIngest.main(
                            new String[]{
                                    "ingest",
                                    prepared.toString(),
                                    "clean",
                                    "unknown"
                            }
                    );

                    long id = maxImageId();

                    if (id <= before) {
                        throw new IllegalStateException(
                                "Ingestion did not create an image record."
                        );
                    }

                    Prediction p =
                            topPrediction(id);

                    storeModelAssessment(
                            id,
                            p,
                            original.toString()
                    );

                    if (p == null) {

                        System.out.println(
                                "Image " + id +
                                        ": no YOLO detection; " +
                                        "actual label UNKNOWN."
                        );

                    } else {

                        System.out.printf(
                                Locale.US,

                                "Image %d: YOLO prediction %s (%.1f%%).%n",

                                id,
                                p.label(),
                                p.confidence() * 100
                        );

                        System.out.println(
                                p.confidence() < TRUST_THRESHOLD

                                        ? "LOW CONFIDENCE: actual label UNKNOWN. " +
                                        "Not eligible for attack."

                                        : "Auto-label UNVERIFIED. " +
                                        "Open Library and confirm the " +
                                        "photo before attacking."
                        );
                    }

                    indexOrWarn(id);

                    cleanId = id;
                    poisonedId = -1;
                },

                () -> {

                    showIndexWarning();

                    Prediction p =
                            quietPrediction(cleanId);

                    detectInfo.setText(
                            "Saved image " +
                                    cleanId +
                                    " | YOLO " +

                                    (
                                            p == null
                                                    ? "none"

                                                    : String.format(
                                                    Locale.US,
                                                    "%s %.1f%%",
                                                    p.label(),
                                                    p.confidence() * 100
                                            )
                                    ) +

                                    " | Review actual label in Library."
                    );

                    updateWorkflowLabels();
                    // A new image must be visible even if the old library was filtered.
                    refreshLibrary(cleanId, true);
                }
        );
    }

    // =====================================================
    // FIND TRUSTED TARGET REFERENCES
    // =====================================================

    private void findReferences() {

        String label = targetField.getText()
                .trim()
                .toLowerCase(Locale.ROOT);

        if (label.isBlank()) {
            alert(
                    "Enter a target class, for example cat."
            );
            return;
        }

        referenceBox.removeAllItems();

        String sql = """
                SELECT i.id
                FROM images i
                WHERE LOWER(i.status)='clean'
                  AND LOWER(i.known_label)=?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM clean_control_pairs c
                      WHERE c.control_image_id=i.id
                  )
                ORDER BY i.id
                """;

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setString(1, label);

            try (
                    ResultSet rs =
                            ps.executeQuery()
            ) {

                while (rs.next()) {

                    long id =
                            rs.getLong(1);

                    try {

                        verifyCleanSource(id);

                        Prediction p =
                                topPrediction(id);

                        referenceBox.addItem(
                                new Reference(
                                        id,
                                        label,
                                        p.confidence()
                                )
                        );

                    } catch (Exception ignored) {
                        // Unverified candidates are not eligible.
                    }
                }
            }

            append(
                    "Eligible '" +
                            label +
                            "' references: " +
                            referenceBox.getItemCount()
            );

            if (
                    referenceBox.getItemCount() == 0
            ) {
                alert(
                        "No eligible, correctly detected " +
                                "target reference found."
                );
            }

        } catch (Exception e) {
            alert(
                    "Reference lookup: " +
                            describe(e)
            );
        }
    }

    // =====================================================
    // GUIDED ATTACK
    // =====================================================

    private void attack() {

        try {

            if (cleanId <= 0) {
                throw new IllegalStateException(
                        "Choose a clean source in Library first."
                );
            }

            verifyCleanSource(cleanId);

            Reference ref =
                    (Reference) referenceBox.getSelectedItem();

            if (ref == null) {
                throw new IllegalStateException(
                        "Click FIND ELIGIBLE TARGET REFERENCES first."
                );
            }

            String target = targetField.getText()
                    .trim()
                    .toLowerCase(Locale.ROOT);

            if (!target.equals(ref.label())) {
                throw new IllegalStateException(
                        "Target changed; refresh references."
                );
            }

            verifyCleanSource(ref.id());

            long source = cleanId;

            if (source == ref.id()) {
                throw new IllegalStateException(
                        "Source and reference must be different images."
                );
            }

            int epsilon = (Integer) epsilonSpinner.getValue();
            int steps = (Integer) stepsSpinner.getValue();
            String method = (String) attackMethodBox.getSelectedItem();

            int response =
                    JOptionPane.showConfirmDialog(
                            this,

                            "Run the experimental targeted attack? " +
                                    "A new record may be created.\n" +
                                    "Method: " + method + "\n" +
                                    "Epsilon: " + epsilon + "/255, " +
                                    "iterations: " + steps,

                            "Confirm experiment",

                            JOptionPane.YES_NO_OPTION
                    );

            if (
                    response != JOptionPane.YES_OPTION
            ) {
                return;
            }

            runJob(
                    "Reference-guided attack",

                    () -> {

                        verifyCleanSource(source);

                        long before = maxImageId();

                        try {
                            MDIPGuidedAttack.main(
                                    new String[]{
                                            "run",
                                            Long.toString(source),
                                            target,
                                            Long.toString(ref.id()),
                                            Integer.toString(epsilon),
                                            Integer.toString(steps),
                                            "42",
                                            method
                                    }
                            );
                        } catch (Exception attackFailure) {
                            // V5: show the recorded INVALID_ATTACK / PROCESSING_ERROR attempt, then report the error.
                            SwingUtilities.invokeLater(this::showLatestAttempt);
                            throw attackFailure;
                        }

                        long created = maxImageId();

                        if (
                                created <= before ||
                                        !"poisoned".equalsIgnoreCase(
                                                imageStatus(created)
                                        )
                        ) {
                            throw new IllegalStateException(
                                    "No new poisoned record; " +
                                            "inspect attack output."
                            );
                        }

                        // Keep the newly created poisoned record searchable immediately
                        // (per-image index + verification; failure is reported, not hidden).
                        indexOrWarn(created);
                        poisonedId = created;
                        lastAttackId = created;
                    },

                    () -> {
                        showIndexWarning();
                        updateWorkflowLabels();
                        showAttackResult(lastAttackId);
                        refreshLibrary(lastAttackId, true);
                        tabs.setSelectedIndex(3);
                        runDiagnosis(lastAttackId);
                    }
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    private static String metricText(ResultSet rs,int col,double scale,int decimals) throws SQLException {
        double v=rs.getDouble(col);return rs.wasNull()?"N/A":String.format(Locale.US,"%."+decimals+"f",v*scale);
    }
    /** Latest row of attack_attempts (also invalid, failed or interrupted attempts). */
    private void showLatestAttempt() {
        try (Connection db = connect();
             PreparedStatement ps = db.prepareStatement("SELECT id, status, attack_method, source_label, target_label, "
                     + "epsilon_pixels, error, created_utc FROM attack_attempts ORDER BY id DESC LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return;
            attackInfo.setText(String.format(Locale.US,
                    "<html>Attempt %d | <b>%s</b> | method %s | %s &rarr; %s | epsilon %s/255<br>%s<br>%s</html>",
                    rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4) == null ? "?" : rs.getString(4),
                    rs.getString(5), rs.getString(6),
                    rs.getString(7) == null ? "" : rs.getString(7).replace("<", "&lt;"), rs.getString(8)));
        } catch (Exception e) {
            attackInfo.setText(describe(e));
        }
    }

    // Display only: the stored regional verification remains authoritative.
    private static String attackConfidenceLevel(boolean verified, double confidence) {
        if (!verified) return "Not a verified targeted success";
        if (!Double.isFinite(confidence) || confidence < 0.25 || confidence > 1.0)
            return "Review confidence metadata";
        if (confidence < 0.50) return "Low";
        if (confidence < 0.80) return "Moderate";
        if (confidence < 0.95) return "High";
        return "Very high";
    }

    private void showAttackResult(long id) {

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(
                                "SELECT verified_target_flip, " +
                                        "target_confidence, " +
                                        "source_confidence, " +
                                        "epsilon_pixels, psnr_db, ssim, source_confidence_before, saved_linf_pixels, " +
                                        "attack_outcome, actual_label, actual_confidence, attack_method, target_label, " +
                                        "source_label, steps, seed, runtime_ms, model_sha256, created_utc " +
                                        "FROM guided_attack_runs " +
                                        "WHERE poisoned_image_id=? " +
                                        "ORDER BY id DESC LIMIT 1"
                        )
        ) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    attackInfo.setText(
                            "Poisoned image: " + id +
                                    " (no attack audit row found)."
                    );
                    return;
                }

                boolean success = rs.getInt(1) == 1;
                String outcome = rs.getString(9) == null ? (success ? "TARGETED_SUCCESS" : "NOT VERIFIED") : rs.getString(9);
                String model = rs.getString(18) == null ? "yolov8n" : "yolov8n (sha " + rs.getString(18).substring(0, 8) + ")";
                attackInfo.setText(
                        String.format(
                                Locale.US,
                                "<html>Image %d | <b>%s</b> | method %s | %s &rarr; intended %s, actual %s %s<br>" +
                                        "Target confidence: %.2f%% | Confidence level: %s<br>" +
                                        "Source confidence: %.2f%% (before %s%%) | epsilon %d/255 | saved L∞ %s/255 | " +
                                        "PSNR %s dB | SSIM %s<br>steps %s | seed %s | runtime %s ms | %s | %s</html>",
                                id, outcome,
                                rs.getString(12) == null ? "ifgsm" : rs.getString(12),
                                rs.getString(14) == null ? "?" : rs.getString(14), rs.getString(13),
                                rs.getString(10) == null ? "none" : rs.getString(10), metricText(rs,11,100,1) + "%",
                                rs.getDouble(2) * 100,
                                attackConfidenceLevel(success, rs.getDouble(2)),
                                rs.getDouble(3) * 100, metricText(rs,7,100,1),
                                rs.getInt(4), metricText(rs,8,1,0), metricText(rs,5,1,2), metricText(rs,6,1,4),
                                rs.getString(15), rs.getString(16), rs.getString(17) == null ? "N/A" : rs.getString(17),
                                model, rs.getString(19)
                        )
                );
            }

        } catch (Exception e) {
            attackInfo.setText(describe(e));
        }
    }

    // =====================================================
    // VERIFY ORIGINAL IMAGE ELIGIBILITY
    // =====================================================

    private void verifyCleanSource(
            long id
    ) throws Exception {

        if (
                !"clean".equalsIgnoreCase(
                        imageStatus(id)
                )
        ) {
            throw new IllegalStateException(
                    "Image " + id + " is not clean."
            );
        }

        String label =
                storedLabel(id);

        if (
                label == null ||
                        label.isBlank() ||
                        label.equalsIgnoreCase("unknown")
        ) {
            throw new IllegalStateException(
                    "Image " + id +
                            " has no verified supported label."
            );
        }

        Prediction p =
                topPrediction(id);

        if (
                p == null ||
                        p.confidence() < TRUST_THRESHOLD ||
                        !label.equalsIgnoreCase(p.label())
        ) {
            throw new IllegalStateException(
                    "Image " + id +
                            ": true label '" +
                            label +
                            "' is not recognized reliably by YOLO. " +
                            "The same class must have confidence >= 60%. " +
                            "A lion cannot be a trusted source " +
                            "for the COCO YOLO detector."
            );
        }

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(
                                "SELECT human_confirmed " +
                                        "FROM gui_auto_label_audit " +
                                        "WHERE image_id=?"
                        )
        ) {

            ps.setLong(1, id);

            try (
                    ResultSet rs =
                            ps.executeQuery()
            ) {

                if (
                        rs.next() &&
                                rs.getInt(1) != 1
                ) {
                    throw new IllegalStateException(
                            "Image " +
                                    id +
                                    " label is not visually confirmed. " +
                                    "Select it in Library and click " +
                                    "CONFIRM ACTUAL LABEL first."
                    );
                }
            }
        }
    }

    // =====================================================
    // RESTORE
    // =====================================================

    private void updateSaveRecoveryButton() {
        if (saveRecoveryButton == null) return;
        boolean enabled = false;
        if (!running && poisonedId > 0) {
            try {
                enabled = "flagged".equalsIgnoreCase(imageStatus(poisonedId)) ||
                        (previewImageId == poisonedId && previewResult != null && previewResult.canSave());
            } catch (Exception ignored) { }
        }
        saveRecoveryButton.setEnabled(enabled);
    }

    private void restore(boolean commit) {
        if (running) return;
        long id = poisonedId;
        if (id <= 0) { alert("Select a poisoned image first."); return; }
        final boolean external;
        try {
            String status = imageStatus(id).toLowerCase(Locale.ROOT);
            if (!List.of("poisoned", "flagged").contains(status)) {
                throw new IllegalStateException("Not a poisoned image.");
            }
            external = "flagged".equals(status);
        } catch (Exception e) { alert(describe(e)); return; }

        final MDIPAdaptiveRecovery.Result previous = previewImageId == id ? previewResult : null;
        if (commit && !external && (previous == null || !previous.canSave())) {
            alert("No verified preview available. Nothing saved.");
            updateSaveRecoveryButton();
            return;
        }
        previewResult = null;
        previewImageId = -1;
        updateSaveRecoveryButton();
        final MDIPAdaptiveRecovery.Result[] outcome = new MDIPAdaptiveRecovery.Result[1];
        runJob(commit ? "Save verified restoration" : "Preview eight filters", () -> {
            if (external) {
                MDIPDiagnosis.main(new String[]{"restore-external", Long.toString(id), commit ? "commit" : "preview"});
            } else {
                // Reuse the exact COMPLETE preview folder, not a new set of filters.
                // The backend still re-evaluates the candidates and verifies the stored image.
                String[] args = commit
                        ? new String[]{"commit", Long.toString(id), previous.folder().toString()}
                        : new String[]{"preview", Long.toString(id)};
                outcome[0] = MDIPAdaptiveRecovery.run(args);
            }
            if (commit) indexMissingOrWarn();
        }, () -> {
            showIndexWarning();
            if (external) {
                restoreInfo.setText("External restoration: inspect execution log and library; inferred class requires review.");
                updateSaveRecoveryButton();
                return;
            }
            MDIPAdaptiveRecovery.Result r = outcome[0];
            if (r == null) {
                restoreInfo.setText("No recovery result. Inspect the log.");
                updateSaveRecoveryButton();
                return;
            }
            String details = String.format(Locale.US,
                    "Image %d | %d/%d recovered | filter %s | original %.2f%% | wrong %.2f%%",
                    id, r.recovered(), r.total(), r.filter(), r.correctConfidence()*100, r.wrongConfidence()*100);
            if (!r.canSave()) {
                restoreInfo.setText("NO RECOVERY - NOTHING SAVED. " + details);
                updateSaveRecoveryButton();
                alert("NO RECOVERY - NOTHING SAVED.\n" + details +
                        "\nNo candidate passed the existing recovery rule.");
            } else if (!commit) {
                previewImageId = id;
                previewResult = r;
                restoreInfo.setText("VERIFIED CANDIDATE - READY TO SAVE. " + details);
                updateSaveRecoveryButton();
            } else if (r.savedImageId() > 0) {
                String result = r.verified() ? "VERIFIED RECOVERY SAVED" : "UNVERIFIED RESTORATION - REVIEW REQUIRED";
                restoreInfo.setText(result + " | result image " + r.savedImageId() + " | " + details);
                refreshLibrary(r.savedImageId(), true);
                updateSaveRecoveryButton();
                alert(result + "\nLibrary image ID: " + r.savedImageId());
                tabs.setSelectedIndex(5);
            } else {
                restoreInfo.setText("NOT SAVED. " + details);
                updateSaveRecoveryButton();
                alert("No image saved.");
            }
        });
    }

    // =====================================================
    // RECHECK EXISTING IMAGE WITH YOLO
    // =====================================================

    private void recheckSelected() {

        try {

            long id = selectedId();

            if (
                    !"clean".equalsIgnoreCase(
                            imageStatus(id)
                    )
            ) {
                throw new IllegalStateException(
                        "Select a clean image."
                );
            }

            int response =
                    JOptionPane.showConfirmDialog(
                            this,

                            "Rerun YOLO on image " + id + "?\n" +
                                    "The stored label becomes UNKNOWN " +
                                    "if confidence is below 60%.\n" +
                                    "Prior GUI confirmation will be " +
                                    "cleared until you inspect it again.",

                            "Confirm recheck",

                            JOptionPane.YES_NO_OPTION
                    );

            if (
                    response != JOptionPane.YES_OPTION
            ) {
                return;
            }

            runJob(
                    "Rerun YOLO and record label",

                    () -> {

                        MDIPAutoIngest.main(
                                new String[]{
                                        "detect",
                                        Long.toString(id)
                                }
                        );

                        Prediction fresh =
                                topPrediction(id);

                        storeModelAssessment(
                                id,
                                fresh,
                                "manual recheck"
                        );
                    },

                    null
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    // =====================================================
    // HUMAN LABEL CONFIRMATION
    // =====================================================

    private void confirmActualLabel() {

        try {

            long id = selectedId();

            if (
                    !"clean".equalsIgnoreCase(
                            imageStatus(id)
                    )
            ) {
                throw new IllegalStateException(
                        "Select a clean image."
                );
            }

            Prediction detected =
                    topPrediction(id);

            String current =
                    storedLabel(id);

            String suggestion =
                    detected != null &&
                            detected.confidence() >= TRUST_THRESHOLD

                            ? detected.label()

                            : (
                            "unknown".equalsIgnoreCase(current)
                                    ? ""
                                    : current
                    );

            String actual =
                    JOptionPane.showInputDialog(
                            this,

                            "Inspect the preview, then enter " +
                                    "the ACTUAL object label.\n" +
                                    "YOLO's prediction is not ground truth.\n" +
                                    "For a lion photograph, enter lion, not bear.",

                            suggestion
                    );

            if (actual == null) {
                return;
            }

            actual = actual.trim()
                    .toLowerCase(Locale.ROOT);

            if (
                    !actual.matches(
                            "[a-z][a-z0-9 _-]{0,50}"
                    )
            ) {
                throw new IllegalArgumentException(
                        "Enter a valid class name."
                );
            }

            final String confirmed = actual;

            int response =
                    JOptionPane.showConfirmDialog(
                            this,

                            "Confirm that the photograph " +
                                    "really depicts '" +
                                    confirmed +
                                    "'?",

                            "Verify actual class",

                            JOptionPane.YES_NO_OPTION
                    );

            if (
                    response != JOptionPane.YES_OPTION
            ) {
                return;
            }

            runJob(
                    "Save visually verified class",

                    () -> saveHumanLabel(
                            id,
                            confirmed,
                            detected
                    ),

                    () -> {

                        try {
                            verifyCleanSource(id);

                            append(
                                    "[ELIGIBLE] Image " +
                                            id +
                                            " can be used for guided attack."
                            );

                        } catch (Exception ex) {

                            append(
                                    "[NOT ELIGIBLE] " +
                                            describe(ex)
                            );
                        }
                    }
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    // =====================================================
    // STORE YOLO LABEL AND CONFIDENCE
    // =====================================================

    private void storeModelAssessment(
            long id,
            Prediction p,
            String origin
    ) throws Exception {

        String candidate =
                p != null &&
                        p.confidence() >= TRUST_THRESHOLD

                        ? p.label()

                        : "unknown";

        String modelLabel =
                p == null
                        ? "none"
                        : p.label();

        double confidence =
                p == null
                        ? 0
                        : p.confidence();

        String provenance =
                "unknown".equals(candidate)

                        ? "YOLO_LOW_CONFIDENCE"

                        : "YOLO_AUTO_UNVERIFIED";

        try (
                Connection db = connect()
        ) {

            db.setAutoCommit(false);

            try {

                try (
                        PreparedStatement ps =
                                db.prepareStatement(
                                        "UPDATE images " +
                                                "SET known_label=? " +
                                                "WHERE id=? " +
                                                "AND LOWER(status)='clean'"
                                )
                ) {

                    ps.setString(1, candidate);
                    ps.setLong(2, id);

                    if (
                            ps.executeUpdate() != 1
                    ) {
                        throw new SQLException(
                                "Cannot update clean image " +
                                        id
                        );
                    }
                }

                try (
                        PreparedStatement ps =
                                db.prepareStatement("""
                                        INSERT INTO gui_auto_label_audit (
                                            image_id,
                                            model_label,
                                            confidence,
                                            provenance,
                                            human_confirmed,
                                            original_path,
                                            updated_at
                                        )
                                        VALUES (?,?,?,?,0,?,?)

                                        ON CONFLICT(image_id)
                                        DO UPDATE SET
                                            model_label=excluded.model_label,
                                            confidence=excluded.confidence,
                                            provenance=excluded.provenance,
                                            human_confirmed=0,
                                            original_path=excluded.original_path,
                                            updated_at=excluded.updated_at
                                        """)
                ) {

                    ps.setLong(1, id);
                    ps.setString(2, modelLabel);
                    ps.setDouble(3, confidence);
                    ps.setString(4, provenance);
                    ps.setString(5, origin);
                    ps.setString(
                            6,
                            Instant.now().toString()
                    );

                    ps.executeUpdate();
                }

                db.commit();

            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }

        System.out.printf(
                Locale.US,

                "Image %d | YOLO %s %.1f%% | " +
                        "stored label %s | %s%n",

                id,
                modelLabel,
                confidence * 100,
                candidate,
                provenance
        );
    }

    // =====================================================
    // STORE HUMAN-VERIFIED LABEL
    // =====================================================

    private void saveHumanLabel(
            long id,
            String actual,
            Prediction detected
    ) throws Exception {

        try (
                Connection db = connect()
        ) {

            db.setAutoCommit(false);

            try {

                try (
                        PreparedStatement ps =
                                db.prepareStatement(
                                        "UPDATE images " +
                                                "SET known_label=? " +
                                                "WHERE id=? " +
                                                "AND LOWER(status)='clean'"
                                )
                ) {

                    ps.setString(1, actual);
                    ps.setLong(2, id);

                    if (
                            ps.executeUpdate() != 1
                    ) {
                        throw new SQLException(
                                "Image not clean or missing: " +
                                        id
                        );
                    }
                }

                try (
                        PreparedStatement ps =
                                db.prepareStatement("""
                                        INSERT INTO gui_auto_label_audit (
                                            image_id,
                                            model_label,
                                            confidence,
                                            provenance,
                                            human_confirmed,
                                            original_path,
                                            updated_at
                                        )
                                        VALUES (
                                            ?, ?, ?,
                                            'USER_VISUALLY_CONFIRMED',
                                            1,
                                            'visual review',
                                            ?
                                        )

                                        ON CONFLICT(image_id)
                                        DO UPDATE SET
                                            provenance='USER_VISUALLY_CONFIRMED',
                                            human_confirmed=1,
                                            updated_at=excluded.updated_at
                                        """)
                ) {

                    ps.setLong(1, id);

                    ps.setString(
                            2,
                            detected == null
                                    ? "none"
                                    : detected.label()
                    );

                    ps.setDouble(
                            3,
                            detected == null
                                    ? 0
                                    : detected.confidence()
                    );

                    ps.setString(
                            4,
                            Instant.now().toString()
                    );

                    ps.executeUpdate();
                }

                db.commit();

            } catch (Exception e) {
                db.rollback();
                throw e;
            }
        }

        System.out.println(
                "Visually confirmed actual class " +
                        "for image " +
                        id +
                        ": " +
                        actual
        );
    }

    // =====================================================
    // LABEL AUDIT TABLE
    // =====================================================

    private void initializeAuditTable()
            throws Exception {
        try (Connection db = connect()) {
            createLabelAuditTable(db);
        }
    }

    static void createLabelAuditTable(Connection db) throws SQLException {
        try (
                Statement s = db.createStatement()
        ) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS gui_auto_label_audit (
                        image_id INTEGER PRIMARY KEY
                            REFERENCES images(id)
                            ON DELETE CASCADE,

                        model_label TEXT NOT NULL,
                        confidence REAL NOT NULL,
                        provenance TEXT NOT NULL,

                        human_confirmed INTEGER NOT NULL
                            DEFAULT 0,

                        original_path TEXT,
                        updated_at TEXT NOT NULL
                    )
                    """);
        }
    }

    // =====================================================
    // SELECT EXISTING IMAGE FOR WORKFLOW
    // =====================================================

    private void selectWorkflow(
            boolean clean
    ) {

        try {

            long id = selectedId();

            if (clean) {

                verifyCleanSource(id);

                cleanId = id;
                poisonedId = -1;

                updateWorkflowLabels();

                tabs.setSelectedIndex(2);

            } else {

                if (
                        !List.of("poisoned","flagged").contains(imageStatus(id).toLowerCase(Locale.ROOT))
                ) {
                    throw new IllegalStateException(
                            "Select a poisoned image."
                    );
                }

                poisonedId = id;

                updateWorkflowLabels();

                tabs.setSelectedIndex(3);
            }

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    private void updateWorkflowLabels() {
        if (previewImageId != poisonedId) {
            previewImageId = -1;
            previewResult = null;
        }
        updateSaveRecoveryButton();

        sourceInfo.setText(
                "Clean source: " +
                        (
                                cleanId > 0
                                        ? cleanId
                                        : "not selected"
                        )
        );

        if (poisonedId <= 0) {
            diagnosisInfo.setText(
                    "No image diagnosed yet."
            );

            restoreInfo.setText(
                    "Attacked image: not selected"
            );

        } else {

            restoreInfo.setText(
                    "Attacked image: " + poisonedId
            );
        }
    }

    // =====================================================
    // LIBRARY SQL QUERY
    // =====================================================

    private void refreshLibrary() {
        refreshLibrary(null, false);
    }

    private void refreshLibrary(Long preferredId, boolean clearFilters) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> refreshLibrary(preferredId, clearFilters));
            return;
        }
        Long previouslySelected = null;

        try {
            previouslySelected = selectedId();
        } catch (Exception ignored) {
        }

        String sql = """
                SELECT
                    i.id,
                    i.status,
                    i.known_label,
                    i.parent_id,

                    (
                        SELECT label
                        FROM detections d
                        WHERE d.image_id=i.id
                        ORDER BY confidence DESC
                        LIMIT 1
                    ) AS top_label,

                    (
                        SELECT confidence
                        FROM detections d
                        WHERE d.image_id=i.id
                        ORDER BY confidence DESC
                        LIMIT 1
                    ) AS confidence,

                    (
                        SELECT verdict
                        FROM diagnoses g
                        WHERE g.image_id=i.id
                        ORDER BY id DESC
                        LIMIT 1
                    ) AS verdict,

                    (
                        SELECT
                            CASE
                                WHEN a.human_confirmed=1
                                    THEN 'HUMAN CONFIRMED'
                                ELSE a.provenance
                            END
                        FROM gui_auto_label_audit a
                        WHERE a.image_id=i.id
                    ) AS source

                FROM images i
                ORDER BY i.id DESC
                """;

        try (
                Connection db = connect();

                Statement s = db.createStatement();

                ResultSet rs =
                        s.executeQuery(sql)
        ) {

            // Finish reading SQLite before touching the visible table. A failed query
            // cannot leave the table partially populated.
            List<Object[]> rows = new ArrayList<>();

            while (rs.next()) {

                String confidence =
                        rs.getObject("confidence") == null

                                ? "-"

                                : String.format(
                                Locale.US,
                                "%.1f%%",
                                rs.getDouble("confidence") * 100
                        );

                String diagnosis =
                        rs.getString("verdict");

                if (diagnosis == null) {
                    diagnosis = "NOT_TESTED";
                }

                String labelSource =
                        rs.getString("source");

                if (labelSource == null) {
                    labelSource = "LEGACY / UNSPECIFIED";
                }

                String parent =
                        rs.getObject("parent_id") == null

                                ? "-"

                                : rs.getString("parent_id");

                rows.add(
                        new Object[]{
                                rs.getLong("id"),
                                rs.getString("status"),
                                rs.getString("known_label"),
                                rs.getString("top_label"),
                                confidence,
                                diagnosis,
                                parent,
                                labelSource
                        }
                );
            }

            refreshingLibrary = true;
            try {
                table.clearSelection();
                if (clearFilters) {
                    filterBox.setSelectedItem("All");
                    searchField.setText("");
                }
                // Single data-change event, not a stream of transient selection events.
                model.getDataVector().clear();
                for (Object[] row : rows) {
                    model.getDataVector().add(new Vector<>(Arrays.asList(row)));
                }
                model.fireTableDataChanged();
                applyFilter();

                Long wanted = preferredId != null ? preferredId : previouslySelected;
                int selectedView = -1;
                if (wanted != null) {
                    for (int i = 0; i < model.getRowCount(); i++) {
                        if (wanted.equals(model.getValueAt(i, 0))) {
                            selectedView = table.convertRowIndexToView(i);
                            break;
                        }
                    }
                }
                if (selectedView < 0 && table.getRowCount() > 0) selectedView = 0;
                if (selectedView >= 0) {
                    table.setRowSelectionInterval(selectedView, selectedView);
                    table.scrollRectToVisible(table.getCellRect(selectedView, 0, true));
                }
            } finally {
                refreshingLibrary = false;
            }
            showSelection();
            append("Library refreshed: " + table.getRowCount() + " visible / "
                    + model.getRowCount() + " stored images.");

        } catch (Exception e) {
            append(
                    "Library refresh: " +
                            describe(e)
            );
        }
    }

    // =====================================================
    // FILTER LIBRARY
    // =====================================================

    private void applyFilter() {

        String choice =
                String.valueOf(
                        filterBox.getSelectedItem()
                );

        String query =
                searchField.getText()
                        .trim()
                        .toLowerCase(Locale.ROOT);

        sorter.setRowFilter(
                new RowFilter<>() {

                    @Override
                    public boolean include(
                            Entry<
                                    ? extends DefaultTableModel,
                                    ? extends Integer
                                    > e
                    ) {

                        if (
                                !"All".equals(choice) &&
                                        !choice.equalsIgnoreCase(
                                                String.valueOf(e.getValue(1))
                                        ) &&
                                        !choice.equalsIgnoreCase(
                                                String.valueOf(e.getValue(5))
                                        )
                        ) {
                            return false;
                        }

                        if (query.isBlank()) {
                            return true;
                        }

                        for (
                                int i = 0;
                                i < e.getValueCount();
                                i++
                        ) {

                            String value =
                                    String.valueOf(
                                            e.getValue(i)
                                    ).toLowerCase(Locale.ROOT);

                            if (value.contains(query)) {
                                return true;
                            }
                        }

                        return false;
                    }
                }
        );
    }

    // =====================================================
    // SELECT LIBRARY IMAGE
    // =====================================================

    // =====================================================
    // SUBMISSION IMAGE EXPORT (V5)
    // =====================================================

    private interface ExportJob {
        java.util.List<MDIPImageExporter.Result> run() throws Exception;
    }

    private void exportSelected(MDIPImageExporter.Kind kind) {
        try {
            long id = selectedId();
            runExport("Export " + kind.name().toLowerCase(Locale.ROOT) + " image " + id,
                    () -> java.util.List.of(MDIPImageExporter.export(kind, id, false)));
        } catch (Exception e) {
            alert(describe(e));
        }
    }

    private void exportExperiment() {
        try {
            long id = selectedId();
            if (!"poisoned".equalsIgnoreCase(imageStatus(id))) {
                alert("Select a poisoned (attacked) image: its original, attacked and repaired images are exported together.");
                return;
            }
            runExport("Export experiment " + id, () -> MDIPImageExporter.exportExperiment(id, false));
        } catch (Exception e) {
            alert(describe(e));
        }
    }

    /** Runs an export in the background, reports every result and resolves name collisions with the user. */
    private void runExport(String title, ExportJob job) {
        java.util.List<MDIPImageExporter.Result> results = new java.util.ArrayList<>();
        runJob(title, () -> {
            results.addAll(job.run());
            results.forEach(r -> System.out.println(r.describe()));
        }, () -> {
            StringBuilder text = new StringBuilder();
            for (MDIPImageExporter.Result r : results) text.append(r.describe()).append('\n');
            for (MDIPImageExporter.Result r : results) {
                if (r.status() != MDIPImageExporter.Status.COLLISION) continue;
                int choice = JOptionPane.showConfirmDialog(this,
                        "images/" + r.filename() + " already contains a DIFFERENT image.\n"
                                + "Use image " + r.imageId() + " for the submission instead?\n"
                                + "(No = keep the existing file; nothing is overwritten.)",
                        "Submission file name collision", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (choice == JOptionPane.YES_OPTION) {
                    try {
                        text.append(MDIPImageExporter.export(r.kind(), r.imageId(), true).describe()).append('\n');
                    } catch (Exception e) {
                        text.append("FAILED ").append(describe(e)).append('\n');
                    }
                }
            }
            if (results.isEmpty()) text.append("Nothing to export.");
            text.append("\nSubmission folder: ").append(MDIPPaths.images(MDIPPaths.root()));
            JTextArea area = new JTextArea(text.toString(), Math.min(14, results.size() + 4), 90);
            area.setEditable(false);
            JOptionPane.showMessageDialog(this, new JScrollPane(area), "Export status", JOptionPane.INFORMATION_MESSAGE);
        });
    }

    private void openSubmissionFolder() {
        try {
            Path dir = MDIPPaths.images(MDIPPaths.root());
            Files.createDirectories(dir);
            if (java.awt.Desktop.isDesktopSupported()
                    && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN)) {
                java.awt.Desktop.getDesktop().open(dir.toFile());
            } else {
                alert("Submission images folder:\n" + dir);
            }
        } catch (Exception e) {
            alert(describe(e));
        }
    }

    private long selectedId() {

        int view =
                table.getSelectedRow();

        if (view < 0) {
            throw new IllegalStateException(
                    "Select an image in Library first."
            );
        }

        int modelIndex =
                table.convertRowIndexToModel(view);

        return (Long) model.getValueAt(
                modelIndex,
                0
        );
    }

    private void showSelection() {
        if (refreshingLibrary) return;
        if (table.getSelectedRow() < 0) {
            libraryPreview.setIcon(null);
            libraryPreview.setText("Image preview");
            libraryInfo.setText("Select a record in the table.");
            return;
        }
        try {

            long id = selectedId();

            Path path =
                    imagePath(id);

            libraryInfo.setText(
                    "Image " +
                            id +
                            " - " +
                            path.getFileName()
            );

            showPreview(
                    libraryPreview,
                    path,
                    360,
                    195
            );

        } catch (Exception e) {

            libraryPreview.setIcon(null);
            libraryPreview.setText("Preview unavailable");
            String message = "Preview unavailable: " + describe(e);
            libraryInfo.setText(message);
            append(message);
        }
    }

    // =====================================================
    // CBIR SEARCH
    // =====================================================

    private void searchSimilar() {

        try {

            Path image =
                    imagePath(selectedId());

            runJob(
                    "CBIR image search",

                    () -> MDIPDescriptorStore.main(
                            new String[]{
                                    "search",
                                    image.toString(),
                                    "5"
                            }
                    ),

                    null
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    private void searchText() {

        String q =
                searchField.getText().trim();

        if (q.isBlank()) {
            alert(
                    "Enter a text query first."
            );
            return;
        }

        runJob(
                "Text retrieval",

                () -> MDIPDatabase.main(
                        new String[]{
                                "search-text",
                                q
                        }
                ),

                null
        );
    }

    // =====================================================
    // DATABASE LINEAGE
    // =====================================================

    // Step 4 (Browse and audit): attack metadata, detections, filter log,
    // full filter-candidate history and latest diagnosis of the selected record.
    private void showLogs() {

        try {

            long id = selectedId();

            runJob(
                    "Attack, filter and diagnosis logs of image " + id,

                    // Each section is independent; works for clean, poisoned,
                    // restored and flagged images (see MDIPAuditView).
                    () -> MDIPAuditView.main(new String[]{Long.toString(id)}),

                    null
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    // =====================================================
    // CBIR INDEX VERIFICATION (v4): saved images are kept; an
    // indexing failure is shown explicitly with a retry path.
    // =====================================================
    private volatile String indexWarning;

    private void indexOrWarn(long imageId) {
        MDIPDescriptorStore.IndexResult r = MDIPDescriptorStore.ensureIndexed(imageId, 3);
        System.out.println(r.describe());
        if (!r.indexed()) {
            indexWarning = "Image " + imageId + " was SAVED, but it is NOT indexed for "
                    + "query-by-image (partial ingestion).\nReason: " + r.error()
                    + "\n\nRetry: Library tab > SYNC DESCRIPTORS.";
        }
    }

    private void indexMissingOrWarn() throws Exception {
        java.util.List<Long> failed = new java.util.ArrayList<>();
        for (long id : MDIPDescriptorStore.unindexedIds()) {
            MDIPDescriptorStore.IndexResult r = MDIPDescriptorStore.ensureIndexed(id, 3);
            System.out.println(r.describe());
            if (!r.indexed()) failed.add(id);
        }
        if (!failed.isEmpty()) {
            indexWarning = "Saved image(s) " + failed + " are NOT indexed for query-by-image "
                    + "(partial ingestion).\n\nRetry: Library tab > SYNC DESCRIPTORS.";
        }
    }

    private void showIndexWarning() {
        String warning = indexWarning;
        indexWarning = null;
        if (warning != null) {
            progress.setText("CBIR index incomplete - see warning");
            alert(warning);
        }
    }

    private void showLineage() {

        try {

            long id = selectedId();

            runJob(
                    "Image lineage",

                    () -> MDIPDatabase.main(
                            new String[]{
                                    "lineage",
                                    Long.toString(id)
                            }
                    ),

                    null
            );

        } catch (Exception e) {
            alert(describe(e));
        }
    }

    // =====================================================
    // GUI SELF TEST
    // =====================================================

    private void selfTest() {

        runJob(
                "Read-only GUI self-test",

                () -> {

                    try (
                            Connection db = connect();

                            Statement s = db.createStatement()
                    ) {

                        long imgs =
                                count(s, "images");

                        long det =
                                count(s, "detections");

                        long descriptors =
                                count(s, "descriptors");

                        System.out.println(
                                "Images=" +
                                        imgs +
                                        " Detections=" +
                                        det +
                                        " Descriptors=" +
                                        descriptors
                        );

                        if (
                                imgs < 1 ||
                                        det < 1 ||
                                        imgs != descriptors
                        ) {
                            throw new IllegalStateException(
                                    "Missing detections or descriptors; " +
                                            "sync descriptors first."
                            );
                        }

                        int missing = 0;

                        try (
                                ResultSet rs =
                                        s.executeQuery(
                                                "SELECT file_path FROM images"
                                        )
                        ) {

                            while (rs.next()) {

                                Path p =
                                        Path.of(rs.getString(1));

                                Path resolved =
                                        p.isAbsolute()

                                                ? p

                                                : root.resolve(p);

                                if (
                                        !Files.isRegularFile(resolved)
                                ) {
                                    missing++;
                                }
                            }
                        }

                        if (missing > 0) {
                            throw new IllegalStateException(
                                    "Missing stored files=" + missing
                            );
                        }

                        System.out.println(
                                "[PASS] Image files, YOLO detections " +
                                        "and persisted descriptors."
                        );
                    }
                },

                null
        );
    }

    private long count(
            Statement s,
            String tableName
    ) throws SQLException {

        if (
                !Set.of(
                        "images",
                        "detections",
                        "descriptors"
                ).contains(tableName)
        ) {
            throw new IllegalArgumentException(
                    "Unexpected table name"
            );
        }

        try (
                ResultSet rs =
                        s.executeQuery(
                                "SELECT COUNT(*) FROM " +
                                        tableName
                        )
        ) {

            return rs.next()
                    ? rs.getLong(1)
                    : 0;
        }
    }

    // =====================================================
    // DATABASE HELPERS
    // =====================================================

    private Connection connect()
            throws SQLException {

        Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + database
        );

        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA foreign_keys=ON");
            s.execute("PRAGMA busy_timeout=5000");
        }

        return db;
    }

    private long maxImageId()
            throws Exception {

        try (
                Connection db = connect();

                Statement s = db.createStatement();

                ResultSet rs =
                        s.executeQuery(
                                "SELECT COALESCE(MAX(id),0) " +
                                        "FROM images"
                        )
        ) {

            return rs.next()
                    ? rs.getLong(1)
                    : 0;
        }
    }

    private String imageStatus(
            long id
    ) throws Exception {

        return imageField(id, "status");
    }

    private String storedLabel(
            long id
    ) throws Exception {

        return imageField(id, "known_label");
    }

    private String imageField(
            long id,
            String column
    ) throws Exception {

        if (
                !Set.of(
                        "status",
                        "known_label",
                        "file_path"
                ).contains(column)
        ) {
            throw new IllegalArgumentException(
                    "Invalid image field"
            );
        }

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(
                                "SELECT " +
                                        column +
                                        " FROM images WHERE id=?"
                        )
        ) {

            ps.setLong(1, id);

            try (
                    ResultSet rs =
                            ps.executeQuery()
            ) {

                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Image ID not found: " +
                                    id
                    );
                }

                return rs.getString(1);
            }
        }
    }

    private Path imagePath(
            long id
    ) throws Exception {

        Path file =
                Path.of(
                        imageField(id, "file_path")
                );

        return file.isAbsolute()

                ? file

                : root.resolve(file);
    }

    private Prediction topPrediction(
            long id
    ) throws Exception {

        try (
                Connection db = connect();

                PreparedStatement ps =
                        db.prepareStatement(
                                "SELECT label, confidence " +
                                        "FROM detections " +
                                        "WHERE image_id=? " +
                                        "ORDER BY confidence DESC " +
                                        "LIMIT 1"
                        )
        ) {

            ps.setLong(1, id);

            try (
                    ResultSet rs =
                            ps.executeQuery()
            ) {

                return rs.next()

                        ? new Prediction(
                        rs.getString(1),
                        rs.getDouble(2)
                )

                        : null;
            }
        }
    }

    private Prediction quietPrediction(
            long id
    ) {

        try {
            return id > 0
                    ? topPrediction(id)
                    : null;

        } catch (Exception ignored) {
            return null;
        }
    }

    // =====================================================
    // SWING LABELS AND PREVIEWS
    // =====================================================

    private static JLabel text(
            String s
    ) {

        JLabel label =
                new JLabel(s);

        label.setForeground(INK);

        label.setFont(
                new Font(
                        FONT,
                        Font.PLAIN,
                        15
                )
        );

        return label;
    }

    private static JLabel preview() {

        JLabel label =
                text("Image preview");

        label.setHorizontalAlignment(
                SwingConstants.CENTER
        );

        label.setPreferredSize(
                new Dimension(450, 200)
        );

        return label;
    }

    private static void showPreview(
            JLabel label,
            Path path,
            int maxW,
            int maxH
    ) throws Exception {

        if (!Files.isRegularFile(path)) {
            throw new IOException("Image file missing: " + path);
        }
        BufferedImage img =
                ImageIO.read(path.toFile());

        if (img == null) {
            throw new IOException(
                    "Unsupported image"
            );
        }

        double ratio = Math.min(
                (double) maxW / img.getWidth(),
                (double) maxH / img.getHeight()
        );

        int w = Math.max(
                1,
                (int) (img.getWidth() * ratio)
        );

        int h = Math.max(
                1,
                (int) (img.getHeight() * ratio)
        );

        // Draw synchronously rather than relying on asynchronous scaled-image loading.
        BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = scaled.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(img, 0, 0, w, h, null);
        } finally {
            graphics.dispose();
        }
        label.setIcon(new ImageIcon(scaled));
        label.setText("");
        label.revalidate();
        label.repaint();
    }

    // =====================================================
    // HIGH-CONTRAST BUTTONS
    // =====================================================

    private JButton action(
            String name,
            boolean primary,
            Runnable listener
    ) {

        JButton b = new JButton(name) {

            @Override
            protected void paintComponent(
                    Graphics graphics
            ) {

                Graphics2D g =
                        (Graphics2D) graphics.create();

                try {

                    g.setRenderingHint(
                            RenderingHints.KEY_ANTIALIASING,
                            RenderingHints.VALUE_ANTIALIAS_ON
                    );

                    Color background =
                            primary

                                    ? (
                                    getModel().isRollover()
                                            ? new Color(
                                            105, 82, 183
                                    )
                                            : PURPLE
                            )

                                    : (
                                    getModel().isRollover()
                                            ? new Color(
                                            221, 225, 242
                                    )
                                            : new Color(
                                            235, 237, 247
                                    )
                            );

                    g.setColor(background);

                    g.fillRoundRect(
                            0,
                            0,
                            getWidth() - 1,
                            getHeight() - 1,
                            12,
                            12
                    );

                } finally {
                    g.dispose();
                }

                super.paintComponent(graphics);
            }
        };

        b.setForeground(
                primary
                        ? Color.WHITE
                        : NAVY
        );

        b.setFont(
                new Font(
                        FONT,
                        Font.BOLD,
                        14
                )
        );

        b.setBorder(
                new EmptyBorder(
                        11, 16, 11, 16
                )
        );

        b.setContentAreaFilled(false);
        b.setFocusPainted(false);

        b.setCursor(
                Cursor.getPredefinedCursor(
                        Cursor.HAND_CURSOR
                )
        );

        b.addActionListener(
                e -> listener.run()
        );

        trackedButtons.add(b);

        return b;
    }

    // =====================================================
    // PAGE LAYOUT
    // =====================================================

    private JPanel page(
            String heading,
            String description
    ) {

        return page(heading, description, null, null, null);
    }

    private JPanel page(
            String heading,
            String description,
            String helpWhat,
            String helpClicks,
            String helpExpect
    ) {

        JPanel p = new JPanel();

        p.setLayout(
                new BoxLayout(
                        p,
                        BoxLayout.Y_AXIS
                )
        );

        p.setBackground(Color.WHITE);

        p.setBorder(
                new EmptyBorder(
                        20, 24, 20, 24
                )
        );

        JPanel titleRow = new JPanel(new BorderLayout());
        titleRow.setOpaque(false);
        titleRow.setAlignmentX(Component.LEFT_ALIGNMENT);

        JLabel title =
                text(heading);

        title.setFont(
                new Font(
                        FONT,
                        Font.BOLD,
                        23
                )
        );

        titleRow.add(title, BorderLayout.WEST);

        if (helpWhat != null) {
            titleRow.add(
                    new HelpButton(
                            heading,
                            helpWhat,
                            helpClicks,
                            helpExpect
                    ),
                    BorderLayout.EAST
            );
        }

        p.add(titleRow);

        addRow(p, text(description));

        return p;
    }

    private static void addRow(
            JPanel p,
            Component... controls
    ) {

        JPanel row = new JPanel(
                new FlowLayout(
                        FlowLayout.LEFT,
                        11,
                        7
                )
        );

        row.setOpaque(false);

        row.setAlignmentX(
                Component.LEFT_ALIGNMENT
        );

        for (Component c : controls) {
            row.add(c);
        }

        p.add(row);
    }

    private JPanel scroll(
            JPanel p
    ) {

        JPanel wrapper =
                new JPanel(new BorderLayout());

        JScrollPane pane =
                new JScrollPane(p);

        pane.setBorder(null);

        pane.getVerticalScrollBar()
                .setUnitIncrement(16);

        wrapper.add(
                pane,
                BorderLayout.CENTER
        );

        return wrapper;
    }

    // =====================================================
    // ALERTS AND LOGGING
    // =====================================================

    private void alert(
            String message
    ) {

        JOptionPane.showMessageDialog(
                this,
                (message == null || message.isBlank())
                        ? "An unknown error occurred."
                        : message,
                "MDIP",
                JOptionPane.INFORMATION_MESSAGE
        );
    }

    private void append(
            String message
    ) {

        if (
                !SwingUtilities.isEventDispatchThread()
        ) {

            SwingUtilities.invokeLater(
                    () -> append(message)
            );

            return;
        }

        log.append(
                message + "\n"
        );

        try {

            int lineCount = log.getLineCount();

            if (lineCount > MAX_LOG_LINES) {

                int cutLine = lineCount - TRIM_TO_LINES;

                int cutOffset =
                        log.getLineStartOffset(cutLine);

                log.getDocument().remove(0, cutOffset);
            }

        } catch (Exception ignored) {
            // Trimming is best-effort; never block logging on it.
        }

        log.setCaretPosition(
                log.getDocument().getLength()
        );
    }

    // =====================================================
    // BACKGROUND EXECUTION
    // =====================================================

    private void setBusy(boolean busy) {

        for (JButton b : trackedButtons) {
            b.setEnabled(!busy);
        }

        updateSaveRecoveryButton();
        progressBar.setVisible(busy);
        progressBar.setIndeterminate(busy);
    }

    private void runJob(
            String title,
            Job job,
            Runnable onSuccess
    ) {

        if (running) {
            alert(
                    "An operation is already running."
            );
            return;
        }

        running = true;
        setBusy(true);

        progress.setText(
                "RUNNING: " + title
        );

        append(
                "\n=== " + title + " ==="
        );

        new SwingWorker<Boolean, Void>() {

            @Override
            protected Boolean doInBackground() {

                PrintStream savedOut =
                        System.out;

                PrintStream savedErr =
                        System.err;

                try (
                        PrintStream out =
                                new PrintStream(
                                        new LogOutput(savedOut),
                                        true,
                                        StandardCharsets.UTF_8
                                );

                        PrintStream err =
                                new PrintStream(
                                        new LogOutput(savedErr),
                                        true,
                                        StandardCharsets.UTF_8
                                )
                ) {

                    System.setOut(out);
                    System.setErr(err);

                    job.execute();

                    return true;

                } catch (Exception e) {

                    append(
                            "[ERROR] " +
                                    describe(e)
                    );

                    e.printStackTrace(savedErr);

                    return false;

                } finally {

                    System.setOut(savedOut);
                    System.setErr(savedErr);
                }
            }

            @Override
            protected void done() {

                running = false;
                setBusy(false);

                try {

                    boolean ok = get();

                    progress.setText(
                            (
                                    ok
                                            ? "COMPLETED: "
                                            : "FAILED: "
                            ) + title
                    );

                    append(
                            (
                                    ok
                                            ? "[COMPLETE] "
                                            : "[FAILED] "
                            ) + title
                    );

                    refreshLibrary();

                    if (
                            ok &&
                                    onSuccess != null
                    ) {
                        onSuccess.run();
                    }

                } catch (Exception e) {

                    append(
                            "[ERROR] " +
                                    describe(e)
                    );
                }
            }
        }.execute();
    }

    // =====================================================
    // CAPTURE CONSOLE OUTPUT
    // =====================================================

    private final class LogOutput
            extends OutputStream {

        private final PrintStream original;

        private final ByteArrayOutputStream current =
                new ByteArrayOutputStream();

        private LogOutput(
                PrintStream original
        ) {

            this.original = original;
        }

        @Override
        public synchronized void write(
                int b
        ) {

            original.write(b);

            if (b == '\n') {
                emit();
            } else {
                current.write(b);
            }
        }

        @Override
        public synchronized void write(
                byte[] b,
                int off,
                int len
        ) {

            for (
                    int i = off;
                    i < off + len;
                    i++
            ) {
                write(b[i] & 0xff);
            }
        }

        @Override
        public synchronized void flush() {
            original.flush();
        }

        @Override
        public synchronized void close() {

            if (current.size() > 0) {
                emit();
            }

            original.flush();
        }

        private void emit() {

            String line =
                    current.toString(
                            StandardCharsets.UTF_8
                    );

            current.reset();

            append(line);
        }
    }
}