"""Offline compiler and policy regression tests, using only local fixtures."""
import base64
import gzip
import hashlib
import importlib.util
import io
import struct
import tempfile
import unittest
import zlib
from pathlib import Path
from unittest.mock import patch

import websites as web
import snapshot_agipicks as agi
import snapshot_mcp as mcp

spec = importlib.util.spec_from_file_location('routes', Path(__file__).with_name('build-routes.py'))
rules = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rules)

EMPTY = {'cn': [], 'cn-full': [], 'cn-regex': [], 'proxy': [], 'proxy-full': []}


class Inputs(unittest.TestCase):
    def test_reviewed_websites_stay_exact(self):
        policy = rules.services()
        reviewed = web.reviewed_sites(policy['web'], EMPTY)
        self.assertIn('www.swebench.com', reviewed)
        self.assertIn('arcprize.org', reviewed)
        self.assertNotIn('sub.arcprize.org', reviewed)
        self.assertFalse(reviewed.intersection(set().union(*(v for k, v in policy.items() if k != 'web'))))
        self.assertFalse(web.selector({'arcprize.org'}, EMPTY)('arcprize.org'))

    def test_review_cannot_override_static_or_local_names(self):
        tables = dict(EMPTY, cn=['domestic.com'], proxy=['overseas.net'])
        tables['proxy-full'] = ['only.example.net']
        tables['cn-full'] = ['cn.example.org']
        tables['cn-regex'] = [r'^inland[0-9]+\.org$']
        for h in ('www.domestic.com', 'shop.overseas.net', 'only.example.net',
                  'cn.example.org', 'inland9.org', 'service.cn', 'device.lan',
                  'foo.s3.amazonaws.com', 'guest.hotspot.net', 'router.access.net',
                  'x.stage.service.org', '10.0.0.1', '*.examples.org'):
            with self.subTest(host=h), self.assertRaisesRegex(ValueError, 'Conflicting reviewed website'):
                web.reviewed_sites({h}, tables)

    def test_international_gateways_are_not_whole_cloud_zones(self):
        policy = rules.services()
        self.assertIn('cn-beijing.maas.qwencloudapi.com', policy['full-cn'])
        for name in ('maas.qwencloudapi.com', 'ap-southeast-1.maas.qwencloudapi.com',
                     'us-east-1.maas.qwencloudapi.com', 'app.klingai.com', 'codebuddy.ai',
                     'modelscope.ai', 'auth.ampcode.com', 'descript-recordings.s3.amazonaws.com'):
            self.assertIn(name, policy['tls-full'])
            self.assertFalse(set(rules.suffixes(name)) & (policy['tls'] | policy['node']))

    def test_fixed_manifest(self):
        manifest = web.manifest()
        self.assertEqual(len(manifest), 770)
        self.assertEqual(len(set(web.REGIONS)), 218)
        self.assertFalse(set('be ch cl se no il cn'.split()) & set(web.REGIONS))
        self.assertEqual(len(web.EXCLUDE_MONTHS), 12)
        self.assertEqual(len(set(web.EXCLUDE_MONTHS + web.PRIOR_CN)), 23)
        self.assertEqual(len(set(web.MONTHS + web.EARLIER)), 6)
        self.assertTrue(web.REGIONAL.issubset(web.REGIONS))
        self.assertEqual(len(web.REGIONAL), 30)
        self.assertTrue(all(web.REVISION in web.snapshot_url(k) for k in manifest))
        for _, rev, digest in rules.ARCHIVES.values():
            self.assertRegex(rev, '^[0-9a-f]{40}$')
            self.assertRegex(digest, '^[0-9a-f]{64}$')

    def test_corrupt_files_stop_before_parsing(self):
        with tempfile.TemporaryDirectory() as name:
            folder = Path(name)
            (folder / 'models.zip').write_bytes(b'not a ZIP')
            with self.assertRaisesRegex(ValueError, 'Unexpected content'):
                rules.archive(folder, 'models')
            (folder / 'x').write_bytes(b'not a GZIP')
            with patch.object(web, 'manifest', return_value={'x': '0' * 64}):
                with self.assertRaisesRegex(ValueError, 'Unexpected CrUX content'):
                    web.recurring(folder, EMPTY)

    def test_cache_writes_only_verified_bytes(self):
        data = b'origin,rank\n'
        item = ('fixture.gz', 'https://example.invalid/fixture', hashlib.sha256(data).hexdigest())
        with tempfile.TemporaryDirectory() as name:
            folder = Path(name)
            with patch.object(rules, 'urlopen', return_value=io.BytesIO(b'broken')):
                with self.assertRaises(ValueError):
                    rules.download(folder, item)
                self.assertFalse(list(folder.iterdir()))
            with patch.object(rules, 'urlopen', side_effect=[TimeoutError(), io.BytesIO(data)]) as fetch:
                with patch.object(rules.time, 'sleep'):
                    rules.download(folder, item)
                    rules.download(folder, item)
                self.assertEqual(fetch.call_count, 2)
            self.assertEqual([p.name for p in folder.iterdir()], [item[0]])
            self.assertEqual((folder / item[0]).read_bytes(), data)

    def test_domain_groups(self):
        entries = rules.reader({'data/a': 'include:b @-cn\nfull:A.B\n',
                                'data/b': 'domain:c.com @cn\ndomain:Ab.CD\nregexp:^A\\.\\S+$\n'})
        self.assertEqual(entries('a'), {('full', 'a.b', ()), ('domain', 'ab.cd', ()),
                                       ('regexp', r'^A\.\S+$', ())})
        with self.assertRaises(ValueError):
            rules.reader({'data/a': 'unsupported:b'})('a')
        self.assertEqual(rules.compact({'a.com', 'b.a.com', 'ba.com'}), {'a.com', 'ba.com'})

    def test_rank_and_port(self):
        with tempfile.TemporaryDirectory() as name:
            f = Path(name) / 'sample.gz'
            f.write_bytes(gzip.compress(b'origin,rank\nhttps://high.net,500000\n'
                                        b'https://WWW.Small.org.,5000\nhttp://old.com:81,1000\n'
                                        b'https://alt.net:443,50000\n'))
            self.assertEqual(list(web.origins(f, 100000)), ['www.small.org'])
            self.assertEqual(list(web.origins(f, 100000, True)), ['www.small.org', 'old.com', 'alt.net'])
            for raw in (b'bad,header\n', b'origin,rank\nx,0\n', b'origin,rank\nx,a\n'):
                f.write_bytes(gzip.compress(raw))
                with self.assertRaises(ValueError):
                    list(web.origins(f))

    def test_regional_evidence(self):
        with tempfile.TemporaryDirectory() as name:
            folder = Path(name)
            hashes = {}
            for area in ['cn', 'global', 'us', 'jp']:
                for month in web.MONTHS:
                    if area == 'cn':
                        rows = ['http://cn.related.com:80,5000'] if month == web.MONTHS[0] else []
                    elif area == 'global':
                        rows = ['https://world.org,5000', 'https://only-global.com,5000']
                    else:
                        rows = ['https://two.net,500000', 'https://www.related.com,5000']
                        if area == 'us':
                            rows += ['https://only-once.com,500000', 'https://top.com,100000',
                                     'https://only-once.com,500000']
                            if month != web.MONTHS[1]:
                                rows += ['https://brief.com,1000']
                            if month == web.MONTHS[-1]:
                                rows += ['https://world.org,500000']
                    path = folder / f'{area}-{month}.csv.gz'
                    data = gzip.compress(('origin,rank\n' + ''.join(r + '\n' for r in rows)).encode())
                    path.write_bytes(data)
                    hashes[path.name] = hashlib.sha256(data).hexdigest()
            with (patch.object(web, 'EXCLUDE_MONTHS', web.MONTHS),
                  patch.object(web, 'REGIONS', ['us', 'jp']),
                  patch.object(web, 'manifest', return_value=hashes)):
                sites, excluded = web.recurring(folder, EMPTY)
            self.assertEqual(sites, {'top.com', 'world.org', 'two.net'})
            self.assertEqual(excluded, {'related.com'})


    def test_two_region_evidence(self):
        # Only three calendar months count. A repeated row or the same
        # two months in both regions do not qualify. A companion cannot
        # manufacture the website that would be its anchor.
        with tempfile.TemporaryDirectory() as name:
            folder = Path(name)
            hashes = {}
            for area in ('cn', 'global', 'us', 'jp'):
                for i, month in enumerate(web.MONTHS):
                    rows = []
                    if area in ('us', 'jp'):
                        if (area == 'us' and i != 2) or (area == 'jp' and i != 0):
                            rows += ['dual.com', 'www.multi.net', 'a.b.multi.net', 'hidden.multi.net',
                                     'both.com', 'login.overlap.com', 'www.cnrelated.net']
                        if i in (0, 1):
                            rows += ['same-pair.net', 'same-pair.net']
                        if area == 'us':
                            rows += ['purchase.dual.com', 'sso.multi.net', 'my.overlap.com',
                                     'sso.unanchored.com', 'both.com', 'both.com']
                    if area == 'cn' and not i:
                        rows += ['cnrelated.net']
                    path = folder / f'{area}-{month}.csv.gz'
                    data = gzip.compress(('origin,rank\n' + ''.join(
                        'https://' + h + ',500000\n' for h in rows)).encode())
                    path.write_bytes(data)
                    hashes[path.name] = hashlib.sha256(data).hexdigest()
            with (patch.object(web, 'EXCLUDE_MONTHS', web.MONTHS),
                  patch.object(web, 'manifest', return_value=hashes)):
                for areas in (['us', 'jp'], ['jp', 'us']):
                    with patch.object(web, 'REGIONS', areas):
                        sites, _ = web.recurring(folder, EMPTY)
                        self.assertEqual(sites, {'dual.com', 'www.multi.net', 'both.com', 'login.overlap.com',
                                                 'purchase.dual.com', 'sso.multi.net'})

    def test_cross_region_fleets(self):
        fleet = {p + '.cloud.org' for p in ('www', 'login', 'shop', 'api', 'billing', 'sso')}
        valid = {'independent.net', 'my.independent.net', 'cdn.small.com'}
        self.assertEqual(web.corroborated(fleet | valid | {'foo.small.com', 'more.cdn.small.com'}), valid)

    def test_harpd(self):
        products = 'website,verified\nhttps://ok.net,true\nhttps://reject.me,false\n' + (
            'https://rejected.org/track,true\n' * 1700)
        def index(n):
            row = 'https://other.org,brand.org\n'
            return 'url,domain\nhttps://www.brand.org/,brand.org\n' + row * (n - 1)
        inputs = {'data/products/products.csv': products,
                  'data/research/ai-tools-index.csv': index(693),
                  'data/research/ai-agent-index.csv': index(334),
                  'data/research/developer-tools-index.csv': index(1918)}
        self.assertEqual(web.harpd_sites(inputs), {'ok.net', 'www.brand.org'})
        inputs['data/research/ai-agent-index.csv'] = index(1)
        with self.assertRaisesRegex(ValueError, 'Review Harpd'):
            web.harpd_sites(inputs)

    def test_registry_endpoints(self):
        def row(url='https://mcp.acme.com/service', namespace='com.acme/demo', active='active',
                latest=True, transport='streamable-http'):
            return {'_meta': {mcp.OFFICIAL: {'status': active, 'isLatest': latest}},
                    'server': {'name': namespace, 'remotes': [{'url': url, 'type': transport}]}}
        self.assertEqual(mcp.extract(row()), {'mcp.acme.com'})
        self.assertEqual(mcp.extract(row('https://ACME.com/mcp', transport='sse')), {'acme.com'})
        for url in ('https://acme.com.invalid', 'https://not-acme.com', 'https://foo.acme.com:443',
                    'https://id@acme.com', 'https://*.acme.com', 'https://acme.com/mcp?q=foo',
                    'https://acme.com/#tag', 'https://a..acme.com', 'http://mcp.acme.com',
                    'https://[broken', 'https://acme.com/x y', None):
            self.assertFalse(mcp.extract(row(url)), url)
        for entry in (row(active='deleted'), row(active='deprecated'), row(latest=False),
                      row(transport='stdio'), row(namespace='com.acme'),
                      row('https://acme.github.io', 'io.github.acme/service'),
                      row('https://tenant.workers.dev', 'dev.workers/foo'), {}):
            self.assertFalse(mcp.extract(entry))
        pages = [{'servers': [row()], 'metadata': {'nextCursor': 'page2'}},
                 {'servers': [row(), row('https://acme.com')], 'metadata': {}}]
        with patch.object(mcp, 'page', side_effect=pages), patch.object(mcp.time, 'sleep'):
            self.assertEqual(mcp.snapshot(), b'acme.com\nmcp.acme.com\n')
        with patch.object(mcp, 'page', return_value=pages[0]), patch.object(mcp.time, 'sleep'):
            with self.assertRaisesRegex(ValueError, 'Repeated'):
                mcp.snapshot()
        with patch.object(mcp, 'page', return_value={'servers': [], 'metadata': {}}):
            with self.assertRaisesRegex(ValueError, 'Empty'):
                mcp.snapshot()

    def test_registry_snapshot(self):
        hosts = web.mcp_hosts()
        self.assertEqual(len(hosts), 41538)
        self.assertEqual(hosts, set(mcp.reviewed(hosts)))
        fleet = {f'demo{i}.same.com' for i in range(21)}
        candidates = fleet | {'api.feature.com', 'mcp.china.cn', 'abc.lhr.life',
                              'remote.example.org', 'mcp.demo.company.com',
                              'api-preprod.site.org', 'api.stage.gently.is', '172-16-0-2.service.com',
                              'abc123def456.localtunnel.me', 'test.trycloudflare.com'}
        self.assertEqual(set(mcp.reviewed(candidates)), {'api.feature.com', 'remote.example.org'})
        with patch.object(Path, 'read_bytes', return_value=b'service.com\n'):
            with self.assertRaisesRegex(ValueError, 'Unexpected snapshot: mcp-hosts'):
                web.mcp_hosts()
        for raw in (b'abc.org\nabc.org\n', b'*.example.org\n', b'api.company.com', b''):
            with (patch.object(Path, 'read_bytes', return_value=raw),
                  patch.object(web, 'MCP_DIGEST', hashlib.sha256(raw).hexdigest())):
                with self.assertRaisesRegex(ValueError, 'Malformed snapshot: mcp-hosts'):
                    web.mcp_hosts()

    def test_same_area_and_exact_origin(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            def save(area, date, data):
                body = 'origin,rank\n' + ''.join(v + ',500000\n' for v in data)
                (folder / f'{area}-{date}.csv.gz').write_bytes(gzip.compress(body.encode()))
            for i, date in enumerate(web.EARLIER):
                save('us', date, ['https://www.annual.org', 'https://weekly.net', 'http://old.com',
                                  'https://login.annual.org', 'https://first.org:443'] +
                     ([] if i == 0 else ['https://first.org'] * 3))
                save('ca', date, ['https://first.org'])
            current = {'annual.org', 'www.annual.org', 'weekly.net', 'www.weekly.net',
                       'login.annual.org', 'old.com', 'first.org'}
            self.assertEqual(web.earlier_matches(folder, 'us', current), {'www.annual.org', 'weekly.net'})
            self.assertEqual(web.earlier_matches(folder, 'ca', current), {'first.org'})
        for host in ('www.chinashop.com', 'login.retail.com', 'home-admin.org', '12345.com',
                     'www.192-168-0-1.org', 'www.sso-test.net', 'www.abc.com', 'localhost', 'a.b.com',
                     'www.trial.cn', 'www.' + 'k' * 44 + '.com', 'www.home-gateway.com'):
            self.assertFalse(web.regional_home(host), host)

    def test_extra_directories(self):
        rows = ['https://current.net/?ref=aitoolbuzz.com,Active,India',
                'https://inactive.com,Error 404,Canada', 'https://country.net,Active,CN',
                'https://other.net,Active,China', 'https://click.com/?ref=another,Active,',
                'https://new.net/auth,Active,', 'http://old.net,Active,']
        fixture = {web.BUZZ_CSV: 'Website,Website Status,Country\n' +
                   '\n'.join(rows + [rows[0]] * (16762 - len(rows)))}
        self.assertEqual(web.buzz_sites(fixture), {'current.net'})
        with self.assertRaises(ValueError):
            web.buzz_sites({web.BUZZ_CSV: 'Website\n'})
        names = web.verified_hosts('agipicks-hosts.txt', web.AGI_DIGEST)
        self.assertEqual(len(names), 1160)
        with self.assertRaises(ValueError):
            web.verified_hosts('agipicks-hosts.txt', '0' * 64)

    def test_agipicks_snapshot(self):
        def row(site, at='2026-12-16', state='unknown', retired=None):
            return dict(website=site, verifiedAt=at, status=state, retired=retired)
        rows = [row('https://www.product.net'), row('https://www.product.net/', state='live'),
                row('https://dated.net', '2025-10-19'), row('https://future.net', '2027-02-02'),
                row('https://retired.org', retired=True), row('https://lost.net', state='offline'),
                row('https://billing.test.net/pay'), row('https://a.net?ref=x'), row('http://old.net')]
        meta = dict(source='https://agipicks.com/data/', file='https://agipicks.com/data/tools.json',
                    generatedAt='2027-01-01', count=len(rows), license='CC-BY-4.0', tools=rows)
        self.assertEqual(agi.extract(meta), b'www.product.net\n')
        for key, value in [('license', ''), ('count', 1), ('file', 'other')]:
            with self.assertRaises(ValueError):
                agi.extract({**meta, key: value})

    def test_correlated_sites(self):
        anchors = {'www.book.net', 'read.org', 'app.unknown.com', 'www.other.eu', 'www.private.com.br'}
        tools = {'chat.writer.com'}
        for h in ['book.net', 'login.book.net', 'www.read.org', 'api.writer.com', 'writer.com']:
            self.assertTrue(web.companion(h, anchors, tools), h)
        for h in ['internal.book.net', 'rand.read.org', 'web.sub.read.org', 'api.unknown.com',
                  'billing.other.eu', 'unknown.com.br', 'www.fakebook.net', 'api.a.writer.com']:
            self.assertFalse(web.companion(h, anchors, tools), h)


class Policy(unittest.TestCase):
    def test_exclusions(self):
        eligible = web.selector({'family.net'}, {
            'cn': ['domestic.com'], 'cn-full': ['wallet.one.org'],
            'proxy': ['known.com'], 'proxy-full': ['service.intl.net'],
            'cn-regex': [r'^.+-mihayo\.akamaized\.net$', r'^asset-\d+\.testsite\.com$']})
        for host in ('cdn.family.net login.domestic.com sibling.one.org known.com api.known.com '
                     'service.intl.net tenant.amazonaws.com sample.web.app site.vercel.app '
                     'a.blob.core.windows.net static.aliyuncs.com site.pages.dev another.github.io '
                     'test.dynu.net mcp.trycloudflare.com x.railway.app tenant.fly.dev device.ts.net '
                     'host.local nas.home.arpa printer.lan gateway.localdomain example.org.cn admin.testsite.com '
                     'gw.mesh.internal dev.product.net beijing.anywhere.com www.cn.shop.com '
                     'camera.synology.me node.no-ip.org service.ddns.net node.dyndns.info '
                     'home.myfritz.net portal.tplinkcloud.com router.asus.com auth.example-wifi.com '
                     '192-168-1-1.org 1921681001.one www.192-168-0-1.local.org mcp.sandbox.org.net '
                     'admin.guestportal.co cloud.qa.account.net demo.localhost.run abc.rackcdn.com '
                     'guestwifi.example.com hotspot.anywhere.com captiveportal.example.net portal.intranet.org '
                     'abc.stripe-terminal-local-reader.net asset-12.testsite.com api.qhaigc.net '
                     'localhost 192.168.1.3 0x7f.0.0.1 bad..com name.com- -bad.com test-.org '
                     '*.org sample.com:443 host.1a bad_name.org example.org.').split():
            self.assertFalse(eligible(host), host)
        for host in ('unknown.com', 'notknown.com', 'other.intl.net', 'xn--bcher-kva.org', 'www.travel.example.net'):
            self.assertTrue(eligible(host), host)
        self.assertFalse(eligible('a' * 64 + '.net'))
        self.assertFalse(eligible(('q' * 63 + '.') * 4 + 'org'))

    def test_directory_links(self):
        links = ('https://tool.com https://TOOL.com/ https://chat.tool.com/ https://www.tool.org '
                 'http://insecure.org https://account@other.org https://a.co:1234 https://other.com/trial '
                 'https://b.org/?ref=user https://c.net/#partner https://x.bit.ly/ https://t.co '
                 'https://s.partnerstack.com https://admin.thing.org https://bad..net https://[bad '
                 'ftp://d.org/ https://*.invalid').split()
        self.assertEqual(web.homepages(links), {'tool.com', 'chat.tool.com', 'www.tool.org'})

    def test_equivalent_exact_index(self):
        for n in (1, web.BLOCK - 1, web.BLOCK, web.BLOCK + 1, web.BLOCK * 2):
            hosts = [f'home-{i:05d}.org' for i in range(n)]
            data, idx = web.pack(hosts)
            start = struct.unpack_from('<I', idx)[0]
            pairs = list(struct.iter_unpack('<III', idx[:start]))
            decoded = []
            for (lo, a, crc), (hi, b, _) in zip(pairs, pairs[1:]):
                raw = zlib.decompress(data[a:b], -15)
                self.assertEqual(zlib.crc32(raw), crc)
                self.assertTrue(raw.endswith(b'\n'))
                names = raw.splitlines()
                self.assertEqual(names[-1], idx[lo:hi])
                self.assertLessEqual(len(names), web.BLOCK)
                decoded.extend(h.decode('ascii') for h in names)
            self.assertEqual(decoded, hosts)
            self.assertEqual(pairs[-1], (len(idx), len(data), zlib.crc32(data)))

    def test_split_both_reader_bounds(self):
        long = ['a' * 38 + str(i).zfill(5) + '.com' for i in range(web.BLOCK)]
        dense = sorted(base64.b32encode(hashlib.sha256(str(i).encode()).digest()).decode()[:27].lower() + '.org'
                       for i in range(web.BLOCK))
        for hosts in (long, dense):
            data, idx = web.pack(hosts)
            first = struct.unpack_from('<I', idx)[0]
            pairs = list(struct.iter_unpack('<III', idx[:first]))
            self.assertGreater(len(pairs), 2)
            decoded = []
            for (lo, a, crc), (hi, b, _) in zip(pairs, pairs[1:]):
                self.assertLessEqual(b - a, 4096)
                raw = zlib.decompress(data[a:b], -15)
                self.assertLessEqual(len(raw), 8192)
                self.assertEqual(zlib.crc32(raw), crc)
                self.assertEqual(raw.splitlines()[-1], idx[lo:hi])
                decoded.extend(raw.decode('ascii').splitlines())
            self.assertEqual(decoded, hosts)

    def test_reject_invalid_database(self):
        for names in ([], ['x.org', 'x.org'], ['z.net', 'a.net'], ['bad.org\nsecond.net'],
                      ['.www.net'], ['bad_.net'], ['a' * 64 + '.net']):
            with self.assertRaises(ValueError):
                web.pack(names)


if __name__ == '__main__':
    unittest.main()
