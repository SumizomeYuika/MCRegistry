#!/usr/bin/env python3
"""按 modrinth.index.json 下载整合包需要的 mod，并校验 sha512。

为什么单独成脚本：
- `.mrpack` 里只记了 `downloads`，不保证第一个地址一直可用；
  Modrinth 的包经常同时给 ForgeCDN / edge / cdn.modrinth.com 三条，
  其中 ForgeCDN 会限速、换域名，旧 CI 只试第一个地址就整包失败。
- 有些整合包只留了 sha512，没有 download 地址（或地址全挂）。
  这时按 sha512 反查 Modrinth API，能拿到官方 CDN 地址。
- 186 个 mod、390 MB，串行下载太慢，这里默认 4 并发，并且支持本地缓存。

用法：
    python3 scripts/download_mods.py --pack <x.mrpack|包目录> --out <mods 目录>
    python3 scripts/download_mods.py --pack packs/DeepNeek1212 --out /tmp/mods --jobs 6
    python3 scripts/download_mods.py --pack packs/DeepNeek1212 --out /tmp/mods --check

`--check` 只校验不下载：目录里已有的文件 sha512 必须匹配，缺一个就非 0。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

API = 'https://api.modrinth.com/v2'
USER_AGENT = 'MCRegistry/1.0 (+https://github.com/SumizomeYuika/MCRegistry)'
CHUNK = 1 << 20


class DownloadError(Exception):
    """下载失败（网络、校验、路径不合法都归这里）。"""


def sha512_of(path: str) -> str:
    h = hashlib.sha512()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(CHUNK), b''):
            h.update(chunk)
    return h.hexdigest()


def safe_rel(rel: str) -> str:
    """把 index 里的相对路径收紧到「不许绝对路径、不许 ..」。"""
    rel = (rel or '').replace('\\', '/')
    parts = [p for p in rel.split('/') if p not in ('', '.')]
    if not parts or rel.startswith('/') or any(p == '..' for p in parts):
        raise DownloadError('不安全的路径: %r' % rel)
    return '/'.join(parts)


def _request(url: str, timeout: float):
    req = urllib.request.Request(url, headers={'User-Agent': USER_AGENT})
    return urllib.request.urlopen(req, timeout=timeout)


def modrinth_version_by_hash(want_sha512: str, timeout: float = 30.0) -> Optional[dict]:
    """按 sha512 反查 Modrinth 版本；查不到返回 None（不抛异常）。"""
    if not want_sha512:
        return None
    url = '%s/version_file/%s?algorithm=sha512' % (API, want_sha512)
    try:
        with _request(url, timeout) as r:
            return json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise
    except (urllib.error.URLError, TimeoutError, ValueError):
        return None


def modrinth_urls_by_hash(want_sha512: str, timeout: float = 30.0) -> List[str]:
    """按 sha512 查 Modrinth 官方 CDN 地址；主文件排前面。"""
    data = modrinth_version_by_hash(want_sha512, timeout)
    if not data:
        return []
    files = data.get('files') or []
    files = sorted(files, key=lambda f: not bool(f.get('primary')))
    return [f['url'] for f in files if f.get('url')]


def candidate_urls(entry: dict) -> List[str]:
    """index 里的下载地址，去重；Modrinth 官方 CDN 优先，其余按原顺序。"""
    urls: List[str] = []
    for u in entry.get('downloads') or []:
        if isinstance(u, str) and u.startswith(('http://', 'https://')) and u not in urls:
            urls.append(u)
    return sorted(urls, key=lambda u: 0 if 'cdn.modrinth.com' in u else 1)


def _download_to(url: str, dest: str, timeout: float) -> None:
    tmp = dest + '.part'
    try:
        with _request(url, timeout) as r, open(tmp, 'wb') as f:
            shutil.copyfileobj(r, f, CHUNK)
        os.replace(tmp, dest)
    finally:
        try:
            os.remove(tmp)
        except OSError:
            pass


def fetch_entry(entry: dict, dest: str, *, retries: int = 2,
                timeout: float = 120.0, api_fallback: bool = True,
                cache_dir: Optional[str] = None,
                log=print) -> Tuple[str, str]:
    """把一个 index 条目落到 dest。

    返回 (状态, 说明)：状态是 'cached'（已存在且校验通过）、
    'downloaded'、'failed'。任何一个地址 sha512 不匹配都继续试下一个，
    绝不把坏文件留下。
    """
    os.makedirs(os.path.dirname(dest) or '.', exist_ok=True)
    want = ((entry.get('hashes') or {}).get('sha512') or '').lower()
    rel = entry.get('path') or os.path.basename(dest)

    if os.path.isfile(dest):
        if not want or sha512_of(dest).lower() == want:
            return 'cached', '已存在'
        log('[warn] %s 校验不对，重下' % rel)
        os.remove(dest)

    # 本地缓存：按内容寻址，文件名就是 sha512，跨任务复用
    if cache_dir and want:
        cached = os.path.join(cache_dir, want)
        if os.path.isfile(cached) and sha512_of(cached).lower() == want:
            shutil.copy2(cached, dest)
            return 'downloaded', '来自缓存'

    urls = candidate_urls(entry)
    errors: List[str] = []
    for url in urls:
        for attempt in range(retries + 1):
            try:
                _download_to(url, dest, timeout)
                got = sha512_of(dest).lower()
                if want and got != want:
                    errors.append('%s: sha512 不匹配（%s）' % (url, got[:16]))
                    os.remove(dest)
                    break
                if cache_dir and want:
                    os.makedirs(cache_dir, exist_ok=True)
                    shutil.copy2(dest, os.path.join(cache_dir, want))
                return 'downloaded', url
            except Exception as e:      # noqa: BLE001 - 网络异常种类太多
                errors.append('%s: %s: %s' % (url, type(e).__name__, e))
                if attempt < retries:
                    continue

    if api_fallback and want:
        try:
            for url in modrinth_urls_by_hash(want, timeout=timeout):
                try:
                    _download_to(url, dest, timeout)
                    got = sha512_of(dest).lower()
                    if got != want:
                        errors.append('Modrinth API %s: sha512 不匹配' % url)
                        os.remove(dest)
                        continue
                    if cache_dir:
                        os.makedirs(cache_dir, exist_ok=True)
                        shutil.copy2(dest, os.path.join(cache_dir, want))
                    return 'downloaded', 'Modrinth API: ' + url
                except Exception as e:  # noqa: BLE001
                    errors.append('Modrinth API %s: %s: %s' % (url, type(e).__name__, e))
        except Exception as e:          # noqa: BLE001
            errors.append('Modrinth API 查询失败: %s: %s' % (type(e).__name__, e))

    return 'failed', '; '.join(errors[-6:]) or '没有可用的下载地址'


def load_index(pack: str) -> dict:
    """从 .mrpack 或已解压的包目录读 modrinth.index.json。"""
    if os.path.isdir(pack):
        path = os.path.join(pack, 'modrinth.index.json')
        with open(path, encoding='utf-8') as f:
            return json.load(f)
    if zipfile.is_zipfile(pack):
        with zipfile.ZipFile(pack) as z:
            try:
                raw = z.read('modrinth.index.json')
            except KeyError:
                raise DownloadError('%s 里没有 modrinth.index.json' % pack)
        return json.loads(raw.decode('utf-8'))
    raise DownloadError('不是 .mrpack 也不是目录: %s' % pack)


def mod_dest(out_dir: str, rel: str) -> str:
    """mods/a/b.jar -> out_dir/a/b.jar，保留 mods/ 后面的子路径。"""
    tail = rel.split('/', 1)[1] if '/' in rel else rel
    return os.path.join(out_dir, tail.replace('/', os.sep))


def mod_entries(index: dict) -> List[dict]:
    """只取 mods/ 下的条目；其它路径（资源包/配置）由 prepare_pack 处理。"""
    out = []
    for x in index.get('files') or []:
        rel = safe_rel(x.get('path') or '')
        if rel.startswith('mods/'):
            out.append(dict(x, path=rel))
    return out


def download_pack(pack: str, out_dir: str, *, jobs: int = 4, retries: int = 2,
                  timeout: float = 120.0, api_fallback: bool = True,
                  cache_dir: Optional[str] = None, check_only: bool = False,
                  log=print) -> Tuple[int, List[Tuple[str, str]]]:
    """下载整合包里的 mod 到 out_dir。返回 (总数, 失败列表)。"""
    index = load_index(pack)
    entries = mod_entries(index)
    if not entries:
        log('[warn] index 里没有 mods/ 条目')
        return 0, []

    os.makedirs(out_dir, exist_ok=True)
    failures: List[Tuple[str, str]] = []
    downloaded = cached = 0
    lock = threading.Lock()
    done = 0
    total = len(entries)

    if check_only:
        for x in entries:
            rel = x['path']
            dest = mod_dest(out_dir, rel)
            if not os.path.isfile(dest):
                failures.append((rel, '缺文件'))
                continue
            want = ((x.get('hashes') or {}).get('sha512') or '').lower()
            got = sha512_of(dest).lower()
            if want and got != want:
                failures.append((rel, 'sha512 不匹配'))
        return total, failures

    def work(entry: dict):
        rel = entry['path']
        dest = mod_dest(out_dir, rel)
        status, msg = fetch_entry(entry, dest, retries=retries, timeout=timeout,
                                  api_fallback=api_fallback, cache_dir=cache_dir,
                                  log=log)
        return rel, status, msg

    with ThreadPoolExecutor(max_workers=max(1, jobs)) as pool:
        futures = [pool.submit(work, x) for x in entries]
        for fut in as_completed(futures):
            rel, status, msg = fut.result()
            with lock:
                done += 1
                if status == 'failed':
                    failures.append((rel, msg))
                elif status == 'cached':
                    cached += 1
                else:
                    downloaded += 1
                if done % 20 == 0 or done == total:
                    log('[info] %d/%d（下载 %d，已有 %d，失败 %d）'
                        % (done, total, downloaded, cached, len(failures)))

    log('[info] mods %d：下载 %d，已有 %d，失败 %d'
        % (total, downloaded, cached, len(failures)))
    return total, failures


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description='按 modrinth.index.json 下载整合包 mod')
    ap.add_argument('--pack', required=True, help='.mrpack 或解压后的包目录')
    ap.add_argument('--out', required=True, help='mods 输出目录')
    ap.add_argument('--jobs', type=int, default=4, help='并发数（默认 4）')
    ap.add_argument('--retries', type=int, default=2, help='单地址重试次数')
    ap.add_argument('--timeout', type=float, default=120.0, help='单次请求超时秒数')
    ap.add_argument('--cache', default='', help='按 sha512 复用的本地缓存目录')
    ap.add_argument('--no-api', action='store_true', help='不用 Modrinth API 反查')
    ap.add_argument('--check', action='store_true', help='只校验已有文件，不下载')
    args = ap.parse_args(argv)

    try:
        total, failures = download_pack(
            args.pack, args.out, jobs=args.jobs, retries=args.retries,
            timeout=args.timeout, api_fallback=not args.no_api,
            cache_dir=args.cache or None, check_only=args.check)
    except DownloadError as e:
        print('::error::%s' % e)
        return 1

    if failures:
        print('::error::%d 个 mod 没弄到：' % len(failures))
        for rel, msg in failures:
            print('    %s  <- %s' % (rel, msg))
        return 1
    print('[ok] %d 个 mod 全部就位（sha512 已验证）' % total)
    return 0


if __name__ == '__main__':
    sys.exit(main())
