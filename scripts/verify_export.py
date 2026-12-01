#!/usr/bin/env python3
"""校验导出结果，并打印统计。

单独成文件的原因：这段逻辑如果直接写进 workflow 的 run 块，
多行 Python 会让 YAML 缩进崩掉（试过，safe_load 直接报错）。
CI 里只调用脚本，workflow 保持纯 shell。
"""
import json
import sys

REG = sys.argv[1] if len(sys.argv) > 1 else 'game/registry-export/registries.json'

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
for b in modblocks[:20]:
    print('  mod block: %s' % b)

# stateId 的连续性直接影响 bc 端按 id 查表，这里报一下有没有洞。
ids = sorted(s.get('id', -1) for s in states)
holes = [ids[i] for i in range(1, len(ids)) if ids[i] != ids[i - 1] + 1]
print('stateId 范围 %s..%s，洞数=%d' % (ids[0] if ids else '-', ids[-1] if ids else '-', len(holes)))
if holes[:5]:
    print('  前几个洞位置: %s' % holes[:5])
