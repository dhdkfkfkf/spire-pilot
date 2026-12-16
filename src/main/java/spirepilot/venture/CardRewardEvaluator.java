package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;

import java.util.ArrayList;
import java.util.List;

/**
 * 2.0.28 Ironclad pilot: card reward evaluation with three separate pieces:
 *
 * <ul>
 *   <li>existing heuristic + optional Metrics prior (moderately unchanged baseline),</li>
 *   <li>card-prior resource (human/image prior, only a prior, never the final score),</li>
 *   <li>{@link DeckAnalyzer} dynamic fit for the current deck.</li>
 * </ul>
 *
 * <p>Benchmark evidence is still fused afterwards by {@link VentureFusion}; the prior resource
 * never writes to or replaces the benchmark table or Metrics data.
 */
public final class CardRewardEvaluator {

    public static final double PRIOR_WEIGHT = 0.9;
    public static final String SCENE = "card_reward";
    public static final String BASIS =
            "经验判断：稀有度/类型/数值/费用/牌组；图片先验仅作先验；由 DeckAnalyzer 按当前牌组修正；"
                    + "装了 STS Metrics 时含玩家选取率";
    public static final String UNKNOWNS =
            "未评估：抽牌稳定性、遗物联动、Mod 卡效果";

    private CardRewardEvaluator() {
    }

    public static DecisionResult evaluate(List<AbstractCard> options, List<AbstractCard> deckCards,
                                          int act) {
        return evaluate(options, deckCards, act,
                CardPriorTable.forPlayer(AbstractDungeon.player));
    }

    public static DecisionResult evaluate(List<AbstractCard> options, List<AbstractCard> deckCards,
                                          int act, CardPriorTable priors) {
        if (options == null || options.isEmpty()) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.NO_ADVICE,
                    VentureAdvisor.Tier.L0, 0, null, null, false, "没有可选卡牌",
                    BASIS, UNKNOWNS, new ArrayList<CandidateEvaluation>());
        }
        DeckProfile profile = DeckAnalyzer.analyze(deckCards);
        double dilution = DeckAnalyzer.dilutionCost(profile);
        DeckSummary summary = profile.summary;
        List<CandidateEvaluation> evaluations = new ArrayList<CandidateEvaluation>();
        CandidateEvaluation best = null;
        CandidateEvaluation second = null;
        List<AbstractCard> candidates = new ArrayList<AbstractCard>();
        for (int i = 0; i < options.size(); i++) {
            AbstractCard c = options.get(i);
            if (c == null) {
                continue;
            }
            candidates.add(c);
            double base = VentureAdvisor.scoreOf(c, summary, act);
            CardPrior prior = priors == null ? null : priors.priorFor(c.cardID);
            double priorContribution = prior == null ? 0.0 : prior.priorScore * PRIOR_WEIGHT;
            double fit = DeckAnalyzer.fitAdjust(c, profile, act);
            double finalScore = base + priorContribution + fit - dilution;
            String fitText = DeckAnalyzer.fitNotes(c, profile, act);
            StringBuilder notes = new StringBuilder();
            notes.append("基础 ").append(fmt(base));
            if (prior == null) {
                notes.append("；无先验");
            } else {
                notes.append("；先验 ").append(fmt(prior.priorScore))
                        .append("×").append(fmt(PRIOR_WEIGHT))
                        .append("（").append(prior.tier).append("）");
            }
            notes.append("；牌组修正 ").append(signed(fit));
            if (!fitText.isEmpty()) {
                notes.append("（").append(fitText).append("）");
            }
            if (dilution > 0.0) {
                notes.append("；牌组稀释 ").append(signed(-dilution));
            }
            String unknown = UNKNOWNS;
            if (prior == null) {
                unknown = unknown + "；无卡片先验：" + c.cardID;
            }
            CandidateEvaluation ev = new CandidateEvaluation(c.cardID,
                    c.name + (c.upgraded ? "+" : ""), "CARD", c,
                    prior == null ? null : Double.valueOf(prior.priorScore),
                    base, fit, finalScore, VentureAdvisor.Tier.L0, prior == null,
                    prior == null ? "heuristic,deck" : "prior,deck,heuristic",
                    notes.toString(), unknown);
            evaluations.add(ev);
            if (best == null || ev.finalScore > best.finalScore) {
                second = best;
                best = ev;
            } else if (second == null || ev.finalScore > second.finalScore) {
                second = ev;
            }
        }
        if (best == null) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.NO_ADVICE,
                    VentureAdvisor.Tier.L0, 0, null, null, false, "没有可选卡牌",
                    BASIS, UNKNOWNS, evaluations);
        }
        CandidateEvaluation skipCandidate = new CandidateEvaluation("skip", "跳过", "SKIP",
                null, null, 0.0, 0.0, 0.0, VentureAdvisor.Tier.L0, false,
                "baseline", "不增加卡牌，避免稀释牌组", "");
        evaluations.add(skipCandidate);
        if (best.finalScore < 0) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.PREFER,
                    VentureAdvisor.Tier.L0, 70, "skip", null, true,
                    "没有值得拿的牌（最佳 " + best.label + "：" + best.notes + "）",
                    BASIS, UNKNOWNS, evaluations);
        }
        double gap = second == null ? best.finalScore
                : Math.max(0.0, best.finalScore - second.finalScore);
        if (second != null && gap < VentureAdvisor.CARD_TIE_GAP) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.INDISTINGUISHABLE,
                    VentureAdvisor.Tier.L0, 50, null, null, false,
                    best.label + " 与 " + second.label + " 差异不显著",
                    BASIS, UNKNOWNS, evaluations);
        }
        int confidence = (int) Math.max(50, Math.min(95, 55 + gap * 8.0));
        if (best.missingPrior) {
            // A missing prior is not automatically a bad card, but it is less understood.
            confidence = Math.max(40, confidence - 10);
        }
        String reason = best.label + "（" + VentureAdvisor.rarityLabel(
                ((AbstractCard) best.payload).rarity)
                + VentureAdvisor.typeLabel(((AbstractCard) best.payload).type)
                + "；" + best.notes + "；相对跳过 " + signed(best.finalScore) + "）";
        return new DecisionResult(SCENE, VentureAdvisor.Verdict.PREFER,
                VentureAdvisor.Tier.L0, confidence, best.optionId, best.payload, false,
                reason, BASIS, unknownSummary(evaluations), evaluations);
    }

    /** Compatibility adapter: turn the structured result into the existing public Decision. */
    public static VentureAdvisor.Decision toDecision(DecisionResult result) {
        if (result == null) {
            return null;
        }
        AbstractCard choice = result.recommendedPayload instanceof AbstractCard
                ? (AbstractCard) result.recommendedPayload : null;
        return new VentureAdvisor.Decision(choice, result.reason, result.confidence,
                result.verdict, result.tier, result.basis, result.unknowns);
    }

    private static String unknownSummary(List<CandidateEvaluation> evaluations) {
        StringBuilder sb = new StringBuilder(UNKNOWNS);
        for (int i = 0; i < evaluations.size(); i++) {
            CandidateEvaluation e = evaluations.get(i);
            if (e != null && e.missingPrior && e.optionId != null && !e.optionId.isEmpty()) {
                sb.append("；无卡片先验：").append(e.optionId);
            }
        }
        return sb.toString();
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String signed(double v) {
        return String.format(java.util.Locale.ROOT, "%+.2f", v);
    }
}
