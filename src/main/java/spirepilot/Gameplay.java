/*
 * Decompiled with CFR 0.152.
 */
package spirepilot;

import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardQueueItem;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.potions.AbstractPotion;
import com.megacrit.cardcrawl.rooms.AbstractRoom;
import com.megacrit.cardcrawl.rooms.MonsterRoomBoss;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import spirepilot.drive.Driver;
import spirepilot.mirror.Cloner;
import spirepilot.mirror.Digest;
import spirepilot.mirror.FgoNoble;
import spirepilot.mirror.FangaoBridge;
import spirepilot.mirror.FernWand;
import spirepilot.mirror.RenderState;
import spirepilot.mirror.VfxGuard;
import spirepilot.mirror.World;
import spirepilot.mirror.ZixiuFusion;
import spirepilot.modsupport.ContentOrigin;
import spirepilot.reflect.Reflect;
import spirepilot.search.Action;
import spirepilot.search.EscapePolicy;
import spirepilot.search.GrowthCredit;
import spirepilot.search.PlanCache;
import spirepilot.search.PostCombatHealing;
import spirepilot.search.Prefetch;
import spirepilot.search.Solver;
import spirepilot.ui.AutoPace;
import spirepilot.ui.AutoStart;
import spirepilot.ui.DeepBudget;
import spirepilot.ui.Hud;
import spirepilot.ui.ViewState;
import spirepilot.util.Log;

public final class Gameplay {
    private static boolean inCombat;
    private static boolean hintShown;
    private static Solver.Result plan;
    private static int step;
    private static String status;
    /**
     * B195 (user 2026-11-19): why the last autopilot run stopped, kept apart from {@link #status}
     * because the frame loop overwrites that one constantly. Every protective stop KEEPS the plan,
     * and the title row only prints status when {@code plan == null}, so before this a stopped run
     * looked like a frozen panel with no reason on it. Shown as its own row in {@link #lines()}.
     */
    private static String stopNote = "";
    private static int drift;
    private static int renderRepairs;
    private static String renderRepairDetail;
    private static String viewRestore;
    private static Solver.Step pending;
    private static int pendingTurnBefore;
    private static boolean autopilot;

    // ---- 1.1.0 (user m06672): 半自动 / 全自动 ---------------------------------------------------
    // 半自动 is what the mod always did: solve once, play that line, and stop when the line runs out
    // (m16202-2: a finished route must NOT trigger a silent re-solve). 全自动 is the opposite request
    // -- "把这场打完" -- so there the route running out means "solve the board that is live now and
    // keep going". Everything else (settle guard, pace, failure counter) is shared, which is why this
    // is a mode flag and not a second code path.
    public static final int MODE_HALF = 0;
    public static final int MODE_FULL = 1;
    /** 半自动 by default: a player who never asked for 全自动 must not get it by accident. */
    private static int autoMode = MODE_HALF;
    /** How many consecutive 全自动 re-solves happened without the board advancing. */
    private static int autoReplans;
    /**
     * 全自动 stops after this many re-solves in a row with no progress. It is a brake, not a limit:
     * a real fight advances between solves, which resets the counter (see resetAutoReplans).
     */
    private static final int FULL_AUTO_MAX_REPLANS = 8;

    // ---- 2.0.27 开战自动启动 ----------------------------------------------------------------
    // Long-lived preference is AutoStart.enabled(); these two fields are per-combat only.
    // pending: this new combat was entered while the preference was on.
    // triggered: auto-start has already been attempted this combat (started, queued or skipped);
    //            a manual stop must not clear it, or the next frame would restart what the player
    //            just stopped.
    private static boolean autoStartPendingThisCombat;
    private static boolean autoStartTriggeredThisCombat;

    /**
     * P2-14: wall clock of the earliest moment the next autoplay action may run.
     *
     * <p>Autoplay used to fire the next step the frame the engine settled, which measured 100-250 ms
     * per action and 1.3 s for a whole fight. The gate never sleeps the render thread; it only
     * compares the clock and returns.
     */
    private static long nextActionAtMs;
    /**
     * m17581: pressing 计算 while the turn is still resolving used to be dropped with a log line --
     * the player pressed again, which reads as "the button did not work". The press is remembered and
     * started on the first frame whose board is settled.
     */
    private static boolean solveQueued;
    /**
     * A monster whose intent is still the placeholder (DEBUG) has not chosen its move yet. Planning
     * from that board made the sandbox simulate a no-op enemy turn: the live Cultist then applied
     * Ritual3 on its turn while the plan predicted no power, and the first audited step after it
     * drifted. The press is kept until the intents exist, with a cap so an exotic mod that never
     * rolls cannot hold 计算 forever.
     */
    private static long intentWaitSince;
    private static boolean intentWaitExpired;
    private static final long INTENT_WAIT_MAX_MS = 4000L;
    private static int overFrames;
    // B211 (upstream 1.0.10/1.0.11): leaving combat is debounced (>=6 frames AND >=250 ms) and the
    // room instance is remembered, so the winning frame cannot clear the route. The counters are
    // reset only on a raw "in combat" frame (the 1.0.11 latch), never in the leaving branch.
    private static int idleFrames;
    private static long idleSinceMs;
    private static Object roomSeen;
    // B209 (upstream 1.0.8): when the screen now open first appeared, and which screen it is. Reset
    // after every answer so the second screen of a chain gets its own beat.
    private static long selectionOpenAt;
    private static String selectionSig;
    private static int verified;
    private static String escapeNote;
    private static final List<Solver.Step> history;
    private static int replans;
    private static final List<Integer> rowSteps;
    /** The planned route grouped by turn, for the pill strip (STS2 style). */
    private static final List<spirepilot.ui.RouteRow> route;
    private static int stepTarget;
    private static int autopilotFailures;
    /**
     * 2.0.15 audit (S387): the plan ran out while a planned answer is still held for an open screen.
     * 2.0.12's deferral keeps the autopilot on so the answer can be consumed; if the answer does
     * not fit the screen, nothing would ever consume it. This marks when that state began, and the
     * walk stops with a reason instead of idling forever.
     */
    private static long exhaustedSelectionSinceMs;
    private static final long EXHAUSTED_SELECTION_MAX_MS = 2000L;
    private static boolean weakConfirmed;
    private static String vfxSweep;
    private static ContentOrigin.Status origin;
    private static int driftReplans;
    /** Digest seen last frame while an action resolved; used to wait for a stable state. */
    private static String lastPendingDigest;
    private static int pendingStableFrames;
    /**
     * B126 (user m04653): last time the panel said what it is waiting for. A step that never settled
     * used to say nothing until its 20 s deadline, so "the autopilot froze" had no cause in the log.
     */
    private static long settleReportAt;
    /** Replans triggered by an exhausted plan in autopilot; capped so a bad plan cannot loop. */
    private static int exhaustedReplans;
    /** Replans forced because the shown plan belonged to an earlier turn; capped the same way. */
    private static int staleReplans;
    /**
     * B147 (user m12327): where the play trace stood when the pending step was submitted, so the
     * step's own plays can be read back after it settles.
     */
    private static long stepTraceMark;
    // ---- m16202-5: a screen that opens one action AFTER the step which caused it ----------------
    // LiquidMemories queues BetterDiscardPileToHandAction, which only opens the discard-pile GRID
    // on ITS first update -- by then the potion step may already have been checked and its pending
    // cleared, so the screen sat there with nothing left to answer it. The plan's answer is kept
    // for a few seconds after such a step so a late screen is still answered from the plan.
    private static String pendingChoice = "";
    private static String pendingChoiceDisplay = "";
    /** B79: uuids of the planned answer, so the live screen is answered by identity, not by guessing. */
    private static String pendingChoiceUuids = "";
    /** B98: the state of each card the pending answer names (see Action#choicePrints). */
    private static String pendingChoicePrints = "";
    /**
     * B167 (user m18895): the reorder half of the pending answer (see {@link Action#moved}), '|'
     * separated like {@link #pendingChoice} so a chain keeps one segment per screen.
     */
    private static String pendingChoiceMoved = "";
    /** One uuid per entry of {@link #pendingChoiceMoved}, or "" (see Action#movedUuids). */
    private static String pendingChoiceMovedUuids = "";
    /**
     * Which screen of the chain is being answered (P2-57).
     *
     * <p>One action can ask two questions in a row -- HeadChase ("头追") picks a card from the discard
     * pile and then one from the draw pile -- so a planned answer is a '|' separated chain, one entry
     * per screen. The live answer therefore has to remember how far down the chain it is, instead of
     * consuming the whole answer on the first screen.
     */
    private static int pendingChoiceAt;
    /**
     * B190 (user m01149): how many screens the pending step's plan answers, from
     * {@code Action.screenKinds}. {@link #pendingChoice} alone cannot say it -- an answer of
     * "nothing on one screen" and "no screen at all" both split to zero segments.
     */
    private static int pendingScreens;
    /** B190: one screen kind per answered screen, '|' separated like {@link #pendingChoice}. */
    private static String pendingChoiceKinds = "";
    /** Last "a screen is open and we have no answer" signature, logged once (m16202-5). */
    private static String latentLogged = "";
    /** Last unanswerable card-screen signature (B71), logged once per screen+step. */
    private static String cardScreenLogged = "";
    /**
     * Wall clock of the last action we handed to the game (m19362). The autopilot may only judge a
     * step (drift, or "the waiting action never took the pick") once {@link AutoPace#verifyMs()} has
     * passed since it, because the engine reports itself settled a few frames before the action that
     * reads a screen has actually run.
     */
    private static long lastActionAtMs;
    /** Wall clock of the moment the shown plan was adopted; -1 when there is no plan (B40). */
    private static long planBuiltAt = -1L;
    private static EndTurnRisk lastRisk;
    private static boolean lethalConfirmed;
    /**
     * 1.8.2: the plan whose "quiet" turn made the autopilot stop -- a whole turn of end turns while
     * the live hand can still play.
     *
     * <p>1.9.6 (user): the padded display tail no longer takes part in this. It is never executed
     * (pressing 自动 on it re-solves the live board), so there is nothing to acknowledge.
     *
     * <p>Pressing 自动 again is the player saying "yes, walk this step". {@link #losingAckPlan}
     * remembers that press for exactly this plan and exactly ONE step -- executeStepInternal clears
     * it as soon as the step lands -- so the next turn is judged again. A new plan is a different
     * Result object, so identity resets it without bookkeeping at every adoption site.
     */
    private static Solver.Result quietStopPlan;
    private static Solver.Result losingAckPlan;

    /**
     * P0 (execution audit): the plan whose remaining steps are no longer trustworthy because the
     * settled live board stopped matching what the plan predicted. Keyed by Result identity, so a
     * newly adopted plan is automatically clean -- no bookkeeping at every adoption site.
     *
     * <p>This is the replacement for "note the drift and keep walking". It is set by the pre-step
     * check, by the post-step execution digest, and by an RNG position that moved; the autopilot
     * turns it into a bounded re-solve (全自动) or a stop (半自动).
     */
    private static Solver.Result divergedPlan;
    private static String divergedWhy = "";
    private static String divergedKind = "";

    /**
     * P0: how many steps of THIS plan have actually been executed and verified. The pre-step digest
     * check only makes sense while the plan has been walked in order; a plan installed mid-way (a
     * gate fixture, or the panel's "start at this step") has a cursor whose prefix never ran, so
     * its stored pre-state describes another board. Keyed by Result identity, like divergedPlan.
     */
    private static Solver.Result executedPlan;
    private static int executedStepsInPlan;

    /** A1: cached card-reward advice; keyed by the reward group identity and the deck size. */
    private static Object ventureHintGroup;
    private static int ventureHintDeck = -1;
    private static String ventureHintDeckSig = "";
    private static String ventureHintText = "";
    /** How many offered cards had player stats when the cached hint was built; -1 = no mod. */
    private static int ventureHintMetrics = -1;
    /** P3 auto-pick: one attempt per reward group, after the screen has been up for a beat. */
    private static final long AUTO_REWARD_DELAY_MS = 700L;
    private static Object autoRewardGroup;
    private static long autoRewardAt;
    private static boolean autoRewardTried;
    /** A4 cache: one advice (and one telemetry line) per map position + HP + gold. */
    private static Object ventureMapKey;
    private static int ventureMapHp = -1;
    private static int ventureMapGold = -1;
    private static String ventureMapText = "";
    /** The node the map advice chose; the Hud draws a marker around it instead of a row/column. */
    private static com.megacrit.cardcrawl.map.MapRoomNode ventureMapNode;
    /** The reachable nodes the last map hint scored; preview buttons read the combat kinds here. */
    private static java.util.List<spirepilot.venture.VentureAdvisor.MapChoice> ventureMapChoices =
            java.util.Collections.emptyList();
    /**
     * Per room-kind fight cost observed THIS run: [sum, count] of predicted turns and solver ms.
     * The map cannot see the next encounter, so these same-kind averages are the honest estimate;
     * they also break near-ties in the route advice (fewer turns, then less compute).
     */
    private static final java.util.Map<String, long[]> MAP_TURNS =
            new java.util.HashMap<String, long[]>();
    private static final java.util.Map<String, long[]> MAP_MS =
            new java.util.HashMap<String, long[]>();
    /** 2.0 advice bands: campfire and shop, cached by the screen state they were computed from. */
    private static Object ventureFireRoom;
    private static int ventureFireHp = -1;
    private static int ventureFireMaxHp = -1;
    private static String ventureFireDeckSig = "";
    private static String ventureFireText = "";
    private static Object ventureUpgradeGridKey;
    private static String ventureUpgradeDeckSig = "";
    private static int ventureUpgradeAct = -1;
    private static String ventureUpgradeText = "";
    private static Object ventureShopKey;
    private static int ventureShopGold = -1;
    private static String ventureShopDeckSig = "";
    private static boolean ventureShopPurgeAvailable;
    private static int ventureShopPurgeCost = -1;
    private static String ventureShopText = "";
    /**
     * P4 fusion: the optional RNG oracle. Default UNAVAILABLE, so the shipping behaviour stays
     * visible-only. The fusion layer refuses it unless it declares reliability.
     */
    /** null = auto-select by character (vanilla table or the 字修 table); non-null = test override. */
    private static spirepilot.venture.VentureOracle ventureOracle;

    /**
     * 1.8.2: how many consecutive times a "this line only ends turns" stop has re-solved the board
     * instead of walking the line. Reset the moment a real (non-end-turn) step lands, so a line that
     * plays cards gets a fresh allowance each turn.
     *
     * <p>1.9.5 (user): the bound is ONE, not three. The first re-solve is a genuinely new question --
     * the padded tail starts after the real part was played, and the lethal end turn sits after this
     * turn's card/potion steps were already executed -- so the live board differs from the search
     * root.
     * The guards stop BEFORE the end turn is pressed, so a second attempt asks the same board again,
     * and the solver is deterministic: attempts 2..3 were repeats. One attempt also stops the
     * "same quiet line cannot spin searches" loop, which is all the bound was ever for.
     *
     * <p>Only the PADDED TAIL and the lethal end turn spend this allowance. The live-hand guard --
     * plan ends turn, live hand can play, live hit incoming -- stops instead: its trigger is mostly
     * live facts a re-solve cannot move, and spending the allowance there turned the player's own
     * 自动 presses into identical searches.
     */
    private static final int QUIET_REPLAN_MAX = 1;
    private static int quietReplans;
    /**
     * 1.9.5 (user): the turn the allowance belongs to. The bound is per SITUATION, not per fight:
     * a quiet line that shows up on a later turn is a different board (new hand, energy, intent) and
     * starts with a full allowance. Re-solving never advances the turn -- the guards stop BEFORE the
     * end turn is pressed -- so a same-board spin still exhausts the bound.
     */
    private static int quietReplanTurn = -1;
    /**
     * The board {@link #lastRisk} was measured on. The prediction is taken when the cursor reaches an
     * end-turn step, BEFORE the press, so the warning is on screen while the player still has cards
     * to play. It is only valid for that plan, that step, that turn and that HP; anything else means
     * the board moved and the number would describe a different fight.
     */
    private static Solver.Result riskPlan;
    private static int riskStep = -1;
    private static int riskTurn = -1;
    private static int riskHp = -1;

    // ---- B51 (m15336-2): 自动出牌 = 先「计算」再执行，只有一条求解路径 --------------------------
    // Pressing 自动出牌 used to run a SECOND, blocking solve (solveLive) with its own budget ladder
    // and its own adoption rules. That is why "先按计算再按自动" behaved better than "直接按自动":
    // the two buttons were not the same computation. Now the button arms this flag, starts exactly
    // what 计算 starts, and plays the line when it is adopted.
    private static boolean autoplayArmed;
    private static String autoplayReason;

    // ---- B52 (m15336-3): save & load / 快速SL rebuilt the dungeon under us ------------------------
    private static Object worldPlayer;
    private static Object worldNode;
    private static String worldMode;
    private static int worldSwitches;

    // ---- deep search (P1-4a): a slice-able portfolio, one ~40ms chunk per frame ----
    private static Solver.PortfolioSession deep;
    /**
     * A manual 「计算」 press must be able to recompute. The plan cache answers by digest, so every
     * repeat press on the same board used to be a "缓存命中" of the very answer the player had just
     * rejected. Replans and 自动出牌 still read the cache; only the press bypasses it, once.
     */
    private static boolean ignoreCacheOnce;
    private static String deepBefore;
    private static RenderState.Snap deepRenderBefore;
    private static ViewState deepView;
    private static long deepStartedAt;
    private static long deepBudgetMs;
    private static final int DEEP_SLICE_MS = 40;
    private static final int DEEP_MAX_NODES = 120000;

    // ---- quick solve (P2-9): F8 is the same search, also advanced in ~40ms slices ----------------
    // The blocking call froze the game for the whole 3-12s budget. Slicing does not change the
    // algorithm, the budget or the stop rules; it only lets the render thread breathe and lets the
    // panel show how many worlds have been reviewed.
    private static spirepilot.search.QuickSession quick;
    private static String quickBefore;
    private static RenderState.Snap quickRenderBefore;
    /** B59: static colours + spine state of the same search, checked so damage cannot last 15s. */
    private static RenderState.StaticColors quickStatics;
    private static String quickSkelBefore;
    private static int staticsRepaired;
    private static int staticsRepairReports;
    private static String deepSkelBefore;
    private static ViewState quickView;
    private static String quickCacheKey;
    private static long quickStartedAt;
    /** B197: hook dispatches skipped before this search started, so the end of it can say the delta. */
    private static int quickHookMutedBefore;
    private static final int QUICK_SLICE_MS = 40;
    // B42: an autopilot replan is the SAME search as F8, not a 4 s guess. It runs in slices with the
    // full budget (A0) and is adopted when it finishes; the flags let finishQuick() word it right and
    // let the autopilot know a search is in flight (so it does not read "no plan" as "nothing found").
    private static boolean quickRestartRequested;
    private static boolean quickIsReplan;
    private static String quickReason;
    // B200: a screen opened outside the planned line. The search starts from the open picker
    // (Legal.selectionActions) with a short budget; the adopted line only continues when the very
    // screen that was searched is still the one on screen. Failure falls back to the B158 stop.
    private static boolean quickScreenReplan;
    private static String quickScreenSig;
    private static String quickScreenReason;
    private static boolean screenReplanCancelled;
    private static String screenReplanFailedSig;
    private static final int SCREEN_REPLAN_MS = 3000;
    private static final int SCREEN_REPLAN_MIN_MS = 1200;
    // 1.0.0 (user m01050): the turn promise of the running search, remembered per slice so the
    // finished plan can still say which "N-turn best line under this budget" it came from (the
    // sessions report 0 once they are torn down).
    private static String quickHorizonText = "";
    private static String lastHorizonText = "";
    // ---- B115 (m00748): show the line the search is holding before it is done --------------------
    // The panel used to publish a route only after finishQuick() had replayed and verified the line,
    // so a long budget showed only a progress bar for its whole duration -- the player had no way to
    // judge whether the best line was still changing. After previewAfterMs (3s) the row below shows
    // the line the search holds right now, spelled out as actions, clearly marked as unverified.
    // It costs one small copy per slice and NO replay: buildRoute() needs Step.turn/hp, which only a
    // replay produces, and replaying every 3 seconds on the render thread would stutter.
    private static String previewLine;
    /** Labels of the previewed path, so the string is rebuilt only when the line really moved. */
    private static String previewSig;
    private static int previewAfterMs = 3000;
    /**
     * B117 (m01814): the preview is a real route strip, not a text row.
     *
     * <p>The player asked for the same panel shape the finished plan gets ("可以像计算完毕那样给出
     * 一个正常的面板"). Those rows carry Step.turn/hp, which only a replay produces, so this strip is
     * built from the action labels alone and grouped by the end-turn actions in the path: no HP, no
     * energy, and the turn numbers are counted forward from the turn the fight is in (a card that
     * presses End Turn itself is not visible in the labels, so such a line can merge two turns into
     * one row -- the header says 未回放校验 for exactly this reason).
     */
    private static final List<spirepilot.ui.RouteRow> previewRoute =
            new ArrayList<spirepilot.ui.RouteRow>();
    /** How many turn rows a preview strip shows before it stops (the search line can be long). */
    private static final int PREVIEW_ROWS = 8;
    /**
     * B118 (m01978): expected HP cost of the previewed line, straight from the held search node.
     *
     * <p>{@code hpLoss} is cumulative from the search root (= the board when the search started), so
     * "预计 -N HP" is the search's own number, not a replay: the preview stays replay-free on the
     * render thread. -1 while nothing is held.
     */
    private static int previewHpLoss = -1;
    /**
     * B173 (user m21300): the same line's cost on the shared ruler (growth, post-combat heal and the
     * win's loot credited). The preview prints this one; {@link #previewHpLoss} is only the raw
     * figure next to it, and only when the two differ.
     */
    private static int previewNetHpLoss = -1;

    // ---- B119 (m02060): the search pauses with the game -------------------------------------------
    // The in-game pause menu IS the settings screen (CurrentScreen has no PAUSE; ESC and the gear
    // both call settingsScreen.open(), which sets isScreenUp and screen=SETTINGS). While it is up the
    // game keeps rendering but nothing advances -- so the search must not spend its budget either.
    // A 30s pause inside a 60s budget used to eat half of it and the line published on resume was
    // already cut short. Two things are needed, and the first alone is NOT enough:
    //   1) tick() returns before deep/quick advance, so no slice is spent while the menu is up;
    //   2) on resume every wall-clock start time is shifted forward by the paused span, because the
    //      budgets are measured against System.currentTimeMillis() in QuickSession/Solver/Driver.
    // Gameplay keeps its own clock: now() is the wall clock minus every paused span, so an autopilot
    // delay or a settle window that was running when the menu opened is not instantly "overdue".
    private static boolean paused;
    private static long pausedSinceMs;
    private static long pausedTotalMs;

    /** Wall clock with every paused span removed: all Gameplay deadlines are measured against it. */
    private static long now() {
        return System.currentTimeMillis() - pausedTotalMs;
    }

    /** True while the in-game pause menu (the settings screen) is up. */
    public static boolean pauseMenuUp() {
        try {
            return AbstractDungeon.isScreenUp
                    && AbstractDungeon.screen == AbstractDungeon.CurrentScreen.SETTINGS;
        }
        catch (Throwable t) {
            return false;
        }
    }

    /** True while the search and the autopilot are held because the pause menu is up. */
    public static boolean pausedByMenu() {
        return paused;
    }

    /** B119: the first frame with the menu up -- log once and say so on the panel. */
    private static void pauseForMenu() {
        if (paused) {
            return;
        }
        paused = true;
        pausedSinceMs = System.currentTimeMillis();
        Log.info("game paused: the search and the autopilot are paused with it");
        if (quick != null || deep != null) {
            status = "计算已暂停（游戏暂停中）";
        }
    }

    /** B119: the menu closed -- hand the paused span back to every wall-clock budget. */
    private static void resumeFromMenu() {
        long ms = Math.max(0L, System.currentTimeMillis() - pausedSinceMs);
        paused = false;
        pausedSinceMs = 0L;
        pausedTotalMs += ms;
        try {
            if (quick != null) {
                quick.compensatePause(ms);
            }
            if (deep != null) {
                deep.compensatePause(ms);
            }
            Driver.compensatePause(ms);
        }
        catch (Throwable t) {
            Log.warnEvery("pause-compensate", 10000L, "pause compensation failed: " + t);
        }
        Log.info("game resumed: the search continues (paused " + ms + "ms)");
        if (quick != null || deep != null) {
        }
    }

    private Gameplay() {
    }

    // ---- deep search (P1-4a) ---------------------------------------------------------------

    public static boolean deepSearching() {
        return deep != null;
    }

    /**
     * Start a LONG search that advances in ~40ms slices.
     *
     * <p>Every node installs a copy of the live game into the global statics, which can only happen
     * on the game thread. A 60-300 second search in one call froze the game and looked like a hang.
     * Between slices the worlds are detached again, so the game keeps rendering and the panel shows
     * progress.
     */
    public static void startDeepSearch() {
        if (deep != null) {
            return;
        }
        if (quick != null) {
            status = "正在计算中：先点「计算」停止它，再开始深度搜索";
            return;
        }
        if (!inFight()) {
            status = "不在战斗里";
            return;
        }
        spirepilot.mirror.SongZangRenBridge.push();
        World.forceRestore();
        Hud.markStep(-1, -1, false);
        spirepilot.mirror.InputMute.resetSkipLog();
        try {
            Solver.clearExpandFailures();
            // B109 stage 2: same calibration, same reason (before the root world is captured).
            try {
                spirepilot.mirror.StaticCalibrate.beforeSearch();
            } catch (Throwable t) {
                Log.warn("static calibration skipped: " + t);
            }
            World root = World.captureLive();
            deepBefore = Digest.ofCurrent();
            deepRenderBefore = RenderState.capture();
            deepSkelBefore = spirepilot.mirror.SkeletonFingerprint.capture();
            deepView = ViewState.capture();
            spirepilot.search.Solver.resetGuards();
            spirepilot.ui.FrameStats.startSearch();
            deepStartedAt = now();
            deepBudgetMs = deepened(deepBudgetMs());
            spirepilot.search.Solver.resetSlowSteps(); // B170
            deep = new Solver.PortfolioSession(root, deepBudgetMs, deepNodes());
            autopilot = false;
            nextActionAtMs = 0L;
            pending = null;
            stepTarget = -1;
            status = "深度搜索中…";
            Log.info("deep search: started, budget=" + deepBudgetMs + "ms nodes=" + deepNodes()
                    + " boss=" + (spirepilot.ui.DeepBudget.inBossRoom() ? "x" + spirepilot.ui.DeepBudget.BOSS_SECONDS_FACTOR : "no")
                    + " ascension=" + AbstractDungeon.ascensionLevel);
        } catch (Throwable t) {
            World.forceRestore();
            deep = null;
            status = "深度搜索无法启动: " + t;
            Log.error("deep search start failed", t);
        }
    }

    /** Stop the running deep search and keep the best line found so far. */
    public static void stopDeepSearch() {
        if (deep == null) {
            return;
        }
        deep.requestStop();
        status = "深度搜索：正在收尾…";
    }

    private static void tickDeep() {
        boolean done;
        try {
            done = deep.advance(DEEP_SLICE_MS);
        } catch (Throwable t) {
            World.forceRestore();
            deep = null;
            status = "深度搜索失败: " + t;
            Log.error("deep search failed", t);
            return;
        }
        if (!done) {
            long elapsed = now() - deepStartedAt;
            status = "深度搜索 " + (elapsed / 1000) + "s / " + deep.nodes() + " 节点 / 最优 "
                    + deep.bestActions() + " 步（点「计算」停止）";
            return;
        }
        finishDeep();
    }

    private static void finishDeep() {
        Solver.Result r = deep.result();
        long elapsed = now() - deepStartedAt;
        String before = deepBefore;
        RenderState.Snap renderBefore = deepRenderBefore;
        ViewState viewBefore = deepView;
        String skelBefore = deepSkelBefore;
        deep = null;
        deepBefore = null;
        deepRenderBefore = null;
        deepSkelBefore = null;
        deepView = null;
        World.forceRestore();
        spirepilot.ui.FrameStats.finishSearch();
        Gameplay.noteSkeletonDiff("deep", skelBefore);
        if (r == null) {
            status = "深度搜索没有结果";
            return;
        }
        String after = Digest.ofCurrent();
        if (before != null && !Digest.stable(before).equals(Digest.stable(after))) {
            status = "搜索期间局面变化，结果已丢弃；请重新搜索";
            Log.warn("deep search: LIVE STATE CHANGED DURING SEARCH | "
                    + firstDiff(Digest.stable(before), Digest.stable(after)));
            return;
        }
        int repairs = 0;
        if (renderBefore != null) {
            List<String> diffs = RenderState.diff(renderBefore, RenderState.capture());
            if (!diffs.isEmpty()) {
                repairs = RenderState.repair(renderBefore);
                Log.warn("deep search: render state changed, repaired " + repairs);
            }
        }
        String viewFix = viewBefore == null ? "none" : viewBefore.restoreIfChanged();
        VfxGuard.sweep();
        plan = r;
        planBuiltAt = now();
        step = 0;
        history.clear();
        drift = 0;
        lastRisk = null;
        lethalConfirmed = false;
        syncMarkers();
        status = "深度搜索：" + spirepilot.search.PlanText.headline(r);
        Log.info("solve: DEEP " + r.summary() + " steps=" + r.plan.size() + " budget="
                + (elapsed / 1000) + "s renderRepairs=" + repairs + " view=" + viewFix);
        Log.info("slow steps: " + Solver.slowStepSummary());
    }

    // ---- quick solve (P2-9): F8 in slices, same algorithm and budget -------------------------

    public static boolean quickSearching() {
        return quick != null;
    }

    /** F8 while a quick search runs: stop it and keep the best line found so far. */
    public static void stopQuickSolve() {
        if (quick == null) {
            return;
        }
        // B51: stopping the search also cancels "play it when it lands" -- the player asked for one
        // thing at a time. (A restart right after this re-arms it explicitly.)
        autoplayArmed = false;
        if (quickScreenReplan) {
            screenReplanCancelled = true;
        }
        quick.requestStop();
        status = "计算中：正在收尾…";
    }

    /**
     * Start the F8 solve without blocking the frame.
     *
     * <p>This is the same preparation, budget and algorithm as {@link #solveLive()}; the only
     * difference is pacing: the search is a {@link spirepilot.search.QuickSession} advanced by
     * {@link #QUICK_SLICE_MS} per frame. {@code solveLive} stays blocking because the gate suite and
     * the autopilot start path need an answer in the same call; gate S62 keeps the two verdicts equal.
     */
    public static void startQuickSolve() {
        // mnow (user): 「计算」 must be able to recompute. Once per press, bypass the digest cache.
        ignoreCacheOnce = true;
        // 1.8.3 (audit): a MANUAL 计算 is the only place that grants a fresh quiet-line allowance.
        // The automatic re-solve below calls startQuickSolve(true), and resetting the counter there
        // made the documented bound unreachable (every re-solve reset it before the next stop).
        quietReplans = 0;
        quietReplanTurn = -1;
        startQuickSolve(false);
    }

    /**
     * One solve, two callers: the 计算 button (F8) and 自动出牌 (B51).
     *
     * @param armAutoplay the press came from 自动出牌: play the line the moment it is adopted
     */
    public static void startQuickSolve(boolean armAutoplay) {
        // B81 (m22687): one search, one summary line about the skipped cursor -- not one per node.
        spirepilot.mirror.InputMute.resetSkipLog();
        autoplayArmed = armAutoplay;
        // B195: a new search is the player's answer to "why did it stop"; the note has served its
        // purpose and must not sit under the new line as if it were about this one.
        stopNote = "";
        // 1.8.2: a fresh 计算 is also a fresh judgement -- an earlier "walk this line anyway" press
        // must not carry over, even when the cache returns the very same Result instance.
        quietStopPlan = null;
        losingAckPlan = null;
        if (deep != null) {
            autoplayArmed = false;
            status = "深度搜索进行中：点「计算」停止";
            return;
        }
        if (quick != null) {
            // B42: a replan search (or an older F8 solve) is in flight. Stop it, and once it has wound
            // down start the solve the player actually asked for: one press must mean one answer.
            quickRestartRequested = true;
            stopQuickSolve();
            // stopQuickSolve() cancels the intent; this call re-declares it for the restart.
            autoplayArmed = armAutoplay;
            return;
        }
        quickScreenReplan = false;
        quickScreenSig = null;
        quickScreenReason = null;
        screenReplanCancelled = false;
        screenReplanFailedSig = "";
        spirepilot.mirror.SongZangRenBridge.push();
        history.clear();
        replans = 0;
        driftReplans = 0;
        stepTarget = -1;
        autopilot = false;
        pending = null;
        lethalConfirmed = false;
        lastRisk = null;
        Hud.demoOff();
        World.forceRestore();
        origin = ContentOrigin.inspect();
        Log.info("content: " + origin.describe());
        String blocked = Gameplay.blockedReason();
        // B162 (user m16041): "a screen is open" and "engine busy" are exactly what an open picker
        // looks like. If the screen IS the picker, the search starts from the answer to it; any other
        // screen still refuses (there is nothing to plan while a reward or map is up).
        if (blocked != null && Gameplay.pickerWaiting()
                && ("a screen is open".equals(blocked) || "engine busy".equals(blocked))) {
            Log.info("solve: starting from the open pick screen (" + blocked + ")");
            blocked = null;
        }
        if (blocked != null) {
            if (blocked.indexOf("busy") >= 0) {
                // A half-settled board is a moment, not a refusal: keep the press and retry.
                solveQueued = true;
                autoplayArmed = armAutoplay;
                status = "等这一拍结算完就开始计算…";
                Log.info("solve queued (engine busy): it starts as soon as the board settles");
                return;
            }
            autoplayArmed = false;
            status = Gameplay.refusalText(blocked);
            Log.info("solve refused: " + blocked);
            return;
        }
        String wait = Gameplay.solveWaitReason();
        if (wait != null) {
            solveQueued = true;
            autoplayArmed = armAutoplay;
            status = "等怪物的意图出来就开始计算…";
            Log.info("solve queued (" + wait + "): it starts as soon as the board is ready");
            return;
        }
        solveQueued = false;
        // B109 stage 2: decide the fields the sandbox was seen writing BEFORE the search captures its
        // root (a world captured earlier cannot be installed after a registration). No candidate ->
        // this returns immediately; a candidate costs two probe turns.
        try {
            spirepilot.mirror.StaticCalibrate.beforeSearch();
        } catch (Throwable t) {
            Log.warn("static calibration skipped: " + t);
        }
        String digest = Digest.ofCurrent();
        RenderState.Snap render = RenderState.capture();
        ViewState view = ViewState.capture();
        String cacheKey = PlanCache.key(digest, AbstractDungeon.ascensionLevel, EscapePolicy.mode().label, origin == null ? "?" : origin.describe());
        Solver.Result cached = PlanCache.get(cacheKey);
        boolean fromPrefetch = false;
        // P3-A (user m07004): the pace-wait frames may already have solved this exact board. Adopt
        // that answer only when the live digest is the one the sandbox predicted -- a prediction
        // about a board that never happened is worthless, and the search below is the honest answer.
        // A manual press (ignoreCacheOnce) deliberately ignores it: the player asked for a new line.
        if (cached == null && !ignoreCacheOnce) {
            Solver.Result predicted = spirepilot.search.Prefetch.take(digest);
            if (predicted != null) {
                cached = predicted;
                fromPrefetch = true;
            }
        }
        if (ignoreCacheOnce) {
            ignoreCacheOnce = false;
            if (cached != null) {
                Log.info("solve: plan cache bypassed (manual press wants a new answer)");
            }
            cached = null;
        }
        if (cached != null && !Gameplay.cacheFits(cached)) {
            Log.warn("plan cache: hit rejected, does not fit the live hand | digest=" + digest);
            cached = null;
        }
        if (cached != null) {
            plan = cached;
            planBuiltAt = now();
            step = 0;
            drift = 0;
            lastRisk = null;
            lethalConfirmed = false;
            Gameplay.syncMarkers();
            // P3-A: "缓存命中" would be a lie about where the line came from -- a prediction is a
            // search that ran early during the pace wait, not a stored answer being replayed.
            status = fromPrefetch ? "预取命中（等待期间已算好）" : "缓存命中（未重新搜索）";
            Log.info("solve: " + (fromPrefetch ? "prefetch hit" : "cache hit") + ", steps="
                    + cached.plan.size() + " ascension=" + AbstractDungeon.ascensionLevel
                    + " | digest=" + digest);
            if (autoplayArmed) {
                Gameplay.beginAutoplay(autoplayReason == null ? "自动出牌" : autoplayReason);
            }
            return;
        }
        try {
            // P3-A: a real search owns the statics from here on, so any prediction still in flight
            // is abandoned -- it holds a World fork and nothing advances it while `quick` runs.
            Prefetch.drop();
            World liveRoot = World.captureLive();
            long budgetMs = quickBudget();
            boolean expensive = quickNarrowDeep();
            quickCacheKey = cacheKey;
            quickBefore = digest;
            Gameplay.beginSearchAudit(render);
            quickView = view;
            quickStartedAt = now();
            quickHookMutedBefore = spirepilot.mirror.HookQuiet.mutedCount();
            spirepilot.search.Solver.resetSlowSteps(); // B170
            quick = new spirepilot.search.QuickSession(liveRoot, budgetMs, expensive);
            Gameplay.clearPreview();
            // B48: the mark names the card of the PREVIOUS plan. It must not survive into a search
            // whose result may point somewhere else entirely.
            Hud.markStep(-1, -1, false);
            status = "计算中…";
            Log.info("quick search: started, budget=" + budgetMs + "ms narrow=" + expensive
                    + " ascension=" + AbstractDungeon.ascensionLevel);
        }
        catch (Throwable error) {
            World.forceRestore();
            quick = null;
            autoplayArmed = false;
            status = "solve failed: " + error;
            Log.error("solve failed", error);
        }
    }

    /**
     * Budget for one solve, from settings.txt (deepSeconds, Boss rooms x2).
     *
     * <p>A0: the budget ladder (3s / 5s / 8s / 12s) is gone. The player asked for "use the whole
     * budget by default, ten minutes is fine as long as it is really computing", so 计算 spends the
     * whole budget and there is no second, deeper button any more (B43). What used to be 加深 now
     * only survives as the Shift+F8 hotkey, see {@link #deepened(long)}.
     */
    private static long quickBudget() {
        long budget = deepBudgetMs();
        // Gates must never spend the player's real (now up to ten minute) budget: they set this cap
        // once, so a harness run stays fast and still exercises the same scheduling code.
        if (budgetCapForTest > 0L) {
            budget = Math.min(budget, budgetCapForTest);
        }
        return budget;
    }

    private static volatile long budgetCapForTest;

    /** Caps the 计算 budget in a harness run (0 = no cap). Used by the gate suite only. */
    public static void setBudgetCapForTest(long ms) {
        budgetCapForTest = ms;
    }

    /** The cap in force, for a gate that wants to assert it is not leaking into a real run. */
    public static long budgetCapForTest() {
        return budgetCapForTest;
    }

    /**
     * The Shift+F8 deep search runs the same search with twice the budget (capped by DeepBudget).
     *
     * <p>This is the leftover of the old 加深 tier: the button is gone (B43) and nothing on the panel
     * says "twice", so the only caller is {@link #startDeepSearch()}. It is kept because the hotkey
     * exists to spend more than one pass; when the budget is already unlimited there is nothing to
     * double and the value is returned unchanged.
     */
    private static long deepened(long budgetMs) {
        if (spirepilot.ui.DeepBudget.unlimited(budgetMs)) {
            // There is nothing to double, and no cap to hit: unlimited stays unlimited (P2-12).
            return budgetMs;
        }
        long doubled = budgetMs * 2L;
        long cap = spirepilot.ui.DeepBudget.MAX_SECONDS * 1000L;
        return Math.max(spirepilot.ui.DeepBudget.MIN_SECONDS * 1000L, Math.min(cap, doubled));
    }

    /** Same narrow-deep rule as the blocking F8 path (P2-2d). */
    private static boolean quickNarrowDeep() {
        boolean bossRoom = AbstractDungeon.getCurrRoom() instanceof com.megacrit.cardcrawl.rooms.MonsterRoomBoss;
        int bossHp = 0;
        try {
            for (int i = 0; i < AbstractDungeon.getMonsters().monsters.size(); i++) {
                AbstractMonster m = AbstractDungeon.getMonsters().monsters.get(i);
                if (m != null && m.maxHealth > bossHp) {
                    bossHp = m.maxHealth;
                }
            }
        }
        catch (Throwable ignored) {
            // a missing monster list means the normal portfolio
        }
        return bossRoom || bossHp >= 200;
    }

    // B170: where the hook's time goes. The search slice is capped at QUICK_SLICE_MS, so anything
    // the player notices beyond that cap is in one of these phases (or in the panel beside them).
    static long lastAdvanceUs;
    static long lastRepairUs;
    static long lastPreviewUs;
    static long lastHudUs;
    static long lastTickUs;
    /** 1.0.5 (B7): cached timing line, refreshed at most once a second (panel.timing=on). */
    private static String timingText = "";
    private static long timingAtMs;

    /**
     * 1.0.5 (B7): the per-phase cost of the last search frame, for the status line.
     *
     * <p>Refreshed at most once a second: the numbers change every 40 ms slice, and rewriting the
     * panel text that often is exactly the kind of jitter the player reads as "it flickers".
     */
    private static String timingSuffix() {
        if (!spirepilot.search.Limits.panelTiming()) {
            return "";
        }
        long now = System.currentTimeMillis();
        if (now - timingAtMs >= 1000L) {
            timingAtMs = now;
            timingText = String.format(java.util.Locale.ROOT,
                    " \u00b7 adv %.1f/repair %.1f/preview %.1f/hud %.1f/tick %.1f ms",
                    lastAdvanceUs / 1000.0, lastRepairUs / 1000.0,
                    lastPreviewUs / 1000.0, lastHudUs / 1000.0, lastTickUs / 1000.0);
        }
        return timingText;
    }

    private static void tickQuick() {
        tickQuick(QUICK_SLICE_MS);
    }

    /**
     * B200 audit P2-2: tickQuick's early exits used to drop the session object without clearing the
     * screen-replan flags or stopping autopilot. A screen replan still falls back to the B158 stop,
     * never a guess; a queued F8 restart is preserved.
     */
    private static void abortQuick(String why, Throwable error, boolean screenFallback) {
        boolean wasScreenReplan = quickScreenReplan;
        String sig = quickScreenSig;
        boolean cancelled = screenReplanCancelled;
        boolean restart = quickRestartRequested;
        boolean armForRestart = autoplayArmed;
        quick = null;
        quickBefore = null;
        quickRenderBefore = null;
        quickSkelBefore = null;
        quickStatics = null;
        quickView = null;
        quickCacheKey = null;
        quickHorizonText = "";
        quickRestartRequested = false;
        quickIsReplan = false;
        quickReason = null;
        quickScreenReplan = false;
        quickScreenSig = null;
        quickScreenReason = null;
        screenReplanCancelled = false;
        Gameplay.clearPreview();
        spirepilot.ui.FrameStats.finishSearch();
        World.forceRestore();
        if (error != null) {
            Log.error("quick search failed", error);
        }
        if (screenFallback && wasScreenReplan) {
            Gameplay.failScreenReplan(sig, cancelled ? "cancelled" : "search failed");
        } else {
            status = why;
        }
        if (restart && Gameplay.inFight()) {
            startQuickSolve(armForRestart);
        }
    }

    private static void tickQuick(long sliceMs) {
        if (quick == null) {
            return;
        }
        long tickStart = System.nanoTime();
        if (!Gameplay.inFight()) {
            Gameplay.abortQuick("战斗已结束，计算取消", null, false);
            return;
        }
        boolean done;
        long phaseStart = System.nanoTime();
        try {
            done = quick.advance(sliceMs);
        }
        catch (Throwable t) {
            Gameplay.abortQuick("计算失败: " + t, t, true);
            return;
        }
        Gameplay.lastAdvanceUs = (System.nanoTime() - phaseStart) / 1000L;
        phaseStart = System.nanoTime();
        // B59: a sandbox write to a static colour used to stay on screen until the search ended
        // (15s in the elite fight). Repairing between slices costs ~136 reflective reads.
        Gameplay.repairStaticsDuringSearch();
        Gameplay.lastRepairUs = (System.nanoTime() - phaseStart) / 1000L;
        if (!done) {
            long elapsed = now() - quickStartedAt;
            long cap = Math.max(1L, quick.budgetMs());
            phaseStart = System.nanoTime();
            Gameplay.refreshPreview(elapsed);
            Gameplay.lastPreviewUs = (System.nanoTime() - phaseStart) / 1000L;
            // P7b (user m00331): "which potion worldline is being searched now", appended to the
            // status line as well as the panel, so the player sees the tier move without opening it.
            String hint = quick.potionHint();
            hint = hint.isEmpty() ? "" : " \u00b7 " + hint;
            quickHorizonText = horizonText(quick);
            if (spirepilot.ui.DeepBudget.unlimited(cap)) {
                // No percentage without a denominator (P2-12): the moving worldline count is the
                // "it is still working" signal the player asked for.
                // m19420: same register as the panel rows -- "已算 N 秒" reads like a person,
                // "已用 Ns（不限）" reads like a form.
                status = "计算中 · " + statusHorizon(quick) + worldlineText(quick) + hint
                        + " · 已算 " + (elapsed / 1000) + " 秒";
            } else {
                int pct = (int)Math.min(95L, elapsed * 100L / cap);
                status = "计算中 " + pct + "%（未求解 " + (100 - pct) + "%） · "
                        + statusHorizon(quick) + worldlineText(quick) + hint;
            }
            String timing = Gameplay.timingSuffix();
            if (!timing.isEmpty()) {
                status = status + timing;
            }
            phaseStart = System.nanoTime();
            Gameplay.lastHudUs = (System.nanoTime() - phaseStart) / 1000L;
            Gameplay.lastTickUs = (System.nanoTime() - tickStart) / 1000L;
            return;
        }
        Gameplay.lastTickUs = (System.nanoTime() - tickStart) / 1000L;
        finishQuick();
    }

    /**
     * B115 (m00748): keep the "line the search is holding right now" row up to date.
     *
     * <p>Only runs while a search is in flight and only after {@link #previewAfterMs}; the row is
     * rebuilt only when the line actually changed, so a steady search costs no string work per slice.
     * The copy comes from the search tree, never from a replay: replaying every three seconds on the
     * render thread would stutter, and B114 showed a forced end turn is exactly where a replay is
     * expensive.
     */
    private static void refreshPreview(long elapsed) {
        if (quick == null || elapsed < previewAfterMs) {
            return;
        }
        List<Action> path = quick.previewPath();
        if (path == null || path.isEmpty()) {
            return;
        }
        // B121 (m02524): the preview is only ever a COMPLETE line. The player has said more than once
        // that a route stopping mid-fight is not a route ("我一直都强调要走完不要给我打一半的线"), so a
        // held node that has not won yet is a half line: show progress only and take down any preview
        // that was up (a cheaper branch can replace a winning line with a losing one).
        if (!quick.previewWin()) {
            if (previewLine != null || !previewRoute.isEmpty()) {
                Gameplay.clearPreview();
            }
            return;
        }
        StringBuilder sig = new StringBuilder();
        for (int i = 0; i < path.size(); ++i) {
            sig.append(path.get(i).label).append('\u0001');
        }
        String signature = sig.toString();
        if (signature.equals(previewSig)) {
            return;
        }
        previewSig = signature;
        previewHpLoss = quick.previewHpLoss();
        previewNetHpLoss = quick.previewNetHpLoss();
        buildPreviewRoute(path);
        // The strip below carries the actions; this row says what it is, how long the line is, and
        // (B118) what it is expected to cost -- the finished panel's "预计 -N HP" number.
        // m19410: "（仍在计算，未回放校验）" read like a log tag. Say the same thing as a sentence.
        previewLine = "暂定路线 · 还在算，没回放校验过 · " + path.size() + " 步"
                + hpPreviewText(previewNetHpLoss, previewHpLoss)
                + (previewRoute.size() < countPreviewRows(path)
                        ? " · 只显示前 " + previewRoute.size() + " 回合" : "");
    }

    /**
     * B118 (m01978): " · 预计 -N HP → 剩 M HP" for the previewed line, or " · 预计无伤" when it costs
     * nothing. Empty when the search holds no HP number yet. Mirrors the finished panel's wording
     * ("预计 -N HP" on the end-turn pill, 掉血 N in the headline).
     */
    private static String hpPreviewText(int netHp, int rawHp) {
        // B121 (m02524): the preview only publishes winning lines, so the cost shown here is the cost
        // of an actual route to the end of the fight -- never "what we have lost so far".
        // B173 (user m21300) printed the NET cost here. B175 (user m22661) takes the number back to
        // the real loss: the net also credits growth, and growth is priced richly enough (Lesson
        // Learned = 5 HP per upgraded card) that one 神化 turned a 3-HP Looter fight into
        // "预计无伤". The credit now only appears as a note and never changes the number or the word.
        // B173 correction (user m21803): the reward screen is NOT credited here. A fight that costs 6
        // HP and hands out 6-HP-worth of loot must still read as -6 HP, not 0 -- otherwise a line that
        // simply lost blood would look free. Rewards stay priced inside the score only (B164).
        if (netHp < 0 && rawHp < 0) {
            return "";
        }
        // B175 (user m22661): 无伤 must mean the line really loses no HP. The credited number is a
        // RANKING value -- it subtracts growth (a whole deck of upgrades from 神化 is worth dozens of
        // HP by the growth budgets) and the post-combat heal -- so a Looter fight that really took 3
        // HP read as "预计无伤（原始 3，成长/回血抵扣 45）". The player never got those 45 HP back.
        // The word and the number now come from the raw loss; the credit is only a note (m21803: a
        // line that loses blood must never read as free).
        int shown = rawHp >= 0 ? rawHp : Math.max(0, netHp);
        String note = shown > netHp && netHp >= 0
                ? "（成长/回血抵扣 " + (shown - Math.max(0, netHp)) + " 不计入掉血）" : "";
        if (shown == 0) {
            return " · 预计无伤" + note;
        }
        int hpNow = -1;
        try {
            if (com.megacrit.cardcrawl.dungeons.AbstractDungeon.player != null) {
                hpNow = com.megacrit.cardcrawl.dungeons.AbstractDungeon.player.currentHealth;
            }
        } catch (Throwable ignored) {
            // Outside a fight (a gate) there is no player; the number alone is still useful.
        }
        if (hpNow < 0) {
            return " · 预计 -" + shown + " HP" + note;
        }
        return " · 预计 -" + shown + " HP → 剩 " + Math.max(0, hpNow - shown) + " HP" + note;
    }

    /** Test hook for {@link #hpPreviewText}: the exact row the panel would print. */
    public static String hpPreviewTextForTest(int netHp, int rawHp) {
        return hpPreviewText(netHp, rawHp);
    }

    /**
     * The one line the collapsed panel keeps in 收起模式=极简 (player request 2026-11-30, Firetruck).
     *
     * <p>The STS2 solver's collapsed overlay drops its route rows and keeps one outcome row ("本局扣血
     * 已 X 预计 Y HP"); the player asked for the same thing here. The number is the one the route rows
     * already print ("HP 80 → 58"), taken from the held plan's raw loss -- not the credited loss,
     * which subtracts growth and would make a bleeding line read as free (B175). While a search is
     * still holding a tentative line, the preview's number is used and the word says 预计.
     *
     * <p>Empty when there is no number to show; the collapsed tab then falls back to its percentage.
     */
    public static String briefHpText() {
        int hpNow = currentHealthOrMinusOne();
        if (plan != null) {
            // 2.0.1 (user): the HP figure must say WHAT KIND of line it is. A win line is 可赢;
            // a rolling/partial line is 过渡 (the board will be re-solved); an escape is 撤离.
            String tag = plan.win ? "可赢" : (plan.escaped ? "撤离" : "过渡");
            if (!plan.win && !plan.escaped) {
                // Player report 2026-12-06: the collapsed 极简 tab is a numeric readout, so the
                // survival line must keep the original shape ("HP 71 → 62"), not turn into prose.
                // Its terminal HP is still wrong (the search stops at death); the honest span is
                // the CURRENT turn, which is the only part the plan can promise before the board
                // is re-solved.
                int end = currentTurnEndHp();
                if (hpNow < 0) {
                    return end < 0 ? "" : "HP " + end + "（过渡）";
                }
                if (end < 0) {
                    // The route is finished: there is no next turn to predict, so the tag would be
                    // stale. Keep the plain numeric readout (S343).
                    return "HP " + hpNow;
                }
                return hpNow == end ? "HP " + hpNow + "（无伤，过渡）"
                        : "HP " + hpNow + " → " + end + "（过渡）";
            }
            // The plan's own last number, not "live HP minus the plan's loss": the two agree on a
            // board that has not drifted, and using the plan's end keeps the line honest if the
            // player already paid part of the cost by hand (a self-damage card executed mid-plan).
            int end = planEndHp();
            if (hpNow >= 0 && end >= 0) {
                return hpNow == end ? "HP " + hpNow + "（无伤，" + tag + "）"
                        : "HP " + hpNow + " → " + end + "（" + tag + "）";
            }
            int loss = Math.max(0, plan.hpLoss);
            return (loss > 0 ? "掉血 " + loss : "无伤") + "（" + tag + "）";
        }
        if (previewActive() && previewHpLoss >= 0) {
            if (previewHpLoss == 0) {
                return hpNow < 0 ? "预计无伤" : "HP " + hpNow + "（预计无伤）";
            }
            return hpNow < 0 ? "预计 -" + previewHpLoss + " HP"
                    : "预计 HP " + hpNow + " → " + Math.max(0, hpNow - previewHpLoss);
        }
        return "";
    }

    /** Raw HP loss behind {@link #briefHpText()}: -1 unknown, 0 no damage, else the loss. */
    public static int briefHpLoss() {
        if (plan != null) {
            if (!plan.win && !plan.escaped) {
                // A survival line has no honest END HP to paint red; the current turn is real.
                int end = currentTurnEndHp();
                int hpNow = currentHealthOrMinusOne();
                if (end < 0 || hpNow < 0) {
                    return 0;
                }
                return Math.max(0, hpNow - end);
            }
            int end = planEndHp();
            int hpNow = currentHealthOrMinusOne();
            if (hpNow >= 0 && end >= 0) {
                return Math.max(0, hpNow - end);
            }
            return Math.max(0, plan.hpLoss);
        }
        return previewActive() && previewHpLoss >= 0 ? previewHpLoss : -1;
    }

    /**
     * The HP at the END of the current turn of the plan: from the cursor to that turn's end-turn
     * step (whose HP already includes the enemy turn). -1 when the plan is finished or has no
     * readable numbers.
     *
     * <p>For a non-winning line this is the only span the plan can honestly promise -- the rest of
     * a survival line is where the search stopped, not an outcome.
     */
    private static int currentTurnEndHp() {
        if (!Gameplay.hasPlan()) {
            return -1;
        }
        List<Solver.Step> steps = plan.plan;
        if (steps == null || steps.isEmpty()) {
            return -1;
        }
        int from = Math.max(0, Math.min(step, steps.size() - 1));
        Solver.Step first = steps.get(from);
        if (first == null) {
            return -1;
        }
        int turn = first.turn;
        int end = -1;
        for (int i = from; i < steps.size(); ++i) {
            Solver.Step s = steps.get(i);
            if (s == null || s.turn != turn) {
                break;
            }
            end = s.hp;
            if (s.action != null && s.action.isEndTurn()) {
                break;
            }
        }
        return end;
    }

    /** HP the held plan's last step leaves the player at, or -1 when there is no such number. */
    private static int planEndHp() {
        if (plan == null || plan.plan == null || plan.plan.isEmpty()) {
            return -1;
        }
        Solver.Step last = plan.plan.get(plan.plan.size() - 1);
        return last == null ? -1 : last.hp;
    }

    private static int currentHealthOrMinusOne() {
        try {
            if (com.megacrit.cardcrawl.dungeons.AbstractDungeon.player != null) {
                return com.megacrit.cardcrawl.dungeons.AbstractDungeon.player.currentHealth;
            }
        } catch (Throwable ignored) {
            // outside a fight there is no player; the number alone is still useful
        }
        return -1;
    }

    /** How many turn rows the whole path would need; used only for the "only the first N" note. */
    private static int countPreviewRows(List<Action> path) {
        int rows = 1;
        for (int i = 0; i < path.size(); ++i) {
            if (path.get(i).isEndTurn()) {
                ++rows;
            }
        }
        return rows;
    }

    /**
     * B117: turns the search's held line into the same turn-row strip the finished plan uses.
     *
     * <p>Rows are cut at end-turn actions and numbered forward from the turn the fight is in. The
     * pills carry the step index so the panel highlights and scrolls exactly like a real plan; a
     * click on one does nothing, because {@link #requestStep} refuses while {@link #plan} is null.
     */
    private static void buildPreviewRoute(List<Action> path) {
        previewRoute.clear();
        if (path == null || path.isEmpty()) {
            return;
        }
        int turn = 1;
        try {
            turn = Math.max(1, com.megacrit.cardcrawl.actions.GameActionManager.turn);
        } catch (Throwable ignored) {
            // A gate may call this outside a fight; the row numbers are cosmetic.
        }
        spirepilot.ui.RouteRow row = null;
        int current = turn;
        for (int i = 0; i < path.size(); ++i) {
            Action a = path.get(i);
            // B122 (user m02740): an action carries the turn it was taken in. When the fight ends a
            // turn by itself (TrancePower at the start of turn), the line jumps over that turn with
            // no action in it -- draw it as its own row instead of merging it into the next one.
            int before = a.turnBefore >= 0 ? a.turnBefore : current;
            if (before > current) {
                row = null;
                for (int t = current; t < before; ++t) {
                    if (!addSkippedRow(t)) {
                        return;
                    }
                }
                current = before;
            }
            if (row == null) {
                if (previewRoute.size() >= PREVIEW_ROWS) {
                    break;
                }
                row = new spirepilot.ui.RouteRow("第 " + current + " 回合", "");
                previewRoute.add(row);
            }
            row.add(a.label + autoPlaySuffix(a), i);
            int after = a.turnAfter >= 0 ? a.turnAfter : (a.isEndTurn() ? before + 1 : before);
            if (after > before) {
                row = null;
                for (int t = before + 1; t < after; ++t) {
                    if (!addSkippedRow(t)) {
                        return;
                    }
                }
                current = after;
            }
        }
    }

    /**
     * B122 (user m02740): one row for a turn the fight ended before the plan reached an action in
     * it. False when the strip is already full.
     */
    private static boolean addSkippedRow(int turn) {
        if (previewRoute.size() >= PREVIEW_ROWS) {
            return false;
        }
        spirepilot.ui.RouteRow auto = new spirepilot.ui.RouteRow("第 " + turn + " 回合", "自动结束");
        auto.add("结束回合（自动）", -1);
        previewRoute.add(auto);
        return true;
    }

    /**
     * B117: publishes the preview strip into the list the panel draws.
     *
     * <p>The panel reads {@link #route()} live, so the strip follows the search without a Hud call.
     * It is republished on every {@link #lines()} while a preview exists, which is one list copy.
     */
    private static void publishPreviewRoute() {
        route.clear();
        rowSteps.clear();
        route.addAll(previewRoute);
        for (int i = 0; i < previewRoute.size(); ++i) {
            rowSteps.add(previewRoute.get(i).steps.isEmpty() ? -1 : previewRoute.get(i).steps.get(0));
        }
    }

    /** B117: true while the panel is showing an unverified preview strip. */
    public static boolean previewActive() {
        return !previewRoute.isEmpty();
    }

    /** Probe hook (S177, B122): drives the preview strip from a hand-built line. */
    public static void setPreviewPathForTest(List<Action> path) {
        buildPreviewRoute(path);
        publishPreviewRoute();
    }

    /** Probe hook (S177, B122): the preview rows as the panel would draw them. */
    public static List<spirepilot.ui.RouteRow> previewRouteForTest() {
        return previewRoute;
    }


    /**
     * B121 (m02524): gate hook -- true when the held line behind the preview (or the row about to be
     * published) reaches victory, i.e. the preview is a whole route and not half a fight.
     */
    public static boolean previewWinForTest() {
        return quick != null && quick.previewWin();
    }

    /** B115/B117: drop the preview row and strip (a new search, the search ended, board changed). */
    private static void clearPreview() {
        previewLine = null;
        previewSig = null;
        previewHpLoss = -1;
        previewNetHpLoss = -1;
        previewRoute.clear();
        route.clear();
        rowSteps.clear();
    }

    /**
     * P2-11b: one wording for the counters, on the panel and in the status line. The first number
     * is every pass combined (what the player watched grow); the pass figure is only added when it
     * differs, so a simple fight still reads as one number.
     */
    public static String worldlineText(spirepilot.search.QuickSession job) {
        if (job == null) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        b.append("已查阅 ").append(job.nodes()).append(" 条世界线");
        int pass = job.passNodes();
        if (pass > 0 && pass != job.nodes()) {
            b.append("（本档 ").append(pass).append("）");
        }
        if (job.nodesPerSecond() > 0) {
            b.append("（").append(job.nodesPerSecond()).append(" 条/s）");
        }
        return b.toString();
    }

    /*
     * 1.0.0 (user m01050): the panel used to print only "beam=10 layers=4", which says nothing about
     * what the search is actually buying. Say the promise instead: how many turns ahead the search is
     * allowed to look, whether that promise had to be lowered to fit the budget, and how many whole
     * turns it has finished so far.
     */
    public static String horizonText(spirepilot.search.QuickSession job) {
        if (job == null) {
            return "";
        }
        return horizonText(job.horizonTurns(), job.horizonLimit(), job.turnsFinished());
    }

    /** True when there is a turn promise worth printing. Every live session has one now. */
    private static boolean hasHorizon(int turns, int limit, int finished) {
        // 1.0.1 (user): 0/0 used to mean "no promise to show"; it now means "to the end of the fight",
        // which is exactly what the player wants to read before the clock forces a narrower one.
        return true;
    }

    /** The same wording for the deep search (a portfolio session instead of a quick one). */
    public static String horizonText(spirepilot.search.Solver.PortfolioSession job) {
        if (job == null) {
            return "";
        }
        return horizonText(job.horizonTurns(), job.horizonLimit(), job.turnsFinished());
    }

    /** 20-cell bar, one wording for every progress row (was inline in two places). */
    public static String progressBar(int pct) {
        int filled = Math.max(0, Math.min(20, pct / 5));
        StringBuilder bar = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            bar.append(i < filled ? '\u2588' : '\u2591');
        }
        return bar.toString();
    }

    /** The one-glance version of {@link #horizonText} for the HUD status line. */
    public static String horizonShortText(spirepilot.search.QuickSession job) {
        if (job == null) {
            return "";
        }
        int turns = job.horizonTurns();
        if (!hasHorizon(turns, job.horizonLimit(), job.turnsFinished())) {
            return "";
        }
        if (turns <= 0) {
            return "推到战斗结束";
        }
        boolean lowered = job.horizonLimit() <= 0 || job.horizonLimit() > turns;
        return lowered
                ? "追求 " + turns + " 回合最优（已降档）"
                : "追求 " + turns + " 回合最优";
    }

    /** {@link #horizonShortText} plus its own separator, or nothing at all. */
    private static String statusHorizon(spirepilot.search.QuickSession job) {
        String t = horizonShortText(job);
        return t.isEmpty() ? "" : t + " · ";
    }

    /**
     * The title row's status word, in the player's language (m19410).
     *
     * <p>The row used to print the raw {@code status} field. Most of its values are already Chinese
     * sentences, but a few are internal tokens -- {@code "idle"} is the one a player actually saw,
     * as "Spire Pilot  [idle]". Anything that looks like an internal token is either translated
     * here or dropped: the log keeps the original.
     */
    private static String statusText(String status) {
        if (status == null || status.isEmpty()) {
            return "";
        }
        if ("idle".equals(status)) {
            return "待命";
        }
        if ("计算中…".equals(status)) {
            return "计算中";
        }
        if (status.indexOf("solve failed") >= 0) {
            return "计算出错，详情见日志";
        }
        return status;
    }

    private static String horizonText(int turns, int limit, int finished) {
        if (!hasHorizon(turns, limit, finished)) {
            return "";
        }
        // m19410: "追求 N 回合内预算最优解" was a specification sentence. The promise is the same
        // fact told plainly: how far ahead it is looking, and whether the clock has already taken
        // part of that away.
        if (turns <= 0) {
            return "会算到战斗结束 · 已走完 " + finished + " 回合";
        }
        StringBuilder b = new StringBuilder();
        b.append("只往前看 ").append(turns).append(" 回合");
        if (limit > 0 && turns < limit) {
            b.append("（时间不够，从 ").append(limit).append(" 回合缩到 ").append(turns).append("）");
        } else if (limit <= 0) {
            b.append("（时间不够，从算到底缩到 ").append(turns).append(" 回合）");
        } else if (finished > 0) {
            b.append(" · 已走完 ").append(finished).append(" 回合");
        }
        return b.toString();
    }

    /** B115: gate hook -- how long a search runs before the preview row appears (default 3s). */
    public static void setPreviewAfterMsForTest(int ms) {
        previewAfterMs = ms;
    }

    /** B119: gate seam -- elapsed ms of the running search on the pausable clock (-1 when none). */
    public static long quickElapsedForTest() {
        return quick == null ? -1L : now() - quickStartedAt;
    }

    /** B119: gate seam -- nodes expanded by the running search (-1 when none). */
    public static int quickNodesForTest() {
        return quick == null ? -1 : quick.nodes();
    }

    /** Drives the sliced search from a headless gate; returns true when it is finished. */
    public static boolean advanceQuickForTest(long sliceMs) {
        tickQuick(Math.max(4L, sliceMs));
        return quick == null;
    }

    /** Where two digests first part company ('|' separated fields), for the log line. */
    private static String firstDiff(String a, String b) {
        if (a == null || b == null) {
            return "expected=" + a + " actual=" + b;
        }
        int n = Math.min(a.length(), b.length());
        int i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        int from = Math.max(0, i - 40);
        int toA = Math.min(a.length(), i + 120);
        int toB = Math.min(b.length(), i + 120);
        return "firstDiff@" + i + " expected[" + a.substring(from, toA) + "] actual["
                + b.substring(from, toB) + "]";
    }

    /** B59: everything a search has to be audited against, captured in one place. */
    private static void beginSearchAudit(RenderState.Snap render) {
        quickRenderBefore = render;
        quickStatics = RenderState.captureStaticColorsOnly();
        quickSkelBefore = spirepilot.mirror.SkeletonFingerprint.capture();
        staticsRepaired = 0;
        staticsRepairReports = 0;
        spirepilot.search.Solver.resetGuards();
        spirepilot.ui.FrameStats.startSearch();
    }

    /** B59: put back any static colour the sandbox wrote, without waiting for the search to end. */
    private static void repairStaticsDuringSearch() {
        RenderState.StaticColors sc = quickStatics;
        if (sc == null) {
            return;
        }
        try {
            List<String> changed = RenderState.diffStatics(sc);
            if (changed.isEmpty()) {
                return;
            }
            int fixed = RenderState.repairStatics(sc);
            staticsRepaired += fixed;
            staticsRepairReports++;
            if (staticsRepairReports <= 3) {
                Log.warn("quick search: the search recoloured the screen (" + changed.size()
                        + " static colour(s)), repaired " + fixed + " mid-slice | " + firstName(changed, 4));
            }
        } catch (Throwable ignored) {
            // an audit must never break a search
        }
    }

    /** B59: did the search move a live skeleton? Names every creature that changed. */
    private static void noteSkeletonDiff(String phase, String before) {
        if (before == null) {
            return;
        }
        try {
            List<String> diffs = spirepilot.mirror.SkeletonFingerprint.diff(
                    before, spirepilot.mirror.SkeletonFingerprint.capture());
            // B192 (upstream 1.0.4 round 5): the live game advances its animation clock between the
            // two samples; that is not a sandbox write. Drop differences that only move `t=` and
            // keep every anim/pose/tint/skel difference.
            List<String> real = new ArrayList<String>();
            for (int i = 0; i < diffs.size(); i++) {
                if (!clockOnlySkeletonDiff(diffs.get(i))) {
                    real.add(diffs.get(i));
                }
            }
            if (real.isEmpty()) {
                Log.info(phase + " search: spine state unchanged"
                        + (diffs.isEmpty() ? "" : " (only animation clocks advanced)"));
                return;
            }
            Log.warn(phase + " search: SPINE STATE CHANGED by the search (" + real.size() + ") | "
                    + firstName(real, 3));
        } catch (Throwable ignored) {
            // an audit must never break a search
        }
    }

    /**
     * B192: true when two fingerprints differ only in the animation clock ({@code t=...}). The live
     * game keeps playing while the search runs, so the clock always moves; that must not be reported
     * as the sandbox writing the live spine.
     */
    private static boolean clockOnlySkeletonDiff(String diff) {
        int cut = diff.indexOf(" -> ");
        if (cut < 0) {
            return false;
        }
        return stripSkeletonClock(diff.substring(0, cut))
                .equals(stripSkeletonClock(diff.substring(cut + 4)));
    }

    private static String stripSkeletonClock(String line) {
        return line.replaceAll(" t=[^ ]+", " t=*");
    }

    /** First {@code n} entries of a diff list, joined for one log line. */
    private static String firstName(List<String> diffs, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < diffs.size() && i < n; i++) {
            if (i > 0) {
                b.append(" ; ");
            }
            b.append(diffs.get(i));
        }
        if (diffs.size() > n) {
            b.append(" ; +").append(diffs.size() - n).append(" more");
        }
        return b.toString();
    }

    /** B59: how many static colours the searches had to put back (0 is the healthy answer). */
    public static int staticsRepaired() {
        return staticsRepaired;
    }

    private static void finishQuick() {
        spirepilot.search.QuickSession job = quick;
        Solver.Result r = job == null ? null : job.result();
        long elapsed = now() - quickStartedAt;
        String before = quickBefore;
        RenderState.Snap renderBefore = quickRenderBefore;
        String skelBefore = quickSkelBefore;
        ViewState viewBefore = quickView;
        String key = quickCacheKey;
        boolean wasScreenReplan = quickScreenReplan;
        String screenSig = quickScreenSig;
        String screenReason = quickScreenReason;
        boolean screenCancelled = screenReplanCancelled;
        quickScreenReplan = false;
        quickScreenSig = null;
        quickScreenReason = null;
        screenReplanCancelled = false;
        lastHorizonText = quickHorizonText;
        quickHorizonText = "";
        quick = null;
        quickBefore = null;
        quickRenderBefore = null;
        quickSkelBefore = null;
        quickStatics = null;
        quickView = null;
        quickCacheKey = null;
        Gameplay.clearPreview();
        spirepilot.ui.FrameStats.finishSearch();
        // B51: an armed solve may be restarted from here (one press, one answer), so the intent has
        // to survive the bookkeeping below -- which clears it when the line is unusable.
        boolean armForRestart = autoplayArmed;
        World.forceRestore();
        // B197 (兼容实验模式): say how much of the fight was solved without other mods' listeners.
        // The count is per search because a per-node line would drown the log; zero stays silent,
        // and in the default mode nothing is muted so this line never appears.
        int hooksSkipped = spirepilot.mirror.HookQuiet.mutedCount() - quickHookMutedBefore;
        if (hooksSkipped > 0) {
            Log.info("sandbox: " + hooksSkipped + " BaseMod hook dispatch(es) not sent to other mods"
                    + " (兼容实验模式; their effects are not in this plan)");
        }
        if (r == null) {
            if (wasScreenReplan) {
                boolean screenRestart = quickRestartRequested;
                quickRestartRequested = false;
                Gameplay.failScreenReplan(screenSig, screenCancelled ? "cancelled" : "no result");
                if (screenRestart && Gameplay.inFight()) {
                    startQuickSolve(armForRestart);
                }
                return;
            }
            autoplayArmed = false;
            status = "计算没有结果";
            // B42: a press that arrived while this search wound down already asked for a new one.
            // Returning here dropped that press whenever the old search stopped before producing
            // anything, so the panel kept "计算没有结果" and no plan ever appeared.
            if (quickRestartRequested) {
                quickRestartRequested = false;
                startQuickSolve(armForRestart);
            }
            return;
        }
        String after = Digest.ofCurrent();
        String stableBefore = Digest.stable(before);
        String stableAfter = Digest.stable(after);
        if (before != null && !stableBefore.equals(stableAfter)) {
            autoplayArmed = false;
            status = "计算期间局面已变化，结果已丢弃；请重新点「计算」";
            Log.warn("quick search: LIVE STATE CHANGED DURING SEARCH | "
                    + firstDiff(stableBefore, stableAfter));
            return;
        }
        if (before != null && !before.equals(after)) {
            // Only the transient fields moved (the action-manager phase and queue counters, or a
            // dying monster's powers). B19/B41 settled that those never decide whether a plan was
            // right, so the answer is still good -- but say it, with the field, so a later log can
            // prove it instead of guessing (m16202-3: "计算完了却说没算出结果").
            Log.info("quick search: only transient fields moved, the result stands | "
                    + firstDiff(before, after));
        }
        renderRepairs = 0;
        renderRepairDetail = "";
        if (renderBefore != null) {
            List<String> diffs = RenderState.diff(renderBefore, RenderState.capture());
            if (!diffs.isEmpty()) {
                renderRepairs = RenderState.repair(renderBefore);
                renderRepairDetail = firstName(diffs, 5);
                Log.warn("quick search: render state changed, repaired " + renderRepairs
                        + " | " + renderRepairDetail);
            }
        }
        Gameplay.noteSkeletonDiff("quick", skelBefore);
        String viewFix = viewBefore == null ? "none" : viewBefore.restoreIfChanged();
        if (!"clean".equals(viewFix)) {
            viewRestore = viewFix;
            Log.warn("quick search: UI state changed, restored: " + viewRestore);
        } else {
            viewRestore = viewFix;
        }
        vfxSweep = VfxGuard.sweep();
        Cloner.EFFECT_CLONES.clear();
        if (!"clean".equals(vfxSweep)) {
            Log.warn("vfx guard after quick search: " + vfxSweep);
        }
        if (wasScreenReplan) {
            // B200: the search was rooted at a picker the plan never opened. It is usable only as the
            // answer to THAT screen; anything else is the old no-guess stop, with the screen untouched.
            boolean screenRestart = quickRestartRequested;
            quickRestartRequested = false;
            if (screenRestart) {
                // B42: F8 during a screen replan is still a request for a new solve; do not swallow it.
                Gameplay.failScreenReplan(screenSig, "restart requested");
                Gameplay.startQuickSolve(armForRestart);
                return;
            }
            if (screenCancelled || !autopilot) {
                Gameplay.failScreenReplan(screenSig, screenCancelled ? "cancelled" : "autopilot off");
                return;
            }
            if (!Gameplay.screenReplanFits(r, screenSig)) {
                Gameplay.failScreenReplan(screenSig, "the open screen no longer matches the answer");
                return;
            }
            screenReplanFailedSig = "";
            plan = r;
            planBuiltAt = now();
            step = 0;
            stepTarget = -1;
            pending = null;
            Gameplay.clearPendingChoice();
            drift = 0;
            lastRisk = null;
            lethalConfirmed = false;
            autopilotFailures = 0;
            Gameplay.resetAutoReplans();
            nextActionAtMs = 0L;
            Gameplay.syncMarkers();
            status = "这一屏计划里没有答案：已现场求解并接着自动（"
                    + spirepilot.search.PlanText.headline(r) + "）";
            stopNote = "";
            Log.info("screen replan: adopted " + r.summary() + " first=["
                    + r.plan.get(0).action.label + "] reason=" + screenReason + " | sig=" + screenSig);
            return;
        }
        boolean wasReplan = quickIsReplan;
        String replanReason = quickReason;
        quickIsReplan = false;
        quickReason = null;
        // B226 (upstream 1.0.22): only a COMPLETE answer may enter the plan cache. A stopped search
        // that produced a half line must not be re-adopted by autoplay or a drift replan and played
        // as if it were the whole fight. (A win counts even when the walk was cut after the kill.)
        if (key != null && (r.lineFinished || r.win)) {
            PlanCache.put(key, r);
        } else if (key != null) {
            Log.info("plan cache: not stored (" + (r.win ? "win" : "no win")
                    + ", lineFinished=" + r.lineFinished + ", reason=" + r.reason + ")");
        }
        plan = r;
        planBuiltAt = now();
        step = 0;
        drift = 0;
        lastRisk = null;
        lethalConfirmed = false;
        Gameplay.syncMarkers();
        if (!r.win && !r.escaped && ("time".equals(r.reason) || "nodes".equals(r.reason))) {
            status = "预算用尽，未算到胜利；可点「计算」再给一轮预算";
        } else if (!r.win && !r.escaped && spirepilot.search.Solver.deferredPhaseCapped()) {
            // B59: the parked-candidate pass was cut short on purpose -- say so instead of showing a
            // survival line as if the search had proved the fight lost.
            // The deep button is gone (B43) and asking for it was a dead end: the action that exists is
            // another full pass of 计算, which rebuilds the same parked list from the current position.
            status = spirepilot.search.PlanText.headline(r) + "；停车候选阶段被缩短（原因见上），可点「计算」再给一轮预算";
        } else {
            status = spirepilot.search.PlanText.headline(r);
        }
        if (wasReplan) {
            exhaustedReplans = 0;
            staleReplans = 0;
            boolean limited = "time".equals(r.reason) || "nodes".equals(r.reason);
            if (r.win || r.escaped) {
                status = replanReason + "：" + spirepilot.search.PlanText.headline(r);
            } else if (limited) {
                // A0 + B42: hitting a time/node limit is NOT proof the fight is lost. Never keep playing
                // the survival line as if it were the answer -- stop, say why, and let the player deepen.
                autopilot = false;
                status = replanReason + "：预算用尽仍未算到胜利（不代表打不过）；点「计算」再给一轮预算";
                // B195: these two stops keep the plan, so `status` alone never reached the panel.
                stopNote = status;
                Log.warn("replan search hit its limit without a win: the line shown is a survival line, autopilot stopped");
            } else {
                autopilot = false;
                status = replanReason + "：" + spirepilot.search.PlanText.headline(r) + "；走完就停";
                stopNote = status;
            }
        }
        // B51: the line is adopted -- if 自动出牌 asked for it, start playing now (a survival line
        // still asks for the usual confirmation press instead of being played silently).
        if (!wasReplan && autoplayArmed) {
            Gameplay.beginAutoplay(autoplayReason == null ? "自动出牌" : autoplayReason);
        }
        Log.info("solve: QUICK " + r.summary() + " ascension=" + AbstractDungeon.ascensionLevel);
        Log.info("slow steps: " + Solver.slowStepSummary());
        Log.info("plan : " + r.planText());
        Gameplay.logLoot(r);
        // B125 (m03996 #7): the sandbox keeps its own record of the beat it simulated.
        Log.info("trace: " + r.planTrace());
        Log.info("solve wall clock: " + elapsed + "ms (sliced)");
        if (quickRestartRequested) {
            quickRestartRequested = false;
            startQuickSolve(armForRestart);
        }
    }

    /**
     * m17581: a 计算 press that arrived while the turn was still resolving is kept, then started on the
     * first frame whose board is settled. One press still means one answer -- it just waits a beat.
     */
    private static void startQueuedSolve() {
        if (!solveQueued || quick != null || deep != null || pending != null) {
            return;
        }
        boolean picking = Gameplay.pickerWaiting();
        if (!Gameplay.inRoomCombat() || (!picking && com.megacrit.cardcrawl.dungeons.AbstractDungeon.isScreenUp)) {
            solveQueued = false;
            return;
        }
        // B162 (user m16041): while a pick screen waits, the board is frozen ON PURPOSE. That is the
        // state the search starts from -- it answers the screen as its first step.
        if (!Gameplay.engineSettled() && !picking) {
            return;
        }
        // m131408: settled is not the same as ready. A monster that has not chosen its move yet
        // makes the plan simulate an enemy turn that never happened, so wait for that too.
        if (!picking && Gameplay.solveWaitReason() != null) {
            return;
        }
        boolean arm = autoplayArmed;
        solveQueued = false;
        Log.info("solve queued: the board settled, starting the search the player asked for");
        Gameplay.startQuickSolve(arm);
    }

    /** B162: a pick screen is waiting for an answer -- the search may start from there. */
    public static boolean pickerWaiting() {
        try {
            return Driver.isAwaitingSelection();
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    /** Harness hook: is a 计算 press still waiting for the board to settle? */
    public static boolean solveQueuedForTest() {
        return solveQueued;
    }

    /** Deep-search node cap: settings.txt (deepNodes); 0 (the default) means no cap at all. */
    private static int deepNodes() {
        int nodes = 0;
        try {
            java.io.File f = new java.io.File(spirepilot.SolverMod.dir(), "settings.txt");
            if (f.isFile()) {
                List<String> cfg = java.nio.file.Files.readAllLines(f.toPath(),
                        java.nio.charset.StandardCharsets.UTF_8);
                for (int i = 0; i < cfg.size(); i++) {
                    String line = cfg.get(i).trim();
                    if (line.startsWith("deepNodes=")) {
                        nodes = Integer.parseInt(line.substring("deepNodes=".length()).trim());
                    }
                }
            }
        } catch (Throwable ignored) {
            // a bad settings file must never block the search
        }
        int clamped = Math.max(0, Math.min(spirepilot.ui.DeepBudget.MAX_NODES, nodes));
        return spirepilot.ui.DeepBudget.nodes(clamped);
    }

    /** Deep-search budget: settings.txt (deepSeconds); 0 (the default) means AUTO (1.0.8 C4). */
    private static long deepBudgetMs() {
        long seconds = 0L;
        try {
            java.io.File f = new java.io.File(spirepilot.SolverMod.dir(), "settings.txt");
            if (f.isFile()) {
                List<String> cfg = java.nio.file.Files.readAllLines(f.toPath(),
                        java.nio.charset.StandardCharsets.UTF_8);
                for (int i = 0; i < cfg.size(); i++) {
                    String line = cfg.get(i).trim();
                    if (line.startsWith("deepSeconds=")) {
                        seconds = Long.parseLong(line.substring("deepSeconds=".length()).trim());
                    }
                }
            }
        } catch (Throwable ignored) {
            // a bad settings file must never block the search
        }
        if (seconds < 0L) {
            // 1.0.15 (user): 自动 also fires the dynamic half: only this mode may extend its own
            // wait when the sandbox draws past the starting hand (see Session#noteHand).
            spirepilot.search.Limits.setAutoBudgetMode(true);
            // 1.0.8 (C7, user): 自动 -- size the wait from what is actually in front of the player,
            // not from the card count alone: every monster, every point of HP and every point of block.
            return autoBudgetMs();
        }
        spirepilot.search.Limits.setAutoBudgetMode(false);
        // 1.0.8 (C6, user): 0 means 无限. The panel offers 自动 自动(6/12/18/30/60s) 无限, so the wait
        // is the number the player picked instead of a formula they cannot see.
        // 1.0.15 (user report): verbatim -- 6s used to become 20s (a 10s floor, then the boss
        // factor). Scene scaling is 自动's job; a tier the player picked is a promise.
        return spirepilot.ui.DeepBudget.budgetMs(seconds);
    }

    /**
     * 1.0.8 (C7, user): the 自动 budget in ms.
     *
     * <p>4s + 2s per living monster + 1s per 40 points of remaining HP+block, clamped to 6..90s and
     * doubled in a boss room. HP and block are what actually makes a turn expensive -- a 4-monster
     * board with 300 effective HP gets several times the budget of a single 30 HP slime -- while the
     * card count barely moves the cost of one fork.
     */
    private static long autoBudgetMs() {
        int monsters = 1;
        int effectiveHp = 0;
        try {
            com.megacrit.cardcrawl.monsters.MonsterGroup group =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.getMonsters();
            if (group != null && group.monsters != null) {
                monsters = Math.max(1, group.monsters.size());
                for (int i = 0; i < group.monsters.size(); i++) {
                    com.megacrit.cardcrawl.monsters.AbstractMonster m = group.monsters.get(i);
                    if (m == null || m.isDeadOrEscaped()) {
                        continue;
                    }
                    effectiveHp += Math.max(0, m.currentHealth) + Math.max(0, m.currentBlock);
                }
            }
        } catch (Throwable ignored) {
            // the panel must never fail because a board could not be measured
        }
        long seconds = 4L + 2L * monsters + (effectiveHp + 39L) / 40L;
        // 1.0.15 (user): the actions a turn can hold are a cost too -- each one more fork at every
        // layer. Actions, not hand size: a "draw one when you play one" character keeps a hand of 5
        // while a turn chains through a dozen cards. 0.5s per action above five, capped at +6s.
        int actions = 5;
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p != null && p.hand != null) {
                actions = p.hand.size() + Math.max(0, p.cardsPlayedThisTurn);
            }
        } catch (Throwable ignored) {
            // the panel must never fail because a board could not be measured
        }
        if (actions > 5) {
            seconds += Math.min(6L, (actions - 5) / 2);
        }
        seconds = Math.max(6L, Math.min(96L, seconds));
        if (spirepilot.ui.DeepBudget.inBossRoom()) {
            seconds = Math.min(180L, seconds * spirepilot.ui.DeepBudget.BOSS_SECONDS_FACTOR);
        }
        return seconds * 1000L;
    }

    /** "300s" or "不限" for a resolved time budget -- one wording for panel and log (P2-12). */
    public static String budgetText(long budgetMs) {
        return spirepilot.ui.DeepBudget.unlimited(budgetMs) ? "不限" : (budgetMs / 1000) + "s";
    }

    /** Effective deep-search budget for the room the player is in (Boss rooms double it). */
    public static long effectiveDeepBudgetMs() {
        return deepBudgetMs();
    }

    /** Effective node cap for the room the player is in (Boss rooms double it). */
    public static int effectiveDeepNodes() {
        return deepNodes();
    }

    public static void tick() {
        spirepilot.ui.FrameStats.tick();
        // A frame that starts inside someone else's sandbox window (the probe harness installs a
        // world, then drives a frame) cannot be blamed for what that window still holds.
        boolean frameBeganClean = !spirepilot.drive.Driver.isInstalled();
        try {
            // B119 (m02060): the pause menu freezes the game, so it freezes us too. Nothing below
            // runs while it is up -- no slice is spent, nothing is executed, no timer advances.
            if (Gameplay.pauseMenuUp()) {
                Gameplay.pauseForMenu();
                return;
            }
            if (paused) {
                Gameplay.resumeFromMenu();
            }
            // A deep search owns the game thread in SMALL slices; while it runs nothing else may
            // expand, because a slice aliases the live statics.
            if (deep != null) {
                tickDeep();
                return;
            }
            // P2-9: the F8 solve advances here instead of freezing the frame.
            if (quick != null) {
                tickQuick();
                return;
            }
            if (World.anyInstalled()) {
                World.forceRestore();
            }
            // P3: the only out-of-combat action the mode may take. A no-op unless both the advice
            // switch and the (default-off) auto switch are on.
            Gameplay.maybeAutoCardReward();
            // B52: a rebuilt dungeon invalidates every static we keep; checked here so it can never
            // see an installed sandbox copy.
            Gameplay.detectWorldSwitch();
            Gameplay.pollPending();
            // m16202-5: a screen whose step already finished (a potion's pick opens one action
            // later) still has to be answered -- but only from the plan, never by guessing.
            Gameplay.answerLatentSelection();
            Gameplay.startQueuedSolve();
            // Measure the end turn while it is still the next step: the panel warns BEFORE the
            // press, on a settled board, once per end-turn step (the result is cached).
            if (quick == null && pending == null && plan != null && Gameplay.engineSettled()) {
                Gameplay.predictCursorRisk();
            }
            if (stepTarget > step && pending == null && !autopilot && plan != null) {
                Gameplay.executeStepInternal();
            } else if (stepTarget >= 0 && step >= stepTarget) {
                stepTarget = -1;
            }
            boolean inRoomCombat = Gameplay.inRoomCombat();
            boolean combatOver = inRoomCombat && Driver.combatOver();
            overFrames = combatOver ? ++overFrames : 0;
            // A finished fight keeps the panel "in combat" for a few frames so the last step can settle.
            boolean rawActive = inRoomCombat && (!combatOver || overFrames < 20);
            // B211: leaving needs BOTH >=6 frames and >=250 ms of not-in-combat. The counters reset
            // only on a raw in-combat frame (the 1.0.11 latch), so a transient false frame cannot
            // make the panel oscillate; once we decide the fight is over it stays over.
            if (rawActive) {
                idleFrames = 0;
                idleSinceMs = 0L;
            } else {
                if (idleFrames == 0) {
                    idleSinceMs = now();
                }
                ++idleFrames;
            }
            boolean left = idleFrames >= 6 && now() - idleSinceMs >= 250L;
            boolean active = rawActive || (inCombat && !left);
            // B211: autoplay follows the RAW fight state, not the debounced panel state. During the
            // 250 ms after a win it must not try to execute the next planned step.
            Gameplay.maybeAutopilot(rawActive);
            if (active != inCombat) {
                inCombat = active;
                if (active) {
                    // A preview belongs to the map; entering a fight drops its world and cache.
                    spirepilot.venture.PreviewSession.dispose();
                    // B219 (upstream 1.0.19): remember the boss group of this fight, so the A20
                    // act-3 double boss ends at the first kill instead of simulating the second.
                    spirepilot.search.BossSplit.noteFightStart();
                    Object roomNow = Gameplay.roomNow();
                    boolean sameRoom = roomNow != null && roomNow == roomSeen;
                    roomSeen = roomNow;
                    if (sameRoom) {
                        // B211: the same room flickering back into combat is not a new fight; the
                        // route and its result stay on the panel.
                        Log.info("combat re-detected in the same room: the route stays (plan kept)");
                    } else {
                        plan = null;
                        step = 0;
                        stepTarget = -1;
                        status = "idle";
                        stopNote = "";
                        hintShown = false;
                        // B147: the divergence replan allowance is per COMBAT -- a new fight starts
                        // with a fresh one, so one bad simulation cannot eat the next fight's.
                        origin = ContentOrigin.inspect();
                        Gameplay.noteCalibrationFightStart();
                        // Latch the long-lived setting at the new-combat boundary. Turning it on
                        // mid-fight must not trigger until the NEXT fight; a same-room flicker above
                        // keeps this untouched.
                        autoStartTriggeredThisCombat = false;
                        autoStartPendingThisCombat = AutoStart.enabled();
                        Log.info("combat detected: the 计算 button solves it | " + origin.describe());
                    }
                } else {
                    // B211: the winning frame must not throw the route away. Keep the plan/result and
                    // say how the fight ended; the route is cleared when the ROOM changes below.
                    int total = plan == null || plan.plan == null ? 0 : plan.plan.size();
                    status = "本场已结束（" + Gameplay.fightOutcome() + "）"
                            + (total > 0 ? " · 路线 " + Math.min(step, total) + "/" + total + " 步" : "");
                    stopNote = "";
                    hintShown = false;
                    pending = null;
                    autopilot = false;
                    autoStartPendingThisCombat = false;
                    autoStartTriggeredThisCombat = false;
                    lastRisk = null;
                    lethalConfirmed = false;
                    overFrames = 0;
                    Hud.markStep(-1, -1, false);
                    // P3-A: a prediction is about a board in the fight that just ended. Keeping it
                    // would let a later fight inherit an answer about a different one.
                    Prefetch.drop();
                    // P2: resolve the armed prediction against this fight, before anything else can
                    // move the board (hp, deck, act) it was made for.
                    Gameplay.noteCalibrationFightEnd();
                    // Map advice: remember what this room kind actually cost (turns + solve ms).
                    Gameplay.noteMapCost(
                            Gameplay.roomKind(AbstractDungeon.getCurrRoom()), plan);
                    Log.info("fight over: the route stays on the panel | " + status);
                }
            }
            if (!inCombat) {
                // B211: clear the route only when the ROOM changes (reward/map/next fight), not when
                // the combat phase flips. A null room for a few frames is not a change.
                Object roomNow = Gameplay.roomNow();
                if (roomNow != null && roomSeen != null && roomNow != roomSeen && plan != null) {
                    plan = null;
                    step = 0;
                    stepTarget = -1;
                    status = "idle";
                    pending = null;
                    Gameplay.clearPendingChoice();
                }
                roomSeen = roomNow;
            }
            Gameplay.maybeAutoStartCombat(rawActive);
            if (inCombat && plan == null && !hintShown) {
                hintShown = true;
            }
        }
        catch (Throwable ignored) {
            // a failing tick must never break the game loop
        }
        finally {
            // B48 (m14700): the marker layer only draws while the solver is idle. Early returns above
            // (a running slice search, a tracked deep search) must not leave it looking idle.
            spirepilot.ui.Hud.setBusy(deep != null || quick != null || pending != null);
            // m21115-2: the boxes follow 自动出牌, not the plan. A plan made by the button is a plan
            // nobody is playing yet, so it gets no markers on the board.
            spirepilot.ui.Hud.setAutopilotMarkers(autopilot);
            // B59: the borrowed frame delta must be back by now. If it is not, every animation in
            // the live game is running at SIM_DELTA per frame -- take it back and say so.
            if (frameBeganClean) {
                spirepilot.drive.Driver.verifyReleased("the end of a frame");
            }
        }
    }

    /**
     * True when the shown plan describes an earlier turn than the live fight.
     *
     * <p>This is exactly what happens when the player ends the turn by hand after a plan was
     * computed: the remaining steps were searched on a board that no longer exists, so executing
     * them plays a card with the wrong energy or ends the fresh turn immediately.
     */
    public static boolean planIsStale() {
        if (!Gameplay.hasPlan()) {
            return false;
        }
        try {
            int from = Math.max(0, Gameplay.step);
            List<Solver.Step> steps = Gameplay.plan.plan;
            if (from >= steps.size()) {
                return false;
            }
            int live = GameActionManager.turn;
            Solver.Step current = steps.get(from);
            // Without a step of ours in flight, the only way the turn moved is the player pressing
            // End Turn: every remaining step then belongs to a board that no longer exists.
            if (pending == null) {
                return current != null && current.turn < live;
            }
            // B126 (user m04653): while OUR step is still settling, a step from an earlier turn is
            // not proof the plan is dead. The fight skips turns by itself (TrancePower presses End
            // Turn at the start of a turn, one stack per skipped turn) and the pending step belongs
            // to the turn BEFORE the skip. The plan survives as long as some remaining step still
            // STARTS in the live turn or a later one. (Start, not turnAfter: an end-turn step
            // legitimately reaches the next turn, so turnAfter would keep a dead plan alive.)
            for (int i = from; i < steps.size(); ++i) {
                Solver.Step s = steps.get(i);
                if (s != null && s.turn >= live) {
                    return false;
                }
            }
            return current != null && current.turn < live;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * B40: after a plan runs out, is it worth searching again? A WIN line that ran out early (a slime
     * split, the board moved on) is; a survival line ("no win found, deepest playable line") is not,
     * because replaying it to the end and searching again only produced a different, longer line a few
     * seconds later -- which the player reads as the plan changing by itself.
     */
    public static boolean shouldReplanAfterExhaustion(Solver.Result finished) {
        return finished == null || finished.win || finished.escaped;
    }

    /**
     * True when the first step of a freshly built plan belongs to the live turn or a later one (B40).
     * A plan that starts in an earlier turn is dropped by {@link #dropStalePlan()} on its first frame,
     * which used to trigger another search immediately.
     */
    public static boolean startsInLiveTurn(Solver.Result r, int liveTurn) {
        try {
            if (r == null || r.plan == null || r.plan.isEmpty()) {
                return false;
            }
            return r.plan.get(0).turn >= liveTurn;
        }
        catch (Throwable ignored) {
            return true;
        }
    }

    /** Throw away a plan that no longer matches the live turn. True when one was dropped. */
    private static boolean dropStalePlan() {
        if (!Gameplay.planIsStale()) {
            return false;
        }
        int belongsTo = -1;
        try {
            belongsTo = Gameplay.plan.plan.get(Gameplay.step).turn;
        }
        catch (Throwable ignored) {
            // The stale-plan log is diagnostic: a plan that lost its step array must still produce a
            // line (belongsTo stays -1) instead of an exception inside the frame loop.
        }
        long age = Gameplay.planBuiltAt <= 0L ? -1L : now() - Gameplay.planBuiltAt;
        Log.info("plan stale: step " + (Gameplay.step + 1) + " belongs to turn " + belongsTo
                + ", live turn " + GameActionManager.turn + "; dropping it (plan age " + age + "ms)");
        if (age >= 0L && age < 1500L) {
            // Two very different causes land here, so the line names both: the player ended the turn
            // by hand (normal, B35), or the plan was built while a turn was still resolving (the B40
            // bug -- the settle guards are what keep this from happening).
            Log.warn("plan went stale " + age + "ms after it was built: the turn moved under it (a hand end-turn, or a plan built mid-turn)");
        }
        Gameplay.plan = null;
        Gameplay.step = 0;
        Gameplay.stepTarget = 0;
        return true;
    }

    /**
     * 2.0.27: fire the existing 自动出牌 flow once for a new combat when the long-lived
     * {@link AutoStart} preference is on.
     *
     * <p>Deliberately calls {@link #startQuickSolve(boolean)} rather than the toggle API: that
     * entry already owns the busy/intent queue (`solveQueued` / `intentWait`) and the
     * `autoplayArmed -> beginAutoplay` path. `autoStartTriggeredThisCombat` is set before the call
     * and is never cleared by a manual stop, so a player who stops cannot be restarted by the next
     * frame; only a genuinely new combat resets it.
     */
    private static void maybeAutoStartCombat(boolean rawActive) {
        if (!autoStartPendingThisCombat || autoStartTriggeredThisCombat) {
            return;
        }
        if (!AutoStart.enabled()) {
            autoStartPendingThisCombat = false;
            return;
        }
        if (!rawActive || !Gameplay.inFight() || !Gameplay.engineSettled()) {
            return;
        }
        if (autopilot || autoplayArmed || quick != null || deep != null
                || pending != null || solveQueued) {
            autoStartTriggeredThisCombat = true;
            autoStartPendingThisCombat = false;
            Log.info("auto-start: skipped because a search or autoplay task is already active");
            return;
        }
        autoStartTriggeredThisCombat = true;
        autoStartPendingThisCombat = false;
        autoplayReason = "开战自动启动";
        Log.info("auto-start: starting the existing autoplay flow for a new combat");
        Gameplay.startQuickSolve(true);
    }

    private static void maybeAutopilot(boolean fightActive) {
        if (!autopilot || pending != null) {
            return;
        }
        // B200 audit P1: answerLatentSelection starts a screen replan and leaves autopilot on;
        // this same tick must not execute the old plan while the search owns the statics.
        if (quick != null) {
            return;
        }
        // P0 (execution audit): the live board stopped matching this plan. Never walk the rest of
        // it. 全自动 re-solves the live board (bounded by the existing no-progress brake); 半自动
        // stops and hands control back. A new plan is a different Result, so this clears by identity.
        if (plan != null && divergedPlan == plan) {
            Gameplay.recoverDivergedPlan();
            return;
        }
        // B219 (upstream 1.0.19): the first boss of an A20 act-3 pair is down. Stop autoplay and
        // wait for the second boss; the next 计算 solves it as its own fight.
        if (spirepilot.search.BossSplit.reached()) {
            Gameplay.stopAutopilot("双 BOSS：第一只已击杀，等第二只上场后点「计算」");
            return;
        }
        if (Gameplay.dropStalePlan()) {
            if (++staleReplans > 5) {
                Gameplay.stopAutopilot("计划连续落在旧回合并被丢弃 5 次；请点「计算」重算");
                return;
            }
            // m16202-2: no silent recompute. The plan belongs to a turn that already passed, which
            // means the live board moved without us -- stop and let the player decide.
            Gameplay.stopAutopilot("计划属于上一回合（你先结束了回合），自动出牌已停止；点「计算」重算");
            return;
        }
        if (!Gameplay.hasPlan()) {
            // 2.0.11 (S212): a step that already ran may still owe its screen an answer -- the
            // picker opens a few frames after the card. The plan having run out is not a reason to
            // drop that answer: the selection branch below consumes it, and only then does the walk
            // stop. Without this the held answer sat in pendingChoice while the autopilot stopped
            // with "路线已走完", which is exactly the "answer expired" symptom B158 removed.
            if (spirepilot.drive.Driver.isAwaitingSelection() && Gameplay.choiceScreenCount() > 0) {
                long waitNow = now();
                if (exhaustedSelectionSinceMs == 0L) {
                    exhaustedSelectionSinceMs = waitNow;
                }
                if (waitNow - exhaustedSelectionSinceMs < EXHAUSTED_SELECTION_MAX_MS) {
                    return;
                }
                // 2.0.15 audit (S387): the held answer does not fit the open screen, so nothing will
                // ever consume it. Stop with a reason and leave the screen to the player instead of
                // sitting here with the autopilot on and no plan.
                exhaustedSelectionSinceMs = 0L;
                Gameplay.stopAutopilot(
                        "计划已走完，选牌屏里的计划答案用不上；请你选，选完点「自动」继续");
                return;
            }
            exhaustedSelectionSinceMs = 0L;
            // m16202-2: 计算完就冻结。A plan that ran out is done, win line or not: searching again
            // on our own is exactly what read as "打几个回合它又自己算了一次". The player's 计算 is the
            // only thing that starts a new route now.
            //
            // 1.1.0 (user m06672): 半自动 keeps that promise. 全自动 is the opposite request -- "打完这
            // 场" -- so there the route running out is the signal to solve the board that is now live
            // and keep playing. The two modes differ ONLY here: everything below (settle guard, pace,
            // failure counter) is shared, so 全自动 cannot act on a half-resolved board.
            if (autoMode != MODE_FULL) {
                Gameplay.stopAutopilot("路线已走完（不代表打不过）；点「计算」可以再算一条");
                return;
            }
            if (++autoReplans > FULL_AUTO_MAX_REPLANS) {
                Gameplay.stopAutopilot("全自动：连续 " + autoReplans + " 次重算没有推进，已停下；点「计算」可以再试");
                return;
            }
            if (Gameplay.solveAgainForAutoplay("全自动")) {
                return;
            }
            Gameplay.stopAutopilot("全自动：无法在当前局面重算（不在战斗中或棋盘未稳定）");
            return;
        }
        if (!fightActive) {
            autopilot = false;
            status = "\u6218\u6597\u7ed3\u675f";
            return;
        }
        // Idle frames while the engine resolves an action are NOT failures. Counting them as such
        // stopped autopilot with "engine busy 31 times" and refreshed the panel every frame, which
        // is its own stutter.
        if (!Gameplay.engineSettled() && !Gameplay.plannedAnswerForOpenScreen()) {
            return;
        }
        // P2-14: one beat per action. The frame loop only compares the clock -- it never sleeps --
        // so the game keeps rendering at full speed while the plan waits for its next turn.
        if (!AutoPace.due(now(), nextActionAtMs)) {
            // P3-A (user m07004): this is dead time the player already accepted, so it is where the
            // board the plan is about to walk into gets solved. See prefetchDuringPace().
            Gameplay.prefetchDuringPace();
            return;
        }
        if (!Gameplay.executeStepInternal()) {
            if (++autopilotFailures > 30) {
                Gameplay.stopAutopilot("\u81ea\u52a8\u6267\u884c\u8fde\u7eed\u5931\u8d25 " + autopilotFailures + " \u6b21\uff1a" + status);
            }
            return;
        }
        autopilotFailures = 0;
        // A step actually landed, so the board moved: 全自动's "no progress" brake starts over.
        Gameplay.resetAutoReplans();
        nextActionAtMs = AutoPace.nextAt(now(), AutoPace.delayMs());
    }

    /**
     * P2-14: how long autoplay still has to wait before its next action, 0 when it may act now.
     * Exposed for the panel/watchdog line only.
     */
    public static long paceWaitMs() {
        if (!autopilot) {
            return 0L;
        }
        long now = now();
        return AutoPace.due(now, nextActionAtMs) ? 0L : nextActionAtMs - now;
    }

    /**
     * P3-A (user m07004): spend the pace wait solving the board the plan is about to walk into.
     *
     * <p>The search cannot be threaded -- {@code World.install()} swaps JVM-global statics, so two
     * searches are two definitions of the same variable. What CAN overlap is a search and the
     * autopilot's own beat: with one or two steps left in the plan, the board those steps lead to
     * is already known, and the next thing the autopilot does is ask for exactly that board.
     *
     * <p>So the wait frames drive {@link spirepilot.search.Prefetch}, and when the plan runs out
     * the answer is already there. Adoption is gated on the digest, so a prediction for a board the
     * game did not actually produce is thrown away and the live path runs unchanged -- this only
     * ever removes a search, never changes an answer.
     *
     * <p>Nothing here is allowed to disturb the live path: no plan, a running search, or any
     * failure simply means "solve it the old way".
     */
    private static void prefetchDuringPace() {
        try {
            // The live path always wins: a real search owns the statics, so a prediction cannot run
            // beside it and must not be left behind pretending it is still current. A finished
            // prediction is dropped too -- it still holds a World fork, and nobody will ask for it
            // once the autopilot is off (a manual 计算 sets ignoreCacheOnce and ignores it anyway).
            if (quick != null || deep != null || !autopilot) {
                if (Prefetch.busy() || Prefetch.hasReady()) {
                    Prefetch.drop();
                }
                return;
            }
            if (plan == null || plan.plan == null) {
                if (Prefetch.busy() || Prefetch.hasReady()) {
                    Prefetch.drop();
                }
                return;
            }
            ArrayList<Action> remaining = new ArrayList<Action>();
            for (int i = step; i < plan.plan.size(); i++) {
                Solver.Step s = plan.plan.get(i);
                if (s != null && s.action != null) {
                    remaining.add(s.action);
                }
            }
            if (Prefetch.busy() || Prefetch.hasReady()) {
                // A drift replan or a stale drop replaced the plan: what was predicted is no longer
                // where the player is heading, so it is worthless rather than merely uncertain.
                if (!Prefetch.stillApplies(remaining)) {
                    Log.info("prefetch: the plan moved on, the prediction no longer applies");
                    Prefetch.drop();
                    return;
                }
            }
            if (Prefetch.busy()) {
                Prefetch.tick(QUICK_SLICE_MS);
                return;
            }
            if (Prefetch.hasReady()) {
                return;
            }
            if (remaining.isEmpty() || remaining.size() > Prefetch.TAIL_MAX_STEPS) {
                return;
            }
            if (!Gameplay.inFight()) {
                return;
            }
            Prefetch.begin(World.captureLive(), remaining, quickBudget(), quickNarrowDeep());
        }
        catch (Throwable t) {
            Log.warn("prefetch: skipped this frame (" + t + ")");
            Prefetch.drop();
        }
    }

    private static boolean inRoomCombat() {
        try {
            if (AbstractDungeon.player == null) {
                return false;
            }
            AbstractRoom abstractRoom = AbstractDungeon.getCurrRoom();
            return abstractRoom != null && abstractRoom.phase == AbstractRoom.RoomPhase.COMBAT && abstractRoom.monsters != null && !abstractRoom.isBattleOver;
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    private static boolean inFight() {
        return Gameplay.inRoomCombat() && !Driver.combatOver();
    }

    /**
     * B209 (upstream 1.0.8): true when the open selection screen has been up for the configured
     * beat. First sight of a screen starts its clock; answering resets it, so each screen in a chain
     * waits on its own.
     */
    private static boolean selectionBeatDue() {
        Driver.SelectionKind kind = Driver.selectionKind();
        if (kind == null || kind == Driver.SelectionKind.NONE) {
            selectionOpenAt = 0L;
            selectionSig = null;
            // 1.8.3 (audit): the screen is gone, so a "filled, waiting to be taken" latch from it is
            // stale. Left set, the NEXT screen's mismatch would be reported as "选牌中：等这一步结算"
            // and never reach the mismatch/replan branch.
            if (Driver.selectionRetrying()) {
                Driver.clearSelectionRetry();
            }
            return false;
        }
        String sig = kind.name() + '|' + Driver.namesOf(Driver.selectionCandidates());
        if (!sig.equals(selectionSig)) {
            // A different screen (or a different offer set) owns a different fill; the previous
            // latch must not gate this attempt.
            if (selectionSig != null && Driver.selectionRetrying()) {
                Driver.clearSelectionRetry();
            }
            selectionSig = sig;
            selectionOpenAt = now();
        }
        return now() - selectionOpenAt >= spirepilot.ui.AutoPace.selectMinOpenMs();
    }

    /** B209: the screen was answered; the next screen (if any) starts a new beat. */
    private static void selectionAnswered() {
        selectionOpenAt = 0L;
        selectionSig = null;
    }

    /** B211: the room instance, or null when the engine is between rooms. */
    private static Object roomNow() {
        try {
            return com.megacrit.cardcrawl.dungeons.AbstractDungeon.getCurrRoom();
        } catch (Throwable t) {
            return null;
        }
    }

    /** B211: what the ending panel should say (win / loss / left the fight). */
    private static String fightOutcome() {
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p == null || p.currentHealth <= 0) {
                return "失败";
            }
            com.megacrit.cardcrawl.monsters.MonsterGroup g =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.getMonsters();
            if (g != null && g.monsters != null) {
                for (int i = 0; i < g.monsters.size(); i++) {
                    com.megacrit.cardcrawl.monsters.AbstractMonster m = g.monsters.get(i);
                    if (m != null && !m.isDying && !m.isDeadOrEscaped()) {
                        return "已离开战斗";
                    }
                }
            }
            return "胜利";
        } catch (Throwable t) {
            return "已结束";
        }
    }

    public static void reset() {
        exhaustedSelectionSinceMs = 0L;
        // A new run/gate has its own room-cost history; stale averages must not leak into it.
        MAP_TURNS.clear();
        MAP_MS.clear();
        spirepilot.venture.PreviewSession.dispose();
        // A running search belongs to the fight being forgotten. Cancelling it here keeps a late
        // finishQuick() from adopting a plan for a board that is gone: a gate that reset right
        // before its own solve read the old search's "计算没有结果" instead of starting clean, which
        // is how the S114 pair failed whenever the preceding gate left a search in flight.
        if (quick != null) {
            quick.requestStop();
            quick = null;
            quickBefore = null;
            quickRenderBefore = null;
            quickSkelBefore = null;
            quickStatics = null;
            quickView = null;
            quickCacheKey = null;
            Gameplay.clearPreview();
            spirepilot.ui.FrameStats.finishSearch();
            World.forceRestore();
        }
        // B200 audit P2-1: these also outlive a quick session that tickQuick dropped on an error
        // exit, so they are cleared whether or not a session object is still present.
        quickHorizonText = "";
        quickRestartRequested = false;
        quickIsReplan = false;
        quickReason = null;
        quickScreenReplan = false;
        quickScreenSig = null;
        quickScreenReason = null;
        screenReplanCancelled = false;
        screenReplanFailedSig = "";
        if (deep != null) {
            deep.requestStop();
            deep = null;
            deepBefore = null;
            deepRenderBefore = null;
            deepSkelBefore = null;
            deepView = null;
            spirepilot.ui.FrameStats.finishSearch();
            World.forceRestore();
        }
        plan = null;
        planBuiltAt = -1L;
        step = 0;
        stopNote = "";
        quietStopPlan = null;
        losingAckPlan = null;
        quietReplans = 0;
        quietReplanTurn = -1;
        // P3-A: reset is "forget everything about this fight", and a prediction is part of it.
        Prefetch.drop();
        // B119: a new fight starts with a clean clock (the menu state itself is the game's).
        paused = false;
        pausedSinceMs = 0L;
        pausedTotalMs = 0L;
        Gameplay.clearPreview();
        status = "idle";
        drift = 0;
        pending = null;
        Gameplay.clearPendingChoice();
        lastActionAtMs = 0L;
        Driver.clearSelectionRetry();
        latentLogged = "";
        cardScreenLogged = "";
        autopilot = false;
        autoplayArmed = false;
        solveQueued = false;
        autoStartPendingThisCombat = false;
        autoStartTriggeredThisCombat = false;
        intentWaitSince = 0L;
        intentWaitExpired = false;
        staleReplans = 0;
        verified = 0;
        lethalConfirmed = false;
        weakConfirmed = false;
        lastRisk = null;
        riskPlan = null;
        riskStep = -1;
        riskTurn = -1;
        riskHp = -1;
        // P2-27: the text caches belong to a plan that no longer exists.
        spirepilot.ui.Panel.clearCaches();
    }

    /**
     * B52 (m15336-3): did the dungeon get rebuilt under us (save &amp; load / 快速SL)?
     *
     * <p>Quick Restart's SL calls {@code AbstractDungeon.reset()} and reloads the save, which replaces
     * the whole dungeon object tree. The plan, the tracked step, the autopilot flag and the arming
     * flag are our own statics: they survived, so after a load the mod kept executing a plan for the
     * old board, or started a full-budget search the moment a fight appeared again. Both read as
     * "SL is laggy now" -- the load itself was never the slow part.
     *
     * <p>Identity of the player, the current map node and the game mode is the cheapest signal that
     * the tree was rebuilt; it is only sampled on idle frames, never while a sandbox copy is
     * installed (those alias the statics).
     */
    private static void detectWorldSwitch() {
        Object p;
        Object n;
        String m;
        try {
            p = AbstractDungeon.player;
            n = AbstractDungeon.currMapNode;
            m = com.megacrit.cardcrawl.core.CardCrawlGame.mode == null ? null
                    : com.megacrit.cardcrawl.core.CardCrawlGame.mode.name();
        }
        catch (Throwable t) {
            return;
        }
        boolean same = p == worldPlayer && n == worldNode
                && (m == null ? worldMode == null : m.equals(worldMode));
        if (same) {
            return;
        }
        // B219 (upstream 1.0.19): a load/new dungeon invalidates the boss-group snapshot too.
        spirepilot.search.BossSplit.reset();
        boolean had = plan != null || pending != null || autopilot || autoplayArmed;
        worldPlayer = p;
        worldNode = n;
        worldMode = m;
        autoStartPendingThisCombat = false;
        autoStartTriggeredThisCombat = false;
        if (!had) {
            return;
        }
        ++worldSwitches;
        Log.info("world switched (save/load or new dungeon): solver state cleared | plan="
                + (plan == null ? "-" : plan.plan.size() + " steps")
                + " pending=" + (pending == null ? "-" : pending.action.label)
                + " autopilot=" + autopilot + " armed=" + autoplayArmed
                + " count=" + worldSwitches
                + " | " + spirepilot.ui.FrameStats.heapLine());
        plan = null;
        planBuiltAt = -1L;
        step = 0;
        stepTarget = -1;
        pending = null;
        stopNote = "";
        spirepilot.ui.Panel.clearCaches();
        autopilot = false;
        autoplayArmed = false;
        solveQueued = false;
        autoStartPendingThisCombat = false;
        autoStartTriggeredThisCombat = false;
        intentWaitSince = 0L;
        intentWaitExpired = false;
        autopilotFailures = 0;
        nextActionAtMs = 0L;
        exhaustedReplans = 0;
        staleReplans = 0;
        drift = 0;
        overFrames = 0;
        idleFrames = 0;
        idleSinceMs = 0L;
        roomSeen = null;
        selectionOpenAt = 0L;
        selectionSig = null;
        lethalConfirmed = false;
        lastRisk = null;
        inCombat = false;
        hintShown = false;
        status = "\u65b0\u5bf9\u5c40/\u8bfb\u6863\uff1a\u6c42\u89e3\u5668\u5df2\u6e05\u7a7a\uff08\u70b9\u300c\u8ba1\u7b97\u300d\u91cd\u7b97\uff09";
        Hud.markStep(-1, -1, false);
    }

    /** How many times a rebuilt dungeon dropped the solver's state (B52); gate-only. */
    public static int worldSwitchCount() {
        return worldSwitches;
    }

    /** Gate-only: forget the last seen dungeon identity so the next tick sees a "switch". */
    public static void forgetWorldForTest() {
        worldPlayer = null;
        worldNode = null;
        worldMode = null;
    }

    public static boolean hasPlan() {
        return plan != null && step < Gameplay.plan.plan.size();
    }

    /** The plan currently shown, for gates that need the verdict; may be null. */
    public static Solver.Result currentPlan() {
        return plan;
    }

    /**
     * A one-line description of what the mod is doing right now, for the hang dump (B47).
     *
     * <p>When the render thread stops beating, the only useful question is which of our synchronous
     * sections it entered. This string is written next to the stacks, so the dump says both "stuck
     * inside install()" and "the plan was in step 4 of a 30-step line".
     */
    public static String watchdogState() {
        try {
            StringBuilder b = new StringBuilder();
            b.append("inCombat=").append(inCombat);
            b.append(" autopilot=").append(autopilot);
            b.append(" pending=").append(pending == null ? "-" : String.valueOf(pending.action));
            b.append(" plan=").append(plan == null ? "-" : (step + "/" + plan.plan.size()));
            b.append(" quick=").append(quick == null ? "-" : (quickIsReplan ? "replan" : "solve"));
            b.append(" deep=").append(deep == null ? "-" : deep.phase());
            b.append(" turn=").append(com.megacrit.cardcrawl.actions.GameActionManager.turn);
            b.append(" screen=").append(com.megacrit.cardcrawl.dungeons.AbstractDungeon.screen);
            b.append(" status=").append(status == null ? "-" : status);
            if (autopilot) {
                b.append(" pace=").append(AutoPace.delayMs()).append("ms wait=").append(Gameplay.paceWaitMs());
                // P3-A: the prediction is the only work the mod does during that wait, so the hang
                // dump has to say whether it is running, ready, or has ever paid off.
                b.append(" prefetch={").append(spirepilot.search.Prefetch.describeForTest()).append("}");
            }
            b.append(" hud=").append(spirepilot.ui.Hud.markerGate());
            b.append(" ").append(spirepilot.drive.Driver.gfxState());
            if (spirepilot.ui.FrameStats.active()) {
                b.append(" frame={").append(spirepilot.ui.FrameStats.describe()).append("}");
            }
            b.append(" markerUs=").append(spirepilot.ui.Hud.lastMarkerMicros());
            if (spirepilot.ui.Hud.lastMarkerGeometry() != null
                    && !spirepilot.ui.Hud.lastMarkerGeometry().isEmpty()) {
                b.append(" geom=").append(spirepilot.ui.Hud.lastMarkerGeometry());
            }
            return b.toString();
        } catch (Throwable t) {
            return "state unavailable: " + t;
        }
    }

    public static int rowStepIndex(int n) {
        if (n < 0 || n >= rowSteps.size()) {
            return -1;
        }
        return rowSteps.get(n);
    }

    public static int stepTarget() {
        return stepTarget;
    }

    public static boolean requestStep(int n) {
        if (plan == null || n < step || n >= Gameplay.plan.plan.size()) {
            return false;
        }
        stepTarget = n + 1;
        status = "\u70b9\u51fb\u6267\u884c\u5230\u7b2c " + (n + 1) + " \u6b65";
        Log.info("click: execute through step " + (n + 1));
        return true;
    }

    public static String panelText() {
        List<String> rows = Gameplay.lines();
        if (rows == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < rows.size(); ++i) {
            text.append(rows.get(i)).append('\n');
        }
        return text.toString();
    }

    /**
     * B164 (m17808): the reward screen's value is logged with the plan, never drawn in the panel.
     *
     * <p>m17808: "面板多出来的这一行删掉，战后多少金币什么的你知道就行". The number still feeds
     * {@code Solver.score} (that is how killing the Looter beats letting it run), but it is an input
     * to the choice rather than a readout the player acts on, so it belongs in the log with the plan
     * text. Only logged when something was actually earned.
     */
    static void logLoot(spirepilot.search.Solver.Result r) {
        if (r == null || r.loot == null || r.loot.isEmpty()) {
            return;
        }
        Log.info("loot : " + r.loot.describe());
    }

    /**
     * 1.1.0 (user m01372): the search's state as numbers, for the panel's status strip.
     *
     * <p>The panel used to draw the search state as five or six sentences produced by
     * {@link #lines()}, which cost 130-156 px of a 1080 px screen and read as a paragraph. The strip
     * wants the same facts laid out as a bar plus three short rows, so it needs the numbers rather
     * than a formatted sentence -- but it must not re-derive them either, because "已用 / 剩余 / 百分比"
     * disagree with each other the moment two places compute them from different clocks.
     *
     * <p>So this is the one place that turns the live sessions into numbers, and {@link #lines()}
     * keeps producing the log/report text from the same fields. A field that does not apply to the
     * current mode is left at its "nothing to say" value (0 or empty), never a stale number.
     */
    public static final class Status {
        /** A search is running right now (quick or deep). */
        public boolean searching;
        /** The menu is up and the search is held; the clock is not moving. */
        public boolean paused;
        /** True for the deep (portfolio) search, false for the quick one. */
        public boolean deep;
        /** 0-100, or -1 when the budget is unlimited and a percentage would be a lie. */
        public int pct = -1;
        public long elapsedMs;
        /** The budget in ms; 0 when unlimited. */
        public long budgetMs;
        public long leftMs;
        /** Worldlines reviewed (nodes), the headline progress figure. */
        public int worldlines;
        public long worldlinesPerSecond;
        /** Steps in the best line held right now; 0 before the first pass holds one. */
        public int bestSteps;
        /** Beam width of the running pass, 0 when it is not a beam pass. */
        public int beam;
        /** Layers (whole turns) the running pass has expanded. */
        public int layers;
        /** Turn promise in force: how many turns ahead the search may look (0 = walk to the end). */
        public int horizonTurns;
        /** The promise the search started with, so the strip can say it was lowered. */
        public int horizonLimit;
        /** Whole turns the search has finished, so "走完 N" can be shown next to the promise. */
        public int turnsFinished;
        /** Milliseconds since the node counter last moved (0 when it is moving). */
        public long stalledMs;
        // m05226 (P1b): the panel never read the pass description or the dropped-branch text --
        // they only ever went into lines(), which builds them itself for the log. Computing them
        // here meant status() formatted a phase string and walked the failure map on every call,
        // and the panel calls it five times a frame. The fields are gone rather than left
        // write-only, so nobody starts reading a value that is no longer filled in.
        /** True when a plan exists (the collapsed tab says "N 步" instead of "空闲"). */
        public boolean hasPlan;
        /** Steps in the finished plan, 0 when there is none. */
        public int planSteps;

        /** True when there is a percentage worth drawing. */
        public boolean hasPct() {
            return pct >= 0;
        }

        /** True when the search is alive but has stopped producing worldlines. */
        public boolean stalled() {
            return searching && stalledMs >= 3000L;
        }
    }

    /** The live status, built fresh each frame from the sessions (cheap: a few field reads). */
    public static Status status() {
        Status s = new Status();
        s.paused = paused && (quick != null || deep != null);
        s.hasPlan = plan != null;
        s.planSteps = plan == null || plan.plan == null ? 0 : plan.plan.size();
        if (deep != null) {
            s.searching = true;
            s.deep = true;
            s.elapsedMs = now() - deepStartedAt;
            s.budgetMs = DeepBudget.unlimited(deepBudgetMs) ? 0L : Math.max(1L, deepBudgetMs);
            if (s.budgetMs == 0L) {
                s.pct = -1;
                s.leftMs = 0L;
            } else {
                s.pct = (int) Math.min(95L, s.elapsedMs * 100L / s.budgetMs);
                s.leftMs = Math.max(0L, s.budgetMs - s.elapsedMs);
            }
            s.worldlines = deep.nodes();
            s.bestSteps = deep.bestActions();
            s.turnsFinished = deep.turnsFinished();
            s.horizonTurns = deep.horizonTurns();
            s.horizonLimit = deep.horizonTurns();
            return s;
        }
        if (quick != null) {
            s.searching = true;
            s.elapsedMs = quick.elapsedMs();
            s.budgetMs = DeepBudget.unlimited(quick.budgetMs()) ? 0L : Math.max(1L, quick.budgetMs());
            if (s.budgetMs == 0L) {
                s.pct = -1;
                s.leftMs = 0L;
            } else {
                s.pct = (int) Math.min(95L, s.elapsedMs * 100L / s.budgetMs);
                s.leftMs = Math.max(0L, s.budgetMs - s.elapsedMs);
            }
            s.worldlines = quick.nodes();
            s.worldlinesPerSecond = quick.nodesPerSecond();
            s.bestSteps = quick.bestActions();
            s.layers = quick.layers();
            s.horizonTurns = quick.horizonTurns();
            s.horizonLimit = quick.horizonLimit();
            s.turnsFinished = quick.turnsFinished();
            s.stalledMs = quick.stalledMs();
            return s;
        }
        // B192 (user 2026-11-18 screenshot): with the search finished and a plan in hand the strip
        // read "已就绪 · 节点 0" beside the panel's "20 节点" -- the finished line's own node count
        // is the only true number left to show, and it stops the two readouts contradicting.
        if (plan != null) {
            s.worldlines = plan.nodes;
        }
        return s;
    }

    /**
     * A1 (venture advisor): a read-only card-reward recommendation. Only the vanilla reward screen
     * is read; an unknown/modded reward UI gets no advice rather than a guess. Cached by the reward
     * group identity and the deck size, so the panel can call it every frame.
     */
    public static String ventureHint() {
        try {
            // 2.0 config: main menu -> Mods -> Spire Pilot -> Config. Off makes Spire Pilot a PURE
            // in-combat solver: no advice band, no venture telemetry, no benchmark-table lookup.
            // Combat solving/execution is untouched.
            if (!spirepilot.venture.VentureMode.enabled()) {
                return "";
            }
            if (AbstractDungeon.player == null) {
                return "";
            }
            // 2.0.2: a choose-one screen during a fight (Wish/Discovery) is a CARD_REWARD screen
            // too. The out-of-combat advice must never render there: it would cover the combat UI
            // and answer a different question.
            if (Gameplay.inRoomCombat()) {
                return "";
            }
            if (AbstractDungeon.screen == AbstractDungeon.CurrentScreen.GRID) {
                return Gameplay.campfireUpgradeHint();
            }
            if (AbstractDungeon.screen == AbstractDungeon.CurrentScreen.CARD_REWARD) {
                return Gameplay.cardRewardHint();
            }
            if (AbstractDungeon.screen == AbstractDungeon.CurrentScreen.MAP) {
                return Gameplay.mapHint();
            }
            if (AbstractDungeon.screen == AbstractDungeon.CurrentScreen.SHOP) {
                return Gameplay.shopHint();
            }
            if (AbstractDungeon.getCurrRoom()
                    instanceof com.megacrit.cardcrawl.rooms.RestRoom) {
                return Gameplay.campfireHint();
            }
            return "";
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * STS Metrics fills its cache asynchronously when the reward opens. We must notice the moment
     * the stats arrive for THIS offer; otherwise the cached "no metrics" advice would stay for the
     * whole screen (the screenshot showed 79.9% Offering with advice that never saw it).
     */
    private static int metricsCovered(java.util.List<AbstractCard> group) {
        if (!spirepilot.venture.MetricsBridge.available()) {
            return -1;
        }
        int n = 0;
        for (int i = 0; i < group.size(); ++i) {
            AbstractCard c = group.get(i);
            if (c != null && spirepilot.venture.MetricsBridge.stat(c.cardID, c.upgraded) != null) {
                ++n;
            }
        }
        return n;
    }

    private static String cardRewardState(int deckSize) {
        return "hp=" + AbstractDungeon.player.currentHealth + "/"
                + AbstractDungeon.player.maxHealth + ",gold=" + AbstractDungeon.player.gold
                + ",deck=" + deckSize + ",act=" + AbstractDungeon.actNum
                + ",asc=" + AbstractDungeon.ascensionLevel;
    }

    /** Cheap deck signature for the card-reward advice cache; DeckAnalyzer also depends on it. */
    private static String deckSignature(java.util.List<AbstractCard> deck) {
        if (deck == null || deck.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(deck.size() * 16);
        for (int i = 0; i < deck.size(); i++) {
            AbstractCard c = deck.get(i);
            if (c == null) {
                sb.append("?;");
                continue;
            }
            sb.append(c.cardID).append(c.upgraded ? "+" : "")
                    .append('|').append(c.cost)
                    .append('|').append(c.type)
                    .append('|').append(c.baseDamage)
                    .append('|').append(c.baseBlock)
                    .append('|').append(c.baseMagicNumber)
                    .append('|').append(c.baseHeal)
                    .append('|').append(c.baseDraw)
                    .append('|').append(c.baseDiscard)
                    .append(';');
        }
        return sb.toString();
    }

    /** The visible advice, optionally confirmed/broken by the active oracle. No telemetry here. */
    private static spirepilot.venture.VentureAdvisor.Decision cardRewardDecision(
            java.util.List<AbstractCard> group, String state) {
        java.util.List<AbstractCard> deck = AbstractDungeon.player.masterDeck.group;
        spirepilot.venture.DecisionResult result =
                spirepilot.venture.CardRewardEvaluator.evaluate(group, deck,
                        AbstractDungeon.actNum);
        spirepilot.venture.VentureAdvisor.Decision decision =
                spirepilot.venture.CardRewardEvaluator.toDecision(result);
        return spirepilot.venture.VentureFusion.fuseCard(
                decision, group, Gameplay.activeOracle(), state);
    }

    /**
     * P3: the only place that may take a card without a click. It is off by default, needs the
     * advice switch AND the auto switch, waits for the screen to settle, and asks
     * {@link spirepilot.venture.VentureAuto} -- the policy seam -- rather than re-deriving a rule.
     * A refusal is logged with its reason and the pick stays with the player.
     */
    private static void maybeAutoCardReward() {
        try {
            if (!spirepilot.venture.VentureMode.enabled()
                    || !spirepilot.venture.VentureMode.auto()) {
                autoRewardGroup = null;
                return;
            }
            if (AbstractDungeon.player == null
                    || AbstractDungeon.screen != AbstractDungeon.CurrentScreen.CARD_REWARD) {
                autoRewardGroup = null;
                return;
            }
            com.megacrit.cardcrawl.screens.CardRewardScreen r = AbstractDungeon.cardRewardScreen;
            if (r == null || r.rewardGroup == null || r.rewardGroup.isEmpty() || r.hasTakenAll) {
                autoRewardGroup = null;
                return;
            }
            if (r.rewardGroup != autoRewardGroup) {
                autoRewardGroup = r.rewardGroup;
                autoRewardAt = now();
                autoRewardTried = false;
                return;
            }
            if (autoRewardTried || now() - autoRewardAt < AUTO_REWARD_DELAY_MS) {
                return;
            }
            autoRewardTried = true;
            int deckSize = AbstractDungeon.player.masterDeck.group.size();
            spirepilot.venture.VentureAdvisor.Decision decision =
                    Gameplay.cardRewardDecision(r.rewardGroup,
                            Gameplay.cardRewardState(deckSize));
            spirepilot.venture.bench.BenchmarkTable.Entry entry = null;
            double runnerUp = Double.NEGATIVE_INFINITY;
            if (decision != null && decision.choice != null) {
                entry = spirepilot.venture.TableOracle.forPlayer().table().get(
                        decision.choice.cardID, AbstractDungeon.actNum,
                        AbstractDungeon.ascensionLevel);
                runnerUp = Gameplay.runnerUpScore(r.rewardGroup, decision.choice.cardID);
            }
            if (!spirepilot.venture.VentureAuto.mayAutoPick(decision, true, entry, runnerUp)) {
                Log.info("venture-auto: 不自动拿，牌留给你" + Gameplay.autoPickStatus(decision));
                return;
            }
            if (spirepilot.drive.Driver.takeCardReward(decision.choice)) {
                Log.info("venture-auto|took|card=" + decision.choice.cardID
                        + "|tier=" + decision.tier + "|conf=" + decision.confidence
                        + "|pred=" + (entry == null ? "n/a"
                                : entry.wins + "/" + entry.fights));
            } else {
                Log.info("venture-auto: 引擎拒绝了这次拿牌，牌留给你点击");
            }
        } catch (Throwable t) {
            Log.info("venture-auto: skipped this frame (" + t + ")");
        }
    }

    /** Highest preference score among the OTHER offered cards; -inf when none is covered. */
    private static double runnerUpScore(java.util.List<AbstractCard> group, String chosenId) {
        double best = Double.NEGATIVE_INFINITY;
        if (group == null || chosenId == null) {
            return best;
        }
        spirepilot.venture.bench.BenchmarkTable table =
                spirepilot.venture.TableOracle.forPlayer().table();
        for (int i = 0; i < group.size(); ++i) {
            AbstractCard c = group.get(i);
            if (c == null || chosenId.equals(c.cardID)) {
                continue;
            }
            spirepilot.venture.bench.BenchmarkTable.Entry e = table.get(c.cardID,
                    AbstractDungeon.actNum, AbstractDungeon.ascensionLevel);
            if (e != null) {
                best = Math.max(best, e.preferenceScore());
            }
        }
        return best;
    }

    /** Player-facing words for an evidence tier; the L0/L1A/L1B/L2 vocabulary stays in telemetry. */
    private static String tierWords(spirepilot.venture.VentureAdvisor.Tier tier) {
        if (tier == spirepilot.venture.VentureAdvisor.Tier.L2) {
            return "校准过的实测";
        }
        if (tier == spirepilot.venture.VentureAdvisor.Tier.L1B) {
            return "大样本实测";
        }
        if (tier == spirepilot.venture.VentureAdvisor.Tier.L1A) {
            return "小样本实测";
        }
        return "经验判断";
    }

    /**
     * Why did the (enabled) auto-pick not take this reward? The answer belongs in the same band as
     * the advice: "evidence L1A", "no table for this act", "interval crosses zero", etc. Returns
     * empty when the auto switch is off, so the normal hint is unchanged.
     */
    private static String autoPickStatus(spirepilot.venture.VentureAdvisor.Decision d) {
        if (!spirepilot.venture.VentureMode.enabled()
                || !spirepilot.venture.VentureMode.auto()) {
            return "";
        }
        if (d == null) {
            return "\n● 自动：未触发（没有建议）";
        }
        if (d.verdict != spirepilot.venture.VentureAdvisor.Verdict.PREFER || d.isSkip()
                || d.choice == null) {
            return "\n● 自动：未触发（建议还不够明确）";
        }
        if (d.tier != spirepilot.venture.VentureAdvisor.Tier.L1B
                && d.tier != spirepilot.venture.VentureAdvisor.Tier.L2) {
            String word = d.reason != null && d.reason.contains("玩家选取率")
                    ? "玩家数据" : Gameplay.tierWords(d.tier);
            return "\n● 自动：未触发（目前只有" + word + "，暂不代拿）";
        }
        if (d.infoSet != spirepilot.venture.VentureAdvisor.InfoSet.VISIBLE_ORACLE) {
            return "\n● 自动：未触发（没有实测参考）";
        }
        if (d.confidence < spirepilot.venture.VentureAuto.MIN_CONFIDENCE) {
            return "\n● 自动：未触发（把握不够）";
        }
        spirepilot.venture.bench.BenchmarkTable.Entry e =
                spirepilot.venture.TableOracle.forPlayer().table().get(
                        d.choice.cardID, AbstractDungeon.actNum,
                        AbstractDungeon.ascensionLevel);
        if (e == null) {
            return "\n● 自动：未触发（这一层还没有实测数据）";
        }
        if (e.fights < spirepilot.venture.VentureAuto.MIN_FIGHTS) {
            return "\n● 自动：未触发（实测场次还不够）";
        }
        if (e.hpDelta + e.hpCi < 0) {
            return "\n● 自动：将拿这张（实测更省血）";
        }
        double score = e.preferenceScore();
        if (score < spirepilot.venture.VentureAuto.MIN_SCORE) {
            return "\n● 自动：未触发（实测优势不够明显）";
        }
        double runnerUp = Gameplay.runnerUpScore(
                AbstractDungeon.cardRewardScreen == null
                        ? null : AbstractDungeon.cardRewardScreen.rewardGroup,
                d.choice.cardID);
        if (score - runnerUp < spirepilot.venture.VentureAuto.MIN_MARGIN) {
            return "\n● 自动：未触发（和第二张拉不开差距）";
        }
        return "\n● 自动：将拿这张（实测更优）";
    }

    private static String cardRewardHint() {
        if (AbstractDungeon.cardRewardScreen == null
                || AbstractDungeon.cardRewardScreen.rewardGroup == null
                || AbstractDungeon.cardRewardScreen.rewardGroup.isEmpty()) {
            return "";
        }
        java.util.List<AbstractCard> group = AbstractDungeon.cardRewardScreen.rewardGroup;
        java.util.List<AbstractCard> deckCards = AbstractDungeon.player.masterDeck.group;
        int deckSize = deckCards.size();
        String deckSig = Gameplay.deckSignature(deckCards);
        int metrics = Gameplay.metricsCovered(group);
        if (group == ventureHintGroup && deckSize == ventureHintDeck
                && deckSig.equals(ventureHintDeckSig)
                && metrics == ventureHintMetrics) {
            return ventureHintText;
        }
        String state = Gameplay.cardRewardState(deckSize);
        spirepilot.venture.VentureAdvisor.Decision decision =
                Gameplay.cardRewardDecision(group, state);
        ventureHintGroup = group;
        ventureHintDeck = deckSize;
        ventureHintDeckSig = deckSig;
        ventureHintMetrics = metrics;
        StringBuilder options = new StringBuilder();
        for (AbstractCard c : group) {
            if (options.length() > 0) {
                options.append(',');
            }
            if (c != null) {
                options.append(c.cardID).append(c.upgraded ? "+" : "");
            }
        }
        spirepilot.venture.VentureTelemetry.record("card_reward", options.toString(),
                decision == null ? "NO_ADVICE" : decision.verdict.name(),
                decision == null ? "L0" : decision.tier.name(),
                decision == null ? "VISIBLE" : decision.infoSet.name(),
                decision == null || decision.choice == null ? "-" : decision.choice.cardID,
                decision == null ? 0 : decision.confidence,
                decision == null ? "" : decision.basis,
                decision == null ? "" : decision.unknowns,
                state);
        // P2: the same advice arms a "prediction vs the next fight" record. Only a card with a
        // table row arms it; the heuristic has no number to be calibrated against.
        spirepilot.venture.VentureCalibration.noteAdvice("card_reward",
                decision == null || decision.choice == null ? null : decision.choice.cardID,
                AbstractDungeon.actNum, AbstractDungeon.ascensionLevel);
        String suffix = decision != null && decision.reason != null
                && decision.reason.contains("● ")
                        ? ""
                        : (decision != null && decision.reason != null
                        && decision.reason.contains("玩家选取率")
                        ? "；含玩家选取率"
                        : (decision != null
                        && decision.infoSet == spirepilot.venture.VentureAdvisor.InfoSet.VISIBLE_ORACLE
                        ? "；有实测参考" : "；仅经验判断"));
        if (decision == null || decision.verdict == spirepilot.venture.VentureAdvisor.Verdict.NO_ADVICE) {
            ventureHintText = "";
        } else if (decision.verdict
                == spirepilot.venture.VentureAdvisor.Verdict.INDISTINGUISHABLE) {
            ventureHintText = "副驾驶建议：无法区分（" + decision.reason + suffix + "）";
        } else if (decision.verdict == spirepilot.venture.VentureAdvisor.Verdict.WARN) {
            String pick = decision.choice == null ? ""
                    : decision.choice.name + (decision.choice.upgraded ? "+" : "") + "，";
            ventureHintText = "副驾驶建议：" + pick + decision.reason + suffix;
        } else if (decision.isSkip()) {
            ventureHintText = "副驾驶建议：跳过（" + decision.reason + suffix + "）";
        } else {
            if (decision.reason != null && decision.reason.contains("\n● ")) {
                // Each source names its own card; do not put a single "拿 X" in the headline.
                ventureHintText = "副驾驶建议：以下依据，请选择" + decision.reason + suffix;
            } else if (decision.choice != null) {
                ventureHintText = "副驾驶建议：拿 " + decision.choice.name
                        + (decision.choice.upgraded ? "+" : "") + "\n● 经验："
                        + decision.reason + suffix;
            } else {
                ventureHintText = "副驾驶建议：拿 " + decision.reason + suffix;
            }
        }
        // 2.0.1 (user): "开了自动取牌也不生效" -- say WHY it did not fire, in the same band.
        ventureHintText += Gameplay.autoPickStatus(decision);
        String boss = spirepilot.venture.RunPeek.bossText();
        if (!boss.isEmpty()) {
            ventureHintText += "\n● " + boss;
        }
        return ventureHintText;
    }

    /**
     * A4: only the nodes reachable from the current map position, only their visible type. No seed,
     * no future room contents, no save-scum. Read-only -- the player still clicks the node.
     */
    private static String mapHint() {
        if (AbstractDungeon.map == null) {
            return "";
        }
        int hp = AbstractDungeon.player.currentHealth;
        int gold = AbstractDungeon.player.gold;
        if (AbstractDungeon.currMapNode == ventureMapKey && hp == ventureMapHp
                && gold == ventureMapGold) {
            return ventureMapText;
        }
        java.util.ArrayList<spirepilot.venture.VentureAdvisor.MapChoice> choices =
                new java.util.ArrayList<spirepilot.venture.VentureAdvisor.MapChoice>();
        boolean firstRoom = !AbstractDungeon.firstRoomChosen
                || AbstractDungeon.currMapNode == null;
        if (firstRoom) {
            // 2.0.1 (user): before the first node is chosen there is no currMapNode, so the old
            // edge walk produced no advice and no preview button on the opening map. The first row
            // is the actual choice set.
            if (!AbstractDungeon.map.isEmpty()) {
                java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> row =
                        AbstractDungeon.map.get(0);
                if (row != null) {
                    for (int x = 0; x < row.size(); ++x) {
                        Gameplay.addMapChoice(choices, row.get(x), 0, x);
                    }
                }
            }
        } else {
            for (com.megacrit.cardcrawl.map.MapEdge edge
                    : AbstractDungeon.currMapNode.getEdges()) {
                if (edge == null || edge.dstY < 0
                        || edge.dstY >= AbstractDungeon.map.size()) {
                    continue;
                }
                java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> row =
                        AbstractDungeon.map.get(edge.dstY);
                if (row == null || edge.dstX < 0 || edge.dstX >= row.size()) {
                    continue;
                }
                Gameplay.addMapChoice(choices, row.get(edge.dstX), edge.dstY, edge.dstX);
            }
        }
        ventureMapChoices = new java.util.ArrayList<
                spirepilot.venture.VentureAdvisor.MapChoice>(choices);
        spirepilot.venture.VentureAdvisor.MapDecision decision =
                spirepilot.venture.VentureAdvisor.mapChoice(choices, hp,
                        AbstractDungeon.player.maxHealth, gold);
        StringBuilder options = new StringBuilder();
        for (spirepilot.venture.VentureAdvisor.MapChoice c : choices) {
            if (options.length() > 0) {
                options.append(',');
            }
            options.append(c.kind).append('@').append(c.col + 1);
        }
        String state = "hp=" + hp + "/" + AbstractDungeon.player.maxHealth + ",gold=" + gold
                + ",act=" + AbstractDungeon.actNum
                + ",asc=" + AbstractDungeon.ascensionLevel;
        decision = spirepilot.venture.VentureFusion.fuseMap(
                decision, choices, Gameplay.activeOracle(), state);
        spirepilot.venture.VentureTelemetry.record("map", options.toString(),
                decision == null ? "NO_ADVICE" : decision.verdict.name(),
                decision == null ? "L0" : decision.tier.name(),
                decision == null ? "VISIBLE" : decision.infoSet.name(),
                decision == null || decision.choice == null ? "-" : decision.choice.label(),
                decision == null ? 0 : decision.confidence,
                decision == null ? "" : decision.basis,
                decision == null ? "" : decision.unknowns,
                state);
        String suffix = decision != null && decision.reason != null
                && decision.reason.contains("● ")
                        ? ""
                        : (decision != null && decision.reason != null
                        && decision.reason.contains("玩家选取率")
                        ? "；含玩家选取率"
                        : (decision != null
                        && decision.infoSet == spirepilot.venture.VentureAdvisor.InfoSet.VISIBLE_ORACLE
                        ? "；有实测参考" : "；仅经验判断"));
        ventureMapNode = null;
        if (decision == null || decision.verdict == spirepilot.venture.VentureAdvisor.Verdict.NO_ADVICE) {
            ventureMapText = "";
        } else if (decision.verdict
                == spirepilot.venture.VentureAdvisor.Verdict.INDISTINGUISHABLE) {
            StringBuilder extra = new StringBuilder(eventLines(choices));
            String boss = spirepilot.venture.RunPeek.bossText();
            if (!boss.isEmpty()) {
                extra.append("\n● ").append(boss);
            }
            ventureMapText = "副驾驶建议：无法区分（" + decision.reason + suffix
                    + "）" + extra + "\n● 点下方「求解预览」可比较各战斗";
        } else if (decision.verdict == spirepilot.venture.VentureAdvisor.Verdict.WARN) {
            String pick = decision.choice == null ? "" : decision.choice.kind + "，";
            ventureMapText = "副驾驶建议：" + pick + decision.reason + suffix;
        } else {
            String peek;
            if ("事件".equals(decision.choice.kind)) {
                // "?" nodes can turn into a fight/shop/treasure; show the real outcome.
                spirepilot.venture.RunPeek.Preview p =
                        spirepilot.venture.RunPeek.previewForNode(
                                mapNodeAt(decision.choice.row, decision.choice.col));
                peek = p == null ? "" : p.text;
            } else {
                peek = spirepilot.venture.RunPeek.forNodeKind(decision.choice.kind);
            }
            String boss = spirepilot.venture.RunPeek.bossText();
            if (!peek.isEmpty() && !boss.isEmpty() && !"Boss".equals(decision.choice.kind)) {
                peek += "；" + boss;
            } else if (peek.isEmpty()) {
                peek = boss;
            }
            if (!"事件".equals(decision.choice.kind)) {
                String ev = eventLines(choices);
                if (!ev.isEmpty()) {
                    peek = peek.isEmpty() ? ev.substring(3) : peek + ev;
                }
            }
            String peekPart = peek.isEmpty() ? "" : "\n● " + peek;
            ventureMapText = "副驾驶建议：走" + decision.choice.kind + "（地图上已高亮；"
                    + decision.reason + suffix + peekPart + "）";
            ventureMapNode = mapNodeAt(decision.choice.row, decision.choice.col);
        }
        ventureMapKey = AbstractDungeon.currMapNode;
        ventureMapHp = hp;
        ventureMapGold = gold;
        return ventureMapText;
    }

    /** The map node at (row, col), or null. */
    private static com.megacrit.cardcrawl.map.MapRoomNode mapNodeAt(int row, int col) {
        try {
            java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> r =
                    AbstractDungeon.map.get(row);
            return r == null ? null : r.get(col);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * "● 事件：…" bullets for every reachable event node. 2.0.1: the event is read from the node's
     * pre-generated EventRoom, not re-rolled, so each branch shows the event it will actually give.
     */
    private static String eventLines(
            java.util.List<spirepilot.venture.VentureAdvisor.MapChoice> choices) {
        if (choices == null) {
            return "";
        }
        java.util.ArrayList<Integer> cols = new java.util.ArrayList<Integer>();
        java.util.ArrayList<spirepilot.venture.RunPeek.Preview> previews =
                new java.util.ArrayList<spirepilot.venture.RunPeek.Preview>();
        for (spirepilot.venture.VentureAdvisor.MapChoice c : choices) {
            if (c == null || !"事件".equals(c.kind)) {
                continue;
            }
            // A "?" node is not always an event; preview its real outcome (event/shop/fight/...).
            spirepilot.venture.RunPeek.Preview p =
                    spirepilot.venture.RunPeek.previewForNode(mapNodeAt(c.row, c.col));
            if (p == null) {
                continue;
            }
            cols.add(c.col);
            previews.add(p);
        }
        StringBuilder sb = new StringBuilder();
        boolean many = previews.size() > 1;
        for (int i = 0; i < previews.size(); ++i) {
            spirepilot.venture.RunPeek.Preview p = previews.get(i);
            sb.append("\n● ");
            if (many) {
                // Two full option lists overflow the band; the name still tells the branches apart.
                sb.append("第").append(cols.get(i) + 1).append("列：");
                sb.append(p.event ? "事件：" + p.name : p.text);
            } else {
                sb.append(p.text);
            }
        }
        return sb.toString();
    }

    /**
     * 2.0: campfire advice. Only visible facts (HP and which buttons the fire offers); the card to
     * upgrade is deliberately not guessed. One band line, no click.
     */
    private static String campfireHint() {
        try {
            com.megacrit.cardcrawl.rooms.AbstractRoom room = AbstractDungeon.getCurrRoom();
            if (!(room instanceof com.megacrit.cardcrawl.rooms.RestRoom)) {
                return "";
            }
            com.megacrit.cardcrawl.rooms.RestRoom rest =
                    (com.megacrit.cardcrawl.rooms.RestRoom) room;
            com.megacrit.cardcrawl.rooms.CampfireUI ui = rest.campfireUI;
            if (ui == null || ui.somethingSelected) {
                return "";
            }
            int hp = AbstractDungeon.player.currentHealth;
            int maxHp = AbstractDungeon.player.maxHealth;
            java.util.List<AbstractCard> deck = AbstractDungeon.player.masterDeck.group;
            String deckSig = Gameplay.deckSignature(deck);
            if (room == ventureFireRoom && hp == ventureFireHp && maxHp == ventureFireMaxHp
                    && deckSig.equals(ventureFireDeckSig)) {
                return ventureFireText;
            }
            java.util.List<spirepilot.venture.CandidateBuilder.CampfireOption> options =
                    spirepilot.venture.CandidateBuilder.fromCampfireUI(ui);
            spirepilot.venture.DecisionResult result =
                    spirepilot.venture.CampfireEvaluator.evaluate(hp, maxHp, options, deck,
                            AbstractDungeon.actNum);
            spirepilot.venture.VentureAdvisor.RoomDecision d =
                    spirepilot.venture.CampfireEvaluator.toRoomDecision(result);
            StringBuilder optionText = new StringBuilder();
            for (int i = 0; i < options.size(); i++) {
                if (i > 0) {
                    optionText.append(',');
                }
                optionText.append(options.get(i).describe());
            }
            String state = "hp=" + hp + "/" + maxHp + ",act=" + AbstractDungeon.actNum
                    + ",asc=" + AbstractDungeon.ascensionLevel;
            spirepilot.venture.VentureTelemetry.record("campfire", optionText.toString(),
                    result == null ? "NO_ADVICE" : result.verdict.name(),
                    result == null ? "L0" : result.tier.name(),
                    result == null ? "VISIBLE" : result.infoSet.name(),
                    d == null || d.choice == null ? "-" : d.choice,
                    d == null ? 0 : d.confidence,
                    result == null ? "" : result.basis,
                    result == null ? "" : result.unknowns, state);
            boolean smithUsable = false;
            if (options != null) {
                for (int i = 0; i < options.size(); i++) {
                    spirepilot.venture.CandidateBuilder.CampfireOption o = options.get(i);
                    if (o != null && o.isSmith() && o.usable) {
                        smithUsable = true;
                        break;
                    }
                }
            }
            int unassessedCards = smithUsable
                    ? spirepilot.venture.CampfireEvaluator.unassessedUpgradeCount(
                            deck, AbstractDungeon.actNum)
                    : 0;
            String displayReason = result == null ? ""
                    : spirepilot.venture.CampfireEvaluator.displayReason(
                            result.reason, unassessedCards);
            if (result == null
                    || result.verdict == spirepilot.venture.VentureAdvisor.Verdict.NO_ADVICE) {
                ventureFireText = "";
            } else if (result.verdict
                    == spirepilot.venture.VentureAdvisor.Verdict.INDISTINGUISHABLE) {
                ventureFireText = "副驾驶建议：无法区分\n● 依据：" + displayReason + "；经验判断";
            } else if (d == null || d.choice == null) {
                ventureFireText = "";
            } else {
                ventureFireText = "副驾驶建议：" + d.choice + "\n● 依据：" + displayReason
                        + "；经验判断";
            }
            if (!ventureFireText.isEmpty()) {
                String boss = spirepilot.venture.RunPeek.bossText();
                if (!boss.isEmpty()) {
                    ventureFireText += "\n● " + boss;
                }
            }
            ventureFireRoom = room;
            ventureFireHp = hp;
            ventureFireMaxHp = maxHp;
            ventureFireDeckSig = deckSig;
            return ventureFireText;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Phase 3: while the Smith card-selection grid is open at a campfire, keep the engine-derived
     * upgrade recommendation visible. Only forUpgrade grids in a RestRoom are handled; every other
     * grid or mod/modded screen returns empty rather than guessing.
     */
    private static String campfireUpgradeHint() {
        try {
            if (AbstractDungeon.getCurrRoom()
                    == null
                    || !(AbstractDungeon.getCurrRoom()
                    instanceof com.megacrit.cardcrawl.rooms.RestRoom)) {
                return "";
            }
            com.megacrit.cardcrawl.screens.select.GridCardSelectScreen grid =
                    AbstractDungeon.gridSelectScreen;
            if (grid == null || !grid.forUpgrade || grid.targetGroup == null) {
                return "";
            }
            java.util.List<AbstractCard> cards = grid.targetGroup.group;
            if (cards == null) {
                cards = AbstractDungeon.player.masterDeck.group;
            }
            String sig = Gameplay.deckSignature(cards);
            int act = AbstractDungeon.actNum;
            if (grid == ventureUpgradeGridKey && sig.equals(ventureUpgradeDeckSig)
                    && act == ventureUpgradeAct) {
                return ventureUpgradeText;
            }
            String hint = spirepilot.venture.CampfireEvaluator.upgradeHint(cards, act);
            ventureUpgradeGridKey = grid;
            ventureUpgradeDeckSig = sig;
            ventureUpgradeAct = act;
            ventureUpgradeText = hint.isEmpty() ? "" : "副驾驶建议：" + hint;
            return ventureUpgradeText;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 2.0: shop advice. Purge when the deck has a real removal target; otherwise the best affordable
     * card the benchmark table actually covers. Relics/potions are never recommended because there
     * is no evidence for them. One band line, no purchase.
     */
    private static String shopHint() {
        try {
            com.megacrit.cardcrawl.shop.ShopScreen s = AbstractDungeon.shopScreen;
            if (s == null || !s.isActive) {
                return "";
            }
            int gold = AbstractDungeon.player.gold;
            java.util.List<AbstractCard> deck = AbstractDungeon.player.masterDeck.group;
            String deckSig = Gameplay.deckSignature(deck);
            int purgeCost = com.megacrit.cardcrawl.shop.ShopScreen.actualPurgeCost;
            boolean purgeAvailable = s.purgeAvailable;
            if (s == ventureShopKey && gold == ventureShopGold
                    && deckSig.equals(ventureShopDeckSig)
                    && purgeAvailable == ventureShopPurgeAvailable
                    && purgeCost == ventureShopPurgeCost) {
                return ventureShopText;
            }
            java.util.List<spirepilot.venture.CandidateBuilder.ShopItem> items =
                    spirepilot.venture.CandidateBuilder.fromShopScreen(s, gold);
            items.add(spirepilot.venture.CandidateBuilder.keepGold());
            spirepilot.venture.DecisionResult result = spirepilot.venture.ShopEvaluator.evaluate(
                    gold, items, deck, AbstractDungeon.actNum);
            spirepilot.venture.VentureAdvisor.RoomDecision d =
                    spirepilot.venture.ShopEvaluator.toRoomDecision(result);
            StringBuilder options = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    options.append(',');
                }
                options.append(items.get(i).describe());
            }
            String choice = d == null || d.choice == null ? "-" : d.choice;
            String state = "hp=" + AbstractDungeon.player.currentHealth + "/"
                    + AbstractDungeon.player.maxHealth + ",gold=" + gold
                    + ",deck=" + deck.size() + ",act=" + AbstractDungeon.actNum
                    + ",asc=" + AbstractDungeon.ascensionLevel
                    + ",purge=" + purgeAvailable + "/" + purgeCost;
            spirepilot.venture.VentureTelemetry.record("shop", options.toString(),
                    result == null ? "NO_ADVICE" : result.verdict.name(),
                    result == null ? "L0" : result.tier.name(),
                    result == null ? "VISIBLE" : result.infoSet.name(),
                    choice,
                    d == null ? 0 : d.confidence,
                    result == null ? "" : result.basis,
                    result == null ? "" : result.unknowns, state);
            if (result == null
                    || result.verdict == spirepilot.venture.VentureAdvisor.Verdict.NO_ADVICE) {
                ventureShopText = "";
            } else if (result.verdict
                    == spirepilot.venture.VentureAdvisor.Verdict.INDISTINGUISHABLE) {
                ventureShopText = "副驾驶建议：无法区分\n● 依据：" + result.reason + "；经验判断";
            } else if (result.skip || d == null || d.choice == null) {
                ventureShopText = "副驾驶建议：不买，攒钱\n● 依据：" + result.reason;
            } else if ("删牌".equals(d.choice)) {
                ventureShopText = "副驾驶建议：删一张牌\n● 依据：" + result.reason + "；经验判断";
            } else {
                ventureShopText = "副驾驶建议：买 " + d.choice + "\n● 依据：" + result.reason + "；"
                        + Gameplay.tierWords(d.tier);
            }
            ventureShopKey = s;
            ventureShopGold = gold;
            ventureShopDeckSig = deckSig;
            ventureShopPurgeAvailable = purgeAvailable;
            ventureShopPurgeCost = purgeCost;
            return ventureShopText;
        } catch (Throwable t) {
            return "";
        }
    }

    private static void addShopPurchases(
            java.util.List<spirepilot.venture.VentureAdvisor.Purchase> out,
            java.util.List<AbstractCard> cards) {
        if (cards == null) {
            return;
        }
        for (int i = 0; i < cards.size(); ++i) {
            AbstractCard c = cards.get(i);
            if (c == null || c.price <= 0) {
                continue;
            }
            spirepilot.venture.bench.BenchmarkTable.Entry e =
                    spirepilot.venture.TableOracle.forPlayer().table().get(
                            c.cardID, AbstractDungeon.actNum, AbstractDungeon.ascensionLevel);
            spirepilot.venture.VentureAdvisor.Tier tier =
                    spirepilot.venture.VentureAdvisor.Tier.L0;
            double score = 0;
            if (e != null) {
                score = e.preferenceScore();
                tier = "L1b".equalsIgnoreCase(e.tier)
                        ? spirepilot.venture.VentureAdvisor.Tier.L1B
                        : spirepilot.venture.VentureAdvisor.Tier.L1A;
            }
            out.add(new spirepilot.venture.VentureAdvisor.Purchase(c.cardID,
                    c.name + (c.upgraded ? "+" : ""), c.price, score, tier));
        }
    }

    /** Record what a finished fight actually cost, keyed by its room kind. */
    private static void noteMapCost(String kind, Solver.Result r) {
        if (kind == null || r == null || r.predictedTurns <= 0) {
            return;
        }
        addAvg(MAP_TURNS, kind, r.predictedTurns);
        if (r.millis > 0) {
            addAvg(MAP_MS, kind, r.millis);
        }
    }

    private static void addAvg(java.util.Map<String, long[]> map, String kind, long value) {
        long[] cell = map.get(kind);
        if (cell == null) {
            map.put(kind, new long[]{value, 1});
        } else {
            cell[0] += value;
            ++cell[1];
        }
    }

    /** Average predicted turns for this room kind, or -1 when this run has no sample yet. */
    private static int mapEstTurns(String kind) {
        long[] cell = kind == null ? null : MAP_TURNS.get(kind);
        return cell == null || cell[1] == 0 ? -1 : (int) Math.round(cell[0] / (double) cell[1]);
    }

    /** Average solve time in ms for this room kind, or -1 when this run has no sample yet. */
    private static long mapEstMs(String kind) {
        long[] cell = kind == null ? null : MAP_MS.get(kind);
        return cell == null || cell[1] == 0 ? -1 : Math.round(cell[0] / (double) cell[1]);
    }

    /**
     * Combat kinds among the reachable nodes, for the preview buttons. Independent of whether the
     * advice could pick one node: two normal options are "indistinguishable", but the player still
     * wants to see that fight's turns/time.
     */
    public static java.util.List<String> previewKinds() {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        try {
            if (AbstractDungeon.player == null
                    || AbstractDungeon.screen != AbstractDungeon.CurrentScreen.MAP) {
                return out;
            }
            for (spirepilot.venture.VentureAdvisor.MapChoice c : ventureMapChoices) {
                String kind = c == null ? null : c.kind;
                if (("普通".equals(kind) || "精英".equals(kind) || "Boss".equals(kind))
                        && !out.contains(kind)
                        && spirepilot.venture.RunPeek.encounterKeyFor(kind) != null) {
                    out.add(kind);
                }
            }
        } catch (Throwable ignored) {
            return out;
        }
        return out;
    }

    /** First previewable combat kind; kept for callers that only need one. */
    public static String previewEncounterKind() {
        java.util.List<String> kinds = previewKinds();
        return kinds.isEmpty() ? null : kinds.get(0);
    }

    /** The first reachable node of a combat kind, for the solver-preview marker. */
    public static int[] previewNodeFor(String kind) {
        for (spirepilot.venture.VentureAdvisor.MapChoice c : ventureMapChoices) {
            if (c != null && kind != null && kind.equals(c.kind)) {
                return new int[]{c.row, c.col};
            }
        }
        return null;
    }

    /** All reachable nodes of a combat kind, so a path score can choose between same-kind nodes. */
    public static java.util.List<int[]> previewNodesFor(String kind) {
        java.util.ArrayList<int[]> out = new java.util.ArrayList<int[]>();
        for (spirepilot.venture.VentureAdvisor.MapChoice c : ventureMapChoices) {
            if (c != null && kind != null && kind.equals(c.kind)) {
                out.add(new int[]{c.row, c.col});
            }
        }
        return out;
    }

    private static final class PathInfo {
        final double score;
        final String text;

        PathInfo(double score, String text) {
            this.score = score;
            this.text = text;
        }
    }

    /** Best visible path starting at this node, two rows deep, by the map node weights. */
    public static double previewPathScore(int row, int col, double hpPct, int gold) {
        PathInfo p = bestPath(row, col, 0, hpPct, gold, 0, 0);
        return p == null ? Double.NEGATIVE_INFINITY : p.score;
    }

    public static String previewPathText(int row, int col, double hpPct, int gold) {
        PathInfo p = bestPath(row, col, 0, hpPct, gold, 0, 0);
        return p == null ? "" : p.text;
    }

    private static PathInfo bestPath(int row, int col, int depth, double hpPct, int gold,
                                     int normalIdx, int eliteIdx) {
        try {
            if (AbstractDungeon.map == null || row < 0 || row >= AbstractDungeon.map.size()) {
                return null;
            }
            java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> r =
                    AbstractDungeon.map.get(row);
            if (r == null || col < 0 || col >= r.size()) {
                return null;
            }
            com.megacrit.cardcrawl.map.MapRoomNode node = r.get(col);
            if (node == null || node.room == null) {
                return null;
            }
            String kind = Gameplay.roomKind(node.room);
            double weight = depth == 0 ? 1.0 : depth == 1 ? 0.7 : 0.4;
            double self = spirepilot.venture.VentureAdvisor.mapNodeScore(kind, hpPct, gold)
                    * weight;
            // Future combat names come from the same pre-generated sequences the game consumes:
            // normal fights take monsterList[0], then [1], ...; elites take eliteMonsterList[...].
            String label = kind;
            int nextNormal = normalIdx;
            int nextElite = eliteIdx;
            try {
                if ("普通".equals(kind) && AbstractDungeon.monsterList != null
                        && normalIdx >= 0 && normalIdx < AbstractDungeon.monsterList.size()) {
                    String n = spirepilot.venture.RunPeek.labelFor(
                            AbstractDungeon.monsterList.get(normalIdx));
                    if (!n.isEmpty()) {
                        label = kind + "(" + n + ")";
                    }
                    nextNormal = normalIdx + 1;
                } else if ("精英".equals(kind) && AbstractDungeon.eliteMonsterList != null
                        && eliteIdx >= 0 && eliteIdx < AbstractDungeon.eliteMonsterList.size()) {
                    String n = spirepilot.venture.RunPeek.labelFor(
                            AbstractDungeon.eliteMonsterList.get(eliteIdx));
                    if (!n.isEmpty()) {
                        label = kind + "(" + n + ")";
                    }
                    nextElite = eliteIdx + 1;
                } else if ("事件".equals(kind)) {
                    // "?" nodes may roll into a fight/shop/treasure on entry.
                    spirepilot.venture.RunPeek.Preview p =
                            spirepilot.venture.RunPeek.previewForNode(node);
                    if (p != null) {
                        label = p.event ? kind + "(" + p.name + ")" : p.text;
                    }
                }
            } catch (Throwable ignored) {
                // names are decoration; the path score still stands
            }
            if (depth >= 2) {
                return new PathInfo(self, label);
            }
            PathInfo bestChild = null;
            for (com.megacrit.cardcrawl.map.MapEdge e : node.getEdges()) {
                if (e == null) {
                    continue;
                }
                PathInfo child = bestPath(e.dstY, e.dstX, depth + 1, hpPct, gold,
                        nextNormal, nextElite);
                if (child != null && (bestChild == null || child.score > bestChild.score)) {
                    bestChild = child;
                }
            }
            if (bestChild == null) {
                return new PathInfo(self, label);
            }
            return new PathInfo(self + bestChild.score, label + "→" + bestChild.text);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Screen position of the advised map node, or null when the map is not the current screen. */
    public static float[] ventureMapMarker() {
        try {
            if (!spirepilot.venture.VentureMode.enabled()
                    || AbstractDungeon.screen != AbstractDungeon.CurrentScreen.MAP) {
                return null;
            }
            // The solver-preview recommendation, once it exists, owns the marker. It carries the
            // exact first node (two normal nodes are separated by their two-row path, not by the
            // immediate encounter, which is identical).
            int[] p = spirepilot.venture.PreviewSession.recommendedNode();
            if (p == null) {
                String rec = spirepilot.venture.PreviewSession.recommendedKind();
                p = rec == null ? null : Gameplay.previewNodeFor(rec);
            }
            if (p != null) {
                if (AbstractDungeon.map != null
                        && p[0] >= 0 && p[0] < AbstractDungeon.map.size()) {
                    java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> row =
                            AbstractDungeon.map.get(p[0]);
                    if (row != null && p[1] >= 0 && p[1] < row.size()) {
                        com.megacrit.cardcrawl.map.MapRoomNode n = row.get(p[1]);
                        if (n != null && n.hb != null) {
                            return new float[]{n.hb.cX, n.hb.cY};
                        }
                    }
                }
            }
            if (ventureMapNode == null || ventureMapNode.hb == null) {
                return null;
            }
            return new float[]{ventureMapNode.hb.cX, ventureMapNode.hb.cY};
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** One reachable starting/next node, with its one-row lookahead and observed cost. */
    private static void addMapChoice(
            java.util.List<spirepilot.venture.VentureAdvisor.MapChoice> choices,
            com.megacrit.cardcrawl.map.MapRoomNode node, int row, int col) {
        if (node == null || node.room == null) {
            return;
        }
        java.util.ArrayList<String> next = new java.util.ArrayList<String>();
        try {
            for (com.megacrit.cardcrawl.map.MapEdge e2 : node.getEdges()) {
                if (e2 == null || e2.dstY < 0 || e2.dstY >= AbstractDungeon.map.size()) {
                    continue;
                }
                java.util.List<com.megacrit.cardcrawl.map.MapRoomNode> nrow =
                        AbstractDungeon.map.get(e2.dstY);
                if (nrow == null || e2.dstX < 0 || e2.dstX >= nrow.size()) {
                    continue;
                }
                com.megacrit.cardcrawl.map.MapRoomNode nn = nrow.get(e2.dstX);
                if (nn != null && nn.room != null) {
                    next.add(Gameplay.roomKind(nn.room));
                }
            }
        } catch (Throwable ignored) {
            // no lookahead is still a valid choice
        }
        String kind = Gameplay.roomKind(node.room);
        choices.add(new spirepilot.venture.VentureAdvisor.MapChoice(
                row, col, kind, next.toArray(new String[next.size()]),
                Gameplay.mapEstTurns(kind), Gameplay.mapEstMs(kind)));
    }

    private static String roomKind(com.megacrit.cardcrawl.rooms.AbstractRoom room) {
        if (room instanceof com.megacrit.cardcrawl.rooms.MonsterRoomElite) {
            return "精英";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.RestRoom) {
            return "休息";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.ShopRoom) {
            return "商店";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.TreasureRoom) {
            return "宝箱";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.EventRoom) {
            return "事件";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.MonsterRoomBoss) {
            return "Boss";
        }
        if (room instanceof com.megacrit.cardcrawl.rooms.MonsterRoom) {
            return "普通";
        }
        return "未知";
    }

    public static List<String> lines() {
        String expandFailures = Solver.expandFailures();
        // B119 (m02060): while the menu is up, say we are paused. A progress bar whose percentage
        // stopped moving (because the slice is held) would read as a stall, which is the one thing
        // the panel must never look like.
        if (paused && (quick != null || deep != null)) {
            ArrayList<String> held = new ArrayList<String>();
            held.add("Spire Pilot  [计算已暂停]");
            held.add("游戏暂停中：计算和自动出牌一起停住，恢复游戏后接着算（暂停时间不计入预算）");
            return held;
        }
        if (deep != null) {
            ArrayList<String> progress = new ArrayList<String>();
            long elapsed = now() - deepStartedAt;
            long cap = Math.max(1L, deepBudgetMs);
            int pct = spirepilot.ui.DeepBudget.unlimited(cap)
                    ? -1 : (int)Math.min(95L, elapsed * 100L / cap);
            progress.add(pct < 0
                    ? "Spire Pilot  [深度搜索中 · 不限时]"
                    : "Spire Pilot  [深度搜索中 " + pct + "% · 未求解 " + (100 - pct) + "%]");
            // m19420 (user "这文字写的很low，很无趣"): the same rewrite the 计算 path got. A number
            // first, then what it buys; no engine vocabulary ("beam=10 layers=69" was the old tail)
            // and no node count the subtitle row already carries.
            if (pct < 0) {
                progress.add("已算 " + (elapsed / 1000) + " 秒 · 没有时限 · "
                        + deep.nodes() + " 条世界线 · 当前最优 " + deep.bestActions() + " 步");
            } else {
                long left = Math.max(0L, cap - elapsed);
                progress.add(progressBar(pct) + " " + pct + "%   已算 " + (elapsed / 1000) + " 秒 / "
                        + budgetText(cap) + "   还剩 " + (left / 1000) + " 秒 · "
                        + deep.nodes() + " 条世界线 · 当前最优 " + deep.bestActions() + " 步");
            }
            String deepHorizon = horizonText(deep);
            if (!deepHorizon.isEmpty()) {
                progress.add(deepHorizon);
            }
            if (!expandFailures.isEmpty()) {
                progress.add("引擎异常: " + expandFailures);
            }
            progress.add("再点「计算」就停下，手里这条最优线会留着");
            return progress;
        }
        if (quick != null) {
            ArrayList<String> progress = new ArrayList<String>();
            long elapsed = now() - quickStartedAt;
            long cap = Math.max(1L, quick.budgetMs());
            if (spirepilot.ui.DeepBudget.unlimited(cap)) {
                // Unlimited: no percentage bar, because there is nothing to be a percentage of.
                // The worldline line below is the progress indicator (P2-12).
                progress.add("Spire Pilot  [计算中 · 不限时]");
                // m19410: "（不限，一直算到分叉跑完或再点「计算」）" stated the rule and nothing else.
                // The number first, then what the wait is worth.
                progress.add("已算 " + (elapsed / 1000) + " 秒 · 没有时限，算到分叉跑完，或你再点一次");
            } else {
                int pct = (int)Math.min(95L, elapsed * 100L / cap);
                long left = Math.max(0L, cap - elapsed);
                progress.add("Spire Pilot  [计算中 " + pct + "% · 未求解 " + (100 - pct) + "%]");
                progress.add(progressBar(pct) + " " + pct + "%   已用 " + (elapsed / 1000) + "s / "
                        + (cap / 1000) + "s   剩 " + (left / 1000) + "s");
            }
            String horizon = horizonText(quick);
            if (!horizon.isEmpty()) {
                progress.add(horizon);
            }
            // m19410: this row used to end with quick.phase() -- "窄搜 beam=10 layers=69" -- which is
            // the search's own vocabulary, not the player's, and its node count repeated the subtitle
            // row verbatim. What a player wants from this row is the answer being held: how many
            // worldlines went in, and how long the best line is so far.
            progress.add(worldlineText(quick)
                    + "   ·   当前最优 " + quick.bestActions() + " 步"
                    + (quick.bestActions() <= 0 ? "（还没找到能赢的线）" : "（还没证明最优）"));
            // B115 (m00748): the line the search is holding right now. It is NOT the plan: it has not
            // been replayed, so the row says so and the turn rows stay empty until finishQuick().
            if (previewLine != null) {
                progress.add(previewLine);
                publishPreviewRoute();
            }
            long stalled = quick.stalledMs();
            if (stalled >= 3000L) {
                progress.add("⚠ 已经 " + (stalled / 1000) + " 秒没有新进展，可能卡在某次结算上；再点「计算」可以停");
            }
            if (!expandFailures.isEmpty()) {
                progress.add("引擎异常: " + expandFailures);
            }
            // B149 (user m12829 #3): "再点一次算下一轮" was not true -- a second click does not start
            // another round, and the plan is already the best line this search found. Say only what
            // the click does.
            progress.add("再点「计算」就采用当前最优线");
            return progress;
        }
        ArrayList<String> rows = new ArrayList<String>();
        // B32: once a plan exists its own row already states the result, so repeating the status in
        // the title row printed the same sentence twice (reported as 重复出现的文本).
        // m19237: the player does not want the internal bookkeeping on screen. "渲染已修复 6" and
        // "UI状态已还原" were already written to solver.log (where they belong); showing them here only
        // raised the question of what they meant.
        // m19410 (user: the strip reads dry): the title row used to print the raw `status` field,
        // and one of its values is the English word "idle" -- a player saw "Spire Pilot  [idle]".
        // Internal states are for the log; the panel says what the player is looking at.
        rows.add("Spire Pilot" + (plan == null && !statusText(status).isEmpty()
                        ? "  [" + statusText(status) + "]" : "")
                + (Hud.failures() > 0 ? "   HUD ERRORS: " + Hud.failures() : ""));
        // B195 (user 2026-11-19): every protective stop keeps the plan on purpose, and the title row
        // above only prints status when there is NO plan -- so "why did it stop" was invisible in
        // exactly the case the player needed it. This row is the stop reason, shown while the plan
        // it stopped on is still on screen; pressing 计算 or 自动 clears it.
        if (plan != null && !stopNote.isEmpty()) {
            rows.add("已停：" + stopNote);
        }
        if (!Solver.expandFailures().isEmpty()) {
            rows.add("引擎异常（搜索分支被丢弃）: " + Solver.expandFailures());
        }
        if (plan == null) {
            // B36: the route strip is a SEPARATE list from the text rows, and only buildRoute()
            // clears it. Before a plan exists this early return skipped that call, so the pills from
            // the previous fight stayed on screen (reported: "a new fight still shows the last
            // fight\s play suggestions"). Clear both here; Panel also refuses to draw a strip
            // without a plan, so a path that never reaches lines() cannot resurrect one either.
            route.clear();
            rowSteps.clear();
            lastHorizonText = "";
            // A1 (venture advisor): a read-only recommendation while a card reward is open. It does
            // not pick anything; the player still clicks the card.
            String venture = Gameplay.ventureHint();
            if (!venture.isEmpty()) {
                rows.add(venture);
            }
            // m19410: "（真实引擎镜像 + beam 搜索）" is how the README describes the engine, not
            // how a player asks for help. The hint now says what pressing the button gets you.
            rows.add("点「计算」，让我把这场算一遍");
            return rows;
        }
        if (pending != null) {
            rows.add("正在执行: " + Gameplay.pending.action.label + "（等待游戏推进）");
        }
        // B33: the header rows for 来源 / 难度 / 预算 / 遗物 / 面板按钮 were removed. The player asked
        // for STS2's minimal panel (result, damage, node count), and the rest is in solver.log.
        if (!escapeNote.isEmpty()) {
            rows.add(escapeNote);
        }
        if (lastRisk != null) {
            // The prediction is taken when the cursor reaches the end-turn step, so this row is the
            // advance warning the player acts on, not a report of something already done. Safe end
            // turns print nothing: the number would only be bookkeeping.
            String riskRow = lastRisk.displayText(Gameplay.playerMaxHp());
            if (!riskRow.isEmpty()) {
                rows.add(riskRow + (lethalConfirmed
                        ? "\uff1b\u518d\u70b9\u4e00\u6b21\u8fd9\u4e00\u6b65\u5c31\u771f\u7684\u4f1a\u7ed3\u675f\u56de\u5408" : ""));
            }
        }
        // Every mod is accepted (m11229), so there is no "uncertified" wording any more; the panel
        // still says when the fight contains mod content, because that is worth knowing.
        boolean modContent = origin != null && !origin.vanilla;
        if (!history.isEmpty()) {
            int first = Math.max(0, history.size() - 3);
            StringBuilder executed = new StringBuilder("已执行 ");
            executed.append(history.size()).append(" 步:");
            for (int i = first; i < history.size(); ++i) {
                executed.append(i == first ? " " : " | ").append(Gameplay.history.get(i).action.label);
            }
            rows.add(executed.toString());
        }
        // B160 (user m15722): the potion-outlook row is gone from the panel. The forecast still drives
        // the credit in Solver.score; the panel line was never a decision the player makes here.
        // m19237: the growth rows (P2-35/P2-36) are gone from the panel. The player's point was that
        // listing the pricing rules under the plan is not information about this fight; the budgets
        // still drive the score and are still printable from settings/log when someone wants them.
        String healingRow = PostCombatHealing.describe();
        if (!healingRow.isEmpty()) {
            rows.add(healingRow);
        }
        // B164 (user m17363): what the reward screen pays is part of what winning this fight is worth,
        // and the plan is chosen on that difference (killing the Looter instead of letting it run).
        // m17808: it stays OUT of the panel -- the value is an input to the choice, not a readout the
        // player acts on; the plan's log line carries it ("loot : ...") when someone needs the numbers.
        rows.add(spirepilot.search.PlanText.headline(Gameplay.plan)
                + (lastHorizonText.isEmpty() ? "" : " \u00b7 " + lastHorizonText)
                + (modContent ? "（含 mod 内容：按真实引擎模拟）" : "")
                // m19237: "预计掉血 N" repeated what the headline and the turn rows already say, and
                // "N 回合" was the plan's total turn count, so on turn 2 it still read "1 回合".
                + " · " + Gameplay.plan.nodes + " 节点 · " + Gameplay.plan.millis + "ms"
                + (Gameplay.plan.potionsUsed > 0 ? " · 药水 " + Gameplay.plan.potionsUsed : "")
                + (verified > 0 ? " · 已校验 " + verified + " 步" : "")
                + (autopilot ? " · 自动执行中 · " + AutoPace.label() : ""));
        // B192 (user 2026-11-18): "结束回合 | 结束回合" under a proven win is correct when the
        // enemies leave instead of dying (a Looter flees), but without this row the plan reads as
        // the solver doing nothing. Empty for every ordinary plan.
        String leaving = spirepilot.search.PlanText.leavingNote(Gameplay.plan);
        if (!leaving.isEmpty()) {
            rows.add(leaving);
        }
        // The actions are no longer text rows: they live in the turn rows of the pill strip (see
        // route() and Panel.drawRoute), which can hold the whole plan and scroll instead of folding.
        rowSteps.clear();
        buildRoute();
        // B165 (user m17993): the legend for the '*' marks, only when this plan actually has one.
        if (Gameplay.plan != null && Gameplay.plan.plan != null) {
            for (int i = 0; i < Gameplay.plan.plan.size(); ++i) {
                if (Gameplay.plan.plan.get(i).action.rngNormalized) {
                    rows.add("* 该步开屏随机已归一（一次开屏只抽一次；手打若沿用原版逐帧重抽，随机流会不同）");
                    break;
                }
            }
        }
        // B211 (upstream 1.0.10): once the fight is over the route stays on the panel, so the row that
        // says how it ended must stay too. status is normally shown only when there is no plan.
        if (!inCombat && plan != null && status != null && status.startsWith("本场已结束")) {
            rows.add(status);
        }
        // m22405: the old "未展开（会打开选择提示）: ..." row was a development note, not something the
        // player can act on. The list is still collected (Legal.promptCards) and still lands in the log.
        return rows;
    }

    /** The planned route grouped by turn; empty before a plan exists. */
    public static List<spirepilot.ui.RouteRow> route() {
        return route;
    }

    /** Index of the next planned step (0 when the plan should be replanned). */
    public static int currentStep() {
        return Gameplay.step;
    }

    /**
     * Groups the current plan into one row per turn, one pill per action.
     *
     * <p>This replaces the old per-action text rows. Those had to stop at 16 rows and fold everything
     * past the next turn, so the player could only see the few steps around the cursor (reported: the
     * panel cannot be scrolled to see what comes later). A turn row holds all of its actions and the
     * renderer scrolls the whole strip, so the plan is always fully readable.
     *
     * <p>Repeated identical actions in the same turn are still merged into one pill with a xN suffix,
     * exactly like the old rows: four Strikes are one decision, not four.
     */
    private static void buildRoute() {
        route.clear();
        if (plan == null || plan.plan == null || plan.plan.isEmpty()) {
            return;
        }
        // B33 / B85: Step.turn is now the turn the step was TAKEN in, so the end-turn action that
        // closes turn N reports N and sits on the same row as that turn's cards (the player reads
        // 结束回合, and the damage taken after it, as the end of turn N). A card that presses End
        // Turn (Vault) reports N too, and the steps it unlocks report N+1 -- one rule, no guessing.
        int[] shown = new int[plan.plan.size()];
        for (int i = 0; i < plan.plan.size(); ++i) {
            Solver.Step st = plan.plan.get(i);
            shown[i] = st.turn;
        }
        int currentTurn = Integer.MIN_VALUE;
        spirepilot.ui.RouteRow current = null;
        int rowFirst = 0;
        boolean forecastShown = false;
        for (int i = 0; i < plan.plan.size(); ++i) {
            Solver.Step st = plan.plan.get(i);
            // P1: the executable prefix and the display forecast are drawn as two sections. The
            // boundary is Result.executableSteps -- the same number ExecutableStep refuses past, not
            // a per-step padding flag.
            if (i == plan.executableSteps && i < plan.plan.size() && !forecastShown) {
                forecastShown = true;
                route.add(new spirepilot.ui.RouteRow("推演",
                        "以下回合只用于展示，不会自动执行"));
            }
            if (shown[i] != currentTurn) {
                // B122 (user m02740): a turn can end without the player ending it -- 昏睡
                // (TrancePower) presses End Turn at the start of the turn it skips. That turn has no
                // step of its own, so it gets a row of its own instead of the number jumping.
                if (currentTurn != Integer.MIN_VALUE && shown[i] > currentTurn + 1) {
                    for (int t = currentTurn + 1; t < shown[i]; ++t) {
                        spirepilot.ui.RouteRow auto = new spirepilot.ui.RouteRow(
                                "第 " + t + " 回合", "自动结束");
                        auto.add("结束回合（自动）", -1);
                        route.add(auto);
                    }
                }
                currentTurn = shown[i];
                rowFirst = i;
                current = new spirepilot.ui.RouteRow("第 " + currentTurn + " 回合",
                        turnStats(rowFirst, currentTurn, shown));
                route.add(current);
            }
            int repeats = 1;
            if (!st.action.isEndTurn()) {
                while (i + repeats < plan.plan.size()
                        && shown[i + repeats] == shown[i]
                        && plan.plan.get(i + repeats).action.label.equals(st.action.label)) {
                    ++repeats;
                }
            }
            StringBuilder label = new StringBuilder(st.action.label);
            if (st.action.padding) {
                // 1.9.6 (user): padding is the display tail -- the search never chose these turns.
                // Unmarked, three forecast end turns read as the recommendation that got the player
                // killed. Say it on the pill; the autopilot will not execute them either way.
                label.append("（推演）");
            }
            if (repeats > 1) {
                label.append(" ×").append(repeats);
            }
            // B124 (user m03444): the cards the fight played by itself while this step ran. They are
            // part of what the step did, so they belong on the step, not in a separate row: 唐 plays
            // up to its stack count every turn and a plan that hides them looks like it played less.
            label.append(autoPlaySuffix(st.action));
            // B165 (user m17993): this step drew through the normalized open-screen random
            // (Discovery/power potion generates once per activation). A hand-played sequence that
            // kept the untouched game's per-frame re-rolls would be on another random stream, so
            // the step is marked and one legend line below the plan explains the mark.
            if (st.action.rngNormalized) {
                label.append(" *");
            }
            String delta = st.targetDelta();
            if (!delta.isEmpty()) {
                label.append("  ").append(delta);
            }
            if (st.action.isEndTurn() && i > 0) {
                int hpLost = Math.max(0, plan.plan.get(i - 1).hp - st.hp);
                if (hpLost > 0) {
                    label.append("  预计 -").append(hpLost).append(" HP");
                }
            }
            current.add(label.toString(), i);
            i += repeats - 1;
        }
    }

    /**
     * The numbers on one turn row: HP from before its first action to after its last one (which
     * includes the enemy turn when the player closed the turn there), plus the energy and block as
     * they stand when the player ends the turn.
     */
    private static String turnStats(int rowFirst, int turn, int[] shown) {
        Solver.Step start = plan.plan.get(rowFirst);
        // A step's hp is read AFTER the action, so the first row would otherwise start at the HP
        // its own first card left behind. Result.startHp is the HP the plan started from (-1 when a
        // caller built a Result by hand), so the row still shows a real number in that case.
        int hpBefore = rowFirst > 0 ? plan.plan.get(rowFirst - 1).hp
                : (plan.startHp >= 0 ? plan.startHp : start.hp);
        Solver.Step last = null;
        Solver.Step beforeEndTurn = null;
        for (int i = rowFirst; i < plan.plan.size() && shown[i] == turn; ++i) {
            Solver.Step step = plan.plan.get(i);
            last = step;
            if (!step.action.isEndTurn()) {
                beforeEndTurn = step;
            }
        }
        Solver.Step numbers = beforeEndTurn != null ? beforeEndTurn : last;
        if (numbers == null) {
            return "";
        }
        int hpEnd = last == null ? hpBefore : last.hp;
        return "HP " + hpBefore + " → " + hpEnd + "   能量 " + numbers.energy
                + (numbers.block > 0 ? "   格挡 " + numbers.block : "");
    }

    private static String join(List<String> items, int max) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < items.size() && i < max; ++i) {
            if (i > 0) {
                text.append(", ");
            }
            text.append(items.get(i));
        }
        if (items.size() > max) {
            text.append(" \u7b49 ").append(items.size()).append(" \u5f20");
        }
        return text.toString();
    }

    private static void syncMarkers() {
        if (plan == null || step >= Gameplay.plan.plan.size()) {
            Hud.markStep(-1, -1, false);
            return;
        }
        Solver.Step step = Gameplay.plan.plan.get(Gameplay.step);
        // Identity first: the hand is rebuilt as cards are drawn and discarded, so the index in a
        // plan can already point at the neighbour of the intended card by the time we draw.
        // A card the sandbox created (a Shiv) has a sandbox-local uuid, so resolve it to the LIVE
        // card first and mark that one. When nothing matches, mark nothing: drawing over a neighbour
        // is the B21 bug.
        String markUuid = step.action.cardUuid;
        if ("card".equals(step.action.kind)) {
            AbstractCard live = Gameplay.liveCardFor(step.action);
            markUuid = live == null || live.uuid == null ? "" : live.uuid.toString();
        }
        Hud.markStep(markUuid, step.action.handIndex, step.action.targetIndex,
                step.action.isEndTurn());
        Log.info("markers: step=" + Gameplay.step + " kind=" + step.action.kind + " uuid=" + step.action.cardUuid + " card=" + step.action.handIndex + " target=" + step.action.targetIndex + " label=" + step.action.label);
    }

    private static void rememberExecuted() {
        if (plan == null) {
            return;
        }
        int n = Math.min(step, Gameplay.plan.plan.size());
        for (int i = 0; i < n; ++i) {
            history.add(Gameplay.plan.plan.get(i));
        }
    }

    public static boolean replanFromCurrentState(String reason) {
        if (!Gameplay.inRoomCombat()) {
            return false;
        }
        // B40: the same guard as in maybeAutopilot, one level deeper. Searching a board whose turn is
        // still resolving produces a plan that is one turn behind the moment it lands.
        if (!Gameplay.engineSettled()) {
            Log.info("replan deferred (" + reason + "): the engine is still resolving an action");
            return false;
        }
        int liveTurn = GameActionManager.turn;
        if (plan != null) {
            Gameplay.rememberExecuted();
        }
        boolean resumeAutopilot = autopilot;
        pending = null;
        World.forceRestore();
        String cacheKey = PlanCache.key(Digest.ofCurrent(), AbstractDungeon.ascensionLevel, EscapePolicy.mode().label, origin == null ? "?" : origin.describe());
        Solver.Result cached = PlanCache.get(cacheKey);
        if (cached != null && !Gameplay.startsInLiveTurn(cached, liveTurn)) {
            Log.warn("replan rejected the cached plan: it starts in an earlier turn than " + liveTurn + "");
            cached = null;
        }
        if (cached != null) {
            plan = cached;
            planBuiltAt = now();
            step = 0;
            verified = 0;
            exhaustedReplans = 0;
            staleReplans = 0;
            autopilot = resumeAutopilot;
            status = reason + "：缓存命中（未重新搜索）";
            Gameplay.syncMarkers();
            return true;
        }
        // B42 (user m12219): this used to be a BLOCKING 4 second search. On a board that needed a little
        // more work the search hit its TIME limit and handed back the longest survival line, which the
        // autopilot then played turn after turn -- in a fight the player knew was winnable. A replan is
        // a real search: the same budget and the same slicing as F8 (A0), and the autopilot waits for it
        // instead of guessing from four seconds.
        autopilot = resumeAutopilot;
        if (!Gameplay.startReplanSearch(reason, cacheKey)) {
            status = reason + "：重算没开始（已有搜索在跑）；可自己出牌，或点「计算」";
            return false;
        }
        return true;
    }

    /**
     * B42: start an autopilot replan as a sliced search with the FULL budget (A0), not a 4 s guess.
     *
     * <p>Returns true when the search is running. The autopilot keeps its flag and waits; when the job
     * finishes, {@link #finishQuick()} adopts the line and words a time-limited survival line honestly
     * (a time limit is not proof the fight is lost).
     */
    static boolean startReplanSearch(String reason, String cacheKey) {
        if (deep != null || quick != null) {
            Log.info("replan search skipped (" + reason + "): a search is already running");
            return false;
        }
        quickScreenReplan = false;
        quickScreenSig = null;
        quickScreenReason = null;
        screenReplanCancelled = false;
        screenReplanFailedSig = "";
        spirepilot.mirror.SongZangRenBridge.push();
        try {
            String digest = Digest.ofCurrent();
            RenderState.Snap render = RenderState.capture();
            ViewState view = ViewState.capture();
            World liveRoot = World.captureLive();
            long budgetMs = quickBudget();
            boolean expensive = quickNarrowDeep();
            quickCacheKey = cacheKey;
            quickBefore = digest;
            Gameplay.beginSearchAudit(render);
            quickView = view;
            quickStartedAt = now();
            quickHookMutedBefore = spirepilot.mirror.HookQuiet.mutedCount();
            quickIsReplan = true;
            quickReason = reason;
            spirepilot.search.Solver.resetSlowSteps(); // B170
            quick = new spirepilot.search.QuickSession(liveRoot, budgetMs, expensive);
            Gameplay.clearPreview();
            Hud.markStep(-1, -1, false);
            status = reason + "：正在重算（用满预算）…";
            Log.info("replan search: started, budget=" + budgetMs + "ms narrow=" + expensive + " reason=" + reason);
            return true;
        }
        catch (Throwable error) {
            World.forceRestore();
            quick = null;
            quickIsReplan = false;
            quickReason = null;
            Log.warn("replan search failed: " + error);
            return false;
        }
    }

    /**
     * B200: a mod opened a picker outside the planned line. Search from that screen with a short
     * budget, and let finishQuick adopt the line only if the same screen is still open with the same
     * offers. Failure is the old B158 stop, never a guess.
     */
    static boolean startScreenReplan(String reason) {
        if (deep != null || quick != null) {
            return false;
        }
        if (!spirepilot.mirror.ScreenAssist.enabled()) {
            return false;
        }
        if (!Gameplay.inRoomCombat() || Driver.combatOver()) {
            return false;
        }
        Driver.SelectionKind kind = Driver.selectionKind();
        if (kind == null || kind == Driver.SelectionKind.NONE || kind == Driver.SelectionKind.OTHER) {
            return false;
        }
        if (Driver.isAwaitingCardChoice()) {
            return false;
        }
        String sig = Gameplay.screenSignature();
        if (sig.isEmpty() || sig.equals(screenReplanFailedSig)) {
            return false;
        }
        try {
            if (Driver.selectionCandidates().isEmpty()) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
        try {
            spirepilot.mirror.SongZangRenBridge.push();
            RenderState.Snap render = RenderState.capture();
            ViewState view = ViewState.capture();
            World liveRoot = World.captureLive();
            long full = Gameplay.quickBudget();
            long budget = full <= 0L
                    ? SCREEN_REPLAN_MS
                    : Math.max(SCREEN_REPLAN_MIN_MS, Math.min(SCREEN_REPLAN_MS, full));
            quickCacheKey = null;
            // The digest does not carry screen state; the screen signature is the guard that matters.
            quickBefore = null;
            Gameplay.beginSearchAudit(render);
            quickView = view;
            quickStartedAt = now();
            quickHookMutedBefore = spirepilot.mirror.HookQuiet.mutedCount();
            quickScreenReplan = true;
            quickScreenSig = sig;
            quickScreenReason = reason;
            screenReplanCancelled = false;
            quickIsReplan = false;
            quickReason = null;
            quickHorizonText = "";
            spirepilot.search.Solver.resetSlowSteps();
            quick = new spirepilot.search.QuickSession(liveRoot, budget, false);
            Gameplay.clearPreview();
            Hud.markStep(-1, -1, false);
            status = "这一屏计划里没有答案：正在现场求解（最多 " + (budget / 1000) + " 秒）…";
            Log.info("screen replan: started kind=" + kind + " budget=" + budget + "ms reason="
                    + reason + " | sig=" + sig);
            return true;
        } catch (Throwable error) {
            World.forceRestore();
            quick = null;
            quickScreenReplan = false;
            quickScreenSig = null;
            quickScreenReason = null;
            screenReplanCancelled = false;
            Log.warn("screen replan: could not start: " + error);
            return false;
        }
    }

    /** B200: called only from the two no-plan screen branches; never from a normal solve. */
    private static boolean tryScreenReplanForAutopilot(String reason) {
        return autopilot && Gameplay.startScreenReplan(reason);
    }

    /**
     * B200: the open screen, its offers and its turn must still be the ones the search saw. The
     * adopted plan must start with the answer to that screen -- never a card play, never a guess.
     */
    private static boolean screenReplanFits(Solver.Result r, String sig) {
        if (r == null || r.plan == null || r.plan.isEmpty()) {
            return false;
        }
        Solver.Step first = r.plan.get(0);
        if (first == null || first.action == null || !first.action.isSelection()) {
            return false;
        }
        if (first.turn != GameActionManager.turn) {
            return false;
        }
        String current = Gameplay.screenSignature();
        if (current.isEmpty() || sig == null || !sig.equals(current)) {
            return false;
        }
        return Gameplay.selectionAnswerFits(first.action);
    }

    private static void failScreenReplan(String sig, String why) {
        if (sig != null && !sig.isEmpty()) {
            screenReplanFailedSig = sig;
        }
        String message = "这一屏计划里没有答案（实机开了沙盒没算到的界面）；自动出牌已停下，请你选，选完点「自动」继续";
        Log.warn("screen replan: not adopted (" + why + ") | sig=" + sig);
        Gameplay.stopAutopilot(message);
    }

    /**
     * B200: the current plan's next step is already the answer to the open screen. The latent-screen
     * path must leave it to maybeAutopilot instead of starting a second search or stopping.
     */
    private static boolean plannedAnswerForOpenScreen() {
        if (plan == null || plan.plan == null || step < 0 || step >= plan.plan.size()) {
            return false;
        }
        Solver.Step next = plan.plan.get(step);
        return next != null && next.action != null && next.action.isSelection()
                && Driver.selectionKind() != Driver.SelectionKind.NONE
                && Gameplay.selectionAnswerFits(next.action);
    }

    private static String screenSignature() {
        try {
            Driver.SelectionKind kind = Driver.selectionKind();
            if (kind == null || kind == Driver.SelectionKind.NONE) {
                return "";
            }
            return kind.name() + "|" + GameActionManager.turn + "|"
                    + Driver.namesOf(Driver.selectionCandidates()) + "|"
                    + Driver.uuidsOf(Driver.selectionCandidates());
        } catch (Throwable t) {
            return "";
        }
    }

    /** Budget the next solve (or replan) will use; the gate checks a replan uses the same number as F8. */
    public static long solveBudgetForTest() {
        return quickBudget();
    }

    /** True while an autopilot replan (not an F8 solve) is the search in flight (B42). */
    public static boolean replanSearching() {
        return quick != null && quickIsReplan;
    }

    public static void markStepsExecutedForTest(int n) {
        if (plan == null) {
            return;
        }
        step = Math.min(n, Gameplay.plan.plan.size());
    }

    public static int historySize() {
        return history.size();
    }

    public static void solveLive() {
        if (deep != null) {
            status = "深度搜索进行中：点「计算」停止";
            return;
        }
        String digestAfterSearch;
        Solver.Result found;
        history.clear();
        replans = 0;
        driftReplans = 0;
        stepTarget = -1;
        autopilot = false;
        pending = null;
        lethalConfirmed = false;
        lastRisk = null;
        Hud.demoOff();
        World.forceRestore();
        origin = ContentOrigin.inspect();
        Log.info("content: " + origin.describe());
        String blocked = Gameplay.blockedReason();
        if (blocked != null) {
            status = Gameplay.refusalText(blocked);
            Log.info("solve refused: " + blocked);
            return;
        }
        long startedAt = now();
        String digestBeforeSearch = Digest.ofCurrent();
        RenderState.Snap renderSnap = RenderState.capture();
        ViewState viewSnap = ViewState.capture();
        String cacheKey = PlanCache.key(digestBeforeSearch, AbstractDungeon.ascensionLevel, EscapePolicy.mode().label, origin == null ? "?" : origin.describe());
        Solver.Result cached = PlanCache.get(cacheKey);
        if (cached != null && !Gameplay.cacheFits(cached)) {
            // A cached plan that cannot even start in the live hand is not an answer. This is the
            // guard for a cache key that silently stopped covering a state component: a stale plan
            // would be rendered and, worse, executed.
            Log.warn("plan cache: hit rejected, does not fit the live hand | digest=" + digestBeforeSearch);
            cached = null;
        }
        if (cached != null) {
            plan = cached;
            planBuiltAt = now();
            step = 0;
            drift = 0;
            lastRisk = null;
            lethalConfirmed = false;
            Gameplay.syncMarkers();
            status = "\u7f13\u5b58\u547d\u4e2d\uff08\u672a\u91cd\u65b0\u641c\u7d22\uff09";
            Log.info("solve: cache hit, steps=" + cached.plan.size() + " ascension="
                    + AbstractDungeon.ascensionLevel + " | digest=" + digestBeforeSearch);
            return;
        }
        try {
            spirepilot.mirror.SongZangRenBridge.push();
            World liveRoot = World.captureLive();
            boolean bossRoom = AbstractDungeon.getCurrRoom() instanceof MonsterRoomBoss;
            int aliveMonsters = 0;
            try {
                ArrayList monsters = AbstractDungeon.getMonsters().monsters;
                for (int i = 0; i < monsters.size(); ++i) {
                    AbstractMonster monster = (AbstractMonster)monsters.get(i);
                    if (monster == null || monster.currentHealth <= 0 || monster.isDying) continue;
                    ++aliveMonsters;
                }
            }
            catch (Throwable ignored) {
                // a missing monster list just means the single-monster budget
            }
            long budgetMs = bossRoom ? 8000L : (aliveMonsters >= 5 ? 12000L : (aliveMonsters >= 3 ? 8000L : (aliveMonsters >= 2 ? 5000L : 3000L)));
            // P2-2d: a phase boss (or a fight whose monsters have a lot of HP) gets ONE narrow-deep
            // pass with the whole budget. A portfolio splits the budget across members, and measured
            // on Awakened One the deep member never got enough time to pass 15 layers.
            int bossHp = 0;
            try {
                for (int i = 0; i < AbstractDungeon.getMonsters().monsters.size(); i++) {
                    AbstractMonster m = AbstractDungeon.getMonsters().monsters.get(i);
                    if (m != null && m.maxHealth > bossHp) {
                        bossHp = m.maxHealth;
                    }
                }
            } catch (Throwable ignored) {
                // a missing monster list just means the normal portfolio
            }
            boolean expensive = bossRoom || bossHp >= 200;
            found = expensive
                    ? Solver.solve(liveRoot, 10, 96, budgetMs)
                    : Solver.solvePortfolio(liveRoot, budgetMs);
            if (expensive && !found.win && !found.escaped) {
                // one wide pass with whatever is left, so a found short line is not the only answer
                Solver.Result widePass = Solver.solve(liveRoot, 40, 40, Math.max(800L, budgetMs / 3L));
                if (widePass.win && !found.win) {
                    found = widePass;
                }
            }
            // B226 (upstream 1.0.22): same rule on the blocking path -- a half line is not a plan.
            if (found.lineFinished || found.win) {
                PlanCache.put(cacheKey, found);
            } else {
                Log.info("plan cache: not stored (blocking solve, no win, lineFinished=false, reason="
                        + found.reason + ")");
            }
            // The digest is printed on purpose: when a verdict looks wrong the first question is
            // "was this really the position you were in", and a stored digest is the only way to
            // answer it from a log after the fight is over.
            Log.info("solve: stored plan | " + (found.win ? "win" : "no-win") + " digest="
                    + digestBeforeSearch);
            digestAfterSearch = Digest.ofCurrent();
        }
        catch (Throwable error) {
            World.forceRestore();
            status = "solve failed: " + error;
            Log.error("solve failed", error);
            return;
        }
        if (!digestBeforeSearch.equals(digestAfterSearch)) {
            status = "solver corrupted the live fight";
            Log.error("LIVE STATE CHANGED DURING SEARCH", null);
            return;
        }
        List<String> renderDiffs = RenderState.diff(renderSnap, RenderState.capture());
        renderRepairs = 0;
        renderRepairDetail = "";
        if (!renderDiffs.isEmpty()) {
            for (int i = 0; i < renderDiffs.size() && i < 20; i++) {
                Log.warn("RENDER STATE CHANGED BY SEARCH: " + renderDiffs.get(i));
            }
            renderRepairs = RenderState.repair(renderSnap);
            renderRepairDetail = renderDiffs.get(0);
            Log.warn("render state: " + renderDiffs.size() + " field(s) changed, " + renderRepairs + " repaired");
        }
        if (!"clean".equals(viewRestore = viewSnap.restoreIfChanged())) {
            Log.warn("UI STATE CHANGED BY SEARCH: " + viewRestore);
        }
        vfxSweep = VfxGuard.sweep();
        Cloner.EFFECT_CLONES.clear();
        if (!"clean".equals(vfxSweep)) {
            Log.warn("vfx guard after solve: " + vfxSweep);
        }
        plan = found;
        planBuiltAt = now();
        step = 0;
        drift = 0;
        lastRisk = null;
        lethalConfirmed = false;
        Gameplay.syncMarkers();
        if (!found.win && !found.escaped && ("time".equals(found.reason)
                || "nodes".equals(found.reason))) {
            status = "预算用尽，未算到胜利；可点「计算」再给一轮预算";
        } else {
            status = spirepilot.search.PlanText.headline(found);
        }
        Log.info("solve: " + found.summary() + " ascension=" + AbstractDungeon.ascensionLevel);
        Log.info("plan : " + found.planText());
        Gameplay.logLoot(found);
        Log.info("trace: " + found.planTrace());
        Log.info("solve wall clock: " + (now() - startedAt) + "ms");
    }

    public static EndTurnDecision decideEndTurnRisk(EndTurnRisk risk, int playerMaxHp, boolean manual) {
        return decideEndTurnRisk(risk, playerMaxHp, manual, false);
    }

    /**
     * P0 (execution audit): {@code liveDisagrees} is the "sandbox says safe, the live numbers say
     * lethal" case. It is not proof of death, but it is not safe either: manual play asks for the
     * second press, and the auto path stops/re-solves before this decision can let the turn through.
     */
    public static EndTurnDecision decideEndTurnRisk(EndTurnRisk risk, int playerMaxHp, boolean manual,
                                                    boolean liveDisagrees) {
        // B220-3 (upstream 1.0.20): AUTOPLAY NEVER STOPS HERE. A manual press still asks for a second
        // confirmation when the end turn would kill or nearly kill the player, but stopping autoplay
        // at this point froze long fights on the end-turn step: the plan said end the turn, the risk
        // gate said STOP, and nothing moved. The plan is the authority in auto mode; the panel still
        // prints the risk row and the log still records the decision.
        //
        // 1.8.3: this is no longer the only authority. executeStepInternal has a separate, bounded
        // recovery for the case that must not be silent -- an end turn that would actually KILL the
        // player in autoplay starts a re-solve of the live turn (S338). This method still answers
        // ALLOW for autoplay (S333), deliberately: the recovery lives where the plan can be replaced,
        // not in the risk policy.
        if (risk == null || !risk.ok) {
            // P0: an unmeasurable end turn is UNKNOWN; manual play gets the warning press, auto is
            // stopped/re-solved by the guard before this decision is used.
            return manual ? EndTurnDecision.CONFIRM : EndTurnDecision.ALLOW;
        }
        if (risk.wouldDie || liveDisagrees) {
            return manual ? EndTurnDecision.CONFIRM : EndTurnDecision.ALLOW;
        }
        if (risk.hpAfter <= Gameplay.riskMargin(playerMaxHp)) {
            return manual ? EndTurnDecision.CONFIRM : EndTurnDecision.ALLOW;
        }
        return EndTurnDecision.ALLOW;
    }

    /**
     * P0 (execution audit): the four-state end-turn verdict.
     *
     * <p>SAFE/RISK come from the sandbox end turn (the real engine) agreeing with the live numbers.
     * LETHAL means the sandbox ran the turn and the player would die. UNKNOWN means the sandbox
     * could not measure it, or the two models disagree -- and "unknown must not default safe".
     */
    public enum RiskVerdict { SAFE, RISK, LETHAL, UNKNOWN }

    static RiskVerdict classifyRisk(EndTurnRisk risk, int incoming, int held, int hp, int playerMaxHp) {
        if (risk == null || !risk.ok) {
            return RiskVerdict.UNKNOWN;
        }
        if (risk.wouldDie) {
            return RiskVerdict.LETHAL;
        }
        int liveLoss = Math.max(0, incoming - held);
        if (hp > 0 && liveLoss >= hp) {
            // The sandbox says safe, the live arithmetic says death. Neither is trusted silently.
            return RiskVerdict.UNKNOWN;
        }
        if (risk.hpAfter <= riskMargin(playerMaxHp)) {
            return RiskVerdict.RISK;
        }
        return RiskVerdict.SAFE;
    }

    /**
     * The stop reason for an unmeasurable or model-disagreeing end turn. A sandbox that measured
     * a turn (risk.ok) has no error string -- saying "（null）" was the 2.0.24 report; name the
     * live numbers and the prediction instead.
     */
    public static String endTurnUnknownText(EndTurnRisk risk, int incoming, int held) {
        if (risk != null && risk.ok) {
            return "结束回合的实机伤害（" + incoming + "，格挡 " + held
                    + "）与沙盒预测不一致（" + risk.describe()
                    + "），无法可靠判断是否致命";
        }
        String why = risk == null ? "无预测" : (risk.error == null ? "未测量" : risk.error);
        return "结束回合的风险无法可靠判断（" + why + "）";
    }

    /** Probe hook (S351): the four-state verdict for given numbers, without touching the fight. */
    public static String riskVerdictForTest(int hpBefore, int hpAfter, boolean ok, int incoming,
                                            int held, int hp, int playerMaxHp) {
        EndTurnRisk r = new EndTurnRisk(hpBefore, hpAfter, incoming, ok, ok ? null : "test");
        return Gameplay.classifyRisk(r, incoming, held, hp, playerMaxHp).name();
    }

    /** Below this HP after an end turn the player is one hit from death; used by gate and panel. */
    public static int riskMargin(int playerMaxHp) {
        return Math.max(5, playerMaxHp / 10);
    }

    private static int playerMaxHp() {
        return AbstractDungeon.player == null ? 80 : AbstractDungeon.player.maxHealth;
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    public static EndTurnRisk predictEndTurnRisk() {
        int hpBefore = Gameplay.currentHp();
        Driver.begin();
        World world = null;
        boolean installed = false;
        try {
            world = World.captureLive();
            world.install();
            installed = true;
            int incoming = Gameplay.intentDamage();
            // B159 (user m15391): B151 froze the action queue while a picker is up, so this gate
            // used to stop at the FIRST screen the end turn opened (Tang auto-playing SealGuide)
            // and report the state half way through a turn -- a number the plan never had. It now
            // replays the whole end turn with the very answers this step recorded, so it finishes
            // where the plan's step finishes. A screen the plan has no answer for is not guessed:
            // the risk comes back as unknown and the gate stops the autopilot.
            Action answers = Gameplay.endTurnStepAnswers();
            Driver.Drain drained = Driver.endTurn();
            Gameplay.EndTurnRisk unfinished = Gameplay.answerEndTurnScreens(answers, hpBefore, incoming);
            if (unfinished != null) {
                return unfinished;
            }
            // 1.8.2: an end turn the sandbox never finished is not a measurement. The old code read
            // HP after it and called an unchanged HP "0 damage" -- so a refused or timed-out
            // simulation turned into "safe" exactly when the guard needed a real number. A waiting
            // screen is already handled by answerEndTurnScreens above.
            if (drained != null && (drained.refused || (drained.timedOut && !drained.awaitingSelection))) {
                return new EndTurnRisk(hpBefore, hpBefore, incoming, false,
                        drained.refused ? "the end turn was refused in the sandbox"
                                : "the end turn ran out of time in the sandbox");
            }
            int hpAfter = Gameplay.currentHp();
            return new EndTurnRisk(hpBefore, hpAfter, incoming, true, null);
        }
        catch (Throwable failure) {
            return new EndTurnRisk(hpBefore, hpBefore, 0, false, String.valueOf(failure));
        }
        finally {
            if (installed && world != null) {
                try {
                    world.readBack();
                    world.uninstall();
                }
                catch (Throwable ignored) {
                    // Cleanup path: a world that cannot be restored must not mask the failure that
                    // brought us here. World.forceRestore() and the startup check are the backstop.
                }
            }
            Driver.end();
        }
    }

    /**
     * Measures the end turn while it is still the NEXT step, so the panel can warn before the player
     * presses anything. One sandbox end turn per end-turn step is nothing next to a search, and the
     * result is reused by {@link #executeStepInternal()} when the press actually comes.
     */
    private static void predictCursorRisk() {
        Solver.Step current = null;
        if (plan != null && plan.plan != null && step >= 0 && step < plan.plan.size()) {
            current = plan.plan.get(step);
        }
        if (current == null || current.action == null || !current.action.isEndTurn()
                || Gameplay.planIsStale()) {
            Gameplay.clearEndTurnRisk();
            return;
        }
        int turn = GameActionManager.turn;
        int hp = Gameplay.currentHp();
        if (!Gameplay.riskFresh(turn, hp)) {
            lastRisk = Gameplay.predictEndTurnRisk();
            Gameplay.rememberRisk(turn, hp);
        }
    }

    private static boolean riskFresh(int turn, int hp) {
        return lastRisk != null && plan == riskPlan && step == riskStep
                && turn == riskTurn && hp == riskHp;
    }

    private static void rememberRisk(int turn, int hp) {
        riskPlan = plan;
        riskStep = step;
        riskTurn = turn;
        riskHp = hp;
    }

    /** Forgets a prediction measured on a board the cursor has left. */
    private static void clearEndTurnRisk() {
        lastRisk = null;
        lethalConfirmed = false;
        riskPlan = null;
        riskStep = -1;
        riskTurn = -1;
        riskHp = -1;
    }

    /**
     * B159: the answers the plan recorded for the end-turn step at the cursor (null when none).
     */
    private static Action endTurnStepAnswers() {
        try {
            if (!Gameplay.hasPlan() || Gameplay.plan.plan == null
                    || Gameplay.step < 0 || Gameplay.step >= Gameplay.plan.plan.size()) {
                return null;
            }
            Solver.Step planned = Gameplay.plan.plan.get(Gameplay.step);
            return planned == null ? null : planned.action;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * B159: answers the pickers an end turn opens, exactly as a replay would, using the plan's
     * recorded per-screen answers. Returns null when the end turn is complete, or the reason it
     * could not be finished.
     */
    private static EndTurnRisk answerEndTurnScreens(Action answers, int hpBefore, int incoming) {
        String[] choices = Gameplay.splitChain(answers == null ? null : answers.choice);
        String[] displays = Gameplay.splitChain(answers == null ? null : answers.choiceDisplay);
        String[] uuids = Gameplay.splitChain(answers == null ? null : answers.choiceUuids);
        String[] prints = Gameplay.splitChain(answers == null ? null : answers.choicePrints);
        // B210 (upstream 1.0.9): a screen answered with NOTHING is still one answer. The old count
        // used only `choice`, so an empty answer ("不选 + 确定") read as zero screens and the risk
        // gate stopped autopilot on a plan that was perfectly valid. screenKinds carries the screens
        // the plan walked even when the answer text is empty.
        int screens = Math.max(
                spirepilot.search.Action.chainCount(answers == null ? null : answers.choice),
                spirepilot.search.Action.chainCount(answers == null ? null : answers.screenKinds));
        int answered = 0;
        while (Driver.isAwaitingSelection()) {
            if (answered >= screens) {
                return new EndTurnRisk(hpBefore, hpBefore, incoming, false,
                        "\u7ed3\u675f\u56de\u5408\u91cc\u5f00\u4e86\u4e00\u5757\u8ba1\u5212\u6ca1\u6709\u7b54\u6848\u7684\u9009\u724c\u5c4f\uff08"
                                + Driver.selectionState() + "\uff09");
            }
            boolean ok = Driver.resolveSelectionByNames(Gameplay.chainAt(choices, answered),
                    Gameplay.chainAt(displays, answered), Gameplay.chainAt(uuids, answered),
                    Gameplay.chainAt(prints, answered));
            if (!ok) {
                Driver.settleForReplay(16);
                if (Driver.isAwaitingSelection()) {
                    ok = Driver.resolveSelectionByNames(Gameplay.chainAt(choices, answered),
                            Gameplay.chainAt(displays, answered), Gameplay.chainAt(uuids, answered),
                            Gameplay.chainAt(prints, answered));
                }
            }
            if (!ok) {
                return new EndTurnRisk(hpBefore, hpBefore, incoming, false,
                        "\u7b2c " + (answered + 1) + " \u5757\u9009\u724c\u5c4f\u7b54\u4e0d\u8fdb\u53bb\uff1a"
                                + Driver.lastSelectionFailure());
            }
            if (++answered > 64) {
                return new EndTurnRisk(hpBefore, hpBefore, incoming, false,
                        "\u9009\u724c\u5c4f\u8d85\u8fc7 64 \u5757\u8fd8\u6ca1\u8d70\u5b8c");
            }
        }
        Driver.SelectionKind left = Driver.settleForReplay(24);
        if (left != Driver.SelectionKind.NONE) {
            return new EndTurnRisk(hpBefore, hpBefore, incoming, false,
                    "\u7b54\u5b8c\u9009\u724c\u5c4f\u540e\u4ecd\u6709\u4e00\u5757\u5c4f\u5728\u7b49\uff08"
                            + Driver.selectionState() + "\uff09");
        }
        return null;
    }

    /** B159: splits a plan's '|' separated per-screen chain ("" -> empty array). */
    private static String[] splitChain(String joined) {
        if (joined == null || joined.isEmpty()) {
            return new String[0];
        }
        return joined.split("\\|", -1);
    }

    /** B159: element {@code i} of an answer chain that may be shorter than the screen count. */
    private static String chainAt(String[] values, int i) {
        return values != null && i < values.length ? values[i] : "";
    }
    private static int intentDamage() {
        // 2.0.11: one implementation, shared with the search's mid-turn risk pricing (Solver).
        // The sandbox installs its own monster group, so the same call reads whichever board is up.
        return spirepilot.search.IntentDamage.now();
    }

    private static int currentHp() {
        try {
            return AbstractDungeon.player == null ? 0 : AbstractDungeon.player.currentHealth;
        }
        catch (Throwable throwable) {
            return 0;
        }
    }

    private static void stopAutopilot(String reason) {
        autopilot = false;
        autoplayArmed = false;
        nextActionAtMs = 0L;
        exhaustedSelectionSinceMs = 0L;
        status = reason;
        stopNote = reason;
        Log.warn("autopilot stopped: " + reason);
    }

    /**
     * 1.8.2 (user): a line that only ends turns is not an answer -- re-solve instead of stopping.
     *
     * <p>The 1.8.2 stop is correct but leaves the player pressing 计算. In auto mode the better
     * recovery is the one the autopilot already uses when a route runs out: solve the board that is
     * live NOW. That board is the start of the quiet turn, so the new search is a different
     * question from the losing whole-fight line -- it gets a real turn to play instead of a padded
     * tail of end turns.
     *
     * <p>Bounded by {@link #QUIET_REPLAN_MAX} (one attempt): the counter resets whenever a
     * non-end-turn step lands or the turn changes, so the next real situation gets its own attempt.
     * The cache is bypassed on purpose: a cache hit would hand back the very line that just failed.
     *
     * <p>1.9.5 (user): this is the PADDED-TAIL and LETHAL recovery only. It must not be called for
     * the live-hand guard (plan ends turn, live hand can play, live hit incoming): there the board
     * already disagreed with the search, and re-solving spends the player's 自动 presses on the same
     * answer. That guard stops and keeps the acknowledgement.
     *
     * @return true when a search was started (or queued); false when the caller must stop plainly
     */
    private static boolean tryQuietReplan(String why) {
        if (!autopilot || !Gameplay.inFight()) {
            return false;
        }
        // 1.9.5 (user): a new TURN is a new situation -- hand, energy and intent all changed, so an
        // allowance spent on the last turn's quiet line must not starve this one. The turn cannot
        // advance while this loop runs (the callers stop before the end turn is pressed), so the
        // same-board bound still holds.
        int turn = GameActionManager.turn;
        if (turn != quietReplanTurn) {
            quietReplanTurn = turn;
            quietReplans = 0;
        }
        if (quietReplans >= QUIET_REPLAN_MAX) {
            return false;
        }
        ++quietReplans;
        Gameplay.stopAutopilot(why + "；正在自动重算…");
        // Bypass the digest cache for this one search: the cached answer is the line that failed.
        Gameplay.ignoreCacheOnce = true;
        Gameplay.startQuickSolve(true);
        if (quick == null && !solveQueued) {
            // The search could not start (a screen, a busy engine, a refusal). Leave the caller to
            // print the plain stop; it will overwrite the status with the real reason. startQuickSolve
            // cleared the ack state on the way in, so put the stop back -- otherwise the caller's
            // "再点一次自动" leads to the same stop with no way to accept it.
            quietStopPlan = plan;
            return false;
        }
        Log.info("autopilot: quiet line stopped the walk; re-solving the live board (attempt "
                + quietReplans + "/" + QUIET_REPLAN_MAX + ")");
        return true;
    }

    /**
     * P0 (execution audit): the plan's remaining steps are not trustworthy. 全自动 solves the live
     * board (the existing no-progress brake bounds it); 半自动 stops and hands control back.
     *
     * <p>This is deliberately not "note it and keep walking" (B77): the execution digest is already
     * the R15-stable profile, so a remaining difference is decision-relevant, not presentation.
     */
    private static void recoverDivergedPlan() {
        String why = "局面与计划不一致（" + divergedWhy + "）；剩下的计划不再可信";
        Log.warn("plan diverged (" + divergedKind + "): " + divergedWhy);
        // P2: before paying for a new search, see whether the live board is a LATER step of this
        // same plan (a step that turned into a no-op, a mod that resolved it early). The plan
        // recorded the pre-state of every step, so a match proves the remaining steps were searched
        // from the board in front of us.
        if (reanchorPlan(Digest.ofCurrentForExecution())) {
            return;
        }
        if (Gameplay.fullAuto()) {
            if (++autoReplans > FULL_AUTO_MAX_REPLANS) {
                Gameplay.stopAutopilot(why + "；全自动连续重算没有推进，已停下");
                return;
            }
            if (Gameplay.solveAgainForAutoplay("全自动：局面偏离")) {
                return;
            }
        }
        Gameplay.stopAutopilot(why + "；点「计算」重算");
    }

    /**
     * P2: a diverged plan may still contain the live board as a later step's pre-state. The plan
     * stored the execution digest before every step, so an exact (stable) match means the rest of
     * the plan was searched from this position -- resume there instead of paying for a new search.
     *
     * @return true when the cursor moved and the remaining plan is trustworthy again
     */
    private static boolean reanchorPlan(String liveExecDigest) {
        if (plan == null || plan.plan == null || liveExecDigest == null) {
            return false;
        }
        String want = Digest.stable(liveExecDigest);
        // (a) The live board is already the RESULT of a planned step (a mod auto-resolved it, or
        // the step landed without the settle report). Resume at the next step.
        for (int i = Gameplay.step; i < plan.executableSteps && i < plan.plan.size(); i++) {
            Solver.Step s = plan.plan.get(i);
            if (s != null && s.execDigest != null && Digest.stable(s.execDigest).equals(want)) {
                return Gameplay.anchorAt(plan, i + 1, "局面与计划后段对齐");
            }
        }
        // (b) The live board is a LATER step's pre-state. Resume there.
        for (int i = Gameplay.step + 1; i < plan.executableSteps && i < plan.plan.size(); i++) {
            Solver.Step s = plan.plan.get(i);
            if (s != null && s.preExecDigest != null
                    && Digest.stable(s.preExecDigest).equals(want)) {
                return Gameplay.anchorAt(plan, i, "局面与计划后段对齐");
            }
        }
        return false;
    }

    private static boolean anchorAt(Solver.Result targetPlan, int at, String why) {
        Gameplay.step = Math.max(0, Math.min(at, targetPlan.plan == null ? 0 : targetPlan.plan.size()));
        executedPlan = targetPlan;
        executedStepsInPlan = Gameplay.step;
        divergedPlan = null;
        divergedWhy = "";
        divergedKind = "";
        stepTarget = -1;
        status = why + "：从第 " + Math.min(Gameplay.step + 1, targetPlan.executableSteps)
                + " 步继续";
        Log.warn("plan re-anchored at step " + Gameplay.step + " of " + targetPlan.executableSteps);
        return true;
    }

    /** Probe hook (S353): the plan-internal re-anchor, without a live settle. */
    public static boolean reanchorForTest(String liveExecDigest) {
        return Gameplay.reanchorPlan(liveExecDigest);
    }

    /**
     * B51: continue 自动出牌 through the 计算 path -- the same sliced, full-budget, cache-aware solve
     * the 计算 button runs. Returns true when the autopilot should keep waiting (a search is in
     * flight, or a cached line was adopted straight away).
     */
    public static boolean solveAgainForAutoplay(String reason) {
        if (deep != null || quick != null) {
            // A search is already running; keep the flag on it so its result keeps playing.
            autoplayArmed = autopilot;
            autoplayReason = reason;
            return true;
        }
        if (!Gameplay.inRoomCombat()) {
            return false;
        }
        if (!Gameplay.engineSettled()) {
            // Still resolving an action: searching now would produce a plan for a half-applied board
            // (B40). Try again on a later frame rather than guessing.
            return true;
        }
        autoplayReason = reason;
        Gameplay.startQuickSolve(true);
        if (quick != null) {
            autopilot = false;
            nextActionAtMs = 0L;
            status = reason + "：正在计算（和「计算」同一条路）…";
            Log.info("autopilot: solving again through the 计算 path (" + reason + ")");
            return true;
        }
        if (Gameplay.hasPlan()) {
            return true;
        }
        autoplayArmed = false;
        return false;
    }

    public static EndTurnRisk lastEndTurnRisk() {
        return lastRisk;
    }

    public static boolean executeStep() {
        return Gameplay.executeStepInternal();
    }

    private static boolean executeStepInternal() {
        if (!Gameplay.hasPlan()) {
            status = Gameplay.quickSearching()
                    ? "\u8fd8\u5728\u8ba1\u7b97\uff1a\u7b97\u5b8c\u518d\u70b9\u300c\u6267\u884c\u4e00\u6b65\u300d"
                    : "\u65e0\u8ba1\u5212\uff1b\u8bf7\u70b9\u300c\u8ba1\u7b97\u300d";
            return false;
        }
        if (pending != null) {
            status = "\u4e0a\u4e00\u6b65\u8fd8\u5728\u6267\u884c\uff08\u7b49\u6e38\u620f\u63a8\u8fdb\uff09";
            return false;
        }
        // P0 (execution audit): once the settled board disagreed with the plan, no later step of
        // that plan is allowed to run. A new plan is a different Result, so this clears by identity.
        if (plan != null && divergedPlan == plan) {
            status = "计划已失效（" + divergedWhy + "）；点「计算」重算";
            return false;
        }
        if (Gameplay.dropStalePlan()) {
            status = "计划已过期（已经进入新回合）；点「计算」重算";
            return false;
        }
        Solver.Step step = Gameplay.step >= 0 && Gameplay.plan.plan != null
                && Gameplay.step < Gameplay.plan.plan.size()
                ? Gameplay.plan.plan.get(Gameplay.step) : null;
        String string = Gameplay.blockedReason(step == null ? null : step.action);
        if (string != null) {
            status = "\u65e0\u6cd5\u6267\u884c: " + string;
            return false;
        }
        if (step == null) {
            status = "\u8ba1\u5212\u5df2\u7ecf\u8d70\u5b8c\uff1b\u70b9\u300c\u8ba1\u7b97\u300d\u91cd\u7b97";
            return false;
        }
        // 1.8.2: the end turns Solver.finishLine appends to a losing line are the DISPLAY tail
        // ("this is the whole fight, and you die here"), not search decisions. They used to be
        // executed one after another: the guard below only fires when the LIVE hand can play and
        // the hit is predicted, so a turn that drew only unplayable cards -- or a sandbox that
        // under-predicted the damage -- walked the whole tail into the hit. Stop at the first one.
        //
        // 1.8.3 (audit): a route click ("执行到第 N 步") on the padded step IS the player's explicit
        // request. Treat it as acceptance instead of stopping; otherwise stepTarget keeps the tick
        // re-entering this branch every frame, logging "autopilot stopped" in a loop.
        //
        // 1.9.6 (user): an acknowledgement no longer covers this step. The report pressed 自动 after
        // exactly this stop (the old message invited it) and the autopilot walked three padded end
        // turns into the hit. The padded tail is DISPLAY -- the search never chose those turns -- so
        // no press can turn it into a plan. Ending a turn is the live end-turn button, autopilot off.
        boolean manualWalk = !autopilot && stepTarget > Gameplay.step;
        if (step.action != null && step.action.padding && !manualWalk) {
            quietStopPlan = plan;
            stepTarget = -1;
            String why = "这条线只算到这里；后面的「结束回合」是把战斗推演到结束的示意，不是可执行的计划";
            // 1.8.2: don't stand there ending the padded turns -- solve the live turn again. The
            // real part of the line has already been played; the board now is the quiet turn.
            if (Gameplay.tryQuietReplan(why)) {
                return false;
            }
            Gameplay.stopAutopilot(why + (quietReplans >= QUIET_REPLAN_MAX
                    ? "；已自动重算 " + quietReplans + " 次仍没有算出新的线"
                    : "")
                    + "。已停下：点「计算」换一条线（按「自动」会重算当前局面，不会走这条尾巴）；"
                    + "要结束回合，请关闭自动后手动按");
            return false;
        }
        // P1 (execution audit): the executable prefix is a data boundary, not a per-step flag. The
        // executor can only obtain a step through ExecutableStep; a forecast step has no path to
        // this handle, so it cannot reach the engine even if its padding mark were lost.
        Solver.ExecutableStep executable = Gameplay.plan.executableStep(Gameplay.step);
        if (executable == null) {
            stepTarget = -1;
            status = "计划的可执行部分已经走完；后面的回合只是推演，点「计算」换一条线";
            return false;
        }
        step = executable.step();
        // P0 (execution audit): the board this step was planned from must still be the board in
        // front of us. The plan carries the execution-profile digest on both sides; a mismatch here
        // means the remaining steps were ranked on a different position, so none of them may run.
        int executedPrefix = executedPlan == plan ? executedStepsInPlan : 0;
        if (step.preExecDigest != null && executedPrefix == Gameplay.step
                && !Gameplay.fightFinished()) {
            String liveExec = Digest.ofCurrentForExecution();
            if (!Digest.stable(liveExec).equals(Digest.stable(step.preExecDigest))) {
                divergedPlan = plan;
                divergedKind = "PRE";
                divergedWhy = "第 " + (Gameplay.step + 1) + " 步之前局面已变（"
                        + Digest.firstDifference(step.preExecDigest, liveExec) + "）";
                // 2.0.12: this used to set a status and return, leaving the autopilot ON and
                // retrying an invalid step. Go through the one divergence path instead: it may
                // re-anchor to a later step, 全自动 re-solves, 半自动 stops with the reason -- the
                // plan object is kept either way (B77).
                Gameplay.recoverDivergedPlan();
                return false;
            }
        }
        if (step.action.isEndTurn()) {
            int turn = GameActionManager.turn;
            int hp = Gameplay.currentHp();
            if (!Gameplay.riskFresh(turn, hp)) {
                lastRisk = Gameplay.predictEndTurnRisk();
                Gameplay.rememberRisk(turn, hp);
            }
            int playerMaxHp = Gameplay.playerMaxHp();
            // 1.7.4/1.8.2: LIVE facts (intent damage, block) are read before the policy, because the
            // sandbox and the live fight are two models and P0 classifies their disagreement.
            int incoming = Gameplay.intentDamage();
            int held = AbstractDungeon.player == null ? 0 : AbstractDungeon.player.currentBlock;
            boolean liveHurt = incoming > held;
            int liveHpLoss = Math.max(0, incoming - held);
            boolean liveLethal = hp > 0 && liveHpLoss >= hp;
            // P0 (execution audit): agreement is a verdict; disagreement is UNKNOWN. The sandbox end
            // turn runs the real engine (Intangible/Buffer/thorns included); the live arithmetic is
            // only a cross-check. Silently picking one is how the last report was misread.
            RiskVerdict riskVerdict = Gameplay.classifyRisk(lastRisk, incoming, held, hp, playerMaxHp);
            boolean riskUnknown = riskVerdict == RiskVerdict.UNKNOWN;
            boolean liveDisagrees = riskUnknown && lastRisk != null && lastRisk.ok;
            EndTurnDecision endTurnDecision = Gameplay.decideEndTurnRisk(
                    lastRisk, playerMaxHp, !autopilot, liveDisagrees);
            Log.info("end-turn risk: " + lastRisk.describe() + " live=" + incoming + "/" + held
                    + " verdict=" + riskVerdict + " -> " + endTurnDecision
                    + (liveDisagrees ? " (disagrees)" : ""));
            // 1.7.4 (user 2026-11-21): the sandbox and the live fight can diverge (that report had
            // digestMatch=false on 92 of 93 steps). When the plan's whole turn is "end turn" while
            // the live hand does hold a playable card, following it means standing there taking the
            // hit -- stop instead. The next 自动 press is the explicit "walk it anyway" (see
            // toggleAutopilot); 计算 is the "solve this board again".
            //
            // 1.8.2: the HURT test is read from the LIVE board, not from the sandbox prediction.
            // The prediction shares the sandbox with the search that produced the line, so when the
            // sandbox under-counted the hit (or missed a heal) it read damage == 0 and the guard
            // silently let the line end turn after turn. Intent damage and current block are facts
            // the live engine already has; the risk number is only a second, optional vote.
            //
            // 1.9.5 (user): this guard does NOT re-solve. Two of its three conditions are live facts
            // no search can change, and the usual cause -- a sandbox that mispriced the hit -- gives
            // the same answer when the sandbox runs again. The automatic re-solve was also what broke
            // the acknowledgement: it cleared quietStopPlan (through startQuickSolve), so a 自动 press
            // meant to walk the line was spent on another identical search. Three such presses burned
            // the whole allowance, in 半自动 as well as 全自动. The plain stop below keeps the ack,
            // and the padded-tail replan (a genuinely different board) is untouched.
            boolean riskHurt = lastRisk != null && lastRisk.ok && lastRisk.damage > 0;
            if ((liveHurt || riskHurt)
                    && Gameplay.turnPlayedNothing(Gameplay.step)
                    && Gameplay.playableHandCount() > 0
                    && losingAckPlan != plan) {
                quietStopPlan = plan;
                stepTarget = -1;
                String why = "计划这一回合不出牌，但手上有可打出的牌、结束回合会掉血"
                        + "（局面与计划不一致）";
                // 1.9.6 (user): re-solve the live board instead of walking the line. This is the
                // 1.8.2 recovery, brought back under the 1.9.5 rules: the allowance is per TURN
                // (a new turn is a new board) and the bound is ONE, so this is one search per
                // turn, not the three identical searches the old report burned.
                if (Gameplay.tryQuietReplan(why)) {
                    return false;
                }
                Gameplay.stopAutopilot(why + "；已停下：点「计算」换一条线，或再点一次「自动」按这条线走");
                return false;
            }
            // 1.8.3: B220-3 removed the "this end turn would kill you" STOP in autoplay because a
            // stop on the end-turn step froze long fights. The freeze is solved now (the quiet-line
            // path re-solves the live turn and is bounded), so restore the brake as a RECOVERY for
            // the one case that must not be silent: the plan's end turn would actually kill the
            // player. Near-death (hpAfter <= margin) keeps the panel warning and stays allowed in
            // autoplay -- re-solving on every low-HP turn would turn the fight into a search crawl.
            //
            // 1.8.3 also left an acknowledged line alone, and 1.9.6 (user) removes that exemption:
            // the report walked turns 7-9 of an all-end-turn line into the hit. The ack ("再点一次
            // 自动按这条线走") is about walking a line that only ends turns; it cannot authorise an
            // end turn the solver itself says kills the player.
            //
            // P0 (execution audit): UNKNOWN is not LETHAL. When the sandbox could not measure the
            // turn, or the two models disagree, the honest answer is "cannot tell" -- stop and let
            // the player decide. This is also what keeps Intangible/Buffer (the sandbox is right,
            // the live arithmetic is wrong) from being labelled "会死".
            if (autopilot && (riskUnknown || liveDisagrees) && plan != null
                    && !plan.win && !plan.escaped) {
                stepTarget = -1;
                String whyUnknown = Gameplay.endTurnUnknownText(lastRisk, incoming, held);
                if (Gameplay.tryQuietReplan(whyUnknown)) {
                    return false;
                }
                Gameplay.stopAutopilot(whyUnknown + "；已停下：先出牌，或点「计算」换一条线");
                return false;
            }
            // LETHAL: the sandbox ran the real engine and says this end turn kills the player.
            boolean lethalEndTurn = riskVerdict == RiskVerdict.LETHAL;
            if (autopilot && lethalEndTurn && plan != null && !plan.win && !plan.escaped) {
                stepTarget = -1;
                String whyLethal = "结束回合会打出死亡（" + lastRisk.describe() + "）";
                if (Gameplay.tryQuietReplan(whyLethal)) {
                    return false;
                }
                Gameplay.stopAutopilot(whyLethal + (quietReplans >= QUIET_REPLAN_MAX
                        ? "；已自动重算 " + quietReplans + " 次仍没有更好的线" : "")
                        + "。已停下：先出牌，或点「计算」换一条线；确实要结束回合，请关闭自动后手动按");
                return false;
            }
            if (endTurnDecision == EndTurnDecision.STOP) {
                Gameplay.stopAutopilot(lastRisk.stopText());
                return false;
            }
            if (endTurnDecision == EndTurnDecision.CONFIRM) {
                if (!lethalConfirmed) {
                    lethalConfirmed = true;
                    // A click on a route step runs until `stepTarget`; without this the confirm
                    // would re-enter executeStepInternal on the very next frame and end the turn
                    // anyway. The player has to click the step again -- that IS the second press.
                    stepTarget = -1;
                    status = lastRisk.displayText(playerMaxHp)
                            + "\uff1b\u518d\u70b9\u4e00\u6b21\u8fd9\u4e00\u6b65\u624d\u4f1a\u771f\u7684\u7ed3\u675f\u56de\u5408";
                    return false;
                }
                lethalConfirmed = false;
            } else {
                lethalConfirmed = false;
            }
        }
        if (!Gameplay.submit(step)) {
            return false;
        }
        pending = step;
        pendingTurnBefore = GameActionManager.turn;
        settleReportAt = 0L;
        // 1.9.6 (user): the acknowledgement covers ONE step, the one it answered. It used to live
        // for the whole plan, so a single press carried turns 7-9 of an end-turn line into the hit.
        // The next turn is judged again (and re-solved if the hand still disagrees with the plan).
        if (losingAckPlan == plan) {
            losingAckPlan = null;
        }
        // 1.8.2: a real step landed, so the quiet-line allowance starts over. An end turn is not
        // progress by itself -- that is exactly what the allowance exists to bound.
        if (step.action != null && !step.action.isEndTurn()) {
            quietReplans = 0;
        }
        status = "\u6267\u884c\u4e2d: " + step.action.label + "\uff08\u7b49\u6e38\u620f\u63a8\u8fdb\uff09";
        return true;
    }

    /**
     * 1.7.4: true when the plan's whole current turn is "end turn" -- no card, potion, wand or
     * noble step at all. A live hand that still holds a playable card then means the sandbox and
     * the fight disagree; the caller stops instead of ending the turn into the hit.
     */
    private static boolean turnPlayedNothing(int at) {
        if (plan == null || plan.plan == null || at < 0 || at >= plan.plan.size()) {
            return false;
        }
        Solver.Step current = plan.plan.get(at);
        if (current == null || current.action == null || !current.action.isEndTurn()) {
            return false;
        }
        int turn = current.action.turnBefore;
        if (turn < 0) {
            return at == 0 || plan.plan.get(at - 1) == null || plan.plan.get(at - 1).action == null
                    || plan.plan.get(at - 1).action.isEndTurn();
        }
        for (int i = at; i >= 0; --i) {
            Solver.Step s = plan.plan.get(i);
            if (s == null || s.action == null) {
                continue;
            }
            if (s.action.turnBefore != turn) {
                break;
            }
            if (!s.action.isEndTurn()) {
                return false;
            }
        }
        return true;
    }

    /** 1.7.4: how many cards in the live hand the game would accept right now. */
    private static int playableHandCount() {
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || p.hand == null || p.hand.group == null) {
                return 0;
            }
            ArrayList monsters = AbstractDungeon.getMonsters() == null
                    ? null : AbstractDungeon.getMonsters().monsters;
            int count = 0;
            for (int i = 0; i < p.hand.group.size(); ++i) {
                AbstractCard c = (AbstractCard)p.hand.group.get(i);
                if (c == null) {
                    continue;
                }
                if (Driver.needsEnemyTarget(c)) {
                    if (monsters == null) {
                        continue;
                    }
                    for (int k = 0; k < monsters.size(); ++k) {
                        Object m = monsters.get(k);
                        if (m instanceof AbstractMonster && ((AbstractMonster)m).isDead) {
                            continue;
                        }
                        if (Driver.playerCanUse(c, p, (AbstractMonster)m)) {
                            ++count;
                            break;
                        }
                    }
                } else if (Driver.playerCanUse(c, p, null)) {
                    ++count;
                }
            }
            return count;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 1.7.4 diagnosis: the exhaust flag of every FrierenMod Mana in the live hand. */
    private static String manaHandExhaust() {
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || p.hand == null || p.hand.group == null) {
                return "n/a";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < p.hand.group.size(); ++i) {
                AbstractCard c = (AbstractCard)p.hand.group.get(i);
                if (c != null && "FrierenMod:Mana".equals(c.cardID)) {
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(c.exhaust);
                }
            }
            return sb.length() == 0 ? "none" : sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static boolean submit(Solver.Step step) {
        // B147 (user m12327): remember where the play trace stood, so the cards this step actually
        // played -- the player's own and whatever the fight plays by itself -- can be read back and
        // compared with the sandbox's side of the same step.
        stepTraceMark = spirepilot.mirror.PlayTrace.mark();
        // m16202-5: remember what this step expects from a screen. Some cards and potions queue an
        // action that opens the screen a frame or two later; the window keeps that answer available
        // even after this step's own pending has been resolved.
        // B190 (user m01149): a step whose plan answered a screen with NOTHING still has to keep
        // that answer alive -- Action.screenKinds says a screen was answered even when choice is "".
        if (step != null && step.action != null
                && ((step.action.choice != null && !step.action.choice.isEmpty())
                    || Action.chainCount(step.action.screenKinds) > 0)) {
            Gameplay.planPendingChoice(step.action);
        } else {
            // B207 (upstream 1.0.8): a step with NO answer must clear the previous step's leftover
            // chain. Otherwise an unspent answer stays pending and answerLatentSelection hands it to
            // a screen that opens later, answering the wrong step with it.
            Gameplay.clearPendingChoice();
        }
        try {
            Action action = step.action;
            if (action.isSelection()) {
                // B162 (user m16041): answering the screen IS the step (the search planned it from a
                // root where the screen was already open). Live clicks only: the sandbox path is
                // Legal.apply -> Driver.resolveSelectionByNames.
                // B163 (user m16041): a reorder answer moves the named cards to the end of the hand
                // first, which is exactly what clicking select-then-deselect does on the real screen.
                // B167 (user m18895): answer it THROUGH the chain, not around it -- see
                // answerSelectionStep.
                boolean answered = Gameplay.answerSelectionStep(action);
                if (!answered) {
                    Gameplay.fail("计划里的选牌答案答不进去（" + Driver.lastSelectionFailure() + "）");
                    return false;
                }
                Log.info("step selection: answered " + Driver.selectionKind() + " with [" + action.choice + "]");
                lastActionAtMs = now();
                return true;
            }
            if (action.isNoble()) {
                int gaugeBefore = FgoNoble.gauge();
                if (!FgoNoble.release()) {
                    Gameplay.fail("宝具值不足或当前不能解放宝具");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step noble: released " + action.label + " gauge=" + gaugeBefore
                        + " -> " + FgoNoble.gauge());
                return true;
            }
            if (action.isWand()) {
                int chargeBefore = FernWand.charge();
                int damage = FernWand.damage();
                if (!FernWand.use()) {
                    Gameplay.fail("法杖现在不能用（充能或战斗状态变了）");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step wand: " + action.label + " charge=" + chargeBefore
                        + " -> " + FernWand.charge() + " damage=" + damage);
                return true;
            }
            if (action.isRelicClick()) {
                if (!spirepilot.mirror.ShionBridge.clickRelic(action.cardId)) {
                    Gameplay.fail("遗物右键现在不能用（充能或战斗状态变了）");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step relic: " + action.label);
                return true;
            }
            if (action.isPalette()) {
                // 梵高: the same synchronous bridge the sandbox uses. Never clicks the HUD palette
                // button and never relies on ShowCardAndAddToHandEffect (the sandbox does not
                // render effectList), so the live hand gets exactly the cards the search predicted.
                if (!FangaoBridge.usePalette(action)) {
                    Gameplay.fail("调色盘做不了（材料不在手上了）");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step palette: " + action.label + " materials=" + action.materials
                        + " artwork=" + (action.chosenArtwork == null
                                || action.chosenArtwork.isEmpty() ? "-" : action.chosenArtwork)
                        + " x=" + FangaoBridge.x() + " broken=" + FangaoBridge.broken()
                        + " frenzy=" + FangaoBridge.frenzy());
                return true;
            }
            if (action.isFuse()) {
                // 字修: the same bridge the sandbox uses, so the live fight consumes/resolves
                // exactly what the plan simulated. A multi-result set ends on the mod's chooser;
                // the plan's next step answers that screen like any other selection.
                if (!ZixiuFusion.fuse(action)) {
                    Gameplay.fail("合字做不了（材料不在手上了）");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step fuse: " + action.label + " fusions=" + ZixiuFusion.fusionsThisTurn());
                return true;
            }
            if (action.isSplit()) {
                if (!ZixiuFusion.split(action)) {
                    Gameplay.fail("拆字做不了（这张牌不在手上或墨迹未干）");
                    return false;
                }
                lastActionAtMs = now();
                Log.info("step split: " + action.label + " splits=" + ZixiuFusion.splitsThisTurn());
                return true;
            }
            if (action.isEndTurn()) {
                // B142 (user m10519): END THE TURN WITH THE BUTTON, not with the latch. The latch
                // alone skips EndTurnButton.disable(true), which is the only place the
                // NewQueueCardAction that makes callEndOfTurnActions() run comes from -- so Burn and
                // Decay never got played, end-of-turn relics/orbs never fired, and the sandbox (which
                // has queued that sentinel since B114) predicted a different hand than the game had.
                boolean pressed = Driver.pressEndTurnButton();
                if (!pressed) {
                    Log.warn("end turn: no End Turn button in this world; used the button's effects");
                }
                lastActionAtMs = now();
                return true;
            }
            if (action.isCard()) {
                AbstractCard card = Gameplay.findHandCard(action);
                if (card == null) {
                    // B124 (user m03444): the search's own simulation recorded which cards the fight
                    // played by itself during this step (唐 plays up to its stack count every turn).
                    // When the plan step names one of them, the fight already carried the step out;
                    // stepping over it keeps the line running instead of stopping the autopilot on a
                    // card that is gone because it was played. No card name is special-cased here --
                    // the answer comes from the simulation of THIS plan.
                    if (action.autoPlays != null && action.autoPlays.contains(cardNameOf(action))) {
                        Gameplay.skipAutoPlayed(step);
                        return false;
                    }
                    Gameplay.fail("计划里的「" + cardNameOf(action) + "」不在手上了");
                    return false;
                }
                AbstractMonster target = null;
                if (action.targetIndex >= 0) {
                    ArrayList monsters = AbstractDungeon.getMonsters().monsters;
                    if (action.targetIndex >= monsters.size() || monsters.get(action.targetIndex) == null) {
                        Gameplay.fail("\u76ee\u6807\u5df2\u6d88\u5931\uff08\u7b2c " + (action.targetIndex + 1) + " \u53ea\u602a\uff09");
                        return false;
                    }
                    target = (AbstractMonster)monsters.get(action.targetIndex);
                }
                if (!Driver.playerCanUse(card, AbstractDungeon.player, target)) {
                    Gameplay.refuseCard("\u6e38\u620f\u62d2\u7edd\u6253\u51fa " + card.name
                            + "\uff08" + Driver.refusalReason(card) + "\uff09");
                    return false;
                }
                card.energyOnUse = action.energyOnUse;
                // 1.7.4 diagnosis: the LIVE side of the Mana question. The sandbox probe in
                // Driver.play saw its own temp Mana born with exhaust=false, while the captured
                // ones are true; whether the fight plays a true or a false one here says which
                // side the plan and the fight disagree on.
                if (card.cardID != null && card.cardID.contains("Mana")) {
                    Log.info("live mana submit: exh=" + card.exhaust + " hand mana exh=["
                            + manaHandExhaust() + "]");
                }
                AbstractDungeon.actionManager.addCardQueueItem(new CardQueueItem(card, target, action.energyOnUse));
                lastActionAtMs = now();
                return true;
            }
            boolean drank = Gameplay.submitPotion(action.potionSlot, action.targetIndex);
            if (drank) {
                lastActionAtMs = now();
            }
            return drank;
        }
        catch (Throwable error) {
            Gameplay.fail("\u63d0\u4ea4\u52a8\u4f5c\u5931\u8d25: " + error);
            return false;
        }
    }

    /** Probe hook (S109): the live potion branch, exactly as autopilot would run it. */
    public static boolean submitPotionForTest(int slot, int targetIndex) {
        return Gameplay.submitPotion(slot, targetIndex);
    }

    /**
     * One potion, the way a click on the pop-up does it: effect, relic pass, consumption.
     *
     * <p>Using the potion alone left the bottle in the bar (m17821): the effect happened but the
     * bar still showed the potion, so the plan and the fight disagreed and the player could drink
     * the same potion again. {@link spirepilot.drive.PotionDrink} mirrors the pop-up branches.
     */
    private static boolean submitPotion(int potionSlot, int targetIndex) {
        // B222 (upstream 1.0.20): the potion switch is a POLICY, not just a search hint. A plan
        // computed (or cached) while potions were allowed must not drink one after the player
        // banned the belt; the search would not have produced that step under the current setting.
        if (!spirepilot.search.Limits.potionsOffered()) {
            Gameplay.fail("药水已禁用，计划里的这一步不会执行；点「计算」按当前设置重算");
            Log.warn("execute: refused a planned potion because 药水 is 禁用 (B222)");
            return false;
        }
        ArrayList potions = AbstractDungeon.player.potions;
        if (potionSlot < 0 || potionSlot >= potions.size() || potions.get(potionSlot) == null) {
            Gameplay.fail("计划里的药水不在药水栏里了");
            return false;
        }
        AbstractPotion potion = (AbstractPotion)potions.get(potionSlot);
        // The real pop-up checks canUse() before it accepts the click, and using a potion from
        // code skips that pop-up (PotionBook). Refuse instead of drinking something the player
        // could not drink: Fairy in a Bottle would heal 30% in the middle of a fight.
        if (!spirepilot.search.PotionBook.usable(potion)) {
            Gameplay.fail("\u6e38\u620f\u4e0d\u5141\u8bb8\u559d\u8fd9\u74f6\u836f\u6c34\uff08" + potion.name + "\uff09");
            return false;
        }
        try {
            AbstractMonster target = null;
            if (targetIndex >= 0 && AbstractDungeon.getMonsters() != null
                    && targetIndex < AbstractDungeon.getMonsters().monsters.size()) {
                target = (AbstractMonster)AbstractDungeon.getMonsters().monsters.get(targetIndex);
            }
            spirepilot.drive.PotionDrink.drink(potionSlot, potion, target, true);
            return true;
        }
        catch (Throwable error) {
            Gameplay.fail("\u559d\u836f\u6c34\u5931\u8d25: " + error);
            return false;
        }
    }

    /**
     * The card an action means: by uuid first, then by card identity, index only as a last resort.
     *
     * <p>Playing by raw position is how the wrong card could be played (and highlighted) after the
     * hand shifted; a plan that cannot be matched to a live card is refused instead.
     *
     * <p>The identity fallback exists because a card the SANDBOX created can never carry the live
     * uuid: Blade Dance builds its Shivs inside the clone, so the plan names a uuid the live fight
     * has never seen even though the same Shiv is sitting in the real hand. Refusing those plays
     * stopped autopilot mid-turn, replanned the whole fight and looked like a stutter. Matching the
     * card ID + upgrade state is still identity, not position: a different card is never played.
     */
    private static AbstractCard findHandCard(Action action) {
        AbstractCard found = liveCardFor(action);
        if (found == null && action.cardUuid != null && !action.cardUuid.isEmpty()) {
            Log.warn("execute: card uuid " + action.cardUuid + " (" + action.cardName
                    + ") is no longer in hand; refusing instead of playing a neighbour");
        }
        return found;
    }

    /**
     * 1.7.3: a card print without the exhaust flag. Two copies of the same card that differ only
     * here are the same play; the flag only changes where the card lands after it is played.
     */
    private static String withoutExhaust(String print) {
        return print.replace("|exhaust=true", "").replace("|exhaust=false", "");
    }

    /**
     * uuid, else the STATE the plan recorded (B98), else the same card ID + upgrade flags, else the
     * recorded hand index.
     *
     * <p>A uuid only exists inside the fork that made it, and a card id merges every copy: two
     * Strikes in hand are one id, so an id match used to take "a" Strike and hope. The print is what
     * both engines can see of the very card the search played, so it decides before the id does, and
     * when the hand holds several copies of that id and none carries the planned state this refuses
     * (null) instead of playing a card the plan never chose.
     */
    public static AbstractCard liveCardFor(Action action) {
        ArrayList<AbstractCard> hand = AbstractDungeon.player.hand.group;
        if (action.cardUuid != null && !action.cardUuid.isEmpty()) {
            for (int i = 0; i < hand.size(); ++i) {
                AbstractCard c = (AbstractCard)hand.get(i);
                if (c != null && c.uuid != null && action.cardUuid.equals(c.uuid.toString())) {
                    return c;
                }
            }
            if (action.cardPrint != null && !action.cardPrint.isEmpty()) {
                for (int i = 0; i < hand.size(); ++i) {
                    AbstractCard c = (AbstractCard)hand.get(i);
                    if (c != null && action.cardPrint.equals(spirepilot.mirror.CardPrint.of(c))) {
                        Log.info("execute: uuid " + action.cardUuid + " is sandbox-local; matched "
                                + action.cardName + " by the state the plan recorded (cost="
                                + c.costForTurn + ")");
                        return c;
                    }
                }
                // 1.7.3 (user, 魔力): exhaust is decided on the LIVE card by powers/relics, and
                // the sandbox copy the plan was scored on may not carry that late change (the
                // 2026-11-21 log showed identical prints except exhaust=false vs true). It says
                // where
                // the card goes AFTER it is played, not which card this is, so a copy that differs
                // only there is still the play the plan chose. Every other field must still match.
                if (action.cardPrint != null && !action.cardPrint.isEmpty()) {
                    for (int i = 0; i < hand.size(); ++i) {
                        AbstractCard c = (AbstractCard)hand.get(i);
                        if (c != null && withoutExhaust(action.cardPrint).equals(
                                withoutExhaust(spirepilot.mirror.CardPrint.of(c)))) {
                            Log.info("execute: matched " + action.cardName
                                    + " ignoring exhaust (plan=" + action.cardPrint
                                    + " live=" + spirepilot.mirror.CardPrint.of(c) + ")");
                            return c;
                        }
                    }
                }
                int copies = 0;
                for (int i = 0; i < hand.size(); ++i) {
                    AbstractCard c = (AbstractCard)hand.get(i);
                    if (c != null && action.cardId != null && action.cardId.equals(c.cardID)) {
                        ++copies;
                    }
                }
                if (copies > 1) {
                    // Several copies of that id, none with the planned state: whatever we picked here
                    // would be a different play than the one the plan scored (B98).
                    // 1.7.3: print the live copies too -- the next mismatch report should show both
                    // sides of the comparison instead of only the planned print.
                    StringBuilder livePrints = new StringBuilder();
                    for (int i = 0; i < hand.size(); ++i) {
                        AbstractCard h = (AbstractCard)hand.get(i);
                        if (h != null && action.cardId != null && action.cardId.equals(h.cardID)) {
                            livePrints.append(" [").append(spirepilot.mirror.CardPrint.of(h)).append(']');
                        }
                    }
                    Log.warn("execute: " + copies + " copies of " + action.cardId
                            + " in hand and none carries the planned state (" + action.cardPrint
                            + "); live=" + livePrints
                            + "; refusing instead of playing a neighbour");
                    return null;
                }
            }
            AbstractCard same = Gameplay.pickSameCard(action);
            if (same != null) {
                Log.info("execute: uuid " + action.cardUuid + " is sandbox-local; matched "
                        + action.cardName + " by card id (cost=" + same.costForTurn + ")");
            }
            return same;
        }
        if (action.handIndex >= 0 && action.handIndex < hand.size()) {
            return (AbstractCard)hand.get(action.handIndex);
        }
        return null;
    }

    /**
     * B167 (user m18895): can a cached plan that STARTS by answering a screen still be followed?
     *
     * <p>The old gate asked {@link #liveCardFor} for the first action, and that only searches the
     * HAND. A picker answer is chosen from the screen's own candidates and carries no hand index, so
     * every plan that opened on a screen (a Gambling Chip at the start of a turn, a relic that asks
     * before the first action) was refused and searched again -- eight times in the 2026-11-08 log,
     * each time producing the same 19 steps.
     *
     * <p>No card name and no mod is special-cased: the test is "the screen this answer was written
     * for is the one that is open, and every card it names is still offered". With the screen gone,
     * or the cards not among the offers, the cache is refused exactly as before.
     */
    private static boolean selectionAnswerFits(Action action) {
        Driver.SelectionKind open = Driver.selectionKind();
        if (open == null || open == Driver.SelectionKind.NONE) {
            return false;
        }
        String planned = Gameplay.firstSegment(action.screenKinds);
        if (planned.isEmpty()) {
            planned = action.screenKind == null ? "" : action.screenKind;
        }
        if (!planned.isEmpty() && !planned.equals(open.name())) {
            return false;
        }
        String ids = Gameplay.firstSegment(action.choice);
        if (ids.isEmpty()) {
            // "答选牌（不选）": legal exactly when the planned screen is the one that is open.
            return true;
        }
        java.util.List<com.megacrit.cardcrawl.cards.AbstractCard> offered = Driver.selectionCandidates();
        if (offered.isEmpty()) {
            return false;
        }
        java.util.List<com.megacrit.cardcrawl.cards.AbstractCard> chosen = Driver.picksFor(offered, ids,
                Gameplay.firstSegment(action.choiceDisplay),
                Gameplay.firstSegment(action.choiceUuids),
                Gameplay.firstSegment(action.choicePrints));
        // Every named card has to be offered: a stale plan that names three cards while the screen
        // shows one would answer a different question than the one it scored.
        return chosen.size() == ids.split(",").length;
    }

    /** The first '|' separated entry of a planned answer chain, or "" (B86/B167). */
    private static String firstSegment(String joined) {
        if (joined == null || joined.isEmpty()) {
            return "";
        }
        int cut = joined.indexOf('|');
        return (cut < 0 ? joined : joined.substring(0, cut)).trim();
    }

    /** Can this cached plan still start here? (turn, and a live card for its first step) */
    private static boolean cacheFits(Solver.Result cached) {
        if (cached == null || cached.plan == null || cached.plan.isEmpty()) {
            return false;
        }
        // B226 (upstream 1.0.22): a half line is not a plan. Only a winning answer or one that walked
        // the fight to its end may be adopted from the cache.
        if (!cached.win && !cached.lineFinished) {
            return false;
        }
        Solver.Step first = cached.plan.get(0);
        if (first == null || first.action == null) {
            return false;
        }
        if (first.turn != com.megacrit.cardcrawl.actions.GameActionManager.turn) {
            return false;
        }
        if (first.action.isSelection()) {
            // B167 (user m18895): the first step ANSWERS a screen, so there is no hand card to find.
            return Gameplay.selectionAnswerFits(first.action);
        }
        if (first.action.isEndTurn()) {
            return true;
        }
        if ("potion".equals(first.action.kind)) {
            return AbstractDungeon.player != null && AbstractDungeon.player.potions != null
                    && first.action.potionSlot >= 0
                    && first.action.potionSlot < AbstractDungeon.player.potions.size();
        }
        if (first.action.isPalette()) {
            return FangaoBridge.materialsAvailable(first.action);
        }
        return Gameplay.liveCardFor(first.action) != null;
    }
    /**
     * m21115-1: the same card ID can sit in hand twice with different costs. Dead Branch adds a
     * random card whenever a card is exhausted, and Infernal Blade adds an attack that costs 0 for
     * the turn -- so a fight can hold a free 恶魔之焰 and a 2-cost one at once. Matching by card ID
     * alone took the FIRST copy, which was the expensive one, and the live game refused the play
     * ("游戏拒绝打出 恶魔之焰") while the sandbox, which had picked the free copy, expected it to
     * work. Pick the copy the game would actually accept, then the cheapest one.
     */
    private static AbstractCard pickSameCard(Action action) {
        if (AbstractDungeon.player == null || AbstractDungeon.player.hand == null) {
            return null;
        }
        ArrayList<AbstractCard> hand = AbstractDungeon.player.hand.group;
        AbstractMonster target = Gameplay.monsterAt(action.targetIndex);
        AbstractCard first = null;
        AbstractCard usable = null;
        AbstractCard cheapest = null;
        int copies = 0;
        for (int i = 0; i < hand.size(); ++i) {
            AbstractCard c = (AbstractCard)hand.get(i);
            if (!Gameplay.sameCard(c, action)) {
                continue;
            }
            ++copies;
            if (first == null) {
                first = c;
            }
            if (usable == null && Driver.canUse(c, AbstractDungeon.player, target)) {
                usable = c;
            }
            if (cheapest == null || c.costForTurn < cheapest.costForTurn) {
                cheapest = c;
            }
        }
        AbstractCard pick = usable != null ? usable : (cheapest != null ? cheapest : first);
        if (copies > 1 && pick != null) {
            Log.info("execute: " + copies + " copies of " + pick.name + " in hand; playing the one"
                    + " that costs " + pick.costForTurn + (usable == null ? " (none of them is usable)" : ""));
        }
        return pick;
    }

    /** The monster an action points at, or null. */
    private static AbstractMonster monsterAt(int targetIndex) {
        if (targetIndex < 0 || AbstractDungeon.getMonsters() == null) {
            return null;
        }
        ArrayList monsters = AbstractDungeon.getMonsters().monsters;
        if (targetIndex >= monsters.size()) {
            return null;
        }
        return (AbstractMonster)monsters.get(targetIndex);
    }

    /** Same card, not same instance: the ID must agree and so must the name ("+" = upgraded). */
    private static boolean sameCard(AbstractCard c, Action action) {
        if (c == null || action == null) {
            return false;
        }
        if (action.cardId != null && !action.cardId.isEmpty() && !action.cardId.equals(c.cardID)) {
            return false;
        }
        if (action.cardName == null || action.cardName.isEmpty()) {
            return true;
        }
        return action.cardName.equals(c.name);
    }

    /**
     * m21115-1: the live game would not take this card.
     *
     * <p>A refusal means the plan disagrees with this board about THIS card (a second copy with a
     * different cost, an empty energy bar, a curse that blocks it), not that the fight is lost.
     * Wiping the plan here is what turned "the game said no" into "路线已走完（不代表打不过）" two
     * frames later: keep the plan, stop the autopilot, and say why in the panel.
     */
    private static void refuseCard(String message) {
        Log.warn("execute: " + message);
        String why = message + "；自动出牌已暂停，处理好后点「自动」继续";
        if (autopilot) {
            Gameplay.stopAutopilot(why);
            return;
        }
        status = why;
    }

    /**
     * B77 (m21571): "I cannot play this one right now" -- NOT "the plan is wrong".
     *
     * <p>STS2 deploys the planned action and pauses when the card or the potion it names is not
     * there; the plan survives. This method used to wipe the plan, so every missing card turned into
     * "需重算" a few frames later and the player had to press 计算 again. Now it clears only the
     * pending action, pauses the autopilot and keeps the plan, so pressing 「自动」 resumes it.
     */
    private static void fail(String message) {
        ++drift;
        pending = null;
        Hud.markStep(-1, -1, false);
        Log.warn("execute: " + message);
        String why = message + "；计划已保留，处理好后点「自动」继续";
        if (autopilot) {
            Gameplay.stopAutopilot(why);
            return;
        }
        status = why;
    }

    /**
     * B124 (user m03444): the step's card was played by the fight itself, so the step is done.
     *
     * <p>This is NOT the "the plan broke" case that {@link #fail(String)} handles. The card left the
     * hand because the fight played it while this step ran, which is exactly what the step wanted;
     * stopping there made the player press 自动 again for nothing. The evidence comes from the
     * search's own simulation of this plan ({@link Action#autoPlays}), so the same rule covers 唐
     * and any other effect that queues a play -- nothing here knows about Tang. The step is advanced
     * and the next frame carries on with the rest of the line, and the panel shows those plays on
     * the step that caused them.
     */
    private static void skipAutoPlayed(Solver.Step step) {
        int skipped = Gameplay.step + 1;
        ++Gameplay.step;
        pending = null;
        String why = "计划里的「" + cardNameOf(step.action) + "」已由自动打出完成（跳过第 "
                + skipped + " 步，接着执行下一步）";
        Log.info("execute: " + why);
        status = why;
    }

    /**
     * B77 (m21571): a step that came out differently than predicted is a note, not a verdict.
     *
     * <p>The route stays frozen (m16202-2: no silent recompute) and the remaining steps keep being
     * deployed. If the difference really broke the plan, the next step needs a card that is not in
     * hand and {@link #fail(String)} pauses there -- which is exactly the STS2 rule the player asked
     * for: keep playing the plan, stop only when the card or the potion is gone.
     */
    private static void noteDriftAndContinue(Solver.Step step, String actual, String livePlays,
                                             String liveRng) {
        ++drift;
        boolean rngSame = spirepilot.mirror.RngStamp.same(step.rng);
        // Empty on either side means "no evidence" (a hand-built step, an old plan, a test hook):
        // absence is not a difference, and guessing would stop the autopilot on a plan it cannot
        // actually check.
        boolean playsSame = step.plays == null || step.plays.isEmpty() || livePlays == null
                || livePlays.isEmpty() || step.plays.equals(livePlays);
        Log.warn("step " + (Gameplay.step + 1) + " came out differently than predicted ("
                + step.action.label + "); the plan keeps running");
        Log.warn("  expected " + step.digest);
        Log.warn("  actual   " + actual);
        // B147 (user m12327): the board alone cannot say WHERE the two worlds parted. The play trace
        // and the random position can: the first play that differs, and the counter each side rolled
        // at, is the step (and often the exact card) to look at. A board difference with the SAME
        // random position and the SAME plays is an effect difference, not a random-path difference.
        Log.warn("  plays sandbox " + step.plays);
        Log.warn("  plays live    " + livePlays);
        Log.warn("  rng   sandbox " + step.rng);
        Log.warn("  rng   live    " + liveRng + (rngSame ? "  (same)" : "  (DIFFERS)"));
        Gameplay.rememberExecuted();
        // B148 (user m12610): this reports the first play that differs; it does NOT recompute. The
        // fix has to be that the plan is right from the start, not that a wrong one is noticed.
        if (!playsSame) {
            Log.warn("  the first play that differs is the step to look at; the plan keeps running");
        }
    }

    /**
     * B124 (user m03444): "（自动：防御、打击）" -- the cards the fight played while this step ran.
     *
     * <p>Empty for the overwhelming majority of steps. The panel shows them on the step that caused
     * them, so a player comparing the plan with the fight sees the two 防御 that 唐 played instead of
     * a plan that looks one card short.
     */
    private static String autoPlaySuffix(Action action) {
        if (action == null || action.autoPlays == null || action.autoPlays.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("（自动：");
        for (int i = 0; i < action.autoPlays.size(); ++i) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(action.autoPlays.get(i));
        }
        return sb.append("）").toString();
    }

    /** The card an action names, for a message the player can act on ("铁斩波+"). */
    private static String cardNameOf(Action action) {
        if (action == null) {
            return "?";
        }
        if (action.cardName != null && !action.cardName.isEmpty()) {
            return action.cardName;
        }
        return action.label == null ? "?" : action.label;
    }

    /** The plan's answer to a selection screen, written for the panel ("防御+"), or "". */
    private static String choiceText(Solver.Step step) {
        if (step == null || step.action == null || step.action.choice == null
                || step.action.choice.isEmpty()) {
            return "";
        }
        return step.action.choiceDisplay == null || step.action.choiceDisplay.isEmpty()
                ? step.action.choice : step.action.choiceDisplay;
    }

    /**
     * m16202-5: answer a selection screen that opened AFTER its step was already checked.
     *
     * <p>Purely additive: it only fires while autopilot is on, only inside the few seconds after a
     * step that carried a planned answer, and only with that planned answer -- never with a guess.
     * When it has nothing to answer it logs the open screen once, so the next report ("it would not
     * pick from the discard pile") carries the screen's actual candidates.
     */
    /** One screen's worth of a planned answer chain, split on '|' (B86/P2-57). */
    private static String[] choiceSegments(String joined) {
        if (joined == null || joined.isEmpty()) {
            return new String[0];
        }
        return joined.split("\\|", -1);
    }

    private static String segmentAt(String[] values, int i) {
        return values != null && i >= 0 && i < values.length ? values[i] : "";
    }

    private static int choiceScreenCount() {
        return Math.max(choiceSegments(pendingChoice).length, pendingScreens);
    }

    /**
     * Answers the CURRENT screen with the next recorded answer and steps the chain forward.
     *
     * <p>Returns false only when the engine refused the answer, in which case nothing moved and the
     * caller can retry inside its settle window.
     */
    private static boolean answerNextScreen() {
        int screens = Gameplay.choiceScreenCount();
        if (screens == 0) {
            return false;
        }
        String[] choices = choiceSegments(pendingChoice);
        String[] kinds = choiceSegments(pendingChoiceKinds);
        String[] displays = choiceSegments(pendingChoiceDisplay);
        String[] uuids = choiceSegments(pendingChoiceUuids);
        String[] prints = choiceSegments(pendingChoicePrints);
        String[] moved = choiceSegments(pendingChoiceMoved);
        String[] movedUuids = choiceSegments(pendingChoiceMovedUuids);
        int at = Math.min(pendingChoiceAt, screens - 1);
        String ids = segmentAt(choices, at);
        boolean ok;
        if (ids.trim().isEmpty() && !segmentAt(kinds, at).isEmpty()) {
            // B190 (user m01149): the plan answered this screen with nothing -- pick nothing and
            // press 确定. Driver refuses it unless the picker itself allows zero picks; it never
            // guesses a card instead.
            ok = Driver.resolveSelectionLiveEmpty(segmentAt(kinds, at));
        } else {
            ok = Driver.resolveSelectionLive(ids, segmentAt(displays, at),
                    segmentAt(uuids, at), segmentAt(prints, at), segmentAt(moved, at),
                    segmentAt(movedUuids, at));
        }
        if (ok) {
            if (pendingChoiceAt + 1 < screens) {
                pendingChoiceAt++;
                // The next screen of the same action opens its own frames later; the answer stays
                // alive (B158: no expiry clock) so it is still there when it does.
            } else {
                Gameplay.clearPendingChoice();
            }
        }
        return ok;
    }

    /**
     * B167 (user m18895): remember a step's planned answer as a chain, reorder half included.
     *
     * <p>One place, so {@code submit} and the S226 gate cannot drift apart: these fields are exactly
     * what {@link #answerNextScreen()} walks.
     */
    private static void planPendingChoice(Action action) {
        pendingChoice = action.choice == null ? "" : action.choice;
        pendingChoiceDisplay = action.choiceDisplay == null ? "" : action.choiceDisplay;
        pendingChoiceUuids = action.choiceUuids == null ? "" : action.choiceUuids;
        pendingChoicePrints = action.choicePrints == null ? "" : action.choicePrints;
        pendingChoiceMoved = action.moved == null ? "" : action.moved;
        pendingChoiceMovedUuids = action.movedUuids == null ? "" : action.movedUuids;
        // B190: the screens this step answered, including the ones it answered with nothing.
        pendingChoiceKinds = action.screenKinds == null ? "" : action.screenKinds;
        pendingScreens = Math.max(Action.chainCount(action.choice),
                Action.chainCount(pendingChoiceKinds));
        pendingChoiceAt = 0;
    }

    /** B167: no answer is waiting any more (its screens consumed it, or the fight changed). */
    private static void clearPendingChoice() {
        pendingChoice = "";
        pendingChoiceDisplay = "";
        pendingChoiceUuids = "";
        pendingChoicePrints = "";
        pendingChoiceMoved = "";
        pendingChoiceMovedUuids = "";
        pendingChoiceKinds = "";
        pendingScreens = 0;
        pendingChoiceAt = 0;
    }

    /**
     * B167 (user m18895): answer the screen a selection STEP is for, through the same chain
     * bookkeeping every later screen of the same action uses.
     *
     * <p>{@code submit} used to call {@link Driver#resolveSelectionLive} directly. That answered the
     * screen but never told the chain it had been consumed, so {@code pendingChoiceAt} stayed 0 and
     * the answer stayed pending. Two things followed, both seen in the 2026-11-08 log: every later
     * step warned "the plan recorded N selection answers for this step but the fight opened 0; the
     * rest were never used", and a still-pending answer could be handed to an unrelated screen that
     * opened later (the autopilot path answers whatever is pending).
     */
    private static boolean answerSelectionStep(Action action) {
        boolean nothing = action.choice == null || action.choice.trim().isEmpty();
        if (nothing && Gameplay.choiceScreenCount() == 0) {
            // "答选牌（不选）" (B163/B190): choosing NOTHING is a legal answer to an "up to N" picker.
            // It goes through the explicit 确定 path: the old call treated an empty id list as "no
            // answer given" and fell back to picking the best card, which is a guess (B158).
            return Driver.resolveSelectionLiveEmpty(action.screenKind);
        }
        return Gameplay.answerNextScreen();
    }

    /** "防御 → 打击（2/2）" -- what the answered screen(s) look like in the panel. */
    private static String choiceSegmentText() {
        String[] displays = choiceSegments(pendingChoiceDisplay);
        String[] choices = choiceSegments(pendingChoice);
        int total = Math.max(choices.length, pendingScreens);
        String text = "";
        for (int i = 0; i < total; i++) {
            if (i > 0) {
                text = text + " → ";
            }
            String one = i < displays.length && !displays[i].isEmpty() ? displays[i] : segmentAt(choices, i);
            // B190: "no card picked, 确定 pressed" reads as 不选 in the panel, not as an empty string.
            text = text + (one.isEmpty() ? "不选" : one);
        }
        return text;
    }

    private static void answerLatentSelection() {
        try {
            if (pending != null) {
                return;
            }
            // A custom/mod screen that is not one of the engine's selection kinds cannot be
            // answered by guessing. Treat it as the existing manual fallback: stop the autopilot
            // and leave the screen to the player. This covers ShionMod's tutorial/combine screens
            // and any other content mod that opens its own UI at a decision point.
            if (unknownCombatScreenUp()) {
                if (autopilot) {
                    Gameplay.stopAutopilot("检测到未建模的自定义界面；自动出牌已停下，请你手动处理这一屏，处理完点「自动」继续");
                }
                return;
            }
            boolean open = Driver.isAwaitingSelection()
                    || Driver.selectionKind() == Driver.SelectionKind.REWARD;
            if (!open) {
                latentLogged = "";
                screenReplanFailedSig = "";
                return;
            }
            // B200: a freshly adopted screen-replan line starts with the answer to this very screen.
            // Leave it to maybeAutopilot; starting a second search here would replace it with another.
            if (Gameplay.plannedAnswerForOpenScreen()) {
                return;
            }
            String planned = pendingChoice == null ? "" : pendingChoice;
            // B190: an answer that picks nothing is still an answer; only "the plan answered no
            // screen here at all" is a difference to report.
            if (planned.isEmpty() && Gameplay.choiceScreenCount() == 0) {
                if (Gameplay.tryScreenReplanForAutopilot("latent " + Driver.selectionKind())) {
                    Log.info("screen replan: taking over a latent " + Driver.selectionKind() + " screen");
                    return;
                }
                String sig = Driver.selectionKind() + "|" + Driver.namesOf(Driver.selectionCandidates());
                if (!sig.equals(latentLogged)) {
                    latentLogged = sig;
                    Log.info("selection open with no planned answer: kind=" + Driver.selectionKind()
                            + " candidates=" + sig.substring(sig.indexOf('|') + 1)
                            + " autopilot=" + autopilot
                            + " | step=" + step + "/" + (plan == null || plan.plan == null ? 0 : plan.plan.size())
                            + " | last plays: " + spirepilot.mirror.PlayTrace.recent(8));
                }
                if (autopilot && Gameplay.inRoomCombat() && !Driver.combatOver()) {
                    Gameplay.stopAutopilot("这一屏计划里没有答案（实机开了沙盒没算到的界面）；自动出牌已停下，请你选，选完点「自动」继续");
                }
                return;
            }
            if (!autopilot) {
                return;
            }
            // B209: let the screen sit for its beat before clicking (first frame only).
            if (!Gameplay.selectionBeatDue()) {
                return;
            }
            if (answerNextScreen()) {
                Gameplay.selectionAnswered();
                status = "\u9009\u724c\uff1a" + choiceSegmentText();
                Log.info("latent selection answered with [" + choiceSegmentText() + "]"
                        + " (the screen opened after its step had been checked)");
                return;
            }
            Log.warn("latent selection: could not answer " + planned
                    + " (kind=" + Driver.selectionKind() + ")");
        } catch (Throwable t) {
            Log.warn("latent selection: " + t);
        }
    }

    /** B126: the turn the sandbox says this pending step ends in (-1 when it never measured). */
    private static int expectedStepEnd() {
        if (pending == null) {
            return GameActionManager.turn;
        }
        return pending.turnAfter >= 0 ? pending.turnAfter : pending.turn + 1;
    }

    /**
     * B126 (user m04653): say what the panel is waiting for while a step is pending.
     *
     * <p>The wait is rate limited (first line 2 s in, then one every 2 s) and only exists while a
     * step is unresolved, so it costs nothing in the settled case.
     */
    private static void reportSettleWait(long now) {
        if (settleReportAt != 0L && now - settleReportAt < 2000L) {
            return;
        }
        boolean first = settleReportAt == 0L;
        settleReportAt = now;
        try {
            StringBuilder b = new StringBuilder();
            b.append("step ").append(Gameplay.step + 1).append('/')
                    .append(Gameplay.plan == null ? -1 : Gameplay.plan.plan.size())
                    .append(" turn=").append(pendingTurnBefore).append("->").append(GameActionManager.turn)
                    .append(" expectedEnd=").append(Gameplay.expectedStepEnd())
                    .append(" settled=").append(Gameplay.engineSettled())
                    .append(" quiet=").append(Gameplay.actionQueueQuiet());
            if (pending != null) {
                // B154 (user m14492): "it has to be right from the start" can only be proven with
                // both sides of the SAME moment in one line -- the live board and the board the plan
                // stored for this step. The first field that differs is where the sandbox and the
                // fight part ways; nothing about the plan or the decisions changes here.
                String liveDigest = Digest.ofCurrent();
                b.append(" digestMatch=")
                        .append(Digest.stable(liveDigest).equals(Digest.stable(pending.digest)))
                        .append(" live=|").append(liveDigest).append('|')
                        .append(" plan=|").append(pending.digest).append('|');
                // B154: the boards say WHERE they differ, the plays say WHO moved first. Both sides
                // are the same step, so the first play that is not on both lists is the action the
                // sandbox and the fight disagree about.
                try {
                    Solver.Step expected = Gameplay.plan != null && Gameplay.plan.plan != null
                            && Gameplay.step >= 0 && Gameplay.step < Gameplay.plan.plan.size()
                            ? Gameplay.plan.plan.get(Gameplay.step) : null;
                    if (expected != null) {
                        b.append(" live plays: ").append(spirepilot.mirror.PlayTrace.recent(8))
                                .append(" || plan plays: ").append(expected.plays);
                    }
                }
                catch (Throwable ignored) {
                    // a pending step without a plan entry is normal after a plan drop
                }
            }
            b.append(" stableFrames=").append(pendingStableFrames)
                    .append(" selecting=").append(Driver.isAwaitingSelection())
                    .append(" kind=").append(Driver.selectionKind())
                    .append(" screenUp=").append(AbstractDungeon.isScreenUp)
                    .append(" screen=").append(AbstractDungeon.screen)
                    .append(" endingTurn=")
                    .append(AbstractDungeon.player != null && AbstractDungeon.player.isEndingTurn)
                    .append(" turnHasEnded=")
                    .append(AbstractDungeon.actionManager != null
                            && AbstractDungeon.actionManager.turnHasEnded);
            Log.info((first ? "settle wait: " : "settle wait (still): ") + b);
        }
        catch (Throwable t) {
            Log.info("settle wait: " + t);
        }
    }

    /** B126: no action of ours or the monster's is mid-flight; a screen may still be up. */
    private static boolean actionQueueQuiet() {
        try {
            GameActionManager m = AbstractDungeon.actionManager;
            if (m == null) {
                return true;
            }
            if (!m.actions.isEmpty() || !m.cardQueue.isEmpty() || !m.monsterQueue.isEmpty()
                    || !m.preTurnActions.isEmpty() || m.usingCard || m.turnHasEnded) {
                return false;
            }
            if (m.currentAction != null && !m.currentAction.isDone) {
                return false;
            }
            return AbstractDungeon.player == null || !AbstractDungeon.player.isEndingTurn;
        }
        catch (Throwable t) {
            return false;
        }
    }

    /**
     * B190 (user m01149): how many screens the pending step's plan answers, empty answers included.
     *
     * <p>Read off the ACTION (not the pending mirrors) because it is asked while a screen is
     * already up, possibly before anything was cached for it.
     */
    private static int plannedScreens() {
        Action a = pending == null ? null : pending.action;
        if (a == null) {
            return 0;
        }
        return Math.max(Action.chainCount(a.choice), Action.chainCount(a.screenKinds));
    }

    /**
     * B139: after a step is done, say it when the plan's answer chain was longer than the screens
     * the fight actually opened. Informational only: nothing is changed and nothing is guessed.
     */
    private static void reportUnusedAnswers() {
        try {
            int total = choiceScreenCount();
            if (total <= 0 || pendingChoice == null || pendingChoice.isEmpty()) {
                return;
            }
            int used = Math.max(0, Math.min(pendingChoiceAt, total));
            if (used >= total) {
                return;
            }
            Log.warn("the plan recorded " + total + " selection answers for this step but the fight"
                    + " opened " + used + "; the rest were never used (" + pendingChoice + ")");
        } catch (Throwable t) {
            Log.warn("unused answer report: " + t);
        }
    }

    private static void pollPending() {
        if (pending == null) {
            settleReportAt = 0L;
            return;
        }
        long now = now();
        // B126: say what this wait is for, once 2 s in and every 2 s after. Silence here is what made
        // "the autopilot froze for 20 s" unreadable in the log.
        reportSettleWait(now);
        // B157 (user m14819): there is no wall clock on a step any more. The 20 s deadline used to
        // drop a step that was still PROGRESSING (a fight that skips turns takes several), and the
        // dropped pending is what then made the plan look stale and vanish. A step now ends only
        // when the live state says it did: the turn the sandbox measured is reached, or the fight
        // is over. Anything that says the two worlds disagree stops the autopilot instead.
        if (Driver.isAwaitingCardChoice()) {
            // B71 (m20521): this used to drop the plan and the pending step with no log at all. That
            // is how a five-step winning line lost its last two actions two frames after the
            // end-turn that opened a screen ("autopilot stopped: the line is finished"). Keep both,
            // say what is on screen once, and only pause the autopilot.
            String sig = "card:" + Driver.screenName() + " step=" + step;
            if (!sig.equals(cardScreenLogged)) {
                cardScreenLogged = sig;
                Log.warn("card screen is up and the plan cannot answer it (" + Driver.cardRewardSummary()
                        + ", " + Driver.screenName() + ") at step " + step
                        + "; the plan and the pending action are kept, the autopilot pauses");
            }
            String why = "\u9009\u724c\u754c\u9762\u6321\u7740\uff08" + Driver.screenName()
                    + "\uff09\uff1b\u8ba1\u5212\u8fd8\u5728\uff0c\u5904\u7406\u5b8c\u518d\u70b9\u300c\u81ea\u52a8\u300d\u7ee7\u7eed";
            if (autopilot) {
                stopAutopilot(why);
            } else {
                status = why;
            }
            return;
        }
        if (Driver.selectionKind() == Driver.SelectionKind.REWARD) {
            // Discovery / choose-one screen: a real decision the plan already made. Answer it the way
            // a click would and let the frozen action retrieve the card -- then the plan continues.
            String pick = pending == null || pending.action.choice == null ? "" : pending.action.choice;
            // 2.0.2 (player report 2026-12-08, Wish): the screen can open a frame or two AFTER its
            // step resolved, so `pending` is already null while the answer the plan recorded is
            // still in the pendingChoice window (see the comment when the step is submitted). Read
            // that fallback here too; without it this branch called the screen "off-plan" and
            // started a fresh solve the player never asked for.
            if (pick.isEmpty() && pendingChoice != null && !pendingChoice.isEmpty()) {
                pick = Gameplay.firstSegment(pendingChoice);
            }
            String pickText = choiceText(pending);
            if (pickText.isEmpty() && pendingChoice != null && !pendingChoice.isEmpty()) {
                pickText = choiceSegmentText();
            }
            // B158 (user m14819/m15075): no guessing, same rule as the hand/pile screens below. A
            // reward screen the plan has no answer for is a live/sandbox difference; answering it with
            // "the best card" invents a state the plan never assumed.
            if (pick.isEmpty()) {
                if (Gameplay.tryScreenReplanForAutopilot("off-plan reward screen")) {
                    Log.info("screen replan: taking over an off-plan reward screen");
                    return;
                }
                String whyReward = "\u8fd9\u4e00\u5c4f\u5956\u52b1\u8ba1\u5212\u91cc\u6ca1\u6709\u7b54\u6848\uff1b\u81ea\u52a8\u51fa\u724c\u5df2\u505c\u4e0b\uff0c\u8bf7\u4f60\u9009\uff0c\u9009\u5b8c\u70b9\u300c\u81ea\u52a8\u300d\u7ee7\u7eed";
                Log.warnEvery("reward-no-answer", 5000L, "card reward screen with no planned answer at step "
                        + (Gameplay.step + 1) + ": " + Driver.cardRewardSummary());
                if (autopilot) {
                    Gameplay.stopAutopilot(whyReward);
                } else {
                    status = whyReward;
                }
                return;
            }
            boolean answered = pendingChoice == null || pendingChoice.isEmpty()
                    ? Driver.resolveSelectionLive(pick, null,
                            pending == null || pending.action == null ? null : pending.action.choiceUuids,
                            pending == null || pending.action == null ? null : pending.action.choicePrints)
                    : answerNextScreen();
            if (answered) {
                status = "\u9009\u724c\uff1a" + pickText;
                Log.info("execute: answered card reward with " + pick);
                return;
            }
            Log.warn("execute: could not answer card reward (" + Driver.cardRewardSummary() + ")");
        }
        if (Driver.isAwaitingSelection()) {
            String planned = pending == null || Gameplay.pending.action.choice == null
                    ? "" : Gameplay.pending.action.choice;
            // B158 (user m14819/m15075): NO guessing. A step whose plan carries no answer for the
            // screen that is up means the live fight opened something the sandbox never walked -- the
            // old best-first pick ("最优一张") answered it with a card the plan had not assumed, and
            // every number after that step was fiction. Stop and leave the screen to the player; the
            // plan and the pending step stay untouched.
            // B190 (user m01149): unless the plan's answer for this screen is "pick nothing" -- that
            // is a real answer (plannedScreens() counts the screens, not the picked cards).
            if (planned.isEmpty() && plannedScreens() == 0) {
                if (Gameplay.tryScreenReplanForAutopilot("off-plan " + Driver.selectionKind())) {
                    Log.info("screen replan: taking over an off-plan " + Driver.selectionKind() + " screen");
                    return;
                }
                String why = "\u8fd9\u4e00\u5c4f\u8ba1\u5212\u91cc\u6ca1\u6709\u7b54\u6848\uff08\u5b9e\u673a\u5f00\u4e86\u6c99\u76d2\u6ca1\u7b97\u5230\u7684\u754c\u9762\uff09\uff1b\u81ea\u52a8\u51fa\u724c\u5df2\u505c\u4e0b\uff0c\u8bf7\u4f60\u9009\uff0c\u9009\u5b8c\u70b9\u300c\u81ea\u52a8\u300d\u7ee7\u7eed";
                Log.warnEvery("selection-no-answer", 5000L, "selection open with no planned answer at step "
                        + (Gameplay.step + 1) + "/" + (plan == null || plan.plan == null ? 0 : plan.plan.size())
                        + ": kind=" + Driver.selectionKind() + " candidates="
                        + Driver.namesOf(Driver.selectionCandidates()) + " | last plays: "
                        + spirepilot.mirror.PlayTrace.recent(8));
                if (autopilot) {
                    Gameplay.stopAutopilot(why);
                } else {
                    status = why;
                }
                return;
            }
            // B209: the screen has to have been open for its beat before autoplay clicks it.
            if (!Gameplay.selectionBeatDue()) {
                return;
            }
            boolean answered = answerNextScreen();
            if (answered) {
                Gameplay.selectionAnswered();
                status = "\u9009\u724c\uff1a" + choiceSegmentText();
                Log.info("execute: answered selection with " + planned);
                lastActionAtMs = now();
                Driver.clearSelectionRetry();
                return;
            }
            // B66/B158 (user m15075): this wait is a STATE, not a stopwatch. The pick is filled and the
            // action that opened the screen has not taken it yet, so the engine simply has frames left
            // to run -- wait for them for as long as the screen is up. Waiting used to be bounded by
            // AutoPace.verifyMs() (700ms), which handed control back on a slow frame and, worse, let the
            // autopilot judge a half-run step. Nothing is dropped here: the plan and the pending step
            // stay untouched, and a real deadlock is visible in the log every five seconds.
            if (Driver.selectionRetrying()) {
                Log.warnEvery("selection-retry", 5000L, "a filled answer is still waiting for the action that opened the screen ("
                        + Driver.selectionKind() + ") at step " + (Gameplay.step + 1));
                status = "\u9009\u724c\u4e2d\uff1a\u7b49\u8fd9\u4e00\u6b65\u7ed3\u7b97";
                return;
            }
            // B77 (m21571): the plan survives a selection the autopilot could not answer. Only the
            // pending action is dropped, so 「自动」 picks the plan up again once the screen is gone.
            pending = null;
            if (!Driver.lastSelectionConsumed()) {
                if (!Driver.selectionFilled()) {
                    // 1.8.3: NOTHING was filled. This is the "the plan's answer does not fit this
                    // screen" shape (id/upgrade/print mismatch, or the screen refused it), not the
                    // B49 "the action did not take our pick" shape. The old branch printed the B49
                    // sentence for both, which read as a consume race and sent the diagnosis the
                    // wrong way. Re-planning from the OPEN screen is the safe recovery: that search
                    // sees the candidates the live game actually offers, so its answer fits.
                    String whyMismatch = "计划的选牌答案和当前界面不一致（" + Driver.lastSelectionFailure() + "）";
                    Log.warn("execute: " + whyMismatch + " at step " + (Gameplay.step + 1) + "/"
                            + (plan == null || plan.plan == null ? 0 : plan.plan.size())
                            + ": kind=" + Driver.selectionKind() + " candidates="
                            + Driver.namesOf(Driver.selectionCandidates()));
                    if (autopilot
                            && Gameplay.tryScreenReplanForAutopilot("selection-mismatch "
                                    + Driver.selectionKind())) {
                        Log.info("screen replan: the plan's selection answer does not fit this screen");
                        return;
                    }
                    String why = whyMismatch
                            + (autopilot
                            ? "；自动出牌已停下，请你选，选完点「自动」继续（或点「计算」按当前界面重算）"
                            : "；请先在界面上处理，再点「自动」继续（或点「计算」按当前界面重算）");
                    if (autopilot) {
                        Gameplay.stopAutopilot(why);
                    } else {
                        status = why;
                        Hud.markStep(-1, -1, false);
                    }
                    return;
                }
                // B49: the screen took the choice but the action waiting on it never consumed it, so
                // the card effect (headbutt+ moves the pick to the top of the draw pile) would be
                // silently lost. Pause instead of replaying a plan built on a wrong state.
                String why49 = "选牌已应答，但等待中的动作没有取走这张牌（效果可能丢）；计划已保留，点「自动」继续";
                if (autopilot) {
                    Gameplay.stopAutopilot(why49);
                } else {
                    status = why49;
                }
                return;
            }
            String whySel = "该步会打开选牌/奖励界面，但没能替你选；计划已保留，选完点「自动」继续";
            if (autopilot) {
                Gameplay.stopAutopilot(whySel);
                return;
            }
            status = whySel;
            Hud.markStep(-1, -1, false);
            Log.warn("execute: could not answer the open selection; handing control back (" + Driver.selectionKind() + ")");
            return;
        }
        // B85: an end turn that ENDED THE FIGHT is done the moment the fight is over. Waiting for
        // the engine to settle here buys nothing -- the room is gone and the monster turn the line
        // predicted never runs -- and the over-frame cleanup would drop the pending step before it
        // could be counted, so the panel ended up saying "执行中" for a fight that was already won.
        boolean endTurnEndedFight = Gameplay.pending.action.isEndTurn()
                && Gameplay.fightFinished();
        // B157 (user m14819): a live turn PAST the one the sandbox measured is not a finished step.
        // It means the two worlds already disagree about the turn count, so every number the panel
        // shows from here on would be made up. Stop and wait for the player -- this replaces the B126
        // "the fight passed the step" advance, which counted a step as done while the real turn
        // counter had moved.
        int expectedEnd = Gameplay.expectedStepEnd();
        if (!endTurnEndedFight && GameActionManager.turn > expectedEnd) {
            String why = "实机已到第 " + GameActionManager.turn + " 回合，计划这一步只到第 "
                    + expectedEnd + " 回合；自动出牌已停下，计划保留";
            Log.warnEvery("step-overshoot", 5000L, "step " + (Gameplay.step + 1) + "/"
                    + (Gameplay.plan == null ? 0 : Gameplay.plan.plan.size())
                    + " overshot the plan: live turn " + GameActionManager.turn + " > expected "
                    + expectedEnd + " (turnBefore " + pendingTurnBefore + "); the step is kept");
            if (autopilot) {
                Gameplay.stopAutopilot(why);
            } else {
                status = why;
            }
            return;
        }
        if (!endTurnEndedFight && !Gameplay.engineSettled()) {
            return;
        }
        boolean endsTurn = Gameplay.pending.action.isEndTurn();
        // B85: an end turn that ENDS THE FIGHT never advances the turn (poison ticking on the
        // monsters' turn kills the last one, the room ends, GameActionManager.turn stays put), so
        // combat over is the other, equally final, way for that step to be done.
        // B157 (user m14819): otherwise an end turn is done when the live fight reaches the turn the
        // sandbox measured FOR IT -- not as soon as the counter moved by one. A fight that skips
        // turns (TrancePower stacks) takes two or three, and settling after the first compared a
        // half-way board with the planned end-of-step board and "found" a difference that was not
        // there. Wait for the measured turn; an overshoot is handled above.
        if (endsTurn && GameActionManager.turn < expectedEnd && !Gameplay.fightFinished()) {
            return;
        }
        Solver.Step step = pending;
        // 2.0.15 audit fix: compare LIKE WITH LIKE. When the step carries an execution digest
        // (every step the replay walk builds) both sides use the execution profile; when it does not
        // (a hand-built test Result, an old cached Result -- the Step doc says the executor skips
        // the check there), both sides use the search digest. 2.0.13/14 compared the execution live
        // digest against a search expected digest on the fallback path, so any extras difference
        // (relic counter, potion slot, orb amount) or temporary cost read as "the board changed".
        //
        // The execution profile is the right ruler here for real steps: it is a superset of the
        // search one, and it leaves a discarded card's transient costForTurn out (the live game and
        // a sandbox copy clear it at different moments -- the 2.0.14 report).
        boolean execProfile = step.execDigest != null;
        String execNow = execProfile ? Digest.ofCurrentForExecution() : null;
        String searchNow = execProfile ? null : Digest.ofCurrent();
        String digestNow = execProfile ? execNow : searchNow;
        String stableNow = Digest.stable(digestNow);
        String stableExpected = Digest.stable(execProfile ? step.execDigest : step.digest);
        // B85: an end turn that ENDED THE FIGHT can never match the planned digest -- the room is
        // gone and the monster turn the line predicted never runs -- so the drift path below would
        // sit in its settle window while the panel clears the finished fight out from under the
        // pending step. Combat over is that step's completion, nothing more to verify.
        boolean fightEnded = Gameplay.fightFinished();
        if (!fightEnded && !stableNow.equals(stableExpected)) {
            // B158 (user m15075): judge on ENGINE STATE, not on a stopwatch. The only thing that used to
            // hold this back was AutoPace.verifyMs() (700ms after the last action); what it protected --
            // a card in limbo, an effect still landing -- is already covered by engineSettled() above
            // (empty queues, no current action, no limbo, not ending the turn). A stale digest now means
            // the step really came out differently, and the branch below stops the autopilot.
            // The frame counter only keeps a digest that is still MOVING from being called a mismatch;
            // it is not a timeout and it can never make the panel advance on its own.
            if (!stableNow.equals(lastPendingDigest)) {
                lastPendingDigest = stableNow;
                pendingStableFrames = 0;
                return;
            }
        }
        // B139 (user m08865/m08974): the plan carries one answer per selection screen the SEARCH
        // walked. The live fight can open a different number of them, and the leftovers used to be
        // dropped without a word -- that is how a step could be "answered" three times while the
        // plan had four answers (and the fourth was meant for a screen the fight never opened).
        reportUnusedAnswers();
        pending = null;
        lastPendingDigest = null;
        pendingStableFrames = 0;
        // B147 (user m12327): the two worlds' play traces and random positions, side by side. The
        // trace is engine-side (one entry per card play, whichever side played it), so this is the
        // same kind of fact for the live fight and for the plan the search built.
        String livePlays = spirepilot.mirror.PlayTrace.describe(stepTraceMark);
        String liveRng = spirepilot.mirror.RngStamp.of();
        // P0 (execution audit): compare the EXECUTION profile, not only the search digest. The
        // search digest is the cheap transposition key; it omits potion slots, relic counters and
        // orb amounts, which R15 says must be compared. A difference here is decision-relevant: the
        // remaining steps were ranked on another board, so the plan is not walked any further.
        Digest.Diff execDiff = Digest.Diff.NONE;
        String execLive = null;
        if (!fightEnded && step.execDigest != null) {
            execLive = execNow;
            execDiff = Digest.classifyForExecution(step.execDigest, execLive);
        }
        boolean hasNextStep = plan != null && plan.plan != null && Gameplay.step + 1 < plan.plan.size();
        boolean rngDiff = !fightEnded && hasNextStep && step.rng != null && !step.rng.isEmpty()
                && !spirepilot.mirror.RngStamp.same(step.rng);
        boolean diverged = !fightEnded && !stableNow.equals(stableExpected);
        if (execDiff != Digest.Diff.NONE || diverged || rngDiff) {
            divergedPlan = plan;
            divergedKind = execDiff != Digest.Diff.NONE ? execDiff.name()
                    : (rngDiff ? "RNG" : "SEARCH");
            divergedWhy = execDiff != Digest.Diff.NONE
                    ? Digest.firstDifference(step.execDigest, execLive)
                    : (rngDiff ? "随机位置与计划不同"
                            : Digest.firstDifference(
                                    step.execDigest != null ? step.execDigest : step.digest,
                                    digestNow));
            Log.warn("step " + (Gameplay.step + 1) + " diverged from the plan: kind="
                    + divergedKind + " first=" + divergedWhy
                    + " rng=" + (rngDiff ? "DIFFERS" : "same"));
        }
        if (diverged) {
            // Keep the evidence line (play trace, RNG positions) for the log; the policy is the
            // divergence flag above, not "note and keep walking".
            Gameplay.noteDriftAndContinue(step, digestNow, livePlays, liveRng);
        } else if (!fightEnded && step.action != null && step.action.isEndTurn()
                && !step.plays.isEmpty()) {
            // B147: an end turn that came out RIGHT still prints both sides once. That line is what
            // makes the next "the plan was wrong after an end turn" report readable without a
            // reproduction: it names every card each side played, in order, with its random position.
            Log.info("end turn plays: live " + livePlays + " || sandbox " + step.plays
                    + " || rng " + (spirepilot.mirror.RngStamp.same(step.rng) ? "same"
                            : "DIFFERS planned " + step.rng + " live " + liveRng));
        } else if (!fightEnded && step.action != null
                && (!livePlays.isEmpty() || !step.plays.isEmpty())) {
            // B149 (user m12829): an ordinary step that auto-played something (唐 plays a card at the
            // start of every turn, 奶龙 replays it, a relic queues one) used to print nothing at all
            // unless it was an end turn, so when a fight opened a selection screen "out of nowhere"
            // the log could not say which card opened it. Same two-sided line as an end turn.
            Log.info("step plays: live " + livePlays + " || sandbox " + step.plays
                    + " || rng " + (spirepilot.mirror.RngStamp.same(step.rng) ? "same"
                            : "DIFFERS planned " + step.rng + " live " + liveRng));
        }
        Gameplay.syncMarkers();
        ++verified;
        if (executedPlan != Gameplay.plan) {
            executedPlan = Gameplay.plan;
            executedStepsInPlan = 0;
        }
        ++executedStepsInPlan;
        // B77 (user m21571): a board that came out slightly differently is NOT a reason to stop --
        // noteDriftAndContinue above already printed both sides and said the plan keeps running. The
        // old stop branch here contradicted that promise and stopped the autopilot on things like a
        // temp card sitting in the discard pile rather than the exhaust pile (FrierenMod 魔力).
        // A step that really needs a card the fight no longer has pauses by itself in fail().
        status = "\u7b2c " + ++Gameplay.step + "/" + Gameplay.plan.plan.size() + " \u6b65\u5df2\u6821\u9a8c"
                + (plan != null && divergedPlan == plan
                        ? "\uff08\u4e0e\u9884\u6d4b\u6709\u51fa\u5165\uff0c\u8ba1\u5212\u5df2\u5931\u6548\uff09" : "");
        if (Gameplay.step >= Gameplay.plan.plan.size()) {
            status = "\u8ba1\u5212\u6267\u884c\u5b8c\u6bd5\uff08" + (Gameplay.plan.win ? "\u80dc\u7ebf" : (Gameplay.plan.escaped ? "\u9003\u8dd1" : "\u672a\u80dc")) + "\uff09";
        }
    }

    /**
     * B85: is this fight finished, in any of the shapes the engine reports it?
     *
     * <p>{@code Driver.combatOver()} asks "are the monsters dead and nothing left to resolve". That
     * is one frame too late for the room: the room leaves COMBAT phase first, and the panel clears
     * its slate when that happens, which dropped an end turn that had just won the fight before it
     * could be counted. An end turn that ended the fight is done as soon as any of these is true.
     */
    private static boolean fightFinished() {
        if (spirepilot.drive.Driver.combatOver()) {
            return true;
        }
        try {
            com.megacrit.cardcrawl.rooms.AbstractRoom room = AbstractDungeon.getCurrRoom();
            if (room == null) {
                return true;
            }
            return room.isBattleOver
                    || room.phase != com.megacrit.cardcrawl.rooms.AbstractRoom.RoomPhase.COMBAT;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    /** P2: the fight about to start is the "next fight" a card-reward prediction refers to. */
    private static void noteCalibrationFightStart() {
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p == null) {
                return;
            }
            spirepilot.venture.VentureCalibration.noteFightStart(p.currentHealth,
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.actNum,
                    Gameplay.roomKind(com.megacrit.cardcrawl.dungeons.AbstractDungeon.getCurrRoom()));
        } catch (Throwable ignored) {
            // calibration is telemetry: it must never break the game loop
        }
    }

    /**
     * P2: resolve the prediction against the fight that just ended. {@code followed} is measured on
     * the master deck, not assumed from the advice: an advice nobody took is a different sample and
     * must not be mixed into the table's accuracy.
     */
    private static void noteCalibrationFightEnd() {
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p =
                    com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p == null) {
                return;
            }
            String cardId = spirepilot.venture.VentureCalibration.pendingCard();
            boolean followed = false;
            if (cardId != null && p.masterDeck != null && p.masterDeck.group != null) {
                for (int i = 0; i < p.masterDeck.group.size(); ++i) {
                    com.megacrit.cardcrawl.cards.AbstractCard c = p.masterDeck.group.get(i);
                    if (c != null && cardId.equals(c.cardID)) {
                        followed = true;
                        break;
                    }
                }
            }
            boolean won = "胜利".equals(Gameplay.fightOutcome());
            spirepilot.venture.VentureCalibration.noteFightEnd(won, p.currentHealth, p.maxHealth,
                    followed);
        } catch (Throwable ignored) {
            // telemetry only
        }
    }

    /**
     * Harness hook (B85): has the mod latched "in combat" yet? The first tick on a freshly built
     * board clears the slate and only the NEXT one flips this on, and that flip also nulls the plan
     * -- so a gate that installs a plan between the two loses it before it can run.
     */
    public static boolean inCombatForTest() {
        return inCombat;
    }

    /** Gate hooks for the 2.0.27 auto-start state machine. */
    public static boolean autoStartTriggeredThisCombatForTest() {
        return autoStartTriggeredThisCombat;
    }

    public static boolean autoStartPendingThisCombatForTest() {
        return autoStartPendingThisCombat;
    }

    /** Gate hook: forget the current room/latch so a synthetic test can simulate a new combat. */
    public static void resetCombatTrackingForTest() {
        inCombat = false;
        roomSeen = null;
        idleFrames = 0;
        idleSinceMs = 0L;
        overFrames = 0;
        autoStartPendingThisCombat = false;
        autoStartTriggeredThisCombat = false;
    }

    /** Harness hook for the settle predicate (P2-2f): limbo must count as "not settled". */
    public static boolean unknownCombatScreenUpForTest() {
        return unknownCombatScreenUp();
    }

    /**
     * True when a screen the engine's action reader does not understand owns the combat frame.
     * Vanilla pickers/rewards keep their normal paths; a custom/mod screen is left to the player
     * instead of being treated as "no legal actions" or answered by a heuristic.
     */
    private static boolean unknownCombatScreenUp() {
        try {
            if (!AbstractDungeon.isScreenUp || !Gameplay.inRoomCombat() || pauseMenuUp()) {
                return false;
            }
            AbstractDungeon.CurrentScreen screen = AbstractDungeon.screen;
            if (screen == null) {
                return false;
            }
            switch (screen) {
                case NONE:
                case NO_INTERACT:
                case FTUE:
                case BOSS_REWARD:
                case GRID:
                case CARD_REWARD:
                case HAND_SELECT:
                    return false;
                default:
                    return true;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean engineSettledForTest() {
        return engineSettled();
    }

    /**
     * A monster that has not rolled its move still carries the placeholder intent. A plan captured
     * there mirrors a monster that will do nothing on its turn, while the live one gets its real
     * move -- the exact shape of the "one step then drift" report from a fight entered by load.
     */
    private static boolean intentsUnrolled() {
        try {
            com.megacrit.cardcrawl.rooms.AbstractRoom room = AbstractDungeon.getCurrRoom();
            if (room == null || room.monsters == null || room.monsters.monsters == null) {
                return false;
            }
            java.util.ArrayList monsters = room.monsters.monsters;
            for (int i = 0; i < monsters.size(); ++i) {
                AbstractMonster monster = (AbstractMonster)monsters.get(i);
                if (monster == null || monster.isDeadOrEscaped()) {
                    continue;
                }
                if (monster.intent == null || monster.intent == AbstractMonster.Intent.DEBUG) {
                    return true;
                }
            }
            return false;
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    /** Null when the board can be planned now; a short reason while it is still opening up. */
    private static String solveWaitReason() {
        if (!Gameplay.intentsUnrolled()) {
            intentWaitSince = 0L;
            intentWaitExpired = false;
            return null;
        }
        if (intentWaitExpired) {
            return null;
        }
        long time = now();
        if (intentWaitSince == 0L) {
            intentWaitSince = time;
        }
        if (time - intentWaitSince >= INTENT_WAIT_MAX_MS) {
            intentWaitExpired = true;
            Log.warn("solve: a living monster still shows intent DEBUG after " + (time - intentWaitSince)
                    + "ms; planning anyway");
            return null;
        }
        return "怪物意图还没确定";
    }

    private static boolean engineSettled() {
        try {
            GameActionManager gameActionManager = AbstractDungeon.actionManager;
            if (gameActionManager == null) {
                return true;
            }
            if (!gameActionManager.actions.isEmpty() || !gameActionManager.cardQueue.isEmpty() || !gameActionManager.monsterQueue.isEmpty() || !gameActionManager.preTurnActions.isEmpty() || gameActionManager.usingCard || gameActionManager.turnHasEnded) {
                return false;
            }
            // GameActionManager.update() pulls the next action into currentAction at the end of a
            // frame and only runs it on the following one, so "the list is empty" is one frame too
            // early. Without this the board looked settled while the last action (a heal, a block
            // gain) had not executed yet -- that is how a potion's relic heal got lost.
            if (gameActionManager.currentAction != null && !gameActionManager.currentAction.isDone) {
                return false;
            }
            if (Driver.isAwaitingSelection() || AbstractDungeon.isScreenUp) {
                return false;
            }
            // A played card sits in limbo between "queued" and "in the discard pile". The digest
            // changes when it lands, so treating limbo as settled made every card look like drift --
            // which triggered a replan per card (the per-card lag) and eventually dropped the plan.
            if (AbstractDungeon.player != null && AbstractDungeon.player.limbo != null
                    && !AbstractDungeon.player.limbo.isEmpty()) {
                return false;
            }
            return AbstractDungeon.player == null || !AbstractDungeon.player.isEndingTurn;
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    public static void toggleAutopilot() {
        Hud.demoOff();
        // 1.9.6 (user): 自动 on a padded (display) step is a request to SOLVE the live board, not to
        // walk a line the search never chose. The report pressed 自动 after the padded-tail stop and
        // walked three display end turns into the hit; the ack no longer covers padding, so this
        // press has to mean the useful thing instead of re-raising the same stop.
        if (!autopilot && plan != null && plan.plan != null && step >= 0 && step < plan.plan.size()
                && plan.plan.get(step) != null && plan.plan.get(step).action != null
                && plan.plan.get(step).action.padding) {
            Gameplay.startQuickSolve(true);
            return;
        }
        // 1.8.2: pressing 自动 after a "this line only ends turns" stop is the player's explicit
        // "walk it anyway". Remember that for THIS plan -- one step only (executeStepInternal
        // clears it once the step lands). A fresh 计算 clears it too.
        if (!autopilot && plan != null && quietStopPlan == plan) {
            losingAckPlan = plan;
            // 1.9.5 (user): this press IS the confirmation, so the weak-line gate must not ask for
            // a SECOND press (the stop already said what the line is).
            weakConfirmed = true;
        }
        if (!autopilot && !Gameplay.hasPlan()) {
            // Turning autopilot on without a plan is a request to solve and go, not an error.
            if (!Gameplay.inFight()) {
                status = "\u672a\u5728\u6218\u6597\u4e2d\uff1a\u5148\u8fdb\u5165\u4e00\u573a\u6218\u6597";
                return;
            }
            if (quick != null) {
                // A 计算 is already running: arm it (a second press cancels the arming).
                if (autoplayArmed) {
                    autoplayArmed = false;
                    status = "已取消：算完不会自动出牌";
                    Log.info("autopilot: arming cancelled on the running search");
                    return;
                }
                autoplayArmed = true;
                autoplayReason = "自动出牌";
                status = "计算中：算完自动开始出牌（再按一次取消）";
                Log.info("autopilot: armed on the running search");
                return;
            }
            if (deep != null) {
                status = "\u6df1\u5ea6\u641c\u7d22\u8fdb\u884c\u4e2d\uff1a\u5148\u70b9\u300c\u8ba1\u7b97\u300d\u505c\u6b62\u5b83";
                return;
            }
            // Player report 2026-12-06: "出了结果，一点自动又重复计算". A result is on screen but
            // every step of it is used up -- pressing 自动 used to silently throw that result away
            // and start a fresh search. 半自动 must not do the player's thinking for them (B55:
            // 计算完就冻结; the player's 计算 is what starts a new route). 全自动 keeps its documented
            // "路线走完会接着算" promise, so only 半自动 refuses here.
            if (plan != null && !Gameplay.fullAuto()) {
                status = "\u8def\u7ebf\u5df2\u8d70\u5b8c\uff08\u4e0d\u4ee3\u8868\u6253\u4e0d\u8fc7\uff09\uff1b\u70b9\u300c\u8ba1\u7b97\u300d\u53ef\u4ee5\u518d\u7b97\u4e00\u6761";
                Log.info("autopilot: the 自动 press will not silently re-solve an exhausted plan");
                return;
            }
            // B51 (m15336-2): 自动出牌 IS 计算 + 自动执行. The old path called the blocking solveLive()
            // with its own budget ladder, which is exactly why "先计算再自动" behaved differently.
            autoplayReason = "自动出牌";
            Gameplay.startQuickSolve(true);
            if (!Gameplay.hasPlan()) {
                status = "正在计算（和「计算」同一条路）：算完自动开始出牌";
                return;
            }
            if (autopilot) {
                // A cached win line was adopted and is already playing.
                return;
            }
            // A cached line that is not a win: fall through to the usual confirmation press.
        }
        // m07347: 全自动 is NOT asking to win -- it is asking for the best short-horizon line, so a
        // survival line IS the answer there. The confirmation press exists to stop 半自动 from
        // playing a weak line silently; in 全自动 it only stalls the run before the first card.
        if (!(autopilot || Gameplay.fullAuto() || plan == null || Gameplay.plan.win
                || Gameplay.plan.escaped || weakConfirmed)) {
            weakConfirmed = true;
            status = "\u672a\u627e\u5230\u80dc\u7ebf\uff08\u53ea\u662f\u5c3d\u529b\u7ebf\uff09\uff1b\u518d\u70b9\u300c\u81ea\u52a8\u51fa\u724c\u300d\u786e\u8ba4\u6267\u884c";
            return;
        }
        if (autopilot) {
            Gameplay.markAutopilotOff();
            return;
        }
        Gameplay.startAutoplay();
    }

    /** Turn the autopilot on with one beat of delay before the first card. */
    private static void startAutoplay() {
        // B78 (user m21889): a line whose replay lost a step is not safe to play -- the steps shown
        // are a prefix of a different game. Refuse it here, the single place every autopilot start
        // goes through, so 自动 and the armed 算完开始 path behave the same.
        if (plan != null && !plan.planVerified) {
            status = spirepilot.search.PlanText.headline(plan);
            Log.warn("autopilot: not playing a line that did not replay | " + status);
            return;
        }
        autopilot = true;
        autopilotFailures = 0;
        exhaustedSelectionSinceMs = 0L;
        // A fresh autopilot run starts with one beat of delay too, otherwise the first card is
        // already gone by the time the player looks at the panel.
        nextActionAtMs = AutoPace.nextAt(now(), AutoPace.delayMs());
        weakConfirmed = false;
        autoplayArmed = false;
        stopNote = "";
        status = "\u81ea\u52a8\u6267\u884c\u4e2d\uff08\u518d\u70b9\u300c\u81ea\u52a8\u51fa\u724c\u300d\u505c\u6b62\uff09";
        Log.info("autopilot on");
    }

    private static void markAutopilotOff() {
        autopilot = false;
        autoplayArmed = false;
        autopilotFailures = 0;
        nextActionAtMs = 0L;
        weakConfirmed = false;
        stopNote = "";
        status = "\u81ea\u52a8\u6267\u884c\u5df2\u505c\u6b62";
        Log.info("autopilot off");
    }

    /**
     * B51: a solved line landed while 自动出牌 was armed.
     *
     * <p>A proven win starts playing immediately. A survival line is NOT played silently: that is the
     * same confirmation the two-press flow always required ("再按一次自动"), so nothing plays a
     * "no win found" line just because the search happened to finish late.
     */
    private static void beginAutoplay(String why) {
        autoplayArmed = false;
        if (plan == null || !Gameplay.hasPlan()) {
            status = why + "：算完了，但没有可执行的步骤";
            return;
        }
        // m07347: same rule as the toggleAutopilot gate -- 全自动 wants the best short line, not a
        // win, so it plays a survival line without a second press. The B78 replay check below in
        // startAutoplay() still refuses an unverified line; that one is about safety, not intent.
        if (plan.win || plan.escaped || Gameplay.fullAuto()) {
            Gameplay.startAutoplay();
            return;
        }
        status = why + "：" + spirepilot.search.PlanText.headline(plan) + "；这是尽力线，再按一次\u300c\u81ea\u52a8\u300d\u6267\u884c";
        Log.info("autopilot: the adopted line is a survival line, waiting for confirmation");
    }

    /** True while 自动出牌 has asked for a solve and is waiting for it to land (B51). */
    /**
     * Harness hook (m16202-2): drop the line the way a finished route does, so a gate can check
     * that the autopilot STOPS there instead of quietly searching again.
     */
    public static void dropPlanForTest() {
        plan = null;
        planBuiltAt = -1L;
        step = 0;
        stepTarget = 0;
        pending = null;
        Gameplay.clearPendingChoice();
    }

    /**
     * Harness hook (S344): the plan is still on screen but every step has been used up -- the state
     * a finished route leaves behind. {@link #hasPlan()} is false here while {@code plan != null}.
     */
    public static void exhaustPlanForTest() {
        step = plan == null || plan.plan == null ? 0 : plan.plan.size();
        pending = null;
        Gameplay.clearPendingChoice();
    }

    /** Harness hook (m16202-2): autopilot on, nothing armed, no search in flight. */
    public static void autopilotOnForTest() {
        autopilot = true;
        autoplayArmed = false;
        nextActionAtMs = 0L;
    }

    /**
     * Harness hook (S259): autopilot off while the PLAN stays installed.
     *
     * <p>{@link #installPlanForTest} turns the autopilot on, and the confirmation-press gate only
     * runs when it is off -- so a gate that wants to press 自动出牌 on an installed line needs to get
     * back to that state without dropping the line.
     */
    public static void markAutopilotOffForTest() {
        Gameplay.markAutopilotOff();
    }

    /** Harness hook (S260): clear the autopilot state a gate turned on, without touching the plan. */
    public static void stopAutopilotForTest() {
        Gameplay.stopAutopilot("gate cleanup");
    }

    /**
     * Harness hook (S264): run one scheduler slice of the pace wait, without waiting for the clock.
     *
     * <p>{@link #prefetchDuringPace} only runs on the frames where the autopilot is deliberately
     * idling, so a gate that wants to see it start a prediction would otherwise have to fake a
     * whole frame loop.
     */
    public static void prefetchDuringPaceForTest() {
        Gameplay.prefetchDuringPace();
    }

    /** Harness hook (S264): park the autopilot on its pace wait, so a tick cannot play a step. */
    public static void setPaceWaitForTest(long ms) {
        nextActionAtMs = now() + Math.max(0L, ms);
    }

    public static int lastDriftStepForTest() {
        return drift;
    }

    /**
     * Probe hook (S127): adopt a solved line as if 计算 had just finished, starting at a given step.
     *
     * <p>Autopilot is on, so one {@link #tick()} deploys that step -- which is exactly what the gate
     * needs to prove "a missing card pauses but keeps the plan" (B77).
     */
    public static void installPlanForTest(Solver.Result result, int startStep) {
        plan = result;
        step = Math.max(0, Math.min(startStep, result == null || result.plan == null
                ? 0 : result.plan.size() - 1));
        stepTarget = 0;
        planBuiltAt = now();
        pending = null;
        Gameplay.clearPendingChoice();
        drift = 0;
        autopilot = true;
        autoplayArmed = false;
        nextActionAtMs = 0L;
        lastActionAtMs = 0L;
        status = "";
        // S177/S180: this hook used to end with Hud.set(Gameplay.lines()), and buildRoute() ran as a
        // side effect of that. Hud.set was removed in 1.1.0 (the panel asks Gameplay.status()
        // instead), which left route empty until some later frame happened to call lines() -- the
        // gates read route() straight away, so they saw nothing. Build it here, where the plan is
        // installed, rather than depend on a renderer that no longer reads this list.
        buildRoute();
    }

    /** Probe hook (S184, B126): pretend one step of the plan is in flight. */
    public static void startPendingForTest(Solver.Step step, int turnBefore) {
        pending = step;
        pendingTurnBefore = turnBefore;
        settleReportAt = 0L;
    }

    /** Probe hook (S184, B126): drop the pretend in-flight step. */
    public static void clearPendingForTest() {
        pending = null;
        lastPendingDigest = null;
        pendingStableFrames = 0;
        settleReportAt = 0L;
    }

    /** Probe hook (S135/S136, B85): how many steps of the plan are behind us. */
    public static int stepForTest() {
        return step;
    }

    /** Probe hook (S135/S136, B85): is one submitted step still waiting for the engine? */
    public static boolean pendingForTest() {
        return pending != null;
    }


    /** Probe hook (S212, B158): the planned answer still held for a screen that has not opened yet. */
    public static String pendingChoiceForTest() {
        return pendingChoice;
    }

    /** Probe hook (S224, B167): the same gate the solve path applies to a cached plan. */
    public static boolean cacheFitsForTest(Solver.Result cached) {
        return Gameplay.cacheFits(cached);
    }

    /** Probe hook (S226, B167): answer the open screen the way a selection step does. */
    public static boolean answerSelectionForTest(Action action) {
        if (action == null) {
            return false;
        }
        Gameplay.planPendingChoice(action);
        return Gameplay.answerSelectionStep(action);
    }

    /** Probe hook (S212, B158): record an answer the way submit() does, to prove it has no clock. */
    public static void holdAnswerForTest(String choice) {
        pendingChoice = choice == null ? "" : choice;
        pendingChoiceDisplay = "";
        pendingChoiceUuids = "";
        pendingChoicePrints = "";
        pendingChoiceMoved = "";
        pendingChoiceMovedUuids = "";
        pendingChoiceAt = 0;
    }
    /** Probe hook (S127): the state a failed step leaves behind, for the gate's assertions. */
    public static String planStateForTest() {
        return "plan=" + (plan == null ? "-" : Integer.toString(plan.plan.size()))
                + " step=" + step
                + " autopilot=" + autopilot
                + " pending=" + (pending == null ? "-" : "1")
                + " status=" + status;
    }

    /** Probe hook (S335/S336): set the quiet-line allowance (0 fresh, quietReplanMaxForTest() spent). */
    public static void setQuietReplansForTest(int n) {
        setQuietReplansForTest(n, GameActionManager.turn);
    }

    /** Probe hook (S345): same, with the TURN the allowance belongs to (a stale turn must reset). */
    public static void setQuietReplansForTest(int n, int turn) {
        quietReplans = Math.max(0, n);
        quietReplanTurn = turn;
    }

    /** Probe hook (S336): the allowance that survives an automatic re-solve (the bound must hold). */
    public static int quietReplansForTest() {
        return quietReplans;
    }

    /** Probe hook (S345): the turn the current allowance is attached to. */
    public static int quietReplanTurnForTest() {
        return quietReplanTurn;
    }

    /** Probe hook (S335): the documented bound itself, so a gate never hard-codes it. */
    public static int quietReplanMaxForTest() {
        return QUIET_REPLAN_MAX;
    }

    /** Probe hook (S350): the plan's remaining steps have been invalidated by a live mismatch. */
    public static boolean planDivergedForTest() {
        return plan != null && divergedPlan == plan;
    }

    /** Probe hook (S350): why the plan was invalidated. */
    public static String planDivergedWhyForTest() {
        return divergedWhy;
    }

    /** Probe hook (S358): install a fake oracle; null restores the unavailable default. */
    public static void setVentureOracleForTest(spirepilot.venture.VentureOracle oracle) {
        // null restores the by-character auto-selection (vanilla / 字修 table).
        ventureOracle = oracle;
    }

    private static spirepilot.venture.VentureOracle activeOracle() {
        if (ventureOracle != null) {
            return ventureOracle;
        }
        // Our table first; if it cannot answer (uncovered act/card), the optional STS Metrics
        // popularity signal may break a tie. Its tier is L0, so it never feeds auto-pick.
        return new spirepilot.venture.CompositeOracle(
                spirepilot.venture.TableOracle.forPlayer(),
                spirepilot.venture.MetricsOracle.shared());
    }

    /** Probe hook (S347): the live numbers the lethal-end-turn vote reads. */
    public static String endTurnNumbersForTest() {
        int block = AbstractDungeon.player == null ? 0 : AbstractDungeon.player.currentBlock;
        return "incoming=" + Gameplay.intentDamage() + " block=" + block
                + " hp=" + Gameplay.currentHp() + " playable=" + Gameplay.playableHandCount();
    }

    /** Probe hook (S127): feed the drift path one step, to prove it no longer drops the plan. */
    public static void driftForTest() {        if (plan != null && plan.plan != null && step < plan.plan.size()) {
            // B147: "" on both sides means "no live evidence", which is what this hook has.
            Gameplay.noteDriftAndContinue(plan.plan.get(step), Digest.ofCurrent(), "", "");
        }
    }

    /** Probe hook (S268): take the protective stop path without a live fight. */
    public static void stopForTest(String reason) {
        Gameplay.stopAutopilot(reason);
    }

    /** Probe hook (S268): the note the panel's stop row is built from. */
    public static String stopNoteForTest() {
        return stopNote;
    }

    /** Probe hook (S344): the status line the panel would print right now. */
    public static String statusForTest() {
        return status;
    }

    /** Probe hook (S271): put a measured risk on the panel without a live end turn. */
    public static void riskForTest(EndTurnRisk risk) {
        lastRisk = risk;
        riskPlan = null;
        riskStep = -1;
        riskTurn = -1;
        riskHp = -1;
    }

    /** Probe hook (S271): the "press again to really end the turn" state. */
    public static void confirmRiskForTest() {
        lethalConfirmed = true;
    }

    /** Probe hook (S272): a risk that counts as measured at the current cursor. */
    public static void riskAtCursorForTest(EndTurnRisk risk) {
        lastRisk = risk;
        Gameplay.rememberRisk(GameActionManager.turn, Gameplay.currentHp());
    }

    /** Probe hook (S272): whether the blocked end turn is waiting for its second press. */
    public static boolean riskConfirmArmedForTest() {
        return lethalConfirmed;
    }

    public static boolean autoplayArmed() {
        return autoplayArmed;
    }

    public static boolean autopilot() {
        return autopilot;
    }

    /** MODE_HALF or MODE_FULL. See the field block for why this is one flag, not two paths. */
    public static int autoMode() {
        return autoMode;
    }

    public static boolean fullAuto() {
        return autoMode == MODE_FULL;
    }

    /**
     * 半自动 -> 全自动 -> 半自动. Turning it off also stops a running autopilot: leaving it on while
     * the mode says 半自动 would be a state the panel cannot draw.
     */
    public static void cycleAutoMode() {
        autoMode = autoMode == MODE_FULL ? MODE_HALF : MODE_FULL;
        autoReplans = 0;
        if (autoMode == MODE_HALF) {
            // m07347: the switch has to take effect NOW, not when the running search lands. 半自动
            // must never start playing by itself, so an armed solve loses its arming even while the
            // search is still in flight (the search itself keeps going -- 计算 asked for it).
            boolean wasArmed = autoplayArmed;
            autoplayArmed = false;
            if (autopilot) {
                Gameplay.stopAutopilot("已切回半自动，路线走完就停");
                return;
            }
            if (wasArmed) {
                status = "已切回半自动：算完不会自动出牌";
                Log.info("auto mode: half, arming cancelled on the running search");
                return;
            }
        }
        status = autoMode == MODE_FULL
                ? "全自动：路线走完会接着算，直到战斗结束（再点「自动 关」停止）"
                : "半自动：算完这条线，走完就停";
        Log.info("auto mode: " + (autoMode == MODE_FULL ? "full" : "half"));
    }

    /**
     * 全自动 counts consecutive re-solves with no progress as a brake. Anything that proves the board
     * moved (a step actually executed, a new fight) resets it -- see the call sites.
     */
    private static void resetAutoReplans() {
        autoReplans = 0;
    }

    /** Probe hook: the brake counter, so a gate can prove it stops instead of looping forever. */
    public static int autoReplansForTest() {
        return autoReplans;
    }

    /**
     * 2.0.15 audit gate (S385): the (expected, live) stable pair the settle check compares.
     *
     * <p>The pair must use ONE profile on both sides: execution when the step carries an
     * {@code execDigest}, search when it does not. Mixing them (the 2.0.14 fallback) reads every
     * relic counter / potion slot / orb amount as a changed board for hand-built or old steps.
     */
    public static String[] settleProfilesForTest(String stepDigest, String execDigest,
                                                 String searchNow, String execNow) {
        boolean execProfile = execDigest != null;
        return new String[]{
                Digest.stable(execProfile ? execDigest : stepDigest),
                Digest.stable(execProfile ? execNow : searchNow)};
    }

    /**
     * Probe hook: force the mode. The gates run in one process, so a gate that leaves 全自动 on would
     * silently change what the next gate measures -- S99 in particular asserts that a finished route
     * STOPS the autopilot, which is only true in 半自动.
     */
    public static void setAutoModeForTest(int mode) {
        autoMode = mode == MODE_FULL ? MODE_FULL : MODE_HALF;
        autoReplans = 0;
    }

    public static void onEscapePolicyChanged(EscapePolicy.Mode mode) {
        Log.info("escape policy: " + mode.label);
        if (plan != null) {
            plan = null;
            stopNote = "";
            status = "\u9003\u8dd1\u7b56\u7565\u5df2\u6539\u4e3a\u300c" + mode.label + "\u300d\uff1b\u70b9\u300c\u8ba1\u7b97\u300d\u91cd\u7b97";
        } else {
            status = "\u9003\u8dd1\u7b56\u7565\uff1a \u300c" + mode.label + "\u300d";
        }
    }

    public static void executePlan() {
        if (!autopilot) {
            Gameplay.toggleAutopilot();
        }
    }

    public static int verifiedSteps() {
        return verified;
    }

    /** Player-facing text for a refusal; the raw reason stays in English in the log. */
    private static String refusalText(String reason) {
        if ("not in combat".equals(reason)) {
            return "不在战斗中：先进入一场战斗";
        }
        if ("engine busy".equals(reason)) {
            return "引擎还在结算：等一拍再点";
        }
        if ("a screen is open".equals(reason)) {
            return "有界面开着（选牌/奖励/地图）：先处理掉再计算";
        }
        if ("no player".equals(reason)) {
            return "没有角色";
        }
        return "现在不能计算：" + reason;
    }

    private static String blockedReason() {
        return Gameplay.blockedReason(null);
    }

    /**
     * B162 (user m16041): an open pick screen is a decision the search can start from. It is the only
     * thing allowed to be "in the way" of a step that answers it; everything else (a queue still
     * running, a screen nobody planned for) is still a refusal.
     */
    private static String blockedReason(Action answering) {
        try {
            if (AbstractDungeon.player == null) {
                return "no player";
            }
            AbstractRoom abstractRoom = AbstractDungeon.getCurrRoom();
            if (abstractRoom == null || abstractRoom.phase != AbstractRoom.RoomPhase.COMBAT) {
                return "not in combat";
            }
            GameActionManager gameActionManager = AbstractDungeon.actionManager;
            if (gameActionManager == null) {
                return "no action manager";
            }
            boolean pick = Driver.isAwaitingSelection() || AbstractDungeon.isScreenUp;
            boolean answerStep = answering != null && answering.isSelection();
            if (!(gameActionManager.actions.isEmpty() && gameActionManager.cardQueue.isEmpty() && gameActionManager.monsterQueue.isEmpty() && gameActionManager.preTurnActions.isEmpty() && !gameActionManager.usingCard)) {
                if (!(pick && answerStep)) {
                    return "engine busy";
                }
            }
            if (pick && !answerStep) {
                return "a screen is open";
            }
            return null;
        }
        catch (Throwable throwable) {
            return "state unreadable: " + throwable;
        }
    }

    public static String viewRestore() {
        return viewRestore;
    }

    public static String vfxSweep() {
        return vfxSweep;
    }

    public static int renderRepairs() {
        return renderRepairs;
    }

    public static String renderRepairDetail() {
        return renderRepairDetail;
    }

    public static int driftCount() {
        return drift;
    }

    static {
        status = "idle";
        renderRepairDetail = "";
        viewRestore = "clean";
        escapeNote = "";
        history = new ArrayList<Solver.Step>();
        rowSteps = new ArrayList<Integer>();
        route = new ArrayList<spirepilot.ui.RouteRow>();
        stepTarget = -1;
        vfxSweep = "clean";
    }

    public static final class EndTurnRisk {
        public final int hpBefore;
        public final int hpAfter;
        public final int damage;
        public final int incoming;
        public final boolean wouldDie;
        public final boolean ok;
        public final String error;

        public EndTurnRisk(int hpBefore, int hpAfter, boolean ok, String error) {
            this(hpBefore, hpAfter, 0, ok, error);
        }

        public EndTurnRisk(int hpBefore, int hpAfter, int incoming, boolean ok, String error) {
            this.hpBefore = hpBefore;
            this.hpAfter = Math.max(0, hpAfter);
            this.incoming = incoming;
            this.damage = Math.max(0, hpBefore - hpAfter);
            this.wouldDie = hpAfter <= 0;
            this.ok = ok;
            this.error = error;
        }

        public String describe() {
            if (!this.ok) {
                return "\u98ce\u9669\u9884\u6d4b\u5931\u8d25: " + this.error;
            }
            return "\u7ed3\u675f\u56de\u5408\u9884\u8ba1 -" + this.damage + " HP \u2192 HP " + this.hpAfter + (this.incoming > 0 ? "\uff08\u6765\u88ad \u2265" + this.incoming + "\uff09" : "") + (this.wouldDie ? "\uff08\u4f1a\u6b7b\uff09" : "");
        }

        /**
         * The panel row for an end turn that is about to be taken: empty when the end turn is safe,
         * so an ordinary turn stays quiet. Written in the player's terms -- what it costs, where HP
         * lands, and what to do instead -- because this row is the one place the warning is seen
         * BEFORE the press.
         */
        public String displayText(int playerMaxHp) {
            if (!this.ok) {
                return "\u7ed3\u675f\u56de\u5408\u7684\u98ce\u9669\u6ca1\u7b97\u51fa\u6765\uff0c\u4e0d\u80fd\u786e\u5b9a\u8fd9\u4e00\u6b65\u5b89\u5168"
                        + "\uff08\u7ec6\u8282\u5728 solver.log\uff09\uff1b\u5148\u51fa\u724c\uff0c\u6216\u70b9\u300c\u8ba1\u7b97\u300d\u6362\u4e00\u6761\u7ebf";
            }
            if (this.wouldDie) {
                return "\u7ed3\u675f\u56de\u5408\u98ce\u9669\u8fc7\u9ad8\uff1a\u9884\u8ba1\u6389 " + this.damage
                        + " \u8840\uff0cHP \u4f1a\u5f52\u96f6" + this.pressure()
                        + "\uff1b\u5148\u51fa\u724c\u6321\u4f4f\uff0c\u6216\u70b9\u300c\u8ba1\u7b97\u300d\u6362\u4e00\u6761\u7ebf";
            }
            if (this.hpAfter <= Gameplay.riskMargin(playerMaxHp)) {
                return "\u7ed3\u675f\u56de\u5408\u98ce\u9669\u8fc7\u9ad8\uff1a\u9884\u8ba1\u6389 " + this.damage
                        + " \u8840\uff0c\u53ea\u5269 " + this.hpAfter + " HP" + this.pressure()
                        + "\uff1b\u4e0b\u4e00\u51fb\u5c31\u53ef\u80fd\u5012\u4e0b\uff0c\u5148\u51fa\u724c";
            }
            return "";
        }

        /** Why the autopilot stopped. The numbers live in {@link #displayText(int)} beside it. */
        public String stopText() {
            if (!this.ok) {
                return "\u7ed3\u675f\u56de\u5408\u7684\u98ce\u9669\u6ca1\u7b97\u51fa\u6765\uff1b\u5148\u51fa\u724c\uff0c\u6216\u70b9\u300c\u8ba1\u7b97\u300d\u6362\u4e00\u6761\u7ebf";
            }
            return "\u7ed3\u675f\u56de\u5408\u98ce\u9669\u8fc7\u9ad8\uff1b\u5148\u51fa\u724c\uff0c\u6216\u70b9\u300c\u8ba1\u7b97\u300d\u6362\u4e00\u6761\u7ebf";
        }

        private String pressure() {
            return this.incoming > 0
                    ? "\uff08\u73b0\u5728 " + this.hpBefore + "\uff0c\u6765\u88ad\u81f3\u5c11 " + this.incoming + "\uff09"
                    : "";
        }
    }

    public static enum EndTurnDecision {
        ALLOW,
        CONFIRM,
        STOP;

    }
}