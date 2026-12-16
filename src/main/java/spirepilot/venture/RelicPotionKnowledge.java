package spirepilot.venture;

import com.megacrit.cardcrawl.potions.AbstractPotion;
import com.megacrit.cardcrawl.potions.PotionSlot;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import spirepilot.search.LootBook;
import spirepilot.search.PotionBook;

/**
 * 2.0.28 Phase 2B: conservative relic/potion knowledge for shop candidates.
 *
 * <p>This does not add a new per-item score table and never overwrites Benchmark/Metrics data.
 * It reuses the project's existing knowledge sources: a vanilla relic's own game tier through
 * {@link LootBook#relicHp(AbstractRelic.RelicTier)} and a vanilla potion's existing
 * {@link PotionBook#valueForId(String)} tier. HP-shaped values are converted with one explicit
 * utility scale so shop gold opportunity cost can compare them. Mod/custom items stay unknown.
 */
public final class RelicPotionKnowledge {

    /** Utility units per existing HP-shaped knowledge value (one documented scale, not per item). */
    public static final double HP_TO_UTILITY = 0.20;
    public static final String RELIC_SOURCE = "relic_tier";
    public static final String POTION_SOURCE = "potion_tier";

    private RelicPotionKnowledge() {
    }

    public static final class Prior {
        public final boolean known;
        public final double value;
        public final int sourceHp;
        public final String source;
        public final String notes;
        public final String unknowns;

        Prior(boolean known, double value, int sourceHp, String source, String notes,
              String unknowns) {
            this.known = known;
            this.value = value;
            this.sourceHp = sourceHp;
            this.source = source == null ? "" : source;
            this.notes = notes == null ? "" : notes;
            this.unknowns = unknowns == null ? "" : unknowns;
        }
    }

    public static boolean isBaseGameRelic(AbstractRelic relic) {
        return relic != null
                && relic.getClass().getName().startsWith("com.megacrit.cardcrawl.relics.");
    }

    public static boolean isBaseGamePotion(AbstractPotion potion) {
        return potion != null && !(potion instanceof PotionSlot)
                && potion.getClass().getName().startsWith("com.megacrit.cardcrawl.potions.");
    }

    public static Prior relic(AbstractRelic relic) {
        if (relic == null) {
            return new Prior(false, Double.NaN, 0, RELIC_SOURCE,
                    "遗物对象为空，未评估", "遗物未评估");
        }
        String id = safeRelicId(relic);
        if (!isBaseGameRelic(relic)) {
            String label = relic.name == null || relic.name.isEmpty() ? id : relic.name;
            return new Prior(false, Double.NaN, 0, RELIC_SOURCE,
                    "Mod/自定义遗物具体效果未评估：" + label,
                    "遗物效果未评估：" + id);
        }
        if (relic.tier == null) {
            return new Prior(false, Double.NaN, 0, RELIC_SOURCE,
                    "遗物稀有度不可读，未评估：" + id,
                    "遗物稀有度未评估：" + id);
        }
        int hp = LootBook.relicHp(relic.tier);
        double value = hp * HP_TO_UTILITY;
        String notes = "按既有遗物稀有度 " + relic.tier.name() + " 的 LootBook 价值 "
                + hp + " HP × " + fmt(HP_TO_UTILITY) + " = " + fmt(value)
                + "；具体效果未建模";
        return new Prior(true, value, hp, RELIC_SOURCE, notes,
                "遗物具体效果/触发条件未建模：" + id);
    }

    public static Prior potion(AbstractPotion potion) {
        if (potion == null || potion instanceof PotionSlot) {
            return new Prior(false, Double.NaN, 0, POTION_SOURCE,
                    "药水对象为空，未评估", "药水未评估");
        }
        String id = safePotionId(potion);
        if (!isBaseGamePotion(potion)) {
            String label = potion.name == null || potion.name.isEmpty() ? id : potion.name;
            return new Prior(false, Double.NaN, 0, POTION_SOURCE,
                    "Mod/自定义药水具体效果未评估：" + label,
                    "药水效果未评估：" + id);
        }
        int hp = PotionBook.valueForId(id);
        double value = hp * HP_TO_UTILITY;
        String notes = "按既有 PotionBook 价值 " + hp + " HP × " + fmt(HP_TO_UTILITY)
                + " = " + fmt(value) + "；药水栏位与使用时机未建模";
        return new Prior(true, value, hp, POTION_SOURCE, notes,
                "药水栏位/使用时机/具体战斗收益未建模：" + id);
    }

    private static String safeRelicId(AbstractRelic relic) {
        if (relic.relicId != null && !relic.relicId.isEmpty()) {
            return relic.relicId;
        }
        return relic.getClass().getSimpleName();
    }

    private static String safePotionId(AbstractPotion potion) {
        if (potion.ID != null && !potion.ID.isEmpty()) {
            return potion.ID;
        }
        return potion.getClass().getSimpleName();
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }
}
