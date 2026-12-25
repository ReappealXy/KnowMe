# KnowMe（知我）—— 系统架构与开发文档

> **版本**：v1.0.0（融合定稿版）  
> **更新日期**：2026-12-12  
> **定位**　本地优先、每端单后台、可为指定手机合并上传与生活记录授权的个人生命日志系统。

---

## 目录

1. [项目愿景与四条工程铁律](#一项目愿景与四条工程铁律)
2. [全天 24 小时端到端业务逻辑全景](#二全天-24-小时端到端业务逻辑全景)
3. [硬件与服务器环境实盘基线](#三硬件与服务器环境实盘基线)
4. [总体架构与网络权限](#四总体架构与网络权限)
5. [核心子系统详细设计](#五核心子系统详细设计)
   - [5.1 Android 单后台采集端 (`android/`)](#51-android-单后台采集端-android)
   - [5.2 Windows 单托盘采集端 (`desktop/`)](#52-windows-单托盘采集端-desktop)
   - [5.3 7×24 核心服务端 (`server/`)](#53-724-核心服务端-server)
   - [5.4 消费层：手写保护日志、私有看板与 MCP (`web/` & `mcp/`)](#54-消费层手写保护日志私有看板与-mcp-web--mcp)
6. [统一数据库设计（精简严谨版 SQLite WAL）](#六统一数据库设计精简严谨版-sqlite-wal)
7. [同步协议、幂等回执与接口契约](#七同步协议幂等回执与接口契约)
8. [旁路迁移与零丢点切换策略](#八旁路迁移与零丢点切换策略)
9. [仓库目录结构（Monorepo）](#九仓库目录结构monorepo)
10. [开发实施顺序与用户配合清单](#十开发实施顺序与用户配合清单)

---

## 一、项目愿景与四条工程铁律

**KnowMe（知我）** 的目标是把关于“我”的一切客观生活轨迹——**去过哪里、走了什么路线、在哪家店/哪个地方呆了多久、手机和电脑上干了什么、做过什么运动、昨晚睡得怎么样、全天心率与压力如何**——全部自动采集并对齐在同一条 24 小时时间轴上，沉淀为可回看、可统计、可被 AI 检索的终身个人档案。

全系统严格遵循 **四条工程铁律**：

1. **每端单后台（Single-Agent per Device）**
   - **Android 手机**：全机只装 **1 个** 原生轻量 `KnowMe.apk`，同时完成「高德融合定位（含现场 Wi-Fi 指纹认店）+ App 使用分段与时长采集 + 状态心跳 + 离线缓存上报」，**手机端彻底无需挂载任何 VPN 软件**，全天后台额外耗电控制在 **5% 以内**。
   - **Windows 电脑**：只挂 **1 个** 轻量系统托盘进程（内存 < 15 MB），静默记录前台软件活跃时长、窗口/域名上下文与空闲/锁屏在场状态。
   - **穿戴设备（小米手环/手表）**：零额外后台，保持日常蓝牙同步至小米运动健康即可，由小主机后台自动免密增量拉取。
2. **公网按用途授权，私网管理**
   - HTTPS 隧道仅转发到 8090。设备凭据默认限于批量上传。指定手机可沿用上传码访问生活记录，仍支持独立的七天轨迹、健康或生活记录授权码。
   - 个人看板、原始数据、GPX 导出、授权管理和 AI MCP 检索仅限私网或本地访问。
3. **家庭小主机 7×24 常驻自治（Always-On Hub）**
   - 数据汇聚、小米健康同步、轨迹纠偏与停留聚合、地图出图、Web 看板和每日日志生成全部运行在 24 小时开机的 Linux 物理小主机上；**Windows 主力电脑关机不影响任何采集与日结**。
4. **原始事实不可变、缺口诚实呈现、迟到自动重算（Honest & Idempotent Data）**
   - 端侧先落本地 SQLite 队列，配合 `batch_id` 与服务端 `batch_receipts` 回执表实现严格幂等（断网重传不重不漏）；
   - 状态心跳与坐标点分离，无数据时段诚实标记为「未知缺口（`gaps`）」，绝不瞎连穿墙直线，绝不把缺失心率/睡眠写成 `0`；
   - 次日清晨才同步完的跨夜睡眠、离线补传点自动触发受影响日期版本化重算（`day_state`），且**机器生成流水账与本人手写感悟分区存储，重算绝不覆盖手写文字**。

---

## 二、全天 24 小时端到端业务逻辑全景

系统遵循**「端侧极简记流水，小主机集中算一切」**的分工：

1. **清晨起床（睡眠归档与昨日补全）**
   - 手环睡眠数据经蓝牙同步至小米运动健康云端；小主机后台定时任务直连拉取昨晚睡眠分期（深睡 / 浅睡 / REM / 清醒）与静息心率，检测到跨零点数据到达后自动刷新昨日与今日的睡眠轨道。
2. **离家通勤（持续定位与免 VPN 直传）**
   - Android 1.5.1 开启记录后，夜间静止期间也会约每 30 秒请求一次高精度定位。手动暂停或关闭记录时停止定位。
   - 手机检测到移动后提高定位频率。数据经 4G/5G HTTPS 直传小主机公网网关，断网时保留在本地队列，恢复后补传。
3. **办公/居家专注（停留锁定 + 电脑与手机并集计时）**
   - 手机静止时仍保留时间不同的有效定位。小主机匹配私人常去地点围栏，生成 `08:52–12:00 · 办公室/家（停留 3h08m）`，并将刚结束的行车片段按需调用高德无状态轨迹纠偏接口贴合至真实城市道路；
   - Windows 托盘记录软件窗口切换，离开键鼠 5 分钟或锁屏时截断。手机增量读取 `UsageEvents`，可选用「双开时长」补计微信和抖音。总览页合并跨设备重叠时段。
4. **外出办事/探店（现场 Wi-Fi 指纹认店）**
   - 走进一楼底商（如营业厅、餐厅、咖啡馆）室内无 GPS 卫星时，手机端高德定位 SDK 被动扫描周边路由器 Wi-Fi 指纹信号（无需连接 Wi-Fi 或输入密码），当场返回 `GCJ-02` 坐标及现场识别的 `poiName`（具体店铺名）与 `aoiName`（小区/商场围栏名）；小主机按停留时长加权锁定真实店名，相邻多店并存时保留 Top 候选供看板一键确认。
5. **傍晚锻炼（专项运动与生理曲线融合）**
   - 佩戴手环跑步、骑行或力量训练后，小主机自动拉回专项运动卡片（配速、距离、千卡、心率区间、训练负荷、独立运动路线）以及全天分钟级心率、血氧、压力曲线与每小时步数。
6. **夜间日结与复盘（看板 + 手写保护 Markdown + MCP）**
   - 随时通过私网打开 `KnowMe` Web 看板查看 24h 多轨时间轴与交互地图；
   - 每晚自动合成个人日志 `YYYY-MM-DD.md`（保留你手写的「三行 / 我想说的」原封不动，仅更新客观流水账与带停留气泡的轨迹图）；
   - AI 助手通过受控只读 MCP 接口随时回答关于你历史作息、运动、效率与足迹的提问。

---

## 三、硬件与服务器环境实盘基线

> **公开仓库安全准则**：所有鉴权 Token、高德 Key、账号会话、私网 IP 与专属域名均存放在工作树外的服务器 `0600` 权限配置文件中，绝不写入代码库或日志。

### 3.1 家庭小主机（Linux Server）实测基线

- **硬件**：AMD Ryzen 7 7735HS（8 核 16 线程）/ 14 GiB RAM（可用 > 8 GiB）/ 915 GB NVMe SSD（可用 > 760 GB）。
- **系统与运行时**：Ubuntu 26.04.1 LTS（用户级 `systemd Linger=yes` 已开启，支持无人登录常驻）、`Python 3.14.4`、`SQLite 3.46.1`、`Docker 29.9`、`Tailscale`。

### 3.2 端口隔离与网络代理避坑规划

| 端口 | 当前用途 | `KnowMe` 隔离与协同策略 |
| :--- | :--- | :--- |
| `8082` | 现役 `lifelog.service`（旧版位置接收器，`points` 表持续增长中） | **旁路不动**：保持 `8082` 与旧库 `lifelog.db` 原样继续运行，不切 WAL、不改旧服务；`KnowMe` 后台按 `points.id > last_id` 只读增量追平旧数据，待新 App 验收稳定后再由本人决定是否停用旧服务 |
| **`8090`** | **`KnowMe` 公网网关** | 设备上传、存活检查、手机生活记录、健康与旧七天轨迹接口，经 HTTPS 隧道访问 |
| **`8091`** | **新增：`KnowMe` 私网看板与管理核心端口** | 仅监听私网/本机接口，提供 Web 看板、高德 JS 安全密钥代理 `/_AMapService`、数据查询、地点管理与 MCP 本地读取 |
| `7897` | 本机代理服务（Mihomo / Clash） | **强制分流**：请求**小米运动健康（`*.mi.com`）与高德地图（`*.amap.com`）强制直连（`trust_env=False` 绕过代理）**；请求海外大模型接口可按配置走代理 |
| `8770 / 8790 / 8888 / 8900 / 9999 / 1200` | 既有容器服务（Beayy / Hindsight / Horizon 等） | 完全避让，数据与进程彻底隔离 |

---

## 四、总体架构与网络权限

```mermaid
flowchart TB
    subgraph Collect["端侧单后台采集层"]
        Phone["Android 手机: KnowMe.apk\n高德定位 SDK + 持续精准定位 + UsageEvents\n本地 SQLite 事务队列"]
        PC["Windows 电脑: KnowMe Tray\n窗口焦点 + 键鼠空闲/锁屏截断\n本地 SQLite 事务队列"]
        Legacy["现役过渡源: 旧 lifelog.db\n(只读按 ID 增量追平)"]
        MiCloud["小米运动健康云端\n(手环/手表数据)"]
    end

    subgraph PublicZone["公网安全接入层"]
        Tunnel["Tailscale Funnel / Cloudflare Tunnel\nHTTPS (TLS 1.3)"]
        WriteGW["KnowMe 网关 (:8090)\n设备独立上传 + 批次幂等\n七日轨迹独立只读授权"]
    end

    subgraph CoreZone["小主机核心数据与计算层 (7x24 单写者架构)"]
        DB[("knowme.db (SQLite WAL)\n原始事件 + 幂等回执 + 派生事实\n每日 Online Backup 快照")]
        Worker["后台持久任务引擎\n1. 旧库按 ID 增量导入\n2. 小米健康定时水位同步 (直连免代理)\n3. 停留聚合 + 行车段按需高德抓路\n4. 跨日脏版本 (day_state) 自动重算与日结"]
        AmapAPI["高德 Web 服务 API\n(无状态驾车抓路 / 逆地理 / 周边底商 / 天气)"]
    end

    subgraph PrivateZone["私网消费与管理层 (:8091 仅私网可达)"]
        WebUI["KnowMe Web 看板\n24h多轨时间轴 / 原始与贴路地图切换\n缺口展示 / 店名一键确认 / /_AMapService 代理"]
        Journal["手写保护日志生成器\n机器流水账 + 轨迹图 PNG\n无损合并本人手写感悟"]
        MCP["KnowMe 本地只读 MCP\n受控日视图与历史检索"]
    end

    Phone -->|"4G/5G/Wi-Fi 免 VPN 直传"| Tunnel
    PC -->|"批量同步"| Tunnel
    Tunnel --> WriteGW
    WriteGW -->|"串行短事务落库 + 登记重算日期"| DB
    DB -->|"已处理的路线与停留点"| WriteGW
    WriteGW -->|"经 HTTPS 返回所选日期的轨迹"| Phone
    Legacy -->|"只读 id > last_id"| Worker
    MiCloud -.->|"passToken 免密拉取"| Worker
    Worker <--> DB
    Worker -.->|"仅发脱敏行车片段/新停留点"| AmapAPI
    DB --> WebUI
    DB --> Journal
    DB --> MCP
```

---

## 五、核心子系统详细设计

### 5.1 Android 单后台采集端 (`android/`)

1. **纯净原生技术栈**
   - **Kotlin 原生开发**（`minSdk = 26`，`targetSdk = 35`，Gradle 8.x）：单 `MainActivity` + 单定位前台服务 `CollectorService`（连同高德 `APSService` 声明 `foregroundServiceType="location"`）+ `OkHttp` + 本地 SQLite 离线队列。
2. **高德 Android 定位 SDK（`AMapLocationClient`）持续精准定位**
   - **合规与防回跳初始化**：启动定位前调用高德隐私合规接口，并显式设置 `isLocationCacheEnable = false`，彻底阻断滞后数分钟的旧基站缓存把坐标往回拽；
   - **现场 Wi-Fi 指纹语义直出**：定位回调直接提取 `GCJ-02` 经纬度、精度、速度、航向、`locationType`（`1=GPS`、`5=Wi-Fi指纹`、`6=基站`）、`trustedLevel` 以及高德现场识别的 **`poiName`（店铺名）、`aoiName`（小区/商场围栏）、`floor`（楼层）**；
   - **精准模式下的定位频率与状态心跳**
     - 常规移动（`moving`）每 20 秒请求一次定位。连续两次速度超过 5.5 米/秒后，快速移动（`moving_fast`）每 8 秒请求一次。
     - 连续三次低速且距参考位置不足 28 米后进入静止状态（`idle_precise`），每 30 秒请求一次。仍保留时间不同的有效定位，重复时间戳、乱序回调和上次位置回填会被跳过。
     - 每 30 分钟将一条 `collector.status` 心跳放入上传队列，状态消息和定位分别处理。手动暂停和停止仍会关闭定位。旧版写入的 `stationary_sleep` 仅用于解释历史空白。
3. **`UsageEvents` 高精度手机使用流水**
   - `UsageStatsManager.queryEvents(begin, end)` 读取前台、暂停、停止、屏幕及锁屏事件。回查上一次同步前的事件以还原状态，只提交游标后的时段。稳定的 `event_id` 用于去重，游标与入队在同一个事务中提交。
   - 自 1.4.0 起，用户可在主空间启用 `UsageAssistService`。计时只处理窗口切换，忽略已标明的背屏和副屏。微信和抖音的主应用与副本按包名合计。每 15 秒复核正在计时的窗口焦点并保存进度，合并时只填补常规记录和暂停区间以外的空白。前台采集服务运行时，常规扫描间隔约为 15 分钟，双开服务连接后改为约 2 分钟。系统定时任务和手动同步沿用相同的队列。
   - 小米今日统计由用户单独发起。最多在 25 秒内核对小米统计页，连续两次读数一致才更新本机快照。读数不加入 `phone.usage`，详见 [Android 1.4.0](ANDROID-1.4.0.md)。
   - 手机前台记录和上传共用事件时间线，跨午夜按本地日期裁剪，排除手动暂停、停止与锁屏。首页另用 `queryUsageStats(INTERVAL_DAILY)` 读取能归到当天的应用统计，根据明确的解锁、锁屏和熄屏事件估算解锁时长。这两项对照数据仅在手机展示。
4. **高德地图和轨迹回放**
   - 手机按日期请求服务器已发布的路线，使用与 Windows 相同的 GeoJSON 分段。停留点携带起止时间和名称，路段按服务器返回的顶点顺序绘制。断网、未授权或当天没有可用的服务器路线时，可显示本机保留的定位。
   - Android 1.5.0 在用户单独确认后用高德原生 `TextureMapView` 显示街道。高德坐标直接绘制，需要转换的 GPS 点只在渲染时处理。回放在各段内部插值，缺口不连线。离开轨迹页后释放地图，地图层不发起定位或导航请求。
5. **小米澎湃 OS（HyperOS）权限与保活自检台**
   - 首页直观展示：`记录中 / 已暂停 / 未启动` 和当前精准定位频率、待传队列条数、最早未传时间、最近定位与同步时间，提供「立即同步」「暂停 30 分钟」按钮；
   - 绿灯/红灯逐项引导：① 精确定位 → ② 后台定位「始终允许」 → ③ 使用情况访问权限 → ④ 通知权限 → ⑤ 澎湃 OS「省电无限制 + 自启动 + 多任务卡片加锁」图文指引；严格校验定位权限已授予后才启动 `location` 前台服务，防止 Android 14+ `SecurityException` 崩溃。

---

### 5.2 Windows 单托盘采集端 (`desktop/`)

- **轻量原生单托盘进程**：开机自启驻留右下角托盘，监听前台窗口切换（`GetForegroundWindow` → 进程名、应用名）、`GetLastInputInfo`（默认连续 5 分钟无键鼠输入记为 `idle` 空闲截断，绝不把挂机一夜算进最后一个窗口）及 `WM_WTSSESSION_CHANGE`（锁屏/睡眠/唤醒立即截断）。
- **分级隐私开关**：默认采集软件名与在场状态；窗口标题与浏览器域名支持开关与本地黑名单过滤（密码管理器、隐私窗口直接跳过，绝不采按键正文或剪贴板）；支持托盘一键「暂停 30 分钟」。
- **可选 Beayy 历史导入器**：支持按文件偏移只读导入本机 `%APPDATA%\Beayy` 下已有的历史窗口与在场事件。

---

### 5.3 7×24 核心服务端 (`server/`)

单进程 `FastAPI` + SQLite WAL 串行写事务 + 数据库持久化任务表（避免多进程抢锁，外部高德/小米网络请求全部放在数据库事务之外执行）：

1. **轨迹、缺口、停留与按需高德抓路流水线**
   - **观测质量分级与缺口诚实标注（`gaps`）**：过滤 `acc > 80m` 的纯基站飞点与双向速度异常尖峰点（保留原始记录但标记 `is_outlier=1`）；若移动途中相邻有效点间隔 `> 90 秒` 且无静止心跳证明，显式生成一段 **`gap`（位置记录缺口）**——地图上缺口两端不硬连穿墙实线、不虚算里程。
   - **双档停留识别与三级店名锁定**：
     - 识别 **正式停留（`≥ 8 分钟`）** 与 **短暂经停（`3~8 分钟`）**，同地点 `15 分钟` 内无离开证据自动合并，停留期间漂移里程严格记 `0 km`；
     - **命名优先级**：① 本人手动单次更正（`overrides`） → ② 私人常去地点围栏（`place_labels`：家、办公室、健身房等，同坐标系米制匹配） → ③ 停留时段内高德定位 SDK **现场 Wi-Fi 指纹直出的 `poiName / aoiName` 时长加权投票结果** → ④ 未命名新停留点按时间加权质心调用一次高德 `regeo` + `place/around?sortrule=distance&radius=80` 提取底商候选列表。
   - **行车段按需无状态高德道路纠偏（`/v4/grasproad/driving`）**：
     - 不强制整日轨迹上传猎鹰云端；仅在一段行程结束且确认为机动车出行段（持续速度 `> 20 km/h`）时，在事务外调用高德无状态抓路接口（单批最多 500 点，速度由 `m/s × 3.6` 转为 `km/h`，缺原生航向时由间距 `> 15m` 的相邻点向量补算几何方位角 `ag`，次点起 `tm` 传相对首点秒差）；
     - 步行/骑行段保留高德 SDK 高可信观测点（不强塞进机动车抓路以免被吸上快车道）；看板支持随时一键切换 **「原始观测点」** 与 **「道路贴合线」** 视图。
2. **小米运动健康增量同步模块（复用现成 `mihealth-api` 协议，无需重新逆向）**
   - 直接封装小主机已就位的 `mihealth-api` 客户端（强制直连绕过 `7897` 代理）；
   - **安全授权**：绝不在代码、日志或聊天中传递明文密码；通过私网管理页自带的小米登录面板（或本机 SSH 终端 `login.py`）由本人完成一次登录/短信 2FA，落盘 `0600` 权限的 `passToken` 会话后即可自动免密续期（`401` 自愈）；
   - **定时对账拉取**（每 30 分钟增量 + 滚动 72 小时回补）：
     - **专项运动（`workouts`）**：按运动唯一 ID 幂等同步跑步、健走、骑行、力量训练、跳绳等的起止时间、时长、距离、千卡、配速、心率区间与独立路线（专项运动里程与全天位移分栏展示，不重复相加）；
     - **睡眠分期（`sleep_records`）**：主睡眠归属起床日，零星小睡单列，保存 `深睡 / 浅睡 / REM / 清醒` 分期时间段；
     - **生理序列（`health_timeseries`）**：分钟级步数与活动热量去重累加（防止手机与手环双倍计步），心率、血氧、压力按主穿戴设备高质量源保留，缺失时段绝不填 `0`。

---

### 5.4 消费层：手写保护日志、私有看板与 MCP (`web/` & `mcp/`)

1. **私有 Web 看板（`:8091`）**：
   - 页首状态栏实时显示各端「最后采集时间、最后同步时间、端侧上报积压数、后台任务状态」；
   - **24h 多轨时间轴**：同屏对齐 `睡眠分期轨 + 地点停留/移动/缺口轨 + 电脑活跃轨 + 手机使用轨 + 专项运动块 + 心率压力折线`；
   - **高德交互地图（安全密钥服务端代理）**：前端仅加载受限 `AMAP_JS_KEY`，通过 `window._AMapSecurityConfig = { serviceHost: '/_AMapService' }` 由小主机后端自动附加 `jscode` 转发，密钥绝不暴露到浏览器；点开任意停留点可选择「仅改这一次店名」或「设为以后常去地点」。
2. **手写内容 100% 保护的自动个人日志**：
   - 采用**「分区标记无损合稿」**：在 `YYYY-MM-DD.md` 中保留你的「三行（推进/卡点/心情）」与「我想说的」手写区域，机器生成的客观流水账（地点停留、出行里程、屏幕 Top 应用、运动卡片、睡眠与当日天气）包裹在明确的生成块边界内；
   - 次日清晨睡眠补齐或离线数据补传触发重算时，**只原子替换机器流水账区块，绝不触碰你手写的任何一字一句**。
3. **只读 `KnowMe MCP` 服务**：
   - 提供 `get_day_context`、`list_stays_and_places`、`list_workouts`、`get_health_summary`、`search_digital_activity` 五个标准只读工具，供你的本地 AI 助手按授权范围随时检索。

---

## 六、统一数据库设计（精简严谨版 SQLite WAL）

控制核心表在 **12 张**，兼具事件溯源幂等性、跨日重算能力与极简可维护性（启用 `WAL` 模式、`foreign_keys = ON`、每日 `sqlite3.Connection.backup()` 在线热备快照）：

```sql
-- 1. 原始事件账本（端侧上报与外部导入的唯一不可变入口，严格去重）
CREATE TABLE IF NOT EXISTS raw_events (
    source_id       TEXT NOT NULL,              -- 设备/来源实例 ID (如 android-mi17, win-mainpc, legacy-lifelog)
    event_id        TEXT NOT NULL,              -- 来源内全局唯一事件 ID
    kind            TEXT NOT NULL,              -- location.fix / collector.status / phone.usage / pc.focus
    occurred_ms     INTEGER NOT NULL,           -- 事件真实发生时刻 (UTC 毫秒)
    received_ms     INTEGER NOT NULL,           -- 服务端接收时刻 (UTC 毫秒)
    tz              TEXT NOT NULL DEFAULT 'Asia/Shanghai',
    payload_json    TEXT NOT NULL CHECK (json_valid(payload_json)),
    PRIMARY KEY (source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_raw_time ON raw_events(occurred_ms);
CREATE INDEX IF NOT EXISTS idx_raw_kind ON raw_events(kind, occurred_ms);

-- 2. 批次幂等回执表（防止服务端提交成功但手机断网丢回包导致的重传不确定性）
CREATE TABLE IF NOT EXISTS batch_receipts (
    source_id       TEXT NOT NULL,
    batch_id        TEXT NOT NULL,
    request_sha256  TEXT NOT NULL,
    response_json   TEXT NOT NULL,
    committed_ms    INTEGER NOT NULL,
    PRIMARY KEY (source_id, batch_id)
);

-- 3. 外部导入游标与跨日脏版本状态表（驱动迟到数据自动重算）
CREATE TABLE IF NOT EXISTS sync_cursors (
    stream_key      TEXT PRIMARY KEY,           -- 如 legacy_lifelog_id / mihealth_fitness_wm / mihealth_sport_wm
    cursor_val      TEXT NOT NULL,
    updated_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS day_state (
    local_date      TEXT PRIMARY KEY,           -- YYYY-MM-DD (Asia/Shanghai)
    input_rev       INTEGER NOT NULL DEFAULT 1, -- 每次写入影响该日的数据时 +1
    built_rev       INTEGER NOT NULL DEFAULT 0, -- 空间聚合与日视图计算完成后追平 input_rev
    updated_ms      INTEGER NOT NULL
);

-- 4. 标准化位置观测点（不含无坐标心跳；同时兼容旧 WGS-84 点与高德 SDK GCJ-02 点）
CREATE TABLE IF NOT EXISTS location_points (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    ts_ms           INTEGER NOT NULL,
    lat             REAL NOT NULL,
    lon             REAL NOT NULL,
    coord_sys       TEXT NOT NULL DEFAULT 'gcj02', -- gcj02 / wgs84
    acc_m           REAL,
    alt_m           REAL,
    speed_mps       REAL,
    bearing_deg     REAL,
    loc_type        INTEGER,                    -- 高德 1=GPS, 5=Wi-Fi指纹, 6=基站
    trusted_level   INTEGER,                    -- 1(最高)~4
    poi_name        TEXT,                       -- 高德 SDK 现场 Wi-Fi 识别店铺名
    aoi_name        TEXT,                       -- 高德 SDK 现场识别园区/小区/商场围栏
    floor           TEXT,
    batt_pct        INTEGER,
    charge_state    INTEGER,
    is_outlier      INTEGER NOT NULL DEFAULT 0, -- 1=运动学异常飞点
    UNIQUE(source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_loc_ts ON location_points(ts_ms);

-- 5. 私人常去地点围栏与单次人工更正表
CREATE TABLE IF NOT EXISTS place_labels (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    label           TEXT NOT NULL,              -- 如 "家"、"办公室"、"常去健身房"
    category        TEXT NOT NULL DEFAULT 'other',
    lat             REAL NOT NULL,
    lon             REAL NOT NULL,
    coord_sys       TEXT NOT NULL DEFAULT 'gcj02',
    radius_m        REAL NOT NULL DEFAULT 100,
    address         TEXT,
    created_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS stay_overrides (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    custom_name     TEXT NOT NULL,              -- "仅改这一次" 的人工指定名称
    note            TEXT,
    created_ms      INTEGER NOT NULL
);

-- 6. 派生空间片段表（统一表达：停留 stay / 移动行程 trip / 记录缺口 gap）
CREATE TABLE IF NOT EXISTS spatial_segments (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    local_date      TEXT NOT NULL,
    seg_type        TEXT NOT NULL,              -- stay / brief_stop / trip / gap
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    duration_s      INTEGER NOT NULL,
    -- stay 专用字段
    center_lat      REAL,
    center_lon      REAL,
    place_id        INTEGER,
    place_name      TEXT,                       -- 最终展示地点/店名
    name_source     TEXT,                       -- override / label / amap_wifi_poi / amap_regeo
    candidates_json TEXT,                       -- Top 候选店铺列表
    -- trip / gap 专用字段
    distance_m      REAL,
    mode_guess      TEXT,                       -- walk / bike / vehicle / unknown
    raw_path_json   TEXT,                       -- 原始观测点折线
    matched_path_json TEXT,                     -- 高德抓路纠偏后道路折线（仅行车段）
    gap_reason      TEXT                        -- sleeping_power_save / paused / signal_lost / unknown
);
CREATE INDEX IF NOT EXISTS idx_spatial_date ON spatial_segments(local_date, start_ms);

-- 7. 屏幕使用时段表（手机与电脑统一归一化为 [start_ms, end_ms) 活跃区间，跨零点自动切分）
CREATE TABLE IF NOT EXISTS usage_sessions (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    device_kind     TEXT NOT NULL,              -- phone / pc
    source_id       TEXT NOT NULL,
    app_id          TEXT NOT NULL,              -- Android 包名 或 Windows 进程名
    app_name        TEXT,
    win_title       TEXT,                       -- 仅 PC 授权开启时记录
    url_domain      TEXT,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    duration_ms     INTEGER NOT NULL,
    UNIQUE(source_id, app_id, start_ms)
);
CREATE INDEX IF NOT EXISTS idx_usage_time ON usage_sessions(device_kind, start_ms, end_ms);

-- 8. 专项运动锻炼记录表（小米运动健康）
CREATE TABLE IF NOT EXISTS workouts (
    sport_id        TEXT PRIMARY KEY,
    source          TEXT NOT NULL DEFAULT 'mihealth',
    sport_type      TEXT NOT NULL,
    sport_name      TEXT NOT NULL,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    duration_s      INTEGER NOT NULL,
    distance_m      REAL,
    calories_kcal   REAL,
    steps           INTEGER,
    avg_hr          INTEGER,
    max_hr          INTEGER,
    avg_pace_s      INTEGER,
    metrics_json    TEXT,
    route_json      TEXT,
    updated_ms      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workouts_time ON workouts(start_ms);

-- 9. 睡眠记录与分期表
CREATE TABLE IF NOT EXISTS sleep_records (
    sleep_id        TEXT PRIMARY KEY,
    local_date      TEXT NOT NULL,              -- 归属起床所在本地日 YYYY-MM-DD
    is_nap          INTEGER NOT NULL DEFAULT 0,
    bed_ms          INTEGER NOT NULL,
    wake_ms         INTEGER NOT NULL,
    total_min       INTEGER NOT NULL,
    deep_min        INTEGER,
    light_min       INTEGER,
    rem_min         INTEGER,
    awake_min       INTEGER,
    stages_json     TEXT,
    updated_ms      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sleep_date ON sleep_records(local_date);

-- 10. 生理指标分钟/小时时间序列与通用生活扩展事件表
CREATE TABLE IF NOT EXISTS health_timeseries (
    metric          TEXT NOT NULL,              -- heart_rate / stress / spo2 / steps_min / calories_min
    ts_ms           INTEGER NOT NULL,
    val             REAL NOT NULL,
    source_sid      TEXT NOT NULL DEFAULT 'primary',
    PRIMARY KEY (metric, ts_ms, source_sid)
);
```

---

## 七、同步协议、幂等回执与接口契约

### 7.1 公网设备写入与手机授权接口（`:8090`）

- **路由**：`POST /api/v1/ingest/batch`（Header: `Authorization: Bearer <DEVICE_WRITE_TOKEN>`，每台设备独立 Token，服务端由 Token 反查锁定 `source_id`，禁止跨设备伪造）。
- **请求体（单批上限 200 条事件或 512 KiB）**：

```json
{
  "schema_version": 1,
  "batch_id": "b-20261212-0042",
  "sent_at_ms": 1797055200000,
  "events": [
    {
      "event_id": "loc-0193ba80-0001",
      "kind": "location.fix",
      "occurred_ms": 1797055140000,
      "tz": "Asia/Shanghai",
      "payload": {
        "lat": 31.230416,
        "lon": 121.473701,
        "coord_sys": "gcj02",
        "acc_m": 8.5,
        "speed_mps": 0.0,
        "loc_type": 5,
        "trusted_level": 1,
        "poi_name": "中国移动某大道营业厅",
        "aoi_name": "某城市广场",
        "floor": "1F",
        "batt_pct": 86,
        "charge_state": 1
      }
    },
    {
      "event_id": "st-0193ba80-0002",
      "kind": "collector.status",
      "occurred_ms": 1797055195000,
      "tz": "Asia/Shanghai",
      "payload": {
        "state": "idle_precise",
        "queue_depth": 2,
        "last_fix_ms": 1797055140000
      }
    }
  ]
}
```

- **幂等出队铁律**：服务端在同一数据库事务内写入 `raw_events`、解析派生记录、将受影响日期的 `day_state.input_rev + 1` 并写入 `batch_receipts`；端侧仅在收到 `HTTP 200` 且核对 `batch_id` 与确认条数完全一致后，才从本地 SQLite 删除该批队列。

#### 手机轨迹读取（`:8090`）

`GET /api/v1/mobile/track/{YYYY-MM-DD}` 只接受 HTTPS 下的独立 Bearer 授权码，日期按服务器报告时区取今天和之前六天。由可信本机代理恢复 HTTPS 协议。禁止查询参数，返回 `Cache-Control: no-store`。使用与私网地图一致的 GCJ-02 GeoJSON，优先展示贴路路径。后台暂未发布当天结果时返回空集合。请求不触发重算。

#### Android 1.6.1 手机接口

以下路径均相对于 `/api/v1/mobile/`。每个请求使用 HTTPS 和 Bearer 认证，响应禁止缓存。手机 GET 请求支持 gzip，响应超过或等于 2 KiB 且客户端支持时进行压缩。旧七天轨迹码和私网管理令牌均不能调用下表接口。

`KNOWME_MOBILE_LIFE_SOURCE` 默认留空。填写 `KNOWME_DEVICE_TOKENS` 中唯一绑定的手机来源 ID 后，该来源的上传码获得生活记录权限。服务端只从校验通过的上传码解析来源，忽略客户端自行声明的设备类型。其他上传码仍仅能上传。该设置识别持码人，无法识别手机硬件。删除设置并重启网关可单独关闭读取权限。更换该来源的上传码时，旧码失效，新码继承该权限。撤销私网看板签发的独立授权不会撤销此项配置。

Android 以同一个快照读取已保存的上传地址和上传码。已配置独立授权时优先使用其原地址和范围，避免从仅健康模式自动切换到完整记录。旧轨迹授权只在旧接口使用。

从 Android 1.7.0 起，健康、状态、日期、时间轴、使用统计与路线的 GET 接口会附带弱 ETag。服务端在 HTTPS、授权和查询检查完成后比较 `If-None-Match`，数据不变时返回无正文的 304。有变化时返回完整的该查询结果，仍支持 gzip。旧七天轨迹、日记和地点接口保持原来的校验方式。手机由应用管理离线副本，HTTP 响应继续禁止共享缓存。详见 [Android 离线记录](ANDROID-1.7.0.md#本机副本与隐私)。

| 授权范围 | 路径 | 能力 |
| --- | --- | --- |
| 仅健康、生活记录 | `GET health/{date}`、`health/dates`、`health/status`、`health/trends/{date}?days=30` | 只读健康、运动、同步状态与趋势 |
| 生活记录 | `GET day/{date}`、`dates`、`status`、`trends/{date}?days=30` | 回顾、设备统计和最近记录。按天合并交叠的使用时间 |
| 生活记录 | `GET history/{date}?days=7` | 默认单天。多日返回最多七天的精简路线与独立缺口，不限制结束日期为近七日 |
| 生活记录 | `GET/POST journal/{date}` | 同步日记。写入须携带手写区版本，冲突返回 HTTP 409 |
| 生活记录 | `GET/POST places`、`DELETE places/{id}` | 查询、新增、改名和删除常用地点 |

### 7.2 私网查询与管理接口（`:8091`）

私网管理端通过 `POST /api/v1/mobile/access-token/{scope}` 签发或替换 health 或 life 授权码，通过同路径的 DELETE 撤销。每个范围独立管理，旧轨迹码不变。恢复旧数据库后需核对并撤销不再使用的授权。Windows 使用私网认证读写 `/api/v1/mobile-journal/{date}`，服务器通过跨进程文件锁与手写区版本检查保护同步日记。Windows 本机 Markdown 文件独立保存。

通过 `POST /api/v1/mobile/route-token` 创建或替换唯一有效的手机轨迹授权码。通过同路径的 `DELETE` 撤销。两者都要求服务器已配置私网管理令牌，并在请求头提供。数据库中的 `mobile_route_tokens` 表只保留授权码的 SHA-256 摘要和创建时间。授权码持续有效直到重新生成或撤销。恢复含旧授权的数据库备份后，应在重新开放公网前撤销旧授权。

| 路由 | 用途 |
| :--- | :--- |
| `GET /api/v1/status` | 各采集源最后心跳、最近有效定位、积压报告、小米健康最近同步时间、数据库备份状态 |
| `GET /api/v1/day/{YYYY-MM-DD}` | 返回当日完整多轨时间轴（睡眠、停留/行程/缺口、电脑与手机使用及并集总时长、专项运动、生理曲线、版本号） |
| `GET /api/v1/track/{YYYY-MM-DD}?view=matched` | 返回 `observed`（原始观测点）与 `matched`（行车贴路纠偏后）双图层 GeoJSON 及 GPX 导出 |
| `POST /api/v1/places` / `POST /api/v1/overrides` | 新增/编辑常去地点围栏，或对某次停留执行「仅改这一次名称」并自动触发当日重算 |
| `POST /api/v1/mihealth/login` / `sync` | 私网安全面板执行小米账号首次登录/2FA 验证（密码不落盘）及手动触发增量同步 |
| `POST /api/v1/journal/{YYYY-MM-DD}/render` | 渲染带标注轨迹图与个人日志 Markdown（自动保护手写段落） |
| `ALL /_AMapService/*` | 高德 JS API 2.0 服务端安全密钥反向代理（仅对已登录私网看板开放） |

---

## 八、旁路迁移与零丢点切换策略

1. **不动现役 `8082`**：现有的 `lifelog.service`（`8082`）与手机上的旧采集软件在开发期原封不动继续运行，确保切换前不丢一秒数据。
2. **按主键 `id` 只读增量追平**：`KnowMe Server` 启动后，后台导入器以只读模式读取旧 `lifelog.db`，严格按 **`SELECT ... FROM points WHERE id > ? ORDER BY id ASC`** 增量导入（绝不按 `ts` 时间戳过滤，确保离线迟到补传的历史点 100% 不漏），标记 `coord_sys='wgs84'` 并在空间计算时自动对齐至 `GCJ-02`。
3. **双轨验证后平滑退场**：待新 `KnowMe.apk` 安装到真机、关闭手机 VPN 跑满 24 小时确认轨迹认店、屏幕时长与耗电全部达标后，记录切换时间点，将手机数据源切为主来源，你即可安心卸载旧的三个后台软件。

---

## 九、仓库目录结构（Monorepo）

```text
KnowMe/
├── README.md                 # 项目简介与导航
├── DEVELOPMENT.md            # 本文档（v1.0 融合定稿开发规范）
├── .gitignore                # 严格排除 .env、*.jks、*.keystore、*.db、日志与个人产出物
├── .env.example              # 环境变量空值模板
├── server/                   # 小主机 7×24 Python 核心服务 (FastAPI + SQLite WAL)
│   ├── app/
│   │   ├── main_write.py     # :8090 上传、存活检查和七日手机轨迹
│   │   ├── main_private.py   # :8091 私网看板、查询管理与高德 JS 代理入口
│   │   ├── db.py             # SQLite WAL 12 张核心表、事务写入器与在线热备
│   │   ├── legacy_import.py  # 旧 lifelog.db 按 points.id 增量无损追平器
│   │   ├── spatial.py        # 缺口检测、停留聚合、三级店名匹配与高德无状态行车抓路
│   │   ├── mihealth_sync.py  # 封装 mihealth-api 免密续期与定时健康/运动/睡眠同步
│   │   ├── recompute.py      # 基于 day_state(input_rev, built_rev) 的跨日重算调度器
│   │   └── journal.py        # 轨迹渲染与保护手写区块的个人日志合稿器
│   ├── systemd/              # knowme-write.service & knowme-core.service 模板
│   └── requirements.txt
├── web/                      # 私有可视化看板前端（24h 时间轴 / 高德双图层地图 / 店名纠错 / 小米登录面板）
├── android/                  # KnowMe 单后台原生采集 App (Kotlin + 高德定位 SDK + UsageEvents)
├── desktop/                  # KnowMe Windows 单托盘轻量采集端 (软件焦点 + 空闲锁屏截断)
├── mcp/                      # KnowMe 本地只读 MCP Server
└── tests/                    # 批次幂等、跨零点切分、迟到重算与旧库追平自动化测试
```

---

## 十、开发实施顺序与用户配合清单

严格按照**「先立靶子（服务端），再拔最痛的刺（手机单 APK），再接身体与桌面」**的四步顺序推进：

| 步骤 | 我来开发与部署的内容 | 你需要配合提供的信息 / 操作 |
| :--- | :--- | :--- |
| **第 1 步　部署小主机和公网网关** | 将数据库、8090 公网网关、8091 私网看板与增量同步服务部署到小主机。配置 Tailscale Funnel 仅转发至 8090。 | 首次启用 Funnel 时完成服务商授权。可为指定手机开通原上传码，或使用私网看板签发的独立授权。 |
| **第 2 步：Android 单后台 `KnowMe.apk`** *(第二优先，解放手机)* | 1. 在本地生成固定正式签名证书（保存在仓库外安全目录），输出固定的 `PackageName` 与签名 `SHA1`；<br>2. 完成高德定位 SDK（现场 Wi-Fi 认店 + 持续精准定位）+ `UsageEvents` 屏幕采集 + 离线幂等队列 + 澎湃 OS 保活自检页，打包签名 APK。 | **配合 2 分钟**：<br>1. 复制我生成的 `PackageName` 和 `SHA1`，去高德控制台 `KnowMe` 应用下新建 1 个 **「Android 平台」Key** 发给我填进编译配置；<br>2. 手机安装 APK，按首页绿灯引导开好权限并验收后，关掉旧的 3 个后台。 |
| **第 3 步：小米运动健康接入 + 私有 Web 看板** *(无需重新逆向)* | 1. 直接整合小主机现成的 `mihealth-api` 协议模块（强制直连绕过 `7897` 代理），做好运动、睡眠分期、心率/血氧/压力入库与定时对账；<br>2. 上线 `:8091` 私有 Web 看板（24h 多轨时间轴 + 高德地图 + 小米自助登录弹窗）。 | **无需发密码给我（安全第一）**：<br>• 打开我给你的私网看板「小米健康连接」面板，**你自己输入一次小米账号密码和手机收到的短信 2FA 验证码**（密码当场销毁不落盘，小主机只存 `passToken` 自动续期）。 |
| **第 4 步：Windows 单托盘端 + 自动日志合稿与 MCP** *(收官闭环)* | 1. 交付 Windows 轻量单托盘采集程序，开机自启同步电脑软件与窗口时长；<br>2. 交付手写保护版每日 Markdown 日志生成器与本地 `KnowMe MCP` 服务。 | **可选配置**：<br>• 确认桌面端是否开启「窗口标题/网页域名」记录开关；<br>• 如需在客观数据日报外附带一段 AI 点评摘要，提供一个 DeepSeek / OpenAI 兼容 API Key（不配也可纯本地零成本生成完整客观数据日志）。 |
