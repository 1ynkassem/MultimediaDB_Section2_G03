
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Scanner;

/**
 * MDIP - INTEGRATED JAVA CONSOLE
 *
 * Project:
 * Adversarial Image Poisoning,
 * Defensive Restoration and Multimedia Indexing
 *
 * MAIN MENU
 *
 * 1. Ingest image and run YOLO
 * 2. Diagnose image and suggest next action
 * 3. Test median 7x7 restoration
 * 4. Browse images, search, filter and audit
 * 5. Find clean target-reference candidates
 * 6. Run YOLO on an existing image
 * 7. Reference-guided poisoning
 * 8. Adaptive restoration using eight filters
 * 0. Exit
 *
 * FEATURES
 *
 * - Java 17 compatible
 * - SQLite image database
 * - CBIR-based reference diagnosis
 * - Automatic diagnosis-based workflow routing
 * - Java image filtering
 * - Adaptive YOLO recovery verification
 * - Image provenance and lineage
 * - Database search and audit
 * - Status and diagnosis filtering
 *
 * Run anywhere inside the MDIP repository.
 */
public final class MDIPConsole {

    private static final Scanner INPUT =
            new Scanner(System.in);

    private static final double DETECTION_THRESHOLD = 0.25;

    private static final double MIN_IOU = 0.30;

    // ==================================================
    // DATA RECORDS
    // ==================================================

    private record Picture(
            long id,
            Long parent,
            String status,
            String knownLabel,
            Path file
    ) {}

    private record Diagnosis(
            String verdict,
            Long referenceId,
            String inputLabel
    ) {}

    private record Detection(
            String label,
            double confidence,
            double x1,
            double y1,
            double x2,
            double y2
    ) {}

    private MDIPConsole() {}

    // ==================================================
    // MAIN APPLICATION
    // ==================================================

    public static void main(String[] args) {

        System.out.println();
        System.out.println("======================================");
        System.out.println(" MDIP - INTEGRATED JAVA CONSOLE");
        System.out.println("======================================");

        while (true) {

            printMainMenu();

            String selection = ask("Select: ");

            if (selection.equals("0")) {

                System.out.println();
                System.out.println("Goodbye.");

                return;
            }

            try {

                switch (selection) {

                    case "1" -> ingest();

                    case "2" -> diagnoseAndRoute();

                    case "3" -> restoreMedianSeven();

                    case "4" -> browse();

                    case "5" -> {

                        String target = ask(
                                "Target YOLO class: "
                        );

                        showReferences(target);
                    }

                    case "6" -> {

                        long id = askId(
                                "Image ID to detect: "
                        );

                        MDIPAutoIngest.main(
                                new String[]{
                                        "detect",
                                        Long.toString(id)
                                }
                        );
                    }

                    case "7" -> guidedAttack(null);

                    case "8" -> adaptiveRestoration();

                    default -> System.out.println(
                            "Unknown menu option."
                    );
                }

            } catch (Exception ex) {

                System.out.println();
                System.out.println(
                        "Operation failed: " + ex.getMessage()
                );

                ex.printStackTrace(System.out);
            }
        }
    }

    // ==================================================
    // PRINT MAIN MENU
    // ==================================================

    private static void printMainMenu() {

        System.out.println();
        System.out.println("--------------------------------------");
        System.out.println("1. Ingest image and run YOLO");
        System.out.println("2. Diagnose image and suggest next action");
        System.out.println("3. Test restoration (FLAGGED / REVIEW, median 7x7)");
        System.out.println("4. Browse images, search, filter, or inspect audit");
        System.out.println("5. Find clean target-reference candidates");
        System.out.println("6. Run YOLO on an existing database image");
        System.out.println("7. Reference-guided poisoning");
        System.out.println("8. Adaptive restoration (all 7 filters)");
        System.out.println("0. Exit");
        System.out.println("--------------------------------------");
    }

    // ==================================================
    // OPTION 1: INGEST IMAGE
    // ==================================================

    private static void ingest() throws Exception {

        System.out.println();
        System.out.println("=== IMAGE INGESTION ===");

        String filename = ask(
                "Image path: "
        );

        String status = ask(
                "Status (clean / poisoned / restored): "
        ).toLowerCase(Locale.ROOT);

        String label = ask(
                "Verified known object label: "
        );

        if (
                filename.isBlank()
                        || label.isBlank()
        ) {

            System.out.println(
                    "Image path and label are required."
            );

            return;
        }

        if (
                !status.equals("clean")
                        && !status.equals("poisoned")
                        && !status.equals("restored")
        ) {

            System.out.println(
                    "Invalid image status."
            );

            return;
        }

        if (status.equals("clean")) {

            MDIPAutoIngest.main(
                    new String[]{
                            "ingest",
                            filename,
                            "clean",
                            label
                    }
            );

        } else {

            long parentId = askId(
                    "Parent image ID: "
            );

            MDIPAutoIngest.main(
                    new String[]{
                            "ingest",
                            filename,
                            status,
                            label,
                            Long.toString(parentId)
                    }
            );
        }

        System.out.println();
        System.out.println(
                "Ingestion operation completed."
        );

        System.out.println(
                "Use Option 2 to diagnose the stored image ID."
        );
    }

    // ==================================================
    // OPTION 2: AUTOMATIC DIAGNOSIS
    // ==================================================

    private static void diagnoseAndRoute()
            throws Exception {

        System.out.println();
        System.out.println("=== AUTOMATIC IMAGE DIAGNOSIS ===");

        long id = askId(
                "Image ID to diagnose: "
        );

        // Run existing reference-based diagnosis.

        MDIPDiagnosis.main(
                new String[]{
                        "diagnose",
                        Long.toString(id)
                }
        );

        Path root = projectRoot();

        Diagnosis diagnosis;
        Picture picture;

        // Read the newest diagnosis and image metadata.

        try (
                Connection db = connect(
                        root.resolve("java_code/database/mdip.sqlite")
                )
        ) {

            diagnosis = latestDiagnosis(db, id);

            picture = loadPicture(db, root, id);
        }

        if (diagnosis == null) {

            System.out.println(
                    "No stored diagnosis is available."
            );

            System.out.println(
                    "Inspect the image manually."
            );

            return;
        }

        String verdict = diagnosis.verdict() == null
                ? "INCONCLUSIVE"
                : diagnosis.verdict()
                .trim()
                .toUpperCase(Locale.ROOT);

        System.out.println();
        System.out.println("======================================");
        System.out.println(" AUTOMATIC WORKFLOW ROUTING");
        System.out.println("======================================");

        System.out.println(
                "Image ID: " + id
        );

        System.out.println(
                "Image status: " + picture.status()
        );

        System.out.println(
                "Diagnosis verdict: " + verdict
        );

        if (diagnosis.referenceId() != null) {

            System.out.println(
                    "Trusted reference ID: "
                            + diagnosis.referenceId()
            );
        }

        switch (verdict) {

            case "FLAGGED" -> routeFlagged(
                    id,
                    picture
            );

            case "NOT_FLAGGED" -> routeNotFlagged(
                    id,
                    picture
            );

            case "REVIEW" -> routeReview(
                    id,
                    picture
            );

            case "INCONCLUSIVE" -> routeInconclusive();

            default -> {

                System.out.println();
                System.out.println(
                        "Unknown diagnosis verdict."
                );

                System.out.println(
                        "No automatic operation started."
                );
            }
        }
    }

    // ==================================================
    // FLAGGED ROUTING
    // ==================================================

    private static void routeFlagged(
            long id,
            Picture picture
    ) throws Exception {

        System.out.println();
        System.out.println(
                "Suspicious image detected."
        );

        System.out.println(
                "Adaptive restoration may help recover "
                        + "the original detected object."
        );

        if (
                !"poisoned".equalsIgnoreCase(
                        picture.status()
                )
        ) {

            System.out.println(
                    "This image is not recorded as an "
                            + "experimental poisoned image."
            );

            System.out.println(
                    "Manual verification is required."
            );

            return;
        }

        if (
                yes(
                        "Preview adaptive restoration? "
                                + "(yes/no): "
                )
        ) {

            MDIPAdaptiveRecovery.main(
                    new String[]{
                            "preview",
                            Long.toString(id)
                    }
            );

            if (
                    yes(
                            "Save the best verified recovery? "
                                    + "(yes/no): "
                    )
            ) {

                MDIPAdaptiveRecovery.main(
                        new String[]{
                                "commit",
                                Long.toString(id)
                        }
                );
            }
        }
    }

    // ==================================================
    // NOT_FLAGGED ROUTING
    // ==================================================

    private static void routeNotFlagged(
            long id,
            Picture picture
    ) throws Exception {

        System.out.println();
        System.out.println(
                "No anomaly was flagged by the "
                        + "reference-based checks."
        );

        System.out.println(
                "This does not prove that "
                        + "the image is attack-free."
        );

        if (
                !"clean".equalsIgnoreCase(
                        picture.status()
                )
        ) {

            System.out.println(
                    "Reference-guided poisoning is offered "
                            + "only for verified clean records."
            );

            return;
        }

        if (
                yes(
                        "Open reference-guided poisoning setup? "
                                + "(yes/no): "
                )
        ) {

            guidedAttack(id);
        }
    }

    // ==================================================
    // REVIEW ROUTING
    // ==================================================

    private static void routeReview(
            long id,
            Picture picture
    ) throws Exception {

        System.out.println();
        System.out.println(
                "The image requires manual review."
        );

        System.out.println(
                "The diagnostic evidence is suspicious "
                        + "but not independently confirmed."
        );

        if (
                "poisoned".equalsIgnoreCase(
                        picture.status()
                )
                        && yes(
                        "Preview an experimental restoration? "
                                + "(yes/no): "
                )
        ) {

            MDIPAdaptiveRecovery.main(
                    new String[]{
                            "preview",
                            Long.toString(id)
                    }
            );

            if (
                    yes(
                            "Save a verified recovery "
                                    + "if available? (yes/no): "
                    )
            ) {

                MDIPAdaptiveRecovery.main(
                        new String[]{
                                "commit",
                                Long.toString(id)
                        }
                );
            }
        }

        System.out.println(
                "The stored diagnosis remains REVIEW."
        );
    }

    // ==================================================
    // INCONCLUSIVE ROUTING
    // ==================================================

    private static void routeInconclusive() {

        System.out.println();
        System.out.println(
                "Insufficient trusted reference evidence."
        );

        System.out.println(
                "Add or identify a sufficiently aligned "
                        + "clean reference."
        );

        System.out.println(
                "Then repeat automatic diagnosis."
        );

        System.out.println(
                "No automatic attack or restoration started."
        );
    }

    // ==================================================
    // OPTION 3: MANUAL MEDIAN 7x7 RESTORATION
    // ==================================================

    private static void restoreMedianSeven()
            throws Exception {

        System.out.println();
        System.out.println(
                "=== MANUAL MEDIAN 7x7 RESTORATION ==="
        );

        Path root = projectRoot();

        Path dbFile = root.resolve(
                "java_code/database/mdip.sqlite"
        );

        long id = askId(
                "Suspicious image ID: "
        );

        Picture poisoned;
        Picture clean;
        Diagnosis diagnosis;

        // Validate image status and diagnosis.

        try (
                Connection db = connect(dbFile)
        ) {

            diagnosis = latestDiagnosis(
                    db,
                    id
            );

            if (diagnosis == null) {

                System.out.println(
                        "Diagnose the image first."
                );

                return;
            }

            String verdict = diagnosis.verdict() == null
                    ? ""
                    : diagnosis.verdict()
                    .trim()
                    .toUpperCase(Locale.ROOT);

            if (
                    !verdict.equals("FLAGGED")
                            && !verdict.equals("REVIEW")
            ) {

                System.out.println(
                        "Restoration requires FLAGGED or REVIEW."
                );

                System.out.println(
                        "Current verdict: " + verdict
                );

                return;
            }

            poisoned = loadPicture(
                    db,
                    root,
                    id
            );

            if (
                    !"poisoned".equalsIgnoreCase(
                            poisoned.status()
                    )
                            || poisoned.parent() == null
            ) {

                System.out.println(
                        "Only documented poisoned child images "
                                + "can enter this restoration experiment."
                );

                return;
            }

            clean = loadPicture(
                    db,
                    root,
                    poisoned.parent()
            );

            if (
                    !"clean".equalsIgnoreCase(
                            clean.status()
                    )
            ) {

                System.out.println(
                        "The parent must be a verified clean image."
                );

                return;
            }

            if (verdict.equals("REVIEW")) {

                System.out.println();
                System.out.println(
                        "Diagnosis verdict: REVIEW"
                );

                System.out.println(
                        "This is an experimental restoration."
                );

                if (
                        !yes(
                                "Continue anyway? "
                                        + "(yes/no): "
                        )
                ) {

                    return;
                }
            }
        }

        System.out.println();
        System.out.println(
                "Proposed filter: median 7x7."
        );

        System.out.println(
                "This filter can blur detail and may "
                        + "not recover the original object."
        );

        if (
                !yes(
                        "Proceed? (yes/no): "
                )
        ) {

            return;
        }

        // Generate filtering candidates in Java.

        // v5: a new processing run (results/java/defense/image_<id>/<run-id>/);
        // earlier runs are never overwritten.
        Path folder = MDIPJava.process(
                poisoned.file(), clean.file(), poisoned.id()
        );
        System.out.println("Processing run: " + folder);
        MDIPAdaptiveRecovery.importFilterLog(folder, poisoned.id());

        Path median = folder.resolve(
                "median_k7.png"
        );

        if (!Files.isRegularFile(median)) {

            throw new IOException(
                    "Median output not found: " + median
            );
        }

        // Store processed image.

        long beforeId;

        try (
                Connection db = connect(dbFile)
        ) {

            beforeId = newestId(db);
        }

        MDIPAutoIngest.main(
                new String[]{
                        "ingest",
                        median.toString(),
                        "restored",
                        clean.knownLabel(),
                        Long.toString(id)
                }
        );

        long restoredId;

        try (
                Connection db = connect(dbFile)
        ) {

            restoredId = newestId(db);
        }

        if (restoredId <= beforeId) {

            throw new IllegalStateException(
                    "Restoration candidate was not ingested."
            );
        }

        // Record the median-filter operation.

        MDIPDatabase.main(
                new String[]{
                        "record-filter",
                        Long.toString(restoredId),
                        "1",
                        "median",
                        "kernel=7"
                }
        );

        // Import the generated filter log.

        Path log = folder.resolve(
                "filter_log.csv"
        );

        if (Files.isRegularFile(log)) {

            MDIPLogImporter.main(
                    new String[]{
                            "import",
                            log.toString(),
                            Long.toString(id)
                    }
            );
        }

        // Evaluate actual YOLO recovery.

        try (
                Connection db = connect(dbFile)
        ) {

            Detection anchor = bestDetection(
                    db,
                    clean.id(),
                    clean.knownLabel(),
                    null
            );

            Detection top = bestDetection(
                    db,
                    restoredId,
                    null,
                    null
            );

            Detection correct = bestDetection(
                    db,
                    restoredId,
                    clean.knownLabel(),
                    anchor
            );

            String wrongLabel =
                    diagnosis.inputLabel();

            Detection wrong = wrongLabel == null
                    ? null
                    : bestDetection(
                    db,
                    restoredId,
                    wrongLabel,
                    anchor
            );

            double correctConf = correct == null
                    ? 0.0
                    : correct.confidence();

            double wrongConf = wrong == null
                    ? 0.0
                    : wrong.confidence();

            boolean recovered =
                    anchor != null
                            && correctConf >= DETECTION_THRESHOLD
                            && (
                            wrongLabel == null
                                    || wrongLabel.equalsIgnoreCase(
                                    clean.knownLabel()
                            )
                                    || wrongConf < DETECTION_THRESHOLD
                    );

            System.out.println();
            System.out.println(
                    "=== RESTORATION EVALUATION ==="
            );

            System.out.println(
                    "Stored restored image ID: " + restoredId
            );

            System.out.println(
                    "Expected class: " + clean.knownLabel()
            );

            if (top == null) {

                System.out.println(
                        "Top YOLO detection: none"
                );

            } else {

                System.out.printf(
                        Locale.US,
                        "Top YOLO detection: %s (%.4f)%n",
                        top.label(),
                        top.confidence()
                );
            }

            System.out.printf(
                    Locale.US,
                    "Original-class confidence: %.4f%n",
                    correctConf
            );

            System.out.printf(
                    Locale.US,
                    "Incorrect-class confidence: %.4f%n",
                    wrongConf
            );

            System.out.println(
                    "Verified recovery: " + recovered
            );

            System.out.println(
                    "Filter results: " + folder
            );

            if (!recovered) {

                System.out.println(
                        "NOTE: The image is a stored restoration "
                                + "candidate, not a verified success."
                );
            }
        }
    }

    // ==================================================
    // OPTION 4: BROWSE / SEARCH / FILTER / AUDIT
    // ==================================================

    private static void browse() {

        while (true) {

            System.out.println();
            System.out.println("======================================");
            System.out.println(" DATABASE BROWSER");
            System.out.println("======================================");

            System.out.println("1. List all images");
            System.out.println("2. Show image audit (record, lineage, attack, filters, diagnoses)");
            System.out.println("3. Search by text");
            System.out.println("4. Search by image (CBIR)");
            System.out.println("5. Show image lineage");
            System.out.println("6. Show flagged diagnoses");
            System.out.println("7. Run data quality audit");
            System.out.println("8. Filter by status or diagnosis");
            System.out.println("0. Back to main menu");

            String option = ask(
                    "Select: "
            );

            if (option.equals("0")) {

                return;
            }

            try {

                switch (option) {

                    // ----------------------------------
                    // LIST ALL IMAGES
                    // ----------------------------------

                    case "1" -> MDIPDatabase.main(
                            new String[]{
                                    "list"
                            }
                    );

                    // ----------------------------------
                    // SHOW IMAGE
                    // ----------------------------------

                    case "2" -> {

                        long id = askId(
                                "Image ID: "
                        );

                        // Full audit: record, lineage, attack outcome,
                        // filter history, restoration and diagnoses.
                        MDIPAuditView.main(
                                new String[]{
                                        Long.toString(id)
                                }
                        );
                    }

                    // ----------------------------------
                    // TEXT SEARCH
                    // ----------------------------------

                    case "3" -> {

                        String keywords = ask(
                                "Search keywords: "
                        );

                        MDIPDatabase.main(
                                new String[]{
                                        "search-text",
                                        keywords
                                }
                        );
                    }

                    // ----------------------------------
                    // CBIR IMAGE SEARCH
                    // ----------------------------------

                    case "4" -> {

                        String query = ask(
                                "Query image path: "
                        );

                        String count = ask(
                                "Number of matches [5]: "
                        );

                        MDIPDatabase.main(
                                new String[]{
                                        "search-image",
                                        query,
                                        count.isBlank()
                                                ? "5"
                                                : count
                                }
                        );
                    }

                    // ----------------------------------
                    // IMAGE LINEAGE
                    // ----------------------------------

                    case "5" -> {

                        long id = askId(
                                "Image ID: "
                        );

                        MDIPDatabase.main(
                                new String[]{
                                        "lineage",
                                        Long.toString(id)
                                }
                        );
                    }

                    // ----------------------------------
                    // FLAGGED DIAGNOSES
                    // ----------------------------------

                    case "6" -> MDIPDiagnosis.main(
                            new String[]{
                                    "flagged"
                            }
                    );

                    // ----------------------------------
                    // DATABASE AUDIT
                    // ----------------------------------

                    case "7" -> MDIPBenchmark.main(
                            new String[]{
                                    "audit"
                            }
                    );

                    // ----------------------------------
                    // NEW: FILTER BY STATUS OR VERDICT
                    // ----------------------------------

                    case "8" -> {

                        System.out.println();
                        System.out.println(
                                "=== DATABASE STATUS FILTER ==="
                        );

                        System.out.println(
                                "Available filters:"
                        );

                        System.out.println(
                                "all"
                        );

                        System.out.println(
                                "clean"
                        );

                        System.out.println(
                                "poisoned"
                        );

                        System.out.println(
                                "restored"
                        );

                        System.out.println(
                                "flagged"
                        );

                        System.out.println(
                                "review"
                        );

                        System.out.println(
                                "not_flagged"
                        );

                        System.out.println(
                                "inconclusive"
                        );

                        String filter = ask(
                                "Enter filter: "
                        ).toLowerCase(Locale.ROOT);

                        // Uses your already compiled
                        // MDIPStatusBrowser.java class.

                        MDIPStatusBrowser.main(
                                new String[]{
                                        filter
                                }
                        );
                    }

                    default -> System.out.println(
                            "Unknown browse option."
                    );
                }

            } catch (Exception ex) {

                System.out.println();
                System.out.println(
                        "Browse operation failed: "
                                + ex.getMessage()
                );

                ex.printStackTrace(System.out);
            }
        }
    }

    // ==================================================
    // OPTION 5: FIND TARGET REFERENCES
    // ==================================================

    private static void showReferences(
            String target
    ) throws Exception {

        target = target.trim()
                .toLowerCase(Locale.ROOT);

        if (target.isBlank()) {

            System.out.println(
                    "Target class is required."
            );

            return;
        }

        Path root = projectRoot();

        int count = 0;

        String sql =
                "SELECT id, file_path "
                        + "FROM images "
                        + "WHERE LOWER(status)='clean' "
                        + "AND LOWER(known_label)=? "
                        + "AND id NOT IN "
                        + "(SELECT control_image_id "
                        + "FROM clean_control_pairs) "
                        + "ORDER BY id";

        try (
                Connection db = connect(
                        root.resolve("java_code/database/mdip.sqlite")
                );

                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setString(1, target);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                System.out.println();
                System.out.println(
                        "=== VERIFIED TARGET REFERENCES ==="
                );

                System.out.println(
                        "Requested class: " + target
                );

                while (rs.next()) {

                    long id = rs.getLong("id");

                    Detection best = bestDetection(
                            db,
                            id,
                            null,
                            null
                    );

                    if (
                            best != null
                                    && target.equalsIgnoreCase(
                                    best.label()
                            )
                                    && best.confidence()
                                    >= DETECTION_THRESHOLD
                    ) {

                        System.out.printf(
                                Locale.US,
                                "ID %d | %s %.4f | %s%n",
                                id,
                                target,
                                best.confidence(),
                                rs.getString("file_path")
                        );

                        count++;
                    }
                }
            }
        }

        System.out.println();
        System.out.println(
                "Eligible clean references: " + count
        );

        if (count == 0) {

            System.out.println(
                    "No matching verified target reference "
                            + "was found."
            );
        }
    }

    // ==================================================
    // OPTION 7: REFERENCE-GUIDED POISONING
    // ==================================================

    private static void guidedAttack(
            Long preselectedSource
    ) throws Exception {

        System.out.println();
        System.out.println(
                "=== REFERENCE-GUIDED POISONING ==="
        );

        long sourceId;

        if (preselectedSource == null) {

            sourceId = askId(
                    "Clean source image ID: "
            );

        } else {

            sourceId = preselectedSource;

            System.out.println(
                    "Selected clean source ID: " + sourceId
            );
        }

        String target = ask(
                "Target YOLO class: "
        ).trim().toLowerCase(Locale.ROOT);

        if (target.isBlank()) {

            System.out.println(
                    "Target class is required."
            );

            return;
        }

        System.out.println();
        System.out.println(
                "Available target-reference candidates:"
        );

        showReferences(target);

        long referenceId = askId(
                "Clean target-reference image ID: "
        );

        String budgetText = ask(
                "Perturbation budget [8]: "
        );

        String stepsText = ask(
                "Attack iterations [10]: "
        );

        int budget = Integer.parseInt(
                budgetText.isBlank()
                        ? "8"
                        : budgetText
        );

        int steps = Integer.parseInt(
                stepsText.isBlank()
                        ? "10"
                        : stepsText
        );

        if (
                budget < 1
                        || budget > 8
                        || steps < 1
                        || steps > 100
        ) {

            System.out.println(
                    "Use budget 1-8 and steps 1-100."
            );

            return;
        }

        System.out.println();
        System.out.println(
                "Source ID: " + sourceId
        );

        System.out.println(
                "Target class: " + target
        );

        System.out.println(
                "Reference ID: " + referenceId
        );

        System.out.println(
                "Budget: " + budget + "/255"
        );

        System.out.println(
                "Iterations: " + steps
        );

        if (
                !yes(
                        "Generate reference-guided attack? "
                                + "(yes/no): "
                )
        ) {

            return;
        }

        // Correct integration:
        // Use MDIPGuidedAttack directly.
        // Do not call MDIPGuidedMenu.main().

        MDIPGuidedAttack.main(
                new String[]{
                        "run",
                        Long.toString(sourceId),
                        target,
                        Long.toString(referenceId),
                        Integer.toString(budget),
                        Integer.toString(steps)
                }
        );
    }

    // ==================================================
    // OPTION 8: ADAPTIVE RESTORATION
    // ==================================================

    private static void adaptiveRestoration()
            throws Exception {

        System.out.println();
        System.out.println(
                "=== ADAPTIVE RESTORATION ==="
        );

        long id = askId(
                "Poisoned image ID: "
        );

        System.out.println(
                "The system evaluates all eight "
                        + "Gaussian and median filter settings."
        );

        boolean commit = yes(
                "Save the best verified recovery? "
                        + "(yes/no; no=preview): "
        );

        MDIPAdaptiveRecovery.main(
                new String[]{
                        commit
                                ? "commit"
                                : "preview",
                        Long.toString(id)
                }
        );
    }

    // ==================================================
    // INPUT HELPERS
    // ==================================================

    private static String ask(
            String prompt
    ) {

        System.out.print(prompt);

        return INPUT.hasNextLine()
                ? INPUT.nextLine().trim()
                : "0";
    }

    private static long askId(
            String prompt
    ) {

        long id = Long.parseLong(
                ask(prompt)
        );

        if (id <= 0) {

            throw new IllegalArgumentException(
                    "Image ID must be positive."
            );
        }

        return id;
    }

    private static boolean yes(
            String prompt
    ) {

        String response = ask(prompt);

        return response.equalsIgnoreCase("yes")
                || response.equalsIgnoreCase("y");
    }

    // ==================================================
    // PROJECT ROOT
    // ==================================================

    private static Path projectRoot() {

        for (
                Path current = Path.of("")
                        .toAbsolutePath()
                        .normalize();

                current != null;

                current = current.getParent()
        ) {

            if (
                    Files.isRegularFile(
                            current.resolve("java_code/pom.xml")
                    )
            ) {

                return current;
            }
        }

        throw new IllegalStateException(
                "Run inside the MDIP repository (java_code/pom.xml not found)."
        );
    }

    // ==================================================
    // DATABASE CONNECTION
    // ==================================================

    private static Connection connect(
            Path database
    ) throws SQLException {

        if (!Files.isRegularFile(database)) {

            throw new IllegalStateException(
                    "Missing SQLite database: " + database
            );
        }

        Connection db =
                DriverManager.getConnection(
                        "jdbc:sqlite:" + database
                );

        try (
                Statement st = db.createStatement()
        ) {

            st.execute(
                    "PRAGMA foreign_keys=ON"
            );
        }

        return db;
    }

    // ==================================================
    // RESOLVE STORED IMAGE PATH
    // ==================================================

    private static Path resolve(
            Path root,
            String filename
    ) {

        Path file = Path.of(filename);

        return (
                file.isAbsolute()
                        ? file
                        : root.resolve(file)
        ).toAbsolutePath().normalize();
    }

    // ==================================================
    // LOAD IMAGE FROM SQLITE
    // ==================================================

    private static Picture loadPicture(
            Connection db,
            Path root,
            long id
    ) throws Exception {

        String sql =
                "SELECT parent_id, status, "
                        + "known_label, file_path "
                        + "FROM images WHERE id=?";

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, id);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {

                    throw new IllegalArgumentException(
                            "Unknown image ID: " + id
                    );
                }

                long rawParent =
                        rs.getLong("parent_id");

                Long parent = rs.wasNull()
                        ? null
                        : rawParent;

                Path file = resolve(
                        root,
                        rs.getString("file_path")
                );

                if (!Files.isRegularFile(file)) {

                    throw new IOException(
                            "Stored image is missing: " + file
                    );
                }

                return new Picture(
                        id,
                        parent,
                        rs.getString("status"),
                        rs.getString("known_label"),
                        file
                );
            }
        }
    }

    // ==================================================
    // READ LATEST DIAGNOSIS
    // ==================================================

    private static Diagnosis latestDiagnosis(
            Connection db,
            long imageId
    ) throws SQLException {

        String sql =
                "SELECT verdict, "
                        + "reference_image_id, input_label "
                        + "FROM diagnoses "
                        + "WHERE image_id=? "
                        + "ORDER BY id DESC LIMIT 1";

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, imageId);

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                if (!rs.next()) {

                    return null;
                }

                long rawReference =
                        rs.getLong("reference_image_id");

                Long referenceId = rs.wasNull()
                        ? null
                        : rawReference;

                return new Diagnosis(
                        rs.getString("verdict"),
                        referenceId,
                        rs.getString("input_label")
                );
            }
        }
    }

    // ==================================================
    // FIND NEWEST IMAGE ID
    // ==================================================

    private static long newestId(
            Connection db
    ) throws SQLException {

        try (
                Statement st = db.createStatement();

                ResultSet rs = st.executeQuery(
                        "SELECT COALESCE(MAX(id),0) FROM images"
                )
        ) {

            return rs.next()
                    ? rs.getLong(1)
                    : 0;
        }
    }

    // ==================================================
    // READ BEST YOLO DETECTION
    // ==================================================

    private static Detection bestDetection(
            Connection db,
            long imageId,
            String label,
            Detection anchor
    ) throws SQLException {

        String sql =
                "SELECT label, confidence, "
                        + "x1, y1, x2, y2 "
                        + "FROM detections "
                        + "WHERE image_id=? "
                        + (
                        label == null
                                ? ""
                                : "AND LOWER(label)=LOWER(?) "
                )
                        + "ORDER BY confidence DESC";

        try (
                PreparedStatement ps =
                        db.prepareStatement(sql)
        ) {

            ps.setLong(1, imageId);

            if (label != null) {

                ps.setString(2, label);
            }

            try (
                    ResultSet rs = ps.executeQuery()
            ) {

                while (rs.next()) {

                    Detection detection = new Detection(
                            rs.getString(1),
                            rs.getDouble(2),
                            rs.getDouble(3),
                            rs.getDouble(4),
                            rs.getDouble(5),
                            rs.getDouble(6)
                    );

                    if (
                            anchor == null
                                    || iou(
                                    detection,
                                    anchor
                            ) >= MIN_IOU
                    ) {

                        return detection;
                    }
                }
            }
        }

        return null;
    }

    // ==================================================
    // INTERSECTION OVER UNION
    // ==================================================

    private static double iou(
            Detection a,
            Detection b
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
                Math.max(
                        0,
                        a.x2() - a.x1()
                )
                        * Math.max(
                        0,
                        a.y2() - a.y1()
                );

        double areaB =
                Math.max(
                        0,
                        b.x2() - b.x1()
                )
                        * Math.max(
                        0,
                        b.y2() - b.y1()
                );

        double intersection =
                width * height;

        double union =
                areaA + areaB - intersection;

        return union > 0
                ? intersection / union
                : 0;
    }
}
