package spirepilot.venture.bench;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.helpers.CardLibrary;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * P1e: one explicitly supported character/content profile. Vanilla Ironclad and 字修 (zixiu) are
 * first-class; every other mod card falls back to the visible heuristic. This is a bounded list by
 * design -- we do not chase every mod on the workshop.
 */
public final class BenchmarkProfile {

    public final String id;
    /** Resource path the runtime TableOracle loads for this profile. */
    public final String tableResource;
    /** Card class prefix for a mod profile; null means "match the vanilla color". */
    public final String cardPrefix;
    public final AbstractCard.CardColor color;
    /** Colorless cards can appear in any character's rewards; the tables include them. */
    public final boolean includeColorless;
    public final String[] starterDeck;
    public final String[] relics;

    private BenchmarkProfile(String id, String tableResource, String cardPrefix,
                             AbstractCard.CardColor color, boolean includeColorless,
                             String[] starterDeck, String[] relics) {
        this.id = id;
        this.tableResource = tableResource;
        this.cardPrefix = cardPrefix;
        this.color = color;
        this.includeColorless = includeColorless;
        this.starterDeck = starterDeck;
        this.relics = relics;
    }

    public static final BenchmarkProfile VANILLA = new BenchmarkProfile(
            "red", "/spirepilot-bench.tsv", null, AbstractCard.CardColor.RED, true,
            BenchmarkDecks.ACT1_BASE, new String[]{"Burning Blood"});

    public static final BenchmarkProfile GREEN = new BenchmarkProfile(
            "green", "/spirepilot-bench-green.tsv", null, AbstractCard.CardColor.GREEN, true,
            BenchmarkDecks.SILENT_BASE, new String[]{"Ring of the Snake"});

    public static final BenchmarkProfile BLUE = new BenchmarkProfile(
            "blue", "/spirepilot-bench-blue.tsv", null, AbstractCard.CardColor.BLUE, true,
            BenchmarkDecks.DEFECT_BASE, new String[]{"Cracked Core"});

    public static final BenchmarkProfile PURPLE = new BenchmarkProfile(
            "purple", "/spirepilot-bench-purple.tsv", null, AbstractCard.CardColor.PURPLE, true,
            BenchmarkDecks.WATCHER_BASE, new String[]{"Pure Water"});

    public static final BenchmarkProfile ZIXIU = new BenchmarkProfile(
            "zixiu", "/spirepilot-bench-zixiu.tsv", "zixiu.cards.", null, true,
            BenchmarkDecks.ZIXIU_STARTER, new String[]{"zixiu:TuBi"});

    public static BenchmarkProfile byId(String id) {
        if (id == null) {
            return VANILLA;
        }
        if (id.equalsIgnoreCase("zixiu")) {
            return ZIXIU;
        }
        if (id.equalsIgnoreCase("green") || id.equalsIgnoreCase("silent")) {
            return GREEN;
        }
        if (id.equalsIgnoreCase("blue") || id.equalsIgnoreCase("defect")) {
            return BLUE;
        }
        if (id.equalsIgnoreCase("purple") || id.equalsIgnoreCase("watcher")) {
            return PURPLE;
        }
        return VANILLA;
    }

    /** Non-basic, non-curse, non-status cards this profile measures. */
    public List<String> candidates() {
        TreeSet<String> ids = new TreeSet<String>();
        try {
            for (AbstractCard c : CardLibrary.cards.values()) {
                if (c == null) {
                    continue;
                }
                boolean matches;
                if (cardPrefix != null) {
                    matches = c.getClass().getName() != null
                            && c.getClass().getName().startsWith(cardPrefix);
                    matches = matches || (includeColorless
                            && c.color == AbstractCard.CardColor.COLORLESS);
                } else {
                    matches = color != null && c.color == color;
                    matches = matches || (includeColorless
                            && c.color == AbstractCard.CardColor.COLORLESS);
                }
                if (!matches) {
                    continue;
                }
                if (c.type == AbstractCard.CardType.CURSE
                        || c.type == AbstractCard.CardType.STATUS
                        || c.rarity == AbstractCard.CardRarity.BASIC) {
                    continue;
                }
                if (c.cardID != null && !c.cardID.isEmpty()) {
                    ids.add(c.cardID);
                }
            }
        } catch (Throwable ignored) {
            // an unreadable pool yields no candidates
        }
        return new ArrayList<String>(ids);
    }
}
