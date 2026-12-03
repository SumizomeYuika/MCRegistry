#!/usr/bin/env python3
"""下载指定版本的原版客户端 jar。

为什么需要它：导出器在**专用服务端**里跑时，服务端 jar 只有
`data/`（数据包）没有 `assets/`（模型/贴图/GUI），所以 assets.json
和 gui.json 会是空的。补一份客户端 jar 交给导出器扫，就能在
server 模式下也导全。

用法：
    python3 scripts/download_client_jar.py [版本] [输出路径]
"""
import hashlib
import json
import os
import sys
import urllib.request

VERSION = sys.argv[1] if len(sys.argv) > 1 else '26.1.2'
DEST = sys.argv[2] if len(sys.argv) > 2 else 'client.jar'
MANIFEST = 'https://piston-meta.mojang.com/mc/game/version_manifest_v2.json'


def main():
    print('查版本清单…')
    manifest = json.load(urllib.request.urlopen(MANIFEST, timeout=120))
    entry = next((v for v in manifest['versions'] if v['id'] == VERSION), None)
    if entry is None:
        print('::error::版本 %s 不在 version_manifest 里' % VERSION)
        return 1

    meta = json.load(urllib.request.urlopen(entry['url'], timeout=120))
    client = meta['downloads']['client']
    url, want_sha1, want_size = client['url'], client['sha1'], client['size']
    print('下载 %s -> %s（%d MB）' % (url, DEST, want_size // 1024 // 1024))
    urllib.request.urlretrieve(url, DEST)

    got = os.path.getsize(DEST)
    with open(DEST, 'rb') as f:
        got_sha1 = hashlib.sha1(f.read()).hexdigest()
    if got != want_size or got_sha1 != want_sha1:
        print('::error::校验失败：大小 %d/%d，sha1 %s/%s'
              % (got, want_size, got_sha1, want_sha1))
        return 1
    print('ok %s %d B sha1=%s' % (DEST, got, got_sha1))
    return 0


if __name__ == '__main__':
    sys.exit(main())
