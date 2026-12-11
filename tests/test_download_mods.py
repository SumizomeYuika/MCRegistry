#!/usr/bin/env python3
"""download_mods 的离线自测：本地 HTTP 服务器 + 打桩 Modrinth API。"""
from __future__ import annotations

import hashlib
import http.server
import json
import os
import shutil
import sys
import tempfile
import threading
import unittest
import urllib.parse
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, 'scripts'))

import download_mods as dm  # noqa: E402


class Handler(http.server.BaseHTTPRequestHandler):
    payload = b''
    bad_paths = set()

    def do_GET(self):  # noqa: N802
        if self.path in self.bad_paths:
            self.send_error(500)
            return
        self.send_response(200)
        self.send_header('Content-Length', str(len(self.payload)))
        self.end_headers()
        self.wfile.write(self.payload)

    def log_message(self, *args):
        pass


class DownloadModsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.payload = b'fake mod jar' * 100
        cls.sha = hashlib.sha512(cls.payload).hexdigest()
        cls.server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        cls.port = cls.server.server_address[1]
        cls.base = 'http://127.0.0.1:%d' % cls.port
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        Handler.payload = self.payload
        Handler.bad_paths = set()
        self.tmp = tempfile.mkdtemp()
        self.dest = os.path.join(self.tmp, 'm.jar')

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_safe_rel(self):
        self.assertEqual(dm.safe_rel('mods\\a b.jar'), 'mods/a b.jar')
        for bad in ('../evil.jar', '/etc/passwd', 'mods/../../x'):
            with self.assertRaises(dm.DownloadError):
                dm.safe_rel(bad)

    def test_candidate_order(self):
        entry = {'downloads': ['https://forgecdn/x.jar',
                               'https://cdn.modrinth.com/data/a.jar',
                               'https://cdn.modrinth.com/data/b.jar']}
        self.assertEqual(dm.candidate_urls(entry)[0],
                         'https://cdn.modrinth.com/data/a.jar')
        self.assertEqual(len(dm.candidate_urls(entry)), 3)

    def test_download_verifies_and_keeps_file(self):
        entry = {'path': 'mods/x.jar', 'hashes': {'sha512': self.sha},
                 'downloads': [self.base + '/x.jar']}
        status, msg = dm.fetch_entry(entry, self.dest, retries=0)
        self.assertEqual(status, 'downloaded', msg)
        self.assertEqual(dm.sha512_of(self.dest), self.sha)

    def test_bad_sha_rejected_then_good_url(self):
        Handler.bad_paths = set()
        entry = {'path': 'mods/x.jar', 'hashes': {'sha512': '0' * 128},
                 'downloads': [self.base + '/x.jar']}
        status, msg = dm.fetch_entry(entry, self.dest, retries=0,
                                     api_fallback=False)
        self.assertEqual(status, 'failed')
        self.assertIn('sha512', msg)
        self.assertFalse(os.path.exists(self.dest))

    def test_api_fallback(self):
        entry = {'path': 'mods/x.jar', 'hashes': {'sha512': self.sha},
                 'downloads': []}
        with mock.patch.object(dm, 'modrinth_urls_by_hash',
                               return_value=[self.base + '/from-api.jar']):
            status, msg = dm.fetch_entry(entry, self.dest, retries=0)
        self.assertEqual(status, 'downloaded', msg)
        self.assertIn('Modrinth API', msg)
        self.assertEqual(dm.sha512_of(self.dest), self.sha)

    def test_existing_cached_file_not_redownloaded(self):
        with open(self.dest, 'wb') as f:
            f.write(self.payload)
        entry = {'path': 'mods/x.jar', 'hashes': {'sha512': self.sha},
                 'downloads': ['http://127.0.0.1:1/never']}
        status, msg = dm.fetch_entry(entry, self.dest, retries=0)
        self.assertEqual(status, 'cached', msg)

    def test_local_cache(self):
        cache = os.path.join(self.tmp, 'cache')
        os.makedirs(cache)
        with open(os.path.join(cache, self.sha), 'wb') as f:
            f.write(self.payload)
        entry = {'path': 'mods/x.jar', 'hashes': {'sha512': self.sha},
                 'downloads': ['http://127.0.0.1:1/never']}
        status, msg = dm.fetch_entry(entry, self.dest, retries=0,
                                     cache_dir=cache)
        self.assertEqual(status, 'downloaded', msg)
        self.assertIn('缓存', msg)

    def test_mod_entries_filters_non_mods(self):
        idx = {'files': [
            {'path': 'mods/a.jar'},
            {'path': 'resourcepacks/p.zip'},
            {'path': 'mods/b.jar'},
        ]}
        self.assertEqual([x['path'] for x in dm.mod_entries(idx)],
                         ['mods/a.jar', 'mods/b.jar'])

    def test_pack_dir_index(self):
        pack = os.path.join(self.tmp, 'pack')
        os.makedirs(pack)
        with open(os.path.join(pack, 'modrinth.index.json'), 'w',
                  encoding='utf-8') as f:
            json.dump({'files': [{'path': 'mods/a.jar',
                                  'hashes': {'sha512': self.sha},
                                  'downloads': [self.base + '/a.jar']}]}, f)
        total, failures = dm.download_pack(pack, os.path.join(self.tmp, 'out'),
                                           jobs=1, retries=0)
        self.assertEqual(total, 1)
        self.assertEqual(failures, [])
        self.assertTrue(os.path.isfile(os.path.join(self.tmp, 'out', 'a.jar')))


if __name__ == '__main__':
    unittest.main(verbosity=2)
