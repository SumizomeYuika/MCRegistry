# 导出数据契约

一次导出产出 **1 个主文件 + 8 张扩展表**。所有表都带 `meta`（版本信息），
下游据此判断这张表对应哪个版本，不要跨版本混用。

| 文件 | 内容 | 主要消费方 |
|---|---|---|
| `registries.json` | 版本 + 注册表清单 + **方块状态表** | 区块解析（state id → 方块名），**格式与旧版完全一致** |
| `blocks.json` | 方块属性与挖掘需求 | 挖掘/寻路/能否破坏判断 |
| `tags.json` | 标签（block/item/fluid） | 工具等级、物品分类的原始依据 |
| `items.json` | 物品 + 默认数据组件 | 物品识别、NBT/组件比较 |
| `recipes.json` | 全部配方 | 合成规划 |
| `translations.json` | 翻译总表 | 中文名/提示文本 |
| `assets.json` | 方块模型/贴图索引 | 渲染时定位资源 |
| `gui.json` | 菜单类型 + GUI 贴图 + 槽位 | 背包/容器界面解析 |
| `channels.json` | 协议通道 + 模组清单 | 判断能否进服 |

---

## 0. 为什么是「一组表」而不是一个大 JSON

整合包里 `blockStates` 就有三十多万条，配方、贴图索引各自又能到几 MB。
全塞进一个对象里，序列化时内存翻倍，而且下游只想读一张表也得解析整个文件。
拆成一表一文件后：可以边算边写、可以 `-Dmcreexport.only=` 只导需要的、
`git diff` 时也能一眼看出是哪类数据变了。

**`registries.json` 的格式一个字节都没改**，所以 mcbot 这类已经接上的下游不需要任何改动。

---

## 1. `registries.json`（主表，兼容旧版）

```json
{
  "meta": { "id": "26.1.2", "name": "26.1.2", "protocol": 775,
            "dataVersion": 4790, "dataSeries": "main" },
  "registries": { "minecraft:block": ["minecraft:air", "..."], "create:block": ["..."] },
  "blockStates": [
    { "id": 0, "block": "minecraft:air" },
    { "id": 10771, "block": "minecraft:acacia_button",
      "properties": { "face": "floor", "facing": "north", "powered": "false" } }
  ],
  "registry_count": 95,
  "entry_count": 6812,
  "block_state_count": 29873
}
```

- `registries` 里的顺序就是该注册表的 raw id 顺序（Holder 的 VarInt id）
- `blockStates` 的 `id` 就是网络上用的 state id，可以直接建数组查表
- `block` 是**带命名空间**的完整 id（与官方 `blocks.json` 的短名不同），模组方块靠它区分

---

## 2. `blocks.json`（方块属性 + 挖掘需求）

```json
{
  "meta": { ... },
  "count": 1168,
  "blocks": {
    "minecraft:obsidian": {
      "hardness": 50.0, "resistance": 1200.0, "requires_correct_tool": true,
      "light": 0, "air": false, "ticking": false, "states": 1,
      "id": 193, "map_color": 29,
      "tags": ["minecraft:mineable/pickaxe", "minecraft:needs_diamond_tool", "..."],
      "tool": "pickaxe", "min_tier": "diamond"
    }
  }
}
```

| 字段 | 含义 |
|---|---|
| `hardness` | 破坏基准时间（秒）。**-1 表示不可破坏**（基岩/屏障） |
| `resistance` | 抗爆值 |
| `requires_correct_tool` | 不用对工具是否掉落 |
| `tool` | 从 `mineable/*` 标签推出的工具类型：pickaxe/axe/shovel/hoe/shears/sword，无则缺省 |
| `min_tier` | 从 `needs_*_tool` 推出的最低等级：stone/iron/diamond…；缺省表示木/金即可 |
| `light` | 发光等级 0..15 |
| `states` | 该方块的状态数 |
| `id` | 方块注册 id（**不是 state id**） |
| `tags` | 该方块所属的全部 block 标签（已展开 `#` 引用） |

原版没有「这个方块需要什么工具」这样的数据字段，全是标签 + 代码判断，
所以这里直接翻成 `tool`/`min_tier`，省得每个下游都重学一遍规则。

---

## 3. `tags.json`

```json
{
  "meta": { ... }, "tag_count": 461, "kinds": "block,fluid,item",
  "tags": {
    "block": { "minecraft:mineable/pickaxe": ["minecraft:stone", "..."] },
    "item": { "minecraft:swords": ["minecraft:wooden_sword", "..."] },
    "fluid": { "minecraft:water": ["minecraft:water", "minecraft:flowing_water"] }
  }
}
```

合并规则（与官方一致）：同名标签文件按 jar 优先级叠加（后加载覆盖前），
`replace: true` 先清空，`#` 开头的引用在最后做定点展开（含跨命名空间的 `#c:xxx`）。
默认只导 `block,item,fluid`，`-Dmcreexport.tags=*` 导全部类别。

---

## 4. `items.json`

```json
{
  "meta": { ... }, "count": 1500,
  "items": {
    "minecraft:diamond_sword": {
      "id": 700, "max_stack": 1, "max_damage": 1561, "rarity": "epic",
      "components": { "minecraft:max_damage": 1561, "minecraft:rarity": "epic", "...": "..." }
    }
  }
}
```

`components` 是 1.20.5+ 的**数据组件**（`DataComponentMap`）用各自 codec 编码后的 JSON，
key 是组件注册 id。某个组件编码失败时该物品仍会导出，另附
`"component_errors": {"minecraft:xxx": "错误信息"}`。

---

## 5. `recipes.json`

```json
{
  "meta": { ... }, "count": 1516,
  "by_type": { "minecraft:crafting_shaped": 500 },
  "recipes": {
    "minecraft:stone_pickaxe": {
      "source": "client-26.1.2.jar",
      "path": "data/minecraft/recipe/stone_pickaxe.json",
      "type": "minecraft:crafting_shaped",
      "json": { "...原始 JSON 原样..." }
    }
  }
}
```

导出的是**数据包里的原始 JSON**（不经过运行时解析），所以
`{"tag": "..."}` 这类间接引用保持原样，需要使用方自己结合 `tags.json` 解析。
同名配方后加载的覆盖先加载的。

---

## 6. `translations.json`

```json
{
  "meta": { ... },
  "langs": { "en_us": { "item.minecraft.stone": "Stone" } },
  "count": { "en_us": 8000 },
  "sources": { "en_us": ["client-26.1.2.jar", "somemod.jar"] },
  "missing_langs": ["zh_cn"]
}
```

语言列表由 `-Dmcreexport.lang=en_us,zh_cn` 指定，默认 `en_us`。
同一 key 多份来源时后加载的赢。缺失的语言给空对象并列进 `missing_langs`，不造假。

---

## 7. `assets.json`

```json
{
  "meta": { ... },
  "jars": ["client-26.1.2.jar", "somemod.jar"],
  "count": 10185,
  "total_bytes": 4631504,
  "index": {
    "blockstates": { "minecraft:stone": { "jar": "client-26.1.2.jar", "size": 123, "sha1": "…" } },
    "models":      { "minecraft:block/stone": { "...": "..." } },
    "textures":    { "minecraft:block/stone": { "...": "..." } },
    "gui":         { "minecraft:container/inventory": { "...": "..." } },
    "items":       { "minecraft:stone": { "...": "..." } }
  },
  "group_counts": { "blockstates": 1170, "models": 3676, "textures": 3267, "gui": 566, "items": 1506 },
  "skipped_prefixes": ["assets/minecraft/lang", "assets/minecraft/shaders", "..."],
  "skipped_count": 277
}
```

| 组 | 收什么 | key 形态 |
|---|---|---|
| `blockstates` | `assets/<ns>/blockstates/**.json` | `minecraft:stone`（**26.1 起 blockstates 是平铺的**，没有 `block/` 子目录） |
| `models` | `assets/<ns>/models/**.json` | `minecraft:block/stone`、`minecraft:item/stick` |
| `textures` | `assets/<ns>/textures/**`（不含 `textures/gui/`） | `minecraft:block/stone` |
| `gui` | `assets/<ns>/textures/gui/**` | `minecraft:container/inventory`（去掉 `textures/gui/` 前缀） |
| `items` | `assets/<ns>/items/**.json`（26.1 的**物品模型定义**） | `minecraft:stone` |

- `items/` 与 `models/item/` 是**并存的两层**，不是新旧替代：`items/*.json` 是「物品用哪个模型」的绑定（1506 个），`models/item/*.json` 是几何模型本体（1285 个）。所以单独成组，`-Dmcreexport.assets.items=false` 可关闭。
- `textures` 组同时收 `.png` 与 `.png.mcmeta`（后者 key 里保留 `.png`，所以 `x.png` 与 `x` 不冲突）。
- `sha1` 是文件原始字节的 sha1（40 位十六进制）；读不到时省略该字段。
- 加 `-Dmcreexport.assets.copy=true` 会把文件本体镜像到 `<outdir>/assets/<ns>/<原路径>`，并在顶层多一个 `copied` 计数。

> 只给索引是刻意的：整合包的模型+贴图动辄几百 MB，写进 git 不现实。
> 需要原始字节时按索引里的 `jar` + `sha1` 去同一批 jar 里取即可。

---

## 8. `gui.json`

**以槽位为主**：默认只输出菜单清单 + 槽位坐标，不写贴图索引（背景贴图去
`assets.json` 的 `gui` 组查，那边本来就有 jar/size/sha1）。

```json
{
  "meta": { ... },
  "menu_count": 25,
  "menus": ["minecraft:anvil", "minecraft:beacon", "..."],
  "texture_count": 523,
  "slots": {
    "minecraft:inventory": {
      "texture": "minecraft:container/inventory",
      "bounds_checked": true,
      "source": "runtime:net.minecraft.world.inventory.InventoryMenu",
      "count": 46,
      "slots": [[154, 28, 0, "result"], [98, 18, 1, "container"], "..."],
      "note": "数组含义 [x, y, 全局槽号, 区域]"
    }
  },
  "slot_menu_count": 17,
  "notes": ["…"]
}
```

- `slots`：槽位坐标**不在数据文件里**，是写死在各个 `*Menu` 构造器里的。
  这里不是猜常量，而是**真的把菜单构造出来**（`new InventoryMenu(...)` /
  `MenuType.create(id, inventory)`），直接读 `Slot.x` / `Slot.y`
- 每个条目都过校验才落盘：36 个玩家槽位齐全、严格 3×9 网格、列距 18、行距 18、
  快捷栏下移 58、槽位互不重叠
- `texture` 与 `bounds_checked`：有客户端界面类时能拿到背景贴图，
  就额外做「槽位不越出贴图边界」的校验并写 `bounds_checked: true`；
  纯服务端环境没有界面类 → 不写 `texture`、`bounds_checked: false`，
  **但槽位照样导出**，其余校验不变
- `texture_count` 只是数量（内部为校验读过 PNG 头），想连贴图索引一起要就加
  `-Dmcreexport.gui.textures=true`
- 需要真实 `Player`/`Level` 的菜单（furnace/smoker/blast_furnace/brewing_stand/
  stonecutter/smithing/loom/enchantment）构造不出来，不会出现在 `slots`，
  名单写在 `notes`
- `minecraft:inventory` 不是 `MENU` 注册表项：原版玩家背包界面不走 `MenuType`

---

## 9. `channels.json`

```json
{
  "meta": { ... },
  "protocol": ["minecraft:brand", "minecraft:custom_payload", "minecraft:custom_query",
               "minecraft:custom_query_answer", "minecraft:ping", "minecraft:pong"],
  "protocol_detail": [
    { "id": "minecraft:brand", "kind": "channel", "phase": "login->config/play",
      "direction": "both", "evidence": "…BrandPayload.TYPE.id()" }
  ],
  "fabric": { "available": false, "reason": "…" },
  "mods": [ { "id": "minecraft", "version": "26.1.2", "name": "Minecraft",
              "source": "client-26.1.2.jar", "builtin": true } ],
  "mods_failed": 0,
  "notes": ["…"]
}
```

- `protocol_detail` 用 `kind: channel|packet` 区分「真正的自定义通道」和「承载它们的包类型」，
  别把 `custom_payload` 当成要去 register 的通道
- `fabric`：反射探测 fabric-api 的 payload 注册表，能枚举就给四张表
  （`play_c2s`/`play_s2c`/`config_c2s`/`config_s2c`），否则 `available: false` + 原因。
  6.x 用静态方法暴露注册表，旧版用公开字段；两种都读。此表只在服务端启动后
  导出（`SERVER_STARTED`），静态导出时字段为空是正常的。
- `mods`：扫所有 jar 顶层的 `fabric.mod.json`。原版游戏 jar 里没有这个文件，
  所以 `minecraft` 那条是 fabric-loader 运行时会合成的内置模组，带 `"builtin": true`
- **服务端实际声明了哪些通道只能在真正的登录握手时观测**，静态导出给不出来

## 系统属性

| 属性 | 作用 |
|---|---|
| `-Dmcreexport.outdir=<目录>` | 九张表的输出目录 |
| `-Dmcreexport.out=<文件>` | 主表**另存**一份到指定路径（兼容旧用法，不影响 outdir） |
| `-Dmcreexport.only=blocks,items` | 只导指定表（`registries` 主表总会导） |
| `-Dmcreexport.jars=<a.jar:b.jar>` | 显式指定要扫描的 jar（默认自动找：`-Dmcreexport.jars` → 游戏类所在 jar → `./mods/*.jar` → `./versions/*/*.jar`） |
| `-Dmcreexport.tags=block,item,fluid` 或 `*` | 导哪些标签类别 |
| `-Dmcreexport.lang=en_us,zh_cn` | 导哪些语言 |
| `-Dmcreexport.assets.copy=true` | 把模型/贴图文件本体也复制到输出目录 |

---

## 本地验证（不需要 Gradle / Loom）

26.1.2 起客户端 jar 是**反混淆**的（Mojang 直名），所以可以直接 javac 编译，
不需要 Loom 的 remap 流程：

```bash
# 1) 编译
javac -nowarn -encoding UTF-8 -d /tmp/out \
  -cp "client-26.1.2.jar:$(ls lib/*.jar | tr '\n' ':')" \
  $(find src/main/java -name '*.java')

# 2) 跑一次导出（不用启动游戏）
#    RunExport 是个 5 行 main：
#    SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); Exporter.export();
java -Xmx3G -cp "client-26.1.2.jar:lib/*:/tmp/out:." \
  -Dmcreexport.outdir=/tmp/export RunExport

# 3) 校验
python3 scripts/verify_export.py --dir /tmp/export
```

这也是加新导出器的推荐开发方式：改一行、编译一次、跑一次，秒级反馈。

---

## 已知限制

1. **纯静态、不启动服务端**：标签与配方来自 jar 里的原始 JSON 自行合并，
   与「服务端重载数据包后解析出的结果」在极端情况下（数据包动态生成、
   运行时条件）可能有差异。
2. **GUI 槽位**依赖反汇编，只覆盖能稳定解析的原版菜单；模组菜单基本拿不到。
3. **通道**无法静态枚举，`channels.json` 只能给模组清单 + 协议固定通道。
4. **assets 只给索引**，默认不内联文件本体（体积原因）。
5. 导出表与整合包**强绑定**：换包/换版本必须重导，否则 id 全错且不会报错。
