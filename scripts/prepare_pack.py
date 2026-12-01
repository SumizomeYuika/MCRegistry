#!/usr/bin/env python3
"""从 .mrpack / 整合包目录准备游戏目录。

同样单独成文件，避免多行 Python 破坏 workflow 的 YAML 缩进。

用法：
    python3 scripts/prepare_pack.py --pack <路径> --out <游戏目录>

--pack 可以是：
    - .mrpack（zip，内含 modrinth.index.json + overrides/）
    - 整合包根目录（直接 cp）
    - 空/不存在：什么都不做（导出原版注册表）

只处理「download 模式」的整合包：mod 的 jar 已经在 overrides/ 或
client-overrides/ 里。reference 模式（只有下载链接）不自动下，
但会把缺多少报出来，避免"以为装了其实没有"。
"""
import argparse
import json
import os
import shutil
import sys
import zipfile


def copy_tree(src, dst):
    if not os.path.isdir(src):
        return 0
    n = 0
    for root, _dirs, files in os.walk(src):
        rel = os.path.relpath(root, src)
        target = dst if rel == '.' else os.path.join(dst, rel)
        os.makedirs(target, exist_ok=True)
        for f in files:
            shutil.copy2(os.path.join(root, f), os.path.join(target, f))
            n += 1
    return n


def from_mrpack(pack_path, out):
    tmp = '/tmp/mrpack_extract'
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(tmp, exist_ok=True)
    with zipfile.ZipFile(pack_path) as z:
        z.extractall(tmp)

    copied = 0
    for d in ('overrides', 'client-overrides', 'server-overrides'):
        copied += copy_tree(os.path.join(tmp, d), out)
    print('[info] 从 overrides 复制 %d 个文件' % copied)

    idx_path = os.path.join(tmp, 'modrinth.index.json')
    if os.path.isfile(idx_path):
        with open(idx_path, encoding='utf-8') as f:
            idx = json.load(f)
        files = idx.get('files') or []
        mod_entries = [x for x in files if (x.get('path') or '').startswith('mods/')]
        present = 0
        missing = []
        for x in mod_entries:
            rel = x.get('path') or ''
            if os.path.isfile(os.path.join(out, rel)):
                present += 1
            else:
                missing.append(rel)
        print('[info] modrinth.index.json: mods/ 条目 %d，overrides 里已有 %d，缺 %d'
              % (len(mod_entries), present, len(missing)))
        if missing:
            print('[warn] 以下 mod 属于 reference 模式，需要联网下载，本流程不会自动拉取：')
            for m in missing[:20]:
                print('    ' + m)
            if len(missing) > 20:
                print('    ... 还有 %d 个' % (len(missing) - 20))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pack', default='', help='.mrpack 或整合包目录，可空')
    ap.add_argument('--out', required=True, help='游戏目录')
    args = ap.parse_args()

    os.makedirs(os.path.join(args.out, 'mods'), exist_ok=True)

    pack = args.pack.strip()
    if not pack:
        print('[info] 未指定整合包，只导出原版')
        return 0

    if os.path.isfile(pack):
        if not zipfile.is_zipfile(pack):
            print('::error::%s 不是 zip/.mrpack' % pack)
            return 1
        from_mrpack(pack, args.out)
    elif os.path.isdir(pack):
        n = copy_tree(pack, args.out)
        print('[info] 从目录 %s 复制 %d 个文件' % (pack, n))
    else:
        print('::error::整合包路径不存在: %s' % pack)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())