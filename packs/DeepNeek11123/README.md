# DeepNeek11123 整合包

MC 26.1.2 / fabric-loader 0.19.5，190 个 mod。

## 为什么只存一部分

原始 `.mrpack` 有 231 MB，超过 GitHub 单文件 100 MB 限制，没法整包提交。
拆成两部分：

| 部分 | 位置 | 处理方式 |
|---|---|---|
| 174 个可下载 mod | `modrinth.index.json` | CI 按 sha512 从 Modrinth CDN 下载 |
| 16 个内嵌 jar | `overrides/mods/` | 随仓库提交，共 82 MB |

内嵌的那 16 个是整包里 `overrides/mods/` 的内容，Modrinth 上没有，
少了它们导出的表就缺方块。其中 5 个会注册方块：

- `cp_lib`（矿石种植工艺）119 个 blockstate
- `ironfurnaces` 14 个
- `metalbarrels` 8 个
- `tacz` 6 个
- `justarod` 2 个

## 怎么导

```
workflow_dispatch
  pack_path = packs/DeepNeek11123
  mc_version = 26.1.2
  mode = server
  out_name = DeepNeek11123
```

`mode=server` 会跳过 6 个 `env.server == unsupported` 的纯客户端 mod
（lambdynamiclights / CustomSkinLoader / entityculling / modmenu /
fusion / tweaksdelight）。它们不注册方块，服务端本来也不加载。

## 注意

`overrides/` 里除了 `mods/` 之外的配置（config、resourcepacks 等）没有提交，
只留了 mod。配置不影响注册表，省 0.5 MB 和上千个文件的 diff 噪音。

如果以后要复现「和玩家客户端完全一致」的环境，需要把 `overrides/config/` 也补上。
