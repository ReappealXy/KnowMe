# 知我测试

独立的 Android 手表测试应用，包名 `com.rexy.knowme.watchtest`。它与 KnowMe 手机客户端独立安装，运行时无需连接电脑或手机。

## 在表上测试

1. 戴好手表，打开「知我测试」，点「开始测试」，按系统提示允许使用身体传感器。留意是否有一次短振动。
2. 保持手腕静止，前 20 秒观察心率数字。应用会尝试把界面移到后台。若仍停在测试页，可按表冠返回表盘。
3. 从开始算满 60 秒后，重新打开应用查看结果。如需提前结束，在测试页点「停止」。

数字代表收到的有效心率样本次数。传感器可能只在读数发生变化时回报，零次不能单独证明设备不支持。后台计数只接受界面隐藏 2 秒后产生的新样本。「非交互」表示收到后台样本时系统报告屏幕处于非交互状态，可能包括息屏显示。

测试期间使用 Android 健康类前台服务，短暂保持处理器运行，后台阶段不要求亮屏。这个实验只能验证短时后台测量。完成后自动停止服务、注销监听、释放唤醒锁并清除当前心率。汇总计数只在本次进程中供界面查看，系统诊断日志中仅写入状态和计数，不写心率数值。应用不申请联网、位置或存储权限。

## 0.1.2 真机结果

Xiaomi Watch 6 eSIM（M2522W1），Android 15，系统 OS4.0.52.0.VQFALTECNXM，480 × 480。应用通过无线 ADB 安装，在已授予身体传感器权限的情况下复测。

| 检查项 | 结果 |
| --- | --- |
| 打开界面 | 冷启动成功，修复了窗口初始化之前调用全屏设置导致的闪退 |
| 振动 | 在应用可见时请求一次 220 毫秒振动，系统返回 finished |
| 前台 | 第 9 秒出现有效读数，共 8 次 |
| 后台 | 第 20 秒隐藏界面，第 22 秒收到新的有效读数，共 29 次，其中 24 次在系统非交互时收到 |
| 结束 | 第 60 秒停止，已核验服务退出及唤醒锁释放 |

这些计数来自一次测试。尚未验证全天运行、耗电、后台振动或自动推送。首次授权后曾有一次振动请求被系统忽略。已改为等界面重新获得焦点再触发，尚未重新走首次授权流程。

## 构建与核验

需要 JDK 17 或 21，以及 Android SDK 平台 35、Build Tools 35.0.0 和 Platform Tools。可通过 `ANDROID_HOME` 或脚本的 `-Sdk` 参数指定 SDK。脚本会在本机用户目录下的 `%LOCALAPPDATA%\KnowMe\WatchTest` 生成专用测试密钥，仅用于本地测试。

在仓库根目录运行以下命令。先用 `adb devices -l` 确认只有一台 M2522W1 在线，脚本按该行的连接编号选择目标，避免误连手机。

```powershell
.\clients\watchtest\build.ps1
adb devices -l
$rows = @(adb devices -l | Where-Object { $_ -match 'model:M2522W1\s' })
if ($rows.Count -ne 1 -or $rows[0] -notmatch 'transport_id:(\d+)') { throw '请检查手表连接' }
$id = $Matches[1]
adb -t $id install -r .\clients\watchtest\build\KnowMe-WatchTest.apk
adb -t $id shell am start -n com.rexy.knowme.watchtest/.MainActivity
adb -t $id logcat -d -s KnowMeTrial:I
```

日志中 `registered` 表示注册传感器成功，`foreground` 和 `background` 是有效样本计数，`noninteractive` 是其中非交互状态的后台样本计数。振动请求是否能感受到需要佩戴者确认。
