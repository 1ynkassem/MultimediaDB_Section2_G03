import java.util.List;

/**
 * Regression tests for the shared region rule (recovery + attack outcome) on
 * multi-object photographs. Pure logic: no model, database or images needed.
 *   java -cp <classes>:<test-classes> MDIPRegionEvidenceTest
 */
public class MDIPRegionEvidenceTest {
    private static int passed = 0;

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
        passed++;
        System.out.println("PASS: " + msg);
    }

    static MDIPRegionEvidence.Det d(String label, double conf, double x1, double y1, double x2, double y2) {
        return new MDIPRegionEvidence.Det(label, conf, x1, y1, x2, y2);
    }

    public static void main(String[] args) {
        // Clean dog at 95% occupies (100,100)-(300,300). A car sits far away.
        MDIPRegionEvidence.Det dogRegion = d("dog", 0.95, 100, 100, 300, 300);
        MDIPRegionEvidence.Det car = d("car", 0.97, 400, 50, 620, 200);

        // ---- recovery: the brief's example (dog 35% + horse 85% on the same object)
        var horseWins = MDIPRegionEvidence.recovery(List.of(
                d("dog", 0.35, 105, 102, 298, 296),
                d("horse", 0.85, 98, 99, 302, 305), car), dogRegion, "dog", "cat");
        check(horseWins.status() != MDIPRegionEvidence.Recovery.RECOVERED,
                "dog 35% + horse 85% in the same region is NOT a recovery");
        check(horseWins.status() == MDIPRegionEvidence.Recovery.MIXED
                        && horseWins.dominantLabel().equals("horse"),
                "...it is MIXED with horse reported as the dominant label");

        var clean = MDIPRegionEvidence.recovery(List.of(
                d("dog", 0.81, 102, 101, 299, 298), d("cat", 0.10, 110, 110, 290, 290), car),
                dogRegion, "dog", "cat");
        check(clean.status() == MDIPRegionEvidence.Recovery.RECOVERED,
                "dog dominant + cat suppressed = RECOVERED even with a stronger car elsewhere");

        var targetStays = MDIPRegionEvidence.recovery(List.of(
                d("dog", 0.60, 100, 100, 300, 300), d("cat", 0.40, 100, 100, 300, 300)),
                dogRegion, "dog", "cat");
        check(targetStays.status() == MDIPRegionEvidence.Recovery.MIXED,
                "target label still >= threshold in region = MIXED");

        var gone = MDIPRegionEvidence.recovery(List.of(d("cat", 0.70, 100, 100, 300, 300), car),
                dogRegion, "dog", "cat");
        check(gone.status() == MDIPRegionEvidence.Recovery.NOT_RECOVERED, "dog absent = NOT_RECOVERED");

        var offRegion = MDIPRegionEvidence.recovery(List.of(d("dog", 0.90, 400, 400, 600, 600)),
                dogRegion, "dog", "cat");
        check(offRegion.status() == MDIPRegionEvidence.Recovery.NOT_RECOVERED,
                "a dog detected in a different place does not count (IoU association)");

        // Live case found during v4 testing: a bicycle BEHIND the dog overlaps the region
        // (IoU ~0.42) with higher confidence. It is a neighbour, not the same object.
        MDIPRegionEvidence.Det horseRegion = d("horse", 0.27, 105, 203, 313, 529);
        var neighbour = MDIPRegionEvidence.recovery(List.of(
                d("bicycle", 0.70, 170, 140, 420, 470),
                d("dog", 0.59, 109, 262, 257, 530)), horseRegion, "dog", "horse");
        check(MDIPRegionEvidence.iou(d("bicycle", 0.70, 170, 140, 420, 470), horseRegion) < 0.5
                        && MDIPRegionEvidence.iou(d("bicycle", 0.70, 170, 140, 420, 470), horseRegion) >= 0.3,
                "fixture: bicycle overlaps the region (0.30 <= IoU < 0.50)");
        check(neighbour.status() == MDIPRegionEvidence.Recovery.RECOVERED && neighbour.dominantLabel().equals("dog"),
                "an overlapping neighbour object (bicycle) does not override a recovered dog");

        // ---- attack outcome
        var success = MDIPRegionEvidence.attack(List.of(d("cat", 0.80, 100, 100, 300, 300), car),
                dogRegion, "dog", "cat");
        check(success.outcome() == MDIPRegionEvidence.AttackOutcome.TARGETED_SUCCESS && success.verified(),
                "cat dominant, dog suppressed = TARGETED_SUCCESS");

        var unintended = MDIPRegionEvidence.attack(List.of(
                d("horse", 0.85, 100, 100, 300, 300), d("cat", 0.30, 100, 100, 300, 300)),
                dogRegion, "dog", "cat");
        check(unintended.outcome() == MDIPRegionEvidence.AttackOutcome.UNINTENDED_MISCLASSIFICATION
                        && !unintended.verified(),
                "attack aimed at cat that produces horse (cat 30% present) is NOT a success");

        var nothing = MDIPRegionEvidence.attack(List.of(d("dog", 0.88, 100, 100, 300, 300), car),
                dogRegion, "dog", "cat");
        check(nothing.outcome() == MDIPRegionEvidence.AttackOutcome.UNSUCCESSFUL_PERTURBATION,
                "dog still dominant = UNSUCCESSFUL_PERTURBATION");

        var partial = MDIPRegionEvidence.attack(List.of(
                d("cat", 0.55, 100, 100, 300, 300), d("dog", 0.40, 100, 100, 300, 300)),
                dogRegion, "dog", "cat");
        check(!partial.verified(), "cat dominant but dog not suppressed is not verified");

        var carOnly = MDIPRegionEvidence.attack(List.of(car), dogRegion, "dog", "cat");
        check(carOnly.outcome() == MDIPRegionEvidence.AttackOutcome.UNSUCCESSFUL_PERTURBATION
                        && carOnly.dominantLabel().equals("none"),
                "an unrelated object elsewhere never becomes the 'actual' label");

        System.out.println(passed + " checks passed");
    }
}
