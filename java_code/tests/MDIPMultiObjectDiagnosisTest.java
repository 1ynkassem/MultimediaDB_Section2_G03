import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * Multi-object regression tests for the region-based class diagnosis
 * (synthetic images; no model or database required).
 *   java -cp <classes>:<test-classes> MDIPMultiObjectDiagnosisTest
 */
public class MDIPMultiObjectDiagnosisTest {
    private static int passed = 0;

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
        passed++;
        System.out.println("PASS: " + msg);
    }

    /** 640x640 grey background with one coloured object box. */
    static BufferedImage scene(Color object, int x1, int y1, int x2, int y2, Color other, int ox1, int oy1, int ox2, int oy2) {
        BufferedImage im = new BufferedImage(640, 640, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setColor(new Color(114, 114, 114));
        g.fillRect(0, 0, 640, 640);
        g.setColor(object);
        g.fillRect(x1, y1, x2 - x1, y2 - y1);
        if (other != null) {
            g.setColor(other);
            g.fillRect(ox1, oy1, ox2 - ox1, oy2 - oy1);
        }
        g.dispose();
        return im;
    }

    static MDIPDiagnosis.Det det(String label, double conf, double x1, double y1, double x2, double y2) {
        return new MDIPDiagnosis.Det(label, conf, new double[]{x1, y1, x2, y2});
    }

    public static void main(String[] args) {
        // Object-level gallery: "dog" objects are brown, "horse" objects are white.
        Color brown = new Color(140, 90, 40), white = new Color(235, 235, 235), green = new Color(30, 160, 60);
        List<MDIPClassCBIR.Example> gallery = new ArrayList<>();
        gallery.add(new MDIPClassCBIR.Example(1, "dog", MDIPClassCBIR.histogram(scene(brown, 0, 0, 640, 640, null, 0, 0, 0, 0))));
        // Second examples differ (30% darker patch) so they are independent votes, not near-duplicates.
        gallery.add(new MDIPClassCBIR.Example(2, "dog", MDIPClassCBIR.histogram(
                scene(brown, 0, 0, 640, 640, new Color(70, 45, 20), 0, 0, 640, 192))));
        gallery.add(new MDIPClassCBIR.Example(3, "horse", MDIPClassCBIR.histogram(scene(white, 0, 0, 640, 640, null, 0, 0, 0, 0))));
        gallery.add(new MDIPClassCBIR.Example(4, "horse", MDIPClassCBIR.histogram(
                scene(white, 0, 0, 640, 640, new Color(170, 170, 175), 0, 0, 640, 192))));

        // Query: a small brown dog plus a LARGE green car elsewhere.
        BufferedImage query = scene(brown, 60, 300, 220, 460, green, 300, 80, 620, 600);
        MDIPDiagnosis.Det dogBox = det("horse", 0.71, 60, 300, 220, 460);   // YOLO (poisoned) says horse
        MDIPDiagnosis.Det carBox = det("car", 0.93, 300, 80, 620, 600);

        var whole = MDIPClassCBIR.vote(MDIPClassCBIR.histogram(query), gallery);
        var region = MDIPClassCBIR.vote(MDIPClassCBIR.histogram(MDIPDiagnosis.crop(query, dogBox.box())), gallery);
        check(region.reliable() && region.label().equals("dog"),
                "object-crop CBIR recovers 'dog' for the dog region (score " + String.format("%.3f", region.score()) + ")");
        check(region.score() > whole.score(),
                "crop evidence is stronger than the whole-image vote diluted by the car/background");
        check(MDIPClassCBIR.verdict(region, dogBox.label(), true, false).equals("FLAGGED"),
                "dog region labelled 'horse' + class returns under filtering -> FLAGGED");

        // Region selection: the most confident detection (car) must not hide the dog region.
        List<MDIPDiagnosis.Det> regions = MDIPDiagnosis.relevantRegions(List.of(
                carBox, dogBox, det("car", 0.40, 305, 85, 615, 595), det("cat", 0.10, 0, 0, 50, 50)));
        check(regions.size() == 2, "duplicate car box merged and sub-threshold box ignored (2 regions)");
        check(regions.stream().anyMatch(r -> r.label().equals("horse")),
                "the suspicious dog/horse region is diagnosed even though the car is more confident");

        // Aggregation rule.
        // V5 section 17 priority table: FLAGGED > REVIEW > INCONCLUSIVE > NOT_FLAGGED.
        String[][] table = {
                {"FLAGGED,NOT_FLAGGED", "FLAGGED"},
                {"FLAGGED,REVIEW", "FLAGGED"},
                {"FLAGGED,INCONCLUSIVE", "FLAGGED"},
                {"REVIEW,NOT_FLAGGED", "REVIEW"},
                {"REVIEW,INCONCLUSIVE", "REVIEW"},
                {"INCONCLUSIVE,NOT_FLAGGED", "INCONCLUSIVE"},
                {"NOT_FLAGGED,NOT_FLAGGED", "NOT_FLAGGED"},
                {"INCONCLUSIVE,INCONCLUSIVE", "INCONCLUSIVE"},
                {"", "INCONCLUSIVE"}};
        for (String[] row : table) {
            List<String> in = row[0].isEmpty() ? List.of() : List.of(row[0].split(","));
            check(MDIPDiagnosis.mostSevere(in).equals(row[1]), "regions [" + row[0] + "] -> " + row[1]);
        }
        check(MDIPDiagnosis.mostSevere(List.of("NOT_FLAGGED", "FLAGGED", "INCONCLUSIVE")).equals("FLAGGED"),
                "order of regions does not matter");
        check(MDIPDiagnosis.mostSevere(List.of("NOT_FLAGGED", "UNKNOWN_STATUS")).equals("INCONCLUSIVE"),
                "an unknown region status never clears an image");

        // Insufficient gallery evidence must abstain.
        var sparse = MDIPClassCBIR.vote(MDIPClassCBIR.histogram(MDIPDiagnosis.crop(query, dogBox.box())),
                gallery.subList(0, 1));
        check(MDIPClassCBIR.verdict(sparse, "horse", true, true).equals("INCONCLUSIVE"),
                "a one-class/one-example gallery abstains (INCONCLUSIVE)");

        // Crop safety.
        check(MDIPDiagnosis.crop(query, new double[]{-50, -50, 5, 5}) == query,
                "tiny/out-of-image boxes fall back to the whole image instead of failing");
        System.out.println(passed + " checks passed");
    }
}
