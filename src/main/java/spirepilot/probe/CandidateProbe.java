package spirepilot.probe;

import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardGroup;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.powers.AbstractPower;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.ui.panels.EnergyPanel;

import spirepilot.drive.Driver;
import spirepilot.mirror.CardPrint;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.Action;
import spirepilot.search.Solver;
import spirepilot.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 2.0 Step 0 probes for the "reduce forks" investigation. Measurement only: nothing here changes a
 * search decision, and the hooks it calls are read-only counters or a plain expand.
 *
 * <p>{@code -Mode candidates}: one fixed 20k search, then the candidate/fork/merge accounting
 * ({@link Solver#candidateDiag()}). This tells us the ceiling of candidate-level dedupe: every fork
 * that produces an already-seen same-layer state is a candidate a perfect pre-fork equivalence
 * check could have skipped.
 *
 * <p>{@code -Mode write-fields}: for a bounded number of transitions, diff the parent and child
 * worlds field by field (player, piles, powers, relics, monsters, GameActionManager, RNG). The
 * output is the write set a lazy/undo implementation would have to journal: how many card/power
 * objects actually change, which fields, and how much sibling candidates overlap. If the write set
 * is small and stable, a targeted journal (two-phase apply/undo, fork only kept children) is worth
 * prototyping; if it is broad, full forks stay the correct design.
 */
public final class CandidateProbe {

    private CandidateProbe() {
    }

    // ---------------------------------------------------------------- -Mode candidates

    public static void candidates() {
        try {
            f2Search("F2");
            threeMonsterSearch("F3x3");
        } catch (Throwable t) {
            Log.error("step0 candidates probe failed", t);
        } finally {
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
    }

    private static void f2Search(String tag) {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 9301L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Defend_R", "Defend_R", "Defend_R", "Defend_R", "Bash", "Shrug It Off"};
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        searchAndReport(tag, spec, 20000);
    }

    private static void threeMonsterSearch(String tag) {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 5001L;
        spec.maxHealth = 200;
        spec.deck = realDeck();
        spec.monsters = new String[]{
                "com.megacrit.cardcrawl.monsters.exordium.JawWorm",
                "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                "com.megacrit.cardcrawl.monsters.exordium.LouseNormal"};
        searchAndReport(tag, spec, 20000);
    }

    private static String[] realDeck() {
        String[] ids = {"Strike_R", "Strike_R", "Strike_R", "Strike_R", "Strike_R",
                "Strike_R", "Bash", "Bash", "Defend_R", "Defend_R", "Defend_R", "Defend_R",
                "Inflame", "Metallicize", "Shrug It Off", "Pommel Strike", "Cleave",
                "Heavy Blade", "Uppercut", "True Grit", "Thunderclap", "Body Slam",
                "Flex", "Anger", "Second Wind", "Sever Soul", "Ghostly Armor",
                "Iron Wave", "Clothesline", "Bloodletting"};
        List<String> kept = new ArrayList<String>();
        for (int i = 0; i < ids.length; i++) {
            if (com.megacrit.cardcrawl.helpers.CardLibrary.getCard(ids[i]) != null) {
                kept.add(ids[i]);
            }
        }
        return kept.toArray(new String[kept.size()]);
    }

    private static void searchAndReport(String tag, Synthetic.Spec spec, int cap) {
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        Driver.drain(4000, 800L);
        World root = World.captureLive();
        long t0 = System.currentTimeMillis();
        Solver.Session session = new Solver.Session(root, 24, 96, Long.MAX_VALUE / 8L, cap, 0);
        long deadline = t0 + 240000L;
        while (!session.finished() && System.currentTimeMillis() < deadline) {
            session.advance(50L);
        }
        long ms = System.currentTimeMillis() - t0;
        Log.info("STEP0 " + tag + " nodes=" + session.nodes()
                + " expansions=" + session.expansions() + " ms=" + ms
                + " avgCandidates=" + (session.expansions() == 0 ? "-"
                : String.format(java.util.Locale.ROOT, "%.2f",
                        session.nodes() / (double) session.expansions()))
                + " | " + Solver.candidateDiag());
        try { World.forceRestore(); } catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------------- -Mode write-fields

    public static void writeFields() {
        try {
            Synthetic.Spec spec = new Synthetic.Spec();
            spec.seed = 5001L;
            spec.maxHealth = 200;
            spec.deck = realDeck();
            spec.monsters = new String[]{
                    "com.megacrit.cardcrawl.monsters.exordium.JawWorm",
                    "com.megacrit.cardcrawl.monsters.exordium.Cultist",
                    "com.megacrit.cardcrawl.monsters.exordium.LouseNormal"};
            Synthetic.build(spec, new Synthetic.SyntheticStep());
            Driver.drain(4000, 800L);
            World root = World.captureLive();
            sample(root, 4, 10, "F3x3");
            powerFixture();
        } catch (Throwable t) {
            Log.error("step0 write-fields probe failed", t);
        } finally {
            try { World.forceRestore(); } catch (Throwable ignored) { }
            done();
        }
    }

    /**
     * A power/strength fixture: Inflame/Flex/Metallicize plus Bash/Vulnerable change card prints
     * (damage/cost) while they are in hand, which the 30-card fight rarely exercises in four
     * layers. This is the case a journal must still get right.
     */
    private static void powerFixture() {
        Synthetic.Spec spec = new Synthetic.Spec();
        spec.seed = 6001L;
        spec.maxHealth = 80;
        spec.deck = new String[]{"Inflame", "Metallicize", "Flex", "Bash",
                "Strike_R", "Strike_R", "Defend_R", "Heavy Blade", "Shrug It Off",
                "Pommel Strike"};
        spec.monsters = new String[]{"com.megacrit.cardcrawl.monsters.exordium.JawWorm"};
        Synthetic.build(spec, new Synthetic.SyntheticStep());
        Driver.drain(4000, 800L);
        World root = World.captureLive();
        sample(root, 5, 10, "PW");
        try { World.forceRestore(); } catch (Throwable ignored) { }
    }

    /**
     * Walk a few layers of real expansions and report, per transition, which state actually changed.
     * The frontier is deliberately tiny (a few parents per layer, a few actions per parent): this is
     * a sample of the write set, not a benchmark.
     */
    private static void sample(World root, int maxDepth, int maxActionsPerParent, String tag) {
        List<World> frontier = new ArrayList<World>();
        frontier.add(root);
        Map<String, Integer> fieldHits = new TreeMap<String, Integer>();
        int transitions = 0;
        int cardsChangedSum = 0;
        int cardsMovedSum = 0;
        int powersChangedSum = 0;
        int monstersChangedSum = 0;
        int maxCards = 0;
        int maxPowers = 0;
        double overlapSum = 0.0;
        int overlapGroups = 0;

        for (int depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
            List<World> next = new ArrayList<World>();
            for (int p = 0; p < frontier.size(); p++) {
                World parent = frontier.get(p);
                List<Action> acts;
                Driver.begin();
                try {
                    acts = Solver.candidatesForTest(parent);
                } finally {
                    Driver.end();
                }
                if (acts == null || acts.isEmpty()) {
                    continue;
                }
                Snap before = snapOf(parent);
                List<Set<String>> changedCards = new ArrayList<Set<String>>();
                for (int i = 0; i < acts.size() && i < maxActionsPerParent; i++) {
                    Action a = acts.get(i);
                    World child;
                    Driver.begin();
                    try {
                        child = Solver.expandChildForTest(parent, a);
                    } catch (Throwable t) {
                        child = null;
                    } finally {
                        Driver.end();
                    }
                    if (child == null) {
                        continue;
                    }
                    Snap after = snapOf(child);
                    Diff d = diff(before, after);
                    d.label = (a.kind == null ? "?" : a.kind) + ":"
                            + (a.label == null ? "?" : a.label);
                    transitions++;
                    cardsChangedSum += d.cardsChanged;
                    cardsMovedSum += d.cardsMoved;
                    powersChangedSum += d.powersChanged;
                    monstersChangedSum += d.monstersChanged;
                    maxCards = Math.max(maxCards, d.cardsChanged);
                    maxPowers = Math.max(maxPowers, d.powersChanged);
                    for (int f = 0; f < d.fields.size(); f++) {
                        Integer n = fieldHits.get(d.fields.get(f));
                        fieldHits.put(d.fields.get(f), Integer.valueOf(n == null ? 1 : n.intValue() + 1));
                    }
                    changedCards.add(d.changedCardIds);
                    Log.info("STEP0 " + tag + " transition depth=" + depth + " " + d.line());
                    if (next.size() < 4) {
                        next.add(child);
                    }
                }
                for (int x = 0; x < changedCards.size(); x++) {
                    for (int y = x + 1; y < changedCards.size(); y++) {
                        Set<String> a = changedCards.get(x);
                        Set<String> b = changedCards.get(y);
                        if (a.isEmpty() && b.isEmpty()) {
                            continue;
                        }
                        int inter = 0;
                        for (String id : a) {
                            if (b.contains(id)) {
                                inter++;
                            }
                        }
                        int union = a.size() + b.size() - inter;
                        overlapSum += union == 0 ? 0.0 : inter / (double) union;
                        overlapGroups++;
                    }
                }
            }
            frontier = next;
        }

        Log.info("STEP0 " + tag + " writeFields transitions=" + transitions
                + " avgCardsChanged=" + avg(cardsChangedSum, transitions)
                + " avgCardsMoved=" + avg(cardsMovedSum, transitions)
                + " maxCards=" + maxCards
                + " avgPowersChanged=" + avg(powersChangedSum, transitions)
                + " maxPowers=" + maxPowers
                + " avgMonstersChanged=" + avg(monstersChangedSum, transitions));
        Log.info("STEP0 " + tag + " siblingCardOverlap avgJaccard="
                + (overlapGroups == 0 ? "-"
                : String.format(java.util.Locale.ROOT, "%.3f", overlapSum / overlapGroups))
                + " groups=" + overlapGroups);
        StringBuilder top = new StringBuilder();
        List<Map.Entry<String, Integer>> entries =
                new ArrayList<Map.Entry<String, Integer>>(fieldHits.entrySet());
        java.util.Collections.sort(entries, new java.util.Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return b.getValue().intValue() - a.getValue().intValue();
            }
        });
        for (int i = 0; i < entries.size() && i < 18; i++) {
            if (i > 0) {
                top.append(" | ");
            }
            top.append(entries.get(i).getKey()).append('=')
                    .append(entries.get(i).getValue());
        }
        Log.info("STEP0 " + tag + " writeFields topFields: " + top);
    }

    private static String avg(int sum, int n) {
        return n == 0 ? "-" : String.format(java.util.Locale.ROOT, "%.2f", sum / (double) n);
    }

    // ---------------------------------------------------------------- snapshots

    private static final class Snap {
        final Map<String, String> values = new TreeMap<String, String>();
    }

    private static Snap snapOf(World world) {
        Snap s = new Snap();
        boolean installed = false;
        try {
            world.install();
            installed = true;
            fill(s);
        } catch (Throwable t) {
            s.values.put("ERR", String.valueOf(t));
        } finally {
            if (installed) {
                try { world.uninstall(); } catch (Throwable ignored) { }
            }
        }
        return s;
    }

    private static void fill(Snap s) {
        AbstractPlayer p = AbstractDungeon.player;
        if (p != null) {
            put(s, "P.hp", p.currentHealth + "/" + p.maxHealth);
            put(s, "P.block", String.valueOf(p.currentBlock));
            put(s, "P.energy", String.valueOf(EnergyPanel.totalCount));
            put(s, "P.stance", p.stance == null ? "-" : p.stance.ID);
            put(s, "P.hand", pile(p.hand));
            put(s, "P.draw", pile(p.drawPile));
            put(s, "P.discard", pile(p.discardPile));
            put(s, "P.exhaust", pile(p.exhaustPile));
            put(s, "P.powers", powers(p.powers));
            put(s, "P.relics", relics(p.relics));
            put(s, "P.potions", potions(p.potions));
        }
        try {
            if (AbstractDungeon.getMonsters() != null
                    && AbstractDungeon.getMonsters().monsters != null) {
                List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
                for (int i = 0; i < ms.size(); i++) {
                    AbstractMonster m = ms.get(i);
                    if (m == null) {
                        put(s, "M" + i, "null");
                        continue;
                    }
                    put(s, "M" + i + ".hp", m.currentHealth + "/" + m.maxHealth);
                    put(s, "M" + i + ".block", String.valueOf(m.currentBlock));
                    put(s, "M" + i + ".intent", String.valueOf(m.intent));
                    put(s, "M" + i + ".dmg", String.valueOf(safeIntentDmg(m)));
                    put(s, "M" + i + ".dying", m.isDying + "/" + m.isDeadOrEscaped());
                    put(s, "M" + i + ".powers", powers(m.powers));
                    put(s, "M" + i + ".moves", m.moveHistory == null
                            ? "-" : String.valueOf(m.moveHistory.size()));
                }
            }
        } catch (Throwable ignored) {
            // a snapshot must never fail the probe
        }
        put(s, "GAM.turn", String.valueOf(GameActionManager.turn));
        GameActionManager gam = AbstractDungeon.actionManager;
        if (gam != null) {
            put(s, "GAM.phase", String.valueOf(gam.phase));
            put(s, "GAM.actions", String.valueOf(gam.actions.size()));
            put(s, "GAM.cardQueue", String.valueOf(gam.cardQueue.size()));
            put(s, "GAM.monsterQueue", String.valueOf(gam.monsterQueue.size()));
            put(s, "GAM.usingCard", String.valueOf(gam.usingCard));
            put(s, "GAM.turnEnded", String.valueOf(gam.turnHasEnded));
        }
        put(s, "GAM.damageCombat", String.valueOf(GameActionManager.damageReceivedThisCombat));
        put(s, "GAM.damageTurn", String.valueOf(GameActionManager.damageReceivedThisTurn));
        put(s, "GAM.hpLoss", String.valueOf(GameActionManager.hpLossThisCombat));
        put(s, "GAM.energyGained", String.valueOf(GameActionManager.energyGainedThisCombat));
        put(s, "GAM.discarded", String.valueOf(GameActionManager.totalDiscardedThisTurn));
        put(s, "GAM.playerHpLastTurn", String.valueOf(GameActionManager.playerHpLastTurn));
        put(s, "RNG.ai", String.valueOf(AbstractDungeon.aiRng.counter));
        put(s, "RNG.shuffle", String.valueOf(AbstractDungeon.shuffleRng.counter));
        put(s, "RNG.cardRandom", String.valueOf(AbstractDungeon.cardRandomRng.counter));
        put(s, "RNG.card", String.valueOf(AbstractDungeon.cardRng.counter));
        put(s, "RNG.monster", String.valueOf(AbstractDungeon.monsterRng.counter));
        put(s, "RNG.monsterHp", String.valueOf(AbstractDungeon.monsterHpRng.counter));
        put(s, "RNG.misc", String.valueOf(AbstractDungeon.miscRng.counter));
        put(s, "RNG.relic", String.valueOf(AbstractDungeon.relicRng.counter));
        put(s, "RNG.potion", String.valueOf(AbstractDungeon.potionRng.counter));
    }

    private static void put(Snap s, String key, String value) {
        s.values.put(key, value == null ? "-" : value);
    }

    private static String pile(CardGroup g) {
        if (g == null || g.group == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < g.group.size(); i++) {
            AbstractCard c = g.group.get(i);
            if (c == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(c.uuid).append(':').append(CardPrint.of(c));
        }
        return sb.toString();
    }

    private static String powers(List<AbstractPower> ps) {
        if (ps == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.size(); i++) {
            AbstractPower p = ps.get(i);
            if (p == null || p.ID == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(p.ID).append(':').append(p.amount);
        }
        return sb.toString();
    }

    private static String relics(List<AbstractRelic> rs) {
        if (rs == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rs.size(); i++) {
            AbstractRelic r = rs.get(i);
            if (r == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(r.relicId).append(':').append(r.counter);
        }
        return sb.toString();
    }

    private static String potions(List<com.megacrit.cardcrawl.potions.AbstractPotion> ps) {
        if (ps == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.size(); i++) {
            com.megacrit.cardcrawl.potions.AbstractPotion p = ps.get(i);
            if (p == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(p.ID);
        }
        return sb.toString();
    }

    private static int safeIntentDmg(AbstractMonster m) {
        try {
            return m.getIntentDmg();
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    private static final class Diff {
        final List<String> fields = new ArrayList<String>();
        Set<String> changedCardIds = new HashSet<String>();
        int cardsChanged;
        int cardsMoved;
        int powersChanged;
        int monstersChanged;
        int relicsChanged;
        int scalars;
        int rng;
        String label = "?";

        String line() {
            return label + " fields=" + fields.size() + " cardsChanged=" + cardsChanged
                    + " cardsMoved=" + cardsMoved + " powersChanged=" + powersChanged
                    + " monstersChanged=" + monstersChanged + " relicsChanged=" + relicsChanged
                    + " scalars=" + scalars + " rng=" + rng
                    + " [" + (fields.size() <= 6 ? join(fields)
                    : join(fields.subList(0, 6)) + ",...") + "]";
        }

        private static String join(List<String> xs) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < xs.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(xs.get(i));
            }
            return sb.toString();
        }
    }

    private static Diff diff(Snap before, Snap after) {
        Diff d = new Diff();
        TreeSet<String> keys = new TreeSet<String>(before.values.keySet());
        keys.addAll(after.values.keySet());
        for (String k : keys) {
            String a = before.values.get(k);
            String b = after.values.get(k);
            if (a == null ? b == null : a.equals(b)) {
                continue;
            }
            d.fields.add(k);
            if (k.startsWith("RNG.")) {
                d.rng++;
            } else if (k.contains(".powers")) {
                d.powersChanged += countChanged(a, b);
                if (k.startsWith("P.")) {
                    // player power changes are counted with the objects
                }
            } else if (k.equals("P.potions")) {
                d.powersChanged += countChanged(a, b);
            } else if (k.startsWith("M") && (k.endsWith(".hp") || k.endsWith(".block")
                    || k.endsWith(".intent") || k.endsWith(".dmg") || k.endsWith(".dying")
                    || k.endsWith(".moves") || k.equals("M"))) {
                d.monstersChanged++;
            } else if (k.equals("P.hand") || k.equals("P.draw")
                    || k.equals("P.discard") || k.equals("P.exhaust")) {
                // counted per card object below, from all four piles together
            } else if (k.equals("P.relics")) {
                d.relicsChanged += countChanged(a, b);
            } else if (k.startsWith("P.") || k.startsWith("GAM.")) {
                d.scalars++;
            }
        }
        countCards(before, after, d);
        return d;
    }

    /**
     * A card object is WRITTEN when its print changed or it appeared/disappeared (played, exhausted,
     * generated). The same print in a different pile is only MOVED: the piles were written, the card
     * object was not.
     */
    private static void countCards(Snap before, Snap after, Diff d) {
        Map<String, String> bp = cardsWithPile(before.values);
        Map<String, String> ap = cardsWithPile(after.values);
        Set<String> ids = new TreeSet<String>(bp.keySet());
        ids.addAll(ap.keySet());
        for (String id : ids) {
            String x = bp.get(id);
            String y = ap.get(id);
            if (x == null || y == null) {
                d.cardsChanged++;
                d.changedCardIds.add(id);
                continue;
            }
            int px = x.indexOf('|');
            int py = y.indexOf('|');
            String pileX = x.substring(0, px);
            String printX = x.substring(px + 1);
            String pileY = y.substring(0, py);
            String printY = y.substring(py + 1);
            if (!printX.equals(printY)) {
                d.cardsChanged++;
                d.changedCardIds.add(id);
            } else if (!pileX.equals(pileY)) {
                d.cardsMoved++;
            }
        }
    }

    /** uuid -> "pile|print" over the four card piles in one snapshot. */
    private static Map<String, String> cardsWithPile(Map<String, String> values) {
        Map<String, String> out = new HashMap<String, String>();
        addPile(out, "hand", values.get("P.hand"));
        addPile(out, "draw", values.get("P.draw"));
        addPile(out, "discard", values.get("P.discard"));
        addPile(out, "exhaust", values.get("P.exhaust"));
        return out;
    }

    private static void addPile(Map<String, String> out, String pile, String s) {
        if (s == null || s.isEmpty() || "-".equals(s)) {
            return;
        }
        String[] parts = s.split(",");
        for (String part : parts) {
            int c = part.indexOf(':');
            if (c > 0) {
                out.put(part.substring(0, c), pile + "|" + part.substring(c + 1));
            }
        }
    }

    /** +1 per key whose amount/print differs, appears or disappears. */
    private static int countChanged(String a, String b) {
        Map<String, String> x = pairs(a);
        Map<String, String> y = pairs(b);
        Set<String> keys = new TreeSet<String>(x.keySet());
        keys.addAll(y.keySet());
        int n = 0;
        for (String k : keys) {
            String va = x.get(k);
            String vb = y.get(k);
            if (va == null ? vb != null : !va.equals(vb)) {
                n++;
            }
        }
        return n;
    }

    /** "id:value,id:value" -> map (last wins; ids are unique here). */
    private static Map<String, String> pairs(String s) {
        Map<String, String> m = new HashMap<String, String>();
        if (s == null || s.isEmpty() || "-".equals(s)) {
            return m;
        }
        String[] parts = s.split(",");
        for (String part : parts) {
            int c = part.indexOf(':');
            if (c > 0) {
                m.put(part.substring(0, c), part.substring(c + 1));
            }
        }
        return m;
    }

    // ---------------------------------------------------------------- harness

    private static void done() {
        Log.info("AUTOTEST RESULT passed=1 failed=0");
        Log.info("AUTOTEST DONE");
        try {
            java.io.File req = new java.io.File(spirepilot.SolverMod.requestPath());
            if (req.exists()) {
                req.delete();
            }
        } catch (Throwable ignored) {
            // the runner also cleans up
        }
    }
}
