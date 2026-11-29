
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Locale;
import java.util.Set;

/**
 * MDIP - Filter database records by image status
 * or latest diagnosis verdict.
 *
 * Java 17+
 *
 * Examples:
 *   MDIPStatusBrowser all
 *   MDIPStatusBrowser clean
 *   MDIPStatusBrowser poisoned
 *   MDIPStatusBrowser restored
 *   MDIPStatusBrowser flagged
 *   MDIPStatusBrowser review
 *   MDIPStatusBrowser not_flagged
 *   MDIPStatusBrowser inconclusive
 */
public final class MDIPStatusBrowser {

    private static final Set<String> FILTERS = Set.of(
            "all",
            "clean",
            "poisoned",
            "restored",
            "flagged",
            "review",
            "not_flagged",
            "inconclusive"
    );

    private MDIPStatusBrowser() {}

    public static void main(String[] args)
            throws Exception {

        if (args.length != 1) {
            help();
            return;
        }

        String filter = args[0]
                .trim()
                .toLowerCase(Locale.ROOT);

        if (!FILTERS.contains(filter)) {
            help();
            return;
        }

        Path root = findProjectRoot();
        Path database = root.resolve("java_code/database/mdip.sqlite");

        if (!Files.isRegularFile(database)) {
            throw new IllegalStateException(
                    "Missing SQLite database: " + database
            );
        }

        /*
         * Latest diagnosis per image.
         * An image can have several diagnosis runs.
         * Only the newest verdict is used for filtering.
         */
        String sql = """
            SELECT
                i.id,
                i.parent_id,
                i.status,
                i.known_label,
                i.file_path,
                d.verdict
            FROM images i

            LEFT JOIN diagnoses d
                ON d.id = (
                    SELECT MAX(d2.id)
                    FROM diagnoses d2
                    WHERE d2.image_id = i.id
                )

            WHERE
                (? = 'all')
                OR (
                    ? IN ('clean', 'poisoned', 'restored')
                    AND LOWER(i.status) = ?
                )
                OR (
                    ? IN (
                        'flagged',
                        'review',
                        'not_flagged',
                        'inconclusive'
                    )
                    AND LOWER(COALESCE(d.verdict, '')) = ?
                )

            ORDER BY i.id
            """;

        int count = 0;

        try (
                Connection db = DriverManager.getConnection(
                        "jdbc:sqlite:" + database
                );

                PreparedStatement ps = db.prepareStatement(sql)
        ) {
            ps.setString(1, filter);
            ps.setString(2, filter);
            ps.setString(3, filter);
            ps.setString(4, filter);
            ps.setString(5, filter);

            System.out.println(
                    "\n=== MDIP DATABASE STATUS FILTER ==="
            );
            System.out.println("Filter: " + filter);
            System.out.println();

            try (ResultSet rs = ps.executeQuery()) {

                while (rs.next()) {

                    count++;

                    long id = rs.getLong("id");

                    long parentValue =
                            rs.getLong("parent_id");

                    String parent = rs.wasNull()
                            ? "-"
                            : Long.toString(parentValue);

                    String verdict =
                            rs.getString("verdict");

                    if (verdict == null) {
                        verdict = "NOT_TESTED";
                    }

                    System.out.println(
                            "------------------------------------"
                    );

                    System.out.println(
                            "Image ID: " + id
                    );

                    System.out.println(
                            "Status: "
                                    + rs.getString("status")
                    );

                    System.out.println(
                            "Known label: "
                                    + rs.getString("known_label")
                    );

                    System.out.println(
                            "Parent ID: " + parent
                    );

                    System.out.println(
                            "Latest diagnosis: " + verdict
                    );

                    System.out.println(
                            "File: "
                                    + rs.getString("file_path")
                    );
                }
            }
        }

        System.out.println(
                "\nMatching records: " + count
        );
    }

    private static Path findProjectRoot() {

        for (
                Path current = Path.of("")
                        .toAbsolutePath()
                        .normalize();

                current != null;

                current = current.getParent()
        ) {
            if (Files.isRegularFile(
                    current.resolve("java_code/pom.xml")
            )) {
                return current;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    private static void help() {

        System.out.println(
                "Usage: MDIPStatusBrowser "
                        + "<all|clean|poisoned|restored|"
                        + "flagged|review|not_flagged|inconclusive>"
        );
    }
}
