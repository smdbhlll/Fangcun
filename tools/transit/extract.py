"""Extract ordered route members, WGS84 stop positions and selected POIs from OSM.

Requires osmium 4.4. The JSON output is temporary input to pack.py.
"""
import json
import re
import sys
from pathlib import Path

import osmium

RAIL = ('subway', 'light_rail', 'monorail', 'tram')
BUS = ('bus', 'trolleybus')


def records(path, kind, tags):
    return osmium.FileProcessor(str(path), kind).with_filter(osmium.filter.TagFilter(*tags))


def name(tags):
    return tags.get('name:zh-Hans') or tags.get('name:zh') or tags.get('name') or ''


def sequence(r):
    # PTv2 routes may include both the vehicle stop and its passenger platform.
    variants = []
    for role in ('stop', 'platform'):
        roles = {role, role + '_entry_only', role + '_exit_only', role + '（招呼站）'}
        if role == 'platform':
            roles.add('hail_and_ride')
        variants.append([m.ref for m in r.members if m.type == 'n' and
                         m.role in roles])
    return max(variants, key=len)


def beijing_landmarks(path):
    # These OSM landmarks are polygons, not nodes. Use their bounding-box centers.
    ways = {4974233, 24824550, 24827108, 29171402, 29201967, 29222967,
            152301551, 292809708, 366464114, 638156366, 1330709889}
    relations = {941596, 7469216, 8607825, 8758884, 8847697, 9260711}
    outlines = {}
    for rel in osmium.FileProcessor(str(path), osmium.osm.RELATION).with_filter(osmium.filter.IdFilter(relations)):
        for m in rel.members:
            if m.role == 'outer' and m.type == 'w':
                outlines[m.ref] = name(rel.tags)
    boundaries = {}
    for way in osmium.FileProcessor(str(path), osmium.osm.WAY).with_filter(osmium.filter.IdFilter(ways | outlines.keys())):
        label = outlines.get(way.id, name(way.tags))
        boundaries.setdefault(label, set()).update(n.ref for n in way.nodes)
    ids = set().union(*boundaries.values())
    nodes = {n.id: (n.location.lat, n.location.lon) for n in osmium.FileProcessor(str(path), osmium.osm.NODE)
             .with_filter(osmium.filter.IdFilter(ids))}
    for label, refs in boundaries.items():
        coords = zip(*(nodes[i] for i in refs if i in nodes))
        yield [label, *((min(values) + max(values)) / 2 for values in coords)]


def extract(path, beijing):
    modes = RAIL + BUS
    routes = []
    ids = set()
    for rel in records(path, osmium.osm.RELATION, [('route', mode) for mode in modes]):
        tags = rel.tags
        if tags.get('type') != 'route' or any(tags.get(t) == 'yes' for t in
                ('disused', 'abandoned', 'construction', 'proposed')):
            continue
        # Limit new bus routes so the nationwide index fits on low-memory devices.
        if not beijing and tags['route'] in BUS and not re.fullmatch(r'([1-9]|1[0-9]|20)(路)?', tags.get('ref', '')):
            continue
        stops = sequence(rel)
        if len(stops) < 2:
            continue
        routes.append(dict(id=rel.id, name=name(tags), mode=tags['route'],
                           ref=tags.get('ref', ''), network=tags.get('network', ''),
                           color=tags.get('colour', ''), stops=stops))
        ids.update(stops)

    stops = {}
    for node in osmium.FileProcessor(str(path), osmium.osm.NODE).with_filter(osmium.filter.IdFilter(ids)):
        if name(node.tags):
            stops[node.id] = [name(node.tags), node.location.lat, node.location.lon]

    cities, pois, gates = {}, [], []
    poi_tags = [('tourism', 'museum'), ('tourism', 'attraction'), ('tourism', 'zoo'),
                ('place', 'city'), ('place', 'square'), ('railway', 'station'),
                ('amenity', 'university'), ('leisure', 'park'), ('railway', 'subway_entrance')]
    for node in records(path, osmium.osm.NODE, poi_tags):
        if not beijing and node.tags.get('railway') == 'subway_entrance':
            ref = node.tags.get('ref', '').strip().removesuffix('口')
            if (re.fullmatch(r'[0-9A-Za-z]{1,5}', ref) and node.tags.get('access') not in ('no', 'private')
                    and node.tags.get('entrance') not in ('exit', 'emergency')
                    and node.tags.get('disused') != 'yes' and node.tags.get('construction') != 'yes'):
                gates.append([ref, node.location.lat, node.location.lon, name(node.tags)])
            continue
        label = name(node.tags)
        if not label:
            continue
        coord = [node.location.lat, node.location.lon]
        if node.tags.get('place') == 'city':
            cities.setdefault(label.removesuffix('市'), coord)
        elif node.tags.get('wikipedia') or node.tags.get('wikidata') or node.tags.get('tourism') == 'museum':
            if node.tags.get('railway') != 'station' or node.tags.get('station') not in RAIL:
                pois.append([label, *coord])
    if beijing:
        pois.extend(beijing_landmarks(path))
    print(f'{path}: {len(routes)} routes, {len(stops)}/{len(ids)} named stops, {len(pois)} POIs')
    return dict(routes=routes, stops=stops, cities=cities, pois=pois, gates=gates)


if __name__ == '__main__':
    pbf = Path(sys.argv[1])
    data = extract(pbf, '--beijing' in sys.argv)
    Path(sys.argv[2]).write_text(json.dumps(data, ensure_ascii=False), encoding='utf-8')
