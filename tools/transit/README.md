# 离线交通数据

数据库使用 ODbL 1.0 许可，包含对 OpenStreetMap 数据的筛选、合并与处理。打包时保留以下文件，并在地图界面标注 © OpenStreetMap 贡献者。[停车场索引](../../app/src/main/assets/transit/parking.tsv) · [数据声明](../../app/src/main/assets/transit/NOTICE.txt) · [许可全文](https://opendatacommons.org/licenses/odbl/1-0/)

## 生成

在项目根目录用 Python 3.12 运行以下命令。Geofabrik 可能轮换历史提取包。更新数据时使用同一天的两个提取包，核对其 MD5 文件并同步更新声明和回归用例。

```sh
mkdir -p .work/transit
python3 -m venv .work/transit/env
.work/transit/env/bin/pip install osmium==4.4.0 opencc-python-reimplemented==0.1.7
curl -fL https://download.geofabrik.de/asia/china/china-261228.osm.pbf -o .work/transit/china.osm.pbf
curl -fL https://download.geofabrik.de/asia/china/beijing/beijing-261228.osm.pbf -o .work/transit/bj.osm.pbf
.work/transit/env/bin/python tools/transit/extract.py .work/transit/china.osm.pbf .work/transit/cn.json
.work/transit/env/bin/python tools/transit/extract.py .work/transit/bj.osm.pbf .work/transit/bj.json --beijing
.work/transit/env/bin/python tools/transit/pack.py .work/transit/bj.json .work/transit/cn.json app/src/main/assets/transit/network.tsv
```

本次使用的 Geofabrik 文件校验值如下。

| 文件 | MD5 |
| --- | --- |
| china-261228.osm.pbf | 9004add823b894c456ece274c907e52e |
| beijing-261228.osm.pbf | 08234bed776e9ec90dff97691d880035 |

停车场索引使用同一份全国提取包。运行以下命令生成按纬度排序的停车场经纬度和可选名称。经纬度乘 100,000 后取整。数据涵盖标为 amenity=parking 的节点和闭合道路区域，排除明确限制私人出入的点。区域坐标取外轮廓节点平均值。

```sh
.work/transit/env/bin/python tools/transit/parking.py .work/transit/china.osm.pbf app/src/main/assets/transit/parking.tsv
```

## 数据约定

`network.tsv` 为以制表符分列的 UTF-8 文本。每个城市内的站点按出现顺序从 0 编号。经纬度字段为 WGS84 十进制度乘 100,000 后取整。

| 标识 | 后续字段 |
| --- | --- |
| C | 城市、纬度、经度 |
| M / B | 轨交站或公交站的站名、纬度、经度、线路名列表、以逗号分隔的步行换乘站编号与距离米数对 |
| E | 出入口编号、纬度、经度、关联站点编号 |
| L / R / G | 线路名、RGB 色值、环线方向、以逗号分隔的有向站序。L 为绘图兼路由的轨交，R 为仅路由的轨交，G 为地面公交 |
| P | 地标名、纬度、经度 |

线路基于 OSM 的有向 route 关系。提取顺序采纳 stop 或 platform 中站数较多的一组。丢弃缺站名、缺节点、明确标为停用或在建的线路，并过滤部分限时快车、机场内部摆渡和非公共线路。轨交覆盖 53 个城市的部分线路，地面公交选取北京市内数字线路、部分快速公交和专线，其他城市选择市中心附近部分 1 至 20 路。出入口由带编号的 subway_entrance 与附近站点按距离关联，过滤距离过远或归属有歧义的点，可能存在误差。名称与覆盖均取决于 OSM 数据快照。

相同模式、同名站分别按轨交 450 米、公交 45 米阈值合并。连接距离上限为不同模式 380 米、同模式 240 米。步行连接与首末段均按直线估算，可能跨越街区、河流、闸机等障碍。每次乘车消耗一次扫描轮次，最多七次乘车。首末站各允许 1,400 米步行。时间模型为步行每秒 1.25 米，轨交每秒 13 米另计每站 45 秒，公交每秒 6 米另计每站 30 秒，轨交及公交候车分别按 3 和 6 分钟估算，每次换乘另计 2 分钟。实际站数、走法和班次请以运营方为准。
