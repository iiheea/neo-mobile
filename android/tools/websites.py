"""Build a read-only, exact-host fallback from monthly public HTTPS origins."""
import csv
from collections import Counter
import gzip
import io
import json
from urllib.parse import urlsplit
import hashlib
import re
import struct
import zlib
from pathlib import Path

REVISION = 'a0a59c5ec8d35e19975f04c456719b14769698d7'
MONTHS = ('202609', '202610', '202611')
EXCLUDE_MONTHS = ('202512', '202601', '202602', '202603', '202604', '202605', '202606', '202607', '202608') + MONTHS
REGIONS = """
ad ae af ag ai al am ao ar as at au aw ax az ba bb bd bf bg bh bi bj bm bn
bo bq br bs bt bw by bz ca cd cf cg ci ck cm co cr cu cv cw cy cz de dj dk
dm do dz ec ee eg eh es et fi fj fm fo fr ga gb gd ge gf gg gh gi gl gm gn
gp gq gr gt gu gw gy hk hn hr ht hu id ie im in iq ir is it je jm jo jp ke
kg kh ki km kn kr kw ky kz la lb lc li lk lr ls lt lu lv ly ma mc md me mf
mg mh mk ml mm mn mo mp mq mr mt mu mv mw mx my mz na nc ne ng ni nl np nz
om pa pe pf pg ph pk pl pr ps pt pw py qa re ro rs ru rw sa sb sc sd sg si
sk sl sm sn so sr ss st sv sx sy sz tc td tg th tj tl tm tn to tr tt tw tz
ua ug us uy uz vc ve vg vi vn vu ws xk ye yt za zm zw
""".split()
# A longer history for single-area websites, with an independent and
# longer domestic exclusion window. No new suffixes are inferred.
EARLIER = ('202606', '202607', '202608')
REGIONAL = frozenset("""
ar au bd br ca co de eg es fr gb id in ir it jp kr mx my nl ph pk pl ru th tr tw ua us vn
""".split())
PRIOR_CN = tuple(f'2025{m:02}' for m in range(1, 12))
BLOCK = 256
NOTICE = f"""Chrome UX Report (CrUX) datasets by Google. CC BY 4.0.
https://developer.chrome.com/docs/crux/methodology#license
https://creativecommons.org/licenses/by/4.0/
Monthly origin CSV snapshots via zakird/crux-top-lists @ {REVISION}
https://github.com/zakird/crux-top-lists/tree/{REVISION}/data
Adapted by Rain: select recurring HTTPS hosts (Jun-Nov 2026), remove
domestic and already classified names, deduplicate and index. China
snapshots (Jan 2025-Nov 2026) are exclusions only. No ranks or visitor data
are stored. This data license applies separately to sites.rainweb and web.idx.
"""
HOST = re.compile(r'(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]')
RESERVED = set('local lan internal localdomain localhost home alt test example invalid onion arpa cn corp private intranet home-network homebox'.split())
SHARED = set("""
amazonaws.com cloudfront.net azure.com azureedge.net azurefd.net windows.net
akamaized.net akamai.net cloudflare.com cloudflare.net googleapis.com
appspot.com firebaseapp.com github.io githubusercontent.com workers.dev
pages.dev wordpress.com blogspot.com web.app vercel.app netlify.app
aliyuncs.com myqcloud.com qcloud.com volces.com huaweicloud.com
myqnapcloud.com synology.me myds.me quickconnect.to myasustor.com plex.direct
no-ip.com no-ip.net no-ip.org noip.com noip.me dyndns.biz dyndns.org
dyndns.com dyndns-server.com dynv6.net duckdns.org afraid.org serveftp.com
ngrok-free.app ngrok.io nip.io sslip.io localtest.me lvh.me routerlogin.com
routerlogin.net tplinkwifi.net tplinkmodem.net tplinkrepeater.net fritz.box
tplinkcloud.com myfritz.net myrepeater.net mywifiext.net asuscomm.com
router.asus.com asusrouter.com speedport.ip dlinkrouter.local iptime.org
noip.biz dnsalias.net dyn.com dnsomatic.com freedns.org local.gd traefik.me
msftconnecttest.com msftncsi.com neverssl.com detectportal.firefox.com
stripe-terminal-local-reader.net localto.net dynu.net dynu.com twingate.com ts.net
ngrok.app ngrok-free.dev trycloudflare.com devtunnels.ms serveo.net loclx.io
fly.dev railway.app onrender.com herokuapp.com azurewebsites.net run.app
cloudfunctions.net cloudflarestorage.com replit.app replit.dev github.dev
rackcdn.com scw.cloud localtunnel.me localhost.run ngrok.com
""".split())
LOCAL_LABELS = set("""
lan internal local localhost corp intranet vpn nas router gateway localdomain
private staging preview test uat dev admin home beijing shanghai shenzhen
preprod stage stg qa sandbox devbox extranet guangzhou hangzhou zhcn
cn-beijing cn-shanghai cn-hangzhou cn-shenzhen cn-north-1 zh-cn cn
""".split())


def manifest():
    values = {}
    for line in Path(__file__).with_name('crux.sha256').read_text('ascii').splitlines():
        digest, name = line.split()
        if name in values or not re.fullmatch('[0-9a-f]{64}', digest):
            raise ValueError('Invalid CrUX manifest')
        values[name] = digest
    expected = {f'{code}-{date}.csv.gz' for code in ['global', *REGIONS, 'cn']
                for date in (EXCLUDE_MONTHS if code == 'cn' else MONTHS)}
    expected.update(f'{code}-{date}.csv.gz' for code in REGIONAL for date in EARLIER)
    expected.update(f'cn-{date}.csv.gz' for date in PRIOR_CN)
    if set(values) != expected:
        raise ValueError('Incomplete CrUX data set')
    return values


def snapshot_url(name):
    code, leaf = name.split('-', 1)
    area = 'global' if code == 'global' else 'country/' + code
    return f'https://raw.githubusercontent.com/zakird/crux-top-lists/{REVISION}/data/{area}/{leaf}'


def origins(path, top=1000000, exclude=False):
    for host, _ in ranked_origins(path, top, exclude):
        yield host


def ranked_origins(path, top=1000000, exclude=False):
    with gzip.open(path, 'rb') as data:
        if next(data) != b'origin,rank\n':
            raise ValueError(path)
        # Every rank in each pinned file has been checked for ordering.
        # Keep the filter correct even if a later snapshot is not sorted.
        for line in data:
            url, rank = line.rstrip().rsplit(b',', 1)
            rank = int(rank)
            if rank <= 0:
                raise ValueError('Invalid CrUX rank')
            if rank > top:
                continue
            if url.startswith(b'https://'):
                host = url[8:]
            elif exclude and url.startswith(b'http://'):
                host = url[7:]
            else:
                continue
            if exclude:
                host = host.split(b':', 1)[0]
            if b':' not in host and b'.' in host and len(host) <= 253:
                yield host.decode('ascii').lower().removesuffix('.'), rank


def family(host):
    # For exclusions only. Deliberately over-exclude e.g. com.hk rather
    # than guessing registrable domains or expanding a site to a suffix.
    return '.'.join(host.rsplit('.', 2)[-2:])


# Only these label pairs on a simple .com/.net/.org name can supply extra
# evidence for each other. Both exact origins must actually be present.
COMPANIONS = set("""
www app ai chat api console account accounts auth id login signin dashboard
platform billing checkout pay cdn assets static web help docs support cloud
mcp studio download files store shop
m mobile apps oauth oauth2 authn idp sso login2 signon signup connect portal
payments payment cart order orders booking marketplace subscribe subscription
subscriptions purchase users member members my memberships profile manage secure
myaccount checkout2 sign prod developer developers stream edge media video
downloads dl assistant helpdesk wiki design email mail
""".split())


def companion(host, anchors, tools):
    if not host.endswith(('.com', '.net', '.org')):
        return False
    prefix, _, root = host.partition('.')
    if '.' not in root:
        root = host
    elif prefix not in COMPANIONS or root.count('.') != 1:
        return False
    return (root in anchors or 'www.' + root in anchors or
            any(p + root in tools for p in ('', 'www.', 'ai.', 'chat.', 'app.')))


# Reject ambiguous single-area candidates, including router pages and
# common mainland service and region names. A rejection creates no rule.
REGIONAL_SKIP = re.compile(
    r'china|zhongguo|wangluo|zhineng|jiaoyu|tencent|alibaba|baidu|taobao|weixin|'
    r'aliyun|pinduoduo|xiaomi|alipay|zhihu|huawei|douyin|bilibili|ximalaya|wechat|'
    r'kuaishou|shanghai|beijing|shenzhen|zhejiang|guangzhou|guangdong|sichuan|henan|'
    r'hubei|hunan|jiangsu|shandong|dingtalk|tianjin|jdcloud|hainan|fujian|haier|sohu|sina-|zhongxin|'
    r'(?:^|[.-])(?:cn|gateway|local|private|admin|login|corp|home|demo|intra|share|auth|dev|'
    r'internal|test|sandbox|guest|portal|secure|staging|sso|vpn|nas|camera|wlan|wifi|inflight|'
    r'router|printer|airport|lan|setup|ipcam|netgear|asusrouter|tplink|firmware|speedtest|'
    r'aplogin|hotspot|10|127|192|172|myfritz|myrouter)(?:[.-]|$)|^(?:www[.])?[0-9-]+[.]')


def regional_home(host):
    site, _, zone = host.removeprefix('www.').partition('.')
    return (zone in ('com', 'net', 'org') and 4 <= len(site) <= 43
            and not REGIONAL_SKIP.search(host))


def earlier_matches(folder, area, current):
    # The same HTTPS hostname must appear in all six snapshots of
    # this area. Never manufacture an apex from www or vice versa.
    retained = {host for host in current if regional_home(host)}
    for month in EARLIER:
        retained.intersection_update(origins(folder / f'{area}-{month}.csv.gz'))
    return retained


def recurring(folder, tables, catalog=(), regional=None):
    for name, expected in manifest().items():
        if hashlib.sha256((folder / name).read_bytes()).hexdigest() != expected:
            raise ValueError(f'Unexpected CrUX content: {name}')

    def monthly(area, month):
        return folder / f'{area}-{month}.csv.gz'

    excluded = {family(h) for m in EXCLUDE_MONTHS for h in origins(monthly('cn', m), exclude=True)}
    eligible = selector(excluded, tables)
    global_hosts = set(origins(monthly('global', MONTHS[0])))
    for m in MONTHS[1:]:
        global_hosts.intersection_update(origins(monthly('global', m)))
    chosen, once = set(), set()
    seen, joint = {}, set()
    all_months = (1 << len(MONTHS)) - 1
    excluded_tlds = {h for k in ('proxy', 'cn') for h in tables[k] if '.' not in h}
    for area in REGIONS:
        # One bit per month for presence, another for a top-100k rank.
        # Duplicate rows cannot stand in for separate places or months.
        months = {}
        for i, month in enumerate(MONTHS):
            mark = 1 << i
            ranked = mark | (mark << len(MONTHS))
            for host, rank in ranked_origins(monthly(area, month)):
                if host.rpartition('.')[2] in excluded_tlds:
                    continue
                if month == MONTHS[-1] and host in global_hosts:
                    if host not in chosen and eligible(host):
                        chosen.add(host)
                    continue
                months[host] = months.get(host, 0) | (ranked if rank <= 100000 else mark)
        for host, bits in months.items():
            mask = bits & all_months
            if mask.bit_count() < 2 or host in chosen:
                continue
            if mask == all_months:
                if (bits >> len(MONTHS)) == all_months or host in once:
                    if eligible(host):
                        chosen.add(host)
                    once.discard(host)
                    continue
                once.add(host)
            previous = seen.get(host, 0)
            if previous and (previous | mask) == all_months:
                joint.add(host)
            seen[host] = previous | mask
        if regional is not None and area in REGIONAL:
            candidates = (h for h, bits in months.items()
                          if bits & all_months == all_months and h not in chosen)
            regional.update(earlier_matches(folder, area, candidates))
        del months
    del seen
    # The shorter two-region evidence is useful for websites but too
    # weak to import fleets of tenant names or arbitrary service labels.
    cross = corroborated(h for h in joint - chosen if eligible(h))
    print('Additional cross-region hosts', len(cross), flush=True)
    chosen.update(cross)
    del joint, cross
    # A single lower-ranked region is insufficient on its own. Allow a
    # stable associated hostname only for an independently qualified site.
    # Never promote one companion on the strength of another companion.
    tools = set(filter(eligible, catalog))
    associated = {h for h in once if h not in chosen and companion(h, chosen, tools) and eligible(h)}
    chosen.update(associated)
    print('Corroborated companion hosts', len(associated), flush=True)
    print('CrUX: recurring global', len(global_hosts), 'eligible sites', len(chosen),
          'excluded families', len(excluded), flush=True)
    return chosen, excluded


def corroborated(names):
    names = set(names)
    counts = Counter(family(h) for h in names)
    return {h for h in names if counts[family(h)] <= 5 and
            (h.count('.') == 1 or (h.count('.') == 2 and h.partition('.')[0] in COMPANIONS))}


# Regional backends whose audience is unclear keep the existing lookup path.
UNRESOLVED = {'api.qhaigc.net', 'www.qhaigc.net', 'daoxe.com', 'jzstoken.com'}


# Public Wi-Fi sign-in, home routers and custom DNS aliases are not
# reliable public web destinations. This filter never creates direct rules.
NETWORK_NAME = re.compile(
    r'(?:(?:^|[.-])(?:intranet|internal|router|printer|nas|modem|vpn|lan|wlan|'
    r'guestportal|localdomain|repeater|zeroconf)(?:[.-]|$)|ddns|dyndns|'
    r'captive|hotspot|wi-?fi|inflight|'
    r'(?:^|[.-])(?:(?:\d{1,3}[.-]){3}\d{1,3}|192168\d{2,6})(?:[.-]|$))')


def selector(excluded, tables):
    exact = set(tables['cn-full']) | set(tables['proxy-full']) | UNRESOLVED
    suffix = set(tables['cn']) | set(tables['proxy']) | SHARED | RESERVED
    patterns = [re.compile(s) for s in tables['cn-regex']]
    excluded = excluded | {family(h) for key in ('cn', 'cn-full') for h in tables[key] if '.' in h}

    def eligible(name):
        if len(name) > 253 or not HOST.fullmatch(name) or name in exact:
            return False
        labels = name.split('.')
        if (labels[-1] in suffix or family(name) in excluded or 'cn' in labels
                or LOCAL_LABELS.intersection(labels[:-2]) or NETWORK_NAME.search(name)
                or any(r.search(name) for r in patterns)):
            return False
        tail = name
        while tail:
            if tail in suffix:
                return False
            tail = tail.partition('.')[2]
        return True
    return eligible


def pack(rows):
    # The directory is embedded in the core. Store the independently
    # compressed blocks in the signed APK so a lookup can read just one.
    if not rows:
        raise ValueError('No websites')
    data, offsets, keys = bytearray(), bytearray(), bytearray()
    # A run of long IDNs can exceed the reader limit before 256 rows.
    # Split just those runs. The directory already gives the last name
    # and actual byte offsets, so the phone uses the same small buffers.
    records = []

    def append_block(batch):
        raw = ('\n'.join(batch) + '\n').encode('ascii')
        if len(raw) <= 8192:
            codec = zlib.compressobj(level=9, wbits=-15)
            zipped = codec.compress(raw) + codec.flush()
            if len(zipped) <= 4096:
                records.append((len(keys), len(data), zlib.crc32(raw)))
                keys.extend(batch[-1].encode('ascii'))
                data.extend(zipped)
                return
        mid = len(batch) // 2
        if not mid:
            raise ValueError('Single hostname exceeds reader bounds')
        append_block(batch[:mid])
        append_block(batch[mid:])

    prev = ''
    for i in range(0, len(rows), BLOCK):
        batch = rows[i:i + BLOCK]
        for name in batch:
            if (name <= prev or len(name) > 253
                    or not HOST.fullmatch(name)):
                raise ValueError(f'Bad or unordered hostname: {name}')
            prev = name
        append_block(batch)
    base = 12 * (len(records) + 1)
    records.append((len(keys), len(data), zlib.crc32(data)))
    for pos, offset, checksum in records:
        offsets.extend(struct.pack('<III', base + pos, offset, checksum))
    return bytes(data), bytes(offsets + keys)


def harpd_sites(archive):
    # Use the real product URL, never the directory's profile URL. Only
    # verified products or entries with a matching declared domain qualify.
    links = []
    for name, count in [('products/products', 1702), ('research/ai-tools-index', 693),
                        ('research/ai-agent-index', 334), ('research/developer-tools-index', 1918)]:
        rows = list(csv.DictReader(io.StringIO(archive['data/' + name + '.csv'].lstrip('\ufeff'))))
        if len(rows) != count:
            raise ValueError('Review Harpd catalog: ' + name)
        if name == 'products/products':
            links.extend(r['website'] for r in rows if r['verified'] == 'true')
        else:
            for row in rows:
                names = homepages([row['url']])
                if any(h.removeprefix('www.') == row['domain'].lower().removeprefix('www.') for h in names):
                    links.append(row['url'])
    return homepages(links)


def ai_sites(database, catalog, tiorai, autoventure):
    rows = list(csv.DictReader(io.StringIO(database['data/tools.csv'])))
    entries = [json.loads(data) for key, data in catalog.items() if key.startswith('catalog/tools/')]
    tior = list(csv.DictReader(io.StringIO(tiorai['data/ai-tools.csv'])))
    auto = list(csv.DictReader(io.StringIO(autoventure['ai-tools.csv'])))
    if (len(rows), len(entries), len(tior), len(auto)) != (10213, 512, 748, 450):
        raise ValueError('Review AI tool catalogs')
    links = [row['link'] for row in rows]
    links.extend(row['url'] for row in entries if row['status'] == 'listed')
    links.extend(row['official_url'] for row in tior)
    links.extend(row['website'] for row in auto)
    return homepages(links)


def homepages(links):
    result = set()
    for link in links:
        if not link or any(c.isspace() for c in link):
            continue
        try:
            url = urlsplit(link)
        except ValueError:
            continue
        host = url.hostname
        if (not host or len(host) > 253 or not HOST.fullmatch(host) or
                url.scheme != 'https' or host != url.netloc.lower() or
                url.path not in ('', '/') or url.query or url.fragment):
            continue
        # A directory can point at an affiliate or a shared service instead
        # of the product. Admit homepage origins only, not arbitrary links.
        if host.count('.') != 1 and not host.startswith(('www.', 'app.', 'ai.', 'chat.')):
            continue
        if family(host) in {'partnerstack.com', '8odi.net', 'bit.ly', 't.co', 'linktr.ee',
                            'clickbank.net', 'gumroad.com', 'carrd.co', 'tinyurl.com',
                            'partnerjam.com', 'linksynergy.com', 'referral-factory.com'}:
            continue
        result.add(host)
    return result


MCP_DIGEST = 'a60d8cea38531494e741e6f1d56733d7862e00256828e9443828eb5600d5d8b5'
AGI_DIGEST = 'cbb2d9eed9f30786732e16d981a6a6fc4c5bbcfa5e9a8d883c2ace115ec60b7f'


def mcp_hosts():
    return verified_hosts('mcp-hosts.txt', MCP_DIGEST)


def verified_hosts(name, digest):
    raw = Path(__file__).with_name(name).read_bytes()
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError('Unexpected snapshot: ' + name)
    hosts = raw.decode('ascii').splitlines()
    if (not hosts or hosts != sorted(set(hosts)) or not raw.endswith(b'\n') or
            not all(len(h) <= 253 and HOST.fullmatch(h) for h in hosts)):
        raise ValueError('Malformed snapshot: ' + name)
    return set(hosts)


BUZZ_CSV = 'data/Complete AI Tools Dataset 2025 - 16763 Tools from AIToolBuzz.csv'


def buzz_sites(archive):
    rows = list(csv.DictReader(io.StringIO(archive[BUZZ_CSV].lstrip('\ufeff'), newline='')))
    if len(rows) != 16762:
        raise ValueError('Review AIToolBuzz dataset')
    return homepages(row['Website'].removesuffix('?ref=aitoolbuzz.com') for row in rows
                     if row['Website Status'] == 'Active' and row['Country'] not in ('China', 'CN'))


def reviewed_sites(names, tables):
    # A reviewed public site can have visitors in China. Keep all static
    # exclusions, including domestic services and shared hosting, and
    # let existing personal rules take precedence at lookup time.
    eligible = selector(set(), tables)
    for host in sorted(names):
        if not eligible(host):
            raise ValueError('Conflicting reviewed website: ' + host)
    return set(names)


def compile_web(folder, tables, catalog, supplement, reviewed=()):
    reviewed = reviewed_sites(reviewed, tables)
    registry = mcp_hosts()
    regional = set()
    candidates, excluded = recurring(folder, tables, catalog, regional)
    eligible = selector(excluded, tables)
    tools = set(filter(eligible, catalog))
    print('AI tool homepages', len(catalog), 'eligible', len(tools),
          'not in CrUX selection', len(tools - candidates), flush=True)
    connectors = set(filter(eligible, registry))
    print('MCP hosts', len(registry), 'eligible', len(connectors),
          'net new', len(connectors - tools - candidates), flush=True)
    candidates.update(tools, connectors)
    # Keep later sources out of companion discovery. A new homepage
    # may supply only its own observed hostname, never sibling sites.
    prior = {family(h) for m in PRIOR_CN for h in origins(folder / f'cn-{m}.csv.gz', exclude=True)}
    accept = selector(excluded | prior, tables)
    for label, source in [('Six-month regional homepages', regional), ('Additional AI sites', supplement)]:
        start = len(candidates)
        candidates.update(h for h in source if h not in candidates and accept(h))
        print(label, 'net new', len(candidates) - start, flush=True)
    print('Supplemental exclusion families', len(excluded | prior), flush=True)
    print('Reviewed individual websites', len(reviewed), 'net new', len(reviewed - candidates), flush=True)
    candidates.update(reviewed)
    names = sorted(candidates)
    print('Exact sites', len(names), 'sha256',
          hashlib.sha256(('\n'.join(names) + '\n').encode('ascii')).hexdigest(), flush=True)
    if not 2500000 <= len(names) <= 3200000:
        raise ValueError('Unexpected number of CrUX hosts')
    return pack(names)
