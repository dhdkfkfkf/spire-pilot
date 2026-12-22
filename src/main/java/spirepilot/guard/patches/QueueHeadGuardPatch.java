package spirepilot.guard.patches;

import com.evacipated.cardcrawl.modthespire.lib.SpirePatch;
import com.evacipated.cardcrawl.modthespire.lib.SpirePrefixPatch;
import com.evacipated.cardcrawl.modthespire.lib.SpireReturn;
import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardQueueItem;
import spirepilot.util.Log;

/**
 * Compatibility guard for cards whose {@code use()} removes themselves from the hand.
 *
 * <p>The engine processes a played card in {@code GameActionManager.getNextAction()}: the card's
 * {@code use()} runs while its {@code CardQueueItem} is still at the head of {@code cardQueue}, and
 * only after {@code AbstractPlayer.useCard} returns does the engine call
 * {@code cardQueue.remove(0)}. If a card moves itself out of the hand during {@code use()} (for
 * example Fangao's OverlimitDeconstruct exhausts every non-1-number hand card, itself included when
 * its number was tuned), {@code CardGroup.resetCardBeforeMoving} calls
 * {@code actionManager.removeFromQueue(card)}, which removes that in-flight head item early. The
 * following {@code cardQueue.remove(0)} then throws {@code IndexOutOfBoundsException: Index: 0,
 * Size: 0} and the search loses the whole branch.
 *
 * <p>The head item belongs to {@code getNextAction()}, not to the card being moved: skip removing
 * it while {@code usingCard} is true and the card matches the head. All other queued cards are
 * still removed normally. The guard applies in the live game too, so a sandbox line that plays
 * such a card stays executable instead of crashing the real fight; it only prevents an engine
 * exception and does not change any intended card effect.
 */
public final class QueueHeadGuardPatch {

    private static boolean logged;

    private QueueHeadGuardPatch() {
    }

    @SpirePatch(clz = GameActionManager.class, method = "removeFromQueue")
    public static class RemoveFromQueue {

        @SpirePrefixPatch
        public static SpireReturn<Void> keepHead(GameActionManager __instance, AbstractCard card) {
            if (__instance == null || card == null || !__instance.usingCard
                    || __instance.cardQueue == null || __instance.cardQueue.isEmpty()) {
                return SpireReturn.Continue();
            }
            CardQueueItem head = __instance.cardQueue.get(0);
            if (head != null && head.card == card) {
                if (!logged) {
                    logged = true;
                    Log.info("compat guard: kept the in-flight card queue head ("
                            + (card.cardID == null ? card.getClass().getSimpleName() : card.cardID)
                            + ") from removeFromQueue during use");
                }
                return SpireReturn.Return(null);
            }
            return SpireReturn.Continue();
        }
    }
}
