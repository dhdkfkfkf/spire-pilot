package spirepilot.venture.bench;

/**
 * P1: the fixed deck archetypes the offline harness pairs with fixtures. Vanilla only at first;
 * a mod card outside these decks has no table entry and therefore no advice.
 */
public final class BenchmarkDecks {

    private BenchmarkDecks() {
    }

    /** The Ironclad starting deck, the neutral control for act 1. */
    public static final String[] ACT1_BASE = {
            "Strike_R", "Strike_R", "Strike_R", "Strike_R", "Strike_R",
            "Defend_R", "Defend_R", "Defend_R", "Defend_R", "Bash"
    };

    /** Silent starting deck. */
    public static final String[] SILENT_BASE = {
            "Strike_G", "Strike_G", "Strike_G", "Strike_G", "Strike_G",
            "Defend_G", "Defend_G", "Defend_G", "Defend_G", "Defend_G",
            "Neutralize", "Survivor"
    };

    /** Defect starting deck. */
    public static final String[] DEFECT_BASE = {
            "Strike_B", "Strike_B", "Strike_B", "Strike_B",
            "Defend_B", "Defend_B", "Defend_B", "Defend_B",
            "Zap", "Dualcast"
    };

    /** Watcher starting deck. */
    public static final String[] WATCHER_BASE = {
            "Strike_P", "Strike_P", "Strike_P", "Strike_P",
            "Defend_P", "Defend_P", "Defend_P", "Defend_P",
            "Eruption", "Vigilance"
    };

    /**
     * 字修 (zixiu) starting deck, read from ZixiuCharacter.getStartingDeck(): 4 Jin, 3 Shou, one each
     * of Huo/Mu/Kou/Sen. The IDs use the mod's makeID prefix.
     */
    public static final String[] ZIXIU_STARTER = {
            "zixiu:Jin", "zixiu:Jin", "zixiu:Jin", "zixiu:Jin",
            "zixiu:Shou", "zixiu:Shou", "zixiu:Shou",
            "zixiu:Huo", "zixiu:Mu", "zixiu:Kou", "zixiu:Sen"
    };

    public static String[] with(String[] deck, String card) {
        String[] out = new String[deck.length + 1];
        System.arraycopy(deck, 0, out, 0, deck.length);
        out[deck.length] = card;
        return out;
    }

    public static String[] replaceOne(String[] deck, String target, String card) {
        String[] out = deck.clone();
        for (int i = 0; i < out.length; i++) {
            if (target.equals(out[i])) {
                out[i] = card;
                break;
            }
        }
        return out;
    }
}
