package spirepilot.mirror;

import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import spirepilot.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Read-only view of VUPShionMod (紫音 / ShionMod) combat state that lives outside vanilla powers:
 *
 * <ul>
 *   <li>the player's {@code FinFunnelManager} SpireField (funnel levels / combat effects / selected
 *       funnel) — its level directly changes damage, block and powers applied;</li>
 *   <li>the static {@code CharPanels} manager, whose panels hold per-fight counters (for example
 *       the Shion fin-funnel charge that triggers extra effects at 16).</li>
 * </ul>
 *
 * <p>The mirror copies these objects per world (the SpireField travels with the player clone; the
 * static panel manager is in {@link Statics#MOD_CLONES}). This bridge only exposes a compact digest
 * for the transposition key, so two branches that differ only in a hidden charge/level cannot merge.
 * It is byte-empty when ShionMod is not loaded or the player is not one of its characters.
 */
public final class ShionBridge {

    private static boolean loaded;
    private static boolean ready;

    private static Class<?> addFieldsClass;
    private static Class<?> panelPatchesClass;
    private static Field finFunnelSpireField;
    private static Field chargeHelperSpireField;
    private static Field chargeHelperCountField;
    private static Field panelManagerField;
    private static Method spireGet;

    private static Field managerFunnelListField;
    private static Field managerSelectedField;
    private static Field funnelIdField;
    private static Field funnelLevelField;
    private static Field funnelLevelCombatField;
    private static Field funnelEffectField;
    private static Field funnelMinamiField;

    private static Field panelMapField;

    private ShionBridge() {
    }

    private static boolean load() {
        if (loaded) {
            return ready;
        }
        loaded = true;
        try {
            if (ModStatics.resolve("VUPShionMod.patches.CharPanelPatches") == null) {
                return false;
            }
            addFieldsClass = Class.forName(
                    "VUPShionMod.patches.AbstractPlayerPatches$AddFields");
            panelPatchesClass = Class.forName("VUPShionMod.patches.CharPanelPatches");
            finFunnelSpireField = addFieldsClass.getField("finFunnelManager");
            chargeHelperSpireField = addFieldsClass.getField("chargeHelper");
            Class<?> chargeClass = Class.forName("VUPShionMod.helpers.ChargeHelper");
            chargeHelperCountField = chargeClass.getDeclaredField("count");
            chargeHelperCountField.setAccessible(true);
            panelManagerField = panelPatchesClass.getField("charPanelManager");
            spireGet = Class.forName("com.evacipated.cardcrawl.modthespire.lib.SpireField")
                    .getMethod("get", Object.class);
            Class<?> managerClass = Class.forName("VUPShionMod.finfunnels.FinFunnelManager");
            managerFunnelListField = managerClass.getField("finFunnelList");
            managerSelectedField = managerClass.getField("selectedFinFunnel");
            Class<?> funnelClass = Class.forName("VUPShionMod.finfunnels.AbstractFinFunnel");
            funnelIdField = funnelClass.getField("id");
            funnelLevelField = funnelClass.getField("level");
            funnelLevelCombatField = funnelClass.getField("levelForCombat");
            funnelEffectField = funnelClass.getField("effect");
            funnelMinamiField = funnelClass.getField("isMinami");
            Class<?> panelsClass = Class.forName("VUPShionMod.ui.CharPanel.CharPanelManager");
            panelMapField = panelsClass.getDeclaredField("panelMap");
            panelMapField.setAccessible(true);
            ready = true;
            Log.info("shion bridge: combat panel/fin-funnel digest ready");
        } catch (Throwable t) {
            ready = false;
            Log.warn("shion bridge unavailable: " + t);
        }
        return ready;
    }

    public static String digest() {
        if (!load()) {
            return "";
        }
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || !p.getClass().getName().startsWith("VUPShionMod.")) {
                return "";
            }
            StringBuilder sb = new StringBuilder(64);
            Object manager = null;
            Object holder = finFunnelSpireField.get(null);
            if (holder != null) {
                manager = spireGet.invoke(holder, p);
            }
            if (manager != null) {
                Object list = managerFunnelListField.get(manager);
                if (list instanceof List) {
                    List<?> funnels = (List<?>) list;
                    for (int i = 0; i < funnels.size(); i++) {
                        Object f = funnels.get(i);
                        if (f == null) {
                            sb.append("-;");
                            continue;
                        }
                        if (i > 0) {
                            sb.append(',');
                        }
                        sb.append(String.valueOf(funnelIdField.get(f))).append(':')
                                .append(funnelLevelField.getInt(f)).append(':')
                                .append(funnelLevelCombatField.getInt(f)).append(':')
                                .append(funnelEffectField.getInt(f)).append(':')
                                .append(funnelMinamiField.getBoolean(f) ? '1' : '0');
                    }
                    Object selected = managerSelectedField.get(manager);
                    sb.append("/");
                    sb.append(selected == null ? "-" : String.valueOf(funnelIdField.get(selected)));
                }
            } else {
                sb.append("-");
            }
            sb.append("/ch=");
            try {
                Object holder2 = chargeHelperSpireField.get(null);
                Object charge = holder2 == null ? null : spireGet.invoke(holder2, p);
                if (charge != null) {
                    sb.append(chargeHelperCountField.getInt(charge));
                } else {
                    sb.append('-');
                }
            } catch (Throwable ignored) {
                sb.append('-');
            }
            sb.append('/');
            Object panelManager = panelManagerField.get(null);
            Object panelMap = panelManager == null ? null : panelMapField.get(panelManager);
            if (panelMap instanceof Map) {
                List<String> panels = new ArrayList<String>();
                for (Object value : ((Map<?, ?>) panelMap).values()) {
                    if (value == null) {
                        continue;
                    }
                    panels.add(panelState(value));
                }
                Collections.sort(panels);
                for (int i = 0; i < panels.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(panels.get(i));
                }
            } else {
                sb.append("-");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String panelState(Object panel) {
        String cls = panel.getClass().getSimpleName();
        StringBuilder sb = new StringBuilder(cls);
        if ("FinFunnelCharge".equals(cls)) {
            appendInt(sb, panel, "count");
        } else if ("WingShield".equals(cls)) {
            appendInt(sb, panel, "count");
            appendInt(sb, panel, "maxCount");
            appendInt(sb, panel, "refundCharge");
            appendInt(sb, panel, "damageReceived");
            appendInt(sb, panel, "shieldDamageReduce");
            appendInt(sb, panel, "shieldDamageReduceCombat");
        } else if ("SansMeter".equals(cls)) {
            appendInt(sb, panel, "amount");
            appendInt(sb, panel, "amount_MAX");
        } else if ("SwardCharge".equals(cls)) {
            appendInt(sb, panel, "count");
            appendInt(sb, panel, "upgradeCount");
            appendInt(sb, panel, "magiamCount");
            appendInt(sb, panel, "comboTriggerCounter");
            appendBool(sb, panel, "comboTrigger");
            appendObject(sb, panel, "cardsPlayed");
        } else if ("TenkoPanel".equals(cls)) {
            appendInt(sb, panel, "spL");
            appendInt(sb, panel, "spR");
            appendInt(sb, panel, "spLess");
            appendInt(sb, panel, "spLoseSum");
            appendInt(sb, panel, "mp");
            appendBool(sb, panel, "gettingTenkoStance");
        } else if ("ShotDistancePanel".equals(cls)) {
            appendInt(sb, panel, "amount");
            appendInt(sb, panel, "amountMax");
            appendInt(sb, panel, "amountMaxThisCombat");
        } else if ("StarDustPanel".equals(cls)) {
            appendInt(sb, panel, "amount");
            appendInt(sb, panel, "amountMax");
            appendInt(sb, panel, "amountCount");
            appendBool(sb, panel, "addingMod");
        } else if ("CriticalShotPanel".equals(cls)) {
            appendBool(sb, panel, "isCritical");
            appendObject(sb, panel, "baseCriticalRate");
            appendObject(sb, panel, "criticalRateForTurn");
            appendObject(sb, panel, "baseCriticalDamageRate");
            appendObject(sb, panel, "criticalDamageRateForCombat");
        }
        return sb.toString();
    }

    private static void appendInt(StringBuilder sb, Object target, String name) {
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) {
                sb.append(';').append(name).append('=').append(f.getInt(target));
            }
        } catch (Throwable ignored) {
            // optional field on an older build
        }
    }

    private static void appendBool(StringBuilder sb, Object target, String name) {
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) {
                sb.append(';').append(name).append('=').append(f.getBoolean(target) ? '1' : '0');
            }
        } catch (Throwable ignored) {
            // optional field on an older build
        }
    }

    private static void appendObject(StringBuilder sb, Object target, String name) {
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) {
                Object v = f.get(target);
                sb.append(';').append(name).append('=');
                if (v instanceof List) {
                    List<?> l = (List<?>) v;
                    sb.append('[');
                    for (int i = 0; i < l.size(); i++) {
                        if (i > 0) {
                            sb.append(',');
                        }
                        sb.append(String.valueOf(l.get(i)));
                    }
                    sb.append(']');
                } else {
                    sb.append(String.valueOf(v));
                }
            }
        } catch (Throwable ignored) {
            // optional field on an older build
        }
    }

    private static Field findField(Class<?> owner, String name) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // keep walking
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ clickable relics

    private static final Map<Class<?>, Method> CAN_RIGHT_CLICK =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Method> ON_RIGHT_CLICK =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Method>();
    private static final Method NO_METHOD;

    static {
        Method none = null;
        try {
            none = ShionBridge.class.getDeclaredMethod("noRightClick");
        } catch (Throwable ignored) {
            // cannot happen; keeps the map sentinel non-null
        }
        NO_METHOD = none;
    }

    private static void noRightClick() {
    }

    /**
     * Clickable relics whose right-click opens a second custom screen (MagiaSword's
     * CombineCardScreen / WangChuan grid screens) that the solver does not yet model. They are not offered as actions rather
     * than feeding an unanswerable screen into the search; their passive effects still work.
     */
    private static final java.util.Set<String> RIGHT_CLICK_CUSTOM_SCREEN =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "MagiaSwordSakura", "MagiaSwordSakuraSong",
                    "MagicSwordFour", "MagicSwordFourBoss"));

    private static Method clickMethod(Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method canRightClick(Class<?> cls) {
        Method m = CAN_RIGHT_CLICK.get(cls);
        if (m == null) {
            m = clickMethod(cls, "canRightClick");
            CAN_RIGHT_CLICK.put(cls, m == null ? NO_METHOD : m);
        }
        return m == NO_METHOD ? null : m;
    }

    private static Method onRightClick(Class<?> cls) {
        Method m = ON_RIGHT_CLICK.get(cls);
        if (m == null) {
            m = clickMethod(cls, "onRightClick");
            ON_RIGHT_CLICK.put(cls, m == null ? NO_METHOD : m);
        }
        return m == NO_METHOD ? null : m;
    }

    /**
     * ShionMod relics whose right-click action is legal right now, as {label, relicId} pairs.
     * Only relics owned by the ShionMod player are considered, and only when the mod's own
     * {@code canRightClick()} agrees. Read-only: no action is queued here.
     */
    public static List<String[]> clickableRelics() {
        List<String[]> out = new ArrayList<String[]>();
        if (!load()) {
            return out;
        }
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || p.relics == null
                    || !p.getClass().getName().startsWith("VUPShionMod.")) {
                return out;
            }
            for (int i = 0; i < p.relics.size(); i++) {
                com.megacrit.cardcrawl.relics.AbstractRelic r = p.relics.get(i);
                if (r == null || !r.getClass().getName().startsWith("VUPShionMod.relics.")
                        || RIGHT_CLICK_CUSTOM_SCREEN.contains(r.getClass().getSimpleName())) {
                    continue;
                }
                Method can = canRightClick(r.getClass());
                if (can == null) {
                    continue;
                }
                Object ok = can.invoke(r);
                if (ok instanceof Boolean && ((Boolean) ok).booleanValue()) {
                    String name = r.name == null || r.name.isEmpty() ? r.relicId : r.name;
                    out.add(new String[]{name + "（右键）", r.relicId});
                }
            }
        } catch (Throwable t) {
            Log.warnEvery("shion-relic-list", 10000L, "shion clickable relic scan failed: " + t);
        }
        return out;
    }

    /** Queue one ShionMod relic's own right-click effect through its {@code onRightClick()}. */
    public static boolean clickRelic(String relicId) {
        if (!load() || relicId == null || relicId.isEmpty()) {
            return false;
        }
        try {
            AbstractPlayer p = AbstractDungeon.player;
            if (p == null || p.relics == null) {
                return false;
            }
            for (int i = 0; i < p.relics.size(); i++) {
                com.megacrit.cardcrawl.relics.AbstractRelic r = p.relics.get(i);
                if (r == null || !relicId.equals(r.relicId)
                        || !r.getClass().getName().startsWith("VUPShionMod.relics.")
                        || RIGHT_CLICK_CUSTOM_SCREEN.contains(r.getClass().getSimpleName())) {
                    continue;
                }
                Method can = canRightClick(r.getClass());
                Method on = onRightClick(r.getClass());
                if (can == null || on == null) {
                    return false;
                }
                Object ok = can.invoke(r);
                if (!(ok instanceof Boolean) || !((Boolean) ok).booleanValue()) {
                    return false;
                }
                on.invoke(r);
                return true;
            }
        } catch (Throwable t) {
            Log.warnEvery("shion-relic-click", 10000L, "shion relic click failed: " + t);
        }
        return false;
    }
}
