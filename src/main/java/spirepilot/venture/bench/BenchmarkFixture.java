package spirepilot.venture.bench;

/**
 * P1: one reproducible benchmark fight. The harness builds it at the main menu (a live run refuses
 * synthetic combat), so the runtime advisor reads a precomputed table instead of simulating here.
 */
public final class BenchmarkFixture {

    public enum Tier { NORMAL, MULTI, ELITE, BOSS, SPECIAL }

    public final String id;
    public final int act;
    public final int ascension;
    public final int hp;
    public final int maxHp;
    public final Tier tier;
    /** Monster class names, spawned by the harness. */
    public final String[] monsters;
    /** Coarse deck archetype the fixture is paired with ("attack", "skill", "power", "mixed"). */
    public final String archetype;
    public final String[] relics;
    /**
     * Optional: spawn this as the game's real encounter instead of a hand-built group. Required by
     * fights whose monster order is an engine contract (GremlinLeader records its minion slots from
     * the encounter's order); a hand-built group can never spawn them.
     */
    public final String encounterKey;

    public BenchmarkFixture(String id, int act, int ascension, int hp, int maxHp, Tier tier,
                            String[] monsters, String archetype, String[] relics) {
        this(id, act, ascension, hp, maxHp, tier, monsters, archetype, relics, null);
    }

    public BenchmarkFixture(String id, int act, int ascension, int hp, int maxHp, Tier tier,
                            String[] monsters, String archetype, String[] relics,
                            String encounterKey) {
        this.id = id;
        this.act = act;
        this.ascension = ascension;
        this.hp = hp;
        this.maxHp = maxHp;
        this.tier = tier;
        this.monsters = monsters;
        this.archetype = archetype;
        this.relics = relics;
        this.encounterKey = encounterKey;
    }
}
