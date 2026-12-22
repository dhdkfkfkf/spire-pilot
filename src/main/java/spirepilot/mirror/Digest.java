package spirepilot.mirror;

import com.megacrit.cardcrawl.actions.GameActionManager;
import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.cards.CardGroup;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.monsters.AbstractMonster;
import com.megacrit.cardcrawl.powers.AbstractPower;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import com.megacrit.cardcrawl.ui.panels.EnergyPanel;

import java.util.List;

/**
 * A readable fingerprint of the current combat state.
 *
 * <p>Two uses, both load-bearing:
 *
 * <ul>
 *   <li><b>Transposition dedupe</b> in the search: two branches that reached the same fight are one
 *       node. The digest is deliberately readable rather than a hash, because when a search result
 *       looks wrong the first question is "are these two states actually the same".</li>
 *   <li><b>Proof that the live game was not touched</b>: the harness takes the live digest before a
 *       search and after it, and compares. A solver that mirrors state but leaks one write shows up
 *       as a changed digest, which is a functional test rather than a code review.</li>
 * </ul>
 */
public final class Digest {

    private Digest() {
    }

    /**
     * G2 (task G): when true, {@link #ofCurrent()} folds potion slots, relic counters and orb
     * amounts into the digest. Off by default, so production output is byte-identical to before.
     * Set from {@code search.keyExtras} at each search entry; gates may set it directly.
     */
    private static boolean keyExtras;

    public static void setKeyExtras(boolean on) {
        keyExtras = on;
    }

    public static String ofCurrent() {
        return ofCurrent(keyExtras);
    }

    /**
     * P0 (execution audit): the digest used to verify a plan against the live fight. It is the same
     * readable fingerprint with the decision-relevant extras ALWAYS on -- potion slots, relic
     * counters and orb amounts (R15 in docs/JUDGMENT.md says relic counters must be compared).
     *
     * <p>This is deliberately a different profile from {@link #ofCurrent()}: the search key must
     * stay cheap and byte-identical (S291/ROADMAP-1.8), while execution correctness must not miss a
     * consumed relic counter or a changed orb. Do not switch the search default; use this method at
     * the execution boundary only.
     *
     * <p>2.0.13 (player report 2026-12-14): the execution profile also stops annotating
     * {@code costForTurn} outside the HAND. A card just played to the discard pile keeps the
     * temporary {@code (0)} in the live game until the turn ends, while a sandbox copy can lose it
     * on the way through the play/reset path -- the plan then read "X=…BreakSky+" vs the live
     * "X=…BreakSky+(0)" and 半自动 stopped, 全自动 re-solved in a loop. The temporary cost of a card
     * that is not in hand cannot change this turn's legal plays; the hand keeps it because energy
     * arithmetic depends on it.
     */
    public static String ofCurrentForExecution() {
        return ofCurrent(true, true);
    }

    public static String ofCurrent(boolean extras) {
        return ofCurrent(extras, false);
    }

    /**
     * @param handOnlyCost execution profile: annotate {@code costForTurn} on hand cards only, so a
     *                     transient temporary cost on a discarded/drawn card (which the live game and
     *                     a sandbox can reset at different moments) is not read as a changed board.
     */
    private static String ofCurrent(boolean extras, boolean handOnlyCost) {
        // B192 round 2 (upstream 1.0.4): own the live mod statics BEFORE the digest is taken. The
        // quick-search pre-check compares this digest against one taken after the capture; when the
        // capture registers a new dynamic root (a pet field that was null a moment ago, say) the
        // sc= line appeared only on the second read and the search aborted with "LIVE STATE
        // CHANGED" -- a false alarm caused by our own bookkeeping. Syncing here makes both reads
        // see the same root set. sync() is a no-op inside a window, so this costs one read pass.
        StaticEntities.sync();
        FengyunStatics.sync();
        StringBuilder sb = new StringBuilder(256);
        try {
            // Death is terminal. The exact turn counter, hand/discard split and monster intent after
            // a lethal hit are engine bookkeeping, not a position the player can act from; different
            // mods stop their death paths at slightly different points (Shion/KamiShion are one).
            // Keep the digest deliberately coarse here so a dead plan is compared as a dead plan,
            // not rejected for the shape of its corpse.
            com.megacrit.cardcrawl.characters.AbstractPlayer terminal = AbstractDungeon.player;
            if (terminal != null && (terminal.isDead || terminal.currentHealth <= 0)) {
                return "|dead";
            }
            GameActionManager gam = AbstractDungeon.actionManager;
            sb.append("t=").append(GameActionManager.turn);
            if (gam != null) {
                sb.append(" ph=").append(gam.phase)
                        .append(" q=").append(gam.actions.size())
                        .append("/").append(gam.cardQueue.size())
                        .append("/").append(gam.monsterQueue.size())
                        .append(" use=").append(gam.usingCard ? 1 : 0)
                        .append(" end=").append(gam.turnHasEnded ? 1 : 0);
            }
            AbstractPlayer p = AbstractDungeon.player;
            if (p != null) {
                sb.append(" | P hp=").append(p.currentHealth).append("/").append(p.maxHealth)
                        .append(" b=").append(p.currentBlock)
                        .append(" e=").append(EnergyPanel.totalCount)
                        // 2.0.10: the base energy is what the next turn recharges to. A card or a
                        // mod that moves it mid-combat changes every later turn's energy, so two
                        // boards that differ only there must not share a transposition key.
                        .append(" em=").append(p.energy == null ? "-" : p.energy.energyMaster)
                        .append(" st=").append(p.stance == null ? "-" : p.stance.name)
                        .append(" pw=").append(powers(p.powers))
                        .append(" rl=").append(relics(p.relics, extras))
                        .append(" or=").append(orbs(p.orbs, extras));
                // G2: potion slots only enter the key when the profile asks for them.
                if (extras) {
                    sb.append(" ep=").append(potionSlots(p.potions));
                }
                // FGO keeps its gauge in a mod static scalar, not on the player. Without it two
                // positions that differ only in 宝具值 would share a transposition key.
                int fgoNp = FgoNoble.gaugeForDigest();
                if (fgoNp >= 0) {
                    sb.append(" np=").append(fgoNp);
                }
                // The Fern wand's charge and rate are SpireFields on the player, not powers.
                String fern = FernWand.digest();
                if (!fern.isEmpty()) {
                    sb.append(" fern=").append(fern);
                }
                // 字修 合/拆: the turn counters live in the mod, and 墨迹未干 is an identity set over
                // the hand. Two boards with the same hand but a different fresh mask have different
                // legal splits, so they must not share a transposition.
                String zixiu = ZixiuFusion.digest();
                if (!zixiu.isEmpty()) {
                    sb.append(" zx=").append(zixiu);
                }
                // 送葬人作者 2026-11-21: the mod's pending settle work is a queue inside the mod, not
                // a power on the player, so two boards that differ only in that queue used to merge
                // into one transposition. The probe answers null without the mod (byte-identical
                // digest there) and carries the depth when it is there.
                Integer szPending = SongZangRenBridge.pendingDepth();
                if (szPending != null) {
                    sb.append(" sz=").append(szPending.intValue());
                }
                // VUPShionMod (紫音): the player's fin-funnel levels and the static char-panel
                // counters decide damage/block/triggers without living in powers or piles.
                String shion = ShionBridge.digest();
                if (!shion.isEmpty()) {
                    sb.append(" sh=").append(shion);
                }
                // 梵高 (fangao): x/broken/frenzy, thresholds and all per-turn VincentBuffs flags
                // decide how the next card and palette resolve without living in powers or piles.
                // Empty unless the mod is loaded and the player is Vincent.
                String fangao = FangaoBridge.digest();
                if (!fangao.isEmpty()) {
                    sb.append(" fg=").append(fangao);
                }
                sb.append(" H=").append(pile(p.hand));
                // 2.0.13: the execution profile annotates temporary cost on the HAND only; see
                // ofCurrentForExecution(). The search key keeps the old annotations byte-for-byte.
                sb.append(" D=").append(pile(p.drawPile, !handOnlyCost));
                sb.append(" X=").append(pile(p.discardPile, !handOnlyCost));
                sb.append(" E=").append(pile(p.exhaustPile, false));
            }
            if (AbstractDungeon.getMonsters() != null
                    && AbstractDungeon.getMonsters().monsters != null) {
                List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
                for (int i = 0; i < ms.size(); i++) {
                    AbstractMonster m = ms.get(i);
                    sb.append(" | M").append(i).append('=');
                    if (m == null) {
                        sb.append("null");
                        continue;
                    }
                    sb.append(m.id).append(':').append(m.currentHealth).append('/')
                            .append(m.maxHealth).append(" b=").append(m.currentBlock)
                            .append(" in=").append(m.intent)
                            .append(" mv=").append(intentHits(m))
                            .append(" dm=").append(safeIntentDmg(m))
                            .append(" pw=").append(powers(m.powers))
                            .append(" d=").append(m.isDying ? 1 : 0)
                            .append(m.isDeadOrEscaped() ? 1 : 0);
                }
            }
            // B192 (upstream 1.0.4): a battle entity owned through a STATIC (a mod's pet, a static
            // power) is part of the position even though it hangs off no pile or monster list. One
            // short segment per such root: "sc=Osty#1a2b3c4d" with the pet's HP/max/block/death
            // flags folded in. Empty when no static root is owned, so a vanilla fight's digest is
            // unchanged.
            sb.append(StaticEntities.fingerprintLine());
            // S389: Fengyun keeps turn/combat state in statics. The World now carries them per
            // branch; the digest must name them too, or the plan cache/settle/full-auto re-solve
            // treats a plan built under one free-copy/once-per-turn state as valid under another.
            // Empty when the mod is absent, so vanilla keys stay byte-identical.
            // Fengyun's normal state is Fengyun.combatState; a future off-character simulation may
            // instead carry it in the hidden power "fengyun:CombatState" (its .state field).
            // FengyunStatics checks the player field first and the power second, so fy= follows both.
            String fengyun = FengyunStatics.digest();
            if (!fengyun.isEmpty()) {
                sb.append(" | fy=").append(fengyun);
            }
            // 2.0.22: Downfall / Replay combat state that the World mirrors but the standard digest
            // fields do not name (ghostflames, function queue, spellbook, shuffle stream, ...).
            // Empty when none of those mods is loaded, so vanilla keys stay byte-identical.
            String modState = ModStateDigest.digest();
            if (!modState.isEmpty()) {
                sb.append(" | md=").append(modState);
            }
        } catch (Throwable t) {
            sb.append(" | unreadable:").append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }

    /**
     * P0 (execution audit): how a settled live board differs from the board the plan predicted.
     *
     * <p>NONE means the stable digests are equal. RESOURCE means a decision-relevant resource moved
     * (HP/block/energy/powers/potions/relic counters/orbs): the step itself completed, but the rest
     * of the plan was ranked on different numbers. POSITION means the position itself moved (turn,
     * hand/piles, monster state): the cursor's remaining steps may not even apply. UNKNOWN means a
     * segment we cannot attribute -- mod bridges, static battle entities, or an unreadable state.
     *
     * <p>The policy in {@code Gameplay} treats RESOURCE/POSITION/UNKNOWN as "the remaining plan is
     * not trustworthy"; only NONE continues. This classification replaces the old note-and-continue
     * drift branch.
     */
    public enum Diff { NONE, RESOURCE, POSITION, UNKNOWN }

    public static Diff classifyForExecution(String expectedDigest, String actualDigest) {
        String expected = stable(expectedDigest == null ? "" : expectedDigest);
        String actual = stable(actualDigest == null ? "" : actualDigest);
        if (expected.equals(actual)) {
            return Diff.NONE;
        }
        if (expected.contains("unreadable:") || actual.contains("unreadable:")) {
            return Diff.UNKNOWN;
        }
        String[] es = expected.split("\\|");
        String[] as = actual.split("\\|");
        if (es.length != as.length) {
            return Diff.UNKNOWN;
        }
        Diff worst = Diff.NONE;
        for (int i = 0; i < es.length; i++) {
            String x = es[i].trim();
            String y = as[i].trim();
            if (x.equals(y)) {
                continue;
            }
            worst = worse(worst, classifySegment(x, y));
        }
        return worst;
    }

    /** The first segment/token that differs, for the stop line and the log. Never null. */
    public static String firstDifference(String expectedDigest, String actualDigest) {
        String expected = stable(expectedDigest == null ? "" : expectedDigest);
        String actual = stable(actualDigest == null ? "" : actualDigest);
        if (expected.equals(actual)) {
            return "none";
        }
        String[] es = expected.split("\\|");
        String[] as = actual.split("\\|");
        int n = Math.min(es.length, as.length);
        for (int i = 0; i < n; i++) {
            String x = es[i].trim();
            String y = as[i].trim();
            if (x.equals(y)) {
                continue;
            }
            String[] xs = x.split(" ");
            String[] ys = y.split(" ");
            for (int k = 0; k < Math.min(xs.length, ys.length); k++) {
                if (!xs[k].equals(ys[k])) {
                    return xs[k] + " -> " + ys[k];
                }
            }
            return x + " -> " + y;
        }
        return "segment count " + es.length + " -> " + as.length;
    }

    private static Diff classifySegment(String x, String y) {
        String tag = segmentTag(x);
        if ("t".equals(tag) || "M".equals(tag)) {
            return Diff.POSITION;
        }
        if ("sc".equals(tag)) {
            return Diff.UNKNOWN;
        }
        // Fengyun's static combat state (free copy, once-per-turn damage, counters) and the
        // Downfall/Replay mod state segment decide legal plays, damage and choices, so a change
        // invalidates the remaining line; treat both as POSITION.
        if ("fy".equals(tag) || "md".equals(tag)) {
            return Diff.POSITION;
        }
        if ("P".equals(tag)) {
            return classifyPlayer(x, y);
        }
        return Diff.UNKNOWN;
    }

    /**
     * The player segment's fields, sliced on the known key boundaries. Values may contain spaces
     * ("rl=Burning Blood", "ep=Potion Slot"), so splitting on spaces would cut a value in half and
     * misattribute it -- the P0 gate caught exactly that.
     */
    private static final java.util.regex.Pattern PLAYER_KEY = java.util.regex.Pattern.compile(
            "(?:^|\\s)(hp|b|e|em|st|pw|rl|or|ep|H|D|X|E|np|fern|zx|sz|fg)=");

    private static java.util.Map<String, String> playerFields(String segment) {
        java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<String, String>();
        java.util.regex.Matcher m = PLAYER_KEY.matcher(segment);
        java.util.ArrayList<String> keys = new java.util.ArrayList<String>();
        java.util.ArrayList<Integer> keyStarts = new java.util.ArrayList<Integer>();
        java.util.ArrayList<Integer> valueStarts = new java.util.ArrayList<Integer>();
        while (m.find()) {
            keys.add(m.group(1));
            keyStarts.add(m.start());
            valueStarts.add(m.end());
        }
        for (int i = 0; i < keys.size(); i++) {
            int end = i + 1 < keys.size() ? keyStarts.get(i + 1) : segment.length();
            out.put(keys.get(i), segment.substring(valueStarts.get(i), end).trim());
        }
        return out;
    }

    private static Diff classifyPlayer(String x, String y) {
        java.util.Map<String, String> xs = playerFields(x);
        java.util.Map<String, String> ys = playerFields(y);
        if (!xs.keySet().equals(ys.keySet())) {
            return Diff.UNKNOWN;
        }
        Diff worst = Diff.NONE;
        for (String key : xs.keySet()) {
            if (xs.get(key).equals(ys.get(key))) {
                continue;
            }
            if ("H".equals(key) || "D".equals(key) || "X".equals(key) || "E".equals(key)) {
                worst = worse(worst, Diff.POSITION);
            } else if ("hp".equals(key) || "b".equals(key) || "e".equals(key)
                    || "em".equals(key)
                    || "st".equals(key) || "pw".equals(key) || "rl".equals(key)
                    || "or".equals(key) || "ep".equals(key)) {
                worst = worse(worst, Diff.RESOURCE);
            } else {
                // Mod bridges (np/fern/zx/sz/fg) and anything we cannot attribute.
                worst = worse(worst, Diff.UNKNOWN);
            }
        }
        return worst;
    }

    private static String segmentTag(String segment) {
        if (segment.startsWith("t=")) {
            return "t";
        }
        if (segment.equals("P") || segment.startsWith("P ")) {
            return "P";
        }
        if (segment.startsWith("M")) {
            return "M";
        }
        if (segment.startsWith("sc=")) {
            return "sc";
        }
        if (segment.startsWith("fy=")) {
            return "fy";
        }
        if (segment.startsWith("md=")) {
            return "md";
        }
        return "?";
    }

    private static Diff worse(Diff a, Diff b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    /**
     * The prediction-stable part of a digest: what a plan step must reproduce.
     *
     * <p>Two things in the raw digest are transient and must never decide whether a plan was right:
     *
     * <ul>
     *   <li>the action-manager phase/queues (`ph=`, `q=`, `use=`, `end=`) -- the same state reads
     *       EXECUTING_ACTIONS in one frame and WAITING_ON_USER in the next;</li>
     *   <li>everything about a monster that is already dying (`d=11`, or 0 HP): its POWERS, its
     *       intent, its hit count and its damage. The live game clears the powers when the death
     *       animation ends and the monster never acts again, so this is display-only; comparing it
     *       used to trigger a replan on a kill (B19) and, when a mod power also moved the shown
     *       damage, another one mid-turn (B41).</li>
     * </ul>
     */
    public static String stable(String digest) {
        if (digest == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(digest.length());
        for (int i = 0; i < digest.length(); i++) {
            char c = digest.charAt(i);
            if (c != '|') {
                out.append(c);
            } else {
                out.append('|');
            }
        }
        String[] parts = out.toString().split("\\|");
        StringBuilder sb = new StringBuilder(digest.length());
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.startsWith("ph=") || part.startsWith("q=") || part.startsWith("use=")
                    || part.startsWith("end=")) {
                continue;
            }
            if (part.startsWith("P ")) {
                sb.append('|').append(part);
                continue;
            }
            if (part.startsWith("M")) {
                sb.append('|').append(monsterStable(part));
                continue;
            }
            sb.append('|').append(part);
        }
        // B167 (user m18895): the transient fields live INSIDE the first segment
        // ("t=3 ph=EXECUTING_ACTIONS q=3/0/0 use=0 end=0"), so the skip loop above never saw them
        // as parts of their own and only "ph=" was ever stripped (by a plain replace). A frame that
        // had three actions queued therefore produced a different "stable" digest than the same
        // position one frame later -- which made the plan cache miss on a reload and made the
        // "only transient fields moved" check fire on the wrong field. Strip the four tokens
        // wherever they appear in a segment.
        String s = sb.toString();
        // P0 fix: `\S` includes the segment separator `|`, so `end=\S+` used to eat the `|` before
        // `P` and merge the player segment into the turn segment. Equality still worked (both sides
        // merged the same way), but any per-segment reader saw the player tokens as part of `t=`.
        s = s.replaceAll(" ph=[^\\s|]+", "").replaceAll(" q=[^\\s|]+", "")
                .replaceAll(" use=[^\\s|]+", "").replaceAll(" end=[^\\s|]+", "");
        // 2.0.26 compatibility-first: generic mod-relic state (@hash) stays in the search key so
        // branches remain distinct, but is NOT a prediction-stable execution fact. Curated mod
        // state (md=/fy=) remains hard; an unknown mod field that ticks or differs by one frame
        // must not invalidate the rest of a plan. Same for any soft extra stamped with @.
        s = s.replaceAll("@[0-9a-fA-F]+", "");
        return s;
    }

    /**
     * The comparable form of one monster segment
     * (`M0=AcidSlime_S:0/9 b=0 in=ATTACK mv=1 dm=3 pw=CaiNongMod:NongBaiPower-1 d=11`).
     *
     * <p>A monster that is already dying (or at 0 HP) never acts again, so everything describing
     * "what it would do" is display noise for a prediction check: the live game clears its powers
     * when the 1.5 s death animation finishes
     * (`AbstractMonster.updateDeathAnimation()` -> `this.powers.clear()`,
     * build/gm2/.../monsters/AbstractMonster.java:853-860), while a sandbox snapshot taken right
     * after the kill still carries them. CaiNong's NongBaiPower then reports its intent damage as 3
     * instead of 4 (atDamageFinalGive x0.75), and that difference used to be read as "the board
     * changed", which cost a full replan in the middle of a turn (B41). Powers and intent of a
     * LIVE monster are always compared.
     */
    public static String monsterStable(String part) {
        if (part == null) {
            return "";
        }
        if (!part.startsWith("M")) {
            return part;
        }
        boolean dying = part.contains(" d=11") || part.contains(":0/");
        if (!dying) {
            return part;
        }
        // B75 (m21295): a power name may contain spaces ("Curl Up10", "Curl Up9"), so splitting the
        // whole segment on ' ' left the tail of "pw=Curl Up10" behind as a bare "Up10" token and the
        // two digests never matched. Drop the whole powers span (up to the next marker) first.
        String seg = part;
        int pwAt = seg.indexOf(" pw=");
        if (pwAt >= 0) {
            int dAt = seg.indexOf(" d=", pwAt);
            seg = dAt >= 0 ? seg.substring(0, pwAt) + seg.substring(dAt) : seg.substring(0, pwAt);
        }
        StringBuilder sb = new StringBuilder(seg.length());
        for (String token : seg.split(" ")) {
            if (token.isEmpty() || token.startsWith("in=") || token.startsWith("mv=")
                    || token.startsWith("dm=") || token.startsWith("pw=")) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(token);
        }
        return sb.toString();
    }

    /** A cheap 64-bit progress hash for stall detection; allocation-free on purpose. */
    public static long progressHash() {
        long h = 1469598103934665603L;
        try {
            GameActionManager gam = AbstractDungeon.actionManager;
            if (gam != null) {
                h = mix(h, gam.actions.size());
                h = mix(h, gam.cardQueue.size());
                h = mix(h, gam.monsterQueue.size());
                h = mix(h, gam.usingCard ? 1 : 0);
                h = mix(h, gam.turnHasEnded ? 1 : 0);
                h = mix(h, GameActionManager.turn);
                h = mix(h, gam.phase == null ? 0 : gam.phase.ordinal());
            }
            AbstractPlayer p = AbstractDungeon.player;
            if (p != null) {
                h = mix(h, p.currentHealth);
                h = mix(h, p.currentBlock);
                h = mix(h, p.hand == null ? 0 : p.hand.size());
            }
            h = mix(h, EnergyPanel.totalCount);
            if (AbstractDungeon.getMonsters() != null
                    && AbstractDungeon.getMonsters().monsters != null) {
                List<AbstractMonster> ms = AbstractDungeon.getMonsters().monsters;
                for (int i = 0; i < ms.size(); i++) {
                    AbstractMonster m = ms.get(i);
                    if (m == null) {
                        continue;
                    }
                    h = mix(h, m.currentHealth);
                    h = mix(h, m.currentBlock);
                }
            }
        } catch (Throwable t) {
            h ^= System.nanoTime();
        }
        return h;
    }

    private static long mix(long h, int v) {
        h ^= (v & 0xffffffffL);
        h *= 1099511628211L;
        return h;
    }

    private static int safeIntentDmg(AbstractMonster m) {
        try {
            return m.getIntentDmg();
        } catch (Throwable t) {
            return -999;
        }
    }

    private static int intentHits(AbstractMonster m) {
        try {
            Object v = spirepilot.reflect.Reflect.get(
                    spirepilot.reflect.Reflect.find(AbstractMonster.class, "intentMultiAmt"), m);
            int n = v instanceof Integer ? ((Integer) v).intValue() : 0;
            return n > 0 && n <= 15 ? n : 1;
        } catch (Throwable t) {
            return 1;
        }
    }

    private static String pile(CardGroup g) {
        return pile(g, true);
    }

    /**
     * B76 (m21391): a card in the exhaust pile is reset one second later in the live game
     * ({@code ExhaustCardEffect.update()} -> {@code resetAttributes()}), so whatever per-turn cost it
     * still carries is a matter of how long that frame took, never a fact a plan must reproduce.
     * Pass {@code annotateCost = false} for the exhaust pile, the other piles keep it.
     */
    private static String pile(CardGroup g, boolean annotateCost) {
        if (g == null || g.group == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder(g.group.size() * 9);
        for (int i = 0; i < g.group.size(); i++) {
            AbstractCard c = g.group.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append(c == null ? "?" : c.cardID);
            if (c != null && c.upgraded) {
                sb.append('+');
            }
            if (annotateCost && c != null && c.costForTurn != c.cost) {
                sb.append('(').append(c.costForTurn).append(')');
            }
            // Per-copy state the card itself carries: two copies with the same cardID and the same
            // upgrade are NOT interchangeable once one of them has counted something (base game
            // Blood for Blood / Rampage, and most mod cards keep their counter in `misc`). The rules
            // live in CardPrint so the digest and the identity matcher can never disagree about what
            // "the same card" means (2026-11-02, user m02302).
            if (c != null) {
                sb.append(CardPrint.digestExtra(c));
                sb.append(ModStateDigest.cardExtra(c));
            }
        }
        return sb.toString();
    }

    private static String powers(List<AbstractPower> ps) {
        if (ps == null || ps.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.size(); i++) {
            AbstractPower p = ps.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append(p == null ? "?" : p.ID + p.amount);
        }
        return sb.toString();
    }

    private static String relics(List<AbstractRelic> rs, boolean extras) {
        if (rs == null || rs.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rs.size(); i++) {
            AbstractRelic r = rs.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (r == null) {
                sb.append("?");
            } else {
                String extra = ModStateDigest.relicExtra(r);
                if (extras) {
                    // G2: fold the relic's counter in so a Nunchaku at 0 and at 7 differ.
                    sb.append(r.relicId).append('#').append(r.counter).append(extra);
                } else {
                    sb.append(r.relicId).append(extra);
                }
            }
        }
        return sb.toString();
    }

    private static String orbs(List<com.megacrit.cardcrawl.orbs.AbstractOrb> os, boolean extras) {
        if (os == null || os.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < os.size(); i++) {
            com.megacrit.cardcrawl.orbs.AbstractOrb o = os.get(i);
            if (i > 0) {
                sb.append(',');
            }
            if (o == null) {
                sb.append("?");
            } else if (extras) {
                // G2: append evoke/passive amounts; a field we cannot read is "-".
                String evoke;
                String passive;
                try {
                    evoke = String.valueOf(o.evokeAmount);
                    passive = String.valueOf(o.passiveAmount);
                } catch (Throwable t) {
                    evoke = "-";
                    passive = "-";
                }
                sb.append(o.ID).append('/').append(evoke).append('/').append(passive);
            } else {
                sb.append(o.ID);
            }
        }
        return sb.toString();
    }

    /** G2: fixed-order potion slot IDs; empty slots use a stable placeholder. */
    private static String potionSlots(java.util.ArrayList<com.megacrit.cardcrawl.potions.AbstractPotion> ps) {
        if (ps == null || ps.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            com.megacrit.cardcrawl.potions.AbstractPotion potion = ps.get(i);
            String id;
            try {
                id = potion == null || potion.ID == null ? "Potion Slot" : potion.ID;
            } catch (Throwable t) {
                id = "Potion Slot";
            }
            sb.append(id);
        }
        return sb.toString();
    }
}
