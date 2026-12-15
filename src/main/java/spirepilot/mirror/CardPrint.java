package spirepilot.mirror;

import com.megacrit.cardcrawl.cards.AbstractCard;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * What makes one physical card that card, expressed as a string a sandbox and the live game can both
 * produce.
 *
 * <p>The problem this replaces: a plan names a card by uuid, but a uuid is fork-local. A card the
 * SANDBOX created (Blade Dance's Shiv, a Duplication potion copy, anything "add a random card") gets a
 * fresh uuid in every clone and another one on the real engine, so the uuid can never match. The old
 * fallback was "same card id + same upgrade state" and, when that matched two copies, "the cheapest
 * one" -- which silently plays a DIFFERENT card when two copies differ in state the id does not
 * carry. Base game: Blood for Blood keeps its cost reduction in {@code misc}, Rampage its grown
 * damage. Mod cards routinely keep counters in {@code misc} or in their own fields.
 *
 * <p>So identity here is everything the GAME would read off the card, and nothing that only exists to
 * draw it. Two cards with the same print are interchangeable (the game cannot tell them apart either,
 * apart from the uuid); two cards with different prints are not, and a plan that named one must never
 * be executed with the other.
 *
 * <p>Tier A (compared): cardID, upgrade, cost / costForTurn (print only), freeToPlayOnce, misc, the base
 * numbers (damage, block, magic, heal, draw, discard), damageTypeForTurn (print only), tags, card
 * modifiers, plus every stable scalar field the card's own class adds (so a mod's counter is covered
 * without naming the mod).
 *
 * <p>Tier B (NOT compared here, but written into the log when it disagrees with the library
 * definition): type / color / rarity / target / exhaust / ethereal / innate / retain ... they are
 * decided by the card id, so a mismatch means something changed the STRUCTURE of a card at runtime,
 * which is worth a line but not worth calling every hand look-up a different card.
 *
 * <p>Tier C (never compared): uuid, position/scale/angle/transparency, colours, textures, portraits,
 * glow/hover/selection flags, description text, price, {@code energyOnUse} (that is the INPUT of this
 * play, carried by the action, not a property of the card), and transient cost/display bookkeeping.
 *
 * <p>{@link #stableOf} is the same full identity without the per-turn fields the exhaust-pile settle
 * resets at a different frame ({@code costForTurn}, {@code damageTypeForTurn}). {@link #digestOf} is
 * the more conservative form used in {@link Digest}: compatibility first, so only core facts and
 * mod fields that pass a broad presentation/volatility filter are compared, while {@link #coreOf}
 * is the tolerant prefix used as a selection-matching fallback.
 */
public final class CardPrint {

    /** Names already rendered by {@link #identity}: never repeat them through the reflection pass. */
    private static final Set<String> EXPLICIT = new HashSet<String>(java.util.Arrays.asList(
            "uuid", "cardID", "name", "originalName", "rawDescription", "description", "cantUseMessage",
            // Fengyun 1.0.12: baseDescription is the unrendered text template (the rendered
            // rawDescription is above). It is UI, and two physical copies can hold different
            // templates; comparing it made a CARD_REWARD answer look "not offered".
            "baseDescription",
            "upgraded", "timesUpgraded", "cost", "costForTurn", "misc", "freeToPlayOnce",
            "baseDamage", "baseBlock", "baseMagicNumber", "baseHeal", "baseDraw", "baseDiscard",
            "damageTypeForTurn", "energyOnUse", "ignoreEnergyOnUse", "price", "chargeCost",
            // Derived from the last applyPowers (they depend on WHICH monster was applied last), so
            // they are not a fact of the card: comparing them across two engines produced false
            // mismatches on multi-monster fights. The base numbers above are the real state.
            "damage", "block", "magicNumber", "heal", "draw", "discard",
            "isDamageModified", "isBlockModified", "isMagicNumberModified",
            // Per-turn bookkeeping the game rewrites while it draws: cost highlight flags are
            // reproduced by cost/costForTurn, "seen" flips as cards are shown, fadingOut by the
            // exhaust animation. None of it can be observed by playing the card.
            "isCostModified", "isCostModifiedForTurn", "isSeen", "isLocked", "isSelected",
            "isInAutoplay", "fadingOut", "isFlipped", "darken", "isUsed",
            "showEvokeValue", "showEvokeOrbCount",
            // Fengyun 1.0.12: a UI-only "retain" hint painted onto the card face. It is set at turn
            // start and cleared at the next one; comparing it made two copies of one card look like
            // different physical cards to the selection matcher.
            "showRetainHint",
            // Framework/UI initialization state: the texture path and CustomCard's one-time modifier
            // initialization flag are not card facts.
            "modsInitialized", "textureImg", "textureOrbSmallImg", "textureOrbLargeImg",
            "textureBackgroundSmallImg", "textureBackgroundLargeImg", "textureBannerSmallImg",
            "textureBannerLargeImg",
            // Fengyun's per-turn cost caches. Their effect is already in cost/costForTurn; hashing
            // them made exhausted cards diverge depending on which frame ran update().
            "freeThisTurn", "harmonyCostApplied", "conditionalCostApplied", "fengyunCostZeroed",
            // Decided by the card id (a mismatch here means the card DEFINITION changed, which the
            // library comparison reports separately, not that this copy differs from that one).
            "damageType", "target", "assetUrl"));

    /**
     * Field names that exist to DRAW the card. Matched as substrings: the game's own naming is
     * consistent enough ({@code current_x}, {@code targetTransparency}, {@code hoverTimer},
     * {@code frameColor}, {@code portraitImg}) that a name filter is stable across mods too.
     */
    private static final String[] UI_NAMES = {
            "_x", "_y", "X", "Y", "Color", "Scale", "Timer", "timer", "alpha", "Alpha", "Angle",
            "angle", "transparency", "Transparency", "glow", "Glow", "hover", "Hover", "draw",
            "Draw", "xml", "img", "Img", "portrait", "Portrait", "texture", "Texture", "font",
            "Font", "flash", "Flash", "effect", "Effect", "list", "List", "hitbox", "hb", "raw",
            "render", "Render", "tip", "Tip", "shown", "Shown", "varData",
            // 1.7.3 (user, 魔力): previewIndex cycles the preview art on a timer and the *Text
            // fields hold rendered description strings. Both are drawing state -- a sandbox copy
            // and the live card never share the timer phase or the initialized text instance, so
            // keeping them in the print made two owners of the same Mana look different and the
            // autopilot refused to play one that was right there in hand.
            "preview", "Preview", "Text", "text", "flavor", "Flavor"};

    /**
     * Names that are drawing/animation/bookkeeping on a mod card. The full print keeps them out
     * already via {@link #EXPLICIT}/{@link #UI_NAMES}; the digest form is deliberately even more
     * conservative (compatibility first): a missed gameplay counter is better than a cosmetic field
     * that changes on live frames and makes the whole plan look diverged.
     */
    private static final String[] DIGEST_SKIP_LOWER = {
            "modified", "description", "path", "string", "text", "art", "texture", "img",
            "image", "color", "colour", "timer", "time", "frame", "anim", "flash", "glow",
            "hover", "alpha", "scale", "angle", "rotation", "offset", "preview", "tip", "font",
            "sound", "sfx", "vfx", "effect", "particle", "tween", "fade", "pulse", "list",
            "cache", "temp", "display", "show", "hide", "selected", "highlight"
    };

    private static final int MODE_CORE = 0;
    private static final int MODE_FULL = 1;
    private static final int MODE_DIGEST = 2;

    private static final Map<Class<?>, Field[]> EXTRA =
            Collections.synchronizedMap(new WeakHashMap<Class<?>, Field[]>());

    private CardPrint() {
    }

    /**
     * The full identity of one card: same string in the sandbox and on the live engine for the same
     * card state, different string the moment anything the game would act on differs.
     */
    public static String of(AbstractCard c) {
        return identity(c, true, MODE_FULL);
    }

    /**
     * The digest form of the same identity: no per-turn cost/damage-type fields, because the live
     * exhaust animation resets those at a frame the sandbox does not reproduce. Piles whose cost is
     * stable still print {@code costForTurn} through {@link Digest}'s cost annotation.
     */
    public static String stableOf(AbstractCard c) {
        return identity(c, false, MODE_FULL);
    }

    /**
     * 2.0.26 compatibility-first: the conservative state identity used inside {@link Digest}.
     * It keeps the card's core facts (id/upgrade/cost/counters/base numbers/tags/mods) plus mod
     * fields that survive a broad presentation/volatility filter, but never includes the full
     * reflection print. A volatile mod field must not abort a replay; see {@link ModStateDigest}.
     */
    public static String digestOf(AbstractCard c) {
        return identity(c, false, MODE_DIGEST);
    }

    /**
     * The prefix shared by every print of the card before mod-declared extras: used as a tolerant
     * fallback when a plan print differs only in a cosmetic/volatile reflection field.
     */
    public static String coreOf(AbstractCard c) {
        return identity(c, true, MODE_CORE);
    }

    private static String identity(AbstractCard c, boolean liveTurnCost, int mode) {
        if (c == null) {
            return "?";
        }
        StringBuilder sb = new StringBuilder(64);
        sb.append(c.cardID);
        if (c.upgraded) {
            sb.append('+');
        }
        sb.append("|c=").append(c.cost);
        if (liveTurnCost) {
            sb.append('/').append(c.costForTurn);
        }
        sb.append("|m=").append(c.misc);
        if (c.freeToPlayOnce) {
            sb.append("|free");
        }
        sb.append("|d=").append(c.baseDamage).append("|b=").append(c.baseBlock)
                .append("|g=").append(c.baseMagicNumber)
                .append("|h=").append(c.baseHeal)
                .append("|r=").append(c.baseDraw)
                .append("|x=").append(c.baseDiscard);
        if (liveTurnCost) {
            sb.append("|t=").append(c.damageTypeForTurn == null ? "" : c.damageTypeForTurn.name());
        }
        appendTags(sb, c);
        if (mode == MODE_FULL) {
            appendExtras(sb, c);
        } else if (mode == MODE_DIGEST) {
            appendDigestExtras(sb, c);
        }
        if (mode != MODE_CORE) {
            String mods = ModStateDigest.cardModsSummary(c);
            if (!mods.isEmpty()) {
                sb.append("|mods=").append(mods.replace('|', ';'));
            }
        }
        return sb.toString();
    }

    /** True when the game itself has no way to tell these two cards apart. */
    public static boolean same(AbstractCard a, AbstractCard b) {
        return of(a).equals(of(b));
    }

    /**
     * The small per-card state a digest should carry, appended after the cost annotation.
     *
     * <p>Only state that is a fact of the CARD, never a number derived from the current target
     * ({@code damage} / {@code block} are recalculated against whichever monster was applied last, so
     * comparing them across two engines produces false drift on multi-monster fights).
     */
    public static String digestExtra(AbstractCard c) {
        if (c == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(8);
        if (c.misc != 0) {
            sb.append('*').append(c.misc);
        }
        if (c.freeToPlayOnce) {
            sb.append('F');
        }
        return sb.toString();
    }

    private static void appendTags(StringBuilder sb, AbstractCard c) {
        try {
            if (c.tags != null && !c.tags.isEmpty()) {
                List<String> tags = new ArrayList<String>();
                for (Object t : c.tags) {
                    tags.add(String.valueOf(t));
                }
                Collections.sort(tags);
                sb.append("|tags=").append(tags);
            }
        } catch (Throwable ignored) {
            // tags optional
        }
    }

    /** Every stable scalar field the card's own class (or a mod's subclass) adds, as {@code |name=value}. */
    private static void appendExtras(StringBuilder sb, AbstractCard c) {
        Field[] fields = extraFields(c.getClass());
        for (int i = 0; i < fields.length; i++) {
            Field f = fields[i];
            Object v;
            try {
                v = f.get(c);
            } catch (Throwable t) {
                // A field we cannot read is a gap in the print, not a crash of the fight: name it
                // once and keep going (the digest check still catches the consequence).
                spirepilot.util.Log.warnEvery("cardprint-read-" + f.getName(), 60000L,
                        "cannot read " + f.getDeclaringClass().getName() + "#" + f.getName()
                                + " into a card print");
                continue;
            }
            if (v == null) {
                continue;
            }
            sb.append('|').append(f.getName()).append('=').append(v);
        }
    }

    /** 2.0.26: conservative subset of {@link #appendExtras} for the digest/replay path. */
    private static void appendDigestExtras(StringBuilder sb, AbstractCard c) {
        Field[] fields = extraFields(c.getClass());
        for (int i = 0; i < fields.length; i++) {
            Field f = fields[i];
            if (!digestFieldAllowed(f.getName())) {
                continue;
            }
            Object v;
            try {
                v = f.get(c);
            } catch (Throwable t) {
                continue;
            }
            if (v == null) {
                continue;
            }
            sb.append('|').append(f.getName()).append('=').append(v);
        }
    }

    private static boolean digestFieldAllowed(String name) {
        if (isDerivedName(name)) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (int i = 0; i < DIGEST_SKIP_LOWER.length; i++) {
            if (lower.contains(DIGEST_SKIP_LOWER[i])) {
                return false;
            }
        }
        return true;
    }

    private static Field[] extraFields(Class<?> type) {
        Field[] cached = EXTRA.get(type);
        if (cached != null) {
            return cached;
        }
        List<Field> out = new ArrayList<Field>();
        for (Class<?> k = type; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] declared = k.getDeclaredFields();
            for (int i = 0; i < declared.length; i++) {
                Field f = declared[i];
                if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()
                        || Modifier.isTransient(f.getModifiers())) {
                    continue;
                }
                String name = f.getName();
                if (EXPLICIT.contains(name) || isUiName(name) || isDerivedName(name)
                        || !isScalar(f.getType())) {
                    continue;
                }
                try {
                    if (!f.isAccessible()) {
                        f.setAccessible(true);
                    }
                } catch (Throwable t) {
                    continue;
                }
                out.add(f);
            }
            if (k == AbstractCard.class) {
                break;
            }
        }
        Collections.sort(out, new Comparator<Field>() {
            @Override
            public int compare(Field a, Field b) {
                int c = a.getDeclaringClass().getName().compareTo(b.getDeclaringClass().getName());
                return c != 0 ? c : a.getName().compareTo(b.getName());
            }
        });
        Field[] arr = out.toArray(new Field[0]);
        EXTRA.put(type, arr);
        return arr;
    }

    /**
     * Non-base fields that mirror a derived stat or a per-turn cost flag for another card. They are
     * gameplay bookkeeping the card's base numbers / costForTurn already carry; hashing them caused
     * false live-vs-sandbox drift (Awakened/Champ cards, Fengyun exhaust bits).
     */
    private static boolean isDerivedName(String n) {
        if (n.contains("Modified") || n.contains("Description") || n.contains("Path")
                || n.contains("String") || n.contains("Art") || n.startsWith("reInit")
                || n.startsWith("trig_")) {
            return true;
        }
        if (!n.startsWith("base") && !n.startsWith("my")) {
            if (n.endsWith("Damage") || n.endsWith("Block") || n.endsWith("Magic")
                    || n.endsWith("MagicNumber") || n.endsWith("Heal")
                    || n.endsWith("Draw") || n.endsWith("Discard")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isScalar(Class<?> t) {
        return t == int.class || t == long.class || t == boolean.class || t == float.class
                || t == double.class || t == short.class || t == byte.class
                || t == String.class || Enum.class.isAssignableFrom(t);
    }

    private static boolean isUiName(String name) {
        for (int i = 0; i < UI_NAMES.length; i++) {
            if (name.contains(UI_NAMES[i])) {
                return true;
            }
        }
        return false;
    }
}
