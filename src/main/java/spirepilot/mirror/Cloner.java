package spirepilot.mirror;

import spirepilot.reflect.Instantiator;
import spirepilot.reflect.Reflect;
import spirepilot.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deep-copies an object graph without running any constructor.
 *
 * <p>This is the mechanism the whole project rests on: instead of re-implementing Slay the Spire's
 * cards and monsters (which is how a solver drifts from the game), it copies the real objects and
 * lets the real methods run on the copies.
 *
 * <p>Identity is preserved with a single {@link IdentityHashMap} per copy, so a card that appears in
 * both the hand and an action's captured state stays ONE object in the copy, exactly as in the live
 * graph. Cycles therefore terminate, and cross-root aliasing survives.
 *
 * <p>Arrays are copied element-wise; containers ({@code ArrayList}, {@code HashMap}, libGDX
 * {@code Array}) need no special case because their internal fields are copied like any other
 * object's. Sharing decisions live in {@link ClonePolicy}.
 */
public final class Cloner {

    /**
     * Diagnostic switch (P1-2d-2): true keeps the reflective {@code Array.get/set} array copy. The
     * cost-fork probe flips this to price the two array strategies in one JVM; nothing else sets it.
     */
    public static volatile boolean arrayLegacy = Boolean.getBoolean("spirepilot.clone.legacy");

    /**
     * Every AbstractGameEffect this cloner ever allocated.
     *
     * <p>It should always be empty: effects are SHARED by ClonePolicy, because a
     * constructor-less effect has default fields and rendering one crashes the game
     * (MoveNameEffect with a null message throws inside libGDX). This tag is how VfxGuard can
     * remove ONLY such objects -- an earlier guard inferred it from field values
     * (duration == 0) and deleted 30 REAL effects, because StrikeEffect and DeckPoofEffect
     * legitimately have no duration.
     */
    public static final java.util.Set<Object> EFFECT_CLONES =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());

    /** Deeper than any real card/power graph; a guard against a pathological mod, not a design limit. */
    static final int MAX_DEPTH = 24;

    /**
     * 1.0.6 (C3): how many objects the last fork copied.
     *
     * <p>The identity map is the one structure every fork pays for: it starts at the default size
     * and therefore rehashes (allocating a second, then a third array) two or three times per fork
     * on a real combat graph. Sizing it from the previous fork's own count removes those copies
     * without changing what is copied -- the map only decides how fast a lookup lands. The number is
     * never used as a limit, so a graph that suddenly doubles simply rehashes once.
     */
    private static volatile int expectedObjects = 2048;

    /** Record what one fork copied, so the next identity map starts big enough. */
    public static void observe(int objects) {
        if (objects >= 256) {
            expectedObjects = Math.min(objects, 65536);
        }
    }

    // ---- 1.9 throughput diagnostics: which ROOT FIELD costs the fork ----
    /**
     * Opt-in per-field attribution. Only a probe sets this; the mod never does, so the production
     * loop pays one boolean read per field. When on, every top-level field of a root object records
     * how many objects its subtree copied and how long that took; nested objects are included in
     * their parent field, not counted again.
     */
    public static volatile boolean diagnose;
    private static final java.util.Map<String, long[]> DIAG =
            new java.util.LinkedHashMap<String, long[]>(); // key -> {nanos, objects}
    private static long diagSpineNanos;

    public static synchronized void resetDiagnostics() {
        DIAG.clear();
        diagSpineNanos = 0L;
    }

    /** Top fields by time, plus the time spent in SpineIsolation (which runs after the fields). */
    public static synchronized String reportDiagnostics() {
        java.util.List<java.util.Map.Entry<String, long[]>> list =
                new java.util.ArrayList<java.util.Map.Entry<String, long[]>>(DIAG.entrySet());
        java.util.Collections.sort(list, new java.util.Comparator<java.util.Map.Entry<String, long[]>>() {
            public int compare(java.util.Map.Entry<String, long[]> a,
                               java.util.Map.Entry<String, long[]> b) {
                return Long.compare(b.getValue()[0], a.getValue()[0]);
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < 16; i++) {
            java.util.Map.Entry<String, long[]> e = list.get(i);
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(e.getKey()).append('=')
                    .append(e.getValue()[0] / 1000000L).append("ms/")
                    .append(e.getValue()[1]).append("obj");
        }
        sb.append(" || spine=").append(diagSpineNanos / 1000000L).append("ms");
        return sb.toString();
    }

    private static synchronized void recordField(Class<?> owner, java.lang.reflect.Field f,
                                                 int objects, long nanos) {
        // Group by DECLARING class, so every card subclass's inherited field lands in the same
        // bucket (com.megacrit.cardcrawl.cards.AbstractCard#tags, not Strike_Red#tags).
        String key = f.getDeclaringClass().getName() + '#' + f.getName();
        long[] acc = DIAG.get(key);
        if (acc == null) {
            acc = new long[2];
            DIAG.put(key, acc);
        }
        acc[0] += nanos;
        acc[1] += objects;
    }

    public static int expectedObjects() {
        return expectedObjects;
    }

    /**
     * 1.9: true when this cloner walks a sandbox world (a fork), not the live game. Presentation
     * fields may then be shared with the parent world, which already owns a sandbox copy.
     */
    public boolean sharePresentation;

    /**
     * 1.9b: true when this cloner walks a sandbox fork and may share a READ-ONLY pool with the
     * parent (currently {@code AbstractPlayer.masterDeck}). Capture from the live game leaves this
     * false, so the real deck is always deep-copied. Own switch, own gate.
     */
    public boolean shareReadOnlyPools;

    private final IdentityHashMap<Object, Object> map;

    public Cloner() {
        this(expectedObjects);
    }

    public Cloner(int expected) {
        this.map = new IdentityHashMap<Object, Object>(
                Math.max(64, Math.min(65536, expected)));
    }
    private int objects;
    private int shared;
    private int failures;

    /** Field kinds, so the hot copy loop can use typed getters/setters and skip boxing entirely. */
    static final byte OBJ = 0;
    static final byte BOOL = 1;
    static final byte INT = 2;
    static final byte LONG = 3;
    static final byte FLOAT = 4;
    static final byte DOUBLE = 5;
    static final byte SHORT = 6;
    static final byte BYTE = 7;
    static final byte CHAR = 8;

    /**
     * The copy recipe for one class: its instance fields, whether each one is shared by reference,
     * and each one's primitive kind. Built once per class; a fork copies thousands of objects and
     * would otherwise redo the shareField lookup and the boxing getter/setter for every field.
     */
    static final class Plan {
        final Field[] fields;
        final boolean[] share;
        /** 1.9: fields a FORK may share with its parent sandbox world (card presentation). */
        final boolean[] shareFork;
        /** 1.9b: read-only pools a FORK may share (masterDeck), gated by its own switch. */
        final boolean[] sharePool;
        final byte[] kind;

        Plan(Field[] fields, boolean[] share, boolean[] shareFork, boolean[] sharePool, byte[] kind) {
            this.fields = fields;
            this.share = share;
            this.shareFork = shareFork;
            this.sharePool = sharePool;
            this.kind = kind;
        }
    }

    private static final ClassValue<Plan> PLANS = new ClassValue<Plan>() {
        @Override
        protected Plan computeValue(Class<?> c) {
            List<Field> list = Reflect.instanceFields(c);
            int n = list.size();
            Field[] fields = new Field[n];
            boolean[] share = new boolean[n];
            boolean[] shareFork = new boolean[n];
            boolean[] sharePool = new boolean[n];
            byte[] kind = new byte[n];
            for (int i = 0; i < n; i++) {
                Field f = list.get(i);
                fields[i] = f;
                share[i] = ClonePolicy.shareField(f);
                shareFork[i] = ClonePolicy.shareFieldOnFork(f);
                sharePool[i] = ClonePolicy.shareReadOnlyPool(f);
                kind[i] = kindOf(f.getType());
            }
            return new Plan(fields, share, shareFork, sharePool, kind);
        }
    };

    private static byte kindOf(Class<?> t) {
        if (t == boolean.class) {
            return BOOL;
        }
        if (t == int.class) {
            return INT;
        }
        if (t == long.class) {
            return LONG;
        }
        if (t == float.class) {
            return FLOAT;
        }
        if (t == double.class) {
            return DOUBLE;
        }
        if (t == short.class) {
            return SHORT;
        }
        if (t == byte.class) {
            return BYTE;
        }
        if (t == char.class) {
            return CHAR;
        }
        return OBJ;
    }

    /**
     * Diagnostic switch (P1-2d-2): true restores the pre-optimisation copy loop, which read every
     * field through the boxed {@code Field.get}/{@code set}. Only the cost-fork probe flips it.
     */
    public static volatile boolean fieldLegacy = Boolean.getBoolean("spirepilot.clone.legacy");
    public int objects() {
        return objects;
    }

    public int shared() {
        return shared;
    }

    public int failures() {
        return failures;
    }

    public IdentityHashMap<Object, Object> identity() {
        return map;
    }

    @SuppressWarnings("unchecked")
    public <T> T copy(T root) {
        return (T) walk(root, 0);
    }

    private Object walk(Object o, int depth) {
        if (o == null) {
            return null;
        }
        Class<?> c = o.getClass();
        if (c.isPrimitive() || ClonePolicy.share(o, c)) {
            shared++;
            return o;
        }
        Object got = map.get(o);
        if (got != null) {
            return got;
        }
        // A plain java.util.Random is copied by POSITION IN ITS STREAM, not field by field, because
        // field-by-field silently shared the stream: the seed lives in an AtomicLong (Java 8:
        // Random.seed), ClonePolicy shares java.util.concurrent.* by reference, and the copy
        // therefore pointed at the LIVE AtomicLong. Every simulated draw then advanced the real
        // game's RNG -- a search on one node changed the numbers the player's next card would roll --
        // and two sibling forks shared one stream, so "the same action" scored differently depending
        // on which node was evaluated first. Serialization is the only position-preserving copy that
        // works on both the bundled Java 8 and a modern JVM (java.util is not open to reflection).
        if (c == java.util.Random.class) {
            Object snapshot = copyRandomState((java.util.Random) o);
            if (snapshot != null) {
                map.put(o, snapshot);
                objects++;
                return snapshot;
            }
        }
        if (depth > MAX_DEPTH) {
            failures++;
            return o;
        }
        if (c.isArray()) {
            return copyArray(o, c, depth);
        }
        if (ClonePolicy.denyRecurse(c)) {
            shared++;
            return o;
        }
        Object copy;
        try {
            copy = Instantiator.allocate(c);
        } catch (Throwable t) {
            failures++;
            if (failures < 20) {
                Log.warn("clone: cannot allocate " + c.getName() + " (" + t.getMessage() + "), sharing");
            }
            return o;
        }
        map.put(o, copy);
        objects++;
        if (copy instanceof com.megacrit.cardcrawl.vfx.AbstractGameEffect) {
            EFFECT_CLONES.add(copy);
            if (EFFECT_CLONES.size() < 10) {
                Log.warn("clone: an EFFECT was copied (" + c.getName()
                        + "); effects must be shared -- VfxGuard will drop it");
            }
        }
        if (fieldLegacy) {
            List<Field> fields = Reflect.instanceFields(c);
            for (int i = 0; i < fields.size(); i++) {
                Field f = fields.get(i);
                Object v;
                try {
                    v = f.get(o);
                } catch (Throwable t) {
                    continue;
                }
                boolean sharedNow = sharePresentation
                        ? ClonePolicy.shareFieldOnFork(f) : ClonePolicy.shareField(f);
                if (!sharedNow && shareReadOnlyPools) {
                    sharedNow = ClonePolicy.shareReadOnlyPool(f);
                }
                if (sharedNow) {
                    try {
                        f.set(copy, v);
                    } catch (Throwable t) {
                        failures++;
                    }
                    continue;
                }
                Object cv = walk(v, depth + 1);
                try {
                    f.set(copy, cv);
                } catch (Throwable t) {
                    failures++;
                }
            }
            // B192 round 5 (upstream 1.0.4): the spine fields were just copied as SHARED references
            // (ClonePolicy keeps the whole com.esotericsoftware.spine package), so the clone would
            // advance the live game's animation clock and pose. Give the clone its own.
            if (copy instanceof com.megacrit.cardcrawl.core.AbstractCreature) {
                long ts = diagnose ? System.nanoTime() : 0L;
                SpineIsolation.isolate((com.megacrit.cardcrawl.core.AbstractCreature) copy);
                if (diagnose) {
                    diagSpineNanos += System.nanoTime() - ts;
                }
            }
            rebuildHashes(copy);
            return copy;
        }
        Plan plan = PLANS.get(c);
        Field[] fs = plan.fields;
        for (int i = 0; i < fs.length; i++) {
            Field f = fs[i];
            try {
                // Primitives are copied with typed getters/setters. Reading them through Field.get
                // allocates a box for every int/boolean/float on every fork -- thousands of short-
                // lived objects per node, and the value is written straight back anyway.
                switch (plan.kind[i]) {
                    case OBJ: {
                        Object v = f.get(o);
                        if (plan.share[i] || (sharePresentation && plan.shareFork[i])
                                || (shareReadOnlyPools && plan.sharePool[i])) {
                            f.set(copy, v);
                        } else {
                            // ALWAYS write, even when the copy walk returns the same reference: a
                            // skipped write leaves a null/zero behind, which produced a player with
                            // 0/0 HP and empty piles whose digest looked almost right.
                            // Roots at any depth 1 attribution; card fields at ANY depth, because a
                            // card sits under player#masterDeck#group and would otherwise be invisible.
                            boolean rec = diagnose && (depth == 0
                                    || o instanceof com.megacrit.cardcrawl.cards.AbstractCard);
                            long t0 = rec ? System.nanoTime() : 0L;
                            int o0 = rec ? objects : 0;
                            Object cv = walk(v, depth + 1);
                            if (rec) {
                                recordField(c, f, objects - o0, System.nanoTime() - t0);
                            }
                            f.set(copy, cv);
                        }
                        break;
                    }
                    case BOOL:
                        f.setBoolean(copy, f.getBoolean(o));
                        break;
                    case INT:
                        f.setInt(copy, f.getInt(o));
                        break;
                    case LONG:
                        f.setLong(copy, f.getLong(o));
                        break;
                    case FLOAT:
                        f.setFloat(copy, f.getFloat(o));
                        break;
                    case DOUBLE:
                        f.setDouble(copy, f.getDouble(o));
                        break;
                    case SHORT:
                        f.setShort(copy, f.getShort(o));
                        break;
                    case BYTE:
                        f.setByte(copy, f.getByte(o));
                        break;
                    default:
                        f.setChar(copy, f.getChar(o));
                        break;
                }
            } catch (Throwable t) {
                failures++;
                if (failures < 20) {
                    Log.warn("clone: cannot copy " + c.getName() + "." + f.getName() + ": " + t);
                }
            }
        }
        // B192 round 5 (upstream 1.0.4): same as the reflective path above -- a cloned creature
        // must own its Skeleton and AnimationState, not share the live game's.
        if (copy instanceof com.megacrit.cardcrawl.core.AbstractCreature) {
            long ts = diagnose ? System.nanoTime() : 0L;
            SpineIsolation.isolate((com.megacrit.cardcrawl.core.AbstractCreature) copy);
            if (diagnose) {
                diagSpineNanos += System.nanoTime() - ts;
            }
        }
        rebuildHashes(copy);
        return copy;
    }

    /**
     * A HashSet/HashMap caches each key's hash in its table. The clone's keys are new objects, so an
     * AbstractCard (default identity hashCode) keeps the OLD hash in the copied table and
     * contains/get now miss. Re-insert the cloned elements so every hash is recomputed by the
     * container itself. IdentityHashMap is harmless to re-put; immutable views fail and are logged.
     */
    private void rebuildHashes(Object copy) {
        try {
            // Only the concrete hash containers own a table of cached hashes. A view such as
            // HashMap$KeySet delegates to its backing map: calling clear() on it empties the CLONED
            // map and addAll() then throws UnsupportedOperationException, leaving that map empty.
            // The backing HashMap is rebuilt on its own when the cloner reaches it.
            if (copy instanceof java.util.Set) {
                Class<?> k = copy.getClass();
                if (k != java.util.HashSet.class && k != java.util.LinkedHashSet.class) {
                    return;
                }
                java.util.List<Object> elems = new java.util.ArrayList<Object>(
                        ((java.util.Set<?>) copy).size());
                for (Object e : (java.util.Set<?>) copy) {
                    elems.add(e);
                }
                java.util.Set<Object> set = (java.util.Set<Object>) copy;
                set.clear();
                set.addAll(elems);
            } else if (copy instanceof java.util.Map) {
                Class<?> k = copy.getClass();
                if (k != java.util.HashMap.class && k != java.util.LinkedHashMap.class) {
                    return;
                }
                java.util.List<java.util.Map.Entry<Object, Object>> entries =
                        new java.util.ArrayList<java.util.Map.Entry<Object, Object>>(
                                ((java.util.Map<?, ?>) copy).size());
                for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) copy).entrySet()) {
                    entries.add(new java.util.AbstractMap.SimpleImmutableEntry<Object, Object>(
                            e.getKey(), e.getValue()));
                }
                java.util.Map<Object, Object> map = (java.util.Map<Object, Object>) copy;
                map.clear();
                for (java.util.Map.Entry<Object, Object> e : entries) {
                    map.put(e.getKey(), e.getValue());
                }
            }
        } catch (Throwable t) {
            failures++;
            if (failures < 20) {
                Log.warn("clone: cannot rebuild hashes of " + copy.getClass().getName() + ": " + t);
            }
        }
    }

    /** A {@link java.util.Random} sitting at the same position in its stream, or null. */
    private static Object copyRandomState(java.util.Random r) {
        try {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(256);
            java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(bytes);
            out.writeObject(r);
            out.close();
            java.io.ObjectInputStream in = new java.io.ObjectInputStream(
                    new java.io.ByteArrayInputStream(bytes.toByteArray()));
            Object copy = in.readObject();
            in.close();
            return copy;
        } catch (Throwable t) {
            // A random that cannot be position-copied is still usable if it is shared; say so once
            // instead of pretending the streams are independent.
            Log.warnEvery("clone-random", 30000L,
                    "cannot copy a java.util.Random by stream position (" + t + "); "
                            + "sandbox draws will advance the live stream");
            return null;
        }
    }

    private Object copyArray(Object o, Class<?> c, int depth) {
        Class<?> comp = c.getComponentType();
        int len = Array.getLength(o);
        Object copy = Array.newInstance(comp, len);
        map.put(o, copy);
        objects++;
        if (comp.isPrimitive()) {
            System.arraycopy(o, 0, copy, 0, len);
            return copy;
        }
        // Reference arrays are read and written as Object[] instead of through Array.get/set. Every
        // Java reference-array type is an Object[] subtype, so the cast is always legal, and plain
        // indexing is a handful of instructions where Array.get/set are reflective calls with type
        // checks -- stack sampling put them at ~60% of the whole fork cost (P1-2d-2).
        if (arrayLegacy) {
            for (int i = 0; i < len; i++) {
                Array.set(copy, i, walk(Array.get(o, i), depth + 1));
            }
            return copy;
        }
        Object[] src = (Object[]) o;
        Object[] dst = (Object[]) copy;
        for (int i = 0; i < len; i++) {
            // Unconditional, for the same reason as the field loop: a shared element (Byte, String,
            // Texture) would otherwise leave a null hole in the copy. A monster's moveHistory is
            // ArrayList<Byte>, and "[null]" is not a subtle difference -- the monster AI NPEs on it.
            dst[i] = walk(src[i], depth + 1);
        }
        return copy;
    }

    /** True when {@code a} and {@code b} are the same object or both null. */
    static boolean same(Object a, Object b) {
        return a == b;
    }

    @SuppressWarnings("unused")
    private static boolean isContainer(Object o) {
        return o instanceof List || o instanceof Map;
    }
}