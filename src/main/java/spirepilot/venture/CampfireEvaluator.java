package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 2.0.28 Phase 3: campfire evaluation with complete candidates.
 *
 * <p>Card upgrade values come exclusively from the game's own copy/upgrade behavior:
 * {@code card.makeCopy()} followed by {@code upgraded.upgrade()}. No parallel per-card upgrade
 * table is maintained. Mod/custom cards remain visible candidates but are marked unknown instead of
 * being guessed. Rest/purge/lift values come from visible state and the current deck profile; unknown
 * options (Dig, Recall, custom buttons, complex upgrades) are never given fabricated numeric scores.
 */
public final class CampfireEvaluator {

    public static final String SCENE = "campfire";
    public static final double TIE_GAP = 0.25;
    public static final double LIFT_HEURISTIC = 0.8;
    public static final String BASIS =
            "经验判断：升级目标来自游戏内 makeCopy()+upgrade() 的实际变化；休息/删牌按当前生命与牌组评估；"
                    + "未知选项不参与数值竞争";
    public static final String UNKNOWNS =
            "未评估：Mod/复杂卡牌升级效果、遗物联动、后续路线与事件";

    private CampfireEvaluator() {
    }

    /** Engine-derived assessment of one upgradable card (known vanilla numeric delta or unknown). */
    public static final class UpgradeTarget {
        public final AbstractCard card;
        public final int index;
        public final String cardId;
        public final String label;
        public final boolean known;
        public final double score;
        public final int damageGain;
        public final int blockGain;
        public final int magicGain;
        public final int healGain;
        public final int drawGain;
        public final int discardGain;
        public final int costDelta;
        public final boolean exhaustRemoved;
        public final boolean etherealRemoved;
        public final boolean innateGained;
        public final boolean retainGained;
        public final String notes;
        public final String unknowns;

        UpgradeTarget(AbstractCard card, int index, String cardId, String label, boolean known,
                      double score, int damageGain, int blockGain, int magicGain, int healGain,
                      int drawGain, int discardGain, int costDelta, boolean exhaustRemoved,
                      boolean etherealRemoved, boolean innateGained, boolean retainGained,
                      String notes, String unknowns) {
            this.card = card;
            this.index = index;
            this.cardId = cardId == null ? "" : cardId;
            this.label = label == null ? "" : label;
            this.known = known;
            this.score = score;
            this.damageGain = damageGain;
            this.blockGain = blockGain;
            this.magicGain = magicGain;
            this.healGain = healGain;
            this.drawGain = drawGain;
            this.discardGain = discardGain;
            this.costDelta = costDelta;
            this.exhaustRemoved = exhaustRemoved;
            this.etherealRemoved = etherealRemoved;
            this.innateGained = innateGained;
            this.retainGained = retainGained;
            this.notes = notes == null ? "" : notes;
            this.unknowns = unknowns == null ? "" : unknowns;
        }
    }

    public static DecisionResult evaluate(int hp, int maxHp,
                                          List<CandidateBuilder.CampfireOption> options,
                                          List<AbstractCard> deckCards, int act) {
        List<CandidateEvaluation> evaluations = new ArrayList<CandidateEvaluation>();
        List<UpgradeTarget> targets = upgradeTargets(deckCards, act);
        UpgradeTarget bestTarget = bestKnownTarget(targets);
        List<String> unknownTargets = new ArrayList<String>();
        for (int i = 0; i < targets.size(); i++) {
            UpgradeTarget t = targets.get(i);
            if (t != null && !t.known) {
                String label = targetName(t);
                if (!unknownTargets.contains(label)) {
                    unknownTargets.add(label);
                }
            }
        }
        DeckProfile profile = DeckAnalyzer.analyze(deckCards);
        int pct = maxHp <= 0 ? 100
                : (int) Math.round(100.0 * Math.max(0, Math.min(hp, maxHp)) / (double) maxHp);
        double restScore = restValue(hp, maxHp);
        boolean smithOffered = false;
        boolean smithUsable = false;
        boolean hasUnknownUsable = false;
        List<String> unknownOptions = new ArrayList<String>();

        if (options != null) {
            for (int i = 0; i < options.size(); i++) {
                CandidateBuilder.CampfireOption option = options.get(i);
                if (option == null) {
                    continue;
                }
                String notes;
                String unknown = "";
                boolean missing = false;
                double score;
                String evidence;
                if (option.isRest()) {
                    score = restScore;
                    evidence = "deck,heuristic";
                    int heal = restHealAmount(hp, maxHp, AbstractDungeon.player);
                    notes = "HP " + hp + "/" + maxHp + "（" + pct + "%）；实际回复 "
                            + heal + "；休息收益 " + fmt(score);
                } else if (option.isSmith()) {
                    smithOffered = true;
                    if (option.usable) {
                        smithUsable = true;
                    }
                    if (bestTarget != null) {
                        score = bestTarget.score;
                        evidence = "upgrade,deck";
                        missing = !unknownTargets.isEmpty();
                        notes = "优先升级 " + bestTarget.label + "（" + bestTarget.notes + "）";
                        if (!unknownTargets.isEmpty()) {
                            unknown = "未评估升级目标：" + join(unknownTargets, ",");
                        }
                    } else if (!unknownTargets.isEmpty()) {
                        // Only unassessed upgrade targets: keep the pre-2.1 HP rule instead of
                        // silently dropping the upgrade option. No card or effect is invented.
                        score = smithFallbackScore(hp, maxHp, restScore);
                        evidence = "heuristic,hp";
                        missing = true;
                        notes = "升级目标未评估；按当前 HP 选择休息或升级，不猜测牌面收益";
                        unknown = "未评估升级目标：" + join(unknownTargets, ",");
                    } else {
                        score = Double.NaN;
                        evidence = "unknown";
                        missing = true;
                        notes = "暂无可量化升级目标";
                    }
                } else if ("LIFT".equals(option.kind)) {
                    score = LIFT_HEURISTIC;
                    evidence = "heuristic";
                    notes = "力量 +1 的长期收益（经验判断）";
                } else if ("TOKE".equals(option.kind)) {
                    score = ShopEvaluator.purgeValue(profile, deckCards);
                    evidence = "deck,target";
                    String target = ShopEvaluator.purgeTargetName(profile, deckCards);
                    notes = "删牌收益 " + fmt(score)
                            + (target.isEmpty() ? "；没有可安全删除的目标"
                            : "；建议删除 " + target);
                } else {
                    score = Double.NaN;
                    evidence = "unknown";
                    missing = true;
                    notes = "暂未评估（收益知识待接入）";
                    unknown = "未评估选项：" + option.label;
                    if (option.usable) {
                        unknownOptions.add(option.label);
                    }
                }
                if (!option.usable) {
                    notes = notes + "；不可用";
                } else if (Double.isNaN(score)) {
                    hasUnknownUsable = true;
                }
                CandidateEvaluation ev = new CandidateEvaluation(option.id, option.label,
                        option.kind, option, null, score, 0.0, score,
                        VentureAdvisor.Tier.L0, missing, evidence, notes, unknown);
                evaluations.add(ev);
            }
        } else {
            smithOffered = false;
        }

        List<String> unknownGlobal = new ArrayList<String>();
        if (smithOffered && smithUsable && !unknownTargets.isEmpty()) {
            unknownGlobal.addAll(unknownTargets);
        }
        unknownGlobal.addAll(unknownOptions);
        String unknownText = unknownGlobal.isEmpty() ? ""
                : "；未评估：" + join(unknownGlobal, ",");
        String unknowns = UNKNOWNS + (unknownGlobal.isEmpty() ? ""
                : "；" + join(unknownGlobal, ","));

        Choice best = null;
        Choice second = null;
        if (options != null) {
            int evalIndex = 0;
            for (int i = 0; i < options.size(); i++) {
                CandidateBuilder.CampfireOption option = options.get(i);
                if (option == null) {
                    continue;
                }
                CandidateEvaluation ev = evalIndex < evaluations.size()
                        ? evaluations.get(evalIndex) : null;
                evalIndex++;
                if (ev == null || !option.usable || Double.isNaN(ev.finalScore)) {
                    continue;
                }
                Choice c = new Choice(option, ev);
                if (best == null || c.ev.finalScore > best.ev.finalScore) {
                    second = best;
                    best = c;
                } else if (second == null || c.ev.finalScore > second.ev.finalScore) {
                    second = c;
                }
            }
        }
        if (best == null) {
            String reason = (options == null || options.isEmpty())
                    ? "没有可见的篝火选项" : "没有可可靠评估的篝火选项";
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.NO_ADVICE,
                    VentureAdvisor.Tier.L0, 0, null, null, false, reason + unknownText,
                    BASIS, unknowns, evaluations);
        }
        if (best.ev.finalScore <= 0.0 && hasUnknownUsable) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.NO_ADVICE,
                    VentureAdvisor.Tier.L0, 0, null, null, false,
                    "已知选项收益不足，且存在未评估选项" + unknownText,
                    BASIS, unknowns, evaluations);
        }
        double secondScore = second == null ? 0.0 : second.ev.finalScore;
        double gap = best.ev.finalScore - secondScore;
        if (second != null && gap < TIE_GAP) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.INDISTINGUISHABLE,
                    VentureAdvisor.Tier.L0, 50, null, null, false,
                    best.option.label + " 与 " + second.option.label + " 差异不显著" + unknownText,
                    BASIS, unknowns, evaluations);
        }
        int confidence = (int) Math.round(60.0 + Math.max(0.0, gap) * 10.0);
        confidence = Math.max(55, Math.min(90, confidence));
        if (!unknownGlobal.isEmpty()) {
            confidence = Math.max(45, confidence - Math.min(15, unknownGlobal.size() * 5));
        }
        String reason;
        if (best.option.isSmith() && bestTarget != null) {
            reason = "优先升级 " + bestTarget.label + "（" + bestTarget.notes
                    + "；当前 HP " + pct + "%）" + unknownText;
        } else {
            reason = best.ev.notes + "；当前 HP " + pct + "%" + unknownText;
        }
        return new DecisionResult(SCENE, VentureAdvisor.Verdict.PREFER,
                VentureAdvisor.Tier.L0, confidence, best.option.id, best.option, false,
                reason, BASIS, unknowns, evaluations);
    }

    /**
     * Assess every upgradable card by asking the game to make and upgrade a real copy. Vanilla cards
     * with a measurable effect get a numeric score; mod/custom/complex effects stay explicitly unknown.
     */
    public static List<UpgradeTarget> upgradeTargets(List<AbstractCard> deck, int act) {
        List<UpgradeTarget> out = new ArrayList<UpgradeTarget>();
        if (deck == null) {
            return out;
        }
        for (int i = 0; i < deck.size(); i++) {
            AbstractCard c = deck.get(i);
            if (c == null) {
                continue;
            }
            boolean can;
            try {
                can = c.canUpgrade();
            } catch (Throwable t) {
                out.add(unknownTarget(c, i, safeName(c) + "+", "无法判断是否可升级，未评估"));
                continue;
            }
            if (!can) {
                continue;
            }
            try {
                AbstractCard upgraded = c.makeCopy();
                if (upgraded == null) {
                    out.add(unknownTarget(c, i, c.name + "+", "生成本地升级副本失败，未评估"));
                    continue;
                }
                upgraded.upgrade();
                String label = upgraded.name == null || upgraded.name.isEmpty()
                        ? safeName(c) + "+" : upgraded.name;
                int damageGain = upgraded.baseDamage - c.baseDamage;
                int blockGain = upgraded.baseBlock - c.baseBlock;
                int magicGain = upgraded.baseMagicNumber - c.baseMagicNumber;
                int healGain = upgraded.baseHeal - c.baseHeal;
                int drawGain = upgraded.baseDraw - c.baseDraw;
                int discardGain = upgraded.baseDiscard - c.baseDiscard;
                int costDelta = c.cost >= 0 && upgraded.cost >= 0
                        ? c.cost - upgraded.cost : 0;
                boolean exhaustRemoved = c.exhaust && !upgraded.exhaust;
                boolean etherealRemoved = c.isEthereal && !upgraded.isEthereal;
                boolean innateGained = !c.isInnate && upgraded.isInnate;
                boolean retainGained = (!c.retain && upgraded.retain)
                        || (!c.selfRetain && upgraded.selfRetain);
                double rawScore = damageGain * 0.6 + blockGain * 0.5 + magicGain * 0.4
                        + healGain * 0.4 + drawGain * 0.7 + discardGain * 0.3
                        + costDelta * 1.5 + (exhaustRemoved ? 1.5 : 0.0)
                        + (etherealRemoved ? 1.0 : 0.0) + (innateGained ? 0.8 : 0.0)
                        + (retainGained ? 0.6 : 0.0);
                String changes = changesText(damageGain, blockGain, magicGain, healGain,
                        drawGain, discardGain, costDelta, exhaustRemoved, etherealRemoved,
                        innateGained, retainGained);
                boolean baseGame = isBaseGameCard(c);
                if (!baseGame) {
                    String notes = "Mod/自定义卡牌升级效果未评估"
                            + (changes.isEmpty() ? "（无基础数值变化）" : "（游戏副本变化：" + changes + "）");
                    out.add(new UpgradeTarget(c, i, c.cardID, label, false, Double.NaN,
                            damageGain, blockGain, magicGain, healGain, drawGain, discardGain,
                            costDelta, exhaustRemoved, etherealRemoved, innateGained,
                            retainGained, notes, "升级效果未评估：" + label));
                    continue;
                }
                if (rawScore <= 0.01) {
                    String notes = "升级未体现可量化收益，未猜测"
                            + (changes.isEmpty() ? "" : "（" + changes + "）");
                    out.add(new UpgradeTarget(c, i, c.cardID, label, false, Double.NaN,
                            damageGain, blockGain, magicGain, healGain, drawGain, discardGain,
                            costDelta, exhaustRemoved, etherealRemoved, innateGained,
                            retainGained, notes, "升级效果未评估：" + label));
                    continue;
                }
                String notes = (changes.isEmpty() ? "数值提升" : changes)
                        + "；升级收益 " + fmt(rawScore);
                out.add(new UpgradeTarget(c, i, c.cardID, label, true, rawScore,
                        damageGain, blockGain, magicGain, healGain, drawGain, discardGain,
                        costDelta, exhaustRemoved, etherealRemoved, innateGained, retainGained,
                        notes, ""));
            } catch (Throwable t) {
                out.add(unknownTarget(c, i, safeName(c) + "+",
                        "生成本地升级副本失败，未评估"));
            }
        }
        return out;
    }

    public static UpgradeTarget bestKnownTarget(List<AbstractCard> deck, int act) {
        return bestKnownTarget(upgradeTargets(deck, act));
    }

    /**
     * Compact hint for the Smith card-selection grid. Unknown/mod upgrade targets are never given
     * a guessed score; the player-visible hint only shows how many targets are unassessed.
     */
    public static String upgradeHint(List<AbstractCard> deck, int act) {
        List<UpgradeTarget> targets = upgradeTargets(deck, act);
        UpgradeTarget best = bestKnownTarget(targets);
        int unknownCount = 0;
        for (int i = 0; i < targets.size(); i++) {
            UpgradeTarget t = targets.get(i);
            if (t != null && !t.known) {
                unknownCount++;
            }
        }
        if (best == null) {
            if (unknownCount == 0) {
                return "";
            }
            return "暂无可可靠评估的升级目标（未评估卡牌 " + unknownCount + " 张）";
        }
        String text = "优先升级 " + best.label + "（" + best.notes + "）";
        if (unknownCount > 0) {
            text += "；未评估卡牌 " + unknownCount + " 张";
        }
        return text;
    }

    /** Number of deck cards whose upgrade effect has no assessed target (player display count). */
    public static int unassessedUpgradeCount(List<AbstractCard> deck, int act) {
        List<UpgradeTarget> targets = upgradeTargets(deck, act);
        int count = 0;
        for (int i = 0; i < targets.size(); i++) {
            UpgradeTarget t = targets.get(i);
            if (t != null && !t.known) {
                count++;
            }
        }
        return count;
    }

    /**
     * Player-visible campfire reason: drop the unassessed card/option name list from the text and
     * keep only the unassessed card count. Structured unknowns stay in {@link DecisionResult}.
     */
    public static String displayReason(String reason, int unassessedCards) {
        String s = reason == null ? "" : reason;
        int cut = s.lastIndexOf("；未评估：");
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        if (unassessedCards > 0) {
            s += "；未评估卡牌 " + unassessedCards + " 张";
        }
        return s;
    }

    private static UpgradeTarget bestKnownTarget(List<UpgradeTarget> targets) {
        UpgradeTarget best = null;
        if (targets == null) {
            return null;
        }
        for (int i = 0; i < targets.size(); i++) {
            UpgradeTarget t = targets.get(i);
            if (t == null || !t.known) {
                continue;
            }
            if (best == null || t.score > best.score) {
                best = t;
            }
        }
        return best;
    }

    /**
     * Actual campfire heal from the engine's own rule: 30% of max HP, plus 15 from Regal Pillow.
     * The calculation is read from CampfireSleepEffect; this only clamps it to the missing HP.
     */
    public static int restHealAmount(int hp, int maxHp, AbstractPlayer player) {
        if (maxHp <= 0) {
            return 0;
        }
        int heal = (int) (maxHp * 0.3f);
        try {
            if (player != null && player.hasRelic("Regal Pillow")) {
                heal += 15;
            }
        } catch (Throwable ignored) {
            // unreadable relic state: keep the engine's base heal
        }
        return Math.max(0, Math.min(heal, Math.max(0, maxHp - hp)));
    }

    /**
     * Pre-2.1 campfire rule, used only when every upgrade target is unassessed: below half health
     * rest wins, at 75% or more smith wins, and the middle band stays a tie. The score is anchored
     * to the actual rest value so it stays comparable with the other visible options.
     */
    private static double smithFallbackScore(int hp, int maxHp, double restScore) {
        if (maxHp <= 0) {
            return restScore;
        }
        double pct = Math.max(0, Math.min(hp, maxHp)) / (double) maxHp;
        if (pct >= 0.75) {
            return restScore + 0.5;
        }
        if (pct < 0.50) {
            return Math.max(0.0, restScore - 0.5);
        }
        return restScore;
    }

    /** Rest value from the actual heal amount and a survival bonus below half health. */
    public static double restValue(int hp, int maxHp) {
        return restValue(hp, maxHp, AbstractDungeon.player);
    }

    public static double restValue(int hp, int maxHp, AbstractPlayer player) {
        if (maxHp <= 0) {
            return 0.0;
        }
        int clamped = Math.max(0, Math.min(hp, maxHp));
        int heal = restHealAmount(clamped, maxHp, player);
        double value = (heal / (double) maxHp) * 10.0;
        if (clamped / (double) maxHp < 0.5 && heal > 0) {
            value += 2.0;
        }
        return value;
    }

    public static boolean isBaseGameCard(AbstractCard c) {
        return c != null && c.getClass().getName().startsWith("com.megacrit.cardcrawl.cards.");
    }

    private static UpgradeTarget unknownTarget(AbstractCard c, int index, String label,
                                               String notes) {
        return new UpgradeTarget(c, index, c == null ? "" : c.cardID, label, false,
                Double.NaN, 0, 0, 0, 0, 0, 0, 0, false, false, false, false,
                notes, "升级效果未评估：" + label);
    }

    private static String changesText(int damageGain, int blockGain, int magicGain,
                                      int healGain, int drawGain, int discardGain,
                                      int costDelta, boolean exhaustRemoved,
                                      boolean etherealRemoved, boolean innateGained,
                                      boolean retainGained) {
        List<String> parts = new ArrayList<String>();
        if (damageGain != 0) {
            parts.add("伤害 " + signedInt(damageGain));
        }
        if (blockGain != 0) {
            parts.add("格挡 " + signedInt(blockGain));
        }
        if (magicGain != 0) {
            parts.add("效果 " + signedInt(magicGain));
        }
        if (healGain != 0) {
            parts.add("回复 " + signedInt(healGain));
        }
        if (drawGain != 0) {
            parts.add("抽牌 " + signedInt(drawGain));
        }
        if (discardGain != 0) {
            parts.add("弃牌 " + signedInt(discardGain));
        }
        if (costDelta != 0) {
            parts.add("费用 " + (costDelta > 0 ? "-" + costDelta : "+" + (-costDelta)));
        }
        if (exhaustRemoved) {
            parts.add("不再消耗");
        }
        if (etherealRemoved) {
            parts.add("不再虚无");
        }
        if (innateGained) {
            parts.add("获得固有");
        }
        if (retainGained) {
            parts.add("获得保留");
        }
        return join(parts, "，");
    }

    /** Display name for hints and unknown lists: never the internal card ID. */
    private static String targetName(UpgradeTarget t) {
        if (t == null) {
            return "";
        }
        if (t.label != null && !t.label.isEmpty()) {
            return t.label;
        }
        return "未命名卡牌";
    }

    private static String safeName(AbstractCard c) {
        if (c == null) {
            return "";
        }
        if (c.name != null && !c.name.isEmpty()) {
            return c.name;
        }
        return "未命名卡牌";
    }

    private static String signedInt(int v) {
        return v > 0 ? "+" + v : String.valueOf(v);
    }

    private static String join(List<String> values, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(values.get(i));
        }
        return sb.toString();
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    /** Compatibility adapter for the existing panel/telemetry code. */
    public static VentureAdvisor.RoomDecision toRoomDecision(DecisionResult result) {
        if (result == null) {
            return null;
        }
        String choice = null;
        if (result.verdict == VentureAdvisor.Verdict.PREFER && !result.skip
                && result.recommendedPayload instanceof CandidateBuilder.CampfireOption) {
            choice = ((CandidateBuilder.CampfireOption) result.recommendedPayload).label;
        }
        return new VentureAdvisor.RoomDecision(choice, result.reason, result.confidence,
                result.verdict, result.tier, result.basis, result.unknowns);
    }

    private static final class Choice {
        final CandidateBuilder.CampfireOption option;
        final CandidateEvaluation ev;

        Choice(CandidateBuilder.CampfireOption option, CandidateEvaluation ev) {
            this.option = option;
            this.ev = ev;
        }
    }
}
