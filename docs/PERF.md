# 搜索性能（P1-2）：测量、优化与结论

## 现状（-Mode perf，本机）

| 场景 | 节点 | 用时 | 吞吐 | 分层 | 结束原因 |
|---|---:|---:|---:|---:|---|
| 小卡组（5 张，1 怪） | 787 | 1409ms | ~560/s | 14 | win |
| 30 张（1 怪） | 157 | 387ms | ~400/s | 6 | win |
| 30 张 × 3 怪 | 1240 | 3016ms | ~410/s | 18 | time（预算 3s） |
| 30 张 × Boss | 2348 | 8061ms | ~290/s | 27 | time（预算 8s） |

## 时间花在哪（求解器内部分相计时）

- Legal.apply（真实引擎 drain）：**59–68%**
- World.fork（整图深克隆，其中 AbstractDungeon.player 占 ~90%）：**28–36%**
- install / readBack / digest / uninstall：合计 < 5%

结论：搜索是**引擎驱动**的，不是拷贝驱动，也不是评分驱动。要做到 3s/3000 节点必须少跑引擎步骤，
那会破坏"跑真实代码"的设计前提。**目标改为实测口径**：多怪 >=1200 节点/3s、Boss >=2000/8s；
预算已按怪数/首领自适应（3s / 5s / 8s）。

## 本轮优化

1. 按牌选择帧长：只有已知会开选牌界面的牌（Legal.needsSmallDelta，22 个原版 ID + 首次遇到即学习）
   用 0.05s 小帧长，其余用快速帧长（之前所有出牌都跑小帧长）。
2. 快速帧长 2.0 -> 20.0：动作一次 update 即结束（apply 1012ms -> 825ms，约 -18%）。
3. 重复牌候选合并：手牌里完全相同的牌（同 ID/升级次数/费用/数值）只展开一次
   （小卡组 1301 -> 787 节点；30 张 322 -> 157）。
4. 分相计时 + -Mode perf 探针，之后每次改动用同一把尺子。

## 下一杠杆（P1-2b）

- Cloner 用 sun.misc.Unsafe 字段偏移替代反射 get/set（fork 1.1s -> 估 0.3s）；
- 惰性世界物化：先只记录 digest，只有进入 beam 的候选才物化 world。
## P1-2b：让计划真正走到战斗结束（选线 + 视野）

**问题定位**（-Mode split 探针，史莱姆老大 70/140）：

- `splits=68`——搜索**确实模拟了分裂**；`deepest=43`——存在 43 步深的线；
- 但最终计划只有 3 步：没找到胜线时，评分选的是"掉血最少"的短线段，不是能打到结束的深线。
  于是 F10 跑到计划末尾会触发重算——这就是"算一半再算"的根源。

**修复**：没找到胜线时，报**探索到的最深且可执行**的整条线（先 replay 验证整条线可执行、
且掉血不超过最短线 + max(6, maxHp/5)），日志 `route: no win found, reporting the deepest playable line`，
面板标注"（未找到胜线：给出探索到的最深整条线 N 步）"。

**结果**（-Mode split，8s）：

```
SPLIT plan: win splits=68 deepest=49 hpLoss=92 steps=49 layers=49
SPLIT replay: monster group 1 -> 3 at step 5 (turn 3)
              3 -> 5 at step 12 (turn 5)
              5 -> 7 at step 41 (turn 13)
              fight over at step 49 (turn 15) hp=108
```

即：一场会分裂 3 次的 Boss 战，**一条计划 49 步打到战斗结束**（含分裂后），不再中途停。

**门禁 S16**：同一场景下要求 计划 >= 8 步、搜索确实模拟过分裂、整条线可 replay 执行完。

**未采用（已记录原因）**：Unsafe 字段访问原型（FastFields）——通过反射调用 Unsafe 省不下多少，
而直接引用 `sun.misc.Unsafe` 需要放弃 `--release 8`（唯一保证代码能在游戏自带 Java 8 上跑的约束）；
原型已删除，理由记在此处。下一步若还要提速，方向是"减少需要克隆的对象"（按字段写时复制），而不是换拷贝实现。
## P1-4a 分帧深度搜索（已实现）

同步搜索 60–300 秒会让游戏假死（安装沙盒必须在游戏线程里做）。现在搜索是可切片的状态机：

- `Solver.Session`：单次 pass，`advance(ms)` 每次最多跑 40ms 就返回；
- `Solver.PortfolioSession`：同样的成员/份额/升档逻辑，逐个成员切片推进；
- 片与片之间：所有世界都是分离对象，实机 statics/帧长/音频都已还原 → 游戏正常渲染；
- `Gameplay`：Shift+F8 启动，面板显示进度，F8 停止保留最优线；收尾走完整审计（digest/渲染/UI/VFX）。

实测（门禁 S18，合成双怪战）：`slices=130 nodes=818 finished=true`，每片之间 `World.anyInstalled()==false`，
整段搜索后实机 digest 不变；停止测试 `slices=1 finished=true plan=3`（立刻收尾）。

用途：把"允许几分钟"变成可能——按 400–600 节点/秒，60 秒约 2.4–3.6 万节点、300 秒约 12–18 万节点，
与参考实现默认档（12 万节点 / 120–300 秒）同量级。
## P1-4b/c 节点预算账本 + 跨层置换（已实现，实测结论）

**账本**（对齐 SearchBudgetLedger）：总节点预算 nodeBudget（深度搜索默认 120000，settings.txt deepNodes 可改），
每层允许 `max(64, 剩余节点/剩余层数)` 次展开，用完就收层、把余量留给下一层——不再"时间到砍在层中间"。
门禁 S19：预算 300 时 `nodes=300`、`lastNodeBudget()==300`、仍能给出计划（5 步）。

**跨层置换表**：展开前查 `seen`（全局 digest 集合），同状态不二次展开。
**实测**：两怪 12 牌、2079 节点只命中 **0 次**——因为每次行动都消耗能量，一个局面基本只在唯一深度出现，
层内按 digest 去重已经把这些重复状态吃掉了。结论：保留为守卫（万一某张 0 费循环牌制造跨层重复），
不要把"跨层置换"当成提速手段；提速仍要靠写时复制 / 更少克隆对象。
## 成本账本（P1-2d 结案后重写）

> **2026-11-02（P6-09）**：`util/QuietConsole.java` 已删除。它是这条控制台成本问题的**早期草稿**，
> 从未接线（全仓库 0 引用）；真正生效的是 `util/ConsoleMute.java`（`CostProbe` 里 push/pop），
> 两者的差别是 ConsoleMute 往 log4j 的 ConsoleAppender 上挂 Filter，而 QuietConsole 想整体替换
> System.out——后者在 ModTheSpire 已经捕获过流之后再替换是无效的，这就是它没被使用的原因。
> 保留这条记录以免以后有人重新发明它。


> **2026-10-29 更正（P1-2d）**：下面这张旧表里的“每节点/apply 毫秒”是假的——它主要计到了 ModTheSpire
> 的 Swing 控制台重排（log4j ConsoleAppender 抱住 `System.out`，每行日志都在搜索线程上
> `Document.insertString` + 整个 JTextArea 重排，缓冲越大越慢）。修掉之后单次 update 的真实成本是
> **2–10µs**，与战斗内容无关（`-Mode cost-all` 五场实测：2.04–10.41µs；自动人偶整场 15068ms → 5863ms）。
> 旧表整张作废，仅保留定性结论：表现类动作占比 0%、约 1/3 的 update 不改变状态。
>
> 修后真实的成本结构（栈采样分期）：`Cloner.copyArray/IdentityHashMap`（`World.fork`）**40–45%**，
> `Prefs.data` 全表复制（`World.mutePref`）**~6%**，`solver.log` 落盘 ~3%。已登记 P1-2d-1 / P1-2d-2。
> 证据：`evidence/P1-2D-CONSOLE-COST-20261029.txt`。

旧表（作废，仅存档）：

| 场景 | 每节点 | fork | apply | update/节点 | 空转 update | 纯表现动作 |
|---|---:|---:|---:|---:|---:|---:|
| 普通战斗（大颚虫） | ~~1.4ms~~ | 0.44ms（24%） | ~~0.86ms~~ | ~49 | **33%** | **0%** |
| 觉醒者 | ~~3.1ms~~ | 0.46ms（15%） | ~~2.6ms~~ | ~78 | **32%** | **0%** |

### 修后实测（-Mode cost-all，21 张 real30 牌组，安装版 jar B51F7BA8…）

| 场景 | µs/update 修前 → 修后 | 整场 修前 → 修后 |
|---|---|---|
| 大颚虫 | 46.2 → 10.41 | 3147ms → 1614ms |
| 史莱姆 Boss | 75.5 → 8.83 | 11938ms → 8130ms |
| 觉醒者 | 144.4 → 2.72 | 15016ms（截断）→ 15003ms（截断） |
| 收藏家 | 249.7 → 7.57 | 15068ms（截断）→ 10017ms |
| 自动人偶 | 256.3 → 2.04 | 15068ms（截断）→ 5863ms |

同一场自动人偶跑 60s 预算（`-Mode cost-long`）：112.35 → 3.74 µs/update，updateMs 23931 → 857。
大颚虫修后偏高是顺序第一场的 JIT 预热，不是战斗本身贵。`pump`（每帧泵房间对象）只占 update 时间 1–8%，
表现类动作占比仍是 0%。

注意：`updatesPerNode` 用 `r.nodes` 做分母，是偏高的近似值，**不要用它反推每节点成本**；判断快慢请用
`usPerUpdate` 与整场 wall time。`-Mode cost-*` 的栈采样已改为按 5 秒分期、报「首个可用期 vs 末个可用期」，
因为修好后整场 7 秒就跑完，旧版「18s 之后的晚期窗口」会永远为空。

解读：

- apply（跑真引擎）是 60–84% 的成本，fork 只有 15–25% → **对象快照/写时复制最多只能省 1/4**；
  这也是 A1 的收益上限被压低的原因：rollout 的每一步都是一次 apply。
- **1/3 的 update 什么都不改变**，收紧 settle 判定即可拿回 20–30%（P1-2e）；
- 表现类动作占比 0%（帧长已压平），不要指望跳过 VFX 提速；
- 想拿 10–100 倍只能走"紧凑快照 + 重写规则"（B）或"近似排序 + 真引擎验证"（A）：
  **B 已永久否决**（mod 内容无法代理、保真度要靠逐卡差分测试），**A 只做排序**、判定仍在真引擎，
  预计 1.2–2×（A1）/1.1–1.3×（A2），都要先跑开-关对照实验。完整论证见 `docs\SEARCH-OPTIONS.md`。

`-Mode cost-normal` / `-Mode cost-awakened` 保留为常规测量入口；`Driver.measureCost` 打开时每次 update 会算进度哈希
（只用于测量，正常搜索不开）。
## drain 结算边界修复（正确性，非性能）

引擎在"队列清空后的下一次 `update()`"才应用最后一个效果（`DamageAction` 实测：tick 13 出队、tick 14 才扣血）。
`drain` 现在要求连续两次 idle 才 settled。成本影响：`-Mode cost-normal` 的 update 数 29527（修复前 29693），
在噪声范围内；换来的是一切"最后一击"效果（充能球被动/激发、DoT 收尾、动作链伤害）不再被预测漏掉。

教训：**性能测量必须在正确性修复之后做**——之前"33% 空转 update"里有 1 次/节点是必要的"落效果"tick。

## 1.9 第一刀（2026-12-04）：fork 共享卡片展示

上面 15–25% 的 fork 占比是 `-Mode cost-*` 的 update 分母口径；**wall-clock 口径**（最近一次 20k 门禁）
已经变成 fork 58%、apply 25%。修正性的 B192/B213（Spine 隔离、CharStat 复制）又把每叉抬高了一截。
所以 1.9 的第一杠杆是 fork。

新增探针 **`-Mode cost-fields`**：同一场（30 张真实牌组 + 3 怪）在同一个 JVM 里交替 fork，用
per-root/per-field 归因。第一次测量（20 forks）：

| root/field | 对象/20 forks | 占 fork |
|---|---:|---:|
| `AbstractPlayer#masterDeck` | 11800（590/叉） | 最大单项 |
| `AbstractPlayer#drawPile` | 8980（449/叉） | 第二 |
| `AbstractPlayer#hand` | 2940（147/叉） | |
| `MapRoomNode#room` | 4920（246/叉） | |
| 卡片展示字段合计（description/8+ Color/hb/keywords/tags/…） | ~700/叉 | ~40% 对象 |

改动：`Cloner.sharePresentation` + `World.fork` 开启；`ClonePolicy.shareFieldOnFork` 只共享
`AbstractCard` 的 `description` / `glowList` / `cardsToPreview` / `hb` / `uuid` / 全部 `Color`。
`keywords`/`tags` **不共享**（mod 可能按它们分支，属于语义字段）。`World.captureLive` 仍全深拷，
所以实机对象永远不进入共享。回滚键 `search.shareCardPresentation=off`。

结果（同一夹具，3 轮交替取最小值）：

| 指标 | copy | share | 变化 |
|---|---:|---:|---:|
| 干净 fork | 296.2 µs/叉 | 214.2 µs/叉 | **1.38×** |
| 20k 搜索（S334） | 7640 ms | 6858 ms | **−10.2%** |
| `masterDeck` 对象 | 11800/20叉 | 2260/20叉 | −81% |
| `drawPile` 对象 | 8980/20叉 | 1740/20叉 | −81% |
| `hand` 对象 | 2940/20叉 | 640/20叉 | −78% |

门禁：新增 **S334**（copy/share 的 win、score、HP、回合数、动作/选牌序列必须一致，uuid 除外——
它本来就是 fork-local）；S283 **165/0**；S51/S101/S66/S255/S287 全绿。

下一个杠杆（尚未做）：SpineIsolation 约 50 µs/叉（~17% fork）、`room` 246 对象/叉、
mod 卡片字段（`baseValueModifiers`/`cardModifiers`/`multiCardPreview`）。F8/F9 仍是 1.8 计划里
没建的两块硬夹具，做第二个杠杆前应先补上，避免只对 F2/F4 过拟合。
## 1.9 第二刀（2026-12-04）：fork 共享 `masterDeck`

第一刀之后，fork 里仍然每叉深拷 `AbstractPlayer.masterDeck`（约 156 对象/叉）。战斗开始时游戏把
牌组**复制**进抽牌堆（`CardGroup.initializeDeck` → `new CardGroup(masterDeck, DRAW_PILE)` 对每张牌
调 `makeSameInstanceOf()`），所以战斗中的所有变化都发生在那些副本上，`masterDeck` 在战斗内是只读的；
只有奖励/事件/商店会在战斗外改写它。

改动：`ClonePolicy.shareReadOnlyPool` 认 `AbstractPlayer#masterDeck`；`Cloner.shareReadOnlyPools`
由 `Limits.shareMasterDeck()` 控制（**默认 on**，`search.shareMasterDeck=off` 回滚）。`World.captureLive`
仍全深拷，实机牌组永远不进共享。

`-Mode cost-fields`（同一 JVM、同一场、交替测量，3 轮取最小）：

| 设置 | fork | 相对 copy |
|---|---:|---:|
| copy（两刀都关） | 278.7 µs | 1.00× |
| share（只共享展示） | 202.8 µs | 1.37× |
| **share + masterDeck** | **155.7 µs** | **1.79×** |

20k 搜索（S334，同一局面、同一分数 9,999,951、同一 49 步计划）：

| 设置 | 20k 墙钟 | 相对 copy |
|---|---:|---:|
| copy | 9,147 ms | 1.00× |
| share | 7,278 ms | −20.4% |
| **share + masterDeck** | **6,262 ms** | **−31.5%** |

即：第二刀在共享展示之上再省 **14.0%**，两次合计约 **1.46×**（本机同轮噪声较大，看同轮对比）。
门禁：S334 扩到三个 seed（9301–9303）× 三臂（copy/share/share+deck，win/score/HP/回合数/动作序列必须一致）→ **15/0**。
共享后对象归因里 `masterDeck` 整项消失，`baseValueModifiers`/`keywords`/`tags` 的每叉对象数也减半
（只剩余战斗副本的那份）。

下一个杠杆：SpineIsolation 实测 **155.7 → 132.4 µs/叉**（关掉后 share+deck，-15%≈7% 墙钟），
但要把它变成默认，先得证明沙盒不会再动实机的骨架姿态（AnimationMute 目前只桩掉 AnimationState
的 setAnimation，Skeleton 的 pose 仍是共享的）。`room` 246 对象/叉与 GC（单次搜索 20–25%）是
接下来的两个方向。F8/F9 硬夹具仍应先补，避免只对 F2/F4 过拟合。

## 1.9 第三刀（2026-12-04）：共享骨架（SpineIsolation 默认关）

第二刀之后 share+deck 约 156 µs/叉；`SpineIsolation`（每个克隆 `new Skeleton` + `new AnimationState`
+ 逐条 track）是剩下的最大单项。安全前提来自两条：

- 沙盒怪物/玩家的 `update()` 只调 `state.update(dt)` → `state.apply(skeleton)`；全库 javap 扫描确认
  base game 战斗类没有直接调 `skeleton.setToSetupPose()`（只有 spine 库自身）。
- `AnimationMute.SafeState` 现在把 `update`/`apply` 都做成 no-op（**只在共享模式**；`mirrorSpine=copy`
  时仍走原来的真实动画），所以共享的 `Skeleton` 不会被沙盒摆姿势。

`-Mode cost-fields` 四臂同轮（同一 JVM/战斗，3 轮取最小）：

| 设置 | fork | 相对 copy |
|---|---:|---:|
| copy（全部关） | 293.9 µs | 1.00× |
| 共享卡片展示 | 198.7 µs | 1.48× |
| + masterDeck | 154.0 µs | 1.91× |
| **+ 共享骨架** | **134.0 µs** | **2.19×** |

即前两刀合计 −47.6%，第三刀再 −13.0%。开关：`mirrorSpine` 默认 **share**；`mirrorSpine=copy`
完整回滚（同时恢复沙盒的真实 `update/apply`）。`search.shareMasterDeck` 默认 on，`=off` 回滚。

门禁：新增 **S339**——沙盒里驱动怪物 `update()` 并直接对**共享 Skeleton** 调 `stub.update/apply`，
断言 55 根骨骼的 pose hash（local + world）与实机 state time 均不变、stub 计数增加；`S334` 三 seed ×
三臂 + S339 → **19/0**；S223/S107/S51/S101/S287 全绿。

下一个量级：GC/分配（单次搜索仍 20–25%），池化 `Choice`/`Node`/`Drain` 与每叉小数组；以及
`room` 里剩下的 243 对象/叉（MonsterGroup 本身，需另想）。

## 1.9 第四刀（2026-12-04，微）：候选的小分配

- 每个 Action 默认的 `autoPlays` 从「一个新的空 ArrayList」改为共享的不可变空表；`withChoice`/
  `withCardPrint`/`actionFor` 只在非空时复制；`recordAutoPlays` 改成替换而不是 clear+add。
  一次 20k 搜索少约 20 万个空 ArrayList。
- `Action.label(card, target)` 按 (卡名, 目标名) 缓存 "A -> B" 字符串；同一个组合在每个节点都会
  重新拼一次，组合数只有卡×怪。
- 结果：S334 三 seed × 三臂 + S339/S338/S335/S336/S337/S180/S127/S210 → **44/0**；但 20k 墙钟
  没有可测变化（在 ±10% 机器噪声内）。结论：剩下的 GC 主要来自 fork 的**战斗对象**（drawPile 的
  卡、room 的 MonsterGroup），不是搜索簿记。再往下需要写时复制/持久化牌堆，属于设计级改动。

## 1.9 确定性（2026-12-04）：同盘面、同 node 上限可复现

先量了一次重复性：同一安装包连跑两次 S334（20k、seed 9301–9303），分数/步数逐项相同
（9999951/49、9899952/48、9995961/39）。搜索本身在一个固定节点预算下已经是确定的；跨运行见过
的 49 vs 44 步后来证明是**夹具状态**随门禁顺序变化（见 0b），不是同一份代码。输入里有几处
不干净：

0. **切片搜索不复位 per-search 静态状态（真正让结果随顺序变化的那一条）。**
   `Solver.solve/solvePortfolio` 入口和 `Gameplay.beginSearchAudit` 都会 `resetGuards()`，但探针
   直接 `new Solver.Session(...)` 时没有。于是 S285 的 20k 对照“自己先跑”时是
   9999951@13885，在 S283 矩阵之后跑时变成 9989956@12731；9302/9303 也同样变差
   （9869939@11674、9961948@7543），bestAt 正好落回前一轮同 seed 的节点。`TurnPlan`/
   `TargetFocus`/rebuild poison 这些 per-search 决策缓存跨搜索存活，下一条线会接着上一条的
   判断走。现在探针模式下 `Session` 构造即 `resetGuards()`；生产路径本来就由 Gameplay 复位，
   行为不变（`PotionTieredSession` 的各档仍共享一次计算内的缓存）。这一条是必要但不充分的。

0b. **夹具的“非棋面”状态跨门禁存活（真正让 S285 随顺序变化的那一条）。**
   修完 0 之后，S285 在完整早期门禁之后仍然是 9989956@12731，而单独跑 / 跟在 S283 后面是
   9999951@13885。逐项比对：盘面 digest 相同、386 个镜像标量只有 `CardCrawlGame.screenTimer`
   因时间不同、6 条 Megacrit RNG 计数器相同、`MathUtils.random` 状态相同、所有 solver 静态量
   在默认值——差异在“capture 会克隆、digest 不打印”的对象里。二分（S3…S270 干净 →
   S271…S278 脏 → S335/S336/S337 干净 → **S337 单独就脏**）定位到：S337 打开 hand-select 屏、
   填入一张牌、关屏；`closeCurrentScreen` 不清 `selectedCards`，而
   `AbstractDungeon.handCardSelectScreen` 是镜像 root，之后每次 capture 都把那张旧牌和开屏
   标志克隆进搜索。现在 `Synthetic` 在每个夹具开始时把两个选择屏复位成“关闭、空”
   （`selectedCards`/`targetGroup`/`numSelected`/`canPickZero`/…）。同类的进程级状态一并复位：
   `GameActionManager.clear()`（per-combat 静态计数）、四个 VFX 列表、
   `Settings.seed = spec.seed`、`RelicLibrary.getRelic` 的共享模板改 `makeCopy()`。

1. **夹具的 RNG 输入不完整。** 两处：
   - `MathUtils.random` 是进程级的，`resetRng` 原来没 seed 它；现在按 `seed*13+14` seed。
   - seed 发生在建盘**开始时**，而 setup 自己会消耗它（首次建盘还会初始化 CardLibrary/run
     shell）。同一个 spec 在“进程第一次建盘”和“之后的建盘”里，搜索起点的流不同。现在
     `startCombat` 之后**再 seed 一次**：搜索从 spec 的流开始，不接 setup 的账。
2. **beam 宽度会读实时堆。** `effectiveBeam` 在每一层读 `heapUsedMb()`：同一盘面可能这次 128 宽、
   下次 48 宽，取决于 GC 停在哪。而且日志把 beam tier（128→96）也写成
   `heap 436MB over limit 2325MB`，把排查引向错误方向。现在：
   - 第一判定只依赖 `Runtime.maxMemory()`（进程内常量）和配置 beam：`beam * 16MB > soft limit`
     就永不**起**宽；64 以下不触发（本来就很便宜）。
   - 实时堆只保留为 **OOM 兜底**（估算过于乐观、别的 mod 占内存时）；能装下 beam 的 JVM 永远
     走不到这条分支。
   - 日志分行说原因：`maxMemory-derived` 预算 vs 实时堆兜底。

验证：

- 新增 **S340**：同一 spec 建两次，`MathUtils.random` 首值相同；人为把 parked 时钟拨到过期后
  构造一个新 Session，断言它已被复位（`dirty=true clean=true`）；再在两次同盘面搜索之间插入
  另一盘面，score/win/HP/回合数/动作/选牌序列仍相同。
- **S108** 增加「装不下就永不起宽」分支（`heapUsedOverrideMb` 只给门禁用，避免为了测 latch 去
  分配几个 GB）。
- **S285/S290/S291** 的 20k 控制重定基：旧 1.7.2 数值在当前搜索上已不可达。新控制：
  9301 = 9999951@13885、9302 = 9899952@18482、9303 = 9995961@9541。
- 关键验证顺序（都曾复现出 9989956/9869939/9961948）：
  - `S337 → S285`：修复前脏，修复后三个 seed 全部逐位等于新控制。
  - `S283 → S285`（54 个 20k 单元）：216/0。
  - **完整早期门禁（S3…S278，含 S335–S339）→ S285**：三个 seed 全部通过（此前是 0/3）。
  - 完整早期门禁 + S285/S289/S290/S291/S334/S340/S108 → **292/0**。

注意：「自动」预算仍是**墙钟**（12s 或按怪物/血量算），两次按计算拿到的节点数可以不同，计划也
可能不同——这是预算语义，不是搜索不确定。要可复现选「无限」（秒数 0）：它按收敛/前沿耗尽停止，
没有时钟参与。

## 1.9 第五刀（未做）：为什么写时复制/持久化牌堆停在这里

`-Mode cost-fields`（share+deck+spine 之后）剩下的对象/叉：`drawPile` ≈120（约 35 张牌）、
`room` ≈243（3 个怪 + `SoulGroup`）、`hand` ≈42、`potions` ≈27，以及每张牌自己的
`baseValueModifiers`/`keywords`/`tags`/`cardModifiers`/`multiCardPreview` 各一个 `ArrayList`。

它们**全部是战斗会改写的对象**：牌在 `applyPowers`/出牌时改 `damage`/`cost`/`misc`，怪改
`intent`/`powers`/`moveHistory`，列表被 `add/remove`。镜像的正确性来自“跑真实对象”，所以共享
的前提是“确定只读”；透明写时复制需要拦截引擎对字段的直接写（Java 做不到），持久化牌堆需要替换
`CardGroup.group` 这个 `ArrayList`（引擎到处直接 `add/remove`，且列表元素还要映射到本分支的
克隆）。能做的是继续扩大**只读**白名单（presentation/masterDeck/spine 已吃掉 47.6% fork），
剩下的每一项都有真实写路径。下一个可行方向是“克隆对象池”（复用已丢弃分支的对象，削 GC）或
减少 fork 次数，两者都是设计级改动，不在 1.9 这一刀内。

## 2.0 Step 0（2026-12-04）：减少 fork 的测量

探针（不改搜索语义）：
- `-Mode candidates`：一次固定 20k 搜索的候选/去重/fork/同层重复计数；
- `-Mode write-fields`：父/子 world 逐字段 diff 的写集采样（每步真正被写的 card/power、
  牌堆、怪字段、GAM/RNG）。

**候选与同层重复**：

| 夹具 | legal | TargetFocus 后 | fork | 同层重复 | 晋升回放 fork |
|---|---:|---:|---:|---:|---:|
| F2（2 怪，10 牌） | 21044 | 20000 | 20000 | **126（0.63%）** | 87 |
| F3x3（3 怪，30 牌） | 20189 | 20001 | 20000 | **907（4.54%）** | 168 |

`afterCanonical == legal`：同牌面同目标的牌已经在 `Legal` 生成端合并，`canonicalCandidates`
没有额外可合并的。`TargetFocus` 丢掉 5.0% / 0.9%。同层重复是**不同动作到达同一 digest/位置键**
（不 fork 就不知道结果），不是可在 fork 前用语法键判定的等价候选。结论：**候选级去重的实际上限
就是这 0.6–4.5%，且大部分不可提前判定**；只值得补“同种药水不同槽位”这一条语法等价（这些夹具
没有药水，收益 0）。

**写集**（F3x3 84 个转移 / 力量夹具 PW 65 个转移）：

| 指标 | F3x3 | PW |
|---|---:|---:|
| 平均被写的 card（print 变/新建/消失） | 0.05（max 1） | 0.14（max 1） |
| 平均移动的 card（只换牌堆） | 1.95 | 3.06 |
| 平均 power 变化 | 0.74（max 3） | 0.51（max 3） |
| 平均怪字段变化 | 1.61 | 1.06 |

top 字段：`P.hand`/`P.discard`（每步）、`P.energy`（79/84）、`P.block`、monster `hp/powers/intent`、
`GAM.energyGained/turn`、`RNG.ai/shuffle`。兄弟候选的“被写 card”集合 Jaccard 为 **0**。

结论：一次转移的**状态写集很小**（约 2–3 张牌移动、≤1 张牌面变化、≤3 个 power、1–2 个怪字段，
加能量/格挡/GAM/RNG）。这支持“两阶段展开”原型：先在父 world 上 `apply → 读 digest/score →
undo`（零 fork），beam 只对**保留的子节点** fork；预期 fork 数从候选总数（20k）降到每层 beam
保留数之和（估 1–3k），同时 journal 只需记录这十几项变化。下一步做该原型与差分门禁，不先做对象池。

## 2.0 Step 1a（2026-12-04）：apply/undo 与 fork 逐位一致

`-Mode undo-check`：父 world 只 fork 一次；对每个候选 `install → 快照 → Legal.apply →
pumpUntilSelection → trimPresentation → 读 digest → undo → 读 digest`，再与 `Solver` 真正记录的
`Choice.digest` 对拍。

结果：F2 **21/21**、F3x3 **42/42**、力量夹具 **34/34**。两处最初的 `Sever Soul` 差异是探针少做了
`pumpUntilSelection` 与 `trimPresentation`（`DeathSettle` 会清掉死亡怪的 power）；补齐后一致。
快照目前是**全字段**的（比将来的 delta journal 慢，只用于验证可逆性）；这说明写集可以被精确回滚。

下一步：两阶段展开——评分阶段在同一 working world 上 apply/undo，beam 只对**保留的子节点**
fork；需要把“层末 beam 选择”和“保留子节点的 world 物化”拆开。

## 2.0 Step 1b（原型，默认关闭）：两阶段展开

`search.twoPhaseFork`（默认 **off**）：候选在父 world 上 `apply → undo`（`UndoJournal`）并读
`Choice`，不 fork；层末 beam 只对**保留的子节点**物化：`materializeTracked` 在同一个父 world 上
重放该 action → `readBack()` → fork 已应用状态 → undo + `restoreCells`。屏幕动作回退到旧的
`materializeChild`/`expand` 路径。`-Mode two-phase`（3k）与 `-Mode two-phase-20k` 用同一夹具、
同一 cap 跑 off/on 对比，交替顺序、每个 arm 取两次较快值，避免 JIT 冷启动偏向第二个 arm。

**先修掉的错误**：首轮流物化时 `JawWorm` 的 digest `dm=7` 在重放后变成 `dm=11`，断言中止。
根因不在评分/物化路径的 settle 差异，而在 `UndoJournal`：`ObjState` 只快照原始类型/字符串/枚举，
`AbstractMonster.move` 是 `EnemyMoveInfo` **引用**，没有被恢复。同一层里先评分的卡牌看到旧
`move`；后续 end-turn 候选把 `move` 换成下一招，undo 只恢复了 `intent/nextMove/intentDmg`，于是
层末重放时 `applyPowers()` 用新 `move.baseDamage` 重算 `intentDmg`，而 `intent` 仍是恢复后的值
（`ATTACK_DEFEND` + `dm=11`），digest 里只有 `dm` 不同。`UndoJournal` 现在显式恢复 `move` 引用
（`MOVE` 反射字段）；undo-check 仍全绿。另外 `UndoJournal` 改为**每个父 world 只 capture 一次**
（同一节点的所有候选共享同一份干净快照），capture 从每候选一次降为每节点一次。

**等价性（硬门槛）**：F2、F3x3 在 cap 3000 与 20000 下 `win/score/hpLoss/turns/plan` 全部一致，
每个保留子节点的物化 digest 断言通过。fork 数（cap 20000）：

| 夹具 | off forks | on forks |
| --- | --- | --- |
| F2 | 20000 | 10682 |
| F3x3 | 20000 | 6904 |

**但并没有稳定变快**，所以默认关闭、不启用。`-Mode two-phase` 的 per-arm profile（cap 3000）：

| 夹具 | arm | fork | apply | readBack | digest | install+uninstall |
| --- | --- | --- | --- | --- | --- | --- |
| F2 | off | 943ms (34%) | 1117ms | 297ms | 55ms | 340ms |
| F3x3 | off | 1235ms (46%) | 926ms | 237ms | 33ms | 250ms |

成本账：两阶段省掉 `(N-K)` 次 fork，但要付 `N × (undo + 摊薄 capture)`（约 58µs/候选），
并且每个保留子节点 `K` 在层末**再 apply+pump+readBack+digest 一次**再 fork。F2 的 fork 只占
34%，K/N≈43%，二次 apply 的成本超过省下的 fork；F3x3 的 fork 占 46%、K/N≈35%，才勉强打平/小赢。
交替 4 次取较快值：F2 off 1327ms / on 2051ms；F3x3 off 1792ms / on 1652ms——符号随夹具翻转，
没有可依赖的收益。

**结论**：两阶段的价值是证明“评分/撤销”语义可对齐，但它把每个保留子节点的 apply/pump 做两遍，
而 fork 已经只占节点成本的三分之一左右，靠省 fork 换不回来。原型保留在
`perf/2.0-fork-reduction`，默认关闭，不合并、不发布。

## 2.0 Step 1c（已否决）：入场即 fork

Step 1b 的失败点在“层末再 apply 一次”。Step 1c 直接去掉它：评分时维护一个**运行中的 top-W**
（`Session.admission`，顺序与层排序完全一致：`rank+noise`、`score`、`digest`），
候选仍在 top-W 里就当场 `materializeTracked` 物化（一次 fork），掉出 top-W 的候选只评分、
不 fork；层末照旧 `trimBeam`，漏网的保留节点走原来的回退重放（`lateForks` 计数）。
W = `bandOffset + 2*max(beam, 24) + 8`，正好覆盖 `trimBeam` 的 diversity 窗口。
一个坑：W 不能用 `effectiveBeam()` 算——它会推进堆守卫的 latch，把 off 路径的 beam 时机也改掉。

**结果（cap 20000，off/on/on/off 各取较快值）**：语义仍然一致（`match=true`、`lateForks=0`），
但 fork 只少了一点，时间更慢：

| 夹具 | off forks | on forks | off ms | on ms |
| --- | --- | --- | --- | --- |
| F2 | 20000 | 19303 | 7861 | 12206 |
| F3x3 | 20000 | 16631 | 11534 | 14899 |

**为什么这条线到底了**：frontier 只有 24 个节点，每个节点平均 2.4 个候选，所以**每层只有约 57
个候选**；`trimBeam` 的 diversity 必须看到 `top-2*max(beam,24)=48` 才能选出 24 个，因此每层
最多只能跳过约 9 次 fork。而 `UndoJournal` 要作用在全部约 57 个候选上（实测 `undo` 28–58µs，
capture 摊薄约 31µs/候选）。即使假设一个“只 fork 最终 24 个”的完美准入，每层也只省 33 次
fork ≈10ms，抵不过 journal 的 ≈5ms；而 fork 在节点成本里本来只占 31–34%。

**结论**：1.9 的共享已经把 fork 从 354µs 降到 152µs（2.33×，`-Mode cost-fields` 同 JVM 实测）。
剩余 fork 成本主要是每次都要复制的约 30 张牌（它们是可变的必要状态，不能共享）；一个节点约 1ms
的成本里 apply 占约 37%、fork 占约 31%。再往下需要换状态模型（持久化/COW），不是再加一个
journal 或共享字段能到的。Step 1b/1c 的原型都保留在 `search.twoPhaseFork` 后面，**默认关闭**。

## 2.0 Step 2（测量完成，未改代码）：apply / 每帧成本

`-Mode cost-frames`：F3x3、cap 20000，`Driver.measureFrames` 打开（逐帧记录 update 前的
action 类、update 纳秒；progressHash 每 4 帧采样一次，不按帧付哈希成本）。

- 20000 节点 / 11148ms；engine update 890254 次（44.5/节点），update 合计 2125ms（19% wall）；
  drain 循环自身的检查 674ms（6%）；`pumpRoomObjects` 537ms（update 的 25%）。
- 按类（ms / 次数 / 每次 / 采样中不改变状态的 share）：
  `-=706/54691/12.9us/0%`、`DrawCardAction=343/74405/4.6us/47%`、
  `DamageAction=236/66744/3.5us/36%`、`WaitAction=146/54636/2.7us/78%`、
  `ApplyPowerAction=113/20026/5.6us/92%`、`HandCheckAction=88/27752/3.2us/9%`、
  `UseCardAction=84/71138/1.2us/78%`、`MakeTempCardInDiscardAction=37/8958/4.1us/100%`。
- 全体采样帧 51% 不改变 progressHash；但高 np 的类都是 duration 时间窗口，B181 已证明**不能
  整体加速**（Hexaghost Inferno 的灼伤升级与生成发生在不同窗口）。真正可跳的纯展示只有
  `WaitAction`/`MakeTempCardInDiscard`/`ExhaustSpecificCard` 等，合计 <2% wall。
- 同次 profile：fork 4817ms（43%）、apply 3160ms（28%）、readBack 963ms（9%）、
  install 662ms（6%）、uninstall 353ms（3%）、digest 167ms（2%）。

结论：apply 侧的现实收益约 2–5%，不值得承担等价性风险；每节点成本已经分散到
fork/apply/readBack/install 四处，没有 20% 级的单点。若还要明显提速，只剩“同样答案用更少节点”
（搜索质量/pruning）这一杠杆。

## 2.0 Step 3（采纳）：局外不计 下去掉 H1 的 5 HP 缓冲；turn-plan 日志限流

**H1 缓冲**：`Limits.adaptiveSlackHp()` 现在按模式取值——局外计 5 HP（成长/金币使胜利附加项
可能变化），局外不计 0（`adaptiveStop` 已要求 GrowthCredit 关，附加项可证为常数）。这不是新
启发式：S325 的无缓冲配置本来就是这个模式，1.8-final 为局外计 加了缓冲后变成了无条件生效。
`Session` 构造时读一次，`search.adaptiveSlackHp` 可钉值 A/B。

`-Mode adaptive-slack`（局外不计，cap 20000）：

| 夹具 | slack=5 | slack=0 |
| --- | --- | --- |
| F2/9301 | score 9,999,951，bestAt 13,885 | 同分同线，bestAt **6,102** |
| F3x3/5001 | score 9,975,978，hp 18 | score **9,981,976**，hp **15**（+5,998） |

无掉分；F3x3 是“省下的节点被花到更深的分支上，找到更好的线”。门禁 **S325+S326 40/0**
（六 seed × F2/F4，硬条件 onScore ≥ offScore；F4/9305 +4）。

**日志**：`Solver.candidates()` 每个展开节点都把 `turn plan:` 写进 solver.log——一次 20k 搜索
19,657 行，占全部 INFO 的 99%，而 `Log.write` 是 synchronized + 每行 flush。现在同一行每秒最多
一次（`planNoticeDue`），同一次搜索的日志从 19,657 行降到 2 行。这是 I/O 卫生，不改变搜索。
