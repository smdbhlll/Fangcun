"""Extract administrative areas as an intermediate GeoJSON lines file."""
import json
import sys

import osmium
import shapely
from opencc import OpenCC


def boundaries(path):
    admin = osmium.filter.TagFilter(('boundary', 'administrative'))
    levels = osmium.filter.TagFilter(*[('admin_level', str(i)) for i in (4, 5, 6)])
    areas = osmium.filter.EntityFilter(osmium.osm.AREA)
    data = osmium.FileProcessor(path).with_areas(admin, levels)
    formatter = osmium.geom.WKBFactory()
    converter = OpenCC('t2s')
    for area in data.with_filter(areas).with_filter(admin).with_filter(levels):
        tags = area.tags
        name = tags.get('name:zh-Hans') or tags.get('name:zh') or tags.get('name')
        if not name or area.from_way():
            continue
        geom = shapely.from_wkb(formatter.create_multipolygon(area))
        yield [int(tags['admin_level']), converter.convert(name), tags.get('ISO3166-2', ''),
               tags.get('ref:admin:CN', ''), json.loads(shapely.to_geojson(geom))]


if __name__ == '__main__':
    with open(sys.argv[2], 'w', encoding='utf-8') as out:
        for row in boundaries(sys.argv[1]):
            print(json.dumps(row, ensure_ascii=False, separators=(',', ':')), file=out)
