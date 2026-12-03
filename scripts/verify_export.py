#!/usr/bin/env python3
"""校验导出结果。

两种用法：

    # 1) 老用法：只校验主表（向后兼容，CI 里的旧调用不会坏）
    python3 scripts/verify_export.py <registries.json> [期望最少模组方块数]

    # 2) 新用法：校验整个导出目录（主表 + 8 张扩展表）
    python3 scripts/verify_export.py --dir <导出目录> [--min-mod-blocks N]

为什么门槛要卡：装了 190 个 mod 却导出 0 个模组方块，说明 mod 根本没加载
（loader 版本、依赖缺失、入口点太早跑）。这种情况必须让 CI 红，
而不是"导出成功"——静默产出半张表比直接崩危险得多。

单独成文件的原因：这段逻辑如果直接写进 workflow 的 run 块，
多行 Python 会让 YAML 缩进崩掉（试过，safe_load 直接报错）。
CI 里只调用脚本，workflow 保持纯 shell。
"""
import json
import os
import sys

# 门槛不是随便定的，都是「原版就该有这么多，少一个数量级说明没跑起来」。
MIN_REGISTRIES = 10
MIN_BLOCK_STATES = 1000

# 扩展表的最低规模：原版 26.1.2 的实测值留了余量，只用来抓「整张表是空的」。
TABLE_MINIMUMS = {
    'blocks': 1000,
    'items': 1000,
    'recipes': 1000,
    'assets': 5000,
    'gui': 10,   # 按槽位覆盖的菜单数算：原版最多 17（8 个要真实 Player/Level）
    'tags': 100,
    'translations': 5000,
    'channels': 1,
}

failures = []
warnings = []


def ok(msg):
    print('  ok   %s' % msg)


def fail(msg):
    print('  FAIL %s' % msg)
    failures.append(msg)


def warn(msg):
    print('  warn %s' % msg)
    warnings.append(msg)


def load_json(path):
    try:
        with open(path, encoding='utf-8') as f:
            return json.load(f)
    except FileNotFoundError:
        return None
    except json.JSONDecodeError as e:
        fail('%s 不是合法 JSON: %s' % (path, e))
        return None


def check_meta(name, d):
    """每张表都该带 meta；带了 error 字段说明那张表是失败兜底写出来的。"""
    if not isinstance(d, dict):
        fail('%s: 顶层不是对象' % name)
        return False
    if 'error' in d:
        fail('%s: 导出时出错 -> %s' % (name, d['error']))
        return False
    if 'meta' not in d:
        warn('%s: 缺少 meta（版本信息），下游无法判断对应版本' % name)
    return True


def verify_core(path, min_mod_blocks):
    """主表 registries.json：版本 / 注册表 / 方块状态表。"""
    print('== 主表 %s' % path)
    d = load_json(path)
    if d is None:
        fail('没有找到主表 %s' % path)
        return None

    states = d.get('blockStates') or []
    regs = d.get('registries') or {}
    meta = d.get('meta') or {}
    print('  meta=%s' % meta)
    print('  registries=%d entries=%d blockStates=%d'
          % (len(regs), sum(len(v) for v in regs.values()), len(states)))

    if len(regs) < MIN_REGISTRIES or len(states) < MIN_BLOCK_STATES:
        fail('导出内容明显不完整 (registries=%d<%d 或 blockStates=%d<%d)'
             % (len(regs), MIN_REGISTRIES, len(states), MIN_BLOCK_STATES))
        return d
    ok('注册表数与方块状态数达标')

    blocks = regs.get('minecraft:block') or []
    modblocks = [b for b in blocks if not b.startswith('minecraft:')]
    print('  blocks=%d modblocks=%d' % (len(blocks), len(modblocks)))

    ns_count = {}
    for b in modblocks:
        ns = b.split(':', 1)[0] if ':' in b else '?'
        ns_count[ns] = ns_count.get(ns, 0) + 1
    if ns_count:
        print('  模组命名空间 %d 个：' % len(ns_count))
        for ns, n in sorted(ns_count.items(), key=lambda kv: -kv[1])[:20]:
            print('    %-24s %4d 个方块' % (ns, n))
    else:
        print('  （没有任何模组方块）')

    # stateId 的连续性直接影响 bot 端按 id 查表。
    ids = sorted(s.get('id', -1) for s in states)
    holes = [ids[i] for i in range(1, len(ids)) if ids[i] != ids[i - 1] + 1]
    print('  stateId 范围 %s..%s，洞数=%d'
          % (ids[0] if ids else '-', ids[-1] if ids else '-', len(holes)))
    if holes:
        warn('存在 %d 个 id 空洞，这些 id 在 bot 端会被当成空气' % len(holes))

    if min_mod_blocks > 0 and len(modblocks) < min_mod_blocks:
        fail('期望至少 %d 个模组方块，实际只有 %d 个'
             '——mod 没加载成功（loader 版本 / 依赖 / 入口点执行顺序）'
             % (min_mod_blocks, len(modblocks)))
    return d


def count_table(name, d):
    """各表「一行数据」的口径不同，这里统一成条目数。"""
    if name == 'blocks':
        return len(d.get('blocks') or {})
    if name == 'items':
        return len(d.get('items') or {})
    if name == 'recipes':
        return len(d.get('recipes') or {})
    if name == 'tags':
        block = (d.get('tags') or {}).get('block') or {}
        return len(block)
    if name == 'translations':
        langs = d.get('langs') or {}
        return len((langs.get('en_us') or {})) if langs else 0
    if name == 'assets':
        idx = d.get('index') or {}
        return sum(len(v) for v in idx.values() if isinstance(v, dict))
    if name == 'gui':
        # 这张表的重点是槽位：menus 只是注册表清单，空着也能通过 20 条门槛。
        return len(d.get('slots') or {})
    if name == 'channels':
        return len(d.get('mods') or [])
    return 0


def verify_tables(outdir):
    """八张扩展表：存在、带 meta、没有 error、规模达标。"""
    print('== 扩展表 %s' % outdir)
    for name, minimum in TABLE_MINIMUMS.items():
        path = os.path.join(outdir, name + '.json')
        if not os.path.exists(path):
            fail('%s.json 不存在（导出器没跑或 mcreexport.only 过滤掉了）' % name)
            continue
        d = load_json(path)
        if d is None:
            continue
        if not check_meta(name, d):
            continue
        # 导出器声明"这张表在当前模式下拿不到"（服务端 jar 没有 assets/ 之类），
        # 这不是失败，但必须让人看见——静默跳过就会变成"以为导了其实没有"。
        if d.get('unavailable'):
            warn('%s: 不可用 -> %s' % (name, d['unavailable']))
            continue

        n = count_table(name, d)
        size_kb = os.path.getsize(path) // 1024
        if n < minimum:
            fail('%s: %d 条 < 门槛 %d 条（%d KB）' % (name, n, minimum, size_kb))
        else:
            ok('%-13s %5d 条  %6d KB' % (name, n, size_kb))

        # 额外的结构性检查，专抓「看着有数据其实是空的」。
        if name == 'gui':
            slots = d.get('slots') or {}
            if not slots:
                fail('gui: slots 为空（一个菜单的槽位都没导出来）')
            else:
                bad = [k for k, v in slots.items() if not (v.get('slots') or [])]
                if bad:
                    fail('gui: 这些菜单的槽位是空的 -> %s' % ', '.join(sorted(bad)[:5]))
                # 贴图索引默认不输出；有就核对数量，没有不算失败。
                if d.get('textures') is not None and d.get('texture_count', 0) <= 0:
                    fail('gui: 输出了 textures 但 texture_count 为 0')
        if name == 'channels' and not (d.get('protocol') or d.get('mods')):
            fail('channels: protocol 与 mods 都为空')
        if name == 'assets':
            for group in ('blockstates', 'models', 'textures'):
                if not ((d.get('index') or {}).get(group) or {}):
                    fail('assets: %s 组为空' % group)


def parse_args(argv):
    """手工解析：保持对老用法（两个位置参数）的完全兼容。"""
    if '--dir' in argv:
        outdir = argv[argv.index('--dir') + 1]
        min_mod = 0
        if '--min-mod-blocks' in argv:
            min_mod = int(argv[argv.index('--min-mod-blocks') + 1])
        core = os.path.join(outdir, 'registries.json')
        if '--core' in argv:
            core = argv[argv.index('--core') + 1]
        return core, outdir, min_mod

    core = argv[1] if len(argv) > 1 else 'game/registry-export/registries.json'
    min_mod = int(argv[2]) if len(argv) > 2 else 0
    return core, None, min_mod


def main():
    core, outdir, min_mod = parse_args(sys.argv)
    verify_core(core, min_mod)
    if outdir:
        verify_tables(outdir)

    print()
    if warnings:
        print('%d 个警告' % len(warnings))
    if failures:
        for f in failures:
            print('::error::%s' % f)
        print('FAILED (%d 项)' % len(failures))
        return 1
    print('OK')
    return 0


if __name__ == '__main__':
    sys.exit(main())
