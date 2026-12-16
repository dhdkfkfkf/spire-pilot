package spirepilot.venture;

/**
 * 2.0.28: structural deck portrait used by DeckAnalyzer for dynamic card-reward adjustment.
 *
 * <p>This is intentionally built from observable card facts (types, costs, base numbers, flags and
 * duplicate counts), not from a per-card scoring table. Unknown/mod card effects remain unknown;
 * the profile only summarizes what the actual deck objects prove.
 */
public final class DeckProfile {
    public final DeckSummary summary;
    public final int cards;
    public final int attacks;
    public final int skills;
    public final int powers;
    public final int curses;
    public final int statuses;
    /** Basic Strike/Defend-style cards; useful for removal value without a card-name table. */
    public final int basicCards;
    public final double attackRatio;
    public final double skillRatio;
    public final double powerRatio;
    public final int blockCards;
    public final int drawCards;
    public final int exhaustCards;
    public final int zeroCostCards;
    public final int highCostCards;
    public final double avgCost;

    DeckProfile(DeckSummary summary, int cards, int attacks, int skills, int powers, int curses,
                int statuses, int basicCards, int blockCards, int drawCards, int exhaustCards,
                int zeroCostCards, int highCostCards) {
        this.summary = summary;
        this.cards = cards;
        this.attacks = attacks;
        this.skills = skills;
        this.powers = powers;
        this.curses = curses;
        this.statuses = statuses;
        this.basicCards = basicCards;
        this.attackRatio = cards <= 0 ? 0.0 : attacks / (double) cards;
        this.skillRatio = cards <= 0 ? 0.0 : skills / (double) cards;
        this.powerRatio = cards <= 0 ? 0.0 : powers / (double) cards;
        this.blockCards = blockCards;
        this.drawCards = drawCards;
        this.exhaustCards = exhaustCards;
        this.zeroCostCards = zeroCostCards;
        this.highCostCards = highCostCards;
        this.avgCost = summary == null ? 0.0 : summary.avgCost;
    }

    public boolean hasBlockShortage() {
        return cards > 0 && blockCards * 4 < cards;
    }

    public int copiesOf(String cardId) {
        if (cardId == null || summary == null || summary.copies == null) {
            return 0;
        }
        Integer n = summary.copies.get(cardId);
        return n == null ? 0 : n.intValue();
    }

    public String describe() {
        return cards + " 张（攻击 " + Math.round(attackRatio * 100) + "% / 技能 "
                + Math.round(skillRatio * 100) + "% / 能力 " + Math.round(powerRatio * 100)
                + "%，基础牌 " + basicCards + "，格挡牌 " + blockCards + "，过牌牌 " + drawCards
                + "，消耗牌 " + exhaustCards + "，平均费 "
                + String.format(java.util.Locale.ROOT, "%.1f", avgCost) + "）";
    }
}
