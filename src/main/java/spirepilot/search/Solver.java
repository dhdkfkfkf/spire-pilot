/*
 * Decompiled with CFR 0.152.
 */
package spirepilot.search;

import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.potions.PotionSlot;
import com.megacrit.cardcrawl.ui.panels.EnergyPanel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import spirepilot.drive.Driver;
import spirepilot.mirror.Digest;
import spirepilot.mirror.World;
import spirepilot.search.Action;
import spirepilot.search.EscapePolicy;
import spirepilot.search.GrowthCredit;
import spirepilot.search.Legal;
import spirepilot.search.PostCombatHealing;
import spirepilot.util.Log;

public final class Solver {
    private static final int CHOICE_OPTIONS = 2;
    /**
     * P2-8: how many extra layers to keep searching after the first winning line. The reference
     * project keeps refining while the baseline is not a proven zero-damage win and budget remains
     * (CombatSolver-main `docs\archive\strategy\beam-width-portfolio.md`), it does not stop at the
     * first win either. Eight layers is enough to matter in one fight without spending the whole
     * budget on a fight that is already won.
     */
    public static final int REFINE_LAYERS = 8;
    /**
     * A3 (docs/SEARCH-OPTIONS.md §7.2): a node pushed out of the beam used to be dropped forever
     * (`continue`), which is exactly the "浅层打分把可能最优的路线永久排除了" the user objected to.
     * Such nodes are now parked in a deferred list (path + score only, never a World) and promoted
     * later with whatever budget is left, so beam position decides ORDER, not EXISTENCE.
     */
    private static final int DEFERRED_LIMIT = 2000;
    /**
     * How many parked nodes one search may re-materialize (each costs depth x apply).
     *
     * <p>P2-41 (user m19889 "6条世界线是不是太少了"): this used to be a flat ceiling of 6, which threw
     * away almost the whole parking lot even when minutes of budget were left. It is now the FLOOR of
     * an adaptive limit computed by {@link #promotionLimit(long)} from the budget actually left and
     * the measured cost of the promotions this session already ran. A fixed count is still the
     * answer when there is no budget, and {@link #setPromotionLimitOverride(int)} pins it for gates.
     */
    private static final int MAX_PROMOTIONS = 6;
    /** P2-41: ceiling of the adaptive limit (each promotion replays a whole line, so not unbounded). */
    private static final int MAX_PROMOTIONS_CAP = 60;
    /** P2-41: cost guess for the first promotion of a session, before anything was measured. */
    private static final long PROMOTE_COST_GUESS_MS = 150L;
    /** P2-41: weight of the newest measurement in the moving average. */
    private static final double PROMOTE_COST_WEIGHT = 0.4;
    /**
     * P2-41: a promotion is only worth doing if the search AFTER it gets a real slice of budget.
     * The replay itself measures 1-2 ms (shallow paths), but a 1 ms search on the rebuilt state is
     * worthless, so every promotion is charged at least this much.
     */
    private static final long MIN_PROMOTION_SLICE_MS = 250L;
    private static volatile double promoteCostMs;
    private static volatile int promoteCostSamples;
    private static volatile int promotionLimitOverride;
    /** Below this much leftover budget a promotion cannot pay for itself. */
    private static final long MIN_PROMOTION_MS = 60L;
    /** Promotion recurses into solveInternal; one level is enough, deeper would re-defer forever. */
    private static final int MAX_PROMOTION_DEPTH = 1;
    private static final ThreadLocal<Integer> PROMOTION_DEPTH = new ThreadLocal<Integer>();
    /** B44: below this much leftover time, continuing the deepest line is not worth starting. */
    private static final long MIN_EXTEND_MS = 800L;
    /** B44: fraction of the budget kept back from promotions for the "finish the fight" step. */
    private static final long EXTEND_RESERVE_DIV = 4L;
    /** B44: how many times one search may continue the deepest line (each shrinks the budget). */
    private static final int MAX_EXTEND_DEPTH = 6;
    private static final ThreadLocal<Integer> EXTEND_DEPTH = new ThreadLocal<Integer>();
    /** B44: whether the line handed back was walked to the end of the battle. */
    private static final ThreadLocal<Boolean> LINE_FINISHED = new ThreadLocal<Boolean>();
    /**
     * B78 (user m21889): where the last replay stopped matching the plan, or -1 when it walked the
     * whole line. The plan is printed only if this is -1 and the step count matches, otherwise the
     * panel would promise a win that came from the exploration tree while showing a shorter line.
     */
    private static final ThreadLocal<Integer> REPLAY_FAILED_AT = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(-1);
        }
    };
    private static final ThreadLocal<String> REPLAY_FAILED_ON = new ThreadLocal<String>() {
        @Override
        protected String initialValue() {
            return "";
        }
    };

    /** Index of the step the last {@link #replay(World, List)} could not reproduce, or -1. */
    public static int lastReplayFailedAt() {
        return REPLAY_FAILED_AT.get().intValue();
    }

    /** Label of the action at {@link #lastReplayFailedAt()}, or "". */
    public static String lastReplayFailedOn() {
        return REPLAY_FAILED_ON.get();
    }

    /**
     * B79 (user m22205-3): WHY the last replay failed, bucketed -- "not-offered: …" / "not-settled:
     * …" / "not-in-hand: …". The log needs the bucket, not just a stack trace: a line that cannot be
     * reproduced for "the screen never came up" is our timing, one for "the screen does not offer
     * that card" is the plan (or the model) being wrong.
     */
    private static final ThreadLocal<String> REPLAY_FAILURE = new ThreadLocal<String>() {
        @Override
        protected String initialValue() {
            return "";
        }
    };

    public static String lastReplayFailure() {
        return REPLAY_FAILURE.get();
    }

    /** 1.0.5 (B4): put back the verdict of a replay whose result is being reused. */
    static void restoreReplayFailure(int at, String on, String why) {
        REPLAY_FAILED_AT.set(Integer.valueOf(at));
        REPLAY_FAILED_ON.set(on == null ? "" : on);
        REPLAY_FAILURE.set(why == null ? "" : why);
    }
    /** A3 switch, for the gate that has to show the difference between parking and dropping. */
    private static boolean deferredEnabled = true;

    public static void setDeferredEnabled(boolean enabled) {
        deferredEnabled = enabled;
    }

    public static boolean deferredEnabled() {
        return deferredEnabled;
    }

    /**
     * B215 (upstream 1.0.15): the deterministic birth noise of one line, in rank points, taken from
     * the board digest. Magnitude from {@code search.lineNoise} (default 300, 0 disables it).
     * Drawing from the digest (not the frame or the layer) keeps the plan cache and the dedupe table
     * consistent with the same state producing the same value.
     */
    static int lineNoise(String digest) {
        int magnitude = Limits.lineNoise();
        if (magnitude <= 0 || digest == null) {
            return 0;
        }
        int h = digest.hashCode();
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        h ^= h >>> 16;
        return Math.floorMod(h, 2 * magnitude + 1) - magnitude;
    }

    /**
     * B215: the bucket a parked line is replayed in -- where it was parked and how it opened. Two
     * actions, not one: with one the seal line still shared its bucket with every other "sarira
     * first" line and stayed at the bottom of that bucket.
     */
    private static String deferredBucket(Deferred d) {
        StringBuilder sb = new StringBuilder(24);
        sb.append(d.layer).append('|');
        if (d.path != null) {
            for (int i = 0; i < d.path.size() && i < 2; ++i) {
                Action a = d.path.get(i);
                if (i > 0) {
                    sb.append('/');
                }
                sb.append(a == null || a.label == null ? "?" : a.label);
            }
        }
        return sb.toString();
    }

    /** P2-41: measured cost of ONE promotion (moving average), 0 before anything was measured. */
    public static double promotionCostMs() {
        return promoteCostMs;
    }

    public static int promotionCostSamples() {
        return promoteCostSamples;
    }

    /** P2-41: record how long replaying one parked candidate actually took. */
    public static void notePromotionCost(long ms) {
        if (ms < 0L) {
            return;
        }
        synchronized (Solver.class) {
            if (promoteCostSamples <= 0) {
                promoteCostMs = ms;
            } else {
                promoteCostMs = promoteCostMs * (1.0 - PROMOTE_COST_WEIGHT) + ms * PROMOTE_COST_WEIGHT;
            }
            ++promoteCostSamples;
        }
    }

    /** P2-41: forget the measurements (a new game has a different machine state). */
    public static void resetPromotionStats() {
        synchronized (Solver.class) {
            promoteCostMs = 0.0;
            promoteCostSamples = 0;
            promotionLimitOverride = 0;
        }
    }

    /** P2-41: pin the limit for a gate (0 restores the adaptive rule). */
    public static void setPromotionLimitOverride(int n) {
        promotionLimitOverride = Math.max(0, n);
    }

    /**
     * P2-41: how many parked candidates this search may re-run, given the budget it has left.
     *
     * <p>Each promotion replays its whole line from the root, so the affordable count is
     * {@code (remaining / 2) / cost}: half the leftover budget may go to the parking lot, the other
     * half stays for finishing the line. Below {@link #MAX_PROMOTIONS} it never goes down, above
     * {@link #MAX_PROMOTIONS_CAP} it never goes up. With no budget left it is the old flat 6.
     */
    /**
     * B103: the reason no parked candidate was replayed, from the counters {@code promote()} kept.
     *
     * <p>Ordered by what the player can do about it: a fidelity gap and the shared parked-pass
     * ceiling are worth reporting separately from the layer cap, which is just the configured
     * limit. Never returns "" -- an unexplained zero would put the panel back where it started.
     */
    public static String parkedRefusal(int depth, int earlier, int dup, int rebuild) {
        return parkedRefusal(depth, earlier, dup, rebuild, 0);
    }

    /**
     * B107: the same reason, with the lines skipped because a step of theirs cannot be replayed.
     *
     * <p>These are not "retried later": a rebuild is deterministic, so a step the plan has no answer
     * for fails for every line that reaches it. They are skipped by name instead.
     */
    public static String parkedRefusal(int depth, int earlier, int dup, int rebuild, int poisoned) {
        if (poisoned > 0) {
            return poisoned + " 条被挤掉的线要走一个无法重放的动作（本搜索已确认那一步缺答案），跳过；"
                    + "另有 " + rebuild + " 条重建不回当时的状态（不再重试）";
        }
        if (rebuild > 0) {
            return rebuild + " 条被挤掉的线重建不回当时的状态（保真缺口，不是预算问题；不再重试）";
        }
        if (depth > 0 && earlier == 0 && dup == 0) {
            return "被挤掉的线全部在层数上限之外（调高层数才能看）";
        }
        if (earlier > 0 && dup == 0) {
            return earlier + " 条属于更早的层，且当前不允许回放更早的层";
        }
        if (dup > 0 && earlier == 0 && depth == 0) {
            return "这些线本次已经回放过了";
        }
        return "没有任何一条命中回放条件（depth=" + depth + " earlier=" + earlier
                + " duplicate=" + dup + " rebuild=" + rebuild + "）";
    }

    public static int promotionLimit(long remainingMs) {
        int override = promotionLimitOverride;
        if (override > 0) {
            return override;
        }
        if (remainingMs <= 0L) {
            return Limits.promotions();
        }
        double cost = promoteCostMs > 0.0 ? promoteCostMs : PROMOTE_COST_GUESS_MS;
        double perPromotion = Math.max(cost, (double) MIN_PROMOTION_SLICE_MS);
        long affordable = (long) (remainingMs * 0.5 / perPromotion);
        int limit = (int) Math.min((long) Math.max(MAX_PROMOTIONS_CAP, Limits.promotionCap()), affordable);
        return Math.max(Limits.promotions(), limit);
    }
    /**
     * A1 (docs/SEARCH-OPTIONS.md §3.5): optional short-rollout re-ranking of the beam frontier.
     *
     * <p>The static score ranks candidates by the state reached after ONE action; it cannot see
     * that a slightly worse-looking state has a much better follow-up. With this switch on, the
     * best `2 x beam` candidates of each layer are re-scored by playing one greedy action on a
     * throwaway fork and reading the result, then re-ordered. It only changes ORDER, never the
     * verdict: every number still comes from the real engine (JUDGMENT.md R10), and the switch
     * defaults OFF until an on/off experiment proves it pays for itself.
     */
    public static final int ROLLOUT_REFINE_FACTOR = 2;
    private static volatile boolean rolloutOn = Boolean.parseBoolean(System.getProperty("spirepilot.search.rollout", "false"));
    private static volatile long rolloutMs = 0L;
    private static volatile int rolloutCalls = 0;

    public static void setRolloutEnabled(boolean on) {
        rolloutOn = on;
    }

    public static boolean rolloutEnabled() {
        return rolloutOn;
    }

    /** Milliseconds spent inside rollout probes since the last reset (experiment only). */
    public static long rolloutMs() {
        return rolloutMs;
    }

    public static int rolloutCalls() {
        return rolloutCalls;
    }

    public static void resetRolloutStats() {
        rolloutMs = 0L;
        rolloutCalls = 0;
    }

    /**
     * One-ply greedy rollout: fork, play the single most useful action, read the state back.
     * The policy is deliberately dumb (hit the weakest living monster, else use anything untargeted,
     * else end the turn) because its ONLY job is to break ties better than the static score.
     */
    static int rolloutScore(World base) {
        long t0 = System.nanoTime();
        World probe = null;
        boolean installed = false;
        int result = Integer.MIN_VALUE;
        try {
            probe = base.fork();
            probe.install();
            installed = true;
            int hp0 = Solver.hp();
            int gold0 = Solver.playerGold();
            ActionGenerationResult generated = Legal.actionsResult();
            if (!generated.complete()) {
                Log.warn("rollout skipped: incomplete legal action set; " + generated.failure);
                return Integer.MIN_VALUE;
            }
            List<Action> actions = generated.actions;
            Action greedy = Solver.greedyRolloutAction(actions);
            if (greedy != null) {
                Legal.apply(greedy);
                if (Driver.selectionKind() != Driver.SelectionKind.NONE) {
                    Driver.resolveSelectionHeuristically();
                }
            }
            int hp1 = Solver.hp();
            int gold1 = Solver.playerGold();
            boolean win = hp1 > 0 && Solver.monstersDead();
            boolean dead = hp1 <= 0;
            result = Solver.score(Math.max(0, hp0 - hp1), 0, win, dead, 1,
                    Solver.monsterHp(), Solver.block(), Solver.aliveCount(), 0, gold1 - gold0);
        }
        catch (Throwable throwable) {
            result = Integer.MIN_VALUE;
        }
        finally {
            if (installed) {
                try {
                    probe.uninstall();
                }
                catch (Throwable throwable) {
                    // Best-effort cleanup inside a finally-style block; the result the caller asked
                    // for is already computed, and a failed uninstall is reported by the world check.
                }
            }
        }
        rolloutMs += (System.nanoTime() - t0) / 1000000L;
        ++rolloutCalls;
        return result;
    }

    private static Action greedyRolloutAction(List<Action> actions) {
        if (actions == null || actions.isEmpty()) {
            return null;
        }
        int[] hps = Solver.monsterHps();
        Action end = null;
        Action untargeted = null;
        Action targeted = null;
        int weakest = Integer.MAX_VALUE;
        for (int i = 0; i < actions.size(); ++i) {
            Action a = actions.get(i);
            if ("end".equals(a.kind)) {
                if (end == null) {
                    end = a;
                }
                continue;
            }
            if (a.targetIndex >= 0 && a.targetIndex < hps.length) {
                if (hps[a.targetIndex] > 0 && hps[a.targetIndex] < weakest) {
                    weakest = hps[a.targetIndex];
                    targeted = a;
                }
            }
            else if (untargeted == null) {
                untargeted = a;
            }
        }
        if (targeted != null) {
            return targeted;
        }
        if (untargeted != null) {
            return untargeted;
        }
        return end;
    }

    /**
     * Re-rank the first `count` candidates of an already statically sorted layer by rollout score.
     * The rest of the list keeps its static order, so this can only permute the head of the layer.
     */
    static void rerankByRollout(List<Node> nodes, int count) {
        int k = Math.min(count, nodes.size());
        if (k < 2) {
            return;
        }
        final java.util.Map<Node, Integer> refined = new java.util.IdentityHashMap<Node, Integer>();
        for (int i = 0; i < k; ++i) {
            Node node = nodes.get(i);
            refined.put(node, Integer.valueOf(Solver.rolloutScore(node.world)));
        }
        List<Node> head = new ArrayList<Node>(nodes.subList(0, k));
        Collections.sort(head, new Comparator<Node>() {
            @Override
            public int compare(Node a, Node b) {
                int ra = refined.get(a).intValue();
                int rb = refined.get(b).intValue();
                if (ra != rb) {
                    return Solver.compareRollout(ra, rb);
                }
                // B215: noised rank decides the tie; see Solver.lineNoise.
                int rankA = a.rank + a.noise;
                int rankB = b.rank + b.noise;
                if (rankA != rankB) {
                    return rankB - rankA;
                }
                if (a.score != b.score) {
                    return b.score - a.score;
                }
                return a.digest.compareTo(b.digest);
            }
        });
        for (int i = 0; i < k; ++i) {
            nodes.set(i, head.get(i));
        }
    }

    /**
     * Rollout ordering, descending. A failed rollout is Integer.MIN_VALUE and must sort last; the
     * old `rb - ra` form overflows for exactly that value (MIN_VALUE - 5 is negative), so a failed
     * node could be ranked ahead of a real one. Measurement branch 2026-11-20 (S288).
     */
    static int compareRollout(int a, int b) {
        if (a == b) {
            return 0;
        }
        if (a == Integer.MIN_VALUE) {
            return 1;
        }
        if (b == Integer.MIN_VALUE) {
            return -1;
        }
        return b > a ? 1 : -1;
    }

    public static int compareRolloutForTest(int a, int b) {
        return compareRollout(a, b);
    }

    /**
     * P2-11b: soft heap ceiling for the wide beam, in MB. Measured long runs peak at 1.7-2.0GB
     * because the widest pass (beam=128) keeps 128 fully cloned Worlds; on a machine with a small
     * heap that is an OOM rather than a slow search. When the used heap crosses this line the
     * widest pass narrows to {@link #GUARDED_BEAM} for its next layer, which loses candidates but
     * converges instead of dying.
     *
     * <p>B72 (user m20740): this used to default to a flat 1400MB. This machine has a 6.9GB heap
     * (physical 31.2GB), so any search that touched 1.4GB stayed pinned at beam=48 for the whole
     * fight; on the two-slime fight that threw away the defensive line and returned a 7-HP
     * "race the monster" line the player beat by hand. An unpinned guard now follows the JVM:
     * {@link #HEAP_LIMIT_AUTO_PCT}% of {@code Runtime.maxMemory()}. Set the property
     * `-Dspirepilot.heapLimitMb=N` to pin it, or 0 to switch the guard off.
     */
    public static volatile long heapLimitMb = Long.getLong("spirepilot.heapLimitMb", -1L);
    /** B72: share of {@code Runtime.maxMemory()} the unpinned guard may use. */
    public static final long HEAP_LIMIT_AUTO_PCT = 65L;
    /** Below this configured beam the guard does nothing: 32-wide passes are already cheap. */
    public static final int GUARD_MIN_BEAM = 64;
    /** Beam the widest pass falls back to while the heap is over the limit (48 = 3/8 of 128). */
    public static final int GUARDED_BEAM = 48;
    /** B59: release the narrowed beam only below this percentage of the limit (hysteresis). */
    public static final long GUARD_RELEASE_PCT = 65L;
    /**
     * Rough heap a kept World costs at the widest beam, in MB. Measured: beam=128 peaks at
     * 1.7-2.0GB in a ~500MB JVM, so ~12MB per world; rounded up to 16 so a board with many
     * powers/effects still fits. Only used to decide, from {@code Runtime.maxMemory()} alone,
     * whether the configured beam can ever start wide -- see {@link #effectiveBeam(int)}.
     */
    public static final long BEAM_SLOT_MB = 16L;

    /**
     * Test hook (S108): pretend the used heap is this many MB, so the latch branch can be
     * asserted without allocating gigabytes. Negative means "measure the real JVM".
     */
    public static volatile long heapUsedOverrideMb = -1L;

    /** Used heap in MB (what the panel can show; the JVM has no cheaper honest number). */
    public static long heapUsedMb() {
        if (heapUsedOverrideMb >= 0L) {
            return heapUsedOverrideMb;
        }
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) >> 20;
    }

    /**
     * The ceiling actually in force: the pinned property value (0 = guard off), or a share of the
     * real heap when nothing was pinned (B72).
     */
    public static long effectiveHeapLimitMb() {
        if (heapLimitMb >= 0L) {
            return heapLimitMb;
        }
        long maxMb = Runtime.getRuntime().maxMemory() >> 20;
        if (maxMb <= 0L) {
            return 0L;
        }
        return Math.max(256L, maxMb * HEAP_LIMIT_AUTO_PCT / 100L);
    }

    /**
     * The beam the truncation code should really use this layer.
     *
     * <p>Determinism (1.9): the old rule read the LIVE used heap at every new layer, so the same
     * board could run 128-wide on one press and 48-wide on the next, purely because the collector
     * happened to be at a different point. The first cut is now a pure function of
     * {@code Runtime.maxMemory()} (constant for the process) and the configured beam: if the beam
     * cannot fit under the soft ceiling, it never starts wide. The live-heap latch below survives
     * only as an OOM backstop for a JVM whose estimate was too optimistic; a JVM that fits the
     * beam never reaches it, so normal searches are reproducible.
     *
     * <p>A gate can pin {@code heapLimitMb} and assert every branch without allocating gigabytes.
     */
    public static int effectiveBeam(int configured) {
        // P2-58: the beam tier caps whatever a profile asked for (LOW 45, HIGH 96, unlimited 256);
        // the heap guard below can still narrow it, because memory is a fact and a setting is a wish.
        int tier = Limits.beam();
        if (configured > tier) {
            configured = tier;
        }
        long limit = effectiveHeapLimitMb();
        if (limit <= 0L || configured < GUARD_MIN_BEAM) {
            return configured;
        }
        // Deterministic pre-narrow: maxMemory cannot change while the game runs, so two searches
        // of one board on this machine always make this choice the same way.
        if ((long)configured * BEAM_SLOT_MB > limit) {
            return Math.min(configured, GUARDED_BEAM);
        }
        long used = heapUsedMb();
        if (!guardLatched) {
            if (used <= limit) {
                return configured;
            }
            guardLatched = true;
            return Math.min(configured, GUARDED_BEAM);
        }
        // B59: the collector routinely frees a gigabyte between two layers, so a plain "used > limit"
        // test flipped 128 -> 48 -> 128 -> 48 inside one second (the elite fight logged exactly that).
        // Stay narrowed until the heap is comfortably down again.
        if (used * 100L < limit * GUARD_RELEASE_PCT) {
            guardLatched = false;
            return configured;
        }
        return Math.min(configured, GUARDED_BEAM);
    }

    /** True when the narrowing is the deterministic maxMemory decision, not the live backstop. */
    public static boolean beamPredictedNarrow(int configured) {
        int tier = Limits.beam();
        int beam = Math.min(configured, tier);
        long limit = effectiveHeapLimitMb();
        return limit > 0L && beam >= GUARD_MIN_BEAM && (long)beam * BEAM_SLOT_MB > limit;
    }

    /**
     * B72 (user m20740): replay parked candidates from EARLIER layers as well, not only the layer
     * that just dried up. False restores the old layer-locked rule, which is what the two-slime
     * fight ran into (kept=270, promoted=0). Kept switchable so a gate can A/B the change.
     */
    public static volatile boolean replayEarlier = true;

    public static void setReplayEarlier(boolean on) {
        replayEarlier = on;
    }

    /** Latch state of the heap guard (B59); reset at the start of every search. */
    private static volatile boolean guardLatched;

    public static boolean guardLatched() {
        return guardLatched;
    }

    public static void resetGuards() {
        guardLatched = false;
        deferredPhaseStarted = 0L;
        deferredCapped = false;
        // B107: "this step cannot be replayed" is a fact about THIS search; a new search re-learns it.
        rebuildPoison.clear();
        rebuildPoisonList.clear();
        promotedSkippedPoisoned = 0;
        equivMerged = 0;
        planNoticeAt = 0L;
        resetCandidateDiag();
        TurnPlan.reset();
        TargetFocus.reset();
    }

    /*
     * 2.0 Step 0: candidate/fork/merge accounting for the "reduce forks" investigation. These are
     * read-only counters -- no branch decision reads them -- and they reset with the search so a
     * probe can report one search at a time. `-Mode candidates` prints them; the write-set sampler
     * uses the two test hooks below.
     */
    private static int diagLegalCandidates;
    private static int diagAfterCanonical;
    private static int diagAfterTargetFocus;
    private static int diagForks;
    private static int diagComboForks;
    private static int diagReplayForks;
    private static int diagSameLayerDup;
    private static int diagSameLayerMerged;
    private static int diagScoreCalls;
    /**
     * The turn-plan notice is diagnostic, but candidates() runs once per expanded node: logging it
     * every time wrote 19,657 lines (99% of a 20k-node search's log) through Log.write's synchronized
     * flush. One line per second still shows the plan moving; the panel and the search summary carry
     * the answer itself.
     */
    private static long planNoticeAt;
    private static boolean planNoticeDue() {
        long now = System.currentTimeMillis();
        if (now - planNoticeAt < 1000L) {
            return false;
        }
        planNoticeAt = now;
        return true;
    }
    private static int diagAdmitForks;
    private static int diagLateForks;
    private static int diagCaptureCalls;
    private static long diagCaptureNanos;
    private static long diagUndoNanos;
    // Two-phase reuses one parent world for every candidate of a node, and undo returns that world
    // to the same clean state each time. So one journal per world is enough: capturing it per
    // candidate was the dominant new cost (measured 106-191us vs a 134us fork).
    private static World journalWorld;
    private static spirepilot.mirror.UndoJournal journalSnapshot;
    private static Object[] journalCells;
    /** Index: 0 card, 1 potion, 2 end, 3 sel, 4 other. */
    private static final int[] diagCandidatesByKind = new int[5];
    private static final int[] diagForksByKind = new int[5];

    private static void resetCandidateDiag() {
        diagLegalCandidates = 0;
        diagAfterCanonical = 0;
        diagAfterTargetFocus = 0;
        diagForks = 0;
        diagComboForks = 0;
        diagReplayForks = 0;
        diagSameLayerDup = 0;
        diagSameLayerMerged = 0;
        diagScoreCalls = 0;
        diagAdmitForks = 0;
        diagLateForks = 0;
        diagCaptureCalls = 0;
        diagCaptureNanos = 0;
        diagUndoNanos = 0;
        journalWorld = null;
        journalSnapshot = null;
        journalCells = null;
        java.util.Arrays.fill(diagCandidatesByKind, 0);
        java.util.Arrays.fill(diagForksByKind, 0);
    }

    private static int kindIndex(Action a) {
        if (a == null) {
            return 4;
        }
        String k = a.kind;
        if ("card".equals(k)) {
            return 0;
        }
        if ("potion".equals(k)) {
            return 1;
        }
        if ("end".equals(k)) {
            return 2;
        }
        if ("sel".equals(k)) {
            return 3;
        }
        return 4;
    }

    /** Step 0 hook: one line with the last search's candidate/fork/merge accounting. */
    public static String candidateDiag() {
        return "candidates: legal=" + diagLegalCandidates
                + " afterCanonical=" + diagAfterCanonical
                + " afterTargetFocus=" + diagAfterTargetFocus
                + " forks=" + diagForks
                + " comboForks=" + diagComboForks
                + " replayForks=" + diagReplayForks
                + " sameLayerDup=" + diagSameLayerDup
                + " sameLayerMerged=" + diagSameLayerMerged
                + " admitForks=" + diagAdmitForks
                + " lateForks=" + diagLateForks
                + " scoreCalls=" + diagScoreCalls
                + " capUs=" + (diagCaptureCalls == 0 ? 0 : diagCaptureNanos / diagCaptureCalls / 1000L)
                + " undoUs=" + (diagScoreCalls == 0 ? 0 : diagUndoNanos / diagScoreCalls / 1000L)
                + " candByKind=[card=" + diagCandidatesByKind[0]
                + ",potion=" + diagCandidatesByKind[1]
                + ",end=" + diagCandidatesByKind[2]
                + ",sel=" + diagCandidatesByKind[3]
                + ",other=" + diagCandidatesByKind[4] + "]"
                + " forkByKind=[card=" + diagForksByKind[0]
                + ",potion=" + diagForksByKind[1]
                + ",end=" + diagForksByKind[2]
                + ",sel=" + diagForksByKind[3]
                + ",other=" + diagForksByKind[4] + "]";
    }

    /** Step 0 hook: the candidate list one probe expansion would see. */
    public static java.util.List<Action> candidatesForTest(World world) {
        return Solver.candidates(world);
    }

    /** Step 0 hook: apply one action to a fork and hand back the first child world (or null). */
    public static World expandChildForTest(World parent, Action action) {
        java.util.List<Choice> out = Solver.expand(parent, action, 2);
        return out.isEmpty() ? null : out.get(0).child;
    }

    /** Step 1a hook: the digest the search itself records for that child (read before uninstall). */
    public static String expandDigestForTest(World parent, Action action) {
        java.util.List<Choice> out = Solver.expand(parent, action, 2);
        return out.isEmpty() ? null : out.get(0).digest;
    }

    /**
     * The journal for {@code parent}'s clean state, captured once and reused for every candidate of
     * that world. Requires the world installed (capture reads the live engine statics).
     */
    private static spirepilot.mirror.UndoJournal journalFor(World parent) {
        if (parent != journalWorld || journalSnapshot == null) {
            long t0 = System.nanoTime();
            journalSnapshot = spirepilot.mirror.UndoJournal.capture();
            journalCells = parent.cellsSnapshot();
            journalWorld = parent;
            diagCaptureNanos += System.nanoTime() - t0;
            ++diagCaptureCalls;
        }
        return journalSnapshot;
    }

    /**
     * 2.0 two-phase scoring: apply the action to the PARENT world, read the child's Choice, and undo
     * the step. No fork. Returns null when the action opens a screen (the caller falls back to the
     * normal fork path) or when the step fails.
     *
     * <p>The undo is {@link spirepilot.mirror.UndoJournal}, whose exactness is checked by
     * `-Mode undo-check` (F2/F3x3/PW all green).
     */
    static Choice expandScoreOnly(World parent, Action action, int n) {
        Choice probe = new Choice();
        long installStart = System.nanoTime();
        parent.install();
        Solver.profile.install += System.nanoTime() - installStart;
        spirepilot.mirror.UndoJournal journal = null;
        Object[] savedCells = null;
        try {
            journal = Solver.journalFor(parent);
            savedCells = Solver.journalCells;
            ++diagScoreCalls;
            if (action != null) {
                action.turnBefore = GameActionManager.turn;
                action.turnAfter = action.turnBefore;
            }
            long rngBefore = spirepilot.mirror.DiscoveryRandom.count();
            java.util.List<String> playedBefore = Solver.cardsPlayedNames();
            if (action != null) {
                long applyStart = System.nanoTime();
                Legal.apply(action);
                Solver.profile.apply += System.nanoTime() - applyStart;
            }
            if (Driver.pumpUntilSelection(24)) {
                // A screen opened. The fork path answers and forks it; this prototype does not.
                return null;
            }
            if (action != null) {
                action.turnAfter = Solver.turnAfterOf(action.turnBefore);
                if (spirepilot.mirror.DiscoveryRandom.count() != rngBefore) {
                    action.rngNormalized = true;
                }
            }
            Solver.recordAutoPlaysInto(probe.autoPlays,
                    action != null && action.isCard(),
                    action != null ? action.cardName : "",
                    playedBefore, Solver.cardsPlayedNames());
            probe.choice = "";
            probe.choiceDisplay = "";
            probe.choiceUuids = "";
            probe.choicePrints = "";
            probe.screenKinds = "";
            parent.trimPresentation();
            long readBackStart = System.nanoTime();
            parent.readBack();
            Solver.readChoice(probe);
            Solver.profile.readBack += System.nanoTime() - readBackStart;
            if (action != null) {
                action.escaped = probe.escaped;
            }
            probe.child = null;
            return probe;
        } catch (Throwable t) {
            Solver.noteExpandFailure(t);
            return null;
        } finally {
            if (journal != null) {
                long undoStart = System.nanoTime();
                journal.undo();
                diagUndoNanos += System.nanoTime() - undoStart;
            }
            parent.restoreCells(savedCells);
            try {
                long uninstallStart = System.nanoTime();
                parent.uninstall();
                Solver.profile.uninstall += System.nanoTime() - uninstallStart;
            } catch (Throwable ignored) { }
        }
    }

    /** Two-phase: rebuild the world for a child the beam kept, one fork. */
    static World materializeChild(World parent, Action action, String expectedDigest) {
        java.util.List<Choice> out = Solver.expand(parent, action, 2);
        StringBuilder got = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            Choice c = out.get(i);
            if (c != null && c.digest != null) {
                if (got.length() > 0) {
                    got.append(" || ");
                }
                got.append(c.digest);
                if (c.digest.equals(expectedDigest)) {
                    return c.child;
                }
            }
        }
        Log.warn("two-phase materialize: expected=" + expectedDigest
                + " action=" + (action == null ? "?" : action.label) + " got=" + got);
        return null;
    }

    /**
     * 2.0 two-phase materialization: re-apply the kept action on the PARENT (the same path the
     * scoring pass used), readBack so its cells hold the applied state, then fork that applied
     * state. One fork per kept child, and no second engine path to disagree with the digest.
     * Undo + cellsSnapshot/restoreCells put the parent back for the next kept sibling.
     */
    static World materializeTracked(World parent, Action action, String expectedDigest) {
        long installStart = System.nanoTime();
        parent.install();
        Solver.profile.install += System.nanoTime() - installStart;
        spirepilot.mirror.UndoJournal journal = null;
        Object[] savedCells = null;
        try {
            journal = Solver.journalFor(parent);
            savedCells = Solver.journalCells;
            ++diagScoreCalls;
            if (action != null) {
                action.turnBefore = GameActionManager.turn;
                action.turnAfter = action.turnBefore;
            }
            if (action != null) {
                long applyStart = System.nanoTime();
                Legal.apply(action);
                Solver.profile.apply += System.nanoTime() - applyStart;
            }
            if (Driver.pumpUntilSelection(24)) {
                return null;
            }
            if (action != null) {
                action.turnAfter = Solver.turnAfterOf(action.turnBefore);
            }
            parent.trimPresentation();
            long readBackStart = System.nanoTime();
            parent.readBack();
            Choice probe = new Choice();
            Solver.readChoice(probe);
            Solver.profile.readBack += System.nanoTime() - readBackStart;
            if (expectedDigest == null || !expectedDigest.equals(probe.digest)) {
                Log.warn("two-phase tracked materialize: expected=" + expectedDigest
                        + " got=" + probe.digest + " action="
                        + (action == null ? "?" : action.label));
                return null;
            }
            long forkStart = System.nanoTime();
            World child = parent.fork();
            Solver.profile.fork += System.nanoTime() - forkStart;
            ++diagForks;
            ++diagForksByKind[kindIndex(action)];
            child.setDigest(probe.digest);
            return child;
        } catch (Throwable t) {
            Solver.noteExpandFailure(t);
            return null;
        } finally {
            if (journal != null) {
                long undoStart = System.nanoTime();
                journal.undo();
                diagUndoNanos += System.nanoTime() - undoStart;
            }
            parent.restoreCells(savedCells);
            try {
                long uninstallStart = System.nanoTime();
                parent.uninstall();
                Solver.profile.uninstall += System.nanoTime() - uninstallStart;
            } catch (Throwable ignored) { }
        }
    }

    /** Candidate actions collapsed by {@link #canonicalCandidates(List)} in the last search. */
    private static int equivMerged;

    /** Harness/log hook: how many duplicate candidate actions the last search skipped. */
    public static int lastEquivalentMerged() {
        return equivMerged;
    }

    /*
     * B59: "no live branch left, so try the parked candidates" is where an unwinnable elite fight
     * spent 12 of its 15 seconds (4186 nodes + 2000 deferred, then no win anyway). The parked phase
     * is a bonus pass, not the proof, so it gets its own wall-clock ceiling.
     *
     * <p>B103: that ceiling is now charged per pass and scaled to the pass's own budget
     * ({@link #parkedCapFor(long)}), because one search runs several profiles in a row and a single
     * shared latch silently starved every profile after the first. The panel no longer offers a
     * deeper button to escape it (B43): the refusal reason itself is shown instead
     * ({@link PlanText#parkedNote(boolean, int, int, String)}).
     */
    public static volatile long deferredPhaseMs = Long.getLong("spirepilot.deferredPhaseMs", 6000L);
    private static volatile long deferredPhaseStarted;
    private static volatile boolean deferredCapped;

    /** Start the clock the first time a search falls back to its parked candidates. */
    public static void deferredPhaseBegin() {
        if (deferredPhaseStarted == 0L) {
            deferredPhaseStarted = System.currentTimeMillis();
        }
    }

    /** True once the parked-candidate pass has used its ceiling. */
    public static boolean deferredPhaseExpired() {
        if (deferredPhaseMs <= 0L || deferredPhaseStarted == 0L) {
            return false;
        }
        return System.currentTimeMillis() - deferredPhaseStarted > deferredPhaseMs;
    }

    public static boolean deferredPhaseCapped() {
        return deferredCapped;
    }

    /** Marks (and logs once) that the parked pass was cut short. */
    public static void deferredPhaseCap() {
        if (!deferredCapped) {
            deferredCapped = true;
            Log.warn("deferred phase: capped at " + deferredPhaseMs
                    + "ms -- no live branch was left, the parked candidates are the only work left;"
                    + " the result is a survival line, not proof the fight is lost");
        }
    }
    /**
     * B103 (user m03616): the ceiling belongs to ONE pass, not to the whole search. The panel runs
     * several search profiles back to back inside one resetGuards window; the old static latch let
     * profile 1 spend the only 6 seconds and left profiles 2..4 promoting nothing while the log said
     * "kept=2000 promoted=0 budgetLeftMs=2886" -- thousands of parked lines and 3 seconds left to
     * spend them with. A parked pass may now use min(deferredPhaseMs, a quarter of that pass' own
     * budget): the B59 protection (no single parked pass eats the run) survives, and every profile
     * gets its own shot instead of inheriting an empty clock.
     */
    public static long parkedCapFor(long passBudgetMs) {
        long cap = deferredPhaseMs;
        if (passBudgetMs > 0L) {
            cap = Math.min(cap <= 0L ? Long.MAX_VALUE : cap, Math.max(500L, passBudgetMs / 4L));
        }
        return cap;
    }

    /** Marks (and logs once) that one pass' parked work was cut short, naming that pass' ceiling. */
    public static void deferredPhaseCap(long capMs) {
        if (!deferredCapped) {
            deferredCapped = true;
            Log.warn("deferred phase: capped at " + capMs
                    + "ms for this pass -- no live branch was left, the parked candidates are the only"
                    + " work left; the result is a survival line, not proof the fight is lost");
        }
    }

    private static Profile profile = new Profile();

    // ---- B170 (user m20332): name the microSteps that cost more than a slice ------------------
    // The frame budget is checked BETWEEN microSteps (Session.advance), so one expensive step is
    // exactly one long frame. The 2026-11-09 22:22 elite log showed a 40ms slice plan with ~1/s
    // frames of 500-700ms and no evidence of what those steps were; this measures them instead of
    // guessing (loot = PostCombatLoot.settle, which runs inside the step for every winning child).
    /** B170: a slice the player can feel, even when its individual steps look cheap. */
    private static final long SLOW_SLICE_US = 120000L;

    private static final long SLOW_STEP_US = 60000L;
    private static final int SLOW_STEP_LOG_CAP = 40;
    private static int slowSteps;
    private static int slowLogged;
    private static long slowWorstMs;
    private static String slowWorstWhat = "-";
    /** Time spent inside PostCombatLoot.settle for this search (part of the step's own work). */
    private static long lootNanos;

    private static final Map<String, Integer> EXPAND_FAILURES = new LinkedHashMap<String, Integer>();

    private Solver() {
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    /** Last limits line written to the log, so a search only reports a settings change once. */
    private static String loggedLimits = "";

    /**
     * P2-58: say out loud which caps this search runs with. The player edits settings.txt by hand,
     * so without this line there is no way to tell "the tier did not apply" from "the fight was easy".
     */
    static void logLimits() {
        try {
            String line = spirepilot.search.Limits.describe();
            if (!line.equals(Solver.loggedLimits)) {
                Solver.loggedLimits = line;
                Log.info(line);
            }
        } catch (Throwable t) {
            // a settings read must never break a search
        }
    }

    public static Result solve(World world, int n, int n2, long l) {
        BossSplit.noteSearchStart();
        Solver.resetGuards();
        Solver.logLimits();
        try {
            Result result = Solver.solveInternal(world, n, n2, l, 0);
            return result;
        }
        finally {
            World.forceRestore();
        }
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    public static Result solvePortfolio(World world, long l) {
        // B219 (upstream 1.0.19): snapshot the boss group if this search starts on a different one
        // (the 计算 after the first boss fell); a search started while the first is up keeps the
        // fight's snapshot so it can detect the kill.
        BossSplit.noteSearchStart();
        // B59: a parked-candidate ceiling belongs to ONE search. Without this reset the static clock
        // survived the previous search and the next one gave up on its parked work in the first layer.
        Solver.resetGuards();
        Solver.logLimits();
        try {
            Result result = Solver.solvePortfolioInternal(world, l);
            return result;
        }
        finally {
            World.forceRestore();
        }
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    /**
     * P2-8: the beam profiles tried in order, narrow-and-fast first, wide-and-deep last. Same list
     * for the blocking and the sliced portfolio, so "compute" and "deep" run one algorithm and
     * only differ in how much budget they are given (merging the two entry points, user m06154).
     */
    /**
     * B44: the layer cap is a safety net, not a stopping rule (user m13104: "打六火我要条件最好的
     * 战斗路线，要打完打赢；实在赢不了才给最长路线"). A cap of 32/64/96 truncated a Hexaghost fight
     * halfway (the boss was still at 74/264 HP and the panel showed no further steps), because a
     * fight can need 20+ turns = 60+ layers. The real limit is the budget, and the digest set already
     * makes revisiting a state impossible, so a large cap here only guards against a runaway loop.
     */
    /**
     * B146 (user m11490): one gold is worth 80 score points, and spending gold costs the same -- the
     * same rate the growth book used to price gold at (25 gold = 1 HP, 1 HP = 2000 points), but now a
     * direct, always-on term instead of an out-of-combat budget. Measured against the fight's opening
     * gold, so a line that gains 50 gold is worth +4000 and a line that pays 30 gold loses 2400.
     */
    public static final int GOLD_POINTS = 80;

    /**
     * B195 (user 2026-11-19, the 局外: 计 rule): when the board holds a Looter (the fleeing thief)
     * and the switch is on, a winning line that lets it run is pushed below any line that kills it.
     * The rule is scoped to the Looter -- a monster leaving the room is not, by itself, a reason to
     * prefer a kill. Without this the Looter decision was pure arithmetic -- 15-33 gold is 0.6-1.3
     * HP at {@link #GOLD_POINTS}, never enough to pay for the hits a kill takes -- so "wait for it to
     * leave" won and the player read that as "gold is not counted". 1,000,000 = 500 HP, the same tier
     * as a death save and far below the 10,000,000 victory bonus: it is a preference, not a promise
     * (fleeing still beats dying).
     */
    public static final int KILL_FIRST_POINTS = 1000000;
    public static final int MAX_SEARCH_LAYERS = 400;

    /**
     * P2-58: the layer cap comes from the settings tiers (settings.txt {@code limits=low|high|
     * unlimited}), so widening the search is a setting, not a rebuild. HIGH is the historical value.
     */
    private static int[][] portfolioProfiles() {
        int layers = Limits.layers();
        // B172 (user m21118): the widest profile used to be the literal 128, so under
        // limits=unlimited the Boss ladder (QuickSession, Limits.beam()=256) searched wider than
        // an ordinary fight did. It is a ceiling now: never narrower than the historical 128, and
        // never narrower than Limits.beam(). Read per call so a settings change is picked up.
        int top = Math.max(128, Limits.beam());
        return new int[][]{
                {10, layers, 0},
                {28, layers, 0},
                {64, layers, 0},
                {top, layers, 0}};
    }

    /** Test hook: the profile table the search really uses (B172 gate S232). */
    public static int[][] portfolioProfilesForTest() {
        return Solver.portfolioProfiles();
    }
    /** B179 shares; P7's tier driver reuses the same split for the rung ladders inside a tier. */
    static final int[] PORTFOLIO_SHARES = new int[]{35, 25, 25, 15};

    private static Result solvePortfolioInternal(World world, long l) {
        // B179 (user m23836): the four beams share ONE session. This used to build a fresh Session
        // per member from the same root, so the narrow member's expansions were redone -- same
        // boards, same children, same order -- by every wider member. Now a wider rung continues
        // from the layer the previous one reached; only the time/node share per rung remains, via
        // {@code deadlines} (the historical 35/25/25/15).
        long started = System.currentTimeMillis();
        int[][] profiles = Solver.portfolioProfiles();
        // P7 (user m00001): the ladder is now the LADDER INSIDE one potion tier; the tiers themselves
        // (0 potions, 1 potion, ... K) are run by PotionTieredSession and merged on net HP.
        int[] ladder = new int[profiles.length];
        for (int i = 0; i < profiles.length; i++) {
            ladder[i] = profiles[i][0];
        }
        PotionTieredSession session = new PotionTieredSession(world, ladder, profiles[0][1], l, 0);
        long deadline = started + l;
        while (!session.advance(Math.max(4L, deadline - System.currentTimeMillis()))) {
            if (System.currentTimeMillis() > deadline + 2000L) {
                session.requestStop();
            }
        }
        return session.result();
    }

    /** B179: the beams of the portfolio after the narrow rung (the ladder of the shared session). */
    private static int[] rungBeams(int[][] profiles) {
        int[] beams = new int[Math.max(0, profiles.length - 1)];
        for (int i = 1; i < profiles.length; ++i) {
            beams[i - 1] = profiles[i][0];
        }
        return beams;
    }

    /**
     * B179: cumulative wall-clock deadline per rung, from the historical shares of the job budget
     * ({@link #PORTFOLIO_SHARES}). Entry 0 is the narrow rung's deadline, the last is the whole budget.
     */
    static long[] rungDeadlines(int rungs, long budgetMs) {
        long[] out = new long[rungs];
        long cumulative = 0L;
        for (int i = 0; i < rungs; ++i) {
            cumulative += budgetMs * (long)PORTFOLIO_SHARES[Math.min(i, PORTFOLIO_SHARES.length - 1)] / 100L;
            out[i] = cumulative;
        }
        return out;
    }

    /** B171: package-visible so a sliced job (QuickSession) can merge passes the same way. */
    static boolean better(Result result, Result result2) {
        if (result2 == null) {
            return result != null;
        }
        if (result == null) {
            return false;
        }
        // B195: with 局外: 计 and a Looter on the board, a line that kills it outranks a line that
        // lets it leave, before the HP ruler below is read. The in-rung score already prices this;
        // this keeps a narrower rung (or a potion tier) from handing the final answer back to the
        // flee line on net HP.
        int kill = Solver.preferKill(GrowthBook.counting(), result.win, Solver.letFlee(result),
                result2.win, Solver.letFlee(result2));
        if (kill != 0) {
            return kill < 0;
        }
        // B173 (user m21300): both sides of the merge now speak the same number the panel prints
        // (net HP), through the same {@link #compareRoutes}; passing net as the deficit and zeroing
        // postHeal/potionHp keeps that method's order untouched instead of duplicating it here.
        return Solver.compareRoutes(result.win, result.escaped, result.deathSaves,
                Solver.netValueOf(result), 0, 0, result.predictedTurns, result.layersRun,
                result2.win, result2.escaped, result2.deathSaves,
                Solver.netValueOf(result2), 0, 0, result2.predictedTurns,
                result2.layersRun) < 0;
    }

    /**
     * B195: did this winning line end with the Looter still standing -- i.e. it ran instead of dying?
     *
     * <p>Two pieces of evidence, both from the replay: the last step saw a Looter on the board
     * ({@link Step#looterStanding}, read live while that step ran), and the last step still sees its
     * HP (the sandbox reads the board before the room clears, the same evidence B192's leaving note
     * uses). A line that did not replay is not evidence of anything, and a monster that left is not
     * enough on its own -- the rule is the Looter's.
     */
    static boolean letFlee(Result result) {
        if (result == null || !result.win || !result.planVerified
                || result.plan == null || result.plan.isEmpty()) {
            return false;
        }
        Step last = result.plan.get(result.plan.size() - 1);
        if (last == null || !last.looterStanding || last.monsterHp == null) {
            return false;
        }
        for (int i = 0; i < last.monsterHp.length; ++i) {
            if (last.monsterHp[i] > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * B195: the 局外: 计 rule as a pure comparison. -1 = a is better, 1 = b is better, 0 = the rule
     * has nothing to say (counting off, not both wins, or both sides are the same shape) and the
     * caller falls through to the HP ruler.
     */
    public static int preferKill(boolean counting, boolean winA, boolean leftA,
                                 boolean winB, boolean leftB) {
        if (!counting || !winA || !winB || leftA == leftB) {
            return 0;
        }
        return leftA ? 1 : -1;
    }

    /**
     * Route quality, in the order the reference project uses
     * (CombatSolver-main `src\Search\RouteQualityPolicy.cs:98-115` `ComparePrimary`):
     * won -> survives -> death-save uses -> strategic HP deficit -> growth -> combat end turn.
     *
     * Two things the reference explicitly does NOT have here, both of which we used to get wrong:
     *  - leftover BLOCK is not a quality dimension at all. In the reference block only appears in
     *    beam retention (`CombatBeamSolver.BeamRetentionPolicy.Ranking.cs:34-35`
     *    `UsefulDefensiveBlockReserve`), i.e. as a hint for which live nodes to keep, never as a
     *    reason to prefer one finished route over another. So a 9-turn win with 40 block left
     *    cannot beat a 7-turn clean win -- turns decide, block is not read.
     *  - plan LENGTH is not a dimension either. We used to prefer the longer plan, which is the
     *    opposite of "fewer turns is better"; the reference reads the turn the fight ended on.
     *
     * Deficit is in HP: hpLost plus the HP value of the potions spent (PotionBook tiers: 9/14/18).
     * Depth (`layers`) is only the last tiebreak, for lines that neither won nor fled.
     */
    /** Old signature, kept for the gates: no post-combat heal. */
    public static int compareRoutes(boolean win, boolean escaped, int deathSaves,
                                    int hpLoss, int potionHp, int turns, int layers,
                                    boolean win2, boolean escaped2, int deathSaves2,
                                    int hpLoss2, int potionHp2, int turns2, int layers2) {
        return Solver.compareRoutes(win, escaped, deathSaves, hpLoss, 0, potionHp, turns, layers,
                win2, escaped2, deathSaves2, hpLoss2, 0, potionHp2, turns2, layers2);
    }

    /**
     * m22600: the post-combat heal each route would get is subtracted from the HP it lost, so a line
     * that spends a spare energy on "Self Repair" ranks above the same line without it (and a line
     * that drinks potions to survive still pays for them).
     */
    public static int compareRoutes(boolean win, boolean escaped, int deathSaves,
                                    int hpLoss, int postHeal, int potionHp, int turns, int layers,
                                    boolean win2, boolean escaped2, int deathSaves2,
                                    int hpLoss2, int postHeal2, int potionHp2, int turns2, int layers2) {
        if (win != win2) {
            return win ? -1 : 1;
        }
        if (escaped != escaped2) {
            return escaped ? -1 : 1;
        }
        if (deathSaves != deathSaves2) {
            return Integer.compare(deathSaves, deathSaves2);
        }
        // B216 (upstream 1.0.16): signed, exactly like score/netHpValue. The old three max(0, ...)
        // made a 5-HP loss vanish as soon as growth or a post-combat heal covered it.
        int deficit = hpLoss - postHeal + potionHp;
        int deficit2 = hpLoss2 - postHeal2 + potionHp2;
        if (deficit != deficit2) {
            return Integer.compare(deficit, deficit2);
        }
        if (turns != turns2) {
            return Integer.compare(turns, turns2);
        }
        return Integer.compare(layers2, layers);
    }

    private static void noteExpandFailure(Throwable throwable) {
        String string = throwable.getClass().getSimpleName() + ": " + throwable.getMessage();
        Integer n = EXPAND_FAILURES.get(string);
        int n2 = n == null ? 1 : n + 1;
        EXPAND_FAILURES.put(string, n2);
        if (n2 <= 3) {
            Log.warn("expand failed (" + n2 + "x): " + string);
        }
        if (n2 == 1) {
            Log.error("expand failed, stack follows", throwable.getCause() == null ? throwable : throwable.getCause());
        }
    }

    public static void clearExpandFailures() {
        EXPAND_FAILURES.clear();
    }

    public static String expandFailures() {
        StringBuilder stringBuilder = new StringBuilder();
        for (Map.Entry<String, Integer> entry : EXPAND_FAILURES.entrySet()) {
            if (stringBuilder.length() > 0) {
                stringBuilder.append(" | ");
            }
            stringBuilder.append(entry.getValue()).append('x').append(' ').append(entry.getKey());
        }
        return stringBuilder.toString();
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     * Enabled aggressive block sorting
     * Enabled unnecessary exception pruning
     * Enabled aggressive exception aggregation
     */
    /**
     * B124 (user m03444): the cards played so far this turn, in play order, inside the sandbox.
     *
     * <p>GameActionManager clears this list when a new turn starts, so an action that ends a turn
     * gives an empty list on the far side of the call. {@link #recordAutoPlays} treats a list that
     * is not an extension of the one seen before the action as "unknown" and records nothing rather
     * than inventing plays.
     */
    private static java.util.List<String> cardsPlayedNames() {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        try {
            if (AbstractDungeon.actionManager == null
                    || AbstractDungeon.actionManager.cardsPlayedThisTurn == null) {
                return out;
            }
            for (Object o : AbstractDungeon.actionManager.cardsPlayedThisTurn) {
                out.add(o instanceof AbstractCard ? ((AbstractCard) o).name : "");
            }
        } catch (Throwable ignored) {
            // a sandbox that cannot read the list simply records nothing
        }
        return out;
    }

    /**
     * B128 (user m05245): the turn an action ENDED in, never behind the one it started in.
     *
     * <p>After the fight ends, {@code room.endBattle()} calls {@code actionManager.clear()}, which
     * resets {@code GameActionManager.turn} (measured: 11 -> 1). That number is meaningless once
     * there is no fight, and taken literally it rewinds the plan: the panel drew a "第 1 回合" row
     * after the smoke bomb that left the fight. Clamping keeps every action's span >= 0.
     */
    private static int turnAfterOf(int turnBefore) {
        int t = GameActionManager.turn;
        return t < turnBefore ? turnBefore : t;
    }

    /**
     * B124 (user m03444): store the cards the fight played by itself during one action.
     *
     * <p>The player's own card is played first in almost every case, but an action can also fail to
     * play at all (refused, not offered), so the player's card is dropped by position -- the first
     * new entry that carries the action's card name -- instead of by name alone, or two 防御 (one
     * played by the player, one by the fight) would collapse into one entry.
     */
    private static void recordAutoPlays(Action action, java.util.List<String> before,
                                        java.util.List<String> after) {
        java.util.List<String> plays = new java.util.ArrayList<String>();
        Solver.recordAutoPlaysInto(plays, action.isCard(), action.cardName, before, after);
        action.autoPlays = plays.isEmpty() ? java.util.Collections.<String>emptyList() : plays;
    }

    /**
     * B135 (user m07728): the same delta, written into a branch's own list.
     *
     * <p>Expansion walks every answer to a selection screen on its own fork, and each answer decides
     * which card the fight then plays by itself (豹指导 -> PlayCardAction -> NewQueueCardAction).
     * Recording only the probe's all-first run and copying it onto every branch (via withChoice) made
     * the panel print the wrong "（自动：…）" card for any branch that answered differently -- and,
     * worse, made autopilot skip the wrong planned step. The list belongs to the branch, so it is
     * recorded per branch here.
     */
    private static void recordAutoPlaysInto(java.util.List<String> out, boolean ownCard, String ownName,
                                            java.util.List<String> before, java.util.List<String> after) {
        if (after.size() <= before.size()) {
            return;
        }
        for (int i = 0; i < before.size(); ++i) {
            if (!before.get(i).equals(after.get(i))) {
                // the turn restarted under us; the delta would be a lie
                return;
            }
        }
        boolean ownSeen = !ownCard;
        for (int i = before.size(); i < after.size(); ++i) {
            String name = after.get(i);
            if (!ownSeen && name.equals(ownName)) {
                ownSeen = true;
                continue;
            }
            if (name != null && !name.isEmpty()) {
                out.add(name);
            }
        }
    }

    /**
     * B135 (user m07728): the action a branch actually carries -- its answer plus the cards the fight
     * played by itself while that answer resolved. Both loop copies (the blocking portfolio and the
     * sliced session) go through here so a choice can never inherit another branch's auto-plays.
     */
    private static Action actionFor(Choice choice, Action action) {
        // B190 (user m01149): a step that answered a screen with NOTHING still has an answer -- the
        // click on 确定. It used to be folded away entirely (no label, no cached answer), so the
        // panel showed a plain 结束回合 and autopilot had nothing to give the picker.
        Action a = (choice.choice.isEmpty() && choice.screenKinds.isEmpty()) ? action
                : action.withChoice(choice.choice, choice.choiceDisplay, choice.choiceUuids,
                        choice.choicePrints, choice.screenKinds);
        a.autoPlays = Action.copyPlays(choice.autoPlays);
        // B140 (user m09491): the answer travels with the KIND of screen it was written on.
        a.screenKinds = choice.screenKinds;
        return a;
    }

    private static List<Choice> expand(World world, Action action, int n) {
        return Solver.expandCore(world, action, n, true);
    }

    /**
     * B135 (user m07728): the shared walk. {@code applyNow} decides whether the walk applies an
     * Action itself or walks screens an action already queued in the manager opened (the probe's
     * test doubles do the latter, because a mod action cannot be named by the core gates).
     */
    private static List<Choice> expandCore(World world, Action action, int n, boolean applyNow) {
        ArrayList<Choice> out = new ArrayList<Choice>();
        java.util.List<java.util.List<String>> ids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> displays = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> uuids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> prints = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<String> kinds = new java.util.ArrayList<String>();
        // B184: the six profile counters were declared and read but never written, so the slice
        // profile line could only ever print zeros. Charge the real spans here -- one node is exactly
        // fork + install + apply + readBack + digest + uninstall, which is also the split the slow
        // step line prints.
        long forkStart = System.nanoTime();
        World probeWorld = world.fork();
        ++diagForks;
        ++diagForksByKind[kindIndex(action)];
        Solver.profile.fork += System.nanoTime() - forkStart;
        Choice probe = new Choice();
        probe.child = probeWorld;
        boolean installed = false;
        boolean complete = false;
        try {
            long installStart = System.nanoTime();
            probeWorld.install();
            Solver.profile.install += System.nanoTime() - installStart;
            installed = true;
            // B122 (user m02740): the panel draws one row per turn and has to draw the turns the
            // fight skips by itself (TrancePower ends the turn at its start). Both ends of the
            // action are read here, inside the sandbox, where GameActionManager.turn is the
            // sandbox's own turn.
            if (applyNow && action != null) {
                action.turnBefore = GameActionManager.turn;
                action.turnAfter = action.turnBefore;
            }
            // B124 (user m03444): what the fight plays by itself while this action runs. TangPower
            // plays up to its stack count of hand cards on its own; recording the delta of
            // cardsPlayedThisTurn is how the plan learns about them without knowing about Tang.
            // B165 (user m17933): whether this action drew through the normalized open-screen random
            // (a Discovery/power-potion screen generates once instead of once per frame). Sampled
            // around the apply so the panel can mark exactly the steps whose random stream differs
            // from the untouched game's.
            long rngBefore = spirepilot.mirror.DiscoveryRandom.count();
            java.util.List<String> playedBefore = Solver.cardsPlayedNames();
            if (applyNow && action != null) {
                long applyStart = System.nanoTime();
                Legal.apply(action);
                Solver.profile.apply += System.nanoTime() - applyStart;
            }
            complete = expandScreens(ids, displays, uuids, prints, kinds, n, action);
            if (applyNow && action != null) {
                action.turnAfter = Solver.turnAfterOf(action.turnBefore);
                if (spirepilot.mirror.DiscoveryRandom.count() != rngBefore) {
                    action.rngNormalized = true;
                }
            }
            Solver.recordAutoPlaysInto(probe.autoPlays,
                    action != null && action.isCard(),
                    action != null ? action.cardName : "",
                    playedBefore, Solver.cardsPlayedNames());
            probe.choice = Solver.joinSegments(ids, 0);
            probe.choiceDisplay = Solver.joinSegments(displays, 0);
            probe.choiceUuids = Solver.joinSegments(uuids, 0);
            probe.choicePrints = Solver.joinSegments(prints, 0);
            probe.screenKinds = Solver.joinStrings(kinds);
            probeWorld.trimPresentation();
            long readBackStart = System.nanoTime();
            probeWorld.readBack();
            Solver.readChoice(probe);
            Solver.profile.readBack += System.nanoTime() - readBackStart;
            // B129 (user m05700): the escape is a fact about THIS action, not about the session's
            // best node: the plan that gets printed may be rebuilt from another stored line.
            if (action != null) {
                action.escaped = probe.escaped;
            }
            out.add(probe);
        } catch (Throwable t) {
            Solver.noteExpandFailure(t);
            World.forceRestore();
            return out;
        } finally {
            if (installed) {
                try {
                    long uninstallStart = System.nanoTime();
                    probeWorld.uninstall();
                    Solver.profile.uninstall += System.nanoTime() - uninstallStart;
                } catch (Throwable ignored) {
                    // the force-restore path already put the live world back
                }
            }
        }
        int screens = ids.size();
        if (screens == 0) {
            return out;
        }
        if (!complete) {
            // B140 (user m09491): the walk stopped with a picker still waiting, so the digest this
            // probe read back is a HALF-DONE step, not the step's outcome. Storing it is how the
            // sandbox ended up "not having swapped the cards" in a fight that did swap them. A step
            // whose answers do not finish its chain has no branch at all.
            out.clear();
            // B212 (upstream 1.0.12): name the step that could not finish its chain, so "a branch
            // vanished" can be traced to an action instead of guessed from the fight.
            Log.warnEvery("screens-incomplete-step", 5000L, "the answers for step ["
                    + (action == null || action.label == null ? "?" : action.label)
                    + "] did not finish its screen chain; the branch is dropped");
            return out;
        }
        // P2-57 (user m24721): every combination of answers across the screens this one action opens,
        // ordered so the most promising one is tried first, capped by the settings tier. Options are
        // already value-ordered per screen, so the rank sum is the priority (0 = the heuristics' first
        // pick on every screen). The all-first combination is the probe above.
        java.util.List<int[]> combos = Solver.combinations(ids);
        int limit = Math.max(1, Limits.combos());
        for (int i = 0; i < combos.size() && out.size() < limit; i++) {
            int[] pick = combos.get(i);
            World w = world.fork();
            ++diagComboForks;
            Choice choice = new Choice();
            choice.child = w;
            boolean ok = false;
            try {
                w.install();
                ok = true;
                // B135 (user m07728): record what THIS branch's answer made the fight play, not the
                // probe's all-first run (which is what withChoice used to copy onto every branch).
                java.util.List<String> branchPlayedBefore = Solver.cardsPlayedNames();
                if (applyNow && action != null) {
                    Legal.apply(action);
                }
                boolean answered = true;
                java.util.List<String> branchKinds = new java.util.ArrayList<String>();
                java.util.List<String> branchIds = new java.util.ArrayList<String>();
                java.util.List<String> branchDisplays = new java.util.ArrayList<String>();
                java.util.List<String> branchUuids = new java.util.ArrayList<String>();
                java.util.List<String> branchPrints = new java.util.ArrayList<String>();
                for (int s = 0; s < screens && answered; s++) {
                    if (!Driver.pumpUntilSelection(24)) {
                        answered = false;
                        break;
                    }
                    Driver.SelectionKind kind = Driver.selectionKind();
                    // S388: the probe recorded the options of the ALL-FIRST answers. A branch that
                    // answered an earlier screen differently can face a different HAND: the card it
                    // picked is gone (and the card being played is gone after the action). Resolve
                    // this branch's rank against the options the screen ACTUALLY offers now, not
                    // against the probe's list -- that list is how a plan ended up naming a card the
                    // final replay no longer offered, and every tier failed at step 0.
                    java.util.List<List<AbstractCard>> actual = Driver.selectionOptions(
                            Limits.choiceBranches(kind, n));
                    if (kind == Driver.SelectionKind.HAND) {
                        java.util.List<AbstractCard> excludes =
                                new java.util.ArrayList<AbstractCard>(2 + Driver.lastPicked().size());
                        if (action != null && action.isCard() && Driver.lastPlayedCard() != null) {
                            excludes.add(Driver.lastPlayedCard());
                        }
                        if (s > 0) {
                            excludes.addAll(Driver.lastPicked());
                        }
                        if (!excludes.isEmpty() && actual != null && !actual.isEmpty()) {
                            actual = withoutCards(actual, excludes);
                        }
                    }
                    if (actual == null || actual.isEmpty()) {
                        answered = false;
                        break;
                    }
                    int at = Math.min(Math.max(pick[s], 0), actual.size() - 1);
                    java.util.List<AbstractCard> option = actual.get(at);
                    String aIds = Driver.namesOf(option);
                    String aDisplays = Driver.displayNamesOf(option);
                    String aUuids = Driver.uuidsOf(option);
                    String aPrints = Driver.printsOf(option);
                    answered = Driver.resolveSelectionByNames(aIds, aDisplays, aUuids, aPrints);
                    if (answered) {
                        branchKinds.add(kind == null ? "" : kind.name());
                        branchIds.add(aIds);
                        branchDisplays.add(aDisplays);
                        branchUuids.add(aUuids);
                        branchPrints.add(aPrints);
                    }
                    if (answered && Driver.lastAnswerUnfinished()) {
                        // B153: same rule as above, per branch.
                        answered = false;
                    }
                }
                // B140 (user m09491): a branch is only a step outcome when its last answer finished
                // the chain. If the fight opened one more picker than the walk recorded, this branch
                // has no answer for it, and the state would be read mid-chain (the swap never
                // performed, the piles as before) -- the exact silent divergence the user reported.
                if (answered && Driver.settleForReplay(12) != Driver.SelectionKind.NONE) {
                    answered = false;
                }
                if (!answered) {
                    Log.warnEvery("screens-branch", 5000L, "a branch left the screen chain unfinished"
                            + " (answer " + Solver.joinSegments(ids, pick) + "); it is not a step"
                            + " outcome, so it is not stored");
                } else {
                    Solver.recordAutoPlaysInto(choice.autoPlays,
                            action != null && action.isCard(),
                            action != null ? action.cardName : "",
                            branchPlayedBefore, Solver.cardsPlayedNames());
                    w.trimPresentation();
                    w.readBack();
                    Solver.readChoice(choice);
                    // The branch's answers are the ones it actually gave, screen by screen.
                    choice.choice = Solver.joinStrings(branchIds);
                    choice.choiceDisplay = Solver.joinStrings(branchDisplays);
                    choice.choiceUuids = Solver.joinStrings(branchUuids);
                    choice.choicePrints = Solver.joinStrings(branchPrints);
                    choice.screenKinds = Solver.joinStrings(branchKinds);
                    out.add(choice);
                }
            } catch (Throwable t) {
                Solver.noteExpandFailure(t);
                World.forceRestore();
            } finally {
                if (ok) {
                    try {
                        w.uninstall();
                    } catch (Throwable ignored) {
                        // nothing to put back after a failed install
                    }
                }
            }
        }
        return out;
    }

    /**
     * B135 (user m07728) test hook: walk screens an already-queued action opens and report, per
     * branch, "answer => cards the fight played by itself after that answer". The core gates cannot
     * name a mod action, so they queue a test double and read the arrows here -- the same walk the
     * search uses, not a copy of it.
     */
    public static java.util.List<String> expandQueuedAutoForTest(World world, int n) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        java.util.List<Choice> choices = Solver.expandCore(world, null, n, false);
        for (int i = 0; i < choices.size(); i++) {
            Choice c = choices.get(i);
            StringBuilder sb = new StringBuilder();
            sb.append(c.choice);
            sb.append(" => ");
            for (int j = 0; j < c.autoPlays.size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                sb.append(c.autoPlays.get(j));
            }
            out.add(sb.toString());
        }
        return out;
    }

    /**
     * B138 (m08865) test hook: apply one action and report every screen the search's own walk sees
     * (with the options on each) plus the digest the walk leaves behind. The user's fight opened a
     * chain of pickers inside one step (an auto-played 豹指导 picks a card, that card opens two
     * grids); this is how a probe can read what the sandbox actually did with that chain.
     */
    public static java.util.List<String> screenWalkForTest(World world, Action action, int n) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        java.util.List<java.util.List<String>> ids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> displays = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> uuids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> prints = new java.util.ArrayList<java.util.List<String>>();
        World probeWorld = world.fork();
        boolean installed = false;
        try {
            probeWorld.install();
            installed = true;
            if (action != null) {
                Legal.apply(action);
            }
            Solver.expandScreens(ids, displays, uuids, prints,
                    new java.util.ArrayList<String>(), n, action);
            out.add("digest: " + Digest.stable(Digest.ofCurrent()));
        } catch (Throwable t) {
            Solver.noteExpandFailure(t);
            World.forceRestore();
            out.add("walk threw: " + t);
            return out;
        } finally {
            if (installed) {
                try {
                    probeWorld.uninstall();
                } catch (Throwable ignored) {
                    // the force-restore path already put the live world back
                }
            }
        }
        for (int i = 0; i < ids.size(); i++) {
            StringBuilder sb = new StringBuilder();
            sb.append("screen ").append(i + 1).append(": ");
            for (int j = 0; j < ids.get(i).size(); j++) {
                if (j > 0) {
                    sb.append(',');
                }
                sb.append(ids.get(i).get(j));
            }
            out.add(sb.toString());
        }
        return out;
    }

    /**
     * Walks the selection screens one action opens and records every option of every screen.
     *
     * <p>Called with the action already applied, on a throwaway world. It answers each screen with
     * its first (best) option just to reach the next one -- those answers are the all-first
     * combination, so the walk doubles as the first branch instead of costing an extra fork.
     *
     * @param ids      filled with, per screen, the card ids of each option
     * @param displays filled with, per screen, the human names of each option
     * @param uuids    filled with, per screen, the uuids of each option
     * @param n        the caller's option count request (a floor for the settings tier)
     */
    /**
     * S388: the HAND answer list without the card this action is still playing. The engine has
     * already taken that card out of the hand when the picker reads it; the probe can see it for
     * one frame longer, and recording it makes the line unreplayable. Identity, not id/name: two
     * copies of the same card are different physical cards.
     */
    public static java.util.List<List<AbstractCard>> withoutPlayedCard(
            java.util.List<List<AbstractCard>> options, AbstractCard playing) {
        return withoutCards(options, java.util.Collections.singletonList(playing));
    }

    /** S388: remove every option that contains one of the cards the engine no longer offers. */
    public static java.util.List<List<AbstractCard>> withoutCards(
            java.util.List<List<AbstractCard>> options, java.util.List<AbstractCard> excludes) {
        java.util.List<List<AbstractCard>> kept =
                new java.util.ArrayList<List<AbstractCard>>(options.size());
        for (int oi = 0; oi < options.size(); oi++) {
            List<AbstractCard> option = options.get(oi);
            boolean hasExcluded = false;
            if (option != null && excludes != null) {
                for (int ci = 0; ci < option.size() && !hasExcluded; ci++) {
                    for (int e = 0; e < excludes.size(); e++) {
                        if (option.get(ci) == excludes.get(e)) {
                            hasExcluded = true;
                            break;
                        }
                    }
                }
            }
            if (!hasExcluded) {
                kept.add(option);
            }
        }
        return kept;
    }

    private static boolean expandScreens(java.util.List<java.util.List<String>> ids,
                                        java.util.List<java.util.List<String>> displays,
                                        java.util.List<java.util.List<String>> uuids,
                                        java.util.List<java.util.List<String>> prints,
                                        java.util.List<String> kinds, int n, Action action) {
        int maxScreens = Math.max(1, Limits.screens());
        String lastSignature = "";
        int repeats = 0;
        Driver.clearLastPicked();
        for (int s = 0; s < maxScreens; s++) {
            if (!Driver.pumpUntilSelection(24)) {
                // No picker is waiting: the chain this step opened is finished, and the state that
                // follows is the step's real outcome.
                return true;
            }
            Driver.SelectionKind kind = Driver.selectionKind();
            int cap = Limits.choiceBranches(kind, n);
            List<List<AbstractCard>> options = Driver.selectionOptions(cap);
            // S388 (player report 2026-12-14, Fengyun ConvergenceBreakSky+): a mod card can queue
            // a hand-select action from its own use(). The probe can read that picker while the
            // played card is still in the hand object, so the search records an answer of "the
            // card I just played". The final replay starts from a fresh fork, where the engine has
            // already removed it, and the plan becomes unreplayable at step 0. The real engine
            // does not offer the card being played in a HAND picker, so neither may the probe.
            //
            // The same one-frame lag applies to the cards an EARLIER screen of this action picked:
            // the picker takes them out of the hand, but the probe can still offer them to the
            // next screen. Both exclusions are identity-based; the final replay already has the
            // correct hand.
            if (kind == Driver.SelectionKind.HAND) {
                java.util.List<AbstractCard> excludes =
                        new java.util.ArrayList<AbstractCard>(2 + Driver.lastPicked().size());
                if (action != null && action.isCard()) {
                    AbstractCard playing = Driver.lastPlayedCard();
                    if (playing != null) {
                        excludes.add(playing);
                    }
                }
                if (s > 0) {
                    excludes.addAll(Driver.lastPicked());
                }
                if (!excludes.isEmpty() && options != null && !options.isEmpty()) {
                    java.util.List<List<AbstractCard>> kept = withoutCards(options, excludes);
                    if (kept.size() != options.size()) {
                        StringBuilder what = new StringBuilder();
                        for (int e = 0; e < excludes.size(); e++) {
                            if (e > 0) {
                                what.append(',');
                            }
                            what.append(spirepilot.mirror.CardPrint.of(excludes.get(e)));
                        }
                        Log.info("selection: not valid HAND answers (" + what + ") are excluded"
                                + " from the probe's " + options.size() + " option(s)");
                        options = kept;
                    }
                }
            }
            if (options == null || options.isEmpty()) {
                // B140: a picker with nothing to record means the answers for this step are
                // incomplete. Half a chain is not a step outcome; say so instead of storing it.
                Log.warnEvery("screens-empty", 5000L, "a " + kind + " screen opened with no option to"
                        + " record; the answers for this step are incomplete");
                return false;
            }
            java.util.List<String> screenIds = new java.util.ArrayList<String>();
            java.util.List<String> screenDisplays = new java.util.ArrayList<String>();
            java.util.List<String> screenUuids = new java.util.ArrayList<String>();
            java.util.List<String> screenPrints = new java.util.ArrayList<String>();
            for (int i = 0; i < options.size(); i++) {
                screenIds.add(Driver.namesOf(options.get(i)));
                screenDisplays.add(Driver.displayNamesOf(options.get(i)));
                screenUuids.add(Driver.uuidsOf(options.get(i)));
                // B98: the state each option carries, the identity a replay can still resolve after
                // the fork that chose it is gone.
                screenPrints.add(Driver.printsOf(options.get(i)));
            }
            // B212 (upstream 1.0.12): the same screen reopening with the same options is not a
            // chain making progress -- the action is not consuming the answer. Three in a row is
            // enough to stop and name it instead of burning the whole screens cap on it.
            String signature = (kind == null ? "" : kind.name()) + '|' + screenIds;
            if (signature.equals(lastSignature)) {
                if (++repeats >= 3) {
                    Log.warnEvery("screens-reopen", 5000L, "a " + kind + " screen reopened with the"
                            + " same " + options.size() + " option(s) three times; stopping the walk"
                            + " (the action is not consuming the answer)");
                    return false;
                }
            } else {
                lastSignature = signature;
                repeats = 0;
            }
            ids.add(screenIds);
            displays.add(screenDisplays);
            uuids.add(screenUuids);
            prints.add(screenPrints);
            kinds.add(kind == null ? "" : kind.name());
            if (!Driver.resolveSelection(options.get(0))) {
                Log.warnEvery("screens-refused", 5000L, "the walk could not answer screen "
                        + (s + 1) + " (" + kind + "); the answers for this step are incomplete");
                return false;
            }
            if (Driver.lastAnswerUnfinished()) {
                // B153 (user m14038): the answer resumed a queue (an end turn behind the pick) that the
                // completion drain still could not settle. The state that follows is mid-chain, so it
                // is not this step's outcome -- same rule as B140 below.
                Log.warnEvery("screens-unfinished", 5000L, "answering screen " + (s + 1) + " (" + kind
                        + ") resumed work that did not settle; the answers for this step are incomplete");
                return false;
            }
        }
        // B139 (user m08865): reaching the cap is not a quiet end. The walk stops while the acting
        // action is still mid-chain, and the caller would then trim/read back/digest that half-done
        // state as if it were the step's outcome -- the recorded answers and the stored digest then
        // describe a fight that never happened. Pump once more so the last answer settles, and say
        // out loud that the answers are incomplete instead of pretending the chain ended.
        if (Driver.pumpUntilSelection(24)) {
            Log.warnEvery("screens", 5000L, "a step opened more than " + maxScreens
                    + " selection screen(s); the walk stopped there, so the answers recorded for this"
                    + " step are incomplete and the state read back is mid-chain"
                    + " (raise limits.screens= in settings.txt)");
            return false;
        }
        return true;
    }

    /**
     * Test hook (S139): the branch strings expand() would hand the search, for an action that is
     * already queued in the given world. No action is applied -- a mod action that asks twice cannot
     * be replayed by name from the core gates, so they enqueue a test double of the same shape.
     */
    public static java.util.List<String> expandQueuedForTest(World world, int n) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        java.util.List<java.util.List<String>> ids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> displays = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> uuids = new java.util.ArrayList<java.util.List<String>>();
        java.util.List<java.util.List<String>> prints = new java.util.ArrayList<java.util.List<String>>();
        World probeWorld = world.fork();
        boolean installed = false;
        try {
            probeWorld.install();
            installed = true;
            Solver.expandScreens(ids, displays, uuids, prints,
                    new java.util.ArrayList<String>(), n, null);
        } catch (Throwable t) {
            Solver.noteExpandFailure(t);
            World.forceRestore();
            return out;
        } finally {
            if (installed) {
                try {
                    probeWorld.uninstall();
                } catch (Throwable ignored) {
                    // the force-restore path already put the live world back
                }
            }
        }
        if (ids.isEmpty()) {
            return out;
        }
        out.add(Solver.joinSegments(ids, 0));
        java.util.List<int[]> combos = Solver.combinations(ids);
        int limit = Math.max(1, Limits.combos());
        for (int i = 0; i < combos.size() && out.size() < limit; i++) {
            out.add(Solver.joinSegments(ids, combos.get(i)));
        }
        return out;
    }

    /**
     * Index tuples over all screens, minus the all-first one, ordered by summed option rank.
     *
     * <p>A HeadChase opens two screens of ~7 options each: 49 combinations, all real outcomes, all
     * cheap. When the product explodes (three screens of 20) the per-screen lists are truncated to
     * keep the tuple count bounded; the truncated ones are the worst-rated options.
     */
    private static java.util.List<int[]> combinations(java.util.List<java.util.List<String>> ids) {
        final int screens = ids.size();
        int[] sizes = new int[screens];
        int total = 1;
        for (int i = 0; i < screens; i++) {
            sizes[i] = Math.max(1, ids.get(i).size());
            total *= sizes[i];
            if (total > 200000) {
                total = 200001;
                break;
            }
        }
        if (total <= 1) {
            return new java.util.ArrayList<int[]>();
        }
        final int[] cap = new int[screens];
        int product = 1;
        for (int i = 0; i < screens; i++) {
            cap[i] = sizes[i];
            product *= cap[i];
        }
        while (product > 20000) {
            int widest = 0;
            for (int i = 1; i < screens; i++) {
                if (cap[i] > cap[widest]) {
                    widest = i;
                }
            }
            if (cap[widest] <= 1) {
                break;
            }
            --cap[widest];
            product = 1;
            for (int i = 0; i < screens; i++) {
                product *= cap[i];
            }
        }
        java.util.List<int[]> all = new java.util.ArrayList<int[]>();
        int[] idx = new int[screens];
        while (true) {
            int rank = 0;
            for (int i = 0; i < screens; i++) {
                rank += idx[i];
            }
            if (rank > 0) {
                all.add(idx.clone());
            }
            int i = screens - 1;
            while (i >= 0 && idx[i] == cap[i] - 1) {
                idx[i] = 0;
                --i;
            }
            if (i < 0) {
                break;
            }
            ++idx[i];
        }
        java.util.Collections.sort(all, new java.util.Comparator<int[]>() {
            public int compare(int[] a, int[] b) {
                int ra = 0;
                int rb = 0;
                for (int i = 0; i < screens; i++) {
                    ra += a[i];
                    rb += b[i];
                }
                if (ra != rb) {
                    return ra - rb;
                }
                for (int i = 0; i < screens; i++) {
                    if (a[i] != b[i]) {
                        return a[i] - b[i];
                    }
                }
                return 0;
            }
        });
        return all;
    }

    /** One option index per screen, joined with '|' -- the machine form of a chain answer. */
    private static String joinSegments(java.util.List<java.util.List<String>> byScreen, int[] pick) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < byScreen.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            java.util.List<String> screen = byScreen.get(i);
            if (screen == null || screen.isEmpty()) {
                continue;
            }
            int at = pick == null ? 0 : Math.min(Math.max(pick[i], 0), screen.size() - 1);
            sb.append(screen.get(at) == null ? "" : screen.get(at));
        }
        return sb.toString();
    }

    /** The same at one fixed option index (the probe walk always takes index 0). */
    private static String joinSegments(java.util.List<java.util.List<String>> byScreen, int pick) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < byScreen.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            java.util.List<String> screen = byScreen.get(i);
            if (screen == null || screen.isEmpty()) {
                continue;
            }
            int at = Math.min(Math.max(pick, 0), screen.size() - 1);
            sb.append(screen.get(at) == null ? "" : screen.get(at));
        }
        return sb.toString();
    }

    /** One value per screen, joined with '|' (the recorded screen kinds travel the same way). */
    private static String joinStrings(java.util.List<String> byScreen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < byScreen.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(byScreen.get(i) == null ? "" : byScreen.get(i));
        }
        return sb.toString();
    }


    private static void readChoice(Choice choice) {
        choice.hp = Solver.hp();
        choice.potions = Solver.potionsLeft();
        choice.potionHp = Solver.potionValueLeft();
        choice.mhp = Solver.monsterHp();
        choice.maxHealth = Solver.playerMaxHealth();
        choice.gold = Solver.playerGold();
        // m22600: read while this node's world is still installed -- see the field comment.
        choice.postHeal = spirepilot.search.PostCombatHealing.bound();
        Solver.readDeckGrowth(choice);
        choice.block = Solver.block();
        choice.energy = Solver.energyNow();
        choice.powers = Solver.powersNow();
        choice.alive = Solver.aliveCount();
        choice.incoming = IntentDamage.now();
        choice.looter = Solver.looterStanding();
        // B64: the engine's own death flag, not the HP number -- a corpse can be healed back above
        // zero (Bird Faced Urn), so hp alone "revived" a dead branch.
        choice.dead = spirepilot.drive.Driver.playerDead() || choice.hp <= 0;
        choice.win = !choice.dead && Solver.monstersDead();
        choice.escaped = Solver.roomEscaped();
        choice.monsters = Solver.monsterCount();
        // G3 (JUDGMENT.md): both death saves are observable after the fact -- Lizard Tail flips its
        // counter to -2, and Fairy in a Bottle can only leave the potion bar through death.
        choice.fairies = DeathSaves.fairiesInBar();
        choice.lizardTail = DeathSaves.lizardTailSpent();
        long digestStart = System.nanoTime();
        choice.digest = Digest.ofCurrent();
        Solver.profile.digest += System.nanoTime() - digestStart;
        // B176 (user m22904): the digest carries the action manager's phase/queues, which are not
        // part of the board. Record whether the board was finished so the visited key may drop them;
        // a mid-flight sample keeps its raw string, because merging it with the settled sample would
        // merge two different positions (the queue still owes state changes).
        choice.settled = spirepilot.drive.Driver.settled();
        if (!choice.settled) {
            // B178: snapshot the reason NOW; by log time the engine has drained and says "".
            choice.settleWhy = spirepilot.drive.Driver.settleBlock();
        }
        choice.positionKey = Solver.positionKey(choice.digest, choice.settled);
        // L2 (user m17363): the reward screen belongs to the fight that was actually won, so it is
        // read here, inside this node's installed world. GrowthBook.counting() is the same switch the
        // panel calls "局外": off means the player wants the fight's HP arithmetic only.
        if (choice.win && !choice.dead && GrowthBook.counting()) {
            // B170: measured, because this runs for every winning child and was the one part of a
            // step the fork/install/apply profile could not see.
            long lootStart = System.nanoTime();
            choice.loot = PostCombatLoot.settle();
            lootNanos += System.nanoTime() - lootStart;
        }
    }

    /** B170: one step over the slice budget, with the profile split that explains it. */
    static void noteSlowStep(long stepUs, int layer, int nodeIndex, int frontier, Action action,
            int branches, long workMs, long lootMs, long forkMs, long installMs, long applyMs,
            long readBackMs, long digestMs, long uninstallMs) {
        long ms = stepUs / 1000L;
        ++slowSteps;
        String what = action == null ? "-" : action.label;
        if (ms > slowWorstMs) {
            slowWorstMs = ms;
            slowWorstWhat = what;
        }
        if (slowLogged >= SLOW_STEP_LOG_CAP) {
            return;
        }
        ++slowLogged;
        Log.info("slow step: " + ms + "ms layer=" + layer + " node=" + nodeIndex + "/" + frontier
                + " action=" + what + " kind=" + (action == null ? "-" : action.kind)
                + " branches=" + branches + " work=" + workMs + "ms loot=" + lootMs + "ms"
                + " fork=" + forkMs + " install=" + installMs + " apply=" + applyMs
                + " readBack=" + readBackMs + " digest=" + digestMs + " uninstall=" + uninstallMs
                + " (B170)");
    }

    /** B170: per-search counters, reset where a search starts. */
    public static void resetSlowSteps() {
        slowSteps = 0;
        slowLogged = 0;
        slowWorstMs = 0L;
        slowWorstWhat = "-";
        lootNanos = 0L;
    }

    /** B170: one line for the search summary, so a log without the step detail still says the cost. */
    public static String slowStepSummary() {
        long threshold = SLOW_STEP_US / 1000L;
        if (slowSteps == 0) {
            return "none over " + threshold + "ms";
        }
        return slowSteps + " step(s) over " + threshold + "ms, worst " + slowWorstMs + "ms ("
                + slowWorstWhat + "), logged " + slowLogged + ", loot="
                + (lootNanos / 1000000L) + "ms total (B170)";
    }

    public static String profileLine() {
        return profile.line();
    }

    /** Probe-only: zero the B170 span counters so one arm's profile line describes only that arm. */
    public static void resetProfileForTest() {
        profile = new Profile();
        World.tClone = 0L;
        World.tContainer = 0L;
        World.tColor = 0L;
        resetSlowSteps();
    }

    public static int lastTranspositions() {
        return Solver.profile.transpositions;
    }

    public static int lastNodeBudget() {
        return Solver.profile.nodeBudget;
    }

    public static int lastNodesExpanded() {
        return Solver.profile.nodes;
    }

    /**
     * F-task test hook: a snapshot of the EXISTING B176 counters from the last search. This does
     * not count anything new -- it copies the very fields the position-keys log already prints, so
     * the search-efficiency matrix gate can read them without parsing log text.
     */
    private static int b176Unsettled;
    private static int b176MergedByPhase;
    private static int b176Skipped;
    private static int b176Dominated;
    private static int b176RevisitedBetter;
    private static int b176BestScore;
    private static int b176BestAtNode = -1;
    private static int b176BestUpdates;

    public static String lastB176ForTest() {
        return "unsettled=" + b176Unsettled + " mergedByPhase=" + b176MergedByPhase
                + " skipped=" + b176Skipped + " dominated=" + b176Dominated
                + " revisitedBetter=" + b176RevisitedBetter;
    }

    /** F-task: the best-line score of the last search, for the matrix's bestScore column. */
    public static int lastBestScoreForTest() {
        return b176BestScore;
    }

    /** F-task: how many expanded nodes had been walked when the final best score was reached. */
    public static int lastBestAtNodeForTest() {
        return b176BestAtNode;
    }

    /** F-task: how many times the best score improved during the last search. */
    public static int lastBestUpdatesForTest() {
        return b176BestUpdates;
    }

    /**
     * F-task: test-only score-vs-nodes curve. Thresholds are expanded-node counts; the value is
     * the best score known when the search crossed that count (or Integer.MIN_VALUE if the search
     * ended before reaching it). Off by default, so production pays one boolean check per node.
     */
    private static final int[] CURVE_NODES =
            {100, 250, 500, 1000, 2000, 4000, 8000, 16000, 32000, 64000, 128000};
    private static boolean curveForTest;
    private static final int[] curveScores = new int[CURVE_NODES.length];

    public static void setCurveForTest(boolean value) {
        curveForTest = value;
        if (value) {
            java.util.Arrays.fill(curveScores, Integer.MIN_VALUE);
        }
    }

    /** F-task: "n=score" pairs for the thresholds the last search actually crossed. */
    public static String lastCurveForTest() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CURVE_NODES.length; i++) {
            if (curveScores[i] == Integer.MIN_VALUE) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(CURVE_NODES[i]).append('=').append(curveScores[i]);
        }
        return sb.toString();
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    private static Result solveInternal(World world, int n, int n2, long l, int n3) {
        // G2: set the digest extras switch once at search entry, not per node.
        Digest.setKeyExtras(Limits.keyExtras());
        Object object;
        int n4;
        Object object2;
        int n5;
        Node node;
        int n6;
        int n7;
        int n8;
        String string;
        int n9;
        int n10;
        profile = new Profile();
        World.tClone = 0L;
        World.tContainer = 0L;
        World.tColor = 0L;
        Legal.clearPromptCards();
        long l2 = System.currentTimeMillis();
        int n11 = 0;
        int n12 = 0;
        boolean bl = false;
        Choice choice = null;
        ArrayList<Action> arrayList = null;
        int n13 = 0;
        int n14 = 0;
        int n15 = 0;
        int n16 = 0;
        int n17 = 0;
        int fairies0 = 0;
        // P2-35/P2-36: growth is credited against the fight's opening numbers.
        int startMaxHp = 0;
        int startGold = 0;
        GrowthBook.Facts startGrowth = null;
        String string2 = "layers";
        // A3: candidates the beam had to drop, kept as paths so they can be re-run later.
        ArrayList<Deferred> deferred = new ArrayList<Deferred>();
        int promoted = 0;
        int promoNodes = 0;
        int promoExpansions = 0;
        // P2-8: keep searching after the first winning line. `bestWinLayer` is the depth of the
        // first win, `provenOptimal` means the win cannot be improved (zero HP lost, no potion),
        // `frontierDead` means the live frontier ran out at the current beam width.
        int bestWinLayer = -1;
        int layersAfterFirstWin = 0;
        boolean provenOptimal = false;
        boolean frontierDead = false;
        world.install();
        try {
            n10 = Solver.hp();
            n9 = Solver.potionValueLeft();
            startMaxHp = Solver.playerMaxHealth();
            startGold = Solver.playerGold();
            startGrowth = new GrowthBook.Facts(startMaxHp, startGold,
                    Solver.upgradedCards(), Solver.ritualDamage(), n9);
            fairies0 = DeathSaves.fairiesInBar();
            string = Digest.ofCurrent();
        }
        finally {
            world.uninstall();
        }
        world.setDigest(string);
        world.install();
        try {
            n8 = Solver.monsterHp();
            n7 = Solver.block();
            n6 = Solver.aliveCount();
        }
        finally {
            world.uninstall();
        }
        int n18 = Solver.score(0, 0, false, false, 0, n8, n7, n6, 0);
        Node node2 = node = new Node(world, new ArrayList<Action>(), n18, n18, 0, GameActionManager.turn, false, false, Solver.monsterCount(), 0, string);
        // B173: the root costs nothing by definition; every later node computes its own net.
        node2.netHpLoss = 0;
        // 2.0.11: the best line that ends on a turn boundary, for the near-tie handoff below.
        Node bestBoundary = null;
        ArrayList<Node> arrayList2 = new ArrayList<Node>();
        arrayList2.add(node);
        HashSet<String> hashSet = new HashSet<String>();
        Driver.begin();
        try {
            for (n5 = 0; n5 < n2; ++n5) {
                int n19;
                // A0 evidence: how many extra layers were explored AFTER a win was already known.
                if (bestWinLayer >= 0) {
                    ++layersAfterFirstWin;
                }
                if (System.currentTimeMillis() - l2 > l) {
                    string2 = "time";
                    break;
                }
                object2 = new HashMap();
                for (n4 = 0; n4 < arrayList2.size(); ++n4) {
                    object = (Node)arrayList2.get(n4);
                    if (System.currentTimeMillis() - l2 > l) {
                        string2 = "time";
                        break;
                    }
                    if (!hashSet.add(((Node)object).digest)) continue;
                    List<Action> list = Solver.candidates(((Node)object).world);
                    ++n12;
                    if (list.size() > n17) {
                        n17 = list.size();
                    }
                    for (int i = 0; i < list.size(); ++i) {
                        if (System.currentTimeMillis() - l2 > l) {
                            string2 = "time";
                            break;
                        }
                        Action action = list.get(i);
                        List<Choice> list2 = Solver.expand(((Node)object).world, action, 2);
                        for (int j = 0; j < list2.size(); ++j) {
                            Node node3;
                            Choice choice2 = list2.get(j);
                            ++n11;
                            if (list2.size() > 1) {
                                ++n13;
                            }
                            if (choice2.monsters != ((Node)object).monsters) {
                                ++n14;
                            }
                            choice2.child.setDigest(choice2.digest);
                            ArrayList<Action> arrayList3 = new ArrayList<Action>(((Node)object).path);
                            arrayList3.add(Solver.actionFor(choice2, action));
                            if (!choice2.dead && arrayList3.size() > n15) {
                                n15 = arrayList3.size();
                                choice = choice2;
                                arrayList = arrayList3;
                            }
                            // B216 (upstream 1.0.16): keep the net HP SIGNED. The old max(0, ...)
                            // turned a 5 HP difference into 0 whenever growth/post-heal covered it,
                            // so "end the turn" tied with "play Defend" and won on the board terms.
                            int n20 = n10 - choice2.hp;
                            int n21 = Math.max(0, n9 - choice2.potionHp);
                            // P2-35: growth already realized by this line is paid for out of the HP
                            // this node lost, exactly like a potion is (STS2 adds it to the score).
                            GrowthBook.Facts now2 = new GrowthBook.Facts(choice2.maxHealth, choice2.gold,
                                    choice2.upgradedCards, choice2.ritualDamage, choice2.potionHp);
                            int growthHp = GrowthBook.credit(arrayList3, now2, startGrowth);
                            int n20s = n20 - growthHp;
                            int saves2 = DeathSaves.used(fairies0, choice2.fairies, choice2.lizardTail);
                            int n22 = Solver.score(n20s, n21, choice2.win, choice2.dead, n5 + 1, choice2.mhp, choice2.block, choice2.alive, saves2, choice2.gold - startGold, choice2.looter) + (choice2.win ? Solver.lootPoints(choice2.loot) : 0) + (choice2.win ? Solver.healPoints(choice2.postHeal) : 0) + (choice2.win ? GrowthCredit.valueOf(arrayList3) : 0);
                            Node node4 = new Node(choice2.child, arrayList3, n22, Solver.rankOf(n22, choice2.block, choice2.energy, choice2.powers), n20, GameActionManager.turn, choice2.win, choice2.dead, choice2.monsters, saves2, choice2.digest);
                            node4.actKind = action.actionClass;
                            node4.postHeal = choice2.postHeal;
                            node4.loot = choice2.loot;
                            node4.block = choice2.block;
                            node4.incoming = choice2.incoming;
                            node4.netHpLoss = Solver.netHpLoss(n20, growthHp, choice2.postHeal, n21);
                            node4.netHpValue = Solver.netHpValue(n20, growthHp, choice2.postHeal, n21);
                            // 2.0.11: remember the best line that ends on a turn boundary.
                            if (Solver.endsAtTurnBoundary(node4)
                                    && (bestBoundary == null || n22 > bestBoundary.score)) {
                                bestBoundary = node4;
                            }
                            // B173 keeps the ranking alone: score already puts 1 HP at 2000 points and
                            // the board terms (monster HP / alive / block) only break near ties, so a
                            // line that killed more never buys back the HP a worse one already lost.
                            // What changed is that the NUMBER the panel prints is the net one -- and
                            // since user m21803 that number has no loot term.
                            if (n22 > node2.score) {
                                node2 = node4;
                                bl = choice2.escaped && !choice2.win && EscapePolicy.mayRecommendEscape();
                            }
                            if (choice2.win && !choice2.dead) {
                                // P2-8 (JUDGMENT.md): a win is not the end of the search. Keep the
                                // cheapest win found so far -- score already prices 1 HP at 2000
                                // points -- and keep exploring the other live lines, because the
                                // first winning line the beam reaches is often not the cheapest.
                                if (!node2.win || n22 > node2.score) {
                                    node2 = node4;
                                }
                                string2 = "win";
                                if (bestWinLayer < 0) {
                                    bestWinLayer = n5 + 1;
                                }
                                if (provenStopForTest && Limits.provenStop() && n20 == 0 && n21 == 0) {
                                    provenOptimal = true;
                                }
                                // A finished battle has no children: never put a win back into the frontier.
                                continue;
                            }
                            java.util.Map<String, Node> nextMap = (java.util.Map<String, Node>) object2;
                            if ((node3 = nextMap.get(choice2.digest)) != null && n22 <= node3.score) continue;
                            nextMap.put(choice2.digest, node4);
                        }
                    }
                }
                n16 = n5 + 1;
                java.util.Map<String, Node> nextMap2 = (java.util.Map<String, Node>) object2;
                if (nextMap2.isEmpty()) {
                    if (!string2.equals("win")) {
                        string2 = "no-live-branches";
                        frontierDead = true;
                    }
                    break;
                }
                // A0 (docs/SEARCH-OPTIONS.md §7): never stop just because a winning line was
                // found. The search keeps using its budget until it can prove the result cannot be
                // improved (zero HP lost, zero potions), the live frontier runs dry, or the
                // budget/layer limit is reached. `bestWinLayer` is kept for the log only.
                ArrayList arrayList4 = new ArrayList(nextMap2.values());
                Collections.sort(arrayList4, new Comparator<Node>(){

                    @Override
                    public int compare(Node node, Node node2) {
                        // B215: noised rank decides the cut; see Solver.lineNoise.
                        int rankA = node.rank + node.noise;
                        int rankB = node2.rank + node2.noise;
                        if (rankA != rankB) {
                            return rankB - rankA;
                        }
                        if (node.score != node2.score) {
                            return node2.score - node.score;
                        }
                        return node.digest.compareTo(node2.digest);
                    }
                });
                arrayList2 = new ArrayList();
                int beam = Solver.effectiveBeam(n);
                // A1: optional rollout re-ranking of the candidates that could still make the beam.
                if (Solver.rolloutEnabled()) {
                    Solver.rerankByRollout(arrayList4, Math.max(beam, beam * Solver.ROLLOUT_REFINE_FACTOR));
                }
                n19 = Math.min(n3, arrayList4.size());
                // 1.0.6 (C1): the same diversity cut as the panel's sliced session.
                arrayList2 = Solver.trimBeam(arrayList4, beam, n19);
                // A3: everything the beam could not keep is parked, not dropped. Beam position now
                // decides the order in which lines are tried, not whether they are ever tried.
                if (Solver.deferredEnabled()) {
                    java.util.Set<Node> kept = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Node, Boolean>());
                    kept.addAll(arrayList2);
                    for (int i = 0; i < arrayList4.size(); ++i) {
                        Node overflow = (Node)arrayList4.get(i);
                        if (!kept.contains(overflow)) {
                            Solver.defer(deferred, overflow, n5 + 1);
                        }
                    }
                }
            }
        }
        finally {
            Driver.end();
        }
        // ---- B44: never hand back a line that stops in the middle of a fight ----
        // A beam search can run out of live branches while one long line is still healthy: with the
        // Hexaghost fixture the frontier died at layer 37 and the panel showed the fight "ending"
        // with the boss at 71/264 HP. The rule (user m13104) is: keep going until the battle really
        // ends -- a win, or a line that dies -- and only then report the longest survival line.
        int extendedHpLoss = 0;
        boolean lineFinished = false;
        long left = l - (System.currentTimeMillis() - l2);
        if (Solver.promotionDepth() == 0 && Solver.extendDepth() == 0) {
            Log.info("extend check: choice=" + (choice != null) + " steps=" + (arrayList == null ? -1 : arrayList.size())
                    + " reason=" + string2 + " left=" + left + " proven=" + provenOptimal);
        }
        if (choice != null && arrayList != null && !provenOptimal
                && !"win".equals(string2) && left >= MIN_EXTEND_MS
                && Solver.extendDepth() < MAX_EXTEND_DEPTH) {
            int depth = Solver.extendDepth();
            EXTEND_DEPTH.set(depth + 1);
            Result sub = null;
            World seed = Solver.stateAfter(world, arrayList);
            try {
                sub = seed == null ? null : Solver.solveInternal(seed, n, Solver.MAX_SEARCH_LAYERS, left, 0);
            } catch (Throwable throwable) {
                Log.warn("extend from the deepest node failed: " + throwable);
            } finally {
                EXTEND_DEPTH.set(depth);
            }
            if (Solver.extendDepth() == 0) {
                Log.info("extend probe: sub=" + (sub == null ? "null" : sub.summary())
                        + " plan=" + (sub == null || sub.plan == null ? -1 : sub.plan.size())
                        + " child=" + (choice.child == null ? "null" : "world"));
            }
            if (sub != null) {
                promoNodes += sub.nodes;
                promoExpansions += sub.expansions;
                if (sub.plan != null && !sub.plan.isEmpty()) {
                    ArrayList<Action> combined = new ArrayList<Action>(arrayList);
                    for (int i = 0; i < sub.plan.size(); ++i) {
                        combined.add(sub.plan.get(i).action);
                    }
                    if (combined.size() > arrayList.size()) {
                        int combinedHp = (n10 - choice.hp) + sub.hpLoss;
                        arrayList = combined;
                        n15 = combined.size();
                        if (sub.win) {
                            int saves2 = node2.deathSaves + sub.deathSaves;
                            int sscore = Solver.score(combinedHp, 0, true, false, sub.predictedTurns, 0, 0, 0, saves2)
                                    + Solver.healPoints(sub.postHeal) + Solver.lootPoints(sub.loot);
                            node2 = new Node(choice.child, combined, sscore, sscore, combinedHp,
                                    sub.predictedTurns, true, false, choice.monsters, saves2, choice.digest);
                            node2.postHeal = sub.postHeal;
                            node2.loot = sub.loot;
                            // B173: the continuation's own post-fight heal is credited; its loot is not
                            // (user m21803: rewards never pay for lost HP).
                            node2.netHpLoss = Solver.netHpLoss(combinedHp, 0, sub.postHeal, 0);
                            node2.netHpValue = Solver.netHpValue(combinedHp, 0, sub.postHeal, 0);
                            string2 = "win";
                            Log.info("extend: the deepest line was continued to a win (+"
                                    + sub.plan.size() + " actions)");
                        } else {
                            extendedHpLoss = sub.hpLoss;
                            Log.info("extend: the deepest line was continued by " + sub.plan.size()
                                    + " more actions (hpLoss +" + sub.hpLoss + ")");
                        }
                    }
                }
            }
        }

        // ---- A3: spend the leftover budget on the candidates the beam had to drop ----
        // B103: same accounting as the sliced path's Session.promote(), so "deferred>0,
        // promoted==0" always comes with the refusal that caused it.
        String promoWhy = null;
        int promoDepthSkip = 0;
        int promoRebuildFail = 0;
        int promoPoisoned = 0;
        if (!provenOptimal && !deferred.isEmpty() && Solver.promotionDepth() < MAX_PROMOTION_DEPTH) {
            Solver.deferredPhaseBegin();
            Solver.sortDeferred(deferred);
            for (int i = 0; i < deferred.size(); ++i) {
                long remaining = l - (System.currentTimeMillis() - l2);
                // P2-41: the limit follows the budget left, not a fixed 6. See promotionLimit().
                int promoLimit = Solver.promotionLimit(remaining);
                if (promoted >= promoLimit) {
                    if (promoWhy == null) {
                        promoWhy = "已回放 " + promoted + " 条，到预算允许的上限";
                    }
                    break;
                }
                // B44: keep a slice of the budget for "finish the line" below; promotions are a
                // refinement, a battle that ends is the answer the player asked for.
                long extensionReserve = Math.max(300L, l / EXTEND_RESERVE_DIV);
                if (Solver.deferredPhaseExpired()) {
                    Solver.deferredPhaseCap();
                    if (promoWhy == null) {
                        promoWhy = "停牌阶段已用完 " + Solver.deferredPhaseMs + "ms（一次搜索共用）";
                    }
                    break;
                }
                if (remaining - extensionReserve < MIN_PROMOTION_MS) {
                    if (promoWhy == null) {
                        promoWhy = "剩余预算不足一次回放（还留了收尾用的预留）";
                    }
                    break;
                }
                Deferred entry = deferred.get(i);
                if (entry.layer >= n2) {
                    ++promoDepthSkip;
                    continue;
                }
                // B107: a step this search already proved it cannot replay -- do not spend the time
                // again, and count the line as skipped rather than failed.
                if (Solver.poisonedStepOf(entry.path) != null) {
                    ++promoPoisoned;
                    ++Solver.promotedSkippedPoisoned;
                    continue;
                }
                long materializeAt = System.currentTimeMillis();
                World seed = Solver.materialize(world, entry);
                Solver.notePromotionCost(System.currentTimeMillis() - materializeAt);
                if (seed == null) {
                    ++promoRebuildFail;
                    continue;
                }
                ++promoted;
                int depth = Solver.promotionDepth();
                Result sub;
                PROMOTION_DEPTH.set(depth + 1);
                try {
                    sub = Solver.solveInternal(seed, n, Math.max(1, n2 - entry.layer),
                            Math.max(MIN_PROMOTION_MS, remaining - extensionReserve), 0);
                }
                finally {
                    PROMOTION_DEPTH.set(depth);
                }
                promoNodes += sub.nodes;
                promoExpansions += sub.expansions;
                if (sub.plan == null || sub.plan.isEmpty()) {
                    continue;
                }
                int combinedHp = entry.hpLoss + sub.hpLoss;
                if (sub.win && (!node2.win || combinedHp < node2.hpLoss)) {
                    ArrayList<Action> combined = new ArrayList<Action>(entry.path);
                    for (int s = 0; s < sub.plan.size(); ++s) {
                        combined.add(sub.plan.get(s).action);
                    }
                    if (combined.size() <= entry.path.size()) {
                        continue;
                    }
                    int saves2 = entry.deathSaves + sub.deathSaves;
                    int sscore = Solver.score(combinedHp, 0, true, false, sub.predictedTurns, 0, 0, 0, saves2)
                            + Solver.healPoints(sub.postHeal) + Solver.lootPoints(sub.loot);
                    node2 = new Node(seed, combined, sscore, sscore, combinedHp, sub.predictedTurns, true, false, node2.monsters, saves2, entry.digest);
                    node2.postHeal = sub.postHeal;
                            node2.loot = sub.loot;
                    node2.netHpLoss = Solver.netHpLoss(combinedHp, 0, sub.postHeal, 0);
                    string2 = "win";
                    if (bestWinLayer < 0) {
                        bestWinLayer = entry.layer;
                    }
                    if (combinedHp == 0 && sub.provenOptimal && provenStopForTest && Limits.provenStop()) {
                        provenOptimal = true;
                        break;
                    }
                }
            }
            if (Solver.promotionDepth() == 0) {
                Log.info("A3 deferred: kept=" + deferred.size() + " promoted=" + promoted
                        + " limit=" + Solver.promotionLimit(l - (System.currentTimeMillis() - l2))
                        + " costMs=" + Math.round(Solver.promotionCostMs())
                        + " samples=" + Solver.promotionCostSamples()
                        + " budgetLeftMs=" + Math.max(0L, l - (System.currentTimeMillis() - l2)));
            }
        }
        // 2.0.11: the blocking path gets the same near-tie handoff as Session.finish -- a line that
        // stops mid-turn with an unblocked hit loses to a boundary-ending line within one HP.
        if (l > 0L && l < Long.MAX_VALUE / 4L) {
            node2 = Solver.preferBoundaryLine(node2, bestBoundary);
        }
        n5 = 0;
        object2 = node2.path;
        n4 = node2.hpLoss;
        // B63: the "time" / "layers" reason was overwriting "win" as soon as the budget ran out
        // during the refine phase (A0 keeps searching after the first win). The fallback below then
        // saw "no win" and replaced a zero-damage winning line with the deepest LOSING line, while
        // still reporting win=true. Whether a win exists is node2.win, not the reason string.
        if (node2.win && !"win".equals(string2)) {
            Log.info("search: a win was already found when the search stopped (" + string2 + ")");
            string2 = "win";
        }
        if (!"win".equals(string2) && arrayList != null && arrayList.size() > node2.path.size()) {
            List<Step> list;
            int n24 = Math.max(0, n10 - choice.hp) + extendedHpLoss;
            // B43: once the search has found no winning line at all, the useful answer is the
            // longest line that survives, not the cheapest short one. The old rule demanded
            // hpLoss <= best + max(6, hp/5), so a 34-step line that dies at the end lost to a
            // 9-step stub and the panel ended mid-fight with the boss alive.
            arrayList = (ArrayList<Action>) Solver.finishLine(world, (List<Action>)arrayList, 8);
            lineFinished = Boolean.TRUE.equals(LINE_FINISHED.get());
            n15 = arrayList.size();
            List<Step> list3 = list = Solver.replay(world, (List<Action>)arrayList);
            if (list != null && list.size() == arrayList.size()) {
                object2 = arrayList;
                n4 = n24;
                n5 = 1;
                Log.info("route: no win found, reporting the deepest playable line (" + arrayList.size() + " actions, hpLoss=" + n24 + ")");
            } else {
                Log.info("route: the deepest line was not usable (steps=" + arrayList.size()
                        + " hpLoss=" + n24 + " bestSteps=" + node2.path.size()
                        + " replayed=" + (list == null ? -1 : list.size()) + ")");
            }
        }
        object = Solver.replay(world, (List<Action>)object2);
        int failedAt = Solver.lastReplayFailedAt();
        int replayedSteps = object == null ? 0 : ((List<?>)object).size();
        int plannedSteps = ((List<?>)object2).size();
        boolean verified = failedAt < 0 && replayedSteps == plannedSteps;
        String failedOn = Solver.lastReplayFailedOn();
        Solver.profile.nodes = n11 + promoNodes;
        Solver.profile.transpositions = hashSet.size();
        if (Solver.promotionDepth() == 0) {
            Log.info(profile.line());
        }
        // G2 (JUDGMENT.md): `win` stays the engine's verdict; the reference's extra `actionCount > 0`
        // condition is carried separately as Result.completeVictory (see 4e in JUDGMENT.md).
        Result result5 = new Result((List<Step>)object, node2.win, n4, node2.turn, n11 + promoNodes, n12 + promoExpansions, System.currentTimeMillis() - l2, string2, n16, n17, Legal.promptCards(), Solver.planEscaped((List<Step>)object, bl), n2, n13, n14, n15, node2.deathSaves, n5 != 0);
        result5.startHp = n10;
        result5.postHeal = node2.win ? Math.max(0, node2.postHeal) : 0;
        result5.loot = node2.win ? node2.loot : null;
        // B173 (user m21300): the number the panel and the merge read. The deepest-line
        // replacement (n5 != 0) has no heal or loot to credit, so its net is its raw loss.
        result5.netHpLoss = n5 != 0 ? n4 : node2.netHpLoss;
        result5.netHpValue = n5 != 0 ? Solver.netHpValue(n4, 0, 0, 0) : node2.netHpValue;
        result5.planVerified = verified;
        result5.planFailedAt = failedAt;
        result5.planFailedOn = failedOn;
        result5.planRequested = plannedSteps;
        if (!verified) {
            Log.warn("the printed line is shorter than the one the search found (replayed "
                    + replayedSteps + " of " + plannedSteps + " steps, first failure at "
                    + failedAt + (failedOn.isEmpty() ? "" : " on " + failedOn) + "); it is not offered as a win");
        }
        result5.provenOptimal = node2.win && provenOptimal;
        result5.lineFinished = lineFinished || node2.win;
        result5.frontierExhausted = frontierDead;
        result5.frontierLeft = frontierDead ? 0 : arrayList2.size();
        // Every way out of the loop except a dry frontier is a limit (time, node cap, layer cap,
        // stop request), so the flag needs no reason parsing.
        result5.cutShort = !frontierDead;
        result5.layersAfterFirstWin = layersAfterFirstWin;
        result5.deferred = deferred.size();
        result5.promoted = promoted;
        if (promoted == 0 && !deferred.isEmpty()) {
            result5.deferredWhy = promoWhy != null ? promoWhy
                    : Solver.parkedRefusal(promoDepthSkip, 0, 0, promoRebuildFail, promoPoisoned);
        }
        return result5;
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    public static List<Step> replay(World world, List<Action> list) {
        ArrayList<Step> arrayList = new ArrayList<Step>();
        REPLAY_FAILED_AT.set(Integer.valueOf(-1));
        REPLAY_FAILED_ON.set("");
        REPLAY_FAILURE.set("");
        World world2 = world.fork();
        Driver.begin();
        try {
            world2.install();
            try {
                // P0: the board the first step starts from, under the execution profile.
                String preExec = Digest.ofCurrentForExecution();
                for (int i = 0; i < list.size(); ++i) {
                    Action action = list.get(i);
                    // B85 (m23938 / m24017): the turn a step belongs to is the turn it was TAKEN in,
                    // read BEFORE the action runs. Read afterwards, an end-turn step already reports
                    // the turn it advanced into and an extra-turn card (Vault) reports the NEXT turn,
                    // so both used to be guessed back with a "-1" inside Gameplay.turnOfStep(). That
                    // guess is wrong whenever the turn does not advance (poison killing the last
                    // monster inside the end turn -> the step was filed under turn 0 and the plan was
                    // dropped) and wrong for a CARD that advances it (Vault -> filed under the next
                    // turn). AutoWatcher records the same fact instead of reconstructing it: the card
                    // is tagged as ending the turn and its turn pipeline advances the turn
                    // (C:/Users/YOKI/Desktop/AutoWatcher-main src/WatcherVerbs.cs:272-282 and
                    // docs/VERIFICATION.md:72-74).
                    int turnBefore = GameActionManager.turn;
                    // B126: remember both ends on the action too, so the Step this replay builds
                    // reports how many turns the action moved the fight through.
                    action.turnBefore = turnBefore;
                    // B135 (user m07728): the plan that gets printed and executed is THIS replay, so
                    // its "（自动：…）" list is recorded here as well -- a line rebuilt from the
                    // deferred pool may never have passed through the branch that learned it.
                    java.util.List<String> replayPlayedBefore = Solver.cardsPlayedNames();
                    // B147 (user m12327): the sandbox's side of the play trace. Every play inside
                    // this action (the player's card and whatever the fight plays by itself) lands
                    // on the engine-side trace with the random position it happened at, so the plan
                    // carries what the simulation did and the live fight can be compared play by
                    // play instead of by a hand diff that cannot see order, duplicates or RNG.
                    long traceMark = spirepilot.mirror.PlayTrace.mark();
                    Legal.applyOrRefuse(action);
                    // The plan stores the answer it chose for any screen the action opened
                    // (Action.choice). Replaying without answering it left HAND_SELECT/GRID/
                    // card-reward screens open, so endTurn became a no-op and the line died at the
                    // next "no card at hand index N" -- the reason reported plans were far shorter
                    // than the explored line and autopilot had to recompute mid-fight.
                    // B78 (user m21889): a planned answer the screen does not offer means this
                    // line cannot be reproduced. The old fallback guessed with
                    // resolveSelectionHeuristically(), which answered with a different card and
                    // shifted every later hand position -- the printed plan and the verified plan
                    // were then two different games.
                    Solver.answerForReplay(action);
                    Solver.recordAutoPlays(action, replayPlayedBefore, Solver.cardsPlayedNames());
                    action.turnAfter = Solver.turnAfterOf(turnBefore);
                    world2.trimPresentation();
                    world2.readBack();
                    String execPost = Digest.ofCurrentForExecution();
                    Step step = new Step(action, Digest.ofCurrent(),
                            spirepilot.mirror.RngStamp.of(),
                            spirepilot.mirror.PlayTrace.describe(traceMark),
                            turnBefore, Solver.hp(), Solver.block(), EnergyPanel.totalCount,
                            Solver.monsterHps(), Solver.monsterMaxHps(), Solver.monsterNames(),
                            preExec, execPost);
                    preExec = execPost;
                    step.looterStanding = Solver.looterStanding();
                    arrayList.add(step);
                }
            }
            finally {
                world2.uninstall();
            }
        }
        catch (Throwable throwable) {
            World.forceRestore();
            REPLAY_FAILED_AT.set(Integer.valueOf(arrayList.size()));
            REPLAY_FAILED_ON.set(arrayList.size() < list.size() && list.get(arrayList.size()) != null
                    ? list.get(arrayList.size()).label : "");
            if (throwable instanceof ReplayException) {
                String kind = ((ReplayException)throwable).kind;
                String detail = String.valueOf(throwable.getMessage());
                // The message already names the bucket ("… : not-offered: …"); do not say it twice.
                REPLAY_FAILURE.set(detail.indexOf(kind) >= 0 ? detail : kind + ": " + detail);
            } else {
                REPLAY_FAILURE.set(String.valueOf(throwable));
            }
            Log.warn("plan replay failed at step " + arrayList.size() + ": " + throwable);
        }
        finally {
            Driver.end();
        }
        return arrayList;
    }

    /**
     * P3-A (user m07004): the board a plan walks into, kept instead of thrown away.
     *
     * <p>{@link #replay} uninstalls its sandbox in a {@code finally}, so the state the last step
     * reached dies with it. That is right for verification -- the answer is the steps -- but it
     * makes the obvious speedup impossible: the next search has to start from the live board and
     * re-derive a position the previous replay already had in hand. This variant does the same
     * walk, then captures the end board (as a fork), its digest and its RNG position while the
     * sandbox is still installed, and hands all of it back.
     *
     * <p>The end board is a full {@link World}: it is NOT installed here, so the caller owns it and
     * may feed it to a {@link QuickSession} whenever it likes. It must be dropped as soon as it is
     * no longer needed -- it is a whole clone of the combat.
     *
     * <p>{@code complete} is false when any step threw; the caller must then treat the whole thing
     * as "no prediction" and solve from the live board as before. The replay failure fields carry
     * the same meaning they do for {@link #replay}.
     */
    public static final class ReplayEnd {
        /** The steps that actually ran, exactly as {@link #replay} reports them. */
        public final List<Step> steps;
        /** The board after the last step, or null when the walk did not finish. */
        public final World end;
        /** {@code Digest.ofCurrent()} read on the sandbox after the last step. */
        public final String endDigest;
        /** {@code RngStamp.of()} read on the sandbox after the last step. */
        public final String endRng;
        /** True only when every step ran and the end board was captured. */
        public final boolean complete;

        ReplayEnd(List<Step> steps, World end, String endDigest, String endRng, boolean complete) {
            this.steps = steps;
            this.end = end;
            this.endDigest = endDigest == null ? "" : endDigest;
            this.endRng = endRng == null ? "" : endRng;
            this.complete = complete;
        }
    }

    /*
     * P3-A: same walk as replay(), plus the end board. Kept in this class because every helper the
     * walk needs (cardsPlayedNames / turnAfterOf / recordAutoPlays / hp / block / monsterHps /
     * monsterMaxHps / monsterNames) is private here.
     */
    public static ReplayEnd replayKeepingEnd(World world, List<Action> list) {
        ArrayList<Step> arrayList = new ArrayList<Step>();
        World kept = null;
        String endDigest = "";
        String endRng = "";
        boolean complete = false;
        REPLAY_FAILED_AT.set(Integer.valueOf(-1));
        REPLAY_FAILED_ON.set("");
        REPLAY_FAILURE.set("");
        World world2 = world.fork();
        Driver.begin();
        try {
            world2.install();
            try {
                String preExec = Digest.ofCurrentForExecution();
                for (int i = 0; i < list.size(); ++i) {
                    Action action = list.get(i);
                    int turnBefore = GameActionManager.turn;
                    action.turnBefore = turnBefore;
                    java.util.List<String> replayPlayedBefore = Solver.cardsPlayedNames();
                    long traceMark = spirepilot.mirror.PlayTrace.mark();
                    Legal.applyOrRefuse(action);
                    Solver.answerForReplay(action);
                    Solver.recordAutoPlays(action, replayPlayedBefore, Solver.cardsPlayedNames());
                    action.turnAfter = Solver.turnAfterOf(turnBefore);
                    world2.trimPresentation();
                    world2.readBack();
                    String execPost = Digest.ofCurrentForExecution();
                    Step step = new Step(action, Digest.ofCurrent(),
                            spirepilot.mirror.RngStamp.of(),
                            spirepilot.mirror.PlayTrace.describe(traceMark),
                            turnBefore, Solver.hp(), Solver.block(), EnergyPanel.totalCount,
                            Solver.monsterHps(), Solver.monsterMaxHps(), Solver.monsterNames(),
                            preExec, execPost);
                    preExec = execPost;
                    step.looterStanding = Solver.looterStanding();
                    arrayList.add(step);
                }
                // P3-A: this is the only place the end board exists -- read it before uninstall().
                endDigest = Digest.ofCurrent();
                endRng = spirepilot.mirror.RngStamp.of();
                kept = world2.fork();
                complete = true;
            }
            finally {
                world2.uninstall();
            }
        }
        catch (Throwable throwable) {
            World.forceRestore();
            REPLAY_FAILED_AT.set(Integer.valueOf(arrayList.size()));
            REPLAY_FAILED_ON.set(arrayList.size() < list.size() && list.get(arrayList.size()) != null
                    ? list.get(arrayList.size()).label : "");
            if (throwable instanceof ReplayException) {
                String kind = ((ReplayException)throwable).kind;
                String detail = String.valueOf(throwable.getMessage());
                REPLAY_FAILURE.set(detail.indexOf(kind) >= 0 ? detail : kind + ": " + detail);
            } else {
                REPLAY_FAILURE.set(String.valueOf(throwable));
            }
            Log.warn("plan replay (keeping the end board) failed at step " + arrayList.size()
                    + ": " + throwable);
        }
        finally {
            Driver.end();
        }
        return new ReplayEnd(arrayList, kept, endDigest, endRng, complete);
    }

    /**
     * B174 (user m21993 / m22084): what a planned potion actually buys the line.
     *
     * <p>The search charges the potion its {@link PotionBook} HP (9 for a standard one, 18000 points)
     * before it prefers a line, but nothing in the log ever said WHICH part of the fight that bought,
     * so "it drank a potion that changed nothing" could be neither confirmed nor refuted. This
     * rebuilds the same plan with every potion step removed and reports the first step where the two
     * lines diverge -- the step where the potion's effect actually showed up.
     *
     * <p>Read-only: it replays into a fork, puts the replay failure fields back and returns a line
     * for the log. It never touches the search, the result or the plan.
     */
    static String potionCounterfactual(World root, List<Action> plan, List<Step> with, int startHp) {
        if (root == null || plan == null || plan.isEmpty()) {
            return "";
        }
        ArrayList<Action> stripped = new ArrayList<Action>();
        ArrayList<Integer> at = new ArrayList<Integer>();
        int potions = 0;
        for (int i = 0; i < plan.size(); ++i) {
            Action a = plan.get(i);
            if (a != null && "potion".equals(a.kind)) {
                ++potions;
                continue;
            }
            stripped.add(a);
            at.add(Integer.valueOf(i));
        }
        if (potions == 0) {
            return "";
        }
        int failedAtBefore = Solver.lastReplayFailedAt();
        String failedOnBefore = Solver.lastReplayFailedOn();
        String failureBefore = Solver.lastReplayFailure();
        List<Step> without = Solver.replay(root, stripped);
        int failedAt = Solver.lastReplayFailedAt();
        String failure = Solver.lastReplayFailure();
        REPLAY_FAILED_AT.set(Integer.valueOf(failedAtBefore));
        REPLAY_FAILED_ON.set(failedOnBefore);
        REPLAY_FAILURE.set(failureBefore);
        boolean ok = failedAt < 0 && without != null && without.size() == stripped.size();
        String firstDiff = "none";
        if (with != null && without != null) {
            int n = Math.min(without.size(), at.size());
            for (int k = 0; k < n; ++k) {
                int planAt = at.get(k).intValue();
                if (planAt >= with.size()) {
                    break;
                }
                Step a = with.get(planAt);
                Step b = without.get(k);
                if (Solver.potionStepDiffers(a, b)) {
                    firstDiff = "@" + (planAt + 1) + " with[" + Solver.potionStepDesc(a) + "] without["
                            + Solver.potionStepDesc(b) + "]";
                    break;
                }
            }
        }
        Step lastWith = with == null || with.isEmpty() ? null : with.get(with.size() - 1);
        Step lastWithout = without == null || without.isEmpty() ? null : without.get(without.size() - 1);
        String line = "potion counterfactual (B174): potions=" + potions + " plan=" + plan.size()
                + " stripped=" + stripped.size() + " replayOk=" + ok
                + " with{loss=" + Math.max(0, startHp - (lastWith == null ? startHp : lastWith.hp))
                + " " + Solver.potionStepDesc(lastWith) + "}"
                + " without{loss=" + Math.max(0, startHp - (lastWithout == null ? startHp : lastWithout.hp))
                + " " + Solver.potionStepDesc(lastWithout) + "}"
                + " firstDiff=" + firstDiff;
        if (!ok) {
            line = line + " failure=" + failure;
        }
        return line;
    }

    /**
     * B174 gate hook: the HP value of the potions left in the bar -- the number the search subtracts
     * at a node to price what the route spent (see {@link #potionValueLeft}).
     */
    public static int potionValueForTest() {
        return Solver.potionValueLeft();
    }

    /** B174 gate hook: the counterfactual line for a plan (empty when the plan spends no potion). */
    public static String potionCounterfactualForTest(World root, List<Action> plan, List<Step> with, int startHp) {
        return Solver.potionCounterfactual(root, plan, with, startHp);
    }

    /**
     * B174 gate hook: the numeric twin of {@link #potionCounterfactual}. It replays the same plan with
     * every potion step removed and reports what that costs, so a gate can ask the only question the
     * log line cannot answer by eye: did the potion buy more than its PotionBook price?
     *
     * <p>Returns {@code {hpLossWithout, potions, replayOk?1:0, winWithout?1:0}} or null when the plan
     * spends no potion. "win" means the stripped replay walked the WHOLE plan and ended with every
     * monster down and the player alive -- i.e. the potions were not needed at all.
     */
    public static int[] potionSkipForTest(World root, List<Action> plan, int startHp) {
        if (root == null || plan == null || plan.isEmpty()) {
            return null;
        }
        ArrayList<Action> stripped = new ArrayList<Action>();
        int potions = 0;
        for (int i = 0; i < plan.size(); ++i) {
            Action a = plan.get(i);
            if (a != null && "potion".equals(a.kind)) {
                ++potions;
                continue;
            }
            stripped.add(a);
        }
        if (potions == 0) {
            return null;
        }
        int failedAtBefore = Solver.lastReplayFailedAt();
        String failedOnBefore = Solver.lastReplayFailedOn();
        String failureBefore = Solver.lastReplayFailure();
        List<Step> without = Solver.replay(root, stripped);
        int failedAt = Solver.lastReplayFailedAt();
        REPLAY_FAILED_AT.set(Integer.valueOf(failedAtBefore));
        REPLAY_FAILED_ON.set(failedOnBefore);
        REPLAY_FAILURE.set(failureBefore);
        boolean ok = failedAt < 0 && without != null && without.size() == stripped.size();
        Step last = without == null || without.isEmpty() ? null : without.get(without.size() - 1);
        boolean allDown = last != null && last.monsterHp != null;
        if (allDown) {
            for (int i = 0; i < last.monsterHp.length; ++i) {
                if (last.monsterHp[i] > 0) {
                    allDown = false;
                }
            }
        }
        boolean alive = last != null && last.hp > 0;
        int loss = last == null ? 0 : Math.max(0, startHp - last.hp);
        return new int[]{loss, potions, ok ? 1 : 0, ok && allDown && alive ? 1 : 0};
    }

    private static boolean potionStepDiffers(Step a, Step b) {
        if (a == null || b == null) {
            return a != b;
        }
        if (a.hp != b.hp || a.block != b.block || a.energy != b.energy || a.turn != b.turn) {
            return true;
        }
        if (a.monsterHp == null || b.monsterHp == null || a.monsterHp.length != b.monsterHp.length) {
            return true;
        }
        for (int i = 0; i < a.monsterHp.length; ++i) {
            if (a.monsterHp[i] != b.monsterHp[i]) {
                return true;
            }
        }
        return !(a.digest == null ? "" : a.digest).equals(b.digest == null ? "" : b.digest);
    }

    /**
     * B176 (user m22904): the key two samples of the SAME board share. With a settled board the
     * transient action-manager fields are stripped ({@link Digest#stable}); a mid-flight sample
     * keeps its raw digest, because a queue that has not run yet is a different position, not a
     * presentation difference.
     *
     * <p>1.0.5 (B2): {@link #blockView(String)} reuses this format to isolate the player's block.
     */
    /**
     * 1.0.5 (B2): a position key with the player's block value blanked, plus that value.
     *
     * <p>Only used by the opt-in dominance prune: two boards that are otherwise identical and
     * differ in block are not the same node, but the one with more block is weakly better in every
     * continuation, so the weaker one is dropped instead of consuming beam slots.
     */
    static final class BlockView {
        final String key;
        final int block;

        BlockView(String key, int block) {
            this.key = key;
            this.block = block;
        }
    }

    static BlockView blockView(String positionKey) {
        if (positionKey == null) {
            return null;
        }
        int p = positionKey.indexOf("| P hp=");
        if (p < 0) {
            return null;
        }
        int b = positionKey.indexOf(" b=", p);
        if (b < 0) {
            return null;
        }
        int v = b + 3;
        int end = positionKey.indexOf(' ', v);
        if (end < 0) {
            return null;
        }
        int block;
        try {
            block = Integer.parseInt(positionKey.substring(v, end));
        } catch (Throwable t) {
            return null;
        }
        return new BlockView(positionKey.substring(0, v) + positionKey.substring(end), block);
    }

    /** Harness hook (B176): the visited key a digest would get at the given settle state. */
    public static String positionKeyForTest(String digest, boolean settled) {
        return Solver.positionKey(digest, settled);
    }

    /** B176: how many "kept raw" reasons were printed in this process (bounded, log only). */
    private static int settleReasonLogged;

    /**
     * F-task test hook: when true, the RNG stream position (13 counters, {@link
     * spirepilot.mirror.RngStamp#of()}) is folded into the search equality key, so two boards that
     * look identical but sit at different random positions are no longer merged. False by default:
     * production behaviour and the saved line are byte-for-byte unchanged (gate S284).
     */
    private static boolean rngKeyForTest;

    /** Test hook: enable/disable RNG-in-position-key for the next searches. Default off. */
    public static void setRngKeyForTest(boolean value) {
        rngKeyForTest = value;
    }

    /**
     * S289 test hook: when false, a zero-HP-loss zero-potion win no longer sets "proven optimal",
     * so the search keeps exploring. Default true = production. Used only to measure what the stop
     * costs; never set by the panel.
     */
    private static boolean provenStopForTest = true;

    public static void setProvenStopForTest(boolean value) {
        provenStopForTest = value;
    }

    /** Test hook: read the RNG-in-key switch (false unless a matrix variant turned it on). */
    public static boolean rngKeyForTest() {
        return rngKeyForTest;
    }

    static String positionKey(String digest, boolean settled) {
        if (digest == null) {
            return "";
        }
        if (rngKeyForTest) {
            String rng = spirepilot.mirror.RngStamp.of();
            return settled ? Digest.stable(digest + "|rng=" + rng) : digest + "|rng=" + rng;
        }
        return settled ? Digest.stable(digest) : digest;
    }

    private static String potionStepDesc(Step s) {
        if (s == null) {
            return "hp=- b=- e=- mhp=- pw=-";
        }
        int mhp = 0;
        if (s.monsterHp != null) {
            for (int i = 0; i < s.monsterHp.length; ++i) {
                mhp += s.monsterHp[i];
            }
        }
        return "hp=" + s.hp + " b=" + s.block + " e=" + s.energy + " mhp=" + mhp + " " + Solver.potionPowers(s.digest);
    }

    private static String potionPowers(String digest) {
        if (digest == null) {
            return "pw=-";
        }
        int i = digest.indexOf(" pw=");
        if (i < 0) {
            return "pw=-";
        }
        int j = digest.indexOf(' ', i + 4);
        return j < 0 ? digest.substring(i + 1) : digest.substring(i + 1, j);
    }


    /**
     * Answers the select screen an action opened while a line is being rebuilt (B79, user m22205).
     *
     * <p>Two things matter here. (1) The plan's uuid decides which PHYSICAL card to pick, so the
     * replay copies the search's answer instead of choosing again -- an id matches the upgraded and
     * the plain copy, a name matches two identical copies in hand. (2) A refusal is retried ONCE
     * after letting the engine settle: the screen can open a few updates after the action that opens
     * it, so "the screen does not offer X" on the first read is sometimes only "not yet". Only a
     * refusal that survives the settle is a fact about the line, and it is raised with a bucket
     * (not-offered / not-settled) so the log can be read without guessing which one happened.
     */
    public static void answerForReplay(Action a) {
        if (a.isSelection()) {
            // B162: the answer IS the action. Legal.apply() already filled the picker and closed it,
            // so asking here again would pump a screen that is no longer open -- and refuse a line
            // that just replayed correctly.
            return;
        }
        String[] choices = Solver.segments(a.choice);
        if (choices.length <= 1) {
            // B106: ask the same question expansion asks ("is a screen WAITING for an answer"), not
            // "which screen enum is set". A screen the game is only closing is not a decision, and
            // reading it as one is what made a plan step demand an answer it never had.
            // B190 (user m01149): a screen answered with nothing is still a screen this step walked
            // (screenKinds is what says so), so the replay has to wait for it and confirm it empty
            // instead of treating the step as "asked nothing".
            boolean expected = (a.choice != null && !a.choice.isEmpty())
                    || (a.screenKinds != null && !a.screenKinds.isEmpty());
            if (!Driver.isAwaitingSelection()) {
                if (!expected) {
                    // No answer was recorded and no screen is waiting: this step asked nothing.
                    return;
                }
                // B108: the plan DID record an answer for this step, so a screen was expected here.
                // Returning silently would turn "this line cannot be replayed" into "it played fine"
                // -- exactly the kind of quiet pass the user forbade (m04606). Give the engine a few
                // frames (a screen can open a tick late) and then refuse with the real state.
                if (!Driver.pumpUntilSelection(8) || !Driver.isAwaitingSelection()) {
                    throw new ReplayException("not-settled", "the plan answered a screen ("
                            + a.choice + ") but none opened (" + Driver.selectionState() + ")");
                }
            }
            Solver.checkScreenKind(Solver.at(Solver.segments(a.screenKinds), 0), a, 1);
            Solver.answerOneScreen(a.choice, a.choiceDisplay, a.choiceUuids, a.choicePrints, a);
            Solver.checkChainFinished(a, 1);
            return;
        }
        // B86 / P2-57: one action can ask several questions in a row (HeadChase picks from the
        // discard pile and then from the draw pile). The plan stores one answer per screen, '|'
        // separated, and the replay answers them in the order the engine opens them.
        String[] displays = Solver.segments(a.choiceDisplay);
        String[] uuids = Solver.segments(a.choiceUuids);
        String[] prints = Solver.segments(a.choicePrints);
        String[] kinds = Solver.segments(a.screenKinds);
        for (int i = 0; i < choices.length; i++) {
            if (!Driver.pumpUntilSelection(24)) {
                // B140 (user m09491): the chain the plan recorded ends before the plan's answers
                // do. Stopping here would hand a mid-chain state to the caller as if it were the
                // step's outcome, so refuse the line instead.
                throw new ReplayException("chain-unfinished", "the line cannot be replayed: the step"
                        + " answered " + i + " of " + choices.length + " recorded screen(s) and the"
                        + " fight opened no more (" + Driver.selectionState() + ")");
            }
            Solver.checkScreenKind(Solver.at(kinds, i), a, i + 1);
            Solver.answerOneScreen(choices[i], Solver.at(displays, i), Solver.at(uuids, i),
                    Solver.at(prints, i), a);
        }
        Solver.checkChainFinished(a, choices.length);
    }

    /**
     * B140 (user m09491): the screen now open must be the KIND the answer was written on.
     *
     * <p>The plan used to carry only the answers, so a replay filled whatever picker happened to be
     * open: when TangPower auto-played a different card, the answer landed on the wrong screen, the
     * mod's action read an empty selection and quietly did nothing, and the sandbox kept a state the
     * real fight never had. A mismatch is not a guess to fix -- it means this line is not replayable.
     */
    private static void checkScreenKind(String recorded, Action a, int screenNo) {
        if (recorded == null || recorded.isEmpty()) {
            return;
        }
        Driver.SelectionKind now = Driver.selectionKind();
        String here = now == null ? "NONE" : now.name();
        if (!recorded.equals(here)) {
            throw new ReplayException("screen-mismatch", "the line cannot be replayed: answer "
                    + screenNo + " of " + Solver.describeChoice(a) + " was recorded on a " + recorded
                    + " screen, but a " + here + " screen is open (" + Driver.selectionState() + ")");
        }
    }

    /**
     * B140 (user m09491): after the plan's last answer the chain has to be over.
     *
     * <p>If the fight opens one more picker, the plan has no answer for it. Reading the state there
     * is reading a half-done step (a swap that never ran, the piles unchanged) -- the silent
     * divergence the user reported. Refusing keeps the search honest: such a line is dropped rather
     * than stored with a state that never happened.
     */
    private static void checkChainFinished(Action a, int answered) {
        Driver.SelectionKind left = Driver.settleForReplay(12);
        if (left != Driver.SelectionKind.NONE) {
            throw new ReplayException("chain-unfinished", "the line cannot be replayed: after "
                    + answered + " answer(s) (" + Solver.describeChoice(a) + ") a " + left
                    + " screen is still waiting and the plan has none for it");
        }
    }

    /** Answers exactly one screen with one recorded answer, retrying once after a settle. */
    private static void answerOneScreen(String choice, String display, String uuids, String prints,
                                        Action a) {
        if (Driver.resolveSelectionByNames(choice, display, uuids, prints)) {
            return;
        }
        String first = Driver.lastSelectionFailure();
        Driver.SelectionKind after = Driver.settleForReplay(16);
        if (after != Driver.SelectionKind.NONE
                && Driver.resolveSelectionByNames(choice, display, uuids, prints)) {
            Log.info("replay selection: answered " + Solver.describeChoice(a) + " after settling "
                    + Driver.lastSettlePumps() + " update(s) (first try said " + first + ")");
            return;
        }
        String second = Driver.lastSelectionFailure();
        throw new ReplayException(after == Driver.SelectionKind.NONE ? "not-settled" : "not-offered",
                "the line cannot be replayed: " + second
                        + (first.equals(second) ? "" : " -- the first read said " + first));
    }

    /** Splits a plan's '|' separated chain into one entry per screen ("" -> empty array). */
    private static String[] segments(String joined) {
        if (joined == null || joined.isEmpty()) {
            return new String[0];
        }
        return joined.split("\\|", -1);
    }

    /** Element {@code i} of an array that may be shorter than the chain. */
    private static String at(String[] values, int i) {
        return values != null && i < values.length ? values[i] : "";
    }

    /** The plan's answer, written for a human ("" when the step needs no answer). */
    private static String describeChoice(Action a) {
        if (a == null || a.choice == null || a.choice.isEmpty()) {
            return "?";
        }
        String text = a.choiceDisplay == null || a.choiceDisplay.isEmpty() ? a.choice : a.choiceDisplay;
        return text.replace("|", " → ");
    }

    private static int rankOf(int n, int n2, int n3, int n4) {
        return n + n2 * 4 + n3 * 40 + n4 * 150;
    }

    /**
     * 2.0.11 (player report 2026-12-13): the hit a terminal would take if the turn ended where it
     * stands.
     *
     * <p>Every node is scored as if it were the end of the line, but a node that has not ended the
     * turn still owes the enemy's attack. Without this term a line that spent all its energy on
     * attacks scored as if the incoming damage never happened, so it beat a line that ended the turn
     * with block -- and the player ate the hit.
     *
     * <p>The risk is {@code max(0, incoming - block)}: the damage the current intents would deal
     * through the current block. A winning or already-dead line has no further turn; a line whose
     * last action was an end turn has already paid. It is an estimate, not a simulation: powers that
     * rewrite incoming damage (Intangible, Buffer, multi-hit modifiers on the monster side) are not
     * modelled here, so it may over-price a protected turn. Over-pricing is the safe direction --
     * it can only make the search prefer a line that finished its turn.
     */
    private static int endTurnRisk(Action action, Choice c) {
        if (c == null || c.win || c.dead) {
            return 0;
        }
        if (action == null || action.isEndTurn()) {
            return 0;
        }
        return Math.max(0, c.incoming - c.block);
    }

    /**
     * 2.0.11: the last action that closes a turn, or -1.
     *
     * <p>This is the boundary a partial plan is cut back to before delivery: a plan that stops
     * inside a turn is not carried into that turn's middle, because the next solve then starts with
     * the energy already spent. Trimming keeps every executable step inside a complete turn.
     */
    static int lastTurnBoundary(List<Action> path) {
        if (path == null) {
            return -1;
        }
        for (int i = path.size() - 1; i >= 0; i--) {
            Action a = path.get(i);
            if (a != null && a.isEndTurn()) {
                return i;
            }
        }
        return -1;
    }

    /** True when the path ends with an end turn (or is a win, which has no next turn to close). */
    private static boolean endsAtTurnBoundaryPath(List<Action> path, boolean win) {
        if (win) {
            return true;
        }
        return lastTurnBoundary(path) == (path == null ? -1 : path.size() - 1);
    }

    /**
     * 2.0.11: true when this line ends where a new turn begins.
     *
     * <p>The old check was {@code turnAt > horizonRootTurn}, which only says "a later turn was
     * reached" -- a card played in turn 3 has {@code turnAt=3} and passed as "finished a turn".
     * The boundary is the last ACTION being an end turn (or a win).
     */
    private static boolean endsAtTurnBoundary(Node n) {
        return n != null && endsAtTurnBoundaryPath(n.path, n.win);
    }

    /** 2.0.11: the end-turn hit this terminal would take (0 when it ends on a boundary or wins). */
    private static int midTurnRisk(Node n) {
        if (n == null || n.win || endsAtTurnBoundary(n)) {
            return 0;
        }
        return Math.max(0, n.incoming - n.block);
    }

    /**
     * 2.0.11: the score used to pick the DELIVERED line.
     *
     * <p>The raw {@code score} stays the beam's ruler: a mid-turn node may still be about to play
     * its block, so charging the end-turn risk there pruned good branches (S285 caught the 20k
     * control dropping from 9999951 to 9943942 when the risk was baked into every node). Delivery is
     * different -- if the search stops at this node, the hit is real.
     */
    private static int deliveryScore(Node n) {
        return n.score - midTurnRisk(n);
    }

    /**
     * 2.0.11: swap a half-turn best line for the best boundary-ending line when they are within
     * {@link #HALF_TURN_MARGIN} and the half turn would still take an end-turn hit.
     *
     * <p>A clearly better half turn is kept on purpose: its score already charged the hit, and
     * {@link #finishLine} closes the turn before the handoff. This only breaks near ties in favour
     * of a clean turn boundary, which is what the player asked for ("过渡到一个回合的一半").
     */
    private static Node preferBoundaryLine(Node best, Node boundary) {
        if (best == null || best.win || boundary == null) {
            return best;
        }
        int risk = Solver.midTurnRisk(best);
        if (risk <= 0) {
            return best;
        }
        int bestHonest = Solver.deliveryScore(best);
        int boundaryHonest = Solver.deliveryScore(boundary);
        if (Solver.shouldPreferBoundary(bestHonest, risk, boundaryHonest)) {
            Log.info("plan: best line stopped mid-turn (" + risk + " HP at the end turn, delivery "
                    + bestHonest + "); delivering the boundary line (" + boundaryHonest + ")");
            return boundary;
        }
        Log.info("plan: half a turn kept (" + risk + " HP at the end turn, delivery " + bestHonest
                + ", boundary line " + boundaryHonest + ")");
        return best;
    }

    /** 2.0.11: the near-tie rule itself, shared with the gate so the margin cannot drift. */
    static boolean shouldPreferBoundary(int bestScore, int risk, int boundaryScore) {
        return risk > 0 && boundaryScore >= bestScore - HALF_TURN_MARGIN;
    }

    private static int energyNow() {
        try {
            return AbstractDungeon.player == null ? 0 : AbstractDungeon.player.energy.energy;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static int powersNow() {
        try {
            return AbstractDungeon.player == null ? 0 : AbstractDungeon.player.powers.size();
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * 2.0.11: how much worse (in score points) a boundary-ending line may be and still be preferred
     * over a half-turn line. 1 HP = 2000 points (JUDGMENT.md G5), so this is "within one HP": a
     * clean handoff is worth a scratch, not a real loss of value.
     */
    static final int HALF_TURN_MARGIN = 2000;

    private static int score(int n, int n2, boolean bl, boolean bl2, int n3, int n4, int n5, int n6, int deathSaves) {
        return score(n, n2, bl, bl2, n3, n4, n5, n6, deathSaves, 0);
    }

    /**
     * B146 (user m11490): the same formula plus the gold term. {@code goldDelta} is the node's gold
     * minus the fight's opening gold, so it is negative when the line spent gold. A dead line keeps
     * its flat -50M penalty: no amount of gold rescues it.
     *
     * <p>B199: "is a thief still standing" is read from the board installed RIGHT NOW. That is only
     * correct for a caller that scored inside the board it means (the rollout, the gates). Search
     * nodes must use the overload below with the flag they read inside their own world -- the search
     * scores after the child's world is uninstalled, so this overload sees the LIVE fight, which
     * still has the thief on it. That is exactly how the kill preference became a no-op.
     */
    private static int score(int n, int n2, boolean bl, boolean bl2, int n3, int n4, int n5, int n6, int deathSaves, int goldDelta) {
        return score(n, n2, bl, bl2, n3, n4, n5, n6, deathSaves, goldDelta,
                Solver.looterStanding());
    }

    /**
     * B199: the same formula, with the thief fact handed in by the caller.
     *
     * <p>{@code looterLeft} must be read inside the node's own world ({@link Choice#looter}); the
     * node's board decides whether that line let the thief run. Reading the live board here instead
     * (B195's first cut) meant every winning node with any monster HP left was penalised by
     * KILL_FIRST_POINTS -- including the node that had just killed the thief -- because the search
     * scores after the child's world is uninstalled and the live fight still holds the thief. The
     * kill and the flee then scored the same 1,000,000 points apart on HP alone, and the cheaper
     * flee line won. Observed in the user's Looter+Mugger fight (2026-11-19): the delivered plan
     * ended turns and let both run while a 20 HP Looter was killable.
     */
    private static int score(int n, int n2, boolean bl, boolean bl2, int n3, int n4, int n5, int n6, int deathSaves, int goldDelta, boolean looterLeft) {
        if (bl2) {
            return -50000000 - n * 100;
        }
        // One strategic HP deficit, then the board terms (JUDGMENT.md G1). n = HP lost,
        // n2 = HP value of the potions spent (PotionBook: 9 / 14 / 18 per tier), n3 = layer (turn),
        // n4 = monster HP, n5 = block, n6 = monsters alive.
        //
        // G5 (JUDGMENT.md): the exchange rates are explicit and pinned by gate S53, because this is
        // the one place where a single number replaces the reference's route-quality tuple:
        //   1 HP = 2000, 1 monster HP = 0.01 HP, 1 living monster = 0.2 HP,
        //   1 block = 0.001 HP, 1 layer = 0.0005 HP.
        // A potion is no longer a constant: the reference prices one by tier
        // (CombatSolver-main src\Search\PotionValuationRegistry.cs:58-70, 9/14/18 HP), and a route's
        // potion cost is the sum of the tiers it actually drank.
        // Leftover BLOCK is deliberately not a route-quality dimension: the reference reads block
        // only in beam retention (`CombatBeamSolver.BeamRetentionPolicy.Ranking.cs:34-35`
        // `UsefulDefensiveBlockReserve`), never when it ranks finished routes. Here it stays as a
        // small retention hint for LIVE / losing lines (a 9-turn win with 40 block must not beat a
        // 7-turn clean win), and dropped entirely once the route wins. Route ordering itself lives in
        // `compareRoutes`, which does not read block at all.
        int deficit = spirepilot.search.StrategicDeficit.of(n, 0, 0, 0, n2);
        int n7 = bl ? 10000000 : 0;
        // n3 (the layer the fight ended on) is subtracted below, i.e. a quicker win scores higher.
        int board = n4 * 20 + n6 * 400 + (bl ? 0 : n5 * 2) + n3;
        // G3 (JUDGMENT.md): a route that burned Lizard Tail / a Fairy in a Bottle ranks below a route
        // that did not, even at lower HP -- "fewer death saves" outranks "less HP lost" in the
        // reference's route-quality tuple. 1,000,000 points = 500 HP, so it is effectively a
        // lexicographic tier that still stays far below the 10,000,000 victory bonus.
        //
        // B195/B199: n4 > 0 on a WIN means the fight ended with a monster still on the board. Only a
        // fleeing thief (Looter, or the Act-2 Mugger, which runs the same EscapeAction) can do that
        // in vanilla, and user 2026-11-19 scoped the rule to it: with 局外: 计, killing the thief
        // outranks letting it run. The fact comes from the node (see the overload's comment).
        int leftAlive = bl && n4 > 0 && looterLeft && goldRate() > 0
                ? KILL_FIRST_POINTS : 0;
        return n7 - deficit * spirepilot.search.StrategicDeficit.POINTS_PER_HP - board
                - DeathSaves.points(deathSaves) + goldDelta * goldRate() - leftAlive;
    }

    /**
     * B146 (user m11490 + m11767): gold is an out-of-combat gain, so it is priced only while the panel
     * says "局外: 计". Reading the switch here -- instead of copying it into a flag -- keeps one owner
     * for that meaning: the same switch that prices max HP, upgrades and ritual damage also prices
     * gold. {@link GrowthBook#counting()} is a cached read; the per-node growth credit already calls
     * into {@link GrowthBook} every node, so this adds no new synchronisation cost.
     */
    public static int goldRate() {
        return GrowthBook.counting() ? GOLD_POINTS : 0;
    }

    /**
     * The exact score formula, exposed for gate S53 (JUDGMENT.md G2/G5) so the exchange rates and
     * the win/block invariant cannot drift silently. Production code always goes through the search.
     */
    public static int scoreOf(int hpLost, int potionsSpent, boolean win, boolean dead,
                              int layers, int monsterHp, int block, int monstersAlive) {
        return scoreOf(hpLost, potionsSpent, win, dead, layers, monsterHp, block, monstersAlive, 0);
    }

    /** Same formula plus the G3 death-save term (JUDGMENT.md). */
    public static int scoreOf(int hpLost, int potionsSpent, boolean win, boolean dead,
                              int layers, int monsterHp, int block, int monstersAlive,
                              int deathSaves) {
        return scoreOf(hpLost, potionsSpent, win, dead, layers, monsterHp, block, monstersAlive,
                deathSaves, 0);
    }

    /**
     * B146 (user m11490): the same formula plus the gold term, written for gates. {@code goldDelta}
     * is the gold the line gained or spent against the fight's opening gold.
     */
    public static int scoreOf(int hpLost, int potionsSpent, boolean win, boolean dead,
                              int layers, int monsterHp, int block, int monstersAlive,
                              int deathSaves, int goldDelta) {
        // This overload takes a COUNT of potions (what gate S53 and the old callers speak), so it
        // converts at the reference's floor rate first. The search itself prices each potion by its
        // own tier through score(hpLost, potionHp, ...).
        int potionHp = potionsSpent * (spirepilot.search.StrategicDeficit.POTION_POINTS
                / spirepilot.search.StrategicDeficit.POINTS_PER_HP);
        return score(hpLost, potionHp, win, dead, layers, monsterHp, block, monstersAlive, deathSaves, goldDelta);
    }

    /**
     * m22600: post-combat healing is worth its HP in score points. The amount comes from the NODE
     * ({@link Choice#postHeal}), never from the live player: the live value is identical for every
     * winning route, so pricing it here used to cancel itself out and the search never played
     * "Self Repair" even with energy to spare.
     */
    private static int healPoints(int healHp) {
        return Math.max(0, healHp) * spirepilot.search.StrategicDeficit.POINTS_PER_HP;
    }

    /**
     * L1 (user m17363): score added for the reward screen a winning line earns. The old expression
     * charged the ESCAPE terminal with {@code EscapePolicy.forfeitPoints()} (the loot given up) --
     * that was never wired into any score until B129 and it is now retired: a kill is priced by what
     * it actually earns, and an escape simply earns nothing (the stolen gold is already gone from
     * player.gold, which {@code Solver.score} prices separately). One term, one place, no double count.
     */
    private static int lootPoints(PostCombatLoot.Loot loot) {
        return loot == null ? 0 : loot.points();
    }

    /**
     * B173 (user m21300): THE ruler. Before this, three places each had their own idea of what a
     * line costs: the in-rung best used the raw score (growth and loot paid for HP), the cross-rung
     * merge and the final answer used {@code hpLoss - postHeal + potionHp} (no growth, no loot), and
     * the panel printed the raw {@code hpLoss} with no deduction at all. So a line could become the
     * "best node" while the number under it went UP, and the merge one rung later could pick a
     * different line again. One number, used by all three.
     *
     * <p>Everything is floored at zero as a group: a line cannot bank one credit twice, and a line
     * that took no damage cannot show negative HP lost. Potions are added on top, 1:1.
     *
     * <p>B173 correction (user m21803): the reward screen is <b>not</b> part of this number. The user
     * spelled out the failure mode -- a fight that costs 6 HP and then hands out the equivalent of 6
     * HP of loot would read as "0 HP lost", i.e. as the perfect line, which is false: the 6 HP are
     * gone and the rewards are a normal, roughly constant part of every win. Rewards are still
     * priced, but only inside {@link #score} for the in-rung ranking (B164), which is a separate
     * question from "how much blood did this line cost me". So the ruler has no loot term at all;
     * it cannot be reintroduced by accident without changing this signature.
     */
    static int netHpLoss(int hpLoss, int growthHp, int postHeal, int potionHp) {
        // Display ruler: never show a negative "HP lost". The SIGNED value below is what ordering
        // uses; keeping them separate is what lets the panel stay readable without re-breaking B216.
        int net = Math.max(0, hpLoss) - Math.max(0, growthHp) - Math.max(0, postHeal);
        return Math.max(0, net) + Math.max(0, potionHp);
    }

    /** B216 (upstream 1.0.16): sentinel for "this path never computed the signed net". */
    static final int NO_NET = Integer.MIN_VALUE;

    /**
     * B216: the SIGNED net HP cost. Negative means the line gained more HP/growth than it lost.
     * This is the number route ordering must use: clamping it at 0 is exactly what made a line
     * that lost 5 HP look identical to one that lost none once growth covered it.
     */
    static int netHpValue(int hpLoss, int growthHp, int postHeal, int potionHp) {
        return hpLoss - growthHp - postHeal + potionHp;
    }

    /**
     * B216: the signed net of a finished result, falling back to the same formula for results built
     * by a gate or by an older path that never set {@link Result#netHpValue}.
     */
    static int netValueOf(Result result) {
        if (result.netHpValue != NO_NET) {
            return result.netHpValue;
        }
        return Solver.netHpValue(result.hpLoss, 0, result.postHeal, result.potionHpSpent);
    }

    /**
     * B173: the net cost of an already-finished result. Falls back to the old formula for results
     * built by a gate or by an older path that never set {@link Result#netHpLoss}.
     */
    static int netOf(Result result) {
        if (result.netHpLoss >= 0) {
            return result.netHpLoss;
        }
        return Solver.netHpLoss(result.hpLoss, 0, result.postHeal, result.potionHpSpent);
    }

    /** B173: gate hook -- the ruler itself is package-private. */
    public static int netHpLossForTest(int hpLoss, int growthHp, int postHeal, int potionHp) {
        return Solver.netHpLoss(hpLoss, growthHp, postHeal, potionHp);
    }

    /** B216 gate hook: the SIGNED ruler route ordering uses. */
    public static int netHpValueForTest(int hpLoss, int growthHp, int postHeal, int potionHp) {
        return Solver.netHpValue(hpLoss, growthHp, postHeal, potionHp);
    }

    /** B173: gate hook -- {@link #netOf} is package-private. */
    public static int netOfForTest(Result result) {
        return Solver.netOf(result);
    }

    /**
     * B173 correction (user m21803): a finished result we know lost a given number of HP, so a gate
     * can give it a rich reward screen and prove the ruler still reports every HP of the loss.
     */
    public static Result resultWithLossForTest(int hpLoss) {
        return new Result(new ArrayList<Step>(), false, Math.max(0, hpLoss), 0, 0, 0, 0L,
                "test", 0, 0, new ArrayList<String>(), false, 0, 0, 0, 0, 0, false);
    }

    /** B173: gate hook -- {@link #better} is package-private. */
    public static boolean betterForTest(Result result, Result result2) {
        return Solver.better(result, result2);
    }

    /** B195: gate hook -- {@link #letFlee} is package-private. */
    public static boolean letFleeForTest(Result result) {
        return Solver.letFlee(result);
    }

    /** B195: gate hook -- {@link #looterStanding} reads the installed world. */
    public static boolean looterStandingForTest() {
        return Solver.looterStanding();
    }

    /**
     * B199: gate hook -- the node score with the thief fact handed in. The search passes
     * {@link Choice#looter}; a gate needs to show that flag, not the live board, drives the penalty.
     */
    public static int scoreNodeForTest(int hpLoss, int potionHp, boolean win, boolean dead, int layer,
                                       int monsterHp, int block, int alive, int deathSaves,
                                       int goldDelta, boolean looterLeft) {
        return Solver.score(hpLoss, potionHp, win, dead, layer, monsterHp, block, alive,
                deathSaves, goldDelta, looterLeft);
    }

    /**
     * 2.0.11 gate hook: the HP a terminal adds for ending the turn where it stands. An end-turn
     * action already paid it; a winning line has no further turn; otherwise it is the incoming
     * intent damage through the current block.
     */
    public static int endTurnRiskForTest(int incoming, int block, boolean endTurn, boolean win) {
        Choice c = new Choice();
        c.incoming = incoming;
        c.block = block;
        c.win = win;
        Action a = endTurn ? Action.endTurn()
                : Action.card(0, 0, 0, "Strike_R", "Strike_R", "", "Strike_R", "");
        return Solver.endTurnRisk(a, c);
    }

    /**
     * 2.0.11 gate hook: the delivery-time mid-turn risk of a terminal. A boundary-ending path and a
     * win pay nothing; a card-path terminal pays {@code max(0, incoming - block)}.
     */
    public static int midTurnRiskForTest(int incoming, int block, boolean boundary, boolean win) {
        java.util.ArrayList<Action> path = new java.util.ArrayList<Action>();
        path.add(boundary ? Action.endTurn()
                : Action.card(0, 0, 0, "Strike_R", "Strike_R", "", "Strike_R", ""));
        Node n = new Node(null, path, 0, 0, 0, 0, win, false, 0, 0, "test");
        n.incoming = incoming;
        n.block = block;
        return Solver.midTurnRisk(n);
    }

    /** 2.0.11 gate hook: the handoff rule -- prefer a boundary line only on a real hit and a near tie. */
    public static boolean preferBoundaryForTest(int bestScore, int risk, int boundaryScore) {
        return Solver.shouldPreferBoundary(bestScore, risk, boundaryScore);
    }

    /** 2.0.11 gate hook: the last end-turn index in a path, or -1. */
    public static int lastTurnBoundaryForTest(java.util.List<Action> path) {
        return Solver.lastTurnBoundary(path);
    }

    /**
     * B199: gate hook -- apply one action in a fork of {@code root} and read the child exactly the
     * way a search node does ({@link #readChoice}). Returns "none" for no action, "left" when a
     * thief still stood in the CHILD, "clear" when none did. The live board is untouched: the
     * caller can still see its own thief while this says "clear", which is the bug this pins.
     */
    public static String choiceLooterForTest(World root, Action action) {
        if (action == null) {
            return "none";
        }
        Choice probe = new Choice();
        probe.child = root.fork();
        boolean installed = false;
        try {
            probe.child.install();
            installed = true;
            Legal.apply(action);
            try {
                Driver.drain(4000, 1500L);
            } catch (Throwable ignored) {
                // a sandbox that cannot settle still answers what its board says
            }
            probe.child.readBack();
            Solver.readChoice(probe);
            return probe.looter ? "left" : "clear";
        }
        catch (Throwable t) {
            return "error";
        }
        finally {
            if (installed) {
                try {
                    probe.child.uninstall();
                } catch (Throwable ignored) {
                    // the caller's world is still the live one; nothing to restore
                }
            }
        }
    }

    /**
     * B195: gate hook -- a winning result whose last step saw these monster HP, so a gate can pin
     * the "killed vs let it run" reading without a search.
     */
    public static Result resultLeavingForTest(boolean win, boolean verified, int hpLoss,
                                              boolean looterStanding, int[] lastMonsterHp) {
        ArrayList<Step> steps = new ArrayList<Step>();
        if (lastMonsterHp != null) {
            Step step = new Step(null, "test", 3, 60, 0, 3, lastMonsterHp,
                    new int[lastMonsterHp.length], new String[lastMonsterHp.length]);
            step.looterStanding = looterStanding;
            steps.add(step);
        }
        Result r = new Result(steps, win, Math.max(0, hpLoss), 0, 0, 0, 0L, "test", 0, 0,
                new ArrayList<String>(), false, 0, 0, 0, 0, 0, false);
        r.planVerified = verified;
        return r;
    }

    /** B195: gate hook -- a hand-built result with a plan, so the headline wording is pinned. */
    public static Result resultWithPlanForTest(boolean win, String reason, int steps,
                                               boolean deepest) {
        ArrayList<Step> plan = new ArrayList<Step>();
        for (int i = 0; i < Math.max(0, steps); ++i) {
            plan.add(new Step(null, "test", 1 + i, 60, 0, 3, new int[0], new int[0],
                    new String[0]));
        }
        Result r = new Result(plan, win, 5, 0, 0, 0, 0L, reason, 0, 0,
                new ArrayList<String>(), false, 0, 0, 0, 0, 0, deepest);
        r.planVerified = true;
        return r;
    }

    /**
     * S343: a hand-built line whose last step ends at {@code endHp}. A survival line's terminal HP
     * is where the search ran out (usually at death), which is exactly the number the 极简 tab must
     * not print as an expected outcome.
     */
    public static Result resultWithEndHpForTest(boolean win, String reason, int steps, int endHp) {
        ArrayList<Step> plan = new ArrayList<Step>();
        for (int i = 0; i < Math.max(0, steps); ++i) {
            // A real action, not null: installPlanForTest() builds the route strip from these steps.
            plan.add(new Step(Action.endTurn(), "test", 1 + i, endHp, 0, 3, new int[0], new int[0],
                    new String[0]));
        }
        Result r = new Result(plan, win, 5, 0, 0, 0, 0L, reason, 0, 0,
                new ArrayList<String>(), false, 0, 0, 0, 0, 0, false);
        r.planVerified = true;
        return r;
    }

    /**
     * S343: a hand-built line with one row per turn, each ending at {@code turnEndHp[t]}. Two steps
     * per turn (a card, then End Turn) so the turn boundary is real: the collapsed 极简 row must
     * report the CURRENT turn's loss, not the line's terminal HP.
     */
    public static Result resultWithTurnHpsForTest(boolean win, String reason, int[] turnEndHp,
                                                  int startHp) {
        ArrayList<Step> plan = new ArrayList<Step>();
        for (int t = 0; t < turnEndHp.length; ++t) {
            for (int k = 0; k < 2; ++k) {
                Action a = k == 1 ? Action.endTurn() : Action.card(0, -1, 0, "test");
                plan.add(new Step(a, "test", t + 1, turnEndHp[t], 0, 3, new int[0], new int[0],
                        new String[0]));
            }
        }
        Result r = new Result(plan, win, 5, 0, 0, 0, 0L, reason, 0, 0,
                new ArrayList<String>(), false, 0, 0, 0, 0, 0, false);
        r.startHp = startHp;
        r.planVerified = true;
        return r;
    }

    private static int monsterCount() {
        try {
            return AbstractDungeon.getMonsters() == null ? 0 : AbstractDungeon.getMonsters().monsters.size();
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static int aliveCount() {
        try {
            int n = 0;
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            for (int i = 0; i < arrayList.size(); ++i) {
                AbstractMonster abstractMonster = (AbstractMonster)arrayList.get(i);
                if (abstractMonster == null || abstractMonster.isDying || abstractMonster.isEscaping || abstractMonster.currentHealth <= 0) continue;
                ++n;
            }
            return n;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static int monsterHp() {
        try {
            int n = 0;
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            for (int i = 0; i < arrayList.size(); ++i) {
                AbstractMonster abstractMonster = (AbstractMonster)arrayList.get(i);
                if (abstractMonster == null || abstractMonster.isDying || abstractMonster.currentHealth <= 0) continue;
                n += abstractMonster.currentHealth;
            }
            return n;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static int block() {
        AbstractPlayer abstractPlayer = AbstractDungeon.player;
        return abstractPlayer == null ? 0 : abstractPlayer.currentBlock;
    }

    /**
     * B195/B199: is a fleeing gold thief (Looter, Act-2 Mugger) still on the board?
     *
     * <p>Read the same way {@link #monsterHp()} is: with this node's world installed, an escaped
     * thief stays in the monster list with positive HP while the room is already over. The check is
     * the class, not a label -- the panel's names are localized ("小偷") and a label is never parsed
     * back into a decision. Both classes carry SMOKE_BOMB/ESCAPE and EscapeAction with stolenGold
     * returned in die(); the rule is the thief family, not one room.
     */
    /** H1: false when a kill-vs-flee choice can change the post-combat loot. */
    private static boolean adaptiveNoRunawayLoot() {
        try {
            ArrayList ms = AbstractDungeon.getMonsters().monsters;
            for (int i = 0; i < ms.size(); i++) {
                Object m = ms.get(i);
                if (m instanceof com.megacrit.cardcrawl.monsters.exordium.Looter
                        || m instanceof com.megacrit.cardcrawl.monsters.city.Mugger) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean looterStanding() {
        try {
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            for (int i = 0; i < arrayList.size(); ++i) {
                Object m = arrayList.get(i);
                if (m instanceof com.megacrit.cardcrawl.monsters.exordium.Looter
                        || m instanceof com.megacrit.cardcrawl.monsters.city.Mugger) {
                    AbstractMonster am = (AbstractMonster)m;
                    if (!am.isDying && am.currentHealth > 0) {
                        return true;
                    }
                }
            }
        }
        catch (Throwable ignored) {
            // no monster group (menu, hand-built result) means no thief either
        }
        return false;
    }

    private static int[] monsterHps() {
        try {
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            int[] nArray = new int[arrayList.size()];
            for (int i = 0; i < arrayList.size(); ++i) {
                nArray[i] = arrayList.get(i) == null ? 0 : ((AbstractMonster)arrayList.get((int)i)).currentHealth;
            }
            return nArray;
        }
        catch (Throwable throwable) {
            return new int[0];
        }
    }

    private static int[] monsterMaxHps() {
        try {
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            int[] nArray = new int[arrayList.size()];
            for (int i = 0; i < arrayList.size(); ++i) {
                nArray[i] = arrayList.get(i) == null ? 0 : ((AbstractMonster)arrayList.get((int)i)).maxHealth;
            }
            return nArray;
        }
        catch (Throwable throwable) {
            return new int[0];
        }
    }

    private static String[] monsterNames() {
        try {
            ArrayList arrayList = AbstractDungeon.getMonsters().monsters;
            String[] stringArray = new String[arrayList.size()];
            // The same labels the plan rows use, ranks included: a step's target is matched against
            // this array (MechanicProbe.targetsAlive), so both sides must be written by one rule.
            java.util.List<AbstractMonster> whole = new java.util.ArrayList<AbstractMonster>();
            for (int i = 0; i < arrayList.size(); ++i) {
                if (arrayList.get(i) != null) {
                    whole.add((AbstractMonster)arrayList.get(i));
                }
            }
            for (int i = 0; i < arrayList.size(); ++i) {
                stringArray[i] = arrayList.get(i) == null
                        ? "?" : MonsterLabels.of((AbstractMonster)arrayList.get(i), whole);
            }
            return stringArray;
        }
        catch (Throwable throwable) {
            return new String[0];
        }
    }

    /**
     * B129 (user m05700): does the line that is actually being printed end by leaving the fight?
     *
     * <p>The session kept that fact in a single flag that only followed its best node; the printed
     * plan can come from a different stored line (the deepest one, a split), and then the panel
     * showed a plan ending in the smoke bomb while the result still said the fight was running.
     * The flag now rides on the action, and the fallback keeps the old answer for lines whose last
     * action was never expanded here.
     */
    private static boolean planEscaped(List<Step> steps, boolean fallback) {
        if (steps != null && !steps.isEmpty()) {
            Step last = steps.get(steps.size() - 1);
            if (last.action != null && last.action.escaped) {
                return EscapePolicy.mayRecommendEscape();
            }
        }
        return fallback;
    }

    private static boolean roomEscaped() {
        // B129 (m05700 #1): "smoked" is set the moment the potion is used, but the fight is only
        // really left once the escape animation has finished and the room called endBattle(). The
        // sandbox runs that frame in Driver.tickEscapeFrame(); a node taken before it must not count
        // as an escape, otherwise a truncated drain could bank the escape value without leaving.
        try {
            return AbstractDungeon.getCurrRoom() != null && AbstractDungeon.getCurrRoom().smoked
                    && Driver.combatOver();
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    private static int hp() {
        AbstractPlayer abstractPlayer = AbstractDungeon.player;
        return abstractPlayer == null ? 0 : abstractPlayer.currentHealth;
    }

    private static int playerMaxHealth() {
        AbstractPlayer p = AbstractDungeon.player;
        return p == null ? 0 : p.maxHealth;
    }

    private static int playerGold() {
        AbstractPlayer p = AbstractDungeon.player;
        return p == null ? 0 : p.gold;
    }

    /** Cards the master deck already has upgraded (Lesson Learned's unit, P2-36). */
    private static int upgradedCards() {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null || p.masterDeck == null || p.masterDeck.group == null) {
            return 0;
        }
        int n = 0;
        java.util.ArrayList<AbstractCard> g = p.masterDeck.group;
        for (int i = 0; i < g.size(); i++) {
            AbstractCard c = g.get(i);
            if (c != null && c.upgraded) {
                n++;
            }
        }
        return n;
    }

    /**
     * Sum of the permanent damage the deck's Ritual Dagger carries (its {@code misc}), P2-36.
     * RitualDaggerAction bumps {@code misc} on the master deck card when the dagger kills, so the
     * delta across a line is exactly the damage it gained.
     */
    private static int ritualDamage() {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null || p.masterDeck == null || p.masterDeck.group == null) {
            return 0;
        }
        int n = 0;
        java.util.ArrayList<AbstractCard> g = p.masterDeck.group;
        for (int i = 0; i < g.size(); i++) {
            AbstractCard c = g.get(i);
            if (c != null && "RitualDagger".equals(c.cardID)) {
                n += Math.max(0, c.misc);
            }
        }
        return n;
    }

    /** One pass over the master deck for both P2-36 units, so a node pays for it once. */
    private static void readDeckGrowth(Choice choice) {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null || p.masterDeck == null || p.masterDeck.group == null) {
            return;
        }
        int up = 0;
        int ritual = 0;
        java.util.ArrayList<AbstractCard> g = p.masterDeck.group;
        for (int i = 0; i < g.size(); i++) {
            AbstractCard c = g.get(i);
            if (c == null) {
                continue;
            }
            if (c.upgraded) {
                up++;
            }
            if ("RitualDagger".equals(c.cardID)) {
                ritual += Math.max(0, c.misc);
            }
        }
        choice.upgradedCards = up;
        choice.ritualDamage = ritual;
    }

    /**
     * P7 (user m00001): how many potions the search may actually drink from the root. Deliberately
     * stricter than {@link #potionsLeft()}: a Smoke Bomb sits in the belt but Legal never offers it
     * as a drink. P7c: this is no longer the tier ceiling by itself -- see {@link #potionSlots(World)}
     * and {@code PotionTieredSession.tierCount}: a tier above today's count still differs whenever
     * the fight can create a potion (Entropic Brew, Alchemize, mod potions), so the ceiling is the
     * belt capacity, and this count only decides whether the job tiers at all.
     */
    static int potionCountUsable(World world) {
        int n = 0;
        try {
            world.install();
            try {
                ArrayList bar = AbstractDungeon.player.potions;
                for (int i = 0; i < bar.size(); ++i) {
                    Object p = bar.get(i);
                    if (p == null || p instanceof PotionSlot) continue;
                    if (PotionBook.usable((com.megacrit.cardcrawl.potions.AbstractPotion)p)) ++n;
                }
            } finally {
                world.uninstall();
            }
        } catch (Throwable throwable) {
            return 0;
        }
        return n;
    }

    /**
     * P7c (user m00172): the belt capacity the GAME reports, not a constant. Vanilla is three slots,
     * but Potion Belt and mods raise {@code AbstractPlayer.potionSlots}, and that capacity -- not
     * today's potion count -- bounds how many potions a line may drink, because a fight can refill
     * the belt (Entropic Brew, Alchemize, mod potions). Falls back to the live belt size when the
     * field reports nothing, and 0 when the game cannot be inspected.
     */
    static int potionSlots(World world) {
        try {
            world.install();
            try {
                if (AbstractDungeon.player == null) return 0;
                int slots = AbstractDungeon.player.potionSlots;
                if (slots <= 0) {
                    ArrayList bar = AbstractDungeon.player.potions;
                    slots = bar == null ? 0 : bar.size();
                }
                return Math.max(0, slots);
            } finally {
                world.uninstall();
            }
        } catch (Throwable throwable) {
            return 0;
        }
    }

    /** P7: potion steps already taken along this line. */
    static int potionUses(List<Action> path) {
        int n = 0;
        for (int i = 0; i < path.size(); ++i) {
            Action a = path.get(i);
            if (a != null && "potion".equals(a.kind)) ++n;
        }
        return n;
    }

    /** P7: the same candidate list with every potion action removed (the tier's ceiling is reached). */
    static List<Action> withoutPotions(List<Action> acts) {
        ArrayList<Action> out = new ArrayList<Action>(acts.size());
        for (int i = 0; i < acts.size(); ++i) {
            Action a = acts.get(i);
            if (a == null || !"potion".equals(a.kind)) out.add(a);
        }
        return out;
    }

    private static int potionsLeft() {
        try {
            int n = 0;
            ArrayList arrayList = AbstractDungeon.player.potions;
            for (int i = 0; i < arrayList.size(); ++i) {
                if (arrayList.get(i) == null || arrayList.get(i) instanceof PotionSlot) continue;
                ++n;
            }
            return n;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    /**
     * The HP value of every potion still in the bar (PotionBook tiers). A route's potion cost is
     * this number at the root minus this number at the node, so a cheap potion and a Fairy in a
     * Bottle no longer cost the same.
     */
    private static int potionValueLeft() {
        try {
            int hp = 0;
            ArrayList bar = AbstractDungeon.player.potions;
            for (int i = 0; i < bar.size(); ++i) {
                Object p = bar.get(i);
                if (p == null || p instanceof PotionSlot) continue;
                hp += PotionBook.valueHp((com.megacrit.cardcrawl.potions.AbstractPotion)p);
            }
            return hp;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static boolean monstersDead() {
        // B128 (user m05245): a fight the player LEFT is over, but it is not a victory.
        // room.endBattle() clears the action queue and (through onVictory) heals -- that made
        // Driver.combatOver() true while getCurrRoom().smoked says the player ran away, and the
        // search booked the smoke bomb line as a WIN with rewards.
        // B219 (upstream 1.0.19): in an A20 act-3 double-boss room the first kill ends THIS segment
        // even though the same room is about to load the second boss.
        return (Driver.combatOver() && !Solver.roomEscaped()) || BossSplit.reached();
    }

    private static List<Action> candidates(World world) {
        world.install();
        try {
            // B219 (upstream 1.0.19): the first boss of an A20 act-3 pair is down; this segment has
            // no further decisions. The next 计算 starts on the second boss.
            if (BossSplit.reached()) {
                return new ArrayList<Action>();
            }
            // B125 (m03996 #2): a decided fight has no decisions; Legal.actions() answers empty
            // for it, and the search must treat that as TERMINAL instead of inventing a step.
            if (Driver.combatOver()) {
                return new ArrayList<Action>();
            }
            // B162 (user m16041): a screen that is already waiting is the decision. Answering it is a
            // step of the plan, so a search started while the player is looking at a picker produces
            // "答选牌（选：…）" first instead of a plan that starts one click too late.
            List<Action> waiting = Legal.selectionActions();
            if (!waiting.isEmpty()) {
                TurnPlan.classify(waiting);
                return waiting;
            }
            ActionGenerationResult generated = Legal.actionsResult();
            if (!generated.complete()) {
                String reason = generated.failure.isEmpty()
                        ? "unknown action-generation failure" : generated.failure;
                Log.warn("search stopped: incomplete legal action set; " + reason);
                throw new IllegalStateException("Incomplete legal action set: " + reason,
                        generated.cause);
            }
            List<Action> list = generated.actions;
            diagLegalCandidates += list.size();
            // 1.0.5 (B6): opt-in. Signatures are read while the sandbox is installed, so they are
            // consistent with the very list the actions were built from.
            List<Action> out = Solver.canonicalCandidates(list,
                    Limits.symmetricTargets() ? Solver.monsterSignatures() : null);
            diagAfterCanonical += out.size();
            // 1.0.8 (C2): the per-monster siblings of one card play are collapsed to the targets
            // that can change the turn, before anything forks them.
            out = TargetFocus.apply(out);
            diagAfterTargetFocus += out.size();
            for (int i = 0; i < out.size(); i++) {
                ++diagCandidatesByKind[kindIndex(out.get(i))];
            }
            // 1.0.6 (C1): this turn's bound only re-orders; the branch set is unchanged.
            // 1.7.2: the generator hands out an unmodifiable view and both steps above return it
            // untouched when they merge nothing, so the in-place sort in TurnPlan.order() used to
            // throw and the whole ordering was silently skipped. Give it a list it can sort.
            if (Limits.turnPlan() && !(out instanceof java.util.ArrayList)) {
                out = new java.util.ArrayList<Action>(out);
            }
            TurnPlan.annotate(out);
            String planNotice = TurnPlan.takeNotice();
            if (planNotice != null && Solver.planNoticeDue()) {
                Log.info(planNotice);
            }
            return out;
        }
        finally {
            world.uninstall();
        }
    }

    /**
     * Two hand cards the GAME cannot tell apart are one candidate, not two.
     *
     * <p>{@link spirepilot.mirror.CardPrint} is the engine's own notion of "the same card": id,
     * upgrade, cost/costForTurn, misc, the base numbers and every scalar field the card's own class
     * adds, with uuid and the drawing state deliberately left out -- its contract is "the game cannot
     * tell them apart either". A hand holding two Strikes therefore has ONE play decision, but the
     * candidate list used to carry one action per physical card, so every expansion of that hand paid
     * the engine twice for the same outcome (and the second one only died in the visited set).
     *
     * <p>Only CARD plays are merged, and only onto the SAME target index: two monsters are never
     * assumed interchangeable, because equal names and HP still do not imply equal powers or intent.
     * {@code energyOnUse} stays part of the key -- it is the input of the play, not a property of the
     * card (see {@link spirepilot.mirror.CardPrint}).
     */
    private static List<Action> canonicalCandidates(List<Action> in) {
        return canonicalCandidates(in, null);
    }

    /**
     * 1.0.5 (B6): {@code targets[i]} is a signature of monster slot i, or null when that slot must
     * not be merged (dead/escaped, unreadable, feature off). Two targets with the SAME signature are
     * interchangeable for candidate-merging purposes; different signatures never merge.
     */
    private static List<Action> canonicalCandidates(List<Action> in, String[] targets) {
        if (in == null || in.size() < 2) {
            return in;
        }
        java.util.LinkedHashMap<String, Action> uniq =
                new java.util.LinkedHashMap<String, Action>(in.size());
        for (int i = 0; i < in.size(); i++) {
            Action a = in.get(i);
            if (a == null) {
                continue;
            }
            String key = null;
            if (a.isCard() && a.cardPrint != null && !a.cardPrint.isEmpty()) {
                String target = "|t" + a.targetIndex;
                if (targets != null && a.targetIndex >= 0 && a.targetIndex < targets.length
                        && targets[a.targetIndex] != null) {
                    target = "|m" + targets[a.targetIndex];
                }
                key = a.cardPrint + target + "|e" + a.energyOnUse;
            }
            if (key == null) {
                uniq.put("\u0000" + i, a);
            } else if (!uniq.containsKey(key)) {
                uniq.put(key, a);
            }
        }
        if (uniq.size() == in.size()) {
            return in;
        }
        equivMerged += in.size() - uniq.size();
        return new ArrayList<Action>(uniq.values());
    }

    /**
     * 1.0.5 (B6): what a monster looks like to the model. Only fields the search itself reads are
     * included; anything else (move history, mod-private counters) could differ between two
     * monsters that look identical, which is why the merge stays opt-in.
     */
    private static String[] monsterSignatures() {
        try {
            if (AbstractDungeon.getMonsters() == null
                    || AbstractDungeon.getMonsters().monsters == null) {
                return null;
            }
            List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
            String[] out = new String[ms.size()];
            for (int i = 0; i < ms.size(); i++) {
                AbstractMonster m = ms.get(i);
                if (m == null || m.isDeadOrEscaped()) {
                    out[i] = null;
                    continue;
                }
                StringBuilder sb = new StringBuilder(56);
                sb.append(m.id).append('|').append(m.currentHealth).append('/').append(m.maxHealth)
                        .append('|').append(m.currentBlock).append('|').append(m.intent);
                if (m.powers != null) {
                    for (int p = 0; p < m.powers.size(); p++) {
                        com.megacrit.cardcrawl.powers.AbstractPower pow = m.powers.get(p);
                        if (pow == null) {
                            continue;
                        }
                        sb.append('|').append(pow.ID).append(':').append(pow.amount);
                    }
                }
                out[i] = sb.toString();
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    static final class Profile {
        long fork;
        long install;
        long apply;
        long readBack;
        long digest;
        long uninstall;
        int nodes;
        int nodeBudget;
        int transpositions;
        int skipped;

        Profile() {
        }

        String line() {
            long l = this.fork + this.install + this.apply + this.readBack + this.digest + this.uninstall;
            return "profile: nodes=" + this.nodes + "/" + this.nodeBudget + " keys=128bit transposed=" + this.transpositions + " skipped=" + this.skipped + " equivMerged=" + Solver.equivMerged + " fork=" + Profile.ms(this.fork) + "(clone=" + Profile.ms(World.tClone) + ",container=" + Profile.ms(World.tContainer) + ",color=" + Profile.ms(World.tColor) + ") cloneTop=" + World.cloneCostReport() + " install=" + Profile.ms(this.install) + " apply=" + Profile.ms(this.apply) + " readBack=" + Profile.ms(this.readBack) + " digest=" + Profile.ms(this.digest) + " uninstall=" + Profile.ms(this.uninstall) + " total=" + Profile.ms(l);
        }

        private static String ms(long l) {
            return l / 1000000L + "ms";
        }
    }

    /**
     * P1 (execution audit): the only handle the executor accepts. It cannot be built from a
     * forecast step -- the constructor is private and {@link Result#executableStep(int)} refuses
     * every index at or past {@link Result#executableSteps}. The forecast type below has no
     * conversion to this one, so "display tail" cannot become "decision" by forgetting a flag.
     */
    public static final class ExecutableStep {
        private final Step step;

        private ExecutableStep(Step step) {
            this.step = step;
        }

        public Step step() {
            return step;
        }

        public Action action() {
            return step == null ? null : step.action;
        }
    }

    /**
     * P1: the display-only continuation of a plan. Data, not actions -- there is no Action, no Step
     * and no ExecutableStep accessor here, so it cannot be submitted.
     */
    public static final class Forecast {
        public static final class Turn {
            public final int turn;
            public final int hpBefore;
            public final int hpAfter;
            public final String label;

            Turn(int turn, int hpBefore, int hpAfter, String label) {
                this.turn = turn;
                this.hpBefore = hpBefore;
                this.hpAfter = hpAfter;
                this.label = label == null ? "" : label;
            }
        }

        private final List<Turn> turns;

        private Forecast(List<Step> plan, int from) {
            java.util.ArrayList<Turn> list = new java.util.ArrayList<Turn>();
            if (plan != null) {
                for (int i = Math.max(0, from); i < plan.size(); i++) {
                    Step s = plan.get(i);
                    if (s == null) {
                        continue;
                    }
                    int before = i > 0 && plan.get(i - 1) != null ? plan.get(i - 1).hp : s.hp;
                    list.add(new Turn(s.turn, before, s.hp,
                            s.action == null ? "" : s.action.label));
                }
            }
            this.turns = list;
        }

        public int size() {
            return turns.size();
        }

        public Turn get(int i) {
            return i < 0 || i >= turns.size() ? null : turns.get(i);
        }
    }

    public static final class Result {
        public final List<Step> plan;
        /**
         * P1 (execution audit): the length of the EXECUTABLE prefix. Steps at or past this index
         * are the display forecast ({@code Action.padding}); the executor refuses them and the UI
         * draws a divider. Computed from the plan in the constructor, so a hand-built result and a
         * replay-built one agree.
         */
        public final int executableSteps;
        public final boolean win;
        public final int hpLoss;
        public final int potionsUsed;
        /** HP value of the potions this line drinks (PotionBook tiers), the route-ordering cost. */
        public final int potionHpSpent;
        public final int predictedTurns;
        public final int nodes;
        public final int expansions;
        public final long millis;
        public final String reason;
        public final int layersRun;
        public final int maxBranch;
        public final List<String> promptCards;
        public final boolean escaped;
        public final int maxLayers;
        public final int choiceBranches;
        public final int splitStates;
        public final int deepestActions;
        public final boolean deepestRoute;
        /** G3 (JUDGMENT.md): Lizard Tail / Fairy in a Bottle uses this route needed. */
        public final int deathSaves;
        /**
         * The reference's `IsCompleteVictory` (CombatSolver-main `src\Search\SolverInterimResultOrdering.cs:5-13`):
         * a victory only counts once it has a real action behind it. There the solver can hold a
         * "won" node whose actions are still projected, so publishing needs `actionCount > 0`
         * (plus all enemies dead, player alive, projected HP > 0 -- all implied by our engine's
         * `Driver.combatOver()`). We keep the same predicate as a separate flag instead of folding
         * it into {@link #win}: win is the engine's verdict, this says whether it is replayable.
         */
        public final boolean completeVictory;

        /**
         * P2-8: the win provably cannot be improved -- zero HP lost and no potion spent on the
         * winning line. The reference calls this `IsProvenZeroDamageRoute`
         * (CombatSolver-main `src\Search\CombatSearchCoordinator.cs:730-740`) and stops refining
         * when it holds, because no route can beat "lost nothing".
         */
        public boolean provenOptimal;

        /**
         * HP the player had when the plan was made (before its first action), -1 when unknown.
         *
         * <p>The panel's first turn row prints "HP a -> b". {@link Step#hp} is read AFTER a step, so
         * using the first step's own value as the start of the row showed the HP the turn had
         * already spent (an Offering or a Hemokinesis made the row start at the wrong number, user
         * m00002 item 3: the panel must not print numbers the sandbox did not produce).
         */
        public int startHp = -1;
        /** Live nodes still unexplored when the search stopped (0 = the frontier ran dry). */
        public int frontierLeft;

        /**
         * True when the search stopped on a LIMIT (time / node cap / layer cap / stop request) and
         * may therefore have real work left; false means the beam frontier ran dry, i.e. it
         * converged. Derived as {@code !frontierExhausted}: every loop exit other than a dry
         * frontier is a limit. The panel must not call the parked beam overflow "candidates still
         * to expand" after a converged search (user m19708).
         */
        public boolean cutShort;

        /** The live frontier ran out at this beam width. NOT a proof of exhaustiveness: beam
         *  truncation may have dropped lines earlier, so the UI must not call this "all routes". */
        public boolean frontierExhausted;
        /** B44: true when the returned line was walked to the end of the battle (win or death). */
        public boolean lineFinished;

        /**
         * B78 (user m21889): the printed plan was REPLAYED to the end without losing a step.
         *
         * <p>{@link #win} is the exploration tree's verdict and stays that (JUDGMENT.md R1). This
         * flag answers a different question: can the steps being shown actually be played in this
         * order? A line that fails to replay is not offered as 可赢 and the autopilot refuses it,
         * because printing the names from one tree next to the state of another is exactly how the
         * panel asked for a card that had already been exhausted.
         */
        public boolean planVerified = true;
        /** Index of the step that could not be replayed (-1 when the whole line replayed). */
        public int planFailedAt = -1;
        /** Label of that step, or "". */
        public String planFailedOn = "";
        /** How many steps the search's own line had (the printed plan may be a shorter prefix). */
        public int planRequested;

        /**
         * m22600: HP this winning line heals after the battle (PostCombatHealing, which reads the
         * relics and powers of the line's final board). Route ordering subtracts it from the HP lost.
         */
        public int postHeal;

        /**
         * B173 (user m21300): the HP this line costs on the shared ruler (growth, post-combat heal
         * and loot credited; potions added back). This is the number the panel prints and the one
         * {@link Solver#better} orders routes by. -1 when the line came from a path that never set
         * it (gates, the deepen path): {@link Solver#netOf} falls back to the old formula then.
         */
        public int netHpLoss = -1;

        /**
         * B216 (upstream 1.0.16): the SIGNED net HP cost this line incurs. {@link #netHpLoss} is the
         * display ruler (never negative); this one is what {@link Solver#better} orders by, so a
         * line that gains more HP/growth than it loses is actually better. {@link Solver#NO_NET}
         * until computed.
         */
        public int netHpValue = NO_NET;

        /**
         * L1 (user m17363): the post-combat reward this winning line earns (gold, cards, relic,
         * potions read from the engine's own settlement). The panel prints it as "战后 +X 金 +Y 卡"
         * so the reason the line killed the Looter is visible instead of being a hidden score term.
         */
        public PostCombatLoot.Loot loot;

        /** Layers explored after a winning line was already in hand (A0: >0 means it kept going). */
        public int layersAfterFirstWin;

        /**
         * A3 (docs/SEARCH-OPTIONS.md §7.2): how many candidates were parked because the beam could
         * not keep them, and how many of those the leftover budget managed to re-run. A non-zero
         * `deferred` with `promoted == 0` means "there was more to look at and no budget for it" --
         * the panel is allowed to say that, and only that.
         */
        public int deferred;
        public int promoted;
        /** B72: how many of those promotions came from an earlier layer than the one that dried up. */
        public int promotedEarlier;
        /**
         * B103: why none of {@link #deferred} was replayed, in words the panel can print.
         *
         * <p>Null when something was replayed (or nothing was parked). "deferred &gt; 0 and
         * promoted == 0" alone is not an explanation: the parked pass can be refused for the
         * budget, for its own shared ceiling, for the layer cap, or because the rebuild did not
         * reproduce the parked state -- and those call for different things from the player.
         */
        public String deferredWhy;

        /**
         * P2-11b: the same two numbers for the WHOLE job, not just the pass that produced this
         * line. The panel counts every pass (a portfolio runs four, the quick path up to two), so
         * the headline must not say "only 256 branches" while the panel says 20602 -- that reads
         * like two different searches. `nodes`/`expansions` stay per pass because they describe
         * how thoroughly THIS answer was explored; these totals describe the effort behind it.
         */
        public int totalNodes;
        public int totalExpansions;
        /**
         * B179 (user m23836): the work of the PASS that produced this answer, next to the job-wide
         * totals above. A widening ladder spends its rungs in one session; the panel counts every
         * rung, so the headline has to name both or it reads like two different searches.
         *
         * <p>{@code nodes}/{@code expansions} already mean "this pass"; these are the same numbers
         * kept under a name that cannot be confused with the totals.
         */
        public int passNodes;
        public int passExpansions;
        /** How many search passes (portfolio members / widening rungs) contributed; >= 1. */
        public int passes = 1;

        Result(List<Step> list, boolean bl, int n, int n3, int n4, int n5, long l, String string, int n6, int n7, List<String> list2, boolean bl2, int n8, int n9, int n10, int n11, int saves, boolean bl3) {
            this.plan = list;
            this.executableSteps = Solver.executablePrefix(list);
            this.win = bl;
            this.hpLoss = n;
            // B53: both call sites used to pass a literal 0 here, so every result claimed "no potion
            // drunk" -- the panel never showed one, and compareRoutes ranked a potion line exactly
            // like a potion-free one. The plan is the truth: count its potion steps and price them.
            int used = 0;
            int potionHp = 0;
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    Step step = list.get(i);
                    if (step == null || step.action == null || !"potion".equals(step.action.kind)) continue;
                    ++used;
                    // The id travels in the action's id field since m16202-4 (the label is only
                    // the readable name). Old plans that still carry "name[ID]" fall back to the
                    // label parse.
                    int hp = PotionBook.valueForId(step.action.cardId);
                    if ((step.action.cardId == null || step.action.cardId.isEmpty())
                            && step.action.label != null && step.action.label.indexOf('[') >= 0) {
                        hp = PotionBook.valueForLabel(step.action.label);
                    }
                    potionHp += hp;
                }
            }
            this.potionsUsed = used;
            this.potionHpSpent = potionHp;
            this.predictedTurns = n3;
            this.nodes = n4;
            this.expansions = n5;
            this.millis = l;
            this.reason = string;
            this.layersRun = n6;
            this.maxBranch = n7;
            this.promptCards = list2;
            this.escaped = bl2;
            this.maxLayers = n8;
            this.choiceBranches = n9;
            this.splitStates = n10;
            this.deepestActions = n11;
            this.deathSaves = saves;
            this.deepestRoute = bl3;
            this.completeVictory = bl && list != null && !list.isEmpty();
            this.totalNodes = n4;
            this.totalExpansions = n5;
            this.passNodes = n4;
            this.passExpansions = n5;
        }

        /**
         * P1: the executor's only step accessor. Returns null at or past the executable prefix, so
         * a forecast step is unreachable from the execution path.
         */
        public ExecutableStep executableStep(int at) {
            if (at < 0 || at >= this.executableSteps || this.plan == null
                    || at >= this.plan.size()) {
                return null;
            }
            Step s = this.plan.get(at);
            return s == null ? null : new ExecutableStep(s);
        }

        /** P1: the display-only continuation of this plan. */
        public Forecast forecast() {
            return new Forecast(this.plan, this.executableSteps);
        }

        public String summary() {
            return (this.win ? "win" : (this.escaped ? "escape" : "no-win")) + " splits=" + this.splitStates + " deepest=" + this.deepestActions + " hpLoss=" + this.hpLoss + " potions=" + this.potionsUsed + " potionHp=" + this.potionHpSpent + " saves=" + this.deathSaves + " complete=" + this.completeVictory + " turns=" + this.predictedTurns + " nodes=" + this.nodes + " totalNodes=" + this.totalNodes
                    + " expansions=" + this.expansions + " totalExpansions=" + this.totalExpansions
                    + " passes=" + this.passes
                    + " " + this.millis + "ms reason=" + this.reason + " layers=" + this.layersRun + " maxBranch=" + this.maxBranch + " deferred=" + this.deferred + " promoted=" + this.promoted;
        }

        public String planText() {
            StringBuilder stringBuilder = new StringBuilder();
            for (int i = 0; i < this.plan.size(); ++i) {
                if (i > 0) {
                    stringBuilder.append(" | ");
                }
                stringBuilder.append(this.plan.get((int)i).action.label);
            }
            return stringBuilder.toString();
        }

        /**
         * B125 (m03996 #7): the sandbox's own account of every plan step -- the turn the step ran in,
         * the HP/energy/block it left behind and the monsters' HP. The panel only prints the labels, so
         * when live play and the prediction disagree this line says WHICH beat drifted instead of
         * leaving the report to guess. `!stuck` marks an end turn that closed a turn no later step ever
         * left (the shape that put four end turns in one turn row).
         */
        public String planTrace() {
            // B126 (user m04653): t=<before>-><after>, so a step the fight ends by itself reads
            // "t=2->4 skip=1" instead of hiding the jump. B125 marked every end turn that followed
            // another end turn as !stuck because it compared the step's START turn with the previous
            // step's; only an end turn whose own after == before did not move the fight is stuck.
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < this.plan.size(); ++i) {
                Step st = this.plan.get(i);
                if (st == null || st.action == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(i + 1).append(":t=").append(st.turnBefore).append("->").append(st.turnAfter)
                        .append(" hp=").append(st.hp)
                        .append(" b=").append(st.block)
                        .append(" e=").append(st.energy)
                        .append(" mhp=").append(totalHp(st.monsterHp));
                int skipped = st.turnAfter - st.turnBefore - (st.action.isEndTurn() ? 1 : 0);
                if (skipped > 0) {
                    sb.append(" skip=").append(skipped);
                }
                // B192 (user 2026-11-18): the LAST step of a finished line does not advance the
                // turn when the fight ends inside it (the last enemy fled or died there). That is
                // the battle's ending, not a stall -- the reported Looter plan read as "stuck"
                // even though the end turn was exactly how the fight was supposed to close.
                boolean battleEnded = i == this.plan.size() - 1 && this.lineFinished;
                if (st.action.isEndTurn() && st.turnAfter == st.turnBefore && !battleEnded) {
                    sb.append("!stuck");
                }
                java.util.List<String> auto = st.action.autoPlays;
                if (auto != null && !auto.isEmpty()) {
                    sb.append(" auto=").append(auto);
                }
            }
            return sb.toString();
        }

        private static int totalHp(int[] hp) {
            if (hp == null) {
                return -1;
            }
            int sum = 0;
            for (int i = 0; i < hp.length; ++i) {
                sum += Math.max(0, hp[i]);
            }
            return sum;
        }
    }

    private static final class Choice {
        World child;
        String digest;
        /** Two-phase: the parent's digest at scoring time (diagnostic for materialization misses). */
        String parentDigest;
        int hp;
        int potions;
        /** Sum of PotionBook.valueHp over the bar: what the potions still held are worth. */
        int potionHp;
        int mhp;
        /** P2-35: the player's own max HP and gold inside this node (growth is measured on them). */
        int maxHealth;
        int gold;
        /** P2-36: master deck cards already upgraded (Lesson Learned) ... */
        int upgradedCards;
        /** P2-36: sum of the deck's permanent damage (Ritual Dagger's misc), in points. */
        int ritualDamage;
        /**
         * m22600: HP this board would heal at victory (PostCombatHealing.bound() read inside this
         * node's own world). It is per node on purpose: the live player's heal is a constant for
         * every winner, so reading it at scoring time gave the search no reason to play the card.
         */
        int postHeal;
        /**
         * L1 (user m17363): what this board's post-combat reward screen is worth, read in this
         * node's own world by {@link PostCombatLoot} (only on a win, and only while 局外 is counted).
         */
        PostCombatLoot.Loot loot;
        int block;
        int energy;
        int powers;
        int alive;
        /**
         * 2.0.11 (player report 2026-12-13): the damage the standing intents would deal if this
         * turn ended now, read inside the node's world like {@link #block}. Used to price a
         * half-turn terminal (see {@link Solver#endTurnRisk}). Multi-hit aware.
         */
        int incoming;
        /**
         * B199: a fleeing thief (Looter/Mugger) still stands in THIS node. Read inside the node's
         * world like {@link #mhp} -- the B195 kill preference needs the child's fact, and the live
         * board the search runs against always still has the thief on it.
         */
        boolean looter;
        boolean win;
        boolean dead;
        boolean escaped;
        int monsters;
        int fairies;
        boolean lizardTail;
        String choice = "";
        /** Same answer as {@link #choice}, written for the panel ("防御+"). */
        String choiceDisplay = "";
        /** B79: uuids of the cards in {@link #choice}, so a replay copies the pick, not re-derives it. */
        String choiceUuids = "";
        /**
         * B98 (user m02347): the state each named card carried inside this node. uuids are fork local
         * (the live game never saw them), so the print is the copy of the pick that survives a replay
         * into another engine.
         */
        String choicePrints = "";
        /** B140 (user m09491): the KIND of screen each answer was given on, '|' joined. */
        String screenKinds = "";
        /**
         * B135 (user m07728): the cards the fight played by itself while THIS branch's answer
         * resolved. Per branch, because the answer decides which card gets auto-played.
         */
        java.util.List<String> autoPlays = new java.util.ArrayList<String>();
        /**
         * B176 (user m22904): true when {@link #digest} was sampled on a finished board, so its
         * action-manager fields (ph/q/use/end) may be dropped when it is used as a visited key.
         */
        boolean settled = true;
        /** B176: the canonical visited key for this board; see {@link Solver#positionKey}. */
        String positionKey = null;
        /**
         * B178 (user m23534): why the board was NOT settled at sampling time, captured here and not
         * later -- reading {@code Driver.settleBlock()} when the log line is written reports the state
         * after the drain, which is always "" and made the diagnostic useless.
         */
        String settleWhy = "";

        private Choice() {
        }
    }

    private static final class Node {
        /** 1.0.5 (B5): not final -- released once every action of this node was expanded. */
        World world;
        /**
         * 2.0 two-phase: set while {@link #world} is still null, so the layer-end keep step can
         * rebuild exactly this child from its parent. Cleared once materialized.
         */
        World materializeParent;
        Action materializeAction;
        String materializeParentDigest;
        final List<Action> path;
        final int score;
        final int rank;
        final int hpLoss;
        final int turn;
        final boolean win;
        final boolean dead;
        final int monsters;
        final int deathSaves;
        /**
         * B215 (upstream 1.0.15): this line's birth noise, drawn once from {@link #digest}. Added to
         * {@link #rank} by every ordering so a tie between lines whose value has not landed yet is
         * broken by something other than the digest string.
         */
        final int noise;
        /**
         * H1 (ROADMAP-1.8): the inputs the adaptive score ceiling needs. {@code layer} is the
         * search layer the node was created at (-1 when a caller built the node by hand and the
         * ceiling must not be trusted); {@code potionHp} is the HP value of potions spent on this
         * path and {@code goldDelta} the gold change, so the ceiling uses the node's own numbers
         * instead of the live board's.
         */
        int layer = -1;
        int potionHp;
        int goldDelta;
        final String digest;
        /** B176: the canonical visited key (see {@link Solver#positionKey}); null means raw digest. */
        String positionKey;
        /**
         * 1.0.6 (C1): the class of the action that produced this node ("attack"/"skill"/...) so the
         * beam cut can keep one line of every kind instead of filling up with one card type.
         */
        String actKind;
        /**
         * H2 (ROADMAP-1.8): the board facts and the outcome tag the alternative beam retention
         * groups by ("kill / block / kept energy / damage"), instead of the card's action class.
         */
        int block;
        int energy;
        int alive;
        int monsterHp;
        /**
         * 2.0.11: the damage the standing intents would deal if this turn ended now. A terminal
         * score adds {@code max(0, incoming - block)} when the path has not ended the turn, so a
         * half-turn line cannot look cheaper than the hit it is about to take.
         */
        int incoming;
        String outcome;
        /** m22600: post-combat heal this node's board would get; see {@link Choice#postHeal}. */
        int postHeal;
        /** L1: the reward screen this node's win would earn; see {@link Choice#loot}. */
        PostCombatLoot.Loot loot;
        /**
         * B173 (user m21300): what this line costs on the ONE ruler the panel, the in-rung best and
         * the cross-rung merge all use -- growth credit, the post-combat heal and the win's loot are
         * subtracted, the potions it drinks are added back. -1 until {@code expandAndRecord} fills it.
         */
        int netHpLoss = -1;
        /** B216 (upstream 1.0.16): signed net HP; see {@link Result#netHpValue}. */
        int netHpValue = NO_NET;
        /**
         * 1.0.8 (C3): the turn this node stands on, measured by the sandbox ({@link Action#turnAfter})
         * rather than read from the live game after the walk. -1 means "not measured".
         */
        int turnAt = -1;

        Node(World world, List<Action> list, int n, int n2, int n3, int n4, boolean bl, boolean bl2, int n5, int n6, String string) {
            this.world = world;
            this.path = list;
            this.score = n;
            this.rank = n2;
            this.hpLoss = n3;
            this.turn = n4;
            this.win = bl;
            this.dead = bl2;
            this.monsters = n5;
            this.deathSaves = n6;
            this.digest = string;
            this.noise = Solver.lineNoise(string);
        }
    }

    /**
     * A3: a candidate the beam could not keep. Only the replayable path and its ranking are stored --
     * keeping the World would cost as much as the node itself and defeat the point of the beam.
     */
    private static final class Deferred {
        final List<Action> path;
        final int score;
        final int rank;
        /** B215: the line's birth noise, same value its Node drew from the same digest. */
        final int noise;
        final int hpLoss;
        final int layer;
        final int deathSaves;
        final String digest;
        /** B176: the canonical visited key recorded with the parked node; null means raw digest. */
        final String positionKey;
        /** 1.0.6 (C1): same tag as {@link Node#actKind}, so a promoted line keeps its class. */
        final String actKind;
        /** H2: the promoted line keeps its outcome tag too. */
        final String outcome;

        Deferred(List<Action> path, int score, int rank, int hpLoss, int layer, int deathSaves, String digest, String positionKey) {
            this(path, score, rank, hpLoss, layer, deathSaves, digest, positionKey, null, null);
        }

        Deferred(List<Action> path, int score, int rank, int hpLoss, int layer, int deathSaves, String digest, String positionKey, String actKind) {
            this(path, score, rank, hpLoss, layer, deathSaves, digest, positionKey, actKind, null);
        }

        Deferred(List<Action> path, int score, int rank, int hpLoss, int layer, int deathSaves, String digest, String positionKey, String actKind, String outcome) {
            this.path = path;
            this.score = score;
            this.rank = rank;
            this.noise = Solver.lineNoise(digest);
            this.hpLoss = hpLoss;
            this.layer = layer;
            this.deathSaves = deathSaves;
            this.digest = digest;
            this.positionKey = positionKey;
            this.actKind = actKind;
            this.outcome = outcome;
        }
    }

    /** Park a beam overflow candidate, keeping the list bounded without dropping the best ones. */
    private static void defer(List<Deferred> deferred, Node node, int layer) {
        Solver.defer(deferred, node, layer, 0);
    }

    /** P7: same, with a per-tier ceiling so a wider beam can park more than the global 2000. */
    private static void defer(List<Deferred> deferred, Node node, int layer, int cap) {
        if (node == null || node.path == null || node.digest == null) {
            return;
        }
        int limit = cap > 0 ? Math.max(Limits.deferred(), cap) : Limits.deferred();
        if (deferred.size() < limit) {
            deferred.add(new Deferred(node.path, node.score, node.rank, node.hpLoss, layer, node.deathSaves, node.digest, node.positionKey, node.actKind, node.outcome));
            return;
        }
        int worst = 0;
        for (int i = 1; i < deferred.size(); i++) {
            Deferred d = deferred.get(i);
            Deferred w = deferred.get(worst);
            if (d.rank < w.rank || (d.rank == w.rank && d.score < w.score)) {
                worst = i;
            }
        }
        Deferred w = deferred.get(worst);
        if (node.rank < w.rank || (node.rank == w.rank && node.score <= w.score)) {
            return;
        }
        deferred.set(worst, new Deferred(node.path, node.score, node.rank, node.hpLoss, layer, node.deathSaves, node.digest, node.positionKey, node.actKind, node.outcome));
    }

    private static void sortDeferred(List<Deferred> deferred) {
        // B215 (upstream 1.0.15): order the parking lot so the replay quota is spread over openings.
        // Plain rank order spends every slot on the lines that were already best on the layer they
        // were parked at; a delayed-value line cut at layer 2 never gets its turn.
        Collections.sort(deferred, new Comparator<Deferred>() {
            @Override
            public int compare(Deferred a, Deferred b) {
                int rankA = a.rank + a.noise;
                int rankB = b.rank + b.noise;
                if (rankA != rankB) {
                    return rankB - rankA;
                }
                if (a.score != b.score) {
                    return b.score - a.score;
                }
                return a.digest.compareTo(b.digest);
            }
        });
        if (!Limits.deferredRotation() || deferred.size() < 2) {
            return;
        }
        java.util.LinkedHashMap<String, java.util.List<Deferred>> buckets =
                new java.util.LinkedHashMap<String, java.util.List<Deferred>>();
        for (int i = 0; i < deferred.size(); ++i) {
            Deferred d = deferred.get(i);
            String key = Solver.deferredBucket(d);
            java.util.List<Deferred> bucket = buckets.get(key);
            if (bucket == null) {
                bucket = new java.util.ArrayList<Deferred>();
                buckets.put(key, bucket);
            }
            bucket.add(d);
        }
        if (buckets.size() < 2) {
            return;
        }
        java.util.ArrayList<Deferred> ordered = new java.util.ArrayList<Deferred>(deferred.size());
        for (int round = 0; ; ++round) {
            boolean any = false;
            for (java.util.Iterator<java.util.List<Deferred>> it = buckets.values().iterator();
                 it.hasNext(); ) {
                java.util.List<Deferred> bucket = it.next();
                if (round < bucket.size()) {
                    ordered.add(bucket.get(round));
                    any = true;
                }
            }
            if (!any) {
                break;
            }
        }
        deferred.clear();
        deferred.addAll(ordered);
    }

    /**
     * 1.0.6 (C1): cut one sorted layer down to the beam.
     *
     * <p>The score sort answers "which line looks best", but a layer of one card type produces
     * nodes that all LOOK the same: six attack lines with no defensive one, so the branch that
     * survives the turn is the branch the cut threw away. The first pass keeps the best node of
     * every action class (attack / skill / power / potion / end) inside a window of twice the beam,
     * the second fills the rest by score. When the switch is off this is the old prefix cut.
     */
    /**
     * H2 (ROADMAP-1.8): what this step did to the board, as a short tag:
     * {@code k} a monster died, {@code b} block went up, {@code e} energy remains, {@code d} a
     * monster lost HP. The beam-retention pass keeps one representative per tag when the H2 switch
     * is on, instead of one per card action class.
     */
    static String outcomeTag(Node parent, Node child) {
        if (parent == null || child == null) {
            return "other";
        }
        StringBuilder b = new StringBuilder();
        if (child.alive < parent.alive
                || (parent.monsterHp > 0 && child.monsterHp == 0)) {
            b.append('k');
        }
        if (child.block > parent.block) {
            b.append('b');
        }
        if (child.energy > 0) {
            b.append('e');
        }
        if (child.monsterHp < parent.monsterHp) {
            b.append('d');
        }
        return b.length() == 0 ? "other" : b.toString();
    }

    /**
     * The layer sort order (rank+noise, score, digest), usable as a total order from anywhere.
     * Negative means {@code a} sorts before {@code b} (is kept first).
     */
    static int layerOrder(Node a, Node b) {
        int rankA = a.rank + a.noise;
        int rankB = b.rank + b.noise;
        if (rankA != rankB) {
            return rankB - rankA;
        }
        if (a.score != b.score) {
            return b.score - a.score;
        }
        return a.digest.compareTo(b.digest);
    }

    /** PriorityQueue view: head is the WORST node of the current top set. */
    static final java.util.Comparator<Node> LAYER_ORDER_WORST_FIRST =
            new java.util.Comparator<Node>() {
                @Override
                public int compare(Node a, Node b) {
                    return Solver.layerOrder(b, a);
                }
            };

    static ArrayList<Node> trimBeam(List<Node> sorted, int beam, int offset) {
        ArrayList<Node> out = new ArrayList<Node>();
        if (sorted == null || beam <= 0 || offset >= sorted.size()) {
            return out;
        }
        int end = sorted.size();
        if (!Limits.diversity()) {
            for (int i = offset; i < end && out.size() < beam; ++i) {
                out.add(sorted.get(i));
            }
            return out;
        }
        int width = Limits.adaptiveBeam() ? Solver.adaptiveBeamWidth(sorted, beam, offset) : beam;
        int window = Math.min(end, offset + Math.max(width, 24) * 2);
        java.util.Set<String> kinds = new java.util.HashSet<String>();
        java.util.Set<Node> taken = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<Node, Boolean>());
        for (int i = offset; i < window && out.size() < width; ++i) {
            Node node = sorted.get(i);
            String k;
            if (Limits.diversityOutcome() && node.outcome != null && !node.outcome.isEmpty()) {
                k = node.outcome;
            } else {
                k = node.actKind == null || node.actKind.isEmpty() ? "other" : node.actKind;
            }
            if (kinds.add(k)) {
                out.add(node);
                taken.add(node);
            }
        }
        for (int i = offset; i < end && out.size() < width; ++i) {
            Node node = sorted.get(i);
            if (taken.add(node)) {
                out.add(node);
            }
        }
        return out;
    }

    /**
     * H3 (ROADMAP-1.8): the beam width for this layer. Candidates are sorted best-first; a close
     * score at the beam edge means many near-ties (widen, so the retention pass has more groups to
     * fill), a wide gap means one line clearly leads (narrow, and spend the nodes deeper).
     *
     * <p>Bounded to [6, 2 x beam]: a widening rung still widens the session, this only shifts the
     * per-layer cut. Pure arithmetic so the gate can pin both branches without a fight.
     */
    static int adaptiveBeamWidth(java.util.List<Node> sorted, int beam, int offset) {
        if (sorted == null || beam <= 0 || offset >= sorted.size()) {
            return beam;
        }
        int candidates = sorted.size() - offset;
        if (candidates <= beam) {
            return beam;
        }
        int edge = Math.min(sorted.size() - 1, offset + beam - 1);
        int gap = sorted.get(offset).score - sorted.get(edge).score;
        int width = beam;
        if (candidates >= beam * 2 && gap < 2000) {
            width = Math.min(beam * 2, beam + 16);
        } else if (gap > 20000 && beam > 8) {
            width = Math.max(6, beam / 2);
        }
        return width;
    }

    private static int promotionDepth() {
        Integer d = PROMOTION_DEPTH.get();
        return d == null ? 0 : d;
    }

    private static int extendDepth() {
        Integer d = EXTEND_DEPTH.get();
        return d == null ? 0 : d;
    }

    /**
     * Rebuilds the world at the end of a deferred path by replaying it from the root. This is the
     * cost A3 pays for not having kept the World: depth x (fork + apply).
     */
    /**
     * B107: the steps whose rebuild is impossible for a reason that belongs to the PLAN, not to the
     * parked line -- the recorded action carries no answer for a screen the engine always opens
     * there ({@code not-offered} with an empty {@code choice}).
     *
     * <p>Replaying is deterministic, so such a step fails identically for every line that reaches it.
     * Until B107 each of the ~1300 parked lines rediscovered that at ~3 ms apiece, inside a single
     * promote pass: 4 seconds of one frame, 6660 log lines, and nothing learnt. The fix is not to give
     * the pass a time budget (that hides it); it is to record the impossibility once and skip the
     * lines that would hit it.
     *
     * <p>Deliberately NOT poisoned: a state-level failure (the screen offers different cards, a
     * fingerprint mismatch). Those can succeed for a sibling line whose state differs, so treating
     * them as plan defects would silently throw away good lines.
     */
    private static final java.util.Set<String> rebuildPoison = new java.util.HashSet<String>();
    /** Same keys in insertion order, so {@link #poisonedStepOf} never allocates while scanning. */
    private static final java.util.List<String> rebuildPoisonList = new java.util.ArrayList<String>();
    private static volatile int promotedSkippedPoisoned;

    /** Records that {@code step} (that action) cannot be replayed in this search. Idempotent. */
    private static void poisonStep(int step, Action action) {
        String key = step + "|" + (action == null ? "?" : action.label);
        if (rebuildPoison.add(key)) {
            rebuildPoisonList.add(key);
            Log.warn("A3 promote: step " + step + " '" + (action == null ? "?" : action.label)
                    + "' cannot be replayed in this search (the plan carries no answer for it);"
                    + " every parked line that reaches it is skipped from now on, no retry");
        }
    }

    /** The poisoned step this path would reach (its key), or null. */
    private static String poisonedStepOf(java.util.List<Action> path) {
        if (rebuildPoisonList.isEmpty() || path == null) {
            return null;
        }
        for (int i = 0; i < rebuildPoisonList.size(); i++) {
            String key = rebuildPoisonList.get(i);
            int bar = key.indexOf('|');
            int step;
            try {
                step = Integer.parseInt(key.substring(0, bar));
            } catch (Throwable t) {
                continue;
            }
            if (step < path.size() && key.substring(bar + 1).equals(path.get(step).label)) {
                return key;
            }
        }
        return null;
    }

    /** B107 gate hook: which poisoned step (if any) this line would hit. */
    public static String poisonedStepForTest(java.util.List<Action> path) {
        return poisonedStepOf(path);
    }

    /** B107 gate hook: poison one step, as a failed rebuild would. */
    public static String poisonStepForTest(int step, Action action) {
        poisonStep(step, action);
        return step + "|" + action.label;
    }

    /** B107 gate hook: how many distinct steps this search knows it cannot replay. */
    public static int poisonedCountForTest() {
        return rebuildPoisonList.size();
    }

    /** How many parked lines were skipped because of a poisoned step (report/gate). */
    public static int poisonedSkippedForTest() {
        return promotedSkippedPoisoned;
    }

    private static World materialize(World root, Deferred entry) {
        World cur = root;
        int step = 0;
        String rebuilt = null;
        try {
            for (int i = 0; i < entry.path.size(); i++) {
                step = i;
                Action action = entry.path.get(i);
                World next = cur.fork();
                ++diagReplayForks;
                boolean installed = false;
                try {
                    next.install();
                    installed = true;
                    Legal.applyOrRefuse(action);
                    // B78 (user m21889): a planned answer the screen does not offer means this
                    // line cannot be reproduced. The old fallback guessed with
                    // resolveSelectionHeuristically(), which answered with a different card and
                    // shifted every later hand position -- the printed plan and the verified plan
                    // were then two different games.
                    Solver.answerForReplay(action);
                    next.trimPresentation();
                    next.readBack();
                    // B101 (user m2901): a walk that only throws no exception proves nothing. Read
                    // the state here, while this fork is still installed, and compare it with what
                    // the search parked. Only a silent mismatch explains "the line replays, but the
                    // hand at the marked step is a different hand": every step accepted, and the
                    // world still ended up somewhere else.
                    rebuilt = Digest.stable(Digest.ofCurrent());
                } finally {
                    if (installed) {
                        next.uninstall();
                    }
                }
                cur = next;
            }
            if (rebuilt != null) {
                String parked = Digest.stable(entry.digest);
                if (!rebuilt.equals(parked)) {
                    ++promotionMismatch;
                    Log.warn("A3 promote: the rebuilt state is not the parked one (" + entry.path.size()
                            + " actions, " + firstDifference(parked, rebuilt) + ")");
                    return null;
                }
            }
            cur.setDigest(entry.digest);
            return cur;
        } catch (Throwable t) {
            World.forceRestore();
            String reason = String.valueOf(t);
            Action failing = step < entry.path.size() ? entry.path.get(step) : null;
            // B107: only a plan-level defect poisons the step. "not-offered" with an empty recorded
            // answer means the action itself has no answer to give, so the same step fails for every
            // line. A state-level refusal (different cards on the screen, a fingerprint mismatch) can
            // succeed for a sibling line and must not be written off.
            if (failing != null && reason.indexOf("not-offered") >= 0
                    && (failing.choice == null || failing.choice.isEmpty())) {
                poisonStep(step, failing);
            }
            Log.warn("A3 promote: cannot rebuild a deferred path (" + entry.path.size() + " actions) at step "
                    + step + (failing != null ? " on " + failing : "") + ": " + t);
            return null;
        }
    }

    /** B101: how many promoted paths rebuilt into a state that was not the parked one. */
    private static volatile int promotionMismatch;

    /** B101: the number of A3 paths that rebuilt into a different state than the search parked. */
    public static int promotionMismatchForTest() {
        return promotionMismatch;
    }

    /** B101: where two digests stop agreeing, with a little context on both sides. */
    private static String firstDifference(String parked, String rebuilt) {
        int n = Math.min(parked.length(), rebuilt.length());
        int i = 0;
        while (i < n && parked.charAt(i) == rebuilt.charAt(i)) {
            i++;
        }
        int from = Math.max(0, i - 24);
        String a = i < parked.length() ? parked.substring(from, Math.min(parked.length(), i + 40)) : "<end>";
        String b = i < rebuilt.length() ? rebuilt.substring(from, Math.min(rebuilt.length(), i + 40)) : "<end>";
        return "first difference at char " + i + ": parked=<" + a + "> rebuilt=<" + b + ">";
    }

    /**
     * B44: rebuilds the world after a concrete action path (the same walk A3 uses) so the search can
     * continue from the end of the deepest line. The deepest node's own {@code child} world is not
     * usable for this: it is the state right after one action, before the screen that action opened
     * has been answered, so its candidate list is empty.
     */
    /**
     * B44: a battle line must reach the end of the battle. When the search has no winning line, the
     * deepest line is handed to the player; if it stops while the fight is still going, keep ending
     * turns (a legal, minimal continuation) until the fight is over or the cap is reached. This is
     * what makes the panel able to say "this is the whole fight, and you lose here" instead of
     * showing a line that stops with the boss alive (user m13104).
     */
    /**
     * 2.0.11: true when the installed board's only legal actions are end turns.
     *
     * <p>A screen still waiting, an incomplete action set, an empty set (a decided fight) and any
     * playable card or potion all answer false. That is the only state in which an appended end
     * turn may become executable: ending the turn is forced, not a guess.
     */
    private static boolean onlyEndTurnLeft() {
        try {
            if (!Legal.selectionActions().isEmpty()) {
                return false;
            }
            ActionGenerationResult generated = Legal.actionsResult();
            if (!generated.complete() || generated.actions.isEmpty()) {
                return false;
            }
            for (int i = 0; i < generated.actions.size(); i++) {
                Action a = generated.actions.get(i);
                if (a != null && !a.isEndTurn()) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static java.util.List<Action> finishLine(World root, java.util.List<Action> path, int maxExtra) {
        java.util.ArrayList<Action> out = new java.util.ArrayList<Action>(path);
        World w = Solver.stateAfter(root, path);
        if (w == null) {
            return out;
        }
        Driver.begin();
        boolean installed = false;
        try {
            w.install();
            installed = true;
            // 2.0.11: is ending the turn the ONLY legal continuation? Then this appended end turn
            // is not a guess about the player's next decision -- it is the forced next step -- and
            // the executor may take it, so the next solve starts at a fresh turn. When cards or
            // potions are still playable the step stays display-only: the search stopped with plays
            // left and the executor must re-solve rather than press end turn for the player.
            boolean endTurnIsForced = Solver.onlyEndTurnLeft();
            for (int i = 0; i < maxExtra; i++) {
                if (BossSplit.reached() || Driver.combatOver()) {
                    break;
                }
                if (Driver.selectionKind() != Driver.SelectionKind.NONE) {
                    // B219 (upstream 1.0.19): a screen the search's own line did not answer is not
                    // something this appended end turn can fix. Stop honestly instead of adding a
                    // step with no answer.
                    Log.warn("B219: the line stops at an unanswered " + Driver.selectionKind()
                            + " screen; the appended end turn is not recorded");
                    LINE_FINISHED.set(false);
                    break;
                }
                Action action = Action.endTurn();
                Legal.applyOrRefuse(action);
                // B219 (upstream 1.0.19): a long action queue (52 Tempest evokes) can still be
                // running when HP says zero. Settle it before deciding whether the fight is over.
                Driver.Drain settled = Driver.settleQueueForFinish(4000);
                // B219 P2: the answers for screens this appended end turn opened must be recorded in
                // the Action, or the replay hits a screen the plan has no answer for.
                Action answered = Solver.recordAnswers(action);
                if (answered == null) {
                    LINE_FINISHED.set(false);
                    break;
                }
                // This end turn was never a search decision -- it is the display continuation that
                // lets the panel say "the whole fight, and you lose here". Mark it so autopilot
                // stops here instead of walking one appended end turn after another into the hit.
                // 2.0.11: except the first one when ending the turn is the only legal move -- that
                // one closes the turn the plan stopped in and hands the next solve a fresh board.
                answered.padding = !(endTurnIsForced && i == 0);
                out.add(answered);
                if (!settled.settled && !settled.awaitingSelection && !settled.refused) {
                    LINE_FINISHED.set(false);
                    Log.warn("B219: the appended end turn did not settle; the line ends here");
                    break;
                }
                Driver.settleQueueForFinish(4000);
            }
            LINE_FINISHED.set(BossSplit.reached() || Driver.combatOver());
        } catch (Throwable t) {
            Log.warn("B44: cannot finish the line after " + out.size() + " actions: " + t);
        } finally {
            if (installed) {
                w.uninstall();
            } else {
                World.forceRestore();
            }
            Driver.end();
        }
        return out;
    }

    /**
     * B219 (upstream 1.0.19): answers every screen an appended end turn opened and writes the answer
     * into the Action, so the replay can reproduce it. Returns null when a screen cannot be answered
     * (a line that stops there must be reported as unfinished, not stored as an outcome).
     */
    private static Action recordAnswers(Action action) {
        int screens = 0;
        StringBuilder ids = new StringBuilder();
        StringBuilder names = new StringBuilder();
        StringBuilder uuids = new StringBuilder();
        StringBuilder prints = new StringBuilder();
        StringBuilder kinds = new StringBuilder();
        int cap = Math.max(1, Limits.screens());
        while (Driver.selectionKind() != Driver.SelectionKind.NONE && screens < cap) {
            Driver.SelectionKind kind = Driver.selectionKind();
            java.util.List<com.megacrit.cardcrawl.cards.AbstractCard> picks = Driver.heuristicPicks();
            if (!Driver.resolveSelection(picks)) {
                Log.warn("B219: the appended end turn opened a " + kind
                        + " screen the sandbox could not answer; the line stops there");
                return null;
            }
            if (screens > 0) {
                ids.append('|');
                names.append('|');
                uuids.append('|');
                prints.append('|');
                kinds.append('|');
            }
            ids.append(Driver.namesOf(picks));
            names.append(Driver.displayNamesOf(picks));
            uuids.append(Driver.uuidsOf(picks));
            prints.append(Driver.printsOf(picks));
            kinds.append(kind.name());
            ++screens;
            if (Driver.selectionKind() != Driver.SelectionKind.NONE
                    && !Driver.pumpUntilSelection(8)) {
                break;
            }
        }
        if (screens == 0) {
            return action;
        }
        return action.withChoice(ids.toString(), names.toString(), uuids.toString(),
                prints.toString(), kinds.toString());
    }

    private static World stateAfter(World root, java.util.List<Action> path) {
        World w = root.fork();
        Driver.begin();
        try {
            // B59: every begin() needs an end(), or the whole live game keeps the borrowed frame
            // delta (animations at SIM_DELTA per frame). The frame-boundary check used to hide this.
            return Solver.walkTo(root, w, path);
        } finally {
            Driver.end();
        }
    }

    private static World walkTo(World root, World w, java.util.List<Action> path) {
        try {
            w.install();
            try {
                for (int i = 0; i < path.size(); i++) {
                    Action action = path.get(i);
                    Legal.applyOrRefuse(action);
                    // B78 (user m21889): a planned answer the screen does not offer means this
                    // line cannot be reproduced. The old fallback guessed with
                    // resolveSelectionHeuristically(), which answered with a different card and
                    // shifted every later hand position -- the printed plan and the verified plan
                    // were then two different games.
                    Solver.answerForReplay(action);
                    // B64: once the player is dead the rest of the line is fiction -- replaying it used
                    // to walk a corpse through turns that healed it back up.
                    if (Driver.playerDead()) {
                        break;
                    }
                }
                w.trimPresentation();
                w.readBack();
            } finally {
                w.uninstall();
            }
            return w;
        } catch (Throwable t) {
            World.forceRestore();
            Log.warn("B44: cannot rebuild the deepest line (" + path.size() + " actions): " + t);
            return null;
        }
    }

    public static final class Step {
        public final Action action;
        public final String digest;
        /**
         * B147 (user m12327): where the game's random streams stood when this step finished, as the
         * sandbox measured them ({@link spirepilot.mirror.RngStamp#of()}). "" for a step built by
         * hand (a test result). The digest cannot see this: two fights with the same board but a
         * different card random position play different cards the moment anything rolls, which is
         * how 唐 (TangPower) turned a matching plan into a wrong one.
         */
        public final String rng;
        /**
         * B147: the cards the FIGHT played while this step ran, in order, with the random position
         * each was played at ({@link spirepilot.mirror.PlayTrace#describe(long)}). This is the
         * sandbox's side of the evidence; the live fight's side is recorded by the same patch, so a
         * step that came out differently can say WHICH play was the first one that differed.
         */
        public final String plays;
        /**
         * B85: the turn this step was TAKEN in (read before the action ran), not the turn it left the
         * fight on. An end-turn step closes this turn; a card that presses End Turn (Vault) belongs to
         * this turn too, and the steps after it belong to the next one. Grouping, staleness and cache
         * reuse all read this field, so there is exactly one meaning for it.
         */
        public final int turn;
        public final int hp;
        public final int block;
        public final int energy;
        public final int[] monsterHp;
        public final int[] monsterMaxHp;
        public final String[] monsterNames;
        /**
         * B195: a Looter was still on the board when this step ended -- it is the only vanilla
         * monster that can end a fight by leaving. Set by the replay walk (the one place a Step is
         * built from live reads); false for hand-built test steps and for steps outside a fight.
         */
        public boolean looterStanding;
        /**
         * B126 (user m04653): the turn this step STARTED in and the turn it LEFT the fight in, as the
         * sandbox measured them around the action. They differ by more than one when the fight skips
         * turns by itself (a power that presses End Turn at the start of a turn, such as TrancePower;
         * one stack per skipped turn). {@code turn} alone could not say that, so the panel had no way
         * to expect a 2 -> 4 jump and read a correct skip as "the plan is stale".
         *
         * <p>-1 means "not measured" (a hand-built Result, or an action applied outside the sandbox).
         */
        public final int turnBefore;
        public final int turnAfter;
        /**
         * P0 (execution audit): the EXECUTION-profile digest on both sides of the step. The search
         * digest above is the cheap transposition key; this pair is what the executor verifies, with
         * potion slots, relic counters and orb amounts folded in (R15 says relic counters count).
         *
         * <p>Null for hand-built test steps and for old cached results; the executor skips the check
         * when it is null, which keeps gates and pre-P0 caches working.
         */
        public final String preExecDigest;
        public final String execDigest;

        Step(Action action, String string, int n, int n2, int n3, int n4, int[] nArray, int[] nArray2, String[] stringArray) {
            this(action, string, "", "", n, n2, n3, n4, nArray, nArray2, stringArray);
        }

        Step(Action action, String string, String rng, String plays, int n, int n2, int n3, int n4,
             int[] nArray, int[] nArray2, String[] stringArray) {
            this(action, string, rng, plays, n, n2, n3, n4, nArray, nArray2, stringArray, null, null);
        }

        Step(Action action, String string, String rng, String plays, int n, int n2, int n3, int n4,
             int[] nArray, int[] nArray2, String[] stringArray, String preExecDigest, String execDigest) {
            this.action = action;
            this.digest = string;
            this.rng = rng == null ? "" : rng;
            this.plays = plays == null ? "" : plays;
            this.turn = n;
            this.turnBefore = action != null && action.turnBefore >= 0 ? action.turnBefore : n;
            this.turnAfter = action != null && action.turnAfter >= 0 ? action.turnAfter : n;
            this.hp = n2;
            this.block = n3;
            this.energy = n4;
            this.monsterHp = nArray;
            this.monsterMaxHp = nArray2;
            this.monsterNames = stringArray;
            this.preExecDigest = preExecDigest;
            this.execDigest = execDigest;
        }

        public String targetDelta() {
            int n = this.action.targetIndex;
            if (n < 0 || this.monsterHp == null || n >= this.monsterHp.length) {
                return "";
            }
            return "\u654c " + this.monsterHp[n] + "/" + this.monsterMaxHp[n];
        }

        public String toString() {
            return this.action.label;
        }
    }

    /**
     * Test hook (S177, B122): a hand-built Result so the panel's row builder can be driven without a
     * search. {@code turns[i]} is the turn step i was taken in, {@code hp[i]} the HP it left the
     * fight on.
     */
    /**
     * B124 (user m03444): run one action in the sandbox and return it with its automatic plays.
     *
     * <p>Test hook: a gate has to ask "what did the fight play by itself while this action ran"
     * without driving a whole search. The action is applied exactly the way {@code expand} applies
     * it, so the answer is the same one a plan would carry.
     */
    /** B124: test hook -- the cards played so far this turn, as {@link #cardsPlayedNames} sees them. */
    public static java.util.List<String> cardsPlayedNamesForTest() {
        return Solver.cardsPlayedNames();
    }

    public static Action simulateForTest(World root, Action action) {
        World probe = root.fork();
        boolean installed = false;
        try {
            probe.install();
            installed = true;
            java.util.List<String> before = Solver.cardsPlayedNames();
            Driver.Drain d = Legal.apply(action);
            try {
                Driver.drain(4000, 1500L);
            } catch (Throwable ignored) {
                // a sandbox that cannot settle simply has no delta to record
            }
            java.util.List<String> after = Solver.cardsPlayedNames();
            Solver.recordAutoPlays(action, before, after);
        } finally {
            if (installed) {
                try {
                    probe.uninstall();
                } catch (Throwable ignored) {
                    // the caller's world is still the live one; nothing to restore
                }
            }
        }
        return action;
    }

    /** P1: the first padding step is the boundary between decisions and forecast. */
    static int executablePrefix(List<Step> steps) {
        if (steps == null) {
            return 0;
        }
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (s != null && s.action != null && s.action.padding) {
                return i;
            }
        }
        return steps.size();
    }

    public static Result resultForTest(List<Action> actions, int[] turns, int[] hp) {
        return resultForTest(actions, turns, hp, null, null);
    }

    /** P0 gate (S350): a hand-built result whose steps carry explicit execution digests. */
    public static Result resultForTest(List<Action> actions, int[] turns, int[] hp,
                                       String preExec, String postExec) {
        ArrayList<Step> steps = new ArrayList<Step>();
        for (int i = 0; i < actions.size(); ++i) {
            steps.add(new Step(actions.get(i), "test", "", "", turns[i], hp[i], 0, 3,
                    new int[0], new int[0], new String[0], preExec, postExec));
        }
        return new Result(steps, false, 0, 0, 0, 0, 0L, "test", 0, 0,
                new ArrayList<String>(), false, 0, 0, 0, 0, 0, false);
    }

    public static final class Session {
        private final World root;
        /** 2.0 prototype: score with apply/undo and fork only the children the beam keeps. */
        private final boolean twoPhase;
        /** B177 (user m23168): not final -- a widening rung raises the beam inside this session. */
        private int beamWidth;
        /**
         * Two-phase admission: the running best {@link #admissionWindow} children of this layer, in
         * exactly the order the layer sort will use. A child that is still in this set when it is
         * scored gets its world right away; the rest are only scored (apply -> undo) and, if the
         * final trim keeps one, are materialized by the layer-end fallback.
         */
        private final java.util.PriorityQueue<Node> admission =
                new java.util.PriorityQueue<Node>(256, Solver.LAYER_ORDER_WORST_FIRST);
        private int admissionWindow;
        private final int maxLayer;
        private final long budgetMs;
        /** B177: not final -- every rung gets its own node cap on top of the nodes already run. */
        private int maxNodes;
        private final int bandOffset;
        /** B119: not final -- a paused span is handed back by shifting it (compensatePause). */
        private long startedAt = System.currentTimeMillis();
        private int startHp;
        /** HP value of the potions in the bar when this session started (PotionBook tiers). */
        private int startPotionHp;
        /** P2-35: max HP and gold when this session started; growth credit is measured on them. */
        private int startMaxHp;
        private int startGold;
        /** P2-36: the fight's opening deck growth, so a node only measures deltas. */
        private GrowthBook.Facts startGrowth;
        private int startMonsterHp;
        private int startBlock;
        private int startAlive;
        private int startFairies;
        private String startDigest;
        private Node best;
        /** F-task (nodes-to-best): expanded-node count when the best score last improved, -1 if never. */
        private int bestAtNode = -1;
        private int bestUpdates;
        private List<Node> frontier = new ArrayList<Node>();
        private Map<StateKey, Node> next;
        private int nodeIndex;
        private int actionIndex;
        private List<Action> currentActs;
        /** S341: how many times a node's own action list was generated (a mid-node skip must not reuse one). */
        private int candidateRuns;
        /** S341: one-shot scripted mid-node H1 skip, so the transition is testable without waiting for a win. */
        private boolean armedMidNodeSkip;
        /** Diagnostic for a candidate scan that failed before producing a complete action set. */
        private String actionGenerationFailure = "";
        private int layer;
        private int nodes;
        private int expansions;
        private int maxBranch;
        private int choiceBranches;
        private int splitStates;
        private int deepestActions;
        private int layersRun;
        private Choice deepest;
        private List<Action> deepestPath;
        private String reason = "layers";
        private boolean bestEscaped;
        // P2-8: same refinement rule as solveInternal -- keep expanding after the first win for
        // up to REFINE_LAYERS more layers, stop immediately on a proven zero-damage win.
        private int bestWinLayer = -1;
        private int layersAfterFirstWin;
        private boolean provenOptimal;
        private boolean frontierDead;
        /**
         * 1.0.1 (user): the cap the player set in {@code search.horizonTurns}; 0 = no cap.
         *
         * <p>The search walks the fight to the end by default. This field only exists for a player
         * who wants a hard cap of his own, and the budget ladder below never promises more than it.
         */
        private final int horizonLimit;
        /**
         * 1.0.1 (user): the horizon actually in force. It starts at {@link #horizonLimit} -- 0, the
         * default, means "to the end of the fight" -- and only ever SHRINKS when the clock runs out:
         * at 25% / 50% / 75% of the budget the search checks how many turns it has really finished
         * and narrows the promise to 3 -> 2 -> 1 turn if that depth has not been reached yet. Half a
         * turn is not a rung; {@link #finish()} only prefers one when it is genuinely better, and
         * closes the turn before handing over (see {@link Solver#lastTurnBoundary}).
         */
        private int horizonTurns;
        /**
         * 1.0.1 (user): whether the clock may narrow the promise at all. True for a finite budget in
         * a player session: there the wait has to end somewhere. Probes keep the exact old behaviour,
         * and an unlimited budget has no clock to stage.
         */
        private boolean stageAllowed;
        private int maxTurnSeen = Integer.MIN_VALUE;
        /** 1.0.8 (C6, user): the best line that ends on a turn boundary, never a half-turn one. */
        private Node bestTurnComplete;
        /**
         * 1.0.15 (user): the actions available in one turn at the root, the peak the sandbox saw, and
         * the wait the peak bought. Actions -- hand size plus cards already played this turn -- not
         * hand size: a character that draws one card per card played keeps a hand of 5 while a turn
         * chains through a dozen cards, and the hand alone would miss every one of them.
         */
        private int actionsAtRoot = -1;
        private int maxActionsSeen = -1;
        private long handAllowanceMs;
        private static final long HAND_MS_PER_CARD = 400L;
        private static final long HAND_EXTRA_MS = 6000L;
        private int horizonRootTurn;
        private boolean horizonStopped;
        /**
         * 1.0.8 (C4): layers that produced no better `best` before the search declares itself
         * converged. Six is past a full turn's worth of actions, so a local shuffle inside one turn
         * cannot stop a search that is about to find the next turn's line.
         */
        private static final int CONVERGED_LAYERS = 6;
        private int lastBestScore = Integer.MIN_VALUE;
        private int staleLayers;
        private boolean done;
        private boolean finished;
        private Result result;
        /**
         * 1.0.5 (B3): the visited table now remembers the BEST score each canonical key reached,
         * not merely that the key was seen. A later arrival with a strictly higher score is
         * expanded again -- the plain set silently dropped it, even though a different route to the
         * same board can have earned growth or drunk fewer potions.
         */
        private final Map<StateKey, Integer> seenBest = new HashMap<StateKey, Integer>();
        /** B3: how many times a revisited board was expanded because it arrived with a better score. */
        private int revisitedBetter;
        /** B2: canonical key (player block blanked) -> strongest block seen for it, per layer. */
        private final Map<String, Integer> dominantBlock = new HashMap<String, Integer>();
        /** B2: nodes skipped because an identical board with at least as much block was kept. */
        private int dominated;
        /**
         * H1 (ROADMAP-1.8, {@code search.adaptiveStop}): frontier nodes skipped because their
         * best possible score cannot beat the best win already held. Zero when the switch is off.
         */
        private int adaptivePruned;
        /** Read once per session: the switch must not be a settings lookup per frontier node. */
        private final boolean adaptiveEnabled;
        /** H1 ceiling slack in HP, read once (Limits.adaptiveSlackHp reads the 局外 setting). */
        private final int adaptiveSlackHp;
        /** Post-combat heal the fight can give at most; the ceiling adds the part the best lacks. */
        private int adaptiveHealBound;
        // H1's growth/gold headroom above the ceiling lives in Limits.adaptiveSlackHp(): 5 HP when
        // 局外:计, 0 when 局外:不计 (the bonus is provably constant there; S325 validated it).
        /** The win-only bonus the ceiling assumes constant; recomputed when the best line changes. */
        private int adaptiveBonus = Integer.MIN_VALUE;
        private Node adaptiveBonusBest;
        /** B177: not final -- reset per rung (see {@link #widenToNextRung}). */
        private int nodeBudget;
        private int expansionsThisLayer;
        private int layerAllowance = Integer.MAX_VALUE;
        private int transpositions;
        private int skipped;
        /**
         * B176 (user m22904): nodes whose digest was taken on a board that had NOT finished, so its
         * raw string had to be kept as the visited key. A number above zero is the honest signal that
         * the fingerprint could not be canonicalised there (mid-flight sample).
         */
        private int unsettledNodes;
        /** B176: how many times two samples of one board were merged thanks to the canonical key. */
        private int mergedByPhase;
        // A3: same rule as the blocking search -- beam overflow is parked, not dropped.
        private final List<Deferred> deferred = new ArrayList<Deferred>();
        private int promoted;
        /** B72: promotions of a candidate that was parked on an EARLIER layer than the dry one. */
        private int promotedEarlier;
        /** B72: identity of the parked candidates already replayed, so none is re-run twice. */
        private final Set<String> promotedKeys = new HashSet<String>();
        /** P2-41: how many parked candidates THIS search may re-run (0 = not computed yet). */
        private int promotionLimit;
        private volatile boolean stopRequested;
        /** P2-11b: log the narrow-the-beam fallback once per pass, not once per layer. */
        private boolean guardLogged;

        /*
         * B177 (user m23168, option C): the widening ladder runs INSIDE this session.
         *
         * <p>The quick job used to finish the narrow pass and then build a brand-new Session from
         * the same root for every wider rung, so the first layers were expanded again at every
         * rung -- the same boards, the same children, the same order. Here the rung is a state
         * change: the beam grows, the node cap is topped up, and the search continues from the
         * layer it had already reached. The lines the narrow beam squeezed out are not lost: they
         * sit in {@link #deferred} and are replayed into the frontier under the wider beam.
         */
        private int[] rungBeams;
        /** Widening rungs already started (0 while the narrow rung runs); not the ladder index. */
        private int rung;
        /** Node cap for one widening rung, fixed from the narrow rung's own work (B171 rule). */
        private int rungCapNodes;
        /** Nodes run at the moment the current rung started (its own work is nodes - this). */
        private int nodesAtRungStart;
        /** Parked candidates replayed in the current rung; the quota is per rung, not per session. */
        private int promotedThisRung;
        /** Layer the last widening happened on; -1 while the narrow rung is still running. */
        private int widenedAtLayer = -1;
        /** Expansions run when the FIRST widening happened (what the narrow rung had done). */
        private int expansionsAtWiden;
        /**
         * B179 (user m23836): per-rung wall-clock deadline, cumulative milliseconds measured from
         * {@link #startedAt}, one entry per rung (index 0 = the narrow rung). Null keeps the old
         * rule: one deadline for the whole session. The portfolio runs its four beams this way --
         * 35/25/25/15 of the job's budget -- but inside ONE session, so a wider rung continues
         * from the layer the narrow one reached instead of re-expanding it from the root.
         */
        private long[] rungDeadlines;
        /**
         * B179: per-rung node cap, one entry per widening rung (index 0 is unused: the narrow rung
         * gets its cap through the constructor). Null = the B177 rule (twice the previous rung).
         */
        private int[] rungNodeCaps;
        /** B179: expansions at the moment the current rung started (its own work is the delta). */
        private int expansionsAtRungStart;

        /**
         * Why the parked candidates were not replayed, when they were not (B103).
         *
         * <p>The panel used to print "前沿跑完，但没回放被挤掉的线" without saying which of the refusals
         * in {@link #promote()} fired, so telling "the parked pass ran out of time" apart from "the
         * beam overflow was all above the layer cap" needed the source. Worse, the ceiling is a
         * static clock that starts at the FIRST portfolio member's promotion attempt, so members
         * 2..4 inherit an expired phase and can never promote at all -- 2000 parked lines, zero
         * replays, and not one warning.
         */
        private String promoteWhy;
        /** B103: true once the refusal has been explained, so a dry frontier logs it once. */
        private boolean promoteExplained;
        /*
         * B103: this pass' own parked budget. -1 means "not measured yet"; the ceiling is pinned on the
         * first promotion attempt ({@link Solver#parkedCapFor(long)}) and is never shared with the
         * other profiles running under the same resetGuards window. Only the time actually spent
         * rebuilding parked lines is charged: the panel's sliced search expands the promoted node
         * between two promotions, and billing that to the parked pass made profile 1 stop after four
         * replays while 4.5 of its 7 seconds were still unspent.
         */
        private long parkedCapMs = -1L;
        private long parkedSpentMs;
        /*
         * B103: refusal counters live on the session, not in the method, so the one "nothing replayed"
         * line can report them even when the refusal happened before a single entry was looked at.
         */
        private int skipDepth;
        private int skipEarlier;
        private int skipDup;
        private int skipRebuild;
        /** B107: lines skipped because they would reach a step this search cannot replay. */
        private int skipPoisoned;
        /*
         * P7 (user m00001): potion-tier controls. The tiered driver narrows a rung to "at most N
         * potions drunk", keeps the potion price out of the ranking INSIDE that tier (the price is
         * charged once, at the cross-tier merge, through netHpLoss) and gives wider tiers a wider
         * beam plus a bigger parked list. A plain Session leaves every field at its default, so the
         * blocking solve() and the untiered portfolio behave exactly as before.
         */
        private int maxPotionUses = Integer.MAX_VALUE;
        private boolean deferPotionCost;
        private int deferredCap;
        private int promoteFloor;
        private boolean tiered;

        public void requestStop() {
            this.stopRequested = true;
        }

        /** P7: do not offer any more potion actions once a line has drunk this many. */
        public void limitPotionUses(int n) {
            this.maxPotionUses = Math.max(0, n);
        }

        /** P7: keep the potion price out of the in-tier ranking (the merge charges it instead). */
        public void deferPotionCost(boolean b) {
            this.deferPotionCost = b;
        }

        /** P7: parked-line ceiling / promotion quota that grow with the tier beam. */
        public void setCaps(int deferredCap, int promoteFloor) {
            this.deferredCap = deferredCap;
            this.promoteFloor = promoteFloor;
        }

        /** P7: this session is one potion tier; skip the B174 counterfactual (tier 0 is the baseline). */
        public void markTiered() {
            this.tiered = true;
        }

        /*
         * WARNING - Removed try catching itself - possible behaviour change.
         */
        public Session(World world, int n, int n2, long l, int n3, int n4) {
            Node node;
            // 1.9 determinism: a probe Session is a whole search, exactly like Gameplay's
            // beginSearchAudit(). Every per-search decision cache (turn plan, target focus, the
            // rebuild poison, the heap latch) starts clean. Without this, a gate's answer depended
            // on which gates ran before it: S285's 9301 control was 9999951@13885 when run first
            // and 9989956@12731 after the S283 matrix. The panel path already resets; this makes
            // the probe path match it instead of inheriting whatever the previous search left.
            if (spirepilot.util.SilentInstance.isArmed()) {
                Solver.resetGuards();
            }
            // G2: set the digest extras switch once at search entry, not per node.
            Digest.setKeyExtras(Limits.keyExtras());
            this.root = world;
            this.twoPhase = Limits.twoPhaseFork();
            this.beamWidth = n;
            this.maxLayer = n2;
            this.budgetMs = l;
            // 1.0.1 (user): walk the fight to the end. The horizon is no longer a default cut; it is
            // the fallback a short clock imposes (see the staged ladder in advance()). A number the
            // player put in search.horizonTurns stays a hard cap, and probes stay at 0.
            this.horizonLimit = spirepilot.util.SilentInstance.isArmed() ? 0 : Limits.horizonTurns();
            this.horizonTurns = this.horizonLimit;
            this.stageAllowed = !spirepilot.util.SilentInstance.isArmed()
                    && l > 0L && l < Long.MAX_VALUE / 4L;
            this.actionsAtRoot = liveActions();
            this.maxActionsSeen = this.actionsAtRoot;
            this.maxNodes = n3;
            this.nodeBudget = n3;
            this.bandOffset = n4;
            Legal.clearPromptCards();
            world.install();
            try {
                // H1: arm only when the win-only bonus is constant across lines. Growth/gold cards
                // in the deck and escape monsters (kill vs flee changes loot) both make it vary;
                // a variable post-combat heal is handled by a slack below.
                this.adaptiveHealBound = PostCombatHealing.bound();
                // H1 (default on since 1.8): the ceiling assumes the win-only bonus is constant
                // across lines. A 5 HP buffer absorbs modest growth/gold differences even while
                // 局外 is counted; the separate GrowthCredit experiment (path-dependent by design)
                // disarms it, and a kill-vs-flee monster is the one per-fight exception.
                this.adaptiveEnabled = Limits.adaptiveStop()
                        && !GrowthCredit.enabled() && Solver.adaptiveNoRunawayLoot();
                this.adaptiveSlackHp = Limits.adaptiveSlackHp();
                this.startHp = Solver.hp();
                this.startPotionHp = Solver.potionValueLeft();
                this.startMaxHp = Solver.playerMaxHealth();
                this.startGold = Solver.playerGold();
                this.startGrowth = new GrowthBook.Facts(this.startMaxHp, this.startGold,
                        Solver.upgradedCards(), Solver.ritualDamage(), this.startPotionHp);
                this.startDigest = Digest.ofCurrent();
                this.startMonsterHp = Solver.monsterHp();
                this.startBlock = Solver.block();
                this.startAlive = Solver.aliveCount();
                this.startFairies = DeathSaves.fairiesInBar();
                // 1.0.8 (C3): the horizon counts turns from here, read inside the sandbox so the
                // number belongs to the board the search is standing on.
                this.horizonRootTurn = GameActionManager.turn;
            }
            finally {
                world.uninstall();
            }
            world.setDigest(this.startDigest);
            int n5 = Solver.score(0, 0, false, false, 0, this.startMonsterHp, this.startBlock, this.startAlive, 0);
            this.best = node = new Node(world, new ArrayList<Action>(), n5, n5, 0, GameActionManager.turn, false, false, Solver.monsterCount(), 0, this.startDigest);
            // B173: the root costs nothing by definition; every later node computes its own net.
            node.netHpLoss = 0;
            node.netHpValue = 0;
            node.layer = 0;
            node.alive = this.startAlive;
            node.monsterHp = this.startMonsterHp;
            node.block = this.startBlock;
            // B176: the root is captured from a finished board by definition.
            node.positionKey = Solver.positionKey(this.startDigest, true);
            this.frontier.add(node);
        }

        public boolean finished() {
            return this.finished;
        }

        public Result result() {
            return this.result;
        }

        public int nodes() {
            return this.nodes;
        }

        /** P2-11b: expansions this pass, so a portfolio can add them up for the headline. */
        public int expansions() {
            return this.expansions;
        }

        /** H1 gate hook: frontier nodes the adaptive ceiling skipped. */
        public int adaptivePrunedForTest() {
            return this.adaptivePruned;
        }

        /** H1 gate hook: was the experiment armed for this session (switch on and 局外不计)? */
        public boolean adaptiveEnabledForTest() {
            return this.adaptiveEnabled;
        }

        /**
         * S341: the same branch as {@link #adaptiveSkip}, but armed by a gate instead of the
         * ceiling. It only fires while a node is HALF expanded (an action list is cached and at
         * least one action already ran), which is the state real H1 reaches when the best line
         * improves between two actions of one node.
         */
        private boolean scriptedMidNodeSkip() {
            if (!this.armedMidNodeSkip || this.currentActs == null || this.actionIndex <= 0) {
                return false;
            }
            this.armedMidNodeSkip = false;
            return true;
        }

        /**
         * H1: can this frontier node be skipped?
         *
         * <p>Only a node that has not won yet, on a session that already holds a win, can be
         * skipped. Its ceiling is the score it would get if it won right now (no further HP loss,
         * no further potions, board cleared) plus the win-only bonus the current best line earns
         * (loot / post-combat heal / growth). If that ceiling is at or below the best score, no
         * continuation of this node can win the comparison, because every remaining step can only
         * add HP loss, potions, death saves or layers -- all of which lower the score.
         */
        private boolean adaptiveSkip(Node node) {
            if (!this.adaptiveEnabled || this.best == null || !this.best.win) {
                return false;
            }
            if (node == null || node.dead || node.win || node.layer < 0) {
                return false;
            }
            int bonus = this.adaptiveBonus();
            if (bonus == Integer.MIN_VALUE) {
                return false;
            }
            int ceiling = Solver.score(node.hpLoss, node.potionHp, true, false, node.layer, 0, 0, 0,
                    node.deathSaves, node.goldDelta, false) + bonus + adaptiveHealSlack()
                    + this.adaptiveSlackHp
                    * spirepilot.search.StrategicDeficit.POINTS_PER_HP;
            return ceiling <= this.best.score;
        }

        /**
         * H1: the part of the post-combat heal the best line has not already banked. A line that
         * wins at lower HP can heal up to {@link #adaptiveHealBound}; adding the gap keeps the
         * ceiling above such a line without weakening the common case (the best already healed
         * the full bound).
         */
        private int adaptiveHealSlack() {
            int healed = this.best == null ? 0 : this.best.postHeal;
            return Math.max(0, this.adaptiveHealBound - healed)
                    * spirepilot.search.StrategicDeficit.POINTS_PER_HP;
        }

        /** The current best line's win-only bonus; MIN_VALUE when it has no trustworthy one. */
        private int adaptiveBonus() {
            Node best = this.best;
            if (best == null || !best.win || best.layer < 0) {
                return Integer.MIN_VALUE;
            }
            if (this.adaptiveBonusBest == best && this.adaptiveBonus != Integer.MIN_VALUE) {
                return this.adaptiveBonus;
            }
            int base = Solver.score(best.hpLoss, best.potionHp, true, false, best.layer, 0, 0, 0,
                    best.deathSaves, best.goldDelta, false);
            this.adaptiveBonus = best.score - base;
            this.adaptiveBonusBest = best;
            return this.adaptiveBonus;
        }

        public int layersRun() {
            return this.layersRun;
        }

        public long elapsedMs() {
            return System.currentTimeMillis() - this.startedAt;
        }

        public String reason() {
            return this.reason;
        }

        /** Detailed cause when search stopped because legal-action enumeration was incomplete. */
        public String actionGenerationFailure() {
            return this.actionGenerationFailure;
        }

        public int bestActions() {
            return this.best.path.size();
        }

        /**
         * 1.0.0 (user m01050): the horizon the panel has to talk about. The promise in force right
         * now -- it starts at {@link #horizonLimit} and only ever shrinks -- or 0 when the search is
         * walking to the end of the fight and there is no turn budget to report.
         */
        public int horizonTurns() {
            return this.horizonTurns;
        }

        /** The promise the search started with, so the panel can say "lowered from N turns". */
        public int horizonLimit() {
            return this.horizonLimit;
        }

        /** Whole turns the search has actually finished past the root, 0 when none yet. */
        public int turnsFinished() {
            if (this.maxTurnSeen == Integer.MIN_VALUE) {
                return 0;
            }
            int t = this.maxTurnSeen - this.horizonRootTurn;
            return t < 0 ? 0 : t;
        }

        /**
         * B115 (m00748): the best line the search holds right now, as a copy of its actions.
         *
         * <p>The panel used to show a route only after {@code finish()} had replayed it, so a
         * ten-second budget showed nothing route-shaped for ten seconds. This lets the panel preview
         * the line the search is holding WITHOUT replaying it: the copy is cheap (a few references)
         * and the caller cannot mutate the tree while the search keeps expanding.
         */
        public List<Action> bestPath() {
            if (this.best == null || this.best.path == null || this.best.path.isEmpty()) {
                return null;
            }
            return new ArrayList<Action>(this.best.path);
        }

        /**
         * B118 (m01978): HP the held line is expected to cost, from the node the search is holding.
         *
         * <p>{@code hpLoss} is cumulative from the search root, which is the board as it stood when
         * the search started, so the panel can turn it into "预计 -N HP" without replaying. -1 when
         * no line is held yet.
         */
        public int bestHpLoss() {
            return this.best == null ? -1 : this.best.hpLoss;
        }

        /**
         * B173 (user m21300): the same held line's cost on the shared ruler (growth/loot/heal
         * credited, potions added). This is the number the panel prints as "预计 -N HP".
         */
        public int bestNetHpLoss() {
            return this.best == null ? -1 : this.best.netHpLoss;
        }

        /** Harness hook (B176): nodes whose fingerprint came from a board that had not finished. */
        /** Harness hook (B176): how many boards this run expanded (same number as nodes()). */
        public int nodesForTest() {
            return this.nodes;
        }

        public int unsettledNodesForTest() {
            return this.unsettledNodes;
        }

        /** Harness hook (B176): how often the canonical key merged two phase-different samples. */
        public int mergedByPhaseForTest() {
            return this.mergedByPhase;
        }

        /**
         * B120 (m02336): whether the line {@link #bestPath()} holds already reaches victory.
         *
         * <p>The preview needs it: "no HP lost so far" means optimal for a won line and means
         * nothing at all for a line still mid-fight, so the panel used to read a partial route as
         * if it were the final answer.
         */
        public boolean bestIsWin() {
            return this.best != null && this.best.win;
        }

        /**
         * B119 (m02060): give the session back a span it did not actually run in.
         *
         * <p>The budget is measured as {@code System.currentTimeMillis() - startedAt}, which keeps
         * growing while the pause menu is up. Shifting the start forward means exactly "that span
         * did not count": every deadline derived from it (layer budget, this profile's node share,
         * the parked-candidate pass) moves with it and no derived number is touched.
         */
        public void compensatePause(long ms) {
            if (ms > 0L) {
                this.startedAt += ms;
                if (deferredPhaseStarted != 0L) {
                    deferredPhaseStarted += ms;
                }
            }
        }

        /**
         * B177 (user m23168): give this session the widening ladder to run after the narrow rung.
         *
         * <p>Beams are tried in the given order and a rung whose beam is not strictly wider than
         * the one before it is skipped, so the caller can hand in a sorted list without filtering.
         * Without a ladder the session behaves exactly as before (one rung, one finish).
         */
        public void planWidening(int[] beams) {
            this.planWidening(beams, null, null);
        }

        /**
         * B179 (user m23836): the same ladder with a wall-clock and a node budget per rung.
         *
         * <p>{@code deadlinesMs} holds one cumulative deadline per rung (index 0 = the narrow one),
         * measured from the session start; {@code nodeCaps} holds one cap per WIDENING rung. Both
         * may be null to keep the old behaviour. The portfolio uses them to give its four beams the
         * historical 35/25/25/15 share of the job while sharing one frontier.
         */
        public void planWidening(int[] beams, long[] deadlinesMs, int[] nodeCaps) {
            this.rungBeams = beams == null ? null : beams.clone();
            this.rungDeadlines = deadlinesMs == null ? null : deadlinesMs.clone();
            this.rungNodeCaps = nodeCaps == null ? null : nodeCaps.clone();
            this.rung = 0;
            this.nodesAtRungStart = 0;
            this.promotedThisRung = 0;
            this.rungCapNodes = 0;
        }

        /** B177: which rung is running (0 = the narrow one). */
        public int rung() {
            return this.rung;
        }

        /**
         * B179: the wall-clock budget of the rung that is running. Without per-rung deadlines this
         * is the session's single budget, exactly as before.
         */
        private long budgetNow() {
            long base;
            if (this.rungDeadlines == null) {
                base = this.budgetMs;
            } else {
                int at = Math.min(this.rung, this.rungDeadlines.length - 1);
                base = this.rungDeadlines[at] > 0L ? this.rungDeadlines[at] : this.budgetMs;
            }
            // 1.0.15 (user): a turn that chains through many actions makes every fork more expensive,
            // and the chain length only shows up while searching. The allowance is the peak the
            // sandbox actually reached, capped at 6s, so an ordinary board never waits that long.
            return base >= Long.MAX_VALUE / 4L ? base : base + this.handAllowanceMs;
        }

        /** 1.0.15 (user): extend the wait by how far one turn actually chained, never past 6s. */
        private void noteActions(int actions) {
            if (actions <= 0 || this.actionsAtRoot < 0 || actions <= this.maxActionsSeen) {
                return;
            }
            this.maxActionsSeen = actions;
            int extra = actions - this.actionsAtRoot;
            if (extra <= 0) {
                return;
            }
            long allowance = Math.min(HAND_EXTRA_MS, HAND_MS_PER_CARD * extra);
            if (allowance > this.handAllowanceMs && this.stageAllowed
                    && Limits.autoBudgetMode()) {
                this.handAllowanceMs = allowance;
                Log.info("budget: a turn chained through " + actions + " action(s) in the sandbox,"
                        + " wait extended by " + (allowance / 1000.0) + "s");
            }
        }

        /**
         * Actions available in the installed world's current turn: cards in hand plus cards already
         * played. -1 when it cannot be read.
         */
        private static int liveActions() {
            try {
                com.megacrit.cardcrawl.characters.AbstractPlayer p =
                        com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
                if (p == null || p.hand == null) {
                    return -1;
                }
                return p.hand.size() + Math.max(0, p.cardsPlayedThisTurn);
            } catch (Throwable t) {
                return -1;
            }
        }

        /** B177: how many rungs this session plans to run (1 when no ladder was given). */
        public int rungs() {
            return this.rungBeams == null ? 1 : this.rungBeams.length + 1;
        }

        /** B177: the beam the current rung runs with (the memory guard may still narrow it). */
        public int beamWidth() {
            return this.beamWidth;
        }

        /** B177: nodes expanded since the current rung started -- the panel's "本档" counter. */
        public int passNodes() {
            return this.nodes - this.nodesAtRungStart;
        }

        /** Harness hook (B180): the node cap the running rung obeys (0 = no cap). */
        public int maxNodesForTest() {
            return this.maxNodes;
        }

        /** Harness hook (B177): the layer the last widening happened on (-1 = never widened). */
        public int widenedAtLayerForTest() {
            return this.widenedAtLayer;
        }

        /** Harness hook (B177): parked candidates replayed in total (quota is per rung). */
        public int promotedForTest() {
            return this.promoted;
        }

        /** Harness hook (B177): expansions the narrow rung had run when the first widening fired. */
        public int expansionsAtWidenForTest() {
            return this.expansionsAtWiden;
        }

        /** Harness hook (B177): how many lines are parked for a wider rung to pick up. */
        public int deferredCountForTest() {
            return this.deferred.size();
        }

        public int deepestActions() {
            return this.deepestActions;
        }

        /** S341: run exactly one sliced-loop step, so a gate can force a state transition. */
        public void microStepForTest() {
            Driver.begin();
            try {
                this.microStep();
            } finally {
                Driver.end();
            }
        }

        /** S341: candidate lists generated so far. */
        public int candidateRunsForTest() {
            return this.candidateRuns;
        }

        /** S341: the layer the frontier is on (0 = the root's own layer). */
        public int layerForTest() {
            return this.layer;
        }

        /** S341: how many sibling nodes the current layer holds. */
        public int frontierSizeForTest() {
            return this.frontier.size();
        }

        /** S341: is there a cached action list for the node being expanded right now? */
        public boolean hasActionsForTest() {
            return this.currentActs != null;
        }

        /**
         * S341: arm a one-shot mid-node H1 skip. The next step that runs while an action list is
         * cached takes the "ceiling cannot beat the best win" branch even though no win exists --
         * the state transition H1 makes, without depending on which board finds a win first.
         */
        public void armMidNodeSkipForTest() {
            this.armedMidNodeSkip = true;
        }

        /*
         * WARNING - Removed try catching itself - possible behaviour change.
         */
        public boolean advance(long l) {
            if (this.finished) {
                return true;
            }
            long sliceStart = System.nanoTime();
            long l2 = System.currentTimeMillis() + Math.max(4L, l);
            Driver.begin();
            try {
                while (!this.done && System.currentTimeMillis() < l2) {
                    this.microStep();
                }
            }
            finally {
                Driver.end();
            }
            long sliceUs = (System.nanoTime() - sliceStart) / 1000L;
            if (sliceUs >= Solver.SLOW_SLICE_US) {
                // B170: the budget is checked between steps, so one expensive step IS the frame.
                // This line names the frame the player felt even when that step was neither an
                // expand (slow step) nor a candidate scan (slow candidates).
                Log.warn("slow slice: " + (sliceUs / 1000L) + "ms layer=" + this.layer
                        + " node=" + this.nodeIndex + "/" + this.frontier.size()
                        + " budget=" + Math.max(4L, l) + "ms (B170)");
            }
            if (this.done) {
                // B177 (user m23168): a rung ending is not a search ending. Widen in place and keep
                // the frontier/layer this session already reached; only the last rung finishes.
                if (!this.widenToNextRung()) {
                    this.finish();
                }
            }
            return this.finished;
        }

        private void microStep() {
            if (this.stopRequested) {
                this.reason = "stopped";
                this.done = true;
                return;
            }
            // B179: a rung gets its own deadline; the session's total budget is still the outer wall.
            if (System.currentTimeMillis() - this.startedAt > this.budgetNow()) {
                this.reason = "time";
                this.done = true;
                return;
            }
            if (this.maxNodes > 0 && this.nodes >= this.maxNodes) {
                this.reason = "nodes";
                this.done = true;
                return;
            }
            // B120 (m02336): the field comment above has always promised "stop immediately on a
            // proven zero-damage win", but only the unsliced search (solve) and the portfolio
            // acted on it. This sliced loop -- the one the panel runs -- merely SET the flag and
            // kept expanding the rest of the frontier until it dried, which is why the panel could
            // already say 预计无伤 and still show 计算中 for minutes. A route that wins without
            // losing HP and without spending a potion cannot be improved (same rule as the
            // reference's IsProvenZeroDamageRoute), so the answer is final here.
            if (this.provenOptimal && this.best != null && this.best.win) {
                this.reason = "win";
                this.done = true;
                return;
            }
            if (this.layer >= this.maxLayer) {
                // A3: the layer cap is not a reason to abandon parked candidates while budget lasts.
                if (this.promote()) {
                    return;
                }
                this.done = true;
                return;
            }
            if (this.next == null) {
                this.next = new HashMap<StateKey, Node>();
                this.admission.clear();
                // Deliberately NOT effectiveBeam(): it advances the heap guard's latch, and calling
                // it at layer start would change the OFF path's beam timing. The tier cap is a pure
                // setting; if the live guard narrows the real beam, this window is merely a superset
                // (kept nodes still get materialized by the layer-end fallback).
                int admissionBeam = Math.min(this.beamWidth, spirepilot.search.Limits.beam());
                // trimBeam's window is offset + 2*max(width, 24) (adaptiveBeam off = width is the
                // beam), and the rollout rerank only reorders inside max(beam, 2*beam).
                this.admissionWindow = Math.max(8,
                        this.bandOffset + 2 * Math.max(admissionBeam, 24) + 8);
                this.nodeIndex = 0;
                this.actionIndex = 0;
                this.currentActs = null;
                this.expansionsThisLayer = 0;
                int n = this.nodeBudget - this.nodes;
                int n2 = Math.max(1, this.maxLayer - this.layer);
                int n3 = this.layerAllowance = this.nodeBudget > 0 ? Math.max(64, n / n2) : Integer.MAX_VALUE;
            }
            if (this.nodeBudget > 0 && this.expansionsThisLayer >= this.layerAllowance) {
                this.nodeIndex = this.frontier.size();
            }
            if (this.nodeIndex >= this.frontier.size()) {
                int n;
                this.layersRun = this.layer + 1;
                if (this.next.isEmpty()) {
                    // A3: before calling the frontier dead, try a candidate the beam dropped.
                    if (this.promote()) {
                        return;
                    }
                    // The frontier is dry either way. A win used to leave this flag false, which
                    // made the panel say "预算内最好" and report the parked beam overflow as if it
                    // were still computable work -- both wrong once the search has converged.
                    if (!"win".equals(this.reason)) {
                        // 1.0.8 (C3): a horizon cut is not "every route dies" -- say which one it was.
                        // H1: a frontier emptied by the ceiling is an early stop, not proof of death.
                        this.reason = this.adaptivePruned > 0 ? "adaptive"
                                : (this.horizonStopped ? "horizon" : "no-live-branches");
                    }
                    this.frontierDead = true;
                    this.done = true;
                    return;
                }
                // A0: a found win is not a reason to stop; only a proof (zero HP lost, no
                // potion), a dry frontier, or the layer/budget limit ends the search.
                ArrayList<Node> arrayList = new ArrayList<Node>(this.next.values());
                Collections.sort(arrayList, new Comparator<Node>(){

                    @Override
                    public int compare(Node node, Node node2) {
                        // B215: noised rank decides the cut; see Solver.lineNoise.
                        int rankA = node.rank + node.noise;
                        int rankB = node2.rank + node2.noise;
                        if (rankA != rankB) {
                            return rankB - rankA;
                        }
                        if (node.score != node2.score) {
                            return node2.score - node.score;
                        }
                        return node.digest.compareTo(node2.digest);
                    }
                });
                ArrayList<Node> arrayList2 = new ArrayList<Node>();
                int beam = Solver.effectiveBeam(this.beamWidth);
                // A1: same optional rollout re-ranking as the blocking path (Shift+F8).
                if (Solver.rolloutEnabled()) {
                    Solver.rerankByRollout(arrayList, Math.max(beam, beam * Solver.ROLLOUT_REFINE_FACTOR));
                }
                if (beam != this.beamWidth && !this.guardLogged) {
                    this.guardLogged = true;
                    // 1.9: the old line blamed the heap even when the beam TIER did the narrowing,
                    // which read as "436MB over limit 2325MB". Name the branch that actually fired.
                    if (Solver.beamPredictedNarrow(this.beamWidth)) {
                        Log.info("memory guard: beam " + this.beamWidth + " -> " + beam
                                + " (" + beam + " x " + Solver.BEAM_SLOT_MB + "MB per slot over limit "
                                + Solver.effectiveHeapLimitMb() + "MB, maxMemory-derived)");
                    } else {
                        Log.info("memory guard: beam " + this.beamWidth + " -> " + beam + " (heap "
                                + Solver.heapUsedMb() + "MB over limit "
                                + Solver.effectiveHeapLimitMb() + "MB)");
                    }
                }
                // 1.0.6 (C1): keep one line per action class before filling the beam by score.
                arrayList2 = Solver.trimBeam(arrayList, beam, Math.min(this.bandOffset, arrayList.size()));
                if (Solver.deferredEnabled()) {
                    java.util.Set<Node> kept = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Node, Boolean>());
                    kept.addAll(arrayList2);
                    for (int i = 0; i < arrayList.size(); ++i) {
                        Node overflow = (Node)arrayList.get(i);
                        if (!kept.contains(overflow)) {
                            Solver.defer(this.deferred, overflow, this.layer + 1, this.deferredCap);
                        }
                    }
                }
                if (this.twoPhase) {
                    // The layer is decided: only NOW fork the kept children, one fork each, from
                    // the parent world that scored them. Every kept node was scored on that parent
                    // and undone, so its digest must reproduce exactly; a miss aborts instead of
                    // silently searching a different state.
                    for (int i = 0; i < arrayList2.size(); i++) {
                        Node kept = arrayList2.get(i);
                        if (kept.world != null) {
                            continue;
                        }
                        if (kept.materializeParent == null) {
                            throw new IllegalStateException(
                                    "two-phase: kept node has no parent to materialize from");
                        }
                        World child = Solver.materializeTracked(kept.materializeParent,
                                kept.materializeAction, kept.digest);
                        if (child == null) {
                            child = Solver.materializeChild(kept.materializeParent,
                                    kept.materializeAction, kept.digest);
                        }
                        if (child == null) {
                            throw new IllegalStateException("two-phase: kept child " + kept.digest
                                    + " did not reproduce from action "
                                    + (kept.materializeAction == null
                                    ? "?" : kept.materializeAction.label));
                        }
                        kept.world = child;
                        ++diagLateForks;
                        kept.materializeParent = null;
                        kept.materializeAction = null;
                    }
                    // The parents' worlds were only kept for this materialization.
                    for (int i = 0; i < this.frontier.size(); i++) {
                        this.frontier.get(i).world = null;
                    }
                }
                this.admission.clear();
                this.frontier = arrayList2;
                this.next = null;
                ++this.layer;
                // 1.0.1 (user): the search walks the fight to the end; the clock is the only thing
                // allowed to ask for less. At 25% / 50% / 75% of the budget the promise narrows to
                // the turns that can still be finished -- 3, then 2, then 1 -- and only for a depth
                // that has not been reached yet: a search ahead of the clock is never capped. Half a
                // turn is not a rung here; finish() prices its end-turn hit and prefers a boundary
                // line on a near tie (HALF_TURN_MARGIN).
                // m12550: a turn count the player picked is a promise, not a wish. The ladder below
                // exists to turn a short CLOCK into a 3 -> 2 -> 1 promise for a player who asked for
                // no particular depth ("walk the fight to the end" is the default, so the clock has
                // to impose something). But once 全自动 carries 回合 4 or 回合 5, narrowing it to 1
                // turn at 75% of the budget answers a different question than the one asked: the
                // plan would be re-cut mid-search into something the player explicitly did not
                // request. So the ladder only runs when there is no explicit turn limit; the budget
                // still bounds the whole search, it just no longer rewrites the horizon.
                if (this.stageAllowed && this.horizonLimit == 0) {
                    int achieved = this.maxTurnSeen == Integer.MIN_VALUE
                            ? 0 : this.maxTurnSeen - this.horizonRootTurn;
                    long elapsed = System.currentTimeMillis() - this.startedAt;
                    long budget = this.budgetNow();
                    long pct = budget > 0L && budget < Long.MAX_VALUE / 200L
                            ? elapsed * 100L / budget : 0L;
                    int allowed = pct >= 75L ? 1 : pct >= 50L ? 2 : pct >= 25L ? 3 : 0;
                    if (allowed > 0 && this.horizonLimit > 0) {
                        allowed = Math.min(allowed, this.horizonLimit);
                    }
                    if (allowed > 0 && achieved < allowed
                            && (this.horizonTurns == 0 || allowed < this.horizonTurns)) {
                        this.horizonTurns = allowed;
                        this.horizonStopped = false;
                        Log.info("stage: " + (elapsed / 1000L) + "s of " + (budget / 1000L)
                                + "s used, " + achieved + " turn(s) finished; promise narrowed to "
                                + allowed + " turn(s)");
                    }
                }
                // 1.0.8 (C4): stop spending budget on a ranking that has stopped moving. Once the
                // best line has crossed a turn boundary and six layers in a row found nothing
                // better, more layers change the inputs the player never sees, not the advice.
                // 2.0.11: "crossed a boundary" is the last action being an end turn; turnAt only
                // says a later turn was reached, which a mid-turn card also does.
                // Player-only (horizon 0 in a probe instance keeps the gates' exact behaviour).
                if (this.horizonTurns > 0 && this.best != null) {
                    if (this.best.score > this.lastBestScore) {
                        this.lastBestScore = this.best.score;
                        this.staleLayers = 0;
                    } else if (++this.staleLayers >= CONVERGED_LAYERS
                            && Solver.endsAtTurnBoundary(this.best)) {
                        this.reason = "converged";
                        this.done = true;
                        Log.info("converged: best score stayed " + this.best.score + " for "
                                + this.staleLayers + " layer(s) after a turn boundary (layer "
                                + this.layer + ", " + this.nodes + " node(s)); stopped early");
                    }
                }
                // A0 evidence: this layer only exists because the search kept going after a win.
                if (this.bestWinLayer >= 0) {
                    ++this.layersAfterFirstWin;
                }
                return;
            }
            Node node = this.frontier.get(this.nodeIndex);
            // H1 (ROADMAP-1.8): a node whose ceiling cannot beat a win already in hand adds
            // nothing. Its world is released so the beam does not hold it either.
            if (this.adaptiveSkip(node) || this.scriptedMidNodeSkip()) {
                ++this.adaptivePruned;
                node.world = null;
                ++this.nodeIndex;
                // H1 can fire MID-node (the ceiling is compared against this.best, which improves
                // while the layer runs). The cached action list belongs to the skipped node; if it
                // survived, the next node would replay it against a different board -- first the
                // "is not in hand" / "can no longer be split" ReplayExceptions, then, for any step
                // that happens to be legal there, children computed from the WRONG state. Every
                // other node-advance path clears all three.
                this.actionIndex = 0;
                this.currentActs = null;
                return;
            }
            // 1.0.8 (C3): a board that already stands horizonTurns past the root is a leaf. Its score
            // still competes for `best` (it was ranked when it was created), it just does not fork.
            if (this.horizonTurns > 0 && node.turnAt >= 0
                    && node.turnAt - this.horizonRootTurn >= this.horizonTurns) {
                if (!this.horizonStopped) {
                    this.horizonStopped = true;
                    Log.info("horizon: planning " + this.horizonTurns + " turn(s) ahead only; stopped"
                            + " expanding at layer " + this.layer + " (" + this.nodes + " node(s),"
                            + " best score " + this.best.score + "); "
                            + (this.horizonLimit > 0
                            ? "search.horizonTurns=" + this.horizonLimit
                            : "narrowed by the budget, set search.horizonTurns to cap it yourself"));
                }
                node.world = null;
                ++this.nodeIndex;
                this.actionIndex = 0;
                this.currentActs = null;
                return;
            }
            if (this.currentActs == null) {
                String visitKey = node.positionKey == null ? node.digest : node.positionKey;
                StateKey seenKey = StateKey.of(visitKey);
                Integer bestSeen = this.seenBest.get(seenKey);
                if (bestSeen != null && node.score <= bestSeen.intValue()) {
                    if (!visitKey.equals(node.digest)) {
                        ++this.mergedByPhase;
                    }
                    ++this.skipped;
                    ++this.transpositions;
                    profile.skipped = this.skipped;
                    profile.transpositions = this.transpositions;
            // B178 (user m23534): this branch runs once per DUPLICATE node, so the summary line that
                    // used to sit here wrote ~12.7k lines (96% of a 13k-line log) on the render thread,
                    // through Log.write() which is synchronized and flushes every line. Counters only;
                    // the one summary is logged by finish().
                    node.world = null;
                    ++this.nodeIndex;
                    this.actionIndex = 0;
                    this.currentActs = null;
                    return;
                }
                if (bestSeen != null) {
                    ++this.revisitedBetter;
                }
                this.seenBest.put(seenKey, Integer.valueOf(node.score));
                long candStart = System.nanoTime();
                try {
                    this.currentActs = Solver.candidates(node.world);
                    ++this.candidateRuns;
                } catch (IllegalStateException failure) {
                    // A partial legal-action list is not a valid search frontier. Stop this session
                    // explicitly instead of treating the node as terminal or crashing the game loop.
                    this.actionGenerationFailure = failure.getMessage() == null
                            ? "incomplete legal action enumeration" : failure.getMessage();
                    this.reason = "incomplete-actions";
                    Log.warn("search aborted: " + this.actionGenerationFailure);
                    node.world = null;
                    this.done = true;
                    return;
                }
                long candUs = (System.nanoTime() - candStart) / 1000L;
                if (candUs >= Solver.SLOW_STEP_US) {
                    // B170: enumerating actions can open screens and replay choices; that work is
                    // outside expandAndRecord's timer, so it needs its own line.
                    Log.warn("slow candidates: " + (candUs / 1000L) + "ms layer=" + this.layer
                            + " node=" + this.nodeIndex + "/" + this.frontier.size()
                            + " actions=" + this.currentActs.size() + " (B170)");
                }
                // P7: a tier only allows its own number of potions, so once the line has drunk
                // that many the potion branches are not offered at all (they are pure dead ends).
                if (this.maxPotionUses != Integer.MAX_VALUE
                        && Solver.potionUses(node.path) >= this.maxPotionUses) {
                    this.currentActs = Solver.withoutPotions(this.currentActs);
                }
                ++this.expansions;
                ++this.expansionsThisLayer;
                if (this.currentActs.size() > this.maxBranch) {
                    this.maxBranch = this.currentActs.size();
                }
            }
            if (this.actionIndex >= this.currentActs.size()) {
                // 1.0.5 (B5): every action of this node is expanded, so its deep clone is dead
                // weight -- dropping the reference here lets a whole subtree's worth of copies be
                // collected while the layer is still running.
                // 2.0 two-phase: the world IS the source for the kept children's materialization,
                // so it lives until the layer-end keep step.
                if (!this.twoPhase) {
                    node.world = null;
                }
                ++this.nodeIndex;
                this.actionIndex = 0;
                this.currentActs = null;
                return;
            }
            Action action = this.currentActs.get(this.actionIndex);
            ++this.actionIndex;
            this.expandAndRecord(node, action);
        }

        private void expandAndRecord(Node node, Action action) {
            // B170: one step is one indivisible unit of the sliced loop, so its wall time is the
            // frame the player feels. The profile deltas split it without a second measurement.
            long stepStart = System.nanoTime();
            long fork0 = Solver.profile.fork;
            long install0 = Solver.profile.install;
            long apply0 = Solver.profile.apply;
            long readBack0 = Solver.profile.readBack;
            long digest0 = Solver.profile.digest;
            long uninstall0 = Solver.profile.uninstall;
            long loot0 = Solver.lootNanos;
            List list;
            if (this.twoPhase) {
                Choice scored = Solver.expandScoreOnly(node.world, action, 2);
                list = scored != null
                        ? java.util.Collections.singletonList(scored)
                        : Solver.expand(node.world, action, 2);
            } else {
                list = Solver.expand(node.world, action, 2);
            }
            long stepUs = (System.nanoTime() - stepStart) / 1000L;
            if (stepUs >= Solver.SLOW_STEP_US) {
                long lootMs = (Solver.lootNanos - loot0) / 1000000L;
                Solver.noteSlowStep(stepUs, this.layer, this.nodeIndex, this.frontier.size(), action,
                        list.size(), stepUs / 1000L - lootMs, lootMs,
                        (Solver.profile.fork - fork0) / 1000000L,
                        (Solver.profile.install - install0) / 1000000L,
                        (Solver.profile.apply - apply0) / 1000000L,
                        (Solver.profile.readBack - readBack0) / 1000000L,
                        (Solver.profile.digest - digest0) / 1000000L,
                        (Solver.profile.uninstall - uninstall0) / 1000000L);
            }
            for (int i = 0; i < list.size(); ++i) {
                Node node2;
                Choice choice = (Choice)list.get(i);
                if (!choice.settled) {
                    ++this.unsettledNodes;
                    if (Solver.settleReasonLogged < 5) {
                        ++Solver.settleReasonLogged;
                        Log.info("position key kept raw (B176): " + choice.settleWhy);
                    }
                }
                ++this.nodes;
                // F-task: the score known when this node count was crossed (test-only, default off).
                if (curveForTest) {
                    for (int curveIndex = 0; curveIndex < CURVE_NODES.length; ++curveIndex) {
                        if (this.nodes == CURVE_NODES[curveIndex]) {
                            curveScores[curveIndex] = this.best == null
                                    ? Integer.MIN_VALUE : this.best.score;
                        }
                    }
                }
                if (list.size() > 1) {
                    ++this.choiceBranches;
                }
                if (choice.monsters != node.monsters) {
                    ++this.splitStates;
                }
                if (choice.child != null) {
                    choice.child.setDigest(choice.digest);
                }
                ArrayList<Action> arrayList = new ArrayList<Action>(node.path);
                arrayList.add(Solver.actionFor(choice, action));
                if (!choice.dead && arrayList.size() > this.deepestActions) {
                    this.deepestActions = arrayList.size();
                    this.deepest = choice;
                    this.deepestPath = arrayList;
                }
                int n = Math.max(0, this.startHp - choice.hp);
                int n2 = Math.max(0, this.startPotionHp - choice.potionHp);
                // P2-35: same rule as the blocking portfolio -- realized growth pays for HP lost.
                GrowthBook.Facts now = new GrowthBook.Facts(choice.maxHealth, choice.gold,
                        choice.upgradedCards, choice.ritualDamage, choice.potionHp);
                int growthHp = GrowthBook.credit(arrayList, now, this.startGrowth);
                // B216 (upstream 1.0.16): signed, same as the main expand path.
                int n2s = n - growthHp;
                int saves = DeathSaves.used(this.startFairies, choice.fairies, choice.lizardTail);
                // P7 (user m00001): inside a potion tier the price of a potion is NOT charged on the
                // node -- charging it here is exactly the 18000-point cliff that kept the "drink the
                // dexterity potion first" line out of the beam. The spend is still recorded in n2 and
                // still charged once by netHpLoss/compareRoutes when the tiers are merged, so the
                // final route ranking is unchanged in scale.
                int n2Score = this.deferPotionCost ? 0 : n2;
                int n3 = Solver.score(n2s, n2Score,
                        choice.win, choice.dead, this.layer + 1, choice.mhp, choice.block,
                        choice.alive, saves, choice.gold - this.startGold, choice.looter)
                        + (choice.win ? Solver.lootPoints(choice.loot) : 0)
                        + (choice.win ? Solver.healPoints(choice.postHeal) : 0)
                        + (choice.win ? GrowthCredit.valueOf(arrayList) : 0);
                Node node3 = new Node(choice.child, arrayList, n3, Solver.rankOf(n3, choice.block, choice.energy, choice.powers), n, GameActionManager.turn, choice.win, choice.dead, choice.monsters, saves, choice.digest);
                if (this.twoPhase && choice.child == null) {
                    // Scored on the parent and undone; the kept subset gets a world at layer end.
                    node3.materializeParent = node.world;
                    node3.materializeAction = action;
                    node3.materializeParentDigest = choice.parentDigest;
                }
                node3.positionKey = choice.positionKey;
                node3.actKind = action.actionClass;
                node3.postHeal = choice.postHeal;
                node3.loot = choice.loot;
                node3.netHpLoss = Solver.netHpLoss(n, growthHp, choice.postHeal, n2);
                node3.netHpValue = Solver.netHpValue(n, growthHp, choice.postHeal, n2);
                node3.layer = this.layer + 1;
                node3.potionHp = n2;
                node3.goldDelta = choice.gold - this.startGold;
                node3.block = choice.block;
                node3.energy = choice.energy;
                node3.alive = choice.alive;
                node3.incoming = choice.incoming;
                node3.monsterHp = choice.mhp;
                node3.outcome = Solver.outcomeTag(node, node3);
                // 1.0.8 (C3): the turn the sandbox measured after this action, not the live game's.
                node3.turnAt = action == null ? -1 : action.turnAfter;
                // 1.0.8 (C5): how far any line has actually got, for the staged horizon below.
                if (node3.turnAt > this.maxTurnSeen) {
                    this.maxTurnSeen = node3.turnAt;
                }
                // 1.0.8 (C6, user): keep the best line that really finished a turn. A plan cut in
                // the middle of a turn reads like random play, so this is the line to fall back on.
                // 2.0.11: "finished a turn" is the last ACTION being an end turn. turnAt > root only
                // says that a later turn was reached -- a card played in turn 3 has turnAt=3.
                if (Solver.endsAtTurnBoundary(node3)
                        && (this.bestTurnComplete == null
                        || node3.score > this.bestTurnComplete.score)) {
                    this.bestTurnComplete = node3;
                }
                // 1.0.15 (user): the sandbox is installed here, so this is what the line can play.
                this.noteActions(liveActions());
                // B173 (user m21300): the in-rung best is still picked by the raw score -- the net
                // number is only what the panel prints and what the cross-rung merge compares. Trying
                // to rank by it dropped the board terms and picked zero-damage zero-turn stubs.
                int priorBest = this.best.score;
                if (n3 > priorBest) {
                    this.best = node3;
                    this.bestAtNode = this.nodes;
                    ++this.bestUpdates;
                    this.bestEscaped = choice.escaped && !choice.win && EscapePolicy.mayRecommendEscape();
                }
                if (choice.win && !choice.dead) {
                    // P2-8: keep the best winning line, not the last one the beam happens to reach.
                    // The rank is still the score, so a win that lost 2 more HP but carries 3 HP worth
                    // of extra loot wins -- and the panel's net number legitimately goes up with it.
                    // That is intended: user m21969 (2026-11-10) rejected ranking wins by net HP, and
                    // the net number stays free of the loot term (m21803) so it never reads as "free".
                    if (!this.best.win || n3 > this.best.score) {
                        if (n3 > priorBest) {
                            this.bestAtNode = this.nodes;
                            ++this.bestUpdates;
                        }
                        this.best = node3;
                    }
                    this.reason = "win";
                    if (this.bestWinLayer < 0) {
                        this.bestWinLayer = this.layer + 1;
                    }
                    if (provenStopForTest && Limits.provenStop() && n == 0 && n2 == 0) {
                        this.provenOptimal = true;
                    }
                }
                String layerKey = choice.positionKey == null ? choice.digest : choice.positionKey;
                node2 = this.next.get(StateKey.of(layerKey));
                if (node2 != null) {
                    ++diagSameLayerDup;
                    if (n3 <= node2.score) {
                        ++diagSameLayerMerged;
                    }
                }
                if (node2 != null && n3 <= node2.score) {
                    if (!layerKey.equals(choice.digest)) {
                        ++this.mergedByPhase;
                    }
                    continue;
                }
                if (Limits.dominance()) {
                    BlockView view = Solver.blockView(layerKey);
                    if (view != null) {
                        Integer bestBlock = this.dominantBlock.get(view.key);
                        if (bestBlock != null && bestBlock.intValue() >= view.block) {
                            ++this.dominated;
                            continue;
                        }
                        this.dominantBlock.put(view.key, Integer.valueOf(view.block));
                    }
                }
                if (node2 != null) {
                    // The better duplicate replaces this node; a world admitted for it can never
                    // be kept now, and leaving it in the admission set would crowd out a live one.
                    this.admission.remove(node2);
                    if (node2.world != null) {
                        node2.world = null;
                    }
                }
                this.next.put(StateKey.of(layerKey), node3);
                if (this.twoPhase && node3.materializeParent != null && this.admit(node3)) {
                    World child = Solver.materializeTracked(node3.materializeParent,
                            node3.materializeAction, node3.digest);
                    if (child != null) {
                        ++diagAdmitForks;
                        node3.world = child;
                        node3.materializeParent = null;
                        node3.materializeAction = null;
                    }
                }
            }
        }

        /** Adds the child to the running top set; true means it is still there and may be kept. */
        private boolean admit(Node node) {
            if (this.admission.size() < this.admissionWindow) {
                this.admission.add(node);
                return true;
            }
            Node worst = this.admission.peek();
            if (Solver.layerOrder(node, worst) < 0) {
                this.admission.poll();
                this.admission.add(node);
                if (worst != node && worst.world != null) {
                    // It can no longer reach trimBeam's window, so its clone is dead weight.
                    worst.world = null;
                }
                return true;
            }
            return false;
        }


        /**
         * A3: refill the frontier from the parked candidates. Costs depth x (fork + apply) to rebuild
         * the state, which is exactly the price of not having kept the World; budget and promotion
         * count bound it, so a dry frontier still terminates.
         */
        private boolean promote() {
            boolean ok = promoteOne();
            // B103: one line per pass, whatever the refusal was. Logging only after the scan finished
            // left every early refusal (no budget, quota used, clock spent) silent -- which is how
            // "kept=2000 promoted=0" reached the panel with no explanation attached at all.
            if (!ok && !this.deferred.isEmpty() && !this.promoteExplained) {
                this.promoteExplained = true;
                if (this.promoteWhy == null || this.promoteWhy.isEmpty()) {
                    this.promoteWhy = "没有可回放的线";
                }
                Log.info("A3 promote: nothing replayed (poisoned=" + this.skipPoisoned + ") ("
                        + this.promoteWhy + ") kept="
                        + this.deferred.size() + " promoted=" + this.promoted
                        + " limit=" + this.promotionLimit + " layer=" + this.layer
                        + " maxLayer=" + this.maxLayer + " depth-skip=" + this.skipDepth
                        + " earlier-skip=" + this.skipEarlier + " duplicate=" + this.skipDup
                        + " rebuild-failed=" + this.skipRebuild + " budgetLeftMs="
                        + Math.max(0L, this.budgetNow() - (System.currentTimeMillis() - this.startedAt)));
            }
            return ok;
        }

        private boolean promoteOne() {
            if (this.deferred.isEmpty()) {
                return false;
            }
            long left = this.budgetNow() - (System.currentTimeMillis() - this.startedAt);
            if (left <= 0L) {
                this.promoteWhy = "搜索预算已用完";
                return false;
            }
            // P2-41: the adaptive limit follows the budget left, not a flat 6. The first call pins
            // it for this search so a slow promotion cannot shrink it halfway through.
            if (this.promotionLimit <= 0) {
                this.promotionLimit = Solver.promotionLimit(left);
                // P7: a wider tier parks and replays proportionally more lines, otherwise the extra
                // beam width only feeds the parked list and never reaches the answer.
                if (this.promoteFloor > 0) {
                    this.promotionLimit = Math.max(this.promotionLimit, this.promoteFloor);
                }
            }
            if (this.promotedThisRung >= this.promotionLimit) {
                this.promoteWhy = "已回放 " + this.promotedThisRung + " 条，到本档的上限";
                return false;
            }
            // B103: this pass' own ceiling, not a latch every profile in the search shares.
            if (this.parkedCapMs < 0L) {
                this.parkedCapMs = Solver.parkedCapFor(this.budgetNow());
            }
            if (this.parkedSpentMs > this.parkedCapMs) {
                Solver.deferredPhaseCap(this.parkedCapMs);
                this.promoteWhy = "停牌阶段已用掉 " + this.parkedCapMs + "ms 的回放预算（本次轮廓的预算 "
                        + this.budgetNow() + "ms）";
                return false;
            }
            Solver.sortDeferred(this.deferred);
            // B103: count every refusal instead of a silent "promoted=0". depth = the parked line
            // sits at or above the layer cap; earlier = replayEarlier is off; dup = already replayed
            // in this pass; rebuild = it did not rebuild into the state it was parked on. The counters
            // are session fields so the refusing line can report them from any exit.
            for (int i = 0; i < this.deferred.size() && this.promotedThisRung < this.promotionLimit; ++i) {
                Deferred entry = this.deferred.get(i);
                // B72 (user m20740): the old rule also demanded `entry.layer >= this.layer`, so when a
                // layer dried up WITHOUT overflow (every child died) the deepest parked candidate was
                // one layer below and every entry was skipped -- the two-slime fight logged
                // "kept=270 promoted=0" and reported a 7-HP race line. A parked line is precisely the
                // line the beam squeezed out earlier (the defensive one), so replay it from whatever
                // layer it was parked on. promotedKeys keeps one candidate from being re-run twice.
                if (entry.layer >= this.maxLayer) {
                    ++this.skipDepth;
                    continue;
                }
                boolean earlier = entry.layer < this.layer;
                if (earlier && !Solver.replayEarlier) {
                    ++this.skipEarlier;
                    continue;
                }
                String key = entry.layer + "|" + entry.digest;
                if (!this.promotedKeys.add(key)) {
                    ++this.skipDup;
                    continue;
                }
                // B107: do not spend 3 ms re-discovering a step this search already proved is not
                // replayable. The skipped lines are named in the report, not silently dropped.
                if (Solver.poisonedStepOf(entry.path) != null) {
                    ++this.skipRebuild;
                    ++this.skipPoisoned;
                    ++Solver.promotedSkippedPoisoned;
                    continue;
                }
                long materializeAt = System.currentTimeMillis();
                World seed = Solver.materialize(this.root, entry);
                long materializeMs = System.currentTimeMillis() - materializeAt;
                this.parkedSpentMs += materializeMs;
                Solver.notePromotionCost(materializeMs);
                if (seed == null) {
                    // B107 (user m04659): NO retry. A rebuild is deterministic -- same root, same
                    // mirror, same actions, same missing answer -- so a second attempt cannot succeed;
                    // re-adding the key only rediscovered the failure. The key stays in promotedKeys,
                    // i.e. this line is "already tried" and is skipped from now on.
                    ++this.skipRebuild;
                    continue;
                }
                ++this.promoted;
                ++this.promotedThisRung;
                if (earlier) {
                    ++this.promotedEarlier;
                }
                int count;
                seed.install();
                try {
                    count = Solver.monsterCount();
                }
                finally {
                    seed.uninstall();
                }
                Node node = new Node(seed, new ArrayList<Action>(entry.path), entry.score, entry.rank,
                        entry.hpLoss, GameActionManager.turn, false, false, count, entry.deathSaves, entry.digest);
                node.positionKey = entry.positionKey;
                node.actKind = entry.actKind;
                node.outcome = entry.outcome;
                this.frontier = new ArrayList<Node>();
                this.frontier.add(node);
                this.nodeIndex = 0;
                this.actionIndex = 0;
                this.currentActs = null;
                this.next = null;
                this.layer = entry.layer;
                if (this.layer + 1 > this.layersRun) {
                    this.layersRun = this.layer + 1;
                }
                return true;
            }
            // B103: the pass ended without filling the quota. Say which refusal emptied it, so a
            // panel that reports "2000 parked, 0 replayed" has an answer attached.
            this.promoteWhy = Solver.parkedRefusal(this.skipDepth, this.skipEarlier, this.skipDup,
                    this.skipRebuild, this.skipPoisoned);
            return false;
        }

        /**
         * B177 (user m23168, option C): continue this same session one rung wider.
         *
         * <p>What a rung change does, and nothing else:
         * <ul>
         *   <li>the beam grows to the next rung (only ever upwards),</li>
         *   <li>the node cap becomes "nodes run so far + twice the work the previous rung did"
         *       (floor 20000), the same bound the old per-rung Session had,</li>
         *   <li>the parked-candidate quota starts over, so the lines the narrow beam dropped are
         *       replayed into the frontier under the wider beam -- the reason a wider rung still
         *       has new work to do without re-expanding the layers already run,</li>
         *   <li>the search state itself (frontier, layer, seen table, best line, counters) is
         *       kept, so the next slice carries on from where the narrow rung stopped.</li>
         * </ul>
         *
         * <p>No widening when the answer is proven, when the job was stopped, or when the time
         * budget is already gone: in each of those a wider beam cannot buy anything.
         */
        private boolean widenToNextRung() {
            if (this.rungBeams == null || this.rung >= this.rungBeams.length) {
                return false;
            }
            if (this.stopRequested) {
                return false;
            }
            if (this.provenOptimal && this.best != null && this.best.win) {
                return false;
            }
            if (System.currentTimeMillis() - this.startedAt >= this.budgetMs) {
                return false;
            }
            int next = this.rungBeams[this.rung];
            if (next <= this.beamWidth) {
                // Nothing wider to run -- skip the rung rather than re-running the same width.
                ++this.rung;
                return this.widenToNextRung();
            }
            // B180 (user m24185, option A): the last rung of a job whose time budget is "unlimited"
            // must not carry a node cap. B171/B179 gave every widening rung 2 * narrow nodes, so a
            // 90k-node job ended with 169 positions still open while the panel said the player had
            // set no limit -- that number was a budget, not the fight's complexity. The session still
            // stops on maxLayer, a proven line, a dry frontier or the stop button.
            boolean lastRung = this.rung == this.rungBeams.length - 1;
            boolean noCap = lastRung && spirepilot.ui.DeepBudget.unlimited(this.budgetMs);
            int cap;
            if (noCap) {
                cap = 0;
            } else if (this.rungNodeCaps != null && this.rung < this.rungNodeCaps.length) {
                // B179: the portfolio gives each beam its historical share of the node budget.
                cap = Math.max(200, this.rungNodeCaps[this.rung]);
            } else {
                if (this.rungCapNodes <= 0) {
                    // B171's bound, measured once from the narrow rung: one widening rung may do
                    // twice the work the narrow pass did (floor 20000). Every wider rung gets the
                    // same cap, so the ladder cannot grow exponentially just because it is wider.
                    int done = Math.max(1, this.nodes - this.nodesAtRungStart);
                    this.rungCapNodes = Math.max(20000, done * 2);
                }
                cap = this.rungCapNodes;
            }
            ++this.rung;
            this.expansionsAtRungStart = this.expansions;
            if (this.widenedAtLayer < 0) {
                this.expansionsAtWiden = this.expansions;
            }
            this.widenedAtLayer = this.layer;
            this.beamWidth = next;
            this.nodesAtRungStart = this.nodes;
            this.nodeBudget = noCap ? 0 : this.nodes + cap;
            this.maxNodes = this.nodeBudget;
            this.done = false;
            this.frontierDead = false;
            this.reason = "layers";
            this.promotedThisRung = 0;
            this.promotionLimit = 0;
            this.parkedCapMs = -1L;
            this.parkedSpentMs = 0L;
            this.promoteExplained = false;
            this.promoteWhy = null;
            if (this.next != null) {
                // Widened in the middle of a layer: give this layer the new rung's allowance
                // instead of the narrow rung's leftover, or it would end on the old cap.
                this.expansionsThisLayer = 0;
                int left = Math.max(1, this.nodeBudget - this.nodes);
                int layersLeft = Math.max(1, this.maxLayer - this.layer);
                // B180: an uncapped rung must not inherit the narrow rung's per-layer allowance.
                this.layerAllowance = noCap ? Integer.MAX_VALUE : Math.max(64, left / layersLeft);
            }
            Log.info("widening in place (B177): rung=" + (this.rung + 1) + "/" + this.rungs()
                    + " beam=" + next + " layer=" + this.layer + " nodes=" + this.nodes
                    + " cap=" + (noCap ? "+unlimited" : "+" + cap)
                    + " parked=" + this.deferred.size());
            return true;
        }

        private void finish() {
            if (this.finished) {
                return;
            }
            if (this.adaptivePruned > 0) {
                Log.info("adaptive: skipped " + this.adaptivePruned + " node(s) whose ceiling could"
                        + " not beat the best win (score "
                        + (this.best == null ? "-" : String.valueOf(this.best.score)) + ", "
                        + this.nodes + " node(s) expanded)");
            }
            // 1.0.8 (C6, user): never deliver half a turn when a line that finishes one is just as
            // good. 2.0.11: the score now charges the hit a half-turn terminal would take
            // ({@link Solver#endTurnRisk}), so a boundary line that is genuinely better already IS
            // best; what remains is the near tie, and that is the helper's job. The old "20 actions"
            // exemption is gone -- it let exactly the long modded turns hand back a half turn with
            // the energy already spent, which is the report this release fixes.
            if (this.stageAllowed) {
                this.best = Solver.preferBoundaryLine(this.best, this.bestTurnComplete);
            }
            boolean bl = false;
            List<Action> list = this.best.path;
            int n = this.best.hpLoss;
            // 1.0.5 (B4): remember the deepest-line replay so the final pass does not walk the same
            // line a second time. finishLine() may extend the line, and a replay of a different line
            // must overwrite these, so the reuse is conditioned on the exact list reference below.
            List<Action> replayedPath = null;
            List<Step> replayedSteps = null;
            int deepFailedAt = -1;
            String deepFailedOn = "";
            String deepFailure = "";
            if (!this.best.win && !"win".equals(this.reason) && this.deepestPath != null
                    && this.deepestPath.size() > this.best.path.size()) {
                List<Step> list2;
                int n3 = Math.max(0, this.startHp - this.deepest.hp);
                // B43: same rule as the blocking path -- a losing search reports its longest line.
                List<Step> list3 = list2 = Solver.replay(this.root, this.deepestPath);
                if (list2 != null && list2.size() == this.deepestPath.size()) {
                    list = this.deepestPath;
                    n = n3;
                    bl = true;
                    replayedPath = this.deepestPath;
                    replayedSteps = list2;
                    deepFailedAt = Solver.lastReplayFailedAt();
                    deepFailedOn = Solver.lastReplayFailedOn();
                    deepFailure = Solver.lastReplayFailure();
                } else {
                    Log.info("route: the deepest line was not usable (steps=" + this.deepestPath.size()
                            + " hpLoss=" + n3 + " bestSteps=" + this.best.path.size()
                            + " replayed=" + (list2 == null ? -1 : list2.size()) + ")");
                }
            }
            // B44: a losing line has to reach the end of the battle here too (m13104). Without this
            // the sliced path (F8 on a boss) handed back a line that stopped mid-fight.
            boolean lineFinished = false;
            // 1.0.8 (C5): with a horizon in force the promise is "the next few turns". Extending a
            // losing line to the end of the battle here would undo that promise and spend exactly the
            // time the horizon exists to save, so the extension only happens while the promise still
            // is "to the end" (1.0.1: the default, until the clock narrows it).
            if (!this.best.win && list != null && !list.isEmpty()) {
                // 1.0.8 (C5): with a horizon in force the promise is "the next few turns", so the
                // line is not extended to the end of the battle (that would spend the time the
                // horizon exists to save). 2.0.11: it IS closed with one end turn when the plan
                // stopped inside a turn, so the handoff happens at a turn boundary. finishLine
                // keeps that step display-only unless ending the turn is the only legal move.
                int extra = this.horizonTurns == 0 ? 8
                        : (Solver.endsAtTurnBoundaryPath(list, false) ? 0 : 1);
                if (extra > 0) {
                    java.util.List<Action> longer = Solver.finishLine(this.root, list, extra);
                    if (longer != null && longer.size() > list.size()) {
                        list = longer;
                        lineFinished = Boolean.TRUE.equals(LINE_FINISHED.get());
                    }
                }
            }
            List<Step> list4;
            if (replayedSteps != null && list == replayedPath) {
                // 1.0.5 (B4): the line was not extended, so this IS the final line -- reuse the replay
                // instead of paying for the whole walk again (which on a long boss fight is the most
                // expensive single step left in finish()).
                list4 = replayedSteps;
                Solver.restoreReplayFailure(deepFailedAt, deepFailedOn, deepFailure);
            } else {
                list4 = Solver.replay(this.root, list);
            }
            int failedAt = Solver.lastReplayFailedAt();
            boolean verified = failedAt < 0 && list4 != null && list4.size() == list.size();
            String failedOn = Solver.lastReplayFailedOn();
            profile.nodes = this.nodes;
            profile.nodeBudget = this.nodeBudget;
            // B178 (user m23534): ONE summary per pass instead of one line per duplicate node.
            Log.info("position keys (B176): nodes=" + this.nodes + " unsettled=" + this.unsettledNodes
                    + " mergedByPhase=" + this.mergedByPhase + " skipped=" + this.skipped
                    + " dominated=" + this.dominated + " revisitedBetter=" + this.revisitedBetter);
            // F-task: snapshot the same counters for the matrix gate (no new counting).
            Solver.b176Unsettled = this.unsettledNodes;
            Solver.b176MergedByPhase = this.mergedByPhase;
            Solver.b176Skipped = this.skipped;
            Solver.b176Dominated = this.dominated;
            Solver.b176RevisitedBetter = this.revisitedBetter;
            Solver.b176BestScore = this.best == null ? Integer.MIN_VALUE : this.best.score;
            Solver.b176BestAtNode = this.bestAtNode;
            Solver.b176BestUpdates = this.bestUpdates;
            profile.skipped = this.skipped;
            profile.transpositions = this.transpositions;
            // B184: the sliced path never printed the split, so the one place a player actually
            // watches (the panel's F8 search) had no fork/install/apply numbers at all.
            Log.info(profile.line());
            // G2 (JUDGMENT.md): same split as solveInternal -- win is the verdict, the reference's
            // actionCount > 0 travels as Result.completeVictory.
            // B179 (user m23836): the result carries both scales -- the rung that produced the
            // answer (final fields, so they go through the constructor) and the whole job.
            int passNodes = Math.max(0, this.nodes - this.nodesAtRungStart);
            int passExpansions = Math.max(0, this.expansions - this.expansionsAtRungStart);
            this.result = new Result(list4, this.best.win, n, this.best.turn, passNodes, passExpansions, System.currentTimeMillis() - this.startedAt, this.reason, this.layersRun, this.maxBranch, Legal.promptCards(), Solver.planEscaped(list4, this.bestEscaped), this.maxLayer, this.choiceBranches, this.splitStates, this.deepestActions, this.best.deathSaves, bl);
            this.result.passNodes = passNodes;
            this.result.passExpansions = passExpansions;
            this.result.totalNodes = this.nodes;
            this.result.totalExpansions = this.expansions;
            this.result.passes = this.rung + 1;
            this.result.startHp = this.startHp;
            this.result.postHeal = this.best.win ? Math.max(0, this.best.postHeal) : 0;
            this.result.loot = this.best.win ? this.best.loot : null;
            // B173 (user m21300): carry the shared ruler onto the finished answer. The deepest-line
            // replacement (bl) has no heal/loot to credit, so its net is its raw loss.
            this.result.netHpLoss = bl ? n : this.best.netHpLoss;
            this.result.netHpValue = bl ? Solver.netHpValue(n, 0, 0, 0) : this.best.netHpValue;
            this.result.planVerified = verified;
            this.result.planFailedAt = failedAt;
            this.result.planFailedOn = failedOn;
            this.result.planRequested = list.size();
            if (!verified) {
                Log.warn("the printed line is shorter than the one the search found (replayed "
                        + (list4 == null ? 0 : list4.size()) + " of " + list.size() + " steps, first failure at "
                        + failedAt + (failedOn.isEmpty() ? "" : " on " + failedOn) + "); it is not offered as a win");
            }
            // B174 (user m21993 / m22084): say what the planned potion buys. Log only -- the search,
            // the ranking and the printed plan are untouched.
            // P7 (T6): a tiered run reports its own tier-0 baseline instead; the extra counterfactual
            // replay would just re-search the same fight a fifth time.
            if (!this.tiered) {
                String counterfactual = Solver.potionCounterfactual(this.root, list, list4, this.startHp);
                if (!counterfactual.isEmpty()) {
                    Log.info(counterfactual);
                }
            }
            this.result.provenOptimal = this.best.win && this.provenOptimal;
            this.result.frontierExhausted = this.frontierDead;
            this.result.layersAfterFirstWin = this.layersAfterFirstWin;
            this.result.lineFinished = lineFinished || this.best.win;
            // A3 may leave `next` null when it refills the frontier from a parked candidate.
            int left = (this.next == null ? 0 : this.next.size())
                    + Math.max(0, this.frontier.size() - this.nodeIndex);
            this.result.frontierLeft = this.frontierDead ? 0 : left;
            this.result.cutShort = !this.frontierDead;
            this.result.deferred = this.deferred.size();
            this.result.promoted = this.promoted;
            this.result.promotedEarlier = this.promotedEarlier;
            if (this.promoted == 0 && !this.deferred.isEmpty()) {
                this.result.deferredWhy = this.promoteWhy;
            }
            if (!this.deferred.isEmpty()) {
                Log.info("A3 deferred: kept=" + this.deferred.size() + " promoted=" + this.promoted
                        + " earlier=" + this.promotedEarlier
                        + " limit=" + this.promotionLimit
                        + " costMs=" + Math.round(Solver.promotionCostMs())
                        + " samples=" + Solver.promotionCostSamples()
                        + " budgetLeftMs=" + Math.max(0L, this.budgetMs - (System.currentTimeMillis() - this.startedAt)));
            }
            this.finished = true;
        }
    }

    /**
     * B179 shell kept for the callers (Gameplay, the panel, QuickSession, probes): the portfolio is
     * a four-rung ladder, and since P7 that ladder runs once per potion tier. All accounting lives in
     * {@link PotionTieredSession}; this class only owns the job's clock and the stop flag.
     */
    public static final class PortfolioSession {
        /** Test hook: the widest beam this session will run (B172 gate S232). */
        public static int topBeamForTest() {
            int[][] p = Solver.portfolioProfiles();
            return p[p.length - 1][0];
        }
        private final World root;
        private final long budgetMs;
        private final int maxNodes;
        private PotionTieredSession current;
        private volatile boolean stopRequested;
        private boolean finished;

        public PortfolioSession(World world, long l, int n) {
            this.root = world;
            this.budgetMs = Math.max(300L, l);
            this.maxNodes = n;
        }

        public boolean finished() {
            return this.finished;
        }

        public Result result() {
            return this.current == null ? null : this.current.result();
        }

        public void requestStop() {
            this.stopRequested = true;
            PotionTieredSession session = this.current;
            if (session != null) {
                session.requestStop();
            }
        }

        public int nodes() {
            return this.current == null ? 0 : this.current.nodes();
        }

        /** P2-11b: nodes of the pass currently running (B179: the rung, not a rebuilt member). */
        public int passNodes() {
            return this.current == null ? 0 : this.current.passNodes();
        }

        /** B179: expansions run by the whole ladder so far. */
        public int expansions() {
            return this.current == null ? 0 : this.current.expansions();
        }

        /** B179: how many rungs the running tier plans (the number of portfolio profiles). */
        public int rungsForTest() {
            return this.current == null ? 0 : this.current.rungs();
        }

        /** B179: which rung of the running tier (0 = narrow). */
        public int rungForTest() {
            return this.current == null ? -1 : this.current.rung();
        }

        /** B179: the beam the running rung uses. */
        public int beamForTest() {
            return this.current == null ? -1 : this.current.beamWidth();
        }

        /** B179: passes (rungs) run so far by the running tier; a "pass" is a rung of one tier. */
        public int passes() {
            return this.current == null ? 0 : this.current.rung() + 1;
        }

        public int bestActions() {
            return this.current == null ? 0 : this.current.bestActions();
        }

        public List<Action> bestPath() {
            return this.current == null ? null : this.current.bestPath();
        }

        public boolean bestIsWin() {
            return this.current != null && this.current.bestIsWin();
        }

        public int bestHpLoss() {
            return this.current == null ? -1 : this.current.bestHpLoss();
        }

        public int bestNetHpLoss() {
            return this.current == null ? -1 : this.current.bestNetHpLoss();
        }

        /** B115 (m00748): the best line available right now, for the panel's preview row. */
        public List<Action> previewPath() {
            return this.current == null ? null : this.current.previewPath();
        }

        /** B120 (m02336): whether the line {@link #previewPath()} holds already wins. */
        public boolean previewWin() {
            return this.current != null && this.current.previewWin();
        }

        /** B119 (m02060): the running session's deadline (see Session#compensatePause). */
        public void compensatePause(long ms) {
            if (ms > 0L && this.current != null) {
                this.current.compensatePause(ms);
            }
        }

        /** B118 (m01978): expected HP cost of {@link #previewPath()}, or -1 when none is held. */
        public int previewHpLoss() {
            return this.current == null ? -1 : this.current.previewHpLoss();
        }

        /** B173 (user m21300): the same held line's cost on the shared ruler. */
        public int previewNetHpLoss() {
            return this.current == null ? -1 : this.current.previewNetHpLoss();
        }

        /** 1.0.0 (user m01050): the turn promise of the running cell, for the panel's progress row. */
        public int horizonTurns() {
            return this.current == null ? 0 : this.current.horizonTurns();
        }

        public int horizonLimit() {
            return this.current == null ? 0 : this.current.horizonLimit();
        }

        public int turnsFinished() {
            return this.current == null ? 0 : this.current.turnsFinished();
        }

        public String phase() {
            if (this.finished) {
                return "done";
            }
            return this.current == null ? "准备中" : this.current.phase();
        }

        /** P7b: the potion-worldline hint of the running cell (empty in the tier-order rollback). */
        public String hint() {
            return this.current == null ? "" : this.current.hint();
        }

        /*
         * B179: the four profiles become one ladder. P7: the ladder repeats once per potion tier,
         * each tier on its own share of the budget and node cap, and the answers are merged on net HP.
         */
        public boolean advance(long l) {
            if (this.finished) {
                return true;
            }
            if (this.current == null) {
                int[][] profiles = Solver.portfolioProfiles();
                int[] ladder = new int[profiles.length];
                for (int i = 0; i < profiles.length; i++) {
                    ladder[i] = profiles[i][0];
                }
                this.current = new PotionTieredSession(this.root, ladder, profiles[0][1],
                        this.budgetMs, this.maxNodes);
                Log.info("portfolio ladder (B179): beams=" + java.util.Arrays.toString(ladder)
                        + " potionTiers=" + this.current.tiersForTest()
                        + " potionSlots=" + this.current.slotsForTest()
                        + " usablePotions=" + this.current.usablePotionsForTest()
                        + " cellMode=" + this.current.cellMode()
                        + " cells=" + this.current.cellsForTest()
                        + " nodes=" + this.maxNodes);
            }
            if (this.stopRequested) {
                this.current.requestStop();
            }
            if (!this.current.advance(l)) {
                return false;
            }
            this.finished = true;
            return true;
        }
    }
}
