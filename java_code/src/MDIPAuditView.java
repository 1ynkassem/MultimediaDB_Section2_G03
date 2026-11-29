import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.Locale;

/**
 * Step 4 (Browse and audit) for ONE image of any status (clean, poisoned,
 * restored, flagged): record + lineage, targeted-attack audit, filter-processing
 * history and diagnoses. Every section is independent: a missing or failing
 * section prints a friendly message and the remaining sections are still shown.
 *
 *   MDIPAuditView <imageId>
 */
public final class MDIPAuditView {

    private interface Section {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.out.println("Usage: MDIPAuditView <imageId>");
            return;
        }
        long id = Long.parseLong(args[0].trim());
        Path db = MDIPPaths.root().resolve("java_code/database/mdip.sqlite");
        if (!Files.isRegularFile(db)) {
            System.out.println("Database not found: " + db);
            return;
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            MDIPLogImporter.imageStatus(c, id);   // throws a clear message if the image does not exist
        }

        section("1. RECORD, DETECTIONS, ATTACK METADATA AND FILTER LOG",
                () -> MDIPDatabase.main(new String[]{"show", Long.toString(id)}));
        section("2. LINEAGE (parent -> children)",
                () -> MDIPDatabase.main(new String[]{"lineage", Long.toString(id)}));
        section("3. TARGETED ATTACK AUDIT (intended target vs actual prediction)",
                () -> attackAudit(db, id));
        section("4. FILTER-PROCESSING HISTORY (all candidate filters, ordered)",
                () -> MDIPLogImporter.main(new String[]{"show", Long.toString(id)}));
        section("5. RESTORATION AUDIT",
                () -> restorationAudit(db, id));
        section("6. DIAGNOSES",
                () -> MDIPDiagnosis.main(new String[]{"show", Long.toString(id)}));
    }

    private static void section(String title, Section body) {
        System.out.println("\n========== " + title + " ==========");
        try {
            body.run();
        } catch (Exception error) {
            String msg = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            System.out.println("(not available: " + msg + ")");
        }
    }

    private static boolean tableExists(Connection c, String table) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String column(ResultSet rs, String name) throws Exception {
        ResultSetMetaData m = rs.getMetaData();
        for (int i = 1; i <= m.getColumnCount(); i++) {
            if (m.getColumnName(i).equalsIgnoreCase(name)) {
                Object v = rs.getObject(i);
                if (v == null) return "n/a";
                if (v instanceof Double d) return String.format(Locale.US, "%.4f", d);
                return v.toString();
            }
        }
        return "n/a";
    }

    static void attackAudit(Path db, long id) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            if (!tableExists(c, "guided_attack_runs")) {
                System.out.println("No targeted attack has been run in this database yet.");
                return;
            }
            int count = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT * FROM guided_attack_runs WHERE poisoned_image_id=? OR source_image_id=? ORDER BY id")) {
                ps.setLong(1, id);
                ps.setLong(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        count++;
                        boolean verified = rs.getInt("verified_target_flip") == 1;
                        System.out.printf(Locale.US,
                                "run %s: source %s -> poisoned %s | intended target: %s | actual prediction: %s (%s) | "
                                        + "outcome: %s | verified targeted flip: %s%n"
                                        + "        epsilon %s/255, steps %s | target conf %s, source conf %s | "
                                        + "PSNR %s dB, SSIM %s, saved L-inf %s%n",
                                column(rs, "id"), column(rs, "source_image_id"), column(rs, "poisoned_image_id"),
                                column(rs, "target_label"), column(rs, "actual_label"), column(rs, "actual_confidence"),
                                column(rs, "attack_outcome").equals("n/a")
                                        ? (verified ? "TARGETED_SUCCESS" : "NOT_VERIFIED (recorded before v4)")
                                        : column(rs, "attack_outcome"),
                                verified ? "YES" : "NO",
                                column(rs, "epsilon_pixels"), column(rs, "steps"),
                                column(rs, "target_confidence"), column(rs, "source_confidence"),
                                column(rs, "psnr_db"), column(rs, "ssim"), column(rs, "saved_linf_pixels"));
                    }
                }
            }
            if (tableExists(c, "attack_attempts")) {            // V5: also invalid, failed and interrupted attempts
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT * FROM attack_attempts WHERE source_image_id=? OR poisoned_image_id=? ORDER BY id")) {
                    ps.setLong(1, id);
                    ps.setLong(2, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            count++;
                            System.out.printf(Locale.US, "attempt %s (%s, %s): %s -> %s | %s | runtime %s ms%s%n",
                                    column(rs, "id"), column(rs, "attack_method"), column(rs, "created_utc"),
                                    column(rs, "source_label"), column(rs, "target_label"), column(rs, "status"),
                                    column(rs, "runtime_ms"),
                                    column(rs, "error").equals("n/a") ? "" : " | " + column(rs, "error"));
                        }
                    }
                }
            }
            if (count == 0) System.out.println("No targeted attack involves image ID " + id + ".");
        }
    }

    static void restorationAudit(Path db, long id) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            if (!tableExists(c, "adaptive_restoration_runs")) {
                System.out.println("No restoration has been run in this database yet.");
                return;
            }
            int count = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT * FROM adaptive_restoration_runs WHERE poisoned_image_id=? OR result_image_id=? ORDER BY id")) {
                ps.setLong(1, id);
                ps.setLong(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        count++;
                        System.out.printf(Locale.US,
                                "poisoned %s -> restored %s | filter %s | %s %s, %s %s | dominant %s %s | "
                                        + "verified recovery: %s | attack outcome: %s%n",
                                column(rs, "poisoned_image_id"), column(rs, "result_image_id"),
                                column(rs, "filter_name"), column(rs, "correct_label"),
                                column(rs, "correct_confidence"), column(rs, "wrong_label"),
                                column(rs, "wrong_confidence"), column(rs, "dominant_label"),
                                column(rs, "dominant_confidence"),
                                rs.getInt("verified_recovery") == 1 ? "YES" : "NO",
                                column(rs, "attack_outcome"));
                    }
                }
            }
            if (tableExists(c, "restoration_provenance")) {     // V5: every restored image, incl. external ones
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT * FROM restoration_provenance WHERE result_image_id=? OR source_image_id=? ORDER BY result_image_id")) {
                    ps.setLong(1, id);
                    ps.setLong(2, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            count++;
                            System.out.printf(Locale.US, "provenance: source %s -> restored %s | %s | run %s | filter %s | %s%n",
                                    column(rs, "source_image_id"), column(rs, "result_image_id"), column(rs, "kind"),
                                    column(rs, "run_id"), column(rs, "filter_name"), column(rs, "evidence"));
                        }
                    }
                }
            }
            if (count == 0) System.out.println("No restoration involves image ID " + id + ".");
        }
    }
}
