package spirepilot.ui;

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
 * Long-lived convenience switch: start the existing autoplay flow automatically when a new combat
 * becomes stable.
 *
 * <p>This is only a trigger preference. It never changes the solver, the selected auto mode
 * (半自动/全自动) or the existing 自动出牌 button semantics. Missing/corrupt/unknown values mean off,
 * so an old settings.txt without the key keeps the old manual workflow.
 *
 * <p>{@code settings.txt} key: {@code autoStartOnCombat=off|on}.
 */
public final class AutoStart {

    private static final String KEY = "autoStartOnCombat=";
    private static final long CACHE_MS = 1000L;

    /** Test seam: non-null overrides the file. */
    private static Boolean pinned;
    private static boolean cached;
    private static boolean loaded;
    private static long cachedAt;

    private AutoStart() {
    }

    public static synchronized boolean enabled() {
        if (pinned != null) {
            return pinned.booleanValue();
        }
        long now = System.currentTimeMillis();
        if (!loaded || now - cachedAt >= CACHE_MS) {
            cached = read();
            loaded = true;
            cachedAt = now;
        }
        return cached;
    }

    /** Explicit text for the popup; never relies on colour alone. */
    public static String stateLabel() {
        return enabled() ? "开" : "关";
    }

    public static String label() {
        return "开战自动启动：" + stateLabel();
    }

    public static void toggle() {
        write(!enabled());
    }

    /** Test seam: pin the switch; {@code null} returns to reading settings.txt. */
    public static synchronized void pin(Boolean value) {
        pinned = value;
        loaded = false;
        cachedAt = 0L;
    }

    /** Writes the key, preserving every other line. Takes effect immediately. */
    public static synchronized void write(boolean on) {
        List<String> out = new ArrayList<String>();
        boolean saw = false;
        try {
            File f = file();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), "UTF-8"));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(KEY)) {
                            out.add(KEY + (on ? "on" : "off"));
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
                out.add(KEY + (on ? "on" : "off"));
            }
            PrintWriter w = new PrintWriter(new OutputStreamWriter(
                    new FileOutputStream(f), "UTF-8"));
            try {
                for (int i = 0; i < out.size(); i++) {
                    w.println(out.get(i));
                }
            } finally {
                w.close();
            }
            cached = on;
            loaded = true;
            cachedAt = System.currentTimeMillis();
            pinned = null;
            Log.info("auto start: " + label());
        } catch (Throwable t) {
            Log.warn("auto start: cannot write settings.txt: " + t);
        }
    }

    private static boolean read() {
        try {
            File f = file();
            if (!f.isFile()) {
                return false;
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith(KEY)) {
                        return parse(line.substring(KEY.length()));
                    }
                }
            } finally {
                r.close();
            }
        } catch (Throwable ignored) {
            // a broken settings file must never break the game
        }
        return false;
    }

    private static boolean parse(String value) {
        String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if ("on".equals(v) || "true".equals(v) || "yes".equals(v)
                || "1".equals(v) || "\u5f00".equals(v)) {
            return true;
        }
        return false;
    }

    private static File file() {
        return new File(spirepilot.SolverMod.dir(), "settings.txt");
    }
}
