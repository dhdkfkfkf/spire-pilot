/*
 * Decompiled with CFR 0.152.
 */
package spirepilot.search;

import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.monsters.MonsterGroup;
import com.megacrit.cardcrawl.rooms.AbstractRoom;
import com.megacrit.cardcrawl.rooms.MonsterRoomBoss;
import java.util.ArrayList;
import java.util.List;
import spirepilot.util.Log;

/**
 * B219 (user m00005): the A20 act-3 DOUBLE BOSS is two fights, and the solver has to treat it as two.
 *
 * <p>What the game does: A20 puts two act bosses on the act-3 map node. {@code AbstractDungeon} keeps
 * them in {@code bossList}; {@code MonsterRoomBoss.onPlayerEntry} takes the first one off that list,
 * and when it dies the SAME room loads the next, so the room, the node and the {@code AbstractDungeon}
 * object all stay the same and {@code Driver.combatOver()} goes from true straight back to false.
 * Nothing in "the fight is over" changes, which is why the search used to keep simulating the second
 * boss as a continuation of the first fight and why the plan could run past a kill that had already
 * happened on the live board.
 *
 * <p>What this class answers: "is the first of those two bosses already down?" It never guesses from
 * the clock or from the plan -- it compares the state of the boss room with a snapshot taken when the
 * fight (or the search) started:
 *
 * <ol>
 *   <li>{@code AbstractDungeon.bossCount} went up. The engine increments it in
 *       {@code onBossVictoryLogic} and restores it from {@code SaveFile.spirit_count} on load, so it
 *       counts the bosses of THIS run. It is one of the mirrored statics, so the sandbox sees the
 *       simulated value, not the live one.</li>
 *   <li>the monster group is not the group the fight started with (its ids/classes differ), or</li>
 *   <li>every monster of that first group is now dying or gone.</li>
 * </ol>
 *
 * <p>Only an A20 act-3 boss room can answer yes: {@link #enabled()} is {@code Limits.bossSplit()} and
 * {@link #inSplitRoom()} demands {@code ascensionLevel >= 20 && actNum == 3 && MonsterRoomBoss}. Every
 * other fight -- including the second of the two bosses, whose own search re-snapshots -- keeps the
 * old "simulate to the end of the battle" behaviour.
 *
 * <p>Identity is deliberately NOT part of the group key: the search runs on CLONES of the monsters, so
 * the same group has different object identities inside the sandbox. Only {@code id} and the monster
 * class are compared, which is what "the same monsters" means for this question.
 */
public final class BossSplit {

    /** "" = nothing to compare (not a double-boss room, or no snapshot yet). */
    private static String groupKey = "";
    /** {@code AbstractDungeon.bossCount} when the snapshot was taken; -1 = none. */
    private static int bossCountAtStart = -1;
    /** True when the snapshot describes a real double-boss fight. */
    private static boolean armed;
    /** One line per split, not one per frame. */
    private static long lastLogAtMs;

    private BossSplit() {
    }

    /** B219: the settings.txt switch (default on; off = simulate straight through both bosses). */
    public static boolean enabled() {
        try {
            return Limits.bossSplit();
        } catch (Throwable t) {
            return true;
        }
    }

    /** Forgets the snapshot: a new fight, a new dungeon, or a load. */
    public static synchronized void reset() {
        groupKey = "";
        bossCountAtStart = -1;
        armed = false;
    }

    /**
     * B219: the snapshot for a fight that has just been recognised on the live board.
     *
     * <p>Called from the moment the panel flips into combat. Always replaces the old snapshot,
     * because a new fight means the old comparison is meaningless.
     */
    public static synchronized void noteFightStart() {
        capture(true);
    }

    /**
     * B219: the snapshot for a search that is starting.
     *
     * <p>This one only re-snapshots when the monster group actually changed. A search started while
     * the first boss is still up keeps the fight's snapshot (so it can detect the kill), while the
     * 计算 pressed after the first boss fell re-snapshots to the SECOND boss and solves it as its own
     * fight. Without that, the first kill would also make every later search terminal.
     */
    public static synchronized void noteSearchStart() {
        if (!enabled() || !inSplitRoom()) {
            return;
        }
        String now;
        try {
            now = currentGroupKey();
        } catch (Throwable t) {
            return;
        }
        if (armed && !now.isEmpty() && now.equals(groupKey)) {
            return;
        }
        capture(true);
    }

    private static void capture(boolean force) {
        if (!enabled() || !inSplitRoom()) {
            reset();
            return;
        }
        String key;
        int count;
        try {
            key = currentGroupKey();
            count = AbstractDungeon.bossCount;
        } catch (Throwable t) {
            reset();
            return;
        }
        if (key.isEmpty()) {
            // The room is a boss room but no group is loaded (between the two bosses). Keep whatever
            // snapshot we have: the second group's arrival is exactly the case noteSearchStart handles.
            return;
        }
        if (!force && armed && key.equals(groupKey)) {
            return;
        }
        groupKey = key;
        bossCountAtStart = count;
        armed = true;
        Log.info("B219 bossSplit: this fight is an A20 act-3 double boss (ascension="
                + AbstractDungeon.ascensionLevel + " act=" + AbstractDungeon.actNum
                + " bossCount=" + count + " group=[" + key + "]); the line will stop at the first kill");
    }

    /**
     * B219: is the first of the two act-3 bosses already down?
     *
     * <p>Cheap enough to be asked on every node: two static reads and one walk over the current
     * monster group, and it returns false immediately when this is not an A20 act-3 boss room.
     */
    public static synchronized boolean reached() {
        if (!armed || !enabled() || !inSplitRoom()) {
            return false;
        }
        try {
            int count = AbstractDungeon.bossCount;
            if (count > bossCountAtStart) {
                logOnce("bossCount went " + bossCountAtStart + " -> " + count);
                return true;
            }
            String key = currentGroupKey();
            if (!key.isEmpty() && !key.equals(groupKey)) {
                logOnce("the monster group changed (was [" + groupKey + "], now [" + key + "])");
                return true;
            }
            if (firstGroupDying()) {
                logOnce("every monster of the starting group is dying");
                return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Diagnostics for the panel/log: what the snapshot says, or "" when not armed. */
    public static synchronized String describe() {
        if (!armed) {
            return "";
        }
        return "bossSplit bossCount=" + bossCountAtStart + " group=[" + groupKey + "]";
    }

    private static boolean inSplitRoom() {
        try {
            if (AbstractDungeon.ascensionLevel < 20 || AbstractDungeon.actNum != 3) {
                return false;
            }
            AbstractRoom room = AbstractDungeon.getCurrRoom();
            return room instanceof MonsterRoomBoss;
        } catch (Throwable t) {
            return false;
        }
    }

    /** ids + classes of the monsters now on the board, sorted so order does not matter. */
    private static String currentGroupKey() {
        List<String> keys = new ArrayList<String>();
        MonsterGroup group = AbstractDungeon.getMonsters();
        if (group == null || group.monsters == null) {
            return "";
        }
        for (int i = 0; i < group.monsters.size(); i++) {
            AbstractMonster m = group.monsters.get(i);
            if (m == null) {
                continue;
            }
            String id;
            try {
                id = m.id == null ? "" : m.id;
            } catch (Throwable t) {
                id = "";
            }
            keys.add(id + "#" + m.getClass().getSimpleName());
        }
        java.util.Collections.sort(keys);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(keys.get(i));
        }
        return sb.toString();
    }

    /** True when the board no longer holds a living monster of the starting group. */
    private static boolean firstGroupDying() {
        MonsterGroup group = AbstractDungeon.getMonsters();
        if (group == null || group.monsters == null || group.monsters.isEmpty()) {
            return false;
        }
        boolean sawOne = false;
        for (int i = 0; i < group.monsters.size(); i++) {
            AbstractMonster m = group.monsters.get(i);
            if (m == null) {
                continue;
            }
            String one = (m.id == null ? "" : m.id) + "#" + m.getClass().getSimpleName();
            if (groupKey.indexOf(one) < 0) {
                // A monster that is not part of the starting group: this is the second boss already.
                return false;
            }
            sawOne = true;
            if (!m.isDying && !m.isEscaping && !m.halfDead) {
                return false;
            }
        }
        return sawOne;
    }

    private static void logOnce(String why) {
        long now = System.currentTimeMillis();
        if (now - lastLogAtMs < 2000L) {
            return;
        }
        lastLogAtMs = now;
        Log.info("B219 bossSplit: the first act-3 boss is down (" + why + "); this line ends here");
    }
}
