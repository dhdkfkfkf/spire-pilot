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
 * <p>Events are not previewed here: the live event is chosen from a weighted pool with eventRng,
 * and replicating that selection is not worth the side-effect risk yet.
 */
public final class RunPeek {

    private static String bossKey = "";
    private static String bossText = "";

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
        } catch (Throwable ignored) {
            // an unreadable future is no advice, not a guess
        }
        return "";
    }

    /** The act boss, localized, cached per boss pool. Empty when the game has no boss list. */
    public static String bossText() {
        try {
            if (CardCrawlGame.dungeon == null || AbstractDungeon.bossList == null
                    || AbstractDungeon.bossList.isEmpty()) {
                return "";
            }
            String keyNow = AbstractDungeon.actNum + "|" + AbstractDungeon.bossList;
            if (keyNow.equals(bossKey)) {
                return bossText;
            }
            java.util.ArrayList<String> names = new java.util.ArrayList<String>();
            for (String key : AbstractDungeon.bossList) {
                String n = encounterNames(key);
                if (!n.isEmpty()) {
                    names.add(n);
                }
            }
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
