"""Pack approximate public car park positions from the same China OSM snapshot."""
import sys
from pathlib import Path

import osmium

from extract import name, records


def parking(path):
    for item in records(path, osmium.osm.WAY | osmium.osm.NODE, [('amenity', 'parking')]):
        tags = item.tags
        if tags.get('access') not in (None, 'yes', 'public', 'customers', 'permissive'):
            continue
        if tags.get('motor_vehicle') == 'no' or tags.get('parking') in ('lane', 'street_side'):
            continue
        label = name(tags).strip().replace('\t', ' ').replace('\n', ' ')
        if any(s in label for s in ('非机动车', '自行车', '摩托车', '私家', '内部专用')):
            continue
        if item.is_node():
            yield label, item.location.lat, item.location.lon
        elif item.is_closed() and len(item.nodes) >= 4:
            yield label, [n.ref for n in item.nodes][:-1], None


def pack(source, output):
    entries = list(parking(source))
    ids = {i for _, refs, lon in entries if lon is None for i in refs}
    coords = {n.id: (n.location.lat, n.location.lon) for n in osmium.FileProcessor(source, osmium.osm.NODE)
              .with_filter(osmium.filter.IdFilter(ids))}
    result = set()
    for label, lat, lon in entries:
        if lon is None:
            if not all(i in coords for i in lat):
                continue
            lat, lon = (sum(axis) / len(axis) for axis in zip(*(coords[i] for i in lat)))
        result.add((round(lat * 100000), round(lon * 100000), label))
    with output.open('w', encoding='utf-8') as out:
        for lat, lon, label in sorted(result):
            print(lat, lon, label or "停车场", sep='\t', file=out)
    print(len(result), 'parking locations')


if __name__ == '__main__':
    pack(sys.argv[1], Path(sys.argv[2]))
