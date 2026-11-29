
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MDIP Java-first project:
 * Import Java image-processing logs into SQLite.
 *
 * Preserves the existing filter_log table.
 * Stores full pipeline history in processing_events.
 */
public class MDIPLogImporter {

    private static final List<String> HEADER = List.of(
            "timestamp_utc", "pipeline", "step", "operation",
            "parameters", "input_file", "output_file"
    );

    public static void main(String[] args) throws Exception {

        if (args.length < 2 ||
                (!args[0].equalsIgnoreCase("import") &&
                        !args[0].equalsIgnoreCase("show"))) {

            usage();
            return;
        }

        Path root = findRoot();
        Path database = root.resolve("java_code/database/mdip.sqlite");

        if (!Files.isRegularFile(database)) {
            throw new IllegalStateException(
                    "Database not found: " + database
            );
        }

        try (Connection db = DriverManager.getConnection(
                "jdbc:sqlite:" + database)) {

            try (Statement st = db.createStatement()) {
                st.execute("PRAGMA foreign_keys=ON");
            }

            createTable(db);

            if (args[0].equalsIgnoreCase("import")
                    && args.length == 3) {

                Path csv = root.resolve(args[1]).normalize();
                long sourceId = Long.parseLong(args[2]);

                importCsv(db, csv, sourceId);

            } else if (args[0].equalsIgnoreCase("show")
                    && args.length == 2) {

                long sourceId = Long.parseLong(args[1]);

                show(db, sourceId);

            } else {
                usage();
            }
        }
    }

    private static void usage() {

        System.out.println("Commands:");
        System.out.println(
                "  import <filter_log.csv> <poisonedImageId>"
        );
        System.out.println(
                "  show <poisonedImageId>"
        );
    }

    // =========================================
    // FIND PROJECT ROOT
    // =========================================

    private static Path findRoot() {

        Path current = Path.of("")
                .toAbsolutePath().normalize();

        for (Path p = current; p != null;
             p = p.getParent()) {

            if (Files.isRegularFile(
                    p.resolve(MDIPPaths.MARKER))) {

                return p;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    // =========================================
    // CREATE PROCESSING EVENTS TABLE
    // =========================================

    static void createTable(Connection db)
            throws SQLException {

        try (Statement st = db.createStatement()) {

            st.execute("""
                CREATE TABLE IF NOT EXISTS processing_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_image_id INTEGER NOT NULL
                        REFERENCES images(id),
                    result_image_id INTEGER
                        REFERENCES images(id),
                    pipeline TEXT NOT NULL,
                    step INTEGER NOT NULL,
                    operation TEXT NOT NULL,
                    parameters TEXT NOT NULL,
                    input_path TEXT NOT NULL,
                    output_path TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    UNIQUE(
                        source_image_id,
                        pipeline,
                        step,
                        operation,
                        input_path,
                        output_path
                    )
                )
                """);

            st.execute("""
                CREATE INDEX IF NOT EXISTS idx_processing_source
                ON processing_events(
                    source_image_id, pipeline, step
                )
                """);
        }

        // Backward-compatible migration: remember whether the history belongs to a
        // confirmed poisoned child ("poisoned") or a suspected upload ("flagged").
        boolean hasStatus = false;
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(processing_events)")) {
            while (rs.next()) {
                if ("source_status".equalsIgnoreCase(rs.getString("name"))) hasStatus = true;
            }
        }
        if (!hasStatus) {
            try (Statement st = db.createStatement()) {
                st.execute("ALTER TABLE processing_events ADD COLUMN source_status TEXT");
            }
        }
        ensureRunSchema(db);
    }

    /**
     * v5 (backward compatible): processing executions and restoration provenance.
     * Existing rows are kept; legacy events simply have run_id = NULL.
     */
    static void ensureRunSchema(Connection db) throws SQLException {
        try (Statement st = db.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS processing_runs (
                    run_id TEXT PRIMARY KEY,
                    source_image_id INTEGER REFERENCES images(id),
                    input_path TEXT NOT NULL,
                    input_sha256 TEXT,
                    clean_path TEXT,
                    run_dir TEXT NOT NULL,
                    status TEXT NOT NULL,
                    created_utc TEXT NOT NULL,
                    finished_utc TEXT,
                    registered_at TEXT NOT NULL
                )
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS restoration_provenance (
                    result_image_id INTEGER PRIMARY KEY REFERENCES images(id),
                    source_image_id INTEGER NOT NULL REFERENCES images(id),
                    run_id TEXT REFERENCES processing_runs(run_id),
                    filter_name TEXT NOT NULL,
                    kind TEXT NOT NULL CHECK (kind IN ('VERIFIED_RECOVERY','SUSPECTED_RESTORATION','UNVERIFIED_RESTORATION')),
                    evidence TEXT,
                    created_at TEXT NOT NULL
                )
                """);
        }
        boolean hasRun = false;
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(processing_events)")) {
            while (rs.next()) if ("run_id".equalsIgnoreCase(rs.getString("name"))) hasRun = true;
        }
        try (Statement st = db.createStatement()) {
            if (!hasRun) st.execute("ALTER TABLE processing_events ADD COLUMN run_id TEXT REFERENCES processing_runs(run_id)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_processing_events_run "
                    + "ON processing_events(run_id, pipeline, step, operation) WHERE run_id IS NOT NULL");
            st.execute("CREATE INDEX IF NOT EXISTS idx_processing_runs_source ON processing_runs(source_image_id, created_utc)");
        }
    }

    /** Records which execution produced a restored image and whether recovery is verified. */
    static void recordProvenance(Connection db, long resultId, long sourceId, String runId,
                                 String filter, String kind, String evidence) throws SQLException {
        ensureRunSchema(db);
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO restoration_provenance(result_image_id,source_image_id,run_id,filter_name,kind,evidence,created_at) "
                        + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(result_image_id) DO UPDATE SET run_id=excluded.run_id, "
                        + "filter_name=excluded.filter_name, kind=excluded.kind, evidence=excluded.evidence")) {
            ps.setLong(1, resultId);
            ps.setLong(2, sourceId);
            if (runId == null) ps.setNull(3, java.sql.Types.VARCHAR); else ps.setString(3, runId);
            ps.setString(4, filter);
            ps.setString(5, kind);
            ps.setString(6, evidence);
            ps.setString(7, Instant.now().toString());
            ps.executeUpdate();
        }
    }

    // =========================================
    // VALIDATE SOURCE IMAGE
    // =========================================

    /** Statuses whose filter history may be imported: confirmed or suspected attacks. */
    static final java.util.Set<String> IMPORTABLE = java.util.Set.of("poisoned", "flagged");

    /** Status of an existing image (lower case); throws if the image does not exist. */
    static String imageStatus(Connection db, long imageId) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT status FROM images WHERE id=?")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Image ID " + imageId + " does not exist.");
                }
                String status = rs.getString(1);
                return status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
            }
        }
    }

    /** Import validation: only poisoned (confirmed) or flagged (suspected) images. */
    static String checkImportableImage(Connection db, long sourceId) throws SQLException {
        String status = imageStatus(db, sourceId);
        if (!IMPORTABLE.contains(status)) {
            throw new IllegalArgumentException(
                    "Image ID " + sourceId + " has status '" + status
                            + "'; filter histories are imported only for poisoned or flagged images.");
        }
        return status;
    }

    // =========================================
    // EXISTING IMAGE RECORDS
    // =========================================

    private static Map<String, Long> knownOriginalPaths(
            Connection db) throws SQLException {

        Map<String, Long> paths = new HashMap<>();

        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, original_path FROM images")) {

            while (rs.next()) {

                paths.put(
                        normalize(rs.getString("original_path")),
                        rs.getLong("id")
                );
            }
        }

        return paths;
    }

    private static String normalize(String input) {

        return MDIPPaths.portable(MDIPPaths.resolveHistorical(input));
    }

    // =========================================
    // IMPORT CSV INTO SQLITE
    // =========================================

    private static void importCsv(
            Connection db,
            Path csv,
            long sourceId) throws Exception {

        if (!Files.isRegularFile(csv)) {

            throw new IllegalArgumentException(
                    "CSV not found: " + csv
            );
        }

        String sourceStatus = checkImportableImage(db, sourceId);

        // v5: the run is identified by its manifest; importing never creates a run.
        Path runDir = MDIPRuns.runOf(csv);
        String runId = null;
        if (runDir != null) {
            if (!MDIPRuns.isComplete(runDir)) {
                throw new IllegalArgumentException("Processing run is not COMPLETE (status "
                        + MDIPRuns.read(runDir, "status") + "); its log is not imported: " + runDir);
            }
            runId = MDIPRuns.read(runDir, "run_id");
            try (PreparedStatement ps = db.prepareStatement(
                    "INSERT OR IGNORE INTO processing_runs(run_id,source_image_id,input_path,input_sha256,clean_path,"
                            + "run_dir,status,created_utc,finished_utc,registered_at) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, runId);
                ps.setLong(2, sourceId);
                ps.setString(3, String.valueOf(MDIPRuns.read(runDir, "input_path")));
                ps.setString(4, MDIPRuns.read(runDir, "input_sha256"));
                ps.setString(5, MDIPRuns.read(runDir, "clean_path"));
                ps.setString(6, MDIPPaths.portable(runDir));
                ps.setString(7, MDIPRuns.COMPLETE);
                ps.setString(8, String.valueOf(MDIPRuns.read(runDir, "created_utc")));
                ps.setString(9, MDIPRuns.read(runDir, "finished_utc"));
                ps.setString(10, Instant.now().toString());
                ps.executeUpdate();
            }
        }

        List<String> lines = Files.readAllLines(
                csv, StandardCharsets.UTF_8
        );

        if (lines.isEmpty()) {
            throw new IllegalArgumentException(
                    "CSV is empty."
            );
        }

        String first = lines.get(0).replace("\uFEFF", "");

        if (!parseCsvLine(first).equals(HEADER)) {
            throw new IllegalArgumentException(
                    "Unexpected CSV column names."
            );
        }

        Map<String, Long> knownFiles =
                knownOriginalPaths(db);

        String insert = """
            INSERT OR IGNORE INTO processing_events
            (
                source_image_id,
                result_image_id,
                pipeline,
                step,
                operation,
                parameters,
                input_path,
                output_path,
                created_at,
                source_status,
                run_id
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

        int added = 0;
        int duplicates = 0;
        int linked = 0;

        db.setAutoCommit(false);

        try (PreparedStatement ps =
                     db.prepareStatement(insert)) {

            for (int lineNumber = 1;
                 lineNumber < lines.size();
                 lineNumber++) {

                if (lines.get(lineNumber).isBlank()) {
                    continue;
                }

                List<String> fields = parseCsvLine(
                        lines.get(lineNumber)
                );

                if (fields.size() != 7) {

                    throw new IllegalArgumentException(
                            "CSV line " + (lineNumber + 1)
                                    + ": expected 7 columns."
                    );
                }

                String timestamp = fields.get(0);
                Instant.parse(timestamp);

                String pipeline = fields.get(1);
                int step = Integer.parseInt(fields.get(2));

                if (step < 1 || pipeline.isBlank()
                        || fields.get(3).isBlank()) {

                    throw new IllegalArgumentException(
                            "Invalid operation at CSV line "
                                    + (lineNumber + 1)
                    );
                }

                String inputPath = normalize(fields.get(5));
                String outputPath = normalize(fields.get(6));

                if (!Files.isRegularFile(
                        MDIPPaths.resolveHistorical(fields.get(6)))) {

                    throw new IllegalArgumentException(
                            "Output image not found: "
                                    + fields.get(6)
                    );
                }

                Long resultId = knownFiles.get(outputPath);

                ps.setLong(1, sourceId);

                if (resultId == null) {
                    ps.setNull(2, java.sql.Types.INTEGER);
                } else {
                    ps.setLong(2, resultId);
                }

                ps.setString(3, pipeline);
                ps.setInt(4, step);
                ps.setString(5, fields.get(3));
                ps.setString(6, fields.get(4));
                ps.setString(7, inputPath);
                ps.setString(8, outputPath);
                ps.setString(9, timestamp);
                ps.setString(10, sourceStatus);
                if (runId == null) ps.setNull(11, java.sql.Types.VARCHAR); else ps.setString(11, runId);

                int changed = ps.executeUpdate();

                if (changed == 1) {

                    added++;

                    if (resultId != null) {
                        linked++;
                    }

                } else {
                    duplicates++;
                }
            }

            db.commit();

        } catch (Exception ex) {

            db.rollback();
            throw ex;

        } finally {

            db.setAutoCommit(true);
        }

        System.out.println("\nIMPORT COMPLETE");
        System.out.println(
                "Source image ID: " + sourceId + " ("
                        + ("flagged".equals(sourceStatus)
                        ? "flagged: suspected adversarial anomaly"
                        : "poisoned: confirmed attack child") + ")"
        );
        System.out.println("Processing run: " + (runId == null ? "legacy (no run manifest)" : runId));
        System.out.println(
                "Operations imported: " + added
        );
        System.out.println(
                "Existing entries skipped: " + duplicates
        );
        System.out.println(
                "Linked to existing result image IDs: "
                        + linked
        );
        System.out.println(
                "Intermediate contours are logs, "
                        + "not validated restorations."
        );
    }

    // =========================================
    // READ QUOTED CSV
    // =========================================

    private static List<String> parseCsvLine(
            String line) {

        List<String> fields = new ArrayList<>();
        StringBuilder value = new StringBuilder();

        boolean quoted = false;

        for (int i = 0; i < line.length(); i++) {

            char ch = line.charAt(i);

            if (ch == '"') {

                if (quoted
                        && i + 1 < line.length()
                        && line.charAt(i + 1) == '"') {

                    value.append('"');
                    i++;

                } else {
                    quoted = !quoted;
                }

            } else if (ch == ',' && !quoted) {

                fields.add(value.toString());
                value.setLength(0);

            } else {
                value.append(ch);
            }
        }

        if (quoted) {
            throw new IllegalArgumentException(
                    "Unclosed CSV quote."
            );
        }

        fields.add(value.toString());

        return fields;
    }

    // =========================================
    // DISPLAY ALL IMPORTED OPERATIONS
    // =========================================

    static void show(
            Connection db, long imageId)
            throws SQLException {

        String status = imageStatus(db, imageId);

        // A restored image is ingested AFTER its pipeline was logged, so result_image_id
        // may be empty: also match the pipeline output file the image was ingested from.
        String origin = "";
        try (PreparedStatement ps = db.prepareStatement("SELECT original_path FROM images WHERE id=?")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getString(1) != null) origin = normalize(rs.getString(1));
            }
        } catch (Exception noOriginalPath) {
            origin = "";
        }

        // Histories where this image was processed, or where it is the result.
        String sql = """
            SELECT
                e.source_image_id,
                e.pipeline,
                e.step,
                e.operation,
                e.parameters,
                COALESCE(e.result_image_id,
                         (SELECT MIN(i.id) FROM images i WHERE i.original_path = e.output_path))
                    AS result_image_id,
                e.source_status,
                e.output_path,
                e.run_id
            FROM processing_events e
            WHERE e.source_image_id=? OR e.result_image_id=?
               OR (? <> '' AND e.output_path=?)
            ORDER BY e.source_image_id, COALESCE(e.run_id,''), e.pipeline, e.step, e.id
            """;

        int count = 0;
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setLong(1, imageId);
            ps.setLong(2, imageId);
            ps.setString(3, origin);
            ps.setString(4, origin);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    count++;
                    Object resultId = rs.getObject("result_image_id");
                    String sourceStatus = rs.getString("source_status");
                    System.out.printf(
                            Locale.ROOT,
                            "source %d%s | run %s | %s | step %d | %s | %s | result image ID: %s%n",
                            rs.getLong("source_image_id"),
                            sourceStatus == null ? "" : " (" + sourceStatus + ")",
                            rs.getString("run_id") == null ? "legacy" : rs.getString("run_id"),
                            rs.getString("pipeline"),
                            rs.getInt("step"),
                            rs.getString("operation"),
                            rs.getString("parameters"),
                            resultId == null ? "not ingested"
                                    : resultId.toString() + (((Number) resultId).longValue() == imageId ? " (this image)" : "")
                    );
                }
            }
        }

        if (count == 0) {
            System.out.println("No filter-processing history recorded for image ID "
                    + imageId + " (status: " + status + ")."
                    + (IMPORTABLE.contains(status) ? " Run restoration to create one." : ""));
        } else {
            System.out.println("Total operations: " + count);
        }
    }
}
