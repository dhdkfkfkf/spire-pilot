package spirepilot.venture;

/**
 * One human-provided card prior (for example a tier-list image score). This is deliberately kept
 * separate from our measured {@link spirepilot.venture.bench.BenchmarkTable} and from STS Metrics:
 * it is only a prior, never a final pick score and never auto-pick evidence by itself.
 */
public final class CardPrior {
    public final String cardId;
    public final String nameZh;
    public final String nameEn;
    public final String tier;
    /** Raw source score; 0..3.36 for the current Ironclad list. */
    public final double priorScore;

    public CardPrior(String cardId, String nameZh, String nameEn, String tier, double priorScore) {
        this.cardId = cardId;
        this.nameZh = nameZh == null ? "" : nameZh;
        this.nameEn = nameEn == null ? "" : nameEn;
        this.tier = tier == null ? "" : tier;
        this.priorScore = priorScore;
    }

    public String describe() {
        return cardId + " " + priorScore + " (" + tier + ")";
    }
}
