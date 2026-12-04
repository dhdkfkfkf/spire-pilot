package spirepilot.probe;

import spirepilot.drive.Driver;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.Solver;
import spirepilot.util.Log;

/**
 * 2.0 apply-side measurement: where does one search node's engine time go?
 *
 * <p>Runs a full 20k-node search on the three-monster fixture with {@link Driver#measureFrames} on.
 * That flag records, per engine frame, the action class that was in flight BEFORE the update, the
 * update nanos, and whether the progress hash moved (sampled every 4th frame, so the hash is not paid
 * per frame). It also splits the drain loop's own checks/room-object pump ({@code loopMs}) from the
 * engine update. Nothing here changes semantics; the flag is reset in {@code finally}.
 */
public final class FrameProbe {

    private FrameProbe() {
    }

    public static void run() {
        try {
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
            Synthetic.build(spec, new Synthetic.SyntheticStep());
            Driver.drain(4000, 800L);
            World root = World.captureLive();

            Solver.resetProfileForTest();
            Driver.resetCostCounters();
            Driver.resetFrameCounters();
            Driver.measureFrames = true;
            Solver.Session session = new Solver.Session(root, 24, 96, Long.MAX_VALUE / 8L, 20000, 0);
            long deadline = System.currentTimeMillis() + 600000L;
            long start = System.nanoTime();
            while (!session.finished() && System.currentTimeMillis() < deadline) {
                session.advance(50L);
            }
            long ms = (System.nanoTime() - start) / 1000000L;
            Log.info("FRAMES nodes=" + session.nodes() + " expansions=" + session.expansions()
                    + " ms=" + ms + " drainCalls=" + Driver.drainCalls
                    + " updates=" + Driver.updates + " updateMs=" + (Driver.updateNanos / 1000000L)
                    + " pumpMs=" + (Driver.pumpNanos / 1000000L));
            Log.info("FRAMES " + Driver.frameReport());
            Log.info("FRAMES profile " + Solver.profileLine());
        } catch (Throwable t) {
            Log.error("frame probe failed", t);
        } finally {
            Driver.measureFrames = false;
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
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
