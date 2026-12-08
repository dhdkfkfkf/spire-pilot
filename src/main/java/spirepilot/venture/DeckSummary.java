package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;

import java.util.List;

/**
 * A1 (venture advisor): the few deck facts a reward decision needs. Deliberately tiny -- the real
 * evaluation is the combat sandbox (A3); this is the explanation the panel can show today.
 */
public final class DeckSummary {
    public final int cards;
    public final int attacks;
    public final int skills;
    public final int powers;
    public final int curses;
    public final int statuses;
    public final double avgCost;
    /** Copies of each card id in the deck; a third copy is a real deck-building cost. */
    public final java.util.Map<String, Integer> copies;
    public final int cost0;
    public final int cost1;
    public final int cost2;

    private DeckSummary(int cards, int attacks, int skills, int powers, int curses, int statuses,
                        double avgCost, java.util.Map<String, Integer> copies,
                        int cost0, int cost1, int cost2) {
        this.cards = cards;
        this.attacks = attacks;
        this.skills = skills;
        this.powers = powers;
        this.curses = curses;
        this.statuses = statuses;
        this.avgCost = avgCost;
        this.copies = copies;
        this.cost0 = cost0;
        this.cost1 = cost1;
        this.cost2 = cost2;
    }

    public static DeckSummary of(List<AbstractCard> deck) {
        int cards = 0;
        int attacks = 0;
        int skills = 0;
        int powers = 0;
        int curses = 0;
        int statuses = 0;
        double costSum = 0;
        int costN = 0;
        int cost0 = 0;
        int cost1 = 0;
        int cost2 = 0;
        java.util.Map<String, Integer> copies = new java.util.HashMap<String, Integer>();
        if (deck != null) {
            for (AbstractCard c : deck) {
                if (c == null) {
                    continue;
                }
                ++cards;
                if (c.type == AbstractCard.CardType.ATTACK) {
                    ++attacks;
                } else if (c.type == AbstractCard.CardType.SKILL) {
                    ++skills;
                } else if (c.type == AbstractCard.CardType.POWER) {
                    ++powers;
                } else if (c.type == AbstractCard.CardType.CURSE) {
                    ++curses;
                } else if (c.type == AbstractCard.CardType.STATUS) {
                    ++statuses;
                }
                if (c.cost >= 0) {
                    costSum += c.cost;
                    ++costN;
                }
                if (c.cost == 0) {
                    ++cost0;
                } else if (c.cost == 1) {
                    ++cost1;
                } else if (c.cost == 2) {
                    ++cost2;
                }
                if (c.cardID != null) {
                    Integer n = copies.get(c.cardID);
                    copies.put(c.cardID, n == null ? 1 : n + 1);
                }
            }
        }
        return new DeckSummary(cards, attacks, skills, powers, curses, statuses,
                costN == 0 ? 0 : costSum / costN, copies, cost0, cost1, cost2);
    }

    public String describe() {
        return cards + " 张（" + attacks + " 攻/" + skills + " 技/" + powers + " 能）";
    }
}
