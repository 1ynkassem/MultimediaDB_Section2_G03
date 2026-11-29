import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Centralised export of UNANNOTATED submission images into {@code <repo>/images/} using
 * Dr. Al Akl's exact file-name conventions (V5 sections 33-40):
 * <pre>
 *   original : originalObject_accuracy.png                                    dog_0.95.png
 *   attacked : originalObject_originalAccuracy_to_newObject_newAccuracy_model_attackAlgorithm.png
 *                                                                              dog_0.95_to_cat_0.87_yolov8n_ifgsm.png
 *   repaired : originalObject_attackedObject_repairedObject_newAccuracy_repairAlgorithm.png
 *                                                                              dog_cat_dog_0.93_median5x5.png
 * </pre>
 * "accuracy" is the stored YOLO detection confidence of the relevant object region, formatted
 * with two decimals and Locale.ROOT. Every value comes from the database: labels from
 * images.known_label and the stored detections, outcomes from the shared region rule
 * (MDIPRegionEvidence), model and algorithm from the recorded execution. Only verified
 * experiments are exported (a verified targeted attack, a verified recovery against a known
 * original); everything else stays in internal storage. The stored, never-annotated image bytes
 * are copied (or losslessly re-encoded to PNG after a pixel check), never a GUI preview.
 * An existing file is never overwritten silently: identical bytes are skipped, a different image
 * with the same name is reported as a COLLISION until the user explicitly selects it (replace).
 * Every decision is recorded in table export_records (provenance).
 *
 * <pre>
 *   java MDIPImageExporter original|attacked|repaired &lt;imageId&gt; [--replace]
 *   java MDIPImageExporter experiment &lt;poisonedId&gt; [--replace]
 *   java MDIPImageExporter all [--replace]
 *   java MDIPImageExporter list
 * </pre>
 */
public final class MDIPImageExporter {
    public enum Kind { ORIGINAL, ATTACKED, REPAIRED }

    public enum Status { EXPORTED, REPLACED, DUPLICATE_SKIPPED, COLLISION, REFUSED }

    public record Result(Kind kind, long imageId, Status status, String filename, Path path, String message) {
        public String describe() {
            return String.format(Locale.ROOT, "%-17s %-8s image %d  %s  %s", status, kind, imageId,
                    filename == null ? "-" : filename, message == null ? "" : message);
        }
    }

    /** Detection threshold for a submission label (same value as the region rule). */
    static final double MIN_CONF = MDIPRegionEvidence.RECOVER_MIN;
    private static final String LABEL = "[a-z0-9]+(?:-[a-z0-9]+)*";
    private static final String CONF = "(?:0\\.\\d\\d|1\\.00)";
    public static final Pattern ORIGINAL_NAME = Pattern.compile("^(" + LABEL + ")_(" + CONF + ")\\.png$");
    public static final Pattern ATTACKED_NAME = Pattern.compile(
            "^(" + LABEL + ")_(" + CONF + ")_to_(" + LABEL + ")_(" + CONF + ")_([a-z0-9]+)_([a-z0-9]+)\\.png$");
    public static final Pattern REPAIRED_NAME = Pattern.compile(
            "^(" + LABEL + ")_(" + LABEL + ")_(" + LABEL + ")_(" + CONF + ")_([a-z0-9]+)\\.png$");
    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private MDIPImageExporter() {
    }

    // ------------------------------------------------------------------ naming (pure functions)

    /** Two decimals, locale independent (0.9449 -> "0.94", 0.955 -> "0.96"). */
    public static String conf(double c) {
        if (!(c >= 0 && c <= 1)) throw new IllegalArgumentException("Confidence outside [0,1]: " + c);
        return String.format(Locale.ROOT, "%.2f", c);
    }

    /** Class label token: lower case, every other character run becomes '-' ("traffic light" -> "traffic-light"). */
    public static String label(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (t.isEmpty() || t.equals("unknown")) throw new IllegalArgumentException("No valid object label: " + raw);
        return t;
    }

    /** Detector token from the recorded model file ("python_code/models/yolov8n.pt" -> "yolov8n"). */
    public static String model(String modelPath) {
        String name = modelPath == null || modelPath.isBlank() ? "yolov8n.pt" : Path.of(modelPath.replace('\\', '/')).getFileName().toString();
        String stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
        String t = stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (t.isEmpty()) throw new IllegalArgumentException("No model name: " + modelPath);
        return t;
    }

    /** Attack algorithm token from the recorded method ("targeted-noise" -> "targetednoise"). */
    public static String attack(String method) {
        String t = (method == null || method.isBlank() ? "ifgsm" : method).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (t.isEmpty()) throw new IllegalArgumentException("No attack algorithm");
        return t;
    }

    /** "1.20" -> "1p2", "0.70" -> "0p7", "2" -> "2". */
    static String number(String raw) {
        String s = raw.trim();
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.replace('.', 'p');
    }

    /**
     * Repair algorithm token with its parameters, from a filter file name
     * (gaussian_k5_s1.20.png, median_k7.png, bilateral_k5.png) or a filter-log entry
     * (operation "median", parameters "kernel=7" / "kernel=5,sigma=1.20").
     * Examples: median5x5, gaussian5x5sigma1p2, bilateral5x5.
     */
    public static String repair(String operationOrFile, String parameters) {
        String text = (operationOrFile == null ? "" : operationOrFile).toLowerCase(Locale.ROOT)
                + " " + (parameters == null ? "" : parameters.toLowerCase(Locale.ROOT));
        String family = text.contains("gauss") ? "gaussian" : text.contains("median") ? "median"
                : text.contains("bilateral") ? "bilateral" : null;
        if (family == null) throw new IllegalArgumentException("Unknown repair algorithm: " + text.trim());
        Matcher k = Pattern.compile("(?:_k|kernel=|size=|k=)(\\d+)").matcher(text);
        Matcher kAlt = Pattern.compile(family + "(\\d+)").matcher(text);
        String kernel = k.find() ? k.group(1) : kAlt.find() ? kAlt.group(1) : null;
        StringBuilder token = new StringBuilder(family);
        if (kernel != null) token.append(kernel).append('x').append(kernel);
        if (family.equals("gaussian")) {
            Matcher s = Pattern.compile("(?:_s|sigma=?)(\\d+(?:\\.\\d+)?)").matcher(text);
            if (s.find()) token.append("sigma").append(number(s.group(1)));
        }
        return token.toString();
    }

    public static String originalName(String original, double confidence) {
        return label(original) + "_" + conf(confidence) + ".png";
    }

    public static String attackedName(String original, double originalConf, String result, double resultConf,
                                      String modelPath, String method) {
        return label(original) + "_" + conf(originalConf) + "_to_" + label(result) + "_" + conf(resultConf) + "_"
                + model(modelPath) + "_" + attack(method) + ".png";
    }

    public static String repairedName(String original, String attacked, String repaired, double conf, String algorithm) {
        return label(original) + "_" + label(attacked) + "_" + label(repaired) + "_" + conf(conf) + "_" + algorithm + ".png";
    }

    /** Which convention a submission file name follows, or null. */
    public static Kind classify(String filename) {
        if (ATTACKED_NAME.matcher(filename).matches()) return Kind.ATTACKED;
        if (REPAIRED_NAME.matcher(filename).matches()) return Kind.REPAIRED;
        if (ORIGINAL_NAME.matcher(filename).matches()) return Kind.ORIGINAL;
        return null;
    }

    // ------------------------------------------------------------------ database
    private record Img(long id, String status, String label, Long parent, Path file) {}

    static void ensureSchema(Connection db) throws Exception {
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA foreign_keys=ON");
            s.execute("""
                CREATE TABLE IF NOT EXISTS export_records (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    created_utc TEXT NOT NULL,
                    kind TEXT NOT NULL CHECK (kind IN ('ORIGINAL','ATTACKED','REPAIRED')),
                    image_id INTEGER NOT NULL REFERENCES images(id) ON DELETE CASCADE,
                    filename TEXT,
                    export_path TEXT,
                    sha256 TEXT,
                    original_label TEXT,
                    attacked_label TEXT,
                    result_label TEXT,
                    confidence REAL,
                    model TEXT,
                    algorithm TEXT,
                    status TEXT NOT NULL CHECK (status IN ('EXPORTED','REPLACED','DUPLICATE_SKIPPED','COLLISION','REFUSED')),
                    selected INTEGER NOT NULL DEFAULT 0,
                    message TEXT
                )
                """);
            s.execute("CREATE INDEX IF NOT EXISTS idx_export_records_file ON export_records(filename)");
        }
    }

    private static Connection connect(Path root) throws Exception {
        Path database = MDIPPaths.database(root);
        if (!Files.isRegularFile(database)) throw new IllegalStateException("Database missing: " + database);
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + database);
        ensureSchema(db);
        return db;
    }

    private static Img image(Connection db, Path root, long id) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("SELECT id,status,known_label,parent_id,file_path FROM images WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Image " + id + " does not exist.");
                Path f = Path.of(rs.getString(5));
                return new Img(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4) == null ? null : rs.getLong(4), f.isAbsolute() ? f : root.resolve(f).normalize());
            }
        }
    }

    private record Attack(String target, String method, String model, int epsilon, String outcome) {}

    private static Attack guided(Connection db, long poisonedId) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("SELECT * FROM guided_attack_runs WHERE poisoned_image_id=? ORDER BY id DESC LIMIT 1")) {
            ps.setLong(1, poisonedId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Attack(rs.getString("target_label"), column(rs, "attack_method"), rs.getString("model_path"),
                        rs.getInt("epsilon_pixels"), MDIPRegionEvidence.recordedAttackOutcome(db, poisonedId));
            }
        } catch (java.sql.SQLException noTable) {
            return null;
        }
    }

    private static String column(ResultSet rs, String name) {
        try { return rs.getString(name); } catch (java.sql.SQLException missing) { return null; }
    }

    // ------------------------------------------------------------------ export decisions
    private record Plan(Kind kind, long imageId, String filename, Path source, String original, String attacked,
                        String result, double confidence, String model, String algorithm, String refusal) {
        static Plan refuse(Kind k, long id, String why) {
            return new Plan(k, id, null, null, null, null, null, Double.NaN, null, null, why);
        }
    }

    private static Plan planOriginal(Connection db, Path root, long id) throws Exception {
        Img im = image(db, root, id);
        if (!"clean".equals(im.status()) || im.parent() != null)
            return Plan.refuse(Kind.ORIGINAL, id, "only a clean original (no parent) can be exported as original; status=" + im.status());
        if (im.label() == null || im.label().isBlank() || im.label().equalsIgnoreCase("unknown"))
            return Plan.refuse(Kind.ORIGINAL, id, "the actual object label is not confirmed (known_label is unknown)");
        MDIPRegionEvidence.Det a = MDIPRegionEvidence.anchor(db, id, im.label());
        if (a == null || a.conf() < MIN_CONF)
            return Plan.refuse(Kind.ORIGINAL, id, "no stored '" + im.label() + "' detection >= " + MIN_CONF + " (run YOLO first)");
        return new Plan(Kind.ORIGINAL, id, originalName(im.label(), a.conf()), im.file(), im.label(), null, im.label(),
                a.conf(), null, null, null);
    }

    private static Plan planAttacked(Connection db, Path root, long id) throws Exception {
        Img p = image(db, root, id);
        if (!"poisoned".equals(p.status()) || p.parent() == null)
            return Plan.refuse(Kind.ATTACKED, id, "not a locally generated poisoned image with a recorded source");
        Attack g = guided(db, id);
        if (g == null) return Plan.refuse(Kind.ATTACKED, id, "no recorded guided attack (model/algorithm unknown); kept internally");
        Img src = image(db, root, p.parent());
        MDIPRegionEvidence.Det anchor = MDIPRegionEvidence.anchor(db, src.id(), src.label());
        if (anchor == null || anchor.conf() < MIN_CONF)
            return Plan.refuse(Kind.ATTACKED, id, "source image has no stored '" + src.label() + "' detection");
        var outcome = MDIPRegionEvidence.attack(MDIPRegionEvidence.load(db, id), anchor, src.label(), g.target());
        if (!outcome.verified() || !"TARGETED_SUCCESS".equals(g.outcome()))
            return Plan.refuse(Kind.ATTACKED, id, "attack outcome is " + outcome.outcome()
                    + " (recorded " + g.outcome() + "); unsuccessful experiments stay in internal storage");
        String linfProblem = perturbationProblem(src.file(), p.file(), g.epsilon());
        if (linfProblem != null) return Plan.refuse(Kind.ATTACKED, id, linfProblem);
        return new Plan(Kind.ATTACKED, id, attackedName(src.label(), anchor.conf(), outcome.dominantLabel(),
                outcome.dominantConfidence(), g.model(), g.method()), p.file(), src.label(), outcome.dominantLabel(),
                outcome.dominantLabel(), outcome.dominantConfidence(), model(g.model()), attack(g.method()), null);
    }

    private static Plan planRepaired(Connection db, Path root, long id) throws Exception {
        Img r = image(db, root, id);
        if (!"restored".equals(r.status()) || r.parent() == null)
            return Plan.refuse(Kind.REPAIRED, id, "not a restored image with a recorded source");
        String kind = provenanceKind(db, id);
        if ("SUSPECTED_RESTORATION".equals(kind))
            return Plan.refuse(Kind.REPAIRED, id, "suspected restoration of an external upload (no verified original class); kept internally");
        Img p = image(db, root, r.parent());
        Attack g = guided(db, p.id());
        if (!"poisoned".equals(p.status()) || p.parent() == null || g == null || !"TARGETED_SUCCESS".equals(g.outcome()))
            return Plan.refuse(Kind.REPAIRED, id, "the attacked parent is not a verified targeted attack; kept internally");
        Img src = image(db, root, p.parent());
        MDIPRegionEvidence.Det anchor = MDIPRegionEvidence.anchor(db, src.id(), src.label());
        if (anchor == null) return Plan.refuse(Kind.REPAIRED, id, "original image has no stored detection");
        var attacked = MDIPRegionEvidence.attack(MDIPRegionEvidence.load(db, p.id()), anchor, src.label(), g.target());
        var rec = MDIPRegionEvidence.recovery(MDIPRegionEvidence.load(db, id), anchor, src.label(), g.target());
        if (rec.status() != MDIPRegionEvidence.Recovery.RECOVERED)
            return Plan.refuse(Kind.REPAIRED, id, "recovery is " + rec.status() + " (" + rec.reason() + "); kept internally");
        String algorithm = repairAlgorithm(db, id);
        if (algorithm == null) return Plan.refuse(Kind.REPAIRED, id, "no recorded repair filter for this image");
        return new Plan(Kind.REPAIRED, id, repairedName(src.label(), attacked.dominantLabel(), rec.dominantLabel(),
                rec.dominantConfidence(), algorithm), r.file(), src.label(), attacked.dominantLabel(), rec.dominantLabel(),
                rec.dominantConfidence(), null, algorithm, null);
    }

    private static String provenanceKind(Connection db, long id) {
        try (PreparedStatement ps = db.prepareStatement("SELECT kind FROM restoration_provenance WHERE result_image_id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        } catch (Exception noTable) {
            return null;
        }
    }

    private static String repairAlgorithm(Connection db, long id) {
        try (PreparedStatement ps = db.prepareStatement("SELECT filter_name FROM restoration_provenance WHERE result_image_id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next() && rs.getString(1) != null) return repair(rs.getString(1), null); }
        } catch (Exception ignored) { }
        try (PreparedStatement ps = db.prepareStatement("SELECT operation, parameters FROM filter_log WHERE image_id=? ORDER BY step DESC, id DESC LIMIT 1")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return repair(rs.getString(1), rs.getString(2)); }
        } catch (Exception ignored) { }
        return null;
    }

    /** null when the saved poisoned image respects the recorded L-inf budget against its source. */
    static String perturbationProblem(Path clean, Path poisoned, int epsilon) throws Exception {
        BufferedImage a = ImageIO.read(clean.toFile()), b = ImageIO.read(poisoned.toFile());
        if (a == null || b == null) return "source or attacked image is unreadable";
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight())
            return "attacked image size differs from its source; perturbation cannot be verified";
        int max = 0;
        for (int y = 0; y < a.getHeight(); y++) for (int x = 0; x < a.getWidth(); x++) {
            int p = a.getRGB(x, y), q = b.getRGB(x, y);
            for (int s = 0; s <= 16; s += 8) max = Math.max(max, Math.abs(((p >> s) & 255) - ((q >> s) & 255)));
        }
        return max <= epsilon ? null : "saved perturbation L-inf " + max + "/255 exceeds the recorded budget " + epsilon + "/255";
    }

    // ------------------------------------------------------------------ writing
    static boolean isPng(byte[] bytes) {
        if (bytes.length < PNG_MAGIC.length) return false;
        for (int i = 0; i < PNG_MAGIC.length; i++) if (bytes[i] != PNG_MAGIC[i]) return false;
        return true;
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hex = new StringBuilder();
        for (byte b : d) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    private static boolean samePixels(BufferedImage a, BufferedImage b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return false;
        for (int y = 0; y < a.getHeight(); y++) for (int x = 0; x < a.getWidth(); x++)
            if ((a.getRGB(x, y) & 0xFFFFFF) != (b.getRGB(x, y) & 0xFFFFFF)) return false;
        return true;
    }

    /** Lossless PNG bytes of the stored (unannotated) image; re-encoding only after a pixel check. */
    static byte[] pngBytes(Path source) throws Exception {
        if (!Files.isRegularFile(source)) throw new IllegalStateException("Stored image missing: " + source);
        byte[] raw = Files.readAllBytes(source);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(raw));
        if (decoded == null) throw new IllegalStateException("Stored image is unreadable: " + source);
        if (isPng(raw)) return raw;
        BufferedImage rgb = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < rgb.getHeight(); y++) for (int x = 0; x < rgb.getWidth(); x++) rgb.setRGB(x, y, decoded.getRGB(x, y));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(rgb, "png", out)) throw new IllegalStateException("PNG encoder unavailable");
        byte[] png = out.toByteArray();
        if (!samePixels(decoded, ImageIO.read(new ByteArrayInputStream(png))))
            throw new IllegalStateException("PNG conversion changed pixels: " + source);
        return png;
    }

    private static Result write(Connection db, Path root, Plan plan, boolean replace) throws Exception {
        if (plan.refusal() != null) {
            record(db, root, plan, null, null, Status.REFUSED, plan.refusal());
            return new Result(plan.kind(), plan.imageId(), Status.REFUSED, null, null, plan.refusal());
        }
        Path dir = MDIPPaths.images(root);
        Files.createDirectories(dir);
        Path target = dir.resolve(plan.filename());
        byte[] png = pngBytes(plan.source());
        String sha = sha256(png);
        if (Files.exists(target)) {
            byte[] existing = Files.readAllBytes(target);
            if (sha.equals(sha256(existing))) {
                record(db, root, plan, target, sha, Status.DUPLICATE_SKIPPED, "identical file already exported");
                return new Result(plan.kind(), plan.imageId(), Status.DUPLICATE_SKIPPED, plan.filename(), target,
                        "identical image already in images/");
            }
            if (!replace) {
                String msg = "a DIFFERENT image already uses images/" + plan.filename()
                        + "; existing file kept. Choose which image to submit (export again with replace).";
                record(db, root, plan, target, sha, Status.COLLISION, msg);
                return new Result(plan.kind(), plan.imageId(), Status.COLLISION, plan.filename(), target, msg);
            }
        }
        boolean replaced = Files.exists(target);
        Path tmp = Files.createTempFile(dir, ".export", ".tmp");
        try {
            Files.write(tmp, png);
            verifyExport(tmp, plan.source());
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        try (PreparedStatement ps = db.prepareStatement("UPDATE export_records SET selected=0 WHERE filename=?")) {
            ps.setString(1, plan.filename());
            ps.executeUpdate();
        }
        Status st = replaced ? Status.REPLACED : Status.EXPORTED;
        record(db, root, plan, target, sha, st, replaced ? "user selected this image for the file name" : "exported");
        writeManifest(db, root);
        return new Result(plan.kind(), plan.imageId(), st, plan.filename(), target, "verified PNG, unannotated stored pixels");
    }

    /** Genuine PNG, readable, same dimensions and pixels as the stored (evaluated) image. */
    static void verifyExport(Path exported, Path source) throws Exception {
        byte[] bytes = Files.readAllBytes(exported);
        if (!isPng(bytes)) throw new IllegalStateException("Export is not a PNG file");
        BufferedImage out = ImageIO.read(new ByteArrayInputStream(bytes)), in = ImageIO.read(source.toFile());
        if (out == null || in == null || !samePixels(out, in))
            throw new IllegalStateException("Exported pixels differ from the stored image " + source);
    }

    private static void record(Connection db, Path root, Plan plan, Path target, String sha, Status st, String msg) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("""
                INSERT INTO export_records(created_utc,kind,image_id,filename,export_path,sha256,original_label,attacked_label,
                    result_label,confidence,model,algorithm,status,selected,message) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            ps.setString(1, Instant.now().toString());
            ps.setString(2, plan.kind().name());
            ps.setLong(3, plan.imageId());
            ps.setString(4, plan.filename());
            ps.setString(5, target == null ? null : MDIPPaths.portable(target));
            ps.setString(6, sha);
            ps.setString(7, plan.original());
            ps.setString(8, plan.attacked());
            ps.setString(9, plan.result());
            if (Double.isNaN(plan.confidence())) ps.setNull(10, java.sql.Types.REAL); else ps.setDouble(10, plan.confidence());
            ps.setString(11, plan.model());
            ps.setString(12, plan.algorithm());
            ps.setString(13, st.name());
            ps.setInt(14, st == Status.EXPORTED || st == Status.REPLACED ? 1 : 0);
            ps.setString(15, msg);
            ps.executeUpdate();
        }
        if (st == Status.DUPLICATE_SKIPPED) {   // the identical file stays the selected one
            try (PreparedStatement ps = db.prepareStatement(
                    "UPDATE export_records SET selected=1 WHERE id=(SELECT MAX(id) FROM export_records WHERE filename=? "
                            + "AND sha256=? AND status IN ('EXPORTED','REPLACED')) AND NOT EXISTS (SELECT 1 FROM export_records "
                            + "WHERE filename=? AND selected=1)")) {
                ps.setString(1, plan.filename()); ps.setString(2, sha); ps.setString(3, plan.filename());
                ps.executeUpdate();
            }
        }
    }

    /** Internal provenance listing (never written into images/). */
    static void writeManifest(Connection db, Path root) throws Exception {
        Path out = MDIPPaths.results(root).resolve("export/submission_manifest.csv");
        Files.createDirectories(out.getParent());
        StringBuilder csv = new StringBuilder("filename,kind,image_id,original_label,attacked_label,result_label,confidence,model,algorithm,sha256,exported_utc\n");
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT filename,kind,image_id,original_label,attacked_label,result_label,confidence,model,algorithm,sha256,created_utc "
                        + "FROM export_records WHERE selected=1 ORDER BY filename")) {
            while (rs.next()) {
                for (int i = 1; i <= 11; i++) {
                    String v = rs.getString(i);
                    csv.append(v == null ? "" : v.replace(",", ";")).append(i == 11 ? "\n" : ",");
                }
            }
        }
        Files.writeString(out, csv, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ public API (GUI and CLI)
    public static Result export(Kind kind, long imageId, boolean replace) throws Exception {
        Path root = MDIPPaths.root();
        try (Connection db = connect(root)) {
            Plan plan = switch (kind) {
                case ORIGINAL -> planOriginal(db, root, imageId);
                case ATTACKED -> planAttacked(db, root, imageId);
                case REPAIRED -> planRepaired(db, root, imageId);
            };
            return write(db, root, plan, replace);
        }
    }

    /** Kind implied by a stored status (clean -> original, poisoned -> attacked, restored -> repaired). */
    public static Kind kindFor(String status) {
        return switch (status == null ? "" : status) {
            case "clean" -> Kind.ORIGINAL;
            case "poisoned" -> Kind.ATTACKED;
            case "restored" -> Kind.REPAIRED;
            default -> throw new IllegalArgumentException("Images with status '" + status + "' are not submission images.");
        };
    }

    /** Original + attacked + every verified repaired child of one poisoned experiment. */
    public static List<Result> exportExperiment(long poisonedId, boolean replace) throws Exception {
        List<Result> out = new ArrayList<>();
        Path root = MDIPPaths.root();
        Long source;
        List<Long> restored = new ArrayList<>();
        try (Connection db = connect(root)) {
            Img p = image(db, root, poisonedId);
            if (!"poisoned".equals(p.status())) throw new IllegalArgumentException("Image " + poisonedId + " is not a poisoned experiment.");
            source = p.parent();
            try (PreparedStatement ps = db.prepareStatement("SELECT id FROM images WHERE parent_id=? AND status='restored' ORDER BY id")) {
                ps.setLong(1, poisonedId);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) restored.add(rs.getLong(1)); }
            }
        }
        Result attacked = export(Kind.ATTACKED, poisonedId, replace);
        if (attacked.status() == Status.REFUSED) { out.add(attacked); return out; }   // nothing else from an unverified attack
        if (source != null) out.add(export(Kind.ORIGINAL, source, replace));
        out.add(attacked);
        for (long r : restored) out.add(export(Kind.REPAIRED, r, replace));
        return out;
    }

    public static List<Result> exportAllVerified(boolean replace) throws Exception {
        Path root = MDIPPaths.root();
        List<Long> poisoned = new ArrayList<>();
        try (Connection db = connect(root); Statement s = db.createStatement();
             ResultSet rs = s.executeQuery("SELECT id FROM images WHERE status='poisoned' ORDER BY id")) {
            while (rs.next()) poisoned.add(rs.getLong(1));
        }
        List<Result> out = new ArrayList<>();
        for (long id : poisoned) {
            List<Result> r = exportExperiment(id, replace);
            if (r.size() == 1 && r.get(0).status() == Status.REFUSED) out.add(r.get(0)); else out.addAll(r);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        boolean replace = List.of(args).contains("--replace");
        List<String> a = new ArrayList<>(List.of(args));
        a.remove("--replace");
        if (a.isEmpty()) {
            System.out.println("Usage: java MDIPImageExporter original|attacked|repaired <imageId> [--replace]\n"
                    + "       java MDIPImageExporter experiment <poisonedId> [--replace]\n"
                    + "       java MDIPImageExporter all [--replace]\n"
                    + "       java MDIPImageExporter list");
            return;
        }
        List<Result> results = new ArrayList<>();
        switch (a.get(0)) {
            case "original" -> results.add(export(Kind.ORIGINAL, Long.parseLong(a.get(1)), replace));
            case "attacked" -> results.add(export(Kind.ATTACKED, Long.parseLong(a.get(1)), replace));
            case "repaired" -> results.add(export(Kind.REPAIRED, Long.parseLong(a.get(1)), replace));
            case "experiment" -> results.addAll(exportExperiment(Long.parseLong(a.get(1)), replace));
            case "all" -> results.addAll(exportAllVerified(replace));
            case "list" -> {
                Path root = MDIPPaths.root();
                try (Connection db = connect(root); Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                        "SELECT id,created_utc,kind,image_id,status,selected,filename,message FROM export_records ORDER BY id")) {
                    while (rs.next()) System.out.printf(Locale.ROOT, "%d %s %s image %d %s selected=%d %s %s%n", rs.getLong(1),
                            rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getInt(6),
                            rs.getString(7), rs.getString(8) == null ? "" : rs.getString(8));
                }
                return;
            }
            default -> throw new IllegalArgumentException("Unknown command " + a.get(0));
        }
        results.forEach(r -> System.out.println(r.describe()));
        System.out.println("Submission folder: " + MDIPPaths.images(MDIPPaths.root()));
        if (results.stream().anyMatch(r -> r.status() == Status.COLLISION)) System.exit(3);
        if (!a.get(0).equals("all") && results.stream().allMatch(r -> r.status() == Status.REFUSED)) System.exit(2);
    }
}
