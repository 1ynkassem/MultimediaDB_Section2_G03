
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * MDIP 2026-2027
 * Java-first defensive image-processing module.
 *
 * Requires JDK 17 or newer.
 * No external Java libraries required.
 */
public final class MDIPJava {

    private static final Locale LOCALE = Locale.US;

    private static final int[] GAUSSIAN_KERNELS = {3, 5};
    private static final double[] GAUSSIAN_SIGMAS = {0.7, 1.2};
    private static final int[] MEDIAN_KERNELS = {3, 5, 7};

    private static final int EDGE_THRESHOLD = 70;

    private MDIPJava() {}

    public static void main(String[] args) throws Exception {
        Long imageId = null;
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if ("--image-id".equals(args[i]) && i + 1 < args.length) imageId = Long.parseLong(args[++i]);
            else positional.add(args[i]);
        }
        if (positional.isEmpty() || positional.size() > 2) {
            System.out.println(
                    "Usage: java -cp java_code/target/classes MDIPJava "
                            + "<poisoned-image> [aligned-clean-image] [--image-id N]"
            );
            return;
        }
        Path run = process(Paths.get(positional.get(0)),
                positional.size() == 2 ? Paths.get(positional.get(1)) : null, imageId);
        System.out.println("RUN_DIR: " + run);
    }

    /**
     * Runs the full defensive pipeline into a NEW run directory and returns it.
     * The run manifest is COMPLETE only when every output was written.
     */
    public static Path process(Path poisonedInput, Path cleanInput, Long imageId) throws Exception {
        Path poisonedPath = poisonedInput.toAbsolutePath().normalize();
        Path cleanPath = cleanInput == null ? null : cleanInput.toAbsolutePath().normalize();
        BufferedImage poisoned = readRgb(poisonedPath);   // validate before creating a run
        MDIPRuns.Run run = MDIPRuns.create(imageId, poisonedPath, cleanPath);
        try {
            runPipeline(poisonedPath, cleanPath, poisoned, run.dir());
            MDIPRuns.complete(run, poisonedPath, cleanPath, imageId);
            return run.dir();
        } catch (Exception | Error failure) {
            MDIPRuns.fail(run, poisonedPath, cleanPath, imageId, failure);
            throw failure;
        }
    }

    private static void runPipeline(Path poisonedPath, Path cleanPath, BufferedImage poisoned, Path output)
            throws Exception {

        BufferedImage clean = cleanPath == null
                ? null : readRgb(cleanPath);

        if (clean != null) {
            checkSameSize(clean, poisoned);
        }

        List<String> runtimes = new ArrayList<>();
        runtimes.add("pipeline,runtime_ms");

        List<String> metrics = new ArrayList<>();
        metrics.add("pipeline,parameters,psnr_db,ssim,output_file");

        List<String> logs = new ArrayList<>();
        logs.add(
                "timestamp_utc,pipeline,step,operation,"
                        + "parameters,input_file,output_file"
        );

        addMetrics(
                metrics, "poisoned", "none",
                clean, poisoned, poisonedPath
        );

        // ==========================================
        // 1. GAUSSIAN FILTERING
        // ==========================================

        for (int kernel : GAUSSIAN_KERNELS) {
            for (double sigma : GAUSSIAN_SIGMAS) {

                String id = "gaussian_k" + kernel
                        + "_s" + format(sigma);

                long t0 = System.nanoTime();
                BufferedImage filtered = gaussian(
                        poisoned, kernel, sigma
                );
                runtimes.add(id + "," + String.format(LOCALE, "%.3f", (System.nanoTime() - t0) / 1e6));

                Path destination = output.resolve(id + ".png");

                save(filtered, destination);

                String parameters = "kernel=" + kernel
                        + ";sigma=" + format(sigma);

                log(
                        logs, id, 1, "gaussian",
                        parameters, poisonedPath, destination
                );

                addMetrics(
                        metrics, id, parameters,
                        clean, filtered, destination
                );
            }
        }

        // ==========================================
        // 2. MEDIAN FILTERING
        // ==========================================

        BufferedImage candidateForContours = null;

        for (int kernel : MEDIAN_KERNELS) {

            String id = "median_k" + kernel;

            long t0 = System.nanoTime();
            BufferedImage filtered = median(
                    poisoned, kernel
            );
            runtimes.add(id + "," + String.format(LOCALE, "%.3f", (System.nanoTime() - t0) / 1e6));

            Path destination = output.resolve(id + ".png");

            save(filtered, destination);

            log(
                    logs, id, 1, "median",
                    "kernel=" + kernel,
                    poisonedPath, destination
            );

            addMetrics(
                    metrics, id, "kernel=" + kernel,
                    clean, filtered, destination
            );

            if (kernel == 3) {
                candidateForContours = filtered;
            }
        }

        // ==========================================
        // 3. EDGE DETECTION
        // ==========================================

        long tb=System.nanoTime();
        BufferedImage bilateralImage=bilateral(poisoned,5,2.0,30.0);
        runtimes.add("bilateral_k5,"+String.format(LOCALE,"%.3f",(System.nanoTime()-tb)/1e6));
        Path bilateralPath=output.resolve("bilateral_k5.png");
        save(bilateralImage,bilateralPath);
        log(logs,"bilateral_k5",1,"bilateral","kernel=5;sigmaSpace=2;sigmaColor=30",poisonedPath,bilateralPath);
        addMetrics(metrics,"bilateral_k5","kernel=5;sigmaSpace=2;sigmaColor=30",clean,bilateralImage,bilateralPath);

        BufferedImage sobelImage =
                sobel(candidateForContours);

        BufferedImage laplacianImage =
                laplacian(candidateForContours);

        Path median3 = output.resolve("median_k3.png");
        Path sobelPath = output.resolve("sobel.png");
        Path laplacianPath = output.resolve("laplacian.png");

        save(sobelImage, sobelPath);
        save(laplacianImage, laplacianPath);

        log(
                logs, "contour", 1, "sobel",
                "gradient_magnitude", median3, sobelPath
        );

        log(
                logs, "contour_laplacian", 1, "laplacian",
                "kernel=3x3", median3, laplacianPath
        );

        // ==========================================
        // 4. BINARY THRESHOLD
        // ==========================================

        BufferedImage binary = threshold(
                sobelImage, EDGE_THRESHOLD
        );

        Path thresholdPath = output.resolve(
                "sobel_binary.png"
        );

        save(binary, thresholdPath);

        log(
                logs, "contour", 2, "threshold",
                "threshold=" + EDGE_THRESHOLD,
                sobelPath, thresholdPath
        );

        // ==========================================
        // 5. MORPHOLOGICAL OPENING
        // ==========================================

        BufferedImage opened = dilate(erode(binary));

        Path openingPath = output.resolve(
                "contour_opening.png"
        );

        save(opened, openingPath);

        log(
                logs, "contour", 3, "opening",
                "kernel=3x3", thresholdPath, openingPath
        );

        // ==========================================
        // 6. MORPHOLOGICAL CLOSING
        // ==========================================

        BufferedImage closed = erode(dilate(opened));

        Path closingPath = output.resolve(
                "contour_opening_closing.png"
        );

        save(closed, closingPath);

        log(
                logs, "contour", 4, "closing",
                "kernel=3x3", openingPath, closingPath
        );

        // ==========================================
        // 7. CONTOUR VISUALIZATION
        // ==========================================

        BufferedImage lapBinary=threshold(laplacianImage,EDGE_THRESHOLD);
        BufferedImage lapOpened=dilate(erode(lapBinary));
        BufferedImage lapClosed=erode(dilate(lapOpened));
        Path lb=output.resolve("laplacian_binary.png"), lo=output.resolve("laplacian_opening.png"), lc=output.resolve("laplacian_opening_closing.png");
        save(lapBinary,lb);save(lapOpened,lo);save(lapClosed,lc);
        log(logs,"contour_laplacian",2,"threshold","threshold="+EDGE_THRESHOLD,laplacianPath,lb);
        log(logs,"contour_laplacian",3,"opening","kernel=3x3",lb,lo);
        log(logs,"contour_laplacian",4,"closing","kernel=3x3",lo,lc);
        if(clean!=null) {
            List<String> edges=new ArrayList<>();edges.add("detector,stage,edge_iou,edge_precision,edge_recall,edge_f1");
            edgeMetrics(edges,"sobel",threshold(sobel(clean),EDGE_THRESHOLD),binary,opened,closed);
            edgeMetrics(edges,"laplacian",threshold(laplacian(clean),EDGE_THRESHOLD),lapBinary,lapOpened,lapClosed);
            Files.write(output.resolve("contour_metrics.csv"),edges,StandardCharsets.UTF_8);
        } else Files.deleteIfExists(output.resolve("contour_metrics.csv"));
        contourStudy(clean, poisoned, candidateForContours, output, logs, poisonedPath);
        BufferedImage overlay = overlayContours(
                candidateForContours, closed
        );

        Path overlayPath = output.resolve(
                "contour_overlay_preview.png"
        );

        save(overlay, overlayPath);

        log(
                logs, "contour", 5, "overlay_preview",
                "visualization_only",
                closingPath, overlayPath
        );

        // ==========================================
        // 8. COMPARISON GRID
        // ==========================================

        saveGrid(
                clean,
                poisoned,
                candidateForContours,
                output.resolve("comparison_grid.png")
        );

        // ==========================================
        // 9. SAVE REPORTS
        // ==========================================

        Files.write(
                output.resolve("metrics.csv"),
                metrics,
                StandardCharsets.UTF_8
        );

        Files.write(
                output.resolve("filter_log.csv"),
                logs,
                StandardCharsets.UTF_8
        );
        Files.write(output.resolve("filter_runtime.csv"), runtimes, StandardCharsets.UTF_8);

        System.out.println("\nJAVA PROCESSING COMPLETED");
        System.out.println("Results saved to: " + output);
        System.out.println("Generated metrics.csv");
        System.out.println("Generated filter_log.csv");
        System.out.println("Generated comparison_grid.png");

        System.out.println(
                "Run MDIPFilterSweep for YOLO recovery validation and labeled comparison grid."
        );
    }

    // ==============================================
    // IMAGE INPUT / OUTPUT
    // ==============================================

    // ==============================================
    // CONTOUR RECONSTRUCTION STUDY (Part 2, step 5)
    // ==============================================

    /**
     * For Sobel and Laplacian, for the POISONED image and the FILTERED image (median 3x3):
     * threshold -> erosion -> dilation -> opening -> closing -> contour (closing minus its erosion),
     * every stage saved under contours/ and logged. When an aligned clean image is given, every
     * stage is compared with the CLEAN image's thresholded edges: precision, recall, F1 and IoU,
     * exact and with a 1-pixel tolerance. These are edge-reconstruction measurements against a
     * clean-edge proxy, NOT object-segmentation accuracy (no manual masks are used).
     */
    static void contourStudy(BufferedImage clean, BufferedImage poisoned, BufferedImage filtered,
                             Path output, List<String> logs, Path poisonedPath) throws IOException {
        Path dir = output.resolve("contours");
        Files.createDirectories(dir);
        List<String> rows = new ArrayList<>();
        rows.add("detector,source,stage,edge_pixels,precision,recall,f1,iou,precision_tol1,recall_tol1,f1_tol1");
        String[][] detectors = {{"sobel"}, {"laplacian"}};
        for (String[] d : detectors) {
            String detector = d[0];
            BufferedImage reference = clean == null ? null
                    : threshold(detector.equals("sobel") ? sobel(clean) : laplacian(clean), EDGE_THRESHOLD);
            if (reference != null) {
                save(reference, dir.resolve(detector + "_clean_threshold.png"));
                rows.add(edgeRow(detector, "clean", "threshold", reference, reference));
            }
            Object[][] sources = {{"poisoned", poisoned}, {"filtered_median3", filtered}};
            for (Object[] src : sources) {
                String source = (String) src[0];
                BufferedImage image = (BufferedImage) src[1];
                BufferedImage edges = detector.equals("sobel") ? sobel(image) : laplacian(image);
                BufferedImage binary = threshold(edges, EDGE_THRESHOLD);
                BufferedImage eroded = erode(binary);
                BufferedImage dilated = dilate(binary);
                BufferedImage opened = dilate(erode(binary));
                BufferedImage closed = erode(dilate(opened));
                BufferedImage contour = subtract(closed, erode(closed));
                Object[][] stages = {{"threshold", binary}, {"erosion", eroded}, {"dilation", dilated},
                        {"opening", opened}, {"closing", closed}, {"contour", contour}};
                Path previous = null;
                int step = 1;
                for (Object[] st : stages) {
                    String stage = (String) st[0];
                    BufferedImage img = (BufferedImage) st[1];
                    Path file = dir.resolve(detector + "_" + source + "_" + stage + ".png");
                    save(img, file);
                    log(logs, "contour_study_" + detector + "_" + source, step++, stage,
                            stage.equals("threshold") ? "threshold=" + EDGE_THRESHOLD
                                    : stage.equals("contour") ? "closing_minus_erosion" : "kernel=3x3",
                            previous == null ? (source.equals("poisoned") ? poisonedPath : output.resolve("median_k3.png")) : previous,
                            file);
                    previous = file;
                    if (reference != null) rows.add(edgeRow(detector, source, stage, reference, img));
                }
                if (source.equals("filtered_median3")) {
                    save(overlayContours(image, contour), dir.resolve(detector + "_reconstructed_contour_overlay.png"));
                }
            }
        }
        if (clean != null) Files.write(output.resolve("contour_study.csv"), rows, StandardCharsets.UTF_8);
    }

    private static BufferedImage subtract(BufferedImage a, BufferedImage b) {
        BufferedImage out = new BufferedImage(a.getWidth(), a.getHeight(), BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < a.getHeight(); y++) for (int x = 0; x < a.getWidth(); x++) {
            boolean on = (a.getRGB(x, y) & 255) > 0 && (b.getRGB(x, y) & 255) == 0;
            out.setRGB(x, y, on ? 0xFFFFFF : 0);
        }
        return out;
    }

    /** Pixel-exact and 1-pixel-tolerant precision / recall / F1 and IoU of a binary edge map. */
    static String edgeRow(String detector, String source, String stage, BufferedImage ref, BufferedImage pred) {
        long tp = 0, fp = 0, fn = 0, edges = 0, tpP = 0, tpR = 0, predN = 0, refN = 0;
        BufferedImage refTol = dilate(ref), predTol = dilate(pred);
        for (int y = 0; y < ref.getHeight(); y++) for (int x = 0; x < ref.getWidth(); x++) {
            boolean a = (ref.getRGB(x, y) & 255) > 0, b = (pred.getRGB(x, y) & 255) > 0;
            if (b) edges++;
            if (a && b) tp++; else if (b) fp++; else if (a) fn++;
            if (b) { predN++; if ((refTol.getRGB(x, y) & 255) > 0) tpP++; }
            if (a) { refN++; if ((predTol.getRGB(x, y) & 255) > 0) tpR++; }
        }
        String p = ratio(tp, tp + fp), r = ratio(tp, tp + fn), f = ratio(2 * tp, 2 * tp + fp + fn), iou = ratio(tp, tp + fp + fn);
        double pt = predN == 0 ? Double.NaN : (double) tpP / predN, rt = refN == 0 ? Double.NaN : (double) tpR / refN;
        String ft = Double.isNaN(pt) || Double.isNaN(rt) || pt + rt == 0 ? "" : String.format(LOCALE, "%.6f", 2 * pt * rt / (pt + rt));
        return String.format(LOCALE, "%s,%s,%s,%d,%s,%s,%s,%s,%s,%s,%s", detector, source, stage, edges, p, r, f, iou,
                Double.isNaN(pt) ? "" : String.format(LOCALE, "%.6f", pt),
                Double.isNaN(rt) ? "" : String.format(LOCALE, "%.6f", rt), ft);
    }

    /** Reference edge proxy for experimental contour evaluation (not a manual segmentation mask). */
    static BufferedImage cleanEdgeProxy(BufferedImage clean) {
        return threshold(sobel(clean), EDGE_THRESHOLD);
    }

    private static BufferedImage readRgb(Path path)
            throws IOException {

        if (!Files.isRegularFile(path)) {
            throw new IOException("Image not found: " + path);
        }

        BufferedImage input = ImageIO.read(path.toFile());

        if (input == null) {
            throw new IOException(
                    "Unsupported or corrupt image: " + path
            );
        }

        BufferedImage rgb = new BufferedImage(
                input.getWidth(),
                input.getHeight(),
                BufferedImage.TYPE_INT_RGB
        );

        Graphics2D graphics = rgb.createGraphics();

        try {
            graphics.drawImage(input, 0, 0, null);
        } finally {
            graphics.dispose();
        }

        return rgb;
    }

    private static void save(
            BufferedImage image, Path destination
    ) throws IOException {

        Files.createDirectories(destination.getParent());

        if (!ImageIO.write(
                image, "png", destination.toFile())) {

            throw new IOException(
                    "PNG writer unavailable: " + destination
            );
        }
    }

    // ==============================================
    // PIXEL HELPERS
    // ==============================================

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private static int bound(int value, int maximum) {
        return Math.max(0, Math.min(maximum - 1, value));
    }

    private static int channel(int rgb, int c) {
        return (rgb >> (16 - c * 8)) & 255;
    }

    private static int pack(int r, int g, int b) {
        return (clamp(r) << 16)
                | (clamp(g) << 8)
                | clamp(b);
    }

    private static String format(double value) {
        return String.format(LOCALE, "%.2f", value);
    }

    private static int gray(int pixel) {

        return clamp((int) Math.round(
                0.299 * channel(pixel, 0)
                        + 0.587 * channel(pixel, 1)
                        + 0.114 * channel(pixel, 2)
        ));
    }

    // ==============================================
    // GAUSSIAN FILTER
    // ==============================================

    private static void edgeMetrics(List<String> rows,String detector,BufferedImage ref,BufferedImage... stages) {
        String[] names={"threshold","opening","opening_closing"};
        for(int i=0;i<stages.length;i++) {
            long tp=0,fp=0,fn=0;
            for(int y=0;y<ref.getHeight();y++)for(int x=0;x<ref.getWidth();x++) {
                boolean a=(ref.getRGB(x,y)&255)>0,b=(stages[i].getRGB(x,y)&255)>0;
                if(a&&b)tp++;else if(b)fp++;else if(a)fn++;
            }
            rows.add(String.format(LOCALE,"%s,%s,%s,%s,%s,%s",detector,names[i],ratio(tp,tp+fp+fn),ratio(tp,tp+fp),ratio(tp,tp+fn),ratio(2*tp,2*tp+fp+fn)));
        }
    }
    private static String ratio(long n,long d){return d==0?"":String.format(LOCALE,"%.6f",(double)n/d);}
    static BufferedImage bilateral(BufferedImage im,int size,double space,double color) {
        int w=im.getWidth(),h=im.getHeight(),r=size/2;
        BufferedImage out=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        double[] spatial=new double[size*size];
        for(int dy=-r;dy<=r;dy++)for(int dx=-r;dx<=r;dx++)spatial[(dy+r)*size+dx+r]=Math.exp(-(dx*dx+dy*dy)/(2*space*space));
        for(int y=0;y<h;y++)for(int x=0;x<w;x++){
            int c=im.getRGB(x,y),cr=channel(c,0),cg=channel(c,1),cb=channel(c,2);
            double total=0,rs=0,gs=0,bs=0;
            for(int dy=-r;dy<=r;dy++)for(int dx=-r;dx<=r;dx++){
                int p=im.getRGB(bound(x+dx,w),bound(y+dy,h));int pr=channel(p,0),pg=channel(p,1),pb=channel(p,2);
                int dr=pr-cr,dg=pg-cg,db=pb-cb;
                double wt=spatial[(dy+r)*size+dx+r]*Math.exp(-(dr*dr+dg*dg+db*db)/(2*color*color));
                total+=wt;rs+=wt*pr;gs+=wt*pg;bs+=wt*pb;
            }
            out.setRGB(x,y,pack((int)Math.round(rs/total),(int)Math.round(gs/total),(int)Math.round(bs/total)));
        }
        return out;
    }
    private static BufferedImage gaussian(
            BufferedImage image, int size, double sigma
    ) {

        if (size < 3 || size % 2 == 0 || sigma <= 0) {
            throw new IllegalArgumentException(
                    "Invalid Gaussian parameters"
            );
        }

        int width = image.getWidth();
        int height = image.getHeight();
        int radius = size / 2;

        double[] weights = new double[size];
        double total = 0;

        for (int i = 0; i < size; i++) {
            int d = i - radius;

            weights[i] = Math.exp(
                    -(d * d) / (2.0 * sigma * sigma)
            );

            total += weights[i];
        }

        for (int i = 0; i < size; i++) {
            weights[i] /= total;
        }

        // Horizontal convolution
        double[] horizontal =
                new double[width * height * 3];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                for (int c = 0; c < 3; c++) {

                    double sum = 0;

                    for (int k = 0; k < size; k++) {

                        int px = bound(
                                x + k - radius, width
                        );

                        sum += channel(
                                image.getRGB(px, y), c
                        ) * weights[k];
                    }

                    horizontal[
                            (y * width + x) * 3 + c
                            ] = sum;
                }
            }
        }

        // Vertical convolution
        BufferedImage result = new BufferedImage(
                width, height, BufferedImage.TYPE_INT_RGB
        );

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int[] rgb = new int[3];

                for (int c = 0; c < 3; c++) {

                    double sum = 0;

                    for (int k = 0; k < size; k++) {

                        int py = bound(
                                y + k - radius, height
                        );

                        sum += horizontal[
                                (py * width + x) * 3 + c
                                ] * weights[k];
                    }

                    rgb[c] = clamp(
                            (int) Math.round(sum)
                    );
                }

                result.setRGB(
                        x, y, pack(rgb[0], rgb[1], rgb[2])
                );
            }
        }

        return result;
    }

    // ==============================================
    // MEDIAN FILTER
    // ==============================================

    private static BufferedImage median(
            BufferedImage image, int size
    ) {

        if (size < 3 || size % 2 == 0) {
            throw new IllegalArgumentException(
                    "Invalid median window"
            );
        }

        int width = image.getWidth();
        int height = image.getHeight();
        int radius = size / 2;

        BufferedImage result = new BufferedImage(
                width, height, BufferedImage.TYPE_INT_RGB
        );

        int[][] values = {
                new int[size * size],
                new int[size * size],
                new int[size * size]
        };

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int count = 0;

                for (int dy = -radius;
                     dy <= radius; dy++) {

                    for (int dx = -radius;
                         dx <= radius; dx++) {

                        int rgb = image.getRGB(
                                bound(x + dx, width),
                                bound(y + dy, height)
                        );

                        for (int c = 0; c < 3; c++) {
                            values[c][count] =
                                    channel(rgb, c);
                        }

                        count++;
                    }
                }

                for (int c = 0; c < 3; c++) {
                    Arrays.sort(values[c]);
                }

                result.setRGB(
                        x, y,
                        pack(
                                values[0][count / 2],
                                values[1][count / 2],
                                values[2][count / 2]
                        )
                );
            }
        }

        return result;
    }

    // ==============================================
    // EDGE DETECTION
    // ==============================================

    private static BufferedImage sobel(
            BufferedImage image
    ) {

        int[][] kx = {
                {-1, 0, 1},
                {-2, 0, 2},
                {-1, 0, 1}
        };

        int[][] ky = {
                {-1, -2, -1},
                {0, 0, 0},
                {1, 2, 1}
        };

        return edge(image, kx, ky);
    }

    private static BufferedImage laplacian(
            BufferedImage image
    ) {

        int[][] kernel = {
                {0, 1, 0},
                {1, -4, 1},
                {0, 1, 0}
        };

        return edge(image, kernel, null);
    }

    private static BufferedImage edge(
            BufferedImage image,
            int[][] kx,
            int[][] ky
    ) {

        int width = image.getWidth();
        int height = image.getHeight();

        BufferedImage result = new BufferedImage(
                width, height, BufferedImage.TYPE_INT_RGB
        );

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int a = 0;
                int b = 0;

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {

                        int luminance = gray(
                                image.getRGB(
                                        bound(x + dx, width),
                                        bound(y + dy, height)
                                )
                        );

                        a += luminance
                                * kx[dy + 1][dx + 1];

                        if (ky != null) {
                            b += luminance
                                    * ky[dy + 1][dx + 1];
                        }
                    }
                }

                int value = clamp(
                        (int) Math.round(
                                ky == null
                                        ? Math.abs(a)
                                        : Math.hypot(a, b)
                        )
                );

                result.setRGB(
                        x, y, pack(value, value, value)
                );
            }
        }

        return result;
    }

    // ==============================================
    // THRESHOLDING
    // ==============================================

    private static BufferedImage threshold(
            BufferedImage image, int minimum
    ) {

        int width = image.getWidth();
        int height = image.getHeight();

        BufferedImage result = new BufferedImage(
                width, height, BufferedImage.TYPE_INT_RGB
        );

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int value = gray(
                        image.getRGB(x, y)
                ) >= minimum ? 255 : 0;

                result.setRGB(
                        x, y, pack(value, value, value)
                );
            }
        }

        return result;
    }

    // ==============================================
    // MORPHOLOGY
    // ==============================================

    private static BufferedImage erode(
            BufferedImage image
    ) {
        return morphology(image, true);
    }

    private static BufferedImage dilate(
            BufferedImage image
    ) {
        return morphology(image, false);
    }

    private static BufferedImage morphology(
            BufferedImage image, boolean erode
    ) {

        int width = image.getWidth();
        int height = image.getHeight();

        BufferedImage result = new BufferedImage(
                width, height, BufferedImage.TYPE_INT_RGB
        );

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {

                int selected = erode ? 255 : 0;

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {

                        int xx = x + dx;
                        int yy = y + dy;

                        // V5: pixels outside the image are neutral (ignored). Treating them as 0 made
                        // erosion draw a false black frame on foreground touching the image border.
                        if (xx < 0 || xx >= width || yy < 0 || yy >= height) {
                            continue;
                        }
                        int value = gray(image.getRGB(xx, yy));

                        selected = erode
                                ? Math.min(selected, value)
                                : Math.max(selected, value);
                    }
                }

                result.setRGB(
                        x, y,
                        pack(selected, selected, selected)
                );
            }
        }

        return result;
    }

    // ==============================================
    // CONTOUR OVERLAY
    // ==============================================

    private static BufferedImage overlayContours(
            BufferedImage base,
            BufferedImage contours
    ) {

        BufferedImage result = new BufferedImage(
                base.getWidth(),
                base.getHeight(),
                BufferedImage.TYPE_INT_RGB
        );

        for (int y = 0; y < base.getHeight(); y++) {
            for (int x = 0; x < base.getWidth(); x++) {

                int color = gray(
                        contours.getRGB(x, y)
                ) > 0
                        ? 0x00FF00
                        : base.getRGB(x, y) & 0xFFFFFF;

                result.setRGB(x, y, color);
            }
        }

        return result;
    }

    // ==============================================
    // COMPARISON GRID
    // ==============================================

    private static void saveGrid(
            BufferedImage clean,
            BufferedImage poisoned,
            BufferedImage restored,
            Path file
    ) throws IOException {

        int width = poisoned.getWidth();
        int height = poisoned.getHeight();
        int header = 30;

        BufferedImage grid = new BufferedImage(
                width * 3,
                height + header,
                BufferedImage.TYPE_INT_RGB
        );

        Graphics2D graphics = grid.createGraphics();

        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(
                    0, 0, grid.getWidth(), header
            );

            graphics.setColor(Color.BLACK);
            graphics.setFont(
                    new Font("SansSerif", Font.BOLD, 15)
            );

            graphics.drawString(
                    clean == null
                            ? "CLEAN NOT PROVIDED" : "CLEAN",
                    10, 20
            );

            graphics.drawString(
                    "POISONED", width + 10, 20
            );

            graphics.drawString(
                    "MEDIAN 3", width * 2 + 10, 20
            );

            if (clean != null) {
                graphics.drawImage(
                        clean, 0, header, null
                );
            }

            graphics.drawImage(
                    poisoned, width, header, null
            );

            graphics.drawImage(
                    restored, width * 2, header, null
            );

        } finally {
            graphics.dispose();
        }

        save(grid, file);
    }

    // ==============================================
    // CSV LOGGING
    // ==============================================

    private static String csv(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private static void log(
            List<String> logs,
            String pipeline,
            int step,
            String operation,
            String params,
            Path from,
            Path to
    ) {

        logs.add(
                csv(Instant.now().toString()) + ","
                        + csv(pipeline) + ","
                        + step + ","
                        + csv(operation) + ","
                        + csv(params) + ","
                        + csv(from.toString()) + ","
                        + csv(to.toString())
        );
    }

    private static String formatNumber(double value) {

        if (Double.isInfinite(value)) {
            return "Infinity";
        }

        return String.format(
                LOCALE, "%.6f", value
        );
    }

    private static void addMetrics(
            List<String> metrics,
            String pipeline,
            String params,
            BufferedImage clean,
            BufferedImage candidate,
            Path output
    ) {

        String psnrValue = "NA";
        String ssimValue = "NA";

        if (clean != null) {

            psnrValue = formatNumber(
                    psnr(clean, candidate)
            );

            ssimValue = formatNumber(
                    ssim(clean, candidate)
            );
        }

        metrics.add(
                csv(pipeline) + ","
                        + csv(params) + ","
                        + psnrValue + ","
                        + ssimValue + ","
                        + csv(output.toString())
        );
    }

    // ==============================================
    // PSNR
    // ==============================================

    private static double psnr(
            BufferedImage clean,
            BufferedImage candidate
    ) {

        checkSameSize(clean, candidate);

        double sum = 0;

        for (int y = 0; y < clean.getHeight(); y++) {
            for (int x = 0; x < clean.getWidth(); x++) {

                int a = clean.getRGB(x, y);
                int b = candidate.getRGB(x, y);

                for (int c = 0; c < 3; c++) {

                    double difference =
                            channel(a, c) - channel(b, c);

                    sum += difference * difference;
                }
            }
        }

        double mse = sum / (
                3.0 * clean.getWidth() * clean.getHeight()
        );

        if (mse == 0) {
            return Double.POSITIVE_INFINITY;
        }

        return 10 * Math.log10(
                (255.0 * 255.0) / mse
        );
    }

    // ==============================================
    // SSIM (LOCAL 7x7 WINDOW)
    // ==============================================

    private static double ssim(
            BufferedImage clean,
            BufferedImage candidate
    ) {

        checkSameSize(clean, candidate);

        int w = clean.getWidth();
        int h = clean.getHeight();

        if (w < 7 || h < 7) {
            throw new IllegalArgumentException(
                    "SSIM requires at least 7x7 pixels"
            );
        }

        double c1 = Math.pow(0.01 * 255, 2);
        double c2 = Math.pow(0.03 * 255, 2);

        int stride = w + 1;
        int cells = stride * (h + 1);

        double score = 0;

        for (int colorChannel = 0;
             colorChannel < 3;
             colorChannel++) {

            double[] a = new double[cells];
            double[] b = new double[cells];
            double[] aa = new double[cells];
            double[] bb = new double[cells];
            double[] ab = new double[cells];

            for (int y = 1; y <= h; y++) {
                for (int x = 1; x <= w; x++) {

                    int idx = y * stride + x;
                    int above = idx - stride;
                    int left = idx - 1;
                    int diag = above - 1;

                    double va = channel(
                            clean.getRGB(x - 1, y - 1),
                            colorChannel
                    );

                    double vb = channel(
                            candidate.getRGB(x - 1, y - 1),
                            colorChannel
                    );

                    a[idx] = va + a[above]
                            + a[left] - a[diag];

                    b[idx] = vb + b[above]
                            + b[left] - b[diag];

                    aa[idx] = va * va + aa[above]
                            + aa[left] - aa[diag];

                    bb[idx] = vb * vb + bb[above]
                            + bb[left] - bb[diag];

                    ab[idx] = va * vb + ab[above]
                            + ab[left] - ab[diag];
                }
            }

            double channelScore = 0;
            int count = 0;

            for (int y = 3; y < h - 3; y++) {
                for (int x = 3; x < w - 3; x++) {

                    int x1 = x - 3;
                    int y1 = y - 3;
                    int x2 = x + 4;
                    int y2 = y + 4;

                    double ma = boxSum(
                            a, stride, x1, y1, x2, y2
                    ) / 49.0;

                    double mb = boxSum(
                            b, stride, x1, y1, x2, y2
                    ) / 49.0;

                    double va = Math.max(
                            0,
                            (
                                    boxSum(
                                            aa, stride,
                                            x1, y1, x2, y2
                                    ) / 49.0 - ma * ma
                            ) * 49.0 / 48.0
                    );

                    double vb = Math.max(
                            0,
                            (
                                    boxSum(
                                            bb, stride,
                                            x1, y1, x2, y2
                                    ) / 49.0 - mb * mb
                            ) * 49.0 / 48.0
                    );

                    double covariance = (
                            boxSum(
                                    ab, stride, x1, y1, x2, y2
                            ) / 49.0 - ma * mb
                    ) * 49.0 / 48.0;

                    channelScore += (
                            (2 * ma * mb + c1)
                                    * (2 * covariance + c2)
                    ) / (
                            (ma * ma + mb * mb + c1)
                                    * (va + vb + c2)
                    );

                    count++;
                }
            }

            score += channelScore / count;
        }

        return score / 3.0;
    }

    private static double boxSum(
            double[] integral,
            int stride,
            int x1,
            int y1,
            int x2,
            int y2
    ) {

        return integral[y2 * stride + x2]
                - integral[y1 * stride + x2]
                - integral[y2 * stride + x1]
                + integral[y1 * stride + x1];
    }

    private static void checkSameSize(
            BufferedImage a,
            BufferedImage b
    ) {

        if (
                a.getWidth() != b.getWidth()
                        || a.getHeight() != b.getHeight()
        ) {
            throw new IllegalArgumentException(
                    "Images must have the same dimensions. "
                            + "Use the exact aligned clean reference "
                            + "for quality measurements."
            );
        }
    }
}
