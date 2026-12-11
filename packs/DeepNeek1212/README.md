# DeepNeek1212 整合包

MC 26.1.2 / fabric-loader 0.19.5，186 个 mod（index 186 + 内嵌 7，已去重）。

## 为什么只存一部分

原始 `.mrpack` 有 170 MB，解压后约 202 MB；其中 `overrides/tacz/` 就占 180 MB
（枪械包数据），不能整个提交。这里和 `DeepNeek11123` 一样只提交导出注册表
真正需要的东西：

| 部分 | 位置 | 处理方式 |
|---|---|---|
| 186 个可下载 mod | `modrinth.index.json` | CI 按 sha512 下载，Modrinth CDN 优先，失败按 sha512 反查 Modrinth API |
| 7 个内嵌 jar | `overrides/mods/` | 随仓库提交，共 21 MB |
| 配置/枪械包/资源包 | 不提交 | 不影响注册表，省 180 MB |

内嵌的 7 个里，会注册方块的有：

- `cp_lib`（矿石种植工艺）120 个 blockstate
- `JustARod` 61 个
- `toneko` 12 个

其余 4 个（NekoNeko / infinity-cave / better-multidimensional-trip /
rotten-leather）是内容/兼容 mod，不注册方块，但服务端依赖它，不能省。

TACZ 在新包里改为从 CurseForge CDN 下载（`mods/TACZ-Refabricated-...jar`，
58 MB），不再放 `overrides/mods/`。

## 怎么下载

```bash
python3 scripts/download_mods.py \
  --pack packs/DeepNeek1212 \
  --out /tmp/DeepNeek1212-mods \
  --jobs 6 --cache ~/.cache/mcregistry/mods

# 只校验已有文件
python3 scripts/download_mods.py --pack packs/DeepNeek1212 \
  --out /tmp/DeepNeek1212-mods --check
```

`prepare_pack.py` 已直接调用这个下载器，CI 不用额外步骤。

## 怎么导

```
workflow_dispatch
  pack_path = packs/DeepNeek1212
  mc_version = 26.1.2
  mode = server
  out_name = DeepNeek1212
  min_mod_blocks = 100
```

`mode=server` 时，Fabric 会按各 mod 的 `environment` 字段自己禁用纯客户端
模块；**不要手工删 jar**（旧 README 里「跳过 server=unsupported」的说法已过时，
实测删 fusion 这类被硬依赖的渲染库会直接崩服务端）。

## 和 11123 的差异

- 11123：190 个 mod，原包 231 MB，16 个内嵌 jar（82 MB），TACZ 内嵌；
- 1212：186 个 mod，原包 170 MB，7 个内嵌 jar（21 MB），TACZ 走 CurseForge；
- 导出的表预计更大（cp_lib 从 119 → 120 个 blockstate，JustARod 从 2 → 61）。
  `min_mod_blocks` 用 100 起步，具体以 CI 的 `verify_export` 结果为准。
