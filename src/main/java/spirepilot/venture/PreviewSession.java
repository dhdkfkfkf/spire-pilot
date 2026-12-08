package spirepilot.venture;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.characters.AbstractPlayer;
import com.megacrit.cardcrawl.dungeons.AbstractDungeon;
import com.megacrit.cardcrawl.relics.AbstractRelic;
import spirepilot.mirror.World;
import spirepilot.scenario.Synthetic;
import spirepilot.search.QuickSession;
import spirepilot.search.Solver;
import spirepilot.util.Log;

/**
 * 2.0.1 (user): ONE "求解预览" button. It previews every combat kind reachable from the current
 * map row (普通/精英/Boss), one at a time, then recommends the best branch and moves the map marker
 * to a node of that kind.
 *
 * <p>Only one synthetic World exists at a time. Finished kinds keep a one-line result, so the panel
 * can compare them without accumulating worlds. Leaving the map, entering combat, changing the
 * board or closing the panel clears everything.
 */
public final class PreviewSession {

    public enum State { IDLE, RUNNING, PAUSED, DONE, FAILED }

    private static final long BUDGET_MS = 4000L;
    private static final long SLICE_MS = 40L;

    private static final class Branch {
        final boolean win;
        final int endHp;
        final int turns;
        final long millis;

        Branch(boolean win, int endHp, int turns, long millis) {
            this.win = win;
            this.endHp = endHp;
            this.turns = turns;
            this.millis = millis;
        }
    }

    private static QuickSession job;
    private static World preview;
    private static Solver.Result result;
    private static State state = State.IDLE;
    private static String currentKind = "";
    private static String message = "";
    private static int startHp;
    private static long pausedAt;

    private static final java.util.List<String> queue =
            new java.util.ArrayList<String>();
    private static int queueAt;
    private static final java.util.Map<String, Branch> branches =
            new java.util.LinkedHashMap<String, Branch>();
    private static String recommendedKind = "";
    private static int recommendedRow = -1;
    private static int recommendedCol = -1;
    private static String recommendedText = "";

    private PreviewSession() {
    }

    public static State state() {
        return state;
    }

    public static String message() {
        return message;
    }

    public static java.util.List<String> kinds() {
        return spirepilot.Gameplay.previewKinds();
    }

    public static boolean available() {
        return !kinds().isEmpty();
    }

    /** The kind the finished comparison chose; empty until all previews finish. */
    public static String recommendedKind() {
        return recommendedKind == null || recommendedKind.isEmpty() ? null : recommendedKind;
    }

    /** The exact first node the preview recommends, or null. */
    public static int[] recommendedNode() {
        return recommendedRow < 0 ? null : new int[]{recommendedRow, recommendedCol};
    }

    public static String label() {
        if (state == State.RUNNING) {
            return "停止求解";
        }
        if (state == State.PAUSED) {
            return "继续求解";
        }
        if (state == State.DONE || state == State.FAILED) {
            return "重新求解";
        }
        return "求解预览";
    }

    /** One press: start all branches, pause, resume, or rebuild. */
    public static void toggle() {
        if (state == State.RUNNING) {
            state = State.PAUSED;
            pausedAt = System.currentTimeMillis();
            message = "求解预览已停止（再点继续，或离开地图后自动清理）";
            return;
        }
        if (state == State.PAUSED && job != null) {
            if (pausedAt > 0) {
                job.compensatePause(System.currentTimeMillis() - pausedAt);
                pausedAt = 0;
            }
            state = State.RUNNING;
            message = "求解预览继续…";
            return;
        }
        startAll();
    }

    /** Compact comparison: "普通 4回合/1.2s · 精英 6回合/3.4s". */
    public static String resultsText() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Branch> e : branches.entrySet()) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            Branch b = e.getValue();
            sb.append(e.getKey()).append(' ').append(b.turns).append("回合/")
                    .append(String.format(java.util.Locale.ROOT, "%.1f", b.millis / 1000.0))
                    .append('s');
        }
        return sb.toString();
    }

    public static void tick() {
        if (state != State.RUNNING || job == null) {
            return;
        }
        try {
            if (!job.advance(SLICE_MS)) {
                return;
            }
            Solver.Result r = job.result();
            if (r != null) {
                int turns = turnsOf(r);
                branches.put(currentKind, new Branch(r.win, startHp - r.hpLoss,
                        Math.max(1, turns), r.millis));
            }
            disposeJobOnly();
            ++queueAt;
            if (queueAt < queue.size()) {
                startKind(queue.get(queueAt));
            } else {
                finishAll();
            }
        } catch (Throwable t) {
            state = State.FAILED;
            message = "求解预览失败：" + t;
            disposeJobOnly();
        }
    }

    private static void startAll() {
        dispose();
        java.util.List<String> ks = kinds();
        if (ks.isEmpty()) {
            state = State.IDLE;
            return;
        }
        queue.clear();
        queue.addAll(ks);
        queueAt = 0;
        startKind(queue.get(0));
    }

    private static void startKind(String kind) {
        disposeJobOnly();
        currentKind = kind;
        result = null;
        String encounter = RunPeek.encounterKeyFor(kind);
        AbstractPlayer p = AbstractDungeon.player;
        if (encounter == null || p == null || p.masterDeck == null
                || p.masterDeck.group == null) {
            state = State.FAILED;
            message = "求解预览失败：没有可用的下一场数据";
            return;
        }
        try {
            java.util.List<AbstractCard> deck = p.masterDeck.group;
            String[] ids = new String[deck.size()];
            boolean[] up = new boolean[deck.size()];
            for (int i = 0; i < deck.size(); ++i) {
                AbstractCard c = deck.get(i);
                ids[i] = c == null ? "Strike_R" : c.cardID;
                up[i] = c != null && c.upgraded;
            }
            java.util.ArrayList<String> relics = new java.util.ArrayList<String>();
            for (AbstractRelic r : p.relics) {
                if (r != null) {
                    relics.add(r.relicId);
                }
            }
            Synthetic.Spec spec = new Synthetic.Spec();
            spec.seed = 1L;
            spec.deck = ids;
            spec.upgraded = up;
            spec.relics = relics.toArray(new String[relics.size()]);
            spec.maxHealth = p.maxHealth;
            spec.startHealth = p.currentHealth;
            spec.ascension = AbstractDungeon.ascensionLevel;
            spec.encounterKey = encounter;
            spec.allowLivePreview = true;
            spec.playerClass = p.getClass().getName();
            spec.playerClassEnum = p.chosenClass;
            startHp = p.currentHealth;

            World live = World.captureLive();
            try {
                live.install();
                Synthetic.build(spec, new Synthetic.SyntheticStep());
                preview = World.captureLive();
            } finally {
                live.uninstall();
            }
            job = new QuickSession(preview, BUDGET_MS, false);
            state = State.RUNNING;
            message = "求解预览：" + kind + "（" + (queueAt + 1) + "/" + queue.size()
                    + "，只读）";
        } catch (Throwable t) {
            disposeJobOnly();
            state = State.FAILED;
            message = "求解预览失败：" + t;
            Log.warn("preview sandbox failed: " + t);
        }
    }

    private static void finishAll() {
        String best = null;
        Branch bestBranch = null;
        for (java.util.Map.Entry<String, Branch> e : branches.entrySet()) {
            Branch b = e.getValue();
            if (bestBranch == null || better(b, bestBranch)) {
                best = e.getKey();
                bestBranch = b;
            }
        }
        currentKind = "";
        if (bestBranch == null) {
            state = State.FAILED;
            message = "求解预览没有结果";
            return;
        }
        // Two normal (or two elite) first nodes have the SAME next encounter, so the immediate
        // fight cannot separate them. The visible TWO-ROW PATH can: rest/shop/elite order below
        // them differs. Pick the same-kind node with the best path, then mark that exact node.
        double hpPct = AbstractDungeon.player == null || AbstractDungeon.player.maxHealth <= 0
                ? 1.0 : AbstractDungeon.player.currentHealth
                / (double) AbstractDungeon.player.maxHealth;
        int gold = AbstractDungeon.player == null ? 0 : AbstractDungeon.player.gold;
        int[] pick = null;
        double bestPath = Double.NEGATIVE_INFINITY;
        String pathText = "";
        for (int[] p : spirepilot.Gameplay.previewNodesFor(best)) {
            double score = spirepilot.Gameplay.previewPathScore(p[0], p[1], hpPct, gold);
            if (pick == null || score > bestPath) {
                pick = p;
                bestPath = score;
                pathText = spirepilot.Gameplay.previewPathText(p[0], p[1], hpPct, gold);
            }
        }
        recommendedKind = best;
        recommendedRow = pick == null ? -1 : pick[0];
        recommendedCol = pick == null ? -1 : pick[1];
        recommendedText = pathText;
        state = State.DONE;
        message = "推荐：" + (pathText.isEmpty() ? best : pathText)
                + "（" + bestBranch.turns + "回合/"
                + String.format(java.util.Locale.ROOT, "%.1f", bestBranch.millis / 1000.0)
                + "s，结束约 " + bestBranch.endHp + " HP）";
    }

    /** Win first, then more ending HP, then fewer turns, then less solver time. */
    private static boolean better(Branch a, Branch b) {
        if (a.win != b.win) {
            return a.win;
        }
        if (a.endHp != b.endHp) {
            return a.endHp > b.endHp;
        }
        if (a.turns != b.turns) {
            return a.turns < b.turns;
        }
        return a.millis < b.millis;
    }

    public static void dispose() {
        disposeJobOnly();
        state = State.IDLE;
        currentKind = "";
        result = null;
        message = "";
        startHp = 0;
        pausedAt = 0L;
        queue.clear();
        queueAt = 0;
        branches.clear();
        recommendedKind = "";
        recommendedRow = -1;
        recommendedCol = -1;
        recommendedText = "";
    }

    private static void disposeJobOnly() {
        if (job != null) {
            job.requestStop();
            job = null;
        }
        preview = null;
        result = null;
        World.forceRestore();
    }

    private static int turnsOf(Solver.Result r) {
        int turns = r.predictedTurns;
        if (turns <= 0 && r.plan != null) {
            for (Solver.Step step : r.plan) {
                if (step != null) {
                    turns = Math.max(turns, step.turn);
                }
            }
        }
        return turns;
    }
}
