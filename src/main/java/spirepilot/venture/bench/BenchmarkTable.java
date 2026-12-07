package spirepilot.venture.bench;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * P1: the precomputed evidence table the runtime oracle reads.
 *
 * <p>A live run cannot spawn a synthetic combat (Synthetic refuses it), so A3 is an offline
 * harness: it runs the fixture library at the main menu and writes this table. The runtime advisor
 * only reads entries; a card/act/ascension without an entry is UNKNOWN, not "average".
 *
 * <p>Format (TSV, one line per card/act/ascension):
 * {@code cardId  act  ascension  fights  wins  hpDelta  hpCi  tier}
 */
public final class BenchmarkTable {

    public static final class Entry {
        public final String cardId;
        public final int act;
        public final int ascension;
        public final int fights;
        public final int wins;
        /** The paired control arm's wins; -1 for a legacy row that predates pairing. */
        public final int controlWins;
        public final double hpDelta;
        public final double hpCi;
        public final String tier;

        Entry(String cardId, int act, int ascension, int fights, int wins, int controlWins,
              double hpDelta, double hpCi, String tier) {
            this.cardId = cardId;
            this.act = act;
            this.ascension = ascension;
            this.fights = fights;
            this.wins = wins;
            this.controlWins = controlWins;
            this.hpDelta = hpDelta;
            this.hpCi = hpCi;
            this.tier = tier == null ? "L1a" : tier;
        }

        public double winRate() {
            return fights <= 0 ? 0 : wins / (double) fights;
        }

        /** Paired win-rate difference (candidate - control); legacy rows fall back to winRate. */
        public double winDelta() {
            if (fights <= 0) {
                return 0;
            }
            return controlWins < 0 ? winRate() : (wins - controlWins) / (double) fights;
        }

        /**
         * An explicit, documented preference: PAIRED win-rate delta first, then HP cost. The table
         * still carries both components, so the UI/telemetry can show them instead of the composite.
         */
        public double preferenceScore() {
            return winDelta() * 100.0 - Math.max(0, hpDelta) * 0.5 - Math.max(0, hpCi) * 0.2;
        }
    }

    /** Explicit constructor for callers that build evidence in code (gates, future tools). */
    public static Entry entry(String cardId, int act, int ascension, int fights, int wins,
                              int controlWins, double hpDelta, double hpCi, String tier) {
        return new Entry(cardId, act, ascension, fights, wins, controlWins, hpDelta, hpCi, tier);
    }

    private final Map<String, Entry> entries;

    private BenchmarkTable(Map<String, Entry> entries) {
        this.entries = entries;
    }

    public static BenchmarkTable empty() {
        return new BenchmarkTable(new LinkedHashMap<String, Entry>());
    }

    public int size() {
        return entries.size();
    }

    /** Distinct acts covered by this table, for a coverage gate (red is meant to cover 1-3). */
    public java.util.Set<Integer> acts() {
        java.util.LinkedHashSet<Integer> out = new java.util.LinkedHashSet<Integer>();
        for (Entry e : entries.values()) {
            out.add(e.act);
        }
        return out;
    }

    /** Does any row carry this evidence tier? Used to keep a "large sample" claim honest. */
    public boolean hasTier(String tier) {
        if (tier == null) {
            return false;
        }
        for (Entry e : entries.values()) {
            if (tier.equalsIgnoreCase(e.tier)) {
                return true;
            }
        }
        return false;
    }

    /** Distinct card ids in table order; a coverage gate can evaluate one per profile. */
    public java.util.List<String> cardIds() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<String>();
        for (Entry e : entries.values()) {
            out.add(e.cardId);
        }
        return new java.util.ArrayList<String>(out);
    }

    public Entry get(String cardId, int act, int ascension) {
        if (cardId == null) {
            return null;
        }
        return entries.get(cardId + "|" + act + "|" + ascension);
    }

    public static BenchmarkTable load(InputStream in) {
        Map<String, Entry> map = new LinkedHashMap<String, Entry>();
        if (in != null) {
            try {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    String[] p = line.split("\t");
                    if (p.length < 8) {
                        continue;
                    }
                    try {
                        String card = p[0].trim();
                        int act = Integer.parseInt(p[1].trim());
                        int asc = Integer.parseInt(p[2].trim());
                        int fights = Integer.parseInt(p[3].trim());
                        int wins = Integer.parseInt(p[4].trim());
                        // 9 columns: paired. 8 columns: a legacy row (controlWins unknown).
                        int controlWins = p.length >= 9 ? Integer.parseInt(p[5].trim()) : -1;
                        int hpAt = p.length >= 9 ? 6 : 5;
                        int ciAt = hpAt + 1;
                        int tierAt = ciAt + 1;
                        double hp = Double.parseDouble(p[hpAt].trim());
                        double ci = Double.parseDouble(p[ciAt].trim());
                        String tier = p[tierAt].trim();
                        map.put(card + "|" + act + "|" + asc,
                                new Entry(card, act, asc, fights, wins, controlWins, hp, ci, tier));
                    } catch (NumberFormatException ignored) {
                        // a malformed line is skipped, never guessed
                    }
                }
            } catch (Throwable ignored) {
                return empty();
            }
        }
        return new BenchmarkTable(map);
    }

    /** The shipped table for one profile. Missing resource => empty => the oracle is unavailable. */
    public static BenchmarkTable loadResource(String path) {
        try {
            InputStream in = BenchmarkTable.class.getResourceAsStream(path);
            return load(in);
        } catch (Throwable t) {
            return empty();
        }
    }

    /** The vanilla Ironclad table. */
    public static BenchmarkTable loadDefault() {
        return loadResource("/spirepilot-bench.tsv");
    }

    public static String format(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }
}
