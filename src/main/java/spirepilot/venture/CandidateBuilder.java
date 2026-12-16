package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.potions.AbstractPotion;
import com.megacrit.cardcrawl.potions.PotionSlot;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.shop.ShopScreen;
import com.megacrit.cardcrawl.shop.StorePotion;
import com.megacrit.cardcrawl.shop.StoreRelic;
import spirepilot.util.Log;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * 2.0.28 Phase 2A: legal shop candidate collection, separate from scoring.
 *
 * <p>Every visible shop item is represented: colored/colorless cards, relics, potions, purge and
 * keep-gold. Relics/potions are marked unknown in this phase (knowledge not yet integrated) but
 * remain in the candidate list. Unreadable private shop lists become an explicit UNKNOWN candidate,
 * never a silent disappearance.
 */
public final class CandidateBuilder {

    private CandidateBuilder() {
    }

    /**
     * One shop candidate. Relics and potions carry the live object, but are not numerically
     * compared until their knowledge/evaluation is added.
     */
    public static final class ShopItem {
        public final String kind; // CARD / RELIC / POTION / PURGE / KEEP_GOLD / UNKNOWN
        public final String id;
        public final String label;
        public final int price;
        public final boolean purchasable;
        public final boolean alreadyPurchased;
        public final boolean unknown;
        public final AbstractCard card;
        public final AbstractRelic relic;
        public final AbstractPotion potion;
        public final int slot;
        /** Why the game would not let the player buy it even with enough gold, or "". */
        public final String blockedReason;

        ShopItem(String kind, String id, String label, int price, boolean purchasable,
                 boolean alreadyPurchased, boolean unknown, AbstractCard card,
                 AbstractRelic relic, AbstractPotion potion, int slot, String blockedReason) {
            this.kind = kind == null ? "UNKNOWN" : kind;
            this.id = id == null ? "" : id;
            this.label = label == null ? "" : label;
            this.price = Math.max(0, price);
            this.purchasable = purchasable;
            this.alreadyPurchased = alreadyPurchased;
            this.unknown = unknown;
            this.card = card;
            this.relic = relic;
            this.potion = potion;
            this.slot = slot;
            this.blockedReason = blockedReason == null ? "" : blockedReason;
        }

        public boolean isCard() {
            return "CARD".equals(kind) && card != null;
        }

        public boolean isPurge() {
            return "PURGE".equals(kind);
        }

        public boolean isKeepGold() {
            return "KEEP_GOLD".equals(kind);
        }

        public String describe() {
            return kind + ":" + id + ":" + price
                    + (purchasable ? "" : (alreadyPurchased ? "(已售)" : "(不可购买)"))
                    + (unknown ? "(未评估)" : "");
        }
    }

    /** One visible campfire option; collection is separate from scoring. */
    public static final class CampfireOption {
        public final String kind; // REST / SMITH / LIFT / TOKE / DIG / RECALL / UNKNOWN
        public final String id;
        public final String label;
        public final String description;
        public final boolean usable;
        public final boolean unknown;

        CampfireOption(String kind, String id, String label, String description,
                       boolean usable, boolean unknown) {
            this.kind = kind == null ? "UNKNOWN" : kind;
            this.id = id == null ? "" : id;
            this.label = label == null ? "" : label;
            this.description = description == null ? "" : description;
            this.usable = usable;
            this.unknown = unknown;
        }

        public boolean isRest() {
            return "REST".equals(kind);
        }

        public boolean isSmith() {
            return "SMITH".equals(kind);
        }

        public String describe() {
            return kind + ":" + id + ":" + label + (usable ? "" : "(不可用)")
                    + (unknown ? "(未评估)" : "");
        }
    }

    public static ShopItem card(AbstractCard c, String source, int index, int gold) {
        if (c == null) {
            return null;
        }
        int price = c.price;
        boolean bought = price < 0;
        boolean can = price > 0 && price <= gold;
        String id = source + ":" + c.cardID + ":" + index;
        String label = c.name + (c.upgraded ? "+" : "");
        return new ShopItem("CARD", id, label, price, can, bought, false,
                c, null, null, index, "");
    }

    public static ShopItem relic(AbstractRelic r, int price, boolean purchased, int slot,
                                 int gold) {
        if (r == null) {
            return null;
        }
        boolean can = !purchased && price > 0 && price <= gold;
        String id = "relic:" + r.relicId + ":" + slot;
        return new ShopItem("RELIC", id, r.name, price, can, purchased, true,
                null, r, null, slot, "");
    }

    public static ShopItem potion(AbstractPotion p, int price, boolean purchased, int slot,
                                  int gold) {
        return potion(p, price, purchased, slot, gold, "");
    }

    public static ShopItem potion(AbstractPotion p, int price, boolean purchased, int slot,
                                  int gold, String blockedReason) {
        if (p == null) {
            return null;
        }
        String block = blockedReason == null ? "" : blockedReason;
        boolean can = block.isEmpty() && !purchased && price > 0 && price <= gold;
        String id = "potion:" + p.ID + ":" + slot;
        return new ShopItem("POTION", id, p.name, price, can, purchased, true,
                null, null, p, slot, block);
    }

    public static ShopItem purge(int price, boolean available, int gold) {
        boolean can = available && price > 0 && price <= gold;
        return new ShopItem("PURGE", "purge", "删牌", price, can, false, false,
                null, null, null, 0, "");
    }

    public static ShopItem keepGold() {
        return new ShopItem("KEEP_GOLD", "keep_gold", "保留金币", 0, true, false, false,
                null, null, null, 0, "");
    }

    public static ShopItem unknown(String id, String label) {
        return new ShopItem("UNKNOWN", id, label, 0, false, false, true,
                null, null, null, 0, "");
    }

    /** Read every candidate from the live ShopScreen. No purchase or state write happens here. */
    public static List<ShopItem> fromShopScreen(ShopScreen screen, int gold) {
        List<ShopItem> out = new ArrayList<ShopItem>();
        if (screen == null) {
            return out;
        }
        addCards(out, screen.coloredCards, "colored", gold);
        addCards(out, screen.colorlessCards, "colorless", gold);
        readStoreRelics(out, screen, gold);
        readStorePotions(out, screen, gold);
        out.add(purge(safePurgeCost(), screen.purgeAvailable, gold));
        return out;
    }

    private static void addCards(List<ShopItem> out, List<AbstractCard> cards, String source,
                                 int gold) {
        if (cards == null) {
            return;
        }
        for (int i = 0; i < cards.size(); i++) {
            AbstractCard c = cards.get(i);
            if (c == null) {
                continue;
            }
            ShopItem item = card(c, source, i, gold);
            if (item != null) {
                out.add(item);
            }
        }
    }

    private static void readStoreRelics(List<ShopItem> out, ShopScreen screen, int gold) {
        try {
            Object raw = privateList(screen, "relics");
            if (!(raw instanceof List)) {
                out.add(unknown("relics", "未知商店遗物"));
                return;
            }
            List<?> list = (List<?>) raw;
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (o instanceof StoreRelic) {
                    StoreRelic sr = (StoreRelic) o;
                    ShopItem item = relic(sr.relic, sr.price, sr.isPurchased, i, gold);
                    if (item != null) {
                        out.add(item);
                    }
                } else if (o != null) {
                    out.add(unknown("relic:" + i, "未知商店遗物 #" + (i + 1)));
                }
            }
        } catch (Throwable t) {
            Log.warn("candidate builder: shop relics unreadable: " + t);
            out.add(unknown("relics", "未知商店遗物"));
        }
    }

    private static void readStorePotions(List<ShopItem> out, ShopScreen screen, int gold) {
        try {
            Object raw = privateList(screen, "potions");
            if (!(raw instanceof List)) {
                out.add(unknown("potions", "未知商店药水"));
                return;
            }
            List<?> list = (List<?>) raw;
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (o instanceof StorePotion) {
                    StorePotion sp = (StorePotion) o;
                    ShopItem item = potion(sp.potion, sp.price, sp.isPurchased, i, gold,
                            potionBlockReason());
                    if (item != null) {
                        out.add(item);
                    }
                } else if (o != null) {
                    out.add(unknown("potion:" + i, "未知商店药水 #" + (i + 1)));
                }
            }
        } catch (Throwable t) {
            Log.warn("candidate builder: shop potions unreadable: " + t);
            out.add(unknown("potions", "未知商店药水"));
        }
    }

    public static CampfireOption campfireOption(String kind, String id, String label,
                                                 boolean usable, boolean unknown) {
        return new CampfireOption(kind, id, label, "", usable, unknown);
    }

    public static CampfireOption campfireRest(boolean usable) {
        return new CampfireOption("REST", "rest", "休息", "", usable, false);
    }

    public static CampfireOption campfireSmith(boolean usable) {
        return new CampfireOption("SMITH", "smith", "升级", "", usable, false);
    }

    public static CampfireOption campfireLift(boolean usable) {
        return new CampfireOption("LIFT", "lift", "举重", "", usable, false);
    }

    public static CampfireOption campfireToke(boolean usable) {
        return new CampfireOption("TOKE", "toke", "抽烟", "", usable, false);
    }

    public static CampfireOption campfireDig(boolean usable) {
        return new CampfireOption("DIG", "dig", "挖掘", "", usable, false);
    }

    public static CampfireOption campfireRecall(boolean usable) {
        return new CampfireOption("RECALL", "recall", "回忆", "", usable, false);
    }

    /** Read every visible CampfireUI button. Unreadable/modded buttons become explicit UNKNOWN. */
    public static List<CampfireOption> fromCampfireUI(
            com.megacrit.cardcrawl.rooms.CampfireUI ui) {
        List<CampfireOption> out = new ArrayList<CampfireOption>();
        if (ui == null) {
            return out;
        }
        try {
            Field f = com.megacrit.cardcrawl.rooms.CampfireUI.class.getDeclaredField("buttons");
            f.setAccessible(true);
            Object raw = f.get(ui);
            if (!(raw instanceof List)) {
                out.add(campfireOption("UNKNOWN", "buttons", "未知篝火选项", false, true));
                return out;
            }
            List<?> buttons = (List<?>) raw;
            for (int i = 0; i < buttons.size(); i++) {
                Object o = buttons.get(i);
                if (o == null) {
                    continue;
                }
                boolean usable = false;
                if (o instanceof com.megacrit.cardcrawl.ui.campfire.AbstractCampfireOption) {
                    usable = ((com.megacrit.cardcrawl.ui.campfire.AbstractCampfireOption) o).usable;
                }
                if (o instanceof com.megacrit.cardcrawl.ui.campfire.RestOption) {
                    out.add(campfireRest(usable));
                } else if (o instanceof com.megacrit.cardcrawl.ui.campfire.SmithOption) {
                    out.add(campfireSmith(usable));
                } else if (o instanceof com.megacrit.cardcrawl.ui.campfire.LiftOption) {
                    out.add(campfireLift(usable));
                } else if (o instanceof com.megacrit.cardcrawl.ui.campfire.TokeOption) {
                    out.add(campfireToke(usable));
                } else if (o instanceof com.megacrit.cardcrawl.ui.campfire.DigOption) {
                    out.add(campfireDig(usable));
                } else if (o instanceof com.megacrit.cardcrawl.ui.campfire.RecallOption) {
                    out.add(campfireRecall(usable));
                } else {
                    String label = optionField(o, "label");
                    if (label.isEmpty()) {
                        // The class name is an internal identifier; show something the player can read.
                        label = "自定义篝火选项";
                    }
                    String desc = optionField(o, "description");
                    out.add(new CampfireOption("UNKNOWN",
                            "unknown:" + o.getClass().getSimpleName() + ":" + i,
                            label, desc, usable, true));
                }
            }
        } catch (Throwable t) {
            Log.warn("candidate builder: campfire buttons unreadable: " + t);
            out.add(campfireOption("UNKNOWN", "buttons", "未知篝火选项", false, true));
        }
        return out;
    }

    private static String optionField(Object option, String name) {
        try {
            Field f = com.megacrit.cardcrawl.ui.campfire.AbstractCampfireOption.class
                    .getDeclaredField(name);
            f.setAccessible(true);
            Object value = f.get(option);
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** The game's actual rule for an ordinary potion purchase (Sozu / free slot). */
    private static String potionBlockReason() {
        try {
            AbstractPlayer p = com.megacrit.cardcrawl.dungeons.AbstractDungeon.player;
            if (p == null) {
                return "";
            }
            if (p.hasRelic("Sozu")) {
                return "Sozu 禁止获得药水";
            }
            if (p.potions != null) {
                for (int i = 0; i < p.potions.size(); i++) {
                    if (p.potions.get(i) instanceof PotionSlot) {
                        return "";
                    }
                }
                return "药水栏位已满";
            }
        } catch (Throwable ignored) {
            // unreadable potion state: keep the candidate, the evaluator will lower confidence
        }
        return "";
    }

    private static Object privateList(ShopScreen screen, String name) throws Exception {
        Field f = ShopScreen.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(screen);
    }

    private static int safePurgeCost() {
        try {
            return ShopScreen.actualPurgeCost;
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
