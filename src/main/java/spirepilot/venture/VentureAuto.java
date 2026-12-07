package spirepilot.venture;

/**
 * P3: the auto-admission policy for a card reward. It is deliberately stricter than "the advisor
 * picked something": auto may only take a PREFER that
 *
 * <ul>
 *   <li>the user enabled (the switch is off by default),</li>
 *   <li>comes from a large-sample benchmark (L1B) or a calibrated policy (L2),</li>
 *   <li>was produced with the oracle's information set, not the visible prior,</li>
 *   <li>has a high confidence and is not a skip.</li>
 * </ul>
 *
 * <p>An INDISTINGUISHABLE/WARN/NO_ADVICE answer never auto-executes. This class is the policy seam;
 * the screen-click integration is a later step and must call it, never re-implement the rule.
 */
public final class VentureAuto {

    public static final int MIN_CONFIDENCE = 80;
    /** L1B needs at least this many paired fights; below it the interval is too wide to act on. */
    public static final int MIN_FIGHTS = 12;

    private VentureAuto() {
    }

    /**
     * The full admission rule: the tier/confidence gate above, plus an interval that actually
     * separates. The table stores the paired HP delta and its 95% interval; positive means the
     * candidate loses MORE HP than the control. Auto therefore needs the whole interval below zero
     * -- "even the pessimistic edge of this evidence is cheaper". A card whose win rate merely looks
     * better is left to the player; that is the conservative reading the user asked for.
     */
    public static boolean mayAutoPick(VentureAdvisor.Decision decision, boolean userEnabled,
                                      spirepilot.venture.bench.BenchmarkTable.Entry entry) {
        if (!mayAutoPick(decision, userEnabled) || entry == null) {
            return false;
        }
        if (entry.fights < MIN_FIGHTS) {
            return false;
        }
        return entry.hpDelta + entry.hpCi < 0;
    }

    public static boolean mayAutoPick(VentureAdvisor.Decision decision, boolean userEnabled) {
        if (!userEnabled || decision == null) {
            return false;
        }
        if (decision.verdict != VentureAdvisor.Verdict.PREFER || decision.isSkip()
                || decision.choice == null) {
            return false;
        }
        if (decision.tier != VentureAdvisor.Tier.L1B
                && decision.tier != VentureAdvisor.Tier.L2) {
            return false;
        }
        if (decision.infoSet != VentureAdvisor.InfoSet.VISIBLE_ORACLE) {
            return false;
        }
        return decision.confidence >= MIN_CONFIDENCE;
    }
}
