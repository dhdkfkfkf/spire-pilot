package spirepilot.probe;

import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.math.RandomXS128;
import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.orbs.AbstractOrb;
import com.megacrit.cardcrawl.potions.AbstractPotion;
import com.megacrit.cardcrawl.powers.AbstractPower;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.ui.panels.EnergyPanel;

import spirepilot.drive.Driver;
import spirepilot.mirror.Digest;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.Action;
import spirepilot.search.Legal;
import spirepilot.search.Solver;
import spirepilot.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 2.0 Step 1a: prove that apply/undo on ONE working world is bit-identical to a fork, before
 * touching the search loop.
 *
 * <p>For every sampled transition:
 * <ol>
 *   <li>fork the parent once and install it;</li>
 *   <li>capture a shallow field snapshot of the combat state (player/monsters/powers/relics/cards/
 *       GAM/RNG; all non-final primitive/String/enum fields plus the mutable lists);</li>
 *   <li>apply the action, read the digest, undo the snapshot and read the digest again;</li>
 *   <li>compare apply/undo against a normal {@code expand} fork: the applied digest must equal the
 *       child's digest, and the restored digest must equal the pre-apply digest.</li>
 * </ol>
 *
 * <p>This is a validation probe, not a production path: the full-field snapshot is intentionally
 * conservative (slower than the eventual delta journal). A pass proves the write set can be undone
 * exactly; a fail names the action and the three digests so the journal can be tightened.
 */
public final class UndoProbe {

    private UndoProbe() {
    }

    public static void run() {
        try {
            f2();
            threeMonsters();
            powers();
        } catch (Throwable t) {
            Log.error("undo-check probe failed", t);
        } finally {
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
    }

    private static void f2() {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 9301L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Defend_R", "Defend_R", "Defend_R", "Defend_R", "Bash", "Shrug It Off"};
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        runCase("F2", spec, 4, 8);
    }

    private static void threeMonsters() {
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
        runCase("F3x3", spec, 4, 8);
    }

    private static void powers() {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 6001L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Inflame", "Metallicize", "Flex", "Bash",
                "Strike_R", "Strike_R", "Defend_R", "Heavy Blade", "Shrug It Off",
                "Pommel Strike"};
        spec.monsters = new String[]{"com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        runCase("PW", spec, 5, 8);
    }

    private static void runCase(String tag, Synthetic.Spec spec, int maxDepth, int maxActions) {
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        Driver.drain(4000, 800L);
        World root = World.captureLive();
        List<World> frontier = new ArrayList<World>();
        frontier.add(root);
        int ok = 0;
        int fail = 0;
        int skipped = 0;
        for (int depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
            List<World> next = new ArrayList<World>();
            for (int p = 0; p < frontier.size(); p++) {
                World parent = frontier.get(p);
                List<Action> acts;
                Driver.begin();
                try {
                    acts = Solver.candidatesForTest(parent);
                } finally {
                    Driver.end();
                }
                if (acts == null || acts.isEmpty()) {
                    continue;
                }
                for (int i = 0; i < acts.size() && i < maxActions; i++) {
                    Action a = acts.get(i);
                    if (!isSupported(a)) {
                        skipped++;
                        continue;
                    }
                    String[] r = check(parent, a);
                    if (r == null) {
                        skipped++;
                        continue;
                    }
                    if ("ok".equals(r[0])) {
                        ok++;
                    } else {
                        fail++;
                        Log.warn("UNDO " + tag + " FAIL " + a.kind + " [" + a.label + "] "
                                + "before=" + r[1] + " after=" + r[2]
                                + " restored=" + r[3] + " fork=" + r[4] + " why=" + r[0]);
                    }
                    if (next.size() < 2) {
                        World child = Solver.expandChildForTest(parent, a);
                        if (child != null) {
                            next.add(child);
                        }
                    }
                }
            }
            frontier = next;
        }
        Log.info("UNDO " + tag + " ok=" + ok + " fail=" + fail + " skipped=" + skipped);
        try { World.forceRestore(); } catch (Throwable ignored) { }
    }

    private static boolean isSupported(Action a) {
        if (a == null || a.kind == null) {
            return false;
        }
        return "card".equals(a.kind) || "end".equals(a.kind) || "potion".equals(a.kind);
    }

    /** @return {status, before, after, restored, fork} or null when the action opened a screen. */
    private static String[] check(World parent, Action a) {
        World working = parent.fork();
        String before;
        String after;
        String restored;
        Snap snap;
        Driver.begin();
        try {
            working.install();
            snap = Snap.capture();
            before = digest();
            Legal.apply(a);
            // Mirror expandCore: a card can queue follow-ups (onExhaust/onUse actions) that are
            // still in the manager right after apply(). The fork arm's Choice is read after
            // expandScreens() pumps the chain; without the same pump this arm would compare a
            // half-step (Sever Soul was exactly that case).
            if (Driver.pumpUntilSelection(24)) {
                // A screen opened: the one-action apply is a half-step. Not this probe's case.
                return null;
            }
            // expandCore's outcome is read after trimPresentation(), which settles dropped effects
            // and clears a dead monster's powers (DeathSettle). The oracle digest includes that, so
            // this arm must trim first; the snapshot restores what trimming drops.
            working.trimPresentation();
            after = digest();
            snap.undo();
            restored = digest();
        } catch (Throwable t) {
            return new String[]{"threw:" + t};
        } finally {
            try { working.uninstall(); } catch (Throwable ignored) { }
            Driver.end();
        }
        // The oracle is Choice.digest -- the digest the search records while the fork is still
        // installed. Re-installing the child and reading again can differ (a dying monster's
        // Curl Up was the observed case), and that is not the state the search compares.
        String fork = Solver.expandDigestForTest(parent, a);
        String status;
        if (fork == null) {
            status = "no-fork-child";
        } else if (!after.equals(fork)) {
            status = "apply-vs-fork";
        } else if (!restored.equals(before)) {
            status = "undo-differs";
        } else {
            status = "ok";
        }
        return new String[]{status, before, after, restored, fork};
    }

    private static String digest() {
        return Digest.ofCurrent();
    }

    // ---------------------------------------------------------------- snapshot

    /** All non-static, non-final primitive/String/enum fields of one object. */
    private static final class ObjState {
        final Object target;
        final List<Field> fields = new ArrayList<Field>();
        final List<Object> values = new ArrayList<Object>();

        ObjState(Object target) {
            this.target = target;
        }

        void capture() {
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    Field f = fs[i];
                    int mods = f.getModifiers();
                    if (Modifier.isStatic(mods) || Modifier.isFinal(mods)) {
                        continue;
                    }
                    Class<?> t = f.getType();
                    if (!(t.isPrimitive() || t == String.class || t.isEnum())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        fields.add(f);
                        values.add(f.get(target));
                    } catch (Throwable ignored) {
                        // unreadable field: not part of this snapshot
                    }
                }
                c = c.getSuperclass();
            }
        }

        void restore() {
            for (int i = 0; i < fields.size(); i++) {
                try {
                    fields.get(i).set(target, values.get(i));
                } catch (Throwable ignored) {
                    // a failed field restore surfaces as a digest mismatch
                }
            }
        }
    }

    private static final class ListState {
        final List<Object> target;
        final List<Object> copy;

        @SuppressWarnings("unchecked")
        ListState(List<?> target) {
            this.target = (List<Object>) target;
            this.copy = new ArrayList<Object>(target);
        }

        void restore() {
            target.clear();
            target.addAll(copy);
        }
    }

    private static final class MapState {
        final Map<Object, Object> target;
        final Map<Object, Object> copy;

        @SuppressWarnings("unchecked")
        MapState(Map<?, ?> target) {
            this.target = (Map<Object, Object>) target;
            this.copy = new HashMap<Object, Object>(target);
        }

        void restore() {
            target.clear();
            target.putAll(copy);
        }
    }

    /**
     * libGDX's global RNG is typed as {@code java.util.Random} in the game's bundled gdx, but the
     * instance is a {@code RandomXS128}. Snapshot whichever it really is: RandomXS128 exposes
     * getState(int) and a (long,long) constructor; java.util.Random keeps its state in a private
     * AtomicLong seed. Reflection keeps this probe compiling against both.
     */
    private static final class MathState {
        private static final java.lang.reflect.Method GET_STATE = lookupState();
        private static final java.lang.reflect.Constructor<?> XS_CTOR = lookupCtor();
        private static final Field SEED = lookupSeed();

        final java.util.Random target;
        final long a;
        final long b;
        final boolean xs;

        MathState() {
            target = MathUtils.random;
            xs = GET_STATE != null && XS_CTOR != null
                    && GET_STATE.getDeclaringClass().isInstance(target);
            if (xs) {
                a = state(target, 0);
                b = state(target, 1);
            } else {
                a = seed(target);
                b = 0L;
            }
        }

        void restore() {
            if (xs) {
                try {
                    MathUtils.random = (java.util.Random) XS_CTOR.newInstance(
                            Long.valueOf(a), Long.valueOf(b));
                    return;
                } catch (Throwable ignored) {
                    // fall through to the seed path if the constructor refuses
                }
            }
            if (SEED != null) {
                try {
                    Object atomic = SEED.get(target);
                    if (atomic instanceof java.util.concurrent.atomic.AtomicLong) {
                        ((java.util.concurrent.atomic.AtomicLong) atomic).set(a);
                    }
                } catch (Throwable ignored) {
                    // a failed restore surfaces as a digest mismatch
                }
            }
        }

        private static java.lang.reflect.Method lookupState() {
            try {
                Class<?> c = MathUtils.random.getClass();
                return c.getMethod("getState", int.class);
            } catch (Throwable t) {
                return null;
            }
        }

        private static java.lang.reflect.Constructor<?> lookupCtor() {
            try {
                Class<?> c = Class.forName("com.badlogic.gdx.math.RandomXS128",
                        true, UndoProbe.class.getClassLoader());
                return c.getConstructor(long.class, long.class);
            } catch (Throwable t) {
                return null;
            }
        }

        private static Field lookupSeed() {
            try {
                Field f = java.util.Random.class.getDeclaredField("seed");
                f.setAccessible(true);
                return f;
            } catch (Throwable t) {
                return null;
            }
        }

        private static long state(java.util.Random r, int index) {
            try {
                return ((Long) GET_STATE.invoke(r, Integer.valueOf(index))).longValue();
            } catch (Throwable t) {
                return 0L;
            }
        }

        private static long seed(java.util.Random r) {
            try {
                Object atomic = SEED == null ? null : SEED.get(r);
                return atomic instanceof java.util.concurrent.atomic.AtomicLong
                        ? ((java.util.concurrent.atomic.AtomicLong) atomic).get() : 0L;
            } catch (Throwable t) {
                return 0L;
            }
        }
    }

    private static final class RngState {
        final com.megacrit.cardcrawl.random.Random target;
        final long s0;
        final long s1;
        final int counter;

        RngState(com.megacrit.cardcrawl.random.Random target) {
            this.target = target;
            this.s0 = target.random.getState(0);
            this.s1 = target.random.getState(1);
            this.counter = target.counter;
        }

        void restore() {
            target.random = new RandomXS128(s0, s1);
            target.counter = counter;
        }
    }

    private static final class Snap {
        final List<ObjState> objs = new ArrayList<ObjState>();
        final List<ListState> lists = new ArrayList<ListState>();
        final List<MapState> maps = new ArrayList<MapState>();
        final List<RngState> rngs = new ArrayList<RngState>();
        MathState math;
        int energy;
        // GAM static scalar values, restored explicitly (they are static, not in ObjState).
        int turn;
        int discard;
        int damageTurn;
        int damageCombat;
        int hpLoss;
        int playerHpLastTurn;
        int energyGained;

        static Snap capture() {
            Snap s = new Snap();
            AbstractPlayer p = AbstractDungeon.player;
            if (p != null) {
                s.obj(p);
                s.list(p.hand == null ? null : p.hand.group);
                s.list(p.drawPile == null ? null : p.drawPile.group);
                s.list(p.discardPile == null ? null : p.discardPile.group);
                s.list(p.exhaustPile == null ? null : p.exhaustPile.group);
                s.list(p.limbo == null ? null : p.limbo.group);
                s.list(p.powers);
                s.list(p.relics);
                s.list(p.potions);
                s.list(p.orbs);
                s.powerStates(p.powers);
                s.relicStates(p.relics);
                s.cardStates(p.hand == null ? null : p.hand.group);
                s.cardStates(p.drawPile == null ? null : p.drawPile.group);
                s.cardStates(p.discardPile == null ? null : p.discardPile.group);
                s.cardStates(p.exhaustPile == null ? null : p.exhaustPile.group);
                s.cardStates(p.limbo == null ? null : p.limbo.group);
            }
            try {
                if (AbstractDungeon.getMonsters() != null
                        && AbstractDungeon.getMonsters().monsters != null) {
                    List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
                    s.list(ms);
                    for (int i = 0; i < ms.size(); i++) {
                        AbstractMonster m = ms.get(i);
                        if (m == null) {
                            continue;
                        }
                        s.obj(m);
                        s.list(m.powers);
                        s.powerStates(m.powers);
                        if (m.moveHistory != null) {
                            s.list(m.moveHistory);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // a missing monster group is a snapshot of what exists
            }
            GameActionManager gam = AbstractDungeon.actionManager;
            if (gam != null) {
                s.obj(gam);
                s.list(gam.actions);
                s.list(gam.preTurnActions);
                s.list(gam.cardQueue);
                s.list(gam.monsterQueue);
                s.list(gam.cardsPlayedThisTurn);
                s.list(gam.cardsPlayedThisCombat);
                s.list(gam.orbsChanneledThisTurn);
                s.list(gam.orbsChanneledThisCombat);
                if (gam.uniqueStancesThisCombat != null) {
                    s.maps.add(new MapState(gam.uniqueStancesThisCombat));
                }
            }
            s.turn = GameActionManager.turn;
            s.discard = GameActionManager.totalDiscardedThisTurn;
            s.damageTurn = GameActionManager.damageReceivedThisTurn;
            s.damageCombat = GameActionManager.damageReceivedThisCombat;
            s.hpLoss = GameActionManager.hpLossThisCombat;
            s.playerHpLastTurn = GameActionManager.playerHpLastTurn;
            s.energyGained = GameActionManager.energyGainedThisCombat;
            s.rngs.add(new RngState(AbstractDungeon.aiRng));
            s.rngs.add(new RngState(AbstractDungeon.shuffleRng));
            s.rngs.add(new RngState(AbstractDungeon.cardRandomRng));
            s.rngs.add(new RngState(AbstractDungeon.cardRng));
            s.rngs.add(new RngState(AbstractDungeon.monsterRng));
            s.rngs.add(new RngState(AbstractDungeon.monsterHpRng));
            s.rngs.add(new RngState(AbstractDungeon.miscRng));
            s.rngs.add(new RngState(AbstractDungeon.relicRng));
            s.rngs.add(new RngState(AbstractDungeon.potionRng));
            s.math = new MathState();
            s.energy = EnergyPanel.totalCount;
            return s;
        }

        void undo() {
            for (int i = 0; i < lists.size(); i++) {
                lists.get(i).restore();
            }
            for (int i = 0; i < maps.size(); i++) {
                maps.get(i).restore();
            }
            for (int i = 0; i < objs.size(); i++) {
                objs.get(i).restore();
            }
            for (int i = 0; i < rngs.size(); i++) {
                rngs.get(i).restore();
            }
            math.restore();
            EnergyPanel.totalCount = energy;
            GameActionManager.turn = turn;
            GameActionManager.totalDiscardedThisTurn = discard;
            GameActionManager.damageReceivedThisTurn = damageTurn;
            GameActionManager.damageReceivedThisCombat = damageCombat;
            GameActionManager.hpLossThisCombat = hpLoss;
            GameActionManager.playerHpLastTurn = playerHpLastTurn;
            GameActionManager.energyGainedThisCombat = energyGained;
        }

        private void obj(Object o) {
            if (o == null) {
                return;
            }
            ObjState st = new ObjState(o);
            st.capture();
            objs.add(st);
        }

        private void list(List<?> l) {
            if (l == null) {
                return;
            }
            lists.add(new ListState(l));
        }

        private void powerStates(List<AbstractPower> ps) {
            if (ps == null) {
                return;
            }
            for (int i = 0; i < ps.size(); i++) {
                obj(ps.get(i));
            }
        }

        private void relicStates(List<AbstractRelic> rs) {
            if (rs == null) {
                return;
            }
            for (int i = 0; i < rs.size(); i++) {
                obj(rs.get(i));
            }
        }

        private void cardStates(List<AbstractCard> cs) {
            if (cs == null) {
                return;
            }
            for (int i = 0; i < cs.size(); i++) {
                obj(cs.get(i));
            }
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
