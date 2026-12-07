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

    private DeckSummary(int cards, int attacks, int skills, int powers, int curses, int statuses,
                        double avgCost) {
        this.cards = cards;
        this.attacks = attacks;
        this.skills = skills;
        this.powers = powers;
        this.curses = curses;
        this.statuses = statuses;
        this.avgCost = avgCost;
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
            }
        }
        return new DeckSummary(cards, attacks, skills, powers, curses, statuses,
                costN == 0 ? 0 : costSum / costN);
    }

    public String describe() {
        return cards + " 张（" + attacks + " 攻/" + skills + " 技/" + powers + " 能）";
    }
}
