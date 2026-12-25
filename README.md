# KnowMe（知我）

[Android 1.7.1](docs/ANDROID-1.7.1.md) 修复了 1.7.0 点图标后立即闪退的问题。请直接覆盖安装，保留原手机上传码和本机记录。手机继续优先显示[已下载的健康、时间轴、历史统计、轨迹和日记](docs/ANDROID-1.7.0.md)，再按需向服务器检查更新。[Windows 3.0.3](docs/WINDOWS-3.0.3.md) 保留使用中的高德底图，也可与手机共用服务器日记。

Windows 3.0.2 配合新版私网服务，可查看小米健康同步进度，并在道路纠偏时保留通勤两端的实测路线。详见 [3.0.2 更新与测试](docs/WINDOWS-3.0.2.md)。足迹页支持[地点停留汇总、公司工时估算和可缩放的高德地图](docs/WINDOWS-3.0.1.md)。

电脑版使用 [Global Software Timer v0.5.3](https://github.com/Awes0meE/Global-Software-Timer/tree/v0.5.3) 的桌面界面与计时核心，接回 KnowMe 的网页、手机、足迹、健康与日记。先从托盘退出 KnowMe，再运行安装包。程序沿用原目录和自启设置。旧记录在「生活」中，新软件统计从首次启动开始。参阅 [桌面版使用和构建说明](docs/WINDOWS-3.0.0.md) 和 [开源声明](clients/windows/v3/NOTICE.md)。在仓库根目录运行 `powershell -ExecutionPolicy Bypass -File clients/windows/v3/build.ps1` 可构建新版。下文的旧版桌面构建脚本仍用于 2.1.4。

Windows 2.1.4 的升级注意事项、构建依赖与验收步骤见 [桌面端修复说明](docs/WINDOWS-2.1.4.md)。

Android 1.5.1 只保留[精准模式](docs/ANDROID-1.5.1.md)。开启记录后，静止时约每 30 秒请求一次定位，移动时约 20 秒一次，快速移动时约 8 秒一次。可以在高德街道地图上查看最近七天的路线、停留地点和行程回放。首次进入「轨迹」页时点「启用高德地图」。详见[地图使用和升级说明](docs/ANDROID-1.5.0.md)。

主空间只需安装一份 KnowMe。开启[双开时长](docs/ANDROID-1.4.0.md)后，手机会自动补计主屏上的微信和抖音，去重后按原设置同步到服务器。从 1.2.0 升级时，请先按 [1.3.0 的说明](docs/ANDROID-1.3.0.md)保存服务器连接。

> **本地优先的 7×24 全维度个人数字记忆与 Lifelog 系统**  
> 单后台无感记录 **空间轨迹与停留店名**、**Android 与 Windows 屏幕应用时长**、**小米穿戴运动/睡眠分期/11 项生理指标**，并自动生成 **手写保护的每日 Markdown 复盘档案**。

---

## 核心特性

1. **一端仅挂一个轻量后台**
   - **Android 端 (`clients/android/`)** 通过 HTTPS 同步定位和应用前台时段。手机上可以查看最近七天的轨迹，并用 Android 系统应用统计和解锁时长估算对照 KnowMe 记录。
   - **Windows 端 (`clients/windows/`)**：无边框暗曜流光原生桌面舱 `KnowMe.exe`（Edge WebView2 硬件加速渲染 + DWM 原生圆角 + 240Hz 原生无边框拖拽与八向缩放 + 提取本机 `.exe` 真实高清图标 + 24h 时间激光轴 + 自定义本地缓存目录迁移 + 单击右下角托盘弹出迷你悬浮 HUD + 智能升级版中文安装向导 `KnowMe-Setup-v2.1.0-x64.exe`）。
2. **指定手机共用上传码，私网管理单独授权**
   - **`:8090` 公网网关** 经 HTTPS 代理提供设备上传、存活检查与[手机接口](docs/ANDROID-1.6.1.md)。默认上传码只能上传。配置 `KNOWME_MOBILE_LIFE_SOURCE` 后，指定手机的唯一上传码还可访问生活记录。电脑上传码和七天轨迹码保持原权限。独立授权仅在私网管理。
   - **`:8091` 私网核心与看板**：仅限局域网 / VPN 私网访问，提供全维可视化看板、高德 JS API 2.0 服务端安全代理、常去地点围栏管理、小米运动健康真浏览器扫码绑定与大模型动态配置。
3. **五级空间认店与轨迹纠偏**
   - 基站回跳与双向折返尖峰清洗 → 停留时间精度加权质心聚类 → 驾车行程高德道路贴路纠偏（`/v4/grasproad/driving`）→ 五级认店（单次人工修正 > 私人常去围栏 > 现场 Wi-Fi 认店投票 > 本地网格逆地理缓存 > 大模型多模态常识裁判）。
4. **小米穿戴全维同步与手写保护日报**
   - 内置真浏览器官方扫码一键提取长效 `passToken` 免密续期，自动同步专项运动、睡眠分期（含午睡小憩合并）及步数、热量、中高强度、有效站立、心率/静息心率、压力、血氧、体重、耳机听音时长、7 日元气值等 11 项指标。
   - 自动生成 `<!-- KNOWME:AUTO:START --> ... <!-- KNOWME:AUTO:END -->` 隔离的客观日报区块，100% 保护手写段落不被覆盖；配套零依赖 `mcp/` 服务供 AI Agent 随时检索个人记忆。

---

## 工程目录架构（Repository Structure）

```text
KnowMe/
├── README.md                     # 项目总览、目录导航与构建运行指南
├── .env.example                  # 服务端环境变量配置模板（严禁提交真实 .env）
├── .gitignore                    # Git 忽略规则（自动排除密钥、数据库与二进制产物）
├── pyproject.toml                # Python 包路径与 Pytest 测试配置
│
├── server/                       # 服务端核心（7×24 常驻 Linux 小主机 / 服务器）
│   ├── app/
│   │   ├── main_write.py         # :8090 上传、七天轨迹和手机接口入口
│   │   ├── mobile.py             # 手机授权、记录查询、日记与地点编辑
│   │   ├── track.py              # 电脑和手机共用的轨迹 GeoJSON 格式
│   │   ├── main_private.py       # :8091 私网查询、看板、扫码绑定与高德安全代理
│   │   ├── db.py                 # SQLite WAL 存储、幂等写入、跨午夜切分与区间去重并集
│   │   ├── spatial.py            # 轨迹清洗、停留聚类、道路纠偏与五级语义认店引擎
│   │   ├── amap_client.py        # 高德 Web 服务客户端（逆地理、周边 POI、抓路纠偏）
│   │   ├── llm_client.py         # OpenAI / DeepSeek 兼容多模态常识认店客户端
│   │   ├── mihealth_bridge.py    # 小米运动健康真浏览器扫码鉴权与 11 项体征增量同步
│   │   ├── journal.py            # 手写保护的每日 Markdown 档案渲染与安全合并器
│   │   ├── legacy_import.py      # 旧版 lifelog.db 增量无损迁移器
│   │   └── worker.py             # 后台异步重算、定时手环同步与 SQLite 在线备份线程
│   ├── systemd/                  # systemd --user 双服务单元文件
│   └── requirements.txt
│
├── web/                          # :8091 私网可视化全景看板前端
│   ├── index.html                # 今日全景（24h 多轨时间轴）/ 足迹地图 / 连接与 AI 设置
│   ├── style.css
│   └── app.js
│
├── clients/                      # 各终端采集客户端源码
│   ├── android/                  # Android 单后台采集端源码 (Kotlin, minSdk 26, targetSdk 35)
│   │   ├── app/src/main/         # AmapLocationTracker + UsageEventsTracker + CollectorService
│   │   └── build_apk.ps1         # 一键编译签名输出至 releases/android/
│   └── windows/                  # Windows 桌面数字生命舱与正规安装包工程
│       ├── desktop_ui/           # 暗曜/昼白双主题无边框界面 + 右下角托盘迷你悬浮 HUD
│       ├── installer/            # Inno Setup 6 完整中文安装工程 (许可协议/快捷方式/knowme://协议/卸载器)
│       ├── icon_candidates/      # 5 款候选桌面高清图标 (.png + 多尺寸 .ico)
│       ├── assets/               # 当前生效应用图标与安装向导横幅资源
│       ├── knowme_gui.py         # Edge WebView2 无边框主程序、DWM 圆角、Win32 托盘与本地代理桥
│       ├── knowme_tray.py        # Win32 前台窗口/锁屏/闲置采集核心、隐私黑名单与时间橡皮擦
│       ├── win_icons.py          # Win32 原生 .exe 进程高清图标提取与本地缓存引擎
│       ├── select_icon.ps1       # 一键切换 1~5 号候选图标脚本
│       └── build_exe.ps1         # PyInstaller + Inno Setup 6 一键打包完整中文安装程序
│
├── mcp/
│   └── server.py                 # 本地只读 MCP 服务（stdio JSON-RPC 2.0，零第三方依赖）
│
├── tests/
│   └── test_server_core.py       # 服务端核心单元与集成测试套件
│
├── docs/
│   └── ARCHITECTURE.md           # 详细系统技术规范、数据库表结构与接口契约文档
│
└── releases/                     # [本地构建产物，已被 .gitignore 忽略]
    ├── android/                  # 当前最新编译的 Android 安装包 (.apk)
    └── windows/                  # 当前最新编译的 Windows 标准安装程序 (KnowMe-Setup-v2.1.0-x64.exe)
```

---

## 快速开发与构建指南

### 1. 服务端与自动化测试 (`server/`, `tests/`)
```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r server/requirements.txt
cp .env.example .env   # 填入设备 Token、高德 Key 与可选 LLM Key

# 运行全套单元测试
pytest -v

# 本地启动双服务
uvicorn server.app.main_write:create_write_app --factory --host 127.0.0.1 --port 8090
uvicorn server.app.main_private:create_private_app --factory --host 0.0.0.0 --port 8091
```

### 2. 编译 Windows 桌面客户端与完整安装程序 (`clients/windows/`)
```powershell
# 可选：在 1~5 号候选图标之间切换（默认 #1 小黑·时间轨迹搬运工）
.\clients\windows\select_icon.ps1 -Icon 1

python -m pip install -r clients/windows/requirements-media.txt

# 一键编译桌面端与 Inno Setup 6 简体中文标准安装包
.\clients\windows\build_exe.ps1
# 产物输出至：releases\windows\KnowMe-Setup-v2.1.0-x64.exe
```
> 安装向导包含完整中文用户许可协议（EULA）、自定义安装目录、桌面与开始菜单快捷方式、开机自动静默驻留托盘、`knowme://` 系统级唤醒协议注册及标准 Windows「已安装的应用」卸载程序；运行时配置与离线队列保存在 `%LOCALAPPDATA%\KnowMe\`，升级安装自动无损继承。

### 3. 编译 Android 客户端 (`clients/android/`)
在 `clients/android/local.properties`（已被 `.gitignore` 忽略）配置 `sdk.dir`、`AMAP_ANDROID_KEY` 及可选预填网关后执行：
```powershell
.\clients\android\build_apk.ps1
# 产物输出至：releases\android\KnowMe-latest.apk
```

---

## 隐私与密钥隔离说明

本仓库设计严格遵循**「代码与个人机密物理分离」**原则，以下文件均已通过 `.gitignore` 强制排除，绝不进入版本控制：
- 服务端运行密钥与数据库：`.env`、`data/*.db`、`backups/`
- Android 本地配置与签名证书：`clients/android/local.properties`、`*.jks`、`keystore.properties`
- Windows 端本地凭证与队列：`%LOCALAPPDATA%\KnowMe\desktop_config.json`、`pc_queue.db`
- 编译二进制安装包：`releases/`、`*.apk`、`*.exe`

更详细的系统架构设计请参阅 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。
