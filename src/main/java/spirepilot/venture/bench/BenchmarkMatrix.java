package spirepilot.venture.bench;

import com.megacrit.cardcrawl.cards.AbstractCard;
import com.megacrit.cardcrawl.helpers.CardLibrary;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * P1c: the full matrix entry. It enumerates the vanilla red (Ironclad) card pool and runs every
 * candidate through the fixture pool with paired seeds. The output is the runtime table; this is an
 * OFFLINE job (a live run refuses synthetic combat).
 */
public final class BenchmarkMatrix {

    private BenchmarkMatrix() {
    }

    /** P1e: the measured card pool of one explicit profile (vanilla Ironclad or 字修). */
    public static List<String> candidatesFor(BenchmarkProfile profile) {
        return profile == null ? new ArrayList<String>() : profile.candidates();
    }

    /** Kept for the vanilla callers; delegates to the vanilla profile. */
    public static List<String> vanillaRedCandidates() {
        return BenchmarkProfile.VANILLA.candidates();
    }

    public static List<BenchmarkHarness.Comparison> runPooled(
            List<BenchmarkFixture> fixtures, String[] deck, List<String> candidates, long[] seeds,
            long budgetMs, BenchmarkHarness.Progress progress) {
        return runPooled(fixtures, deck, null, candidates, seeds, budgetMs, progress);
    }

    /** P1e: with a profile-specific relic set (字修's TuBi). */
    public static List<BenchmarkHarness.Comparison> runPooled(
            List<BenchmarkFixture> fixtures, String[] deck, String[] relics,
            List<String> candidates, long[] seeds, long budgetMs,
            BenchmarkHarness.Progress progress) {
        ArrayList<BenchmarkHarness.Comparison> rows =
                new ArrayList<BenchmarkHarness.Comparison>();
        if (candidates == null) {
            return rows;
        }
        for (String card : candidates) {
            rows.add(BenchmarkHarness.runPooled(fixtures, deck, relics, card, seeds, budgetMs,
                    progress));
        }
        return rows;
    }
}
