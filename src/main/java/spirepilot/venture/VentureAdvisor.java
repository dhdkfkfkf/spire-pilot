package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;

import java.util.List;

/**
 * A1 (venture advisor): a read-only recommendation for a card reward.
 *
 * <p>This is intentionally a small, explainable heuristic: rarity, type, raw numbers, cost, the
 * deck's attack/skill/power balance. It is NOT the final evaluator -- A3 runs candidate decks
 * through the combat sandbox and uses the real engine, which is the part that stays mod-compatible.
 * A1 exists so the player gets a usable hint before A3, and so the decision layer has a tested
 * seam.
 */
public final class VentureAdvisor {

    /** Evidence tier: L0 heuristic, L1A/L1B sandbox benchmark (small/large sample), L2 calibrated. */
    public enum Tier { L0, L1A, L1B, L2 }

    /** Which information set produced the advice. Declared, never silent. */
    public enum InfoSet { VISIBLE, VISIBLE_ORACLE }

    /** A recommendation is allowed to say "cannot tell", "no advice", or "risk flagged". */
    public enum Verdict { PREFER, INDISTINGUISHABLE, WARN, NO_ADVICE }

    static final double CARD_TIE_GAP = 0.8;
    static final double MAP_TIE_GAP = 0.5;
    static final String CARD_BASIS = "经验判断：稀有度/类型/数值/费用/牌组；装了 STS Metrics 时含玩家选取率";
    static final String CARD_UNKNOWNS = "未评估：抽牌稳定性、遗物联动、Mod 卡效果";
    static final String MAP_BASIS = "经验判断：可达节点类型 + HP/金币 + 同类历史回合/计算时间";
    static final String MAP_UNKNOWNS = "未评估：牌组强度、下一场具体遭遇、事件/商店内容、后续路径";
    static final String FIRE_BASIS = "启发式：当前 HP + 可见篝火选项";
    static final String FIRE_UNKNOWNS = "未评估：升级哪张牌、后续路线、遗物联动";
    static final String SHOP_BASIS = "启发式：金币 + 可见商品 + 沙盒基准";
    static final String SHOP_UNKNOWNS = "未评估：遗物/药水价值、后续商店、删牌后的牌组曲线";

    public static final class Decision {
        /** The recommended card, or null for "skip" / "no advice". */
        public final AbstractCard choice;
        public final String reason;
        /** 0..100; how far the best option is ahead of the runner-up. */
        public final int confidence;
        public final Verdict verdict;
        public final Tier tier;
        public final String basis;
        public final String unknowns;
        public final InfoSet infoSet;

        Decision(AbstractCard choice, String reason, int confidence, Verdict verdict, Tier tier,
                 String basis, String unknowns) {
            this(choice, reason, confidence, verdict, tier, basis, unknowns, InfoSet.VISIBLE);
        }

        Decision(AbstractCard choice, String reason, int confidence, Verdict verdict, Tier tier,
                 String basis, String unknowns, InfoSet infoSet) {
            this.choice = choice;
            this.reason = reason;
            this.confidence = confidence;
            this.verdict = verdict;
            this.tier = tier;
            this.basis = basis;
            this.unknowns = unknowns;
            this.infoSet = infoSet == null ? InfoSet.VISIBLE : infoSet;
        }

        public boolean isSkip() {
            return verdict == Verdict.PREFER && choice == null;
        }
    }

    /**
     * A read-only recommendation for a non-card screen (campfire / shop). It names the action in
     * plain text so the same band can render it; it never performs the action.
     */
    public static final class RoomDecision {
        /** "休息" / "升级" / "删牌" / a purchase label; null means "do nothing" or no advice. */
        public final String choice;
        public final String reason;
        public final int confidence;
        public final Verdict verdict;
        public final Tier tier;
        public final String basis;
        public final String unknowns;

        RoomDecision(String choice, String reason, int confidence, Verdict verdict, Tier tier,
                     String basis, String unknowns) {
            this.choice = choice;
            this.reason = reason;
            this.confidence = confidence;
            this.verdict = verdict;
            this.tier = tier == null ? Tier.L0 : tier;
            this.basis = basis;
            this.unknowns = unknowns;
        }
    }

    /** One shop card with its price and the sandbox preference score (0 when not covered). */
    public static final class Purchase {
        public final String id;
        public final String label;
        public final int price;
        public final double score;
        public final Tier tier;

        public Purchase(String id, String label, int price, double score, Tier tier) {
            this.id = id;
            this.label = label;
            this.price = price;
            this.score = score;
            this.tier = tier == null ? Tier.L0 : tier;
        }
    }

    private VentureAdvisor() {
    }

    public static Decision cardReward(List<AbstractCard> options, DeckSummary deck) {
        return cardReward(options, deck, 0);
    }

    /** 2.0.1: act-aware; act 0 keeps the old behaviour for tests/tools that do not know the act. */
    public static Decision cardReward(List<AbstractCard> options, DeckSummary deck, int act) {
        if (options == null || options.isEmpty()) {
            return new Decision(null, "没有可选卡牌", 0, Verdict.NO_ADVICE, Tier.L0,
                    CARD_BASIS, CARD_UNKNOWNS);
        }
        AbstractCard best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        AbstractCard second = null;
        double secondScore = Double.NEGATIVE_INFINITY;
        for (AbstractCard c : options) {
            if (c == null) {
                continue;
            }
            double s = score(c, deck, act);
            if (s > bestScore) {
                second = best;
                secondScore = bestScore;
                best = c;
                bestScore = s;
            } else if (s > secondScore) {
                second = c;
                secondScore = s;
            }
        }
        if (best == null || bestScore < 0) {
            return new Decision(null, "没有值得拿的牌", 70, Verdict.PREFER, Tier.L0,
                    CARD_BASIS, CARD_UNKNOWNS);
        }
        double gap = second == null ? bestScore : Math.max(0, bestScore - secondScore);
        if (second != null && gap < CARD_TIE_GAP) {
            return new Decision(null, best.name + " 与 " + second.name + " 差异不显著", 50,
                    Verdict.INDISTINGUISHABLE, Tier.L0, CARD_BASIS, CARD_UNKNOWNS);
        }
        int confidence = (int) Math.max(50, Math.min(95, 55 + gap * 8));
        return new Decision(best, best.name + (best.upgraded ? "+" : "")
                + "（" + rarityLabel(best.rarity) + typeLabel(best.type)
                + (deck == null ? "" : "；牌组 " + deck.attacks + " 攻/" + deck.skills
                        + " 技/" + deck.powers + " 能") + "）",
                confidence, Verdict.PREFER, Tier.L0, CARD_BASIS, CARD_UNKNOWNS);
    }

    /** A4: one visible next node of the map. */
    public static final class MapChoice {
        public final int row;
        public final int col;
        public final String kind;
        /** Room kinds reachable one row further; null/empty means "no further information". */
        public final String[] nextKinds;
        /** Observed average fight turns for this room kind this run; -1 when unknown. */
        public final int estTurns;
        /** Observed average solver time in ms; -1 when unknown. */
        public final long estMs;

        public MapChoice(int row, int col, String kind) {
            this(row, col, kind, null, -1, -1L);
        }

        public MapChoice(int row, int col, String kind, String[] nextKinds) {
            this(row, col, kind, nextKinds, -1, -1L);
        }

        public MapChoice(int row, int col, String kind, String[] nextKinds,
                         int estTurns, long estMs) {
            this.row = row;
            this.col = col;
            this.kind = kind == null ? "未知" : kind;
            this.nextKinds = nextKinds;
            this.estTurns = estTurns;
            this.estMs = estMs;
        }

        public String label() {
            return "第 " + (row + 1) + " 层 第 " + (col + 1) + " 列";
        }
    }

    public static final class MapDecision {
        public final MapChoice choice;
        public final String reason;
        public final int confidence;
        public final Verdict verdict;
        public final Tier tier;
        public final String basis;
        public final String unknowns;
        public final InfoSet infoSet;

        MapDecision(MapChoice choice, String reason, int confidence, Verdict verdict, Tier tier,
                    String basis, String unknowns) {
            this(choice, reason, confidence, verdict, tier, basis, unknowns, InfoSet.VISIBLE);
        }

        MapDecision(MapChoice choice, String reason, int confidence, Verdict verdict, Tier tier,
                    String basis, String unknowns, InfoSet infoSet) {
            this.choice = choice;
            this.reason = reason;
            this.confidence = confidence;
            this.verdict = verdict;
            this.tier = tier;
            this.basis = basis;
            this.unknowns = unknowns;
            this.infoSet = infoSet == null ? InfoSet.VISIBLE : infoSet;
        }
    }

    /**
     * A4: rank the nodes actually reachable from the current map position. Only the visible next
     * row is scored -- no seed, no future room contents, no save-scum (the same information rule as
     * the reference project).
     */
    public static MapDecision mapChoice(List<MapChoice> choices, int hp, int maxHp, int gold) {
        if (choices == null || choices.isEmpty()) {
            return new MapDecision(null, "没有可走的节点", 0, Verdict.NO_ADVICE, Tier.L0,
                    MAP_BASIS, MAP_UNKNOWNS);
        }
        double hpPct = maxHp <= 0 ? 1.0 : Math.max(0.0, Math.min(1.0, hp / (double) maxHp));
        MapChoice best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        MapChoice second = null;
        double secondScore = Double.NEGATIVE_INFINITY;
        for (MapChoice c : choices) {
            if (c == null) {
                continue;
            }
            double s = nodeScore(c.kind, hpPct, gold);
            // E. One-row lookahead: a node that opens a rest/shop is worth more than a dead end,
            // and a node that only opens elites at low HP is worth less. Weighted below its own
            // kind so the visible next room still decides the step.
            if (c.nextKinds != null && c.nextKinds.length > 0) {
                double bestNext = Double.NEGATIVE_INFINITY;
                for (String k : c.nextKinds) {
                    bestNext = Math.max(bestNext, nodeScore(k, hpPct, gold));
                }
                if (bestNext > Double.NEGATIVE_INFINITY) {
                    s += 0.25 * bestNext;
                }
            }
            if (s > bestScore) {
                second = best;
                secondScore = bestScore;
                best = c;
                bestScore = s;
            } else if (s > secondScore) {
                second = c;
                secondScore = s;
            }
        }
        if (best == null) {
            return new MapDecision(null, "没有可走的节点", 0, Verdict.NO_ADVICE, Tier.L0,
                    MAP_BASIS, MAP_UNKNOWNS);
        }
        double gap = second == null ? bestScore : Math.max(0, bestScore - secondScore);
        if (second != null && gap < MAP_TIE_GAP) {
            // 2.0.1 (user): near-equal routes prefer the room kind whose fights actually ended
            // sooner this run, then the one that took less solver time. The next encounter is still
            // unknown; this is a same-kind historical estimate, not a lookahead.
            MapChoice cheaper = cheaper(best, second);
            if (cheaper == null) {
                return new MapDecision(null, best.kind + " 与 " + second.kind + " 差异不显著", 50,
                        Verdict.INDISTINGUISHABLE, Tier.L0, MAP_BASIS, MAP_UNKNOWNS);
            }
            best = cheaper;
            gap = MAP_TIE_GAP;
        }
        int confidence = (int) Math.max(50, Math.min(90, 55 + gap * 10));
        return new MapDecision(best, "HP " + Math.round(hpPct * 100)
                + "%，金币 " + gold + costText(best), confidence, Verdict.PREFER, Tier.L0,
                MAP_BASIS, MAP_UNKNOWNS);
    }

    /** Fewer predicted turns wins; on a tie, less solver time. Null when neither is known. */
    public static MapChoice cheaper(MapChoice a, MapChoice b) {
        if (a == null || b == null) {
            return null;
        }
        if (a.estTurns > 0 && b.estTurns > 0 && a.estTurns != b.estTurns) {
            return a.estTurns < b.estTurns ? a : b;
        }
        if (a.estTurns > 0 && b.estTurns > 0 && a.estMs > 0 && b.estMs > 0
                && a.estMs != b.estMs) {
            return a.estMs < b.estMs ? a : b;
        }
        return null;
    }

    static String costText(MapChoice c) {
        if (c == null || c.estTurns <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder("；预计 ").append(c.estTurns).append(" 回合");
        if (c.estMs > 0) {
            sb.append("，计算 ").append(String.format(java.util.Locale.ROOT, "%.1f",
                    c.estMs / 1000.0)).append("s");
        }
        return sb.toString();
    }

    /** Public seam for path previews (same weights the one-row map advice uses). */
    public static double mapNodeScore(String kind, double hpPct, int gold) {
        return nodeScore(kind, hpPct, gold);
    }

    static double nodeScore(String kind, double hpPct, int gold) {
        if ("休息".equals(kind)) {
            return hpPct < 0.55 ? 3.0 : hpPct < 0.75 ? 1.5 : 0.5;
        }
        if ("商店".equals(kind)) {
            return gold >= 150 ? 2.0 : gold >= 90 ? 1.2 : 0.2;
        }
        if ("精英".equals(kind)) {
            return hpPct >= 0.75 ? 2.0 : hpPct >= 0.55 ? 0.2 : -3.0;
        }
        if ("宝箱".equals(kind)) {
            return 2.5;
        }
        if ("事件".equals(kind)) {
            return hpPct >= 0.5 ? 1.2 : 0.3;
        }
        return 1.0;
    }

    /**
     * Campfire: rest vs smith, from visible HP and the options the fire actually offers. Card-level
     * upgrade choice is deliberately NOT attempted here (it needs the deck and the upgrade deltas);
     * the hint says which action, not which card.
     */
    public static RoomDecision campfire(int hp, int maxHp, boolean canRest, boolean canSmith) {
        return campfire(hp, maxHp, canRest, canSmith, null);
    }

    /** 2.0.1: with the deck in hand, a smith recommendation also names the best upgrade target. */
    public static RoomDecision campfire(int hp, int maxHp, boolean canRest, boolean canSmith,
                                        List<AbstractCard> deck) {
        double hpPct = maxHp <= 0 ? 1.0 : Math.max(0.0, Math.min(1.0, hp / (double) maxHp));
        int pct = (int) Math.round(hpPct * 100);
        String up = canSmith ? bestUpgrade(deck) : null;
        String upText = up == null ? "" : "；优先升级 " + up;
        if (!canRest && !canSmith) {
            return new RoomDecision(null, "没有可用的篝火选项", 0, Verdict.NO_ADVICE, Tier.L0,
                    FIRE_BASIS, FIRE_UNKNOWNS);
        }
        if (canRest && !canSmith) {
            return new RoomDecision("休息", "只能休息；HP " + pct + "%",
                    hpPct < 0.5 ? 80 : 65, Verdict.PREFER, Tier.L0, FIRE_BASIS, FIRE_UNKNOWNS);
        }
        if (!canRest) {
            return new RoomDecision("升级", "只能升级；HP " + pct + "%" + upText, 60,
                    Verdict.PREFER, Tier.L0, FIRE_BASIS, FIRE_UNKNOWNS);
        }
        if (hpPct < 0.50) {
            return new RoomDecision("休息", "HP " + pct + "%，先把血线拉回来",
                    hpPct < 0.35 ? 85 : 75, Verdict.PREFER, Tier.L0, FIRE_BASIS, FIRE_UNKNOWNS);
        }
        if (hpPct >= 0.75) {
            return new RoomDecision("升级", "HP " + pct + "%，升级的长期收益更高" + upText, 70,
                    Verdict.PREFER, Tier.L0, FIRE_BASIS, FIRE_UNKNOWNS);
        }
        return new RoomDecision(null, "HP " + pct + "%，休息与升级都合理" + upText, 50,
                Verdict.INDISTINGUISHABLE, Tier.L0, FIRE_BASIS, FIRE_UNKNOWNS);
    }

    /**
     * The card whose upgrade changes the most raw output per unit of energy. Deliberately shallow:
     * it compares the engine's own upgraded copy, so mod cards with text-only upgrades fall back to
     * the next candidate instead of being guessed. Null when nothing is worth calling out.
     */
    static String bestUpgrade(List<AbstractCard> deck) {
        if (deck == null) {
            return null;
        }
        double best = 0.6;
        String name = null;
        for (AbstractCard c : deck) {
            if (c == null || !c.canUpgrade()) {
                continue;
            }
            try {
                AbstractCard u = c.makeCopy();
                u.upgrade();
                double delta = (u.baseDamage - c.baseDamage) * 0.6
                        + (u.baseBlock - c.baseBlock) * 0.5
                        + (u.baseMagicNumber - c.baseMagicNumber) * 0.4
                        - (u.cost - c.cost) * 1.5;
                if (delta > best) {
                    best = delta;
                    name = u.name;
                }
            } catch (Throwable ignored) {
                // a mod card whose copy/upgrade throws is simply not a candidate
            }
        }
        return name;
    }

    /**
     * Shop: purge first when the deck has a real target and the purse covers it; otherwise buy the
     * best affordable card that the sandbox table actually covers. Relics and potions are not
     * scored (no evidence), so they are never recommended.
     */
    public static RoomDecision shop(int gold, int purgeCost, boolean purgeWorth,
                                    int purgeTargets, List<Purchase> purchases) {
        Purchase best = null;
        Purchase second = null;
        if (purchases != null) {
            for (Purchase p : purchases) {
                if (p == null || p.price <= 0 || p.price > gold || p.score <= 0) {
                    continue;
                }
                if (best == null || p.score > best.score) {
                    second = best;
                    best = p;
                } else if (second == null || p.score > second.score) {
                    second = p;
                }
            }
        }
        // F. A clearly strong, affordable card now outranks deletion. The old order always purged,
        // which is why the shop felt tone-deaf when a measured upgrade card was on the shelf.
        if (purgeWorth && purgeCost > 0 && gold >= purgeCost
                && (best == null || best.score < 12.0)) {
            return new RoomDecision("删牌", "金币 " + gold + "，删牌 " + purgeCost
                    + "；牌组里可删的诅咒/基础攻击 " + purgeTargets + " 张", 75,
                    Verdict.PREFER, Tier.L0, SHOP_BASIS, SHOP_UNKNOWNS);
        }
        if (best == null) {
            if (purchases == null || purchases.isEmpty()) {
                return new RoomDecision(null, "没有可评估的商品（基准表未覆盖）", 0,
                        Verdict.NO_ADVICE, Tier.L0, SHOP_BASIS, SHOP_UNKNOWNS);
            }
            return new RoomDecision(null, "没有值得买且买得起的牌，建议攒钱；金币 " + gold, 60,
                    Verdict.PREFER, Tier.L0, SHOP_BASIS, SHOP_UNKNOWNS);
        }
        if (second != null && best.score - second.score < 0.5) {
            return new RoomDecision(null, best.label + " 与 " + second.label
                    + " 差异不显著；金币 " + gold, 50, Verdict.INDISTINGUISHABLE,
                    best.tier, SHOP_BASIS, SHOP_UNKNOWNS);
        }
        int confidence = (int) Math.max(55, Math.min(80, 55 + (best.score
                - (second == null ? 0 : second.score)) * 3));
        return new RoomDecision(best.label, best.price + " 金币",
                confidence, Verdict.PREFER, best.tier, SHOP_BASIS, SHOP_UNKNOWNS);
    }

    /** Gate seam: the raw card score, so tests can compare deck/act variants directly. */
    public static double scoreOf(AbstractCard c, DeckSummary deck, int act) {
        return score(c, deck, act);
    }

    static double score(AbstractCard c, DeckSummary deck) {
        return score(c, deck, 0);
    }

    static double score(AbstractCard c, DeckSummary deck, int act) {
        if (c.type == AbstractCard.CardType.CURSE || c.type == AbstractCard.CardType.STATUS) {
            return -1000;
        }
        double s = 0;
        if (c.rarity == AbstractCard.CardRarity.RARE) {
            s += 4.0;
        } else if (c.rarity == AbstractCard.CardRarity.UNCOMMON) {
            s += 2.5;
        } else if (c.rarity == AbstractCard.CardRarity.SPECIAL) {
            s += 2.0;
        } else if (c.rarity == AbstractCard.CardRarity.COMMON) {
            s += 1.0;
        }
        if (c.type == AbstractCard.CardType.POWER) {
            s += 2.0;
        } else if (c.type == AbstractCard.CardType.ATTACK) {
            s += 0.5;
        } else if (c.type == AbstractCard.CardType.SKILL) {
            s += 0.3;
        }
        s += Math.max(0, c.baseDamage) / 10.0;
        s += Math.max(0, c.baseBlock) / 10.0;
        s += Math.max(0, c.baseMagicNumber) / 10.0;
        if (c.cost == 0) {
            s += 0.5;
        } else if (c.cost >= 3) {
            s -= 0.2;
        }
        if (c.upgraded) {
            s += 0.3;
        }
        if (deck != null) {
            if (c.type == AbstractCard.CardType.POWER && deck.powers < 2) {
                s += 1.0;
            }
            if (c.type == AbstractCard.CardType.ATTACK && deck.attacks > 12) {
                s -= 0.3;
            }
            if (c.type == AbstractCard.CardType.SKILL && deck.skills > 15) {
                s -= 0.2;
            }
            // B. Deck awareness: the third copy is a real cost, and a deck whose curve is already
            // saturated should not receive another card of the same weight.
            int same = 0;
            if (c.cardID != null && deck.copies != null) {
                Integer n = deck.copies.get(c.cardID);
                same = n == null ? 0 : n;
            }
            if (same >= 3) {
                s -= 2.5;
            } else if (same == 2) {
                s -= 1.0;
            } else if (same == 1) {
                s -= 0.3;
            }
            if (deck.avgCost > 0 && deck.avgCost < 1.3 && c.cost >= 2) {
                s += 0.5;
            }
            if (deck.avgCost > 2.0 && c.cost >= 0 && c.cost <= 1) {
                s += 0.4;
            }
            if (deck.cards >= 32 && c.type != AbstractCard.CardType.POWER
                    && c.rarity == AbstractCard.CardRarity.COMMON) {
                s -= 0.4;
            }
            if (c.type == AbstractCard.CardType.ATTACK && deck.cards > 0
                    && deck.attacks * 2 > deck.cards) {
                s -= 0.5;
            }
        }
        // Community usage is a small prior (2.0.1): it nudges the ranking, never decides alone.
        if (c.cardID != null) {
            s += MetricsBridge.usageBonus(c.cardID, c.upgraded);
        }
        // C. Act context: act 1 wants front-loaded damage; later acts want scaling.
        if (act == 1) {
            if (c.type == AbstractCard.CardType.ATTACK) {
                s += 0.3;
            } else if (c.type == AbstractCard.CardType.POWER) {
                s -= 0.2;
            }
        } else if (act >= 2 && c.type == AbstractCard.CardType.POWER) {
            s += act >= 3 ? 0.5 : 0.3;
        }
        return s;
    }

    static String rarityLabel(AbstractCard.CardRarity r) {
        if (r == AbstractCard.CardRarity.RARE) {
            return "罕见";
        }
        if (r == AbstractCard.CardRarity.UNCOMMON) {
            return "少见";
        }
        if (r == AbstractCard.CardRarity.SPECIAL) {
            return "特殊";
        }
        return "普通";
    }

    static String typeLabel(AbstractCard.CardType t) {
        if (t == AbstractCard.CardType.ATTACK) {
            return "攻击";
        }
        if (t == AbstractCard.CardType.POWER) {
            return "能力";
        }
        if (t == AbstractCard.CardType.SKILL) {
            return "技能";
        }
        return "其他";
    }
}
