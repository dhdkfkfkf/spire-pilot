package spirepilot.venture.bench;

import java.util.Arrays;

/**
 * P1: the numbers a benchmark reports. Win rate is a proportion (Wilson interval); HP loss is a
 * mean with the sample count. No composite score hides the components -- the table carries both.
 */
public final class BenchmarkMetrics {

    public enum Protocol {
        /** deck + card vs deck; the shuffle changes, so variance is high. */
        INSERTION,
        /** the card is forced into the opening hand vs a neutral basic. */
        FIXED_HAND,
        /** swap a basic for the card vs swap it for another basic (same deck size). */
        EQUAL_SWAP
    }

    private BenchmarkMetrics() {
    }

    public static double winRate(int wins, int fights) {
        return fights <= 0 ? 0 : Math.max(0, Math.min(1, wins / (double) fights));
    }

    /** Wilson 95% interval; [0,0] for no samples. */
    public static double[] wilson(int wins, int fights) {
        if (fights <= 0) {
            return new double[]{0, 0};
        }
        double n = fights;
        double p = wins / n;
        double z = 1.96;
        double denom = 1 + z * z / n;
        double centre = (p + z * z / (2 * n)) / denom;
        double half = z * Math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom;
        return new double[]{Math.max(0, centre - half), Math.min(1, centre + half)};
    }

    public static double mean(double sum, int n) {
        return n <= 0 ? 0 : sum / n;
    }

    /** The paired difference between two arms; positive win-rate delta means arm A is better. */
    public static final class Paired {
        public final double winRateDelta;
        public final double hpLossDelta;
        public final double[] winRateCiA;
        public final double[] winRateCiB;

        Paired(int winsA, int fightsA, double hpA, int winsB, int fightsB, double hpB) {
            this.winRateDelta = winRate(winsA, fightsA) - winRate(winsB, fightsB);
            this.hpLossDelta = mean(hpA, fightsA) - mean(hpB, fightsB);
            this.winRateCiA = wilson(winsA, fightsA);
            this.winRateCiB = wilson(winsB, fightsB);
        }

        /** True when the two win-rate intervals do not overlap. */
        public boolean winRateSeparated() {
            return winRateCiA[0] > winRateCiB[1] || winRateCiB[0] > winRateCiA[1];
        }
    }

    public static Paired paired(int winsA, int fightsA, double hpSumA, int winsB, int fightsB,
                                double hpSumB) {
        return new Paired(winsA, fightsA, hpSumA, winsB, fightsB, hpSumB);
    }

    public static long[] seeds(long base, int count) {
        long[] out = new long[Math.max(0, count)];
        for (int i = 0; i < out.length; i++) {
            out[i] = base + i;
        }
        return out;
    }

    public static String describe(Protocol protocol, int fightsA, int winsA, int fightsB, int winsB) {
        Paired p = paired(winsA, fightsA, 0, winsB, fightsB, 0);
        return protocol + " fights=" + fightsA + "/" + fightsB
                + " winRate=" + String.format(java.util.Locale.ROOT, "%.2f", p.winRateDelta)
                + " ciA=" + Arrays.toString(p.winRateCiA)
                + " ciB=" + Arrays.toString(p.winRateCiB);
    }
}
