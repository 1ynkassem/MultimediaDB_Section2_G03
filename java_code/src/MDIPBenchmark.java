
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MDIP Java Evaluation and Data Quality Audit
 *
 * Commands:
 *
 * audit
 *     Reviews clean-image labels and duplicate files.
 *
 * run <cases.csv>
 *     Executes diagnosis for every listed image,
 *     then generates a benchmark report.
 *
 * report <cases.csv>
 *     Generates a report from existing diagnoses.
 *     Does not rerun YOLO.
 *
 * IMPORTANT:
 * Ground truth is manually supplied.
 * It must not be inferred from YOLO predictions.
 */
public final class MDIPBenchmark {

    private record TestCase(
            long id,
            String truth
    ) {}

    private record ImageRecord(
            long id,
            Long parent,
            String status,
            String label,
            Path path
    ) {}

    private record Diagnosis(
            String verdict,
            Double similarity,
            String reason
    ) {}

    private record Prediction(
            String label,
            double confidence
    ) {}

    private MDIPBenchmark() {}

    public static void main(String[] args)
            throws Exception {

        if (args.length == 0) {
            help();
            return;
        }

        String command = args[0]
                .toLowerCase(Locale.ROOT);

        Path root = projectRoot();

        Path database = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        if (!Files.isRegularFile(database)) {
            throw new IllegalStateException(
                    "Missing SQLite database: " + database
            );
        }

        if (command.equals("audit") && args.length == 1) {

            try (Connection db = connect(database)) {
                audit(db, root);
            }

            return;
        }

        if (
                !(command.equals("run")
                        || command.equals("report"))
                        || args.length != 2
        ) {
            help();
            return;
        }

        Path input = resolve(root, args[1]);

        List<TestCase> cases = readCases(input);

        if (cases.isEmpty()) {
            throw new IllegalArgumentException(
                    "No cases in: " + input
            );
        }

        // Ground truth is never passed into
        // MDIPDiagnosis as an input signal.

        if (command.equals("run")) {

            for (TestCase test : cases) {

                System.out.println(
                        "\n=== DIAGNOSING IMAGE "
                                + test.id() + " ==="
                );

                MDIPDiagnosis.main(
                        new String[]{
                                "diagnose",
                                Long.toString(test.id())
                        }
                );
            }
        }

        Path outputFolder = root.resolve(
                "java_code/results/benchmark"
        );

        Files.createDirectories(outputFolder);

        report(
                database,
                root,
                cases,
                outputFolder.resolve(
                        "evaluation_summary.csv"
                )
        );
    }

    private static void help() {

        System.out.println(
                "MDIPBenchmark commands:"
        );

        System.out.println(
                "  audit"
        );

        System.out.println(
                "  run data/evaluation_cases.csv"
        );

        System.out.println(
                "  report data/evaluation_cases.csv"
        );
    }

    private static Path projectRoot() {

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

        Connection connection =
                DriverManager.getConnection(
                        "jdbc:sqlite:" + database
                );

        try (
                var statement =
                        connection.createStatement()
        ) {
            statement.execute(
                    "PRAGMA foreign_keys=ON"
            );
        }

        return connection;
    }

    // ==========================================
    // LOAD MANUALLY VERIFIED TEST CASES
    // ==========================================

    private static List<TestCase> readCases(
            Path csv
    ) throws Exception {

        if (!Files.isRegularFile(csv)) {
            throw new IllegalArgumentException(
                    "Missing case list: " + csv
            );
        }

        List<TestCase> cases =
                new ArrayList<>();

        Set<Long> ids =
                new HashSet<>();

        int lineNumber = 0;

        for (
                String raw :
                Files.readAllLines(
                        csv,
                        StandardCharsets.UTF_8
                )
        ) {

            lineNumber++;

            String line = raw
                    .replace("\uFEFF", "")
                    .trim();

            if (
                    line.isEmpty()
                            || line.startsWith("#")
                            || line.toLowerCase(Locale.ROOT)
                            .startsWith("image_id,")
            ) {
                continue;
            }

            String[] columns =
                    line.split(",", -1);

            if (columns.length != 2) {
                throw new IllegalArgumentException(
                        "Expected two columns at line "
                                + lineNumber
                );
            }

            long id = Long.parseLong(
                    columns[0].trim()
            );

            String truth = columns[1]
                    .trim()
                    .toUpperCase(Locale.ROOT);

            if (
                    id <= 0
                            || !List.of(
                            "CLEAN",
                            "POISONED",
                            "RESTORED"
                    ).contains(truth)
            ) {
                throw new IllegalArgumentException(
                        "Invalid case at line "
                                + lineNumber
                );
            }

            if (!ids.add(id)) {
                throw new IllegalArgumentException(
                        "Repeated image ID: " + id
                );
            }

            cases.add(
                    new TestCase(id, truth)
            );
        }

        return cases;
    }

    // ==========================================
    // DATABASE IMAGE LOOKUP
    // ==========================================

    private static ImageRecord image(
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

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Image not found: " + id
                    );
                }

                long parent = rs.getLong(1);

                Long parentId = rs.wasNull()
                        ? null
                        : parent;

                return new ImageRecord(
                        id,
                        parentId,
                        rs.getString(2),
                        rs.getString(3),
                        resolve(
                                root,
                                rs.getString(4)
                        )
                );
            }
        }
    }

    // ==========================================
    // FIND ORIGINAL SOURCE IMAGE
    // ==========================================

    private static long rootId(
            Connection db,
            Path root,
            long imageId
    ) throws Exception {

        Set<Long> visited =
                new HashSet<>();

        long current = imageId;

        while (true) {

            if (!visited.add(current)) {
                throw new IllegalStateException(
                        "Cyclic image lineage at "
                                + current
                );
            }

            ImageRecord record = image(
                    db,
                    root,
                    current
            );

            if (record.parent() == null) {
                return current;
            }

            current = record.parent();
        }
    }

    // ==========================================
    // GET LAST DIAGNOSIS
    // ==========================================

    private static Diagnosis latestDiagnosis(
            Connection db,
            long imageId
    ) throws Exception {

        String sql = """
            SELECT
                verdict,
                cbir_similarity,
                reason
            FROM diagnoses
            WHERE image_id=?
            ORDER BY id DESC
            LIMIT 1
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, imageId);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    return new Diagnosis(
                            "NOT_TESTED",
                            null,
                            "No diagnosis recorded"
                    );
                }

                double value = rs.getDouble(2);

                Double similarity = rs.wasNull()
                        ? null
                        : value;

                return new Diagnosis(
                        rs.getString(1),
                        similarity,
                        rs.getString(3)
                );
            }

        } catch (java.sql.SQLException ex) {

            if (
                    ex.getMessage() != null
                            && ex.getMessage()
                            .toLowerCase(Locale.ROOT)
                            .contains("no such table")
            ) {
                return new Diagnosis(
                        "NOT_TESTED",
                        null,
                        "Diagnosis table missing"
                );
            }

            throw ex;
        }
    }

    // ==========================================
    // READ TOP DETECTION
    // ==========================================

    private static Prediction topDetection(
            Connection db,
            long id
    ) throws Exception {

        String sql = """
            SELECT label, confidence
            FROM detections
            WHERE image_id=?
            ORDER BY confidence DESC
            LIMIT 1
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    return null;
                }

                return new Prediction(
                        rs.getString(1),
                        rs.getDouble(2)
                );
            }
        }
    }

    // ==========================================
    // ESCAPE CSV VALUES
    // ==========================================

    private static String quote(
            String value
    ) {

        if (value == null) {
            value = "";
        }

        return "\""
                + value.replace("\"", "\"\"")
                .replace("\r", " ")
                .replace("\n", " ")
                + "\"";
    }

    // ==========================================
    // GENERATE BENCHMARK AND METRICS
    // ==========================================

    private static void report(
            Path database,
            Path root,
            List<TestCase> cases,
            Path output
    ) throws Exception {

        List<String> lines =
                new ArrayList<>();

        lines.add(
                "image_id,manual_truth,stored_status,"
                        + "source_root_id,verdict,cbir_similarity,"
                        + "top_yolo_label,top_yolo_confidence,reason"
        );

        int tp = 0;
        int fp = 0;
        int tn = 0;
        int fn = 0;

        int abstain = 0;
        int restored = 0;
        int positive = 0;
        int negative = 0;

        Set<Long> positiveRoots =
                new HashSet<>();

        Set<Long> negativeRoots =
                new HashSet<>();

        try (
                Connection db = connect(database)
        ) {

            for (TestCase test : cases) {

                ImageRecord record = image(
                        db,
                        root,
                        test.id()
                );

                long sourceRoot = rootId(
                        db,
                        root,
                        test.id()
                );

                Diagnosis diagnosis = latestDiagnosis(
                        db,
                        test.id()
                );

                Prediction prediction = topDetection(
                        db,
                        test.id()
                );

                String verdict = diagnosis.verdict()
                        .toUpperCase(Locale.ROOT);

                if (
                        !record.status()
                                .equalsIgnoreCase(
                                        test.truth()
                                )
                ) {
                    System.out.printf(
                            "REVIEW: image %d, manual truth "
                                    + "%s, database status %s%n",
                            test.id(),
                            test.truth(),
                            record.status()
                    );
                }

                // Restored images are analyzed separately.
                // They are not independent clean samples.

                if (test.truth().equals("RESTORED")) {

                    restored++;

                } else {

                    if (
                            test.truth().equals("POISONED")
                    ) {

                        positive++;
                        positiveRoots.add(sourceRoot);

                    } else {

                        negative++;
                        negativeRoots.add(sourceRoot);
                    }

                    if (verdict.equals("FLAGGED")) {

                        if (test.truth().equals("POISONED")) {
                            tp++;
                        } else {
                            fp++;
                        }

                    } else if (
                            verdict.equals("NOT_FLAGGED")
                    ) {

                        if (test.truth().equals("POISONED")) {
                            fn++;
                        } else {
                            tn++;
                        }

                    } else {

                        // REVIEW, INCONCLUSIVE and
                        // NOT_TESTED are not assumed negative.
                        abstain++;
                    }
                }

                String similarity =
                        diagnosis.similarity() == null
                                ? ""
                                : String.format(
                                Locale.US,
                                "%.6f",
                                diagnosis.similarity()
                        );

                String topLabel = prediction == null
                        ? ""
                        : prediction.label();

                String topConfidence = prediction == null
                        ? ""
                        : String.format(
                        Locale.US,
                        "%.6f",
                        prediction.confidence()
                );

                lines.add(
                        test.id()
                                + "," + quote(test.truth())
                                + "," + quote(record.status())
                                + "," + sourceRoot
                                + "," + quote(verdict)
                                + "," + similarity
                                + "," + quote(topLabel)
                                + "," + topConfidence
                                + "," + quote(diagnosis.reason())
                );

                System.out.printf(
                        Locale.US,
                        "Image %-3d %-9s source=%-3d "
                                + "verdict=%-14s topYOLO=%s%n",
                        test.id(),
                        test.truth(),
                        sourceRoot,
                        verdict,
                        prediction == null
                                ? "none"
                                : prediction.label()
                );
            }
        }

        Files.write(
                output,
                lines,
                StandardCharsets.UTF_8
        );

        int classified = tp + fp + tn + fn;

        System.out.println(
                "\n=== MDIP EVALUATION SUMMARY ==="
        );

        System.out.printf(
                "Poisoned records: %d "
                        + "(%d independent source roots)%n",
                positive,
                positiveRoots.size()
        );

        System.out.printf(
                "Clean records: %d "
                        + "(%d independent source roots)%n",
                negative,
                negativeRoots.size()
        );

        System.out.println(
                "Restored records excluded from "
                        + "binary accuracy: " + restored
        );

        System.out.printf(
                "TP=%d FP=%d TN=%d FN=%d%n",
                tp, fp, tn, fn
        );

        System.out.println(
                "Inconclusive / untested: " + abstain
        );

        if (positive + negative > 0) {

            System.out.printf(
                    Locale.US,
                    "Decision coverage: %.1f%%%n",
                    100.0 * classified
                            / (positive + negative)
            );
        }

        if (classified > 0) {

            System.out.printf(
                    Locale.US,
                    "Accuracy among classified cases: %.1f%%%n",
                    100.0 * (tp + tn) / classified
            );
        }

        if (tp + fn > 0) {

            System.out.printf(
                    Locale.US,
                    "Recall among classified positives: %.1f%%%n",
                    100.0 * tp / (tp + fn)
            );
        }

        if (tn + fp > 0) {

            System.out.printf(
                    Locale.US,
                    "Specificity among classified negatives: %.1f%%%n",
                    100.0 * tn / (tn + fp)
            );
        }

        if (
                positiveRoots.size() < 3
                        || negativeRoots.size() < 3
        ) {

            System.out.println(
                    "WARNING: Too few independent "
                            + "source-image groups to support "
                            + "generalization claims."
            );
        }

        System.out.println(
                "Manual truth is an evaluation annotation, "
                        + "not a YOLO prediction."
        );

        System.out.println(
                "CSV report: " + output
        );
    }

    // ==========================================
    // DATA QUALITY AUDIT
    // ==========================================

    private static void audit(
            Connection db,
            Path root
    ) throws Exception {

        System.out.println(
                "=== MDIP DATA QUALITY AUDIT ==="
        );

        int checked = 0;
        int reviews = 0;

        Map<String, List<Long>> hashes =
                new HashMap<>();

        String sql = """
            SELECT
                id, status, known_label, file_path
            FROM images
            ORDER BY id
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql);

                ResultSet rs = ps.executeQuery()
        ) {

            while (rs.next()) {

                long id = rs.getLong(1);

                String status = rs.getString(2);
                String knownLabel = rs.getString(3);

                Path path = resolve(
                        root,
                        rs.getString(4)
                );

                if (Files.isRegularFile(path)) {

                    byte[] bytes =
                            Files.readAllBytes(path);

                    byte[] digest = MessageDigest
                            .getInstance("SHA-256")
                            .digest(bytes);

                    StringBuilder hex =
                            new StringBuilder();

                    for (byte b : digest) {

                        hex.append(
                                String.format(
                                        "%02x",
                                        b & 0xff
                                )
                        );
                    }

                    hashes.computeIfAbsent(
                            hex.toString(),
                            key -> new ArrayList<>()
                    ).add(id);

                } else {

                    System.out.println(
                            "MISSING FILE: image "
                                    + id + " -> " + path
                    );
                }

                if (!"clean".equalsIgnoreCase(status)) {
                    continue;
                }

                checked++;

                Prediction prediction =
                        topDetection(db, id);

                if (prediction == null) {

                    System.out.println(
                            "REVIEW image " + id
                                    + ": no stored YOLO detections"
                    );

                    reviews++;

                } else if (
                        prediction.confidence() >= 0.25
                                &&
                                !prediction.label().equalsIgnoreCase(
                                        knownLabel
                                )
                ) {

                    System.out.printf(
                            Locale.US,
                            "REVIEW image %d: known label '%s' "
                                    + "but top YOLO '%s' (%.4f). "
                                    + "Inspect visually.%n",
                            id,
                            knownLabel,
                            prediction.label(),
                            prediction.confidence()
                    );

                    reviews++;
                }
            }
        }

        System.out.printf(
                "Clean images checked: %d%n",
                checked
        );

        System.out.printf(
                "Records requiring manual review: %d%n",
                reviews
        );

        System.out.println(
                "Exact duplicate stored files:"
        );

        boolean duplicates = false;

        for (
                List<Long> ids :
                hashes.values()
        ) {

            if (ids.size() > 1) {

                duplicates = true;

                System.out.println(
                        "IDs: " + ids
                );
            }
        }

        if (!duplicates) {

            System.out.println(
                    "No exact SHA-256 duplicates found."
            );
        }

        System.out.println(
                "Note: visually similar images can "
                        + "have different file hashes."
        );

        System.out.println(
                "Do not automatically change known labels "
                        + "based only on YOLO predictions."
        );
    }
}
