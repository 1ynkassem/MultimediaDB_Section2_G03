/** V5 sections 34-36: Dr. Al Akl's submission file-name conventions (pure functions, no database). */
public class MDIPImageExporterNamingTest {
    static int checks = 0;

    static void eq(Object got, Object want, String what) {
        checks++;
        if (!String.valueOf(got).equals(String.valueOf(want)))
            throw new AssertionError("FAIL: " + what + " -> got " + got + ", expected " + want);
        System.out.println("PASS: " + what + " = " + got);
    }

    public static void main(String[] args) {
        eq(MDIPImageExporter.originalName("Dog", 0.9512), "dog_0.95.png", "original name (doctor example dog_0.95.png)");
        eq(MDIPImageExporter.originalName("car", 0.92), "car_0.92.png", "original name car_0.92.png");
        eq(MDIPImageExporter.attackedName("dog", 0.9531, "cat", 0.8712, "python_code/models/yolov8n.pt", "ifgsm"),
                "dog_0.95_to_cat_0.87_yolov8n_ifgsm.png", "attacked name (doctor example)");
        eq(MDIPImageExporter.attackedName("horse", 0.91, "dog", 0.82, "C:\\x\\yolov8n.pt", "targeted-noise"),
                "horse_0.91_to_dog_0.82_yolov8n_targetednoise.png", "attacked name with targeted noise and a Windows path");
        eq(MDIPImageExporter.repairedName("dog", "cat", "dog", 0.93, MDIPImageExporter.repair("median", "kernel=5")),
                "dog_cat_dog_0.93_median5x5.png", "repaired name median5x5 (doctor example)");
        eq(MDIPImageExporter.repair("gaussian_k5_s1.20.png", null), "gaussian5x5sigma1p2", "gaussian token from filter file");
        eq(MDIPImageExporter.repair("gaussian", "kernel=3,sigma=0.70"), "gaussian3x3sigma0p7", "gaussian token from filter log");
        eq(MDIPImageExporter.repair("bilateral_k5.png", null), "bilateral5x5", "bilateral token");
        eq(MDIPImageExporter.repair("median_k7.png", null), "median7x7", "median token from filter file");
        eq(MDIPImageExporter.conf(0.955), "0.96", "confidence rounding is HALF_UP with Locale.ROOT");
        eq(MDIPImageExporter.conf(0.0049), "0.00", "small confidence");
        eq(MDIPImageExporter.label("traffic light"), "traffic-light", "multi-word label token keeps '_' free for separators");
        java.util.Locale saved = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY);       // decimal comma locale
            eq(MDIPImageExporter.originalName("cat", 0.88), "cat_0.88.png", "locale independent under de-DE");
        } finally {
            java.util.Locale.setDefault(saved);
        }
        eq(MDIPImageExporter.classify("dog_0.95.png"), MDIPImageExporter.Kind.ORIGINAL, "classify original");
        eq(MDIPImageExporter.classify("dog_0.95_to_cat_0.87_yolov8n_ifgsm.png"), MDIPImageExporter.Kind.ATTACKED, "classify attacked");
        eq(MDIPImageExporter.classify("dog_cat_dog_0.93_median5x5.png"), MDIPImageExporter.Kind.REPAIRED, "classify repaired");
        eq(MDIPImageExporter.classify("dog_0.95.jpg"), null, "jpg rejected");
        eq(MDIPImageExporter.classify("dog_95.png"), null, "confidence must be a 0..1 decimal");
        eq(MDIPImageExporter.classify("Dog_0.95.png"), null, "upper case rejected");
        boolean refused = false;
        try { MDIPImageExporter.originalName("unknown", 0.9); } catch (IllegalArgumentException e) { refused = true; }
        eq(refused, true, "an unknown label is never written into a submission name");
        refused = false;
        try { MDIPImageExporter.conf(1.2); } catch (IllegalArgumentException e) { refused = true; }
        eq(refused, true, "confidence outside [0,1] refused");
        System.out.println(checks + " checks passed");
    }
}
