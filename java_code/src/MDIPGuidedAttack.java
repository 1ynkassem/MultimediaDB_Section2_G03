
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MDIP Reference-Guided Attack Orchestrator.
 *
 * Java handles database, validation,
 * metadata, lineage and detector audit.
 *
 * Python handles differentiable YOLO gradients.
 */
public final class MDIPGuidedAttack {

    private static final double CONF = 0.25;
    private static final double IOU = 0.30;

    private record Image(
            long id,
            String status,
            String label,
            Path path
    ) {}

    private record Detection(
            double confidence,
            double x1,
            double y1,
            double x2,
            double y2
    ) {}

    private MDIPGuidedAttack() {}

    /** V5: every attempt is recorded in attack_attempts, including invalid and failed ones. */
    public enum AttemptStatus { RUNNING, TARGETED_SUCCESS, UNINTENDED_MISCLASSIFICATION, UNSUCCESSFUL_PERTURBATION,
        INVALID_ATTACK, PROCESSING_ERROR }

    /** Raised for a request that must not be executed (bad parameters, source not detected, budget exceeded). */
    static final class InvalidAttack extends IllegalArgumentException {
        InvalidAttack(String message) { super(message); }
    }

    private static Path attemptDb;
    private static Long attemptId;
    private static long attemptStart;

    public static void main(String[] args) throws Exception {
        attemptDb = null; attemptId = null;
        try {
            execute(args);
        } catch (IllegalArgumentException invalid) {      // includes InvalidAttack and parameter errors
            finishAttempt(AttemptStatus.INVALID_ATTACK, invalid.getMessage());
            throw invalid;
        } catch (Exception | Error failure) {
            finishAttempt(AttemptStatus.PROCESSING_ERROR, failure.getClass().getSimpleName() + ": " + failure.getMessage());
            throw failure;
        } finally {
            attemptId = null;
        }
    }

    private static void execute(String[] args)
            throws Exception {

        if (
                (args.length != 4
                        && args.length != 5
                        && args.length != 6
                        && args.length != 7
                        && args.length != 8)
                        || !args[0].equalsIgnoreCase("run")
        ) {

            System.out.println(
                    "Usage: MDIPGuidedAttack run "
                            + "<cleanSourceId> <targetLabel> "
                            + "<cleanTargetReferenceId> "
                            + "[epsilonPixels=8] [steps=10] [seed=42] [ifgsm|targeted-noise]"
            );

            return;
        }

        long sourceId = Long.parseLong(args[1]);

        String targetLabel = args[2]
                .trim()
                .toLowerCase(Locale.ROOT);

        long guideId = Long.parseLong(args[3]);

        int epsilon = args.length >= 5
                ? Integer.parseInt(args[4])
                : 8;

        int steps = args.length >= 6
                ? Integer.parseInt(args[5])
                : 10;

        int seed = args.length >= 7
                ? Integer.parseInt(args[6])
                : 42;

        String method = args.length >= 8 ? args[7].trim().toLowerCase(Locale.ROOT) : "ifgsm";
        if (!Set.of("ifgsm", "targeted-noise").contains(method)) {
            throw new InvalidAttack("Unknown attack method: " + method);
        }

        if (
                sourceId <= 0
                        || guideId <= 0
                        || sourceId == guideId
                        || targetLabel.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Invalid source, target or reference ID."
            );
        }



        Path root = root();

        Path dbPath = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        Path bridge = root.resolve(
                "python_code/bridge/guided_attack.py"
        );

        Path model = model(root);

        if (!Files.isRegularFile(bridge)) {

            throw new IllegalStateException(
                    "Missing " + bridge
            );
        }

        if (!Files.isRegularFile(dbPath)) {
            throw new IllegalStateException(
                    "Initialize SQLite first."
            );
        }
        startAttempt(dbPath, model, sourceId, guideId, targetLabel, epsilon, steps, seed, method);
        if (epsilon < 1 || epsilon > 8 || steps < 1 || steps > 100 || seed < 0) {
            throw new InvalidAttack("Epsilon must be 1..8 RGB levels; steps must be 1..100; seed must be non-negative.");
        }

        Image source;
        Image guide;

        try (Connection db = connect(dbPath)) {

            source = image(
                    db, root, sourceId
            );

            guide = image(
                    db, root, guideId
            );
        }

        if (
                !source.status().equals("clean")
                        || !guide.status().equals("clean")
        ) {
            throw new InvalidAttack(
                    "Source and target reference must "
                            + "both have status=clean."
            );
        }

        if (
                !guide.label().equalsIgnoreCase(
                        targetLabel
                )
        ) {

            throw new InvalidAttack(
                    "Selected reference label is "
                            + guide.label()
                            + ", not " + targetLabel
            );
        }

        if (
                source.label().equalsIgnoreCase(
                        targetLabel
                )
        ) {

            throw new InvalidAttack(
                    "Source and target labels must differ."
            );
        }

        if (
                !Files.isRegularFile(source.path())
                        || !Files.isRegularFile(guide.path())
        ) {

            throw new IllegalStateException(
                    "An image is missing from the file store."
            );
        }

        Path output = root.resolve(
                "java_code/results/guided_attack/source_"
                        + sourceId
                        + "_ref_"
                        + guideId
                        + "_"
                        + System.currentTimeMillis()
        );

        Files.createDirectories(output);
        // The clean object must be detected BEFORE an attack is attempted (otherwise INVALID_ATTACK).
        Detection anchorBefore;
        try (Connection db = connect(dbPath)) {
            anchorBefore = best(db, sourceId, source.label(), null);
            updateAttempt(db, "output_dir=?, source_label=?", MDIPPaths.portable(output), source.label());
        }
        if (anchorBefore == null || anchorBefore.confidence() < CONF) {
            throw new InvalidAttack("The clean source has no stored '" + source.label()
                    + "' detection with confidence >= " + CONF + " (run MDIPAutoIngest detect first).");
        }
        Path venv = MDIPPaths.python(root);

        String python = venv.toString();

        // =======================================
        // EXECUTE REFERENCE-GUIDED ATTACK
        // =======================================

        ProcessBuilder process = new ProcessBuilder(
                python,
                bridge.toString(),
                "--model",
                model.toString(),
                "--source",
                source.path().toString(),
                "--reference",
                guide.path().toString(),
                "--source-label",
                source.label(),
                "--target-label",
                targetLabel,
                "--epsilon",
                Integer.toString(epsilon),
                "--steps",
                Integer.toString(steps),
                "--seed",
                Integer.toString(seed),
                "--method",
                method,
                "--output",
                output.toString()
        );

        process.directory(root.toFile());
        process.environment().put("PYTHONIOENCODING", "utf-8");
        process.environment().put("PYTHONUTF8", "1");
        process.redirectErrorStream(true);

        System.out.println(
                "Generating reference-guided attack "
                        + "using image ID " + guideId + "..."
        );

        Process runner = process.start();

        String logs = new String(
                runner.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8
        );

        int exit = runner.waitFor();
        System.out.print(logs);
        if (exit == 2) {   // guided_attack.py: argument/validation error (argparse and ValueError use exit 2)
            throw new InvalidAttack("Python bridge rejected the request (exit 2). No poisoned image was ingested.");
        }
        if (exit != 0) {

            throw new IllegalStateException(
                    "Python attack failed (exit "
                            + exit
                            + "). No poisoned image was ingested."
            );
        }

        Path poisoned = output.resolve(
                "poisoned.png"
        );

        Path report = output.resolve(
                "attack_metadata.json"
        );

        if (
                !Files.isRegularFile(poisoned)
                        || !Files.isRegularFile(report)
        ) {

            throw new IllegalStateException(
                    "Missing attack output or metadata."
            );
        }

        // Reject a missing/mismatched Python report BEFORE saving a database image.
        String json = Files.readString(report, StandardCharsets.UTF_8);
        if (metadataInt(json, "seed") != seed
                || metadataInt(json, "steps") != steps
                || metadataInt(json, "epsilon_pixels") != epsilon) {
            throw new IllegalStateException(
                    "Python attack metadata disagrees with the Java parameters."
            );
        }
        if (!method.equals(metadataString(json, "method"))) {
            throw new IllegalStateException("Python attack method disagrees with Java selection.");
        }
        Double alpha = null;
        if (method.equals("ifgsm")) {
            alpha = metadataDouble(json, "alpha");
            // Reports written before the PGD step-size fix have no alpha_factor (legacy eps/steps = 1.0).
            double alphaFactor = json.matches("(?s).*\"alpha_factor\"\\s*:\\s*-?[0-9.].*")
                    ? metadataDouble(json, "alpha_factor") : 1.0;
            double expectedAlpha = expectedAlpha(epsilon, steps, alphaFactor);
            if (!Double.isFinite(alpha) || Math.abs(alpha - expectedAlpha) > 1e-12) {
                throw new IllegalStateException("Python alpha does not match min(eps, factor*eps/steps).");
            }
        }
        int savedLinf = metadataInt(json, "saved_linf_pixels");
        if (savedLinf > epsilon) {
            throw new InvalidAttack("Saved perturbation L-inf " + savedLinf + "/255 exceeds the budget "
                    + epsilon + "/255; the image was not ingested.");
        }

        long before;

        try (Connection db = connect(dbPath)) {
            before = newest(db);
        }

        // =======================================
        // SAVE IMAGE AND AUTOMATICALLY RUN YOLO
        // =======================================

        MDIPAutoIngest.main(
                new String[]{
                        "ingest",
                        poisoned.toString(),
                        "poisoned",
                        source.label(),
                        Long.toString(sourceId)
                }
        );

        long newId;

        try (Connection db = connect(dbPath)) {
            newId = newest(db);
        }

        if (newId <= before) {

            throw new IllegalStateException(
                    "Ingestion created no database record."
            );
        }

        // =======================================
        // RECORD ACTUAL TARGET REFERENCE
        // =======================================

        MDIPDatabase.main(
                new String[]{
                        "record-attack",
                        Long.toString(newId),
                        (method.equals("ifgsm") ? "reference_guided_iterative_steps_" : "targeted_noise_trials_")
                                + steps,
                        targetLabel,
                        Integer.toString(epsilon),
                        Long.toString(guideId),
                        Integer.toString(seed),
                        Integer.toString(steps)
                }
        );

        // =======================================
        // CHECK TARGETED FLIP
        // =======================================

        boolean successful;
        double targetConfidence;
        double sourceConfidence;
        MDIPRegionEvidence.AttackResult outcome;

        try (Connection db = connect(dbPath)) {

            Detection anchor = best(
                    db,
                    sourceId,
                    source.label(),
                    null
            );

            if (
                    anchor == null
                            || anchor.confidence() < CONF
            ) {

                throw new IllegalStateException(
                        "Run MDIPAutoIngest detect on "
                                + "the clean source first."
                );
            }

            // Shared region rule: the intended target must be the DOMINANT
            // prediction in the clean object's region and the source suppressed.
            // An attack aimed at one class that produces another is not a success.
            MDIPRegionEvidence.Det region = new MDIPRegionEvidence.Det(
                    source.label(), anchor.confidence(),
                    anchor.x1(), anchor.y1(), anchor.x2(), anchor.y2());
            outcome = MDIPRegionEvidence.attack(
                    MDIPRegionEvidence.load(db, newId), region, source.label(), targetLabel);
            targetConfidence = outcome.target();
            sourceConfidence = outcome.source();
            successful = outcome.verified();

            createRunTable(db);

            String sql = """
                INSERT INTO guided_attack_runs
                (
                    poisoned_image_id,
                    source_image_id,
                    target_reference_id,
                    target_label,
                    epsilon_pixels,
                    steps,
                    seed,
                    alpha,
                    model_path,
                    report_path,
                    verified_target_flip,
                    target_confidence,
                    source_confidence,
                    psnr_db, ssim, source_confidence_before, saved_linf_pixels,
                    created_utc
                )
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;

            try (
                    PreparedStatement ps =
                            db.prepareStatement(sql)
            ) {

                ps.setLong(1, newId);
                ps.setLong(2, sourceId);
                ps.setLong(3, guideId);
                ps.setString(4, targetLabel);
                ps.setInt(5, epsilon);
                ps.setInt(6, steps);
                ps.setInt(7, seed);
                if (alpha == null) ps.setNull(8, Types.REAL); else ps.setDouble(8, alpha);
                ps.setString(9, MDIPPaths.portable(model));
                ps.setString(10, MDIPPaths.portable(report));

                ps.setInt(
                        11, successful ? 1 : 0
                );

                ps.setDouble(
                        12, targetConfidence
                );

                ps.setDouble(
                        13, sourceConfidence
                );

                if (metadataInt(json, "saved_linf_pixels")==0) ps.setDouble(14,Double.POSITIVE_INFINITY);
                else bindOptionalMetric(ps, 14, json, "psnr_db");
                bindOptionalMetric(ps, 15, json, "ssim");
                ps.setDouble(16, metadataDouble(json, "source_confidence_before"));
                ps.setInt(17, metadataInt(json, "saved_linf_pixels"));
                ps.setString(18, Instant.now().toString());

                ps.executeUpdate();
            }

            long runId;
            try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
                rs.next(); runId = rs.getLong(1);
            }
            long runtime = System.currentTimeMillis() - attemptStart;
            try (PreparedStatement ps = db.prepareStatement(
                    "UPDATE guided_attack_runs SET attack_outcome=?, actual_label=?, actual_confidence=?, "
                            + "attack_method=?, source_label=?, model_sha256=?, runtime_ms=?, attempt_id=? WHERE id=?")) {
                ps.setString(1, outcome.outcome().name());
                ps.setString(2, outcome.dominantLabel());
                ps.setDouble(3, outcome.dominantConfidence());
                ps.setString(4, metadataString(json, "method"));
                ps.setString(5, source.label());
                ps.setString(6, metadataString(json, "model_sha256"));
                ps.setLong(7, runtime);
                if (attemptId == null) ps.setNull(8, Types.INTEGER); else ps.setLong(8, attemptId);
                ps.setLong(9, runId);
                ps.executeUpdate();
            }
            updateAttempt(db, "status=?, poisoned_image_id=?, guided_run_id=?, actual_label=?, actual_confidence=?, "
                            + "target_confidence=?, source_confidence=?, saved_linf_pixels=?, model_sha256=?, runtime_ms=?, finished_utc=?",
                    outcome.outcome().name(), newId, runId, outcome.dominantLabel(), outcome.dominantConfidence(),
                    targetConfidence, sourceConfidence, savedLinf, metadataString(json, "model_sha256"), runtime,
                    Instant.now().toString());
        }

        System.out.println(
                "\n=== JAVA REFERENCE-GUIDED ATTACK ==="
        );

        System.out.println(
                "New poisoned image ID: " + newId
        );

        System.out.println(
                "Target reference image ID: " + guideId
        );

        System.out.printf(
                Locale.US,
                "Target %s confidence: %.4f%n",
                targetLabel,
                targetConfidence
        );

        System.out.printf(
                Locale.US,
                "Source %s confidence: %.4f%n",
                source.label(),
                sourceConfidence
        );

        System.out.println(
                "Verified targeted flip: " + successful
        );
        System.out.printf(Locale.US,
                "Intended target: %s | actual prediction in object region: %s (%.4f) | outcome: %s (%s)%n",
                targetLabel, outcome.dominantLabel(), outcome.dominantConfidence(),
                outcome.outcome(), outcome.reason());

        System.out.println(
                "Attack metadata stored in SQLite."
        );
        System.out.println("Reproducibility seed: " + seed
                + "; epsilon pixels: " + epsilon
                + "; steps: " + steps
                + "; method: " + method + "; alpha: " + (alpha == null ? "N/A" : alpha));

        System.out.println(
                "Experiment directory: " + output
        );

        if (!successful) {

            System.out.println(
                    "NOTE: The trial was stored, "
                            + "but did not achieve a targeted flip."
            );
        }
    }

    // ===========================================
    // PROJECT ROOT
    // ===========================================

    private static Path root() {

        for (
                Path p = Path.of("").toAbsolutePath();
                p != null;
                p = p.getParent()
        ) {

            if (
                    Files.isRegularFile(
                            p.resolve("java_code/pom.xml")
                    )
            ) {
                return p;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    // ===========================================
    // LOCAL YOLO WEIGHTS
    // ===========================================

    private static Path model(Path root) {

        List<String> candidates = List.of(
                MDIPPaths.MODEL,
                "yolov8n.pt",
                "attack/yolov8n.pt",
                "attack/attack/yolov8n.pt",
                "detection/yolov8n.pt",
                "models/yolov8n.pt"
        );

        for (String candidate : candidates) {

            Path path = root.resolve(candidate);

            if (Files.isRegularFile(path)) {
                return path;
            }
        }

        throw new IllegalStateException(
                "Local yolov8n.pt was not found."
        );
    }

    // ===========================================
    // SQLITE
    // ===========================================

    private static Connection connect(
            Path path
    ) throws Exception {

        Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + path
        );

        try (Statement st = db.createStatement()) {

            st.execute(
                    "PRAGMA foreign_keys=ON"
            );
        }

        return db;
    }

    private static Image image(
            Connection db,
            Path root,
            long id
    ) throws Exception {

        String sql = """
            SELECT status, known_label, file_path
            FROM images
            WHERE id=?
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {

                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }

                Path path = Path.of(
                        rs.getString(3)
                );

                return new Image(
                        id,
                        rs.getString(1),
                        rs.getString(2),
                        (
                                path.isAbsolute()
                                        ? path
                                        : root.resolve(path)
                        ).toAbsolutePath().normalize()
                );
            }
        }
    }

    private static long newest(
            Connection db
    ) throws Exception {

        try (
                Statement st = db.createStatement();

                ResultSet rs = st.executeQuery(
                        "SELECT COALESCE(MAX(id),0) FROM images"
                )
        ) {

            return rs.next()
                    ? rs.getLong(1)
                    : 0;
        }
    }

    // ===========================================
    // BOUNDING BOX MATCHING
    // ===========================================

    private static Detection best(
            Connection db,
            long id,
            String label,
            Detection anchor
    ) throws Exception {

        Detection result = null;

        String sql = """
            SELECT confidence, x1, y1, x2, y2
            FROM detections
            WHERE image_id=?
              AND LOWER(label)=LOWER(?)
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);
            ps.setString(2, label);

            try (ResultSet rs = ps.executeQuery()) {

                while (rs.next()) {

                    Detection box = new Detection(
                            rs.getDouble(1),
                            rs.getDouble(2),
                            rs.getDouble(3),
                            rs.getDouble(4),
                            rs.getDouble(5)
                    );

                    if (
                            anchor != null
                                    && iou(box, anchor) < IOU
                    ) {
                        continue;
                    }

                    if (
                            result == null
                                    || box.confidence()
                                    > result.confidence()
                    ) {

                        result = box;
                    }
                }
            }
        }

        return result;
    }

    private static double iou(
            Detection a,
            Detection b
    ) {

        double w = Math.max(
                0,
                Math.min(a.x2(), b.x2())
                        - Math.max(a.x1(), b.x1())
        );

        double h = Math.max(
                0,
                Math.min(a.y2(), b.y2())
                        - Math.max(a.y1(), b.y1())
        );

        double aa = Math.max(
                0, a.x2() - a.x1()
        ) * Math.max(
                0, a.y2() - a.y1()
        );

        double bb = Math.max(
                0, b.x2() - b.x1()
        ) * Math.max(
                0, b.y2() - b.y1()
        );

        double union = aa + bb - w * h;

        return union <= 0
                ? 0
                : w * h / union;
    }

    // ===========================================
    // ATTEMPT LOG (V5)
    // ===========================================

    static final String ATTEMPT_DDL = """
            CREATE TABLE IF NOT EXISTS attack_attempts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_utc TEXT NOT NULL,
                finished_utc TEXT,
                origin TEXT NOT NULL DEFAULT 'orchestrator',
                attack_method TEXT NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('RUNNING','TARGETED_SUCCESS','UNINTENDED_MISCLASSIFICATION',
                    'UNSUCCESSFUL_PERTURBATION','INVALID_ATTACK','PROCESSING_ERROR')),
                source_image_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
                target_reference_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
                source_path TEXT,
                source_sha256 TEXT,
                reference_sha256 TEXT,
                source_label TEXT,
                target_label TEXT,
                epsilon_pixels INTEGER,
                steps INTEGER,
                seed INTEGER,
                model_path TEXT,
                model_sha256 TEXT,
                poisoned_image_id INTEGER REFERENCES images(id) ON DELETE SET NULL,
                guided_run_id INTEGER,
                comparison_id TEXT,
                actual_label TEXT,
                actual_confidence REAL,
                target_confidence REAL,
                source_confidence REAL,
                source_confidence_before REAL,
                saved_linf_pixels INTEGER,
                psnr_db REAL,
                ssim REAL,
                runtime_ms INTEGER,
                output_dir TEXT,
                error TEXT
            )
            """;

    static void createAttemptTable(Connection db) throws SQLException {
        try (Statement st = db.createStatement()) {
            st.execute(ATTEMPT_DDL);
            st.execute("CREATE INDEX IF NOT EXISTS idx_attack_attempts_source ON attack_attempts(source_image_id)");
            // An attempt left RUNNING by a killed process can never finish: mark it as interrupted.
            st.execute("UPDATE attack_attempts SET status='PROCESSING_ERROR', finished_utc=COALESCE(finished_utc,created_utc), "
                    + "error='interrupted: no completion was recorded (process stopped)' "
                    + "WHERE status='RUNNING' AND julianday(created_utc) < julianday('now','-2 hours')");
        }
    }

    private static void startAttempt(Path dbPath, Path model, long sourceId, long guideId, String target,
                                     int epsilon, int steps, int seed, String method) {
        attemptDb = dbPath; attemptStart = System.currentTimeMillis();
        try (Connection db = connect(dbPath)) {
            createAttemptTable(db);
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO attack_attempts(created_utc, origin, attack_method, "
                    + "status, source_image_id, target_reference_id, target_label, epsilon_pixels, steps, seed, model_path) "
                    + "VALUES(?, 'orchestrator', ?, 'RUNNING', "
                    + "(SELECT id FROM images WHERE id=?), (SELECT id FROM images WHERE id=?), ?, ?, ?, ?, ?)")) {
                ps.setString(1, Instant.now().toString());
                ps.setString(2, method); ps.setLong(3, sourceId); ps.setLong(4, guideId); ps.setString(5, target);
                ps.setInt(6, epsilon); ps.setInt(7, steps); ps.setInt(8, seed); ps.setString(9, MDIPPaths.portable(model));
                ps.executeUpdate();
            }
            try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
                rs.next(); attemptId = rs.getLong(1);
            }
        } catch (Exception e) {
            System.out.println("WARNING: attack attempt could not be logged: " + e.getMessage());
            attemptId = null;
        }
    }

    private static void updateAttempt(Connection db, String assignments, Object... values) throws SQLException {
        if (attemptId == null) return;
        try (PreparedStatement ps = db.prepareStatement("UPDATE attack_attempts SET " + assignments + " WHERE id=?")) {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            ps.setLong(values.length + 1, attemptId);
            ps.executeUpdate();
        }
    }

    private static void finishAttempt(AttemptStatus status, String error) {
        if (attemptId == null || attemptDb == null) return;
        try (Connection db = connect(attemptDb)) {
            updateAttempt(db, "status=?, error=?, finished_utc=?, runtime_ms=?",
                    status.name(), error, Instant.now().toString(), System.currentTimeMillis() - attemptStart);
            System.out.println("ATTEMPT " + attemptId + ": " + status + (error == null ? "" : " - " + error));
        } catch (Exception e) {
            System.out.println("WARNING: attack attempt status could not be stored: " + e.getMessage());
        }
    }

    private static String metadataString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    // ===========================================
    // AUDIT TABLE
    // ===========================================

    static void createRunTable(
            Connection db
    ) throws Exception {

        try (Statement st = db.createStatement()) {

            st.execute("""
                CREATE TABLE IF NOT EXISTS
                guided_attack_runs (

                    id INTEGER PRIMARY KEY AUTOINCREMENT,

                    poisoned_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    source_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    target_reference_id INTEGER NOT NULL
                        REFERENCES images(id),

                    target_label TEXT NOT NULL,

                    epsilon_pixels INTEGER NOT NULL,

                    steps INTEGER NOT NULL,

                    seed INTEGER,

                    alpha REAL,

                    model_path TEXT NOT NULL,

                    report_path TEXT NOT NULL,

                    verified_target_flip INTEGER NOT NULL,

                    target_confidence REAL NOT NULL,

                    source_confidence REAL NOT NULL,

                    psnr_db REAL, ssim REAL, source_confidence_before REAL, saved_linf_pixels INTEGER,
                    created_utc TEXT NOT NULL
                )
                """);
        }

        Set<String> cols = new HashSet<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(guided_attack_runs)")) {
            while (rs.next()) cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
        }
        try (Statement st = db.createStatement()) {
            if (!cols.contains("seed")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN seed INTEGER");
            if (!cols.contains("alpha")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN alpha REAL");
            if (!cols.contains("psnr_db")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN psnr_db REAL");
            if (!cols.contains("ssim")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN ssim REAL");
            if (!cols.contains("source_confidence_before")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN source_confidence_before REAL");
            if (!cols.contains("saved_linf_pixels")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN saved_linf_pixels INTEGER");
            if (!cols.contains("attack_outcome")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN attack_outcome TEXT");
            if (!cols.contains("actual_label")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN actual_label TEXT");
            if (!cols.contains("actual_confidence")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN actual_confidence REAL");
            // V5 audit fields (NULL for rows created before V5)
            if (!cols.contains("attack_method")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN attack_method TEXT");
            if (!cols.contains("source_label")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN source_label TEXT");
            if (!cols.contains("model_sha256")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN model_sha256 TEXT");
            if (!cols.contains("runtime_ms")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN runtime_ms INTEGER");
            if (!cols.contains("attempt_id")) st.execute("ALTER TABLE guided_attack_runs ADD COLUMN attempt_id INTEGER");

        }
    }

    private static void bindOptionalMetric(PreparedStatement ps,int i,String json,String key) throws SQLException {
        try { double v=metadataDouble(json,key); if(Double.isFinite(v)) {ps.setDouble(i,v);return;} }
        catch(IllegalStateException ignored) { }
        ps.setNull(i,Types.REAL);
    }
    private static int metadataInt(String json, String key) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) throw new IllegalStateException("Metadata missing integer: " + key);
        return Integer.parseInt(matcher.group(1));
    }

    /** I-FGSM step size: min(eps, factor * eps / steps), eps in [0,1] units. */
    static double expectedAlpha(int epsilon, int steps, double factor) {
        double eps = epsilon / 255.0;
        return Math.min(eps, factor * eps / steps);
    }

    private static double metadataDouble(String json, String key) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(key)
                + "\"\\s*:\\s*(-?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[Ee][+-]?\\d+)?)");
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) throw new IllegalStateException("Metadata missing number: " + key);
        return Double.parseDouble(matcher.group(1));
    }
}
