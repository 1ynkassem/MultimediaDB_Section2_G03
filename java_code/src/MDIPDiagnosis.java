import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MDIP Part 3 — Java-first, two-signal adversarial-anomaly diagnosis.
 * Requires an existing MDIPDatabase and python_code/bridge/yolo_batch.py.
 * Java computes CBIR and defensive probes; Python performs YOLO inference only.
 *
 * IMPORTANT: A FLAGGED decision is an experimental anomaly indicator,
 * not proof that an unknown image was adversarially modified.
 */
public final class MDIPDiagnosis {

    // Preliminary thresholds. Calibrate with multiple clean/poisoned images.
    private static final double CBIR_MIN = 0.970;
    private static final double ALIGNED_MAX_MAE = 16.0; // RGB 0..255, pixels aligned
    private static final double YOLO_MIN = 0.25;
    private static final double IOU_MIN = 0.30;
    private static final int MEDIAN_SIZE = 7;

    private record Stored(long id, String knownLabel, Path file) {}
    private record Match(Stored image, double similarity, double mae) {}
    record Det(String label, double conf, double[] box) {}
    private record Decision(String verdict, String reason, boolean cbirDisagreement,
                            boolean mildRecovery, boolean medianRecovery) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            help();
            return;
        }
        Path root = findRoot();
        Path sqlite = root.resolve("java_code/database/mdip.sqlite");
        if (!Files.isRegularFile(sqlite)) {
            throw new IOException("Missing SQLite database: " + sqlite);
        }

        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + sqlite)) {
            try (Statement s = db.createStatement()) {
                s.execute("PRAGMA foreign_keys = ON");
            }
            createTable(db);

            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "diagnose" -> {
                    if (args.length != 2 && args.length != 3) { help(); return; }
                    long imageId = Long.parseLong(args[1]);
                    Path model = args.length == 3
                            ? resolve(root, args[2]) : findExistingModel(root);
                    diagnose(db, root, imageId, model);
                }
                case "reference" -> {
                    if (args.length != 2) { help(); return; }
                    long imageId = Long.parseLong(args[1]);
                    Stored input = imageById(db, root, imageId);
                    Match match = cleanAncestorOrClosest(db, root, input, load(input.file()));
                    if (match == null) {
                        System.out.println("REFERENCE_UNAVAILABLE: image " + imageId);
                    } else {
                        System.out.printf(Locale.US,
                                "REFERENCE_SELECTED: image=%d clean_reference=%d cbir=%.5f mae=%.3f%n",
                                imageId, match.image().id(), match.similarity(), match.mae());
                    }
                }
                case "restore-external" -> {
                    if (args.length != 3 || !List.of("preview","commit").contains(args[2])) { help(); return; }
                    restoreExternal(db, root, Long.parseLong(args[1]), findExistingModel(root), args[2].equals("commit"));
                }
                case "evaluate-unseen" -> {
                    if (args.length != 3) { help(); return; }
                    evaluateUnseen(db, root, resolve(root,args[1]), resolve(root,args[2]),findExistingModel(root));
                }
                case "evaluate-known" -> {
                    if (args.length != 3) { help(); return; }
                    evaluateKnown(db, root, resolve(root,args[1]), resolve(root,args[2]),findExistingModel(root));
                }
                case "show" -> {
                    if (args.length != 2) { help(); return; }
                    show(db, Long.parseLong(args[1]));
                }
                case "flagged" -> {
                    if (args.length != 1) { help(); return; }
                    flagged(db);
                }
                default -> help();
            }
        }
    }

    private static void help() {
        System.out.println("MDIPDiagnosis usage:");
        System.out.println("  diagnose <imageId> [model.pt]");
        System.out.println("  reference <imageId>     (read-only clean reference check)");
        System.out.println("  show <imageId>");
        System.out.println("  flagged");
        System.out.println("  restore-external <imageId> preview|commit");
        System.out.println("  evaluate-unseen <manifest.tsv> <output.tsv>   (unfamiliar images: class path)");
        System.out.println("  evaluate-known  <manifest.tsv> <output.tsv>   (clean originals in the database: aligned path)");
    }

    private static Path findRoot() {
        for (Path p = Path.of("").toAbsolutePath().normalize();
             p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve(MDIPPaths.MARKER))) return p;
        }
        throw new IllegalStateException("Run inside the MDIP repository (java_code/pom.xml not found).");
    }

    private static Path resolve(Path root, String filename) {
        Path p = Path.of(filename);
        return (p.isAbsolute() ? p : root.resolve(p)).toAbsolutePath().normalize();
    }

    private static Path findExistingModel(Path root) throws IOException {
        for (String name : List.of(MDIPPaths.MODEL, "attack/attack/yolov8n.pt", "attack/yolov8n.pt",
                "yolov8n.pt", "detection/yolov8n.pt", "models/yolov8n.pt")) {
            Path file = root.resolve(name);
            if (Files.isRegularFile(file)) return file;
        }
        throw new IOException("Cannot locate yolov8n.pt. Use: diagnose <id> <model.pt>");
    }

    static void createTable(Connection db) throws SQLException {
        try (Statement s = db.createStatement()) {
            s.execute("""
                CREATE TABLE IF NOT EXISTS diagnoses (
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  image_id INTEGER NOT NULL REFERENCES images(id),
                  reference_image_id INTEGER REFERENCES images(id),
                  model_file TEXT,
                  cbir_similarity REAL,
                  pixel_mae REAL,
                  reference_label TEXT,
                  reference_confidence REAL,
                  input_label TEXT,
                  input_confidence REAL,
                  gaussian_label TEXT,
                  gaussian_confidence REAL,
                  median_label TEXT,
                  median_confidence REAL,
                  signal_cbir_disagreement INTEGER NOT NULL DEFAULT 0,
                  signal_mild_recovery INTEGER NOT NULL DEFAULT 0,
                  signal_median_recovery INTEGER NOT NULL DEFAULT 0,
                  verdict TEXT NOT NULL,
                  reason TEXT NOT NULL,
                  high_frequency_energy REAL,
                  created_at TEXT NOT NULL
                )
                """);
            s.execute("CREATE INDEX IF NOT EXISTS idx_diagnoses_image ON diagnoses(image_id, id)");
            boolean hasEnergy=false;
            try(var columns=s.executeQuery("PRAGMA table_info(diagnoses)")){while(columns.next())if(columns.getString("name").equals("high_frequency_energy"))hasEnergy=true;}
            if(!hasEnergy)s.execute("ALTER TABLE diagnoses ADD COLUMN high_frequency_energy REAL");
            // v4: box of the diagnosed object region, so restoration uses the same object.
            java.util.Set<String> cols=new java.util.HashSet<>();
            try(var columns=s.executeQuery("PRAGMA table_info(diagnoses)")){while(columns.next())cols.add(columns.getString("name").toLowerCase(Locale.ROOT));}
            for(String c:new String[]{"input_x1","input_y1","input_x2","input_y2"})
                if(!cols.contains(c))s.execute("ALTER TABLE diagnoses ADD COLUMN "+c+" REAL");
        }
    }

    /** Store the box of the diagnosed region on the latest diagnosis of the image. */
    private static void saveInputBox(Connection db,long imageId,Det input) throws SQLException {
        if(input==null||input.box()==null)return;
        try(var p=db.prepareStatement("UPDATE diagnoses SET input_x1=?,input_y1=?,input_x2=?,input_y2=? WHERE id=(SELECT MAX(id) FROM diagnoses WHERE image_id=?)")){
            for(int i=0;i<4;i++)p.setDouble(i+1,input.box()[i]);
            p.setLong(5,imageId);p.executeUpdate();
        }
    }

    private static Stored imageById(Connection db, Path root, long id)
            throws SQLException, IOException {
        try (PreparedStatement p = db.prepareStatement(
                "SELECT known_label, file_path FROM images WHERE id=?")) {
            p.setLong(1, id);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("No image with ID " + id);
                Path file = resolve(root, r.getString("file_path"));
                if (!Files.isRegularFile(file)) throw new IOException("Missing image: " + file);
                return new Stored(id, r.getString("known_label"), file);
            }
        }
    }

    private static Match closestClean(Connection db, Path root, Stored input,
                                      BufferedImage query) throws Exception {
        double[] queryHistogram = histogram(query);
        Match best = null;
        try (PreparedStatement ps = db.prepareStatement(

                "SELECT i.id, i.known_label, i.file_path " +
                        "FROM images i " +
                        "WHERE i.status='clean' " +
                        "AND i.id<>? " +
                        "AND NOT EXISTS (SELECT 1 FROM gui_auto_label_audit a WHERE a.image_id=i.id AND a.human_confirmed=0) " +
                        "AND EXISTS (SELECT 1 FROM detections d WHERE d.image_id=i.id AND lower(d.label)=lower(i.known_label) AND d.confidence>=0.25) " +
                        "AND NOT EXISTS ( " +
                        "  SELECT 1 FROM clean_control_pairs cp " +
                        "  WHERE cp.control_image_id=i.id " +
                        ")"
        )) {
            ps.setLong(1, input.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String label = rs.getString("known_label");
                    if (label == null || label.isBlank()) continue;
                    Path candidateFile = resolve(root, rs.getString("file_path"));
                    if (!Files.isRegularFile(candidateFile)) continue;
                    BufferedImage candidate = load(candidateFile);
                    // Pixel alignment matters for object-level YOLO box comparisons.
                    if (candidate.getWidth() != query.getWidth() ||
                            candidate.getHeight() != query.getHeight()) continue;
                    double similarity = intersection(queryHistogram, histogram(candidate));
                    double mae = pixelMae(query, candidate);
                    if (best == null || similarity > best.similarity() ||
                            (similarity == best.similarity() && mae < best.mae())) {
                        best = new Match(new Stored(rs.getLong("id"), label, candidateFile),
                                similarity, mae);
                    }
                }
            }
        }
        return best;
    }

    /**
     * Provenance-first reference resolution. A known recorded parent/ancestor is
     * stronger evidence than a similar-looking unrelated image from CBIR.
     * For records with no parents, retain the original CBIR fallback.
     * An incomplete/cyclic lineage or an unaligned clean ancestor is NOT
     * silently replaced by an unrelated image; diagnosis may be INCONCLUSIVE.
     */
    private static Match cleanAncestorOrClosest(Connection db, Path root,
                                                 Stored input, BufferedImage query)
            throws Exception {
        java.util.Set<Long> visited = new java.util.HashSet<>();
        long cursor = input.id();
        boolean hasRecordedParent = false;
        while (true) {
            if (!visited.add(cursor)) {
                System.out.println("REFERENCE_INVALID: cycle in recorded image lineage.");
                return null;
            }
            Long parent;
            try (PreparedStatement ps = db.prepareStatement(
                    "SELECT parent_id FROM images WHERE id=?")) {
                ps.setLong(1, cursor);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        System.out.println("REFERENCE_INVALID: missing lineage record " + cursor);
                        return null;
                    }
                    parent = rs.getObject(1) == null ? null : rs.getLong(1);
                }
            }
            if (parent == null) break;
            hasRecordedParent = true;
            String status;
            try (PreparedStatement ps = db.prepareStatement(
                    "SELECT status FROM images WHERE id=?")) {
                ps.setLong(1, parent);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        System.out.println("REFERENCE_INVALID: parent image " + parent + " is missing.");
                        return null;
                    }
                    status = rs.getString(1);
                }
            }
            if ("clean".equalsIgnoreCase(status)) {
                Stored ancestor = imageById(db, root, parent);
                BufferedImage reference = load(ancestor.file());
                if (reference.getWidth() != query.getWidth() ||
                        reference.getHeight() != query.getHeight()) {
                    System.out.println("REFERENCE_INVALID: recorded clean parent " + parent +
                            " has different image dimensions; re-align before diagnosis.");
                    return null;
                }
                return new Match(ancestor, intersection(histogram(query), histogram(reference)),
                        pixelMae(query, reference));
            }
            cursor = parent;
        }
        if (hasRecordedParent) {
            System.out.println("REFERENCE_INVALID: recorded ancestry has no clean original.");
            return null;
        }
        // This image has no parent: use the original discovery workflow.
        return closestClean(db, root, input, query);
    }

    // 8 bins per R, G, B => joint 8*8*8 = 512 bins, L1 normalized.
    private static double[] histogram(BufferedImage image) {
        double[] bins = new double[512];
        int w = image.getWidth(), h = image.getHeight();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int rgb = image.getRGB(x, y);
            int r = (rgb >>> 16) & 255, g = (rgb >>> 8) & 255, b = rgb & 255;
            int index = ((r >>> 5) * 8 + (g >>> 5)) * 8 + (b >>> 5);
            bins[index]++;
        }
        double n = (double) w * h;
        for (int i = 0; i < bins.length; i++) bins[i] /= n;
        return bins;
    }

    private static double intersection(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += Math.min(a[i], b[i]);
        return s;
    }

    private static double pixelMae(BufferedImage a, BufferedImage b) {
        double sum = 0;
        int w = a.getWidth(), h = a.getHeight();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int p = a.getRGB(x, y), q = b.getRGB(x, y);
            sum += Math.abs(((p >>> 16) & 255) - ((q >>> 16) & 255));
            sum += Math.abs(((p >>> 8) & 255) - ((q >>> 8) & 255));
            sum += Math.abs((p & 255) - (q & 255));
        }
        return sum / (3.0 * w * h);
    }

    private static BufferedImage load(Path path) throws IOException {
        BufferedImage result = ImageIO.read(path.toFile());
        if (result == null) throw new IOException("Not a readable image: " + path);
        return result;
    }

    private static BufferedImage rgbCopy(BufferedImage source) {
        BufferedImage result = new BufferedImage(source.getWidth(), source.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        var g = result.createGraphics();
        try { g.drawImage(source, 0, 0, null); } finally { g.dispose(); }
        return result;
    }

    private static BufferedImage gaussian3(BufferedImage src) {
        // 3x3, sigma=1.0, normalized weights. Mild stability probe.
        float[] k = new float[9];
        double total = 0;
        for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
            double val = Math.exp(-(dx * dx + dy * dy) / 2.0);
            k[(dy + 1) * 3 + dx + 1] = (float) val;
            total += val;
        }
        for (int i = 0; i < k.length; i++) k[i] /= (float) total;
        return new ConvolveOp(new Kernel(3, 3, k), ConvolveOp.EDGE_NO_OP, null)
                .filter(rgbCopy(src), null);
    }

    private static BufferedImage median7(BufferedImage src) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        int w = src.getWidth(), h = src.getHeight();
        int[] rr = new int[49], gg = new int[49], bb = new int[49];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int index = 0;
            for (int dy = -3; dy <= 3; dy++) for (int dx = -3; dx <= 3; dx++) {
                int yy = Math.max(0, Math.min(h - 1, y + dy));
                int xx = Math.max(0, Math.min(w - 1, x + dx));
                int rgb = src.getRGB(xx, yy);
                rr[index] = (rgb >>> 16) & 255;
                gg[index] = (rgb >>> 8) & 255;
                bb[index] = rgb & 255;
                index++;
            }
            Arrays.sort(rr); Arrays.sort(gg); Arrays.sort(bb);
            out.setRGB(x, y, (rr[24] << 16) | (gg[24] << 8) | bb[24]);
        }
        return out;
    }

    private static Path preexistingFilter(Connection db, Path root, long id,
                                          String pipeline, String operation) throws SQLException {
        String sql = """
            SELECT output_path FROM processing_events
            WHERE source_image_id=? AND pipeline=? AND operation=?
            ORDER BY id DESC LIMIT 1
            """;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setLong(1, id); ps.setString(2, pipeline); ps.setString(3, operation);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Path path = resolve(root, rs.getString(1));
                    if (Files.isRegularFile(path)) return path;
                }
            }
        } catch (SQLException e) {
            // Old database without processing_events: fall back to a Java probe.
            if (!e.getMessage().toLowerCase(Locale.ROOT).contains("no such table")) throw e;
        }
        return null;
    }

    private static Map<String, List<Det>> runYolo(Path root, Path model,
                                                  Map<String, Path> inputs, Path output) throws Exception {
        Path bridge = root.resolve("python_code/bridge/yolo_batch.py");
        if (!Files.isRegularFile(bridge)) throw new IOException("Missing bridge: " + bridge);
        if (!Files.isRegularFile(model)) throw new IOException("Missing weights: " + model);
        Path python = MDIPPaths.python(root);
        Path manifest = output.resolve("manifest.tsv");
        Path detections = output.resolve("detections.tsv");
        List<String> rows = new ArrayList<>();
        for (Map.Entry<String, Path> entry : inputs.entrySet()) {
            rows.add(entry.getKey() + "\t" + entry.getValue().toAbsolutePath());
        }
        Files.write(manifest, rows, StandardCharsets.UTF_8);
        ProcessBuilder pb = new ProcessBuilder(python.toString(), bridge.toString(),
                model.toString(), manifest.toString(), detections.toString());
        pb.directory(root.toFile());
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");
        pb.redirectErrorStream(true);
        System.out.println("Running YOLO inference on " + inputs.size() + " images...");
        Process process = pb.start();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        System.out.print(stdout);
        if (exit != 0) throw new IOException("YOLO bridge failed (exit=" + exit + ").");
        return readDetections(detections);
    }

    private static Map<String, List<Det>> readDetections(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).strip().equals(
                "key\tlabel\tconfidence\tx1\ty1\tx2\ty2")) {
            throw new IOException("Unexpected YOLO TSV header in " + file);
        }
        Map<String, List<Det>> map = new HashMap<>();
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) continue;
            String[] c = lines.get(i).split("\t", -1);
            if (c.length != 7) throw new IOException("Invalid YOLO TSV line " + (i + 1));
            Det d = new Det(c[1], Double.parseDouble(c[2]), new double[] {
                    Double.parseDouble(c[3]), Double.parseDouble(c[4]),
                    Double.parseDouble(c[5]), Double.parseDouble(c[6])});
            map.computeIfAbsent(c[0], k -> new ArrayList<>()).add(d);
        }
        return map;
    }

    private static Det bestOfLabel(List<Det> boxes, String label) {
        return boxes.stream().filter(d -> d.label().equalsIgnoreCase(label))
                .max(Comparator.comparingDouble(Det::conf)).orElse(null);
    }

    private static Det bestInRegion(List<Det> boxes, Det anchor) {
        return boxes.stream().filter(d -> iou(d.box(), anchor.box()) >= IOU_MIN)
                .max(Comparator.comparingDouble(Det::conf)).orElse(null);
    }

    private static double iou(double[] a, double[] b) {
        double w = Math.max(0, Math.min(a[2], b[2]) - Math.max(a[0], b[0]));
        double h = Math.max(0, Math.min(a[3], b[3]) - Math.max(a[1], b[1]));
        double areaA = Math.max(0, a[2] - a[0]) * Math.max(0, a[3] - a[1]);
        double areaB = Math.max(0, b[2] - b[0]) * Math.max(0, b[3] - b[1]);
        double union = areaA + areaB - w * h;
        return union <= 0 ? 0 : w * h / union;
    }

    private static String label(Det d) { return d == null ? "none" : d.label(); }
    private static double conf(Det d) { return d == null ? 0.0 : d.conf(); }

    static MDIPRegionEvidence.Det asRegion(Det d) {
        return d == null ? null : new MDIPRegionEvidence.Det(d.label(), d.conf(), d.box()[0], d.box()[1], d.box()[2], d.box()[3]);
    }

    static List<MDIPRegionEvidence.Det> asRegion(List<Det> ds) {
        List<MDIPRegionEvidence.Det> out = new ArrayList<>();
        for (Det d : ds) out.add(asRegion(d));
        return out;
    }

    static double highFrequencyEnergy(BufferedImage im) {
        // Mean squared normalized grayscale Laplacian; no edge threshold or verdict weight.
        double total=0;long n=0;
        for(int y=1;y<im.getHeight()-1;y++)for(int x=1;x<im.getWidth()-1;x++) {
            double d=(luma(im.getRGB(x-1,y))+luma(im.getRGB(x+1,y))+luma(im.getRGB(x,y-1))+luma(im.getRGB(x,y+1))-4*luma(im.getRGB(x,y)))/255.0;
            total+=d*d;n++;
        }
        return n==0?0:total/n;
    }
    private static double luma(int rgb){return .299*((rgb>>>16)&255)+.587*((rgb>>>8)&255)+.114*(rgb&255);}
    private static void printDecisionRule(){
        System.out.println("DECISION RULE (heuristic, not proof):");
        System.out.println("Aligned path: histogram intersection >= 0.970, RGB MAE <=16, reference/input confidence >=0.25, ROI IoU >=0.30. FLAGGED = visual/detector disagreement AND Gaussian or median recovers reference label; mismatch alone = REVIEW; agreement = NOT_FLAGGED; inadequate evidence = INCONCLUSIVE.");
        System.out.println("Class path: >=2 classes, >=2 distinct exemplars in winning class, mean top-3 histogram intersection >=0.35, margin >=0.05. FLAGGED = reliable class disagreement AND at least one Gaussian/median ROI recovery; disagreement alone or agreement without both probe confirmations = REVIEW; agreement with both = NOT_FLAGGED; unreliable vote/detection = INCONCLUSIVE. Confidence >=0.25, ROI IoU >=0.30.");
        System.out.println("High-frequency energy is logged for analysis, not a threshold or a vote.");
    }
    private static void diagnose(Connection db, Path root, long imageId, Path model)
            throws Exception {
        Stored input = imageById(db, root, imageId);
        BufferedImage original = load(input.file());
        printDecisionRule();
        Match ref = cleanAncestorOrClosest(db, root, input, original);
        if (ref == null || ref.similarity() < CBIR_MIN || ref.mae() > ALIGNED_MAX_MAE) {
            if (!hasParent(db, imageId)) {
                diagnoseClass(db, root, input, original, model);
                return;
            }
            String why = ref == null ? "No usable clean reference (recorded ancestry may be invalid, or CBIR could not find an aligned match)."
                    : String.format(Locale.US,
                    "Closest clean reference is not reliable (CBIR %.5f; pixel MAE %.3f).",
                    ref.similarity(), ref.mae());
            saveDiagnosis(db, imageId, ref, model, null, null, null, null,
                    new Decision("INCONCLUSIVE", why, false, false, false), highFrequencyEnergy(original));
            System.out.println("DIAGNOSIS: INCONCLUSIVE — " + why);
            System.out.println("Verify lineage, image dimensions and clean reference, then retry.");
            return;
        }

        Path out = root.resolve("java_code/results/diagnosis/image_" + imageId);
        Map<String, List<Det>> preds = alignedProbes(root, model, ref.image().file(), input.file(), original, out);
        Aligned a = alignedDecision(ref, preds);
        Det anchor = a.anchor();
        if (anchor == null || anchor.conf() < YOLO_MIN) {
            saveDiagnosis(db, imageId, ref, model, anchor, null, null, null, a.decision(), highFrequencyEnergy(original));
            System.out.println("DIAGNOSIS: INCONCLUSIVE — " + a.decision().reason());
            return;
        }
        Det inputDet = a.inputDet(), gaussianDet = a.gaussianDet(), medianDet = a.medianDet();
        Decision decision = a.decision();
        String verdict = decision.verdict();
        boolean mismatch = decision.cbirDisagreement(), gaussianRecovered = decision.mildRecovery(),
                medianRecovered = decision.medianRecovery();
        String reason = decision.reason();
        db.setAutoCommit(false);
        try {
            saveDiagnosis(db, imageId, ref, model, anchor, inputDet, gaussianDet,
                    medianDet, decision, highFrequencyEnergy(original));
            saveDetections(db, imageId, preds.getOrDefault("input", List.of()));
            if (verdict.equals("FLAGGED") && !hasParent(db,imageId)) {
                try(var p=db.prepareStatement("UPDATE images SET status='flagged' WHERE id=? AND status='clean'")){p.setLong(1,imageId);p.executeUpdate();}
            }
            db.commit();
        } catch (Exception e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(true);
        }
        printAligned(imageId, ref, anchor, inputDet, gaussianDet, medianDet, mismatch, gaussianRecovered, medianRecovered, verdict, reason, out);
    }

    // ------------------------------------------------------------------ aligned path, shared (V5)
    private record Aligned(Det anchor, Det inputDet, Det gaussianDet, Det medianDet, Decision decision) {}

    /** YOLO on the clean reference, the input and its Gaussian 3x3 / median 7x7 probes. */
    private static Map<String, List<Det>> alignedProbes(Path root, Path model, Path reference, Path inputFile,
                                                       BufferedImage original, Path out) throws Exception {
        Files.createDirectories(out);
        Path mildFile = out.resolve("gaussian3_sigma1.png");
        ImageIO.write(gaussian3(original), "png", mildFile.toFile());
        Path medianFile = out.resolve("median7.png");
        ImageIO.write(median7(original), "png", medianFile.toFile());
        Map<String, Path> images = new java.util.LinkedHashMap<>();
        images.put("reference", reference);
        images.put("input", inputFile);
        images.put("gaussian", mildFile);
        images.put("median7", medianFile);
        return runYolo(root, model, images, out);
    }

    /** The aligned decision rule (signals 1 and 2 against an aligned clean reference). */
    private static Aligned alignedDecision(Match ref, Map<String, List<Det>> preds) {
        Det anchor = bestOfLabel(preds.getOrDefault("reference", List.of()), ref.image().knownLabel());
        if (anchor == null || anchor.conf() < YOLO_MIN) {
            return new Aligned(anchor, null, null, null, new Decision("INCONCLUSIVE",
                    "The clean reference's stored label was not confirmed by YOLO at confidence >= " + YOLO_MIN + ".",
                    false, false, false));
        }
        Det inputDet = bestInRegion(preds.getOrDefault("input", List.of()), anchor);
        Det gaussianDet = bestInRegion(preds.getOrDefault("gaussian", List.of()), anchor);
        Det medianDet = bestInRegion(preds.getOrDefault("median7", List.of()), anchor);
        // Signal 1: visual near-duplicate, but YOLO calls the corresponding object something else.
        boolean mismatch = inputDet != null && inputDet.conf() >= YOLO_MIN &&
                !inputDet.label().equalsIgnoreCase(anchor.label());
        // Signal 2: the original class returns after a filtering perturbation.
        boolean gaussianRecovered = mismatch && gaussianDet != null &&
                gaussianDet.conf() >= YOLO_MIN &&
                gaussianDet.label().equalsIgnoreCase(anchor.label());
        boolean medianRecovered = mismatch && medianDet != null &&
                medianDet.conf() >= YOLO_MIN &&
                medianDet.label().equalsIgnoreCase(anchor.label());
        String verdict;
        String reason;
        if (mismatch && (gaussianRecovered || medianRecovered)) {
            verdict = "FLAGGED";
            reason = "CBIR agrees with clean reference, but detector label disagrees; " +
                    "the reference label returns under " +
                    (gaussianRecovered ? "Gaussian 3x3" : "median 7x7") + ".";
            if (!gaussianRecovered && medianRecovered) {
                reason += " Only strong median filtering recovered it; inspect for blur-induced artifacts.";
            }
        } else if (mismatch) {
            verdict = "REVIEW";
            reason = "Visual nearest-neighbor and YOLO disagree, but the filter probe " +
                    "did not independently recover the reference label.";
        } else if (inputDet == null || inputDet.conf() < YOLO_MIN) {
            verdict = "INCONCLUSIVE";
            reason = "No sufficiently confident object detection overlaps the clean reference ROI.";
        } else {
            verdict = "NOT_FLAGGED";
            reason = "YOLO agrees with the visual clean reference in the corresponding ROI.";
        }
        return new Aligned(anchor, inputDet, gaussianDet, medianDet,
                new Decision(verdict, reason, mismatch, gaussianRecovered, medianRecovered));
    }

    private static void printAligned(long imageId, Match ref, Det anchor, Det inputDet, Det gaussianDet, Det medianDet,
                                     boolean mismatch, boolean gaussianRecovered, boolean medianRecovered,
                                     String verdict, String reason, Path out) {
        System.out.println("\n=== MDIP AUTOMATIC DIAGNOSIS ===");
        System.out.println("Image ID: " + imageId + "; clean reference ID: " + ref.image().id());
        System.out.printf(Locale.US, "CBIR histogram intersection: %.5f%n", ref.similarity());
        System.out.printf(Locale.US, "Aligned RGB pixel MAE: %.3f / 255%n", ref.mae());
        System.out.printf(Locale.US, "Verified reference: %s (%.4f)%n", label(anchor), conf(anchor));
        System.out.printf(Locale.US, "YOLO input: %s (%.4f)%n", label(inputDet), conf(inputDet));
        System.out.printf(Locale.US, "After Gaussian probe: %s (%.4f)%n", label(gaussianDet), conf(gaussianDet));
        System.out.printf(Locale.US, "After median 7x7 probe: %s (%.4f)%n", label(medianDet), conf(medianDet));
        System.out.println("Signal 1, CBIR/YOLO mismatch: " + mismatch);
        System.out.println("Signal 2, mild Gaussian recovery: " + gaussianRecovered);
        System.out.println("Signal 2, median 7x7 recovery: " + medianRecovered);
        System.out.println("VERDICT: " + verdict);
        System.out.println("REASON: " + reason);
        System.out.println("Evidence saved in SQLite diagnoses table.");
        System.out.println("YOLO output and probes: " + out);
        System.out.println("WARNING: This is a heuristic anomaly flag, not adversarial proof.");
    }

    private static boolean hasParent(Connection db,long id) throws SQLException {
        try(var p=db.prepareStatement("SELECT parent_id FROM images WHERE id=?")) {
            p.setLong(1,id); try(var r=p.executeQuery()){return r.next() && r.getObject(1)!=null;}
        }
    }

    // Exclude automatically assigned/unreviewed labels, synthetic controls, query itself,
    // and (during evaluation) the source image and its near duplicates.
    private static List<MDIPClassCBIR.Example> gallery(Connection db,Path root,long queryId,
                                                      BufferedImage excluded) throws Exception {
        List<MDIPClassCBIR.Example> rows=new ArrayList<>();
        String sql="""
            SELECT i.id,i.known_label,i.file_path FROM images i
            WHERE i.status='clean' AND i.id<>? AND i.known_label<>'unknown'
              AND NOT EXISTS(SELECT 1 FROM clean_control_pairs c WHERE c.control_image_id=i.id)
              AND NOT EXISTS(SELECT 1 FROM gui_auto_label_audit a WHERE a.image_id=i.id AND a.human_confirmed=0)
              AND NOT EXISTS(SELECT 1 FROM diagnoses d WHERE d.image_id=i.id AND d.verdict='FLAGGED'
                AND d.id=(SELECT MAX(id) FROM diagnoses WHERE image_id=i.id))
              AND EXISTS(SELECT 1 FROM detections d WHERE d.image_id=i.id AND lower(d.label)=lower(i.known_label) AND d.confidence>=0.25)
            ORDER BY i.id
            """;
        double[] excludedBins=excluded==null?null:MDIPClassCBIR.histogram(excluded);
        try(var p=db.prepareStatement(sql)) {
            p.setLong(1,queryId);
            try(var r=p.executeQuery()) { while(r.next()) {
                Path file=resolve(root,r.getString(3)); if(!Files.isRegularFile(file))continue;
                BufferedImage image=load(file);
                double[] whole=MDIPClassCBIR.histogram(image);
                // Leave-source-out uses the whole picture (near-duplicate test) ...
                if(excludedBins!=null && MDIPClassCBIR.similarity(whole,excludedBins)>=0.97) continue;
                // ... but the class descriptor is the OBJECT region, so backgrounds and
                // other objects in the gallery photo do not dilute the class evidence.
                double[] box=knownLabelBox(db,r.getLong(1),r.getString(2));
                BufferedImage object=box==null?image:crop(image,box);
                // descriptor v2: colour histogram + edge-orientation histogram of the object region
                rows.add(MDIPClassCBIR.example(r.getLong(1),r.getString(2).toLowerCase(Locale.ROOT),object));
            }}
        }
        return rows;
    }
    private static Det top(List<Det> ds) {return ds.stream().filter(d->d.conf()>=YOLO_MIN).max(Comparator.comparingDouble(Det::conf)).orElse(null);}
    private static Det recoveredInRegion(List<Det> ds,Det input,String expected) {
        if(input==null)return null;
        Det d=bestInRegion(ds,input);
        return d!=null && d.conf()>=YOLO_MIN && d.label().equalsIgnoreCase(expected)?d:null;
    }
    private record ClassResult(MDIPClassCBIR.Vote vote,Det input,Det gaussian,Det median,Decision decision) {}
    /** Highest-confidence box of the gallery image's confirmed label, or null. */
    private static double[] knownLabelBox(Connection db,long imageId,String label) throws SQLException {
        try(var p=db.prepareStatement("SELECT x1,y1,x2,y2 FROM detections WHERE image_id=? AND lower(label)=lower(?) AND x1 IS NOT NULL ORDER BY confidence DESC LIMIT 1")){
            p.setLong(1,imageId);p.setString(2,label);
            try(var r=p.executeQuery()){return r.next()?new double[]{r.getDouble(1),r.getDouble(2),r.getDouble(3),r.getDouble(4)}:null;}
        }
    }

    /** Crop clamped to the image; tiny boxes fall back to the whole image. */
    static BufferedImage crop(BufferedImage image,double[] box) {
        int x1=(int)Math.max(0,Math.floor(box[0])),y1=(int)Math.max(0,Math.floor(box[1]));
        int x2=(int)Math.min(image.getWidth(),Math.ceil(box[2])),y2=(int)Math.min(image.getHeight(),Math.ceil(box[3]));
        if(x2-x1<MIN_REGION_PX||y2-y1<MIN_REGION_PX)return image;
        return image.getSubimage(x1,y1,x2-x1,y2-y1);
    }

    static final int MAX_REGIONS=5, MIN_REGION_PX=16;
    static final double REGION_DEDUP_IOU=0.50;

    /** Relevant object regions: confident detections, overlapping duplicates removed (highest kept). */
    static List<Det> relevantRegions(List<Det> detections) {
        List<Det> sorted=detections.stream().filter(d->d.conf()>=YOLO_MIN)
                .sorted(Comparator.comparingDouble(Det::conf).reversed()).toList();
        List<Det> kept=new ArrayList<>();
        for(Det d:sorted){
            if(kept.stream().noneMatch(k->iou(k.box(),d.box())>=REGION_DEDUP_IOU))kept.add(d);
            if(kept.size()==MAX_REGIONS)break;
        }
        return kept;
    }

    /** V5: an unverifiable region outranks a clean one, so an image is only cleared when every
     *  diagnosed region is verified clean. Unknown strings are treated as INCONCLUSIVE (safe side). */
    static int priority(String verdict){
        return switch(verdict==null?"":verdict){case "FLAGGED"->3;case "REVIEW"->2;case "NOT_FLAGGED"->0;default->1;};
    }

    /** Image verdict from region verdicts: FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED (none -> INCONCLUSIVE). */
    static String mostSevere(List<String> regionVerdicts) {
        String worst=regionVerdicts.stream().max(Comparator.comparingInt(MDIPDiagnosis::priority)).orElse("INCONCLUSIVE");
        return java.util.Set.of("FLAGGED","REVIEW","NOT_FLAGGED").contains(worst)?worst:"INCONCLUSIVE";
    }

    /**
     * Class-level decision rule (explicit), evaluated PER OBJECT REGION:
     *   for each relevant region r (YOLO conf >= 0.25, duplicates merged, max 5):
     *     signal 1  CBIR semantic inconsistency: class vote on the crop of r (object-level
     *               gallery) is reliable and differs from YOLO's label for r;
     *     signal 2  instability under filtering: the CBIR class returns in r (IoU >= 0.30)
     *               after Gaussian 3x3 and/or median 7x7;
     *     verdict(r) = MDIPClassCBIR.verdict(vote, label, recovered, stable).
     *   image verdict = most severe region verdict: FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED.
     *   NOT_FLAGGED therefore needs EVERY relevant region to have reliable class evidence that
     *   agrees and is stable; one unverifiable region makes the image INCONCLUSIVE (V5 rule).
     *   No region / no reliable evidence anywhere -> INCONCLUSIVE (never a confident verdict).
     * High-frequency energy is recorded separately as an additional measurement.
     */
    private static ClassResult classify(Connection db,Path root,long id,BufferedImage query,BufferedImage excluded,
                                        Map<String,List<Det>> preds) throws Exception {
        List<MDIPClassCBIR.Example> examples=gallery(db,root,id,excluded);
        List<Det> inputs=preds.getOrDefault("input",List.of());
        List<Det> regions=relevantRegions(inputs);
        if(regions.isEmpty()){
            var vote=MDIPClassCBIR.vote(query,examples);
            return new ClassResult(vote,null,null,null,new Decision("INCONCLUSIVE",
                    "CLASS_CBIR: no object detected with confidence >= "+YOLO_MIN+"; no region to diagnose.",false,false,false));
        }
        ClassResult decisive=null;
        List<String> summary=new ArrayList<>();
        int unverified=0;
        for(Det region:regions){
            var vote=MDIPClassCBIR.vote(crop(query,region.box()),examples);
            Det g=bestInRegion(preds.getOrDefault("gaussian",List.of()),region);
            Det m=bestInRegion(preds.getOrDefault("median7",List.of()),region);
            boolean mismatch=vote.reliable()&&!vote.label().equalsIgnoreCase(region.label());
            boolean gr=recoveredInRegion(preds.getOrDefault("gaussian",List.of()),region,vote.label())!=null;
            boolean mr=recoveredInRegion(preds.getOrDefault("median7",List.of()),region,vote.label())!=null;
            String verdict=MDIPClassCBIR.verdict(vote,region.label(),gr||mr,gr&&mr);
            if(!vote.reliable())unverified++;
            summary.add(String.format(Locale.US,"[%s %.2f @%.0f,%.0f,%.0f,%.0f -> class %s score=%.3f margin=%.3f support=%d reliable=%s, gaussian=%s median=%s: %s]",
                    region.label(),region.conf(),region.box()[0],region.box()[1],region.box()[2],region.box()[3],
                    vote.label().isBlank()?"none":vote.label(),vote.score(),vote.margin(),vote.support(),vote.reliable(),gr,mr,verdict));
            ClassResult candidate=new ClassResult(vote,region,g,m,new Decision(verdict,"",mismatch,mismatch&&gr,mismatch&&mr));
            if(decisive==null||priority(verdict)>priority(decisive.decision().verdict()))decisive=candidate;
        }
        String reason=String.format(Locale.US,"CLASS_CBIR (per object region; %d region(s), %d without reliable gallery evidence): decisive region %s. Regions: %s. Rule: image verdict = most severe region verdict (FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED); an image is cleared only when every region is verified clean. Heuristic, not proof.",
                regions.size(),unverified,decisive.input().label(),String.join(" ",summary));
        Decision d=decisive.decision();
        return new ClassResult(decisive.vote(),decisive.input(),decisive.gaussian(),decisive.median(),
                new Decision(d.verdict(),reason,d.cbirDisagreement(),d.mildRecovery(),d.medianRecovery()));
    }
    private static Map<String,List<Det>> classProbes(Path root,Path model,Path file,BufferedImage query,Path out) throws Exception {
        Files.createDirectories(out);
        Path g=out.resolve("gaussian3_sigma1.png"), m=out.resolve("median7.png");
        ImageIO.write(gaussian3(query),"png",g.toFile()); ImageIO.write(median7(query),"png",m.toFile());
        Map<String,Path> paths=new java.util.LinkedHashMap<>(); paths.put("input",file);paths.put("gaussian",g);paths.put("median7",m);
        return runYolo(root,model,paths,out);
    }
    private static void diagnoseClass(Connection db,Path root,Stored input,BufferedImage original,Path model) throws Exception {
        var preds=classProbes(root,model,input.file(),original,root.resolve("java_code/results/diagnosis/image_"+input.id()));
        var result=classify(db,root,input.id(),original,original,preds);
        var v=result.vote();
        // Class representative is evidence, never an asserted parent or aligned ROI.
        Match match=v.representative()<0?null:new Match(imageById(db,root,v.representative()),v.score(),Double.NaN);
        Det expected=v.label().isBlank()?null:new Det(v.label(),Double.NaN,new double[4]);
        db.setAutoCommit(false);
        try {
            saveDiagnosis(db,input.id(),match,model,expected,result.input(),result.gaussian(),result.median(),result.decision(),highFrequencyEnergy(original));
            saveInputBox(db,input.id(),result.input());
            saveDetections(db,input.id(),preds.getOrDefault("input",List.of()));
            if(result.decision().verdict().equals("FLAGGED")) {
                try(var p=db.prepareStatement("UPDATE images SET status='flagged' WHERE id=? AND status='clean' AND parent_id IS NULL")){p.setLong(1,input.id());p.executeUpdate();}
            }
            db.commit();
        } catch(Exception e){db.rollback();throw e;} finally {db.setAutoCommit(true);}
        System.out.println("VERDICT: "+result.decision().verdict());System.out.println("REASON: "+result.decision().reason());
    }

    // A flagged upload may have no clean counterpart. Use the diagnosed class and
    // the upload's own ROI, not the representative's coordinates or pixels.
    private static void restoreExternal(Connection db,Path root,long id,Path model,boolean commit) throws Exception {
        Stored input=imageById(db,root,id);
        String expected,wrong;
        long representative;
        double[] diagnosedBox=null;
        try(var p=db.prepareStatement("SELECT d.reference_image_id,d.reference_label,d.input_label,d.input_x1,d.input_y1,d.input_x2,d.input_y2 FROM diagnoses d JOIN images i ON i.id=d.image_id WHERE d.image_id=? AND i.status='flagged' AND i.parent_id IS NULL AND d.verdict='FLAGGED' AND d.id=(SELECT MAX(id) FROM diagnoses WHERE image_id=i.id)")) {
            p.setLong(1,id);try(var r=p.executeQuery()) {
                if(!r.next())throw new IllegalStateException("A current FLAGGED diagnosis without a recorded parent is required.");
                representative=r.getLong(1);expected=r.getString(2);wrong=r.getString(3);
                if(r.getObject(4)!=null)diagnosedBox=new double[]{r.getDouble(4),r.getDouble(5),r.getDouble(6),r.getDouble(7)};
            }
        }
        if(expected==null||wrong==null||expected.equalsIgnoreCase(wrong)||representative<=0)throw new IllegalStateException("No usable diagnostic class evidence.");
        // v5: a new processing run per restoration (results/java/defense/image_<id>/<run-id>/).
        Path folder=MDIPJava.process(input.file(),null,id);
        MDIPAdaptiveRecovery.importFilterLog(folder,id);
        Path out=folder.resolve("external_restore");Files.createDirectories(out);
        Map<String,Path> files=new java.util.LinkedHashMap<>();files.put("input",input.file());
        for(String filter:List.of("gaussian_k3_s0.70","gaussian_k3_s1.20","gaussian_k5_s0.70","gaussian_k5_s1.20","median_k3","median_k5","median_k7","bilateral_k5"))files.put(filter,folder.resolve(filter+".png"));
        var preds=runYolo(root,model,files,out);
        // Restore the SAME object that was diagnosed: associate by IoU with the stored
        // region (older diagnoses without a box: strongest detection of the diagnosed label).
        final double[] region=diagnosedBox;
        Det anchor=preds.getOrDefault("input",List.of()).stream()
                .filter(d->d.label().equalsIgnoreCase(wrong)&&d.conf()>=YOLO_MIN)
                .filter(d->region==null||iou(d.box(),region)>=IOU_MIN)
                .max(Comparator.comparingDouble(Det::conf)).orElse(null);
        if(anchor==null||!anchor.label().equalsIgnoreCase(wrong))throw new IllegalStateException("Input prediction changed; diagnose again before restoration.");
        String selected=null;double best=0,bestWrong=0;
        List<String> lines=new ArrayList<>();lines.add("filter,expected_confidence,wrong_confidence,status");
        for(String key:files.keySet())if(!key.equals("input")){
            // Shared region rule (identical to the filter sweep and adaptive recovery).
            var check=MDIPRegionEvidence.recovery(asRegion(preds.getOrDefault(key,List.of())),asRegion(anchor),expected,wrong);
            double good=check.correct(),bad=check.target();
            boolean ok=check.status()==MDIPRegionEvidence.Recovery.RECOVERED;
            lines.add(String.format(Locale.US,"%s,%.6f,%.6f,%s",key,good,bad,ok?"CANDIDATE":"NOT_RECOVERED"));
            if(ok&&good>best){selected=key;best=good;bestWrong=bad;}
        }
        Path sweep=out.resolve("filter_sweep.csv");Files.write(sweep,lines,StandardCharsets.UTF_8);
        lines.forEach(System.out::println);
        if(selected==null){System.out.println("NO_RECOVERY: no filter met the inferred-class test.");return;}
        System.out.printf(Locale.US,"Candidate %s: %s %.4f; previous %s %.4f. Ground truth unavailable; not verified recovery.%n",selected,expected,best,wrong,bestWrong);
        if(!commit)return;
        Path chosen=files.get(selected);long restoredId;
        // Use the actual uploaded parent; never manufacture a clean ancestor.
        MDIPAutoIngest.main(new String[]{"ingest",chosen.toString(),"restored",expected,Long.toString(id)});
        try(var p=db.prepareStatement("SELECT MAX(id) FROM images WHERE parent_id=? AND status='restored'")){p.setLong(1,id);try(var r=p.executeQuery()){r.next();restoredId=r.getLong(1);}}
        String operation=selected.startsWith("bilateral")?"bilateral":selected.startsWith("median")?"median":"gaussian";
        String parameters=selected.startsWith("bilateral")?"kernel=5,sigmaSpace=2,sigmaColor=30":selected.startsWith("median")?"kernel="+selected.substring(8):"kernel="+selected.substring(10).replace("_s",",sigma=");
        MDIPDatabase.main(new String[]{"record-filter",Long.toString(restoredId),"1",operation,parameters});
        // No clean parent exists: this is a SUSPECTED restoration toward the inferred class,
        // never a verified recovery against a known original.
        String evidence=String.format(Locale.US,"inferred class %s %.4f; previous %s %.4f; filter %s; run %s",expected,best,wrong,bestWrong,selected,folder.getFileName());
        try(Connection pdb=DriverManager.getConnection("jdbc:sqlite:"+root.resolve("java_code/database/mdip.sqlite"))){
            try(Statement fk=pdb.createStatement()){fk.execute("PRAGMA foreign_keys=ON");}
            MDIPLogImporter.recordProvenance(pdb,restoredId,id,MDIPRuns.read(folder,"run_id"),selected,"SUSPECTED_RESTORATION",evidence);
        }
        MDIPAdaptiveRecovery.writeDecision(folder,restoredId,selected,false,evidence);
        try(var st=db.createStatement()){st.execute("CREATE TABLE IF NOT EXISTS external_restoration_runs(id INTEGER PRIMARY KEY AUTOINCREMENT, image_id INTEGER NOT NULL REFERENCES images(id), representative_id INTEGER NOT NULL REFERENCES images(id), result_image_id INTEGER NOT NULL REFERENCES images(id), filter_name TEXT NOT NULL, inferred_label TEXT NOT NULL, previous_label TEXT NOT NULL, inferred_confidence REAL NOT NULL, previous_confidence REAL NOT NULL, sweep_csv TEXT NOT NULL, created_utc TEXT NOT NULL)");}
        try(var p=db.prepareStatement("INSERT INTO external_restoration_runs(image_id,representative_id,result_image_id,filter_name,inferred_label,previous_label,inferred_confidence,previous_confidence,sweep_csv,created_utc) VALUES(?,?,?,?,?,?,?,?,?,?)")){
            p.setLong(1,id);p.setLong(2,representative);p.setLong(3,restoredId);p.setString(4,selected);p.setString(5,expected);p.setString(6,wrong);p.setDouble(7,best);p.setDouble(8,bestWrong);p.setString(9,MDIPPaths.portable(sweep));p.setString(10,Instant.now().toString());p.executeUpdate();
        }
        try(var p=db.prepareStatement("UPDATE images SET known_label_source='CBIR_INFERRED_UNVERIFIED' WHERE id=?")){p.setLong(1,restoredId);p.executeUpdate();}
        MDIPDescriptorStore.main(new String[]{"sync"});
        System.out.println("Saved candidate restoration ID "+restoredId+" (inferred label, human review required).");
    }

    // Read-only with respect to SQLite. Manifest: case ID, input path, excluded source path (or -).
    // Ground-truth labels and attack status are not provided to the classifier.
    /**
     * V5 "known original" scenario (the doctor's core rule): the database holds verified clean originals;
     * every case is diagnosed with the ALIGNED rule against its closest clean reference (CBIR >= 0.970 and
     * pixel MAE <= 16) found WITHOUT lineage or status. No database writes. Same TSV columns as
     * evaluate-unseen: cluster_label = reference label, cluster_score = CBIR, margin = MAE, support = reference ID.
     */
    private static void evaluateKnown(Connection db,Path root,Path manifest,Path output,Path model) throws Exception {
        Files.createDirectories(output.toAbsolutePath().getParent());
        List<String> lines=new ArrayList<>();lines.add("case_id\tverdict\tcluster_label\tcluster_score\tmargin\tsupport\tinput_label\tgaussian_label\tmedian_label\terror");
        for(String row:Files.readAllLines(manifest,StandardCharsets.UTF_8)) {
            if(row.isBlank())continue;String[] c=row.split("\t",-1);if(c.length!=3||!c[0].matches("[A-Za-z0-9_-]+"))throw new IllegalArgumentException("Invalid manifest row");
            try {
                Path file=resolve(root,c[1]);BufferedImage query=load(file);
                Match ref=closestClean(db,root,new Stored(-1,"",file),query);
                if(ref==null||ref.similarity()<CBIR_MIN||ref.mae()>ALIGNED_MAX_MAE) {
                    lines.add(String.format(Locale.US,"%s\tINCONCLUSIVE\t%s\t%s\t%s\t%s\t\t\t\tno aligned clean reference",c[0],
                            ref==null?"":ref.image().knownLabel(),ref==null?"":String.format(Locale.US,"%.6f",ref.similarity()),
                            ref==null?"":String.format(Locale.US,"%.3f",ref.mae()),ref==null?"":Long.toString(ref.image().id())));
                } else {
                    var preds=alignedProbes(root,model,ref.image().file(),file,query,output.toAbsolutePath().getParent().resolve("probes").resolve(c[0]));
                    Aligned a=alignedDecision(ref,preds);
                    lines.add(String.format(Locale.US,"%s\t%s\t%s\t%.6f\t%.3f\t%d\t%s\t%s\t%s\t",c[0],a.decision().verdict(),ref.image().knownLabel(),
                            ref.similarity(),ref.mae(),ref.image().id(),label(a.inputDet()),label(a.gaussianDet()),label(a.medianDet())));
                }
            }catch(Exception e){lines.add(c[0]+"\tERROR\t\t\t\t\t\t\t\t"+e.toString().replace('\t',' ').replace('\n',' '));}
            Files.write(output,lines,StandardCharsets.UTF_8);
        }
    }

    private static void evaluateUnseen(Connection db,Path root,Path manifest,Path output,Path model) throws Exception {
        Files.createDirectories(output.toAbsolutePath().getParent());
        List<String> lines=new ArrayList<>();lines.add("case_id\tverdict\tcluster_label\tcluster_score\tmargin\tsupport\tinput_label\tgaussian_label\tmedian_label\terror");
        for(String row:Files.readAllLines(manifest,StandardCharsets.UTF_8)) {
            if(row.isBlank())continue;String[] c=row.split("\t",-1);if(c.length!=3||!c[0].matches("[A-Za-z0-9_-]+"))throw new IllegalArgumentException("Invalid manifest row");
            try {
                Path file=resolve(root,c[1]);BufferedImage query=load(file),excluded=c[2].equals("-")?query:load(resolve(root,c[2]));
                var preds=classProbes(root,model,file,query,output.toAbsolutePath().getParent().resolve("probes").resolve(c[0]));
                var r=classify(db,root,-1,query,excluded,preds);var v=r.vote();
                lines.add(String.format(Locale.US,"%s\t%s\t%s\t%.6f\t%.6f\t%d\t%s\t%s\t%s\t",c[0],r.decision().verdict(),v.label(),v.score(),v.margin(),v.support(),label(r.input()),label(r.gaussian()),label(r.median())));
            }catch(Exception e){lines.add(c[0]+"\tERROR\t\t\t\t\t\t\t\t"+e.toString().replace('\t',' ').replace('\n',' '));}
            Files.write(output,lines,StandardCharsets.UTF_8);
        }
    }

    private static void saveDiagnosis(Connection db, long imageId, Match reference, Path model,
                                      Det anchor, Det input, Det gaussian, Det median,
                                      Decision d, double energy) throws SQLException {
        String sql = """
            INSERT INTO diagnoses (image_id, reference_image_id, model_file,
              cbir_similarity, pixel_mae, reference_label, reference_confidence,
              input_label, input_confidence, gaussian_label, gaussian_confidence,
              median_label, median_confidence, signal_cbir_disagreement,
              signal_mild_recovery, signal_median_recovery, verdict, reason, created_at, high_frequency_energy)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        try (PreparedStatement p = db.prepareStatement(sql)) {
            p.setLong(1, imageId);
            if (reference == null) p.setNull(2, Types.INTEGER);
            else p.setLong(2, reference.image().id());
            p.setString(3, MDIPPaths.portable(model));
            if (reference == null) { p.setNull(4, Types.REAL); p.setNull(5, Types.REAL); }
            else { p.setDouble(4, reference.similarity()); if(Double.isFinite(reference.mae())) p.setDouble(5, reference.mae()); else p.setNull(5, Types.REAL); }
            bindDet(p, 6, anchor);
            bindDet(p, 8, input);
            bindDet(p, 10, gaussian);
            bindDet(p, 12, median);
            p.setInt(14, d.cbirDisagreement() ? 1 : 0);
            p.setInt(15, d.mildRecovery() ? 1 : 0);
            p.setInt(16, d.medianRecovery() ? 1 : 0);
            p.setString(17, d.verdict());
            p.setString(18, d.reason());
            p.setString(19, Instant.now().toString());
            p.setDouble(20,energy);
            System.out.printf(Locale.US,"High-frequency energy (diagnostic only): %.8f%n",energy);
            p.executeUpdate();
        }
    }

    private static void bindDet(PreparedStatement p, int index, Det det)
            throws SQLException {
        if (det == null) {
            p.setNull(index, Types.VARCHAR);
            p.setNull(index + 1, Types.REAL);
        } else {
            p.setString(index, det.label());
            if(Double.isFinite(det.conf())) p.setDouble(index + 1, det.conf()); else p.setNull(index + 1,Types.REAL);
        }
    }

    private static void saveDetections(Connection db, long imageId, List<Det> boxes)
            throws SQLException {
        try (PreparedStatement remove = db.prepareStatement(
                "DELETE FROM detections WHERE image_id=?")) {
            remove.setLong(1, imageId);
            remove.executeUpdate();
        }
        try (PreparedStatement p = db.prepareStatement("""
                INSERT INTO detections(image_id,label,confidence,x1,y1,x2,y2)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            for (Det d : boxes) {
                p.setLong(1, imageId);
                p.setString(2, d.label());
                p.setDouble(3, d.conf());
                for (int k = 0; k < 4; k++) p.setDouble(4 + k, d.box()[k]);
                p.addBatch();
            }
            p.executeBatch();
        }
    }

    private static void show(Connection db, long imageId) throws SQLException {
        try (PreparedStatement p = db.prepareStatement(
                "SELECT * FROM diagnoses WHERE image_id=? ORDER BY id DESC LIMIT 1")) {
            p.setLong(1, imageId);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    System.out.println("No diagnosis found for image ID " + imageId);
                    return;
                }
                System.out.println("Image ID " + imageId + " — " + rs.getString("verdict"));
                System.out.println("Reference ID: " + rs.getObject("reference_image_id"));
                System.out.println("CBIR: " + rs.getObject("cbir_similarity"));
                System.out.println("Input label: " + rs.getString("input_label"));
                System.out.println("Gaussian label: " + rs.getString("gaussian_label"));
                System.out.println("Median label: " + rs.getString("median_label"));
                System.out.println("High-frequency energy: " + rs.getObject("high_frequency_energy"));
                System.out.println("Reason: " + rs.getString("reason"));
                System.out.println("Evaluated UTC: " + rs.getString("created_at"));
            }
        }
    }

    private static void flagged(Connection db) throws SQLException {
        String sql = """
            SELECT image_id, reference_image_id, cbir_similarity, reason, created_at
            FROM diagnoses AS d
            WHERE verdict='FLAGGED' AND id=(
              SELECT MAX(id) FROM diagnoses WHERE image_id=d.image_id)
            ORDER BY image_id
            """;
        int n = 0;
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                n++;
                System.out.printf(Locale.US, "Image %d | reference %d | CBIR %.5f | %s%n",
                        rs.getLong(1), rs.getLong(2), rs.getDouble(3), rs.getString(4));
            }
        }
        System.out.println("Flagged records (latest diagnosis only): " + n);
    }
}
