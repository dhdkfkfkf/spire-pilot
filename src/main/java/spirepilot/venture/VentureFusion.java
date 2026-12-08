package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;

import java.util.List;

/**
 * P4 (fusion): the visible advice is the backbone; a reliable oracle may break a tie, confirm a
 * pick, or veto a catastrophic one. It never rewrites a large-margin visible decision without a
 * warning, and an unreliable oracle is ignored entirely.
 *
 * <p>Every fused decision records its {@link VentureAdvisor.InfoSet}, so calibration and telemetry
 * can keep "visible" and "visible+oracle" in separate buckets. Silent mixing is the failure mode
 * this class exists to prevent.
 */
public final class VentureFusion {

    /** A visible confidence at or above this is a "large margin" the oracle cannot silently flip. */
    static final int LARGE_MARGIN = 80;

    private VentureFusion() {
    }

    public static VentureAdvisor.Decision fuseCard(VentureAdvisor.Decision visible,
                                                   List<AbstractCard> options,
                                                   VentureOracle oracle,
                                                   String state) {
        if (visible == null || oracle == null || !oracle.reliable()) {
            return visible;
        }
        VentureOracle.Evaluation evaluation;
        try {
            evaluation = oracle.evaluate("card_reward", ids(options), state);
        } catch (Throwable t) {
            return visible;
        }
        if (evaluation == null || !evaluation.available) {
            return visible;
        }
        if (evaluation.veto) {
            return card(visible, visible.choice, VentureAdvisor.Verdict.WARN,
                    "预读提示风险：" + evaluation.reason, visible.confidence,
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        if (evaluation.preferred == null) {
            return visible;
        }
        // CompositeOracle appends the player-pick signal to the table reason. Split it back out so
        // the band can show 实测 / 玩家 / 经验 as three separate bullets (2.0.3).
        String benchReason = evaluation.reason == null ? "" : evaluation.reason;
        String playerLine = "";
        int playerAt = benchReason.indexOf("\n● 玩家：");
        if (playerAt >= 0) {
            playerLine = benchReason.substring(playerAt + 1);
            benchReason = benchReason.substring(0, playerAt);
        }
        String playerSuffix = playerLine.isEmpty() ? "" : "\n● " + playerLine;
        // A. Evidence-first (2.0.1): when OUR table is L1B/L2, it outranks the rarity/raw-number
        // heuristic instead of merely breaking ties. A visible WARN is still respected -- that is a
        // safety flag, not a preference -- but a confident heuristic pick no longer overrides
        // measured evidence.
        boolean strong = evaluation.tier == VentureAdvisor.Tier.L1B
                || evaluation.tier == VentureAdvisor.Tier.L2;
        if (strong && visible.verdict != VentureAdvisor.Verdict.WARN) {
            AbstractCard picked = find(options, evaluation.preferred);
            if (picked != null) {
                // The fused card name must lead the reason: the old text said "拿 实测更优：..."
                // without ever naming the card (user screenshot).
                String why = "\n● 实测：拿 " + picked.name + (picked.upgraded ? "+" : "")
                        + "（" + benchReason + "）";
                if (!playerLine.isEmpty()) {
                    why += "\n● " + playerLine;
                }
                if (visible.choice != null) {
                    boolean same = picked.cardID.equals(visible.choice.cardID);
                    why += "\n● 经验：" + (same ? "也拿 " : "拿 ") + visible.choice.name
                            + (visible.choice.upgraded ? "+" : "") + "（" + visible.reason + "）";
                } else if (visible.reason != null && !visible.reason.isEmpty()) {
                    why += "\n● 经验：" + visible.reason;
                }
                return card(visible, picked, VentureAdvisor.Verdict.PREFER, why,
                        Math.max(visible.confidence, evaluation.confidence),
                        VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
            }
        }
        // A2 (2.0.1, user screenshot: Offering 79.9% vs Impervious 52.2%, advice picked the rare
        // block card on raw numbers). A large, well-sampled community margin is a stronger prior
        // than "rare skill + 30 block": it may override the heuristic, but it is still L0, so it
        // cannot feed auto-pick. A visible WARN is respected.
        boolean external = evaluation.tier == VentureAdvisor.Tier.L0
                && evaluation.reason != null
                && evaluation.reason.contains("玩家选取率")
                && evaluation.confidence >= 60;
        String benchWord = evaluation.tier == VentureAdvisor.Tier.L1A
                ? "实测（小样本）" : "实测";
        if (external && visible.verdict != VentureAdvisor.Verdict.WARN) {
            AbstractCard picked = find(options, evaluation.preferred);
            if (picked != null) {
                String why = "\n● 玩家：拿 " + picked.name + (picked.upgraded ? "+" : "")
                        + "（玩家数据更推荐：" + evaluation.reason + "）";
                if (visible.choice != null) {
                    // 2.0.3 (player report): the experience line vanished whenever the player-data
                    // pick happened to agree with the heuristic. Keep it visible and say "也拿".
                    boolean same = picked.cardID.equals(visible.choice.cardID);
                    why += "\n● 经验：" + (same ? "也拿 " : "拿 ") + visible.choice.name
                            + (visible.choice.upgraded ? "+" : "") + "（" + visible.reason + "）";
                } else if (visible.reason != null && !visible.reason.isEmpty()) {
                    why += "\n● 经验：" + visible.reason;
                }
                return card(visible, picked, VentureAdvisor.Verdict.PREFER, why,
                        Math.max(visible.confidence, evaluation.confidence),
                        VentureAdvisor.InfoSet.VISIBLE_ORACLE, VentureAdvisor.Tier.L0);
            }
        }
        if (visible.verdict == VentureAdvisor.Verdict.INDISTINGUISHABLE) {
            AbstractCard picked = find(options, evaluation.preferred);
            if (picked == null) {
                return visible;
            }
            return card(visible, picked, VentureAdvisor.Verdict.PREFER,
                    "\n● " + benchWord + "：拿 " + picked.name
                            + (picked.upgraded ? "+" : "")
                            + "（" + benchReason + "）" + playerSuffix
                            + "\n● 经验：无法区分（" + visible.reason + "）",
                    Math.max(visible.confidence, evaluation.confidence),
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        if (visible.choice != null && evaluation.preferred.equals(visible.choice.cardID)) {
            return card(visible, visible.choice, visible.verdict,
                    "\n● " + benchWord + "：拿 " + visible.choice.name
                            + (visible.choice.upgraded ? "+" : "")
                            + "（" + benchReason + "）" + playerSuffix
                            + "\n● 经验：也拿 " + visible.choice.name
                            + (visible.choice.upgraded ? "+" : "")
                            + "（" + visible.reason + "）",
                    Math.max(visible.confidence, evaluation.confidence),
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE,
                    maxTier(visible.tier, evaluation.tier));
        }
        // Disagreement: a large visible margin becomes a warning, a small one loses the pick.
        if (visible.confidence >= LARGE_MARGIN) {
            return card(visible, visible.choice, VentureAdvisor.Verdict.WARN,
                    "可见建议与" + benchWord + "不一致：" + benchReason + playerSuffix,
                    visible.confidence,
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        return card(visible, null, VentureAdvisor.Verdict.INDISTINGUISHABLE,
                "可见与" + benchWord + "不一致：" + benchReason + playerSuffix,
                Math.max(visible.confidence, 50),
                VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
    }

    public static VentureAdvisor.MapDecision fuseMap(VentureAdvisor.MapDecision visible,
                                                      List<VentureAdvisor.MapChoice> options,
                                                      VentureOracle oracle,
                                                      String state) {
        if (visible == null || oracle == null || !oracle.reliable()) {
            return visible;
        }
        java.util.ArrayList<String> labels = new java.util.ArrayList<String>();
        if (options != null) {
            for (VentureAdvisor.MapChoice c : options) {
                if (c != null) {
                    labels.add(c.label());
                }
            }
        }
        VentureOracle.Evaluation evaluation;
        try {
            evaluation = oracle.evaluate("map", labels, state);
        } catch (Throwable t) {
            return visible;
        }
        if (evaluation == null || !evaluation.available) {
            return visible;
        }
        if (evaluation.veto) {
            return map(visible, visible.choice, VentureAdvisor.Verdict.WARN,
                    "预读提示风险：" + evaluation.reason, visible.confidence,
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        if (evaluation.preferred == null) {
            return visible;
        }
        if (visible.verdict == VentureAdvisor.Verdict.INDISTINGUISHABLE) {
            VentureAdvisor.MapChoice picked = findMap(options, evaluation.preferred);
            if (picked == null) {
                return visible;
            }
            return map(visible, picked, VentureAdvisor.Verdict.PREFER,
                    visible.reason + "；预读补充：" + evaluation.reason,
                    Math.max(visible.confidence, evaluation.confidence),
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        if (visible.choice != null && evaluation.preferred.equals(visible.choice.label())) {
            return map(visible, visible.choice, visible.verdict,
                    visible.reason + "；预读确认：" + evaluation.reason,
                    Math.max(visible.confidence, evaluation.confidence),
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE,
                    maxTier(visible.tier, evaluation.tier));
        }
        if (visible.confidence >= LARGE_MARGIN) {
            return map(visible, visible.choice, VentureAdvisor.Verdict.WARN,
                    "可见建议与预读不一致：" + evaluation.reason, visible.confidence,
                    VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
        }
        return map(visible, null, VentureAdvisor.Verdict.INDISTINGUISHABLE,
                "可见与预读不一致：" + evaluation.reason, Math.max(visible.confidence, 50),
                VentureAdvisor.InfoSet.VISIBLE_ORACLE, evaluation.tier);
    }

    private static VentureAdvisor.Decision card(VentureAdvisor.Decision base, AbstractCard choice,
                                                VentureAdvisor.Verdict verdict, String reason,
                                                int confidence, VentureAdvisor.InfoSet infoSet,
                                                VentureAdvisor.Tier tier) {
        return new VentureAdvisor.Decision(choice, reason, confidence, verdict,
                tier == null ? base.tier : tier,
                base.basis, base.unknowns + "；预读：已知下一层内容", infoSet);
    }

    private static VentureAdvisor.MapDecision map(VentureAdvisor.MapDecision base,
                                                  VentureAdvisor.MapChoice choice,
                                                  VentureAdvisor.Verdict verdict, String reason,
                                                  int confidence, VentureAdvisor.InfoSet infoSet,
                                                  VentureAdvisor.Tier tier) {
        return new VentureAdvisor.MapDecision(choice, reason, confidence, verdict,
                tier == null ? base.tier : tier,
                base.basis, base.unknowns + "；预读：已知下一层内容", infoSet);
    }

    private static VentureAdvisor.Tier maxTier(VentureAdvisor.Tier a, VentureAdvisor.Tier b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    private static AbstractCard find(List<AbstractCard> options, String cardId) {
        if (options == null || cardId == null) {
            return null;
        }
        for (AbstractCard c : options) {
            if (c != null && cardId.equals(c.cardID)) {
                return c;
            }
        }
        return null;
    }

    private static VentureAdvisor.MapChoice findMap(List<VentureAdvisor.MapChoice> options,
                                                    String label) {
        if (options == null || label == null) {
            return null;
        }
        for (VentureAdvisor.MapChoice c : options) {
            if (c != null && label.equals(c.label())) {
                return c;
            }
        }
        return null;
    }

    private static java.util.List<String> ids(List<AbstractCard> options) {
        java.util.ArrayList<String> ids = new java.util.ArrayList<String>();
        if (options != null) {
            for (AbstractCard c : options) {
                if (c != null) {
                    ids.add(c.cardID);
                }
            }
        }
        return ids;
    }
}
