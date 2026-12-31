# 方寸

**轻量、原生、开箱即用的 Android 地图与导航应用**

支持 **驾车 · 骑行/电动车 · 步行 · 公交地铁** 四种出行方式。内置 **Rust + Vulkan** 自研地图引擎与全国离线轨交/公交数据库，**不配 Key 即可直接使用**；同时也支持填入你自己的高德、百度或腾讯密钥，自由切换各家矢量底图、实时路况与在线规划。

> **系统要求**：Android 8.0+（手机与平板） · **技术栈**：Kotlin + 原生 View + Rust / Vulkan 1.0 · **协议**：MIT-NC（代码） / ODbL 1.0（离线数据）

---

## 界面预览

| 首页浏览与收藏标注 | 路线规划与方案对比 | 驾车导航与车道引导 | 深色模式与北斗卫星检测 |
| :---: | :---: | :---: | :---: |
| <img src="docs/images/preview-home.png" width="210" alt="首页浏览与收藏标注" /> | <img src="docs/images/preview-plan.png" width="210" alt="路线规划与方案对比" /> | <img src="docs/images/preview-ride.png" width="210" alt="驾车导航与车道引导" /> | <img src="docs/images/preview-dark.png" width="210" alt="深色模式与北斗卫星检测" /> |

---

## 快速导航

- [界面预览](#界面预览)
- [一图看懂：内置模式 vs 接入第三方地图](#一图看懂内置模式-vs-接入第三方地图)
- [核心功能](#核心功能)
- [配置第三方地图 Key（可选）](#配置第三方地图-key可选)
- [离线数据与服务说明](#离线数据与服务说明)
- [技术细节与使用边界](#技术细节与使用边界)
- [从源码构建](#从源码构建)
- [开源许可与声明](#开源许可与声明)

---

## 一图看懂：内置模式 vs 接入第三方地图

方寸**不强制依赖任何商业地图服务**。你可以先直接上手使用内置模式，有需要时再按需填入高德、百度或腾讯的密钥：

| 使用方式 | 需要配置 | 地图底图 | 地点搜索与路线规划 | 适用场景 |
| --- | --- | --- | --- | --- |
| **开箱内置模式（默认）** | 无需任何 Key | OpenStreetMap 街道图 / 离线轨交线路图（Rust + Vulkan 渲染） | 本地站点·地标·收藏搜索<br>离线公交地铁换乘<br>OSRM 在线步行·自行车·驾车 | 零配置尝鲜、离线查地铁公交、纯开源路线 |
| **仅配置原生 SDK Key** | 填 Android SDK Key | 高德 / 百度 / 腾讯 **矢量底图**（支持实时路况） | 高德：调用高德 Android 搜索 SDK<br>百度 / 腾讯：沿用内置搜索、离线换乘与 OSRM | 想要流畅的国内矢量底图与路况 |
| **仅配置 Web 服务 Key** | 填 Web 服务 Key / AK | 高德 / 百度 / 腾讯 **静态底图** | 该服务商的在线地点检索、附近站点、实时路况驾车、电动车、步行与公交规划 | 需要高德/百度/腾讯的精准搜索与路线，不想启用第三方原生 SDK |
| **同时配置两类 Key** | Android SDK + Web 服务 | **矢量 / 静态底图自由切换** | 完整使用该服务商的在线搜索、路况与全出行方式规划 | 日常主力导航体验 |

> [!TIP]
> - 密钥通过 Android 系统密钥库**加密保存在本机**，不会上传到任何第三方中转服务器；三家服务商的密钥与偏好彼此独立保存。
> - 首次配置服务商后会自动启用，之后点击**首页右上角的服务名**即可随时在内置地图与各服务商间切换。

---

## 核心功能

### 🗺️ 地图浏览与基础操作

- **高性能内置渲染**：默认使用 Rust + Vulkan 1.0（`ash`）渲染街道瓦片、离线线路、站点与导航进度；设备不支持 Vulkan 或渲染异常时自动无缝回退 Canvas。
- **离线看图与缓存**：内置街道图默认提供 64 MB 磁盘缓存（可在 **工具 → 地图显示** 调整或清理），启动优先展示本地缓存并用低层级垫底；切换至 **离线线路图** 可彻底关闭在线瓦片请求。
- **直觉手势与查点**：采用 WGS84 坐标。**长按地图**可选点、收藏或直接设为起终点；点**搜索栏右侧城市名**可切换内置城市；支持输入 `纬度,经度` 精确定位。
- **智能排序搜索**：搜索结果优先按「同区县 → 同市 → 同省 → 其他地区」分组，组内按直线距离升序排列（无定位时以地图中心为准）。

### 🧭 全场景出行导航

路线页支持**交换起终点、展开途经站、查看转向步骤、分享路线**，外部地图链接支持公交、步行和驾车。每种出行方式的路线偏好均独立保存于本机。

| 出行方式 | 路线偏好 | 导航核心能力 |
| --- | --- | --- |
| **🚗 驾车** | 推荐 / 时间短 / 距离短 / 避拥堵 | • **转向与路口**：距转向 300m 内展示朝前路口示意，实时显示道路名、车速、剩余里程与用时<br>• **透视车道引导**：OSRM 有车道数据时，提前 500m（驶出主路提前 1km）展示建议车道、出口编号与方向<br>• **实时路况与避堵**：第三方矢量底图可开实时路况；在线驾车以绿/黄/红/深红标识路况；「避拥堵」模式每 3 分钟自动刷新路线<br>• **智能纠偏**：持续偏航自动重算（≥30 秒间隔）；结合航向区分重叠路段并过滤短时位置跳变<br>• **停车与寻车**：规划可搜终点 3km 内停车场；可在 **工具 → 停车与寻车**（或长按地图）记录车位并步行寻车 |
| **🚲 骑行 / 电动车** | 推荐 / 时间短 / 距离短 | • **自行车**：支持内置 OSRM、高德 Android 搜索 SDK 及三家 Web 服务<br>• **电动车**：接入高德、百度或腾讯电动自行车专用规划接口（需对应 Web 密钥及骑行权限）<br>• 实时转向提示、剩余距离/用时、定位速度、推行路段提醒与偏航自动重算 |
| **🚶 步行** | 推荐 / 时间短 / 距离短 | • 地图自动跟随，已走路段自动置灰，清晰显示下一转向与剩余用时<br>• 持续偏航时，在线纯步行自动重算，内置步行支持一键「重新规划」 |
| **🚇 公交 / 地铁** | 推荐 / 时间短 / 少步行 / 少换乘 | • **站口推荐**：自动推荐附近进出站口；点内置地铁站可查出入口列表<br>• **接驳引导**：接驳段支持循路步行或直线方向指引，换乘详情内可一键调用 OSRM「按道路规划这段步行」<br>• **到站追踪与下车提醒**：前台持续定位匹配当前站，通知栏显示剩余站数；**设置 → 下车提醒** 可自定义提前站数、距离与震动<br>• **地下弱信号校正**：支持「我已上车」「上一站」「下一站」「确认换乘」「校正当前站」手动同步进度 |

### 🛰️ 定位、卫星检测与系统体验

- **北斗优先定位**：冷启动自动定位并居中，点方向按钮可切换「北向锁定 / 跟随朝向」。系统在最近 2 秒内报告北斗参与、且卫星定位新鲜且精度相近时优先采用 GNSS；信号中断或融合明显更准时自动切换。
- **卫星检测面板**：点击地图上方的精度值，或进入 **工具 → 卫星检测**，即可实时查看当前定位来源、GNSS 单独精度、可见/参与卫星数、北斗数量及单星载噪比（非导航时可在此停止地图跟踪）。
- **克制的耳机语音**：依赖系统中文语音引擎，**仅在检测到耳机音频路由时播报**，外放场景保持安静、仅做界面提示。
- **实时通知与超级岛**：支持 **Android 16 实时通知** 以及 **小米 HyperOS 超级岛** 通知模板，导航进度抬眼可见。

---

## 配置第三方地图 Key（可选）

如果你只用内置地图和离线换乘，**可以直接跳过本节**。需要高德、百度或腾讯服务时，按下面两步即可完成配置：

### 第一步：在官方控制台申请密钥

任选一家服务商，登录控制台创建或选择应用，按需求勾选对应权限：

| 服务商 | 官方控制台 | 原生地图（矢量底图） | Web 服务（静态底图 · 搜索 · 路线） | 官方指南 |
| --- | --- | --- | --- | --- |
| **高德地图** | [高德开放平台](https://console.amap.com/dev/key/app) | 添加 Key → 选 **Android 平台 SDK** | 添加 Key → 选 **Web 服务** | [Android SDK](https://lbs.amap.com/api/android-sdk/guide/create-project/get-key) · [路线](https://lbs.amap.com/api/webservice/guide/api/direction) · [静态图](https://lbs.amap.com/api/webservice/guide/api/staticmaps/) |
| **百度地图** | [百度地图开放平台](https://lbsyun.baidu.com/apiconsole/key) | 创建 **Android SDK** 类型 AK | 创建 **服务端** 类型 AK | [Android SDK](https://lbsyun.baidu.com/docs/android?title=androidsdk%2Fguide%2Fcreate-map%2Fshowmap) · [路线](https://lbsyun.baidu.com/docs/webapi?title=directionv2%2Fwebservice-direction%2Ftransit) · [静态图](https://lbsyun.baidu.com/docs/webapi?title=static%2FheightStatic) |
| **腾讯地图** | [腾讯位置服务](https://lbs.qq.com/dev/console/application/mine) | 勾选 **地图 SDK** 并填包名 | 勾选 **WebService API** 并分配额度 | [Android SDK](https://lbs.qq.com/mobile/androidMapSDK/developerGuide/getKey) · [路线](https://lbs.qq.com/service/webService/webServiceGuide/route/webServiceRoute) · [静态图](https://lbs.qq.com/service/staticV2/staticGuide/staticDoc) |

### 第二步：填入方寸

1. **配置原生矢量地图**（可选）
   - 打开 App 内的 **工具 → 设置 → 原生地图**，选择对应服务商。
   - 在服务商控制台填写包名 `org.fangcun.map`；**高德与百度**还需填入弹窗中显示的**签名 SHA1**（自行编译或重新签名时，以实际安装包信息为准）。
   - 粘贴 Android Key / AK，阅读隐私政策后点击 **同意并启用**。日后删除对应密钥即可撤回 SDK 授权。
2. **配置 Web 服务**（可选）
   - 打开 App 内的 **工具 → 设置 → Web 服务**，选择对应服务商，粘贴 Web 服务 Key 或百度服务端 AK，点击 **保存**。
   - 在服务商控制台按需开通 **静态地图、地点检索、周边检索、路线规划** 权限，并确认允许客户端直接调用。

> [!NOTE]
> 启用第三方原生 SDK 后，对应 SDK 会按其隐私政策处理设备、网络、地图区域和位置等信息：
> [高德隐私政策](https://lbs.amap.com/pages/privacy/) · [百度隐私政策](https://lbsyun.baidu.com/docs/pcsa/compliance/openprivacy) · [腾讯隐私政策](https://privacy.qq.com/document/preview/a10a8634f237464da9a95f4f07e73e40)

---

## 离线数据与服务说明

| 项目 | 说明 | 详细文档 / 条款 |
| --- | --- | --- |
| **离线公交与轨交库** | 数据快照日期 **2026-12-28**，覆盖 **53 座城市**部分轨交与 **30 座城市**部分地面公交，含 **23,804** 条站点记录与 **12,992** 个带编号地铁出入口。接驳与站间步行按直线估算，候车/乘车时间按距离与均速估算；实际运营时间、封站与票价以运营方为准。 | [数据与生成方法](tools/transit/README.md) |
| **离线行政区索引** | 基于 OSM 行政边界简化生成，用于搜索结果的同区县/同市/同省分组排序，边界附近可能存在细微偏差。 | [区域索引说明](tools/regions/README.md) |
| **离线停车场兜底** | 驾车搜索终点 3km 内停车场时，优先调用在线地点服务，缺少结果时回退 OSM 离线停车场（面状区域取轮廓节点均值），入口与空位以现场为准。 | [数据声明](app/src/main/assets/transit/NOTICE.txt) |
| **内置在线底图与路线** | 街道底图按视野请求 OpenStreetMap；内置步行、自行车、驾车路线调用 FOSSGIS 公共 OSRM 服务。公共服务面向有限流量：**FOSSGIS 要求整个应用人工查询平均 ≤ 10 次/分钟、自动请求 ≤ 1,000 次/天**，设备端共享 6 秒最小间隔；若公开大规模分发请更换具备容量的服务或自建实例。 | [OSM 瓦片条款](https://operations.osmfoundation.org/policies/tiles/) · [FOSSGIS 路线条款](https://www.fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/) |

---

## 技术细节与使用边界

以下为渲染架构、定位策略、导航边界及机型适配等进阶说明，点击即可展开查看：

<details>
<summary><strong>1. 渲染引擎与缓存机制（Rust + Vulkan / 矢量与静态底图）</strong></summary>

- **内置引擎**：渲染线程按当前视野裁剪线段、复用瓦片纹理，将可见图元批量提交至 GPU；Android 层基于已显示的画面负责文字排布与点击拾取。
- **后台复用**：首页按返回键回到桌面，应用在后台保活时可直接复用当前画面。
- **矢量底图缓存**：自由浏览时由对应地图 SDK 自行处理手势与本地缓存，可在 **工具 → 地图显示** 清理当前 SDK 缓存。
- **静态底图特性**：按当前视野中心、尺寸与缩放级别请求图片（高分屏在服务支持范围内自动请求 2 倍分辨率）；拖动、缩放或导航跟随超出图片范围时会重新请求并消耗接口配额。静态图仅缓存在内存中，进程结束后需重新联网加载；切回内置地图会恢复原有显示设置。
- **在线搜索触发**：开启在线搜索后，停止输入约 450 毫秒自动发送关键词与搜索区域；按键盘搜索键可立即查询。

</details>

<details>
<summary><strong>2. 定位超时、卫星统计与小米 17 Pro Max 专项适配</strong></summary>

- **跟随与超时**：跟随位置时，双指缩放、双击和加减按钮均以定位点为中心；单指拖动进入自由看图，点定位按钮恢复跟随。蓝点精度圈代表系统估算的水平误差半径；驾车导航超过 6 秒（其他场景超过 30 秒）无更新时蓝点变灰，仅标示上次位置，导航会等待新的有效定位。
- **卫星检测计数口径**：同一颗卫星的多个频段合并计数，信号条展示最强频段载噪比；系统暂未上报的字段显示为 `—`。
- **小米 17 Pro Max（`2509FPN0BC`）**：导航期间向系统请求每 0.5 秒更新一次卫星位置，退出导航后恢复常规频率（实际间隔以设备与系统调度为准）；卫星检测页还会展示请求状态及系统报告参与解算的北斗 **B1I、B1C、B2a** 频段（按载波频率识别）。

</details>

<details>
<summary><strong>3. 导航提示与到达判定细节</strong></summary>

- **车道引导边界**：建议车道以绿色标出、从左到右编号、短横线代表方向未知；前后两个选道点相距 15–250 米且中间无其他转向时会一并预告下一次选道；定位误差较大或偏离路线时自动收起。方寸目前无法识别车辆实际所在车道。
- **到达判定**：驾车与骑行均以路线匹配的可通车道路终点判断到达；内置驾车路线用时不计入实时路况。公交地铁导航抵达终点后 90 秒自动结束，也可随时通过通知或应用内按钮提前结束。
- **路由排序**：离线换乘会在筛选前 3 条方案前应用路线偏好；在线规划按接口支持的策略请求，并对实际返回方案排序。可选方案数量取决于服务商与起终点。
- **音频与实时通知**：普通蓝牙耳机的入耳状态取决于设备和系统。Android 16 实时通知与小米超级岛是否生效取决于系统版本、场景授权及用户设置（[Android 实时通知](https://developer.android.com/develop/ui/views/notifications/live-update) · [小米超级岛接入](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2132)）。

</details>

---

## 从源码构建

源码无需预置任何地图密钥，所有第三方 Key 均在安装后由用户在 App 内自行配置。

### 环境要求

| 工具 | 版本要求 |
| --- | --- |
| JDK | 21 |
| Android SDK | Platform 36 · Build Tools 36+（通过 `ANDROID_HOME` 或 `local.properties` 指定） |
| Android NDK | `27.1.12297006`（同时用于提供 `glslc` 编译着色器） |
| Rust | 稳定版（Stable） |

### 编译与测试

在项目根目录执行以下命令。Gradle 会调用 Cargo 编译所选架构的原生库及着色器。

```sh
# 1. 安装 Android 目标架构的 Rust 工具链
rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android

# 2. 编译 Debug 包
./gradlew :app:assembleDebug

# 3. 运行单元测试
./gradlew :app:testDebugUnitTest

# 4. 编译 Release 包（发布时请使用你自己的签名证书）
./gradlew :app:assembleRelease
```

仅为 ARM64 手机构建 Release 包时，执行以下两条命令即可。APK 只包含 ARM64 原生库，保留三家地图 SDK 和离线数据。

```sh
rustup target add aarch64-linux-android
./gradlew :app:assembleRelease -PtargetAbi=arm64-v8a
```

通用包和单架构包均可在签名前用 Android SDK Build Tools 的 `zipalign -z` 做无损重压缩。将 Build Tools 加入 PATH 后，在项目根目录执行以下命令，再用 `apksigner` 签名生成的 `app-release-aligned.apk`。

```sh
zipalign -f -P 16 -z 4 app/build/outputs/apk/release/app-release-unsigned.apk app/build/outputs/apk/release/app-release-aligned.apk
```

> [!TIP]
> - **产物路径**：Debug APK 位于 `app/build/outputs/apk/debug`，Release APK 位于 `app/build/outputs/apk/release`。
> - **架构支持**：通用 APK 包含 `arm64-v8a`、`armeabi-v7a`、`x86_64`、`x86`。高德矢量 SDK 依赖 ARM 原生库，x86 模拟器/设备可使用百度、腾讯、内置或静态底图。
> - **小米超级岛构建参数**：如需使用小米开发者平台批准的应用标识构建，请传入 `-PxiaomiAppId=你的应用标识` 并使用对应签名打包。

---

## 开源许可与声明

- **应用源码**：基于 [MIT-NC 非商业许可](LICENSE) 开源——允许非商业使用、修改与分发，**商业用途需提前取得书面授权**。
- **离线数据**：基于 [ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/) 共享，© OpenStreetMap 贡献者，详见 [数据声明](app/src/main/assets/transit/NOTICE.txt)。
- **第三方依赖**：高德、百度、腾讯 SDK 及其他开源库遵循各自原始许可协议。
