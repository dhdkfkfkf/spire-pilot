package spirepilot.ui;

import basemod.BaseMod;
import basemod.ModLabel;
import basemod.ModLabeledToggleButton;
import basemod.ModPanel;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.megacrit.cardcrawl.core.Settings;
import com.megacrit.cardcrawl.helpers.FontHelper;
import spirepilot.mirror.CompatMode;
import spirepilot.mirror.HookQuiet;
import spirepilot.mirror.ScreenAssist;
import spirepilot.util.Log;
import spirepilot.venture.VentureMode;

/**
 * The mod's config screen: main menu → Mods → Spire Pilot → Config.
 *
 * <p>Since 1.6.8 the screen has two independent switches, each with its cost written next to it in
 * player language: the 15 combat events and the 6 events outside combat. The default is the
 * pre-1.6.7 behaviour (sandbox hooks run, so mod hook effects are part of the plan); a switch
 * isolates that group inside a sandbox window so a buggy listener there cannot freeze the game.
 * The copy says which group freezes usually come from, because the known hang is a combat event.
 *
 * <p>B200 adds a third section: an off-plan picker that autopilot would otherwise stop on is
 * answered from a short search rooted at that screen. It defaults ON (user 2026-11-21). The real
 * cost is one automated, irreversible pick that may be worse than the player's own, so the copy
 * names that cost instead of only the wait.
 */
public final class ModConfig {

    private static ModPanel panel;
    private static ModLabeledToggleButton combatToggle;
    private static ModLabeledToggleButton otherToggle;
    private static ModLabeledToggleButton screenToggle;
    private static ModLabeledToggleButton ventureToggle;
    private static ModLabeledToggleButton cardAutoToggle;

    private ModConfig() {
    }

    public static void install() {
        try {
            ModPanel p = new ModPanel();
            float x = 330f;
            label(p, "Spire Pilot — 战斗模拟设置", x, 812f, FontHelper.charTitleFont,
                    Settings.CREAM_COLOR);

            float y = 764f;
            label(p, "计算时，Spire Pilot 会在后台把这场战斗模拟一遍。", x, y);
            y -= 34f;
            label(p, "模拟里也会真的抽牌、受伤、喝药；游戏会照常通知其它 mod，就像你在亲手打。", x, y);
            y -= 34f;
            label(p, "有的 mod 收到通知后会卡住不返回，游戏也跟着卡死：计算一直转，点什么都没反应。", x, y);
            y -= 34f;
            label(p, "下面两个开关决定模拟时哪些通知不再发出去。全不勾 = 和以前完全一样。", x, y);
            y -= 34f;
            label(p, "代价：被跳过的通知里，mod 做的事不算进路线，带 mod 的战斗只当参考。", x, y);
            y -= 34f;
            label(p, "改完立即生效，不用重启游戏。", x, y);

            label(p, "兼容实验模式（两个开关，可分别勾选）", x, 556f,
                    FontHelper.charDescFont, Settings.GOLD_COLOR);

            ModLabeledToggleButton combat = toggle(p,
                    "模拟时不发战斗事件（抽牌、伤害、状态、药水等 "
                            + HookQuiet.COMBAT_METHODS + " 项）",
                    x, 510f, CompatMode.combat(),
                    new java.util.function.Consumer<basemod.ModToggleButton>() {
                        @Override
                        public void accept(basemod.ModToggleButton button) {
                            CompatMode.writeCombat(button.enabled);
                        }
                    });
            ModLabeledToggleButton other = toggle(p,
                    "模拟时不发战斗之外的事件（遗物、药水获取、最大生命、死亡界面等 "
                            + HookQuiet.OTHER_METHODS + " 项）",
                    x, 462f, CompatMode.other(),
                    new java.util.function.Consumer<basemod.ModToggleButton>() {
                        @Override
                        public void accept(basemod.ModToggleButton button) {
                            CompatMode.writeOther(button.enabled);
                        }
                    });

            label(p, "拿不准先勾哪一组，就两组都勾；代价是路线只作参考。", x, 412f,
                    FontHelper.charDescFont, Settings.GOLD_COLOR);
            label(p, "第二个管战斗外的通知：mod 在那儿弹界面、放声音或发奖励。", x, 380f,
                    FontHelper.charDescFont, Settings.GOLD_COLOR);

            label(p, "计划外的选牌界面（自动战斗）", x, 344f,
                    FontHelper.charDescFont, Settings.GOLD_COLOR);
            ModLabeledToggleButton screen = toggle(p,
                    "遇到计划外选牌：现场求解后接着自动（默认开）",
                    x, 300f, ScreenAssist.enabled(),
                    new java.util.function.Consumer<basemod.ModToggleButton>() {
                        @Override
                        public void accept(basemod.ModToggleButton button) {
                            ScreenAssist.write(button.enabled);
                        }
                    });
            label(p, "开启：计划外弹出选牌时，现场算一下并替你选，不打断你。", x, 262f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);
            label(p, "代价：最多多等 3 秒；这一选是临时算的，可能不如你手选，选了不能反悔。", x, 234f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);
            label(p, "算不出来或屏幕已经变了，仍会停下让你选；关闭则一律停下等你。", x, 206f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);

            label(p, "战斗外计划（卡牌奖励 / 地图 / 篝火 / 商店）", x, 166f,
                    FontHelper.charDescFont, Settings.GOLD_COLOR);
            ModLabeledToggleButton venture = toggle(p,
                    "显示战斗外建议（默认开）",
                    x, 124f, VentureMode.enabled(),
                    new java.util.function.Consumer<basemod.ModToggleButton>() {
                        @Override
                        public void accept(basemod.ModToggleButton button) {
                            VentureMode.write(button.enabled);
                        }
                    });
            // 2.0.1: the auto switch sat at y=16, below the ModPanel background (its bottom edge is
            // ~124). It rendered outside the panel and clicks never reached it, so the setting was
            // never written. Put it on the same visible row as the advice switch.
            ModLabeledToggleButton cardAuto = toggle(p,
                    "自动拿牌（默认关）",
                    980f, 124f, VentureMode.auto(),
                    new java.util.function.Consumer<basemod.ModToggleButton>() {
                        @Override
                        public void accept(basemod.ModToggleButton button) {
                            VentureMode.writeAuto(button.enabled);
                        }
                    });
            label(p, "开启：只提示，不自动拿牌、不自动走；显示依据和未评估因素。", x, 86f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);
            label(p, "关闭：回到纯战斗内求解——战斗外不显示建议，也不写战斗外遥测。", x, 58f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);
            label(p, "大样本实测 + 明显更优或更省血", 1050f, 86f,
                    FontHelper.charDescFont, Settings.CREAM_COLOR);
            BaseMod.registerModBadge(badge(), "Spire Pilot", "dhdkfkfkf",
                    "战斗求解器：计算每回合的出牌路线，可自动执行。", p);
            panel = p;
            combatToggle = combat;
            otherToggle = other;
            screenToggle = screen;
            ventureToggle = venture;
            cardAutoToggle = cardAuto;
            Log.info("config: panel registered; " + CompatMode.label()
                    + " | screen assist: " + ScreenAssist.label()
                    + " | venture auto: " + VentureMode.autoLabel());
        } catch (Throwable t) {
            Log.warn("config: cannot register the settings panel: " + t);
        }
    }

    /** Gate seam: S274 checks the Mods screen got its panel. */
    public static ModPanel panel() {
        return panel;
    }

    /** Gate seam: the combat switch reflects the stored setting at startup. */
    public static ModLabeledToggleButton combatToggle() {
        return combatToggle;
    }

    /** Gate seam: the non-combat switch reflects the stored setting at startup. */
    public static ModLabeledToggleButton otherToggle() {
        return otherToggle;
    }

    /** Gate seam: the off-plan screen switch reflects the stored setting at startup. */
    public static ModLabeledToggleButton screenToggle() {
        return screenToggle;
    }

    /** Gate seam: the out-of-combat advice switch reflects the stored setting at startup. */
    public static ModLabeledToggleButton ventureToggle() {
        return ventureToggle;
    }

    /** Gate seam: auto-pick is its own switch, separate from showing advice. */
    public static ModLabeledToggleButton cardAutoToggle() {
        return cardAutoToggle;
    }

    private static ModLabeledToggleButton toggle(ModPanel p, String text, float x, float y,
                                                 boolean enabled,
                                                 java.util.function.Consumer<basemod.ModToggleButton> callback) {
        ModLabeledToggleButton t = new ModLabeledToggleButton(text, x, y,
                Settings.CREAM_COLOR, FontHelper.charDescFont, enabled, p,
                new java.util.function.Consumer<ModLabel>() {
                    @Override
                    public void accept(ModLabel label) {
                    }
                }, callback);
        p.addUIElement(t);
        return t;
    }

    private static void label(ModPanel p, String text, float x, float y) {
        label(p, text, x, y, FontHelper.charDescFont, Settings.CREAM_COLOR);
    }

    private static void label(ModPanel p, String text, float x, float y, BitmapFont font,
                              Color color) {
        p.addUIElement(new ModLabel(text, x, y, color, font, p,
                new java.util.function.Consumer<ModLabel>() {
                    @Override
                    public void accept(ModLabel label) {
                    }
                }));
    }

    /**
     * A small navy badge. BaseMod draws a badge at its texture's native size (40 px is the size the
     * main-menu row leaves for it), so a 128 px texture overlaps the rows above it.
     */
    private static Texture badge() {
        Pixmap pm = new Pixmap(40, 40, Pixmap.Format.RGBA8888);
        pm.setColor(new Color(0.13f, 0.18f, 0.25f, 1f));
        pm.fill();
        pm.setColor(new Color(0.36f, 0.55f, 0.72f, 1f));
        pm.fillRectangle(2, 2, 36, 36);
        pm.setColor(new Color(0.13f, 0.18f, 0.25f, 1f));
        pm.fillRectangle(7, 7, 26, 26);
        pm.setColor(new Color(0.72f, 0.86f, 0.98f, 1f));
        pm.fillRectangle(18, 10, 4, 20);
        Texture t = new Texture(pm);
        pm.dispose();
        return t;
    }
}
