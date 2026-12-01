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
| `pack_path` | 仓库内的 `.mrpack` 或整合包目录，留空则只导原版 |
| `mc_version` | 默认 `26.1.2` |
| `mode` | `client`（headless 客户端）/ `server`（专用服务端，更快更稳） |

跑完会把结果提交到 `data/registries.json`。

### 2. 用 API 触发

```bash
curl -X POST \
  -H "Authorization: token $GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  https://api.github.com/repos/SumizomeYuika/MCRegistry/actions/workflows/export-registry.yml/dispatches \
  -d '{"ref":"main","inputs":{"pack_path":"packs/my-pack.mrpack","mc_version":"26.1.2","mode":"client"}}'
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

## 已知限制

- **reference 模式的整合包不会自动下载 mod。** 只处理 `overrides/` 里已有 jar 的情况；
  缺哪些会打 `[warn]` 列出来，不会静默少装。
- **单个 mrpack 只能导一份表。** 要导多个整合包就多跑几次，`data/registries.json` 会被覆盖。
  如果以后要并存，得按整合包名分目录。
- 客户端模式要下完整的资源文件，比服务端慢不少。只要不涉及纯客户端注册表（比如
  `minecraft:particle_type` 之外的东西），优先用 `server`。
