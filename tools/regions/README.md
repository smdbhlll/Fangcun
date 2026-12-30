# 方寸行政区搜索索引

索引使用与交通数据同一天的 Geofabrik China 提取包。数据版权归 OpenStreetMap 贡献者所有，按 ODbL 1.0 分发。构建 APK 时保留 regions.bin 与 NOTICE.txt。[数据声明](../../app/src/main/assets/transit/NOTICE.txt) · [提取包和校验值](../transit/README.md)

## 生成

按交通数据库的生成说明准备 Python 3.12 环境和 china.osm.pbf，在项目根目录运行以下命令。

```sh
mkdir -p .work/nearby
.work/transit/env/bin/pip install shapely==2.2.0
.work/transit/env/bin/python tools/regions/extract.py .work/transit/china.osm.pbf .work/nearby/regions.jsonl
.work/transit/env/bin/python tools/regions/pack.py .work/nearby/regions.jsonl app/src/main/assets/transit/regions.bin
```

## 排序与精度

从 OSM 行政边界的层级 4、5、6 查找省、市、区县。用区县内部点推断父级，直辖市和特别行政区按市级处理。对部分受海岸裁剪影响的行政区，按已知市区归属补足父级名称。索引通过简化边界、缩放经纬度和差分编码控制体积，运行时按经纬度网格查找候选多边形并进行点包含判断。

有新鲜定位时优先参考当前位置，缺少定位时参考地图中心。地点结果按同区县、同市、同省和其他地区分组，同一级依直线距离排列。空查询的附近站点直接按距离排列。行政区名用于搜索排序与辅助展示，边界附近可能出现偏差，缺少数据时仅显示可判断的层级。在线结果优先使用服务提供商给出的行政归属。
