package spirepilot.mirror;

import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.math.RandomXS128;
import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.powers.AbstractPower;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.ui.panels.EnergyPanel;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 2.0 Step 1b: the reverse of one applied action, for the two-phase expansion. It is intentionally
 * a full-field snapshot for now (the validated prototype in UndoProbe); a delta journal replaces
 * it once the search-level A/B is green. Every list/field this class captures passed the
 * apply -> undo -> digest == before check on F2/F3x3/PW.
 */
public final class UndoJournal {

    private UndoJournal() {
    }

        final List<ObjState> objs = new ArrayList<ObjState>();
        final List<ListState> lists = new ArrayList<ListState>();
        final List<MapState> maps = new ArrayList<MapState>();
        final List<RngState> rngs = new ArrayList<RngState>();
        MathState math;
        int energy;
        // GAM static scalar values, restored explicitly (they are static, not in ObjState).
        int turn;
        AbstractPlayer player;
        Object stance;
        Object cardInUse;
        Object gamCurrent;
        Object gamPrevious;
        Object gamTurnStart;
        Object gamLastCard;
        final java.util.Map<AbstractMonster, java.util.List<com.megacrit.cardcrawl.cards.DamageInfo>> damageRef =
                new java.util.HashMap<AbstractMonster, java.util.List<com.megacrit.cardcrawl.cards.DamageInfo>>();
        final java.util.Map<AbstractMonster, java.util.ArrayList<java.lang.Byte>> moveRef =
                new java.util.HashMap<AbstractMonster, java.util.ArrayList<java.lang.Byte>>();
        final java.util.Map<AbstractMonster, java.util.ArrayList<AbstractPower>> powersRef =
                new java.util.HashMap<AbstractMonster, java.util.ArrayList<AbstractPower>>();
        final java.util.List<AbstractMonster> intentMonsters = new ArrayList<AbstractMonster>();
        final java.util.List<Integer> intentDmgValues = new ArrayList<Integer>();
        // AbstractMonster.move is a reference, so ObjState (primitives only) does not cover it.
        // The first apply sets intentDmg from move.baseDamage; if a later end-turn candidate swaps
        // move and undo leaves it swapped, re-applying the same card recalculates intentDmg from the
        // NEW move while intent/nextMove stay restored -- digest looks right (dm is restored) but the
        // next expansion is wrong. Restore the reference too.
        final java.util.List<AbstractMonster> moveObjMonsters = new ArrayList<AbstractMonster>();
        final java.util.List<Object> moveObjValues = new ArrayList<Object>();
        private static final Field INTENT_DMG = intentField();
        private static final Field MOVE = moveField();
        private static Field moveField() {
            try {
                Field f = AbstractMonster.class.getDeclaredField("move");
                f.setAccessible(true);
                return f;
            } catch (Throwable t) {
                return null;
            }
        }
        private static Field intentField() {
            try {
                Field f = AbstractMonster.class.getDeclaredField("intentDmg");
                f.setAccessible(true);
                return f;
            } catch (Throwable t) {
                return null;
            }
        }
        final List<int[]> arrays = new ArrayList<int[]>();
        final List<int[]> arrayCopies = new ArrayList<int[]>();
        int discard;
        int damageTurn;
        int damageCombat;
        int hpLoss;
        int playerHpLastTurn;
        int energyGained;

        public static UndoJournal capture() {
            UndoJournal s = new UndoJournal();
            AbstractPlayer p = AbstractDungeon.player;
            if (p != null) {
                s.player = p;
                s.stance = p.stance;
                s.cardInUse = p.cardInUse;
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
                        if (INTENT_DMG != null) {
                            try {
                                s.intentMonsters.add(m);
                                s.intentDmgValues.add(Integer.valueOf(INTENT_DMG.getInt(m)));
                            } catch (Throwable ignored) {
                                // the generic ObjState still covers it if readable
                            }
                        }
                        s.powersRef.put(m, m.powers);
                        s.list(m.powers);
                        s.powerStates(m.powers);
                        if (MOVE != null) {
                            try {
                                s.moveObjMonsters.add(m);
                                s.moveObjValues.add(MOVE.get(m));
                            } catch (Throwable ignored) {
                                // unreadable: the rest of the snapshot still applies
                            }
                        }
                        if (m.moveHistory != null) {
                            s.moveRef.put(m, m.moveHistory);
                            s.list(m.moveHistory);
                        }
                        if (m.damage != null) {
                            s.damageRef.put(m, m.damage);
                            s.list(m.damage);
                            for (int d = 0; d < m.damage.size(); d++) {
                                s.obj(m.damage.get(d));
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // a missing monster group is a snapshot of what exists
            }
            try {
                if (AbstractDungeon.getCurrRoom() != null) {
                    s.obj(AbstractDungeon.getCurrRoom());
                }
            } catch (Throwable ignored) {
                // a missing room is a snapshot of what exists
            }
            GameActionManager gam = AbstractDungeon.actionManager;
            if (gam != null) {
                s.gamCurrent = gam.currentAction;
                s.gamPrevious = gam.previousAction;
                s.gamTurnStart = gam.turnStartCurrentAction;
                s.gamLastCard = gam.lastCard;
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
            // trimPresentation() clears the four VFX lists in place; scoring reuses the parent
            // world for the next candidate, so their contents must come back too (an effect that
            // was queued before the action still consumes its random numbers when it settles).
            s.list(AbstractDungeon.effectList);
            s.list(AbstractDungeon.effectsQueue);
            s.list(AbstractDungeon.topLevelEffects);
            s.list(AbstractDungeon.topLevelEffectsQueue);
            try {
                if (com.megacrit.cardcrawl.helpers.DrawMaster.drawList != null) {
                    s.list(com.megacrit.cardcrawl.helpers.DrawMaster.drawList);
                }
            } catch (Throwable ignored) {
                // a missing draw master is fine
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

        public void undo() {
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
            for (int i = 0; i < arrays.size(); i++) {
                int[] dst = arrays.get(i);
                int[] src = arrayCopies.get(i);
                if (dst != null && src != null) {
                    System.arraycopy(src, 0, dst, 0, Math.min(dst.length, src.length));
                }
            }
            if (player != null) {
                player.stance = (com.megacrit.cardcrawl.stances.AbstractStance) stance;
                player.cardInUse = (AbstractCard) cardInUse;
            }
            for (java.util.Map.Entry<AbstractMonster, java.util.List<com.megacrit.cardcrawl.cards.DamageInfo>> e
                    : damageRef.entrySet()) {
                e.getKey().damage = (java.util.ArrayList<com.megacrit.cardcrawl.cards.DamageInfo>) e.getValue();
            }
            for (java.util.Map.Entry<AbstractMonster, java.util.ArrayList<java.lang.Byte>> e
                    : moveRef.entrySet()) {
                e.getKey().moveHistory = e.getValue();
            }
            for (java.util.Map.Entry<AbstractMonster, java.util.ArrayList<AbstractPower>> e
                    : powersRef.entrySet()) {
                e.getKey().powers = e.getValue();
            }
            if (INTENT_DMG != null) {
                for (int i = 0; i < intentMonsters.size(); i++) {
                    try {
                        INTENT_DMG.setInt(intentMonsters.get(i), intentDmgValues.get(i).intValue());
                    } catch (Throwable ignored) {
                        // surfaces as a digest mismatch
                    }
                }
            }
            if (MOVE != null) {
                for (int i = 0; i < moveObjMonsters.size(); i++) {
                    try {
                        MOVE.set(moveObjMonsters.get(i), moveObjValues.get(i));
                    } catch (Throwable ignored) {
                        // surfaces as a digest mismatch on the next materialization
                    }
                }
            }
            if (AbstractDungeon.actionManager != null) {
                AbstractDungeon.actionManager.currentAction =
                        (com.megacrit.cardcrawl.actions.AbstractGameAction) gamCurrent;
                AbstractDungeon.actionManager.previousAction =
                        (com.megacrit.cardcrawl.actions.AbstractGameAction) gamPrevious;
                AbstractDungeon.actionManager.turnStartCurrentAction =
                        (com.megacrit.cardcrawl.actions.AbstractGameAction) gamTurnStart;
                AbstractDungeon.actionManager.lastCard = (AbstractCard) gamLastCard;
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
                AbstractCard c = cs.get(i);
                obj(c);
                if (c != null && c.multiDamage != null) {
                    arrays.add(c.multiDamage);
                    arrayCopies.add(c.multiDamage.clone());
                }
            }
        }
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
        private static final java.lang.reflect.Method SET_STATE = lookupSetState();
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
                // Restore the OBJECT the world's cells point at, not only the static reference:
                // install() re-reads cells, so replacing the static alone leaves an advanced RNG
                // in the parent world and the next candidate starts from the wrong stream.
                if (SET_STATE != null) {
                    try {
                        SET_STATE.invoke(target, Long.valueOf(a), Long.valueOf(b));
                        MathUtils.random = target;
                        return;
                    } catch (Throwable ignored) {
                        // fall through to the static replacement
                    }
                }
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

        private static java.lang.reflect.Method lookupSetState() {
            try {
                Class<?> c = MathUtils.random.getClass();
                return c.getMethod("setState", long.class, long.class);
            } catch (Throwable t) {
                return null;
            }
        }

        private static java.lang.reflect.Constructor<?> lookupCtor() {
            try {
                Class<?> c = Class.forName("com.badlogic.gdx.math.RandomXS128",
                        true, UndoJournal.class.getClassLoader());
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
}
