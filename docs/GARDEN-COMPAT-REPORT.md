# 花园 × spire-pilot 适配问题与附魔生效审计

> **状态（2026-12-09）：本报告是修复前的审计记录，下列问题均已有对应改动。**
>
> - 花园 `8db456b`：结束回合特性改到 `AbstractRoom.endTurn` prefix；暗相手牌上限在弃牌时释放；
>   重映/重组排除状态与诅咒；锐化/闪箔文字对齐；删除死代码 `traitTier()`。
> - 字修（工作区）：`CardComponents` 按 `cardID` 回查，`create()`/`createComponent()` 走
>   `CardLibrary` 并 `makeCopy()`（详见 [ZIXIU-GARDEN-FIX.md](ZIXIU-GARDEN-FIX.md)）。
> - spire-pilot `2.0.5`：沙盒结束回合改为实机顺序（先弃牌、再 latch），与修复后的花园钩子配套。
>
> 下文保留修复前的代码位置与证据，作为核对依据；其中“现在/仍然”描述的是修复前状态。
>
> 对象：spire-garden（花园）。结论来自读 `spire-garden` / `spire-zixiu` 源码 + 反编译
> `D:\Steam\steamapps\common\SlayTheSpire\desktop-1.0.jar`（游戏版本 12-18-2022）核对调用链，
> 不是逐条实战录像。标注“已核实”的条目有字节码或调用点证据。
>
> pilot 侧对应修复已经在 spire-pilot 完成：`drive/Driver.java` 结束回合顺序改为与实机一致，
> 沙盒不再提前 latch `turnHasEnded`，因此不会再算出一个实机做不到的“回合结束升级”。

---

## 0. 一句话结论

1. **实机里 `GameActionManager.endTurn()` 永远在手牌已经弃掉之后才被调用**。花园的
   `EndTurnTraitPatch` 挂在这个方法上，所以「素描 · 草稿/临摹」的回合结束特性**在实机永远不触发**。
2. 还有几个特性的**行为与卡面/关键词描述不一致**（会把状态/诅咒放回手牌、手牌上限永久泄漏、
   锐化倍率与悬浮说明不一致、闪箔数值改了但卡面不刷新），以及**变异模板效果从未执行**。
3. 字修的合/拆产物用 `new` 直接构造、绕过 `CardLibrary`，所以花园装在字形牌/部件牌上的变异
   不会出现在合字/拆字产物上（跨 mod 缺口，需要花园或字修配合）。

---

## 1. 回合结束特性在实机不触发（确定 bug，最高优先级）

### 实机链路（已用字节码核实）

```
EndTurnButton.disable(true)
  → 压入 NewQueueCardAction 哨兵，置 player.endTurnQueued
下一帧 AbstractRoom.update() 看到 isEndingTurn
  → room.endTurn()
       AbstractPlayer.applyEndOfTurnTriggers()
       addToBottom(ClearCardQueueAction)
       addToBottom(DiscardAtEndOfTurnAction)     ← 非保留手牌在这里被弃掉
       addToBottom(new AbstractRoom$1())
AbstractRoom$1.update()
  → addToBot(new EndTurnAction())                 ← 这里才走到下面
EndTurnAction.update()
  → GameActionManager.endTurn()                   ← turnHasEnded = true
```

全 jar 中只有 `EndTurnAction` 调用 `GameActionManager.endTurn()`。

### 花园现在的挂法

`src/main/java/garden/patches/EndTurnTraitPatch.java:17`

```java
@SpirePatch(clz = GameActionManager.class, method = "endTurn")
```

`MutantCard.onGardenEndOfTurnInHand()`（`MutantCard.java:404`）扫描 `AbstractDungeon.player.hand.group`，
但触发时手牌已经进 limbo/弃牌堆，扫描结果为空（只有 retain 牌例外）。**所以「临摹」在实机是死特性。**

### 后果

- 实机：特性不生效（玩家视角“附魔没生效”）。
- spire-pilot 旧沙盒在 `room.endTurn()` 之前直接调用 `gam.endTurn()`，钩子看到满手牌 → 沙盒升级了
  一张手牌，计划 `H=zixiu:Mi+…`；实机升级没发生，实际 `H=zixiu:Mi…` → 执行审计判定
  「局面与计划不一致」，计划作废。pilot 侧已改为实机顺序，这个偏差不会再出现。

### 建议修法

把补丁换到**弃牌动作排队之前**。`AbstractRoom.endTurn()` 的 prefix 最直接：

```java
@SpirePatch(clz = AbstractRoom.class, method = "endTurn")
public static class EndTurnPatch {
    @SpirePrefixPatch
    public static void Prefix(AbstractRoom room) {
        if (AbstractDungeon.player == null || AbstractDungeon.player.hand == null) {
            return;
        }
        for (AbstractCard card : new ArrayList<AbstractCard>(AbstractDungeon.player.hand.group)) {
            if (card instanceof MutantCard) {
                ((MutantCard) card).onGardenEndOfTurnInHand();
            }
        }
    }
}
```

也可以挂 `AbstractPlayer.applyEndOfTurnTriggers` 的 postfix。两种都能保证：实机
（按钮 → `room.endTurn()`）和 pilot 沙盒（`Driver.endTurn()` 直接调 `room.endTurn()`）看到同一份手牌。

> 注意：修好后，被升级的牌在本回合结束时仍会正常弃掉；要肉眼验证，请用保留牌或下一回合抽回来。

---

## 2. 附魔生效审计表

| 滤镜 | 特性 | 触发 | 结论 |
| --- | --- | --- | --- |
| 负片 | 反转 | 打出 | ✅ 触发点正确 |
| 轮廓 | 破甲 | 打出 | ✅ 触发点正确 |
| 低饱和 | 褪色 | 抽到 | ✅ 触发点正确 |
| 高对比 | 锐化 | 被动 | ⚠️ 数值与悬浮说明不一致（见 §4） |
| 毛玻璃 | 迷雾 | 打出 | ✅ 触发点正确 |
| 像素化 | 重组 | 打出 | ⚠️ 会把状态/诅咒塞回抽牌堆（见 §5） |
| 网点 | 分镜 | 打出 | ✅ 触发点正确 |
| 霓虹 | 过曝 | 抽到 | ✅ 触发点正确 |
| 复古胶片 | 重映 | 消耗时 | ⚠️ 会把状态/诅咒放回手牌（见 §5）；且非消耗牌几乎不触发 |
| 素描 | 草稿/临摹 | 回合结束在手牌 | ❌ **实机永不触发**（见 §1） |
| 炫彩 | 棱彩 | 打出 | ✅ 触发点正确（原卡效果再结算一次） |
| 镭射 | 全息 | 抽到 | ✅ 触发点正确（加入 0 费幻影） |
| 闪箔 | 金属 | 打出 | ⚠️ 数值生效，卡面文本不刷新（见 §6） |
| 负片（暗相） | 手牌上限 +1 / 首次返还能量 | 抽到/打出 | ⚠️ 手牌上限会永久泄漏（见 §3） |

“触发点正确”指：`AbstractPlayer.draw(int)` 调 `triggerWhenDrawn`、`CardGroup.moveToExhaustPile`
调 `triggerOnExhaust`、ON_PLAY 直接走 `MutantCard.use()`。这些没有逐张在实战里跑过。

---

## 3. 暗相（BALATRO_NEGATIVE）手牌上限永久 +1

- `MutantCard.triggerWhenDrawn()`（`MutantCard.java:298`）：`player.gameHandSize++`，置 `handSizeApplied`。
- `releaseHandSize()`（`:436`）只在三处调用：打出（`:270`）、消耗（`:312`）、回合结束钩子（`:405`，见 §1 已坏）。
- **回合结束弃牌、弃牌效果、换手牌等路径都不回收** → 每张暗相每回合净 +1 手牌上限，实机会越玩越大，
  且与描述“在手牌时手牌上限 +1”不符。

建议：在 `triggerOnManualDiscard()` 里也 release；更稳的做法是把“暗相加成”作为玩家维度计数，
每回合开始按手牌里实际存在的暗相重算一次（而不是靠每条移除路径记得回收）。

---

## 4. 锐化（HIGH_CONTRAST）倍率与悬浮说明不一致

- 悬浮关键词（`FilterKeywords.java:45-47`）：`×(1 + 0.25X)` → X=1 是 1.25，X=2 是 1.5。
- 实际 `HighContrastFilter.damageMultiplier()`（`:69-71`）：`tier >= 2 ? 2.0f : 1.5f` → 1.5 / 2.0。
- 卡面特性行（`traitDescZh`）用的是实际倍率，所以卡面和悬浮说明互相矛盾。

二选一：把实现改成 `1f + 0.25f * tier`，或把关键词说明改成与实现一致。

---

## 5. 重映 / 重组 没有排除状态牌与诅咒

- `VintageFilter.applyTrait()`（`VintageFilter.java:93-105`）：只排除“自己”`c != card`，
  会把灼伤、诅咒等从消耗堆拿回手牌。文字写的是“非状态/诅咒牌”。
- `PixelateFilter.applyTrait()`（`PixelateFilter.java:66-80`）：把弃牌堆**全部**牌加入候选，
  会把状态/诅咒放到抽牌堆顶。文字写的是“随机非状态/诅咒牌”。

建议两处循环加：

```java
if (c.type != AbstractCard.CardType.STATUS && c.type != AbstractCard.CardType.CURSE) { ... }
```

---

## 6. 闪箔（FOIL）数值生效但卡面不刷新

`MutantCard.gardenPermanentBoost()`（`:420-434`）修改 `baseDamage` / `baseBlock` / `baseMagicNumber`，
但 `refreshDescription()`（`:492`）重建描述时用的仍是 `delegate.rawDescription`，数字没有变化。
玩家看到的是“描述没写加成、卡面数值也不一定刷新”，容易误判没生效。
建议在描述里追加一行“本场战斗 +N”或在 boost 后重建数值文本。

---

## 7. 变异稀有度不再决定特性强度（与 SPEC / UI 语义不符）

- `MutationInstance.traitTier()`（`MutationInstance.java:32-36`）是死代码，永远返回 1。
- 实际强度 `MutantCard.xValue()`（`:248-250`）只看卡牌是否升级（1 或 2）。
- 结果：稀有/特殊变异在 UI 上有稀有度，但特性强度不会更高；SPEC §7 的 “tier = rarity + 1（1–4）”
  与实现不一致。要么恢复 rarity 参与，要么把 UI/SPEC 改成“X 只看升级”。

---

## 8. 变异模板（猛击 / 壁垒）的数值从未执行

- `MutationTemplates.STRIKE/GUARD` 只有 `id/name/magnitude` 等元数据。
- `MutantCard.use()` 走 `applyTemplateEffect()` → `delegate.use()`，即**原卡效果**；
  `MutationInstance.magnitude` 全项目无人读取（grep 只有构造/拷贝）。
- SPEC §7 写的是“变异完全替换原卡效果，不调用原卡 use()”，实现是“原卡效果 + 特性”。
  如果玩家觉得“附魔只有一行字、主效果没变”，原因就在这。

---

## 9. 跨 mod 缺口：字修合/拆产物绕过 CardLibrary

- `spire-zixiu/src/main/java/zixiu/cards/CardComponents.java:133` `create(String glyph)` 用
  `FACTORY` 里的 `new Xing()` 等直接构造；`:161` `createComponent()` 同样直接 `new`。
- `HandActions.executeFusion()`（`spire-zixiu/.../ui/HandActions.java:226`）与 `PilotBridge.resolveFusion`
  都走 `create()`。
- 花园的“安装变异”是替换 `CardLibrary.cards` 的原型；直接 `new` 的牌不会经过这个 map。

**结果**：玩家把变异装在字形牌/部件牌（如 杏、木、口）上时，牌组里的副本是变异卡，
但合字/拆字产出的那张是原卡，看起来就是“附魔没生效”。

修法二选一：

1. 字修侧：`create()`/`createComponent()` 改成从 `CardLibrary.cards` 取原型再 `makeCopy()`
   （对缺失 id 保留 `new` 兜底）；这样任何 mod 的卡池替换都自动生效。
2. 花园侧：提供 `public static AbstractCard decorate(AbstractCard card)`（有 active 变异则返回
   `new MutantCard(...)`），由字修在 `new` 之后调用。

---

## 10. 如何验证

1. **实机验证 §1**：给一张牌装「素描」变异，进战斗把它留在手牌，结束回合。
   现状：不会升级任何牌。修好后：会升级（若被弃掉，用保留牌或下回合抽回来看）。
2. **pilot 侧门禁**：`tools/run.ps1 -Gates "S169,S170"`（结束回合弃牌/灼伤/回合推进）。
   本次修改后 34 项结束回合相关门禁全过。
3. **实机验证 §3**：装一张「暗相」，连续结束若干回合，看手牌上限是否持续变大。

---

## 11. pilot 侧的配合

- pilot 沙盒现在按实机顺序结束回合：`AbstractRoom.endTurn()` 排队的 `AbstractRoom$1 → EndTurnAction`
  在弃牌之后才 latch `turnHasEnded`（`spire-pilot/src/main/java/spirepilot/drive/Driver.java:1559`）。
- 花园已按 §1 把钩子移到 `AbstractRoom.endTurn` prefix（`8db456b`），pilot 不需要再改：
  实机与沙盒都会在弃牌前拿到同一份手牌。
- 仍按 `spire-garden/docs/PILOT-COMPAT.md` 的约定：**战斗内行为不要用 `PilotCompat` 守卫**，
  只有写局外状态（存档、种子、CardLibrary）的钩子才 no-op。
