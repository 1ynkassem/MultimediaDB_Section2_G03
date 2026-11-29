import java.awt.image.BufferedImage;
import java.util.List;

/** V5 section 16: edge-orientation descriptor (version 2) and backward compatibility with v1. */
public class MDIPDescriptorV2Test {
    static int checks = 0;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError("FAIL: " + what);
        System.out.println("PASS: " + what);
    }

    /** Stripes of two colours; vertical=true gives a horizontal intensity change (theta = 0). */
    static BufferedImage stripes(int size, int period, boolean vertical, int c1, int c2, int shift) {
        BufferedImage im = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            int t = ((vertical ? x : y) + shift) / period % 2;
            im.setRGB(x, y, t == 0 ? c1 : c2);
        }
        return im;
    }

    static double sum(double[] v) { double s = 0; for (double x : v) s += x; return s; }

    public static void main(String[] args) {
        int red = 0xC83228, blue = 0x2846C8;
        BufferedImage flat = new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB);
        double[] e = MDIPClassCBIR.edgeHistogram(flat);
        check(e.length == MDIPClassCBIR.EDGE_BINS && Math.abs(e[0] - 1) < 1e-12, "constant image: all mass in the flat bin");
        BufferedImage v = stripes(64, 8, true, red, blue, 0), h = stripes(64, 8, false, red, blue, 0);
        double[] ev = MDIPClassCBIR.edgeHistogram(v), eh = MDIPClassCBIR.edgeHistogram(h);
        check(Math.abs(sum(ev) - 1) < 1e-9 && Math.abs(sum(eh) - 1) < 1e-9, "edge histograms are normalized");
        check(ev[1] + ev[9] > 0 && ev[5] + ev[13] == 0 && eh[5] + eh[13] > 0 && eh[1] + eh[9] == 0,
                "vertical edges -> orientation bin 0 only, horizontal edges -> orientation bin 4 only");
        check(MDIPClassCBIR.similarity(ev, eh) < 0.9, "edge part separates the two structures");
        double[] cv = MDIPClassCBIR.histogram(v), ch = MDIPClassCBIR.histogram(h);
        check(Math.abs(MDIPClassCBIR.similarity(cv, ch) - 1) < 1e-12, "colour histograms of the two images are identical");
        double v2 = MDIPClassCBIR.similarity(cv, ev, ch, eh, 0.5);
        check(v2 < 1, "descriptor v2 distinguishes images that colour alone cannot (" + v2 + ")");
        check(Math.abs(MDIPClassCBIR.similarity(cv, null, ch, eh, 0.5) - 1) < 1e-12, "a v1 descriptor (no edge part) is compared on colour only");
        check(MDIPClassCBIR.EDGE_WEIGHT == 0.0 && MDIPClassCBIR.similarity(cv, ev, ch, eh) == 1.0,
                "calibrated default weight 0: the diagnosis uses the colour histogram only");

        // Class vote: two classes with the SAME colours but different structure.
        List<MDIPClassCBIR.Example> v2Gallery = List.of(
                MDIPClassCBIR.example(1, "vstripe", stripes(64, 8, true, red, blue, 0)),
                MDIPClassCBIR.example(2, "vstripe", stripes(64, 6, true, red, blue, 1)),
                MDIPClassCBIR.example(3, "hstripe", stripes(64, 8, false, red, blue, 0)),
                MDIPClassCBIR.example(4, "hstripe", stripes(64, 6, false, red, blue, 1)));
        BufferedImage query = stripes(64, 7, true, red, blue, 2);
        var colourOnly = MDIPClassCBIR.vote(MDIPClassCBIR.histogram(query),
                v2Gallery.stream().map(x -> new MDIPClassCBIR.Example(x.id(), x.label(), x.bins())).toList());
        check(!colourOnly.reliable(), "v1 (colour only) abstains: both classes have the same colours");
        var both = MDIPClassCBIR.vote(query, v2Gallery, 0.5);
        check(both.reliable() && both.label().equals("vstripe"),
                "v2 reliably recovers the structural class (margin " + String.format("%.3f", both.margin()) + ")");
        check(MDIPClassCBIR.DESCRIPTOR_VERSION == 2, "descriptor version is 2");
        System.out.println(checks + " checks passed");
    }
}
