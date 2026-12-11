# MCRegistry

在 CI 里无头启动 Minecraft 26.1.2 的 Fabric 客户端/服务端，把**完整注册表**和
**方块状态表**导出成一份 JSON，供外部机器人（`mcbot`）离线查 id。

导出的文件：`data/registries.json`

## 为什么需要它

Minecraft 的区块包里，方块不是按名字发的，而是按**全局 state id**（一个整数）。
原版的 state id 可以从 Mojang 的 data generator 里拿到（`reports/blocks.json`），
但**装了模组之后 id 全变了**：模组方块会插进 `Block.BLOCK_STATE_REGISTRY`，
把后面所有原版方块的 id 往后推。

也就是说，只要服务器带模组，硬编码的原版 id 表就是错的——会把石头读成别的方块。
唯一可靠的办法是让一个装着相同模组的环境自己把那张表 dump 出来，这个仓库干的就是这件事。

## 关键概念：state id ≠ 方块 id

这是最容易搞错的地方：

- `minecraft:block` 注册表给每个**方块**一个 id（stone=1, granite=2…）
- 但网络协议里传的是**方块状态**的 id（`stone` 只有一个状态，`oak_stairs` 有 `facing`×`half`×`shape`×`waterlogged` 共 40 个状态）

`Block.BLOCK_STATE_REGISTRY` 是一个扁平表，`Blocks.BOOTSTRAP` 会遍历所有方块，
把每个方块的全部状态按注册顺序依次 `add()` 进去。所以：

```
state_id = 前面所有方块的状态数之和 + 本方块内部的状态偏移
```

导出时的 `blockStates` 数组就是这张扁平表的完整快照，`id` 字段直接可用。

## 用法

### 1. 跑 workflow

Actions → `export-registry` → Run workflow

| 输入 | 说明 |
|---|---|
| `pack_path` | 仓库内的 `.mrpack`（≤100MB，受 Git 限制）或整合包目录，留空则只导原版 |
| `mc_version` | 默认 `26.1.2` |
| `mode` | `server`（推荐，专用服务端，bot 连的就是服务端）/ `client`（headless 客户端） |
| `out_name` | 输出文件名（不含 `.json`），默认 `registries`。导多个整合包时用来区分 |
| `min_mod_blocks` | 期望最少模组方块数。>0 时不足就让 CI 红，防止「mod 没加载却报成功」 |

跑完会把结果提交到 `data/<out_name>.json`。

### 大整合包怎么处理

`.mrpack` 超过 100 MB 就不能直接提交（GitHub 单文件限制）。做法是拆开：

```
packs/我的整合包/
├── modrinth.index.json      # 只留索引，CI 按 sha512 下载
├── overrides/mods/*.jar     # Modrinth 上没有的内嵌 jar，随仓库提交
└── README.md
```

`scripts/prepare_pack.py` 两种都认：`.mrpack` 文件、或者上面这种目录。
参考 `packs/DeepNeek1212/`（193 个 mod，原包 170 MB，只提交 21 MB 内嵌 part）。

下载单独用 `scripts/download_mods.py`，它按 sha512 校验，优先 Modrinth CDN，
地址全挂时按 hash 反查 Modrinth API，并支持 `--cache` 按内容复用。

## 用 API 触发

```bash
curl -X POST \
  -H "Authorization: token $GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  https://api.github.com/repos/SumizomeYuika/MCRegistry/actions/workflows/export-registry.yml/dispatches \
  -d '{"ref":"main","inputs":{"pack_path":"packs/DeepNeek1212","mc_version":"26.1.2","mode":"server","out_name":"DeepNeek1212","min_mod_blocks":"100"}}'
```

## 导出格式

```json
{
  "meta": {
    "id": "26.1.2",
    "name": "26.1.2",
    "protocol": 775,
    "dataVersion": 4790
  },
  "registries": {
    "minecraft:block": ["minecraft:air", "minecraft:stone", "..."],
    "minecraft:item": ["..."],
    "create:block": ["..."]
  },
  "blockStates": [
    { "id": 0, "block": "minecraft:air" },
    { "id": 1, "block": "minecraft:stone" },
    { "id": 10771, "block": "minecraft:acacia_button",
      "properties": { "face": "floor", "facing": "north", "powered": "false" } }
  ]
}
```

- `registries` 里的顺序就是该注册表的 raw id 顺序（Holder 的 VarInt id）
- `blockStates` 的 `id` 就是网络上用的 state id，可以直接建数组查表

### 扩展表（每次导出共 9 个文件）

`registries.json` 保持上面的格式**不变**（下游不需要改）。其余八张表按需读：

| 文件 | 内容 |
|---|---|
| `blocks.json` | 方块属性 + 挖掘需求（硬度、要不要正确工具、`tool`/`min_tier`、光照、标签） |
| `tags.json` | 标签表（block/item/fluid，`#` 引用已展开） |
| `items.json` | 物品 + 默认数据组件（1.20.5+ 的 `DataComponentMap`） |
| `recipes.json` | 全部配方（数据包原始 JSON，含 type 统计） |
| `translations.json` | 翻译总表（默认 en_us，可多语言） |
| `assets.json` | blockstates/models/textures/gui/items 索引（jar + size + sha1） |
| `gui.json` | 菜单类型 + 真实槽位坐标（17 个菜单 / 885 格；贴图索引默认不写） |
| `channels.json` | 协议固定通道 + 模组清单 |

完整字段契约见 **[docs/EXPORT_SCHEMA.md](docs/EXPORT_SCHEMA.md)**。

用系统属性控制导什么：

```bash
-Dmcreexport.outdir=/path/to/tables      # 输出目录
-Dmcreexport.only=blocks,items           # 只导这几张
-Dmcreexport.lang=en_us,zh_cn            # 语言
-Dmcreexport.tags=block,item,fluid|*     # 标签类别
-Dmcreexport.assets.copy=true            # 连模型/贴图文件本体一起复制
```

**产物体积**：原版大约 `registries.json` 6.8 MB + 其余合计 5 MB 左右；
整合包的 `assets.json`/`recipes.json` 可能到几十 MB。CI 会把它们提交到
`data/<名字>/`，大包建议改走 release 附件，别让 git 仓库膨胀。

## 本地验证（不需要 Gradle / Loom）

26.1.2 起客户端 jar 是反混淆的，所以可以不装 Gradle 直接编译验证：

```bash
javac -nowarn -encoding UTF-8 -d /tmp/out \
  -cp "client-26.1.2.jar:$(ls lib/*.jar | tr '\n' ':')" \
  $(find src/main/java -name '*.java')

# RunExport: SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); Exporter.export();
java -Xmx3G -cp "client-26.1.2.jar:lib/*:/tmp/out:." \
  -Dmcreexport.outdir=/tmp/export RunExport

python3 scripts/verify_export.py --dir /tmp/export
```

## 实现要点（踩过的坑）

**不用 fabric-api。** 只依赖 Loader 的 `ModInitializer` / `ClientModInitializer`，
不需要 `ClientLifecycleEvents`。少一个依赖就少一个"整合包里 fabric-api 版本对不上"的失败点。

**26.1 起 Fabric 不再走 intermediary。** 官方 `fabric-example-mod` 的 `26.1.2` 分支里
已经**没有** `mappings loom.officialMojangMappings()`，也没有 `modImplementation`，
直接 `implementation "net.fabricmc:fabric-loader:..."`。照抄 1.21 时代的模板会编译不过。

**HeadlessMC 的安装方式不是 npm。** 官方是
`curl -fsSL https://headlesshq.github.io/headlessmc/install.sh | sh`。
参数也别猜：`-j/--jvm` 是 JVM 参数，`--headless` 让 LWJGL 不渲染，
`--offline` 用离线账户，`-eula` 自动同意 EULA。

**26.1 没有 `MinecraftClient.scheduleStop()`。** 那是旧名。现在叫 `Minecraft.stop()`，
而且它只是把 `running=false`，得等主循环自己收尾。真要立刻退出用 `Runtime.halt()`。

**失败必须红。** `verify_export.py` 里门槛是 `registries>=10 且 blockStates>=1000`。
没有产物、产物为空、产物不完整，一律 `exit 1`——把"没跑起来"当成"没问题"是这类
CI 流程最容易犯的错。

**入口点不能直接导，要等注册表稳定。** 这是最隐蔽的坑：所有模组的 `onInitialize`
在同一个线程里按顺序同步执行。如果本模组排在前面，直接导就会漏掉后面模组注册的
方块——不报错，只产出一张少几百个方块、所有 id 都错位的表。
现在 `Exporter.exportWhenStable()` 在后台线程反复数 `BLOCK_STATE_REGISTRY`
的条目数，连续 12 次（×500ms）不再变化才导。

**headless 客户端启动时 Java 版本必须是 25。** 26.1.2 的 `version.json` 里
`java_version=25`，装 21 会在启动阶段直接崩。

## 已知限制

- **单个整合包导一次一份表。** `data/<out_name>.json` 用 `out_name` 区分，
  所以多个整合包可以并存，但 bot 侧要指定读哪一份。
- 客户端模式要下完整资源文件，比服务端慢不少。只要不涉及纯客户端注册表，优先 `server`。
- `packs/*/overrides/` 里只提交了 `mods/`，`config/` 等没提交（不影响注册表，
  但省了上千个文件的 diff 噪音）。
