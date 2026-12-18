# KnowMe 手表开发与真机交接文档

> **最后更新**：2026-12-18  
> **当前阶段**：硬件与系统边界摸底已全部完成；正式手表独立应用 **KnowMe Watch（`com.rexy.knowme.watch` v1.0.1）** 已完成首版开发、编译签名与真机验证。

---

## 一、设备与连接规范

- **型号**：Xiaomi Watch 6 eSIM（`M2522W1`）
- **系统**：Android 15 / API 35；OS4.0.52.0.VQFALTECNXM；480 × 480 圆形 AMOLED；左侧旋转表冠。
- **本机工具链**：Windows，Android SDK `D:\Environment\android-sdk`（Platform 35 / Build-Tools 35.0.0），JDK 21 `D:\Environment\jdk-21`。
- **无线 ADB 规范**：
  - 使用 `adb devices -l` 筛选 `model:M2522W1` 并提取 `transport_id` 通过 `adb -t <id>` 操作；安装前必查 `getprop ro.product.model` 等于 `M2522W1`。
  - 息屏一段时间后无线调试可能短暂离线，需要用户点亮表盘或重新开启“无线调试”后通过 `adb mdns services` 重连。
  - **严禁**回显 MAC、配对码、IP 端口凭据，严禁解绑或重置手表。

---

## 二、真机实测总结论（全部已落地验证）

### 1. 传感器与 Health Connect 边界（`clients/watchtest` 0.2.0 实测）
- **可直接本地读取**：
  - 标准实时心率 `android.sensor.heart_rate`（单独订阅前/后台/息屏稳定可读；**禁止与 6 路原始 PPG 并发**，并发会抢占通道导致心率样本无效）；
  - 离腕检测 `android.sensor.low_latency_offbody_detect`（2/2/1 有回传）；
  - 加速度计 / 陀螺仪（高频稳定回传）；
  - 小米皮肤温度 `com.xiaomi.sensor.skin_temperature`（1/1/1 有非零回传，标度未验证）；
  - 6 路原始 PPG 光电通道（绿/红/红外/环境光等 5～25Hz 持续回传，仅属原始光学信号，不可直接视为血氧）；
  - 小米心电 `com.xiaomi.sensor.ecg`（静止未触表冠时 74/74/0 仅零值）；步数/迈步已注册待走动复测。
- **手表本地不可读取**：
  - **Health Connect 全部 10 类历史数据服务不可用**：虽然系统含 `com.android.healthconnect.controller`，但设备带 `android.hardware.type.watch`，Android 15 返回 `HealthConnectManager == null`。
  - 睡眠（`miwear.sleep`）、压力（`miwear.press`）、元气值（`miwear.vitality`）、血氧（`miwear.oxygen`）锁在小米私有组件中，无第三方手表本地公开接口；云端同步（服务端 `server/app/mihealth_bridge.py` 已支持 `stress` / `vitality_7d` / `sleep` / `resting_hr` / `spo2`）天然存在分钟级延迟，无法毫秒级同步。

### 2. 息屏弹卡、后台周期唤醒与表冠交互（`clients/watchtest` 0.2.1～0.2.3 实测）
- **息屏全屏弹卡**：通过高优先级通知 + `fullScreenIntent` + `showWhenLocked` + `turnScreenOn`，实测在息屏状态下 **162～241ms** 直接亮屏弹出 480×480 全屏大字卡片并触发震动。
- **Android 15 后台 FGS 关键限制与解法**：
  - 冷后台通过非精确 `AlarmManager` 临时 `startForegroundService` 会触发 `ForegroundServiceStartNotAllowedException`，且后台进程传感器被系统静音（0.2.2 实测心率 0/0）。
  - 改为 **单轻量健康前台服务 + 间歇休眠期间零传感器零唤醒锁 + 周期短抽 20 秒**（0.2.3 实测）：3 轮息屏唤醒全部存活，分别读到 `8/8`、`9/9`、`6/6` 有效心率样本，准确区分在腕静止/活动，末轮息屏自动弹卡并退出服务，全程掉电仅 **1%（86%→85%）**。
- **左侧旋转表冠**：需监听 `SOURCE_ROTARY_ENCODER` 的 `ACTION_SCROLL`（`AXIS_SCROLL`），并主动调用 `HapticFeedbackConstants.SEGMENT_FREQUENT_TICK` + `VibrationEffect.EFFECT_TICK` 才能还原小米系统原生表冠刻度震感。

---

## 三、正式产品现状：KnowMe Watch v1.0.1（`clients/watch/`）

用户明确最终产品定位为 **“知我版 Motivation”**：V1.0 先聚焦手表本地零延迟心率 + 离腕 + 动静 + 深夜时间线，通过 480×480 活体动效卡片（AGSL Shader / Canvas 粒子 / 呼吸球 / 线性马达触觉）在情绪波动或熬夜当下及时陪伴。

### 相关产出路径
- **正式开发文档**：[docs/WATCH-1.0.0.md](WATCH-1.0.0.md)（已归档 3 张概念图至 `docs/assets/watch-v1/`）
- **480×480 HTML 动效交互原型**：[docs/watch-prototype/index.html](watch-prototype/index.html)
- **文案调研参考**：[docs/WATCH-QUOTES-REFERENCE.md](WATCH-QUOTES-REFERENCE.md)
- **正式手表应用工程**：`clients/watch/`（独立包名 `com.rexy.knowme.watch`，独立密钥 `%LOCALAPPDATA%\KnowMe\Watch\knowme-watch-local.jks`，编译脚本 `clients/watch/build.ps1`）

### v1.0.1 已落地功能
1. **极简首页（`MainActivity`）**：只保留活体心跳光环、状态/心率摘要、「开启/暂停守护」主按钮与唯一「设置」入口；
2. **统一设置中心（`SettingsActivity`）**：收纳「样式与字体 / 我的文案库 / 立即预览卡片」二级入口，以及静态心率阈值刻度盘（75～140 bpm）、**卡片停留时长（默认 10 秒，可选 5s / 10s / 15s / 30s / 手动关闭）**、守护频率（平衡 3 分 / 省电 10 分 / 全时敏锐）、深夜未睡时间与开关、冷却/每日上限、表冠刻度震感与全屏通知权限；
3. **480×480 圆形安全区防裁切排版**：全 5 页收窄横向宽度并增加上下滚动安全留白，防止文字和控件被圆弧截断；
4. **超时自动收入状态栏（`CardActivity` + `CardNotifier`）**：卡片弹出后默认 10 秒未点击自动关闭退回初始页，同时静默保留通知在状态栏，稍后点开可复看；用户主动操作则取消倒计时，主动关闭则清除通知；
5. **活体动效与触觉体系（`AmbientBackdropView` + `WatchChrome`）**：四套皮肤（深海呼吸 AGSL 流体 / 午夜月光星尘 / 落日暖金 AGSL 热浪 / 黑金杂志双弧展开）、三种字体、15 秒互动流体呼吸球、表冠滚动 + 线性马达刻度震感 + 左侧发光弧形滚动条；
6. **心跳分桶名家原句 + 脉搏注脚（`WatchStore` + `GuardianService`）**：按静坐心率飙高 / 飙高回落 / 深夜未眠 / 开心高光映射名家短句与作者署名，卡片顶部展示真实脉搏注脚；支持手表端随时新增/删除自定义文案。

---

## 四、后续待办与演进方向

1. **文案持续打磨**：用户表示后续会继续亲自挑选/补充更契合个人心境的文案库（也可通过「我的文案」随时在手表或未来 V1.1 网页/手机端批量维护）。
2. **真机续航长测**：建议在手表上实测「智能平衡（3 分）」与「全时敏锐（连续监听）」各 1～2 小时的真实耗电，确定日常默认档位。
3. **V1.1 跨端联动（预留）**：接入 KnowMe `:8090` 网关与私网 `:8091` 陪伴工坊——手表异步同步文案库与情绪标记，小主机下发电脑/手机活跃状态（进一步提高深夜未睡精准度）及 `mihealth_bridge.py` 同步的睡眠、压力、元气值作为场景底色。
