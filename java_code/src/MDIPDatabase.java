
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;

public class MDIPDatabase {

    // 8 bins per channel: 8 x 8 x 8 = 512 features
    private static final int BINS = 8;
    private static final int FEATURES = 512;

    private static final Path ROOT = projectRoot();
    private static final Path DB =
            ROOT.resolve("java_code/database/mdip.sqlite");
    private static final Path STORE =
            ROOT.resolve("java_code/database/image_store");

    // =========================================
    // MAIN APPLICATION
    // =========================================

    /**
     * V5: create or upgrade EVERY table of the application in one place (idempotent,
     * backward compatible: CREATE TABLE IF NOT EXISTS + ALTER TABLE ADD COLUMN only).
     * Each table keeps its owning class; this method only calls them.
     */
    static void migrateAll(Connection db) throws Exception {
        MDIPAutoIngest.createAuditTable(db);
        MDIPCleanControl.createTable(db);
        MDIPDiagnosis.createTable(db);
        MDIPAdaptiveRecovery.createAuditTable(db);
        MDIPGuidedAttack.createRunTable(db);
        MDIPGuidedAttack.createAttemptTable(db);
        MDIPLogImporter.createTable(db);
        MDIPDescriptorStore.initialize(db);
        MDIPImageExporter.ensureSchema(db);
        MDIPDesktopGUI.createLabelAuditTable(db);
    }

    public static void main(String[] args)
            throws Exception {

        if (args.length == 0) {
            usage();
            return;
        }

        Files.createDirectories(STORE);

        try (Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + DB)) {

            try (Statement st = db.createStatement()) {
                st.execute("PRAGMA foreign_keys = ON");
            }

            createSchema(db);

            String command = args[0]
                    .toLowerCase(Locale.ROOT);

            switch (command) {

                case "init", "migrate" -> {
                    migrateAll(db);
                    System.out.println("Database created/migrated (all V5 tables): " + DB);
                }

                case "ingest" -> {

                    if (args.length < 4 || args.length > 5) {
                        usage();
                        return;
                    }

                    String status = args[2]
                            .toLowerCase(Locale.ROOT);

                    checkStatus(status);

                    Long parent = args.length == 5
                            ? Long.parseLong(args[4])
                            : null;

                    if ((status.equals("poisoned")
                            || status.equals("restored"))
                            && parent == null) {

                        throw new IllegalArgumentException(
                                "Poisoned/restored images "
                                        + "require parentId"
                        );
                    }

                    long id = ingest(
                            db,
                            inputPath(args[1]),
                            status,
                            args[3],
                            parent
                    );

                    System.out.println(
                            "Saved image ID: " + id
                    );
                }

                case "list" -> list(db);

                case "search-text" -> {
                    if (args.length != 2) {
                        usage();
                        return;
                    }
                    textSearch(db, args[1]);
                }

                case "search-image" -> {

                    if (args.length < 2 || args.length > 3) {
                        usage();
                        return;
                    }

                    int limit = args.length == 3
                            ? Integer.parseInt(args[2])
                            : 5;

                    imageSearch(
                            db,
                            inputPath(args[1]),
                            limit
                    );
                }

                case "lineage" -> {
                    if (args.length != 2) {
                        usage();
                        return;
                    }
                    lineage(db, Long.parseLong(args[1]));
                }

                case "record-filter" -> {

                    if (args.length != 5) {
                        usage();
                        return;
                    }

                    long id = Long.parseLong(args[1]);
                    requireId(db, id);

                    String sql =
                            "INSERT INTO filter_log"
                                    + "(image_id,step,operation,"
                                    + "parameters,created_at) "
                                    + "VALUES(?,?,?,?,CURRENT_TIMESTAMP)";

                    try (PreparedStatement ps =
                                 db.prepareStatement(sql)) {

                        ps.setLong(1, id);
                        ps.setInt(
                                2, Integer.parseInt(args[2])
                        );
                        ps.setString(3, args[3]);
                        ps.setString(4, args[4]);

                        ps.executeUpdate();
                    }

                    System.out.println(
                            "Filter operation recorded."
                    );
                }

                case "record-detection" -> {

                    if (args.length != 8) {
                        usage();
                        return;
                    }

                    long id = Long.parseLong(args[1]);
                    requireId(db, id);

                    double confidence =
                            Double.parseDouble(args[3]);

                    if (confidence < 0 || confidence > 1) {
                        throw new IllegalArgumentException(
                                "Confidence must be 0..1"
                        );
                    }

                    String sql =
                            "INSERT INTO detections"
                                    + "(image_id,label,confidence,"
                                    + "x1,y1,x2,y2) VALUES(?,?,?,?,?,?,?)";

                    try (PreparedStatement ps =
                                 db.prepareStatement(sql)) {

                        ps.setLong(1, id);
                        ps.setString(2, args[2]);
                        ps.setDouble(3, confidence);

                        for (int i = 4; i < 8; i++) {
                            ps.setDouble(
                                    i, Double.parseDouble(args[i])
                            );
                        }

                        ps.executeUpdate();
                    }

                    System.out.println(
                            "Detection recorded."
                    );
                }

                case "record-attack" -> {

                    if (args.length != 6 && args.length != 8) {
                        usage();
                        return;
                    }

                    long id = Long.parseLong(args[1]);
                    requireId(db, id);

                    Long ref = args[5].equals("-")
                            ? null
                            : Long.parseLong(args[5]);

                    if (ref != null) {
                        requireId(db, ref);
                    }

                    double epsilon =
                            Double.parseDouble(args[4]);

                    if (epsilon <= 0 || epsilon > 255) {
                        throw new IllegalArgumentException(
                                "Invalid epsilon in pixel units"
                        );
                    }

                    Integer attackSeed = null;
                    Integer attackSteps = null;
                    if (args.length == 8) {
                        attackSeed = Integer.parseInt(args[6]);
                        attackSteps = Integer.parseInt(args[7]);
                        if (attackSeed < 0 || attackSteps < 1 || attackSteps > 100) {
                            throw new IllegalArgumentException(
                                    "Invalid attack seed or iteration count."
                            );
                        }
                    }

                    String sql =
                            "INSERT INTO attacks"
                                    + "(image_id,attack_type,"
                                    + "target_label,epsilon_pixels,"
                                    + "reference_image_id,seed,steps,alpha,created_at) "
                                    + "VALUES(?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)";

                    try (PreparedStatement ps =
                                 db.prepareStatement(sql)) {

                        ps.setLong(1, id);
                        ps.setString(2, args[2]);
                        ps.setString(3, args[3]);
                        ps.setDouble(4, epsilon);

                        if (ref == null) {
                            ps.setNull(5, Types.INTEGER);
                        } else {
                            ps.setLong(5, ref);
                        }

                        if (attackSeed == null) {
                            ps.setNull(6, Types.INTEGER);
                            ps.setNull(7, Types.INTEGER);
                            ps.setNull(8, Types.REAL);
                        } else {
                            ps.setInt(6, attackSeed);
                            ps.setInt(7, attackSteps);
                            ps.setDouble(8, epsilon / 255.0 / attackSteps);
                        }

                        ps.executeUpdate();
                    }

                    System.out.println(
                            "Attack metadata recorded."
                    );
                }

                case "show" -> {
                    if (args.length != 2) {
                        usage();
                        return;
                    }
                    show(db, Long.parseLong(args[1]));
                }

                default -> usage();
            }

        } catch (SQLException e) {

            if (e.getMessage() != null
                    && e.getMessage().contains(
                    "No suitable driver"
            )) {

                throw new IllegalStateException(
                        "SQLite JDBC driver not installed. "
                                + "Use Maven to run this application.",
                        e
                );
            }

            throw e;
        }
    }

    // =========================================
    // COMMAND HELP
    // =========================================

    private static void usage() {

        System.out.println(
                "MDIP Java Database + CBIR"
        );

        System.out.println("Commands:");
        System.out.println("  init");

        System.out.println(
                "  ingest <image> <status> <label> [parentId]"
        );

        System.out.println("  list");
        System.out.println("  show <id>");
        System.out.println("  search-text <label>");
        System.out.println("  search-image <image> [topN]");
        System.out.println("  lineage <id>");

        System.out.println(
                "  record-filter <id> <step> "
                        + "<operation> <parameters>"
        );

        System.out.println(
                "  record-detection <id> <label> "
                        + "<confidence> <x1> <y1> <x2> <y2>"
        );

        System.out.println(
                "  record-attack <id> <type> "
                        + "<target> <epsilonPixels> <referenceId|-> "
                        + "[seed steps]"
        );

        System.out.println(
                "Labels supplied during ingestion "
                        + "are manually assigned."
        );
    }

    // =========================================
    // PROJECT PATHS
    // =========================================

    private static Path projectRoot() {

        Path current = Paths.get("")
                .toAbsolutePath().normalize();

        for (Path p = current; p != null;
             p = p.getParent()) {

            if (Files.isRegularFile(p.resolve(MDIPPaths.MARKER))) {
                return p;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    private static Path inputPath(String name) {

        Path path = Paths.get(name);

        return (
                path.isAbsolute() ? path : ROOT.resolve(path)
        ).normalize();
    }

    private static void checkStatus(String status) {

        if (!Set.of(
                "clean",
                "poisoned",
                "restored",
                "flagged"
        ).contains(status)) {

            throw new IllegalArgumentException(
                    "Invalid status: " + status
            );
        }
    }

    // =========================================
    // DATABASE SCHEMA
    // =========================================

    private static void createSchema(Connection db)
            throws SQLException {

        String[] statements = {

                """
            CREATE TABLE IF NOT EXISTS images (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                parent_id INTEGER REFERENCES images(id),
                status TEXT NOT NULL CHECK(
                    status IN (
                        'clean','poisoned',
                        'restored','flagged'
                    )
                ),
                known_label TEXT NOT NULL,
                known_label_source TEXT NOT NULL
                    DEFAULT 'manual',
                file_path TEXT NOT NULL UNIQUE,
                original_path TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                width INTEGER NOT NULL,
                height INTEGER NOT NULL,
                histogram BLOB NOT NULL,
                created_at TEXT NOT NULL
                    DEFAULT CURRENT_TIMESTAMP
            )
            """,

                """
            CREATE INDEX IF NOT EXISTS idx_parent
            ON images(parent_id)
            """,

                """
            CREATE INDEX IF NOT EXISTS idx_status
            ON images(status)
            """,

                """
            CREATE INDEX IF NOT EXISTS idx_label
            ON images(known_label)
            """,

                """
            CREATE TABLE IF NOT EXISTS detections (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                image_id INTEGER NOT NULL
                    REFERENCES images(id),
                label TEXT NOT NULL,
                confidence REAL NOT NULL,
                x1 REAL, y1 REAL, x2 REAL, y2 REAL
            )
            """,

                """
            CREATE TABLE IF NOT EXISTS filter_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                image_id INTEGER NOT NULL
                    REFERENCES images(id),
                step INTEGER NOT NULL,
                operation TEXT NOT NULL,
                parameters TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """,

                """
            CREATE TABLE IF NOT EXISTS attacks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                image_id INTEGER NOT NULL
                    REFERENCES images(id),
                attack_type TEXT NOT NULL,
                target_label TEXT NOT NULL,
                epsilon_pixels REAL NOT NULL,
                seed INTEGER,
                steps INTEGER,
                alpha REAL,
                reference_image_id INTEGER
                    REFERENCES images(id),
                created_at TEXT NOT NULL
            )
            """
        };

        try (Statement st = db.createStatement()) {

            for (String sql : statements) {
                st.execute(sql);
            }
        }

        // CREATE TABLE IF NOT EXISTS cannot update an existing SQLite table.
        // These nullable columns preserve the original attack audit history.
        java.util.Set<String> columns = new java.util.HashSet<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(attacks)")) {
            while (rs.next()) columns.add(rs.getString("name").toLowerCase(Locale.ROOT));
        }
        try (Statement st = db.createStatement()) {
            if (!columns.contains("seed")) st.execute("ALTER TABLE attacks ADD COLUMN seed INTEGER");
            if (!columns.contains("steps")) st.execute("ALTER TABLE attacks ADD COLUMN steps INTEGER");
            if (!columns.contains("alpha")) st.execute("ALTER TABLE attacks ADD COLUMN alpha REAL");
        }
    }

    private static void requireId(
            Connection db, long id
    ) throws SQLException {

        try (PreparedStatement ps =
                     db.prepareStatement(
                             "SELECT id FROM images WHERE id=?"
                     )) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }
            }
        }
    }

    // =========================================
    // IMAGE INGESTION
    // =========================================

    private static long ingest(
            Connection db,
            Path original,
            String status,
            String label,
            Long parent
    ) throws Exception {

        if (!Files.isRegularFile(original)) {
            throw new IOException(
                    "Image not found: " + original
            );
        }

        if (label.isBlank()) {
            throw new IllegalArgumentException(
                    "Label cannot be empty."
            );
        }

        if (parent != null) {
            requireId(db, parent);
        }

        BufferedImage image;
        try {
            image = ImageIO.read(original.toFile());
        } catch (IOException | RuntimeException unreadable) {
            image = null;
        }
        if (image == null) {
            throw new IOException(
                    "Unsupported or corrupted image (not saved): " + original
            );
        }
        // V5: controlled duplicates - the same bytes with the same status and parent are one record.
        String digest = checksum(original);
        try (PreparedStatement dup = db.prepareStatement(
                "SELECT id FROM images WHERE sha256=? AND status=? AND parent_id IS ? ORDER BY id LIMIT 1")) {
            dup.setString(1, digest);
            dup.setString(2, status);
            if (parent == null) dup.setNull(3, Types.INTEGER); else dup.setLong(3, parent);
            try (ResultSet r = dup.executeQuery()) {
                if (r.next()) {
                    throw new IllegalStateException("Duplicate image: identical to stored image ID " + r.getLong(1)
                            + " (same status and parent). No new record was created.");
                }
            }
        }

        double[] features = histogram(image);

        String filename = original.getFileName()
                .toString();

        int dot = filename.lastIndexOf('.');

        String extension = dot > 0
                ? filename.substring(dot)
                .toLowerCase(Locale.ROOT)
                : ".img";

        Path stored = STORE.resolve(
                UUID.randomUUID() + extension
        );

        Files.copy(
                original,
                stored,
                StandardCopyOption.COPY_ATTRIBUTES
        );

        String relative = ROOT.relativize(stored)
                .toString().replace('\\', '/');

        String sql =
                "INSERT INTO images "
                        + "(parent_id,status,known_label,"
                        + "file_path,original_path,sha256,"
                        + "width,height,histogram) "
                        + "VALUES(?,?,?,?,?,?,?,?,?)";

        try (PreparedStatement ps =
                     db.prepareStatement(
                             sql,
                             Statement.RETURN_GENERATED_KEYS
                     )) {

            if (parent == null) {
                ps.setNull(1, Types.INTEGER);
            } else {
                ps.setLong(1, parent);
            }

            ps.setString(2, status);
            ps.setString(
                    3, label.toLowerCase(Locale.ROOT)
            );
            ps.setString(4, relative);
            ps.setString(5, MDIPPaths.portable(original));
            ps.setString(6, checksum(stored));
            ps.setInt(7, image.getWidth());
            ps.setInt(8, image.getHeight());
            ps.setBytes(9, encode(features));

            ps.executeUpdate();

            try (ResultSet keys =
                         ps.getGeneratedKeys()) {

                if (keys.next()) {
                    return keys.getLong(1);
                }
            }

            throw new SQLException(
                    "No generated image ID."
            );

        } catch (Exception e) {

            Files.deleteIfExists(stored);
            throw e;
        }
    }

    // =========================================
    // CHECKSUM
    // =========================================

    private static String checksum(Path path)
            throws Exception {

        byte[] data = Files.readAllBytes(path);

        byte[] hash = MessageDigest.getInstance(
                "SHA-256"
        ).digest(data);

        return HexFormat.of().formatHex(hash);
    }

    // =========================================
    // RGB COLOR HISTOGRAM
    // =========================================

    private static double[] histogram(
            BufferedImage image
    ) {

        double[] histogram = new double[FEATURES];

        long pixelCount =
                (long) image.getWidth() * image.getHeight();

        for (int y = 0; y < image.getHeight(); y++) {

            for (int x = 0;
                 x < image.getWidth(); x++) {

                int rgb = image.getRGB(x, y);

                int red = (rgb >>> 16) & 255;
                int green = (rgb >>> 8) & 255;
                int blue = rgb & 255;

                int rBin = red >>> 5;
                int gBin = green >>> 5;
                int bBin = blue >>> 5;

                int index = (
                        rBin * BINS + gBin
                ) * BINS + bBin;

                histogram[index]++;
            }
        }

        // Normalize to sum = 1
        for (int i = 0;
             i < histogram.length; i++) {

            histogram[i] /= pixelCount;
        }

        return histogram;
    }

    // =========================================
    // DESCRIPTOR SERIALIZATION
    // =========================================

    private static byte[] encode(double[] values) {

        ByteBuffer buffer = ByteBuffer.allocate(
                values.length * Double.BYTES
        );

        for (double value : values) {
            buffer.putDouble(value);
        }

        return buffer.array();
    }

    private static double[] decode(byte[] bytes) {

        if (bytes.length != FEATURES * Double.BYTES) {
            throw new IllegalArgumentException(
                    "Unexpected descriptor size."
            );
        }

        ByteBuffer buffer = ByteBuffer.wrap(bytes);

        double[] values = new double[FEATURES];

        for (int i = 0; i < FEATURES; i++) {
            values[i] = buffer.getDouble();
        }

        return values;
    }

    // =========================================
    // HISTOGRAM INTERSECTION SIMILARITY
    // =========================================

    private static double similarity(
            double[] first,
            double[] second
    ) {

        double score = 0;

        for (int i = 0; i < FEATURES; i++) {
            score += Math.min(
                    first[i],
                    second[i]
            );
        }

        return score;
    }

    // =========================================
    // QUERY BY IMAGE
    // =========================================

    private record Match(
            long id,
            String label,
            String status,
            String path,
            double score
    ) {}

    private static void imageSearch(
            Connection db,
            Path query,
            int limit
    ) throws Exception {

        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException(
                    "topN must be between 1 and 100."
            );
        }

        BufferedImage image =
                ImageIO.read(query.toFile());

        if (image == null) {
            throw new IOException(
                    "Cannot read query: " + query
            );
        }

        double[] queryFeatures = histogram(image);

        List<Match> matches = new ArrayList<>();

        String sql =
                "SELECT id, known_label, status, "
                        + "file_path, histogram FROM images";

        try (Statement statement =
                     db.createStatement();

             ResultSet rs =
                     statement.executeQuery(sql)) {

            while (rs.next()) {

                double[] storedFeatures = decode(
                        rs.getBytes("histogram")
                );

                double score = similarity(
                        queryFeatures,
                        storedFeatures
                );

                matches.add(
                        new Match(
                                rs.getLong("id"),
                                rs.getString("known_label"),
                                rs.getString("status"),
                                rs.getString("file_path"),
                                score
                        )
                );
            }
        }

        matches.sort(
                Comparator.comparingDouble(
                        Match::score
                ).reversed()
        );

        System.out.println(
                "CBIR: RGB histogram intersection"
        );

        for (int i = 0;
             i < Math.min(limit, matches.size()); i++) {

            Match match = matches.get(i);

            System.out.printf(
                    Locale.US,
                    "ID %d | Similarity %.5f | "
                            + "Label %s | Status %s | %s%n",
                    match.id(),
                    match.score(),
                    match.label(),
                    match.status(),
                    match.path()
            );
        }
    }

    // =========================================
    // LIST IMAGES
    // =========================================

    private static void list(Connection db)
            throws SQLException {

        String sql =
                "SELECT id,parent_id,status,"
                        + "known_label,file_path "
                        + "FROM images ORDER BY id";

        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery(sql)) {

            while (rs.next()) {
                printRow(rs);
            }
        }
    }

    // =========================================
    // QUERY BY TEXT LABEL
    // =========================================

    private static void textSearch(
            Connection db,
            String label
    ) throws SQLException {

        String sql =
                "SELECT DISTINCT i.id,i.parent_id,"
                        + "i.status,i.known_label,i.file_path "
                        + "FROM images i "
                        + "LEFT JOIN detections d "
                        + "ON d.image_id=i.id "
                        + "WHERE lower(i.known_label)=lower(?) "
                        + "OR lower(d.label)=lower(?) "
                        + "ORDER BY i.id";

        try (PreparedStatement ps =
                     db.prepareStatement(sql)) {

            ps.setString(1, label);
            ps.setString(2, label);

            try (ResultSet rs = ps.executeQuery()) {

                while (rs.next()) {
                    printRow(rs);
                }
            }
        }
    }

    // =========================================
    // IMAGE LINEAGE
    // =========================================

    private static void lineage(
            Connection db,
            long id
    ) throws SQLException {

        requireId(db, id);

        System.out.println("Ancestors:");

        String ancestors = """
            WITH RECURSIVE ancestors(
                id,parent_id,status,
                known_label,file_path
            ) AS (
                SELECT id,parent_id,status,
                    known_label,file_path
                FROM images WHERE id=?
                UNION ALL
                SELECT i.id,i.parent_id,
                    i.status,i.known_label,i.file_path
                FROM images i
                JOIN ancestors a ON i.id=a.parent_id
            )
            SELECT * FROM ancestors
            """;

        try (PreparedStatement ps =
                     db.prepareStatement(ancestors)) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    printRow(rs);
                }
            }
        }

        System.out.println("Descendants:");

        String descendants = """
            WITH RECURSIVE children(
                id,parent_id,status,
                known_label,file_path
            ) AS (
                SELECT id,parent_id,status,
                    known_label,file_path
                FROM images WHERE parent_id=?
                UNION ALL
                SELECT i.id,i.parent_id,
                    i.status,i.known_label,i.file_path
                FROM images i
                JOIN children c ON i.parent_id=c.id
            )
            SELECT * FROM children
            """;

        try (PreparedStatement ps =
                     db.prepareStatement(descendants)) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    printRow(rs);
                }
            }
        }
    }

    // =========================================
    // INSPECT IMAGE AND METADATA
    // =========================================

    private static void show(
            Connection db,
            long id
    ) throws SQLException {

        requireId(db, id);

        String sql =
                "SELECT * FROM images WHERE id=?";

        try (PreparedStatement ps =
                     db.prepareStatement(sql)) {

            ps.setLong(1, id);

            try (ResultSet rs = ps.executeQuery()) {

                if (rs.next()) {

                    System.out.println(
                            "Image ID: " + id
                    );

                    System.out.println(
                            "Parent: " + rs.getObject("parent_id")
                    );

                    System.out.println(
                            "Status: " + rs.getString("status")
                    );

                    System.out.println(
                            "Known label: "
                                    + rs.getString("known_label")
                    );

                    System.out.println(
                            "Stored file: "
                                    + rs.getString("file_path")
                    );

                    System.out.println(
                            "Dimensions: "
                                    + rs.getInt("width") + " x "
                                    + rs.getInt("height")
                    );
                }
            }
        }

        for (String table : List.of(
                "detections", "filter_log", "attacks")) {

            System.out.println(table + ":");

            try (PreparedStatement ps =
                         db.prepareStatement(
                                 "SELECT * FROM " + table
                                         + " WHERE image_id=?"
                         )) {

                ps.setLong(1, id);

                try (ResultSet rs = ps.executeQuery()) {

                    ResultSetMetaData meta =
                            rs.getMetaData();

                    while (rs.next()) {

                        for (int i = 1;
                             i <= meta.getColumnCount();
                             i++) {

                            System.out.print(
                                    meta.getColumnLabel(i)
                                            + "=" + rs.getString(i)
                                            + "  "
                            );
                        }

                        System.out.println();
                    }
                }
            }
        }
    }

    private static void printRow(ResultSet rs)
            throws SQLException {

        System.out.printf(
                "ID=%d | parent=%s | status=%s "
                        + "| label=%s | file=%s%n",
                rs.getLong(1),
                rs.getObject(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5)
        );
    }
}
