package spirepilot.venture;

import spirepilot.venture.bench.BenchmarkTable;

import java.util.List;

/**
 * P1: the runtime oracle backed by the offline benchmark table. It is reliable only when the table
 * is non-empty, and it refuses a decision unless EVERY option has an entry for the live act and
 * ascension -- an unknown/mod card is not "average", it is no advice.
 *
 * <p>This is the first real implementation of {@link VentureOracle}. The RNG oracle, if built, is a
 * second implementation behind the same reliability/fusion contract.
 */
public final class TableOracle implements VentureOracle {

    private final BenchmarkTable table;

    public TableOracle(BenchmarkTable table) {
        this.table = table == null ? BenchmarkTable.empty() : table;
    }

    public static TableOracle loadDefault() {
        return new TableOracle(BenchmarkTable.loadDefault());
    }

    private static final java.util.Map<String, TableOracle> CACHE =
            new java.util.HashMap<String, TableOracle>();

    /**
     * P1e: the table follows the character. All four vanilla characters and 字修 have their own
     * table; a card without an entry still makes the decision unavailable.
     */
    public static synchronized TableOracle forPlayer() {
        String id = "red";
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p != null) {
                String cls = p.chosenClass == null ? "" : p.chosenClass.name();
                String type = p.getClass().getName();
                if (type.startsWith("zixiu.") || cls.contains("ZIXIU")) {
                    id = "zixiu";
                } else if (cls.contains("SILENT")) {
                    id = "green";
                } else if (cls.contains("DEFECT")) {
                    id = "blue";
                } else if (cls.contains("WATCHER")) {
                    id = "purple";
                }
            }
        } catch (Throwable ignored) {
            // no player yet: the Ironclad table
        }
        TableOracle cached = CACHE.get(id);
        if (cached == null) {
            String resource = "red".equals(id)
                    ? "/spirepilot-bench.tsv"
                    : "/spirepilot-bench-" + id + ".tsv";
            cached = new TableOracle(BenchmarkTable.loadResource(resource));
            CACHE.put(id, cached);
        }
        return cached;
    }

    public BenchmarkTable table() {
        return table;
    }

    @Override
    public boolean reliable() {
        return table.size() > 0;
    }

    @Override
    public Evaluation evaluate(String kind, List<String> options, String state) {
        if (!"card_reward".equals(kind) || options == null || options.isEmpty()) {
            return Evaluation.unavailable();
        }
        int act = parseInt(state, "act=", -1);
        int asc = parseInt(state, "asc=", -1);
        if (act < 0 || asc < 0) {
            return Evaluation.unavailable();
        }
        int covered = 0;
        String best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        BenchmarkTable.Entry bestEntry = null;
        int useAsc = asc;
        for (String id : options) {
            BenchmarkTable.Entry entry = table.get(id, act, useAsc);
            if (entry == null) {
                continue;
            }
            ++covered;
            double score = entry.preferenceScore();
            if (score > bestScore) {
                bestScore = score;
                best = id;
                bestEntry = entry;
            }
        }
        // 2.0.3 (player report: "战士也没有实测，只剩玩家建议"): the tables are measured at
        // ascension 20 only. Borrow that row for another ascension, LABELLED and demoted to L1A so
        // auto-pick never acts on a different difficulty's sample.
        boolean borrowed = false;
        if (covered != options.size() && asc != 20) {
            useAsc = 20;
            covered = 0;
            best = null;
            bestScore = Double.NEGATIVE_INFINITY;
            bestEntry = null;
            for (String id : options) {
                BenchmarkTable.Entry entry = table.get(id, act, useAsc);
                if (entry == null) {
                    continue;
                }
                ++covered;
                double score = entry.preferenceScore();
                if (score > bestScore) {
                    bestScore = score;
                    best = id;
                    bestEntry = entry;
                }
            }
            borrowed = true;
        }
        if (best == null || covered != options.size()) {
            // Partial coverage is not evidence about the uncovered option.
            return Evaluation.unavailable();
        }
        boolean strong = !borrowed && "L1b".equalsIgnoreCase(bestEntry.tier);
        int confidence = strong ? 80 : 65;
        String where = "act " + act + " · 进阶" + useAsc
                + (borrowed ? "（本局进阶" + asc + "）" : "");
        return Evaluation.prefer(best, confidence,
                "沙盒基准 " + where + "：" + bestEntry.wins + "/" + bestEntry.fights + " 胜，HP "
                        + BenchmarkTable.format(bestEntry.hpDelta) + "±"
                        + BenchmarkTable.format(bestEntry.hpCi),
                strong ? VentureAdvisor.Tier.L1B : VentureAdvisor.Tier.L1A);
    }

    private static int parseInt(String state, String key, int fallback) {
        if (state == null) {
            return fallback;
        }
        int at = state.indexOf(key);
        if (at < 0) {
            return fallback;
        }
        int i = at + key.length();
        int start = i;
        while (i < state.length() && (Character.isDigit(state.charAt(i))
                || state.charAt(i) == '-')) {
            ++i;
        }
        try {
            return Integer.parseInt(state.substring(start, i));
        } catch (NumberFormatException t) {
            return fallback;
        }
    }
}
