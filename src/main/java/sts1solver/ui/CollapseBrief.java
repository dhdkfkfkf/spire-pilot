package sts1solver.ui;

import sts1solver.util.Log;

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
 * What 收起 leaves on screen (player request 2026-11-30, workshop user Firetruck).
 *
 * <p>The request, in the player's words: "保持自动，并且隐藏文本信息，只保留个血量变动文本…就是 2 代
 * 求解器的收起效果". The STS2 solver's collapse hides its route rows and details but keeps the
 * outcome row -- "本局扣血 已 X 预计 Y HP" -- plus the action buttons. Our 收起 only folded the
 * button panel and left the whole route strip on the left (1.1.0, user m07347), which is the exact
 * opposite of what this player wants and exactly what another player asked for back then.
 *
 * <p>So this is a switch, not a new default: {@code 全面} keeps 1.1.0's behaviour (the strip stays
 * while collapsed) and {@code 极简} hides the strip and prints one HP line on the collapsed tab.
 * It is a panel chip, so the player can flip it mid-fight and either camp keeps the behaviour it
 * had.
 *
 * <p>{@code settings.txt} key: {@code collapseBrief=on}. Missing or anything else means 全面, so an
 * existing settings file keeps its behaviour. Read-through with a one-second cache, like
 * {@link sts1solver.mirror.CompatMode}: the panel asks once per drawn frame.
 */
public final class CollapseBrief {

    private static final String KEY = "collapseBrief=";
    private static final long CACHE_MS = 1000L;

    /** Test seam: non-null overrides the file (see Probe S324). */
    private static Boolean pinned;
    private static boolean cached;
    private static boolean loaded;
    private static long cachedAt;

    private CollapseBrief() {
    }

    /** True when 收起 should also fold the left route strip and keep only the HP line. */
    public static boolean brief() {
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

    /** Chip value: the word the player reads on the panel. */
    public static String label() {
        return brief() ? "极简" : "全面";
    }

    /** Called by the panel chip. Writes settings.txt and refreshes the cache at once. */
    public static void toggle() {
        write(!brief());
    }

    /** Test seam: pin the switch; {@code null} returns to reading settings.txt. */
    public static void pin(Boolean value) {
        pinned = value;
    }

    public static void write(boolean brief) {
        cached = brief;
        loaded = true;
        cachedAt = System.currentTimeMillis();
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
                            out.add(KEY + (brief ? "on" : "off"));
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
                out.add(KEY + (brief ? "on" : "off"));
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
            Log.warn("collapse mode: cannot write settings.txt: " + t);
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
                        return "on".equalsIgnoreCase(line.substring(KEY.length()).trim());
                    }
                }
            } finally {
                r.close();
            }
        } catch (Throwable ignored) {
            // a broken settings file must never break the panel
        }
        return false;
    }

    private static File file() {
        return new File(sts1solver.SolverMod.dir(), "settings.txt");
    }
}
