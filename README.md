# Spire Pilot

<p align="center"><img src="docs/assets/logo.png" width="220" alt="Spire Pilot"></p>

A combat solver for **Slay the Spire 1** (1.0 / 12-18-2022) that does not model the game.

It **mirrors the real combat engine into an isolated copy**, lets the **game's own card, monster,
power and relic code run on that copy**, and searches the **states that really came out** of it. The
search result is a line, and executing a line is audited against the states the search predicted.

That "do not model the game" rule is the whole design. There is no card table, no damage formula and
no per-monster script here: every candidate state is produced by the engine itself, on a world this
mod cloned and installed into the engine's static slots. If the engine can play a card, the search can
play it — including cards from other mods it has never seen.

What this repository adds on top of the base is mostly **evidence**: every claim about behaviour is
backed by a gate that runs inside the real game, and every search experiment — including the ones
that failed — is archived with its fixtures, seeds, budgets and measured numbers in
[docs/EXPERIMENTS.md](docs/EXPERIMENTS.md). The 1.7.0 release ships an eleven-gate research line
(S283–S293) whose honest result is *no default change*: the obvious switches are not free wins even
when measured to convergence, and saying so is part of the work.

> **Upstream.** This repository is a derivative of
> [STS1 Engine Solver](https://github.com/zck070718/sts1-engine-solver) by 闪珖灵感菇 (MIT). It starts from
> that project's 1.0.3 and continues as its own line of releases: `0.1.0` through `1.0.0` are this
> repository's own work on top of that base, and every change is listed under this repository's own
> version numbers in [CHANGELOG.md](CHANGELOG.md). The panel layout, the sandbox mirror and the search
> pipeline come from the base; the texture guard, the turn horizon that only the clock may narrow, the
> time-budget tiers, the turn-level ranking, the panel rework, the search-state audit and the whole 1.7
> experiment line are this repository's changes. The exact boundary — inherited vs. added — is written
> down in [docs/CREDITS.md](docs/CREDITS.md); full attribution and license texts are in
> [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

The architecture follows the reference project [CombatSolver (STS2)](https://github.com/Torch1230/CombatSolver):
capture a root state, simulate in the background without touching the live fight, print the route,
execute through the game's native entry points, and re-solve when reality diverges. The mechanism had
to be different because STS1's engine is Java plus global static state, so "background simulation"
here means *cloned worlds swapped into the static slots*, not a re-implementation.

---

## Why not simulate the cards by hand

A previous attempt in this workspace (`sts1-combat-solver`) re-implemented cards, monsters, powers,
relics and RNG in a hand-written model. It worked, and then bled:

* ascension damage tiers were missing per move, so a **12-damage intent matched nothing** and the
  panel showed a different move entirely;
* "ghost" moves existed in the model that the engine never has, so live intents could not be matched;
* `Slimed` was classified "cannot be simulated", so the search expanded **one node** and reported
  that non-solution as the best line;
* shuffle timing and draw-pile order drifted from the engine and produced "play a card you don't have".

Every one of those is a *transcription* bug. The fix chosen here is to stop transcribing: copy the
objects and call the real methods.

## 1.7: what was measured, and what was rejected

The 1.7.0 goal was "find the same best line with fewer nodes". Nine measurement rounds later the
result is *no default change* — and that is a finding, not an omission. Representative numbers
(all reproducible with the gates named in the table; full archive in
[docs/EXPERIMENTS.md](docs/EXPERIMENTS.md)):

| Question | What the gates showed |
| --- | --- |
| Does folding RNG counters into the search key save nodes? | Merges move ≤1%, the best line never changes (V1) |
| Does dominance pruning / turnPlanOff help? | Point-identical to the baseline, every threshold, every seed (V2/V3) |
| Is a 20k-node budget already optimal? | No — F2/9301 gains +5,997 at node 72,343 of an 80k run |
| Do targetFocus/diversity switches help? | Real but **bidirectional** on the hard fixture: +2,002 … −10,000 on the same board |
| Is the zero-cost stop free? | No — it fires at 5–21 nodes and costs ~12,000 score on a Feed board |
| Are potions and relic counters part of the key? | No — replacing a potion or changing Nunchaku's counter left the digest byte-identical |

Two of those gaps were real correctness losses, so 1.7.0 ships them as **opt-in switches that leave
every default untouched**: `search.provenStop=off` (run the budget instead of stopping on a
zero-cost win) and `search.keyExtras=on` (fold potion slots, relic counters and orb evoke/passive
into the key). The default arms reproduce the previous build byte-for-byte; that equivalence is
itself gated (S290/S291).

## Compatibility

The solver calls the game's own code, so it does not need a per-card table: **in theory it works with
any mod that adds content — cards, relics, potions, characters, monsters, events — without changing how
combat itself resolves.** A mod that rewrites combat rules (damage calculation, action queue, turn
structure, draw/shuffle order) is outside that boundary and may simulate differently from the live
fight. The solver also refuses to expand a branch it cannot replay faithfully and names it at the
bottom of the panel instead of guessing, so an unsupported interaction shows up as "未展开" rather than
as a wrong optimal line.

### Mod 作者须知：沙盒期间不要写局外状态

Spire Pilot 搜索时会把战斗装进一份隔离副本，但它仍然在**同一个进程**里运行各个 Mod 的引擎钩子。
任何会写局外状态（存档、货币、跨局收藏、全局卡池）的 postfix，都必须在
`spirepilot.mirror.World.anyInstalled()` 为真时 no-op——否则一次模拟胜利/结算就可能改写真实存档。

无需编译依赖，反射一次并缓存即可：

```java
private static java.lang.reflect.Method pilotBusy;
private static boolean inPilotSandbox() {
    try {
        if (pilotBusy == null) {
            pilotBusy = Class.forName("spirepilot.mirror.World").getMethod("anyInstalled");
        }
        return Boolean.TRUE.equals(pilotBusy.invoke(null));
    } catch (Throwable ignored) {
        return false; // pilot 不在，永远不是沙盒
    }
}
```

花园（spire-garden）的 `garden.compat.PilotCompat` 是现成参考，它的 `docs/PILOT-COMPAT.md`
列出了需要守卫的钩子。战斗内的行为（抽牌、伤害、回合结束特性）**不要**守卫——沙盒里的战斗
必须和实机一致。

---

## How it works

1. **Mirror.** `World.captureLive()` deep-copies the combat object graph (player, piles, monsters,
   powers, relics, potions, orbs, the action manager, 13 RNG streams) without running a single
   constructor, and records the 453 process-global fields that hold combat state.
2. **Sandbox.** `World.install()` writes the copy into those static slots, so the engine's own code
   now operates on the copy; `uninstall()` writes the live values back. The live fight is never the
   thing being simulated.
3. **Execute real code.** A step is `AbstractCard.use` / a potion / the End Turn button, driven
   through `GameActionManager` with a synthetic frame delta (and the room's per-frame object pump,
   without which drawing stalls). No card effect is written by this project.
4. **Search.** Beam search over `World` copies: each edge is a real play, each node a real state,
   deduplicated by a readable state digest. Objective: survive, win, then lose the least HP, then
   spend the fewest potions.
5. **Execute with audit.** Each planned step stores the digest the search predicted. Executing
   compares the live digest after every action; the first mismatch invalidates the plan and asks for
   a re-solve. The plan is never allowed to disagree with the game.

### 面板按钮（唯一的正式操作方式）

面板固定在屏幕右上角，全部操作只用鼠标完成：

| 按钮 | 作用 |
| --- | --- |
| **计算** | 开始计算当前战斗；计算进行中再点一次即为停止（标签随状态变化） |
| **自动 开/关** | 左侧按钮（两种模式都有）：按「节奏」连续执行当前计划。半自动把这条路线走完就停；全自动走完会自动重算，直到战斗结束 |
| **半自动 / 全自动** | 右侧按钮：切换模式。全自动下保持「全自动 ✓」 |
| **逐步执行** | 点路线里的某一步（药丸），先执行到那一步；每步执行后同样比对摘要，不符即作废整条路线 |
| **秒数 / 节点** | 深度搜索的时间与节点预算，点击循环档位 |
| **节奏** | 自动出牌每步之间的间隔（默认 750 ms） |
| **药水** | 允许或禁用求解过程中使用药水 |
| **局外收益** | 是否把局外收益（金币、最大生命、永久伤害、升级、药水）计入评分 |
| **收起**（chip，值 **全面 / 极简**） | 收起后留什么：**全面** 保留左侧状态文字与出招表（1.1.0 起的默认）；**极简** 隐藏左侧文字，折叠条只显示一行血量（如 `HP 80 → 58`，掉血红、无伤绿），适合全自动挂着看血。设置自动保存 |
| **收起 / 隐藏** | 收起面板为一条标题，或隐藏整个覆盖层；隐藏后点屏幕边缘的恢复标签即可回来 |
| **导出报告**（标题行右侧小按钮） | 把日志尾部、设置、版本与当前路线打包成一个 zip，写到 `%USERPROFILE%\spire-pilot\reports\`，并在资源管理器中定位；用户目录会被替换成 `%USERPROFILE%`，不含存档 |

> 1.0.0 起，F5–F12 的按键分支已从代码中删除（m03455）：唯一的操作方式是上面的面板按钮，按键不可能启动搜索、改预算或触发自检。方向键只负责滚动路线区。残留的 `autotest.request` 也不会在玩家机器上跑自检——那需要一个 `%USERPROFILE%\spire-pilot\debug.keys` 标记，只有作者的 `tools/run.ps1` 会创建它。

The overlay follows the STS2 solver's route-row model (read from its `SolverRouteRow`, not guessed):
one row per TURN, one line per action, **every action names its card and its target**, the turn row
carries the turn's outcome (HP / energy / block) and each action carries the target's HP after it.
The current step is marked `▶`, and anything the solver refused to expand is NAMED at the bottom
("未展开（会打开选择提示）: …").

```
Spire Pilot  [win line found]
可赢 · 预计掉血 10 · 3 回合 · 778 节点 · 1.2s
第 1 回合            HP 74  能量 0
▶1. 燃烧
  2. 打击 → 邪教徒    敌 51/51
  3. 结束回合          → 第 1 回合结束
第 2 回合            HP 80  能量 3
未展开（会打开选择提示）: Prepared, Survivor 等 2 张
[计算] [自动 关] [半自动 ✓] [收起] [隐藏]
```

On screen it also POINTS at what to do, the way the STS2 panel does: a box on the card to play, a red
box on the target monster with a dotted line between them, or a box on the End Turn button. A self-buff
or a potion with no target draws no target box -- naming a wrong monster would be worse than naming
none.

The hint appears as soon as a combat starts, so "the mod is loaded" is visible before any solve.
Rendering is in the game's virtual coordinate space; `Hud.demo()` (no key binding since 1.0.0)
draws a fixed banner, which separates "the panel cannot draw" from "there is no plan".

---

## 更新日志

完整版本历史见 **[CHANGELOG.md](CHANGELOG.md)**。这里只列版本号与一句话主题：

| 版本 | 主题 |
|---|---|
| 1.8.1 | 中文介绍重写与搜索提速（20k 搜索约快 10%） |
| 1.8.0 | 自适应上界剪枝默认开启（H1）：胜线在手时剪掉不可能超过它的前沿；5 HP 缓冲 |
| 1.7.13 | 收起模式 chip（全面 / 极简）：极简档收起后隐藏左侧文字，只留一行 HP（玩家请求） |
| 1.7.12 | 字修 1.0.13：行/前/言灵的新状态进镜像与判等（森/皆/者/佳/唱 是纯数值，无需建模） |
| 1.7.11 | 字修 1.0.12 的「未」选牌握手：填牌前置位，模组自己收口关界面 |
| 1.7.10 | 等界面关闭才读取的选牌，自动替你按「确定」（字修「未」） |
| 1.7.9 | 字修 1.0.0（砚秋）：沓的翻倍窗口、言灵指针与连书遗物进入镜像与判等 |
| 1.7.8 | 字修 0.3.7 的连书（chain）进入沙盒，伤害推演不再读真实回合 |
| 1.7.7 | 计算不再往真实手牌灌牌（静态待插入队列按沙盒隔离）；多结果合字每个字一个分支 |
| 1.7.6 | 搜索分支不再因 Mod 能力的闪光特效被丢弃（沙盒跳过 flash） |
| 1.7.5 | 字修的合/拆进入行动空间（同步结算、多结果按字分支、状态隔离） |
| 1.7.4 | 局面略有出入继续执行不再停（修 B77 矛盾分支）；送葬人结算队列进判等 |
| 1.7.3 | 同名牌只差「消耗」时不再误判为不在手上（修自动出牌误停）；指纹排除绘制状态 |
| 1.7.2 | 回合级排序不再被静默跳过（修 1.6.10 起的缺陷）；七条旧门禁修好，新增 S302 |
| 1.7.1 | 计划外选牌界面自动接管（默认开）、FGO 宝具自动解放与菲伦法杖进入路线（均无开关） |
| 1.7.0 | 搜索实验线全量并入：两枚默认不变开关 + 实验档案；默认行为与 1.6.10 相同 |
| 1.6.10 | 动作列表没读全时停下重算，不再按残缺选项继续 |
| 1.6.9 | 计收益时能打死小偷就真的打死；小偷与「抢劫的」同场也先解决 |
| 1.6.8 | 兼容开关拆成「战斗事件 / 战斗之外」两组；Config 面板重做；修徽章过大 |
| 1.6.7 | Mods→Spire Pilot→Config 新增「兼容实验模式」；默认模式与以前一致 |
| 1.6.6 | 结束回合风险过高在按下前提醒；半自动濒死结束回合需二次确认 |
| 1.6.5 | 停止原因显示；预算停止说明当前最好线；局外计时击杀小偷优先于放跑 |
| 1.6.4 | 半自动的左侧按钮回到「自动 开/关」；逐步执行改点路线里的步骤 |
| 1.6.3 | 全自动不再显示「执行一步」；计算等怪物意图确定 |
| 1.6.2 | 放跑敌人的空过计划会说明原因；状态条节点数与面板一致 |
| 1.6.1 | 左侧文案改成说人话（两条搜索路径 + 状态行），S75 / S114 门禁修复 |
| 1.6.0 | 右侧变成仪表盘（10×10 像素阵、洗牌点亮、纯数字），左侧文案库扩充 |
| 1.5.3 | 搜索结束后，加宽阶梯仍能回答（S230 / S246 修复） |
| 1.5.2 | 回合数 4/5，且「按回合数求解」不再被时间砍 |
| 1.5.1 | 进度副文案按秒轮换（阶段 · 节点 · 深度 · 速率 · 短语） |
| 1.5.0 | 像素网格进度条回到展开态，面板不再数世界线 |
| 1.4.1 | 收起态不再压住自己的标题条 |
| 1.4.0 | 并行计算：预取器与调度器 |
| 1.3.1 | 全自动的三条尾巴（弱线确认门、模式切换、节奏档慢端） |
| 1.3.0 | 全自动模式 |
| 1.2.2 | 路线条可缩放、分级、滚动；收起只折叠按钮面板 |
| 1.2.1 | 非战斗界面自动隐藏 |
| 1.2.0 | 每帧白烧清零 |
| 1.1.0 | 面板重做（状态条、chip、动作三层、折叠态三层堆叠） |
| 1.0.1 | 默认推到结束，预算不够才降档 |
| 1.0.0 | 改名 Spire Pilot，面板说清进度与承诺 |
| 0.12.0 | 自动预算按「一回合能打多少动作」算，而且会长 |
| 0.11.0 | 「计算」可以重算 |
| 0.10.0 | 不交付半回合 |
| 0.9.0 | 按时间分阶段降级 |
| 0.8.0 | 秒数档位与自动预算 |
| 0.7.0 | 推演到 3 回合就收 |
| 0.6.0 | 目标后置 |
| 0.5.0 | 纹理守卫的收口 |
| 0.4.0 | 纹理守卫改成总闸门 |
| 0.3.0 | 排序与克隆的成本 |
| 0.2.0 | 第一次纹理守卫，加三个默认关闭的开关 |
| 0.1.0 | 选牌脚本显示中文 |

`0.x` 是本项目在上游 1.0.3 基础上的连续改良，`1.0.0` 起是面向玩家的正式版本。

---

## Automated evidence

The mod has a harness mode: if `%USERPROFILE%\spire-pilot\autotest.request` exists at
startup, it builds real combats **inside the running game**, runs the suite at the main menu, writes
the verdict to `solver.log` and halts the process. That makes "build → launch → verdict" one command
and lets every change be re-validated.

```powershell
powershell -NoProfile -File tools\install.ps1     # build + install into the game's mods dir
powershell -NoProfile -File tools\run.ps1         # launch, run the suite, print this run's log
```

Last full run: **54 checks, 0 failures**. Highlights:

| Check | Result |
| --- | --- |
| Synthetic fight built and started from nothing | turn 1, opening hand 5, energy 3, monster intent rolled |
| Mirror installed identifies with the live fight | digest equal, including monster `moveHistory` and RNG counters |
| Same action on live and on the mirror | **byte-identical resulting digests** |
| 12 mirrored steps across a turn boundary (2 monsters, Strength, Vulnerable, block, draw, shuffle) | **24/24 state comparisons exact** |
| Search on the first fight | win, **5 HP lost**, 778 nodes, 992 ms, 12 layers |
| Every predicted state reproduced on the live engine | **12/12 steps, 0 mismatches** |
| Solver line vs a naive "first playable card" policy | 0 HP lost vs 4 (illustrative, one fight) |
| Search leaves the live fight untouched | digest equal before/after |
| Sandbox actions leave the live fight untouched | digest equal, 3 actions executed |
| Static leak check around a sandbox session | **457 inventory fields, 0 changed**, restore exact |
| Gameplay path (F8/F9/F10 logic) on a real fight | solved, executed, **won at 74/80**, 0 drift |

How a gate is run, what counts as evidence and what is explicitly *not* covered:
[docs/VALIDATION.md](docs/VALIDATION.md). The next experiment (1.8, node budget and beam retention
on the hard fixture) is designed, with its acceptance rules, in
[docs/ROADMAP-1.8.md](docs/ROADMAP-1.8.md).

## Content coverage (measured, not claimed)

There is no card table, no monster table and no relic table in this project. Coverage is therefore a
question about the ENGINE on a mirrored world, and the only honest way to answer it is to run every
piece. `tools/run.ps1 -Mode coverage` does exactly that, inside the running game:

| Content | Count | Result |
| --- | ---: | --- |
| Cards | **541** | **472 played for real**; 40 refused by the game's own rules; 30 opened a card-choice prompt (the one real gap); **0 exceptions** |
| Potions | **46** | **44 drank and resolved**; 1 death-only (Fairy Potion); 0 exceptions |
| Relics | **210** | **206** ran the full hook sweep; 4 throw only because they are out-of-combat card-transform relics (Pandora's Box, War Paint, Whetstone, one mod placeholder) whose `onEquip` needs a run-level screen |
| Monsters | **67** | **63** initialised and took two real monster turns; 4 have no constructor the sweep can reach; 0 exceptions |
| Characters | **6** | **6/6 built, mirrored, SOLVED and played** — Ironclad, Silent, Defect, Watcher, plus the **CaiNong** and **Ninja** mod characters |
| Leak | 397 static fields | after the **entire** sweep (370 cards + 42 potions + 189 relics + 62 monsters): **0 fields changed**, live fight digest unchanged |

Six more cards are only "unplayable" because of the test situation (3 energy, mixed hand) and play
fine with 99 energy and a clean hand: Blood for Blood, Meteor Strike, Clash, Sands of Time,
Force Field, Signature Move.

**These numbers are mod-inclusive**, and that took a fix: ModTheSpire's `--mods` flag FILTERS the load
list, so an earlier sweep reported 370 cards and "characters: 4" while claiming to cover the install.
`tools/run.ps1 -Mode coverage -AllMods` reproduces the player's real launch (19 mods, 21 jars).

**Mod characters work, with one rule learned the hard way**: a content object constructed OUTSIDE the
mirror can capture `AbstractDungeon.player` — the LIVE player — and then hit it. The sweep exposed
this (The Guardian's NoBlock/Weakened ended up on the live player). Potions, relics and monsters are
now all constructed *inside* the mirrored world, and the "live fight untouched" gate passes for an
entire 541-card / 46-potion / 210-relic / 67-monster sweep.

The sweep is also a harness test. Its first run found three run-level statics the sandbox was missing
(`AbstractDungeon.topPanel`, `lastCombatMetricKey`, `CardCrawlGame.dungeon`), which produced
NullPointerExceptions in the exhaustion path, `DaggerSpray` and the hand-select screen. The scenario
now installs a real run shell (`Exordium`), so those cards run instead of failing.

What this does **not** prove: coverage of every card, relic and monster *in every board state*. It does not need to, because
the engine executes them -- that is the point of the design. It does mean a real card this project has
never seen is *more* likely to work here than in a hand-written model, not less.

---

## Limits (current build)

* **Card-choice screens are real search branches**, not refusals: the picker's options are
  enumerated (hand, grid and reward screens; a scry answers with the best cards kept and the worst
  discarded; a hand picker also gets a few "move to the end" reorder answers), and a plan may start
  while a screen is already waiting. The per-screen branch count and the screen chain length are
  budget tiers (`limits.choiceBranches`, `limits.screens`). A screen whose options the walk cannot
  record (a custom screen kind, an empty picker, a chain past the cap) still drops that branch
  rather than guessing.
* **Targeted potions are a decision**: every living monster is enumerated as a target and the
  chosen one is recorded in the step; the first-living fallback only applies to a caller that
  passes no target.
* **Search horizon** is turns, not actions: by default the walk runs to the end of the fight,
  `search.horizonTurns` can cap it, and a wall-clock/node budget (ladder 自动 / 6 / 12 / 18 / 30 /
  60 s / 无限; a fresh settings file starts at 12 s, an upgraded one at 无限) stops it with the
  best line it has. The deep search has its own 60 s budget.
* **No map/pre-combat planning**: this solves the fight that is running, like the reference project's
  in-combat overlay (its pre-combat forecast needed a headless worker process, which STS1's asset
  chain does not allow -- documented in the predecessor's notes and not attempted here).
* Multi-threaded search is not implemented; the sandbox swaps global statics, which must be
  single-threaded by definition.

Known player reports and their status (fixed / waiting for a reproduction / by design):
[docs/USER-FEEDBACK.md](docs/USER-FEEDBACK.md).

---

## Layout

```
src/main/java/spirepilot/
  SolverMod.java            mod entry, keys, harness auto-run
  Gameplay.java             solve the live fight, execute with per-step audit
  drive/Driver.java         frame-delta proxy, sound mute, drain, play, end turn, soul pump
  mirror/Cloner.java        constructor-free deep copy, identity-preserving
  mirror/ClonePolicy.java   what is copied, what is shared, what is linked
  mirror/Statics.java       the 453 global fields that hold combat state
  mirror/World.java         install / uninstall / fork / digest
  mirror/Digest.java        readable state fingerprint (dedupe + audit)
  mirror/LeakCheck.java     generated static inventory; proves nothing leaked
  search/Legal.java         candidate actions from the engine's own canUse
  search/Solver.java        beam search over real states, plan replay
  scenario/Synthetic.java   builds a real combat from nothing (tests only)
  probe/Probe.java          the automated suite
  ui/Hud.java               plan overlay
tools/                      build, install, run, javap helpers
research/javap/             decompiled engine signatures used while building this
```

## Build requirements

* Slay the Spire 1.0 at `D:\Steam\steamapps\common\SlayTheSpire` (override with `-GameDir`)
* ModTheSpire 3.30+ and BaseMod in the workshop directory
* A JDK for `javac` (the game itself runs on its bundled Java 8; the jar is built as Java 8 bytecode)