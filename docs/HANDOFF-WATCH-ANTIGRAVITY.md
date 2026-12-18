# KnowMe 手表测试交接

给 Antigravity 继续开发使用。目标是先把 Xiaomi Watch 6 eSIM 能读取的健康数据逐项测清楚，再决定 KnowMe 如何使用这些数据。用户要求只完成检测和测试，之后暂停；目前不做产品功能开发。

## 设备与连接

- 型号：Xiaomi Watch 6 eSIM，M2522W1。
- 系统：Android 15 / API 35；小米系统版本 OS4.0.52.0.VQFALTECNXM。
- 表盘尺寸：480 x 480。
- 电脑：Windows，SDK 位于 D:\Environment\android-sdk；JDK 位于 D:\Environment\jdk-21。
- 电脑通过 Wi-Fi 无线 ADB 已配对。工作时用 adb devices -l 查找 model:M2522W1，并用设备行中的 transport_id 作为 adb -t <id> 参数。设备有时短暂离线，过一会儿重新运行 adb devices -l 和 adb mdns services。
- 不要依赖聊天中早先的配对码、调试端口或 IP。它们会变化。不要在终端回显 MAC、配对码或无线 ADB 凭据。
- 不要解绑手表，也不要重置系统。若无线调试关闭，请用户在表上重新打开。连接后先核对 getprop ro.product.model 必须返回 M2522W1。

## 用户目标

用户已经明确希望全部检测：实时心率、累计步数/步数事件、睡眠、心理压力、血氧、皮肤温度、心电、光学脉搏/PPG，并了解能否读取静息心率、心率变异、运动、活动热量及呼吸频率。用户要求先完成检测和测试后暂停，下午再继续其它工作。

安全范围：只查看是否有传感器及是否能产生记录，不显示或持久化健康数值，不上传，不持续监控。当前唯一真实健康数值是心率测试页面上的即时数值；测试服务在 60 秒自动结束，不存储。可以给出每类“有信号/无信号/无记录/需要权限/接口不可用”的汇总。

## 已确认的真机结果

旧的测试 APK com.rexy.knowme.watchtest 已通过无线 ADB 安装和启动。第一次打开有崩溃，根因是在窗口 DecorView 创建前调用 getWindowInsetsController()。源码已改成 setContentView 后通过 dial.post(...) 隐藏系统栏。再次冷启动成功。

版本 0.1.2 的限时心率测试在手表上完成。有效心率在前台收到 8 次，在后台收到 29 次，其中 24 次在 Android 报告为 noninteractive 时收到。试验在 60 秒结束，服务退出并释放处理器唤醒锁。系统日志显示振动效果完成。这里的样本数是当时那一次测试结果，不是稳定频率或性能承诺。

运行前须用户佩戴手表并授权身体传感器。首次授权流程曾让一次振动被系统忽略。源码后来增加了等待权限窗口关闭、Activity 重新获得焦点后再启动的逻辑，但这条“首次授权 + 振动”流程尚未重新实测。

系统报告有标准 Android 心率与步数传感器，还枚举出小米专用 ECG、多个 PPG 通道、皮肤温度、陀螺仪和加速度计。被枚举不等于第三方应用有权读取或传感器会返回数据。目前只有标准心率数据已由应用成功读取。皮肤温度、心电和 PPG 均未验证；PPG 波形也不能直接视为血氧读数。

当前 APK 文件是最近一次成功构建的旧版本，源码随后已开始扩展。不要把旧 APK 当成已包含新的传感器/历史数据检测，也不要把旧 APK 的安装或启动记录当成本轮所有项目都已验证。

## 当前源码状态：尚未完成的 0.2.0

相关目录是 clients/watchtest/。独立的原生 Android 小应用，不要误接入 KnowMe 正式 Android 应用。

- AndroidManifest.xml 已升到版本 0.2.0，增加身体活动与 Health Connect 历史数据权限、权限说明入口，以及 ProbeActivity 的声明。
- src/com/rexy/knowme/watchtest/MainActivity.java 已增加“更多健康测试”的入口，点击后启动 ProbeActivity。
- src/com/rexy/knowme/watchtest/LiveProbe.java 是未接入页面的实时探针，计划枚举并观察标准心率、步数、离腕、加速度、角速度、小米皮肤温度、ECG、多个 PPG 通道。它只生成状态和计数，没有值汇总 UI。
- src/com/rexy/knowme/watchtest/HistoryProbe.java 是未接入页面的 Health Connect 只读探针，查询近 7 天的睡眠、血氧、心率、静息心率、HRV、步数、运动、活动热量、呼吸频率，每类最多读 1 条，只显示“有记录/无记录”等状态。
- 阻塞点：ProbeActivity.java 尚不存在。当前 Manifest 和 MainActivity 已引用它，所以现在源码状态不能构建成功。上一版 APK 仍旧可打开，但没有“更多健康测试”入口。
- 新源码从未构建、安装或进行真机测试。版本 0.2.0 的 Health Connect 权限未获用户授权，历史数据没有查过。
- 最新工作树还含上述四个文件的未提交修改/新增。不要丢弃或重置它们。

先检查 HistoryProbe.java 的 Health Connect 查询与 Android 15 API 签名是否正确，再写 ProbeActivity.java。Activity 应在表上显示进度和测试状态；明确、逐项请求活动识别、身体传感器以及 Health Connect 权限，处理用户拒绝、服务未安装/不可用和查询错误。Health Connect 的实际授权流程须对照 Android 35 SDK，不要仅靠 manifest 声明。LiveProbe 建议限时约 30 秒，并在结束或离开时立即 unregisterListener。持续读值期间不保留每个 SensorEvent，亦不要显示皮温、ECG、PPG 的原始数值或波形。对每项输出“可用/有样本/没有样本/未授权/不支持”及简短说明。

心理压力暂未有普通 Android 传感器或 Health Connect 记录探针。区分两条可能路径：手表是否直接提供实时压力 API，以及小米运动健康云端服务是否有历史压力数据。不能从心率推断读到了压力。小米开发者平台有云端睡眠、血氧、心率与压力接入入口，涉及开发者审核、用户授权、先同步至云端，属于另一条服务端路径，不是手表 APK 的直接 API。压力具体字段仍需官方确认。

## 构建及安装

用户已同意先测试，并允许手表授权。构建签名密钥是独立测试密钥，位于 %LOCALAPPDATA%\KnowMe\WatchTest\watchtest-debug.jks。只用于本测试 APK 更新，不得用于正式发布。

从仓库根目录执行：

~~~
.\clients\watchtest\build.ps1
$adb = 'D:\Environment\android-sdk\platform-tools\adb.exe'
$rows = @(& $adb devices -l | Where-Object { $_ -match 'model:M2522W1\s' })
if ($rows.Count -ne 1 -or $rows[0] -notmatch 'transport_id:(\d+)') {
    throw '请确认唯一在线设备为 M2522W1'
}
$id = $Matches[1]
& $adb -t $id shell getprop ro.product.model
& $adb -t $id install -r --no-incremental .\clients\watchtest\build\KnowMe-WatchTest.apk
& $adb -t $id shell am start -W -n com.rexy.knowme.watchtest/.MainActivity
~~~

读取最小日志时使用：

~~~
& $adb -t $id logcat -d -s KnowMeTrial:I KnowMeProbe:I
& $adb -t $id shell dumpsys activity exit-info com.rexy.knowme.watchtest
~~~

确认 APK 签名及清单：

~~~
& 'D:\Environment\android-sdk\build-tools\35.0.0\apksigner.bat' verify --verbose .\clients\watchtest\build\KnowMe-WatchTest.apk
& 'D:\Environment\android-sdk\build-tools\35.0.0\aapt2.exe' dump badging .\clients\watchtest\build\KnowMe-WatchTest.apk
~~~

若只想证明无线文件通道，不要重复发送随机二进制。Windows adb shell 文本模式会做 CRLF 转换。上一轮已通过 Base64 64 KiB 往返校验。APK 能构建、签名和安装已经足以验证本项目交付路径。

## 权限与隐私注意

- 仅在确认在线设备型号后安装，避免误装到手机或其它设备。
- 运行前让用户佩戴并保持静止；提示系统授权身体传感器、活动识别和各类 Health Connect 数据读取权限。
- 不要求用户告知具体心率、睡眠、压力或氧饱和数值。只需告诉测试状态或提供隐藏数据后的应用结果页照片。
- 查询窗口限定近 7 天，每类最多 1 条，不能导出、同步、上传或长期后台收集。
- 不为“测试所有数据”添加长期前台服务、计划任务、WakeLock 或常驻采集。传感器探针运行完即停止。
- Health Connect 返回“无记录”只表示该服务在该时间范围没有可读记录，不能证明手表不支持传感器。

## 下午建议的完成顺序

1. 完成 ProbeActivity，并处理 Health Connect 系统服务可用性、逐项权限结果、拒绝/错误状态。先在电脑完成编译。
2. 构建并检查 0.2.0 APK 和 manifest 权限。
3. 确认无线 ADB 唯一设备是 M2522W1，安装、打开新测试页。
4. 用户授权需要的数据类型。前台做一次限时传感器枚举与样本计数。Health Connect 每个类别只读 1 条。
5. 回报哪些直接传感器有回传，哪些 Health Connect 类别有历史记录，哪些权限拒绝/不支持/无记录。及时停止探针。
6. 仅提交检测结果和当前边界。之后等用户确认是否进入产品开发。

## Git 交接

这轮用户要求只是编写交接文档，没有进行 KnowMe 产品功能开发。既有 watchtest 源码改动保持未提交状态，包含两项功能不完整的探针。

**Summary**

新增 Xiaomi Watch 6 手表测试交接文档

**Description**

记录 M2522W1 真机连接与心率测试证据，列出尚未集成的实时传感器和 Health Connect 探针，给出构建、授权与限时测试流程。

**大白话**

上一版已经证明手表能装 APK、读实时心率并在短时间后台运行。其它数据还没测。现在新增的检测代码也没有接进页面，交接给 Antigravity 后应先补页面、编译，再上表验证。
