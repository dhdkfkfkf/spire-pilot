package spirepilot.venture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 2.0.28: unified decision result contract (first used by the Ironclad card-reward pilot).
 *
 * <p>It carries every candidate's evaluation and separately records the verdict, evidence tier,
 * confidence, explanation and unknowns. Existing VentureAdvisor decision classes remain compatible
 * adapters; no existing public signature is replaced.
 */
public final class DecisionResult {
    public final String scene;
    public final VentureAdvisor.Verdict verdict;
    public final VentureAdvisor.Tier tier;
    public final VentureAdvisor.InfoSet infoSet;
    public final int confidence;
    public final String recommendedId;
    public final Object recommendedPayload;
    public final boolean skip;
    public final String reason;
    public final String basis;
    public final String unknowns;
    public final List<CandidateEvaluation> evaluations;

    public DecisionResult(String scene, VentureAdvisor.Verdict verdict,
                          VentureAdvisor.Tier tier, int confidence, String recommendedId,
                          Object recommendedPayload, boolean skip, String reason,
                          String basis, String unknowns, List<CandidateEvaluation> evaluations) {
        this(scene, verdict, tier, VentureAdvisor.InfoSet.VISIBLE, confidence, recommendedId,
                recommendedPayload, skip, reason, basis, unknowns, evaluations);
    }

    public DecisionResult(String scene, VentureAdvisor.Verdict verdict,
                          VentureAdvisor.Tier tier, VentureAdvisor.InfoSet infoSet,
                          int confidence, String recommendedId, Object recommendedPayload,
                          boolean skip, String reason, String basis, String unknowns,
                          List<CandidateEvaluation> evaluations) {
        this.scene = scene == null ? "" : scene;
        this.verdict = verdict == null ? VentureAdvisor.Verdict.NO_ADVICE : verdict;
        this.tier = tier == null ? VentureAdvisor.Tier.L0 : tier;
        this.infoSet = infoSet == null ? VentureAdvisor.InfoSet.VISIBLE : infoSet;
        this.confidence = confidence;
        this.recommendedId = recommendedId;
        this.recommendedPayload = recommendedPayload;
        this.skip = skip;
        this.reason = reason == null ? "" : reason;
        this.basis = basis == null ? "" : basis;
        this.unknowns = unknowns == null ? "" : unknowns;
        this.evaluations = evaluations == null ? Collections.<CandidateEvaluation>emptyList()
                : Collections.unmodifiableList(new ArrayList<CandidateEvaluation>(evaluations));
    }

    public CandidateEvaluation evaluationFor(String optionId) {
        if (optionId == null) {
            return null;
        }
        for (int i = 0; i < evaluations.size(); i++) {
            CandidateEvaluation e = evaluations.get(i);
            if (e != null && optionId.equals(e.optionId)) {
                return e;
            }
        }
        return null;
    }
}
