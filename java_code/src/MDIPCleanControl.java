
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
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
import java.util.List;
import java.util.Locale;

/**
 * MDIP - Paired Clean Control Evaluation
 *
 * Creates a very slightly modified, genuinely benign
 * version of an existing verified clean photograph.
 *
 * No gradient-based attack is used.
 * No target class is requested.
 * Maximum per-channel change: 1 out of 255.
 *
 * The resulting control is evaluated using the
 * existing MDIPDiagnosis algorithm.
 *
 * Commands:
 *   run <trustedCleanImageId>
 *   report
 *
 * This is a paired test, not an independent
 * held-out evaluation.
 */
public final class MDIPCleanControl {

    private static final String TRANSFORM =
            "benign_red_channel_1_on_every_17th_pixel";

    private record Source(
            long id,
            String label,
            Path file
    ) {}

    private record Result(
            long sourceId,
            long controlId,
            String verdict,
            Long referenceId,
            Double cbir,
            String inputLabel,
            String note
    ) {}

    private MDIPCleanControl() {}

    // ============================================
    // MAIN
    // ============================================

    public static void main(String[] args)
            throws Exception {

        if (args.length < 1 || args.length > 2) {
            help();
            return;
        }

        Path root = findRoot();
        Path database = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        if (!Files.isRegularFile(database)) {
            throw new IOException(
                    "Missing data/mdip.sqlite"
            );
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {

            case "run" -> {

                if (args.length != 2) {
                    help();
                    return;
                }

                long id = Long.parseLong(args[1]);

                if (id <= 0) {
                    throw new IllegalArgumentException(
                            "Image ID must be positive."
                    );
                }

                run(root, database, id);
            }

            case "report" -> {

                if (args.length != 1) {
                    help();
                    return;
                }

                report(root, database);
            }

            default -> help();
        }
    }

    private static void help() {

        System.out.println(
                "MDIPCleanControl run <trustedCleanImageId>"
        );

        System.out.println(
                "MDIPCleanControl report"
        );
    }

    // ============================================
    // PROJECT AND DATABASE
    // ============================================

    private static Path findRoot() {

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

    private static Connection connect(
            Path database
    ) throws Exception {

        Connection db =
                DriverManager.getConnection(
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

    static void createTable(
            Connection db
    ) throws Exception {

        try (
                Statement st = db.createStatement()
        ) {

            st.execute("""
                CREATE TABLE IF NOT EXISTS clean_control_pairs (
                    source_image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    control_image_id INTEGER NOT NULL UNIQUE
                        REFERENCES images(id),

                    transform TEXT NOT NULL,

                    changed_pixels INTEGER NOT NULL,

                    maximum_channel_change INTEGER NOT NULL,

                    created_utc TEXT NOT NULL,

                    PRIMARY KEY (source_image_id, transform)
                )
                """);
        }
    }

    private static Path resolve(
            Path root,
            String filename
    ) {

        Path p = Path.of(filename);

        return (
                p.isAbsolute()
                        ? p
                        : root.resolve(p)
        ).toAbsolutePath().normalize();
    }

    // ============================================
    // LOAD AND VERIFY CLEAN SOURCE
    // ============================================

    private static Source source(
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

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {

                    throw new IllegalArgumentException(
                            "Image not found: " + id
                    );
                }

                if (
                        !"clean".equalsIgnoreCase(
                                rs.getString("status")
                        )
                ) {

                    throw new IllegalArgumentException(
                            "Source must be a CLEAN image."
                    );
                }

                String label =
                        rs.getString("known_label");

                if (
                        label == null
                                || label.isBlank()
                ) {

                    throw new IllegalArgumentException(
                            "Source has no verified label."
                    );
                }

                Path file = resolve(
                        root,
                        rs.getString("file_path")
                );

                if (!Files.isRegularFile(file)) {

                    throw new IOException(
                            "Missing image: " + file
                    );
                }

                return new Source(
                        id,
                        label,
                        file
                );
            }
        }
    }

    private static void requireMatchingYolo(
            Connection db,
            Source src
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

            ps.setLong(1, src.id());

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {

                    throw new IllegalStateException(
                            "No YOLO detection for image "
                                    + src.id()
                    );
                }

                String top = rs.getString(1);
                double confidence = rs.getDouble(2);

                if (
                        !src.label().equalsIgnoreCase(top)
                                || confidence < 0.25
                ) {

                    throw new IllegalStateException(
                            "Source label needs verification. "
                                    + "Known=" + src.label()
                                    + ", YOLO=" + top
                                    + ", confidence=" + confidence
                    );
                }
            }
        }
    }

    // ============================================
    // AVOID GENERATING DUPLICATE CONTROLS
    // ============================================

    private static long existingControl(
            Connection db,
            long sourceId
    ) throws Exception {

        String sql = """
            SELECT control_image_id
            FROM clean_control_pairs
            WHERE source_image_id=?
              AND transform=?
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, sourceId);
            ps.setString(2, TRANSFORM);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                return rs.next()
                        ? rs.getLong(1)
                        : 0;
            }
        }
    }

    private static long newestImageId(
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

    // ============================================
    // GENERATE BENIGN TEST IMAGE IN JAVA
    // ============================================

    private static long makeBenignCopy(
            Source src,
            Path output
    ) throws Exception {

        BufferedImage input =
                ImageIO.read(src.file().toFile());

        if (input == null) {

            throw new IOException(
                    "Unable to read " + src.file()
            );
        }

        int width = input.getWidth();
        int height = input.getHeight();

        BufferedImage converted =
                new BufferedImage(
                        width,
                        height,
                        BufferedImage.TYPE_INT_RGB
                );

        long changed = 0;

        for (int y = 0; y < height; y++) {

            for (int x = 0; x < width; x++) {

                int rgb = input.getRGB(x, y);

                int r = (rgb >>> 16) & 255;
                int g = (rgb >>> 8) & 255;
                int b = rgb & 255;

                // Fixed benign transform:
                // one red-channel intensity level
                // on approximately every 17th pixel.
                //
                // No model gradient.
                // No target-label optimization.

                if (
                        (x + y * (long) width) % 17 == 0
                ) {

                    r = r < 255
                            ? r + 1
                            : r - 1;

                    changed++;
                }

                converted.setRGB(
                        x,
                        y,
                        (r << 16) | (g << 8) | b
                );
            }
        }

        Files.createDirectories(
                output.getParent()
        );

        if (
                !ImageIO.write(
                        converted,
                        "png",
                        output.toFile()
                )
        ) {

            throw new IOException(
                    "Unable to save PNG: " + output
            );
        }

        return changed;
    }

    // ============================================
    // RUN ONE PAIRED CLEAN TEST
    // ============================================

    private static void run(
            Path root,
            Path database,
            long sourceId
    ) throws Exception {

        Source clean;
        long controlId;

        try (
                Connection db = connect(database)
        ) {

            createTable(db);

            clean = source(
                    db,
                    root,
                    sourceId
            );

            requireMatchingYolo(
                    db,
                    clean
            );

            controlId = existingControl(
                    db,
                    sourceId
            );
        }

        if (controlId == 0) {

            Path output = root.resolve(
                    "java_code/database/clean_controls/control_from_"
                            + sourceId
                            + ".png"
            );

            long changedPixels =
                    makeBenignCopy(
                            clean,
                            output
                    );

            long before;

            try (
                    Connection db = connect(database)
            ) {

                before = newestImageId(db);
            }

            System.out.println(
                    "Generated benign control: " + output
            );

            System.out.println(
                    "Pixels modified by one intensity level: "
                            + changedPixels
            );

            // Existing Java ingestion performs:
            // descriptor extraction, SQLite storage,
            // and YOLO inference.

            MDIPAutoIngest.main(
                    new String[]{
                            "ingest",
                            output.toString(),
                            "clean",
                            clean.label()
                    }
            );

            try (
                    Connection db = connect(database)
            ) {

                controlId = newestImageId(db);

                if (controlId <= before) {

                    throw new IllegalStateException(
                            "Control image was not ingested."
                    );
                }

                createTable(db);

                String sql = """
                    INSERT INTO clean_control_pairs
                    (
                        source_image_id,
                        control_image_id,
                        transform,
                        changed_pixels,
                        maximum_channel_change,
                        created_utc
                    )
                    VALUES (?, ?, ?, ?, ?, ?)
                    """;

                try (
                        PreparedStatement ps =
                                db.prepareStatement(sql)
                ) {

                    ps.setLong(1, sourceId);
                    ps.setLong(2, controlId);
                    ps.setString(3, TRANSFORM);
                    ps.setLong(4, changedPixels);
                    ps.setInt(5, 1);
                    ps.setString(
                            6,
                            Instant.now().toString()
                    );

                    ps.executeUpdate();
                }
            }

        } else {

            System.out.println(
                    "Reusing existing clean control ID "
                            + controlId
            );
        }

        // Keep the actual diagnosis unchanged.
        // The known clean status is ground truth,
        // not a shortcut for determining a verdict.

        System.out.println(
                "Diagnosing benign image "
                        + controlId
                        + "..."
        );

        MDIPDiagnosis.main(
                new String[]{
                        "diagnose",
                        Long.toString(controlId)
                }
        );

        try (
                Connection db = connect(database)
        ) {

            Result result = latestResult(
                    db,
                    sourceId,
                    controlId
            );

            System.out.println(
                    "\n=== PAIRED CLEAN CONTROL ==="
            );

            System.out.println(
                    "Original source ID: " + sourceId
            );

            System.out.println(
                    "Benign control ID: " + controlId
            );

            System.out.println(
                    "Matched reference ID: "
                            + result.referenceId()
            );

            System.out.println(
                    "Diagnosis verdict: "
                            + result.verdict()
            );

            System.out.println(
                    "Paired test outcome: "
                            + result.note()
            );

            System.out.println(
                    "NOTE: This control is not an "
                            + "independent photograph."
            );
        }
    }

    // ============================================
    // READ LATEST DIAGNOSIS
    // ============================================

    private static Result latestResult(
            Connection db,
            long sourceId,
            long controlId
    ) throws Exception {

        String sql = """
            SELECT
                reference_image_id,
                verdict,
                cbir_similarity,
                input_label
            FROM diagnoses
            WHERE image_id=?
            ORDER BY id DESC
            LIMIT 1
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, controlId);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {

                    return new Result(
                            sourceId,
                            controlId,
                            "NOT_TESTED",
                            null,
                            null,
                            null,
                            "NOT_TESTED"
                    );
                }

                long ref = rs.getLong(1);

                Long referenceId = rs.wasNull()
                        ? null
                        : ref;

                String verdict = rs.getString(2);

                double sim = rs.getDouble(3);

                Double cbir = rs.wasNull()
                        ? null
                        : sim;

                String inputLabel = rs.getString(4);

                String outcome;

                if (
                        referenceId == null
                                || referenceId != sourceId
                ) {

                    outcome =
                            "REFERENCE_MISMATCH_OR_MISSING";

                } else if (
                        "NOT_FLAGGED".equals(verdict)
                ) {

                    outcome = "TRUE_NEGATIVE_PAIRED";

                } else if (
                        "FLAGGED".equals(verdict)
                ) {

                    outcome = "FALSE_POSITIVE_PAIRED";

                } else {

                    outcome = "ABSTAIN_PAIRED";
                }

                return new Result(
                        sourceId,
                        controlId,
                        verdict,
                        referenceId,
                        cbir,
                        inputLabel,
                        outcome
                );
            }
        }
    }

    // ============================================
    // GENERATE SEPARATE CLEAN-CONTROL REPORT
    // ============================================

    private static void report(
            Path root,
            Path database
    ) throws Exception {

        List<Result> results =
                new ArrayList<>();

        try (
                Connection db = connect(database)
        ) {

            createTable(db);

            String sql = """
                SELECT
                    source_image_id,
                    control_image_id
                FROM clean_control_pairs
                ORDER BY source_image_id
                """;

            try (
                    Statement st = db.createStatement();

                    ResultSet rs = st.executeQuery(sql)
            ) {

                while (rs.next()) {

                    results.add(
                            latestResult(
                                    db,
                                    rs.getLong(1),
                                    rs.getLong(2)
                            )
                    );
                }
            }
        }

        Path output = root.resolve(
                "java_code/results/benchmark/"
                        + "paired_clean_controls.csv"
        );

        Files.createDirectories(
                output.getParent()
        );

        List<String> csv =
                new ArrayList<>();

        csv.add(
                "source_id,control_id,"
                        + "matched_reference_id,verdict,"
                        + "cbir_similarity,paired_outcome"
        );

        int trueNegatives = 0;
        int falsePositives = 0;
        int abstentions = 0;
        int mismatches = 0;

        for (Result r : results) {

            switch (r.note()) {

                case "TRUE_NEGATIVE_PAIRED" ->
                        trueNegatives++;

                case "FALSE_POSITIVE_PAIRED" ->
                        falsePositives++;

                case "REFERENCE_MISMATCH_OR_MISSING" ->
                        mismatches++;

                default -> abstentions++;
            }

            csv.add(
                    r.sourceId()
                            + ","
                            + r.controlId()
                            + ","
                            + (
                            r.referenceId() == null
                                    ? ""
                                    : r.referenceId()
                    )
                            + ","
                            + r.verdict()
                            + ","
                            + (
                            r.cbir() == null
                                    ? ""
                                    : String.format(
                                    Locale.US,
                                    "%.6f",
                                    r.cbir()
                            )
                    )
                            + ","
                            + r.note()
            );

            System.out.printf(
                    "source=%d control=%d reference=%s "
                            + "verdict=%s outcome=%s%n",
                    r.sourceId(),
                    r.controlId(),
                    r.referenceId(),
                    r.verdict(),
                    r.note()
            );
        }

        Files.write(
                output,
                csv,
                StandardCharsets.UTF_8
        );

        System.out.println(
                "\n=== PAIRED CLEAN CONTROL SUMMARY ==="
        );

        System.out.println(
                "Paired true negatives: "
                        + trueNegatives
        );

        System.out.println(
                "Paired false positives: "
                        + falsePositives
        );

        System.out.println(
                "Abstentions: "
                        + abstentions
        );

        System.out.println(
                "Reference mismatch/missing: "
                        + mismatches
        );

        System.out.println(
                "CSV: " + output
        );

        System.out.println(
                "LIMITATION: These benign controls "
                        + "share image content with their "
                        + "trusted source photographs."
        );

        System.out.println(
                "Do not count them as new independent "
                        + "images or merge them into the "
                        + "main benchmark."
        );
    }
}
