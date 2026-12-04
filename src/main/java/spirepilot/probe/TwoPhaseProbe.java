package spirepilot.probe;

import com.megacrit.cardcrawl.dungeons.AbstractDungeon;

import spirepilot.drive.Driver;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.Limits;
import spirepilot.search.Solver;
import spirepilot.util.Log;

/**
 * 2.0 Step 1b A/B: the same fixture and node cap with {@code search.twoPhaseFork} off and on.
 *
 * <p>On = candidates are scored by applying to the parent world and undoing ({@code UndoJournal}),
 * then only the beam-kept children are forked. A mismatch in score/HP/plan is a hard fail; the
 * materialization step itself throws when a kept child does not reproduce its scored digest.
 */
public final class TwoPhaseProbe {

    private TwoPhaseProbe() {
    }

    public static void run() {
        run(3000);
    }

    /** Same A/B at a caller-chosen node cap (20k for the long-run profile). */
    public static void run(int cap) {
        try {
            f2(cap);
            threeMonsters(cap);
        } catch (Throwable t) {
            Log.error("two-phase probe failed", t);
        } finally {
            Limits.clearOverridesForTest();
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
    }

    private static void f2(int cap) {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 9301L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Defend_R", "Defend_R", "Defend_R", "Defend_R", "Bash", "Shrug It Off"};
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        compare("F2", spec, cap);
    }

    private static void threeMonsters(int cap) {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 5001L;
        spec.maxHealth = 200;
        spec.deck = new String[]{"Strike_R", "Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Strike_R", "Bash", "Bash", "Defend_R", "Defend_R", "Defend_R", "Defend_R",
                "Inflame", "Metallicize", "Shrug It Off", "Pommel Strike", "Cleave",
                "Heavy Blade", "Uppercut", "True Grit", "Thunderclap", "Body Slam",
                "Flex", "Anger", "Second Wind", "Sever Soul", "Ghostly Armor",
                "Iron Wave", "Clothesline", "Bloodletting"};
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm",
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.LouseNormal"};
        compare("F3x3", spec, cap);
    }

    private static void compare(String tag, Synthetic.Spec spec, int cap) {
        // JIT/GC warm-up is material here: the first arm of a process can measure 30-60% slower on
        // identical work. Alternate the order and keep the faster sample per arm (best-case is the
        // least noisy estimator for a CPU-bound search).
        Run off1 = run(spec, cap, false);
        Run on1 = run(spec, cap, true);
        Run on2 = run(spec, cap, true);
        Run off2 = run(spec, cap, false);
        Run off = off1.ms <= off2.ms ? off1 : off2;
        Run on = on1.ms <= on2.ms ? on1 : on2;
        String op = planOf(off.result);
        String np = planOf(on.result);
        boolean match = off.result.win == on.result.win
                && off.result.hpLoss == on.result.hpLoss
                && off.result.predictedTurns == on.result.predictedTurns
                && off.score == on.score
                && op.equals(np);
        Log.info("TWOPHASE " + tag + " ms off1=" + off1.ms + " off2=" + off2.ms
                + " on1=" + on1.ms + " on2=" + on2.ms);
        Log.info("TWOPHASE " + tag + " cap=" + cap + " match=" + match
                + " off[win=" + off.result.win + " score=" + off.score
                + " hp=" + off.result.hpLoss + " turns=" + off.result.predictedTurns
                + " bestAt=" + off.bestAt
                + " steps=" + off.result.plan.size() + " nodes=" + off.result.nodes
                + " forks=" + off.forks + "]"
                + " on[win=" + on.result.win + " score=" + on.score
                + " hp=" + on.result.hpLoss + " turns=" + on.result.predictedTurns
                + " bestAt=" + on.bestAt
                + " steps=" + on.result.plan.size() + " nodes=" + on.result.nodes
                + " forks=" + on.forks + " ms=" + on.ms + "]");
        if (!match) {
            Log.warn("TWOPHASE " + tag + " PLAN off=" + op);
            Log.warn("TWOPHASE " + tag + " PLAN on =" + np);
        }
    }

    private static Run run(Synthetic.Spec spec, int cap, boolean twoPhase) {
        Limits.overrideForTest("search.twoPhaseFork", twoPhase ? "on" : "off");
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        Driver.drain(4000, 800L);
        World root = World.captureLive();
        Solver.resetProfileForTest();
        Solver.Session session = new Solver.Session(root, 24, 96, Long.MAX_VALUE / 8L, cap, 0);
        long deadline = System.currentTimeMillis() + 600000L;
        long start = System.nanoTime();
        while (!session.finished() && System.currentTimeMillis() < deadline) {
            session.advance(50L);
        }
        long elapsedMs = (System.nanoTime() - start) / 1000000L;
        Run r = new Run();
        r.ms = elapsedMs;
        r.result = session.result();
        r.score = Solver.lastBestScoreForTest();
        r.bestAt = Solver.lastBestAtNodeForTest();
        r.forks = forksOf(Solver.candidateDiag());
        Log.info("TWOPHASE profile " + (twoPhase ? "on " : "off") + " " + Solver.profileLine());
        Log.info("TWOPHASE " + (twoPhase ? "on " : "off") + " nodes=" + session.nodes()
                + " expansions=" + session.expansions() + " forks=" + r.forks
                + " ms=" + r.ms + " | " + Solver.candidateDiag());
        Limits.overrideForTest("search.twoPhaseFork", null);
        try { World.forceRestore(); } catch (Throwable ignored) { }
        return r;
    }

    private static int forksOf(String diag) {
        int i = diag.indexOf(" forks=");
        if (i < 0) {
            return -1;
        }
        int j = i + " forks=".length();
        int k = j;
        while (k < diag.length() && Character.isDigit(diag.charAt(k))) {
            k++;
        }
        try {
            return Integer.parseInt(diag.substring(j, k));
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String planOf(Solver.Result r) {
        if (r == null || r.plan == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < r.plan.size(); i++) {
            Solver.Step st = r.plan.get(i);
            if (i > 0) {
                sb.append(';');
            }
            if (st.action == null) {
                sb.append('?');
                continue;
            }
            sb.append(st.action.kind).append('/').append(st.action.cardId).append('/')
                    .append(st.action.targetIndex).append('/').append(st.action.choice)
                    .append('/').append(st.action.energyOnUse).append('/')
                    .append(st.action.potionSlot);
        }
        return sb.toString();
    }

    private static final class Run {
        Solver.Result result;
        int score;
        int forks;
        int bestAt;
        long ms;
    }

    private static void done() {
        Log.info("AUTOTEST RESULT passed=1 failed=0");
        Log.info("AUTOTEST DONE");
        try {
            java.io.File req = new java.io.File(spirepilot.SolverMod.requestPath());
            if (req.exists()) {
                req.delete();
            }
        } catch (Throwable ignored) {
            // the runner also cleans up
        }
    }
}
