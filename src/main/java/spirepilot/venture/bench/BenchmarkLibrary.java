package spirepilot.venture.bench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * P1: the fixture library. Deliberately small at first (act 1/2, B0-B2) -- the harness grows it per
 * act/tier, and every fixture is run with several seeds. These fixtures are NOT used at runtime;
 * the runtime oracle reads the precomputed table.
 */
public final class BenchmarkLibrary {

    private BenchmarkLibrary() {
    }

    private static final List<BenchmarkFixture> ALL = Arrays.asList(
            new BenchmarkFixture("a1-normal-jaw", 1, 20, 75, 80,
                    BenchmarkFixture.Tier.NORMAL,
                    new String[]{"com.megacrit.cardcrawl.monsters.exordium.JawWorm"},
                    "mixed", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a1-multi-louse", 1, 20, 70, 80,
                    BenchmarkFixture.Tier.MULTI,
                    new String[]{"com.megacrit.cardcrawl.monsters.exordium.LouseNormal",
                            "com.megacrit.cardcrawl.monsters.exordium.LouseNormal"},
                    "attack", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a1-elite-nob", 1, 20, 65, 80,
                    BenchmarkFixture.Tier.ELITE,
                    new String[]{"com.megacrit.cardcrawl.monsters.exordium.GremlinNob"},
                    "attack", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a2-normal-chosen", 2, 20, 60, 80,
                    BenchmarkFixture.Tier.NORMAL,
                    new String[]{"com.megacrit.cardcrawl.monsters.city.Chosen"},
                    "mixed", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a2-elite-book", 2, 20, 55, 80,
                    BenchmarkFixture.Tier.ELITE,
                    new String[]{"com.megacrit.cardcrawl.monsters.city.BookOfStabbing"},
                    "skill", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a2-normal-spheric", 2, 20, 58, 80,
                    BenchmarkFixture.Tier.NORMAL,
                    new String[]{"com.megacrit.cardcrawl.monsters.city.SphericGuardian"},
                    "mixed", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a2-elite-gremlin", 2, 20, 52, 80,
                    BenchmarkFixture.Tier.ELITE,
                    new String[]{"com.megacrit.cardcrawl.monsters.city.GremlinLeader"},
                    "attack", new String[]{"Burning Blood"}, "Gremlin Leader"),
            new BenchmarkFixture("a3-normal-orb", 3, 20, 50, 80,
                    BenchmarkFixture.Tier.NORMAL,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.OrbWalker"},
                    "mixed", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a3-normal-spiker", 3, 20, 48, 80,
                    BenchmarkFixture.Tier.NORMAL,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.Spiker"},
                    "skill", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a3-elite-nemesis", 3, 20, 46, 80,
                    BenchmarkFixture.Tier.ELITE,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.Nemesis"},
                    "attack", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a3-elite-gianthead", 3, 20, 44, 80,
                    BenchmarkFixture.Tier.ELITE,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.GiantHead"},
                    "attack", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a3-boss-timeeater", 3, 20, 42, 80,
                    BenchmarkFixture.Tier.BOSS,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.TimeEater"},
                    "mixed", new String[]{"Burning Blood"}),
            new BenchmarkFixture("a3-boss-awakened", 3, 20, 42, 80,
                    BenchmarkFixture.Tier.BOSS,
                    new String[]{"com.megacrit.cardcrawl.monsters.beyond.AwakenedOne"},
                    "mixed", new String[]{"Burning Blood"})
    );

    public static List<BenchmarkFixture> all() {
        return ALL;
    }

    public static List<BenchmarkFixture> forAct(int act) {
        ArrayList<BenchmarkFixture> out = new ArrayList<BenchmarkFixture>();
        for (BenchmarkFixture f : ALL) {
            if (f.act == act) {
                out.add(f);
            }
        }
        return out;
    }

    public static List<BenchmarkFixture> forTier(BenchmarkFixture.Tier tier) {
        ArrayList<BenchmarkFixture> out = new ArrayList<BenchmarkFixture>();
        for (BenchmarkFixture f : ALL) {
            if (f.tier == tier) {
                out.add(f);
            }
        }
        return out;
    }
}
