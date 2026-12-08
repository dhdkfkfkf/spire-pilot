package spirepilot.venture;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Optional bridge to the STS Metrics mod (PaoPaoYue). That mod keeps a per-card pick-rate cache in
 * process ({@code MetricsMod.cardPickStatCache}); we read it reflectively, so Spire Pilot does not
 * compile against it and keeps working when it is absent.
 *
 * <p>This is an EXTERNAL popularity signal, not our own benchmark. It is exposed at tier L0 on
 * purpose: it may break a tie and explain a pick, but it must never satisfy the auto-pick's L1B
 * requirement. A missing class, a missing cache, a parse failure or too few samples all mean "no
 * data", never a guess.
 */
public final class MetricsBridge {

    /** One card's community statistics. */
    public static final class Stat {
        public final double pickRatePct;
        public final long samples;
        public final int players;

        public Stat(double pickRatePct, long samples, int players) {
            this.pickRatePct = pickRatePct;
            this.samples = samples;
            this.players = players;
        }
    }

    /** Below this many recorded picks the number is too noisy to show. */
    public static final long MIN_SAMPLES = 200L;
    /** Below this many picks the rate may nudge a score, but not dominate it. */
    public static final long MIN_ADVICE_SAMPLES = 1000L;

    /** Test seam: deterministic rates without the external mod. */
    public interface Source {
        Stat stat(String cardId, boolean upgraded);

        boolean available();
    }

    private static Source testSource;
    private static boolean resolved;
    private static long lastAttemptMs;
    private static Object cache;
    private static Method get;
    private static Field pickRate;
    private static Field sampleSize;
    private static Field samplePlayers;

    private MetricsBridge() {
    }

    public static synchronized boolean available() {
        if (testSource != null) {
            return testSource.available();
        }
        resolve();
        return cache != null && get != null;
    }

    /** Gate seam: swap the external cache for deterministic rates; null restores the real one. */
    public static synchronized void setSourceForTest(Source source) {
        testSource = source;
        resolved = false;
        lastAttemptMs = 0L;
        cache = null;
        get = null;
    }

    /** Null when the mod is absent, the card is unknown, or the sample is too small. */
    public static Stat stat(String cardId, boolean upgraded) {
        if (cardId == null) {
            return null;
        }
        if (testSource != null) {
            return testSource.available() ? testSource.stat(cardId, upgraded) : null;
        }
        if (!available()) {
            return null;
        }
        try {
            Object data = get.invoke(cache, cardId, upgraded);
            if (data == null) {
                return null;
            }
            if (pickRate == null) {
                pickRate = data.getClass().getField("pickRate");
                sampleSize = data.getClass().getField("sampleSize");
                samplePlayers = data.getClass().getField("samplePlayers");
            }
            String text = pickRate.get(data) instanceof String
                    ? (String) pickRate.get(data) : null;
            double rate = parsePct(text);
            long samples = ((Number) sampleSize.get(data)).longValue();
            if (rate < 0 || samples < MIN_SAMPLES) {
                return null;
            }
            int players = samplePlayers.get(data) instanceof Number
                    ? ((Number) samplePlayers.get(data)).intValue() : 0;
            return new Stat(rate, samples, players);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static synchronized void resolve() {
        if (resolved) {
            return;
        }
        // Mod load order is not guaranteed. A class/cache that is not there yet may appear a
        // moment later (postInitialize), so retry at most once per second instead of caching a
        // permanent "absent".
        long now = System.currentTimeMillis();
        if (now - lastAttemptMs < 1000L) {
            return;
        }
        lastAttemptMs = now;
        try {
            Class<?> mod = Class.forName("com.github.paopaoyue.metrics.MetricsMod");
            Field field = mod.getField("cardPickStatCache");
            Object value = field.get(null);
            if (value == null) {
                return;
            }
            Method method = value.getClass().getMethod("get", String.class, boolean.class);
            cache = value;
            get = method;
            resolved = true;
        } catch (Throwable ignored) {
            cache = null;
            get = null;
        }
    }

    /**
     * A small score nudge for advice ranking: popular cards get up to +2, rarely-picked ones down
     * to -2. It is intentionally capped below rarity/raw-number differences so it cannot turn a
     * weak card into a pick on popularity alone. Zero when the sample is thin or the mod is absent.
     */
    public static double usageBonus(String cardId, boolean upgraded) {
        Stat s = stat(cardId, upgraded);
        if (s == null || s.samples < MIN_ADVICE_SAMPLES) {
            return 0;
        }
        double bonus = (s.pickRatePct - 35.0) * 0.06;
        return Math.max(-2.0, Math.min(2.0, bonus));
    }

    /** "42.35%" -> 42.35; "0.42" -> 42.0; anything unparseable -> -1. */
    static double parsePct(String text) {
        if (text == null) {
            return -1;
        }
        String s = text.trim().replace(",", "");
        if (s.isEmpty()) {
            return -1;
        }
        boolean percent = s.endsWith("%");
        if (percent) {
            s = s.substring(0, s.length() - 1).trim();
        }
        try {
            double v = Double.parseDouble(s);
            if (!percent && v >= 0 && v <= 1.0) {
                v *= 100.0;
            }
            return v < 0 || v > 100 ? -1 : v;
        } catch (NumberFormatException t) {
            return -1;
        }
    }
}
