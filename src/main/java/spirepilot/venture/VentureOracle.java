package spirepilot.venture;

import java.util.List;

/**
 * P4 (fusion): an optional RNG-backed oracle. The oracle may look ahead at the exact next rooms
 * (vanilla / known hooks only), but it must declare reliability -- the fusion layer ignores it
 * otherwise. The default is {@link #UNAVAILABLE}: behaviour stays visible-only.
 *
 * <p>The contract is deliberately narrow: the oracle answers "which option, or is there a veto",
 * not "here is the whole run". A shallow exact lookahead is the intended implementation; a full-run
 * claim is not.
 */
public interface VentureOracle {

    VentureOracle UNAVAILABLE = new VentureOracle() {
        @Override
        public boolean reliable() {
            return false;
        }

        @Override
        public Evaluation evaluate(String kind, List<String> options, String state) {
            return Evaluation.unavailable();
        }
    };

    /** True only when the RNG prediction is reproducible (vanilla/known profile, positions match). */
    boolean reliable();

    Evaluation evaluate(String kind, List<String> options, String state);

    final class Evaluation {
        public final boolean available;
        /** Option id/label preferred by the oracle, or null. */
        public final String preferred;
        public final boolean veto;
        public final String reason;
        public final int confidence;
        /** The evidence tier of THIS oracle answer (L1A/L1B/L2). */
        public final VentureAdvisor.Tier tier;

        Evaluation(boolean available, String preferred, boolean veto, String reason, int confidence,
                   VentureAdvisor.Tier tier) {
            this.available = available;
            this.preferred = preferred;
            this.veto = veto;
            this.reason = reason == null ? "" : reason;
            this.confidence = confidence;
            this.tier = tier == null ? VentureAdvisor.Tier.L0 : tier;
        }

        public static Evaluation unavailable() {
            return new Evaluation(false, null, false, "", 0, VentureAdvisor.Tier.L0);
        }

        public static Evaluation prefer(String id, int confidence, String reason) {
            return prefer(id, confidence, reason, VentureAdvisor.Tier.L1A);
        }

        public static Evaluation prefer(String id, int confidence, String reason,
                                        VentureAdvisor.Tier tier) {
            return new Evaluation(true, id, false, reason, confidence, tier);
        }

        public static Evaluation veto(String reason) {
            return new Evaluation(true, null, true, reason, 90, VentureAdvisor.Tier.L1A);
        }
    }
}
