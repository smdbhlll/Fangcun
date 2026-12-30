"""Build a compact admin index from OSM areas for on-device search ranking."""
import json
import struct
import sys
from pathlib import Path

import shapely
from shapely.geometry import shape


def load(path):
    levels = {4: [], 5: [], 6: []}
    with open(path, encoding='utf-8') as rows:
        for row in rows:
            level, name, iso, code, raw = json.loads(row)
            if level == 4 and not iso.startswith('CN-') and name != '香港':
                continue
            geom = shape(raw)
            if not geom.is_empty:
                levels[level].append((name, geom))
    return levels


def containers(level):
    names, polygons = zip(*level)
    tree = shapely.STRtree(polygons)

    def find(point):
        hits = tree.query(point, predicate='within')
        return names[hits[0]] if len(hits) else ''

    return find


def regions(levels):
    province = containers(levels[4])
    prefecture = containers(levels[5])
    for level in (6, 5):
        for name, geometry in levels[level]:
            anchor = geometry.representative_point()
            prov = province(anchor)
            direct = prov.endswith(('市', '特别行政区')) or prov == '香港'
            city = prov.removesuffix('特别行政区') if direct else prefecture(anchor)
            district = name if level == 6 else ''
            # Several coastal province/city relations cross the Geofabrik clip.
            if not prov:
                if name in ('思明区','海沧区','湖里区','集美区','同安区','翔安区'):
                    city = '厦门市'
                if name in ('鼓楼区','台江区','仓山区','马尾区','晋安区','长乐区','闽侯县','福清市'):
                    city = '福州市'
                if city in ('漳州市','福州市','厦门市','莆田市','泉州市','南平市','三明市','宁德市','龙岩市'):
                    prov = '福建省'
                elif city in ('三亚市','海口市','儋州市','三沙市'):
                    prov = '海南省'
                elif city in ('拉萨市','昌都市','山南市','日喀则市','那曲市','林芝市','阿里地区'):
                    prov = '西藏自治区'
                elif name.endswith('堂区') or city in ('路环', '氹仔'):
                    prov = city = '澳门'
                else:
                    continue
            if not city and district.endswith('市'):
                city, district = district, ''
            yield prov, city, district, geometry, level


def encode(prov, city, district, geometry, level):
    # Use smaller tolerances for urban districts. Only emit nontrivial islands.
    tolerance = .002 if geometry.area < .025 else (.009 if geometry.area < .2 else .02)
    simple = geometry.simplify(tolerance, preserve_topology=False)
    fields = '\t'.join([prov, city, district]).encode()
    for polygon in shapely.get_parts(simple):
        if polygon.area < .00003:
            continue
        rings = []
        for ring in [polygon.exterior, *polygon.interiors]:
            points = [(round(x * 2500), round(y * 2500)) for x, y in ring.coords[:-1]]
            if len(set(points)) >= 3:
                rings.append(points)
        if not rings:
            continue
        x, y = rings[0][0]
        yield struct.pack('>H', len(fields)) + fields + struct.pack('>iiH', x, y, len(rings))
        for ring in rings:
            yield struct.pack('>H', len(ring))
            for nx, ny in ring:
                for delta in (nx-x, ny-y):
                    if -127 <= delta < 128:
                        yield struct.pack('>b', delta)
                    else:
                        yield struct.pack('>bh', -128, delta)
                x, y = nx, ny


if __name__ == '__main__':
    areas = load(sys.argv[1])
    print({level: len(rows) for level, rows in areas.items()})
    with Path(sys.argv[2]).open('wb') as out:
        for region in regions(areas):
            for chunk in encode(*region):
                out.write(chunk)
        out.write(b'\x00\x00')
