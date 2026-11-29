import java.awt.image.BufferedImage;
import java.util.*;

/**
 * Class-level retrieval: no pixel alignment, no query label or detector label used.
 *
 * <p>Descriptor version 2 (V5): the normalized 512-bin RGB joint histogram (colour) is combined
 * with a 17-bin edge-orientation histogram (structure): Sobel gradients on luminance, pixels with
 * magnitude below {@link #EDGE_FLAT} counted as "flat", the others in 8 unsigned orientation bins
 * (0..180 degrees) x 2 magnitude levels (weak/strong, split at {@link #EDGE_STRONG}).
 * Both parts are compared with histogram intersection and mixed:
 *   score = (1 - EDGE_WEIGHT) * colour + EDGE_WEIGHT * edges.
 * EDGE_WEIGHT was chosen on the CALIBRATION partition only, never on the test partition
 * (rule: maximise TP + TN - FP - FN of the full diagnosis; ties -> smaller weight). Measured
 * (TEST_RESULTS.md): weight 0 -> 9, 0.2 -> 7, 0.5 -> 2. Whole-image retrieval
 * ({@code java MDIPClassCBIR compare}) preferred 0.5 (+3 net correct votes on 16 queries) but on
 * object crops the edge part compressed the class margins and made most clean photos
 * INCONCLUSIVE, so the default is 0 (the doctor's colour histogram decides). The edge histogram is
 * still computed, stored (descriptor v2) and can be re-enabled with -Dmdip.edgeWeight=w after a new
 * calibration. Version-1 examples (no edge part) are compared on colour only.
 */
public final class MDIPClassCBIR {
    public static final double MIN_SCORE = 0.35, MIN_MARGIN = 0.05;
    public static final int DESCRIPTOR_VERSION = 2, EDGE_BINS = 17;
    public static final double EDGE_FLAT = 40, EDGE_STRONG = 120;
    public static final double EDGE_WEIGHT = Double.parseDouble(System.getProperty("mdip.edgeWeight", "0.0"));
    public record Example(long id, String label, double[] bins, double[] edges) {
        public Example(long id, String label, double[] bins) { this(id, label, bins, null); }
    }
    public record Vote(long representative, String label, double score, double margin, int support, boolean reliable) {}
    public static double[] histogram(BufferedImage im) {
        double[] bins = new double[512];
        for (int y=0;y<im.getHeight();y++) for(int x=0;x<im.getWidth();x++) {
            int rgb=im.getRGB(x,y);
            bins[((rgb>>>21)&7)*64+((rgb>>>13)&7)*8+((rgb>>>5)&7)]++;
        }
        double n=(double)im.getWidth()*im.getHeight();
        for(int i=0;i<bins.length;i++) bins[i]/=n;
        return bins;
    }
    /** Edge-orientation histogram (17 bins, sums to 1); see the class comment. */
    public static double[] edgeHistogram(BufferedImage im) {
        double[] bins = new double[EDGE_BINS];
        int w = im.getWidth(), h = im.getHeight();
        if (w < 3 || h < 3) { bins[0] = 1; return bins; }
        int[] lum = new int[w * h];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int rgb = im.getRGB(x, y);
            lum[y * w + x] = (int) Math.round(0.299 * ((rgb >> 16) & 255) + 0.587 * ((rgb >> 8) & 255) + 0.114 * (rgb & 255));
        }
        double n = 0;
        for (int y = 1; y < h - 1; y++) for (int x = 1; x < w - 1; x++) {
            int a = lum[(y - 1) * w + x - 1], b = lum[(y - 1) * w + x], c = lum[(y - 1) * w + x + 1];
            int d = lum[y * w + x - 1], f = lum[y * w + x + 1];
            int g = lum[(y + 1) * w + x - 1], k = lum[(y + 1) * w + x], l = lum[(y + 1) * w + x + 1];
            double gx = (c + 2 * f + l) - (a + 2 * d + g), gy = (g + 2 * k + l) - (a + 2 * b + c);
            double mag = Math.hypot(gx, gy);
            n++;
            if (mag < EDGE_FLAT) { bins[0]++; continue; }
            double theta = Math.atan2(gy, gx); if (theta < 0) theta += Math.PI;
            int o = Math.min(7, (int) (theta / Math.PI * 8));
            bins[1 + (mag >= EDGE_STRONG ? 8 : 0) + o]++;
        }
        for (int i = 0; i < bins.length; i++) bins[i] /= n;
        return bins;
    }
    public static double similarity(double[] a,double[] b) {
        double s=0; for(int i=0;i<a.length;i++) s+=Math.min(a[i],b[i]); return s;
    }
    /** Combined v2 score; colour only when either side has no edge part (v1 data) or the weight is 0. */
    public static double similarity(double[] colourA,double[] edgeA,double[] colourB,double[] edgeB) {
        return similarity(colourA,edgeA,colourB,edgeB,EDGE_WEIGHT);
    }
    /** Mixed score with an explicit edge weight w in [0,1]. */
    public static double similarity(double[] colourA,double[] edgeA,double[] colourB,double[] edgeB,double w) {
        double c=similarity(colourA,colourB);
        if(edgeA==null||edgeB==null||w<=0) return c;
        return (1-w)*c+w*similarity(edgeA,edgeB);
    }
    /** Class vote with an explicit edge weight (used by the calibration tool and the tests). */
    public static Vote vote(BufferedImage query,List<Example> gallery,double w) {
        return w<=0?vote(histogram(query),null,gallery):scaledVote(example(0,"",query),gallery,w);
    }
    public static Vote vote(double[] query,List<Example> gallery) { return vote(query,null,gallery); }
    public static Vote vote(BufferedImage query,List<Example> gallery) { return vote(histogram(query),edgeHistogram(query),gallery); }
    public static Example example(long id,String label,BufferedImage image) { return new Example(id,label,histogram(image),edgeHistogram(image)); }
    public static Vote vote(double[] query,double[] queryEdges,List<Example> gallery) {
        Map<String,List<Example>> classes=new TreeMap<>();
        for (Example e:gallery) {
            List<Example> list=classes.computeIfAbsent(e.label(),k->new ArrayList<>());
            // Near-duplicate descriptors are not independent votes.
            if(list.stream().noneMatch(x->similarity(x.bins(),x.edges(),e.bins(),e.edges())>=0.98)) list.add(e);
        }
        List<Vote> ranks=new ArrayList<>();
        for(var entry:classes.entrySet()) {
            var list=entry.getValue();
            list.sort(Comparator.<Example>comparingDouble(e->similarity(query,queryEdges,e.bins(),e.edges())).reversed().thenComparingLong(Example::id));
            int n=Math.min(3,list.size());
            if(n==0) continue;
            double score=list.stream().limit(n).mapToDouble(e->similarity(query,queryEdges,e.bins(),e.edges())).average().orElse(0);
            ranks.add(new Vote(list.get(0).id(),entry.getKey(),score,0,list.size(),false));
        }
        ranks.sort(Comparator.comparingDouble(Vote::score).reversed().thenComparing(Vote::label));
        if(ranks.isEmpty()) return new Vote(-1,"",0,0,0,false);
        Vote top=ranks.get(0); double margin=top.score()-(ranks.size()>1?ranks.get(1).score():0);
        return new Vote(top.representative(),top.label(),top.score(),margin,top.support(),ranks.size()>1 && top.support()>=2 && top.score()>=MIN_SCORE && margin>=MIN_MARGIN);
    }
    /** A suspicious mismatch must be corroborated by a filter in the same query ROI. */
    public static String verdict(Vote vote,String detected,boolean recovered,boolean stable) {
        if(!vote.reliable() || detected==null || detected.isBlank()) return "INCONCLUSIVE";
        if(!vote.label().equalsIgnoreCase(detected)) return recovered?"FLAGGED":"REVIEW";
        return stable?"NOT_FLAGGED":"REVIEW";
    }

    // ------------------------------------------------------------------ comparative evaluation (V5 section 16)
    private static List<Example> folderExamples(java.nio.file.Path dir) throws Exception {
        List<Example> out=new ArrayList<>(); long id=0;
        try(var classes=java.nio.file.Files.list(dir)) {
            for(var c:classes.filter(java.nio.file.Files::isDirectory).sorted().toList()) {
                try(var files=java.nio.file.Files.list(c)) {
                    for(var f:files.filter(java.nio.file.Files::isRegularFile).sorted().toList()) {
                        BufferedImage im=javax.imageio.ImageIO.read(f.toFile());
                        if(im!=null) out.add(example(++id,c.getFileName().toString(),im));
                    }
                }
            }
        }
        return out;
    }
    /**
     * java MDIPClassCBIR compare <gallery-dir> <query-dir> <out.csv> [weights]
     * Both folders contain one sub-folder per class. Every query image is voted against the
     * gallery for each edge weight; the CSV reports reliable coverage, reliable accuracy,
     * top-1 accuracy and wrong reliable votes per weight (weight 0 = descriptor v1).
     */
    public static void main(String[] args) throws Exception {
        if(args.length<4||!args[0].equals("compare")) {
            System.out.println("Usage: java MDIPClassCBIR compare <gallery-dir> <query-dir> <out.csv> [w1,w2,...]");return;
        }
        List<Example> gallery=folderExamples(java.nio.file.Path.of(args[1])), queries=folderExamples(java.nio.file.Path.of(args[2]));
        String[] ws=(args.length>4?args[4]:"0,0.1,0.2,0.3,0.4,0.5,0.7").split(",");
        StringBuilder csv=new StringBuilder("edge_weight,queries,top1_correct,reliable,reliable_correct,reliable_wrong,coverage,top1_accuracy,reliable_accuracy\n");
        for(String wText:ws) {
            double w=Double.parseDouble(wText);
            int top=0,rel=0,relOk=0;
            for(Example q:queries) {
                Vote v=voteWithWeight(q,gallery,w);
                boolean ok=v.label().equals(q.label());
                if(ok)top++; if(v.reliable()){rel++; if(ok)relOk++;}
            }
            int n=queries.size();
            csv.append(String.format(Locale.US,"%.2f,%d,%d,%d,%d,%d,%.6f,%.6f,%s%n",w,n,top,rel,relOk,rel-relOk,
                    n==0?0:(double)rel/n,n==0?0:(double)top/n,rel==0?"":String.format(Locale.US,"%.6f",(double)relOk/rel)));
        }
        java.nio.file.Files.writeString(java.nio.file.Path.of(args[3]),csv);
        System.out.print(csv);
    }
    private static Vote voteWithWeight(Example q,List<Example> gallery,double w) {
        // Re-weight explicitly so the evaluation does not depend on the static default.
        List<Example> g=new ArrayList<>();
        for(Example e:gallery) g.add(w<=0?new Example(e.id(),e.label(),e.bins()):e);
        return w<=0?vote(q.bins(),null,g):scaledVote(q,g,w);
    }
    private static Vote scaledVote(Example q,List<Example> gallery,double w) {
        // Equivalent to vote() with EDGE_WEIGHT=w: blend each descriptor into one vector whose
        // intersection equals the mixed score ((1-w)*colour + w*edges) because both parts sum to 1.
        java.util.function.Function<Example,double[]> mix=e->{
            double[] v=new double[e.bins().length+e.edges().length];
            for(int i=0;i<e.bins().length;i++)v[i]=(1-w)*e.bins()[i];
            for(int i=0;i<e.edges().length;i++)v[e.bins().length+i]=w*e.edges()[i];
            return v;};
        List<Example> g=new ArrayList<>();
        for(Example e:gallery) g.add(new Example(e.id(),e.label(),mix.apply(e)));
        return vote(mix.apply(q),null,g);
    }
}
