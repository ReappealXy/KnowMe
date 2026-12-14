# KnowMe 3.0.0 电脑版

2026-12-14 · Windows x64 · [开源声明](../clients/windows/v3/NOTICE.md) · [GPL 许可](../clients/windows/v3/LICENSE)

## 安装与旧数据

1. 请备份原来的生活记录目录和手写日记。在 Windows 启动应用里关闭旧版 KnowMe 自启，从托盘退出旧版。新版会检查同一用户下的采集互斥锁，避免两份程序一起写记录。
2. 使用 `releases/windows/KnowMe-Setup-v3.0.0-x64.exe`。默认装在独立目录，保留旧版安装。需要 WebView2 运行时。打开「设置」检查原有服务地址、生活记录路径和同步状态。需要时再启用新版开机自启。
3. 需要网页记录时，在外部 Chrome 或 Edge 扩展管理页使用安装目录中的 `browser_extension`。已有旧扩展时只保留一个启用的副本。若同时有两份扩展上报，就可能干扰网页归属。
4. 「生活」和「网页」继续使用原数据目录及旧版历史。应用运行、后台、专注和活跃这组新指标从新版开始记录。旧版没有足够信息区分这些时长，因此保留原记录，不推算缺失值。日记页的手写草稿保存在新版界面自己的本地存储中，切换前请先保存旧版未保存的草稿。
5. 手机和原有服务器可继续使用。街道底图需要更新私网服务的 `server/app/main_private.py` 并配置高德 Web 服务密钥。点击「启用高德底图」后，服务端向高德请求当前视野中心和缩放级别的图片。旧服务仍可显示线路和回放。未在真实服务器上执行部署。

## 时间怎么看

| 位置 | 含义 |
| --- | --- |
| 概览 | 今日记录和键鼠活跃。开着软件不操作时，两者会分开。 |
| 软件、统计 | 按软件分别看窗口、后台、专注和排行。几个进程同时运行时，运行时长可以重叠。 |
| 时间轴 | 看当前选中的窗口、活跃和挂机状态，可缩放和回放。 |
| 生活 | 查看原有电脑前台、网页、手机、睡眠、运动和行程。手机与电脑同时使用只算一段屏幕时间。 |
| 网页、手机、足迹、健康、日记 | 按日期查看详细数据。影音、阅读和手柄标注单独保留在本机。 |

软件引擎约每 5 秒采样。两次采样之间切出去又切回的短操作可能看不到。空闲超过 5 分钟时，活跃时间会回退到最后输入，专注仍能保留。超过 10 秒的采样间隔和时钟回拨不补记空白。休眠、异常退出及跨日有独立测试。

生活记录约每 0.5 秒检查前台，按时间戳计算。普通应用闲置 5 分钟、识别出的阅读器闲置 15 分钟后退回最后确认点。影音默认连续无操作上限 120 分钟。分屏播放不覆盖编辑器的前台记录。生活记录上传至少延后 5 分钟，避免尚未确认的闲置片段被提前同步。

**隐私和备份**　暂停影响两套计时，软件记录到下一次采样时停止。「生活记录与同步」里的排除和擦除只影响生活记录。软件页的隐藏只改变展示。软件统计数据库在 `%APPDATA%\com.rexy.knowme.desktop`，与旧生活记录目录分开。设置里的软件数据库备份与恢复只处理前者。更换电脑请另外备份生活记录目录和日记。若需要彻底停止全部记录，可从托盘退出。

## 测试结果

| 检查 | 结果 |
| --- | --- |
| Rust | 449 项通过，5 项需外部数据库样本的性能和验收用例按原设置跳过。包含闲置、锁屏、休眠、跨日、系统时钟回拨、进程归并和历史库升级。 |
| React 和 TypeScript | 类型检查与正式构建通过。77 个前端测试文件，共 3,546 项通过。 |
| Python 与原 Windows 脚本 | 57 项 Python 和 26 项 JavaScript 通过，包含网页隐私、记录去重、同步与日记保护。 |
| 外部 Google Chrome | 用模拟数据核对 13 个页面和悬浮卡，覆盖浅色与深色、时间轴回放、设置、暂停恢复、离线和空轨迹。 |
| 随包自检 | 主程序 `--verify-package` 通过。伴随程序 `--self-test` 完成 11 次请求和 8 组校验，使用临时目录。 |

未安装覆盖现有程序，未启动 WebView 验证，未读取真实活动记录或登录账号。未实测不同硬件、真实长时间使用误差、线上地图和健康服务、在线升级或系统开机自启。安装包未做 Windows Authenticode 签名。更新入口指向 KnowMe 自己的 GitHub 发布渠道，本次没有上传发布清单或安装包。用于后续升级校验的公钥已写入配置，私钥仅在构建者本机的 `%USERPROFILE%\.tauri\knowme-desktop-3.key`，请单独妥善保管。

安装包 SHA-256 为 `C5C55F6959942D0707141BC6A37DC7E17EB23DF438B28674A292518F0AA7C85A`。

## 构建和复测

在 Windows x64 使用 Node.js 22.20、Python 3.11、Rust stable MSVC、Visual C++ 14.44、Windows SDK 10.0.22621、Inno Setup 6 或相容版本。使用能找到 cl、link 和 rc 的 PowerShell 运行构建。构建脚本在 releases 下建立隔离的 Python 环境。前端与 Rust 依赖使用项目锁文件。浏览器复测额外需要 Python Playwright 和已安装的 Google Chrome。

```powershell
powershell -ExecutionPolicy Bypass -File clients/windows/v3/build.ps1
python -m pytest -q
node --test tests/test_browser_extension.js tests/test_desktop_ui_helpers.cjs tests/test_hud_ui.cjs tests/test_review.cjs
Push-Location clients/windows/v3
npm.cmd run test -- --maxWorkers=3
cargo test --manifest-path src-tauri/Cargo.toml --locked --release --features custom-protocol --lib --tests
python -X utf8 scripts/check-desktop-chrome.py
python -X utf8 scripts/check-life-chrome.py
Pop-Location
```

正式分发时附上 `KnowMe-v3.0.0-source.zip` 和开源许可。源码保留原项目的数据库升级测试样本，这些样本由模拟进程生成，均非个人数据。

## Git 提交说明

| 步骤 | Summary | Description | 大白话 |
| --- | --- | --- | --- |
| 1 | 引入 KnowMe 3 桌面与计时核心 | 基于 GST v0.5.3 接入 Rust、Tauri、React，使用独立应用身份、图标和更新渠道。 | 打开新版就能使用原有七页和计时功能。 |
| 2 | 接回网页、生活历史和同步 | 通过本地管道连接采集服务，沿用原配置和队列，修复闲置回扣、扩展隐私和上传确认。 | 旧数据能看，上传失败不会误删待传记录。 |
| 3 | 保留前台记录并单列活动 | 区分影音、阅读和手柄活动，保留屏幕时长区间去重。 | 边看视频边写东西，两边的使用情况都有迹可查。 |
| 4 | 整合六个生活页面与高德底图 | 接入手机、网页、足迹、睡眠、运动、健康、日记与私网设置，增加按需加载的地图接口。 | 查软件、看行程和写日记都在一个窗口。 |
| 5 | 完成桌面交互和安装校验 | 增加托盘卡、快捷唤醒、双端暂停、独立安装、源码与回归检查。 | 新旧版本可分开安装，真正记录时只运行一份。 |
