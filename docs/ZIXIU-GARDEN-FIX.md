# 字修 × 花园：跨 mod 适配改造方案

> 对象：`spire-zixiu`。
> 目标：花园把变异装到字修的部件牌 / 字形牌上之后，字修的合字、拆字、材料识别、
> 手牌部件计数、预览和 pilot 镜像仍然认得出这张牌，并且新建出来的产物也带上变异。
>
> 只改 `src/main/java/zixiu/cards/CardComponents.java`，不需要依赖花园的类。
> 花园侧的 `MutantCard` 沿用原卡 `cardID`，所以用 `cardID` 做回查即可。

---

## 0. 根因

字修现在有三处按“Java 类型”判断：

| 位置 | 现在 | 变异卡（`MutantCard`）的问题 |
| --- | --- | --- |
| `glyphOf(card)` | `GLYPHS.get(card.getClass())` | `MutantCard` 的 class 不在表里 → 拆不了、`hasFreshWord` 看不到 |
| `isFusable(card)` / `expand(card)` | `card instanceof ComponentCard` | 变异后的部件牌不是 `ComponentCard` → 不能当合字材料 |
| `create()` / `createComponent()` | `new X()` | 直接 new 出原卡，绕过 `CardLibrary` → 产物没变异 |

`MutantCard.cardID` 与原卡完全一致（花园安装时就是替换 `CardLibrary.cards` 里的同一个
`cardID`），所以类型判断全部可以降级成 `cardID` 回查。

---

## 1. 新增两张回查表

在 `CardComponents` 里加：

```java
import com.megacrit.cardcrawl.helpers.CardLibrary;

private static final Map<String, String> GLYPH_BY_ID = new HashMap<String, String>();
private static final Map<String, Component> COMPONENT_BY_ID = new HashMap<String, Component>();
```

- `GLYPH_BY_ID`：`cardID -> glyph`。在 `register(...)` 里顺手填：

```java
private static void register(String glyph, Supplier<AbstractCard> factory, Class<?> type) {
    FACTORY.put(glyph, factory);
    GLYPHS.put(type, glyph);
    AbstractCard card = factory.get();
    if (card != null) {
        GLYPH_BY_ID.put(card.cardID, glyph);
    }
}
```

- `COMPONENT_BY_ID`：`cardID -> Component`。用现有的 10 个部件实例建一次：

```java
static {
    for (Component c : Component.values()) {
        AbstractCard card = createComponentRaw(c);
        if (card != null) {
            COMPONENT_BY_ID.put(card.cardID, c);
        }
    }
}
```

> 这样会在类加载时把每张字形卡构造一次。`glyphsOfRarity(...)` 本来就在这么做，
> 开销可接受；如果不想加，也可以改成首次 `glyphOf` 未命中时惰性填充。

---

## 2. 把 `create()` / `createComponent()` 统一走 `CardLibrary`

把原来的 switch 原样保留，改名成 `createComponentRaw`；两个公开方法加一层装饰：

```java
public static AbstractCard create(String glyph) {
    Supplier<AbstractCard> factory = FACTORY.get(glyph);
    return factory == null ? null : decorate(factory.get());
}

public static AbstractCard createComponent(Component component) {
    return decorate(createComponentRaw(component));
}

private static AbstractCard createComponentRaw(Component component) {
    switch (component) {
        case HUO:  return new Huo();
        case MU:   return new Mu();
        // ... 原 switch 原样搬过来 ...
        default:   return null;
    }
}

/**
 * 如果 CardLibrary 里这个 cardID 被别的 mod 换成了另一个实现
 * （花园的 MutantCard 就是这种情况），复制那个实现，而不是用刚 new 出来的原卡。
 */
private static AbstractCard decorate(AbstractCard fresh) {
    if (fresh == null) {
        return null;
    }
    AbstractCard live = CardLibrary.cards.get(fresh.cardID);
    if (live != null && live.getClass() != fresh.getClass()) {
        return live.makeCopy();
    }
    return fresh;
}
```

要点：

- 不要写 `instanceof MutantCard`，也不要 import 花园的类；用“class 不同”判断，对其他
  替换卡池的 mod 也通用。
- `live == null` 或 class 相同（没安装变异）时返回刚 new 的原卡，保持现有行为。
- `makeCopy()` 在花园 `MutantCard` 里已经实现：会带上 mutation / filter，并复制升级次数。
- `create()` 也被 `SplitPreview`、`FusionPreview`、`ChooseWordAction`、`PilotBridge`
  共用，所以改这一处，预览、实际产物、pilot 镜像会一起生效。

---

## 3. 识别层改成 cardID 回查

### 3.1 新增 `componentOf`

```java
public static Component componentOf(AbstractCard card) {
    if (card == null) {
        return null;
    }
    if (card instanceof ComponentCard) {
        return ((ComponentCard) card).component();
    }
    return COMPONENT_BY_ID.get(card.cardID);
}
```

### 3.2 `expand`

```java
public static List<Component> expand(AbstractCard card) {
    Component component = componentOf(card);
    if (component != null) {
        return java.util.Collections.singletonList(component);
    }
    String glyph = glyphOf(card);
    if (glyph != null) {
        return ZixiuLexicon.partsOf(glyph);
    }
    return java.util.Collections.emptyList();
}
```

### 3.3 `glyphOf`

```java
public static String glyphOf(AbstractCard card) {
    if (card == null || componentOf(card) != null) {
        return null;
    }
    String glyph = GLYPHS.get(card.getClass());
    if (glyph != null) {
        return glyph;
    }
    return GLYPH_BY_ID.get(card.cardID);
}
```

顺序很重要：先排除“它其实是部件牌”，再查 class 表，最后按 cardID 回查。
变异后的字形牌 class 查不到，但 cardID 能查到。

### 3.4 三个判断

```java
public static boolean isFusable(AbstractCard card) {
    return componentOf(card) != null;
}

public static int componentCount(List<AbstractCard> cards) {
    int count = 0;
    for (AbstractCard card : cards) {
        if (componentOf(card) != null) {
            count++;
        }
    }
    return count;
}
```

`But` / `Trio` 这类“手牌里部件数 ≥ 3”的卡会自动把变异后的部件牌算进去。

---

## 4. 不要改的地方

- 不要动 `FACTORY` 的注册表、配方表、`ZixiuLexicon`。
- 不要动 `markTransient`：它对 `MutantCard` 副本同样适用（加虚无/消耗）。
- 不要动 `upgradeIfPossible`：`MutantCard.upgrade()` 会走原卡升级并保留变异。
- 不要在 `decorate()` 里递归调用 `create()`：`makeCopy()` 不会回到 `create()`，无递归风险。
- 不要用 `CardLibrary.cards.get(...)` 的返回值直接当新卡返回给调用方；必须 `makeCopy()`，
  否则手牌/牌堆会共享同一个原型实例。

---

## 5. 验收

### 构建

```bash
cd C:/Users/10797/ZCodeWorkspace/spire-zixiu
bash scripts/build.sh
# 期望：built mod/zixiu.jar
```

### 实机步骤（花园 + 字修同时启用）

1. **变异部件牌当材料**：给「木」装任一变异，进战斗打开「合」，变异木应能被选中，
   并且 `But` / `Trio` 的“手牌部件数”应把它算进去。
2. **变异字形牌可拆**：给「杏」装任一变异，打开「拆」，应能选中并拆出部件；
   拆出的部件若本身有 active 变异，应直接以变异形态入手。
3. **合字产物带变异**：先给某个字（如「林」）装变异，再用两张木合出「林」；
   产物应是带整卡滤镜和特性的变异卡，而不是原卡。
4. **预览一致**：合/拆预览里显示的就应该是最终产物（带变异）。
5. **pilot 镜像**：`PilotBridge.resolveFusion` / 拆字走同一套 `CardComponents`，
   不需要额外改；现有 S169/S170 结束回合门禁应保持通过。

### 回归点

- 没装花园时，`decorate()` 的 `live.getClass() == fresh.getClass()`，行为与现在完全一致。
- 部件牌/字形牌的 `cardID` 必须稳定；如果某个字修卡改过 ID，旧存档里的变异回查会失效
  （与花园自身的 `sourceKey` 规则一致）。
