
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.io.IOException;

/**
 * MDIP — Java-controlled YOLO recovery evaluation.
 *
 * Java handles:
 * - Image selection from SQLite
 * - Running the Python detector
 * - Bounding-box matching
 * - Recovery validation
 * - Filter comparison
 * - Database updates
 *
 * Python is used only for YOLO inference.
 */
public class MDIPRecovery {

    private static final double THRESHOLD = 0.25;
    private static final double MIN_IOU = 0.30;

    private record ImageItem(
            String key,
            Path path,
            Long id
    ) {}

    private record Box(
            String label,
            double confidence,
            double[] xyxy
    ) {}

    private record DbImage(
            long id,
            Long parent,
            String status,
            String label,
            Path path
    ) {}

    // =========================================
    // MAIN
    // =========================================

    public static void main(String[] args)
            throws Exception {

        if (args.length != 3) {

            System.out.println(
                    "Usage: MDIPRecovery "
                            + "<cleanId> <poisonedId> <targetLabel>"
            );

            return;
        }

        Path root = findRoot();

        long cleanId = Long.parseLong(args[0]);
        long poisonedId = Long.parseLong(args[1]);

        String target = args[2]
                .toLowerCase(Locale.ROOT);

        Path out = root.resolve(
                "java_code/results/recovery"
        );

        Files.createDirectories(out);

        Path bridge = root.resolve(
                "python_code/bridge/yolo_batch.py"
        );

        if (!Files.isRegularFile(bridge)) {

            throw new IOException(
                    "Missing Python bridge: " + bridge
            );
        }

        // Locate the existing YOLO weights
        Path model = List.of(
                        root.resolve(MDIPPaths.MODEL),
                        root.resolve("attack/attack/yolov8n.pt"),
                        root.resolve("attack/yolov8n.pt"),
                        root.resolve("yolov8n.pt")
                ).stream()
                .filter(Files::isRegularFile)
                .findFirst()
                .orElseThrow(
                        () -> new IOException(
                                "Cannot find yolov8n.pt"
                        )
                );

        String jdbc = "jdbc:sqlite:"
                + root.resolve("java_code/database/mdip.sqlite");

        try (Connection db =
                     DriverManager.getConnection(jdbc)) {

            try (Statement st = db.createStatement()) {

                st.execute(
                        "PRAGMA foreign_keys = ON"
                );

                st.execute("""
                    CREATE TABLE IF NOT EXISTS
                    recovery_evaluations (
                        run_id TEXT NOT NULL,
                        pipeline TEXT NOT NULL,
                        image_id INTEGER
                            REFERENCES images(id),
                        image_path TEXT NOT NULL,
                        original_label TEXT NOT NULL,
                        original_confidence REAL NOT NULL,
                        target_label TEXT NOT NULL,
                        target_confidence REAL NOT NULL,
                        attack_verified INTEGER NOT NULL,
                        recovered INTEGER,
                        confidence_threshold REAL NOT NULL,
                        min_iou REAL NOT NULL,
                        psnr_db REAL,
                        ssim REAL,
                        created_at TEXT NOT NULL
                            DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY(run_id, pipeline)
                    )
                """);
            }

            // =================================
            // LOAD IMAGE RECORDS
            // =================================

            DbImage clean = getImage(
                    db, cleanId, root
            );

            DbImage poisoned = getImage(
                    db, poisonedId, root
            );

            if (
                    !clean.status.equals("clean")
                            || !poisoned.status.equals("poisoned")
                            || !Objects.equals(
                            poisoned.parent, cleanId
                    )
            ) {
                throw new IllegalArgumentException(
                        "Image IDs must be a clean parent "
                                + "and its poisoned child."
                );
            }

            if (target.equalsIgnoreCase(clean.label)) {

                throw new IllegalArgumentException(
                        "Target must differ from original label."
                );
            }

            List<ImageItem> items =
                    new ArrayList<>();

            items.add(
                    new ImageItem(
                            "clean", clean.path, cleanId
                    )
            );

            items.add(
                    new ImageItem(
                            "poisoned",
                            poisoned.path,
                            poisonedId
                    )
            );

            // =================================
            // FIND JAVA-FILTERED IMAGES
            // =================================

            Set<String> seen = new HashSet<>();
            Path runDir = null;

            // v5: use ONE execution only - the newest COMPLETE processing run of this
            // image - so outputs of different runs are never mixed. Legacy events
            // without run_id are used only when no registered run exists.
            MDIPLogImporter.ensureRunSchema(db);
            String latestRun = null;
            try (PreparedStatement ps = db.prepareStatement(
                    "SELECT run_id, run_dir FROM processing_runs WHERE source_image_id=? AND status='COMPLETE' "
                            + "ORDER BY created_utc DESC, run_id DESC LIMIT 1")) {
                ps.setLong(1, poisonedId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) { latestRun = rs.getString(1); runDir = root.resolve(rs.getString(2)); }
                }
            }
            System.out.println("Processing run used: " + (latestRun == null ? "legacy events" : latestRun));

            // run_id is generated by MDIPRuns (timestamp + hex); sanitized before use.
            String runFilter = latestRun == null ? "" : latestRun.replaceAll("[^A-Za-z0-9_-]", "");
            String query = "SELECT pipeline, output_path, result_image_id FROM processing_events "
                    + "WHERE source_image_id=? AND COALESCE(run_id,'')='" + runFilter + "' "
                    + "AND operation IN ('gaussian','median','bilateral') ORDER BY pipeline";

            try (PreparedStatement ps =
                         db.prepareStatement(query)) {

                ps.setLong(1, poisonedId);

                try (ResultSet rs =
                             ps.executeQuery()) {

                    while (rs.next()) {

                        String key =
                                rs.getString(1);

                        Path path = Path.of(
                                rs.getString(2)
                        );

                        if (!path.isAbsolute()) {
                            path = root.resolve(path);
                        }

                        if (
                                !seen.add(key)
                                        || !Files.isRegularFile(path)
                        ) {
                            continue;
                        }

                        Object value =
                                rs.getObject(3);

                        Long imageId = value == null
                                ? null
                                : ((Number) value).longValue();

                        items.add(
                                new ImageItem(
                                        key, path, imageId
                                )
                        );
                    }
                }
            }

            if (items.size() <= 2) {

                throw new IllegalStateException(
                        "No filtered images found "
                                + "in processing_events."
                );
            }

            for (ImageItem item : items) {

                if (!Files.isRegularFile(item.path)) {

                    throw new IOException(
                            "Missing image: " + item.path
                    );
                }
            }

            // =================================
            // CREATE YOLO INPUT MANIFEST
            // =================================

            Path manifest = out.resolve(
                    "input_manifest.tsv"
            );

            List<String> rows =
                    new ArrayList<>();

            for (ImageItem item : items) {

                rows.add(
                        item.key + "\t"
                                + item.path.toAbsolutePath()
                );
            }

            Files.write(
                    manifest,
                    rows,
                    StandardCharsets.UTF_8
            );

            Path detectionsFile = out.resolve(
                    "yolo_detections.tsv"
            );

            // =================================
            // RUN PYTHON FROM JAVA
            // =================================

            Path venvPython = MDIPPaths.python(root);

            String python =
                    venvPython.toString();

            ProcessBuilder pb = new ProcessBuilder(
                    python,
                    bridge.toString(),
                    model.toString(),
                    manifest.toString(),
                    detectionsFile.toString()
            );

            pb.directory(root.toFile());
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            pb.environment().put("PYTHONUTF8", "1");
            pb.redirectErrorStream(true);

            System.out.println(
                    "Starting YOLO through Java..."
            );

            System.out.println(
                    "Python: " + python
            );

            Process process = pb.start();

            String processOutput = new String(
                    process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8
            );

            int exitCode = process.waitFor();

            System.out.print(processOutput);

            if (exitCode != 0) {

                throw new IllegalStateException(
                        "Python detector exited with code "
                                + exitCode
                );
            }

            // =================================
            // READ YOLO DETECTIONS
            // =================================

            Map<String, List<Box>> byImage =
                    readDetections(detectionsFile);

            Box anchor = byImage
                    .getOrDefault("clean", List.of())
                    .stream()
                    .filter(
                            box -> box.label.equalsIgnoreCase(
                                    clean.label
                            )
                    )
                    .max(
                            Comparator.comparingDouble(
                                    Box::confidence
                            )
                    )
                    .orElseThrow(
                            () -> new IllegalStateException(
                                    "Clean image has no detected "
                                            + clean.label
                            )
                    );

            // =================================
            // VERIFY THE ATTACK
            // =================================

            double poisonedOriginal = best(
                    byImage, "poisoned",
                    clean.label, anchor
            );

            double poisonedTarget = best(
                    byImage, "poisoned",
                    target, anchor
            );

            boolean verifiedAttack =
                    poisonedTarget >= THRESHOLD
                            && poisonedOriginal < THRESHOLD;

            // Read Java image-quality results
            Map<String, double[]> quality =
                    readQuality(
                            runDir == null
                                    ? root.resolve("java_code/results/defense/poisoned/metrics.csv")
                                    : runDir.resolve("metrics.csv")
                    );

            String run =
                    java.time.Instant.now().toString();

            List<String> report =
                    new ArrayList<>();

            report.add(
                    "pipeline,original_confidence,"
                            + "target_confidence,attack_verified,"
                            + "recovered,psnr_db,ssim"
            );

            int recoveredCount = 0;
            int totalFilters = 0;

            // =================================
            // SAVE RESULTS TO SQLITE
            // =================================

            db.setAutoCommit(false);

            String insertSql = """
                INSERT INTO recovery_evaluations
                (
                    run_id,
                    pipeline,
                    image_id,
                    image_path,
                    original_label,
                    original_confidence,
                    target_label,
                    target_confidence,
                    attack_verified,
                    recovered,
                    confidence_threshold,
                    min_iou,
                    psnr_db,
                    ssim
                )
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

            try (
                    PreparedStatement insert =
                            db.prepareStatement(insertSql);

                    PreparedStatement clear =
                            db.prepareStatement(
                                    "DELETE FROM detections "
                                            + "WHERE image_id=?"
                            );

                    PreparedStatement add =
                            db.prepareStatement("""
                        INSERT INTO detections
                        (
                            image_id,label,confidence,
                            x1,y1,x2,y2
                        )
                        VALUES(?,?,?,?,?,?,?)
                    """)
            ) {

                for (ImageItem item : items) {

                    double sourceConf = best(
                            byImage,
                            item.key,
                            clean.label,
                            anchor
                    );

                    double targetConf = best(
                            byImage,
                            item.key,
                            target,
                            anchor
                    );

                    Boolean restored =
                            item.key.equals("clean")
                                    || item.key.equals("poisoned")
                                    ? null
                                    : (
                                    verifiedAttack
                                            ? (
                                            sourceConf >= THRESHOLD
                                                    && targetConf < THRESHOLD
                                    )
                                            : null
                            );

                    if (
                            !item.key.equals("clean")
                                    && !item.key.equals("poisoned")
                    ) {

                        totalFilters++;

                        if (Boolean.TRUE.equals(restored)) {
                            recoveredCount++;
                        }
                    }

                    double[] metric =
                            quality.get(item.key);

                    report.add(
                            String.format(
                                    Locale.US,
                                    "%s,%.6f,%.6f,%s,%s,%s,%s",
                                    item.key,
                                    sourceConf,
                                    targetConf,
                                    verifiedAttack,
                                    restored == null
                                            ? "N/A" : restored,
                                    metric == null
                                            ? "NA" : metric[0],
                                    metric == null
                                            ? "NA" : metric[1]
                            )
                    );

                    insert.setString(1, run);
                    insert.setString(2, item.key);

                    if (item.id == null) {
                        insert.setNull(
                                3, Types.INTEGER
                        );
                    } else {
                        insert.setLong(3, item.id);
                    }

                    insert.setString(
                            4, item.path.toString()
                    );

                    insert.setString(
                            5, clean.label
                    );

                    insert.setDouble(
                            6, sourceConf
                    );

                    insert.setString(7, target);

                    insert.setDouble(
                            8, targetConf
                    );

                    insert.setInt(
                            9, verifiedAttack ? 1 : 0
                    );

                    if (restored == null) {
                        insert.setNull(
                                10, Types.INTEGER
                        );
                    } else {
                        insert.setInt(
                                10, restored ? 1 : 0
                        );
                    }

                    insert.setDouble(
                            11, THRESHOLD
                    );

                    insert.setDouble(
                            12, MIN_IOU
                    );

                    if (metric == null) {

                        insert.setNull(
                                13, Types.REAL
                        );

                        insert.setNull(
                                14, Types.REAL
                        );

                    } else {

                        insert.setDouble(
                                13, metric[0]
                        );

                        insert.setDouble(
                                14, metric[1]
                        );
                    }

                    insert.executeUpdate();

                    // Store current YOLO detections
                    // for existing database images.
                    if (item.id != null) {

                        clear.setLong(
                                1, item.id
                        );

                        clear.executeUpdate();

                        for (
                                Box box :
                                byImage.getOrDefault(
                                        item.key, List.of()
                                )
                        ) {

                            add.setLong(
                                    1, item.id
                            );

                            add.setString(
                                    2, box.label
                            );

                            add.setDouble(
                                    3, box.confidence
                            );

                            for (int k = 0; k < 4; k++) {

                                add.setDouble(
                                        4 + k,
                                        box.xyxy[k]
                                );
                            }

                            add.executeUpdate();
                        }
                    }
                }

                db.commit();

            } catch (Exception ex) {

                db.rollback();
                throw ex;

            } finally {

                db.setAutoCommit(true);
            }

            // =================================
            // EXPORT CSV
            // =================================

            Path csv = out.resolve(
                    "recovery_results.csv"
            );

            Files.write(
                    csv,
                    report,
                    StandardCharsets.UTF_8
            );

            // =================================
            // DISPLAY SUMMARY
            // =================================

            System.out.println(
                    "\n================================"
            );

            System.out.println(
                    "JAVA RECOVERY EVALUATION"
            );

            System.out.println(
                    "================================"
            );

            System.out.println(
                    "Original: " + clean.label
                            + " | Target: " + target
            );

            System.out.printf(
                    Locale.US,
                    "Poisoned original confidence: %.4f%n",
                    poisonedOriginal
            );

            System.out.printf(
                    Locale.US,
                    "Poisoned target confidence: %.4f%n",
                    poisonedTarget
            );

            System.out.println(
                    "Verified targeted flip: "
                            + verifiedAttack
            );

            if (verifiedAttack) {

                System.out.println(
                        "Recovered combinations: "
                                + recoveredCount
                                + "/" + totalFilters
                );

            } else {

                System.out.println(
                        "Recovery not established: "
                                + "the targeted attack has "
                                + "not been verified."
                );
            }

            System.out.println(
                    "Report: " + csv
            );

            System.out.println(
                    "SQLite evaluations saved."
            );
        }
    }

    // =========================================
    // DATABASE IMAGE LOOKUP
    // =========================================

    private static DbImage getImage(
            Connection db,
            long id,
            Path root
    ) throws SQLException {

        String sql = """
            SELECT id,parent_id,status,
                   known_label,file_path
            FROM images
            WHERE id=?
        """;

        try (PreparedStatement ps =
                     db.prepareStatement(sql)) {

            ps.setLong(1, id);

            try (ResultSet rs =
                         ps.executeQuery()) {

                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }

                Object obj = rs.getObject(2);

                Long parent = obj == null
                        ? null
                        : ((Number) obj).longValue();

                return new DbImage(
                        id,
                        parent,
                        rs.getString(3),
                        rs.getString(4),
                        root.resolve(rs.getString(5))
                );
            }
        }
    }

    // =========================================
    // PROJECT ROOT
    // =========================================

    private static Path findRoot() {

        for (
                Path p = Path.of("").toAbsolutePath();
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

    // =========================================
    // READ YOLO OUTPUT
    // =========================================

    private static Map<String, List<Box>>
    readDetections(Path file)
            throws IOException {

        Map<String, List<Box>> result =
                new HashMap<>();

        List<String> lines = Files.readAllLines(
                file,
                StandardCharsets.UTF_8
        );

        String expected =
                "key\tlabel\tconfidence\t"
                        + "x1\ty1\tx2\ty2";

        if (
                lines.isEmpty()
                        || !lines.get(0).equals(expected)
        ) {

            throw new IOException(
                    "Unexpected YOLO output columns."
            );
        }

        for (
                int i = 1;
                i < lines.size();
                i++
        ) {

            String[] fields = lines.get(i)
                    .split("\t", -1);

            if (fields.length != 7) {

                throw new IOException(
                        "Invalid detection row."
                );
            }

            Box box = new Box(
                    fields[1],
                    Double.parseDouble(fields[2]),
                    new double[] {
                            Double.parseDouble(fields[3]),
                            Double.parseDouble(fields[4]),
                            Double.parseDouble(fields[5]),
                            Double.parseDouble(fields[6])
                    }
            );

            result.computeIfAbsent(
                    fields[0],
                    key -> new ArrayList<>()
            ).add(box);
        }

        return result;
    }

    // =========================================
    // DETECTION CONFIDENCE
    // =========================================

    private static double best(
            Map<String, List<Box>> boxes,
            String key,
            String label,
            Box anchor
    ) {

        return boxes.getOrDefault(
                        key, List.of()
                ).stream()

                .filter(
                        box -> box.label.equalsIgnoreCase(
                                label
                        )
                )

                .filter(
                        box -> iou(
                                box.xyxy,
                                anchor.xyxy
                        ) >= MIN_IOU
                )

                .mapToDouble(Box::confidence)
                .max()
                .orElse(0.0);
    }

    // =========================================
    // INTERSECTION OVER UNION
    // =========================================

    private static double iou(
            double[] a,
            double[] b
    ) {

        double width = Math.max(
                0.0,
                Math.min(a[2], b[2])
                        - Math.max(a[0], b[0])
        );

        double height = Math.max(
                0.0,
                Math.min(a[3], b[3])
                        - Math.max(a[1], b[1])
        );

        double intersection =
                width * height;

        double areaA =
                Math.max(0, a[2] - a[0])
                        * Math.max(0, a[3] - a[1]);

        double areaB =
                Math.max(0, b[2] - b[0])
                        * Math.max(0, b[3] - b[1]);

        double union =
                areaA + areaB - intersection;

        return union <= 0
                ? 0
                : intersection / union;
    }

    // =========================================
    // READ PREVIOUS JAVA QUALITY RESULTS
    // =========================================

    private static Map<String, double[]>
    readQuality(Path csv)
            throws IOException {

        Map<String, double[]> results =
                new HashMap<>();

        if (!Files.isRegularFile(csv)) {
            return results;
        }

        for (
                String line :
                Files.readAllLines(
                        csv, StandardCharsets.UTF_8
                )
        ) {

            String[] row = line.split(",", 5);

            if (
                    row.length < 4
                            || row[0].equals("pipeline")
                            || row[2].equals("NA")
            ) {
                continue;
            }

            results.put(
                    row[0].replace("\"", ""),
                    new double[] {
                            Double.parseDouble(row[2]),
                            Double.parseDouble(row[3])
                    }
            );
        }

        return results;
    }
}
