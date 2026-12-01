#!/usr/bin/env python3
"""校验导出结果，并打印统计。

单独成文件的原因：这段逻辑如果直接写进 workflow 的 run 块，
多行 Python 会让 YAML 缩进崩掉（试过，safe_load 直接报错）。
CI 里只调用脚本，workflow 保持纯 shell。

用法：
    python3 scripts/verify_export.py <registries.json> [期望最少模组方块数]

第二个参数用于整合包场景：装了 190 个 mod 却导出 0 个模组方块，
说明 mod 根本没加载（loader 版本、依赖缺失、或者入口点太早跑），
这种情况必须让 CI 红，而不是"导出成功"。
"""
import json
import os
import sys

REG = sys.argv[1] if len(sys.argv) > 1 else 'game/registry-export/registries.json'
MIN_MOD_BLOCKS = int(sys.argv[2]) if len(sys.argv) > 2 else 0

# 门槛不是随便定的：
#  - 注册表数量 < 10 说明 BuiltInRegistries 根本没填满（bootstrap 没跑）
#  - 方块状态 < 1000 说明 BLOCK_STATE_REGISTRY 没走完（原版就有 2 万多条）
MIN_REGISTRIES = 10
MIN_BLOCK_STATES = 1000

try:
    with open(REG, encoding='utf-8') as f:
        d = json.load(f)
except FileNotFoundError:
    print('::error::没有找到导出文件 %s' % REG)
    sys.exit(1)
except json.JSONDecodeError as e:
    print('::error::%s 不是合法 JSON: %s' % (REG, e))
    sys.exit(1)

states = d.get('blockStates') or []
regs = d.get('registries') or {}
meta = d.get('meta') or {}

print('meta=%s' % meta)
print('registries=%d entries=%d blockStates=%d'
      % (len(regs), sum(len(v) for v in regs.values()), len(states)))

if len(regs) < MIN_REGISTRIES or len(states) < MIN_BLOCK_STATES:
    print('::error::导出内容明显不完整 (registries=%d<%d 或 blockStates=%d<%d)'
          % (len(regs), MIN_REGISTRIES, len(states), MIN_BLOCK_STATES))
    sys.exit(1)

blocks = regs.get('minecraft:block') or []
modblocks = [b for b in blocks if not b.startswith('minecraft:')]
print('blocks=%d modblocks=%d' % (len(blocks), len(modblocks)))

# 按命名空间统计，方便一眼看出哪个 mod 没加载
ns_count = {}
for b in modblocks:
    ns = b.split(':', 1)[0] if ':' in b else '?'
    ns_count[ns] = ns_count.get(ns, 0) + 1
if ns_count:
    print('模组命名空间 %d 个：' % len(ns_count))
    for ns, n in sorted(ns_count.items(), key=lambda kv: -kv[1]):
        print('  %-24s %4d 个方块' % (ns, n))
else:
    print('（没有任何模组方块）')

# stateId 的连续性直接影响 bot 端按 id 查表，这里报一下有没有洞。
ids = sorted(s.get('id', -1) for s in states)
holes = [ids[i] for i in range(1, len(ids)) if ids[i] != ids[i - 1] + 1]
print('stateId 范围 %s..%s，洞数=%d' % (ids[0] if ids else '-', ids[-1] if ids else '-', len(holes)))
if holes[:5]:
    print('  前几个洞位置: %s' % holes[:5])

# 有洞不一定错（IdMapper 允许 addMapping 到指定 id），但会让某些 id 段空缺，
# bot 那边 byId 返回 null 就是空气，属于可接受但要知情。
if holes:
    print('::warning::存在 %d 个 id 空洞，这些 id 在 bot 端会被当成空气' % len(holes))

if MIN_MOD_BLOCKS > 0 and len(modblocks) < MIN_MOD_BLOCKS:
    print('::error::期望至少 %d 个模组方块，实际只有 %d 个'
          '——mod 没加载成功（loader 版本 / 依赖 / 入口点执行顺序）'
          % (MIN_MOD_BLOCKS, len(modblocks)))
    sys.exit(1)

print('OK')
