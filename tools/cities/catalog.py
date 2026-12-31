"""Compress each map separately and write the APK's pinned size and SHA-256 catalog."""
from concurrent.futures import ThreadPoolExecutor
import gzip
import hashlib
from pathlib import Path
import sys

folder = Path(sys.argv[1])


def pack(line):
    key, name, *bounds, lat, lon = line.split()
    raw = folder / f'roads-{key}.fcm'
    archive = folder / (raw.name + '.gz')
    digest = hashlib.sha256()
    with raw.open('rb') as source, gzip.GzipFile(archive, 'wb', compresslevel=6, mtime=0) as out:
        while block := source.read(1024 * 1024):
            digest.update(block)
            out.write(block)
    return '\t'.join([key, name, lat, lon, str(raw.stat().st_size), str(archive.stat().st_size), digest.hexdigest()])


with ThreadPoolExecutor(max_workers=4) as pool:
    cities = Path(__file__).with_name('bounds.tsv').read_text().splitlines()
    catalog = list(pool.map(pack, cities))
    Path(sys.argv[2]).write_text('\n'.join(catalog) + '\n')
