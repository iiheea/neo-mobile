"""Extract hostname candidates from an offline AGIPicks tools.json."""
import argparse
from datetime import date, timedelta
import hashlib
import json
from pathlib import Path

import websites


def extract(data):
    tools = data['tools']
    if (data['license'] != 'CC-BY-4.0' or data['source'] != 'https://agipicks.com/data/'
            or data['file'] != 'https://agipicks.com/data/tools.json'
            or len(tools) != data['count'] or not tools):
        raise ValueError('Review AGIPicks source, license and schema')
    issued = date.fromisoformat(data['generatedAt'])
    urls = [row['website'] for row in tools if row['retired'] is None
            and row['status'] in ('live', 'unknown')
            and issued - timedelta(days=90) <= date.fromisoformat(row['verifiedAt']) <= issued]
    names = websites.homepages(urls)
    if not names:
        raise ValueError('Empty AGIPicks snapshot')
    return ''.join(name + '\n' for name in sorted(names)).encode('ascii')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('input', type=Path)
    parser.add_argument('candidate', type=Path)
    args = parser.parse_args()
    raw = extract(json.loads(args.input.read_bytes()))
    with args.candidate.open('xb') as handle:
        handle.write(raw)
    print(len(raw.splitlines()), hashlib.sha256(raw).hexdigest())
