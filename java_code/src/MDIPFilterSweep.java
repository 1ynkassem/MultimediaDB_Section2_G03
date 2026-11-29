
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.io.*;

/**
 * MDIP filter evaluation.
 *
 * Compares all existing Gaussian and median outputs
 * with the original clean detection.
 *
 * Java: SQLite, ROI matching, evaluation and CSV.
 * Python: pretrained YOLO inference only.
 *
 * Usage:
 * MDIPFilterSweep run <poisonedId> <cleanId> <filterFolder>
 */
public final class MDIPFilterSweep {

    private static final double THRESHOLD = 0.25;
    private static final double MIN_IOU = 0.30;

    private record Box(
            String label,
            double confidence,
            double x1,
            double y1,
            double x2,
            double y2
    ) {}

    private record ImageRecord(
            long id,
            long parent,
            String label,
            Path path
    ) {}

    private MDIPFilterSweep() {}

    public static void main(String[] args)
            throws Exception {

        if (
                args.length != 4
                        || !args[0].equalsIgnoreCase("run")
        ) {

            System.out.println(
                    "Usage: MDIPFilterSweep run "
                            + "<poisonedId> <cleanId> <filterFolder>"
            );

            return;
        }

        Path root = projectRoot();

        Path database = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        long poisonedId = Long.parseLong(args[1]);
        long cleanId = Long.parseLong(args[2]);

        Path filterFolder = resolve(
                root,
                args[3]
        );

        if (!Files.isDirectory(filterFolder)) {

            throw new IOException(
                    "Filter folder missing: " + filterFolder
            );
        }

        Path model = MDIPPaths.model(root);

        Path bridge = root.resolve(
                "python_code/bridge/yolo_batch.py"
        );

        if (
                !Files.isRegularFile(model)
                        || !Files.isRegularFile(bridge)
        ) {

            throw new IOException(
                    "Missing local YOLO model or Python bridge."
            );
        }

        ImageRecord clean;
        ImageRecord poisoned;

        Box anchor;
        String wrongLabel;
        String attackOutcome;

        // ========================================
        // LOAD DATABASE RECORDS
        // ========================================

        try (
                Connection db = DriverManager.getConnection(
                        "jdbc:sqlite:" + database
                )
        ) {

            clean = loadImage(
                    db,
                    root,
                    cleanId
            );

            poisoned = loadImage(
                    db,
                    root,
                    poisonedId
            );

            if (poisoned.parent() != cleanId) {

                throw new IllegalArgumentException(
                        "The specified clean image must "
                                + "be the poisoned image's parent."
                );
            }

            anchor = bestStoredDetection(
                    db,
                    cleanId,
                    clean.label()
            );

            if (
                    anchor == null
                            || anchor.confidence() < THRESHOLD
            ) {

                throw new IllegalStateException(
                        "Clean reference lacks a reliable "
                                + clean.label()
                                + " detection."
                );
            }

            // The "wrong" label is the label the attack aimed for. Using the most
            // confident detection anywhere in the image picked unrelated objects
            // (e.g. a parked car) and tested recovery against the wrong class.
            wrongLabel = attackTarget(db, poisonedId);
            if (wrongLabel == null) {
                wrongLabel = highestOtherLabelInRegion(
                        db, poisonedId, clean.label(), anchor);
            }
            // Failed targeted attacks may be processed experimentally, but their
            // results are labelled so they never enter targeted recovery statistics.
            attackOutcome = MDIPRegionEvidence.recordedAttackOutcome(db, poisonedId);
            if (attackOutcome == null) attackOutcome = "NO_GUIDED_ATTACK_RECORD";

            if (
                    wrongLabel == null
                            || wrongLabel.equalsIgnoreCase(
                            clean.label()
                    )
            ) {

                throw new IllegalStateException(
                        "Poisoned image has no distinct "
                                + "incorrect top label."
                );
            }
        }

        // ========================================
        // FIND EXISTING FILTER OUTPUTS
        // ========================================

        List<Path> filters;

        try (
                var files = Files.list(filterFolder)
        ) {

            filters = files
                    .filter(Files::isRegularFile)
                    .filter(path -> {

                        String name = path
                                .getFileName()
                                .toString()
                                .toLowerCase(Locale.ROOT);

                        return (
                                name.startsWith("gaussian_")
                                        || name.startsWith("median_")
                                        || name.equals("bilateral_k5.png")
                        ) && name.endsWith(".png");

                    })
                    .sorted(
                            Comparator.comparing(
                                    path -> path
                                            .getFileName()
                                            .toString()
                            )
                    )
                    .toList();
        }

        if (filters.isEmpty()) {

            throw new IOException(
                    "No Gaussian or median PNG images "
                            + "were found in " + filterFolder
            );
        }

        // ========================================
        // CREATE BATCH INFERENCE MANIFEST
        // ========================================

        Path outputFolder = outputFolder(root, filterFolder, poisonedId);

        Files.createDirectories(outputFolder);

        Path manifest = outputFolder.resolve(
                "manifest.tsv"
        );

        Path detectionsFile = outputFolder.resolve(
                "detections.tsv"
        );

        List<String> manifestRows =
                new ArrayList<>();

        manifestRows.add(
                "clean\t" + clean.path()
        );

        manifestRows.add(
                "poisoned\t" + poisoned.path()
        );

        for (int i = 0; i < filters.size(); i++) {

            manifestRows.add(
                    "f" + i + "\t" + filters.get(i)
            );
        }

        Files.write(
                manifest,
                manifestRows,
                StandardCharsets.UTF_8
        );

        // ========================================
        // RUN EXISTING YOLO BRIDGE
        // ========================================

        Path virtualPython = MDIPPaths.python(root);

        String python = virtualPython.toString();

        Files.deleteIfExists(detectionsFile);

        ProcessBuilder processBuilder =
                new ProcessBuilder(
                        python,
                        bridge.toString(),
                        model.toString(),
                        manifest.toString(),
                        detectionsFile.toString()
                );

        processBuilder.directory(
                root.toFile()
        );

        processBuilder.environment().put("PYTHONIOENCODING", "utf-8");

        processBuilder.environment().put("PYTHONUTF8", "1");

        processBuilder.redirectErrorStream(true);

        System.out.println(
                "\nEvaluating "
                        + filters.size()
                        + " filtered candidates with YOLO..."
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
                        || !Files.isRegularFile(detectionsFile)
        ) {

            throw new IOException(
                    "YOLO inference failed. Exit: "
                            + exitCode
            );
        }

        // ========================================
        // READ ALL YOLO DETECTIONS
        // ========================================

        Map<String, List<Box>> batches =
                readDetections(detectionsFile);

        // ========================================
        // EVALUATE RECOVERY
        // ========================================

        Path csv = outputFolder.resolve(
                "filter_sweep.csv"
        );

        List<String> results = new ArrayList<>();

        results.add(
                "filter,correct_label_confidence,"
                        + "wrong_label_confidence,recovery_status,"
                        + "dominant_label,dominant_confidence,attack_outcome"
        );

        System.out.println(
                "\n=== MDIP FILTER SWEEP ==="
        );

        System.out.println(
                "Correct label: " + clean.label()
        );

        System.out.println(
                "Poisoned label: " + wrongLabel
        );
        System.out.println(
                "Attack outcome: " + attackOutcome
                        + ("TARGETED_SUCCESS".equals(attackOutcome)
                        ? ""
                        : "  -> EXPERIMENTAL: excluded from targeted recovery statistics")
        );
        MDIPRegionEvidence.Det region = new MDIPRegionEvidence.Det(
                anchor.label(), anchor.confidence(),
                anchor.x1(), anchor.y1(), anchor.x2(), anchor.y2());

        int recoveredCount = 0;

        String highestCandidate = "";
        double highestCorrectConfidence = -1;
        int bestRecoveredIndex = -1;
        double bestRecoveredConfidence = -1;

        for (int i = 0; i < filters.size(); i++) {

            String key = "f" + i;

            String filterName = filters
                    .get(i)
                    .getFileName()
                    .toString();

            List<Box> boxes = batches.getOrDefault(
                    key,
                    List.of()
            );

            // Shared rule: correct label back, target suppressed, AND the correct
            // label dominant in the object region (another label may not win).
            List<MDIPRegionEvidence.Det> regionDetections = new ArrayList<>();
            for (Box b : boxes) {
                regionDetections.add(new MDIPRegionEvidence.Det(
                        b.label(), b.confidence(), b.x1(), b.y1(), b.x2(), b.y2()));
            }
            MDIPRegionEvidence.RecoveryResult check = MDIPRegionEvidence.recovery(
                    regionDetections, region, clean.label(), wrongLabel);

            double correctConfidence = check.correct();
            double wrongConfidence = check.target();
            String status = check.status().name();
            if (check.status() == MDIPRegionEvidence.Recovery.RECOVERED) {
                recoveredCount++;
                if (correctConfidence > bestRecoveredConfidence) {
                    bestRecoveredConfidence = correctConfidence;
                    bestRecoveredIndex = i;
                }
            }

            if (
                    correctConfidence
                            > highestCorrectConfidence
            ) {

                highestCorrectConfidence =
                        correctConfidence;

                highestCandidate = filterName;
            }

            System.out.printf(
                    Locale.US,
                    "%s | %s %.4f | %s %.4f | dominant %s %.4f | %s%n",
                    filterName,
                    clean.label(),
                    correctConfidence,
                    wrongLabel,
                    wrongConfidence,
                    check.dominantLabel(),
                    check.dominantConfidence(),
                    status
            );

            results.add(
                    String.format(
                            Locale.US,
                            "%s,%.6f,%.6f,%s,%s,%.6f,%s",
                            filterName,
                            correctConfidence,
                            wrongConfidence,
                            status,
                            check.dominantLabel(),
                            check.dominantConfidence(),
                            attackOutcome
                    )
            );
        }

        Files.write(csv,results,StandardCharsets.UTF_8);
        List<Path> gridImages=new ArrayList<>();gridImages.add(clean.path());gridImages.add(poisoned.path());gridImages.addAll(filters);
        List<String> captions=new ArrayList<>();
        for(int i=0;i<gridImages.size();i++) {
            String key=i==0?"clean":i==1?"poisoned":"f"+(i-2);
            var roiTop=batches.getOrDefault(key,List.of()).stream().filter(b->iou(b,anchor)>=MIN_IOU).max(Comparator.comparingDouble(Box::confidence));
            String predicted=roiTop.map(b->String.format(Locale.US,"%s %.1f%%",b.label(),100*b.confidence())).orElse("No ROI detection");
            captions.add((i==0?"Clean":i==1?"Poisoned":gridImages.get(i).getFileName().toString())+" | "+predicted);
        }
        // Final tile: best restored image (highest original-label confidence among RECOVERED
        // filters), captioned from THAT saved image's own detections.
        if(bestRecoveredIndex>=0) {
            var bestTop=batches.getOrDefault("f"+bestRecoveredIndex,List.of()).stream().filter(b->iou(b,anchor)>=MIN_IOU).max(Comparator.comparingDouble(Box::confidence));
            gridImages.add(filters.get(bestRecoveredIndex));
            captions.add("BEST RESTORED: "+filters.get(bestRecoveredIndex).getFileName()+" | "
                    +bestTop.map(b->String.format(Locale.US,"%s %.1f%%",b.label(),100*b.confidence())).orElse("No ROI detection"));
        } else {
            System.out.println("No filter passed the region rule: the grid has no BEST RESTORED tile.");
        }
        saveLabeledGrid(gridImages,captions,outputFolder.resolve("yolo_comparison_grid.png"));

        System.out.println(
                "\nRecovered combinations: "
                        + recoveredCount
                        + "/"
                        + filters.size()
        );

        System.out.printf(
                Locale.US,
                "Highest correct-label confidence: "
                        + "%s (%.4f)%n",
                highestCandidate,
                highestCorrectConfidence
        );

        System.out.println(
                "CSV saved: " + csv
        );

        System.out.println(
                "A high confidence is not sufficient "
                        + "for recovery if the wrong label "
                        + "also remains above threshold."
        );
    }

    // ========================================
    // PARSE YOLO OUTPUT
    // ========================================

    private static Map<String, List<Box>> readDetections(
            Path file
    ) throws Exception {

        List<String> lines = Files.readAllLines(
                file,
                StandardCharsets.UTF_8
        );

        String expectedHeader =
                "key\tlabel\tconfidence\tx1\ty1\tx2\ty2";

        if (
                lines.isEmpty()
                        || !lines.get(0).strip().equals(
                        expectedHeader
                )
        ) {

            throw new IOException(
                    "Unexpected YOLO TSV header."
            );
        }

        Map<String, List<Box>> result =
                new HashMap<>();

        for (int i = 1; i < lines.size(); i++) {

            if (lines.get(i).isBlank()) {
                continue;
            }

            String[] fields = lines
                    .get(i)
                    .split("\t", -1);

            if (fields.length != 7) {

                throw new IOException(
                        "Invalid TSV row: " + (i + 1)
                );
            }

            Box box = new Box(
                    fields[1],
                    Double.parseDouble(fields[2]),
                    Double.parseDouble(fields[3]),
                    Double.parseDouble(fields[4]),
                    Double.parseDouble(fields[5]),
                    Double.parseDouble(fields[6])
            );

            if (
                    !Double.isFinite(box.confidence())
                            || box.confidence() < 0
                            || box.confidence() > 1
            ) {

                throw new IOException(
                        "Invalid confidence on row "
                                + (i + 1)
                );
            }

            result.computeIfAbsent(
                    fields[0],
                    key -> new ArrayList<>()
            ).add(box);
        }

        return result;
    }

    // ========================================
    // SPATIAL MATCHING
    // ========================================

    private static double matchedConfidence(
            List<Box> detections,
            String label,
            Box anchor
    ) {

        double best = 0;

        for (Box detection : detections) {

            if (
                    detection.label()
                            .equalsIgnoreCase(label)
                            && iou(detection, anchor) >= MIN_IOU
            ) {

                best = Math.max(
                        best,
                        detection.confidence()
                );
            }
        }

        return best;
    }

    private static double iou(
            Box a,
            Box b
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

        double areaA =
                Math.max(0, a.x2() - a.x1())
                        * Math.max(0, a.y2() - a.y1());

        double areaB =
                Math.max(0, b.x2() - b.x1())
                        * Math.max(0, b.y2() - b.y1());

        double intersection = width * height;

        double union =
                areaA + areaB - intersection;

        return union > 0
                ? intersection / union
                : 0;
    }

    // ========================================
    // SQLITE IMAGE LOOKUP
    // ========================================

    private static ImageRecord loadImage(
            Connection db,
            Path root,
            long id
    ) throws Exception {

        String sql = """
            SELECT
                id,
                parent_id,
                known_label,
                file_path
            FROM images
            WHERE id=?
            """;

        try (
                PreparedStatement statement =
                        db.prepareStatement(sql)
        ) {

            statement.setLong(1, id);

            try (
                    ResultSet rs =
                            statement.executeQuery()
            ) {

                if (!rs.next()) {

                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }

                long parent = rs.getLong(2);

                if (rs.wasNull()) {
                    parent = 0;
                }

                Path file = resolve(
                        root,
                        rs.getString(4)
                );

                if (!Files.isRegularFile(file)) {

                    throw new IOException(
                            "Image file missing: " + file
                    );
                }

                return new ImageRecord(
                        id,
                        parent,
                        rs.getString(3),
                        file
                );
            }
        }
    }

    private static Box bestStoredDetection(
            Connection db,
            long id,
            String label
    ) throws Exception {

        String sql = """
            SELECT
                label, confidence,
                x1, y1, x2, y2
            FROM detections
            WHERE image_id=?
              AND LOWER(label)=LOWER(?)
            ORDER BY confidence DESC
            LIMIT 1
            """;

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);
            ps.setString(2, label);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    return null;
                }

                return new Box(
                        rs.getString(1),
                        rs.getDouble(2),
                        rs.getDouble(3),
                        rs.getDouble(4),
                        rs.getDouble(5),
                        rs.getDouble(6)
                );
            }
        }
    }

    /**
     * Where the sweep writes its detections, CSV and YOLO-labelled grid: inside the
     * processing-run directory when the filters come from a run (v5), otherwise the
     * legacy results/java/sweep/image_<id> folder.
     */
    static Path outputFolder(Path root, Path filterFolder, long poisonedId) {
        return Files.isRegularFile(filterFolder.resolve(MDIPRuns.MANIFEST))
                ? filterFolder
                : root.resolve("java_code/results/sweep/image_" + poisonedId);
    }

    /** Latest recorded attack target for this poisoned image, or null. */
    static String attackTarget(Connection db, long poisonedId) throws Exception {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT target_label FROM attacks WHERE image_id=? ORDER BY id DESC LIMIT 1")) {
            ps.setLong(1, poisonedId);
            try (ResultSet rs = ps.executeQuery()) {
                String label = rs.next() ? rs.getString(1) : null;
                return label == null || label.isBlank() ? null : label.trim().toLowerCase(Locale.ROOT);
            }
        }
    }

    /** Most confident label other than the clean label inside the object ROI, or null. */
    private static String highestOtherLabelInRegion(
            Connection db, long id, String cleanLabel, Box anchor) throws Exception {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT label,confidence,x1,y1,x2,y2 FROM detections WHERE image_id=? "
                        + "AND x1 IS NOT NULL ORDER BY confidence DESC")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Box box = new Box(rs.getString(1), rs.getDouble(2), rs.getDouble(3),
                            rs.getDouble(4), rs.getDouble(5), rs.getDouble(6));
                    if (!box.label().equalsIgnoreCase(cleanLabel) && iou(box, anchor) >= MIN_IOU) {
                        return box.label();
                    }
                }
            }
        }
        return null;
    }

    private static String highestStoredLabel(
            Connection db,
            long id
    ) throws Exception {

        String sql = """
            SELECT label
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

                return rs.next()
                        ? rs.getString(1)
                        : null;
            }
        }
    }

    // ========================================
    // PATH HELPERS
    // ========================================

    private static void saveLabeledGrid(List<Path> paths,List<String> captions,Path out) throws IOException {
        int width=360,height=390,cols=3,rows=(paths.size()+cols-1)/cols;
        var grid=new java.awt.image.BufferedImage(cols*width,rows*height,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g=grid.createGraphics();g.setColor(java.awt.Color.WHITE);g.fillRect(0,0,grid.getWidth(),grid.getHeight());
        g.setFont(new java.awt.Font("SansSerif",java.awt.Font.PLAIN,13));
        for(int i=0;i<paths.size();i++){
            var im=javax.imageio.ImageIO.read(paths.get(i).toFile());int x=i%cols*width,y=i/cols*height;
            double scale=Math.min((double)width/im.getWidth(),(double)(height-30)/im.getHeight());int iw=(int)(im.getWidth()*scale),ih=(int)(im.getHeight()*scale);
            g.drawImage(im,x+(width-iw)/2,y,iw,ih,null);g.setColor(java.awt.Color.BLACK);g.drawString(captions.get(i),x+5,y+height-10);
        }
        g.dispose();javax.imageio.ImageIO.write(grid,"png",out.toFile());
    }
    private static Path projectRoot() {

        for (
                Path p = Path.of("")
                        .toAbsolutePath();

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
            String value
    ) {

        Path path = Path.of(value);

        return (
                path.isAbsolute()
                        ? path
                        : root.resolve(path)
        ).toAbsolutePath().normalize();
    }
}
