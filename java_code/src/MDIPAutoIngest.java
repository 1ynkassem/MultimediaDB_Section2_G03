
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * MDIP — Automatic Image Ingestion and YOLO Detection
 *
 * Java responsibilities:
 * 1. Add new images using the existing MDIPDatabase class.
 * 2. Retrieve stored image paths from SQLite.
 * 3. Launch the existing Python YOLO bridge.
 * 4. Read YOLO bounding boxes and confidence scores.
 * 5. Store detection results in SQLite.
 * 6. Preserve an audit history of detector executions.
 *
 * Python is used only for pretrained YOLO inference.
 *
 * Commands:
 *
 * detect <imageId> [model.pt]
 *
 * ingest <imagePath> clean <knownLabel>
 *
 * ingest <imagePath> poisoned <knownLabel> <parentId>
 *
 * ingest <imagePath> restored <knownLabel> <parentId>
 *
 * Important:
 * knownLabel is supplied by the user.
 * It is not automatically replaced with YOLO's prediction.
 */
public final class MDIPAutoIngest {

    private static final String TSV_HEADER =
            "key\tlabel\tconfidence\tx1\ty1\tx2\ty2";

    private static final int IMAGE_SIZE = 640;

    private static final double CONFIDENCE_FLOOR = 0.01;

    private record Detection(
            String label,
            double confidence,
            double x1,
            double y1,
            double x2,
            double y2
    ) {}

    private MDIPAutoIngest() {
    }

    // =====================================================
    // MAIN
    // =====================================================

    public static void main(String[] args) throws Exception {

        if (args.length == 0) {
            usage();
            return;
        }

        Path root = findRoot();

        Path database = root.resolve("java_code/database/mdip.sqlite");

        if (!Files.isRegularFile(database)) {

            throw new IOException(
                    "Database missing: " + database
                            + "\nRun MDIPDatabase init first."
            );
        }

        String command = args[0].toLowerCase(Locale.ROOT);

        switch (command) {

            case "detect" -> {

                if (args.length != 2 && args.length != 3) {
                    usage();
                    return;
                }

                long imageId = Long.parseLong(args[1]);

                Path model = args.length == 3
                        ? resolve(root, args[2])
                        : findModel(root);

                detectExisting(
                        root,
                        database,
                        imageId,
                        model
                );
                indexNewImage(imageId);
            }

            case "ingest" -> {

                if (args.length != 4 && args.length != 5) {
                    usage();
                    return;
                }

                Path input = resolve(root, args[1]);

                if (!Files.isRegularFile(input)) {

                    throw new IOException(
                            "Input image missing: " + input
                    );
                }

                String status = args[2]
                        .toLowerCase(Locale.ROOT);

                if (!List.of(
                        "clean",
                        "poisoned",
                        "restored"
                ).contains(status)) {

                    throw new IllegalArgumentException(
                            "Status must be clean, poisoned "
                                    + "or restored."
                    );
                }

                String knownLabel = args[3].trim();

                if (
                        knownLabel.isBlank()
                                || knownLabel.contains("\t")
                                || knownLabel.contains("\n")
                ) {

                    throw new IllegalArgumentException(
                            "Provide a valid known object label."
                    );
                }

                boolean needsParent =
                        !status.equals("clean");

                if (needsParent != (args.length == 5)) {

                    throw new IllegalArgumentException(
                            "Clean images require no parent ID. "
                                    + "Poisoned and restored images "
                                    + "require a parent ID."
                    );
                }

                if (args.length == 5) {

                    long parentId = Long.parseLong(args[4]);

                    if (parentId <= 0) {

                        throw new IllegalArgumentException(
                                "Invalid parent ID."
                        );
                    }

                    try (Connection db = connect(database)) {

                        if (!imageExists(db, parentId)) {

                            throw new IllegalArgumentException(
                                    "Parent image does not exist: "
                                            + parentId
                            );
                        }
                    }
                }

                // Check detector requirements before ingestion.

                Path model = findModel(root);

                validateBridge(root, model);

                long before;

                try (Connection db = connect(database)) {

                    before = latestImageId(db);
                }

                // Reuse existing Java image ingestion.
                // MDIPDatabase already handles:
                // - file storage
                // - histograms
                // - known labels
                // - parent-child relationships

                String[] databaseArgs;

                if (args.length == 5) {

                    databaseArgs = new String[] {
                            "ingest",
                            input.toString(),
                            status,
                            knownLabel,
                            args[4]
                    };

                } else {

                    databaseArgs = new String[] {
                            "ingest",
                            input.toString(),
                            status,
                            knownLabel
                    };
                }

                MDIPDatabase.main(databaseArgs);

                long after;

                try (Connection db = connect(database)) {

                    after = latestImageId(db);
                }

                if (after <= before) {

                    throw new IllegalStateException(
                            "Image ingestion did not create "
                                    + "a new database record."
                    );
                }

                System.out.println(
                        "New image ID: " + after
                );

                // Automatically run YOLO on the
                // newly ingested image.

                try {

                    detectExisting(
                            root,
                            database,
                            after,
                            model
                    );

                } catch (Exception error) {

                    System.err.println(
                            "IMAGE INGESTED, BUT YOLO DETECTION FAILED."
                    );

                    System.err.println(
                            "Image ID " + after
                                    + " remains stored in SQLite."
                    );

                    System.err.println(
                            "Repair command: "
                                    + "MDIPAutoIngest detect "
                                    + after
                    );

                    throw error;
                }
                indexNewImage(after);
            }

            default -> usage();
        }
    }

    // =====================================================
    // COMMAND HELP
    // =====================================================

    /**
     * Index and VERIFY the descriptor of the image just saved. The image and its
     * detections are already committed and are never rolled back here.
     * Returns true for a complete ingest, false for a partial one (saved but not
     * indexed), and says so explicitly instead of silently continuing.
     */
    static boolean indexNewImage(long imageId) {
        MDIPDescriptorStore.IndexResult r = MDIPDescriptorStore.ensureIndexed(imageId, 3);
        if (r.indexed()) {
            System.out.println("INGEST COMPLETE: image " + imageId
                    + " saved, detected and CBIR-indexed (" + r.attempts() + " attempt(s)).");
            return true;
        }
        System.err.println("INGEST PARTIAL: image " + imageId + " is saved with its detections but is NOT "
                + "CBIR-indexed (" + r.error() + "). It will not appear in query-by-image until indexed.\n"
                + "Retry: MDIPDescriptorStore ensure " + imageId + "   (GUI: Library > SYNC DESCRIPTORS)");
        return false;
    }

    private static void usage() {

        System.out.println(
                "MDIPAutoIngest commands:"
        );

        System.out.println(
                "  detect <imageId> [model.pt]"
        );

        System.out.println(
                "  ingest <imagePath> clean <knownLabel>"
        );

        System.out.println(
                "  ingest <imagePath> poisoned "
                        + "<knownLabel> <parentId>"
        );

        System.out.println(
                "  ingest <imagePath> restored "
                        + "<knownLabel> <parentId>"
        );
    }

    // =====================================================
    // FIND PROJECT ROOT
    // =====================================================

    private static Path findRoot() {

        Path current = Path.of("")
                .toAbsolutePath()
                .normalize();

        for (
                Path directory = current;
                directory != null;
                directory = directory.getParent()
        ) {

            if (
                    Files.isRegularFile(
                            directory.resolve(MDIPPaths.MARKER)
                    )
            ) {

                return directory;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    // =====================================================
    // RESOLVE RELATIVE OR ABSOLUTE PATHS
    // =====================================================

    private static Path resolve(
            Path root,
            String input
    ) {

        Path path = Path.of(input);

        return (
                path.isAbsolute()
                        ? path
                        : root.resolve(path)
        ).toAbsolutePath().normalize();
    }

    // =====================================================
    // LOCATE EXISTING YOLO MODEL
    // =====================================================

    private static Path findModel(
            Path root
    ) throws IOException {

        List<String> candidates = List.of(
                MDIPPaths.MODEL,
                "attack/attack/yolov8n.pt",
                "attack/yolov8n.pt",
                "yolov8n.pt",
                "detection/yolov8n.pt",
                "models/yolov8n.pt"
        );

        for (String candidate : candidates) {

            Path path = root.resolve(candidate);

            if (Files.isRegularFile(path)) {

                return path;
            }
        }

        throw new IOException(
                "Cannot find local yolov8n.pt. "
                        + "Place the existing model in the "
                        + "project or provide its path."
        );
    }

    // =====================================================
    // CHECK PYTHON BRIDGE AND MODEL
    // =====================================================

    private static void validateBridge(
            Path root,
            Path model
    ) throws IOException {

        Path bridge = root.resolve(
                "python_code/bridge/yolo_batch.py"
        );

        if (!Files.isRegularFile(bridge)) {

            throw new IOException(
                    "Python YOLO bridge missing: "
                            + bridge
            );
        }

        if (!Files.isRegularFile(model)) {

            throw new IOException(
                    "YOLO model missing: "
                            + model
            );
        }
    }

    // =====================================================
    // SQLITE CONNECTION
    // =====================================================

    private static Connection connect(
            Path database
    ) throws SQLException {

        Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + database
        );

        try (Statement statement = db.createStatement()) {

            statement.execute(
                    "PRAGMA foreign_keys = ON"
            );
        }

        return db;
    }

    // =====================================================
    // CHECK IMAGE RECORD
    // =====================================================

    private static boolean imageExists(
            Connection db,
            long imageId
    ) throws SQLException {

        String sql =
                "SELECT 1 FROM images WHERE id=?";

        try (
                PreparedStatement statement =
                        db.prepareStatement(sql)
        ) {

            statement.setLong(1, imageId);

            try (
                    ResultSet results =
                            statement.executeQuery()
            ) {

                return results.next();
            }
        }
    }

    // =====================================================
    // GET LAST IMAGE ID
    // =====================================================

    private static long latestImageId(
            Connection db
    ) throws SQLException {

        String sql =
                "SELECT COALESCE(MAX(id), 0) FROM images";

        try (
                Statement statement =
                        db.createStatement();

                ResultSet results =
                        statement.executeQuery(sql)
        ) {

            return results.next()
                    ? results.getLong(1)
                    : 0;
        }
    }

    // =====================================================
    // GET STORED IMAGE PATH
    // =====================================================

    private static Path imageFile(
            Connection db,
            Path root,
            long imageId
    ) throws SQLException, IOException {

        String sql =
                "SELECT file_path FROM images WHERE id=?";

        try (
                PreparedStatement statement =
                        db.prepareStatement(sql)
        ) {

            statement.setLong(1, imageId);

            try (
                    ResultSet results =
                            statement.executeQuery()
            ) {

                if (!results.next()) {

                    throw new IllegalArgumentException(
                            "Image ID not found: " + imageId
                    );
                }

                Path file = resolve(
                        root,
                        results.getString(1)
                );

                if (!Files.isRegularFile(file)) {

                    throw new IOException(
                            "Stored image file missing: "
                                    + file
                    );
                }

                return file;
            }
        }
    }

    // =====================================================
    // CREATE DETECTOR AUDIT TABLE
    // =====================================================

    static void createAuditTable(
            Connection db
    ) throws SQLException {

        try (
                Statement statement =
                        db.createStatement()
        ) {

            statement.execute("""
                CREATE TABLE IF NOT EXISTS detection_runs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,

                    image_id INTEGER NOT NULL
                        REFERENCES images(id),

                    model_file TEXT NOT NULL,

                    inference_size INTEGER NOT NULL,

                    confidence_floor REAL NOT NULL,

                    detection_count INTEGER NOT NULL,

                    tsv_path TEXT NOT NULL,

                    created_utc TEXT NOT NULL
                )
                """);

            statement.execute("""
                CREATE INDEX IF NOT EXISTS
                idx_detection_runs_image
                ON detection_runs(image_id, id)
                """);
        }
    }

    // =====================================================
    // RUN YOLO ON AN EXISTING IMAGE
    // =====================================================

    private static void detectExisting(
            Path root,
            Path database,
            long imageId,
            Path model
    ) throws Exception {

        validateBridge(root, model);

        Path storedImage;

        try (
                Connection db = connect(database)
        ) {

            storedImage = imageFile(
                    db,
                    root,
                    imageId
            );
        }

        // Create results folder for this image.

        Path resultsDirectory = root.resolve(
                "java_code/results/inference/image_" + imageId
        );

        Files.createDirectories(resultsDirectory);

        Path manifest = resultsDirectory.resolve(
                "manifest.tsv"
        );

        Path currentOutput = resultsDirectory.resolve(
                "detections_current.tsv"
        );

        Path pendingOutput = resultsDirectory.resolve(
                "detections_pending.tsv"
        );

        Files.deleteIfExists(pendingOutput);

        // The Python bridge reads:
        // key<TAB>imagePath
        //
        // We use key="image".

        Files.writeString(
                manifest,
                "image\t" + storedImage + "\n",
                StandardCharsets.UTF_8
        );

        // Prefer the project virtual environment.

        Path virtualEnvironmentPython = MDIPPaths.python(root);

        String python = virtualEnvironmentPython.toString();

        Path bridge = root.resolve(
                "python_code/bridge/yolo_batch.py"
        );

        // ============================================
        // LAUNCH PYTHON FROM JAVA
        // ============================================

        ProcessBuilder processBuilder = new ProcessBuilder(
                python,
                bridge.toString(),
                model.toString(),
                manifest.toString(),
                pendingOutput.toString()
        );

        processBuilder.directory(
                root.toFile()
        );

        processBuilder.environment().put("PYTHONIOENCODING", "utf-8");

        processBuilder.environment().put("PYTHONUTF8", "1");

        processBuilder.redirectErrorStream(true);

        System.out.println(
                "Running YOLO on stored image "
                        + imageId + "..."
        );

        Process process = processBuilder.start();

        String output = new String(
                process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8
        );

        int exitCode = process.waitFor();

        System.out.print(output);

        if (
                exitCode != 0
                        || !Files.isRegularFile(pendingOutput)
        ) {

            throw new IOException(
                    "YOLO inference failed. Exit code: "
                            + exitCode
                            + "\nPrevious detections were preserved."
                            + "\n" + output
            );
        }

        // ============================================
        // VALIDATE ALL DETECTIONS BEFORE SQL UPDATES
        // ============================================

        List<Detection> detections =
                parseDetections(pendingOutput);

        // Save a separate output file for each run.

        String runTimestamp = Instant.now()
                .toString()
                .replace(':', '-');

        Path savedOutput = resultsDirectory.resolve(
                "detections_" + runTimestamp + ".tsv"
        );

        Files.copy(
                pendingOutput,
                savedOutput
        );

        // ============================================
        // UPDATE SQLITE IN ONE TRANSACTION
        // ============================================

        try (
                Connection db = connect(database)
        ) {

            createAuditTable(db);

            db.setAutoCommit(false);

            try {

                // Remove old detections for this image.
                // The new detections replace them only
                // when this transaction completes.

                String deleteSql =
                        "DELETE FROM detections "
                                + "WHERE image_id=?";

                try (
                        PreparedStatement delete =
                                db.prepareStatement(deleteSql)
                ) {

                    delete.setLong(1, imageId);

                    delete.executeUpdate();
                }

                // Store the detected objects.

                String insertSql = """
                    INSERT INTO detections
                    (
                        image_id,
                        label,
                        confidence,
                        x1,
                        y1,
                        x2,
                        y2
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """;

                try (
                        PreparedStatement insert =
                                db.prepareStatement(insertSql)
                ) {

                    for (Detection detection : detections) {

                        insert.setLong(1, imageId);

                        insert.setString(
                                2,
                                detection.label()
                        );

                        insert.setDouble(
                                3,
                                detection.confidence()
                        );

                        insert.setDouble(
                                4,
                                detection.x1()
                        );

                        insert.setDouble(
                                5,
                                detection.y1()
                        );

                        insert.setDouble(
                                6,
                                detection.x2()
                        );

                        insert.setDouble(
                                7,
                                detection.y2()
                        );

                        insert.addBatch();
                    }

                    insert.executeBatch();
                }

                // ====================================
                // RECORD DETECTION RUN HISTORY
                // ====================================

                String auditSql = """
                    INSERT INTO detection_runs
                    (
                        image_id,
                        model_file,
                        inference_size,
                        confidence_floor,
                        detection_count,
                        tsv_path,
                        created_utc
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """;

                try (
                        PreparedStatement audit =
                                db.prepareStatement(auditSql)
                ) {

                    audit.setLong(1, imageId);

                    audit.setString(
                            2,
                            MDIPPaths.portable(model)
                    );

                    audit.setInt(
                            3,
                            IMAGE_SIZE
                    );

                    audit.setDouble(
                            4,
                            CONFIDENCE_FLOOR
                    );

                    audit.setInt(
                            5,
                            detections.size()
                    );

                    audit.setString(
                            6,
                            MDIPPaths.portable(savedOutput)
                    );

                    audit.setString(
                            7,
                            Instant.now().toString()
                    );

                    audit.executeUpdate();
                }

                db.commit();

            } catch (Exception exception) {

                db.rollback();

                throw exception;

            } finally {

                db.setAutoCommit(true);
            }
        }

        // Update the convenient latest-output file.

        Files.copy(
                pendingOutput,
                currentOutput,
                StandardCopyOption.REPLACE_EXISTING
        );

        Files.deleteIfExists(pendingOutput);

        // ============================================
        // PRINT RESULTS
        // ============================================

        System.out.println();

        System.out.println(
                "================================"
        );

        System.out.println(
                "MDIP AUTOMATIC DETECTION COMPLETE"
        );

        System.out.println(
                "================================"
        );

        System.out.println(
                "Image ID: " + imageId
        );

        System.out.println(
                "Detections stored: "
                        + detections.size()
        );

        if (detections.isEmpty()) {

            System.out.println(
                    "WARNING: YOLO returned no bounding "
                            + "boxes above confidence 0.01."
            );

        } else {

            Detection topDetection = detections.stream()
                    .max(
                            Comparator.comparingDouble(
                                    Detection::confidence
                            )
                    )
                    .orElseThrow();

            System.out.printf(
                    Locale.US,
                    "Top YOLO label: %s (%.4f)%n",
                    topDetection.label(),
                    topDetection.confidence()
            );
        }

        System.out.println(
                "Detector audit saved in SQLite."
        );

        System.out.println(
                "Detections TSV: " + savedOutput
        );
    }

    // =====================================================
    // READ AND VALIDATE YOLO TSV
    // =====================================================

    private static List<Detection> parseDetections(
            Path file
    ) throws IOException {

        List<String> rows = Files.readAllLines(
                file,
                StandardCharsets.UTF_8
        );

        if (
                rows.isEmpty()
                        || !rows.get(0).strip().equals(TSV_HEADER)
        ) {

            throw new IOException(
                    "Unexpected YOLO output header: "
                            + file
            );
        }

        List<Detection> detections =
                new ArrayList<>();

        for (
                int rowIndex = 1;
                rowIndex < rows.size();
                rowIndex++
        ) {

            String row = rows.get(rowIndex);

            if (row.isBlank()) {
                continue;
            }

            String[] columns = row.split("\t", -1);

            if (
                    columns.length != 7
                            || !columns[0].equals("image")
                            || columns[1].isBlank()
            ) {

                throw new IOException(
                        "Invalid YOLO TSV row: "
                                + (rowIndex + 1)
                );
            }

            try {

                String label = columns[1];

                double confidence =
                        Double.parseDouble(columns[2]);

                double x1 =
                        Double.parseDouble(columns[3]);

                double y1 =
                        Double.parseDouble(columns[4]);

                double x2 =
                        Double.parseDouble(columns[5]);

                double y2 =
                        Double.parseDouble(columns[6]);

                boolean valid =
                        Double.isFinite(confidence)
                                && confidence >= 0
                                && confidence <= 1
                                && Double.isFinite(x1)
                                && Double.isFinite(y1)
                                && Double.isFinite(x2)
                                && Double.isFinite(y2)
                                && x2 > x1
                                && y2 > y1;

                if (!valid) {

                    throw new IOException(
                            "Invalid detection values "
                                    + "at row " + (rowIndex + 1)
                    );
                }

                detections.add(
                        new Detection(
                                label,
                                confidence,
                                x1,
                                y1,
                                x2,
                                y2
                        )
                );

            } catch (NumberFormatException exception) {

                throw new IOException(
                        "Invalid numeric value "
                                + "at YOLO row " + (rowIndex + 1),
                        exception
                );
            }
        }

        return detections;
    }
}
