package spirepilot.mirror;

import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.evacipated.cardcrawl.modthespire.lib.SpirePatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePostfixPatch;
import com.megacrit.cardcrawl.core.AbstractCreature;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;

import spirepilot.reflect.Reflect;
import spirepilot.util.Log;

/**
 * B201 (upstream 1.0.6): a sandbox window must hand back the textures it uploads.
 *
 * <p>A sandbox monster constructed mid-combat (slime splits, summons, rebirths) ends its constructor
 * in {@code AbstractCreature.loadAnimation(atlasUrl, jsonUrl, scale)}, which builds a brand new
 * {@code TextureAtlas}. That decodes the PNG and uploads a GL texture -- the sandbox shares the
 * game's GL context, so this is a real VRAM allocation, not a heap object the collector can take
 * back. {@link DeathSettle} deliberately skips {@code AbstractCreature.dispose()} for dead monsters
 * because the real fight's monsters can be shared objects; applied to monsters the sandbox CREATED,
 * that rule leaks one atlas per simulated split.
 *
 * <p>The fix is a property of the window, not of a monster, card or relic: art loaded while a window
 * is installed was loaded BY that window (the live game's own creatures already exist and never call
 * {@code loadAnimation} during a window), so the window may free it when it uninstalls. Live art is
 * never registered here and is therefore never freed.
 *
 * <p>Cost: one {@code Texture.dispose()} per atlas the window created, at the same place the window
 * already restores statics. Memory drops from "one atlas per split per world" to "one atlas per
 * split per live window".
 */
public final class SandboxArt {

    private SandboxArt() {
    }

    /** Atlases created while a window was installed, in creation order. */
    private static final IdentityHashMap<TextureAtlas, Boolean> OPEN =
            new IdentityHashMap<TextureAtlas, Boolean>();

    private static long loaded;
    private static long disposed;
    private static Field atlasField;

    private static long windows;
    private static int logged;

    /**
     * {@code AbstractCreature.loadAnimation} ends with the atlas already assigned, so a postfix is
     * enough: no engine logic runs between the upload and this hook.
     */
    @SpirePatch(clz = AbstractCreature.class, method = "loadAnimation",
            paramtypez = {String.class, String.class, float.class})
    public static final class LoadPatch {
        @SpirePostfixPatch
        public static void postfix(AbstractCreature __instance) {
            try {
                if (__instance == null) {
                    return;
                }
                Field field = atlas();
                if (field == null) {
                    return;
                }
                Object value = Reflect.get(field, __instance);
                // Only a window can be told to free anything; the live game's own art must never
                // enter the registry, because this class has no way to give it back untouched.
                if (!World.anyInstalled()) {
                    return;
                }
                if (!(value instanceof TextureAtlas)) {
                    return;
                }
                if (OPEN.put((TextureAtlas) value, Boolean.TRUE) == null) {
                    loaded++;
                    if (loaded == 1 || loaded % 2000 == 0) {
                        Log.info("sandbox art: " + describe() + " (open=" + OPEN.size() + ")");
                    }
                }
            } catch (Throwable t) {
                if (logged++ < 4) {
                    Log.warn("sandbox art: recording a loaded atlas failed: " + t);
                }
            }
        }
    }

    private static Field atlas() {
        if (atlasField == null) {
            atlasField = Reflect.find(AbstractCreature.class, "atlas");
        }
        return atlasField;
    }

    /**
     * Frees every atlas this window created. Called from {@code World.uninstall()}'s finally, i.e.
     * on every exit of a window including the failure paths, so a window that threw half-way cannot
     * leak art either.
     */
    public static void close() {
        if (OPEN.isEmpty()) {
            return;
        }
        ArrayList<TextureAtlas> all = new ArrayList<TextureAtlas>(OPEN.keySet());
        OPEN.clear();
        int freed = 0;
        for (int i = 0; i < all.size(); i++) {
            try {
                all.get(i).dispose();
                disposed++;
                freed++;
            } catch (Throwable t) {
                if (logged++ < 8) {
                    Log.warn("sandbox art: disposing an atlas failed: " + t);
                }
            }
        }
        if (freed > 0) {
            windows++;
            Log.info("sandbox art: closed window " + windows + " (" + freed + " atlas(es)); "
                    + describe());
        }
    }

    public static String describe() {
        return "loaded=" + loaded + " disposed=" + disposed;
    }

    /** True when every atlas a window loaded has been handed back. */
    public static boolean balanced() {
        return loaded == disposed;
    }

    public static long loaded() {
        return loaded;
    }

    public static long disposed() {
        return disposed;
    }
}
