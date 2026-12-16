package spirepilot.venture;

import com.google.gson.Gson;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.helpers.CardLibrary;
import spirepilot.util.Log;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 2.0.28: verified card-prior resources, kept separate from benchmark and Metrics evidence.
 *
 * <p>The first resource is the Ironclad tier-list prior. Its card IDs are validated against the
 * live {@link CardLibrary}; null/unknown/duplicate entries are retained in {@link #unresolvedIds()}
 * instead of being silently dropped. A card that is not in this prior table is still a valid
 * candidate — callers mark it as missing-prior/unknown rather than inventing a score.
 */
public final class CardPriorTable {

    private static final String RED_RESOURCE = "/spirepilot-card-priors-red.json";
    private static final String GREEN_RESOURCE = "/spirepilot-card-priors-green.json";
    private static final String BLUE_RESOURCE = "/spirepilot-card-priors-blue.json";
    private static final String PURPLE_RESOURCE = "/spirepilot-card-priors-purple.json";
    private static CardPriorTable red;
    private static CardPriorTable green;
    private static CardPriorTable blue;
    private static CardPriorTable purple;

    private final String character;
    private final String characterName;
    private final Map<String, CardPrior> priors;
    private final List<String> unresolvedIds;
    private final int rawEntries;

    private CardPriorTable(String character, String characterName, Map<String, CardPrior> priors,
                           List<String> unresolvedIds, int rawEntries) {
        this.character = character == null ? "" : character;
        this.characterName = characterName == null ? "" : characterName;
        this.priors = Collections.unmodifiableMap(priors);
        this.unresolvedIds = Collections.unmodifiableList(unresolvedIds);
        this.rawEntries = rawEntries;
    }

    /** Lazy, shared Ironclad prior table. */
    public static synchronized CardPriorTable red() {
        if (red == null) {
            red = load(RED_RESOURCE, "IRONCLAD");
        }
        return red;
    }

    /** Optional character resources; absence stays a verified empty table instead of guessing. */
    public static synchronized CardPriorTable forClass(AbstractPlayer.PlayerClass playerClass) {
        if (playerClass == null) {
            return red();
        }
        switch (playerClass) {
            case IRONCLAD:
                return red();
            case THE_SILENT:
                if (green == null) {
                    green = loadOptional(GREEN_RESOURCE, "THE_SILENT");
                }
                return green;
            case DEFECT:
                if (blue == null) {
                    blue = loadOptional(BLUE_RESOURCE, "DEFECT");
                }
                return blue;
            case WATCHER:
                if (purple == null) {
                    purple = loadOptional(PURPLE_RESOURCE, "WATCHER");
                }
                return purple;
            default:
                return empty();
        }
    }

    /** Test seam: forget the cached resources so a gate can reload them. */
    public static synchronized void resetForTest() {
        red = null;
        green = null;
        blue = null;
        purple = null;
    }

    /**
     * Character-scoped entry point. A character only gets its own verified resource; a missing
     * resource (or a Mod/custom character) falls back to the empty table, never to red priors.
     */
    public static CardPriorTable forPlayer(AbstractPlayer player) {
        if (player == null) {
            return red();
        }
        try {
            String name = player.getClass().getName();
            if ("com.megacrit.cardcrawl.characters.Ironclad".equals(name)) {
                return red();
            }
            if ("com.megacrit.cardcrawl.characters.TheSilent".equals(name)) {
                return forClass(AbstractPlayer.PlayerClass.THE_SILENT);
            }
            if ("com.megacrit.cardcrawl.characters.Defect".equals(name)) {
                return forClass(AbstractPlayer.PlayerClass.DEFECT);
            }
            if ("com.megacrit.cardcrawl.characters.Watcher".equals(name)) {
                return forClass(AbstractPlayer.PlayerClass.WATCHER);
            }
            if (name.startsWith("com.megacrit.cardcrawl.characters.")) {
                return forClass(player.chosenClass);
            }
        } catch (Throwable ignored) {
            // fall through to the empty table: never apply one character's priors to another
        }
        return empty();
    }

    public static CardPriorTable empty() {
        return new CardPriorTable("", "", new LinkedHashMap<String, CardPrior>(),
                new ArrayList<String>(), 0);
    }

    /** The prior for a card id, or null when the card has no prior (unknown, not zero). */
    public CardPrior priorFor(String cardId) {
        if (cardId == null) {
            return null;
        }
        return priors.get(cardId);
    }

    public boolean hasPrior(String cardId) {
        return cardId != null && priors.containsKey(cardId);
    }

    public int rawEntries() {
        return rawEntries;
    }

    public int resolvedCount() {
        return priors.size();
    }

    public List<String> unresolvedIds() {
        return unresolvedIds;
    }

    public String character() {
        return character;
    }

    public String characterName() {
        return characterName;
    }

    /** True when the live CardLibrary actually knows this card id. */
    public static boolean isKnownCardId(String cardId) {
        if (cardId == null || cardId.isEmpty()) {
            return false;
        }
        try {
            Map<String, com.megacrit.cardcrawl.cards.AbstractCard> cards = CardLibrary.cards;
            return cards != null && cards.containsKey(cardId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static CardPriorTable load(String resource, String expectedCharacter) {
        InputStream in = CardPriorTable.class.getResourceAsStream(resource);
        if (in == null) {
            Log.warn("card priors: resource missing: " + resource);
            return empty();
        }
        try {
            Root root = new Gson().fromJson(
                    new InputStreamReader(in, StandardCharsets.UTF_8), Root.class);
            if (root != null && root.character != null && !root.character.isEmpty()
                    && expectedCharacter != null
                    && !expectedCharacter.equalsIgnoreCase(root.character.trim())) {
                Log.warn("card priors: " + resource + " declares character=" + root.character
                        + " but expected " + expectedCharacter + "; refusing the mismatch");
                return empty();
            }
            return fromRoot(root, resource);
        } catch (Throwable t) {
            Log.warn("card priors: cannot parse " + resource + ": " + t);
            return empty();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
                // read-only resource close
            }
        }
    }

    private static CardPriorTable loadOptional(String resource, String expectedCharacter) {
        if (CardPriorTable.class.getResource(resource) == null) {
            Log.info("card priors: optional resource absent: " + resource
                    + " character=" + expectedCharacter + " (using empty priors)");
            return empty();
        }
        return load(resource, expectedCharacter);
    }

    private static CardPriorTable fromRoot(Root root, String source) {
        if (root == null) {
            return empty();
        }
        Map<String, CardPrior> map = new LinkedHashMap<String, CardPrior>();
        List<String> unresolved = new ArrayList<String>();
        int raw = 0;
        if (root.cards != null) {
            for (Entry entry : root.cards) {
                raw++;
                if (entry == null || entry.cardId == null || entry.cardId.trim().isEmpty()) {
                    unresolved.add("missing-id:" + (entry == null ? "null" : entry.nameZh));
                    continue;
                }
                String id = entry.cardId.trim();
                if (!isKnownCardId(id)) {
                    unresolved.add("unknown-id:" + id);
                    continue;
                }
                if (map.containsKey(id)) {
                    unresolved.add("duplicate-id:" + id);
                    continue;
                }
                map.put(id, new CardPrior(id, entry.nameZh, entry.nameEn, entry.tier,
                        entry.priorScore));
            }
        }
        if (!unresolved.isEmpty()) {
            Log.warn("card priors: " + source + " has " + unresolved.size()
                    + " unresolved entries: " + unresolved);
        }
        Log.info("card priors: loaded " + map.size() + "/" + raw + " from " + source
                + " character=" + (root.character == null ? "?" : root.character));
        return new CardPriorTable(root.character, root.characterName, map, unresolved, raw);
    }

    private static final class Root {
        int schemaVersion;
        String dataset;
        String character;
        String characterName;
        List<Entry> cards;
    }

    private static final class Entry {
        String cardId;
        String nameZh;
        String nameEn;
        String tier;
        double priorScore;
    }
}
