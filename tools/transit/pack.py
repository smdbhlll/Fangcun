"""Build the ODbL transit asset. See README.md for the exact inputs and format."""
import json
import math
import re
import sys
from collections import defaultdict
from pathlib import Path

from opencc import OpenCC

SIMPLIFY = OpenCC('t2s')

CITY_NAMES = '''北京 上海 广州 深圳 成都 杭州 重庆 南京 武汉 西安 苏州 天津 青岛 郑州 沈阳 长沙
大连 昆明 哈尔滨 长春 无锡 宁波 南昌 合肥 南宁 厦门 福州 济南 佛山 东莞 石家庄 贵阳 南通
乌鲁木齐 徐州 兰州 洛阳 太原 常州 呼和浩特 芜湖 绍兴 温州 金华 台州 滁州 淮安
许昌 清远 三亚 天水 香港 澳门'''.split()


def distance(a, b):
    dx = (a[1] - b[1]) * math.cos(math.radians((a[0] + b[0]) / 2))
    return round(111195 * math.hypot(dx, a[0] - b[0]))


def label(route):
    ref = route['ref']
    name = re.split('[:：]', route['name'])[0].strip()
    if route['mode'] in ('bus', 'trolleybus'):
        if not re.fullmatch(r'(专|BRT)?\d{1,3}(快|区)?[内外]?', ref):
            return ''
        if name.startswith('Bus ') or '路' not in name and not ref.startswith('BRT'):
            return re.sub(r'(\d+)', r'\1路', ref).replace('区', '区间').replace('快', '快车')
        return name
    # Without a timetable, skip limited-stop trains, airport airside systems,
    # private lines, demonstrations and sightseeing cable cars.
    if re.search('大站|特快|直达|直快|快速|号线快|捷运系统|捷運系統|APM T|机场APM|缆车|示范|华为', name):
        return ''
    if route['network'] == '北京地铁' and ref in ('4S', '1E'):
        return ''  # Full through services have separate relations.
    if route['network'] == '輕鐵 Light Rail':
        return f'轻铁{ref}线'
    if route['network'] in ('港鐵 MTR', '澳門輕軌 Metro Ligeiro de Macau'):
        return SIMPLIFY.convert(re.split('[（(]', name)[0].strip()).removeprefix('港铁')
    if '有轨' in name and '亦庄' not in name:
        tram = re.search(r'(海珠|黄埔|南海|河西|麒麟)?有轨(?:电车)?(\d+号线)?', name)
        suffix = tram.group(2) or (ref + '号线' if ref.isdigit() else '')
        return (tram.group(1) or '') + '有轨电车' + suffix
    if ref == '金义':
        return '金义线'
    for unique in ('昌平线', '亦庄T1线', '光谷空轨旅游线', '郑许线', '义东线', '坪山云巴1号线',
                   '璧山云巴1号线', '滨海快线', '城郊线'):
        if unique in name:
            return unique
    if ref == 'Maglev':
        return '磁浮快线'
    if name.lower() == 'line 4':
        return '4号线'
    if '二号线' in name:
        return '2号线'
    match = re.search(r'([A-Z]?\d+(?:[-&]\d+)?号线(?:(?:国博|空港)?支线|直通车)?|[A-Z]\d+线)', name)
    if match:
        return match.group(1)
    if ref.isdigit():
        return f'{ref}号线'
    return re.sub(r'^.*?(?:轨道交通|地铁|磁悬浮|轻轨|有轨电车)\s*', '', name)


class Network:
    def __init__(self, center):
        self.center = center
        self.stops = []
        self.services = []
        self.pois = []
        self.gates = []
        self.by_name = defaultdict(list)

    def station(self, mode, stop, line):
        raw, lat, lon = stop
        name = re.sub(r'[（(]\d+号线[）)]$', '', raw.strip())
        threshold = 450 if mode == 'M' else 45
        for i in self.by_name[mode, name]:
            if distance(self.stops[i][2], (lat, lon)) <= threshold:
                self.stops[i][3].add(line)
                return i
        i = len(self.stops)
        self.by_name[mode, name].append(i)
        self.stops.append((mode, name, (lat, lon), {line}))
        return i

    def add(self, route, title, nodes):
        bus = route['mode'] in ('bus', 'trolleybus')
        mode = 'B' if bus else 'M'
        color = route['color'].lstrip('#')
        if not re.fullmatch('[0-9A-Fa-f]{6}', color):
            color = '0D9488' if bus else '3169DB'
        ids = []
        for stop in nodes:
            idx = self.station(mode, stop, title)
            if not ids or idx != ids[-1]:
                ids.append(idx)
        if len(ids) < 2:
            return
        loop = ''
        if not bus and ids[0] == ids[-1]:
            sides = ('内环', '外环', '顺时针', '逆时针', '内圈', '外圈')
            loop = next((side for side in sides if side in route['name']), '环线')
        self.services.append((mode, title, color, loop, tuple(ids)))

    def transfers(self):
        # Index by geographic cells to limit comparisons to local neighbours.
        grid = defaultdict(list)
        walks = [[] for _ in self.stops]
        for i, (mode, _, point, _) in enumerate(self.stops):
            row, col = (int(v * 160) for v in point)
            for y in range(row - 1, row + 2):
                for x in range(col - 1, col + 2):
                    for j in grid.get((y, x), ()):
                        other = self.stops[j]
                        d = distance(point, other[2])
                        if d <= (380 if mode != other[0] else 240):
                            walks[i].extend((j, d))
                            walks[j].extend((i, d))
            grid[row, col].append(i)
        return walks

    def write(self, city, output):
        def row(*args):
            print('\t'.join(map(str, args)).rstrip(), file=output)

        def coords(point):
            return [round(v * 100000) for v in point]

        def numbers(ids):
            return ','.join(map(str, ids))

        row('C', city, *coords(self.center))
        for (mode, name, point, lines), walks in zip(self.stops, self.transfers()):
            detail = '、'.join(sorted(lines, key=lambda s: (len(s), s)))
            row(mode, name, *coords(point), detail, numbers(walks))
        for idx, ref, point in sorted(self.gates):
            row('E', ref, *coords(point), idx)
        seen = set()
        drawn = set()
        regular = defaultdict(list)
        for mode, name, color, loop, ids in sorted(self.services, key=lambda s: -len(s[-1])):
            if (name, ids) in seen:
                continue
            draw = False
            if mode == 'M':
                # Some special departures omit intermediate stops but share the
                # same OSM title and termini. Keep the longest ordered sequence.
                key = (name, ids[0], ids[-1])
                if not loop and any(set(ids) < service for service in regular[key]):
                    continue
                regular[key].append(set(ids))
                edges = {(name, min(a, b), max(a, b)) for a, b in zip(ids, ids[1:])}
                draw = bool(edges - drawn)
                drawn.update(edges)
            seen.add((name, ids))
            row('L' if draw else 'R' if mode == 'M' else 'G', name, color, loop, numbers(ids))
        for name, lat, lon in self.pois:
            row('P', name, *coords((lat, lon)))
        print(city, len(self.stops), 'stations,', len(seen), 'directions,', len(self.pois), 'POIs')


def build(beijing, china, output):
    centers = {**china['cities'], **beijing['cities']}
    networks = {city: Network(centers[city]) for city in CITY_NAMES if city in centers}

    def nearest(point):
        return min(networks, key=lambda c: distance(point, networks[c].center))

    stops = {int(k): v for k, v in {**beijing['stops'], **china['stops']}.items()}
    buses = [r for r in beijing['routes'] if r['mode'] in ('bus', 'trolleybus')]
    rail = [r for r in china['routes'] if r['mode'] not in ('bus', 'trolleybus')]
    local_ids = {r['id'] for r in buses}
    regional = [r for r in china['routes'] if r['mode'] in ('bus', 'trolleybus') and r['id'] not in local_ids]
    regional_ids = {r['id'] for r in regional}
    for route in rail + buses + regional:
        if route['mode'] == 'tram' and route['ref'] != '西郊' and '亦庄' not in route['name']:
            continue
        title = label(route)
        if not title or not all(i in stops for i in route['stops']):
            continue
        nodes = [stops[i] for i in route['stops']]
        if route['mode'] in ('bus', 'trolleybus'):
            if route['id'] in regional_ids:
                point = nodes[len(nodes) // 2][1:]
                city = nearest(point)
                if city in ('北京', '香港', '澳门') or distance(networks[city].center, point) > 25000:
                    continue
                if not networks[city].services or any(distance(a[1:], b[1:]) > 6500 for a, b in zip(nodes, nodes[1:])):
                    continue
                title = route['ref'].removesuffix('路') + '路'
            else:
                city = '北京'
        else:
            hint = route['network'] or route['name']
            if hint in ('港鐵 MTR', '輕鐵 Light Rail'):
                city = '香港'
            elif hint == '澳門輕軌 Metro Ligeiro de Macau':
                city = '澳门'
            else:
                city = next((c for c in networks if hint.startswith(c)), None) or nearest(nodes[len(nodes) // 2][1:])
            if city in ('香港', '澳门'):
                nodes = [(SIMPLIFY.convert(label), lat, lon) for label, lat, lon in nodes]
            if distance(networks[city].center, nodes[len(nodes) // 2][1:]) > 120000:
                continue
        networks[city].add(route, title, nodes)

    networks = {city: n for city, n in networks.items() if n.services}
    # Rail stations can be hundreds of metres apart. Drop ambiguous entrances
    # instead of guiding passengers to a neighbouring station.
    cells = defaultdict(list)
    for network in networks.values():
        for idx, (mode, name, coord, _) in enumerate(network.stops):
            if mode == 'M':
                cells[int(coord[0] * 100), int(coord[1] * 100)].append((network, idx, name, coord))
    for ref, lat, lon, name in china['gates']:
        candidates = []
        y, x = int(lat * 100), int(lon * 100)
        for row in range(y - 1, y + 2):
            for col in range(x - 1, x + 2):
                for network, idx, station, coord in cells.get((row, col), ()):
                    gap = distance(coord, (lat, lon))
                    if gap < 420:
                        candidates.append((gap, network, idx, station))
        candidates.sort(key=lambda c: c[0])
        if not candidates:
            continue
        gap, network, idx, station = candidates[0]
        if station not in name and (gap > 300 or len(candidates) > 1 and candidates[1][0] - gap < 80):
            continue
        network.gates.append((idx, ref, (lat, lon)))
    for poi in beijing['pois'] + china['pois']:
        name = poi[0]
        if not re.search(r'博物|大学|机场|遗址|公园|天坛|天安门|故居|纪念馆|剧院|欢乐谷|颐和园|长城|午门|体育场|动物园', name):
            continue
        network = networks[nearest(poi[1:])]
        if distance(poi[1:], network.center) <= 60000 and poi not in network.pois:
            network.pois.append(poi)
    with output.open('w', encoding='utf-8', newline='\n') as out:
        for city, network in networks.items():
            network.write(city, out)


if __name__ == '__main__':
    bj = json.loads(Path(sys.argv[1]).read_text(encoding='utf-8'))
    cn = json.loads(Path(sys.argv[2]).read_text(encoding='utf-8'))
    build(bj, cn, Path(sys.argv[3]))
