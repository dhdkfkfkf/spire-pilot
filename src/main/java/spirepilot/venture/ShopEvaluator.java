package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 2.0.28 Phase 2A: shop evaluation with complete candidates and a small gold-budget optimizer.
 *
 * <p>Reliable numeric competition uses cards (through the card-reward/prior/deck-fit evaluator),
 * purge (through the current deck profile), and vanilla relics/potions through the existing
 * LootBook/PotionBook knowledge scaled by one documented factor. Unknown/mod items remain visible
 * in the candidate list with no fabricated score. The objective subtracts gold opportunity cost
 * from every purchase and compares against keeping gold.
 */
public final class ShopEvaluator {

    public static final String SCENE = "shop";
    /** L0 policy: each retained gold coin is worth this much future flexibility. */
    public static final double GOLD_OPPORTUNITY_PER_GOLD = 0.04;
    public static final double COMBO_TIE_GAP = 0.25;
    private static final int TOP_PER_COST = 4;
    public static final String BASIS =
            "经验判断：卡牌先验+牌组动态适配+金币机会成本；基础遗物/药水使用既有稀有度/层级先验（具体效果未建模）";
    public static final String UNKNOWNS =
            "未评估：遗物/药水具体效果与栏位、未来商店/路线信息、部分 Mod 商品效果";

    private ShopEvaluator() {
    }

    public static DecisionResult evaluate(int gold, List<CandidateBuilder.ShopItem> items,
                                          List<AbstractCard> deckCards, int act) {
        return evaluate(gold, items, deckCards, act,
                CardPriorTable.forPlayer(AbstractDungeon.player));
    }

    public static DecisionResult evaluate(int gold, List<CandidateBuilder.ShopItem> items,
                                          List<AbstractCard> deckCards, int act,
                                          CardPriorTable priors) {
        DeckProfile profile = DeckAnalyzer.analyze(deckCards);
        PurgeTarget purgeTarget = bestPurgeTarget(profile, deckCards, priors);
        List<CandidateEvaluation> evaluations = new ArrayList<CandidateEvaluation>();
        List<Combo> reliable = new ArrayList<Combo>();
        List<String> unknownItems = new ArrayList<String>();
        boolean anyKeepGold = false;
        boolean sawAnyShopItem = false;

        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                CandidateBuilder.ShopItem item = items.get(i);
                if (item == null) {
                    continue;
                }
                if (item.isKeepGold()) {
                    anyKeepGold = true;
                    evaluations.add(new CandidateEvaluation(item.id, item.label, item.kind, item,
                            null, 0.0, 0.0, 0.0, VentureAdvisor.Tier.L0, false,
                            "baseline", "保留金币基线", ""));
                    continue;
                }
                sawAnyShopItem = true;
                CandidateEvaluation ev = evaluateItem(item, profile, deckCards, act, priors,
                        purgeTarget, unknownItems);
                if (ev != null) {
                    evaluations.add(ev);
                    if (!Double.isNaN(ev.finalScore)
                            && (ev.kind.equals("CARD") || ev.kind.equals("PURGE")
                            || ev.kind.equals("RELIC") || ev.kind.equals("POTION"))
                            && item.purchasable && item.price > 0 && ev.finalScore > 0.0) {
                        reliable.add(new Combo(item, ev, ev.finalScore));
                    }
                }
            }
        }
        if (!anyKeepGold) {
            CandidateBuilder.ShopItem keep = CandidateBuilder.keepGold();
            evaluations.add(new CandidateEvaluation(keep.id, keep.label, keep.kind, keep,
                    null, 0.0, 0.0, 0.0, VentureAdvisor.Tier.L0, false,
                    "baseline", "保留金币基线", ""));
        }

        if (!sawAnyShopItem) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.NO_ADVICE,
                    VentureAdvisor.Tier.L0, 0, null, null, false, "没有可见的商店商品",
                    BASIS, UNKNOWNS, evaluations);
        }

        Top top = bestTwo(gold, reliable, deckCards, act, priors);
        Combo best = top.best;
        double secondNet = top.second == null ? 0.0 : Math.max(0.0, top.second.net);
        String unknownText = unknownItems.isEmpty() ? ""
                : "；未知/未评估商品未计入数值：" + join(unknownItems, ",");
        String unknowns = UNKNOWNS + unknownText;

        if (best == null || best.net <= 0.0) {
            String why = reliable.isEmpty() && !unknownItems.isEmpty()
                    ? "没有可可靠评估的商品，保留金币"
                    : "没有净收益足够的购买组合，保留金币；金币 " + gold;
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.PREFER,
                    VentureAdvisor.Tier.L0, 65, "keep_gold", null, true,
                    why + unknownText, BASIS, unknowns, evaluations);
        }
        if (best.net - Math.max(0.0, secondNet) < COMBO_TIE_GAP) {
            return new DecisionResult(SCENE, VentureAdvisor.Verdict.INDISTINGUISHABLE,
                    VentureAdvisor.Tier.L0, 50, null, null, false,
                    "购买组合与保留金币/其他组合差异不显著" + unknownText,
                    BASIS, unknowns, evaluations);
        }
        int confidence = (int) Math.max(55, Math.min(85, 55 + best.net * 5.5));
        String labels = labels(best.selected);
        String purgeSuffix = "";
        for (int i = 0; i < best.selected.size(); i++) {
            if (best.selected.get(i).item.isPurge() && purgeTarget != null) {
                purgeSuffix = "；删牌目标：" + purgeTarget.card.name;
                break;
            }
        }
        String reason = "购买 " + labels + "（共 " + best.cost + " 金币，剩余 "
                + Math.max(0, gold - best.cost) + "；净价值 " + fmt(best.net) + "）"
                + purgeSuffix + unknownText;
        List<CandidateBuilder.ShopItem> payload = new ArrayList<CandidateBuilder.ShopItem>();
        for (int i = 0; i < best.selected.size(); i++) {
            Chosen one = best.selected.get(i);
            payload.add(one.item);
        }
        String recommendedId = "";
        for (int i = 0; i < payload.size(); i++) {
            if (i > 0) {
                recommendedId += "+";
            }
            recommendedId += payload.get(i).id;
        }
        return new DecisionResult(SCENE, VentureAdvisor.Verdict.PREFER,
                VentureAdvisor.Tier.L0, confidence, recommendedId, payload, false,
                reason, BASIS, unknowns, evaluations);
    }

    private static CandidateEvaluation evaluateItem(CandidateBuilder.ShopItem item,
                                                    DeckProfile profile,
                                                    List<AbstractCard> deckCards, int act,
                                                    CardPriorTable priors,
                                                    PurgeTarget purgeTarget,
                                                    List<String> unknownItems) {
        if (item.isCard() && item.card != null) {
            DecisionResult reward = CardRewardEvaluator.evaluate(
                    Collections.singletonList(item.card), deckCards, act, priors);
            CandidateEvaluation ce = reward.evaluations.isEmpty()
                    ? null : reward.evaluations.get(0);
            double base = ce == null ? 0.0 : ce.baseScore;
            double fit = ce == null ? 0.0 : ce.deckFit;
            double rewardValue = ce == null ? 0.0 : Math.max(0.0, ce.finalScore);
            double goldCost = item.price * GOLD_OPPORTUNITY_PER_GOLD;
            double net = rewardValue - goldCost;
            String notes = "奖励评估 " + fmt(rewardValue) + "；金币成本 " + fmt(goldCost)
                    + "；净价值 " + fmt(net)
                    + (ce == null || ce.notes.isEmpty() ? "" : "；" + ce.notes)
                    + (item.purchasable ? "" : "；" + blockedText(item));
            return new CandidateEvaluation(item.id, item.label, item.kind, item,
                    ce == null ? null : ce.priorScore, base, fit, net,
                    VentureAdvisor.Tier.L0, ce != null && ce.missingPrior,
                    "prior,deck,heuristic,gold",
                    notes, ce == null ? UNKNOWNS : ce.unknowns);
        }
        if (item.isPurge()) {
            double value = purgeTarget == null ? 0.0 : purgeTarget.value;
            double goldCost = item.price * GOLD_OPPORTUNITY_PER_GOLD;
            double net = value - goldCost;
            String targetText = purgeTarget == null
                    ? "没有可安全删除的目标"
                    : "建议删除 " + purgeTarget.card.name + "（" + purgeTarget.notes + "）";
            String notes = "删牌价值 " + fmt(value) + "；金币成本 " + fmt(goldCost)
                    + "；净价值 " + fmt(net) + "；" + targetText
                    + (item.purchasable ? "" : "；" + blockedText(item));
            return new CandidateEvaluation(item.id, item.label, item.kind, item,
                    null, value, 0.0, net, VentureAdvisor.Tier.L0, false,
                    "deck,target,gold", notes,
                    purgeTarget == null ? "没有安全删牌目标" : "");
        }
        if ("RELIC".equals(item.kind) && item.relic != null) {
            RelicPotionKnowledge.Prior prior = RelicPotionKnowledge.relic(item.relic);
            if (prior.known) {
                return knownItemEvaluation(item, prior, unknownItems);
            }
        }
        if ("POTION".equals(item.kind) && item.potion != null) {
            RelicPotionKnowledge.Prior prior = RelicPotionKnowledge.potion(item.potion);
            if (prior.known) {
                return knownItemEvaluation(item, prior, unknownItems);
            }
        }
        // Unknown/mod relics, potions and unreadable shop items: stay visible, never get a score.
        unknownItems.add(item.label + "(" + item.kind + ")");
        return new CandidateEvaluation(item.id, item.label, item.kind, item,
                null, Double.NaN, 0.0, Double.NaN, VentureAdvisor.Tier.L0, true,
                "unknown", "暂未评估（" + item.kind + "效果知识待接入/Mod商品）"
                        + (item.purchasable ? "" : "；" + blockedText(item)),
                "未评估商品：" + item.label);
    }

    private static CandidateEvaluation knownItemEvaluation(
            CandidateBuilder.ShopItem item, RelicPotionKnowledge.Prior prior,
            List<String> unknownItems) {
        double rewardValue = Math.max(0.0, prior.value);
        double goldCost = item.price * GOLD_OPPORTUNITY_PER_GOLD;
        double net = rewardValue - goldCost;
        String notes = "先验价值 " + fmt(rewardValue) + "；金币成本 " + fmt(goldCost)
                + "；净价值 " + fmt(net) + "；" + prior.notes
                + (item.purchasable ? "" : "；" + blockedText(item));
        String unknown = prior.unknowns;
        if (!item.purchasable) {
            String blocked = blockedText(item);
            unknown = unknown.isEmpty() ? blocked : unknown + "；" + blocked;
        }
        return new CandidateEvaluation(item.id, item.label, item.kind, item,
                prior.value, rewardValue, 0.0, net, VentureAdvisor.Tier.L0, false,
                prior.source + ",gold", notes, unknown);
    }

    /** Backward-compatible coarse purge value for callers that do not pass the deck. */
    public static double purgeValue(DeckProfile profile) {
        if (profile == null) {
            return 0.0;
        }
        double value = 0.0;
        if (profile.curses > 0) {
            value += 3.0 + Math.min(2.0, profile.curses * 0.5);
        }
        if (profile.basicCards > 4) {
            value += 0.8 + Math.min(1.2, (profile.basicCards - 4) * 0.2);
        }
        if (profile.cards >= 25) {
            value += 0.4;
        }
        return value;
    }

    /** Specific removal value: pick a real card rather than giving every purge the same score. */
    public static double purgeValue(DeckProfile profile, List<AbstractCard> deck) {
        PurgeTarget target = bestPurgeTarget(profile, deck, null);
        return target == null ? 0.0 : target.value;
    }

    public static String purgeTargetName(DeckProfile profile, List<AbstractCard> deck) {
        PurgeTarget target = bestPurgeTarget(profile, deck, null);
        return target == null ? "" : target.card.name;
    }

    private static PurgeTarget bestPurgeTarget(DeckProfile profile, List<AbstractCard> deck,
                                               CardPriorTable priors) {
        if (deck == null) {
            return null;
        }
        PurgeTarget best = null;
        for (int i = 0; i < deck.size(); i++) {
            AbstractCard c = deck.get(i);
            if (c == null) {
                continue;
            }
            int copies = profile == null ? 0 : profile.copiesOf(c.cardID);
            double value = 0.0;
            String note = "";
            if (c.type == AbstractCard.CardType.CURSE) {
                value = 5.0 + (profile == null ? 0.0 : Math.min(2.0, profile.curses * 0.5));
                note = "诅咒，优先清理";
            } else if (c.rarity == AbstractCard.CardRarity.BASIC
                    && (copies >= 2 || (profile != null && profile.basicCards > 4))) {
                value = 1.5 + Math.min(0.8, Math.max(0, copies - 1) * 0.2);
                note = "基础牌，重复或牌组基础牌过多";
            } else if (copies >= 2) {
                value = 0.7 + Math.min(0.6, (copies - 2) * 0.2);
                note = "同名牌已有 " + copies + " 张";
            }
            if (value > 0.0 && priors != null && copies <= 1) {
                CardPrior prior = priors.priorFor(c.cardID);
                if (prior != null && prior.priorScore >= 1.5) {
                    value = 0.0;
                    note = "核心牌，不自动删除";
                }
            }
            if (value > 0.0 && (best == null || value > best.value)) {
                best = new PurgeTarget(c, value, note);
            }
        }
        return best;
    }

    private static String blockedText(CandidateBuilder.ShopItem item) {
        if (item == null) {
            return "不可购买";
        }
        if (item.blockedReason != null && !item.blockedReason.isEmpty()) {
            return item.blockedReason;
        }
        return item.purchasable ? "" : "不可购买/金币不足";
    }

    /**
     * Small budget DP over reliable items. Keeps the best few distinct selections per exact cost so
     * the runner-up is a genuine alternative (including another item at the same price), rather than
     * silently comparing the winner against itself.
     */
    private static Top bestTwo(int gold, List<Combo> items, List<AbstractCard> deckCards,
                               int act, CardPriorTable priors) {
        Map<Integer, List<Combo>> byCost = new LinkedHashMap<Integer, List<Combo>>();
        List<Combo> zero = new ArrayList<Combo>();
        zero.add(new Combo());
        byCost.put(0, zero);
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                Combo item = items.get(i);
                Map<Integer, List<Combo>> next = new LinkedHashMap<Integer, List<Combo>>();
                for (Map.Entry<Integer, List<Combo>> e : byCost.entrySet()) {
                    next.put(e.getKey(), new ArrayList<Combo>(e.getValue()));
                }
                for (Map.Entry<Integer, List<Combo>> e : byCost.entrySet()) {
                    int newCost = e.getKey() + item.cost;
                    if (newCost > gold) {
                        continue;
                    }
                    List<Combo> target = next.get(newCost);
                    if (target == null) {
                        target = new ArrayList<Combo>();
                        next.put(newCost, target);
                    }
                    List<Combo> bases = e.getValue();
                    for (int b = 0; b < bases.size(); b++) {
                        addTop(target, bases.get(b).with(item));
                    }
                }
                byCost = next;
            }
        }
        List<Combo> all = new ArrayList<Combo>();
        for (List<Combo> list : byCost.values()) {
            for (int i = 0; i < list.size(); i++) {
                Combo c = list.get(i);
                boolean duplicate = false;
                for (int j = 0; j < all.size(); j++) {
                    if (sameSelection(all.get(j), c)) {
                        duplicate = true;
                        break;
                    }
                }
                if (!duplicate) {
                    all.add(c);
                }
            }
        }
        // Re-score the small set of real combinations against the projected deck instead of
        // assuming independent item values add up. Card + purge can change the next card's fit.
        List<Combo> rescored = new ArrayList<Combo>(all.size());
        for (int i = 0; i < all.size(); i++) {
            rescored.add(rescore(all.get(i), deckCards, act, priors));
        }
        for (int i = 1; i < rescored.size(); i++) {
            Combo c = rescored.get(i);
            int j = i - 1;
            while (j >= 0 && compareCombo(c, rescored.get(j)) < 0) {
                rescored.set(j + 1, rescored.get(j));
                j--;
            }
            rescored.set(j + 1, c);
        }
        Combo best = null;
        Combo second = null;
        for (int i = 0; i < rescored.size(); i++) {
            Combo c = rescored.get(i);
            if (best == null) {
                best = c;
                continue;
            }
            if (!sameSelection(best, c)) {
                second = c;
                break;
            }
        }
        return new Top(best == null ? new Combo() : best, second);
    }

    /**
     * Re-evaluate one combination after applying its known deck changes. Cards are scored against
     * the deck as it exists after the earlier selected items; purge removes a concrete target.
     * Relics/potions retain their conservative prior value because this phase does not model their
     * effects as deck transformations.
     */
    private static Combo rescore(Combo combo, List<AbstractCard> deckCards, int act,
                                 CardPriorTable priors) {
        List<AbstractCard> current = new ArrayList<AbstractCard>(
                deckCards == null ? Collections.<AbstractCard>emptyList() : deckCards);
        double reward = 0.0;
        for (int i = 0; i < combo.selected.size(); i++) {
            Chosen chosen = combo.selected.get(i);
            CandidateBuilder.ShopItem item = chosen.item;
            if (item.isCard() && item.card != null) {
                DecisionResult evaluated = CardRewardEvaluator.evaluate(
                        Collections.singletonList(item.card), current, act, priors);
                if (evaluated != null && !evaluated.evaluations.isEmpty()) {
                    reward += Math.max(0.0, evaluated.evaluations.get(0).finalScore);
                }
                current.add(item.card);
            } else if (item.isPurge()) {
                PurgeTarget target = bestPurgeTarget(DeckAnalyzer.analyze(current), current, priors);
                if (target != null) {
                    reward += target.value;
                    current.remove(target.card);
                }
            } else {
                reward += Math.max(0.0, chosen.ev.baseScore);
            }
        }
        return new Combo(combo.selected, combo.cost,
                reward - combo.cost * GOLD_OPPORTUNITY_PER_GOLD);
    }

    private static void addTop(List<Combo> list, Combo cand) {
        for (int i = 0; i < list.size(); i++) {
            if (sameSelection(list.get(i), cand)) {
                return;
            }
        }
        list.add(cand);
        for (int i = list.size() - 1; i > 0; i--) {
            if (compareCombo(list.get(i), list.get(i - 1)) < 0) {
                Combo tmp = list.get(i);
                list.set(i, list.get(i - 1));
                list.set(i - 1, tmp);
            } else {
                break;
            }
        }
        while (list.size() > TOP_PER_COST) {
            list.remove(list.size() - 1);
        }
    }

    private static int compareCombo(Combo a, Combo b) {
        if (a.net > b.net + 1e-9) {
            return -1;
        }
        if (a.net < b.net - 1e-9) {
            return 1;
        }
        if (a.cost != b.cost) {
            return a.cost < b.cost ? -1 : 1;
        }
        return selectionKey(a).compareTo(selectionKey(b));
    }

    private static String selectionKey(Combo c) {
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < c.selected.size(); i++) {
            ids.add(c.selected.get(i).item.id);
        }
        java.util.Collections.sort(ids);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(ids.get(i));
        }
        return sb.toString();
    }

    private static boolean sameSelection(Combo a, Combo b) {
        if (a == null || b == null || a.selected.size() != b.selected.size()) {
            return false;
        }
        for (int i = 0; i < a.selected.size(); i++) {
            if (!a.selected.get(i).item.id.equals(b.selected.get(i).item.id)) {
                return false;
            }
        }
        return true;
    }

    private static String labels(List<Chosen> selected) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < selected.size(); i++) {
            if (i > 0) {
                sb.append(" + ");
            }
            sb.append(selected.get(i).item.label);
        }
        return sb.toString();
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
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    /** Compatibility adapter for the existing panel/telemetry code. */
    public static VentureAdvisor.RoomDecision toRoomDecision(DecisionResult result) {
        if (result == null) {
            return null;
        }
        String choice = null;
        if (result.verdict == VentureAdvisor.Verdict.PREFER && !result.skip
                && result.recommendedPayload instanceof List) {
            List<?> selected = (List<?>) result.recommendedPayload;
            if (selected.size() == 1 && selected.get(0) instanceof CandidateBuilder.ShopItem) {
                CandidateBuilder.ShopItem item = (CandidateBuilder.ShopItem) selected.get(0);
                choice = item.isPurge() ? "删牌" : item.label;
            } else if (!selected.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < selected.size(); i++) {
                    if (!(selected.get(i) instanceof CandidateBuilder.ShopItem)) {
                        continue;
                    }
                    if (sb.length() > 0) {
                        sb.append(" + ");
                    }
                    sb.append(((CandidateBuilder.ShopItem) selected.get(i)).label);
                }
                choice = sb.toString();
            }
        }
        return new VentureAdvisor.RoomDecision(choice, result.reason, result.confidence,
                result.verdict, result.tier, result.basis, result.unknowns);
    }

    private static final class Top {
        final Combo best;
        final Combo second;

        Top(Combo best, Combo second) {
            this.best = best;
            this.second = second;
        }
    }

    private static final class PurgeTarget {
        final AbstractCard card;
        final double value;
        final String notes;

        PurgeTarget(AbstractCard card, double value, String notes) {
            this.card = card;
            this.value = value;
            this.notes = notes == null ? "" : notes;
        }
    }

    private static final class Chosen {
        final CandidateBuilder.ShopItem item;
        final CandidateEvaluation ev;

        Chosen(CandidateBuilder.ShopItem item, CandidateEvaluation ev) {
            this.item = item;
            this.ev = ev;
        }
    }

    private static final class Combo {
        final List<Chosen> selected;
        final int cost;
        final double net;

        Combo() {
            this(new ArrayList<Chosen>(), 0, 0.0);
        }

        Combo(CandidateBuilder.ShopItem item, CandidateEvaluation ev, double net) {
            List<Chosen> list = new ArrayList<Chosen>();
            list.add(new Chosen(item, ev));
            this.selected = list;
            this.cost = item.price;
            this.net = net;
        }

        private Combo(List<Chosen> selected, int cost, double net) {
            this.selected = selected;
            this.cost = cost;
            this.net = net;
        }

        Combo with(Combo one) {
            List<Chosen> list = new ArrayList<Chosen>(selected);
            list.addAll(one.selected);
            return new Combo(list, cost + one.cost, net + one.net);
        }
    }
}
