package spirepilot.mirror;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.powers.AbstractPower;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * S389: the Fengyun mod keeps its combat state in {@code Fengyun.combatState}, an object on the
 * PLAYER (the mod's 1.0.13 state refactor). World already clones the player graph, so the search
 * carries it correctly; what was missing is the digest: PlanCache/settle/full-auto re-solve did
 * not see the free-copy/once-per-turn/counter state, so a plan built under one state could be
 * reused under another.
 *
 * <p>The older 1.0.12 builds kept the same values in private statics; the mod has since moved
 * them, and this reader follows the player object. Absent mod/player -> empty, keeping vanilla
 * digests byte-identical.
 *
 * <p>FUTURE (Fengyun coordination 2026-12-14): if a later build supports simulating Fengyun cards
 * on a non-Fengyun character, the state may live in that player's hidden power
 * {@code fengyun:CombatState}, whose {@code state} field is the same {@code FengyunCombatState}.
 * Normal Fengyun play does not create that power, so this fallback changes no existing digest; it
 * is here so the solver's {@code fy=} reader keeps working when the mod takes that path.
 */
public final class FengyunStatics {

    private static final String HIDDEN_POWER = "fengyun:CombatState";
    private static Field combatState;
    private static Field hiddenState;
    private static Class<?> stateClass;
    private static Class<?> fengyunStateClass;
    private static Method harmonyMethod;
    private static final java.util.Set<String> STATE_POWERS = new java.util.HashSet<String>(
            java.util.Arrays.asList("CloudGuardPower", "WindEchoPower", "YunWuChangPower",
                    "XuYunJinPower", "MoYanPower", "FengWuXiangPower", "SwordMeteorPower"));
    private static final java.util.Set<String> STATE_POWER_FIELDS = new java.util.HashSet<String>(
            java.util.Arrays.asList("bonus", "nextBonus", "playedThisTurn", "critUsedThisTurn",
                    "returnedThisTurn", "triggeredThisTurn", "source"));

    private FengyunStatics() {
    }

    /** Kept for callers that used to register the old static fields; the state is on the player now. */
    public static void sync() {
        // No static registration: the player graph is cloned by World already.
    }

    /** True when the Fengyun mod is on the classpath (a vanilla game keeps its digest byte-identical). */
    private static boolean present() {
        try {
            Class.forName("com.fengyun.sts.characters.Fengyun");
            return true;
        } catch (Throwable absent) {
            return false;
        }
    }

    /** The player's Fengyun combat state, as a digest segment; empty only when the mod is absent. */
    public static String digest() {
        boolean mod = present();
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || !mod) {
                return mod ? "none" : "";
            }
            Object state = null;
            try {
                if (combatState == null || combatState.getDeclaringClass() != p.getClass()) {
                    try {
                        combatState = p.getClass().getField("combatState");
                    } catch (Throwable absent) {
                        try {
                            combatState = p.getClass().getDeclaredField("combatState");
                            combatState.setAccessible(true);
                        } catch (Throwable no) {
                            combatState = null;
                        }
                    }
                }
                if (combatState != null) {
                    state = combatState.get(p);
                }
            } catch (Throwable ignored) {
                combatState = null;
            }
            // FUTURE: a non-Fengyun simulation may carry the same Fengyun state in a hidden power.
            // Normal Fengyun play does not create it, so this branch is inert for every existing run.
            if (state == null) {
                try {
                    com.megacrit.cardcrawl.powers.AbstractPower power = p.getPower(HIDDEN_POWER);
                    if (power != null) {
                        if (hiddenState == null
                                || hiddenState.getDeclaringClass() != power.getClass()) {
                            hiddenState = power.getClass().getDeclaredField("state");
                            hiddenState.setAccessible(true);
                        }
                        state = hiddenState.get(power);
                    }
                } catch (Throwable ignored) {
                    state = null;
                }
            }
            if (state == null) {
                return "none";
            }
            if (stateClass != state.getClass()) {
                stateClass = state.getClass();
            }
            return "breakSky=" + value(state, "breakSkyDamageUsed")
                    + ",freeCopy=" + value(state, "freeCopyPlayedThisTurn")
                    + ",free=".concat(String.valueOf(freeCount(state)))
                    + ",lastTag=" + value(state, "lastTag")
                    + ",lastCard=" + value(state, "lastCardId")
                    + ",cards=" + value(state, "cardsPlayedThisTurn")
                    + ",attacks=" + value(state, "attacksPlayedThisTurn")
                    + ",feng=" + value(state, "fengPlayedThisTurn")
                    + ",yun=" + value(state, "yunPlayedThisTurn")
                    + ",wind=" + value(state, "windConsumedThisCombat")
                    + ",cloud=" + value(state, "cloudConsumedThisCombat")
                    + ",hpLoss=" + value(state, "hpLossCountThisCombat")
                    + ",exhausted=" + value(state, "exhaustedCardsThisCombat")
                    + ",pendingWind=" + value(state, "pendingWind")
                    + ",pendingCloud=" + value(state, "pendingCloud")
                    + ",hpLost=" + value(state, "hpLostThisTurn")
                    + ",zeroCost=" + value(state, "windCostsZero")
                    + ",harmony=" + harmony()
                    + ",echo=" + echoLevel(state)
                    + ",high=" + value(state, "highestHarmonyThisTurn")
                    + ",qrew=" + value(state, "qiTriggerRewardLevel")
                    + ",lastWind=" + value(state, "lastHarmonyWind")
                    + ",lastCloud=" + value(state, "lastHarmonyCloud")
                    + ",qiPending=" + value(state, "qiTriggerCheckQueued")
                    + ",pwstate=" + powerState(p);
        } catch (Throwable t) {
            return mod ? "unreadable" : "";
        }
    }

    private static String harmony() {
        try {
            if (fengyunStateClass == null) {
                fengyunStateClass = Class.forName("com.fengyun.sts.util.FengyunState");
                harmonyMethod = fengyunStateClass.getMethod("harmonyLevel");
            }
            Object v = harmonyMethod.invoke(null);
            return v instanceof Number ? String.valueOf(((Number) v).intValue()) : "-";
        } catch (Throwable t) {
            return "-";
        }
    }

    /**
     * Current lingering-echo level: the preserved highest harmony level only while the state says
     * the echo is active, otherwise 0. Kept separately from harmony= (the real qi threshold) so a
     * board whose real harmony dropped but whose echo still supplies resonance stays distinct.
     */
    private static int echoLevel(Object state) {
        try {
            Object echoOn = field(state, "harmonyEcho");
            if (!(echoOn instanceof Boolean) || !((Boolean) echoOn).booleanValue()) {
                return 0;
            }
            Object high = field(state, "highestHarmonyThisTurn");
            return high instanceof Number ? ((Number) high).intValue() : 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * The seven dual-element powers keep per-turn bookkeeping in private fields (nextBonus,
     * playedThisTurn, critUsedThisTurn, returnedThisTurn, triggeredThisTurn, bonus, source). The
     * Digest's pw= only carries PowerID+amount, so without this the plan cache/settle would treat
     * two different power states as the same board.
     */
    private static String powerState(AbstractPlayer p) {
        StringBuilder sb = new StringBuilder();
        try {
            for (AbstractPower pw : p.powers) {
                if (pw == null || !STATE_POWERS.contains(pw.getClass().getSimpleName())) {
                    continue;
                }
                sb.append(pw.getClass().getSimpleName()).append('[');
                for (Field f : pw.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || Modifier.isTransient(f.getModifiers())
                            || !STATE_POWER_FIELDS.contains(f.getName())) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object v = f.get(pw);
                    if (v instanceof AbstractCard) {
                        v = CardPrint.of((AbstractCard) v).replace('|', ';');
                    } else if (v instanceof java.util.Collection) {
                        v = ((java.util.Collection<?>) v).size();
                    }
                    sb.append(f.getName()).append('=').append(v).append(',');
                }
                sb.append("];");
            }
        } catch (Throwable t) {
            return "err";
        }
        return sb.toString();
    }

    private static Object field(Object state, String name) throws Exception {
        java.lang.reflect.Field f = stateClass.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(state);
    }

    private static String value(Object state, String name) {
        try {
            Object v = field(state, name);
            return v == null ? "-" : String.valueOf(v).replace('|', ';');
        } catch (Throwable t) {
            return "?";
        }
    }

    private static int freeCount(Object state) {
        try {
            Object v = field(state, "pendingFreeCopies");
            return v instanceof java.util.Collection ? ((java.util.Collection<?>) v).size() : -1;
        } catch (Throwable t) {
            return -1;
        }
    }
}
