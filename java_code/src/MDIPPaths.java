import java.nio.file.*;
/** Central runtime selection and portable persisted paths. */
public final class MDIPPaths {
    /** Repository layout (V5, Dr. Al Akl's GitHub structure): java_code/, python_code/, images/. */
    public static final String MARKER = "java_code/pom.xml";
    public static final String DATA = "java_code/database";
    public static final String RESULTS = "java_code/results";
    public static final String SUBMISSION_IMAGES = "images";
    public static final String MODEL = "python_code/models/yolov8n.pt";

    public static Path root() {
        for (Path p=Path.of("").toAbsolutePath().normalize();p!=null;p=p.getParent())
            if(Files.isRegularFile(p.resolve(MARKER)))return p;
        throw new IllegalStateException("Cannot locate project root (" + MARKER + "). Start the application inside the MDIP repository.");
    }
    public static Path database(Path root) { return root.resolve(DATA).resolve("mdip.sqlite"); }
    public static Path results(Path root) { return root.resolve(RESULTS); }
    public static Path images(Path root) { return root.resolve(SUBMISSION_IMAGES); }
    /** Local YOLO weights: python_code/models/yolov8n.pt (legacy locations accepted). */
    public static Path model(Path root) {
        for (String s : new String[]{MODEL, "yolov8n.pt", "attack/yolov8n.pt", "detection/yolov8n.pt", "models/yolov8n.pt"}) {
            Path p = root.resolve(s); if (Files.isRegularFile(p)) return p;
        }
        throw new IllegalStateException("Local YOLO model missing: " + root.resolve(MODEL)
                + ". Restore python_code/models/yolov8n.pt (see README, Troubleshooting).");
    }
    public static Path python(Path root) {
        String override=System.getenv("MDIP_PYTHON");
        if(override!=null&&!override.isBlank())return Path.of(override);
        for(String s:new String[]{"python_code/.venv/Scripts/python.exe","python_code/.venv/bin/python","python_code/.venv/bin/python3",
                ".venv/Scripts/python.exe",".venv/bin/python", ".venv/bin/python3"}) {
            Path p=root.resolve(s);if(Files.isRegularFile(p))return p;
        }
        if (!System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            String path=System.getenv("PATH");
            if(path!=null) for(String dir:path.split(java.io.File.pathSeparator))
                if(Files.isExecutable(Path.of(dir,"python3"))) return Path.of("python3");
        }
        return Path.of("python");
    }
    public static Path resolveHistorical(String raw) {
        String slash=raw.replace('\\','/');
        String marker="/projectmultimedia/";
        int pos=slash.indexOf(marker);
        if(pos>=0) {
            Path relative=Path.of(slash.substring(pos+marker.length()));
            for(Path root=Path.of("").toAbsolutePath().normalize();root!=null;root=root.getParent()) {
                if(Files.isRegularFile(root.resolve("java_code/pom.xml"))) {
                    Path candidate=root.resolve(relative).normalize();
                    if(candidate.startsWith(root)&&Files.exists(candidate))return candidate;
                    if(relative.getFileName().toString().equals("yolov8n.pt"))return model(root);
                    break;
                }
            }
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }
    public static String portable(Path path) {
        Path p=path.toAbsolutePath().normalize();
        for(Path root=Path.of("").toAbsolutePath().normalize();root!=null;root=root.getParent()) {
            if(Files.isRegularFile(root.resolve("java_code/pom.xml"))&&p.startsWith(root))return root.relativize(p).toString().replace('\\','/');
        }
        return path.toString();
    }
}
