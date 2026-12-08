package spirepilot.venture;

import com.megacrit.cardcrawl.core.CardCrawlGame;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.monsters.MonsterGroup;

/**
 * 2.0.1 (user): the "do not look at the future" rule is no longer a hard boundary. Slay the Spire
 * pre-generates {@code monsterList} / {@code eliteMonsterList} at act start and consumes the FIRST
 * entry when a fight is entered, so the next normal/elite encounter can be read WITHOUT touching
 * any RNG and without changing the live game.
 *
 * <p>Names come from the constructed engine objects, so the Chinese client shows Chinese names
 * ("颚虫", "地精首领", "六火亡魂"), not encounter ids. If a list is empty, the dungeon is not loaded,
 * or a mod's pool throws, the answer is empty -- never a guess.
 *
 * <p>2.0.1 (user: "事件根本不准"): an event is rolled when the player ENTERS the event room.
 * {@code EventRoom.onPlayerEntry} calls {@code generateEvent(new Random(Settings.seed,
 * eventRng.counter))}; {@code room.event} is null until then, and the map only builds the empty
 * rooms. The preview reproduces that exact roll with the same seed+counter construction, simulates
 * the entry-time {@code floorNum}/{@code currMapNode} (two filters read them), then restores every
 * pool and RNG it touched. The old code rolled on the LIVE pool: it answered a different question
 * and deleted the selected event from the run.
 */
public final class RunPeek {

    private static String bossKey = "";
    private static String bossText = "";
    private static String evKey = "";
    private static String evName = "";
    private static String evText = "";
    private static boolean evEvent = true;

    private RunPeek() {
    }

    /** One line for the kind of the node being considered, or "" when there is no safe preview. */
    public static String forNodeKind(String kind) {
        try {
            if ("普通".equals(kind)) {
                String names = firstEncounter(AbstractDungeon.monsterList);
                return names.isEmpty() ? "" : "下一场普通：" + names;
            }
            if ("精英".equals(kind)) {
                String names = firstEncounter(AbstractDungeon.eliteMonsterList);
                return names.isEmpty() ? "" : "下一场精英：" + names;
            }
            if ("Boss".equals(kind)) {
                return bossText();
            }
            if ("事件".equals(kind)) {
                // The event depends on WHICH event node is meant, so there is no node-free answer:
                // callers with a node use eventTextForNode(node).
                return "";
            }
        } catch (Throwable ignored) {
            // an unreadable future is no advice, not a guess
        }
        return "";
    }

    /**
     * What a "?" node really is. 2.0.1 (user: "事件仍然不准"): these nodes are NOT always events.
     * On entry {@code nextRoomTransition} rolls the room type with {@code EventHelper.roll} and
     * replaces the EventRoom with a monster/elite/shop/treasure room; only an EVENT result then
     * rolls an event, with {@code eventRng} already advanced by that room roll. Previewing the
     * event directly was off by one draw and could announce an event that was never going to happen.
     */
    public static final class Preview {
        /** Event name, or the room label ("商店", "普通（颚虫）"). */
        public final String name;
        /** Full advice line: "事件：…（选项…）" or "?→商店". */
        public final String text;
        /** True when this node will really be an event. */
        public final boolean event;

        Preview(String name, String text, boolean event) {
            this.name = name;
            this.text = text;
            this.event = event;
        }
    }

    /** The node's outcome, or null when it is not a "?" node or cannot be read. */
    public static Preview previewForNode(com.megacrit.cardcrawl.map.MapRoomNode node) {
        try {
            if (node == null || node.room == null) {
                return null;
            }
            // Already entered or restored from a save: the room carries its event.
            if (node.room.event != null) {
                return eventPreview(node.room.event, "");
            }
            if (!(node.room instanceof com.megacrit.cardcrawl.rooms.EventRoom)) {
                return null;
            }
            if (AbstractDungeon.eventRng == null) {
                return null;
            }
            String key = cacheKey(node);
            if (key != null && key.equals(evKey)) {
                return new Preview(evName, evText, evEvent);
            }
            Long seed = com.megacrit.cardcrawl.core.Settings.seed;
            if (seed == null) {
                return null;
            }
            Snap snap = new Snap();
            try {
                // nextRoomTransition increments the floor before EventHelper.roll (which zeroes the
                // elite chance below floor 6); currMapNode is still the previous room at that point.
                // The first room is the exception: MapRoomNode sets currMapNode to the clicked node
                // before the transition, and roll() would NPE on a null currMapNode.
                if (AbstractDungeon.currMapNode == null || !AbstractDungeon.firstRoomChosen) {
                    AbstractDungeon.currMapNode = node;
                }
                AbstractDungeon.floorNum += 1;
                com.megacrit.cardcrawl.random.Random roll =
                        new com.megacrit.cardcrawl.random.Random(
                                seed, AbstractDungeon.eventRng.counter);
                com.megacrit.cardcrawl.helpers.EventHelper.RoomResult result =
                        com.megacrit.cardcrawl.helpers.EventHelper.roll(roll);
                Preview p;
                if (result == com.megacrit.cardcrawl.helpers.EventHelper.RoomResult.EVENT) {
                    // setCurrMapNode(nextRoom) happens before onPlayerEntry; eventRng has already
                    // advanced by the room roll.
                    AbstractDungeon.currMapNode = node;
                    com.megacrit.cardcrawl.events.AbstractEvent ev =
                            AbstractDungeon.generateEvent(
                                    new com.megacrit.cardcrawl.random.Random(
                                            seed, roll.counter));
                    // generateEvent -> EventHelper.getEvent(key) records the key. The key is the
                    // authoritative name source: a mod event that does not declare its own NAME
                    // otherwise inherits AbstractEvent.NAME, i.e. the LAST vanilla event's name.
                    String evKeyNow = "";
                    try {
                        evKeyNow = com.megacrit.cardcrawl.helpers.EventHelper
                                .getMostRecentEventID();
                    } catch (Throwable ignored) {
                        evKeyNow = "";
                    }
                    p = ev == null ? new Preview("事件", "?→事件", true)
                            : eventPreview(ev, evKeyNow);
                    if (p == null) {
                        p = new Preview("事件", "?→事件", true);
                    }
                    if (p == null) {
                        p = new Preview("事件", "?→事件", true);
                    }
                } else {
                    String label = roomLabel(result);
                    p = new Preview(label, "?→" + label, false);
                }
                if (key != null) {
                    evKey = key;
                    evName = p.name;
                    evText = p.text;
                    evEvent = p.event;
                    spirepilot.util.Log.info("event preview: y=" + node.y
                            + " floor=" + AbstractDungeon.floorNum + " -> " + p.text);
                }
                return p;
            } finally {
                snap.restore();
            }
        } catch (Throwable t) {
            spirepilot.util.Log.info("event preview failed at y="
                    + (node == null ? -1 : node.y) + ": " + t);
            return null;
        }
    }

    /** Full line for the node's outcome, or "" when unreadable. */
    public static String eventTextForNode(com.megacrit.cardcrawl.map.MapRoomNode node) {
        Preview p = previewForNode(node);
        return p == null ? "" : p.text;
    }

    /** Just the meaningful name: event name or room label. Empty when unknown. */
    public static String eventNameForNode(com.megacrit.cardcrawl.map.MapRoomNode node) {
        Preview p = previewForNode(node);
        return p == null ? "" : p.name;
    }

    private static String roomLabel(com.megacrit.cardcrawl.helpers.EventHelper.RoomResult result) {
        try {
            if (result == com.megacrit.cardcrawl.helpers.EventHelper.RoomResult.ELITE) {
                String n = firstEncounter(AbstractDungeon.eliteMonsterList);
                return n.isEmpty() ? "精英" : "精英（" + n + "）";
            }
            if (result == com.megacrit.cardcrawl.helpers.EventHelper.RoomResult.MONSTER) {
                String n = firstEncounter(AbstractDungeon.monsterList);
                return n.isEmpty() ? "普通" : "普通（" + n + "）";
            }
            if (result == com.megacrit.cardcrawl.helpers.EventHelper.RoomResult.SHOP) {
                return "商店";
            }
            if (result == com.megacrit.cardcrawl.helpers.EventHelper.RoomResult.TREASURE) {
                return "宝箱";
            }
        } catch (Throwable ignored) {
            // a label is decoration; the roll itself is what matters
        }
        return "事件";
    }

    private static Preview eventPreview(com.megacrit.cardcrawl.events.AbstractEvent ev,
                                        String key) {
        String name = eventName(ev, key);
        if (name.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("事件：").append(name);
        String opts = optionSummary(ev);
        if (!opts.isEmpty()) {
            sb.append("（选项：").append(opts).append('）');
        }
        return new Preview(name, sb.toString(), true);
    }

    private static String cacheKey(com.megacrit.cardcrawl.map.MapRoomNode node) {
        try {
            com.megacrit.cardcrawl.characters.AbstractPlayer p = AbstractDungeon.player;
            int gold = p == null ? -1 : p.gold;
            int hp = p == null ? -1 : p.currentHealth;
            int maxHp = p == null ? -1 : p.maxHealth;
            boolean idol = p != null && p.hasRelic("Golden Idol");
            com.megacrit.cardcrawl.relics.AbstractRelic tiny =
                    p == null ? null : p.getRelic("Tiny Chest");
            // EventHelper's ramping chances decide the room type, so they are part of the key.
            return AbstractDungeon.actNum + "|" + AbstractDungeon.floorNum + "|" + node.y
                    + "|" + (AbstractDungeon.eventRng == null ? -1
                    : AbstractDungeon.eventRng.counter)
                    + "|" + size(AbstractDungeon.eventList)
                    + "|" + size(AbstractDungeon.shrineList)
                    + "|" + size(AbstractDungeon.specialOneTimeEventList)
                    + "|" + gold + "|" + hp + "/" + maxHp + "|" + idol
                    + "|" + (tiny == null ? -1 : tiny.counter)
                    + "|" + com.megacrit.cardcrawl.helpers.EventHelper.getChances()
                    + "|" + (AbstractDungeon.getCurrRoom() == null ? "-"
                    : AbstractDungeon.getCurrRoom().getClass().getSimpleName());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int size(java.util.List<String> list) {
        return list == null ? -1 : list.size();
    }

    /**
     * Everything the entry sequence touches: the three event pools, the static event type, the
     * shared room dialog list, EventHelper's ramp/Tiny Chest counter, and the RNG positions.
     * Restoring the RandomXS128 state (not just the counter) matters because constructors draw
     * values such as GoopPuddle's gold/HP numbers.
     */
    private static final class Snap {
        private final java.util.ArrayList<String> eventList = copyOf(AbstractDungeon.eventList);
        private final java.util.ArrayList<String> shrineList = copyOf(AbstractDungeon.shrineList);
        private final java.util.ArrayList<String> oneTime =
                copyOf(AbstractDungeon.specialOneTimeEventList);
        private final int floorNum = AbstractDungeon.floorNum;
        private final com.megacrit.cardcrawl.map.MapRoomNode curr = AbstractDungeon.currMapNode;
        private final com.megacrit.cardcrawl.events.AbstractEvent.EventType type =
                com.megacrit.cardcrawl.events.AbstractEvent.type;
        // RoomEventDialog.optionList is STATIC: a room event's constructor may add or clear
        // options, which would otherwise leak into the next real event's buttons.
        private final java.util.ArrayList<com.megacrit.cardcrawl.ui.buttons.LargeDialogOptionButton>
                roomOptions = com.megacrit.cardcrawl.events.RoomEventDialog.optionList == null
                ? null : new java.util.ArrayList<
                        com.megacrit.cardcrawl.ui.buttons.LargeDialogOptionButton>(
                        com.megacrit.cardcrawl.events.RoomEventDialog.optionList);
        private final com.megacrit.cardcrawl.random.Random[] rngs = new
                com.megacrit.cardcrawl.random.Random[]{
                        AbstractDungeon.monsterRng, AbstractDungeon.mapRng,
                        AbstractDungeon.eventRng, AbstractDungeon.merchantRng,
                        AbstractDungeon.cardRng, AbstractDungeon.treasureRng,
                        AbstractDungeon.relicRng, AbstractDungeon.potionRng,
                        AbstractDungeon.monsterHpRng, AbstractDungeon.aiRng,
                        AbstractDungeon.shuffleRng, AbstractDungeon.cardRandomRng,
                        AbstractDungeon.miscRng};
        private final int[] counters = new int[rngs.length];
        private final long[][] states = new long[rngs.length][];
        // EventHelper.roll ramps these probabilities and ticks the Tiny Chest relic. Restoring them
        // keeps a preview from changing what the real entry will roll.
        private final float[] chances = new float[]{
                staticFloat("ELITE_CHANCE"), staticFloat("MONSTER_CHANCE"),
                staticFloat("SHOP_CHANCE"), staticFloat("TREASURE_CHANCE")};
        private final Object prevChances = staticObject("saveFilePreviousChances");
        private final Object lastChoice = staticObject("saveFileLastEventChoice");
        private final com.megacrit.cardcrawl.relics.AbstractRelic tinyChest;
        private final int tinyChestCounter;

        Snap() {
            for (int i = 0; i < rngs.length; ++i) {
                if (rngs[i] != null) {
                    counters[i] = rngs[i].counter;
                    states[i] = new long[]{rngs[i].random.getState(0),
                            rngs[i].random.getState(1)};
                }
            }
            com.megacrit.cardcrawl.relics.AbstractRelic t = null;
            try {
                if (AbstractDungeon.player != null) {
                    t = AbstractDungeon.player.getRelic("Tiny Chest");
                }
            } catch (Throwable ignored) {
                // no relic, no counter to restore
            }
            tinyChest = t;
            tinyChestCounter = t == null ? 0 : t.counter;
        }

        void restore() {
            restoreInto(AbstractDungeon.eventList, eventList);
            restoreInto(AbstractDungeon.shrineList, shrineList);
            restoreInto(AbstractDungeon.specialOneTimeEventList, oneTime);
            AbstractDungeon.floorNum = floorNum;
            AbstractDungeon.currMapNode = curr;
            com.megacrit.cardcrawl.events.AbstractEvent.type = type;
            writeStatic("ELITE_CHANCE", chances[0]);
            writeStatic("MONSTER_CHANCE", chances[1]);
            writeStatic("SHOP_CHANCE", chances[2]);
            writeStatic("TREASURE_CHANCE", chances[3]);
            writeStatic("saveFilePreviousChances", prevChances);
            writeStatic("saveFileLastEventChoice", lastChoice);
            if (tinyChest != null) {
                tinyChest.counter = tinyChestCounter;
            }
            if (roomOptions != null
                    && com.megacrit.cardcrawl.events.RoomEventDialog.optionList != null) {
                com.megacrit.cardcrawl.events.RoomEventDialog.optionList.clear();
                com.megacrit.cardcrawl.events.RoomEventDialog.optionList.addAll(roomOptions);
            }
            for (int i = 0; i < rngs.length; ++i) {
                if (rngs[i] != null && states[i] != null) {
                    rngs[i].counter = counters[i];
                    rngs[i].random.setState(states[i][0], states[i][1]);
                }
            }
        }

        private static float staticFloat(String name) {
            try {
                java.lang.reflect.Field f = com.megacrit.cardcrawl.helpers.EventHelper.class
                        .getDeclaredField(name);
                f.setAccessible(true);
                return f.getFloat(null);
            } catch (Throwable ignored) {
                return 0f;
            }
        }

        private static Object staticObject(String name) {
            try {
                java.lang.reflect.Field f = com.megacrit.cardcrawl.helpers.EventHelper.class
                        .getDeclaredField(name);
                f.setAccessible(true);
                return f.get(null);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static void writeStatic(String name, Object value) {
            try {
                java.lang.reflect.Field f = com.megacrit.cardcrawl.helpers.EventHelper.class
                        .getDeclaredField(name);
                f.setAccessible(true);
                f.set(null, value);
            } catch (Throwable ignored) {
                // best effort: a missing field must not break the advice
            }
        }

        private static java.util.ArrayList<String> copyOf(java.util.ArrayList<String> list) {
            return list == null ? null : new java.util.ArrayList<String>(list);
        }

        private static void restoreInto(java.util.ArrayList<String> live,
                                        java.util.ArrayList<String> saved) {
            if (live != null && saved != null) {
                live.clear();
                live.addAll(saved);
            }
        }
    }

    private static String eventName(com.megacrit.cardcrawl.events.AbstractEvent ev, String key) {
        if (ev == null) {
            return "";
        }
        // The event key is authoritative: its EventStrings entry is what the game itself shows.
        String name = "";
        if (key != null && !key.isEmpty()) {
            try {
                com.megacrit.cardcrawl.localization.EventStrings strings =
                        CardCrawlGame.languagePack.getEventString(key);
                if (strings != null && !placeholder(strings.NAME)) {
                    name = strings.NAME;
                }
            } catch (Throwable ignored) {
                // fall through to the class
            }
        }
        if (name.isEmpty()) {
            // 2.0.2 (player report, 圣主 event): a mod event that does NOT declare its own NAME
            // inherits AbstractEvent.NAME, which is another (vanilla) event's name. Only accept a
            // NAME that is declared below AbstractEvent.
            String own = ownEventString(ev, "NAME");
            if (!placeholder(own)) {
                name = own;
            }
        }
        if (name.isEmpty()) {
            com.megacrit.cardcrawl.localization.EventStrings strings =
                    CardCrawlGame.languagePack.getEventString(ev.getClass().getName());
            if (strings != null && !placeholder(strings.NAME)) {
                name = strings.NAME;
            }
        }
        if (name.isEmpty()) {
            // Image events also pass their display title to AbstractImageEvent.
            String title = fieldString(ev, "title");
            if (!placeholder(title)) {
                name = title;
            }
        }
        if (name.isEmpty()) {
            name = ev.getClass().getSimpleName();
        }
        return cleanEventText(name);
    }

    /** A field value only when the field is declared below AbstractEvent (not the shared base). */
    private static String ownEventString(Object event, String field) {
        if (event == null) {
            return "";
        }
        for (Class<?> c = event.getClass(); c != null && c != Object.class;
                c = c.getSuperclass()) {
            if (c == com.megacrit.cardcrawl.events.AbstractEvent.class) {
                break;
            }
            try {
                java.lang.reflect.Field f = c.getDeclaredField(field);
                f.setAccessible(true);
                Object v = f.get(null);
                return v instanceof String ? (String) v : "";
            } catch (NoSuchFieldException ignored) {
                // keep walking up, but stop before the shared base class
            } catch (Throwable ignored) {
                return "";
            }
        }
        return "";
    }

    private static boolean placeholder(String s) {
        return s == null || s.trim().isEmpty() || "MISSING_NAME".equals(s.trim());
    }

    /**
     * The built option buttons. {@code imageEventText.optionList} belongs to this event instance and
     * holds the final strings (numbers already substituted), which is what the player reads. Room
     * events share one STATIC optionList, so reading it could show another event's text; for those
     * fall back to the class's own OPTIONS and show only the bracketed labels.
     */
    private static String optionSummary(com.megacrit.cardcrawl.events.AbstractEvent ev) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        try {
            if (ev.imageEventText != null && ev.imageEventText.optionList != null) {
                for (com.megacrit.cardcrawl.ui.buttons.LargeDialogOptionButton b
                        : ev.imageEventText.optionList) {
                    String s = cleanOptionText(b == null ? null : b.msg);
                    if (!s.isEmpty()) {
                        out.add(shorten(s, 30));
                    }
                }
            }
        } catch (Throwable ignored) {
            out.clear();
        }
        if (out.isEmpty()) {
            String[] opts = eventArray(ev, "OPTIONS");
            if (opts != null) {
                for (String o : opts) {
                    String label = bracketedLabel(o);
                    if (!label.isEmpty()) {
                        out.add(label);
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size() && i < 3; ++i) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    /** The encounter key the preview solver should build, or null. */
    public static String encounterKeyFor(String kind) {
        try {
            if ("普通".equals(kind) && AbstractDungeon.monsterList != null
                    && !AbstractDungeon.monsterList.isEmpty()) {
                return AbstractDungeon.monsterList.get(0);
            }
            if ("精英".equals(kind) && AbstractDungeon.eliteMonsterList != null
                    && !AbstractDungeon.eliteMonsterList.isEmpty()) {
                return AbstractDungeon.eliteMonsterList.get(0);
            }
            if ("Boss".equals(kind)) {
                if (AbstractDungeon.bossKey != null && !AbstractDungeon.bossKey.isEmpty()) {
                    return AbstractDungeon.bossKey;
                }
                if (AbstractDungeon.bossList != null && !AbstractDungeon.bossList.isEmpty()) {
                    return AbstractDungeon.bossList.get(0);
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return null;
    }

    /** The act boss, localized, cached per boss pool. Empty when the game has no boss list. */
    public static String bossText() {
        try {
            if (CardCrawlGame.dungeon == null || AbstractDungeon.bossList == null
                    || AbstractDungeon.bossList.isEmpty()) {
                return "";
            }
            String keyNow = AbstractDungeon.actNum + "|" + AbstractDungeon.bossKey
                    + "|" + AbstractDungeon.bossList;
            if (keyNow.equals(bossKey)) {
                return bossText;
            }
            java.util.ArrayList<String> names = new java.util.ArrayList<String>();
            // bossKey is the boss THIS act actually picked; bossList is only the candidate pool.
            // Showing the pool produced "诺里奇的灾厄、史莱姆老大、六火亡魂、守…" and overflowed
            // the advice band (user screenshot).
            if (AbstractDungeon.bossKey != null && !AbstractDungeon.bossKey.isEmpty()) {
                String n = encounterNames(AbstractDungeon.bossKey);
                if (!n.isEmpty()) {
                    names.add(n);
                }
            }
            // No bossKey yet: show nothing. Listing the whole candidate pool overflowed the band
            // and did not answer "which boss is this run's".
            bossText = names.isEmpty() ? "" : "本幕 Boss：" + join(names);
            bossKey = keyNow;
            return bossText;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Read list[0] -- the encounter the game will use next. No RNG is advanced. */
    private static String firstEncounter(java.util.List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        String key = list.get(0);
        return encounterNames(key);
    }

    /** Public label for a known encounter key, for path previews. */
    public static String labelFor(String key) {
        return key == null || key.isEmpty() ? "" : encounterNames(key);
    }

    private static String encounterNames(String key) {
        try {
            MonsterGroup g = com.megacrit.cardcrawl.helpers.MonsterHelper.getEncounter(key);
            String names = monsterNames(g);
            return names.isEmpty() ? key : names;
        } catch (Throwable ignored) {
            return key;
        }
    }

    private static String monsterNames(MonsterGroup group) {
        if (group == null || group.monsters == null) {
            return "";
        }
        java.util.ArrayList<String> names = new java.util.ArrayList<String>();
        for (int i = 0; i < group.monsters.size(); ++i) {
            AbstractMonster m = group.monsters.get(i);
            if (m != null && m.name != null && !m.name.isEmpty()) {
                names.add(m.name);
            }
        }
        return join(names);
    }

    /** The label inside the first [...] of an option fragment, or "" when there is no bracket. */
    public static String bracketedLabel(String s) {
        if (s == null) {
            return "";
        }
        int open = s.indexOf('[');
        int close = open < 0 ? -1 : s.indexOf(']', open + 1);
        if (open < 0 || close <= open) {
            return "";
        }
        return cleanEventText(s.substring(open + 1, close));
    }

    /**
     * A built dialog option as one readable sentence: keep the full effect ("获得 75 金币。失去 11
     * 生命。"), unlike a name which stops at the first full stop.
     */
    public static String cleanOptionText(String s) {
        if (s == null) {
            return "";
        }
        String t = s
                .replace("#r", "").replace("#g", "").replace("#y", "")
                .replace("#b", "").replace("#p", "").replace("#", "")
                .replace("NL", " ")
                .replace("[", "").replace("]", "")
                .replace("!D!", "").replace("!M!", "").replace("!B!", "");
        return t.replaceAll("\\s+", " ").trim();
    }

    private static String shorten(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** Strip StS color/markup tokens (#r/#g/NL/[E]/...) so the band shows words, not codes. */
    public static String cleanEventText(String s) {
        if (s == null) {
            return "";
        }
        String t = s
                .replace("#r", "").replace("#g", "").replace("#y", "")
                .replace("#b", "").replace("#p", "").replace("#", "")
                .replace("NL", " ")
                .replace("[", "").replace("]", "")
                .replace("!D!", "").replace("!M!", "").replace("!B!", "");
        int cut = t.indexOf('。');
        if (cut > 0) {
            t = t.substring(0, cut);
        }
        return t.replaceAll("\\s+", " ").trim();
    }

    /** A string field, walking up the class chain (protected fields such as title included). */
    private static String fieldString(Object target, String name) {
        if (target == null) {
            return "";
        }
        for (Class<?> c = target.getClass(); c != null && c != Object.class;
                c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(target);
                return v instanceof String ? (String) v : "";
            } catch (Throwable ignored) {
                // keep walking: the field may be declared on a superclass
            }
        }
        return "";
    }

    private static String eventString(Object event, String field) {
        try {
            Object v = event.getClass().getField(field).get(null);
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String[] eventArray(Object event, String field) {
        try {
            Object v = event.getClass().getField(field).get(null);
            return v instanceof String[] ? (String[]) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String join(java.util.List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (n == null || n.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('、');
            }
            sb.append(n);
        }
        return sb.toString();
    }
}
