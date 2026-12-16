package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;

import java.util.ArrayList;
import java.util.List;

/**
 * 2.0.28: build a deck profile and compute a small, explainable deck-fit adjustment for a card.
 *
 * <p>This phase deliberately does not maintain a card-by-card or card-by-deck score table. Fit is
 * derived from observable deck needs (attack/skill/power balance, block/draw density, cost curve,
 * duplicate count, deck bloat) and is only ONE component of the final evaluation. The human/image
 * prior and the existing benchmark/Metrics evidence remain separate sources.
 */
public final class DeckAnalyzer {

    private DeckAnalyzer() {
    }

    public static DeckProfile analyze(List<AbstractCard> deck) {
        DeckSummary summary = DeckSummary.of(deck);
        int basicCards = 0;
        int blockCards = 0;
        int drawCards = 0;
        int exhaustCards = 0;
        int zeroCost = 0;
        int highCost = 0;
        if (deck != null) {
            for (int i = 0; i < deck.size(); i++) {
                AbstractCard c = deck.get(i);
                if (c == null) {
                    continue;
                }
                if (c.rarity == AbstractCard.CardRarity.BASIC) {
                    basicCards++;
                }
                if (safeBaseBlock(c) > 0) {
                    blockCards++;
                }
                if (safeBaseDraw(c) > 0 || safeBaseDiscard(c) > 0) {
                    drawCards++;
                }
                if (isExhaustCard(c)) {
                    exhaustCards++;
                }
                if (c.cost == 0) {
                    zeroCost++;
                } else if (c.cost >= 3) {
                    highCost++;
                }
            }
        }
        return new DeckProfile(summary, summary.cards, summary.attacks, summary.skills,
                summary.powers, summary.curses, summary.statuses, basicCards, blockCards,
                drawCards, exhaustCards, zeroCost, highCost);
    }

    /** Dynamic deck-fit component of a card's final evaluation (clamped to [-1.2, +1.2]). */
    public static double fitAdjust(AbstractCard card, DeckProfile deck, int act) {
        return computeFit(card, deck, act).delta;
    }

    /** Human-readable reasons for the dynamic adjustment. */
    public static String fitNotes(AbstractCard card, DeckProfile deck, int act) {
        return computeFit(card, deck, act).notes;
    }
    /**
     * Small, explainable cost of adding another card when the current deck has no cycle support.
     * This is NOT "cards above N are bad": it only charges when a large deck also has very little
     * draw/discard/exhaust, which is the observable reason a new card would be diluted.
     */
    public static double dilutionCost(DeckProfile deck) {
        if (deck == null || deck.cards <= 0) {
            return 0.0;
        }
        double cycleCards = deck.drawCards + deck.exhaustCards * 0.5;
        double ratio = cycleCards / (double) deck.cards;
        if (deck.cards >= 30 && ratio < 0.12) {
            return 0.20;
        }
        if (deck.cards >= 25 && ratio < 0.10) {
            return 0.12;
        }
        return 0.0;
    }

    private static Fit computeFit(AbstractCard card, DeckProfile deck, int act) {
        if (card == null || deck == null) {
            return new Fit(0.0, "");
        }
        double delta = 0.0;
        List<String> notes = new ArrayList<String>();

        if (card.type == AbstractCard.CardType.ATTACK) {
            if (deck.attackRatio > 0.55) {
                delta -= 0.45;
                notes.add("牌组攻击牌偏多");
            } else if (deck.attackRatio < 0.35) {
                delta += 0.25;
                notes.add("牌组攻击牌偏少");
            }
        }
        if (card.type == AbstractCard.CardType.SKILL) {
            if (safeBaseBlock(card) > 0 && deck.hasBlockShortage()) {
                delta += 0.45;
                notes.add("牌组格挡牌不足");
            }
            if (deck.skillRatio > 0.55) {
                delta -= 0.30;
                notes.add("牌组技能牌偏多");
            }
        }
        if (card.type == AbstractCard.CardType.POWER) {
            if (deck.powers == 0) {
                delta += 0.35;
                notes.add("牌组尚无能力牌");
            } else if (deck.powers >= 4) {
                delta -= 0.20;
                notes.add("牌组能力牌偏多");
            }
        }
        if (safeBaseBlock(card) > 0 && deck.hasBlockShortage()) {
            // Attack cards with block (e.g. Iron Wave) also help a block-starved deck.
            if (card.type != AbstractCard.CardType.SKILL) {
                delta += 0.20;
                notes.add("牌组缺少格挡");
            }
        }
        if (safeBaseDraw(card) > 0 || safeBaseDiscard(card) > 0) {
            if (deck.cards > 0 && deck.drawCards * 5 < deck.cards) {
                delta += 0.35;
                notes.add("牌组过牌/弃牌牌偏少");
            } else if (deck.cards > 0 && deck.drawCards * 5 > deck.cards * 2) {
                delta -= 0.20;
                notes.add("牌组过牌牌偏多");
            }
        }
        if (card.cost >= 3 && deck.cards > 0
                && deck.zeroCostCards + deck.summary.cost1 < deck.cards / 2) {
            delta -= 0.25;
            notes.add("低费牌不足，高费牌拥挤");
        }
        if (card.cost >= 0 && card.cost <= 1 && deck.avgCost > 2.0) {
            delta += 0.15;
            notes.add("牌组费用偏高");
        }
        int copies = deck.copiesOf(card.cardID);
        if (copies >= 3) {
            delta -= 0.60;
            notes.add("同名牌约 3 张");
        } else if (copies == 2) {
            delta -= 0.30;
            notes.add("同名牌已有 2 张");
        } else if (copies == 1) {
            delta -= 0.10;
            notes.add("已有同名牌");
        }
        if (act == 1 && card.type == AbstractCard.CardType.ATTACK && deck.attackRatio < 0.40) {
            delta += 0.15;
            notes.add("首幕需要前期输出");
        } else if (act >= 2 && card.type == AbstractCard.CardType.POWER && deck.powers < 3) {
            delta += 0.10;
            notes.add("后续幕需要成长");
        }
        delta = Math.max(-1.2, Math.min(1.2, delta));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < notes.size(); i++) {
            if (i > 0) {
                sb.append('；');
            }
            sb.append(notes.get(i));
        }
        return new Fit(delta, sb.toString());
    }

    private static boolean isExhaustCard(AbstractCard c) {
        try {
            return c.exhaust || c.exhaustOnUseOnce || c.exhaustOnFire;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int safeBaseBlock(AbstractCard c) {
        try {
            return c.baseBlock;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int safeBaseDraw(AbstractCard c) {
        try {
            return c.baseDraw;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int safeBaseDiscard(AbstractCard c) {
        try {
            return c.baseDiscard;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static final class Fit {
        final double delta;
        final String notes;

        Fit(double delta, String notes) {
            this.delta = delta;
            this.notes = notes == null ? "" : notes;
        }
    }
}
