# 方寸城市离线路网

数据来自 © OpenStreetMap 贡献者，按 [ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/) 提供。每个压缩包是独立的道路数据库。应用内的城市目录包含文件大小、解压后大小及解压后文件的 SHA-256。下载和文件导入均先校验，再切换当前地图。

[城市包下载页](https://github.com/smdbhlll/Fangcun/releases/tag/maps-2026-12-30)提供 53 座城市的道路。文件名为 `roads-序号.fcm.gz`，序号见 [bounds.tsv](bounds.tsv) 第一列。其余列依次是城市、南西北东边界（百分之一度）、中心纬度和经度。范围按行政区索引估算为矩形，包含部分周边城镇，边缘可能缺路。支持同时保留多个城市，每次使用一个城市包。

## 生成

在小端 Linux 主机上安装 g++、libosmium2-dev、libprotozero-dev、libboost-dev、zlib1g-dev 和 Python 3。使用按对象类型和 ID 排序的 Geofabrik 提取包，在仓库根目录执行以下命令。

```sh
mkdir -p .work/packs
curl -fL https://download.geofabrik.de/asia/china/beijing/beijing-261230.osm.pbf -o .work/beijing.pbf
curl -fL https://download.geofabrik.de/asia/china/china-261230.osm.pbf -o .work/china.pbf
md5sum -c <<'EOF'
efc3962374c4c2ce3146497b6bb6c35e  .work/beijing.pbf
cc72dec4bb9c1cf27ff79338f039b394  .work/china.pbf
EOF
g++ -std=c++20 -O3 tools/cities/pack.cpp -lz -pthread -o .work/pack
head -1 tools/cities/bounds.tsv > .work/bj.tsv
tail -n +2 tools/cities/bounds.tsv > .work/cn.tsv
.work/pack .work/bj.tsv .work/beijing.pbf .work/packs
.work/pack .work/cn.tsv .work/china.pbf .work/packs
python3 tools/cities/catalog.py .work/packs app/src/main/assets/cities.tsv
```

更新快照时同步调整 CityMaps.kt 中的日期，发布对应的压缩包及数据声明。历史快照可用性取决于 Geofabrik。

## 算路范围

按 OSM 节点编号连接道路，按道路类型、通行标签、单行方向和部分节点障碍筛选。限转支持常见的单一途经节点关系。复杂多路段限转、临时管制、实时路况与车辆个体限行仍需结合现场判断。自行车路线仅采用可骑行路段。步行路线支持避开楼梯。道路名和建议转向由路段几何与标签生成。

二进制文件依次存放版本和计数、0.01 度网格索引、节点和出边起始位置、有向边、按入边排列的禁转记录及 UTF-8 路名。超过约 195 米的路段会分段，绘制和选点时可按附近网格检索。
