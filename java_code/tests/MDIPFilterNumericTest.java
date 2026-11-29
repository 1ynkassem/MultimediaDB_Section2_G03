import java.awt.image.BufferedImage;
import java.lang.reflect.Method;

/**
 * V5 section 9: numeric verification of the defensive filters and contour operators on
 * synthetic images whose correct output can be computed by hand. The real (private) MDIPJava
 * implementations are called through reflection, so nothing is re-implemented here.
 *
 *   javac -d build java/src/*.java java/test/MDIPFilterNumericTest.java
 *   java -cp build MDIPFilterNumericTest
 */
public class MDIPFilterNumericTest {
    static int failures = 0, checks = 0;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) { failures++; System.out.println("FAIL  " + what); } else System.out.println("ok    " + what);
    }

    static Method m(String name, Class<?>... types) throws Exception {
        Method method = MDIPJava.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }

    static BufferedImage img(int w, int h, int gray) {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) set(im, x, y, gray);
        return im;
    }

    static void set(BufferedImage im, int x, int y, int v) { im.setRGB(x, y, (v << 16) | (v << 8) | v); }

    static int g(BufferedImage im, int x, int y) { return im.getRGB(x, y) & 255; }

    static boolean uniform(BufferedImage im, int v) {
        for (int y = 0; y < im.getHeight(); y++) for (int x = 0; x < im.getWidth(); x++) if (g(im, x, y) != v) return false;
        return true;
    }

    static int count(BufferedImage im, int v) {
        int n = 0;
        for (int y = 0; y < im.getHeight(); y++) for (int x = 0; x < im.getWidth(); x++) if (g(im, x, y) == v) n++;
        return n;
    }

    public static void main(String[] args) throws Exception {
        Method gaussian = m("gaussian", BufferedImage.class, int.class, double.class);
        Method median = m("median", BufferedImage.class, int.class);
        Method bilateral = m("bilateral", BufferedImage.class, int.class, double.class, double.class);
        Method sobel = m("sobel", BufferedImage.class), laplacian = m("laplacian", BufferedImage.class);
        Method threshold = m("threshold", BufferedImage.class, int.class);
        Method erode = m("erode", BufferedImage.class), dilate = m("dilate", BufferedImage.class);
        Method psnr = m("psnr", BufferedImage.class, BufferedImage.class), ssim = m("ssim", BufferedImage.class, BufferedImage.class);

        // ---- Gaussian (4 configurations): constant preserved, impulse response = outer product of weights
        BufferedImage flat = img(15, 15, 137);
        for (int k : new int[]{3, 5}) for (double s : new double[]{0.7, 1.2}) {
            check(uniform((BufferedImage) gaussian.invoke(null, flat, k, s), 137), "gaussian k" + k + " s" + s + " keeps a constant image");
            BufferedImage impulse = img(15, 15, 0); set(impulse, 7, 7, 255);
            BufferedImage out = (BufferedImage) gaussian.invoke(null, impulse, k, s);
            double w0 = 1, total = 0;
            for (int i = -k / 2; i <= k / 2; i++) total += Math.exp(-(i * i) / (2 * s * s));
            w0 /= total;
            int expected = (int) Math.round(255 * w0 * w0);
            check(Math.abs(g(out, 7, 7) - expected) <= 1, "gaussian k" + k + " s" + s + " impulse centre " + g(out, 7, 7) + " ~ " + expected);
            check(g(out, 6, 7) == g(out, 8, 7) && g(out, 7, 6) == g(out, 7, 8), "gaussian k" + k + " s" + s + " symmetric");
            check(g(out, 7 + k / 2 + 1, 7) == 0, "gaussian k" + k + " support limited to the kernel");
        }
        try { gaussian.invoke(null, flat, 4, 1.0); check(false, "gaussian rejects even kernel"); }
        catch (java.lang.reflect.InvocationTargetException e) { check(e.getCause() instanceof IllegalArgumentException, "gaussian rejects even kernel"); }

        // ---- Median 3/5/7: removes impulse clusters smaller than half the window, keeps a step edge
        int[][] clusters = {{3, 1}, {5, 2}, {7, 3}};
        for (int[] c : clusters) {
            BufferedImage noisy = img(21, 21, 50);
            for (int y = 0; y < c[1]; y++) for (int x = 0; x < c[1]; x++) set(noisy, 10 + x, 10 + y, 255);
            check(uniform((BufferedImage) median.invoke(null, noisy, c[0]), 50), "median k" + c[0] + " removes a " + c[1] + "x" + c[1] + " salt cluster");
            BufferedImage step = img(21, 21, 20);
            for (int y = 0; y < 21; y++) for (int x = 10; x < 21; x++) set(step, x, y, 220);
            BufferedImage out = (BufferedImage) median.invoke(null, step, c[0]);
            check(g(out, 9, 10) == 20 && g(out, 10, 10) == 220, "median k" + c[0] + " preserves a straight step edge");
        }

        // ---- Bilateral k5 (space 2, colour 30): constant kept, strong edge kept, weak noise smoothed
        check(uniform((BufferedImage) bilateral.invoke(null, img(12, 12, 90), 5, 2.0, 30.0), 90), "bilateral keeps a constant image");
        BufferedImage edge = img(20, 20, 0);
        for (int y = 0; y < 20; y++) for (int x = 10; x < 20; x++) set(edge, x, y, 200);
        BufferedImage be = (BufferedImage) bilateral.invoke(null, edge, 5, 2.0, 30.0);
        check(g(be, 9, 10) == 0 && g(be, 10, 10) == 200, "bilateral preserves a 200-level edge exactly");
        BufferedImage spot = img(20, 20, 100); set(spot, 10, 10, 112);
        int smoothed = g((BufferedImage) bilateral.invoke(null, spot, 5, 2.0, 30.0), 10, 10);
        check(smoothed > 100 && smoothed < 112, "bilateral smooths a 12-level spot (" + smoothed + ")");
        BufferedImage gauss = (BufferedImage) gaussian.invoke(null, edge, 5, 1.2);
        check(g(gauss, 10, 10) < 200, "contrast: Gaussian blurs the same edge (" + g(gauss, 10, 10) + ")");

        // ---- Sobel / Laplacian
        check(uniform((BufferedImage) sobel.invoke(null, img(10, 10, 77)), 0), "sobel of a constant image is 0");
        check(uniform((BufferedImage) laplacian.invoke(null, img(10, 10, 77)), 0), "laplacian of a constant image is 0");
        BufferedImage ramp = img(10, 10, 0);
        for (int y = 0; y < 10; y++) for (int x = 5; x < 10; x++) set(ramp, x, y, 40);
        BufferedImage so = (BufferedImage) sobel.invoke(null, ramp);
        check(g(so, 4, 5) == 160 && g(so, 5, 5) == 160 && g(so, 2, 5) == 0 && g(so, 8, 5) == 0,
                "sobel |Gx| of a 40-level vertical step = 4*40 = 160 on both sides, 0 elsewhere");
        BufferedImage dot = img(9, 9, 0); set(dot, 4, 4, 50);
        BufferedImage la = (BufferedImage) laplacian.invoke(null, dot);
        check(g(la, 4, 4) == 200 && g(la, 3, 4) == 50 && g(la, 3, 3) == 0, "laplacian of a 50-level dot: centre 200, 4-neighbours 50");

        // ---- Threshold (70)
        BufferedImage t = img(2, 1, 69); set(t, 1, 0, 70);
        BufferedImage th = (BufferedImage) threshold.invoke(null, t, 70);
        check(g(th, 0, 0) == 0 && g(th, 1, 0) == 255, "threshold 70: 69 -> 0, 70 -> 255");

        // ---- Morphology 3x3
        BufferedImage sq = img(11, 11, 0);
        for (int y = 4; y <= 6; y++) for (int x = 4; x <= 6; x++) set(sq, x, y, 255);
        BufferedImage er = (BufferedImage) erode.invoke(null, sq);
        check(count(er, 255) == 1 && g(er, 5, 5) == 255, "erosion of a 3x3 square leaves its centre");
        BufferedImage px = img(11, 11, 0); set(px, 5, 5, 255);
        check(count((BufferedImage) dilate.invoke(null, px), 255) == 9, "dilation of one pixel gives 3x3");
        BufferedImage mix = img(15, 15, 0); set(mix, 1, 1, 255);
        for (int y = 5; y <= 9; y++) for (int x = 5; x <= 9; x++) set(mix, x, y, 255);
        BufferedImage opened = (BufferedImage) dilate.invoke(null, erode.invoke(null, mix));
        check(g(opened, 1, 1) == 0 && count(opened, 255) == 25, "opening removes an isolated pixel and keeps a 5x5 square");
        BufferedImage holed = img(15, 15, 0);
        for (int y = 5; y <= 9; y++) for (int x = 5; x <= 9; x++) set(holed, x, y, 255);
        set(holed, 7, 7, 0);
        BufferedImage closed = (BufferedImage) erode.invoke(null, dilate.invoke(null, holed));
        check(g(closed, 7, 7) == 255 && count(closed, 255) == 25, "closing fills a one-pixel hole without growing the square");
        check(uniform((BufferedImage) erode.invoke(null, img(8, 8, 255)), 255), "erosion adds no false frame at the image border");

        // ---- PSNR / SSIM
        BufferedImage a = img(16, 16, 100), b = img(16, 16, 110);
        check(Double.isInfinite((double) psnr.invoke(null, a, a)), "PSNR of identical images is infinite");
        double p = (double) psnr.invoke(null, a, b);
        check(Math.abs(p - 10 * Math.log10(255.0 * 255.0 / 100.0)) < 1e-9, String.format("PSNR for a uniform 10-level error = %.4f dB", p));
        check(Math.abs((double) ssim.invoke(null, a, a) - 1.0) < 1e-9, "SSIM of identical images = 1");
        check((double) ssim.invoke(null, a, b) < 1.0, "SSIM drops for different images");

        System.out.println((checks - failures) + "/" + checks + " filter checks passed");
        if (failures > 0) System.exit(1);
    }
}
