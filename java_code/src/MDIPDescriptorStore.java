import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * SQLite-backed, content-addressed CBIR image index (Java 17+).
 *
 * <p>Every image is represented by a joint 8x8x8 (512-bin), L1-normalized RGB
 * histogram. Eight intensity buckets per channel balance cost and color
 * discrimination without requiring a learned model. Histogram intersection
 * is symmetric, inexpensive and bounded by [0,1] for normalized histograms.
 * It is reasonably stable under small pixel changes but does not encode object
 * shape or semantic class; use detection and reviewed labels separately.
 *
 * <p>SHA-256 of the source image bytes detects stale descriptors, even if a
 * file is replaced by another image with the same dimensions and timestamp.
 * Schema migrations are intentionally explicit: first run the provided
 * mdip_migrate_descriptors.py, which creates a consistent SQLite backup.
 */
public final class MDIPDescriptorStore {
    private static final int BINS = 512;
    private MDIPDescriptorStore() {}
    private record Match(long id, String label, String status, double score) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); return; }
        Path root = root();
        Path database = root.resolve("java_code/database/mdip.sqlite");
        if (!Files.isRegularFile(database)) throw new IllegalStateException("Missing " + database);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            initialize(db);
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "sync" -> {
                    if (args.length > 2 || (args.length == 2 && !"--force".equals(args[1]))) {
                        usage(); return;
                    }
                    requireHashSchema(db);
                    sync(db, root, args.length == 2);
                }
                case "verify" -> {
                    if (args.length != 1) { usage(); return; }
                    requireHashSchema(db);
                    verify(db, root);
                }
                case "ensure" -> {   // index + verify ONE image, with retry
                    if (args.length != 2) { usage(); return; }
                    IndexResult r = ensureIndexed(Long.parseLong(args[1]), 3);
                    System.out.println(r.describe());
                    if (!r.indexed()) throw new IllegalStateException(r.describe());
                }
                case "missing" -> {  // list images without a descriptor
                    List<Long> ids = unindexedIds();
                    System.out.println(ids.isEmpty()
                            ? "All images have a CBIR descriptor."
                            : ids.size() + " image(s) without a CBIR descriptor: " + ids
                            + "  -> retry: MDIPDescriptorStore sync  (or ensure <id>)");
                }
                case "search" -> {
                    if (args.length < 2 || args.length > 3) { usage(); return; }
                    int limit = args.length == 3 ? Integer.parseInt(args[2]) : 5;
                    if (limit < 1 || limit > 100) throw new IllegalArgumentException("Limit must be 1..100");
                    Path query = resolve(root, args[1]);
                    if (!Files.isRegularFile(query)) throw new IllegalArgumentException("Missing query image: " + query);
                    search(db, query, limit);
                }
                default -> usage();
            }
        }
    }

    private static void usage() {
        System.out.println("MDIPDescriptorStore sync [--force] | verify | ensure <imageId> | missing | search <imagePath> [topK]");
    }

    private static Path root() {
        for (Path p = Path.of("").toAbsolutePath().normalize(); p != null; p = p.getParent())
            if (Files.isRegularFile(p.resolve("java_code/pom.xml"))) return p;
        throw new IllegalStateException("Run inside the MDIP repository (java_code/pom.xml not found)");
    }

    private static Path resolve(Path root, String value) {
        Path p = Path.of(value);
        return (p.isAbsolute() ? p : root.resolve(p)).toAbsolutePath().normalize();
    }

    static void initialize(Connection db) throws Exception {
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA foreign_keys=ON");
            s.execute("""
                CREATE TABLE IF NOT EXISTS descriptors (
                    image_id INTEGER PRIMARY KEY REFERENCES images(id) ON DELETE CASCADE,
                    descriptor_type TEXT NOT NULL,
                    bins BLOB NOT NULL,
                    width INTEGER NOT NULL,
                    height INTEGER NOT NULL,
                    updated_at TEXT NOT NULL,
                    source_sha256 TEXT,
                    source_mtime_ms INTEGER
                )
                """);
            // V5 backward-compatible migration: descriptor version 2 adds an edge-orientation
            // histogram. Existing rows keep version 1 and are re-indexed by ensure/sync.
            Set<String> columns = new HashSet<>();
            try (ResultSet r = s.executeQuery("PRAGMA table_info(descriptors)")) {
                while (r.next()) columns.add(r.getString("name"));
            }
            if (!columns.contains("descriptor_version"))
                s.execute("ALTER TABLE descriptors ADD COLUMN descriptor_version INTEGER NOT NULL DEFAULT 1");
            if (!columns.contains("edge_bins"))
                s.execute("ALTER TABLE descriptors ADD COLUMN edge_bins BLOB");
        }
    }

    static final String TYPE_V2 = "RGB_JOINT_8x8x8_L1+EDGE_ORIENT_17";

    // ------------------------------------------------------------------
    // Per-image indexing with an explicit, verified result (v4)
    // ------------------------------------------------------------------

    /** Outcome of indexing one image. indexed=true only after the stored row was re-verified. */
    public record IndexResult(long imageId, boolean indexed, int attempts, String error) {
        public String describe() {
            return indexed
                    ? "CBIR descriptor verified for image " + imageId + " (attempts: " + attempts + ")."
                    : "CBIR descriptor MISSING for image " + imageId + " after " + attempts
                    + " attempt(s): " + error;
        }
    }

    /**
     * Index one image and verify the stored descriptor (row exists, correct size,
     * hash equals the current file). Retries transient failures. Never throws:
     * the image record itself is never touched, so a saved image is preserved.
     * Safe to call repeatedly (an up-to-date descriptor is only re-verified).
     */
    public static IndexResult ensureIndexed(long imageId, int maxAttempts) {
        String lastError = "unknown error";
        int attempts = 0;
        for (int attempt = 1; attempt <= Math.max(1, maxAttempts); attempt++) {
            attempts = attempt;
            try {
                Path root = root();
                Path database = root.resolve("java_code/database/mdip.sqlite");
                if (!Files.isRegularFile(database)) return new IndexResult(imageId, false, attempt, "database missing");
                try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
                    initialize(db);
                    requireHashSchema(db);
                    indexOne(db, root, imageId);
                    String problem = verifyOne(db, root, imageId);
                    if (problem == null) return new IndexResult(imageId, true, attempt, null);
                    lastError = problem;
                }
            } catch (Exception error) {
                lastError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            }
            try { Thread.sleep(150L * attempt); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); break; }
        }
        return new IndexResult(imageId, false, attempts, lastError);
    }

    /** IDs of images that have no descriptor row or an outdated descriptor version. */
    public static List<Long> unindexedIds() throws Exception {
        Path database = root().resolve("java_code/database/mdip.sqlite");
        List<Long> ids = new ArrayList<>();
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database)) {
            initialize(db);
            try (Statement s = db.createStatement();
                 ResultSet rs = s.executeQuery("SELECT i.id FROM images i LEFT JOIN descriptors d "
                         + "ON d.image_id=i.id WHERE d.image_id IS NULL OR COALESCE(d.descriptor_version,1)<"
                         + MDIPClassCBIR.DESCRIPTOR_VERSION + " ORDER BY i.id")) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
        }
        return ids;
    }

    private static void indexOne(Connection db, Path root, long imageId) throws Exception {
        String file;
        try (PreparedStatement ps = db.prepareStatement("SELECT file_path FROM images WHERE id=?")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Image ID " + imageId + " does not exist");
                file = rs.getString(1);
            }
        }
        Path imagePath = resolve(root, file);
        if (!Files.isRegularFile(imagePath)) throw new IllegalArgumentException("Source image missing: " + imagePath);
        String currentHash = sha256(imagePath);
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT source_sha256, COALESCE(descriptor_version,1) FROM descriptors WHERE image_id=?")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && currentHash.equalsIgnoreCase(rs.getString(1))
                        && rs.getInt(2) >= MDIPClassCBIR.DESCRIPTOR_VERSION) return;   // already current
            }
        }
        BufferedImage img = read(imagePath);
        try (PreparedStatement ps = db.prepareStatement("""
                INSERT INTO descriptors
                    (image_id, descriptor_type, bins, width, height, updated_at, source_sha256, source_mtime_ms,
                     descriptor_version, edge_bins)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(image_id) DO UPDATE SET
                    descriptor_type=excluded.descriptor_type, bins=excluded.bins,
                    width=excluded.width, height=excluded.height, updated_at=excluded.updated_at,
                    source_sha256=excluded.source_sha256, source_mtime_ms=excluded.source_mtime_ms,
                    descriptor_version=excluded.descriptor_version, edge_bins=excluded.edge_bins
                """)) {
            ps.setLong(1, imageId);
            ps.setString(2, TYPE_V2);
            ps.setBytes(3, serialize(histogram(img)));
            ps.setInt(4, img.getWidth());
            ps.setInt(5, img.getHeight());
            ps.setString(6, Instant.now().toString());
            ps.setString(7, currentHash);
            ps.setLong(8, Files.getLastModifiedTime(imagePath).toMillis());
            ps.setInt(9, MDIPClassCBIR.DESCRIPTOR_VERSION);
            ps.setBytes(10, serialize(MDIPClassCBIR.edgeHistogram(img)));
            ps.executeUpdate();
        }
    }

    /** null when the stored descriptor is valid and current, else the problem. */
    private static String verifyOne(Connection db, Path root, long imageId) throws Exception {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT d.bins, d.source_sha256, i.file_path, COALESCE(d.descriptor_version,1), d.edge_bins FROM images i "
                        + "LEFT JOIN descriptors d ON d.image_id=i.id WHERE i.id=?")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return "image record missing";
                byte[] bins = rs.getBytes(1);
                if (bins == null) return "no descriptor row";
                if (bins.length != BINS * Double.BYTES) return "descriptor has wrong size " + bins.length;
                if (rs.getInt(4) < MDIPClassCBIR.DESCRIPTOR_VERSION) return "descriptor version " + rs.getInt(4) + " is outdated (re-index)";
                byte[] edges = rs.getBytes(5);
                if (edges == null || edges.length != MDIPClassCBIR.EDGE_BINS * Double.BYTES) return "edge descriptor missing or malformed";
                Path imagePath = resolve(root, rs.getString(3));
                if (!Files.isRegularFile(imagePath)) return "source image missing";
                if (!sha256(imagePath).equalsIgnoreCase(rs.getString(2))) return "descriptor is stale";
                return null;
            }
        }
    }

    private static void requireHashSchema(Connection db) throws Exception {
        Set<String> columns = new HashSet<>();
        try (Statement s = db.createStatement();
             ResultSet r = s.executeQuery("PRAGMA table_info(descriptors)")) {
            while (r.next()) columns.add(r.getString("name"));
        }
        if (!columns.contains("source_sha256") || !columns.contains("source_mtime_ms")) {
            throw new IllegalStateException(
                    "Descriptor hash migration required. Close the GUI, run " +
                    "python mdip_migrate_descriptors.py (creates SQLite backup), " +
                    "then run MDIPDescriptorStore sync.");
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        byte[] bytes = digest.digest();
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    private static double[] histogram(BufferedImage im) {
        double[] values = new double[BINS];
        int w = im.getWidth(), h = im.getHeight();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int rgb = im.getRGB(x, y);
            int r = (rgb >>> 16) & 255, g = (rgb >>> 8) & 255, b = rgb & 255;
            values[((r >>> 5) * 8 + (g >>> 5)) * 8 + (b >>> 5)]++;
        }
        double count = (double) w * h;
        for (int i = 0; i < BINS; i++) values[i] /= count;
        return values;
    }

    private static BufferedImage read(Path file) throws Exception {
        BufferedImage img = ImageIO.read(file.toFile());
        if (img == null) throw new IllegalArgumentException("Unsupported image: " + file);
        return img;
    }

    private static byte[] serialize(double[] hist) {
        ByteBuffer buffer = ByteBuffer.allocate(hist.length * Double.BYTES);
        for (double v : hist) buffer.putDouble(v);
        return buffer.array();
    }

    private static double[] deserializeEdges(byte[] bytes) {
        if (bytes == null || bytes.length != MDIPClassCBIR.EDGE_BINS * Double.BYTES) return null;   // v1 row
        double[] values = new double[MDIPClassCBIR.EDGE_BINS];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        for (int i = 0; i < values.length; i++) values[i] = buffer.getDouble();
        return values;
    }

    private static double[] deserialize(byte[] bytes) {
        if (bytes == null || bytes.length != BINS * Double.BYTES)
            throw new IllegalArgumentException("Malformed RGB histogram in database");
        double[] values = new double[BINS];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        for (int i = 0; i < BINS; i++) values[i] = buffer.getDouble();
        return values;
    }

    private static void sync(Connection db, Path root, boolean force) throws Exception {
        Map<Long, String> hashes = new HashMap<>();
        try (Statement s = db.createStatement();
             ResultSet rs = s.executeQuery("SELECT image_id, source_sha256, COALESCE(descriptor_version,1) FROM descriptors")) {
            // an outdated descriptor version is treated like a stale hash, so sync re-indexes it
            while (rs.next()) hashes.put(rs.getLong(1),
                    rs.getInt(3) >= MDIPClassCBIR.DESCRIPTOR_VERSION ? rs.getString(2) : "outdated-version");
        }
        List<String[]> images = new ArrayList<>();
        try (Statement s = db.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, file_path FROM images ORDER BY id")) {
            while (rs.next()) images.add(new String[]{rs.getString(1), rs.getString(2)});
        }
        int added = 0, updated = 0, skipped = 0, errors = 0;
        String sql = """
                INSERT INTO descriptors
                    (image_id, descriptor_type, bins, width, height, updated_at, source_sha256, source_mtime_ms,
                     descriptor_version, edge_bins)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(image_id) DO UPDATE SET
                    descriptor_type=excluded.descriptor_type,
                    bins=excluded.bins,
                    width=excluded.width,
                    height=excluded.height,
                    updated_at=excluded.updated_at,
                    source_sha256=excluded.source_sha256,
                    source_mtime_ms=excluded.source_mtime_ms,
                    descriptor_version=excluded.descriptor_version,
                    edge_bins=excluded.edge_bins
                """;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            for (String[] row : images) {
                long id = Long.parseLong(row[0]);
                boolean existed = hashes.containsKey(id);
                try {
                    Path imagePath = resolve(root, row[1]);
                    if (!Files.isRegularFile(imagePath))
                        throw new IllegalArgumentException("Source image missing: " + imagePath);
                    String currentHash = sha256(imagePath);
                    if (!force && existed && currentHash.equals(hashes.get(id))) {
                        skipped++;
                        continue;
                    }
                    BufferedImage img = read(imagePath);
                    ps.setLong(1, id);
                    ps.setString(2, TYPE_V2);
                    ps.setBytes(3, serialize(histogram(img)));
                    ps.setInt(4, img.getWidth());
                    ps.setInt(5, img.getHeight());
                    ps.setString(6, Instant.now().toString());
                    ps.setString(7, currentHash);
                    ps.setLong(8, Files.getLastModifiedTime(imagePath).toMillis());
                    ps.setInt(9, MDIPClassCBIR.DESCRIPTOR_VERSION);
                    ps.setBytes(10, serialize(MDIPClassCBIR.edgeHistogram(img)));
                    ps.executeUpdate();
                    if (existed) updated++; else added++;
                } catch (Exception ex) {
                    errors++;
                    System.out.println("Cannot index ID " + id + ": " + ex.getMessage());
                }
            }
        }
        System.out.printf("Descriptor index: added=%d, updated=%d, alreadyIndexed=%d, errors=%d%n",
                added, updated, skipped, errors);
        if (errors > 0)
            throw new IllegalStateException("Descriptor synchronization incomplete: " + errors + " errors");
        verify(db, root);
    }

    private static void verify(Connection db, Path root) throws Exception {
        long images, indexed, missing, outdated;
        try (Statement s = db.createStatement();
             ResultSet rs = s.executeQuery("""
                SELECT (SELECT COUNT(*) FROM images), (SELECT COUNT(*) FROM descriptors),
                  (SELECT COUNT(*) FROM images i LEFT JOIN descriptors d ON d.image_id=i.id
                   WHERE d.image_id IS NULL),
                  (SELECT COUNT(*) FROM descriptors WHERE COALESCE(descriptor_version,1)<"""
                + MDIPClassCBIR.DESCRIPTOR_VERSION + ")")) {
            rs.next();
            images = rs.getLong(1);
            indexed = rs.getLong(2);
            missing = rs.getLong(3);
            outdated = rs.getLong(4);
        }
        int stale = 0, missingFiles = 0, unchecked = 0;
        try (Statement s = db.createStatement();
             ResultSet rs = s.executeQuery("""
                SELECT i.id, i.file_path, d.source_sha256
                  FROM images i LEFT JOIN descriptors d ON d.image_id=i.id
                """)) {
            while (rs.next()) {
                String knownHash = rs.getString(3);
                if (knownHash == null || knownHash.isBlank()) {
                    unchecked++;
                    continue;
                }
                Path path = resolve(root, rs.getString(2));
                if (!Files.isRegularFile(path)) { missingFiles++; continue; }
                if (!sha256(path).equalsIgnoreCase(knownHash)) stale++;
            }
        }
        System.out.printf("Images: %d | Persisted descriptors: %d | Missing: %d | Stale: %d | Unhashed: %d | Outdated version: %d%n",
                images, indexed, missing, stale, unchecked, outdated);
        if (missing != 0 || stale != 0 || missingFiles != 0 || unchecked != 0 || outdated != 0)
            throw new IllegalStateException(
                    "Descriptor check failed (missing=" + missing + ", stale=" + stale + ", outdated=" + outdated +
                    ", absent files=" + missingFiles + ", unhashed=" + unchecked + "). " +
                    "Run MDIPDescriptorStore sync.");
    }

    private static void search(Connection db, Path image, int limit) throws Exception {
        BufferedImage queryImage = read(image);
        double[] query = histogram(queryImage), queryEdges = MDIPClassCBIR.edgeHistogram(queryImage);
        List<Match> matches = new ArrayList<>();
        try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery("""
                SELECT d.image_id, i.known_label, i.status, d.bins, d.edge_bins FROM descriptors d
                  JOIN images i ON i.id=d.image_id
                """)) {
            while (rs.next()) {
                double[] stored = deserialize(rs.getBytes(4));
                double score = MDIPClassCBIR.similarity(query, queryEdges, stored, deserializeEdges(rs.getBytes(5)));
                matches.add(new Match(rs.getLong(1), rs.getString(2), rs.getString(3), score));
            }
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed());
        System.out.printf(Locale.US, "CBIR descriptor v%d: RGB joint histogram (8x8x8) + edge-orientation histogram (17), "
                + "histogram intersection, score = %.2f*colour + %.2f*edges (colour only for v1 rows)%n",
                MDIPClassCBIR.DESCRIPTOR_VERSION, 1 - MDIPClassCBIR.EDGE_WEIGHT, MDIPClassCBIR.EDGE_WEIGHT);
        for (int i = 0; i < Math.min(limit, matches.size()); i++) {
            Match m = matches.get(i);
            System.out.printf(Locale.US, "Rank %d | Image ID %d | similarity %.6f | %s | %s%n",
                    i + 1, m.id(), m.score(), m.label(), m.status());
        }
    }
}
