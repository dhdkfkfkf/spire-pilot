package spirepilot.venture;

/**
 * 2.0.28: structured evaluation of ONE legal option in a venture decision.
 *
 * <p>Kept intentionally generic so shop/campfire/map evaluators can use the same shape later.
 * For card rewards the payload is the card; the legacy {@link VentureAdvisor.Decision} is an
 * adapter over this structure.
 */
public final class CandidateEvaluation {
    public final String optionId;
    public final String label;
    public final String kind;
    public final Object payload;
    /** Null when the card has no prior; never fabricated as 0 in that case. */
    public final Double priorScore;
    /** Value from the existing legacy heuristic before prior/deck-fit are added. */
    public final double baseScore;
    public final double deckFit;
    public final double finalScore;
    public final VentureAdvisor.Tier tier;
    public final boolean missingPrior;
    public final String evidence;
    public final String notes;
    public final String unknowns;

    CandidateEvaluation(String optionId, String label, String kind, Object payload,
                        Double priorScore, double baseScore, double deckFit, double finalScore,
                        VentureAdvisor.Tier tier, boolean missingPrior, String evidence,
                        String notes, String unknowns) {
        this.optionId = optionId == null ? "" : optionId;
        this.label = label == null ? "" : label;
        this.kind = kind == null ? "" : kind;
        this.payload = payload;
        this.priorScore = priorScore;
        this.baseScore = baseScore;
        this.deckFit = deckFit;
        this.finalScore = finalScore;
        this.tier = tier == null ? VentureAdvisor.Tier.L0 : tier;
        this.missingPrior = missingPrior;
        this.evidence = evidence == null ? "" : evidence;
        this.notes = notes == null ? "" : notes;
        this.unknowns = unknowns == null ? "" : unknowns;
    }
}
