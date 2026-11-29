import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Defensive processing executions ("runs").
 *
 * Every execution of the defensive pipeline writes into its OWN directory
 *   results/java/defense/<image-key>/<run-id>/
 * where image-key = image_<databaseId> when the database ID is known, otherwise
 * file_<stem>_<8-hex hash of the absolute path> (different files with the same
 * name never collide), and run-id = UTC timestamp + random suffix.
 *
 * run_manifest.json is written as RUNNING at the start and COMPLETE or FAILED at
 * the end; consumers accept only COMPLETE runs, so an interrupted run can never
 * be mistaken for a result and never touches earlier runs.
 */
public final class MDIPRuns {

    public static final String MANIFEST = "run_manifest.json";
    public static final String RUNNING = "RUNNING", COMPLETE = "COMPLETE", FAILED = "FAILED";
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    public record Run(String runId, Path dir, String imageKey, Instant created) {}

    private MDIPRuns() {
    }

    public static Path defenseRoot() {
        return MDIPPaths.results(MDIPPaths.root()).resolve("defense");
    }

    /** Directory key for an input: image_<id>, or file_<stem>_<hash> without a database ID. */
    public static String imageKey(Long imageId, Path input) {
        if (imageId != null && imageId > 0) return "image_" + imageId;
        String stem = input.getFileName().toString().replaceFirst("\\.[^.]+$", "")
                .replaceAll("[^A-Za-z0-9_-]", "_");
        if (stem.length() > 40) stem = stem.substring(0, 40);
        return "file_" + stem + "_" + sha256(input.toAbsolutePath().normalize().toString()).substring(0, 8);
    }

    /** Creates a brand-new run directory with a RUNNING manifest. Never reuses a directory. */
    public static Run create(Long imageId, Path input, Path clean) throws IOException {
        String key = imageKey(imageId, input);
        Instant now = Instant.now();
        for (int attempt = 0; attempt < 5; attempt++) {
            String runId = STAMP.format(now) + "_" + UUID.randomUUID().toString().substring(0, 8);
            Path dir = defenseRoot().resolve(key).resolve(runId);
            if (Files.exists(dir)) continue;
            Files.createDirectories(dir);
            Run run = new Run(runId, dir, key, now);
            writeManifest(run, RUNNING, input, clean, imageId, null, null);
            return run;
        }
        throw new IOException("Could not allocate a unique run directory under " + defenseRoot().resolve(key));
    }

    public static void complete(Run run, Path input, Path clean, Long imageId) throws IOException {
        writeManifest(run, COMPLETE, input, clean, imageId, Instant.now(), null);
    }

    public static void fail(Run run, Path input, Path clean, Long imageId, Throwable error) {
        try {
            writeManifest(run, FAILED, input, clean, imageId, Instant.now(),
                    error == null ? "unknown" : String.valueOf(error.getMessage()));
        } catch (IOException ignored) {
            // the run stays RUNNING, which consumers also reject
        }
    }

    private static void writeManifest(Run run, String status, Path input, Path clean, Long imageId,
                                      Instant finished, String error) throws IOException {
        StringBuilder json = new StringBuilder("{\n");
        field(json, "run_id", run.runId());
        field(json, "status", status);
        field(json, "image_key", run.imageKey());
        json.append("  \"source_image_id\": ").append(imageId == null ? "null" : imageId).append(",\n");
        field(json, "input_path", MDIPPaths.portable(input));
        field(json, "input_sha256", fileSha256(input));
        field(json, "clean_path", clean == null ? "" : MDIPPaths.portable(clean));
        field(json, "run_dir", MDIPPaths.portable(run.dir()));
        field(json, "created_utc", run.created().toString());
        field(json, "finished_utc", finished == null ? "" : finished.toString());
        field(json, "error", error == null ? "" : error);
        json.append("  \"pipelines\": \"gaussian k{3,5} x sigma{0.70,1.20}; median k{3,5,7}; "
                + "bilateral k5 sigmaSpace=2 sigmaColor=30; sobel/laplacian threshold, erosion, dilation, "
                + "opening, closing, contour\"\n}\n");
        Path tmp = run.dir().resolve(MANIFEST + ".tmp");
        Files.writeString(tmp, json.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, run.dir().resolve(MANIFEST), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static void field(StringBuilder json, String key, String value) {
        json.append("  \"").append(key).append("\": \"")
                .append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\",\n");
    }

    // ------------------------------------------------------------------ reading
    public static String read(Path dir, String key) {
        try {
            String json = Files.readString(dir.resolve(MANIFEST), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
            return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : null;
        } catch (IOException missing) {
            return null;
        }
    }

    public static boolean isComplete(Path dir) {
        return COMPLETE.equals(read(dir, "status"));
    }

    /** Run directory that contains the given file (walks up to the manifest), or null. */
    public static Path runOf(Path file) {
        for (Path p = file.toAbsolutePath().normalize(); p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve(MANIFEST))) return p;
        }
        return null;
    }

    /** All COMPLETE runs for an image key, newest first. */
    public static List<Path> completeRuns(String imageKey) throws IOException {
        Path base = defenseRoot().resolve(imageKey);
        List<Path> runs = new ArrayList<>();
        if (!Files.isDirectory(base)) return runs;
        try (Stream<Path> s = Files.list(base)) {
            s.filter(Files::isDirectory).filter(MDIPRuns::isComplete).forEach(runs::add);
        }
        runs.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
        return runs;
    }

    // ------------------------------------------------------------------ hashing
    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String fileSha256(Path file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (Exception e) {
            return "";
        }
    }
}
