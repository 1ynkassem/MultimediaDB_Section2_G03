
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * MDIP Adaptive Restoration
 *
 * Reuses existing:
 *   MDIPJava
 *   MDIPFilterSweep
 *   MDIPAutoIngest
 *   MDIPDatabase
 *
 * Commands:
 *   preview <poisonedId> [filterFolder]
 *   commit  <poisonedId> [filterFolder]
 *
 * Java handles filtering, selection, lineage,
 * SQLite storage and audit records.
 *
 * Python is used only by the existing YOLO bridge.
 */
public final class MDIPAdaptiveRecovery {

    private static final double MIN_CONFIDENCE = 0.25;
    private static final double MIN_IOU = 0.30;

    private record Picture(
            long id,
            Long parent,
            String status,
            String knownLabel,
            Path file
    ) {}

    private record Candidate(
            String filename,
            double correctConfidence,
            double wrongConfidence,
            String verdict
    ) {}

    private record Detection(
            String label,
            double confidence,
            double x1,
            double y1,
            double x2,
            double y2
    ) {}

    private MDIPAdaptiveRecovery() {}

    public record Result(Path folder, String filter, double correctConfidence,
                         double wrongConfidence, int recovered, int total,
                         long savedImageId, boolean verified) {
        public boolean canSave() { return recovered > 0; }
    }

    public static void main(String[] args) throws Exception {
        run(args);
    }

    public static Result run(String[] args) throws Exception {

        if (
                args.length < 2
                        || args.length > 3
                        || !(
                        args[0].equalsIgnoreCase("preview")
                                || args[0].equalsIgnoreCase("commit")
                )
        ) {

            System.out.println(
                    "Usage: MDIPAdaptiveRecovery "
                            + "preview|commit <poisonedId> "
                            + "[filterFolder]"
            );

            return null;
        }

        boolean commit =
                args[0].equalsIgnoreCase("commit");

        long poisonedId = Long.parseLong(args[1]);

        Path root = projectRoot();

        Path database = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        if (!Files.isRegularFile(database)) {
            throw new IOException(
                    "Missing SQLite database."
            );
        }

        Picture poisoned;
        Picture clean;

        // ===========================================
        // VALIDATE DATABASE LINEAGE
        // ===========================================

        try (Connection db = connect(database)) {

            poisoned = picture(
                    db, root, poisonedId
            );

            if (
                    !poisoned.status()
                            .equalsIgnoreCase("poisoned")
                            || poisoned.parent() == null
            ) {

                throw new IllegalArgumentException(
                        "Image must be a poisoned child "
                                + "of a clean image."
                );
            }

            clean = picture(
                    db, root, poisoned.parent()
            );

            if (
                    !clean.status()
                            .equalsIgnoreCase("clean")
            ) {

                throw new IllegalArgumentException(
                        "Parent must have status=clean."
                );
            }

            if (
                    bestStored(
                            db,
                            clean.id(),
                            clean.knownLabel(),
                            null
                    ) == null
            ) {

                throw new IllegalStateException(
                        "Detect clean image "
                                + clean.id() + " first."
                );
            }
        }

        // ===========================================
        // DEFENSIVE PROCESSING RUN (one new run per execution)
        // ===========================================
        // v5: every restoration creates its own run directory
        // results/java/defense/image_<id>/<run-id>/; earlier runs are never reused
        // or overwritten. An explicitly supplied folder must be a COMPLETE run.

        Path folder;
        if (args.length == 3) {
            folder = resolve(root, args[2]);
            if (Files.isRegularFile(folder.resolve(MDIPRuns.MANIFEST)) && !MDIPRuns.isComplete(folder)) {
                throw new IOException("Supplied run is not COMPLETE: " + folder);
            }
            if (!containsFilterImages(folder)) {
                throw new IOException("Supplied folder contains no filter images: " + folder);
            }
        } else {
            System.out.println("Generating Java filter candidates in a new processing run...");
            folder = MDIPJava.process(poisoned.file(), clean.file(), poisonedId);
            System.out.println("Processing run: " + folder.getFileName() + " (" + folder + ")");
        }

        if (!containsFilterImages(folder)) {

            throw new IOException(
                    "No filter output was generated."
            );
        }

        // Part 2 / Part 3.1.d: every candidate filter's ordered operations and
        // parameters go into SQLite (processing_events), not only into a CSV file.
        // The importer is idempotent (INSERT OR IGNORE on a unique key).
        importFilterLog(folder, poisonedId);

        // ===========================================
        // EVALUATE ALL FILTERS USING YOLO
        // ===========================================

        MDIPFilterSweep.main(
                new String[]{
                        "run",
                        Long.toString(poisonedId),
                        Long.toString(clean.id()),
                        folder.toString()
                }
        );

        Path sweepCsv = MDIPFilterSweep.outputFolder(root, folder, poisonedId)
                .resolve("filter_sweep.csv");

        List<Candidate> candidates =
                readSweep(sweepCsv);

        // Choose only candidates that pass BOTH
        // object recovery conditions.

        List<Candidate> recovered =
                candidates.stream()
                        .filter(
                                c -> c.verdict()
                                        .equals("RECOVERED")
                        )
                        .filter(
                                c -> c.correctConfidence()
                                        >= MIN_CONFIDENCE
                        )
                        .filter(
                                c -> c.wrongConfidence()
                                        < MIN_CONFIDENCE
                        )
                        .sorted(
                                Comparator.comparingDouble(
                                        Candidate::correctConfidence
                                ).reversed()
                        )
                        .toList();

        System.out.println(
                "\n=== ADAPTIVE RESTORATION DECISION ==="
        );

        System.out.println(
                "Source class: " + clean.knownLabel()
        );

        System.out.println(
                "Recovered candidates: "
                        + recovered.size()
                        + "/" + candidates.size()
        );

        if (recovered.isEmpty()) {

            System.out.println(
                    "NO_RECOVERY: No filter passed "
                            + "both confidence thresholds."
            );

            System.out.println(
                    "No restored image will be ingested."
            );

            Candidate best = candidates.stream()
                    .max(Comparator.comparingDouble(Candidate::correctConfidence))
                    .orElse(null);
            return new Result(folder, best == null ? "none" : best.filename(),
                    best == null ? 0.0 : best.correctConfidence(),
                    best == null ? 0.0 : best.wrongConfidence(), 0, candidates.size(), -1, false);
        }

        Candidate choice = recovered.get(0);

        Path chosenFile = folder.resolve(
                choice.filename()
        ).normalize();

        if (
                !chosenFile.startsWith(folder.normalize())
                        || !Files.isRegularFile(chosenFile)
        ) {

            throw new IOException(
                    "Selected filtered image is missing."
            );
        }

        System.out.printf(
                Locale.US,
                "Selected: %s | correct %.4f "
                        + "| wrong %.4f%n",
                choice.filename(),
                choice.correctConfidence(),
                choice.wrongConfidence()
        );

        System.out.println(
                "Selection rule: highest original-class "
                        + "confidence among verified recoveries."
        );

        System.out.println(
                "Compare PSNR and SSIM separately "
                        + "to assess visual quality."
        );

        if (!commit) {

            System.out.println(
                    "PREVIEW ONLY: No database image "
                            + "was added."
            );

            return new Result(folder, choice.filename(), choice.correctConfidence(),
                    choice.wrongConfidence(), recovered.size(), candidates.size(), -1, false);
        }

        // ===========================================
        // FIND EXISTING IDENTICAL CHILD IMAGE
        // ===========================================

        long restoredId;

        try (Connection db = connect(database)) {

            restoredId = findSameChild(
                    db,
                    root,
                    poisonedId,
                    chosenFile
            );
        }

        boolean reused = restoredId > 0;

        // ===========================================
        // INGEST ONLY IF NOT ALREADY SAVED
        // ===========================================

        if (!reused) {

            long before;

            try (Connection db = connect(database)) {
                before = lastId(db);
            }

            MDIPAutoIngest.main(
                    new String[]{
                            "ingest",
                            chosenFile.toString(),
                            "restored",
                            clean.knownLabel(),
                            Long.toString(poisonedId)
                    }
            );

            try (Connection db = connect(database)) {
                restoredId = lastId(db);
            }

            if (restoredId <= before) {

                throw new IllegalStateException(
                        "No restored image record created."
                );
            }
        }

        // ===========================================
        // PARSE SELECTED FILTER PARAMETERS
        // ===========================================

        String operation;
        String parameters;

        if (
                choice.filename()
                        .startsWith("median_k")
        ) {

            operation = "median";

            String size = choice.filename()
                    .replace("median_k", "")
                    .replace(".png", "");

            parameters = "kernel=" + size;

        } else if (choice.filename().equals("bilateral_k5.png")) {
            operation="bilateral"; parameters="kernel=5,sigmaSpace=2,sigmaColor=30";
        } else {

            operation = "gaussian";

            String spec = choice.filename()
                    .replace("gaussian_k", "")
                    .replace(".png", "");

            String[] parts = spec.split("_s");

            if (parts.length != 2) {

                throw new IllegalStateException(
                        "Unexpected Gaussian filename."
                );
            }

            parameters = "kernel=" + parts[0]
                    + ",sigma=" + parts[1];
        }

        // ===========================================
        // RECORD FILTER HISTORY IF NOT PRESENT
        // ===========================================

        boolean alreadyLogged;

        try (Connection db = connect(database)) {

            alreadyLogged = hasFilterLog(
                    db,
                    restoredId,
                    operation,
                    parameters
            );
        }

        if (!alreadyLogged) {

            MDIPDatabase.main(
                    new String[]{
                            "record-filter",
                            Long.toString(restoredId),
                            "1",
                            operation,
                            parameters
                    }
            );
        }

        // ===========================================
        // VERIFY STORED IMAGE WITH YOLO
        // ===========================================

        MDIPAutoIngest.main(
                new String[]{
                        "detect",
                        Long.toString(restoredId)
                }
        );

        double recoveredConf;
        double wrongConf;
        String wrongLabel;

        try (Connection db = connect(database)) {

            Detection anchor = bestStored(
                    db,
                    clean.id(),
                    clean.knownLabel(),
                    null
            );

            Detection topPoison = bestStored(
                    db,
                    poisoned.id(),
                    null,
                    anchor
            );

            // Verify against the attack's target label (not the most confident
            // object anywhere in the picture).
            String target = MDIPFilterSweep.attackTarget(db, poisoned.id());
            wrongLabel = target != null
                    ? target
                    : topPoison == null ? "" : topPoison.label();

            Detection correct = bestStored(
                    db,
                    restoredId,
                    clean.knownLabel(),
                    anchor
            );

            Detection wrong = bestStored(
                    db,
                    restoredId,
                    wrongLabel,
                    anchor
            );

            recoveredConf = correct == null
                    ? 0.0
                    : correct.confidence();

            wrongConf = wrong == null
                    ? 0.0
                    : wrong.confidence();

            // Shared region rule (same as the filter sweep and external restoration):
            // the correct label must also be the dominant prediction in the region.
            MDIPRegionEvidence.Det region = anchor == null ? null : new MDIPRegionEvidence.Det(
                    clean.knownLabel(), anchor.confidence(),
                    anchor.x1(), anchor.y1(), anchor.x2(), anchor.y2());
            MDIPRegionEvidence.RecoveryResult check = region == null
                    ? null
                    : MDIPRegionEvidence.recovery(
                    MDIPRegionEvidence.load(db, restoredId), region, clean.knownLabel(), wrongLabel);
            boolean verified = check != null
                    && check.status() == MDIPRegionEvidence.Recovery.RECOVERED;
            String attackOutcome = MDIPRegionEvidence.recordedAttackOutcome(db, poisoned.id());
            if (attackOutcome == null) attackOutcome = "NO_GUIDED_ATTACK_RECORD";

            // =======================================
            // RECORD ADAPTIVE RESTORATION AUDIT
            // =======================================

            createAuditTable(db);

            String sql = """
                INSERT INTO adaptive_restoration_runs
                (
                    poisoned_image_id,
                    clean_image_id,
                    result_image_id,
                    filter_name,
                    correct_label,
                    wrong_label,
                    correct_confidence,
                    wrong_confidence,
                    verified_recovery,
                    sweep_csv,
                    created_utc
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

            try (
                    PreparedStatement ps =
                            db.prepareStatement(sql)
            ) {

                ps.setLong(1, poisonedId);
                ps.setLong(2, clean.id());
                ps.setLong(3, restoredId);
                ps.setString(4, choice.filename());
                ps.setString(5, clean.knownLabel());
                ps.setString(6, wrongLabel);
                ps.setDouble(7, recoveredConf);
                ps.setDouble(8, wrongConf);
                ps.setInt(9, verified ? 1 : 0);
                ps.setString(10, MDIPPaths.portable(sweepCsv));
                ps.setString(
                        11,
                        Instant.now().toString()
                );

                ps.executeUpdate();
            }

            String runId = MDIPRuns.read(folder, "run_id");
            try (PreparedStatement ps = db.prepareStatement(
                    "UPDATE adaptive_restoration_runs SET attack_outcome=?, dominant_label=?, "
                            + "dominant_confidence=?, run_id=? WHERE id=last_insert_rowid()")) {
                ps.setString(1, attackOutcome);
                ps.setString(2, check == null ? "none" : check.dominantLabel());
                ps.setDouble(3, check == null ? 0.0 : check.dominantConfidence());
                ps.setString(4, runId);
                ps.executeUpdate();
            }
            // v5: provenance of the restored image. VERIFIED_RECOVERY needs BOTH a verified
            // targeted attack and a passing region check against the known clean parent.
            boolean verifiedRecovery = verified && "TARGETED_SUCCESS".equals(attackOutcome);
            String evidence = String.format(Locale.US,
                    "filter=%s; %s %.4f; %s %.4f; dominant %s %.4f; attack %s; region rule %s",
                    choice.filename(), clean.knownLabel(), recoveredConf, wrongLabel, wrongConf,
                    check == null ? "none" : check.dominantLabel(), check == null ? 0.0 : check.dominantConfidence(),
                    attackOutcome, check == null ? "unavailable" : check.status());
            MDIPLogImporter.recordProvenance(db, restoredId, poisonedId, runId,
                    choice.filename(), verifiedRecovery ? "VERIFIED_RECOVERY" : "UNVERIFIED_RESTORATION", evidence);
            writeDecision(folder, restoredId, choice.filename(), verifiedRecovery, evidence);

            System.out.println(
                    "\n=== ADAPTIVE RESTORATION RESULT ==="
            );

            System.out.println(
                    "Stored image ID: " + restoredId
                            + (
                            reused
                                    ? " (existing child reused)"
                                    : " (new image)"
                    )
            );

            System.out.println(
                    "Selected filter: " + choice.filename()
            );

            System.out.printf(
                    Locale.US,
                    "Stored correct-label confidence: %.4f%n",
                    recoveredConf
            );

            System.out.printf(
                    Locale.US,
                    "Stored wrong-label confidence: %.4f%n",
                    wrongConf
            );

            System.out.println(
                    "Verified recovery: " + verified
                            + (check == null ? "" : " (" + check.reason() + "; dominant "
                            + check.dominantLabel() + String.format(Locale.US, " %.4f)", check.dominantConfidence()))
            );
            System.out.println(
                    "Attack outcome: " + attackOutcome
                            + ("TARGETED_SUCCESS".equals(attackOutcome)
                            ? " (counts toward targeted recovery statistics)"
                            : " (EXPERIMENTAL: excluded from targeted recovery statistics)")
            );

            System.out.println(
                    "Audit saved in adaptive_restoration_runs."
            );
            return new Result(folder, choice.filename(), recoveredConf, wrongConf,
                    recovered.size(), candidates.size(), restoredId, verifiedRecovery);
        }
    }

    // ===========================================
    // PROJECT PATH HELPERS
    // ===========================================

    /** recovery_decision.json inside the processing run (Part 2 run contents). */
    static void writeDecision(Path runDir, long resultId, String filter, boolean verified, String evidence) {
        if (runDir == null || !Files.isRegularFile(runDir.resolve(MDIPRuns.MANIFEST))) return;
        String json = "{\n  \"result_image_id\": " + resultId + ",\n  \"selected_filter\": \"" + filter
                + "\",\n  \"verified_recovery\": " + verified + ",\n  \"evidence\": \""
                + evidence.replace("\"", "'") + "\",\n  \"decided_utc\": \"" + Instant.now() + "\"\n}\n";
        try {
            Files.writeString(runDir.resolve("recovery_decision.json"), json, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            System.err.println("Could not write recovery_decision.json in " + runDir);
        }
    }

    static void importFilterLog(Path folder, long sourceImageId) {
        Path csv = folder.resolve("filter_log.csv");
        if (!Files.isRegularFile(csv)) {
            System.out.println("No filter_log.csv in " + folder + "; filter history not imported.");
            return;
        }
        try {
            MDIPLogImporter.main(new String[]{"import", csv.toString(), Long.toString(sourceImageId)});
        } catch (Exception error) {
            System.err.println("Filter log import failed (restoration continues): " + error.getMessage());
        }
    }

    private static Path projectRoot() {

        for (
                Path p = Path.of("")
                        .toAbsolutePath()
                        .normalize();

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

    private static Path resolve(
            Path root,
            String name
    ) {

        Path p = Path.of(name);

        return (
                p.isAbsolute()
                        ? p
                        : root.resolve(p)
        ).toAbsolutePath().normalize();
    }

    private static Connection connect(
            Path database
    ) throws Exception {

        Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + database
        );

        try (
                Statement st = db.createStatement()
        ) {
            st.execute(
                    "PRAGMA foreign_keys=ON"
            );
        }

        return db;
    }

    // ===========================================
    // IMAGE DATABASE LOOKUP
    // ===========================================

    private static Picture picture(
            Connection db,
            Path root,
            long id
    ) throws Exception {

        String sql = """
            SELECT
                parent_id,
                status,
                known_label,
                file_path
            FROM images
            WHERE id=?
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }

                long p = rs.getLong(1);

                Long parent = rs.wasNull()
                        ? null
                        : p;

                Path file = resolve(
                        root,
                        rs.getString(4)
                );

                if (!Files.isRegularFile(file)) {
                    throw new IOException(
                            "Missing image file: " + file
                    );
                }

                return new Picture(
                        id,
                        parent,
                        rs.getString(2),
                        rs.getString(3),
                        file
                );
            }
        }
    }

    // ===========================================
    // EXISTING FILTER OUTPUT CHECK
    // ===========================================

    private static boolean containsFilterImages(
            Path folder
    ) throws IOException {

        if (!Files.isDirectory(folder)) {
            return false;
        }

        try (
                var stream = Files.list(folder)
        ) {

            return stream.anyMatch(path -> {

                String filename = path
                        .getFileName()
                        .toString();

                return Files.isRegularFile(path)
                        && (
                        filename.startsWith("gaussian_")
                                || filename.startsWith("median_")
                )
                        && filename.endsWith(".png");
            });
        }
    }

    // ===========================================
    // READ FILTER SWEEP RESULTS
    // ===========================================

    private static List<Candidate> readSweep(
            Path csv
    ) throws Exception {

        if (!Files.isRegularFile(csv)) {
            throw new IOException(
                    "Missing filter sweep CSV: " + csv
            );
        }

        List<Candidate> results =
                new ArrayList<>();

        for (
                String row :
                Files.readAllLines(
                        csv,
                        StandardCharsets.UTF_8
                )
        ) {

            if (
                    row.isBlank()
                            || row.startsWith("filter,")
            ) {
                continue;
            }

            String[] fields = row.split(",", -1);

            if (fields.length < 4) {   // 7 columns since v4; older 4-column sweeps still accepted
                throw new IOException(
                        "Malformed sweep row: " + row
                );
            }

            String file = fields[0];

            if (
                    !file.matches(
                            "(?:gaussian_k(?:3|5)_s"
                                    + "(?:0\\.70|1\\.20)"
                                    + "|median_k(?:3|5|7)|bilateral_k5)\\.png"
                    )
            ) {

                throw new IOException(
                        "Unknown filter filename: " + file
                );
            }

            results.add(
                    new Candidate(
                            file,
                            Double.parseDouble(fields[1]),
                            Double.parseDouble(fields[2]),
                            fields[3]
                    )
            );
        }

        return results;
    }

    // ===========================================
    // LAST IMAGE ID
    // ===========================================

    private static long lastId(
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
    // PREVENT EXACT DUPLICATE CHILD IMAGES
    // ===========================================

    private static long findSameChild(
            Connection db,
            Path root,
            long parentId,
            Path candidate
    ) throws Exception {

        String sql = """
            SELECT id, file_path
            FROM images
            WHERE parent_id=?
              AND status='restored'
            ORDER BY id DESC
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, parentId);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                while (rs.next()) {

                    Path stored = resolve(
                            root,
                            rs.getString(2)
                    );

                    if (
                            Files.isRegularFile(stored)
                                    && Files.mismatch(
                                    stored,
                                    candidate
                            ) == -1
                    ) {

                        return rs.getLong(1);
                    }
                }
            }
        }

        return 0;
    }

    // ===========================================
    // PREVENT DUPLICATE FILTER LOG ENTRIES
    // ===========================================

    private static boolean hasFilterLog(
            Connection db,
            long imageId,
            String operation,
            String parameters
    ) throws Exception {

        String sql = """
            SELECT 1 FROM filter_log
            WHERE image_id=?
              AND operation=?
              AND parameters=?
            LIMIT 1
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, imageId);
            ps.setString(2, operation);
            ps.setString(3, parameters);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                return rs.next();
            }
        }
    }

    // ===========================================
    // READ HIGHEST SPATIALLY MATCHED DETECTION
    // ===========================================

    private static Detection bestStored(
            Connection db,
            long id,
            String label,
            Detection anchor
    ) throws Exception {

        String sql = label == null
                ? """
                  SELECT label,confidence,x1,y1,x2,y2
                  FROM detections
                  WHERE image_id=?
                  ORDER BY confidence DESC
                  """
                : """
                  SELECT label,confidence,x1,y1,x2,y2
                  FROM detections
                  WHERE image_id=?
                    AND LOWER(label)=LOWER(?)
                  ORDER BY confidence DESC
                  """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);

            if (label != null) {
                ps.setString(2, label);
            }

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                while (rs.next()) {

                    Detection detection = new Detection(
                            rs.getString(1),
                            rs.getDouble(2),
                            rs.getDouble(3),
                            rs.getDouble(4),
                            rs.getDouble(5),
                            rs.getDouble(6)
                    );

                    if (
                            anchor == null
                                    || iou(detection, anchor)
                                    >= MIN_IOU
                    ) {

                        return detection;
                    }
                }
            }
        }

        return null;
    }

    // ===========================================
    // INTERSECTION OVER UNION
    // ===========================================

    private static double iou(
            Detection a,
            Detection b
    ) {

        double width = Math.max(
                0,
                Math.min(a.x2(), b.x2())
                        - Math.max(a.x1(), b.x1())
        );

        double height = Math.max(
                0,
                Math.min(a.y2(), b.y2())
                        - Math.max(a.y1(), b.y1())
        );

        double overlap = width * height;

        double areaA =
                Math.max(0, a.x2() - a.x1())
                        * Math.max(0, a.y2() - a.y1());

        double areaB =
                Math.max(0, b.x2() - b.x1())
                        * Math.max(0, b.y2() - b.y1());

        double union = areaA + areaB - overlap;

        return union <= 0
                ? 0
                : overlap / union;
    }

    // ===========================================
    // SQLITE AUDIT TABLE
    // ===========================================

    static void createAuditTable(
            Connection db
    ) throws Exception {

        try (
                Statement st = db.createStatement()
        ) {

            st.execute("""
                CREATE TABLE IF NOT EXISTS
                adaptive_restoration_runs
                (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,

                    poisoned_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    clean_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    result_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    filter_name TEXT NOT NULL,

                    correct_label TEXT NOT NULL,

                    wrong_label TEXT NOT NULL,

                    correct_confidence REAL NOT NULL,

                    wrong_confidence REAL NOT NULL,

                    verified_recovery INTEGER NOT NULL,

                    sweep_csv TEXT NOT NULL,

                    created_utc TEXT NOT NULL
                )
                """);
        }

        // Backward-compatible migration (v4): attack outcome + dominant region label.
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(adaptive_restoration_runs)")) {
            while (rs.next()) cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
        }
        try (Statement st = db.createStatement()) {
            if (!cols.contains("attack_outcome")) st.execute("ALTER TABLE adaptive_restoration_runs ADD COLUMN attack_outcome TEXT");
            if (!cols.contains("dominant_label")) st.execute("ALTER TABLE adaptive_restoration_runs ADD COLUMN dominant_label TEXT");
            if (!cols.contains("dominant_confidence")) st.execute("ALTER TABLE adaptive_restoration_runs ADD COLUMN dominant_confidence REAL");
            if (!cols.contains("run_id")) st.execute("ALTER TABLE adaptive_restoration_runs ADD COLUMN run_id TEXT");
        }
    }
}
