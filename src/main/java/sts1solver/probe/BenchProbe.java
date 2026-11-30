package sts1solver.probe;

import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import sts1solver.Gameplay;
import sts1solver.drive.Driver;
import sts1solver.mirror.SaveGuard;
import sts1solver.mirror.World;
import sts1solver.scenario.Synthetic;
import sts1solver.search.Solver;
import sts1solver.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The distribution-level combat benchmark (player request 2026-11-30, "bench skeleton").
 *
 * <p>Every other measurement in this project is a gate on a hand-picked fixture. A gate answers
 * "did this break?"; it cannot answer "is this version better across a spread of fights". This mode
 * runs a fixed, versioned scenario list through the search core and writes one TSV row per
 * scenario, so two builds can be paired scenario by scenario and compared with statistics
 * (see {@code tools/bench_compare.py}).
 *
 * <p>What is measured: one {@link Solver.Session} per scenario at a <b>fixed node cap</b>, not the
 * player's time budget. A clock makes the same build produce different node counts run to run, and
 * a paired comparison would then be measuring the machine, not the search. The scenario list and
 * its dev/confirm split are data files ({@code bench/scenarios.tsv}, {@code bench/decks.tsv}); the
 * confirm half must never be used to pick a version.
 *
 * <p>Request form (first line of {@code autotest.request}):
 * {@code bench:tag=baseline:nodes=30000:beam=24:layers=96:limit=0}. The defaults are the numbers
 * the 1.7 search experiments used. Results go to
 * {@code %USERPROFILE%\spire-pilot\bench\<tag>.tsv}.
 */
public final class BenchProbe {

    private static final String SCENARIOS = "bench-scenarios.tsv";
    private static final String DECKS = "bench-decks.tsv";

    private BenchProbe() {
    }

    /** A scenario as data: one entry state to solve. */
    private static final class Scenario {
        String id;
        String split;
        int ascension;
        int maxHp;
        String[] relics;
        String[] deck;
        String[] monsters;
        long seed;
    }

    public static void run(String mode) {
        long startedAt = System.currentTimeMillis();
        Log.setRunId(String.valueOf(startedAt));
        int nodes = intKey(mode, "nodes", 30000);
        int beam = intKey(mode, "beam", 24);
        int layers = intKey(mode, "layers", 96);
        int limit = intKey(mode, "limit", 0);
        int from = intKey(mode, "from", 0);
        int step = intKey(mode, "step", 1);
        int k = intKey(mode, "k", 4);
        long budgetMs = longKey(mode, "budgetMs", 600000L);
        String tag = stringKey(mode, "tag", "bench");
        String kind = stringKey(mode, "kind", "score");
        File dir = new File(sts1solver.SolverMod.dir());
        SaveGuard.begin();
        try {
            Map<String, String[]> decks = readDecks(new File(dir, DECKS));
            List<Scenario> list = readScenarios(new File(dir, SCENARIOS), decks, from, limit, step);
            File outDir = new File(dir, "bench");
            if (!outDir.isDirectory() && !outDir.mkdirs()) {
                throw new IllegalStateException("cannot create " + outDir);
            }
            if ("audit".equals(kind)) {
                // Foresight audit: same scenario, the true draw order vs K shuffled ones (see
                // bench/README.md). It answers "how much does this advice depend on knowing what
                // comes next", not "is this version better".
                audit(list, new File(outDir, tag + "-audit.tsv"), k, beam, layers, budgetMs, nodes,
                        tag);
                return;
            }
            File out = new File(outDir, tag + ".tsv");
            PrintWriter w = new PrintWriter(out, "UTF-8");
            int wins = 0;
            int errors = 0;
            long totalHp = 0L;
            long totalMs = 0L;
            try {
                w.println("id\tsplit\tasc\twin\thpStart\thpLoss\tturns\tnodes\tms\tproven\tverified"
                        + "\tcomplete\treason\terror");
                for (int i = 0; i < list.size(); i++) {
                    Scenario sc = list.get(i);
                    String error = "";
                    Solver.Result r = null;
                    long t0 = System.currentTimeMillis();
                    try {
                        r = solveOne(sc, beam, layers, budgetMs, nodes);
                    } catch (Throwable t) {
                        error = clean(String.valueOf(t));
                        errors++;
                        Log.warn("BENCH " + sc.id + " failed: " + t);
                    }
                    long ms = System.currentTimeMillis() - t0;
                    if (r == null) {
                        w.println(row(sc, false, -1, 0, 0, 0, ms, false, false, false, "", error));
                        w.flush();
                        continue;
                    }
                    if (r.win) {
                        wins++;
                    }
                    totalHp += r.hpLoss;
                    totalMs += ms;
                    String line = row(sc, r.win, r.startHp >= 0 ? r.startHp : sc.maxHp, r.hpLoss,
                            r.predictedTurns, r.nodes, ms, r.provenOptimal, r.planVerified,
                            r.completeVictory, r.reason, error);
                    w.println(line);
                    w.flush();
                    Log.info("BENCH " + sc.id + " win=" + r.win + " hpLoss=" + r.hpLoss
                            + " turns=" + r.predictedTurns + " nodes=" + r.nodes + " ms=" + ms
                            + " proven=" + r.provenOptimal + " verified=" + r.planVerified
                            + " reason=" + r.reason);
                }
            } finally {
                w.close();
            }
            int done = list.size() - errors;
            Log.info("BENCH RESULT scenarios=" + list.size() + " done=" + done + " errors=" + errors
                    + " wins=" + wins + " meanHpLoss="
                    + (done > 0 ? (totalHp / (double) done) : 0.0)
                    + " meanMs=" + (done > 0 ? (totalMs / (double) done) : 0.0)
                    + " tag=" + tag + " out=" + out.getAbsolutePath());
        } catch (Throwable t) {
            Log.error("BENCH FAILED", t);
        } finally {
            try {
                SaveGuard.sweep();
            } catch (Throwable ignored) {
                // a bench must not fail on its own cleanup
            }
            Log.info("BENCH DONE");
            Runtime.getRuntime().halt(0);
        }
    }

    /**
     * The foresight audit: solve the same position once with the real draw order and K times with
     * the draw pile shuffled. The shuffled runs still see their own (different) future, so this
     * measures how much the opening action and the outcome depend on knowing the true order — the
     * benchmark of the "in-combat SL" advantage, not a version comparison.
     *
     * <p>v1 shuffles the draw pile only: the visible hand is untouched, and the random streams are
     * not reseeded. That is the dominant hidden input at the start of a fight; enemy random branches
     * come later and would need a deeper determinization.
     */
    private static void audit(List<Scenario> list, File out, int k, int beam, int layers,
                              long budgetMs, int nodes, String tag) {
        int errors = 0;
        int compared = 0;
        int agreeSum = 0;
        int trueWins = 0;
        int shufWins = 0;
        int shufRuns = 0;
        long trueHp = 0L;
        long shufHp = 0L;
        PrintWriter w = null;
        try {
            w = new PrintWriter(out, "UTF-8");
            w.println("id\tsplit\tasc\tk\ttrueFirst\ttrueWin\ttrueHp\ttrueNodes\ttrueMs\tagree"
                    + "\tshufWinRate\tshufMeanHp\tshufMinHp\tshufMaxHp\tshufFirsts\terror");
            for (int s = 0; s < list.size(); s++) {
                Scenario sc = list.get(s);
                World root = null;
                long t0 = System.currentTimeMillis();
                try {
                    root = build(sc);
                    Solver.Result truth = solve(root, beam, layers, budgetMs, nodes);
                    String trueFirst = firstAction(truth);
                    int agree = 0;
                    int winsHere = 0;
                    int hpSum = 0;
                    int hpMin = Integer.MAX_VALUE;
                    int hpMax = Integer.MIN_VALUE;
                    StringBuilder firsts = new StringBuilder();
                    for (int i = 0; i < k; i++) {
                        World shuffled = root.fork();
                        try {
                            shuffled.install();
                            try {
                                shuffleDrawPile(sc.seed * 1000003L + i * 7919L);
                            } finally {
                                shuffled.uninstall();
                            }
                            Solver.Result r = solve(shuffled, beam, layers, budgetMs, nodes);
                            String first = firstAction(r);
                            if (i > 0) {
                                firsts.append('|');
                            }
                            firsts.append(first);
                            if (first.equals(trueFirst)) {
                                agree++;
                            }
                            if (r.win) {
                                winsHere++;
                            }
                            hpSum += r.hpLoss;
                            hpMin = Math.min(hpMin, r.hpLoss);
                            hpMax = Math.max(hpMax, r.hpLoss);
                        } finally {
                            World.forceRestore();
                        }
                    }
                    long ms = System.currentTimeMillis() - t0;
                    if (k <= 0) {
                        hpMin = 0;
                        hpMax = 0;
                    }
                    w.println(sc.id + "\t" + sc.split + "\t" + sc.ascension + "\t" + k + "\t"
                            + clean(trueFirst) + "\t" + truth.win + "\t" + truth.hpLoss + "\t"
                            + truth.nodes + "\t" + ms + "\t"
                            + (k > 0 ? agree / (double) k : 0.0) + "\t"
                            + (k > 0 ? winsHere / (double) k : 0.0) + "\t"
                            + (k > 0 ? hpSum / (double) k : 0.0) + "\t" + hpMin + "\t" + hpMax
                            + "\t" + clean(firsts.toString()) + "\t");
                    w.flush();
                    agreeSum += agree;
                    compared += k;
                    trueHp += truth.hpLoss;
                    shufHp += hpSum;
                    if (truth.win) {
                        trueWins++;
                    }
                    shufWins += winsHere;
                    shufRuns += k;
                    Log.info("FORESIGHT " + sc.id + " true=" + trueFirst + " trueHp=" + truth.hpLoss
                            + " shufHp=" + (k > 0 ? hpSum / (double) k : 0.0)
                            + " shufWin=" + (k > 0 ? winsHere / (double) k : 0.0)
                            + " agree=" + agree + "/" + k);
                } catch (Throwable t) {
                    errors++;
                    String error = clean(String.valueOf(t));
                    Log.warn("FORESIGHT " + sc.id + " failed: " + t);
                    w.println(sc.id + "\t" + sc.split + "\t" + sc.ascension + "\t" + k
                            + "\t-\tfalse\t0\t0\t0\t0\t0\t0\t0\t0\t\t" + error);
                    w.flush();
                } finally {
                    if (root != null) {
                        cleanup();
                    }
                }
            }
        } catch (Throwable t) {
            Log.error("FORESIGHT FAILED", t);
        } finally {
            if (w != null) {
                w.close();
            }
        }
        int done = list.size() - errors;
        Log.info("FORESIGHT RESULT scenarios=" + list.size() + " done=" + done + " errors=" + errors
                + " k=" + k
                + " agreement=" + (compared > 0 ? agreeSum / (double) compared : 0.0)
                + " trueWinRate=" + (done > 0 ? trueWins / (double) done : 0.0)
                + " shufWinRate=" + (shufRuns > 0 ? shufWins / (double) shufRuns : 0.0)
                + " trueMeanHp=" + (done > 0 ? trueHp / (double) done : 0.0)
                + " shufMeanHp=" + (shufRuns > 0 ? shufHp / (double) shufRuns : 0.0)
                + " out=" + out.getAbsolutePath());
        // run.ps1's bench branch keys on this line.
        Log.info("BENCH RESULT scenarios=" + list.size() + " done=" + done + " errors=" + errors
                + " wins=-1 meanHpLoss=0 meanMs=0 tag=" + tag + " out=" + out.getAbsolutePath());
    }

    /** The first action a result would play, by label; "-" when the line has none. */
    private static String firstAction(Solver.Result r) {
        if (r == null || r.plan == null || r.plan.isEmpty() || r.plan.get(0).action == null) {
            return "-";
        }
        String label = r.plan.get(0).action.label;
        return label == null || label.isEmpty() ? "-" : label;
    }

    /** Shuffles the installed world's draw pile; the visible hand is not touched. */
    private static void shuffleDrawPile(long seed) {
        try {
            if (AbstractDungeon.player == null || AbstractDungeon.player.drawPile == null
                    || AbstractDungeon.player.drawPile.group == null) {
                return;
            }
            java.util.Collections.shuffle(AbstractDungeon.player.drawPile.group,
                    new java.util.Random(seed));
        } catch (Throwable t) {
            Log.warn("FORESIGHT shuffle failed: " + t);
        }
    }


    private static Solver.Result solveOne(Scenario sc, int beam, int layers, long budgetMs,
                                          int nodes) {
        World root = build(sc);
        try {
            return solve(root, beam, layers, budgetMs, nodes);
        } finally {
            cleanup();
        }
    }

    /** Builds the fight and returns the root the search starts from (caller cleans up). */
    private static World build(Scenario sc) {
        Gameplay.reset();
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = sc.seed;
        spec.maxHealth = sc.maxHp;
        spec.ascension = sc.ascension;
        spec.deck = sc.deck;
        spec.monsters = sc.monsters;
        spec.relics = sc.relics;
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        return World.captureLive();
    }

    /** One fixed-node search over an already captured root. */
    private static Solver.Result solve(World root, int beam, int layers, long budgetMs, int nodes) {
        Solver.resetGuards();
        Solver.Session session = new Solver.Session(root, beam, layers, budgetMs, nodes, 0);
        long deadline = System.currentTimeMillis() + budgetMs + 30000L;
        try {
            while (!session.finished()) {
                if (System.currentTimeMillis() > deadline) {
                    session.requestStop();
                }
                session.advance(50L);
            }
            return session.result();
        } finally {
            // An exception inside a search must never leave the sandbox installed: the live game
            // would then be reading the clone while the bench writes its next result.
            World.forceRestore();
        }
    }

    private static void cleanup() {
        try { AbstractDungeon.closeCurrentScreen(); } catch (Throwable ignored) { }
        try { Gameplay.reset(); } catch (Throwable ignored) { }
        try { Driver.end(); } catch (Throwable ignored) { }
        try { World.forceRestore(); } catch (Throwable ignored) { }
    }

    private static String row(Scenario sc, boolean win, int hpStart, int hpLoss, int turns,
                              int nodes, long ms, boolean proven, boolean verified,
                              boolean complete, String reason, String error) {
        return sc.id + "\t" + sc.split + "\t" + sc.ascension + "\t" + win
                + "\t" + hpStart + "\t" + hpLoss + "\t" + turns + "\t" + nodes + "\t" + ms
                + "\t" + proven + "\t" + verified + "\t" + complete + "\t" + clean(reason) + "\t"
                + error;
    }

    private static Map<String, String[]> readDecks(File file) {
        Map<String, String[]> decks = new LinkedHashMap<String, String[]>();
        List<String> lines = readLines(file);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String[] parts = line.split("\t", -1);
            if (parts.length < 2 || parts[0].trim().isEmpty()) {
                continue;
            }
            decks.put(parts[0].trim(), splitList(parts[1]));
        }
        return decks;
    }

    private static List<Scenario> readScenarios(File file, Map<String, String[]> decks, int from,
                                                int limit, int step) {
        List<Scenario> all = new ArrayList<Scenario>();
        List<String> lines = readLines(file);
        for (int i = 0; i < lines.size(); i++) {
            String[] parts = lines.get(i).split("\t", -1);
            if (parts.length < 8) {
                continue;
            }
            String deckId = parts[5].trim();
            String[] deck = decks.get(deckId);
            if (deck == null) {
                Log.warn("BENCH scenario " + parts[0] + ": unknown deck " + deckId + " (skipped)");
                continue;
            }
            Scenario sc = new Scenario();
            sc.id = parts[0].trim();
            sc.split = parts[1].trim();
            sc.ascension = parseInt(parts[2]);
            sc.maxHp = parseInt(parts[3]);
            sc.relics = splitList(parts[4]);
            sc.deck = deck;
            sc.monsters = splitList(parts[6]);
            sc.seed = parseLong(parts[7]);
            all.add(sc);
        }
        List<Scenario> out = new ArrayList<Scenario>();
        int start = Math.max(0, Math.min(from, all.size()));
        int stride = Math.max(1, step);
        for (int i = start; i < all.size(); i += stride) {
            if (limit > 0 && out.size() >= limit) {
                break;
            }
            out.add(all.get(i));
        }
        return out;
    }

    private static List<String> readLines(File file) {
        List<String> out = new ArrayList<String>();
        try {
            if (!file.isFile()) {
                throw new IllegalStateException("missing " + file.getAbsolutePath());
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.trim().isEmpty() && !line.trim().startsWith("#")) {
                        out.add(line);
                    }
                }
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            Log.error("BENCH cannot read " + file.getAbsolutePath(), t);
        }
        return out;
    }

    private static String[] splitList(String value) {
        String[] parts = value.trim().split(",");
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].trim().isEmpty()) {
                out.add(parts[i].trim());
            }
        }
        return out.toArray(new String[out.size()]);
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        String s = value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
        return s.length() > 180 ? s.substring(0, 180) : s;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable t) {
            return 1L;
        }
    }

    private static String stringKey(String mode, String key, String fallback) {
        String[] parts = mode.split(":");
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0 && key.equals(parts[i].substring(0, eq))) {
                return parts[i].substring(eq + 1);
            }
        }
        return fallback;
    }

    private static int intKey(String mode, String key, int fallback) {
        return parseInt(stringKey(mode, key, String.valueOf(fallback)));
    }

    private static long longKey(String mode, String key, long fallback) {
        return parseLong(stringKey(mode, key, String.valueOf(fallback)));
    }
}
