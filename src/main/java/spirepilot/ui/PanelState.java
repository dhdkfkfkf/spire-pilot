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

/**
 * Player-persisted panel shape: whether the combat panel is collapsed (收起) and whether the whole
 * overlay is hidden (隐藏).
 *
 * <p>Player report 2026-12-11: both states came back expanded on the next fight, and there was no
 * way to make "hidden" stick. They live in the same {@code settings.txt} as the 收起模式 switch, so
 * a run restart or a new combat reads them back instead of resetting to the defaults.
 *
 * <p>Keys: {@code panelCollapsed=on|off}, {@code panelHidden=on|off}. Missing means the old default
 * (expanded, visible), so an existing settings file behaves exactly as before.
 */
public final class PanelState {

    private static final String COLLAPSED = "panelCollapsed=";
    private static final String HIDDEN = "panelHidden=";
    private static final long CACHE_MS = 1000L;

    private static boolean collapsed;
    private static boolean hidden;
    private static boolean loaded;
    private static long loadedAt;
    /** Test seam: non-null overrides the file (Probe S379). */
    private static Boolean pinnedCollapsed;
    private static Boolean pinnedHidden;

    private PanelState() {
    }

    public static synchronized void pin(Boolean collapsedValue, Boolean hiddenValue) {
        pinnedCollapsed = collapsedValue;
        pinnedHidden = hiddenValue;
    }

    public static synchronized boolean collapsed() {
        if (pinnedCollapsed != null) {
            return pinnedCollapsed.booleanValue();
        }
        refresh();
        return collapsed;
    }

    public static synchronized boolean hidden() {
        if (pinnedHidden != null) {
            return pinnedHidden.booleanValue();
        }
        refresh();
        return hidden;
    }

    public static synchronized void writeCollapsed(boolean value) {
        collapsed = value;
        loaded = true;
        loadedAt = System.currentTimeMillis();
        write(COLLAPSED, value);
    }

    public static synchronized void writeHidden(boolean value) {
        hidden = value;
        loaded = true;
        loadedAt = System.currentTimeMillis();
        write(HIDDEN, value);
    }

    /** Test seam: forget the cache so the next read hits the file. */
    public static synchronized void invalidate() {
        loaded = false;
    }

    private static void refresh() {
        long now = System.currentTimeMillis();
        if (loaded && now - loadedAt < CACHE_MS) {
            return;
        }
        collapsed = false;
        hidden = false;
        try {
            File f = file();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), "UTF-8"));
                try {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(COLLAPSED)) {
                            collapsed = on(line.substring(COLLAPSED.length()));
                        } else if (line.startsWith(HIDDEN)) {
                            hidden = on(line.substring(HIDDEN.length()));
                        }
                    }
                } finally {
                    r.close();
                }
            }
        } catch (Throwable ignored) {
            // a broken settings file must never break the panel
        }
        loaded = true;
        loadedAt = now;
    }

    private static boolean on(String value) {
        return value != null && "on".equalsIgnoreCase(value.trim());
    }

    private static void write(String key, boolean value) {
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
                        if (line.startsWith(key)) {
                            out.add(key + (value ? "on" : "off"));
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
                out.add(key + (value ? "on" : "off"));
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
        } catch (Throwable t) {
            Log.warn("panel state: cannot write settings.txt: " + t);
        }
    }

    private static File file() {
        return new File(spirepilot.SolverMod.dir(), "settings.txt");
    }
}
