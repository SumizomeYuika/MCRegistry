#!/usr/bin/env python3
"""从 .mrpack / 整合包目录准备游戏目录。

单独成文件，避免多行 Python 破坏 workflow 的 YAML 缩进。

用法：
    python3 scripts/prepare_pack.py --pack <路径> --out <游戏目录> [--mode server|client]

--pack 可以是：
    - .mrpack（zip，内含 modrinth.index.json + overrides/）
    - 整合包根目录（直接 cp）
    - 空/不存在：什么都不做（导出原版注册表）

两种 mod 来源都要处理：
  1. overrides/mods/ 里内嵌的 jar —— 随包复制。这类通常是作者本地改的、
     或 Modrinth 上没收录的，缺了就少方块，必须带上。
  2. modrinth.index.json 里带 downloads 的 —— 按 sha512 下载并校验。
     sha512 对不上就报错，绝不"下到什么算什么"。

--mode 决定装哪些 mod：
    server（默认）：跳过 env.server == unsupported 的纯客户端 mod。
        导出注册表用服务端模式，bot 连的也是服务端，
        纯客户端 mod 注册的方块服务端根本不下发，装进去反而污染表。
    client：全装。
"""
import argparse
import hashlib
import json
import os
import shutil
import sys
import urllib.request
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


def sha512_of(path):
    h = hashlib.sha512()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def download_one(url, dest, want_sha512, retries=3):
    """下载单个文件到 dest，返回 (ok, msg)。sha512 不匹配视为失败。"""
    last = ''
    for _attempt in range(retries):
        try:
            tmp = dest + '.part'
            req = urllib.request.Request(url, headers={'User-Agent': 'MCRegistry/1.0'})
            with urllib.request.urlopen(req, timeout=120) as r, open(tmp, 'wb') as f:
                shutil.copyfileobj(r, f)
            got = sha512_of(tmp)
            if want_sha512 and got.lower() != want_sha512.lower():
                os.remove(tmp)
                last = 'sha512 不匹配: 期望 %s 实际 %s' % (want_sha512[:16], got[:16])
                continue
            os.replace(tmp, dest)
            return True, 'ok'
        except Exception as e:
            last = '%s: %s' % (type(e).__name__, e)
    return False, last


def from_pack_root(root, out, mode):
    """处理整合包根目录（已解压的 mrpack 结构）。

    root 下应当有 modrinth.index.json 和/或 overrides/。
    仓库里 packs/<名字>/ 存的就是这个结构：index + overrides/mods/*.jar。
    这样 CI 不用每次都传 231MB 的 .mrpack，只带 82MB 的内嵌 jar。
    """
    copied = 0
    for d in ('overrides', 'server-overrides', 'client-overrides'):
        src = os.path.join(root, d)
        if os.path.isdir(src):
            copied += copy_tree(src, out)
    print('[info] 从 overrides 复制 %d 个文件' % copied)

    idx_path = os.path.join(root, 'modrinth.index.json')
    if not os.path.isfile(idx_path):
        print('[info] 没有 modrinth.index.json，视作纯 overrides 目录')
        return 0

    with open(idx_path, encoding='utf-8') as f:
        idx = json.load(f)

    print('[info] 整合包依赖: %s' % (idx.get('dependencies') or {}))

    files = idx.get('files') or []
    mods_dir = os.path.join(out, 'mods')
    os.makedirs(mods_dir, exist_ok=True)

    already = 0
    ok = 0
    skipped = []
    failed = []

    for x in files:
        rel = x.get('path') or ''
        env = x.get('env') or {}
        # server 模式跳过纯客户端 mod
        if mode == 'server' and env.get('client') == 'required' \
                and env.get('server') == 'unsupported':
            skipped.append(rel)
            # overrides 里如果带了同一个 jar，也要删掉，否则照样被加载
            p = os.path.join(out, rel)
            if os.path.isfile(p):
                os.remove(p)
            continue

        dest = os.path.join(out, rel)
        os.makedirs(os.path.dirname(dest), exist_ok=True)

        if os.path.isfile(dest):
            already += 1
            continue

        urls = x.get('downloads') or []
        if not urls:
            failed.append((rel, '没有 downloads，overrides 里也没有'))
            continue

        want = (x.get('hashes') or {}).get('sha512')
        good, msg = download_one(urls[0], dest, want)
        if good:
            ok += 1
            if (ok % 20) == 0:
                print('[info] 已下载 %d 个...' % ok)
        else:
            failed.append((rel, msg))

    print('[info] index 条目 %d：下载 %d，overrides 已含 %d，跳过(纯客户端) %d，失败 %d'
          % (len(files), ok, already, len(skipped), len(failed)))
    if skipped:
        print('[info] 跳过的纯客户端 mod：')
        for s in skipped:
            print('    ' + s)

    if failed:
        print('::error::%d 个 mod 没弄到，导出的表会缺方块：' % len(failed))
        for rel, msg in failed[:30]:
            print('    %s  <- %s' % (rel, msg))
        if len(failed) > 30:
            print('    ... 还有 %d 个' % (len(failed) - 30))
        return 1

    jars = [f for f in os.listdir(mods_dir) if f.endswith('.jar')]
    print('[info] mods/ 里现有 %d 个 jar' % len(jars))
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pack', default='', help='.mrpack 或整合包目录，可空')
    ap.add_argument('--out', required=True, help='游戏目录')
    ap.add_argument('--mode', default='server', choices=['server', 'client'])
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
        tmp = '/tmp/mrpack_extract'
        shutil.rmtree(tmp, ignore_errors=True)
        os.makedirs(tmp, exist_ok=True)
        with zipfile.ZipFile(pack) as z:
            z.extractall(tmp)
        return from_pack_root(tmp, args.out, args.mode)
    if os.path.isdir(pack):
        return from_pack_root(pack, args.out, args.mode)
    print('::error::整合包路径不存在: %s' % pack)
    return 1


if __name__ == '__main__':
    sys.exit(main())