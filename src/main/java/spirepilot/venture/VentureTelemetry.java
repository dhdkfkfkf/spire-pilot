package spirepilot.venture;

import spirepilot.util.Log;

/**
 * P0 (advice audit): one structured line per advice, so the advice can be calibrated later.
 *
 * <p>The line carries the inputs and the verdict, not just the pick. It is written to the normal
 * solver log for now; a separate JSONL file is a later step, but the fields are already the ones
 * the calibration report needs.
 *
 * <p>Selection bias: this record is NOT "advice was right". It is the input/output of one decision.
 * Correctness is measured later by counterfactual simulation (A3) and by comparing the prediction
 * with the next fight, not by whether the player followed the advice.
 */
public final class VentureTelemetry {

    private VentureTelemetry() {
    }

    public static void record(String kind, String options, String verdict, String tier,
                              String infoSet, String choice, int confidence, String basis,
                              String unknowns, String state) {
        Log.info("venture|kind=" + clean(kind)
                + "|options=" + clean(options)
                + "|verdict=" + clean(verdict)
                + "|tier=" + clean(tier)
                + "|info=" + clean(infoSet)
                + "|choice=" + clean(choice)
                + "|conf=" + confidence
                + "|basis=" + clean(basis)
                + "|unknowns=" + clean(unknowns)
                + "|state=" + clean(state));
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('|', '/').replace('\n', ' ');
    }
}
