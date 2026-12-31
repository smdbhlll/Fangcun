// Build the little-endian road graph read by CityGraph. Input is a sorted OSM PBF.
#include <osmium/io/pbf_input.hpp>
#include <osmium/visitor.hpp>
#include <osmium/handler.hpp>
#include <algorithm>
#include <array>
#include <cmath>
#include <fstream>
#include <iostream>
#include <string_view>
#include <unordered_map>
#include <vector>

using namespace std;
using Id = int64_t;
using Tags = osmium::TagList;

string_view tag(const Tags& t, const char* key, string_view fallback = {}) {
    auto value = t.get_value_by_key(key);
    return value ? value : fallback;
}

bool allows(string_view value, bool fallback) {
    if (value.empty()) return fallback;
    return value == "yes" || value == "permissive" || value == "designated" || value == "official";
}

// Apply access from the most specific mode outwards. Do not guess time windows.
int accessMask(const Tags& t, int defaults) {
    int mask = 0;
    auto all = tag(t, "access");
    auto vehicles = tag(t, "vehicle", all);
    auto cars = tag(t, "motorcar", tag(t, "motor_vehicle", vehicles));
    bool fixed = !t["access:conditional"] && !t["vehicle:conditional"];
    if (fixed && allows(cars, defaults & 1) && !t["motorcar:conditional"] && !t["motor_vehicle:conditional"]) mask |= 1;
    if (fixed && allows(tag(t, "bicycle", vehicles), defaults & 2) && !t["bicycle:conditional"]) mask |= 2;
    if (!t["access:conditional"] && allows(tag(t, "foot", all), defaults & 4) && !t["foot:conditional"]) mask |= 4;
    return mask;
}

struct Profile { int rank, car, bike, walk; };
const unordered_map<string_view, Profile> profiles = {
    {"motorway", {0, 95, 0, 0}}, {"trunk", {0, 70, 0, 0}},
    {"primary", {1, 45, 14, 5}}, {"secondary", {2, 38, 14, 5}}, {"tertiary", {3, 32, 15, 5}},
    {"unclassified", {4, 28, 14, 5}}, {"residential", {4, 22, 14, 5}}, {"living_street", {4, 10, 9, 5}},
    {"service", {4, 12, 10, 5}}, {"track", {5, 0, 9, 4}}, {"cycleway", {5, 0, 18, 0}},
    {"footway", {5, 0, 0, 5}}, {"path", {5, 0, 0, 4}}, {"pedestrian", {5, 0, 0, 5}},
    {"steps", {13, 0, 0, 3}}, {"corridor", {5, 0, 0, 5}}
};

int directions(string_view one, int fallback) {
    if (one.empty()) return fallback;
    if (one == "yes" || one == "true" || one == "1") return 1;
    if (one == "-1" || one == "reverse") return 2;
    if (one == "no" || one == "false" || one == "0") return 3;
    return 0;
}

array<int, 2> speeds(const Tags& t) {
    auto type = tag(t, "highway");
    bool link = type.ends_with("_link");
    if (link) type.remove_suffix(5);
    auto profile = profiles.find(type);
    if (profile == profiles.end() || tag(t, "area") == "yes" || t["construction"] || t["proposed"]) return {};
    auto [rank, car, bike, walk] = profile->second;
    int mask = accessMask(t, (car ? 1 : 0) | (bike ? 2 : 0) | (walk ? 4 : 0));
    // A public footway (access=yes) is still a footway. Require an explicit
    // mode override to expand the default classes permitted on a path.
    if (!car && !t["motorcar"] && !t["motor_vehicle"]) mask &= ~1;
    if (!bike && !t["bicycle"]) mask &= ~2;
    if (!walk && !t["foot"]) mask &= ~4;
    if (type == "motorway" || tag(t, "motorroad") == "yes") mask &= 1;
    if (type == "steps" || type == "corridor") mask &= 4;
    if (!t["foot"] && (tag(t, "sidewalk") == "separate" || tag(t, "sidewalk") == "no")) mask &= ~4;
    if (t["oneway:conditional"]) mask &= 4;
    int limit = atoi(t.get_value_by_key("maxspeed", "0"));
    car = car ? car : 10;
    if (link) car = min(car, 35);
    if (limit > 0) car = min(car, limit);
    int one = directions(tag(t, "oneway"), type == "motorway" || tag(t, "junction") == "roundabout" ? 1 : 3);
    int motor = directions(tag(t, "oneway:motorcar", tag(t, "oneway:motor_vehicle")), one);
    int cycle = directions(tag(t, "oneway:bicycle"), tag(t, "cycleway").starts_with("opposite") ? 3 : one);
    int foot = directions(tag(t, "oneway:foot"), type == "steps" ? one : 3);
    if (tag(t, "conveying") == "forward") foot &= 1;
    if (tag(t, "conveying") == "backward") foot &= 2;
    array<int, 2> result{};
    for (int i = 0; i < 2; ++i) {
        int bit = 1 << i;
        auto vehicle = tag(t, i ? "vehicle:backward" : "vehicle:forward");
        auto driving = tag(t, i ? "motor_vehicle:backward" : "motor_vehicle:forward", vehicle);
        if ((mask & 1) && (motor & bit) && allows(tag(t, i ? "motorcar:backward" : "motorcar:forward", driving), true)) result[i] |= car;
        if ((mask & 2) && (cycle & bit) && allows(tag(t, i ? "bicycle:backward" : "bicycle:forward", vehicle), true)) result[i] |= (bike ? bike : 10) << 8;
        if ((mask & 4) && (foot & bit) && allows(tag(t, i ? "foot:backward" : "foot:forward"), true)) result[i] |= (walk ? walk : 4) << 16;
    }
    if (result[0] || result[1]) for (int& s : result) s |= rank << 24;
    return result;
}

struct Node { Id id; int lat, lon; };
struct Segment { int a, b, name; array<int, 2> flags; Id way; };
struct Restriction { Id from, via, to; int mask; bool only; };
struct City {
    int id, south, west, north, east;
    string name;
    vector<Segment> segments;
    bool contains(const Node& p) const {
        return p.lat/100000 >= south && p.lat/100000 <= north && p.lon/100000 >= west && p.lon/100000 <= east;
    }
};

struct Extract : osmium::handler::Handler {
    vector<City> cities;
    vector<Node> points;
    unordered_map<Id, int> barriers;
    vector<Restriction> turns;
    unordered_map<string, int> streets;
    vector<string> names;
    // Coarse spatial index to avoid testing every city on every OSM node.
    vector<int> cells[90][180];
    int originalSize = 0;

    void node(const osmium::Node& n) {
        Node p{n.id(), n.location().y(), n.location().x()};
        if (p.lat < 0 || p.lon < 0 || p.lat >= 900000000 || p.lon >= 1800000000) return;
        for (int city : cells[p.lat/10000000][p.lon/10000000]) {
            if (!cities[city].contains(p)) continue;
            points.push_back(p);
            auto& t = n.tags();
            auto b = tag(t, "barrier");
            int defaults = 7;
            if (b == "bollard" || b == "block" || b == "bus_trap" || b == "gate" || b == "lift_gate") defaults = 6;
            if (b == "fence" || b == "wall" || b == "yes") defaults = 0;
            if (b == "cycle_barrier" || b == "stile" || b == "turnstile") defaults = 4;
            int mask = 7 ^ accessMask(t, defaults);
            if (mask) barriers[n.id()] = mask;
            break;
        }
    }

    int findNode(Id id) const {
        auto last = points.begin() + originalSize;
        auto it = lower_bound(points.begin(), last, id, [](const Node& p, Id value){ return p.id < value; });
        return it != last && it->id == id ? int(it - points.begin()) : -1;
    }

    void way(const osmium::Way& w) {
        auto& t = w.tags();
        if (!t["highway"]) return;
        auto flags = speeds(t);
        if (!flags[0] && !flags[1]) return;
        if (!originalSize) originalSize = int(points.size());
        int prev = -1, name = -1;
        for (auto& ref : w.nodes()) {
            int a = prev, b = prev = findNode(ref.ref());
            if (a < 0 || b < 0 || a == b) continue;
            auto p = points[a], q = points[b];
            if (name < 0) {
                string street(tag(t, "name:zh", tag(t, "name", tag(t, "ref"))));
                auto [it, added] = streets.emplace(street, names.size());
                name = it->second;
                if (added) names.push_back(street);
            }
            int count = max(1, int(ceil(hypot(q.lat-p.lat, q.lon-p.lon) / 17500.0)));
            for (int i = 1; i <= count; ++i) {
                int dest = b;
                if (i < count) {
                    dest = int(points.size());
                    points.push_back({-Id(dest), p.lat + int(int64_t(q.lat-p.lat)*i/count), p.lon + int(int64_t(q.lon-p.lon)*i/count)});
                }
                for (int index : cells[p.lat/10000000][p.lon/10000000]) {
                    auto& city = cities[index];
                    if (city.contains(p) && city.contains(q)) city.segments.push_back({a, dest, name, flags, w.id()});
                }
                a = dest;
            }
        }
    }

    void relation(const osmium::Relation& r) {
        auto& t = r.tags();
        if (tag(t, "type") != "restriction") return;
        Restriction rule{};
        for (auto& m : r.members()) {
            string_view role = m.role();
            if (role == "via" && m.type() == osmium::item_type::node) rule.via = m.ref();
            if (role == "from") rule.from = m.ref();
            if (role == "to") rule.to = m.ref();
        }
        if (!rule.from || !rule.via || !rule.to) return;
        auto except = tag(t, "except");
        auto add = [&](string_view value, int mask) {
            if (!value.starts_with("only_") && !value.starts_with("no_")) return;
            rule.only = value.starts_with("only_");
            rule.mask = mask;
            turns.push_back(rule);
        };
        if (except.find("motorcar") == string_view::npos && except.find("motor_vehicle") == string_view::npos)
            add(tag(t, "restriction:motorcar", tag(t, "restriction:motor_vehicle", tag(t, "restriction"))), 1);
        if (except.find("bicycle") == string_view::npos) add(tag(t, "restriction:bicycle", tag(t, "restriction")), 2);
    }

    void write(City& c, string dir);
};

void Extract::write(City& c, string dir) {
    int rows = c.north-c.south+1, cols = c.east-c.west+1;
    vector<int> grid(rows*cols+1), ids;
    auto cell = [&](int id) {
        return (points[id].lat/100000-c.south)*cols + points[id].lon/100000-c.west;
    };
    unordered_map<int, int> local;
    for (auto& s : c.segments) for (int i : {s.a, s.b}) {
        if (local.emplace(i, 0).second) ++grid[cell(i)+1];
    }
    for (size_t i = 1; i < grid.size(); ++i) grid[i] += grid[i-1];
    ids.resize(local.size());
    auto next = grid;
    for (auto& s : c.segments) for (int i : {s.a, s.b}) {
        if (!local.at(i)) {
            int index = next[cell(i)]++;
            ids[index] = i;
            local[i] = index+1;
        }
    }
    vector<int> first(ids.size()+1);
    for (auto& s : c.segments) {
        ++first[local.at(s.a)];
        ++first[local.at(s.b)];
    }
    for (size_t i = 1; i < first.size(); ++i) first[i] += first[i-1];
    next = first;
    vector<array<int, 4>> edges(first.back());
    vector<Id> ways(edges.size());
    string pool;
    unordered_map<int, int> offsets;
    for (auto& s : c.segments) {
        auto [it, added] = offsets.emplace(s.name, pool.size());
        if (added) pool += names[s.name] + '\0';
        int a = local.at(s.a)-1, b = local.at(s.b)-1;
        int e = next[a]++, f = next[b]++;
        edges[e] = {b, f, it->second, s.flags[0]};
        edges[f] = {a, e, it->second, s.flags[1]};
        ways[e] = ways[f] = s.way;
    }
    vector<array<int, 3>> blocked;
    auto forbid = [&](Id via, int mask, auto matches) {
        auto it = local.find(findNode(via));
        if (it == local.end()) return;
        int node = it->second-1;
        for (int i = first[node]; i < first[node+1]; ++i) {
            for (int j = first[node]; j < first[node+1]; ++j) {
                if (matches(i, j)) blocked.push_back({edges[i][1], j, mask});
            }
        }
    };
    for (auto& [id, mask] : barriers) forbid(id, mask, [](int i, int j){ return i != j; });
    for (auto& r : turns) forbid(r.via, r.mask, [&](int i, int j) {
        if (ways[i] != r.from) return false;
        bool target = ways[j] == r.to && (r.from != r.to || i == j);
        return target != r.only;
    });
    sort(blocked.begin(), blocked.end());
    cerr << c.name << " nodes " << ids.size() << " edges " << edges.size() << " restrictions " << blocked.size() << endl;
    if (ids.empty()) throw runtime_error("Empty graph");
    ofstream out(dir + "/roads-" + to_string(c.id) + ".fcm", ios::binary);
    out.exceptions(ios::failbit | ios::badbit);
    auto emit = [&](const auto& data) {
        out.write(reinterpret_cast<const char*>(data.data()), data.size()*sizeof(data[0]));
    };
    emit(array<int, 8>{0x314d4346, int(ids.size()), int(edges.size()), int(blocked.size()), c.south, c.west, rows, cols});
    emit(grid);
    for (size_t i = 0; i < ids.size(); ++i) {
        auto& p = points[ids[i]];
        emit(array<int, 3>{p.lat, p.lon, first[i]});
    }
    emit(array<int, 3>{0, 0, first.back()});
    emit(edges);
    emit(blocked);
    emit(pool);
    out.close();
}

int main(int argc, char** argv) {
    if (argc != 4) throw runtime_error("Usage: pack bounds.tsv input.osm.pbf output_dir");
    ifstream bounds(argv[1]);
    Extract data;
    City c;
    double lat, lon;
    while (bounds >> c.id >> c.name >> c.south >> c.west >> c.north >> c.east >> lat >> lon) {
        for (int y = c.south/100; y <= c.north/100; ++y)
            for (int x = c.west/100; x <= c.east/100; ++x) data.cells[y][x].push_back(data.cities.size());
        data.cities.push_back(c);
    }
    if (data.cities.empty()) throw runtime_error("Missing bounds");
    osmium::io::Reader reader{argv[2]};
    osmium::apply(reader, data);
    reader.close();
    for (auto& city : data.cities) {
        data.write(city, argv[3]);
        vector<Segment>().swap(city.segments);
    }
}
