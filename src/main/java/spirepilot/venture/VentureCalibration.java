package spirepilot.venture;

import spirepilot.util.Log;
import spirepilot.venture.bench.BenchmarkTable;

/**
 * P2 (calibration): the table predicted something about the NEXT fight; this records what actually
 * happened to it. The pair is the only honest way to tell whether the evidence is over- or
 * under-confident, and it is deliberately separate from "the player followed the advice":
 *
 * <ul>
 *   <li>the prediction is armed when a card-reward advice names a card with a table entry,</li>
 *   <li>it is resolved at the end of the next fight, with the act/ascension it was made for,</li>
 *   <li>the record carries {@code followed} (was the card actually added to the master deck) so a
 *       report can keep selection bias out of the accuracy number.</li>
 * </ul>
 *
 * <p>Only the win probability is compared. The table's {@code hpDelta} is PAIRED against a control
 * deck; the live run has no control, so comparing it with the live HP loss would be a category
 * error. The live HP loss is logged as an observation, never scored.
 *
 * <p>The record is a log line, like all venture telemetry; a report is a later step. Nothing here
 * changes gameplay or advice.
 */
public final class VentureCalibration {

    /** One armed prediction: the table row the advice used, and the state it was made in. */
    private static final class Prediction {
        final String cardId;
        final int act;
        final int asc;
        final double winRate;
        final String tier;
        final int fights;
        final double hpDelta;

        Prediction(String cardId, int act, int asc, double winRate, String tier, int fights,
                   double hpDelta) {
            this.cardId = cardId;
            this.act = act;
            this.asc = asc;
            this.winRate = winRate;
            this.tier = tier;
            this.fights = fights;
            this.hpDelta = hpDelta;
        }
    }

    private static Prediction pending;
    private static int fightStartHp = -1;
    private static int fightStartAct = -1;
    private static String fightStartKind = "";

    private static int samples;
    private static int followedSamples;
    private static double brierSum;
    private static double brierFollowedSum;

    /** Test seam: a gate can hand in a small table instead of the shipped resource. */
    private static BenchmarkTable tableOverride;

    private VentureCalibration() {
    }

    /**
     * Arm a prediction from the runtime table. No entry means no numeric forecast, so nothing is
     * armed -- an unknown card is not "average" here either.
     */
    public static synchronized void noteAdvice(String kind, String cardId, int act, int asc) {
        if (!"card_reward".equals(kind) || cardId == null || act < 0 || asc < 0) {
            return;
        }
        BenchmarkTable table = tableOverride != null
                ? tableOverride
                : TableOracle.forPlayer().table();
        BenchmarkTable.Entry entry = table.get(cardId, act, asc);
        if (entry == null || entry.fights <= 0) {
            return;
        }
        if (pending != null) {
            Log.info("venture-calib: the previous prediction (" + pending.cardId
                    + ") was replaced before a fight resolved it");
        }
        pending = new Prediction(cardId, act, asc, entry.winRate(), entry.tier, entry.fights,
                entry.hpDelta);
        Log.info("venture-calib|armed|card=" + cardId + "|act=" + act + "|asc=" + asc
                + "|predWin=" + fmt(entry.winRate()) + "|tier=" + entry.tier
                + "|fights=" + entry.fights);
    }

    /** The next fight starts: remember the board's starting HP and the room it is. */
    public static synchronized void noteFightStart(int hp, int act, String kind) {
        if (pending == null) {
            fightStartHp = -1;
            fightStartAct = -1;
            return;
        }
        fightStartHp = hp;
        fightStartAct = act;
        fightStartKind = kind == null ? "" : kind;
    }

    /**
     * The next fight ended. Resolve only if it started in the same act the prediction was made for;
     * a prediction that crossed an act boundary is stale, not wrong.
     */
    public static synchronized void noteFightEnd(boolean won, int hp, int maxHp, boolean followed) {
        Prediction p = pending;
        int startHp = fightStartHp;
        int startAct = fightStartAct;
        String kind = fightStartKind;
        pending = null;
        fightStartHp = -1;
        fightStartAct = -1;
        fightStartKind = "";
        if (p == null || startHp < 0) {
            return;
        }
        if (p.act != startAct) {
            Log.info("venture-calib|stale|card=" + p.cardId + "|madeAct=" + p.act
                    + "|fightAct=" + startAct);
            return;
        }
        double actual = won ? 1.0 : 0.0;
        double err = p.winRate - actual;
        ++samples;
        brierSum += err * err;
        if (followed) {
            ++followedSamples;
            brierFollowedSum += err * err;
        }
        Log.info("venture-calib|resolved|card=" + p.cardId
                + "|act=" + p.act + "|asc=" + p.asc
                + "|predWin=" + fmt(p.winRate) + "|actualWin=" + (won ? 1 : 0)
                + "|followed=" + followed + "|room=" + kind
                + "|hpStart=" + startHp + "|hpEnd=" + hp + "|hpMax=" + maxHp
                + "|hpLoss=" + Math.max(0, startHp - hp)
                + "|brier=" + fmt(err * err)
                + "|n=" + samples + "|brierMean=" + fmt(brierSum / samples)
                + "|followedN=" + followedSamples
                + "|brierFollowed=" + (followedSamples == 0
                        ? "n/a" : fmt(brierFollowedSum / followedSamples)));
    }

    /** The card the armed prediction is about, or null. */
    public static synchronized String pendingCard() {
        return pending == null ? null : pending.cardId;
    }

    /** One line for the panel/tests: samples, Brier score overall and among followed picks. */
    public static synchronized String summary() {
        if (samples == 0) {
            return "校准：还没有「预测 vs 实际下一场」样本";
        }
        return "校准：" + samples + " 场，Brier " + fmt(brierSum / samples)
                + "；采纳后 " + followedSamples + " 场"
                + (followedSamples == 0 ? "" : "，Brier " + fmt(brierFollowedSum / followedSamples));
    }

    public static synchronized int samplesForTest() {
        return samples;
    }

    public static synchronized int followedSamplesForTest() {
        return followedSamples;
    }

    public static synchronized double brierForTest() {
        return samples == 0 ? 0 : brierSum / samples;
    }

    public static synchronized void setTableForTest(BenchmarkTable table) {
        tableOverride = table;
    }

    public static synchronized void resetForTest() {
        pending = null;
        fightStartHp = -1;
        fightStartAct = -1;
        fightStartKind = "";
        samples = 0;
        followedSamples = 0;
        brierSum = 0;
        brierFollowedSum = 0;
        tableOverride = null;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }
}
