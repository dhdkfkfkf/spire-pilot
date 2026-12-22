package spirepilot.mirror;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * The process-global fields that hold combat state, expressed as a table so a mirror can swap the
 * whole world in and out.
 *
 * <p>Combat state is NOT all reachable from {@code AbstractDungeon.player}: the game keeps RNG
 * streams, the action manager, the turn counter and the energy gate in <em>static</em> fields, and a
 * few relics cache per-combat flags the same way. A mirror that ignores those either reads the live
 * game's numbers or writes into them.
 *
 * <p>Four kinds:
 * <ul>
 *   <li>{@code CLONE} -- a reference to a combat object graph; deep-copied per mirror.</li>
 *   <li>{@code CONTAINER} -- a process-global list/map whose <em>contents</em> are state
 *       ({@code CardCrawlGame.metricData}, the effect lists, tip counters). Copied by value, and
 *       installed as a throwaway container so the live object never receives a write.</li>
 *   <li>{@code MUTABLE_CONTAINER} -- the same idea for a {@code static final} container we cannot
 *       swap: JDK 21 refuses {@code Field.set} on a static final ({@code
 *       FieldAccessorImpl.throwFinalFieldIllegalAccessException}). The contents are deep-copied per
 *       mirror, installed by rewriting the shared object IN PLACE, and the live contents are
 *       snapshotted at install and put back on uninstall.</li>
 *   <li>{@code VALUE} -- a scalar, enum, String or {@code Color} holder. Colors are written back
 *       IN PLACE, because other objects keep a reference to the same Color instance.</li>
 *   <li>{@code PREF} -- a {@code Prefs} save file. The object is shared (the engine's own call
 *       sites do not hold references we could swap), but its {@code filepath} is redirected to
 *       {@link SandboxPrefs} while installed and its {@code data} map is replaced by a copy, so a
 *       simulated card's {@code flush()} cannot reach the player's save.</li>
 * </ul>
 */
public final class Statics {

    public enum Kind { CLONE, CONTAINER, MUTABLE_CONTAINER, VALUE, COLOR, PREF }

    public static final class Spec {
        public final Class<?> owner;
        public final String name;
        public final Field field;
        public Kind kind;
        /**
         * Clone roots that must not be written back: the object a simulated card OPENED stays in the
         * sandbox and the live static keeps pointing at the live object.
         *
         * <p>Read-back exists to carry post-step state (HP, powers, RNG) into the live world. A UI
         * screen is not state the live game needs from a simulation -- and writing the sandbox's copy
         * back is exactly how "I only pressed F8 and a card choice screen appeared" happens.
         */
        public boolean discardOnReadBack;

        /** Precomputed: label() sits inside World.fork, i.e. thousands of times per second. */
        private final String label;

        Spec(Class<?> owner, String name, Field field, Kind kind) {
            this.owner = owner;
            this.name = name;
            this.field = field;
            this.kind = kind;
            this.label = owner.getSimpleName() + "." + name;
        }

        public String label() {
            return label;
        }

        @Override
        public String toString() {
            return kind + " " + label();
        }
    }

    /** Combat object graphs: one clone per mirror, and the thing the search actually branches on. */
    private static final Object[][] ROOTS = {
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "player"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "actionManager"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "currMapNode"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "gridSelectScreen"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "handCardSelectScreen"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "overlayMenu"},
            // Screens a simulated card can OPEN are cloned, not merely restored by reference.
            // Discovery and the "Potion of <type>" potions call CardRewardScreen.customCombatOpen on
            // the screen OBJECT: rewardGroup, discoveryCard, hasTakenAll and the private
            // discovery/chooseOne flags all change in place. A VALUE spec only restores the static
            // reference, so with the real object shared those writes survived the mirror -- which is
            // how a simulated win popped the real post-combat card screen. Owning a copy makes the
            // open, the answer and the close entirely local to the sandbox.
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "cardRewardScreen"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "dynamicBanner"},
            // RNG: every stream is captured, not just the ones combat visibly uses. A simulated
            // shuffle that consumes shuffleRng must not advance the live run's stream.
            //
            // That intent was NOT met until 2026-11-02: java.util.Random keeps its position in an
            // AtomicLong, ClonePolicy shares java.util.concurrent.* by reference, so every "clone"
            // here pointed at the LIVE seed. Searching advanced the real run's streams and sibling
            // forks drew from one shared sequence. Cloner now copies a Random by stream position.
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "monsterRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "mapRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "eventRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "merchantRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "cardRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "treasureRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "relicRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "potionRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "monsterHpRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "aiRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "shuffleRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "cardRandomRng"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "miscRng"},
            // The global libGDX RNG behind MathUtils.random()/randomBoolean(). Not a Megacrit field,
            // so nothing else sweeps it: 533 random() call sites in the base jar (monster hit
            // jitter, CardGroup.random, PummelDamageAction, the vanilla characters) and 14 classes in
            // Narmaya alone. A plain non-final static, so it swaps like any other root.
            {com.badlogic.gdx.math.MathUtils.class, "random"},
            // java.util.Collections' private static Random (JDK 8: field `r`). Collections.shuffle(List)
            // uses it for discard order, and mods use the same call for combat choices (Replay the
            // Spire's ColorShiftPower shuffles its color list and offers three random effects).
            // Left shared, search forks advance the live stream and a replay re-shuffles differently.
            {java.util.Collections.class, "r"},
            // Not a list: a single accumulating MetricData record. It is cloned rather than
            // swapped as a container, so a simulated combat cannot append to the live run's metrics.
            {com.megacrit.cardcrawl.core.CardCrawlGame.class, "metricData"},
            // B26: the screen shake the player sees while a search runs.
            //
            // CardCrawlGame.screenShake is ONE process-wide ScreenShake object holding private
            // duration/x/intensity fields. AbstractCreature.decrementBlock calls
            // CardCrawlGame.screenShake.shake(MED, SHORT, false) whenever a hit is absorbed by
            // block (before the damage is even applied) and ShakeScreenAction.update() does the
            // same, both through the static reference. The old shell sweep parked this field as a
            // VALUE spec, which only saves and restores the REFERENCE: the sandbox kept writing
            // into the live object, so every blocked hit inside the search re-armed the live
            // shake and CardCrawlGame.update(viewport) really shook the window for the whole
            // search. Owning a copy makes the shake sandbox-local.
            {com.megacrit.cardcrawl.core.CardCrawlGame.class, "screenShake"},
    };

    /** Process-global containers whose CONTENTS are state. */
    private static final Object[][] CONTAINERS = {
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "effectList"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "effectsQueue"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "topLevelEffects"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "topLevelEffectsQueue"},
            {com.megacrit.cardcrawl.helpers.DrawMaster.class, "drawList"},
            {com.megacrit.cardcrawl.helpers.TipTracker.class, "tips"},
    };

/**
     * Mod-owned containers whose CONTENTS are combat state, mirrored by content.
     *
     * <p>Not reachable for {@link ModStatics}, which only mirrors mutable scalars. Most are
     * {@code static final} (JDK 21 refuses {@code Field.set} on those); the two {@code recyclecards}
     * entries are plain statics but are listed here anyway so one mechanism covers both, and because
     * rewriting a list in place is the only way to keep identity with the live objects.
     *
     * <p>Adjudicated one at a time from {@code tools/audit/static_refs.py} output; the commentary on
     * each row says what breaks without it.
     */
    private static final String[][] MOD_CONTAINERS = {
            // CaiNongMod's GetInside keeps the two cards it took ("下次打出「搞里头」时打出上次选择的两张牌").
            // Left shared, a search that played GetInside cleared the live list and left sandbox card
            // objects in it -- and the game's own clear ran against the live list mid-search (m25378).
            {"CaiNongMod.helpers.ModHelper", "cards_Inside"},
            // ninja / ElainaMod "recycle" piles: a card parked here comes back later in the fight.
            // Shared, a simulated recycle either ate the live card or handed the sandbox a card the
            // live game already owned (found by the static-refs audit, 2026-11-02).
            {"spirepilot.demo.ninjaMod", "recyclecards"},
            {"ElainaMod.modcore.ElainaMod", "recyclecards"},
            // aristocrat: cards flagged "retain until played" this combat, and the silk curtains seeded
            // into the opening hand (a per-combat Set that decides the first turn's hand size).
            {"aristocrat.util.TemporaryRetainHelper", "retainUntilPlayedCards"},
            {"aristocrat.patches.SilkCurtainStartTurnPatch", "curtainsInOpeningHand"},
            // ArlequinAndante (basicmod): the trap cycle the next turns draw from, and the "until
            // played" discount bookkeeping -- both are per-combat, both were live-shared.
            {"basicmod.util.TrapCycle", "offered"},
            {"basicmod.util.TrapCycle", "remaining"},
            {"basicmod.cards.UntilPlayedDiscount", "originals"},
            // A fixture in this jar holding the same shape as cards_Inside, so the path stays gated
            // on installs that do not enable CaiNongMod (gate S142), the way ModProbeCounter keeps
            // the mod-scalar sweep gated (gate S77). Nothing in production reads it.
            {"spirepilot.demo.probe.ModProbeCards", "HELD"},
            // 字修 (zixiu) 墨迹未干: a static-final identity set of the cards fused THIS turn. The
            // mod's scalar sweep cannot see it (final + a Set), so a simulated split would clear and
            // refill the LIVE set -- after one search the player's freshly fused word would be
            // splittable (or a live card would be marked fresh against the wrong object). Deep-copied
            // with the same cloner as the hand, so an element maps to the clone of that very card and
            // `isFresh` means the same thing in the sandbox. Gated by ZixiuFusion.isolated().
            {"zixiu.core.FusionTracker", "FRESH"},
            // 字修 (zixiu) 待插入队列: a static List<AbstractCard> that holds a fused word until the
            // mouse is released (ChooseWordAction.putIntoHand -> DeferredCardInsert.enqueue). It is a
            // plain static field, so nothing else mirrors it. Left shared, EVERY simulated fusion in a
            // search pushed a card into the LIVE queue, and the live PostUpdateSubscriber flushed them
            // into the player's real hand: measured 4 -> 112 cards after one solve, and the plan then
            // stopped on "the planned card is no longer in hand". Deep-copied with the hand cloner and
            // restored on uninstall, so the sandbox queues into its own list.
            {"zixiu.ui.DeferredCardInsert", "PENDING"},
            // Replay the Spire (变色异蛇/Snechameleon): ColorShiftPower.atEndOfTurn calls
            // Collections.shuffle(colorList) and offers 3 of the 9 color effects; the list order is
            // part of the choice sequence. Shared, a replay saw a different order from the branch it
            // was verifying and picked a different color (e.g. Yellow's Confusion random card costs
            // vs Slow), so the rest of the line no longer had the energy/cost the plan expected.
            {"com.megacrit.cardcrawl.mod.replay.powers.ColorShiftPower", "colorList"},
            // Replay the Spire: Onyx Gauntlets permanently raises the cost of cards drawn this turn;
            // the list is per-turn combat state and must branch with the fight.
            {"com.megacrit.cardcrawl.mod.replay.relics.OnyxGauntlets", "cardsIncreased"},
            // Downfall / Hexaghost: the six ghostflames (charged flags, attack counters, ...) are a
            // static list read by ghostflame cards and by GlobalOnCardUsePatch. Shared, a simulated
            // attack charges the LIVE flame and siblings see each other's progress (the probe showed
            // a stray BurnPower6 on the next character's monster).
            {"theHexaghost.GhostflameHelper", "hexaGhostFlames"},
            // Downfall / Awakened One: spellbook, conjure scratch list, and the "cards created this
            // turn/combat" lists are all consulted by card effects and were reported by StaticWatch.
            {"awakenedOne.ui.OrbitingSpells", "spellCards"},
            {"awakenedOne.ui.OrbitingSpells", "spellCardsInscribe"},
            {"awakenedOne.util.JediUtil", "cardsCreatedThisCombat"},
            {"awakenedOne.util.JediUtil", "cardsCreatedThisTurn"},
            {"awakenedOne.actions.ConjureAction", "conjuredCards"},
            // Downfall / Hermit: one boolean per card played this turn for Dead On / Called Shot
            // checks; cleared at turn start and mutated on card use.
            {"hermit.cards.AbstractHermitCard", "deadOnThisTurn"},
            // Downfall / Automaton: the card-mod cache maps a CardEffectsCardMod to the stored
            // original card. StaticWatch named it as a leaked write; branching over it keeps
            // compiled function cards reproducible.
            {"automaton.FunctionHelper", "cardModsInfo"},
            // 梵高 (fangao) 《画布折叠》: cards that get a cost discount next turn. A static-final
            // List<AbstractCard>; deep-copied with the hand cloner so a sandboxed next-turn discount
            // can neither leak into the live game nor be shared between sibling forks. The card
            // elements keep identity with the cloned hand because the same cloner does the pass.
            {"com.fangao.sts.state.VincentBuffs", "nextTurnDiscountCards"},
    };

    /**
     * Mod-owned static object REFERENCES (not containers) whose target is combat state and must be
     * cloned per world. A CardGroup or a plain combat object cannot be rewritten in place like
     * {@link #MOD_CONTAINERS}; swapping the field for a CLONE root keeps two forks independent and
     * leaves the live reference untouched.
     */
    private static final String[][] MOD_CLONES = {
            // Downfall / Automaton: cards queued for the next Function compile, and the preview card.
            {"automaton.FunctionHelper", "held"},
            {"automaton.FunctionHelper", "secretStorage"},
            // Downfall / Collector: the run collection and the per-battle shuffled copy cards draw from.
            {"collector.CollectorCollection", "collection"},
            {"collector.CollectorCollection", "combatCollection"},
            // Downfall / Hexaghost: which ghostflame is active. Its object is one of hexaGhostFlames;
            // the shared cloner preserves identity with the cloned list.
            {"theHexaghost.GhostflameHelper", "activeGhostFlame"},
            // Downfall / Slimebound: last spawned slime orb referenced by cards.
            {"slimebound.SlimeboundMod", "mostRecentSlime"},
            // VUPShionMod (紫音/ShionMod): combat panels keep per-fight counters/charges as objects
            // in a static manager, and the mod's combat actions mutate them directly. Left shared,
            // simulated charges/clicks leak into the live panel (the next real card then triggers
            // extra fin-funnel effects), so each world gets its own deep copy.
            {"VUPShionMod.patches.CharPanelPatches", "charPanelManager"},
            // VUPShionMod prayer state (Liyezhu/Sleynta): the active prayer list and turn timers are
            // static lists read on turn/end-of-turn; a simulated tick must not alter the live list.
            {"VUPShionMod.patches.AbstractPrayerPatches", "prayers"},
            {"VUPShionMod.patches.AbstractPrayerPatches", "turns"},
            // VUPShionMod stance cards selected for the next turn (EisluRen).
            {"VUPShionMod.stances.LightArmorStance", "cardsToPlay"},
            {"VUPShionMod.stances.RuinGuardianStance", "cardsToPlay"},
            // VUPShionMod stat bookkeeping written by card hooks. The scalars are mirrored by the
            // generic sweep; this list is a static object and must travel per world as well.
            {"VUPShionMod.patches.GameStatsPatch", "returnToHandList"},
            // VUPShionMod presentation effects queued by actions during a sandbox play.
            {"VUPShionMod.util.ShionModPanel", "effectsQueue"},
            // Downfall / Hermit: the action caches the player on a static; without ownership a
            // sandbox action leaves the live static pointing at the clone.
            {"hermit.actions.LoneWolfAction", "p"},
    };

    /**
     * Mod containers the mod REASSIGNS (not {@code final}), and that may be null between uses.
     *
     * <p>{@link #MOD_CONTAINERS} rewrites a static-final container IN PLACE, which needs a live
     * object to rewrite. For a field that starts null and is assigned a new set on every use
     * (zixiu 连书's {@code FusionTracker.lastWordParts}), that mechanism has nothing to rewrite:
     * the field stays null, and the sandbox's own assignment lands on the LIVE static. These are
     * swapped instead -- a copy per world, the live value restored on uninstall -- which also keeps
     * a null starting state honest.
     */
    private static final String[][] MOD_SWAPPED_CONTAINERS = {
            // zixiu 连书: the part set of the last word played this turn (null before the first one).
            // recordWord() READS it to decide chain+1 vs 0 and then REPLACES it. Left shared, a
            // sandbox word would set the live player's last-parts and the damage of live plays
            // (2 x chain) would be computed against the simulation's word.
            {"zixiu.core.FusionTracker", "lastWordParts"},
    };

    /**
     * Save files. {@code UnlockTracker.markCardAsSeen} puts a key into {@code seenPref.data} and
     * flushes it to disk; the same is true for relics, bosses and achievements. The sandbox redirects
     * the filepath and swaps in a copy of the data, then restores both on uninstall.
     */
    private static final Object[][] PREFS = {
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "seenPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "relicSeenPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "bossSeenPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "achievementPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "unlockPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "betaCardPref"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "unlockProgress"},
    };

    /** Unlock lists/maps the game rewrites while a run is simulated (never part of a real run). */
    private static final Object[][] UNLOCK_BOOKKEEPING = {
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "unlockReqs"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "lockedCards"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "lockedRelics"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "lockedCharacters"},
            {com.megacrit.cardcrawl.unlock.UnlockTracker.class, "lockedLoadouts"},
    };

    /** Color holders: keyed by field, written back in place so aliases stay aliased. */
    private static final Object[][] COLORS = {
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "fadeColor"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "sourceFadeColor"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "topGradientColor"},
            {com.megacrit.cardcrawl.dungeons.AbstractDungeon.class, "botGradientColor"},
    };

    private static Spec[] specs;
    private static String report = "";
    private static boolean loggedModContainers;
    private static boolean shuffleRandomReady;

    private Statics() {
    }

    /**
     * Makes sure {@code java.util.Collections.r} exists before a World is captured. The JDK creates
     * that Random lazily on the first shuffle; a null cell would let every fork construct its own
     * Random from the system clock, which is exactly the nondeterminism the CLONE spec removes.
     */
    public static void ensureShuffleRandom() {
        if (shuffleRandomReady) {
            return;
        }
        try {
            java.lang.reflect.Field f = java.util.Collections.class.getDeclaredField("r");
            f.setAccessible(true);
            if (f.get(null) == null) {
                java.util.Collections.shuffle(new ArrayList<Object>());
            }
            shuffleRandomReady = true;
        } catch (Throwable ignored) {
            // A JVM without the field just keeps Collections' own lazy Random.
        }
    }

    /**
     * B109 (stage 1): fields registered at run time, appended after the built-in table.
     *
     * <p>The built-in table is a compile-time list; a mod field can only be added while the game is
     * already running. Registration is only legal BEFORE a world is captured (a world owns a copy of
     * the spec array, so a later registration would silently be missing from it -- see
     * {@link World#install()}).
     */
    private static final List<Spec> dynamicSpecs = new ArrayList<Spec>();

    /** Bumped by every registration/reset; a world remembers the generation it was captured in. */
    private static int dynamicGeneration;

    /**
     * Adds one field to the mirror at run time (B109 stage 1).
     *
     * <p>Not the classifier: this only makes "the mirror owns this field now" possible. Whether a
     * field SHOULD be isolated is decided by experiment (stage 2), because a field descriptor cannot
     * tell combat state from a registry.
     *
     * @return true when this call added it, false when it was already mirrored or is not static
     */
    public static synchronized boolean registerDynamic(java.lang.reflect.Field f, Kind kind) {
        if (f == null || kind == null) {
            return false;
        }
        if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
            return false;
        }
        String key = f.getDeclaringClass().getName() + '#' + f.getName();
        Spec[] cur = specs();
        for (int i = 0; i < cur.length; i++) {
            if (key.equals(cur[i].owner.getName() + '#' + cur[i].name)) {
                return false;
            }
        }
        for (int i = 0; i < dynamicSpecs.size(); i++) {
            Spec s = dynamicSpecs.get(i);
            if (key.equals(s.owner.getName() + '#' + s.name)) {
                return false;
            }
        }
        try {
            f.setAccessible(true);
        } catch (Throwable t) {
            spirepilot.util.Log.warn("statics: cannot make " + key + " accessible: " + t);
            return false;
        }
        dynamicSpecs.add(new Spec(f.getDeclaringClass(), f.getName(), f, kind));
        specs = null;
        ++dynamicGeneration;
        spirepilot.util.Log.info("statics: registered " + key + " as " + kind
                + " at run time (" + dynamicSpecs.size() + " dynamic, generation "
                + dynamicGeneration + ")");
        return true;
    }

    /** B109 stage 2: removes a run-time registration again (used by the calibration A/B test). */
    public static synchronized boolean unregisterDynamic(java.lang.reflect.Field f) {
        if (f == null) {
            return false;
        }
        String key = f.getDeclaringClass().getName() + '#' + f.getName();
        for (int i = 0; i < dynamicSpecs.size(); i++) {
            Spec s = dynamicSpecs.get(i);
            if (key.equals(s.owner.getName() + '#' + s.name)) {
                dynamicSpecs.remove(i);
                specs = null;
                ++dynamicGeneration;
                return true;
            }
        }
        return false;
    }

    /** B192: the run-time registrations, in registration order (a copy; callers must not edit). */
    public static synchronized java.util.List<Spec> dynamicSpecs() {
        return new java.util.ArrayList<Spec>(dynamicSpecs);
    }

    /**
     * B192 round 5: true when the mirror owns this field as a dynamically registered CLONE root.
     * StaticWatch must not treat such a field as live-shared: the value it sees during a window is
     * the mirror's own clone, so "the sandbox wrote it" is the install, not a leak.
     */
    public static synchronized boolean isDynamicClone(Field f) {
        for (int i = 0; i < dynamicSpecs.size(); i++) {
            Spec s = dynamicSpecs.get(i);
            if (s.field.equals(f)) {
                return s.kind == Kind.CLONE;
            }
        }
        return false;
    }

    /** B109: how many run-time registrations are live. */
    public static synchronized int dynamicCount() {
        return dynamicSpecs.size();
    }

    /** B109: the registration generation a world must match to be installable. */
    public static synchronized int generation() {
        return dynamicGeneration;
    }

    /** Test hook (S161): drop every run-time registration so the suite returns to its baseline. */
    public static synchronized void resetDynamicForTest() {
        dynamicSpecs.clear();
        specs = null;
        ++dynamicGeneration;
    }

    /** Built once, on first use, because class literals initialise game classes. */
    public static synchronized Spec[] specs() {
        if (specs != null) {
            return specs;
        }
        List<Spec> out = new ArrayList<Spec>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        int staticColors = 0;

        for (Object[] row : ROOTS) {
            add(out, seen, (Class<?>) row[0], (String) row[1], Kind.CLONE);
        }
        for (Object[] row : CONTAINERS) {
            add(out, seen, (Class<?>) row[0], (String) row[1], Kind.CONTAINER);
        }
        for (Object[] row : COLORS) {
            add(out, seen, (Class<?>) row[0], (String) row[1], Kind.COLOR);
        }
        int prefCount = 0;
        for (Object[] row : PREFS) {
            if (add(out, seen, (Class<?>) row[0], (String) row[1], Kind.PREF)) {
                prefCount++;
            }
        }
        // Unlock bookkeeping: the lists and requirement map are rewritten by unlock() while a
        // simulation runs. They are sandbox-local and must never be carried back into the live run.
        for (Object[] row : UNLOCK_BOOKKEEPING) {
            add(out, seen, (Class<?>) row[0], (String) row[1], Kind.CONTAINER);
        }
        // Every mutable static Color in the game. These are VALUE HOLDERS, mutated in place all over
        // the engine (tints, glows, frame colours); a mirror that leaves them shared means a
        // simulated card can repaint the live UI. This is the "cards turn black" class of bug: the
        // static was never in the table, so nothing swapped it and nothing restored it.
        for (java.lang.reflect.Field f : RenderState.staticColorTargets()) {
            if (add(out, seen, f.getDeclaringClass(), f.getName(), Kind.COLOR)) {
                staticColors++;
            }
        }
        // The generated sweep: every mutable static scalar in the shipped game. Curation was tried
        // and failed (EnergyPanel.totalCount was missing from the hand-written list, and that is the
        // field AbstractCard.hasEnoughEnergy() gates card costs on). Generated is not optional.
        int generated = 0;
        for (Object[] row : GeneratedStaticTable.SCALARS) {
            Class<?> owner = (Class<?>) row[0];
            String name = (String) row[1];
            if (isAudioOrEnginePlumbing(owner, name)) {
                continue;
            }
            if (add(out, seen, owner, name, Kind.VALUE)) {
                generated++;
            }
        }
        // Shell statics: EVERY mutable static field of AbstractDungeon and CardCrawlGame.
        //
        // This is the fix for "F8 and suddenly the death screen appears". A sandbox player that dies
        // runs AbstractPlayer.damage, which assigns AbstractDungeon.deathScreen = new DeathScreen(...)
        // -- a LIVE static that was never in the mirror, so the object survived uninstall and the
        // game rendered a real death screen over a living player. Restoring the whole shell class
        // closes that whole category, not just this one field.
        int shell = 0;
        Class<?>[] shellClasses = {
                com.megacrit.cardcrawl.dungeons.AbstractDungeon.class,
                com.megacrit.cardcrawl.core.CardCrawlGame.class
        };
        for (Class<?> shellClass : shellClasses) {
            java.lang.reflect.Field[] fields = shellClass.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                java.lang.reflect.Field f = fields[i];
                int mods = f.getModifiers();
                if (!java.lang.reflect.Modifier.isStatic(mods)
                        || java.lang.reflect.Modifier.isFinal(mods)) {
                    continue;
                }
                if (isShellPlumbing(f.getType())) {
                    continue;
                }
                if (add(out, seen, shellClass, f.getName(), Kind.VALUE)) {
                    shell++;
                }
            }
        }

        // Mod-owned static-final containers we know hold combat state (see MOD_CONTAINERS). Resolved
        // reflectively and skipped when the mod is not loaded, so the table can name a mod that is
        // not installed.
        int modContainers = 0;
        StringBuilder mirroredContainers = new StringBuilder();
        java.util.Set<String> mirroredContainerKeys = new java.util.LinkedHashSet<String>();
        for (int i = 0; i < MOD_CONTAINERS.length; i++) {
            Class<?> owner = ModStatics.resolve(MOD_CONTAINERS[i][0]);
            if (owner != null
                    && add(out, seen, owner, MOD_CONTAINERS[i][1], Kind.MUTABLE_CONTAINER)) {
                modContainers++;
                mirroredContainerKeys.add(MOD_CONTAINERS[i][0] + '#' + MOD_CONTAINERS[i][1]);
                mirroredContainers.append(mirroredContainers.length() == 0 ? "" : ", ")
                        .append(MOD_CONTAINERS[i][0]).append('#').append(MOD_CONTAINERS[i][1]);
            }
        }
        // Reassignable / nullable mod containers: swapped per world instead of rewritten in place.
        for (int i = 0; i < MOD_SWAPPED_CONTAINERS.length; i++) {
            Class<?> owner = ModStatics.resolve(MOD_SWAPPED_CONTAINERS[i][0]);
            if (owner != null
                    && add(out, seen, owner, MOD_SWAPPED_CONTAINERS[i][1], Kind.CONTAINER)) {
                modContainers++;
                mirroredContainerKeys.add(MOD_SWAPPED_CONTAINERS[i][0] + '#'
                        + MOD_SWAPPED_CONTAINERS[i][1]);
                mirroredContainers.append(mirroredContainers.length() == 0 ? "" : ", ")
                        .append(MOD_SWAPPED_CONTAINERS[i][0]).append('#')
                        .append(MOD_SWAPPED_CONTAINERS[i][1]);
            }
        }
        for (int i = 0; i < MOD_CLONES.length; i++) {
            Class<?> owner = ModStatics.resolve(MOD_CLONES[i][0]);
            if (owner != null && add(out, seen, owner, MOD_CLONES[i][1], Kind.CLONE)) {
                modContainers++;
                mirroredContainerKeys.add(MOD_CLONES[i][0] + '#' + MOD_CLONES[i][1]);
                mirroredContainers.append(mirroredContainers.length() == 0 ? "" : ", ")
                        .append(MOD_CLONES[i][0]).append('#').append(MOD_CLONES[i][1]);
            }
        }
        // Says out loud which mod card memories are mirrored, once per process: without this line a
        // player has no way to tell "the mod keeps its picks in a static final list we handle" from
        // "that list is still shared with the sandbox".
        if (modContainers > 0 && !loggedModContainers) {
            loggedModContainers = true;
            spirepilot.util.Log.info("mirror: mod combat container(s) mirrored by content: "
                    + mirroredContainers);
        }
        // Mod-owned statics (m11229): every mod is accepted, so a mod's own globals have to be
        // sandboxed as well. Scalars only -- see ModStatics for the stated boundary.
        int modStatics = 0;
        for (Object[] row : ModStatics.rows()) {
            if (add(out, seen, (Class<?>) row[0], (String) row[1], Kind.VALUE)) {
                modStatics++;
            }
        }
        // Says out loud what the mod sweep found and what it cost: the number is the honest answer
        // to "does this really cover the mods I have loaded?".
        spirepilot.util.Log.info(ModStatics.report(mirroredContainerKeys));

        for (Spec sp : out) {
            if (sp.kind == Kind.CLONE && ("cardRewardScreen".equals(sp.name)
                    || "dynamicBanner".equals(sp.name) || "screenShake".equals(sp.name))) {
                // B26: a shake started inside the search is presentation, not combat state. Reading
                // it back would shake the player's window the moment the search ends.
                sp.discardOnReadBack = true;
            }
            if (sp.kind == Kind.CLONE && "metricData".equals(sp.name)) {
                // B134 (user m07482): the run's metric record is not combat state. AbstractRoom
                // .endBattle() appends one damage_taken record per fight -- including every fight a
                // search simulates -- so reading it back grew the record inside the search tree and
                // made every fork deep-copy it. The sandbox owns its copy (ROOTS) and starts empty
                // each window (World.install).
                sp.discardOnReadBack = true;
            }
            if (sp.kind == Kind.CONTAINER
                    && "com.megacrit.cardcrawl.unlock.UnlockTracker".equals(sp.owner.getName())) {
                sp.discardOnReadBack = true;
            }
            if (sp.kind == Kind.VALUE
                    && (("com.megacrit.cardcrawl.core.CardCrawlGame".equals(sp.owner.getName())
                            && "playtime".equals(sp.name))
                        || ("com.megacrit.cardcrawl.core.Settings".equals(sp.owner.getName())
                            && "totalPlayTime".equals(sp.name)))) {
                // B213 (upstream 1.0.13): play time is wall-clock bookkeeping, not world state -- a
                // fork must never carry a simulated minute back into the state cell it hands to the
                // next node. (Today AbstractDungeon.update is not part of the driver, so nothing
                // moves this; the discard keeps it true if a later step starts calling update.)
                sp.discardOnReadBack = true;
            }
            if (sp.kind == Kind.VALUE
                    && "com.megacrit.cardcrawl.dungeons.AbstractDungeon".equals(sp.owner.getName())
                    && ("screen".equals(sp.name) || "isScreenUp".equals(sp.name))) {
                // B81 (m22687): a simulated death opens DeathScreen inside the sandbox and the engine
                // writes AbstractDungeon.screen = DEATH. Reading that back put "a screen is open" into
                // the next install window -- for the whole rest of the search, on every node -- which
                // made InputMute skip the cursor 50k times per search and log each one.
                // Which screen is up is the live game's business, not combat state: never carry it back.
                sp.discardOnReadBack = true;
            }
        }
        // B109: run-time registrations come last and never displace a built-in spec.
        for (int i = 0; i < dynamicSpecs.size(); i++) {
            Spec sp = dynamicSpecs.get(i);
            String key = sp.owner.getName() + '#' + sp.name;
            if (seen.add(key)) {
                out.add(sp);
            }
        }
        specs = out.toArray(new Spec[out.size()]);
        scannedColors = staticColors;
        StringBuilder sb = new StringBuilder();
        sb.append("statics: ").append(specs.length).append(" specs (")
                .append(ROOTS.length).append(" roots, ")
                .append(CONTAINERS.length).append(" containers, ")
                .append(prefCount).append(" prefs, ")
                .append(COLORS.length).append(" named colors + ")
                .append(staticColorsCount()).append(" scanned colors, ")
                .append(generated).append(" generated scalars, ")
                .append(shell).append(" shell statics, ")
                .append(modStatics).append(" mod statics, ")
                .append(modContainers).append(" mod containers)");
        report = sb.toString();
        return specs;
    }

    /**
     * Volume/mute fields are excluded on purpose: the driver zeroes {@code Settings.SOUND_VOLUME}
     * for the duration of a simulated play, and a mirror install that restored the live value would
     * un-mute the simulation and play thousands of card sounds.
     */
    /** Threads, loggers, class objects and locks cannot be moved into a sandbox meaningfully. */
    private static boolean isShellPlumbing(Class<?> type) {
        String n = type.getName();
        return type == Class.class || type == Thread.class
                || java.util.logging.Logger.class.isAssignableFrom(type)
                || org.apache.logging.log4j.Logger.class.isAssignableFrom(type)
                || java.util.concurrent.locks.Lock.class.isAssignableFrom(type)
                || n.startsWith("java.lang.ref.");
    }

    private static boolean isAudioOrEnginePlumbing(Class<?> owner, String name) {
        String cn = owner.getName();
        if (cn.startsWith("com.badlogic.gdx.") || cn.startsWith("org.lwjgl.")) {
            return true;
        }
        return name.contains("VOLUME") || name.contains("MUTED") || name.contains("AUDIO")
                || name.contains("BGM") || name.contains("SFX");
    }

    /** Every static field this mirror installs, as owner#field keys (used by the sweep gate). */
    public static java.util.List<String> mirrorKeys() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        Spec[] all = specs();
        for (int i = 0; i < all.length; i++) {
            out.add(all[i].owner.getName() + "#" + all[i].name);
        }
        return out;
    }

    private static boolean add(List<Spec> out, java.util.Set<String> seen, Class<?> owner,
                               String name, Kind kind) {
        String key = owner.getName() + '#' + name;
        if (!seen.add(key)) {
            return false;
        }
        Field f = spirepilot.reflect.Reflect.find(owner, name);
        if (f == null) {
            return false;
        }
        if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
            return false;
        }
        out.add(new Spec(owner, name, f, kind));
        return true;
    }

    private static int scannedColors = -1;

    private static int staticColorsCount() {
        return scannedColors < 0 ? 0 : scannedColors;
    }

    public static String report() {
        specs();
        return report;
    }

    /** The roots, for the leak check to name what it is deliberately ignoring. */
    public static boolean isCaptured(Field f) {
        for (Spec s : specs()) {
            // Field.equals compares declaring class + name + type; getDeclaredField returns a fresh
            // object each call, so the identity check used here before reported false for every
            // caller that did not hold the exact Field instance from Statics.specs().
            if (s.field.equals(f)) {
                return true;
            }
        }
        return false;
    }
}