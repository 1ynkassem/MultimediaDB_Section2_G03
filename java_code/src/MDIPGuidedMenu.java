
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;

/**
 * Interactive reference-guided attack menu for MDIPConsole.
 *
 * Requires a clean source and a verified target reference.
 * Uses the same Scanner as MDIPConsole.
 */
public final class MDIPGuidedMenu {

    private static final double REQUIRED_CONFIDENCE = 0.25;

    private record ImageRecord(
            long id,
            String status,
            String label,
            Path path
    ) {}

    private record Candidate(
            long id,
            String path,
            double confidence
    ) {}

    private MDIPGuidedMenu() {}

    public static void run(Scanner input) throws Exception {

        Path root = projectRoot();
        Path database = root.resolve("java_code/database/mdip.sqlite");

        if (!Files.isRegularFile(database)) {
            throw new IllegalStateException(
                    "SQLite database missing: " + database
            );
        }

        System.out.println(
                "\n=== REFERENCE-GUIDED TARGETED ATTACK ==="
        );

        long sourceId = positiveLong(
                ask(input, "Clean source image ID: ")
        );

        String targetLabel = ask(
                input,
                "Target YOLO class (example: cat): "
        ).toLowerCase(Locale.ROOT);

        if (targetLabel.isBlank()) {
            throw new IllegalArgumentException(
                    "Target label is required."
            );
        }

        List<Candidate> choices = new ArrayList<>();

        try (Connection db = connect(database)) {

            ImageRecord source = getImage(
                    db,
                    root,
                    sourceId
            );

            if (!"clean".equalsIgnoreCase(source.status())) {
                throw new IllegalArgumentException(
                        "Source image must have status=clean."
                );
            }

            if (targetLabel.equalsIgnoreCase(source.label())) {
                throw new IllegalArgumentException(
                        "Target label must differ from source label."
                );
            }

            if (!Files.isRegularFile(source.path())) {
                throw new IllegalStateException(
                        "Clean source image file is missing."
                );
            }

            BufferedImage pixels = ImageIO.read(
                    source.path().toFile()
            );

            if (
                    pixels == null
                            || pixels.getWidth() != 640
                            || pixels.getHeight() != 640
            ) {
                throw new IllegalArgumentException(
                        "Clean source must be an aligned "
                                + "640x640 RGB-readable image."
                );
            }

            double sourceConfidence = matchingClassConfidence(
                    db,
                    sourceId,
                    source.label()
            );

            if (sourceConfidence < REQUIRED_CONFIDENCE) {
                throw new IllegalStateException(
                        "No reliable source "
                                + source.label()
                                + " detection stored. Run "
                                + "MDIPAutoIngest detect "
                                + sourceId
                                + " first."
                );
            }

            System.out.printf(
                    Locale.US,
                    "Source: %s (YOLO confidence %.4f)%n",
                    source.label(),
                    sourceConfidence
            );

            // Find clean reference images where
            // the known label AND YOLO agree.

            String sql = """
                    SELECT
                        i.id,
                        i.file_path,
                        MAX(d.confidence) AS target_conf
                    FROM images i
                    JOIN detections d
                        ON d.image_id = i.id
                    WHERE LOWER(i.status) = 'clean'
                      AND LOWER(i.known_label) = LOWER(?)
                      AND LOWER(d.label) = LOWER(?)
                      AND i.id <> ?
                    GROUP BY i.id, i.file_path
                    HAVING MAX(d.confidence) >= ?
                    ORDER BY target_conf DESC, i.id ASC
                    """;

            try (
                    PreparedStatement ps =
                            db.prepareStatement(sql)
            ) {

                ps.setString(1, targetLabel);
                ps.setString(2, targetLabel);
                ps.setLong(3, sourceId);
                ps.setDouble(4, REQUIRED_CONFIDENCE);

                try (ResultSet rs = ps.executeQuery()) {

                    while (rs.next()) {

                        Candidate candidate = new Candidate(
                                rs.getLong("id"),
                                rs.getString("file_path"),
                                rs.getDouble("target_conf")
                        );

                        Path actualPath = resolve(
                                root,
                                candidate.path()
                        );

                        if (!Files.isRegularFile(actualPath)) {
                            System.out.println(
                                    "Skipping missing image ID "
                                            + candidate.id()
                            );
                            continue;
                        }

                        choices.add(candidate);
                    }
                }
            }
        }

        if (choices.isEmpty()) {

            System.out.println(
                    "No verified clean references for '"
                            + targetLabel + "'."
            );

            System.out.println(
                    "Ingest a genuine target image "
                            + "with MDIPAutoIngest and retry."
            );

            return;
        }

        System.out.println(
                "\nVerified target-reference candidates:"
        );

        for (Candidate candidate : choices) {

            System.out.printf(
                    Locale.US,
                    "ID %d | %s confidence %.4f | %s%n",
                    candidate.id(),
                    targetLabel,
                    candidate.confidence(),
                    candidate.path()
            );
        }

        long referenceId = positiveLong(
                ask(input, "Choose target reference image ID: ")
        );

        if (
                choices.stream().noneMatch(
                        candidate -> candidate.id() == referenceId
                )
        ) {
            throw new IllegalArgumentException(
                    "Chosen ID was not among verified references."
            );
        }

        String epsilonText = ask(
                input,
                "Epsilon in RGB levels [1-8, default 8]: "
        );

        int epsilon = epsilonText.isEmpty()
                ? 8
                : Integer.parseInt(epsilonText);

        String stepsText = ask(
                input,
                "Iterations [1-100, default 10]: "
        );

        int steps = stepsText.isEmpty()
                ? 10
                : Integer.parseInt(stepsText);

        if (
                epsilon < 1 || epsilon > 8
                        || steps < 1 || steps > 100
        ) {
            throw new IllegalArgumentException(
                    "Invalid epsilon or iteration count."
            );
        }

        String confirm = ask(
                input,
                "Run local attack on source "
                        + sourceId
                        + " guided by reference "
                        + referenceId
                        + "? (yes/no): "
        );

        if (!confirm.equalsIgnoreCase("yes")) {

            System.out.println(
                    "Attack cancelled; database unchanged."
            );

            return;
        }

        long before;

        try (Connection db = connect(database)) {
            before = highestImageId(db);
        }

        // Reuse existing working attack implementation.

        MDIPGuidedAttack.main(
                new String[]{
                        "run",
                        Long.toString(sourceId),
                        targetLabel,
                        Long.toString(referenceId),
                        Integer.toString(epsilon),
                        Integer.toString(steps)
                }
        );

        long after;

        try (Connection db = connect(database)) {
            after = highestImageId(db);
        }

        if (after <= before) {
            System.out.println(
                    "No new image record created. "
                            + "Inspect the attack output."
            );
            return;
        }

        System.out.println(
                "New poisoned image ID: " + after
        );

        if (
                ask(
                        input,
                        "Diagnose this new image now? (yes/no): "
                ).equalsIgnoreCase("yes")
        ) {

            MDIPDiagnosis.main(
                    new String[]{
                            "diagnose",
                            Long.toString(after)
                    }
            );
        }
    }

    private static String ask(
            Scanner input,
            String message
    ) {

        System.out.print(message);

        if (!input.hasNextLine()) {
            throw new IllegalStateException(
                    "Interactive terminal input unavailable."
            );
        }

        return input.nextLine().trim();
    }

    private static long positiveLong(String text) {

        long value = Long.parseLong(text);

        if (value <= 0) {
            throw new IllegalArgumentException(
                    "Image IDs must be positive."
            );
        }

        return value;
    }

    private static Path projectRoot() {

        for (
                Path dir = Path.of("")
                        .toAbsolutePath()
                        .normalize();

                dir != null;

                dir = dir.getParent()
        ) {

            if (Files.isRegularFile(
                    dir.resolve("java_code/pom.xml")
            )) {
                return dir;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    private static Path resolve(
            Path root,
            String pathText
    ) {

        Path path = Path.of(pathText);

        return (
                path.isAbsolute()
                        ? path
                        : root.resolve(path)
        ).toAbsolutePath().normalize();
    }

    private static Connection connect(
            Path dbFile
    ) throws Exception {

        Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + dbFile
        );

        try (
                Statement statement =
                        db.createStatement()
        ) {

            statement.execute(
                    "PRAGMA foreign_keys=ON"
            );
        }

        return db;
    }

    private static ImageRecord getImage(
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
                            "Image ID not found: " + id
                    );
                }

                return new ImageRecord(
                        id,
                        rs.getString(1),
                        rs.getString(2),
                        resolve(root, rs.getString(3))
                );
            }
        }
    }

    private static double matchingClassConfidence(
            Connection db,
            long id,
            String label
    ) throws Exception {

        String sql = """
                SELECT MAX(confidence)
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

                if (!rs.next()) {
                    return 0.0;
                }

                double value = rs.getDouble(1);

                return rs.wasNull() ? 0.0 : value;
            }
        }
    }

    private static long highestImageId(
            Connection db
    ) throws Exception {

        try (
                Statement statement =
                        db.createStatement();

                ResultSet rs = statement.executeQuery(
                        "SELECT COALESCE(MAX(id),0) FROM images"
                )
        ) {

            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}
