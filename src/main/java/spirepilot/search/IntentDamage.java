package spirepilot.search;

import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import spirepilot.reflect.Reflect;

import java.lang.reflect.Field;

/**
 * How much damage the standing monsters' intents will deal this turn, read from the board the
 * caller is standing on.
 *
 * <p>One implementation for two readers:
 *
 * <ul>
 *   <li>{@code Gameplay.intentDamage()} -- the live board, for the end-turn risk report;</li>
 *   <li>{@link Solver} -- a sandbox fork that has not ended the current turn yet, so a terminal
 *       score can charge the hit it is about to take instead of pretending the turn is free.</li>
 * </ul>
 *
 * <p>Multi-attacks count their hits: {@code getIntentDmg()} returns the per-hit number and
 * {@code intentMultiAmt} the hit count. The 15-hit cap is the same sanity bound the digest uses
 * (a mod that leaves a nonsense value there must not multiply the estimate).
 */
public final class IntentDamage {

    /** Above this many hits the number is treated as garbage, not an intent. */
    private static final int MAX_HITS = 15;

    private IntentDamage() {
    }

    public static int now() {
        int total = 0;
        try {
            if (AbstractDungeon.getMonsters() == null
                    || AbstractDungeon.getMonsters().monsters == null) {
                return 0;
            }
            java.util.List<AbstractMonster> monsters =
                    AbstractDungeon.getMonsters().monsters;
            for (int i = 0; i < monsters.size(); i++) {
                AbstractMonster monster = monsters.get(i);
                if (monster == null || monster.isDying || monster.isDeadOrEscaped()
                        || monster.currentHealth <= 0) {
                    continue;
                }
                // A non-attack intent (GremlinLeader's UNKNOWN/RALLY, buff/defend moves, ...)
                // often leaves the previous turn's intentDmg/intentMultiAmt fields behind. 2.0.24
                // report: GremlinLeader in=UNKNOWN dm=15 mv=3 was counted as 45 incoming, so the
                // sandbox's correct zero-damage end turn was labelled UNKNOWN and autopilot
                // re-solved every turn. Only real attack intents deal damage.
                if (!isAttackIntent(monster.intent)) {
                    continue;
                }
                int damage = monster.getIntentDmg();
                if (damage <= 0) {
                    continue;
                }
                total += damage * hits(monster);
            }
        } catch (Throwable ignored) {
            // a missing monster list means no incoming damage
        }
        return total;
    }

    private static boolean isAttackIntent(AbstractMonster.Intent intent) {
        return intent == AbstractMonster.Intent.ATTACK
                || intent == AbstractMonster.Intent.ATTACK_BUFF
                || intent == AbstractMonster.Intent.ATTACK_DEBUFF
                || intent == AbstractMonster.Intent.ATTACK_DEFEND;
    }

    private static int hits(AbstractMonster monster) {
        try {
            Field field = Reflect.find(AbstractMonster.class, "intentMultiAmt");
            Object raw = field == null ? null : Reflect.get(field, monster);
            int hits = raw instanceof Integer ? ((Integer) raw).intValue() : 0;
            return hits > 0 && hits <= MAX_HITS ? hits : 1;
        } catch (Throwable t) {
            return 1;
        }
    }
}
