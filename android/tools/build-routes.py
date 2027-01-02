"""Rain's offline compiler. See docs/routing.md for inputs and checks."""
import argparse
import hashlib
import ipaddress
import re
import tomllib
import time
from concurrent.futures import ThreadPoolExecutor
from functools import cache
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import urlopen
from urllib.error import HTTPError
from tempfile import NamedTemporaryFile
from http.client import IncompleteRead
from zipfile import ZipFile

import websites

ROOT = Path(__file__).resolve().parents[1]
ARCHIVES = {
    'buzz': ('devadigax/aitoolbuzz-dataset', '61a7465b21d7dd7d138871988495019acb7129bc',
             '1230d0f3cc7d13133873e97d73dba92e710072fee8347ac6f7cbac8285209a6a'),
    'harpd': ('harpd-dev/harpd-ai-datasets', '3fa3aba1883fdbfb217875187212a7b2191e5687',
              '6aaaf78eb37607a8d244220db102bc0e69b1d1964848493ec7117c66e3d62ec1'),
    'aicomp': ('tioraicom/ai-tools-dataset', '7173e727521aa7116196d01b8641e448fd53ee78',
               '77a1a0c3bbc279230e48312c964e87548b4a3148c159dbda2e5f3f2aa6a25324'),
    'aicheck': ('autoventure-projects/ai-tools-dataset', '7873612ab8e28569f1b09c95fa059a83d9c54264',
                'c6e4765881afe7e773c8de9481443102814f61fa571b12aecb17306bf37877c2'),
    'ai10': ('Durgesh-Vaigandla/AI-tools-database', 'b99fd41e7d899c87e9243fe5761cf087921f4c7e',
             '2d691c895affe0cb3fb2086bd9f25e8da0b2238830a9da52969e11725c3fa431'),
    'aicc': ('aliammari1/awesome-ai-tools', 'e02abeded4e2d62a9d5292d15f333165c48f44f4',
             '3398bfbe736ab4b9098490e7abc8b94ffd3527d71ae0c95c325cda95200a02f0'),
    'shadow': ('radiusmethod/shadowai-domains', '0f3a2c7953f7028b18b209258ac1710ae4fbc594',
               '680929a34be768ed42cd75ea0b524ac6aed90f2a883c9b89da13dcdd8cfa19cf'),
    'models': ('anomalyco/models.dev', '25d65f6bfea2b0ff526c28841355fc4c19403bb0',
               '389f4986c04a8ad2804a8c6bb0b0837b5af175365cf223e91c2c5701f4bc811e'),
    # Codeload ZIP for each fixed commit. Never run code from a data archive.
    'domains': ('felixonmars/dnsmasq-china-list', '1353593db277f38fc4fad54ead95b9671183c342',
                '6d00226249d213596b7608e451b9afddbf5cac4f52511b16d55c711d6cafb9d1'),
    'dlc': ('v2fly/domain-list-community', '6b562c47662274fd1c274e0ff6add469d31e3d14',
            '723d54679afb7339307d8b6d7e41825d77d15a6461645c2266f89ecf04dbbf6b'),
    'ip': ('gaoyifan/china-operator-ip', 'a8497dd662262e7e7ebf4865da8f67d1bab5eb44',
           '0b1bd292409836a3e4671785abe095d42017e0313ca4f25ea4f06a59aa70da41'),
}


def download(folder, item):
    name, url, expected = item
    target = folder / name
    if target.exists():
        # The compiler checks existing files before reading any rules.
        return
    limit = 32 << 20
    for attempt in range(3):
        try:
            with urlopen(url, timeout=60) as stream:
                data = stream.read(limit + 1)
            break
        except (OSError, IncompleteRead) as error:
            if (attempt == 2 or (isinstance(error, HTTPError) and
                                error.code < 500 and error.code not in (408, 429))):
                raise
            time.sleep(2 ** attempt)
    if len(data) > limit or hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f'Bad download: {name}')
    with NamedTemporaryFile(dir=folder, prefix=name + '.', delete=False) as tmp:
        path = Path(tmp.name)
        try:
            tmp.write(data)
        except BaseException:
            tmp.close()
            path.unlink(missing_ok=True)
            raise
    try:
        # Keep half-written files out of the cache, even on interruption.
        if not target.exists():
            path.replace(target)
    finally:
        path.unlink(missing_ok=True)
    print('downloaded', name, flush=True)


def fetch(folder):
    """Optional maintainer step. Download data only, never run external code."""
    folder.mkdir(parents=True, exist_ok=True)
    inputs = [(key + '.zip', f'https://codeload.github.com/{repo}/zip/{rev}', digest)
              for key, (repo, rev, digest) in ARCHIVES.items()]
    inputs.extend((name, websites.snapshot_url(name), digest) for name, digest in websites.manifest().items())
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(lambda item: download(folder, item), inputs))


def archive(folder, key):
    repo, revision, expected = ARCHIVES[key]
    path = folder / (key + '.zip')
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f'Unexpected content: {path}')
    with ZipFile(path) as z:
        if z.comment.decode() != revision or z.testzip() is not None:
            raise ValueError(f'Unexpected revision or corrupt archive: {repo}')
        root = repo.split('/')[1] + '-' + revision + '/'
        return {n[len(root):]: z.read(n).decode() for n in z.namelist()
                if n.startswith(root) and ((key == 'dlc' and n[len(root):].startswith('data/')) or
                (key == 'buzz' and n[len(root):] == websites.BUZZ_CSV) or
                (key == 'harpd' and n.endswith('.csv') and n[len(root):].startswith('data/')) or
                re.fullmatch(r'catalog/tools/[^/]+\.json', n[len(root):]) or
                n[len(root):] in ('data/tools.csv', 'data/ai-tools.csv', 'ai-tools.csv') or
                re.fullmatch(r'providers/[^/]+/provider\.toml', n[len(root):]) or
                n[len(root):] in ('LICENSE', 'accelerated-domains.china.conf', 'china-rir.txt', 'china-rir6.txt'))}


def reader(data):
    @cache
    def entries(name):
        rules = set()
        for line in data['data/' + name].splitlines():
            fields = line.split('#', 1)[0].split()
            if not fields:
                continue
            rule, *attrs = fields
            kind, sep, value = rule.partition(':')
            if not sep:
                kind, value = 'domain', rule
            if kind == 'include':
                for item in entries(value.lower()):
                    tags = item[2]
                    if all(('@' + a[2:] not in tags) if a.startswith('@-') else (a in tags) for a in attrs):
                        rules.add(item)
            elif kind in ('full', 'domain', 'regexp'):
                # Never lowercase \S or other case-sensitive regex operators.
                rules.add((kind, value if kind == 'regexp' else value.lower(), tuple(attrs)))
            else:
                raise ValueError(line)
        return rules
    return entries


def suffixes(host):
    while True:
        yield host
        if '.' not in host:
            return
        host = host.split('.', 1)[1]


def compact(values):
    return {v for v in values if not any(p != v and p in values for p in suffixes(v))}


def checked_name(host):
    if len(host) > 253 or not all(re.fullmatch(r'[a-z0-9_-]{1,63}', s) for s in host.split('.')):
        raise ValueError(host)


def services():
    groups = {k: set() for k in ('tls', 'tls-full', 'node', 'full', 'full-cn', 'web')}
    for line in (ROOT / 'tools/services.txt').read_text('utf-8').splitlines():
        parts = line.split('#', 1)[0].split()
        if not parts:
            continue
        key, *hosts = parts
        if key not in groups or not hosts:
            raise ValueError(line)
        for host in hosts:
            checked_name(host)
            if '.' not in host or any(host in group for group in groups.values()):
                raise ValueError(host)
            groups[key].add(host)
    return groups


def provider_hosts(models):
    # Restrict parsing to the two public metadata fields. Local backends
    # and per-tenant host templates do not represent global destinations.
    hosts = set()
    providers = 0
    for path, data in models.items():
        if not path.endswith('/provider.toml'):
            continue
        providers += 1
        row = tomllib.loads(data)
        for field in ('api', 'doc'):
            url = urlsplit(row.get(field, ''))
            h = url.hostname
            if url.scheme != 'https' or not h or '$' in url.netloc or not websites.HOST.fullmatch(h):
                continue
            if url.username is not None or url.port not in (None, 443) or len(h) > 253:
                raise ValueError(path)
            if h.rsplit('.', 1)[-1] in websites.RESERVED - {'cn'}:
                raise ValueError(path)
            hosts.add(h)
    if providers != 342 or len(hosts) != 561:
        raise ValueError('Review the new provider catalog before compiling')
    return hosts


def compile_domains(dlc, domains, models, policy=None):
    entries = reader(dlc)

    def names(group, kind):
        exclude = '@!cn' if group == 'cn' else '@cn'
        return {v for k, v, a in entries(group) if k == kind and exclude not in a}

    cn, local_full = names('cn', 'domain'), names('cn', 'full')
    remote, remote_full = names('geolocation-!cn', 'domain'), names('geolocation-!cn', 'full')
    for line in domains['accelerated-domains.china.conf'].splitlines():
        if not line or line.startswith('#'):
            continue
        _, host, _ = line.split('/')
        if '.' in host and not remote.intersection(suffixes(host)) and host not in remote_full:
            cn.add(host)
    cn = compact(cn | set((ROOT / 'core/domestic.txt').read_text('ascii').split()))
    if 'cn.net' in cn:
        cn.remove('cn.net')
        local_full.add('cn.net')
    remote = {h for h in remote - cn if h.split('.')[-1] not in cn}
    remote_full = {h for h in remote_full - local_full - cn if h.split('.')[-1] not in cn}

    # These groups are not covered completely by geolocation-!cn.
    # Never move an established domestic service based only on a group tag.
    for group in ('category-cn-expat', 'category-captcha', 'category-ai-!cn'):
        for k, target in [('domain', remote), ('full', remote_full)]:
            for h in names(group, k):
                if h not in local_full and not cn.intersection(suffixes(h)):
                    target.add(h)

    # A shared video/voice provider is not a reason to take a whole CDN
    # or to change the routing of domestic STUN servers.
    for host in names('category-stun', 'full'):
        if host not in local_full and not cn.intersection(suffixes(host)):
            remote_full.add(host)

    # Only individually reviewed overrides may supersede a matching direct rule.
    if policy is None:
        policy = services()
    tls = policy['tls'] | {h for h in names('google', 'domain')
                           if re.fullmatch(r'google\.(?:com\.|co\.)?[a-z]{2,3}', h)}
    force = tls | policy['node']
    specific = policy['full'] | policy['tls-full']
    if tls & ((websites.SHARED - {'firebaseapp.com', 'googleapis.com'}) |
              {'apple.com', 'live.com', 'microsoft.com', 'webpubsub.azure.com', 'blob.core.windows.net'}):
        raise ValueError('Shared hosting or service zone in TLS list')
    for host in policy['tls-full']:
        if tls.intersection(suffixes(host)):
            raise ValueError(f'Exact TLS name subsumed by a broader policy: {host}')
    for host in policy['full-cn']:
        if host in specific or force.intersection(suffixes(host)):
            raise ValueError(f'Conflicting service overrides: {host}')
    # The reviewed policy includes www.gov.mo as an explicit override even
    # though a broader gov.mo proxy rule exists. Compact only after this step.
    cn -= force
    local_full = {h for h in local_full if not force.intersection(suffixes(h))}
    remote = compact(remote | force)
    remote_full |= specific

    # The retired editor made this signed pack unavailable on fresh installs.
    # Promote its exact names, never its parent zones. Check the reviewed bytes.
    pack = (ROOT / 'app/src/main/assets/local.rainrules').read_bytes()
    if hashlib.sha256(pack).hexdigest() != '7f870bd5d833059b5d91b6140b7c4fdbbdfe71a09b8d1bd85b0f90e752feb164':
        raise ValueError('Review the new built-in pack before compiling')
    remote_full.update(pack.decode('ascii').splitlines()[4:])
    local_full |= policy['full-cn']
    local_full = {h for h in local_full if not cn.intersection(suffixes(h))}
    remote_full = {h for h in remote_full if not remote.intersection(suffixes(h))}

    # A public provider URL may also be a mainland service, a shared
    # cloud tenant or a regional API. Never widen a URL to its parent.
    # Uncertain regional/relay infrastructure keeps address classification.
    ambiguous = websites.UNRESOLVED
    providers = provider_hosts(models)
    tlds = names('tld-!cn', 'domain')
    provider_additions = {h for h in providers - ambiguous - remote_full - local_full
                          if not any(s in cn or s in remote for s in suffixes(h))
                          and h.rsplit('.', 1)[1] not in tlds}
    remote_full |= provider_additions
    print('AI public hosts', len(providers), 'new exact rules', len(provider_additions),
          'left for classification', len(ambiguous & providers), flush=True)

    # A last-label match is weaker than any explicit suffix, full name or
    # domestic CDN pattern. Keep the more specific names for that reason.
    if any('.' in h for h in tlds) or tlds & (cn | {'com', 'net', 'org', 'top', 'wang', 'cn',
                                                  'local', 'lan', 'internal', 'localhost', 'localdomain', 'arpa'}):
        raise ValueError('Unreviewed TLD')
    remote |= tlds
    # Only these international front doors override a domestic suffix.
    # Subdomains still use the original rule unless individually listed.
    if remote_full & cn != {'z.ai', 'codebuddy.ai', 'modelscope.ai'} or local_full & remote:
        raise ValueError('Unreviewed apex override')
    if (cn & remote or local_full & remote_full or len(cn) < 100000 or len(remote) < 23000 or
            cn & {'com', 'net', 'org', 'top', 'wang', 'google.com', 'github.com', 'cloudflare.com'}):
        raise ValueError('Conflicting or truncated domain tables')
    for h in cn | remote | local_full | remote_full | tls:
        checked_name(h)
    for h in policy['full-cn']:
        if h in remote_full or (h not in local_full and
                                  next((v for v in suffixes(h) if v in remote or v in cn), '') not in cn):
            raise ValueError(f'Lost domestic endpoint: {h}')
    for h in force | specific:
        first = next((v for v in suffixes(h) if v in remote or v in cn), '')
        if h in local_full or (first not in remote and h not in remote_full):
            raise ValueError(f'Lost priority route: {h}')
    return {'cn': sorted(cn), 'cn-full': sorted(local_full), 'cn-regex': sorted(names('cn', 'regexp')),
            'proxy': sorted(remote), 'proxy-full': sorted(remote_full), 'tls': sorted(compact(tls)),
            'tls-full': sorted(policy['tls-full'])}


def networks(ip):
    result = []
    for name, version, count, shortest in [('china-rir.txt', 4, 6000, 8), ('china-rir6.txt', 6, 3000, 16)]:
        items = [ipaddress.ip_network(line) for line in ip[name].splitlines()]
        if len(items) < count or any(n.version != version or not n.is_global or n.prefixlen < shortest for n in items):
            raise ValueError(name)
        result.extend(str(n) for n in ipaddress.collapse_addresses(items))
    return result


def main():
    args = argparse.ArgumentParser()
    args.add_argument('folder', type=Path, help='directory containing verified ZIP and CSV.gz snapshots')
    args.add_argument('--check', action='store_true', help='verify checked-in tables without writing')
    args.add_argument('--fetch', action='store_true', help='download missing pinned snapshots before compiling')
    options = args.parse_args()
    if options.fetch:
        fetch(options.folder)
    sources = {k: archive(options.folder, k) for k in ARCHIVES}
    policy = services()
    tables = compile_domains(sources['dlc'], sources['domains'], sources['models'], policy)
    tables['cidr'] = networks(sources['ip'])
    files = {ROOT / 'core/routes' / (key + '.txt'): ('\n'.join(rows) + '\n').encode('ascii')
             for key, rows in tables.items()}
    catalog = websites.ai_sites(sources['ai10'], sources['aicc'], sources['aicomp'], sources['aicheck'])
    extra = websites.harpd_sites(sources['harpd'])
    print('Harpd AI, agent and developer sites', len(extra), 'new candidates', len(extra - catalog))
    buzz = websites.buzz_sites(sources['buzz'])
    recent = websites.verified_hosts('agipicks-hosts.txt', websites.AGI_DIGEST)
    print('AIToolBuzz', len(buzz), 'AGIPicks', len(recent), 'distinct', len(buzz | recent))
    names, directory = websites.compile_web(options.folder, tables, catalog | extra, buzz | recent, policy['web'])
    files[ROOT / 'app/src/main/assets/sites.rainweb'] = names
    files[ROOT / 'core/routes/web.idx'] = directory
    notice = websites.NOTICE + f"""
Data: AGIPicks (https://agipicks.com/data/), CC BY 4.0.
https://agipicks.com/data/tools.json (2027-01-01)
Maintainer snapshot SHA256 {websites.AGI_DIGEST}
AIToolBuzz Dataset 2025 by Manish Devadiga, CC BY 4.0.
https://github.com/devadigax/aitoolbuzz-dataset
https://creativecommons.org/licenses/by/4.0/
Adapted by Rain: selected public HTTPS homepage hostnames, filtered and
deduplicated. No reviews, prices, tracking parameters or page content.

Official MCP Registry public metadata, CC0 1.0, UTC 2027-01-01.
https://registry.modelcontextprotocol.io/v0.1/servers
https://modelcontextprotocol.io/registry/terms-of-service (section 10)
https://creativecommons.org/publicdomain/zero/1.0/
Adapted by Rain: active HTTPS remote hosts matching their publisher namespace,
filtered and deduplicated. No packages, commands, remote paths or credentials.
Maintainer snapshot SHA256 {websites.MCP_DIGEST}

Data from Harpd (https://harpd.com/), CC BY 4.0
https://harpd.com/data/
Adapted by Rain: select verified product homepages and matching URLs
from AI, agent and developer indexes, then filter and deduplicate.
https://creativecommons.org/licenses/by/4.0/

AI Tools Dataset by TiorAI (https://tiorai.com/), CC BY 4.0
https://github.com/tioraicom/ai-tools-dataset
Free AI Tools Dataset by AutoVenture (https://autoventure.live), CC BY 4.0
https://github.com/autoventure-projects/ai-tools-dataset
Adapted by Rain: take HTTPS homepage hostnames, filter, deduplicate and
combine with other exact web origins. No reviews or product descriptions.
https://creativecommons.org/licenses/by/4.0/

AI directories: only public hostnames are used. Manual review samples also
include Nullgen AI domains (CC0 1.0, https://github.com/nullgen-inc/ai-blocklist
@ c08d81146d96e410fce5da491ce96a82b4add9ef) and Radius Method (MIT below).
No third-party blocking actions or scripts are included.

""" + '\n'.join(f'{repo} @ {rev}\n' for repo, rev, _ in ARCHIVES.values())
    for tag, src in sources.items():
        notice += '\n' + ARCHIVES[tag][0] + '\n\n' + src['LICENSE'].rstrip() + '\n'
    files[ROOT / 'app/src/main/assets/Routing-LICENSE.txt'] = notice.encode('utf-8')
    for path, data in files.items():
        if options.check:
            if path.read_bytes() != data:
                raise ValueError(f'Stale output: {path.name}')
        else:
            path.write_bytes(data)
        size = f'{len(data)} bytes' if path.suffix in ('.idx', '.rainweb') else len(data.splitlines())
        print(path.name, size, hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    main()
