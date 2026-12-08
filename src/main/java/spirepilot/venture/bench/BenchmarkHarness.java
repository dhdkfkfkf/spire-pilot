package spirepilot.venture.bench;

import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import spirepilot.Gameplay;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.Solver;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * P1: the offline benchmark harness. It runs at the main menu (a live run refuses synthetic combat),
 * builds the fixture with the control/candidate decks, solves with the same seed, and reports the
 * paired difference. The result is written as the TSV {@link BenchmarkTable} reads.
 *
 * <p>This is the "exhaustive/combat-solver" half of the hybrid: the runtime advisor never simulates;
 * it reads the table this harness produced.
 */
public final class BenchmarkHarness {

    public static final class Comparison {
        public final String cardId;
        public final int act;
        public final int ascension;
        public final int fights;
        public final int wins;
        public final int controlWins;
        /** Paired win-rate difference: candidate minus control. This is the evidence, not wins alone. */
        public final double winDelta;
        public final double hpDelta;
        public final double hpCi;
        /** L1b needs at least 12 paired fights (the wider sample is what auto admission waits for). */
        public final String tier;

        Comparison(String cardId, int act, int ascension, int fights, int wins, int controlWins,
                   double hpDelta, double hpCi) {
            this.cardId = cardId;
            this.act = act;
            this.ascension = ascension;
            this.fights = fights;
            this.wins = wins;
            this.controlWins = controlWins;
            this.winDelta = fights <= 0 ? 0 : (wins - controlWins) / (double) fights;
            this.hpDelta = hpDelta;
            this.hpCi = hpCi;
            this.tier = fights >= 12 ? "L1b" : "L1a";
        }
    }

    private BenchmarkHarness() {
    }

    /**
     * Protocol A (insertion): deck + card vs deck, paired by seed. The card changes the shuffle, so
     * the variance is real; the report keeps the per-seed deltas and a 95% interval of the mean.
     */
    public static Comparison runInsertion(BenchmarkFixture fixture, String[] deck, String candidate,
                                          long[] seeds, long budgetMs) {
        double[] deltas = new double[seeds.length];
        int wins = 0;
        int controlWins = 0;
        for (int i = 0; i < seeds.length; i++) {
            Arm control = solve(fixture, deck, null, seeds[i], budgetMs);
            Arm cand = solve(fixture, BenchmarkDecks.with(deck, candidate), null, seeds[i],
                    budgetMs);
            deltas[i] = cand.hpLoss - control.hpLoss;
            if (cand.win) {
                ++wins;
            }
            if (control.win) {
                ++controlWins;
            }
        }
        return new Comparison(candidate, fixture.act, fixture.ascension, seeds.length, wins,
                controlWins, mean(deltas), ci95(deltas));
    }

    /**
     * Pool several fixtures of the SAME act/ascension into one table row. The per-fixture deltas
     * are kept in one sample; the win rate pools wins/fights. Pooling is what makes the table one
     * row per card/act/ascension instead of one row per fixture.
     */
    public static Comparison runPooled(List<BenchmarkFixture> fixtures, String[] deck,
                                       String candidate, long[] seeds, long budgetMs,
                                       Progress progress) {
        return runPooled(fixtures, deck, null, candidate, seeds, budgetMs, progress);
    }

    /**
     * P1e: same run with a profile-specific starting relic set (字修's TuBi instead of Burning
     * Blood). A null set keeps the fixture's own relics.
     */
    public static Comparison runPooled(List<BenchmarkFixture> fixtures, String[] deck,
                                       String[] relics, String candidate, long[] seeds,
                                       long budgetMs, Progress progress) {
        if (fixtures == null || fixtures.isEmpty() || seeds == null || seeds.length == 0) {
            return new Comparison(candidate, 0, 0, 0, 0, 0, 0, 0);
        }
        int n = fixtures.size() * seeds.length;
        double[] deltas = new double[n];
        int k = 0;
        int wins = 0;
        int controlWins = 0;
        for (BenchmarkFixture fixture : fixtures) {
            for (long seed : seeds) {
                Arm control = solve(fixture, deck, relics, seed, budgetMs);
                Arm cand = solve(fixture, BenchmarkDecks.with(deck, candidate), relics, seed,
                        budgetMs);
                deltas[k++] = cand.hpLoss - control.hpLoss;
                if (cand.win) {
                    ++wins;
                }
                if (control.win) {
                    ++controlWins;
                }
            }
        }
        if (progress != null) {
            progress.onCard(candidate, k);
        }
        BenchmarkFixture first = fixtures.get(0);
        return new Comparison(candidate, first.act, first.ascension, n, wins, controlWins,
                mean(deltas), ci95(deltas));
    }

    public interface Progress {
        void onCard(String cardId, int fights);
    }

    /**
     * 2.0.2: the full matrix for one act. The control arm depends only on (fixture, seed, deck,
     * relics), so it is solved ONCE and reused for every candidate; the old per-candidate path ran
     * it again for each card and doubled the table job.
     */
    public static java.util.List<Comparison> runPooledAll(List<BenchmarkFixture> fixtures,
                                                          String[] deck, String[] relics,
                                                          List<String> candidates, long[] seeds,
                                                          long budgetMs, Progress progress) {
        java.util.ArrayList<Comparison> out = new java.util.ArrayList<Comparison>();
        if (fixtures == null || fixtures.isEmpty() || seeds == null || seeds.length == 0
                || candidates == null) {
            return out;
        }
        Arm[][] controls = new Arm[fixtures.size()][seeds.length];
        for (int i = 0; i < fixtures.size(); ++i) {
            for (int j = 0; j < seeds.length; ++j) {
                controls[i][j] = solve(fixtures.get(i), deck, relics, seeds[j], budgetMs);
            }
        }
        int n = fixtures.size() * seeds.length;
        for (String candidate : candidates) {
            double[] deltas = new double[n];
            int k = 0;
            int wins = 0;
            int controlWins = 0;
            for (int i = 0; i < fixtures.size(); ++i) {
                for (int j = 0; j < seeds.length; ++j) {
                    Arm cand = solve(fixtures.get(i), BenchmarkDecks.with(deck, candidate),
                            relics, seeds[j], budgetMs);
                    deltas[k++] = cand.hpLoss - controls[i][j].hpLoss;
                    if (cand.win) {
                        ++wins;
                    }
                    if (controls[i][j].win) {
                        ++controlWins;
                    }
                }
            }
            if (progress != null) {
                progress.onCard(candidate, n);
            }
            BenchmarkFixture first = fixtures.get(0);
            out.add(new Comparison(candidate, first.act, first.ascension, n, wins, controlWins,
                    mean(deltas), ci95(deltas)));
        }
        return out;
    }

    private static Arm solve(BenchmarkFixture fixture, String[] deck, String[] relics, long seed,
                             long budgetMs) {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = seed;
        spec.maxHealth = fixture.maxHp;
        spec.ascension = fixture.ascension;
        spec.deck = deck;
        spec.monsters = fixture.monsters;
        spec.encounterKey = fixture.encounterKey;
        String[] useRelics = relics != null ? relics : fixture.relics;
        if (useRelics != null && useRelics.length > 0) {
            spec.relics = useRelics;
        }
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        try {
            if (AbstractDungeon.player != null) {
                AbstractDungeon.player.currentHealth = Math.max(1, fixture.hp);
            }
            Solver.Result result = Solver.solve(World.captureLive(), 10, 24, budgetMs);
            return new Arm(result != null && result.win, result == null ? 0 : result.hpLoss);
        } finally {
            try {
                World.forceRestore();
            } catch (Throwable ignored) {
            }
            try {
                Gameplay.reset();
            } catch (Throwable ignored) {
            }
        }
    }

    private static double mean(double[] xs) {
        if (xs.length == 0) {
            return 0;
        }
        double sum = 0;
        for (double x : xs) {
            sum += x;
        }
        return sum / xs.length;
    }

    private static double ci95(double[] xs) {
        if (xs.length < 2) {
            return 0;
        }
        double mean = mean(xs);
        double variance = 0;
        for (double x : xs) {
            double d = x - mean;
            variance += d * d;
        }
        variance /= (xs.length - 1);
        return 1.96 * Math.sqrt(variance / xs.length);
    }

    /** Writes the rows as the TSV the runtime table loads. */
    public static void writeTable(File file, List<Comparison> rows) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        OutputStreamWriter out = new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8);
        try {
            out.write("# cardId\tact\tasc\tfights\twins\tcontrolWins\thpDelta\thpCi\ttier\n");
            for (Comparison c : rows) {
                out.write(c.cardId + "\t" + c.act + "\t" + c.ascension + "\t" + c.fights
                        + "\t" + c.wins + "\t" + c.controlWins + "\t"
                        + String.format(Locale.ROOT, "%.2f", c.hpDelta) + "\t"
                        + String.format(Locale.ROOT, "%.2f", c.hpCi) + "\t" + c.tier + "\n");
            }
        } finally {
            out.close();
        }
    }

    private static final class Arm {
        final boolean win;
        final int hpLoss;

        Arm(boolean win, int hpLoss) {
            this.win = win;
            this.hpLoss = hpLoss;
        }
    }
}
