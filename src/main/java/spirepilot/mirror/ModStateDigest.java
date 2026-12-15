package spirepilot.mirror;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardGroup;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.orbs.AbstractOrb;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import spirepilot.util.Provenance;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 2.0.22: mod-owned combat state that {@link Digest} has to carry.
 *
 * <p>The World mirror already gives each fork its own copy of these static fields and containers;
 * without a digest segment two branches that differ only in a ghostflame charge, an Automaton
 * function queue, a Collector spellbook or the Replay shuffle stream share a transposition key and
 * are merged. The segment is empty when none of the mods is loaded, so vanilla digests stay
 * byte-identical.
 *
 * <p>Only curated fields are printed: sweeping every mod scalar would include render timers and UI
 * counters that advance on live frames and turn every settle check into false drift.
 */
public final class ModStateDigest {

    private ModStateDigest() {
    }

    private static final Map<Class<?>, Field[]> STATE_FIELDS = new WeakHashMap<Class<?>, Field[]>();
    private static final Map<Class<?>, Field[]> RELIC_FIELDS = new WeakHashMap<Class<?>, Field[]>();
    private static final Map<String, Class<?>> CLASSES = new HashMap<String, Class<?>>();
    private static final Map<String, Field> STATIC_FIELDS = new HashMap<String, Field>();

    private static final String[] UI_PARTS = {
            "Timer", "Angle", "Scale", "Alpha", "Transparency", "Color", "Texture", "Atlas",
            "Skeleton", "Animation", "Render", "Hitbox", "VFX", "Sprite", "Flash", "Font",
            "JSON", "URL", "Img", "Preview", "Hover", "Tip", "Description", "Offset",
            "currentJson", "atlasURL", "jsonURL", "current_x", "current_y", "target_x", "target_y"
    };

    /**
     * Compatibility first: a mod relic's drawing/animation fields can change on a live frame while
     * its sandbox copy is frozen, and comparing them would block an otherwise valid play. Be
     * deliberately broad here; a missed cosmetic field is harmless, a false drift is not.
     */
    private static final String[] RELIC_UI_PARTS_LOWER = {
            "timer", "angle", "scale", "alpha", "transparency", "color", "colour", "texture",
            "atlas", "skeleton", "animation", "anim", "render", "hitbox", "vfx", "sprite",
            "flash", "font", "json", "url", "img", "image", "preview", "hover", "tip",
            "description", "desc", "offset", "rotation", "frame", "pulse", "glow", "tween",
            "fade", "particle", "sound", "sfx", "currentx", "currenty", "targetx", "targety"
    };

    public static String digest() {
        StringBuilder sb = new StringBuilder(192);
        // Replay the Spire: Collections.shuffle's JVM stream and the color-shift choice list.
        if (present("com.megacrit.cardcrawl.mod.replay.powers.ColorShiftPower")) {
            add(sb, "cr", shuffleSeed());
            addStatic(sb, "csl", "com.megacrit.cardcrawl.mod.replay.powers.ColorShiftPower", "colorList");
            addStaticInt(sb, "cst", "com.megacrit.cardcrawl.mod.replay.powers.ColorShiftPower", "turnid");
        }
        if (present("com.megacrit.cardcrawl.mod.replay.relics.OnyxGauntlets")) {
            addStatic(sb, "onyx", "com.megacrit.cardcrawl.mod.replay.relics.OnyxGauntlets",
                    "cardsIncreased");
        }
        addReplayShielding(sb);

        // Downfall / Hexaghost: six ghostflames, their charge counters and the active one.
        if (present("theHexaghost.GhostflameHelper")) {
            Object flames = readStatic("theHexaghost.GhostflameHelper", "hexaGhostFlames");
            Object active = readStatic("theHexaghost.GhostflameHelper", "activeGhostFlame");
            add(sb, "gf", summarize(flames, 0));
            add(sb, "ga", String.valueOf(activeIndex(flames, active)));
        }
        addStaticIntPair(sb, "hx", "theHexaghost.HexaMod",
                "cards_exhausted_this_turn", "cards_exhausted_last_turn");

        // Downfall / Automaton: the sequence being compiled and the function preview card.
        if (present("automaton.FunctionHelper")) {
            addStatic(sb, "held", "automaton.FunctionHelper", "held");
            addStatic(sb, "fsec", "automaton.FunctionHelper", "secretStorage");
            addStaticIntPair(sb, "af", "automaton.FunctionHelper",
                    "functionsCompiledThisCombat", "doExtraNonSpecificCopy");
        }

        // Downfall / Collector: collection and combat copy, reserves and essence.
        if (present("collector.CollectorCollection")) {
            addStatic(sb, "col", "collector.CollectorCollection", "collection");
            addStatic(sb, "ccol", "collector.CollectorCollection", "combatCollection");
        }
        addPrivateStaticInt(sb, "cres", "collector.util.NewReserves", "curReserves");
        addPrivateStaticInt(sb, "cess", "collector.util.EssenceSystem", "curEssence");

        // Downfall / Awakened One: orbiting spells, generated-card lists and their counters.
        if (present("awakenedOne.ui.OrbitingSpells")) {
            addStatic(sb, "sp", "awakenedOne.ui.OrbitingSpells", "spellCards");
            addStatic(sb, "spi", "awakenedOne.ui.OrbitingSpells", "spellCardsInscribe");
        }
        if (present("awakenedOne.util.JediUtil")) {
            addStatic(sb, "jc", "awakenedOne.util.JediUtil", "cardsCreatedThisCombat");
            addStatic(sb, "jt", "awakenedOne.util.JediUtil", "cardsCreatedThisTurn");
        }
        if (present("awakenedOne.actions.ConjureAction")) {
            addStatic(sb, "cj", "awakenedOne.actions.ConjureAction", "conjuredCards");
        }
        if (present("awakenedOne.AwakenedOneMod")) {
            add(sb, "aw", readStaticInt("awakenedOne.AwakenedOneMod", "spellsThisTurn") + "/"
                    + readStaticInt("awakenedOne.AwakenedOneMod", "powersThisCombat") + "/"
                    + readStaticString("awakenedOne.AwakenedOneMod", "awakenedthiscombat"));
        }
        if (present("awakenedOne.actions.ConjureAction")) {
            add(sb, "cj2", readStaticString("awakenedOne.actions.ConjureAction", "refreshedthisturn")
                    + "/" + readStaticInt("awakenedOne.actions.ConjureAction", "conjuresThisCombat"));
        }
        if (present("awakenedOne.patches.OnLoseEnergyPowerPatch")) {
            addStaticInt(sb, "ae", "awakenedOne.patches.OnLoseEnergyPowerPatch",
                    "EnergyLostThisCombat");
        }
        if (present("awakenedOne.patches.OnCreateCardSubscriber")) {
            add(sb, "acc", readStaticInt("awakenedOne.patches.OnCreateCardSubscriber",
                    "CardsCreatedThisCombat") + "/"
                    + readStaticInt("awakenedOne.patches.OnCreateCardSubscriber", "CardsCreatedThisTurn")
                    + "/" + readStaticString("awakenedOne.patches.OnCreateCardSubscriber",
                    "VoidCreatedThisTurn"));
        }

        // Downfall / Hermit: Dead On bookkeeping.
        if (present("hermit.cards.AbstractHermitCard")) {
            addStatic(sb, "dead", "hermit.cards.AbstractHermitCard", "deadOnThisTurn");
            addStatic(sb, "lastdead", "hermit.cards.AbstractHermitCard", "lastCardDeadOn");
        }
        if (present("hermit.patches.EndOfTurnPatch")) {
            addStaticInt(sb, "edc", "hermit.patches.EndOfTurnPatch", "deadon_counter");
        }
        if (present("hermit.patches.VigorPatch")) {
            addStaticInt(sb, "vig", "hermit.patches.VigorPatch", "isActive");
        }

        // Downfall / Slimebound: which spawned slime is the most recent one.
        if (present("slimebound.SlimeboundMod")) {
            Object recent = readStatic("slimebound.SlimeboundMod", "mostRecentSlime");
            add(sb, "srecent", String.valueOf(orbIndex(recent)));
        }

        // Custom character state on the player object and custom orb state (Slimebound, Gremlins,
        // Guardian stasis, ...). Vanilla digests carry none of these.
        addPlayerExtra(sb);
        addCustomOrbs(sb);
        return sb.toString();
    }

    /**
     * Per-card state the digest otherwise omits for modded cards (custom scalar fields, card
     * modifiers). Vanilla cards with no modifiers return "" so vanilla digests stay unchanged.
     */
    public static String cardExtra(AbstractCard c) {
        if (c == null) {
            return "";
        }
        boolean game = Provenance.isGame(c.getClass());
        if (game && cardModsSummary(c).isEmpty()) {
            return "";
        }
        return "~" + hash(CardPrint.digestOf(c));
    }

    /**
     * 2.0.26: per-relic state the digest otherwise omits for modded relics (a Replay relic's
     * {@code usedThisFight}, an Automaton relic's {@code activated}, a bottle relic's selected
     * card). Vanilla relics keep the old {@code relicId}/{@code counter} digest so base-game
     * digests stay byte-identical.
     */
    public static String relicExtra(AbstractRelic r) {
        if (r == null) {
            return "";
        }
        if (Provenance.isGame(r.getClass())) {
            return "";
        }
        String fields = relicFieldSummary(r);
        if (r.counter == 0 && !r.usedUp && fields.isEmpty()) {
            return "";
        }
        StringBuilder raw = new StringBuilder();
        raw.append("counter=").append(r.counter);
        if (r.usedUp) {
            raw.append(",usedUp=true");
        }
        if (!fields.isEmpty()) {
            raw.append(',').append(fields);
        }
        return "@" + hash(raw.toString());
    }

    private static String relicFieldSummary(AbstractRelic r) {
        Field[] fields = relicFields(r.getClass());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            Field f = fields[i];
            Object v;
            try {
                v = f.get(r);
            } catch (Throwable t) {
                continue;
            }
            if (v == null) {
                continue;
            }
            if (!(v instanceof AbstractCard || v instanceof CardGroup || v instanceof Collection
                    || v instanceof Map || isScalarType(v.getClass()))) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(f.getName()).append('=').append(summarize(v, 0));
        }
        return sb.toString();
    }

    private static Field[] relicFields(Class<?> k) {
        Field[] cached = RELIC_FIELDS.get(k);
        if (cached != null) {
            return cached;
        }
        List<Field> out = new ArrayList<Field>();
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            if (Provenance.isGame(c)) {
                continue;
            }
            Field[] declared;
            try {
                declared = c.getDeclaredFields();
            } catch (Throwable t) {
                continue;
            }
            for (int i = 0; i < declared.length; i++) {
                Field f = declared[i];
                int mods = f.getModifiers();
                if (Modifier.isStatic(mods) || Modifier.isTransient(mods) || Modifier.isFinal(mods)
                        || f.isSynthetic()) {
                    continue;
                }
                if (relicUiName(f.getName())) {
                    continue;
                }
                Class<?> t = f.getType();
                if (!(isScalarType(t) || Collection.class.isAssignableFrom(t)
                        || Map.class.isAssignableFrom(t)
                        || AbstractCard.class.isAssignableFrom(t)
                        || CardGroup.class.isAssignableFrom(t))) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                out.add(f);
            }
        }
        Collections.sort(out, new Comparator<Field>() {
            @Override
            public int compare(Field a, Field b) {
                int c = a.getDeclaringClass().getName().compareTo(b.getDeclaringClass().getName());
                return c != 0 ? c : a.getName().compareTo(b.getName());
            }
        });
        cached = out.toArray(new Field[0]);
        RELIC_FIELDS.put(k, cached);
        return cached;
    }

    // ------------------------------------------------------------------ specific state

    private static String shuffleSeed() {
        try {
            Field rf = staticField("java.util.Random", "seed");
            Object c = readStatic("java.util.Collections", "r");
            if (rf == null || c == null) {
                return "null";
            }
            Object seed = rf.get(c);
            if (seed instanceof java.util.concurrent.atomic.AtomicLong) {
                return Long.toHexString(((java.util.concurrent.atomic.AtomicLong) seed).get());
            }
            return String.valueOf(seed);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void addReplayShielding(StringBuilder sb) {
        if (!present("replayTheSpire.patches.CreatureHealthPatches$ReplayCreatureFields")) {
            return;
        }
        try {
            Object spireField = readStatic(
                    "replayTheSpire.patches.CreatureHealthPatches$ReplayCreatureFields", "shielding");
            if (spireField == null) {
                return;
            }
            Method get = spireField.getClass().getMethod("get", Object.class);
            AbstractPlayer p = AbstractDungeon.player;
            StringBuilder v = new StringBuilder();
            v.append(p == null ? "-" : String.valueOf(get.invoke(spireField, p)));
            if (AbstractDungeon.getMonsters() != null
                    && AbstractDungeon.getMonsters().monsters != null) {
                List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
                for (int i = 0; i < ms.size(); i++) {
                    v.append('/').append(ms.get(i) == null ? "-"
                            : String.valueOf(get.invoke(spireField, ms.get(i))));
                }
            }
            add(sb, "sh", v.toString());
        } catch (Throwable ignored) {
            // bridge shape changed; this optional mod field is diagnostic
        }
    }

    private static void addPlayerExtra(StringBuilder sb) {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null) {
            return;
        }
        String cn = p.getClass().getName();
        if ("guardian.characters.GuardianCharacter".equals(cn)) {
            add(sb, "gd", readInstanceString(p, "inDefensive") + "/"
                    + readInstanceString(p, "inShattered"));
        } else if ("gremlin.characters.GremlinCharacter".equals(cn)) {
            Object mob = readInstanceObject(p, "mobState");
            add(sb, "gm", readInstanceString(p, "currentGremlin") + "/"
                    + readInstanceString(p, "nob") + "/" + summarize(mob, 0));
        }
    }

    private static void addCustomOrbs(StringBuilder sb) {
        AbstractPlayer p = AbstractDungeon.player;
        if (p == null || p.orbs == null) {
            return;
        }
        for (int i = 0; i < p.orbs.size(); i++) {
            AbstractOrb o = p.orbs.get(i);
            if (o == null || Provenance.isGame(o.getClass())) {
                continue;
            }
            add(sb, "orb" + i, summarize(o, 0));
        }
    }

    private static int orbIndex(Object orb) {
        AbstractPlayer p = AbstractDungeon.player;
        if (orb == null || p == null || p.orbs == null) {
            return -1;
        }
        for (int i = 0; i < p.orbs.size(); i++) {
            if (p.orbs.get(i) == orb) {
                return i;
            }
        }
        return -1;
    }

    private static int activeIndex(Object list, Object active) {
        if (!(list instanceof List) || active == null) {
            return -1;
        }
        List<?> l = (List<?>) list;
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i) == active) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ summaries

    private static String summarize(Object v, int depth) {
        if (v == null) {
            return "null";
        }
        if (v instanceof AbstractCard) {
            return cardTag((AbstractCard) v);
        }
        if (v instanceof CardGroup) {
            List<AbstractCard> g = ((CardGroup) v).group;
            return "cg:" + (g == null ? "null" : collectionSummary(g, depth));
        }
        if (v instanceof List) {
            return "l:" + collectionSummary((Collection<?>) v, depth);
        }
        if (v instanceof Set) {
            return "s:" + collectionSummary((Collection<?>) v, depth);
        }
        if (v instanceof Map) {
            return "m:" + mapSummary((Map<?, ?>) v, depth);
        }
        if (v instanceof Collection) {
            return "c:" + collectionSummary((Collection<?>) v, depth);
        }
        if (isScalarType(v.getClass())) {
            return String.valueOf(v);
        }
        if (depth > 3) {
            return "…";
        }
        return objectSummary(v, depth);
    }

    private static String collectionSummary(Collection<?> c, int depth) {
        List<String> items = new ArrayList<String>(c.size());
        for (Object e : c) {
            items.add(summarize(e, depth + 1));
        }
        if (c instanceof Set) {
            Collections.sort(items);
        }
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                raw.append(';');
            }
            raw.append(items.get(i));
        }
        if (raw.length() > 400) {
            return "n=" + c.size() + "#" + hash(raw.toString());
        }
        return "n=" + c.size() + "[" + raw + "]";
    }

    private static String mapSummary(Map<?, ?> m, int depth) {
        List<String> entries = new ArrayList<String>(m.size());
        for (Map.Entry<?, ?> e : m.entrySet()) {
            entries.add(summarize(e.getKey(), depth + 1) + "=" + summarize(e.getValue(), depth + 1));
        }
        Collections.sort(entries);
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                raw.append(';');
            }
            raw.append(entries.get(i));
        }
        if (raw.length() > 400) {
            return "n=" + m.size() + "#" + hash(raw.toString());
        }
        return "n=" + m.size() + "[" + raw + "]";
    }

    private static String objectSummary(Object o, int depth) {
        StringBuilder sb = new StringBuilder();
        sb.append(o.getClass().getSimpleName()).append('{');
        Field[] fs = stateFields(o.getClass());
        boolean first = true;
        for (int i = 0; i < fs.length; i++) {
            Field f = fs[i];
            Object v;
            try {
                v = f.get(o);
            } catch (Throwable t) {
                continue;
            }
            if (v == null) {
                continue;
            }
            String val;
            if (v instanceof AbstractCard) {
                val = cardTag((AbstractCard) v);
            } else if (v instanceof Collection) {
                val = collectionSummary((Collection<?>) v, depth + 1);
            } else if (v instanceof Map) {
                val = mapSummary((Map<?, ?>) v, depth + 1);
            } else if (isScalarType(v.getClass())) {
                val = String.valueOf(v);
            } else {
                String sn = v.getClass().getSimpleName();
                if (depth < 2 && ("CardSave".equals(sn) || "GremlinMobState".equals(sn))) {
                    val = objectSummary(v, depth + 1);
                } else {
                    continue;
                }
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(f.getName()).append('=').append(val);
        }
        sb.append('}');
        return sb.toString();
    }

    private static Field[] stateFields(Class<?> k) {
        Field[] cached = STATE_FIELDS.get(k);
        if (cached != null) {
            return cached;
        }
        List<Field> out = new ArrayList<Field>();
        for (Class<?> c = k; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] declared;
            try {
                declared = c.getDeclaredFields();
            } catch (Throwable t) {
                break;
            }
            for (int i = 0; i < declared.length; i++) {
                Field f = declared[i];
                int mods = f.getModifiers();
                if (Modifier.isStatic(mods) || Modifier.isTransient(mods) || f.isSynthetic()) {
                    continue;
                }
                if (uiName(f.getName())) {
                    continue;
                }
                Class<?> t = f.getType();
                if (!(isScalarType(t) || Collection.class.isAssignableFrom(t)
                        || Map.class.isAssignableFrom(t) || AbstractCard.class.isAssignableFrom(t)
                        || "CardSave".equals(t.getSimpleName())
                        || "GremlinMobState".equals(t.getSimpleName()))) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                out.add(f);
            }
        }
        Collections.sort(out, new Comparator<Field>() {
            @Override
            public int compare(Field a, Field b) {
                int c = a.getDeclaringClass().getName().compareTo(b.getDeclaringClass().getName());
                return c != 0 ? c : a.getName().compareTo(b.getName());
            }
        });
        cached = out.toArray(new Field[0]);
        STATE_FIELDS.put(k, cached);
        return cached;
    }

    private static boolean relicUiName(String n) {
        if ("x".equals(n) || "y".equals(n) || "lx".equals(n) || "ly".equals(n)
                || "p".equals(n) || "player".equals(n)) {
            return true;
        }
        String lower = n.toLowerCase(java.util.Locale.ROOT);
        for (int i = 0; i < RELIC_UI_PARTS_LOWER.length; i++) {
            if (lower.contains(RELIC_UI_PARTS_LOWER[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean uiName(String n) {
        if ("x".equals(n) || "y".equals(n) || "lx".equals(n) || "ly".equals(n)
                || "p".equals(n) || "player".equals(n)) {
            return true;
        }
        for (int i = 0; i < UI_PARTS.length; i++) {
            if (n.contains(UI_PARTS[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean isScalarType(Class<?> t) {
        return t.isPrimitive() || t == String.class || t.isEnum()
                || Number.class.isAssignableFrom(t) || t == Boolean.class
                || t == Character.class;
    }

    private static String cardTag(AbstractCard c) {
        if (c == null) {
            return "null";
        }
        return c.cardID + "#" + hash(CardPrint.digestOf(c));
    }

    static String cardModsSummary(AbstractCard c) {
        try {
            Object mods = basemod.helpers.CardModifierManager.modifiers(c);
            if (!(mods instanceof List)) {
                return "";
            }
            List<?> l = (List<?>) mods;
            if (l.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) {
                    sb.append(';');
                }
                sb.append(summarize(l.get(i), 0));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ------------------------------------------------------------------ reflection helpers

    private static void add(StringBuilder sb, String key, String value) {
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append(key).append('=');
        if (value == null) {
            sb.append("null");
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            sb.append(ch == '|' || ch == '\n' || ch == '\r' ? '/' : ch);
        }
    }

    private static void addStatic(StringBuilder sb, String key, String className, String fieldName) {
        Field f = staticField(className, fieldName);
        if (f == null) {
            return;
        }
        Object v;
        try {
            v = f.get(null);
        } catch (Throwable t) {
            return;
        }
        add(sb, key, summarize(v, 0));
    }

    private static void addStaticInt(StringBuilder sb, String key, String className, String fieldName) {
        Field f = staticField(className, fieldName);
        if (f == null) {
            return;
        }
        try {
            Object v = f.get(null);
            add(sb, key, String.valueOf(v));
        } catch (Throwable ignored) {
            // field unreadable; skip
        }
    }

    private static void addPrivateStaticInt(StringBuilder sb, String key, String className,
                                            String fieldName) {
        addStaticInt(sb, key, className, fieldName);
    }

    private static void addStaticIntPair(StringBuilder sb, String key, String className,
                                         String a, String b) {
        Field fa = staticField(className, a);
        Field fb = staticField(className, b);
        if (fa == null && fb == null) {
            return;
        }
        String va = "?";
        String vb = "?";
        try {
            if (fa != null) {
                va = String.valueOf(fa.get(null));
            }
            if (fb != null) {
                vb = String.valueOf(fb.get(null));
            }
        } catch (Throwable ignored) {
            // partial is still useful
        }
        add(sb, key, va + "/" + vb);
    }

    private static int readStaticInt(String className, String fieldName) {
        Field f = staticField(className, fieldName);
        if (f == null) {
            return 0;
        }
        try {
            Object v = f.get(null);
            return v instanceof Number ? ((Number) v).intValue() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String readStaticString(String className, String fieldName) {
        Field f = staticField(className, fieldName);
        if (f == null) {
            return "?";
        }
        try {
            return String.valueOf(f.get(null));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static Object readStatic(String className, String fieldName) {
        Field f = staticField(className, fieldName);
        if (f == null) {
            return null;
        }
        try {
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readInstanceString(Object target, String fieldName) {
        Object v = readInstanceObject(target, fieldName);
        return String.valueOf(v);
    }

    private static Object readInstanceObject(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        try {
            Field f = findInstanceField(target.getClass(), fieldName);
            return f == null ? null : f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findInstanceField(Class<?> c, String name) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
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

    private static Field staticField(String className, String fieldName) {
        String key = className + '#' + fieldName;
        if (STATIC_FIELDS.containsKey(key)) {
            return STATIC_FIELDS.get(key);
        }
        Class<?> k = load(className);
        Field found = null;
        if (k != null) {
            for (Class<?> c = k; c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(fieldName);
                    f.setAccessible(true);
                    found = f;
                    break;
                } catch (NoSuchFieldException ignored) {
                    // keep walking
                } catch (Throwable t) {
                    break;
                }
            }
        }
        STATIC_FIELDS.put(key, found);
        return found;
    }

    private static boolean present(String className) {
        return load(className) != null;
    }

    private static Class<?> load(String className) {
        if (CLASSES.containsKey(className)) {
            return CLASSES.get(className);
        }
        Class<?> k = ModStatics.resolve(className);
        CLASSES.put(className, k);
        return k;
    }

    // ------------------------------------------------------------------ hashing

    private static String hash(String s) {
        long h = 1469598103934665603L;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 1099511628211L;
        }
        return Long.toHexString(h);
    }
}
