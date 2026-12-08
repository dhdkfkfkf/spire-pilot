package spirepilot.venture;

import java.util.List;

/**
 * STS Metrics as an optional oracle. It answers only with the community pick rate, and only when
 * every offered card has a sample: a partial answer would be a guess about the uncovered card.
 *
 * <p>Tier is deliberately {@link VentureAdvisor.Tier#L0}: external popularity is a tie-breaker,
 * not our own measured evidence, so it can never satisfy the auto-pick gate.
 */
public final class MetricsOracle implements VentureOracle {

    /** Test seam: a gate can supply deterministic rates without the external mod. */
    public interface Lookup {
        MetricsBridge.Stat stat(String cardId, boolean upgraded);

        boolean available();
    }

    /** Margin between the best and the runner-up, in percentage points. */
    static final double MIN_MARGIN_PCT = 3.0;

    private static final MetricsOracle SHARED = new MetricsOracle(new Lookup() {
        @Override
        public MetricsBridge.Stat stat(String cardId, boolean upgraded) {
            return MetricsBridge.stat(cardId, upgraded);
        }

        @Override
        public boolean available() {
            return MetricsBridge.available();
        }
    });

    public static MetricsOracle shared() {
        return SHARED;
    }

    private final Lookup lookup;

    public MetricsOracle(Lookup lookup) {
        this.lookup = lookup;
    }

    @Override
    public boolean reliable() {
        return lookup != null && lookup.available();
    }

    @Override
    public Evaluation evaluate(String kind, List<String> options, String state) {
        if (!"card_reward".equals(kind) || options == null || options.size() < 2
                || !reliable()) {
            return Evaluation.unavailable();
        }
        String best = null;
        String second = null;
        double bestRate = Double.NEGATIVE_INFINITY;
        double secondRate = Double.NEGATIVE_INFINITY;
        long samples = 0;
        int covered = 0;
        for (String id : options) {
            MetricsBridge.Stat stat = lookup.stat(id, false);
            if (stat == null) {
                stat = lookup.stat(id, true);
            }
            if (stat == null) {
                // 2.0.4 (player report, 字修): one card without a community sample used to hide
                // the whole player line. Compare the cards that DO have data and say so.
                continue;
            }
            ++covered;
            if (stat.pickRatePct > bestRate) {
                second = best;
                secondRate = bestRate;
                best = id;
                bestRate = stat.pickRatePct;
                samples = stat.samples;
            } else if (stat.pickRatePct > secondRate) {
                second = id;
                secondRate = stat.pickRatePct;
            }
        }
        if (best == null || second == null || covered < 2
                || bestRate - secondRate < MIN_MARGIN_PCT) {
            return Evaluation.unavailable();
        }
        // A 3-point gap is "can break a tie" (60); a 10+ point gap is a strong community consensus
        // and may override the heuristic (85). The tier stays L0: auto-pick does not use it.
        int confidence = (int) Math.max(55, Math.min(85,
                50 + (bestRate - secondRate) * 1.2));
        String partial = covered < options.size() ? "；部分牌无数据，只比较有数据的" : "";
        return Evaluation.prefer(best, confidence,
                "拿 " + cardLabel(best) + "（玩家选取率 " + fmt(bestRate) + "%，"
                        + compact(samples) + " 次选牌" + partial + "）",
                VentureAdvisor.Tier.L0);
    }

    private static String cardLabel(String id) {
        try {
            com.megacrit.cardcrawl.cards.AbstractCard c =
                    com.megacrit.cardcrawl.helpers.CardLibrary.getCard(id);
            return c == null || c.name == null ? id : c.name;
        } catch (Throwable ignored) {
            return id;
        }
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static String compact(long n) {
        if (n >= 10000) {
            return String.format(java.util.Locale.ROOT, "%.1f 万", n / 10000.0);
        }
        return String.valueOf(n);
    }
}
