package spirepilot.venture;

import java.util.List;

/**
 * Table evidence first, community statistics second. The table answers when it covers every option;
 * otherwise the metrics oracle gets a chance. Their tiers stay distinct (L1B/L1A vs L0), so fusion
 * and the auto gate can tell "our measurement" from "other players' popularity".
 */
public final class CompositeOracle implements VentureOracle {

    private final VentureOracle primary;
    private final VentureOracle fallback;

    public CompositeOracle(VentureOracle primary, VentureOracle fallback) {
        this.primary = primary == null ? UNAVAILABLE : primary;
        this.fallback = fallback == null ? UNAVAILABLE : fallback;
    }

    @Override
    public boolean reliable() {
        return primary.reliable() || fallback.reliable();
    }

    @Override
    public Evaluation evaluate(String kind, List<String> options, String state) {
        Evaluation first = primary.evaluate(kind, options, state);
        if (first != null && first.available) {
            // Even when our own table decides, keep the player-pick signal visible instead of
            // discarding it: the user asked for both to be used, not just the tie-break path.
            Evaluation extra = fallback.evaluate(kind, options, state);
            if (extra != null && extra.available) {
                return Evaluation.prefer(first.preferred,
                        Math.max(first.confidence, extra.confidence),
                        first.reason + "\n● 玩家：" + extra.reason, first.tier);
            }
            return first;
        }
        Evaluation second = fallback.evaluate(kind, options, state);
        if (second != null && second.available) {
            if (second.reason != null && !second.reason.contains("玩家")) {
                return Evaluation.prefer(second.preferred, second.confidence,
                        "玩家数据：" + second.reason, second.tier);
            }
            return second;
        }
        return Evaluation.unavailable();
    }
}
