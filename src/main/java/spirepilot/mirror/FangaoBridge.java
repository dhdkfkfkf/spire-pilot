package spirepilot.mirror;

import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.actions.common.DrawCardAction;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardGroup;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.rooms.AbstractRoom;
import spirepilot.search.Action;
import spirepilot.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * 梵高 (fangao / Vincent) combat state and the palette action, reached reflectively.
 *
 * <p>Most of the mod's state lives in two static classes, {@code VincentState} (x / broken / frenzy
 * and pending next-card flags) and {@code VincentBuffs} (ability levels and per-turn bookkeeping).
 * The generic {@link ModStatics} sweep already mirrors the scalar statics; this bridge adds the
 * compact digest segment and the palette decision:
 *
 * <ul>
 *   <li>{@code x()/broken()/frenzy()/threshold()/paletteRequired()} prefer the mod's own
 *       {@code com.fangao.sts.compat.PilotBridge}, with a direct reflection fallback so an older
 *       build still answers;</li>
 *   <li>{@link #digest()} carries every scalar that changes how the rest of the turn resolves, plus
 *       the cards waiting for next turn's discount. It is empty unless the player is Vincent, so
 *       vanilla and other-character digests stay byte-identical;</li>
 *   <li>{@link #usePalette(List, String)} runs the author's synchronous bridge (never the HUD button
 *       and never {@code ShowCardAndAddToHandEffect}, which the sandbox does not render). A direct
 *       fallback reproduces the same statements for a build without the bridge.</li>
 * </ul>
 */
public final class FangaoBridge {

    private static final String STATE = "com.fangao.sts.state.VincentState";
    private static final String BUFFS = "com.fangao.sts.state.VincentBuffs";
    private static final String BRIDGE = "com.fangao.sts.compat.PilotBridge";
    private static final String CHARACTER = "com.fangao.sts.characters.Vincent";
    private static final String VINCENT_CARD = "com.fangao.sts.cards.AbstractVincentCard";
    private static final String PALETTE_ACTION = "com.fangao.sts.actions.PaletteAction";
    private static final String ARTWORK_POOL = "com.fangao.sts.state.ArtworkPool";
    private static final String ARTWORK_COLLECTION = "com.fangao.sts.state.ArtworkCollection";
    private static final String ARTWORK_REGISTRY = "com.fangao.sts.state.ArtworkRegistry";
    private static final String SKETCH_DRAFT = "com.fangao.sts.cards.derived.SketchDraft";

    private static boolean loaded;
    private static boolean ready;

    private static Class<?> stateClass;
    private static Class<?> buffsClass;
    private static Class<?> vincentClass;
    private static Class<?> vincentCardClass;
    private static Class<?> artworkPoolClass;
    /**
     * Curated digest fields (the mod's documented combat-state surface). Deliberately not a sweep
     * of every declared static: a future build adding a UI/timer scalar must not turn into false
     * drift for existing boards (same compatibility rule as ModStateDigest).
     */
    private static final String[] STATE_DIGEST_FIELDS = {
            "nextCardDouble", "nextCardFree", "cypressPercent", "eternalGateBlock"
    };
    private static final String[] BUFFS_DIGEST_FIELDS = {
            "goldenComposition", "studioLamp", "concentricRings", "pigmentPrecipitation",
            "ignitionThreshold", "materialReuse", "inverseLight", "infiniteFractal",
            "selfPortraitEngraving", "lossResonance", "axiomEye", "everBurningStudio",
            "selfPortraitHealsUsed", "materialReuseUsed", "attacksPlayedThisTurn",
            "skillsPlayedThisTurn", "cardsExhaustedThisTurn", "triggeredDivisorThisTurn",
            "triggeredMultipleThisTurn", "firstDivisorUsed", "firstMultipleUsed",
            "firstAttackUsed", "firstSkillUsed", "axiomRationalUsed", "fractalFrenzyUsed",
            "everBurningUsed", "debuffImmuneThisTurn", "skipNextFrenzyHpCost",
            "inkSampleActive", "nextPaletteSingle", "pendingNextCardDivisorDraw",
            "pendingBrokenAdd", "forceBrokenZeroAfterPlay", "goldenRulerTriggeredThisTurn",
            "washJarUsedThisTurn", "monocleUsedThisTurn", "brokenCompassArmed"
    };
    private static Field[] stateDigestFields = new Field[0];
    private static Field[] buffsDigestFields = new Field[0];
    private static Field nextTurnDiscountCards;
    private static String starryPaletteBoxId;

    // The mod's own bridge (preferred).
    private static Method bridgeIsVincent;
    private static Method bridgeX;
    private static Method bridgeBroken;
    private static Method bridgeFrenzy;
    private static Method bridgeThreshold;
    private static Method bridgePaletteRequired;
    private static Method bridgeCardNumber;
    private static Method bridgeCardHue;
    private static Method bridgePaletteChoices;
    private static Method bridgeUsePalette;

    // Direct fallbacks on VincentState / PaletteAction / AbstractVincentCard.
    private static Method stateIsPlayer;
    private static Method stateIsFrenzy;
    private static Method stateGetX;
    private static Method stateGetBroken;
    private static Method stateGetThreshold;
    private static Method stateGetPaletteRequired;
    private static Method paletteActionNumberOf;
    private static Method paletteActionHueOf;
    private static Method paletteActionIsPaletteMaterial;
    private static Method cardGetNumber;
    private static Method cardGetHue;
    private static Field cardNumberField;
    private static Field cardHueField;

    // Direct fallback fields in VincentBuffs (read/written only when the bridge is absent).
    private static Field buffsInkSample;
    private static Field buffsNextPaletteSingle;
    private static Field buffsPigmentPrecipitation;

    // Direct palette fallback: artwork pool/collection and SketchDraft.
    private static Method artworkPoolFromHues;
    private static Method artworkCollectionGet;
    private static Method artworkRegistryCreateCopy;
    private static Field entryCardId;
    private static Field entryUpgraded;
    private static Constructor<?> sketchDraftCtor;

    private FangaoBridge() {
    }

    private static boolean load() {
        if (loaded) {
            return ready;
        }
        loaded = true;
        try {
            stateClass = ModStatics.resolve(STATE);
            buffsClass = ModStatics.resolve(BUFFS);
            if (stateClass == null || buffsClass == null) {
                return false;
            }
            vincentClass = ModStatics.resolve(CHARACTER);
            vincentCardClass = ModStatics.resolve(VINCENT_CARD);

            Class<?> bridge = ModStatics.resolve(BRIDGE);
            if (bridge != null) {
                bridgeIsVincent = method(bridge, "isVincentPlayer");
                bridgeX = method(bridge, "x");
                bridgeBroken = method(bridge, "broken");
                bridgeFrenzy = method(bridge, "frenzy");
                bridgeThreshold = method(bridge, "threshold");
                bridgePaletteRequired = method(bridge, "paletteRequired");
                bridgeCardNumber = method(bridge, "cardNumber", AbstractCard.class);
                bridgeCardHue = method(bridge, "cardHue", AbstractCard.class);
                bridgePaletteChoices = method(bridge, "paletteChoices", List.class);
                bridgeUsePalette = method(bridge, "usePalette", List.class, String.class);
            }

            stateIsPlayer = method(stateClass, "isPlayer", Object.class);
            stateIsFrenzy = method(stateClass, "isFrenzy");
            stateGetX = method(stateClass, "getX");
            stateGetBroken = method(stateClass, "getBroken");
            stateGetThreshold = method(stateClass, "getFrenzyThreshold");
            stateGetPaletteRequired = method(stateClass, "getPaletteRequired");

            Class<?> paletteAction = ModStatics.resolve(PALETTE_ACTION);
            paletteActionNumberOf = method(paletteAction, "numberOf", AbstractCard.class);
            paletteActionHueOf = method(paletteAction, "hueOf", AbstractCard.class);
            paletteActionIsPaletteMaterial =
                    method(paletteAction, "isPaletteMaterial", AbstractCard.class, boolean.class);
            if (vincentCardClass != null) {
                cardGetNumber = method(vincentCardClass, "getNumber");
                cardGetHue = method(vincentCardClass, "getHue");
                cardNumberField = field(vincentCardClass, "currentNumber");
                cardHueField = field(vincentCardClass, "hue");
            }

            stateDigestFields = resolveFields(stateClass, STATE_DIGEST_FIELDS);
            buffsDigestFields = resolveFields(buffsClass, BUFFS_DIGEST_FIELDS);
            nextTurnDiscountCards = field(buffsClass, "nextTurnDiscountCards");
            try {
                Class<?> starry = ModStatics.resolve(
                        "com.fangao.sts.relics.StarryPaletteBoxRelic");
                Field idField = field(starry, "ID");
                Object id = idField == null ? null : idField.get(null);
                starryPaletteBoxId = id instanceof String ? (String) id : null;
            } catch (Throwable ignored) {
                starryPaletteBoxId = null;
            }
            buffsInkSample = field(buffsClass, "inkSampleActive");
            buffsNextPaletteSingle = field(buffsClass, "nextPaletteSingle");
            buffsPigmentPrecipitation = field(buffsClass, "pigmentPrecipitation");

            artworkPoolClass = ModStatics.resolve(ARTWORK_POOL);
            artworkPoolFromHues = method(artworkPoolClass, "fromHues", int.class, int.class);
            Class<?> collection = ModStatics.resolve(ARTWORK_COLLECTION);
            if (collection != null && artworkPoolClass != null) {
                artworkCollectionGet = method(collection, "get", artworkPoolClass);
                artworkRegistryCreateCopy = method(ModStatics.resolve(ARTWORK_REGISTRY),
                        "createCopy", String.class, boolean.class);
                Class<?> entryClass = ModStatics.resolve(ARTWORK_COLLECTION + "$Entry");
                entryCardId = field(entryClass, "cardId");
                entryUpgraded = field(entryClass, "upgraded");
            }
            Class<?> sketch = ModStatics.resolve(SKETCH_DRAFT);
            if (sketch != null) {
                try {
                    sketchDraftCtor = sketch.getDeclaredConstructor(int.class);
                    sketchDraftCtor.setAccessible(true);
                } catch (Throwable ignored) {
                    sketchDraftCtor = null;
                }
            }
            ready = true;
            Log.info("fangao bridge: state digest + palette ready"
                    + (bridge != null ? " (PilotBridge)" : " (direct fallback)"));
        } catch (Throwable t) {
            ready = false;
            Log.warn("fangao bridge unavailable: " + t);
        }
        return ready;
    }

    private static Method method(Class<?> owner, String name, Class<?>... params) {
        if (owner == null) {
            return null;
        }
        try {
            Method m = owner.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field field(Class<?> owner, String name) {
        if (owner == null) {
            return null;
        }
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // keep walking
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** Resolves the curated field names in order, silently skipping names an older build lacks. */
    private static Field[] resolveFields(Class<?> owner, String[] names) {
        List<Field> out = new ArrayList<Field>();
        for (int i = 0; i < names.length; i++) {
            Field f = field(owner, names[i]);
            if (f != null) {
                out.add(f);
            }
        }
        return out.toArray(new Field[out.size()]);
    }

    /** True when the Fangao mod is loaded and the live player is Vincent. */
    public static boolean available() {
        if (!load()) {
            return false;
        }
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null) {
                return false;
            }
            if (bridgeIsVincent != null) {
                try {
                    Object v = bridgeIsVincent.invoke(null);
                    if (v instanceof Boolean) {
                        return ((Boolean) v).booleanValue();
                    }
                } catch (Throwable ignored) {
                    // fall through to the direct state predicate
                }
            }
            if (stateIsPlayer != null) {
                Object v = stateIsPlayer.invoke(null, p);
                if (v instanceof Boolean) {
                    return ((Boolean) v).booleanValue();
                }
            }
            return vincentClass != null && vincentClass.isInstance(p);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ read-only state

    public static int x() {
        if (!load()) {
            return -1;
        }
        try {
            if (bridgeX != null) {
                Object v = bridgeX.invoke(null);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through to the direct state method
        }
        return intMethod(stateGetX, -1);
    }

    public static int broken() {
        if (!load()) {
            return -1;
        }
        try {
            if (bridgeBroken != null) {
                Object v = bridgeBroken.invoke(null);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return intMethod(stateGetBroken, -1);
    }

    public static boolean frenzy() {
        if (!load()) {
            return false;
        }
        try {
            if (bridgeFrenzy != null) {
                Object v = bridgeFrenzy.invoke(null);
                if (v instanceof Boolean) {
                    return ((Boolean) v).booleanValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            if (stateIsFrenzy != null) {
                Object v = stateIsFrenzy.invoke(null);
                return v instanceof Boolean && ((Boolean) v).booleanValue();
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return false;
    }

    public static int threshold() {
        if (!load()) {
            return -1;
        }
        try {
            if (bridgeThreshold != null) {
                Object v = bridgeThreshold.invoke(null);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        int direct = intMethod(stateGetThreshold, -1);
        if (direct >= 0) {
            return direct;
        }
        try {
            Field f = field(buffsClass, "ignitionThreshold");
            int ignition = f == null ? 0 : f.getInt(null);
            return 3 + (ignition >= 2 ? 2 : (ignition >= 1 ? 1 : 0));
        } catch (Throwable t) {
            return -1;
        }
    }

    public static int paletteRequired() {
        if (!load()) {
            return -1;
        }
        try {
            if (bridgePaletteRequired != null) {
                Object v = bridgePaletteRequired.invoke(null);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        int direct = intMethod(stateGetPaletteRequired, -1);
        if (direct >= 0) {
            return direct;
        }
        try {
            if (readBoolean(buffsNextPaletteSingle)) {
                return 1;
            }
            if (frenzy() && starryPaletteBoxId != null) {
                AbstractPlayer p = AbstractDungeon.player;
                if (p != null && p.hasRelic(starryPaletteBoxId)) {
                    return 1;
                }
            }
        } catch (Throwable ignored) {
            // fall through to the default of two materials
        }
        return 2;
    }

    public static int cardNumber(AbstractCard card) {
        if (!load() || card == null) {
            return 0;
        }
        try {
            if (bridgeCardNumber != null) {
                Object v = bridgeCardNumber.invoke(null, card);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            if (paletteActionNumberOf != null) {
                Object v = paletteActionNumberOf.invoke(null, card);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
            if (vincentCardClass != null && vincentCardClass.isInstance(card)) {
                if (cardGetNumber != null) {
                    Object v = cardGetNumber.invoke(card);
                    if (v instanceof Number) {
                        return ((Number) v).intValue();
                    }
                }
                if (cardNumberField != null) {
                    return cardNumberField.getInt(card);
                }
            }
        } catch (Throwable ignored) {
            // card without a number
        }
        return 0;
    }

    public static int cardHue(AbstractCard card) {
        if (!load() || card == null) {
            return 0;
        }
        try {
            if (bridgeCardHue != null) {
                Object v = bridgeCardHue.invoke(null, card);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            if (paletteActionHueOf != null) {
                Object v = paletteActionHueOf.invoke(null, card);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
            }
            if (vincentCardClass != null && vincentCardClass.isInstance(card)) {
                if (cardGetHue != null) {
                    Object v = cardGetHue.invoke(card);
                    if (v instanceof Number) {
                        return ((Number) v).intValue();
                    }
                }
                if (cardHueField != null) {
                    return cardHueField.getInt(card);
                }
            }
        } catch (Throwable ignored) {
            // card without a hue
        }
        return 0;
    }

    /** Rational materials need a positive number; frenzy materials need a hue (1..3). */
    public static boolean isPaletteMaterial(AbstractCard card, boolean frenzyMode) {
        if (card == null) {
            return false;
        }
        try {
            if (paletteActionIsPaletteMaterial != null) {
                Object v = paletteActionIsPaletteMaterial.invoke(null, card,
                        Boolean.valueOf(frenzyMode));
                if (v instanceof Boolean) {
                    return ((Boolean) v).booleanValue();
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        if (frenzyMode) {
            int hue = cardHue(card);
            return hue == 1 || hue == 2 || hue == 3;
        }
        return cardNumber(card) > 0;
    }

    public static boolean isPaletteMaterial(AbstractCard card) {
        return isPaletteMaterial(card, frenzy());
    }

    /**
     * True when the palette is a legal decision right now: Vincent, in a fight, the action manager
     * waiting on the player, no open screen. Matches {@code PaletteButton.canUseRightNow()}.
     */
    public static boolean canPalette() {
        if (!available()) {
            return false;
        }
        try {
            AbstractRoom room = AbstractDungeon.getCurrRoom();
            if (room == null || room.phase != AbstractRoom.RoomPhase.COMBAT) {
                return false;
            }
            GameActionManager gam = AbstractDungeon.actionManager;
            if (gam == null || gam.phase != GameActionManager.Phase.WAITING_ON_USER
                    || gam.turnHasEnded) {
                return false;
            }
            if (AbstractDungeon.isScreenUp
                    || AbstractDungeon.screen != AbstractDungeon.CurrentScreen.NONE) {
                return false;
            }
            return AbstractDungeon.player != null && AbstractDungeon.player.hand != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ palette actions

    /**
     * The candidate artwork card ids for a frenzy palette whose pool already holds 2~3 entries.
     * Empty for rational mode, 0/1-entry pools and invalid materials (matching PilotBridge).
     */
    public static List<String> paletteChoices(List<AbstractCard> materials) {
        List<String> out = new ArrayList<String>();
        if (!load() || materials == null) {
            return out;
        }
        if (bridgePaletteChoices != null) {
            try {
                Object v = bridgePaletteChoices.invoke(null, materials);
                if (v instanceof List) {
                    List<?> raw = (List<?>) v;
                    for (int i = 0; i < raw.size(); i++) {
                        if (raw.get(i) instanceof String) {
                            out.add((String) raw.get(i));
                        }
                    }
                }
                return out;
            } catch (Throwable t) {
                Log.warnEvery("fangao-choices-bridge", 10000L,
                        "fangao bridge paletteChoices failed: " + t);
            }
        }
        return paletteChoicesDirect(materials);
    }

    /** Executes one palette step named by an action, resolving its material cards in the hand. */
    public static boolean usePalette(Action a) {
        if (a == null || !load()) {
            return false;
        }
        List<AbstractCard> cards = resolveMaterials(a.materials, a.materialUuids, a.materialPrints);
        if (cards == null) {
            return false;
        }
        String chosen = a.chosenArtwork == null || a.chosenArtwork.isEmpty()
                ? null : a.chosenArtwork;
        return usePalette(cards, chosen);
    }

    /** True when the action's named materials are still in hand and legal right now. */
    public static boolean materialsAvailable(Action a) {
        if (a == null || !load()) {
            return false;
        }
        List<AbstractCard> cards = resolveMaterials(a.materials, a.materialUuids, a.materialPrints);
        return cards != null && validMaterials(cards);
    }

    /**
     * Runs one complete palette activation synchronously in the currently installed world. The
     * author's bridge is preferred; a direct fallback mirrors its statements when an older build has
     * no {@code PilotBridge}.
     */
    public static boolean usePalette(List<AbstractCard> materials, String chosenArtworkId) {
        if (!load() || materials == null) {
            return false;
        }
        String chosen = chosenArtworkId == null || chosenArtworkId.isEmpty()
                ? null : chosenArtworkId;
        if (bridgeUsePalette != null) {
            try {
                Object v = bridgeUsePalette.invoke(null, materials, chosen);
                if (v instanceof Boolean) {
                    return ((Boolean) v).booleanValue();
                }
            } catch (Throwable t) {
                Log.warnEvery("fangao-use-bridge", 10000L,
                        "fangao bridge usePalette failed: " + t);
            }
        }
        return usePaletteDirect(materials, chosen);
    }

    private static boolean validMaterials(List<AbstractCard> materials) {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null || p.hand == null || p.hand.group == null || materials == null) {
            return false;
        }
        if (materials.size() != paletteRequired()) {
            return false;
        }
        boolean frenzyMode = frenzy();
        Set<AbstractCard> seen = Collections.newSetFromMap(
                new IdentityHashMap<AbstractCard, Boolean>());
        List<AbstractCard> hand = p.hand.group;
        for (int i = 0; i < materials.size(); i++) {
            AbstractCard c = materials.get(i);
            if (c == null || !seen.add(c) || !hand.contains(c)
                    || !isPaletteMaterial(c, frenzyMode)) {
                return false;
            }
        }
        return true;
    }

    private static List<String> paletteChoicesDirect(List<AbstractCard> materials) {
        List<String> out = new ArrayList<String>();
        if (!available() || !frenzy() || !validMaterials(materials)) {
            return out;
        }
        try {
            Object pool = poolOf(materials);
            if (pool == null || artworkCollectionGet == null) {
                return out;
            }
            Object v = artworkCollectionGet.invoke(null, pool);
            if (!(v instanceof List)) {
                return out;
            }
            List<?> entries = (List<?>) v;
            if (entries.size() < 2) {
                return out;
            }
            for (int i = 0; i < entries.size(); i++) {
                String id = entryCardId(entries.get(i));
                if (id != null) {
                    out.add(id);
                }
            }
        } catch (Throwable t) {
            Log.warnEvery("fangao-choices-direct", 10000L,
                    "fangao direct paletteChoices failed: " + t);
            out.clear();
        }
        return out;
    }

    private static boolean usePaletteDirect(List<AbstractCard> materials, String chosenArtworkId) {
        AbstractPlayer p = AbstractDungeon.player;
        if (!available() || p == null || p.hand == null || p.hand.group == null
                || AbstractDungeon.actionManager == null) {
            return false;
        }
        if (!validMaterials(materials)) {
            return false;
        }
        boolean frenzyMode = frenzy();
        Object pool = null;
        Object selected = null;
        try {
            if (frenzyMode) {
                pool = poolOf(materials);
                if (pool != null && artworkCollectionGet != null) {
                    Object v = artworkCollectionGet.invoke(null, pool);
                    if (v instanceof List) {
                        List<?> entries = (List<?>) v;
                        if (entries.size() >= 2) {
                            if (chosenArtworkId == null) {
                                return false;
                            }
                            for (int i = 0; i < entries.size(); i++) {
                                Object e = entries.get(i);
                                if (chosenArtworkId.equals(entryCardId(e))) {
                                    selected = e;
                                    break;
                                }
                            }
                            if (selected == null) {
                                return false;
                            }
                        } else if (entries.size() == 1) {
                            selected = entries.get(0);
                        }
                    }
                }
            }
            if (readBoolean(buffsNextPaletteSingle)) {
                writeBoolean(buffsNextPaletteSingle, false);
            }
            restoreExcludedBeforeResolve(p, materials);
            if (frenzyMode) {
                for (int i = 0; i < materials.size(); i++) {
                    p.hand.moveToExhaustPile(materials.get(i));
                }
                p.hand.refreshHandLayout();
                if (pool != null && selected != null) {
                    String id = entryCardId(selected);
                    boolean upgraded = readBoolean(entryUpgraded, selected);
                    AbstractCard card = createArtwork(id, upgraded);
                    if (card != null) {
                        p.hand.addToHand(card);
                        card.setCostForTurn(0);
                        card.superFlash();
                        card.applyPowers();
                        p.hand.refreshHandLayout();
                    }
                }
            } else {
                resolveRationalDirect(p, materials);
            }
            int pigment = readInt(buffsPigmentPrecipitation);
            if (pigment > 0) {
                int draw = 1 + ((frenzyMode && pigment >= 2) ? 1 : 0);
                AbstractDungeon.actionManager.addToBottom(new DrawCardAction(p, draw));
            }
            return true;
        } catch (Throwable t) {
            Log.warn("fangao: direct palette failed: " + t);
            return false;
        }
    }

    /** The same statements as PilotBridge.resolveRational. */
    private static void resolveRationalDirect(AbstractPlayer p, List<AbstractCard> materials)
            throws Exception {
        int sum = 0;
        boolean inkSample = readBoolean(buffsInkSample);
        writeBoolean(buffsInkSample, false);
        for (int i = 0; i < materials.size(); i++) {
            AbstractCard c = materials.get(i);
            sum += cardNumber(c);
            if (inkSample && i == 0) {
                p.hand.group.remove(c);
                p.hand.addToTop(c);
            } else {
                p.hand.moveToDiscardPile(c);
            }
        }
        p.hand.refreshHandLayout();
        int y = sum % 12;
        if (y == 0) {
            y = 12;
        }
        AbstractCard match = findMatching(p.drawPile, y);
        if (match != null) {
            p.hand.moveToHand(match, p.drawPile);
            p.hand.refreshHandLayout();
            return;
        }
        match = findMatching(p.discardPile, y);
        if (match != null) {
            p.hand.moveToHand(match, p.discardPile);
            p.hand.refreshHandLayout();
            return;
        }
        AbstractCard draft = newSketchDraft(y);
        if (draft != null) {
            draft.setCostForTurn(0);
            p.hand.addToHand(draft);
            draft.applyPowers();
            p.hand.refreshHandLayout();
        }
    }

    /**
     * Mirrors PilotBridge.restoreExcludedBeforeResolve: the real action excluded every non-material
     * from the hand before the player picked, and restored them to the top afterwards.
     */
    private static void restoreExcludedBeforeResolve(AbstractPlayer p, List<AbstractCard> materials) {
        Set<AbstractCard> chosen = Collections.newSetFromMap(
                new IdentityHashMap<AbstractCard, Boolean>());
        chosen.addAll(materials);
        List<AbstractCard> excluded = new ArrayList<AbstractCard>();
        for (int i = 0; i < p.hand.group.size(); i++) {
            AbstractCard c = p.hand.group.get(i);
            if (c != null && !chosen.contains(c)) {
                excluded.add(c);
            }
        }
        if (excluded.isEmpty()) {
            return;
        }
        p.hand.group.removeAll(excluded);
        for (int i = 0; i < excluded.size(); i++) {
            p.hand.addToTop(excluded.get(i));
        }
        p.hand.refreshHandLayout();
    }

    private static AbstractCard findMatching(CardGroup group, int number) throws Exception {
        if (group == null || group.group == null) {
            return null;
        }
        List<AbstractCard> matches = new ArrayList<AbstractCard>();
        for (int i = 0; i < group.group.size(); i++) {
            AbstractCard c = group.group.get(i);
            if (cardNumber(c) == number) {
                matches.add(c);
            }
        }
        if (matches.isEmpty()) {
            return null;
        }
        int pick = 0;
        if (AbstractDungeon.cardRandomRng != null && matches.size() > 1) {
            pick = AbstractDungeon.cardRandomRng.random(matches.size() - 1);
        }
        return matches.get(pick);
    }

    private static Object poolOf(List<AbstractCard> materials) throws Exception {
        if (artworkPoolFromHues == null || materials == null || materials.isEmpty()) {
            return null;
        }
        int h1 = cardHue(materials.get(0));
        int h2 = materials.size() > 1 ? cardHue(materials.get(1)) : h1;
        return artworkPoolFromHues.invoke(null, Integer.valueOf(h1), Integer.valueOf(h2));
    }

    private static String entryCardId(Object entry) {
        if (entry == null || entryCardId == null) {
            return null;
        }
        try {
            Object v = entryCardId.get(entry);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean readBoolean(Field f, Object target) {
        if (f == null) {
            return false;
        }
        try {
            return f.getBoolean(target);
        } catch (Throwable t) {
            return false;
        }
    }

    private static AbstractCard createArtwork(String id, boolean upgraded) {
        if (id == null || artworkRegistryCreateCopy == null) {
            return null;
        }
        try {
            Object v = artworkRegistryCreateCopy.invoke(null, id, Boolean.valueOf(upgraded));
            return v instanceof AbstractCard ? (AbstractCard) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static AbstractCard newSketchDraft(int number) {
        if (sketchDraftCtor == null) {
            return null;
        }
        try {
            Object v = sketchDraftCtor.newInstance(Integer.valueOf(number));
            return v instanceof AbstractCard ? (AbstractCard) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean readBoolean(Field f) {
        return readBoolean(f, null);
    }

    private static int readInt(Field f) {
        if (f == null) {
            return 0;
        }
        try {
            return f.getInt(null);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void writeBoolean(Field f, boolean value) {
        if (f == null) {
            return;
        }
        try {
            f.setBoolean(null, value);
        } catch (Throwable ignored) {
            // best effort fallback
        }
    }

    private static int intMethod(Method m, int fallback) {
        if (m == null) {
            return fallback;
        }
        try {
            Object v = m.invoke(null);
            return v instanceof Number ? ((Number) v).intValue() : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------ material resolution

    private static List<AbstractCard> resolveMaterials(String ids, String uuids, String prints) {
        try {
            if (AbstractDungeon.player == null || AbstractDungeon.player.hand == null) {
                return null;
            }
            List<AbstractCard> hand = AbstractDungeon.player.hand.group;
            String[] idList = split(ids);
            String[] uuidList = split(uuids);
            String[] printList = split(prints);
            int size = Math.max(idList.length, Math.max(uuidList.length, printList.length));
            List<AbstractCard> out = new ArrayList<AbstractCard>(size);
            boolean[] used = new boolean[hand.size()];
            for (int i = 0; i < size; i++) {
                String id = at(idList, i);
                String uuid = at(uuidList, i);
                String print = at(printList, i);
                int found = find(hand, used, print, uuid, id);
                if (found < 0) {
                    return null;
                }
                used[found] = true;
                out.add(hand.get(found));
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int find(List<AbstractCard> hand, boolean[] used, String print, String uuid,
                            String id) {
        if (print != null && !print.isEmpty()) {
            for (int i = 0; i < hand.size(); i++) {
                AbstractCard c = hand.get(i);
                if (!used[i] && c != null && print.equals(CardPrint.of(c))) {
                    return i;
                }
            }
        }
        if (uuid != null && !uuid.isEmpty()) {
            for (int i = 0; i < hand.size(); i++) {
                AbstractCard c = hand.get(i);
                if (!used[i] && c != null && c.uuid != null && uuid.equals(c.uuid.toString())) {
                    return i;
                }
            }
        }
        if (id != null && !id.isEmpty()) {
            for (int i = 0; i < hand.size(); i++) {
                AbstractCard c = hand.get(i);
                if (!used[i] && c != null && id.equals(c.cardID)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String[] split(String joined) {
        return joined == null || joined.isEmpty() ? new String[0] : joined.split(",", -1);
    }

    private static String at(String[] values, int i) {
        return i < values.length ? values[i] : "";
    }

    // ------------------------------------------------------------------ digest

    /**
     * The transposition-key segment for Fangao. Empty unless the mod is loaded AND the player is
     * Vincent, so other runs keep their digest byte-identical.
     */
    public static String digest() {
        if (!available()) {
            return "";
        }
        try {
            StringBuilder sb = new StringBuilder(256);
            sb.append("x=").append(x())
                    .append(",broken=").append(broken())
                    .append(",frenzy=").append(frenzy() ? '1' : '0')
                    .append(",threshold=").append(threshold())
                    .append(",paletteRequired=").append(paletteRequired());
            for (int i = 0; i < stateDigestFields.length; i++) {
                appendScalar(sb, stateDigestFields[i]);
            }
            for (int i = 0; i < buffsDigestFields.length; i++) {
                appendScalar(sb, buffsDigestFields[i]);
            }
            sb.append(",nextTurnDiscountCards=").append(discountCards());
            return sb.toString();
        } catch (Throwable t) {
            return "unreadable";
        }
    }

    private static void appendScalar(StringBuilder sb, Field f) {
        try {
            Object v = f.get(null);
            sb.append(',').append(f.getName()).append('=');
            if (v instanceof Boolean) {
                sb.append(((Boolean) v).booleanValue() ? '1' : '0');
            } else {
                sb.append(String.valueOf(v));
            }
        } catch (Throwable ignored) {
            sb.append(',').append(f.getName()).append("=?");
        }
    }

    private static String discountCards() {
        if (nextTurnDiscountCards == null) {
            return "-";
        }
        try {
            Object v = nextTurnDiscountCards.get(null);
            if (!(v instanceof List)) {
                return "-";
            }
            List<?> list = (List<?>) v;
            if (list.isEmpty()) {
                return "-";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                Object e = list.get(i);
                if (i > 0) {
                    sb.append(',');
                }
                if (!(e instanceof AbstractCard)) {
                    sb.append(String.valueOf(e));
                    continue;
                }
                String print = CardPrint.of((AbstractCard) e);
                for (int k = 0; k < print.length(); k++) {
                    char ch = print.charAt(k);
                    if (ch == '|') {
                        sb.append(';');
                    } else if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                        sb.append('_');
                    } else {
                        sb.append(ch);
                    }
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }
}
