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

    public static final class Decision {
        /** The recommended card, or null for "skip". */
        public final AbstractCard choice;
        public final String reason;
        /** 0..100; how far the best option is ahead of the runner-up. */
        public final int confidence;

        Decision(AbstractCard choice, String reason, int confidence) {
            this.choice = choice;
            this.reason = reason;
            this.confidence = confidence;
        }

        public boolean isSkip() {
            return choice == null;
        }
    }

    private VentureAdvisor() {
    }

    public static Decision cardReward(List<AbstractCard> options, DeckSummary deck) {
        if (options == null || options.isEmpty()) {
            return new Decision(null, "没有可选卡牌", 0);
        }
        AbstractCard best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        AbstractCard second = null;
        double secondScore = Double.NEGATIVE_INFINITY;
        for (AbstractCard c : options) {
            if (c == null) {
                continue;
            }
            double s = score(c, deck);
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
            return new Decision(null, "没有值得拿的牌", 70);
        }
        double gap = second == null ? bestScore : Math.max(0, bestScore - secondScore);
        int confidence = (int) Math.max(50, Math.min(95, 55 + gap * 8));
        return new Decision(best, best.name + (best.upgraded ? "+" : "")
                + "（" + rarityLabel(best.rarity) + typeLabel(best.type)
                + (deck == null ? "" : "；牌组 " + deck.attacks + " 攻/" + deck.skills
                        + " 技/" + deck.powers + " 能") + "）",
                confidence);
    }

    /** A4: one visible next node of the map. */
    public static final class MapChoice {
        public final int row;
        public final int col;
        public final String kind;

        public MapChoice(int row, int col, String kind) {
            this.row = row;
            this.col = col;
            this.kind = kind == null ? "未知" : kind;
        }

        public String label() {
            return "第 " + (row + 1) + " 层 第 " + (col + 1) + " 列";
        }
    }

    public static final class MapDecision {
        public final MapChoice choice;
        public final String reason;
        public final int confidence;

        MapDecision(MapChoice choice, String reason, int confidence) {
            this.choice = choice;
            this.reason = reason;
            this.confidence = confidence;
        }
    }

    /**
     * A4: rank the nodes actually reachable from the current map position. Only the visible next
     * row is scored -- no seed, no future room contents, no save-scum (the same information rule as
     * the reference project).
     */
    public static MapDecision mapChoice(List<MapChoice> choices, int hp, int maxHp, int gold) {
        if (choices == null || choices.isEmpty()) {
            return new MapDecision(null, "没有可走的节点", 0);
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
            return new MapDecision(null, "没有可走的节点", 0);
        }
        double gap = second == null ? bestScore : Math.max(0, bestScore - secondScore);
        int confidence = (int) Math.max(50, Math.min(90, 55 + gap * 10));
        return new MapDecision(best, best.kind + "；HP " + Math.round(hpPct * 100)
                + "%，金币 " + gold, confidence);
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

    static double score(AbstractCard c, DeckSummary deck) {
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
