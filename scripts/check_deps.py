#!/usr/bin/env python3
"""启动前检查 mods 目录里的依赖完整性。

为什么要这东西：Fabric 的依赖解析失败会直接让服务端退出，报错埋在几千行
日志中间，而且只说"缺 X"，不说"是哪个 jar 缺的、这个 jar 从哪来的"。
在 CI 里反复猜很费时间，不如提前扫一遍 jar 里的 fabric.mod.json。

用法：
    python3 scripts/check_deps.py <mods 目录> [--mode server|client]

只报**硬依赖**（depends）缺失，以及 depends 里的 minecraft / fabricloader
版本不满足。软依赖（recommends / suggests）不报——那不影响启动。
"""
import argparse
import json
import os
import sys
import zipfile


def parse_version(v):
    """把 0.20.1 / 26.1.2 / 1.2.9 拆成可比较的整数元组，遇到非数字就当 0。"""
    out = []
    for part in str(v).replace('-', '.').replace('+', '.').split('.'):
        num = ''
        for ch in part:
            if ch.isdigit():
                num += ch
            else:
                break
        out.append(int(num) if num else 0)
    return tuple(out)


def cmp_ver(a, b):
    ta, tb = parse_version(a), parse_version(b)
    n = max(len(ta), len(tb))
    ta = ta + (0,) * (n - len(ta))
    tb = tb + (0,) * (n - len(tb))
    return (ta > tb) - (ta < tb)


def satisfies(have, spec):
    """判断 have 是否满足 spec。spec 形如 '>=1.2.9'、'~26.1.2'、'*'、'1.2.x'。

    三种特殊形态，Fabric 的语义各不相同，搞错就是一堆假阳性：
      - list：条件是「与」不是「或」。["≥26.1", "<26.3"] 是范围，必须全满足。
      - 空格分隔：同样是「与」。">=6.0.9-4 <6.1.0" 是范围。
      - '*' / 空：任意版本。
    """
    if isinstance(spec, (list, tuple)):
        # 注意是 all 不是 any：这是范围约束，不是备选列表
        return all(satisfies(have, s) for s in spec)
    spec = str(spec if spec is not None else '*').strip()
    if spec in ('*', ''):
        return True
    # 范围写法 ">=x <y"，Fabric 里等价于两个条件都要满足
    parts = spec.split()
    if len(parts) > 1:
        return all(satisfies(have, p) for p in parts)
    # Fabric 允许在版本末尾加 '-'，表示「这个版本的任意 build」，
    # 例如 '~26.1-' 就是 26.1 系列。去掉尾部 '-' 再比。
    spec = spec.rstrip('-').strip()
    if not spec:
        return True
    for op in ('>=', '<=', '>', '<', '='):
        if spec.startswith(op):
            want = spec[len(op):].strip()
            if want.endswith('.x') or want.endswith('.*'):
                want = want[:-2]
                prefix = parse_version(want)
                got = parse_version(have)
                return got[:len(prefix)] == prefix
            c = cmp_ver(have, want)
            return {'>=': c >= 0, '<=': c <= 0, '>': c > 0,
                    '<': c < 0, '=': c == 0}[op]
    if spec.startswith('~') or spec.startswith('^'):
        want = spec[1:].strip()
        if want.endswith('.x') or want.endswith('.*'):
            want = want[:-2]
        prefix = parse_version(want)
        got = parse_version(have)
        return got[:len(prefix)] == prefix
    # 精确或通配
    if spec.endswith('.x') or spec.endswith('.*'):
        prefix = parse_version(spec[:-2])
        got = parse_version(have)
        return got[:len(prefix)] == prefix
    return cmp_ver(have, spec) == 0


def read_mod_meta(jar_path):
    """读 jar 里的 fabric.mod.json。

    用 strict=False 是必须的：有些模组的 json 里带了裸控制字符（换行没转义），
    标准 json 解析会直接报 "Invalid control character"。这些 jar 在 Fabric
    眼里是能加载的，我们没理由比它更严。
    BOM 也要容错（just_sink 那个就是 utf-8-sig），否则会漏掉它的 depends，
    少报依赖比多报危险得多。
    """
    try:
        with zipfile.ZipFile(jar_path) as z:
            for cand in ('fabric.mod.json', 'META-INF/fabric.mod.json'):
                try:
                    raw = z.read(cand)
                except KeyError:
                    continue
                text = raw.decode('utf-8-sig', 'replace')
                return json.loads(text, strict=False)
    except Exception as e:
        return {'__error__': '%s: %s' % (type(e).__name__, e)}
    return None


def read_nested_mod_ids(jar_path):
    """读 jar 内 META-INF/jars/ 下嵌套 jar 的 mod id。

    fabric-api 是个空壳，真正的子模块（fabric-resource-loader-v0、
    fabric-networking-api-v1 等几十个 mod id）全在 jar 里包着。
    不扫这一层，所有依赖 fabric-api 子模块的模组都会被误报成「缺依赖」。
    """
    ids = []
    try:
        with zipfile.ZipFile(jar_path) as z:
            for name in z.namelist():
                if not (name.startswith('META-INF/jars/') and name.endswith('.jar')):
                    continue
                try:
                    import io
                    with zipfile.ZipFile(io.BytesIO(z.read(name))) as inner:
                        for cand in ('fabric.mod.json', 'META-INF/fabric.mod.json'):
                            try:
                                raw = inner.read(cand)
                            except KeyError:
                                continue
                            text = raw.decode('utf-8-sig', 'replace')
                            meta = json.loads(text, strict=False)
                            mid = meta.get('id')
                            if mid:
                                ids.append(mid)
                            ids.extend(p for p in (meta.get('provides') or [])
                                       if isinstance(p, str))
                            break
                except Exception:
                    continue
    except Exception:
        pass
    return ids


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('mods')
    ap.add_argument('--mode', default='server', choices=['server', 'client'])
    ap.add_argument('--mc', default='26.1.2')
    ap.add_argument('--loader', default='0.20.1')
    args = ap.parse_args()

    if not os.path.isdir(args.mods):
        print('::error::mods 目录不存在: %s' % args.mods)
        return 1

    jars = sorted(f for f in os.listdir(args.mods) if f.endswith('.jar'))
    print('[deps] 扫描 %d 个 jar (mode=%s)' % (len(jars), args.mode))

    mods = {}      # id -> {'version':..., 'jar':..., 'meta':...}
    no_meta = []
    for fn in jars:
        p = os.path.join(args.mods, fn)
        meta = read_mod_meta(p)
        if meta is None:
            no_meta.append(fn)
            continue
        if '__error__' in meta:
            print('[warn] %s 的 fabric.mod.json 读不了: %s' % (fn, meta['__error__']))
            continue
        mid = meta.get('id')
        if not mid:
            no_meta.append(fn)
            continue
        mods[mid] = {
            'version': meta.get('version') or '0.0.0',
            'jar': fn,
            'meta': meta,
            # jar 里嵌套的 mod（fabric-api 的子模块都在这）
            'nested': read_nested_mod_ids(p),
        }

    print('[deps] 解析出 %d 个 mod，%d 个没有 fabric.mod.json（多半是资源包/数据包）'
          % (len(mods), len(no_meta)))

    provided = set(mods)
    provided.add('minecraft')
    provided.add('fabricloader')
    provided.add('java')
    # fabric-api 的子模块在 26.1 里是独立 mod id，fabric-api 本体提供它们
    if 'fabric-api' in mods:
        try:
            dep = (mods['fabric-api']['meta'].get('provides') or [])
            provided.update(dep)
        except Exception:
            pass
    # 各 mod 自己 provide 的虚拟 id
    for mid, info in mods.items():
        for pv in (info['meta'].get('provides') or []):
            if isinstance(pv, str):
                provided.add(pv)
        # 嵌套 jar 里的子模块（fabric-api 的 fabric-*-api 全靠这层提供）
        provided.update(info.get('nested') or [])

    def env_ok(info):
        env = info['meta'].get('environment') or '*'
        if args.mode == 'server' and env == 'client':
            return False
        if args.mode == 'client' and env == 'server':
            return False
        return True

    # 只在当前环境生效的 mod 才算候选
    active = {mid: info for mid, info in mods.items() if env_ok(info)}
    print('[deps] 当前环境生效 %d 个' % len(active))

    missing = []
    badver = []
    for mid, info in sorted(active.items()):
        depends = info['meta'].get('depends') or {}
        for dep_id, spec in depends.items():
            if dep_id not in provided:
                missing.append((mid, info['jar'], dep_id, spec))
                continue
            if dep_id == 'minecraft':
                if not satisfies(args.mc, spec):
                    badver.append((mid, info['jar'], dep_id, spec, args.mc))
            elif dep_id == 'fabricloader':
                if not satisfies(args.loader, spec):
                    badver.append((mid, info['jar'], dep_id, spec, args.loader))
            elif dep_id in mods:
                have = mods[dep_id]['version']
                if not satisfies(have, spec):
                    badver.append((mid, info['jar'], dep_id, spec, have))

    if missing:
        print('::error::%d 处硬依赖缺失：' % len(missing))
        for mid, jar, dep, spec in missing[:40]:
            print('    %s (%s) 需要 %s %s' % (mid, jar, dep, spec))
        if len(missing) > 40:
            print('    ... 还有 %d 处' % (len(missing) - 40))
    else:
        print('[deps] 没有缺失的硬依赖')

    if badver:
        print('::error::%d 处版本不满足：' % len(badver))
        for mid, jar, dep, spec, have in badver[:40]:
            print('    %s (%s) 需要 %s %s，实际 %s' % (mid, jar, dep, spec, have))
        if len(badver) > 40:
            print('    ... 还有 %d 处' % (len(badver) - 40))
    else:
        print('[deps] 版本约束都满足')

    if missing or badver:
        return 1
    print('[deps] OK')
    return 0


if __name__ == '__main__':
    sys.exit(main())