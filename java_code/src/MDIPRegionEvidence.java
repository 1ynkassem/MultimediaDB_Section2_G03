import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Single source of truth for region-based decisions (Parts 1, 2 and 3).
 *
 * Every decision is made inside the ORIGINAL object's region: detections are
 * associated with the clean object box by IoU >= MIN_IOU, so unrelated objects
 * elsewhere in a multi-object photo cannot influence the result.
 *
 * Recovery (filter sweep, adaptive recovery, external restoration):
 *   RECOVERED      correct label >= RECOVER_MIN
 *                  AND attack target label < SUPPRESS_MAX
 *                  AND the correct label is the DOMINANT prediction in the region
 *   MIXED          correct label >= RECOVER_MIN but the target is still present
 *                  or another label dominates the region
 *   NOT_RECOVERED  correct label < RECOVER_MIN
 *
 * Attack outcome (guided attack audit):
 *   TARGETED_SUCCESS             target >= RECOVER_MIN, source < SUPPRESS_MAX and the
 *                                target is the dominant prediction in the region
 *   UNINTENDED_MISCLASSIFICATION a label other than the source dominates the region,
 *                                but the targeted-success test fails
 *   UNSUCCESSFUL_PERTURBATION    the source label still dominates (or nothing is
 *                                detected), or the target appears without the
 *                                source being suppressed
 *
 * Label confidences are associated with IoU >= MIN_IOU (0.30, tolerant to the box shift
 * caused by poisoning/filtering). The DOMINANT prediction is taken only among detections
 * of the same object, IoU >= SAME_OBJECT_IOU (0.50), so an overlapping neighbour cannot win.
 * Thresholds are configurable with -Dmdip.recoverMin, -Dmdip.suppressMax, -Dmdip.minIou and
 * -Dmdip.sameObjectIou; defaults 0.25 (Ultralytics reporting floor), 0.25, 0.30 and 0.50.
 */
public final class MDIPRegionEvidence {

    public static final double RECOVER_MIN = property("mdip.recoverMin", 0.25);
    public static final double SUPPRESS_MAX = property("mdip.suppressMax", 0.25);
    public static final double MIN_IOU = property("mdip.minIou", 0.30);
    /** Same-object criterion for DOMINANCE (standard 0.5 match): a neighbouring object that
     *  merely overlaps the region (e.g. a bicycle behind the dog) cannot dominate it. */
    public static final double SAME_OBJECT_IOU = property("mdip.sameObjectIou", 0.50);

    public record Det(String label, double conf, double x1, double y1, double x2, double y2) {
        public Det {
            label = label == null ? "" : label.trim().toLowerCase(Locale.ROOT);
        }
    }

    public enum Recovery { RECOVERED, MIXED, NOT_RECOVERED }

    public enum AttackOutcome { TARGETED_SUCCESS, UNINTENDED_MISCLASSIFICATION, UNSUCCESSFUL_PERTURBATION }

    public record RecoveryResult(Recovery status, double correct, double target, Det dominant, String reason) {
        public String dominantLabel() { return dominant == null ? "none" : dominant.label(); }
        public double dominantConfidence() { return dominant == null ? 0.0 : dominant.conf(); }
    }

    public record AttackResult(AttackOutcome outcome, double target, double source, Det dominant, String reason) {
        public boolean verified() { return outcome == AttackOutcome.TARGETED_SUCCESS; }
        public String dominantLabel() { return dominant == null ? "none" : dominant.label(); }
        public double dominantConfidence() { return dominant == null ? 0.0 : dominant.conf(); }
    }

    private MDIPRegionEvidence() {
    }

    private static double property(String key, double fallback) {
        try {
            String value = System.getProperty(key);
            return value == null || value.isBlank() ? fallback : Double.parseDouble(value);
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------ geometry
    public static double iou(Det a, Det b) {
        double w = Math.max(0, Math.min(a.x2(), b.x2()) - Math.max(a.x1(), b.x1()));
        double h = Math.max(0, Math.min(a.y2(), b.y2()) - Math.max(a.y1(), b.y1()));
        double inter = w * h;
        double union = Math.max(0, a.x2() - a.x1()) * Math.max(0, a.y2() - a.y1())
                + Math.max(0, b.x2() - b.x1()) * Math.max(0, b.y2() - b.y1()) - inter;
        return union <= 0 ? 0 : inter / union;
    }

    /** Detections associated with the object region (IoU >= MIN_IOU). */
    public static List<Det> inRegion(List<Det> detections, Det anchor) {
        List<Det> out = new ArrayList<>();
        if (anchor == null) return out;
        for (Det d : detections) if (iou(d, anchor) >= MIN_IOU) out.add(d);
        return out;
    }

    /** Most confident detection of ANY label on the same object (IoU >= SAME_OBJECT_IOU), or null. */
    public static Det dominant(List<Det> detections, Det anchor) {
        if (anchor == null) return null;
        double same = Math.max(MIN_IOU, SAME_OBJECT_IOU);
        return detections.stream().filter(d -> iou(d, anchor) >= same)
                .max(Comparator.comparingDouble(Det::conf)).orElse(null);
    }

    /** Highest confidence of one label in the region (0 when absent). */
    public static double confidence(List<Det> detections, String label, Det anchor) {
        if (label == null || label.isBlank()) return 0.0;
        String wanted = label.trim().toLowerCase(Locale.ROOT);
        return inRegion(detections, anchor).stream()
                .filter(d -> d.label().equals(wanted))
                .mapToDouble(Det::conf).max().orElse(0.0);
    }

    // ------------------------------------------------------------------ decisions
    public static RecoveryResult recovery(List<Det> detections, Det anchor, String correctLabel, String targetLabel) {
        double correct = confidence(detections, correctLabel, anchor);
        double target = confidence(detections, targetLabel, anchor);
        Det top = dominant(detections, anchor);
        boolean dominantCorrect = top != null && top.label().equalsIgnoreCase(correctLabel.trim());
        if (correct >= RECOVER_MIN && target < SUPPRESS_MAX && dominantCorrect) {
            return new RecoveryResult(Recovery.RECOVERED, correct, target, top,
                    "correct label restored, target suppressed, correct label dominant in region");
        }
        if (correct >= RECOVER_MIN) {
            String why = target >= SUPPRESS_MAX
                    ? "target label still present in region"
                    : "another label dominates the region (" + (top == null ? "none" : top.label()) + ")";
            return new RecoveryResult(Recovery.MIXED, correct, target, top, why);
        }
        return new RecoveryResult(Recovery.NOT_RECOVERED, correct, target, top, "correct label below threshold");
    }

    public static AttackResult attack(List<Det> detections, Det anchor, String sourceLabel, String targetLabel) {
        double target = confidence(detections, targetLabel, anchor);
        double source = confidence(detections, sourceLabel, anchor);
        Det top = dominant(detections, anchor);
        String src = sourceLabel.trim().toLowerCase(Locale.ROOT);
        String tgt = targetLabel.trim().toLowerCase(Locale.ROOT);
        if (target >= RECOVER_MIN && source < SUPPRESS_MAX && top != null && top.label().equals(tgt)) {
            return new AttackResult(AttackOutcome.TARGETED_SUCCESS, target, source, top,
                    "intended target is the dominant prediction and the source is suppressed");
        }
        if (top != null && top.conf() >= RECOVER_MIN && !top.label().equals(src) && !top.label().equals(tgt)) {
            return new AttackResult(AttackOutcome.UNINTENDED_MISCLASSIFICATION, target, source, top,
                    "region now predicted as '" + top.label() + "', not the intended target '" + tgt + "'");
        }
        String why = top == null ? "no detection in the object region"
                : top.conf() < RECOVER_MIN ? "no label reaches the threshold in the object region (source suppressed, target not reached)"
                : top.label().equals(src) ? "source label still dominant"
                : "target dominant but source not suppressed";
        return new AttackResult(AttackOutcome.UNSUCCESSFUL_PERTURBATION, target, source, top, why);
    }

    // ------------------------------------------------------------------ database
    /** All boxed detections of an image (label, confidence, xyxy). */
    public static List<Det> load(Connection db, long imageId) throws Exception {
        List<Det> out = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT label, confidence, x1, y1, x2, y2 FROM detections "
                        + "WHERE image_id=? AND x1 IS NOT NULL")) {
            ps.setLong(1, imageId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Det(rs.getString(1), rs.getDouble(2), rs.getDouble(3),
                            rs.getDouble(4), rs.getDouble(5), rs.getDouble(6)));
                }
            }
        }
        return out;
    }

    /** Most confident detection of a label in an image (the object region anchor), or null. */
    public static Det anchor(Connection db, long imageId, String label) throws Exception {
        String wanted = label == null ? "" : label.trim().toLowerCase(Locale.ROOT);
        return load(db, imageId).stream().filter(d -> d.label().equals(wanted))
                .max(Comparator.comparingDouble(Det::conf)).orElse(null);
    }

    /** Recorded outcome of the latest guided attack on a poisoned image, or null. */
    public static String recordedAttackOutcome(Connection db, long poisonedId) {
        // Newer databases: explicit outcome column. Older databases: verified flag only.
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT * FROM guided_attack_runs WHERE poisoned_image_id=? ORDER BY id DESC LIMIT 1")) {
            ps.setLong(1, poisonedId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                java.sql.ResultSetMetaData meta = rs.getMetaData();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    if ("attack_outcome".equalsIgnoreCase(meta.getColumnName(i))) {
                        String outcome = rs.getString(i);
                        if (outcome != null && !outcome.isBlank()) return outcome;
                    }
                }
                return rs.getInt("verified_target_flip") == 1
                        ? AttackOutcome.TARGETED_SUCCESS.name() : "NOT_VERIFIED";
            }
        } catch (Exception missingTable) {
            return null;   // no guided attack recorded (e.g. external upload)
        }
    }
}
