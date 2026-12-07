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
    /** A comparative pick needs a positive preference score and this much room over the runner-up. */
    public static final double MIN_SCORE = 5.0;
    public static final double MIN_MARGIN = 5.0;

    private VentureAuto() {
    }

    /** Single-option overload: no runner-up, so only the HP-separation branch can admit it. */
    public static boolean mayAutoPick(VentureAdvisor.Decision decision, boolean userEnabled,
                                      spirepilot.venture.bench.BenchmarkTable.Entry entry) {
        return mayAutoPick(decision, userEnabled, entry, Double.NEGATIVE_INFINITY);
    }

    /**
     * The full admission rule. Either of two evidence shapes is enough:
     *
     * <ul>
     *   <li><b>HP interval separates</b>: the paired HP delta's whole 95% interval is below zero
     *       ("even the pessimistic edge is cheaper").</li>
     *   <li><b>Comparative margin</b>: the table's preference score is positive and beats the
     *       runner-up by {@link #MIN_MARGIN}. This is the normal card-reward question -- pick one of
     *       three -- and it is what makes the switch useful; requiring every card to be HP-cheaper
     *       than a control deck admitted only 10 of 72 act-1 cards.</li>
     * </ul>
     *
     * Both branches still need L1B/L2, a covered act/ascension, the oracle's information set and
     * the user's switch. A card that merely looks acceptable is left to the player.
     */
    public static boolean mayAutoPick(VentureAdvisor.Decision decision, boolean userEnabled,
                                      spirepilot.venture.bench.BenchmarkTable.Entry entry,
                                      double runnerUpScore) {
        if (!mayAutoPick(decision, userEnabled) || entry == null) {
            return false;
        }
        if (entry.fights < MIN_FIGHTS) {
            return false;
        }
        if (entry.hpDelta + entry.hpCi < 0) {
            return true;
        }
        double score = entry.preferenceScore();
        return score >= MIN_SCORE && score - runnerUpScore >= MIN_MARGIN;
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
