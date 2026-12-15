package spirepilot.guard.patches;

import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.math.RandomXS128;
import com.evacipated.cardcrawl.modthespire.lib.SpirePatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePostfixPatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePrefixPatch;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.rooms.AbstractRoom;
import spirepilot.mirror.World;

/**
 * 2.0.26: keep presentation's {@code MathUtils.random} calls out of the gameplay stream.
 *
 * <p>libGDX's global RNG is used by ~190 vanilla VFX classes for cosmetic randomness, and by some
 * mods for real combat effects (Reliquary's BallBearing relic chooses Finesse or Flash of Steel with
 * {@code MathUtils.randomBoolean()} on every shuffle). Live frames update effect lists every frame
 * and advance the global RNG, while a sandbox has no renderer and never runs those effects. The
 * same shuffle therefore picked Flash of Steel in the plan and Finesse live, invalidating a
 * winning line at the first shuffle.
 *
 * <p>{@code AbstractDungeon.update()} calls {@code AbstractRoom.update()} for combat logic and
 * updates {@code topLevelEffects}/{@code effectList} afterwards. Split the stream on those exact
 * boundaries: presentation uses its own RNG, combat updates use the mirrored gameplay RNG. In a
 * sandbox window both hooks stand aside so the cloned gameplay RNG stays in {@code MathUtils.random}.
 * Outside {@code AbstractDungeon.update}, {@code MathUtils.random} is always the gameplay RNG, so
 * World capture/install sees the stream it knows how to mirror.
 */
public final class MathRandomSplitPatch {

    private static java.util.Random gameplayRng;
    private static java.util.Random presentationRng;
    private static boolean inDungeonUpdate;
    private static boolean logged;

    private MathRandomSplitPatch() {
    }

    public static void ensureInstalled() {
        if (presentationRng == null) {
            presentationRng = new RandomXS128();
        }
        if (gameplayRng == null && MathUtils.random != presentationRng) {
            gameplayRng = MathUtils.random;
        }
    }

    /** Test hook: forget the cached streams so a gate can install its own. */
    public static void resetForTest() {
        gameplayRng = null;
        presentationRng = null;
        inDungeonUpdate = false;
    }

    @SpirePatch(clz = AbstractDungeon.class, method = "update")
    public static class DungeonUpdate {

        @SpirePrefixPatch
        public static void prefix() {
            if (World.anyInstalled()) {
                return;
            }
            ensureInstalled();
            if (!logged) {
                logged = true;
                spirepilot.util.Log.info(
                        "math random split: presentation calls use a separate MathUtils stream");
            }
            inDungeonUpdate = true;
            MathUtils.random = presentationRng;
        }

        @SpirePostfixPatch
        public static void postfix() {
            if (World.anyInstalled()) {
                return;
            }
            if (gameplayRng != null) {
                MathUtils.random = gameplayRng;
            }
            inDungeonUpdate = false;
        }
    }

    @SpirePatch(clz = AbstractRoom.class, method = "update")
    public static class RoomUpdate {

        @SpirePrefixPatch
        public static void prefix() {
            if (World.anyInstalled()) {
                return;
            }
            ensureInstalled();
            if (inDungeonUpdate && gameplayRng != null) {
                MathUtils.random = gameplayRng;
            }
        }

        @SpirePostfixPatch
        public static void postfix() {
            if (World.anyInstalled()) {
                return;
            }
            if (inDungeonUpdate && presentationRng != null) {
                MathUtils.random = presentationRng;
            }
        }
    }
}
