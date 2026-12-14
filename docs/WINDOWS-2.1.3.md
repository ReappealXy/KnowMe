# KnowMe Windows 2.1.3

本次只更新 Windows 客户端。安装包位于 `releases/windows/KnowMe-Setup-v2.1.3-x64.exe`。构建使用独立临时目录，保留旧安装包。未执行安装，未修改用户数据库或服务器。

## 1. 托盘和主题

**Git Summary**　修复托盘悬浮窗空白，默认启用亮色。

**Description**　等待页面加载完成，在 Windows 界面线程中定位并显示窗体，让内部控件一起恢复绘制。保留免激活、悬停延迟和防闪处理。旧版首次升级时统一使用亮色，此后保留手动选择，主窗口和托盘共用主题。

**大白话**　鼠标移到托盘图标上时，软件会等内容准备好再显示。升级后先看到浅色，之后仍能切换深色。

## 2. 窗口布局

**Git Summary**　适配窗口缩放、高分屏和页面底部间距。

**Description**　按系统缩放比例计算最小窗口，目标大小为 760 × 520 逻辑像素。顶栏、侧栏和页面内容按实际可用宽度排列。窄窗口下五项统计改成上三下二，长文字换行。主滚动区底部预留 64 像素，展开列表底部预留 20 像素。

**大白话**　缩小窗口时按钮和文字会让出空间，滚到最后一行也不会贴着窗口底边。

## 3. 生活回顾和时间轴

**Git Summary**　首页默认显示生活回顾，保留可交互的多轨时间轴。

**Description**　按时间展示睡眠、醒来、位置、出行、运动及设备活动。展开可查看应用与时长，也能跳转到对应时间轴区间。复用项目现有的 DawnUI 分段控件和弹簧动画。多轨图支持悬停、单击锁定、拖选、滚轮缩放、平移和 Esc 解锁。手机按 15 分钟分组，颜色越深表示使用越久。所选范围内没有专项运动时隐藏运动轨。斜纹表示未来时间。

**大白话**　打开首页先看一天做了什么。想查某段时间用了哪些软件，再展开或切换到多轨图。

## 4. 时长和重复记录

**Git Summary**　修正电脑、手机、屏幕总时长和跨小时汇总。

**Description**　同一台电脑的前台记录按开始时间处理，先计入的区间享有优先权，完全覆盖的记录不增加切换次数。保留原始数据。回顾、轨道和选区按时间范围合并重叠记录。电脑与手机同时使用时，屏幕总时长只计算一次。分时列表在整点拆分跨小时记录。切换日期时清除上一天的临时数据。

**大白话**　11:24 到 16:43 最多 5 小时 19 分钟，重复的 50 分钟不再多算。下午两点这一栏也不会出现超过一小时的电脑使用时间。

## 5. 验收和打包

**Git Summary**　增加 Windows 回归测试，生成 2.1.3 安装包。

**Description**　新增托盘、主题、时长和时间轴用例。用模拟数据在外部 Google Chrome 检查六个页面、两种回顾视图和托盘内容。构建后比对七个界面文件的 SHA-256，并对构建目录再次运行 Chrome 测试。

**大白话**　核对了窗口大小、时间计算和常用操作。没有安装或启动正式客户端，因此尚未实际观察安装后的系统托盘悬浮效果。

| 测试 | 结果 |
| --- | --- |
| Python | 37 项通过，含独立 WinForms 窗体的绘制、焦点和缩放验证 |
| JavaScript | 26 项通过，含重复记录、跨日、空数据及缩放边界 |
| 外部 Chrome | 760、896、960、980、1080、1280 像素宽度通过，额外检查 760 × 520 和底部留白 |
| 安装包 | PyInstaller 与 Inno Setup 构建成功，界面文件一致 |

### 复测命令

在具备项目依赖、Google Chrome、Python Playwright 和 Inno Setup 的 Windows 开发环境中运行。

```powershell
python -m pytest -q
node --test tests/test_browser_extension.js tests/test_desktop_ui_helpers.cjs tests/test_hud_ui.cjs tests/test_review.cjs
python tests/check_desktop_chrome.py
& .\clients\windows\build_exe.ps1
$env:KNOWME_UI_DIR = "$env:TEMP\knowme_v213_build\pyi_dist\KnowMe\_internal\desktop_ui"
python tests/check_desktop_chrome.py
```

Chrome 验收脚本只使用虚构数据。原生窗体和页面内容分开验证，没有启动 WebView 或调用真实服务。
