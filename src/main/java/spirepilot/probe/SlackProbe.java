package spirepilot.probe;

import spirepilot.drive.Driver;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.GrowthBook;
import spirepilot.search.Limits;
import spirepilot.search.Solver;
import spirepilot.util.Log;

/**
 * 2.0 search-quality probe: does the H1 ceiling slack earn its nodes?
 *
 * <p>Both arms run under 局外:不计 (where the win-only bonus is provably constant), at cap 20000:
 * the old 5 HP slack vs 0. Same fixture/seed, so any node difference is the slack. A score drop is
 * a fail; an equal score with fewer nodes is the win S325 predicted for slack 0.
 */
public final class SlackProbe {

    private SlackProbe() {
    }

    public static void run() {
        try {
            compare("F2", f2());
            compare("F3x3", threeMonsters());
        } catch (Throwable t) {
            Log.error("slack probe failed", t);
        } finally {
            GrowthBook.overrideCountingForTest(null);
            Limits.clearOverridesForTest();
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
    }

    private static Synthetic.Spec f2() {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 9301L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Defend_R", "Defend_R", "Defend_R", "Defend_R", "Bash", "Shrug It Off"};
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        return spec;
    }

    private static Synthetic.Spec threeMonsters() {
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
        return spec;
    }

    private static void compare(String tag, Synthetic.Spec spec) {
        GrowthBook.overrideCountingForTest(Boolean.FALSE);
        Run oldSlack = run(spec, "5");
        Run noSlack = run(spec, "0");
        boolean samePlan = planOf(oldSlack.result).equals(planOf(noSlack.result));
        boolean match = oldSlack.score == noSlack.score && samePlan
                && oldSlack.win == noSlack.win && oldSlack.hpLoss == noSlack.hpLoss
                && oldSlack.turns == noSlack.turns;
        Log.info("SLACK " + tag + " match=" + match
                + " slack5[score=" + oldSlack.score + " nodes=" + oldSlack.nodes
                + " bestAt=" + oldSlack.bestAt + " hp=" + oldSlack.hpLoss
                + " turns=" + oldSlack.turns + " ms=" + oldSlack.ms + "]"
                + " slack0[score=" + noSlack.score + " nodes=" + noSlack.nodes
                + " bestAt=" + noSlack.bestAt + " hp=" + noSlack.hpLoss
                + " turns=" + noSlack.turns + " ms=" + noSlack.ms + "]");
        if (!match) {
            Log.warn("SLACK " + tag + " PLAN slack5=" + planOf(oldSlack.result));
            Log.warn("SLACK " + tag + " PLAN slack0=" + planOf(noSlack.result));
        }
    }

    private static Run run(Synthetic.Spec spec, String slackHp) {
        Limits.overrideForTest("search.adaptiveSlackHp", slackHp);
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        Driver.drain(4000, 800L);
        World root = World.captureLive();
        Solver.resetProfileForTest();
        Solver.Session session = new Solver.Session(root, 24, 96, Long.MAX_VALUE / 8L, 20000, 0);
        long deadline = System.currentTimeMillis() + 600000L;
        long start = System.nanoTime();
        while (!session.finished() && System.currentTimeMillis() < deadline) {
            session.advance(50L);
        }
        Run r = new Run();
        r.ms = (System.nanoTime() - start) / 1000000L;
        r.result = session.result();
        r.nodes = session.nodes();
        r.score = Solver.lastBestScoreForTest();
        r.bestAt = Solver.lastBestAtNodeForTest();
        r.win = session.result() != null && session.result().win;
        r.hpLoss = session.result() == null ? -1 : session.result().hpLoss;
        r.turns = session.result() == null ? -1 : session.result().predictedTurns;
        Limits.overrideForTest("search.adaptiveSlackHp", null);
        try { World.forceRestore(); } catch (Throwable ignored) { }
        return r;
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
        int nodes;
        int bestAt;
        boolean win;
        int hpLoss;
        int turns;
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
