package spirepilot.ui;

import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePostfixPatch;
import com.megacrit.cardcrawl.screens.DungeonMapScreen;

/**
 * 2.0.9 (player report 2026-12-13): the map marker belonged to the post-render layer.
 *
 * <p>ModTheSpire's post-render hook draws after the whole frame, so "建议走这里" stayed above the
 * event screen that opened from the map and above the mouse cursor -- "打开事件时都没能盖住它，
 * 鼠标光标也会被它盖住". The marker is part of the map, not an always-on-top overlay: drawing it at
 * the end of {@link DungeonMapScreen#render(SpriteBatch)} puts it in the game's own layer, above
 * the map nodes but below anything the game draws later -- event screens, the fade, the letterbox
 * and the cursor.
 *
 * <p>The point itself still comes from {@link spirepilot.Gameplay#ventureMapMarker()}, which only
 * answers while the map is the current screen, so this postfix draws nothing anywhere else.
 */
public final class MapMarkerPatch {

    private MapMarkerPatch() {
    }

    @SpirePatch(clz = DungeonMapScreen.class, method = "render")
    public static class Marker {

        @SpirePostfixPatch
        public static void draw(DungeonMapScreen __instance, SpriteBatch sb) {
            try {
                Panel.renderMapMarker(sb, spirepilot.Gameplay.ventureMapMarker());
            } catch (Throwable ignored) {
                // a marker must never break the map screen
            }
        }
    }
}
