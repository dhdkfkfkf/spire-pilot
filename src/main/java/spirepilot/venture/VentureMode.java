package spirepilot.venture;

import spirepilot.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 2.0 switch: the out-of-combat advisor (card-reward and map hints, plus their telemetry).
 *
 * <p>Default is ON. {@code settings.txt} key {@code venture=off} turns Spire Pilot back into a
 * PURE in-combat solver: no advice band outside a fight, no venture telemetry, no benchmark table
 * lookup. Combat solving/execution and the config screen itself are untouched.
 */
public final class VentureMode {

    static final String KEY = "venture=";
    static final String KEY_AUTO = "ventureAuto=";
    private static final long CACHE_MS = 1000L;

    /** Test seam: non-null overrides the file. */
    private static Boolean pinned;
    private static Boolean pinnedAuto;
    private static boolean cached = true;
    private static boolean cachedAuto;
    private static boolean cachedLoaded;
    private static long cachedAt;

    private VentureMode() {
    }

    public static boolean enabled() {
        if (pinned != null) {
            return pinned.booleanValue();
        }
        refresh();
        return cached;
    }

    /**
     * P3: may the advisor take a card by itself? Default OFF, and it is a separate switch from
     * showing advice: a player who wants hints may still want every pick in their own hands.
     */
    public static boolean auto() {
        if (pinnedAuto != null) {
            return pinnedAuto.booleanValue();
        }
        refresh();
        return cachedAuto;
    }

    private static void refresh() {
        long now = System.currentTimeMillis();
        if (cachedLoaded && now - cachedAt < CACHE_MS) {
            return;
        }
        boolean on = true;
        boolean auto = false;
        try {
            File f = file();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), "UTF-8"));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(KEY_AUTO)) {
                            auto = parse(line.substring(KEY_AUTO.length()), false);
                        } else if (line.startsWith(KEY)) {
                            on = parse(line.substring(KEY.length()), true);
                        }
                    }
                } finally {
                    r.close();
                }
            }
        } catch (Throwable ignored) {
            // a broken settings file must never break the advice surface
        }
        cached = on;
        cachedAuto = auto;
        cachedLoaded = true;
        cachedAt = now;
    }

    private static boolean parse(String value, boolean fallback) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return fallback;
        }
        if ("off".equals(v) || "no".equals(v) || "false".equals(v)
                || "0".equals(v) || "\u5173".equals(v)) {
            return false;
        }
        return true;
    }

    /** Writes the advice key, preserving every other line. Takes effect immediately. */
    public static synchronized void write(boolean on) {
        writeKey(KEY, on);
        cached = on;
        Log.info("venture advice: " + label());
    }

    /** Writes the auto-pick key; the advice switch and the auto switch stay independent. */
    public static synchronized void writeAuto(boolean on) {
        writeKey(KEY_AUTO, on);
        cachedAuto = on;
        Log.info("venture auto-pick: " + (on ? "开" : "关"));
    }

    private static void writeKey(String key, boolean on) {
        List<String> out = new ArrayList<String>();
        boolean saw = false;
        try {
            if (file().isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(file()), "UTF-8"));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(key)) {
                            out.add(key + (on ? "on" : "off"));
                            saw = true;
                        } else {
                            out.add(line);
                        }
                    }
                } finally {
                    r.close();
                }
            }
            if (!saw) {
                out.add(key + (on ? "on" : "off"));
            }
            PrintWriter w = new PrintWriter(new OutputStreamWriter(
                    new FileOutputStream(file()), "UTF-8"));
            try {
                for (int i = 0; i < out.size(); i++) {
                    w.println(out.get(i));
                }
            } finally {
                w.close();
            }
            cachedLoaded = false;
            cachedAt = 0L;
            pinned = null;
        } catch (Throwable t) {
            Log.warn("venture advice: cannot write settings.txt: " + t);
        }
    }

    public static String label() {
        return enabled() ? "开（显示卡牌奖励/地图建议）" : "关（纯战斗内求解：战斗外无建议/无遥测）";
    }

    public static String autoLabel() {
        return auto() ? "开（仅 L1B 证据且区间更省血时自动拿）" : "关（每张牌都由你点击）";
    }

    /** Test seam: pin the switch; {@code null} returns to reading settings.txt. */
    public static void setForTest(Boolean on) {
        pinned = on;
        cachedLoaded = false;
        cachedAt = 0L;
    }

    /** Test seam for the auto switch. */
    public static void setAutoForTest(Boolean on) {
        pinnedAuto = on;
        cachedLoaded = false;
        cachedAt = 0L;
    }

    private static File file() {
        return new File(spirepilot.SolverMod.dir(), "settings.txt");
    }
}
