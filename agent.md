# MyCarDesk 项目总要求

> 本文件是 MyCarDesk 的需求、架构与验收基线。所有参与本项目的开发者 / AI Agent 在开始任何任务前必须先阅读本文件；实现与本文件冲突时，以本文件为准，确需变更时先更新本文件并记录原因。
>
> - 产品名：MyCarDesk
> - 工程位置：`/Users/sven/workplace/yunphone/MyCarDesktop`（工作区目录；Gradle 项目名 MyCarDesk）
> - 当前 Android 工程：`CarDesktopApp/`（Gradle 根工程，`rootProject.name = MyCarDesk`）
> - 包名：`com.sven.cardesk`（如无特殊原因不得变更）
> - 视觉参考：`氢桌面APP_1.png`
> - 目标平台：Android 车机 / 平板（支持横竖屏切换、双屏），`minSdk 29`，以工程当前 `compileSdk` / `targetSdk` 为准
> - 文档版本：v2.129（修复识别结束后 KWS 唤醒监听重复停止再重启）

> **v2.129 变更记录**：修复语音识别结束后出现两次“恢复 KWS 唤醒监听”并产生麦克风重启空窗的问题。① 根因：识别结束 / AI 播报期间为了支持再次唤醒，`showCommandOutcome()` / `startAiTalk()` 等调用 `scheduleInterruptWake(0L)` 启动常驻 `SherpaKwsEngine`；结果停留结束 `scheduleResultDismiss()` 又先 `stopInterruptWake()` 释放麦克风，再 `state = IDLE` + `scheduleWake(0L)` 重新启动同一个 KWS，日志表现为先“恢复 KWS 唤醒监听”，约 5 秒后“停止 KWS 唤醒监听”再“恢复 KWS 唤醒监听”。② 新增 `VoiceAssistantService.resumeWakeAfterInteraction()`：交互结束回到唤醒监听时，如果打断唤醒已经使用同一 KWS 实例运行（`interruptWakeRunning && SherpaKwsEngine.isRunning()`），直接清理待执行回调并把状态切到 `WAKE` 复用现有监听，不再 stop / 重新创建 AudioRecord；仅当监听未运行时才回退原来的 `stopInterruptWake()` + `scheduleWake(0L)`。③ `scheduleResultDismiss()` 与灵动岛取消轮次 `cancelCurrentRound()` 统一复用该逻辑。④ 构建验证：`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证结束识别日志只出现一次 KWS 监听且无麦克风释放/重开空窗。

> **v2.128 变更记录**：优化语音助手触发识别后开头几个音节被截掉的问题。① 根因：唤醒应答“我在”播放结束后固定延迟 `WAKE_TTS_TAIL_MS=300ms` 才开麦，且首次识别才创建华为 `MLAsrRecognizer` / 加载本地 sherpa 模型；`VoiceMicSession` 在 `AudioRecord.startRecording()` 之前同步创建 AEC / NS / AGC 音效，`SherpaAsrEngine` 也在启动录音前重置解码器；同时 `startCommand()` 在启动 ASR 前同步静音本机音频与刷新灵动岛，这些初始化耗时叠加导致用户紧接着说出的前几个字丢失。② `HuaweiAsrEngine` 新增 `prewarm()` 提前创建识别器（不开始录音），`start()` 在主线程直接执行不再 `mainHandler.post` 额外延迟一帧；`VoiceAssistantService.triggerWake()` / 手机尾号提示播报期间预热识别器，`onCreate()` 后台预热本地模型。③ `WAKE_TTS_TAIL_MS` 由 300ms 降为 50ms；`startCommand()` 调整为先启动 ASR 采集，再静音本机音频与显示监听状态，减少开麦前的同步阻塞。④ `SherpaAsrEngine` 新增 `prewarm()` 在后台加载模型（`ensureModel()` 加锁避免并发重复加载）；`runSession()` 改为先创建并启动 `AudioRecord` 再重置解码器；`VoiceMicSession` 改为先 `record.startRecording()` 启动硬件缓冲，再挂载 AEC / NS / AGC 音效，避免音效创建期间丢音。⑤ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证多轮唤醒 / 方向盘唤醒后开头指令完整识别。

> **v2.127 变更记录**：语音助手快捷操作新增音乐指令。① `VoiceQuickCommandManager` 新增“打开音乐”与点歌解析：“打开音乐 / 开启音乐 / 打开音乐应用 / 打开播放器 / 我想听歌 / 来首歌”等打开音乐应用窗口；“我想听周杰伦的歌 / 想听某某歌曲 / 播放某某的歌”等解析歌手或歌曲名（“某某的歌”标记 artistOnly 并去掉“的歌”后缀），支持只表达想听未说歌名时追问“请告诉我想听什么歌”；`VoiceQuickCommandUiBridge.Handler` 新增 `openMusic(query, artistOnly)`。② 新增 `MusicCommandSupport`：优先第三方音乐 App（网易云音乐、QQ音乐、酷狗、酷我、汽水、咪咕、YouTube Music、Spotify、喜马拉雅等），第三方都未安装才回退系统音乐；已打开音乐窗口优先复用。③ 指定歌曲时优先通过搜索接口解析歌曲 ID 并用官方 URI 直接播放：网易云 `orpheus://song/{id}/?autoplay=1`、QQ 音乐 `qqmusic://qq.com/media/playSonglist?p=...`；Spotify 使用 `spotify:search:`；其它应用依次尝试 `MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`、`Intent.ACTION_SEARCH`，不支持搜索播放时回退普通打开窗口并提示在应用内搜索。④ `MainActivity.openMusic()` 复用语音窗口打开 / 已打开窗口投递 Intent 流程（含登录检查与自定义 Intent 透传）。⑤ 更新 `VoiceCommandHotwords` / `sherpa hotwords.txt` 音乐热词及设置页快捷指令文案示例。⑥ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证网易云 / QQ 音乐等实际点歌播放效果。

> **v2.126 变更记录**：语音助手快捷操作新增导航指令。① `VoiceQuickCommandManager` 新增导航指令解析（位于“打开 XX 应用”之前避免被普通应用打开误拦截）：支持“打开导航 / 开启导航 / 启动导航 / 打开地图 / 打开导航应用”等打开已安装导航窗口；支持“导航到 / 导航去 / 导航前往 / 导航至 / 带我去 / 前往 / 去往 + 地点”以及“导航 + 地点”，并处理热词纠正回退与“只说了导航到未说地点”追问；`VoiceQuickCommandUiBridge.Handler` 新增 `openNavigation(destination)`。② 新增 `NavigationCommandSupport`：识别已安装的高德 / 百度 / 腾讯 / 谷歌 / 搜狗等主流导航应用并按优先级选择，优先复用当前已打开的导航窗口；按应用构建路线规划 Intent（高德 `amapuri/amapauto/androidamap://route/plan`、百度 `baidumap://map/direction`、腾讯 `qqmap://map/routeplan`、谷歌 `google.navigation:`），不支持时回退标准 `geo:0,0?q=`。③ `MainActivity.openNavigation()` 复用语音窗口打开流程：未登录先引导登录；未打开导航应用时在空闲窗口用自定义导航 Intent 启动，已打开时直接向现有虚拟屏投递导航 Intent。④ `AppLaunchCoordinator` / `AppWindowHostView` / `WindowUiManager` 支持自定义启动 Intent 透传（含未登录 / Binder 未就绪待启动队列）及 `openIntentInCurrentWindow()` 复用已有窗口任务栈。⑤ 新增导航指令热词 `VoiceCommandHotwords` / `sherpa hotwords.txt`，设置页语音快捷指令列表补充导航示例，新增字符串 `voice_quick_commands_navigation_label` / `voice_quick_commands_navigation`。⑥ 验证：`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证“打开导航 / 导航到北京西站”等指令的窗口打开与地图跳转。

> **v2.125 变更记录**：优化 MyUserService 绑定成功后的无障碍服务启动流程。① `IMyUserService` 新增事务 22 `restartAccessibilityService(packageName, serviceClassName)`，`MyUserService` 实现重启逻辑：优先使用上下文 `ContentResolver` 直接写 `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 与 `ACCESSIBILITY_ENABLED`（先移除目标组件并等待 500ms 让系统停止 / 解绑服务，再重新加入组件并打开总开关，最后读回校验），写入权限不足时回退 shell `settings put` 命令；`SERVICE_IMPL_VERSION` 升至 19，`UserServiceClient.USER_SERVICE_VERSION` 升至 11。② `UserServiceClient` 新增 `ServiceBoundListener` / `addServiceBoundListener()`，在远程 / 本地 MyUserService 绑定成功后通过独立后台线程派发绑定通知（避免阻塞绑定线程）；同时提供 `restartAccessibilityService()` 封装。③ `OrderAccessibilityHelper.registerUserServiceRestart()` 在 `AppInitializer` 初始化时注册绑定监听：收到绑定成功通知后校验 `service.uid == 1000`（system uid），通过该 UserService 调用重启无障碍服务；重启期间 `ensureEnabled()` 仅安排重绑检查避免并发写设置，重启成功后重新调度 2.5 秒绑定检查，失败则回退原有自动开启流程。④ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证 uid=1000 绑定日志、无障碍服务停止 / 重新绑定及接单助手无障碍恢复。

> **v2.124 变更记录**：修复窗口改变宽高比后窗口内 APP 画面不刷新、无法铺满整个窗口的问题。① 根因：v2.114 起 `WindowDisplayController.resizeVirtualDisplay()` 在窗口拖动改变宽高比时只更新 GL contain 映射、不再调用 `VirtualDisplay.resize()`，窗口卡片比例与虚拟屏固定比例不一致后产生黑边，APP 也不会按新窗口比例重新布局；同时 `WindowGlRenderer.resize()` 仅重建 EGL window surface，不主动重绘已有帧，静态页面或新帧未到达时窗口画面停留在旧尺寸 / 不刷新。② `WindowDisplayController` 新增 `resolveDisplaySpecForWindow()`：保持设置页“窗口分辨率”的基准高度与系统密度不变，按当前窗口卡片宽高比（`短边 / 长边`）计算虚拟屏自然方向宽度；`createVirtualDisplay()` 建屏即按当前窗口比例创建，`resizeVirtualDisplay()` 在窗口宽高比真实变化时（超过 2px 取整容差）调用 `UserServiceClient.resizeVirtualDisplay()`，并按当前 rotation 同步更新逻辑 / 物理几何、回调 `onDisplayResized` / `onDisplaySizeChanged` 与延迟 `checkDisplayOrientation()` 校准；窗口仅整体等比缩放（高度比例调节、状态栏高度变化、默认旋转卡片）时容差命中不会触发虚拟屏 resize。③ `WindowGlRenderer.resize()` 在输入 / 输出尺寸变化重建 EGL surface 后，若已有帧立即调用 `renderFrame()` 用最新纹理按新映射重绘，保证窗口尺寸或比例变化时画面立即刷新并铺满整个窗口。④ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证（测试过程中设备断开）拖动窗口改变宽高比后虚拟屏 resize 日志、APP 重新布局铺满窗口及静态页面即时刷新。

> **v2.123 变更记录**：修复调整状态栏高度后窗口上下出现黑边。① 根因：横屏窗口显式宽度比例定义域为 `availableWidth × windowHeightRatio`，窗口实际宽高比为 `availableWidth × ratio / availableHeight`，与高度比例无关；状态栏高度变化只改变窗口板可用高度 `availableHeight`，显式宽度比例未同步换算，窗口宽度保持不变而高度变化，窗口卡片比例与虚拟屏分辨率比例不一致，GL contain 映射上下出现黑边（真机 1600×2560 / 341dpi 实测：状态栏 30dp→20dp 后窗口 687×1527→687×1548，上下各约 10px 黑边）。② `WindowBoardView` 横屏布局前新增 `alignLandscapeRatiosToAvailableHeight()`：记录 ratios 对应的基准可用高度，窗口板可用高度变化（状态栏高度 / 显隐、底部间距等）时按 `新可用高度 / 基准高度`（并补偿可用宽度变化）等比缩放显式 ratios，保持每个窗口原有宽高比；仅调整窗口高度比例时 availableHeight 不变不会重复缩放，最后空窗口保持标准虚拟屏比例；同步换算按 APP 缓存的宽度比例，避免关闭重开应用再次出现黑边。③ `DesktopPreferences` 新增 `cardRatiosReferenceHeight` / `cardRatiosLayoutVersion`、`scaleWindowWidthRatios()`、`clearWindowWidthRatios()`；`WindowUiManager` 持久化基准高度与版本，并在基准缺失时清空旧缓存比例。④ 旧版本升级迁移：无可信基准高度且所有已打开窗口宽度一致时恢复为标准虚拟屏宽高比并清空旧缓存；横竖屏换算写回路径同样执行迁移，避免首次启动 / 旋转竞态绕过修复。⑤ 真机验证：升级后窗口自动从 687×1548 校准为 697×1548（虚拟屏 818×1818 比例 0.45），状态栏 20dp↔30dp 双向切换窗口 697×1548↔687×1527 宽高比保持 0.45，日志输出 `窗口板高度变化按比例校准窗口宽度` 且缓存宽度比例同步更新；构建验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.122 变更记录**：修复语音助手本地识别提前结束 / 多次唤醒后失效，并定位华为在线 ASR 失败根因。① 华为在线 ASR 失败根因（更正：非华为设备与缺少 HMS Core 不是根因，真机 T1160 实测同样可用）：当前 `app/agconnect-services.json` 中 `client.app_id=108142105` 实际对应 CarPhoneExtention 的包名 `com.sven.mycar`，仅把 JSON 内 `package_name` 手工替换成了 `com.sven.cardesk`；华为云端校验 `HMS-APPLICATION-ID + X-Package-Name + 证书指纹` 不匹配，WebSocket START 后约 80ms 被服务端断开（EOF，subError 1003 映射为 11203 Service unavailable）。诊断验证：同一 T1160 用 `applicationId="com.sven.mycar"` + 匹配配置运行，华为 ASR 正常建立长连接并上传音频。修复：撤销按设备品牌/HMS Core 跳过华为的判断，所有设备恢复优先华为在线识别（随后保持网络异常自动降级本地 sherpa）；`VoiceAsrRouter` 对 11203/1003 增加提示“检查 agconnect-services.json app_id 与包名、AGC 证书指纹配置”；需要从 AGC 控制台为包名 `com.sven.cardesk` 下载正确的 `agconnect-services.json`（app_id 与包名一致并已开通 ML Kit ASR）替换后即可恢复华为在线识别，未替换前仍可自动降级本地识别。② 修复 `SherpaAsrEngine` 本地识别提前结束：原逻辑每帧无条件判断 `isEndpoint()`，首段约 1.2s 静音即触发 endpoint 返回空结果，用户还没来得及开口；改为仅在检测到人声（`speechSeen` 或已有文本）后才采用 endpoint，未检测到人声时 `reset(true)` 继续等待直到 `startMuteMs` 超时，并按 `startMuteMs` 动态扩展会话最大时长（兼容手机尾号 60s 窗口）。③ `SherpaAsrEngine` 对输入 PCM 增加轻量软件 AGC（目标 RMS 0.12、最大增益 10 倍、静音底噪不放大），`VoiceMicSession` 恢复 MIC 优先采集（此前被回退为 VOICE_RECOGNITION，该机型实测低约 12dB），显著提升远场唤醒与本地识别电平；记录本地识别 source / 最终文本日志。④ `SherpaKwsEngine` 新会话噪声基线限制到 ≤0.002 并在 `updateNoiseFloor` 加 0.0005–0.006 上下限，避免多轮 TTS / 媒体外放后噪声门限累积抬高导致唤不醒。⑤ `VoiceAssistantService` 修复结果收起与唤醒命中竞态：KWS 回调晚于状态切到 IDLE 时不再丢弃唤醒；唤醒应答“我在”改为在 `speakWake` 真正播放完成回调后再延迟 150ms 开麦，替代原固定 500ms 定时（原实现会在 0.68s 应答音频尾音未播完时开麦）。真机 T1160 验证：连续多轮“小伴小伴”均能唤醒；模拟“打开导航 / 下一曲”本地识别成功并命中快捷指令；华为 ASR 在匹配的 AGC 配置下验证可连接上传。构建验证：`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.121 变更记录**：修复 `MyMediaTTSHelper` 播放 TTS 合成音频时 `java.io.IOException: Prepare failed.: status=0x80000000`。根因：系统 TTS（Google TTS）`synthesizeToFile` 生成的 WAV 格式/采样率（如 22.05k/24k）或额外 chunk 在该设备上不被 `MediaPlayer` 的 WAV extractor 支持，`player.prepare()` 直接返回 MEDIA_ERROR_UNKNOWN（0x80000000）；固定 raw 资源（MP3）播放正常。修复：① 新增 `parseWavFile()` 直接解析 RIFF/WAVE 的 `fmt `/`data` chunk（支持 8/16-bit PCM、单/双声道、8k–96k 采样率，兼容非标准/流式 data size）；② TTS 合成文件改为通过 `AudioTrack`（MODE_STREAM + USAGE_MEDIA/CONTENT_TYPE_SPEECH）流式写入 PCM 播放，保留音频焦点、媒体音量提升、LoudnessEnhancer +10dB 增益，并等待 `playbackHeadPosition` 播完再回调；停止/重启通过 `wavPlaybackToken` 与 `releasePlayer()` 安全中断；③ 解析失败或 AudioTrack 创建失败时回退原 `MediaPlayer` 路径；④ 合成完成校验文件长度 > 44 字节并记录格式日志；TTS 引擎音频属性由 ALARM 改为 MEDIA/SPEECH；debug `TtsDebugReceiver` 支持 `system=true` 验证系统 TTS/MyMediaTTSHelper 链路。验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.120 变更记录**：窗口应用增加登录门禁，只有登录后才能打开窗口。① `WindowUiManager.launchAppToWindow()` 启动前校验 `LoginStore.isLoggedIn()`，未登录时不再创建窗口应用，记录待启动应用并弹出“请先登录”弹窗（“稍后 / 去登录”），点击“去登录”跳转 `LoginActivity`；登录成功后返回桌面由 `WindowUiManager.onResume()` 检测登录态变化，自动恢复原窗口并继续打开刚才被拦截的应用；取消弹窗或从登录页直接返回时清理待启动请求。② 未登录启动时跳过窗口应用自动恢复（保留窗口内保存的包名占位），避免开机后绕过登录直接拉起窗口应用；MySuperServer Binder 就绪后的 `restoreWindowApps()` 同样做登录校验。③ 未登录时点击“全部应用 / 选择应用 / 应用抽屉”入口统一通过 `requireLoginForWindow()` 引导登录；语音快捷指令 `openApp` 未登录时也提示登录并返回“请先登录账号后再打开应用”。④ 登录态失效 / 用户退出登录后回到桌面时 `syncLoginWindowState()` 自动关闭所有已打开的窗口应用并刷新为快捷启动占位。⑤ 新增字符串 `window_login_required_title/message/cancel/login`。验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.119 变更记录**：将日志目录从 `/storage/emulated/0/Android/data/com.sven.cardesk/files/log` 迁移到双方均可访问的共享媒体目录 `/storage/emulated/0/Android/media/com.sven.cardesk/log`。原因：Android 11+ 分区存储禁止其他 APP（即使持有系统签名 / `MANAGE_EXTERNAL_STORAGE`）访问 `/Android/data/<其他包名>`，SuperServer APP 无法读写业务 APP 的 `/Android/data/com.sven.cardesk/files/log`；而 `/Android/media/<pkg>` 属于共享存储，业务 APP 通过 `getExternalMediaDirs()` 可直接读写自己的媒体目录，SuperServer APP 在系统签名 / shared system UID + `MANAGE_EXTERNAL_STORAGE` 下可读写同一目录，root / shell 进程也可直接写入。实现：① `AppLog.init()` 写到 `getExternalMediaDirs()/log`，失败才回退 APP 外部目录；同时只读兼容旧目录 `Android/data/com.sven.cardesk/files/log`，上报日志时合并扫描新目录与旧目录历史日志（新目录同名优先）。② `UserMyLogUtils` / `MyLogUtils` 默认目录改为共享媒体目录并暴露 `SHARED_LOG_DIR`；`SuperServerApplication` 通过 `AppOpsManager` 反射允许自身 `android:manage_external_storage` 后切换到共享目录（不可写才回退自身外部目录）；`MyUserService.configureHostLogDir()`、`SuperServerRootLauncher` 同步使用共享目录。③ `RootSuperServerManager`、`system/superserver-module/run_superserver.sh`、`system/superserver-module/service.sh`、`system/service.sh` 的 `LOG_DIR` 统一改为共享目录，开机脚本自动迁移已有 `config.sh` 的 `LOG_DIR`；`superserver` Manifest 与 `privapp-permissions-superserver.xml` 补充 `MANAGE_EXTERNAL_STORAGE`。④ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机已确认业务 APP 在 `/storage/emulated/0/Android/media/com.sven.cardesk/log` 正常写入 `app-*.log`。

> **v2.118 变更记录**：修复窗口重新启动 APP（分辨率刷新 / 切换应用 / 首帧重试等）时误弹出“该窗口长时间未使用，已强制休眠”的问题。根因：v2.117 引入启动前强制停止目标 APP 进程后，`UserProcessLifeChecker` 的 `onProcessDied` 会延迟 1500ms 发送 `window_app_sleep`；窗口主动重启时旧 display 注销 / 新 display 注册之间，旧 `WindowApp.checkLiveRunnable` 未被取消，延迟回调仍向 APP 推送旧窗口休眠事件，且 `WindowUiManager` 按包名兜底匹配到新窗口。修复：① `AppLaunchCoordinator.stopCurrentApp()` 在 `forceStopPackage` 之前同步 `unregisterWindowApp(activeDisplayId)`，先注销窗口进程监听再停止 APP；② `UserProcessLifeChecker.unregisterWindowApp()` 取消待执行的 `checkLiveRunnable`，`registerWindowApp()` 替换同一 display 时也取消旧回调；③ `notifyWindowAppSleeping()` 校验当前 `sWindowApps.get(displayId) == info` 且该 uid 无存活进程，丢弃主动重启 / 进程已重新拉起的过期通知；④ `WindowUiManager.onWindowAppSleep()` 只接受 `displayId + packageName` 与当前活跃窗口完全匹配的休眠事件，忽略旧 display 的过期通知。验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.117 变更记录**：真机定位滴滴接单页右侧 / 内容截断的真正根因并修复。① 根因：滴滴 8.1.2 使用 React Native + 新架构 `ReactSurfaceView`，在 T1160（平板系统 320dpi）的 1080×2400@450 虚拟屏上，RN 根视图被测量为 `1519×3375`（= 虚拟屏像素 × 450/320），而非 1080×2400：RN 混用了平板系统密度 320 与虚拟屏密度 450；此外 Windows/任务未强杀时旧进程还会缓存之前的 DisplayMetrics。② `AppLaunchCoordinator` 在启动 / 重建窗口前以及关闭 / 切换窗口时通过 `UserServiceClient.forceStopPackage()` 真正强制停止目标 APP 进程（`IMyUserService` 新增事务 21 `forceStopPackage`，`MyUserService` 优先反射 `ActivityManager.forceStopPackage`，失败回退 `am force-stop --user <id> <pkg>`，本机实测返回 `success`）；`AndroidManifest.xml` 补充 `FORCE_STOP_PACKAGES` 权限供系统签名进程内模式使用；`USER_SERVICE_VERSION=10` / `SERVICE_IMPL_VERSION=18`。③ `WindowDisplayController` 将所选分辨率 / DPI 视为逻辑视口配置：保持 `widthDp = 配置宽 × 160 / 配置DPI` 不变，按平板系统密度换算虚拟屏实际像素（`1080×2400@450` → `768×1707@320`），虚拟屏 densityDpi 统一为系统密度，避免 RN / Flutter 等混用系统密度的 APP 根视图被放大；实际显示宽高比由配置宽高推导，窗口卡片仍按配置比例布局，无黑边；日志同时输出 `configured=宽x高@DPI systemDpi=系统DPI` 与实际虚拟屏尺寸。④ 真机验证：滴滴新进程在 768×1707@320 虚拟屏上 RN 根视图 / RenderTextureView 精确为 768×1707，页面右侧按钮 / 边距完整显示；`am force-stop` 与启动前强制停止日志正常。⑤ 构建验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.116 变更记录**：定位滴滴接单页面右侧卡片被截断问题：设备保存 `1080×2400 @ 500 DPI` 时逻辑尺寸仅 `345.6×768dp`，小于滴滴等页面常用的 360dp 最小设计宽度，导致右侧卡片超出虚拟屏被裁掉。将 `DesktopPreferences.isWindowResolutionSupportedDpi()` 收紧为主流手机安全视口范围：逻辑宽度 `360–480dp`、高度 `600–1100dp`；因此 `1080×2400` / `1080×1920` 仅允许 `400/450 DPI`，`1272×2772` 允许 `450/500/550 DPI`，不合法历史组合读取时自动回退到推荐 DPI（1272×2772→500、1080×2400→450、1080×1920→450）。验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.115 变更记录**：排查窗口内部分 APP 页面比例异常 / 被截断的问题：虚拟屏内 APP 的逻辑尺寸由虚拟屏自身 `分辨率 × 160 / DPI` 决定，与平板本机 DPI 无关；之前分辨率与 DPI 可任意组合，例如 `1080×1920 @ 500/550/600 DPI` 只有约 `346×614 / 314×558 / 288×512 dp`，大量按 360dp 宽 / 640dp 高设计的页面会发生横向挤压或底部截断。① `DesktopPreferences` 增加 `recommendedWindowDpi(width, height)`（1272×2772→500，1080×2400→450，1080×1920→450）与 `isWindowResolutionSupportedDpi()`（逻辑宽度 320–520dp、高度 ≥560dp），不合法的历史 DPI 组合自动回退到推荐值。② `AppearanceSettingsHelper` 切换分辨率时若不兼容当前 DPI 自动选择推荐 DPI；不兼容的 DPI 按钮置灰禁用（如 1080×2400 / 1080×1920 禁用 550/600 DPI），并在摘要中实时显示逻辑视口 `宽 × 高 dp`。③ 结合 v2.114 的窗口卡片比例跟随分辨率修复，确保虚拟屏与窗口显示比例一致；页面内仍固定横屏 / 非 resizeable 的 APP 会由系统旋转或兼容模式处理，建议优先使用各分辨率对应的推荐 DPI。④ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。

> **v2.114 变更记录**：① 设置页分组与左侧导航顺序调整为：账号、操作栏、状态栏、外观、关于（非 root/非系统设备 ADB 服务保留在外观与关于之间）；同步调整 `activity_settings.xml` ViewStub 顺序、`settings_sidebar.xml` 导航项顺序、`SettingsNavigationHelper` 导航映射与 `SettingsActivity` 延迟装配顺序。② 设置页“外观”分组移除护眼模式，替换为“窗口分辨率”选项设置：分辨率仅提供三个主流手机档位 `1272×2772`、`1080×2400`、`1080×1920`，DPI 仅提供五个档位 `400 / 450 / 500 / 550 / 600`（主流 500 上下各两档 50），默认 `1272×2772 / 500 DPI`；使用 MaterialButtonToggleGroup 选项按钮 +“保存并刷新窗口 / 恢复默认”，持久化到 `DesktopPreferences.windowResolutionWidth/Height/Dpi`（带合法档位校验与原子写入 `setWindowResolution`）。③ `WindowDisplayController` 创建虚拟屏时直接使用设置的分辨率与 DPI，不再按窗口比例重算 `PHONE_PORTRAIT_HEIGHT/DPI`；窗口拖动/高度调节只更新 GL contain 映射，不再调用 `VirtualDisplay.resize` 覆盖固定分辨率；App 横竖屏旋转仍按实际 displayInfo 更新显示几何。④ 修复切换分辨率后窗口内容上下 / 左右出现黑边：`WindowBoardView` 新增 `setBaseAspectRatio()`，默认窗口宽高比跟随所选虚拟屏分辨率（`width/height`），横屏应用按倒数保持匹配；`WindowUiManager` 在初始化时同步比例，在分辨率变化时清除按 APP 缓存的旧宽度比例、重置自定义窗口比例为统一标准比例，并 `persistState()` 后再刷新应用，保证虚拟屏与窗口卡片比例一致。⑤ 新增 `AppLaunchCoordinator.refreshForDisplayConfigChange()` / `AppWindowHostView.refreshForDisplayConfigChange()`；`WindowUiManager.onResume()` 对比当前分辨率签名，发现变化后释放旧虚拟屏并按新分辨率重建、重新打开各窗口应用。⑥ 护眼模式从设置页移除后，桌面操作栏护眼快捷弹窗继续可用：护眼 UI 拆到独立 `settings_section_eye_care.xml` + `EyeCareSettingsHelper`，`AppearanceQuickSettingsDialog` 改用该布局与 Helper；`AppearanceSettingsHelper` 只保留窗口分辨率与桌面背景。⑦ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机待验证选项切换、保存后返回桌面窗口刷新、窗口比例无黑边及虚拟屏日志 `configured=宽x高@DPI`。

> **v2.113 变更记录**：修复 APP 进程启动 shell 进程（MySuperServer uid=2000）模式下，窗口弹出系统键盘后删除键等部分按键无法生效的问题。① 核心根因（T1160 / Android 15 实测确认）：shell 创建的 trusted 虚拟屏 flags 缺少 `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS`（API 34+），虚拟屏与主屏共享焦点；桌面 MainActivity 持有焦点时虚拟屏应用的 `mCurrentFocus=null`、输入窗口为 `NOT_FOCUSABLE`，导致 `dumpsys input` 显示该 display `NO_WINDOW`。系统输入法的文字提交走 InputConnection 仍可工作，但删除键通过 IME `sendKeyEvent(KEYCODE_DEL)` 派发时被目标应用 ViewRootImpl 以 `Dropping event (no window focus)` 丢弃，表现为键盘删除键点了没反应。② 修复：`DisplayFlagHelper.getDisplayFlagForTrusted()` 在 API 34+ 补上 `OWN_FOCUS | DEVICE_DISPLAY_GROUP`（`OWN_FOCUS` 只要求虚拟屏同时带 `TRUSTED`，shell 已具备该权限）；`UserDisplayHelper` 增加“trusted 不带 ownFocus”兜底重试，避免个别 ROM 不支持时直接降级成 untrusted 导致系统输入法无法进入窗口。首次 1079×2400 单窗实测 flags=0xedc9，`dumpsys window displays` 中虚拟屏 `mCurrentFocus` 变为应用窗口、`dumpsys input` 中 `FocusedWindows` 返回 `OK`。③ 同时保留悬浮输入条兜底路径的加固：`WindowImeInputOverlay` 的 `OverlayEditText` 通过 `InputConnectionWrapper` 拦截 `deleteSurroundingText` / `deleteSurroundingTextInCodePoints` / `sendKeyEvent(KEYCODE_DEL / KEYCODE_FORWARD_DEL / ENTER)` 与纯换行 `commitText`，本地镜像同步但不触发差分，直接向目标 display 转发按键（组词期间不转发）；修复悬浮条窗口 `LayoutParams` 1×1 为 `width × WRAP_CONTENT`。④ `InProcessInputHelper` 抽出同步 `injectDirect()`，`MyUserService` 的 shell / root 分支优先进程内直接注入按键与剪贴板粘贴，仅在未注入任何事件时回退 `sh -c input ...`，消除逐键启动子进程导致的连续删除卡顿。⑤ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T1160 Android 15 真机已确认新虚拟屏带 `FLAG_OWN_FOCUS` 且应用窗口获得焦点，键盘删除键等 KeyEvent 不再被 no window focus 丢弃。

> **v2.112 变更记录**：修复系统「无线调试 → 已配对的设备」出现 `车小伴 / CarDesk / unknown@unknown` 多条记录的问题。原因：旧版本配对时 `getDeviceName()` 使用过 `CarDesk`，而 `LocalAdbClient` 的 `AdbCrypto.getAdbPublicKeyPayload()` 仍把 5555 传统认证公钥后缀硬编码为 `unknown@unknown`，历史授权/配对记录累积在系统已配对列表；旧证书 `CN` 也仍可能是 `CarDesk`。修复：① `AdbIdentityStore.DEVICE_NAME` 统一为「车小伴」，并在读取已有证书时校验 `CN` 包含「车小伴」，不匹配则用同一 RSA 密钥重签证书 `adb_cert.pem`；② `AdbCrypto.getAdbPublicKeyPayload()` 公钥后缀由 `unknown@unknown` 改为「车小伴」，使 TLS 配对与 5555 传统认证使用同一密钥、同一名称。说明：系统「已配对的设备」中已经存在历史旧条目无法由普通 APP 删除，需用户在系统无线调试页面手动取消保存旧条目后重新配对一次，之后只会生成一个「车小伴」。验证：`:app:assembleDebug`、`:app:lintDebug` 通过。

> **v2.111 变更记录**：① 无线调试配对成功后保留结果通知直到用户回到 APP；`AppForegroundTracker.onActivityResumed` 调用 `AdbPairService.dismissResultNotificationIfNeeded()`，在非流程进行中（配对完成 / 失败）自动取消通知。② 配对成功后的「启动 ADB 服务」流程改为普通后台 `startService`，`pairingNotificationActive=false`，整个 5555 激活与 SuperServer 启动过程不再展示任何通知（仅在设置页卡片与 Toast 反馈）。③ 设置页 ADB 激活按钮 / 启动 ADB 服务按钮配色改为与「账号管理」按钮一致：`card_surface_alt` 背景 + `text_primary` 文字（取消激活仍为红色强调）。④ 设置页导航项与卡片标题由「ADB / ADB 设置」更名为「ADB服务」。⑤ 验证：`:app:assembleDebug`、`:app:lintDebug` 通过。

> **v2.110 变更记录**：① 点击「开始激活」在开发者选项已开启时：先启动 `AdbPairService` 弹出置顶常驻通知（`PRIORITY_MAX` + `setOngoing(true)` + `BigTextStyle` 完整展示全部提示文案，底部始终保留「输入配对码」RemoteInput 按钮），同时跳转系统开发者页面（优先无线调试页面，失败回退开发者选项）。② 通知默认文案改为引导用户「请打开系统设置 → 开发者选项，找到并打开『无线调试』开关；开启后本通知会提示下一步操作」。③ 检测到 `adb_wifi_enabled=1` 后通知标题改为「无线调试已开启」，文案改为「请点击【使用配对码配对设备】，查看系统显示的六位配对码；再点击下方【输入配对码】，输入六位配对码并发送」，底部输入按钮保持显示。④ 验证：`:app:assembleDebug`、`:app:lintDebug` 通过。

> **v2.109 变更记录**：① 设置页 ADB 卡片移除「打开无线调试设置」按钮，仅保留主操作按钮（开始激活 / 取消激活 / 重新激活 / 启动 ADB 服务）。② 点击「开始激活」仅校验开发者选项是否开启；未开启时弹窗引导「系统设置 → 关于本机 → 版本号」，快速连续点击版本号直到提示「已开启开发者模式」，点击「去开启」跳转系统「关于本机」页面；不再校验 USB 调试，也不再自动跳转无线调试页。③ 已开启开发者选项时直接弹出常驻前台通知，通知底部始终保留「输入配对码」RemoteInput 按钮（点击后出现输入框，支持输入 6 位配对码并发送）；服务每 700ms 检测 `adb_wifi_enabled`：无线调试未开启时通知引导「系统设置 → 开发者选项 → 无线调试」打开开关；检测到无线调试开启后通知改为引导点击「使用配对码配对设备」并输入配对码；配对端口尚未出现时先缓存用户输入的配对码，mDNS 发现配对端口后自动完成配对（10 秒超时提示重新输入）；配对失败保持输入按钮并提示重新输入。④ 配对成功通知引导「返回设置页」并点击「启动 ADB 服务」；对用户统一称 MySuperServer 为「ADB 服务」（状态、按钮、通知与错误提示全部改为 ADB 服务）。⑤ 新增 `AdbSettingsAvailability`：当设备为平台/系统签名（`SystemPrivilege.isPlatformSigned`）或 root（`RootShell.isAvailableCached` / Magisk 模块标记 / root 模式 / su 与 root 管理器路径存在）时，设置页隐藏「ADB」导航项且不装配 ADB 卡片；`RootShell.isAvailableCached()` 与 `MySuperServerClient.isRootModeActive()` 提供无 su 副作用的快速判断。⑥ 验证：`:app:assembleDebug`、`:app:assembleRelease`、`:app:lintDebug`、`:app:testDebugUnitTest` 通过。

> **v2.108 变更记录**：修复 Android 15（SDK 35）真机 T1160 上输入六位配对码始终提示“配对码错误或已过期”的问题。根因：libadb-android 3.0.0 在 Android 14+ 仍反射平台内部方法 `com.android.org.conscrypt.Conscrypt.exportKeyingMaterial(SSLSocket, String, byte[], int)`，而 Android 15 已移除该内部方法（迁移到公开 API `android.net.ssl.SSLSockets.exportKeyingMaterial` + `android.net.ssl.SSLSockets.isSupportedSocket`），启动配对即抛 `NoSuchMethodException`，被上层统一当成配对失败。修复：新增 `org.conscrypt.OpenSSLProvider`（将 TLSv1.3 SSLContext 委托给系统默认 Conscrypt）与 `org.conscrypt.Conscrypt.exportKeyingMaterial` 兼容外壳，libadb 检测到 `org.conscrypt.OpenSSLProvider` 后走 custom 分支；API 31+ 通过公开 `SSLSockets.exportKeyingMaterial` 导出 Keying Material，低版本回退旧平台方法；ProGuard 保留 `org.conscrypt.**`。验证：`:app:assembleDebug`、`:app:assembleRelease`、`:app:lintDebug`、`:app:testDebugUnitTest` 通过；完整无线配对流程待真机复测。

> **v2.107 变更记录**：设置页新增“ADB”设置分组（`settings_section_adb.xml` + `AdbSettingsHelper`），并拆分为“配对 → 返回设置页激活 5555 → 启动 SuperServer”三步。① 点击“开始激活”先检查开发者选项与 USB 调试：未开启时弹窗引导并跳转“关于平板 / 开发者选项”开启，不再直接进入配对流程；已开启时弹出常驻前台通知（含三步操作文案与“打开无线调试”按钮）并打开无线调试页面。② 参考 CarPhoneExtention 的 `AdbPairService` + `AdbMdns` 与 libadb-android 3.0.0（`CardeskAdbManager`），通过 NsdManager 发现本机 `_adb-tls-pairing._tcp` 端口，通知更新为带 RemoteInput 的“输入配对码”按钮，用户输入 6 位配对码并发送后完成 SPAKE2 配对。③ 配对成功后不再自动切 5555：通知提示“请返回「车小伴」设置页点击「激活 5555 端口」”，设置卡片进入“无线调试已配对”状态；用户点击“激活 5555 端口”后由 `AdbPairService.startActivate5555()` 发现 `_adb-tls-connect._tcp` 端口、TLS 连接并发送 `tcpip:5555`，等待并校验 127.0.0.1:5555 后调用 `MySuperServerClient.ensureStartedViaAdb()` 通过 shell 进程启动 MySuperServer。④ 新增 `AdbIdentityStore`：TLS 配对与本地 5555 传统 RSA 认证共用同一套 RSA 密钥（沿用 `adb_private_key` / `adb_public_key`，首次需要 TLS 时生成自签证书 `adb_cert.pem`），避免切换 5555 后再次弹出“允许 USB 调试”授权框；`LocalAdbClient` 改为复用该密钥。⑤ 设置卡片提供实时状态徽标、三步引导、开始 / 取消 / 重新激活 / 激活 5555 端口、打开无线调试设置、通知权限提醒、“启动 SuperServer”重试按钮，以及“收不到配对通知？手动输入端口和配对码”兜底入口。⑥ Manifest 新增 `AdbPairService`（dataSync 前台服务）与 `FOREGROUND_SERVICE_DATA_SYNC` / `CHANGE_WIFI_MULTICAST_STATE` 权限；ProGuard 保留 `io.github.muntashirakon.adb.**` / `android.sun.**`。⑦ 验证：`:app:assembleDebug`、`:app:assembleRelease`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机无线调试配对流程仍需在 Android 11+ 设备上按实际 ROM 验证。
>
> **v2.106 变更记录**：核对参考 APK `YecaiLauncher-platform-latest.apk`（包名 `cn.wayecai.launcher`）：其签名证书为 AOSP 公签（`CN=Android, android@android.com`，SHA-256 `c8a2e9bc...`），Manifest 声明 `android:sharedUserId="android.uid.system"`，并申请 `INSTALL_PACKAGES / SET_MEDIA_KEY_LISTENER / INJECT_EVENTS / ADD_TRUSTED_DISPLAY / WRITE_SECURE_SETTINGS / BLUETOOTH_PRIVILEGED` 等权限；它不在 priv-app 且无 signature-permissions 白名单却能正常获取。① 根因：`android.uid.system` 让 APP 以 `uid=1000 (system)` 运行；`android.app.ActivityManager.checkComponentPermission()` 的 `canAccessUnexportedComponents(uid)` 对 `appId == 0 || appId == 1000` 直接返回 true 并跳过权限状态/allowlist 检查，直接返回 `PERMISSION_GRANTED`；`Context.checkSelfPermission` / `checkCallingPermission` / `PermissionManager.checkPermission` 均走该路径；DMS `createVirtualDisplayInternal` 也有 `callingUid == 1000` 跳过 SECURE/TRUSTED 权限检查；SELinux 进入 `user=system seinfo=platform domain=system_app`。这不是“继承 SystemUI 权限”，而是系统 UID 身份本身。② 之前尝试的 `sharedUserId="android.uid.systemui"`（uid 10188）没有 1000 的硬编码放行、仍受 allowlist 与包级授予约束，是错误方向；v2.105 的“完全不推荐 sharedUserId”结论对 systemui 成立，但对 `android.uid.system` + 匹配平台签名不成立。③ 本工程恢复 manifestPlaceholder `android:sharedUserId="${cardeskSharedUserId}"`（默认空字符串被 PackageParser 忽略），支持 `./gradlew :app:assembleRelease -PcardeskSharedUserId=android.uid.system` 或 `local.properties` 的 `cardesk.sharedUserId=android.uid.system`；必须由与 ROM platform 证书完全一致的密钥签名，且先卸载旧包（uid 变化）。④ 新增兼容：`sharedUserId=android.uid.system` 时进程与 Settings/Telecom 共享 uid 1000，`AppExit.forceStopSelf` 检测到 `Process.myUid() == Process.SYSTEM_UID` 时跳过 `forceStopPackage`（避免连带停止其他系统包），直接 kill 本进程兜底。⑤ `SystemPrivilege` allowlist 诊断提示补充该方案；`system/SIGNATURE_PERMISSIONS.md` 方案 D 改写为 `android.uid.system` 公签/平台签名方案并记录 YecaiLauncher 证据、限制与验证方法（`uid=1000 sharedUid=android.uid.system inProcess=true inject=true ... secureDisplay=true mediaKeys=true`）。⑥ 验证：`-PcardeskSharedUserId=android.uid.system` 与默认参数分别检查合并清单得到 `android.uid.system` / `""`；构建、单测、lint 通过。
>
> **v2.105 变更记录**：更正 v2.104 中把 `sharedUserId=android.uid.systemui` 当作可用纯 APK 方案的结论。① 重新核对设备代码：`PermissionManagerServiceImpl.checkUidPermissionInternal → getUidStateLocked → UserPermissionState.getUidState(appId)` 与 `AppIdPermissionPolicy.appIdPermissionFlags` 确实是按 appId/UID 查权限，但权限授予按包评估（本包仍被 signature permission allowlist 拦截、SystemUI 未请求的 `CAPTURE_SECURE_VIDEO_OUTPUT` / `INSTALL_PACKAGES` 等不会补上），且 `PackageManager.checkPermission(perm, packageName)` 等包级接口、attribution/AppOps、ROM 对系统 shared UID 的额外校验、SELinux 与 `sharedUserId` 废弃策略都会影响结果；v2.104 声称“可直接工作”未在目标平台签名整机验证，属于过度推断。② 已移除 Manifest 的 `android:sharedUserId` 占位与 build.gradle 的 `-PcardeskSharedUserId` 注入，避免把脆弱方案带进构建；保留 `SystemPrivilege.describe` 的 `uid` / `sharedUid` / `globalMediaKeys` 诊断。③ 保留 `UserMediaKeyRouter` 的全局优先 `MediaSession` 回退（仅在缺少 `SET_MEDIA_KEY_LISTENER` 且具备 `MODIFY_PHONE_STATE` 时启用，对其他模式无影响）。④ `SystemPrivilege` 的 allowlist 诊断提示改为：需要系统侧配合（预置 `signature-permissions-mycardesk.xml` 或 `/system/app`），或由 SystemUI/系统服务提供受自定义 signature 权限保护的 IPC 代执行，或设备允许 ADB 时走 MySuperServer(shell) 路径；`system/SIGNATURE_PERMISSIONS.md` 方案 D 改为“不推荐/未验证”，新增方案 D2（特权 IPC：系统侧自定义 signature 权限不在 Android 15 allowlist 检查范围，因为 allowlist 只检查 `android` 包定义的权限）。⑤ 明确 Device Owner/DPC 只能代授运行时权限与设备管理策略，不能授予 signature/privileged 权限或虚拟屏/输入注入能力；纯普通 APP 无法等价实现“每窗口承载任意第三方 APP + 全局媒体键拦截”。⑥ 构建验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleRelease`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过，合并清单已恢复无 `sharedUserId`。
>
> **v2.104 变更记录（已由 v2.105 更正）**：在“不 root、厂商无法预置系统权限 XML / 无法预置 /system/app”约束下，补充纯 APK 方案。① Manifest 增加 `android:sharedUserId="${cardeskSharedUserId}"`，`build.gradle.kts` 通过 `-PcardeskSharedUserId=...` 或 `local.properties` 的 `cardesk.sharedUserId` 注入；默认空字符串由 PackageParser 视为未声明，普通 / 调试构建不受影响。目标设备可构建 `-PcardeskSharedUserId=android.uid.systemui`，让平台签名 APK 加入 SystemUI 的 shared UID（uid 10188，签名同 platform），按 Android 权限模型共享该 appId 已授予的 signature 权限：`INJECT_EVENTS`、`ADD_TRUSTED_DISPLAY`、`INTERNAL_SYSTEM_WINDOW`、`MANAGE_ACTIVITY_TASKS`、`WRITE_SECURE_SETTINGS`、`MEDIA_CONTENT_CONTROL`、`START_ACTIVITIES_FROM_BACKGROUND`、`SET_ACTIVITY_WATCHER`、`REAL_GET_TASKS`、`REMOVE_TASKS`、`SYSTEM_ALERT_WINDOW`、`WRITE_SETTINGS`、`BLUETOOTH_PRIVILEGED`、`NETWORK_SETTINGS`、`DEVICE_POWER`、`MONITOR_INPUT`、`MODIFY_PHONE_STATE` 等；多窗口 trusted 虚拟屏 / 每窗口启动 APP / 窗口触控 / 系统输入法 / 剪贴板输入可直接走进程内 UserService。② 共享 UID 缺少 `SET_MEDIA_KEY_LISTENER`：`SystemPrivilege` 新增 `canUseGlobalPriorityMediaKeys()`（`MODIFY_PHONE_STATE` + `MEDIA_CONTENT_CONTROL`），`MyUserService.startMediaKeyRouting` 放开该能力；`UserMediaKeyRouter` 在 `OnMediaKeyListener` 注册失败时回退到全局优先 `MediaSession`（`setFlags(FLAG_EXCLUSIVE_GLOBAL_PRIORITY=0x10000)` + `setActive(true)`），`onMediaButtonEvent` 复用 `MediaKeyTapDelegate` 的单击 / 双击 / 长按过滤逻辑，非 NEXT/PREVIOUS 或对应功能关闭的按键转发给当前活跃音乐会话（扩展了 PLAY/PAUSE/PLAY_PAUSE/HEADSET_HOOK/STOP/FAST_FORWARD/REWIND，且过滤掉自身会话）。③ 共享 UID 仍然缺的能力已记录降级：`CAPTURE_SECURE_VIDEO_OUTPUT`（不设 SECURE flag，FLAG_SECURE 页面可能黑屏）、`ADD_ALWAYS_UNLOCKED_DISPLAY`（锁屏）、`INSTALL_PACKAGES` / `FORCE_STOP_PACKAGES`（自更新走用户确认、窗口关闭依赖 `DESTROY_CONTENT_ON_REMOVAL` 清理）、`MANAGE_APP_OPS_MODES`（依赖共享 UID 已授予 `SYSTEM_ALERT_WINDOW` / `WRITE_SETTINGS` 权限在 AppOp 默认态下放行）、`MANAGE_ACTIVITY_STACKS`（任务栈监听可能失败）。④ `SystemPrivilege.describe` 增加 `uid` / `sharedUid` / `globalMediaKeys`；平台签名但权限被 allowlist 拦截时的 warning 增加 `-PcardeskSharedUserId=android.uid.systemui` 提示。⑤ 新增 `system/SIGNATURE_PERMISSIONS.md` 方案 D（sharedUserId，纯 APK）与方案 E（不 root 的 ADB shell / MySuperServer：`LocalAdbClient` 连接 127.0.0.1:5555，以 shell uid 运行，不依赖 root，前提是设备允许 ADB 并信任密钥）。⑥ 风险提示：`sharedUserId` 已废弃、与 SystemUI 共享 UID 属高风险方式，需安全评审并先在目标机验证 `adb install` 与 `SystemPrivilege` 日志；若 ROM 拒绝安装或权限不符，则只能回到方案 A/B 或方案 E。⑦ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleRelease`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；分别用 `-PcardeskSharedUserId=android.uid.systemui` 与默认参数检查合并清单得到 `android:sharedUserId="android.uid.systemui"` / `""`。
>
> **v2.103 变更记录**：定位“平台签名匹配但 `INJECT_EVENTS` 等 signature 权限全部 granted=false”的原因并给出解决方案。① 根因：目标机（Android 15 / T1160）的 `device_config permissions android.permission.flags.signature_permission_allowlist_enabled=true`，Android 15+ 的 `AppIdPermissionPolicy.shouldGrantPermissionBySignature()` 在签名匹配后还会检查 **signature permission allowlist**：只有预置系统应用（`packageState.isSystem()` / updated system app）或列入 `<signature-permissions>` 清单的包，才授予 `android` 包定义的 `signature` 权限；普通 `/data/app` 的平台签名包只拿到 normal 权限（所以日志里 `GROUP` 只显示 `queryTasks=true`，其余全 false）。② 新增 `system/signature-permissions-mycardesk.xml`，用 `<signature-permissions package="com.sven.cardesk">` 列出 APP 需要的全部 signature 权限；`system/Android.bp` / `system/Android.mk` 新增 `prebuilt_etc`（安装到 `/system/etc/permissions/`），`make-magisk-module.sh` 同步复制；APK 仍按普通 APK 安装 / 升级，不放 priv-app。③ 新增 `system/make-signature-permissions-magisk-module.sh`：只把该 XML 挂到 `/system/etc/permissions/` 的 Magisk / KernelSU 模块，适合已有 root、APK 普通安装的设备。④ 方案二：若可预置 APK，放到 `/system/app/MyCarDesk/`（`privileged: false`，仍不是 priv-app）也能满足 `packageState.isSystem()` 直接绕过 allowlist；后续覆盖安装保持 updated system app 授权。⑤ `SystemPrivilege` 新增诊断日志：`platformSigned=true` 但 `inProcess=false` 时提示 signature permission allowlist 原因与处理方式（预置 XML 或预置 `/system/app`，否则回退 MySuperServer）。⑥ 验证：`<signature-permissions>` XML 语法与 `SystemConfig.readSignatureAppPermissions` / `PermissionAllowlist.getSignatureAppAllowlistState` 解析路径核对一致；部署后重启，`dumpsys package com.sven.cardesk` 应出现 `INJECT_EVENTS: granted=true` 等，APP 日志应变为 `SystemPrivilege ownProcess=true inProcess=true ... inject=true trustedDisplay=true secureDisplay=true ... mediaKeys=true`。
>
> **v2.102 变更记录**：复查“只有平台系统签名、普通安装（不在 /system/priv-app）”形态下的多窗口 / 触控 / 蓝牙媒体键 / 剪贴板输入 / 其他系统功能，修复静态审计发现的问题。① Manifest 补充 `BLUETOOTH_PRIVILEGED`（语音静默开关蓝牙）、`NETWORK_SETTINGS`（Android 10+ `setWifiEnabled`）、`MANAGE_APP_OPS_MODES`，并同步 `system/privapp-permissions-mycardesk.xml`；以上均为 signature 权限，平台签名普通安装即可授予。② 新增 `privileged/SystemAppOps`：启动时把自身 `SYSTEM_ALERT_WINDOW` / `WRITE_SETTINGS` AppOp 置为允许（`SET_MODE` 通过反射调用，无权限时只记录日志），避免平台签名安装仍被权限引导强制要求手动开启“显示在其他应用上层 / 修改系统设置”，悬浮球、悬浮输入条、语音灵动岛与升级后恢复自动旋转得以直接工作。③ `HiddenApiAccess` 补齐 `IWindowManager`、`AppOpsManager`、`IProcessObserver`、`ITaskStackListener`、`media/session` 豁免；`MyApplication` 在 `SystemPrivilege` / `SystemAppOps` 之前调用 `allow()`，`UserMediaKeyRouter.start()` / `SystemAppOps` / `UserTouchHelper` 各自再兜底调用一次；成功后才置 `applied`，避免早期失败后永不重试。④ 方向盘媒体键：`MediaKeyTapDelegate` 过滤 `ACTION_DOWN repeatCount>0`，长按不再被误判为双击（长按下一曲误唤醒语音 / 长按上一曲误确认订单）。⑤ 窗口输入：`InProcessInputHelper` 为 KeyCharacterMap 生成的事件补 `SOURCE_KEYBOARD`；`KEYCODE_PASTE` / DEL / ENTER 使用 `SOURCE_KEYBOARD + FLAG_FROM_SYSTEM`，与 `input keyevent` / `WindowInputHelper.keyTap` 对齐，修复中文剪贴板粘贴在 WebView / 编辑器里无反应。`WindowImeInputOverlay` 修复悬浮输入条 `LayoutParams` 被写成 1×1、实际宽度未使用的问题；窗口菜单在“系统输入法未进入虚拟屏”时恢复“键盘输入”手动入口。⑥ `UserDisplayHelper` 记录 `setDisplayImePolicy` 是否真正生效（读回校验），`WindowImeInputOverlay.shouldUseOverlay()` 在系统签名同一进程内按该状态判断：trusted 屏但 IME 策略失败时也弹悬浮输入条；`MyUserService.startActivity` 进程内启动成功后再次调用 `applyImePolicyLocal`，覆盖部分 ROM 在新任务创建后重置 IME 策略的行为。⑦ `MySuperServerClient` 在系统签名模式下忽略外部 MySuperServer Binder 注册与断开回调，避免设备上残留的旧 root / adb 服务端退出时误拆进程内窗口。⑧ `MyUserService.startActivity` 最后兜底不再无条件返回 true：`scrcpy.ActivityManager.startApp` 改为返回 `START_*` 结果（异常 -1），只有 `>=0` 才算成功；`InProcessSystem.startActivity` 引入“超时=结果未知”三态，主线程等待超时按成功处理，避免原请求稍后执行又触发重试导致重复任务。⑨ 虚拟屏创建增加最小 flags 兜底（`OWN_CONTENT_ONLY|SUPPORTS_TOUCH|DESTROY_CONTENT_ON_REMOVAL`）；`scrcpy.DisplayManager` 的 `dumpsys display` 回退只在 shell/root 身份执行，进程内 `getDisplayInfo` 为空时直接返回 null，由 `Display.getRealMetrics()` 兜底，避免主线程同步拉起进程。⑩ 健壮性：`UserProcessLifeChecker` 用 `getPackageUidAsUser` 解析非 0 用户 uid（原先把 userId 当 flags）；`OrderResultManager.callPassenger` 在任务栈查询返回 null 时不再删除已学习的打电话坐标；`OrderAccessibilityHelper` 在系统签名模式缺少 `WRITE_SECURE_SETTINGS` 时不再尝试必然失败的 shell 通道；`SystemPrivilege.init` 改为计算完成后再置 `initialized`，消除 ContentProvider Binder 线程并发读到半初始化状态的竞态。⑪ 关键修复：MySuperServer 的 `shellContext` 由 `createPackageContextAsUser` 创建、没有 Application，`applicationContext` 为 null；`SystemPrivilege.init` / `isOwnProcess` 现在回退到 `context` 本身，修复 shell 进程里 `createVirtualDisplay` / `updateAppConfig` / `registerWindowApp` 全部 NPE、窗口无法打开的问题（实机 T1160 已验证修复后 `createVirtualDisplayWithFlags111` / `startActivity isSuccess=true` 恢复正常）。⑫ `UserProcessLifeChecker.init` 改为每个进程只注册一次观察者（APP 重启只更新 service），并在 `MyUserService` 的 APP binder 死亡回调里 `unregisterProcessObserver` / `unregisterTaskStackListener` + 清理窗口与 uid→pid 状态，避免常驻 MySuperServer 在多次 APP 重启后累积监听、旧窗口误报休眠。⑬ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleRelease`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T1160（普通安装 + adb shell superServer）实测两个窗口恢复、`createVirtualDisplay` / `startActivity` / 首帧正常，点击窗口日志 `forwardTouch displayId=...` → `UserTouchHelper injectInputEvent ... result=true`，方向盘媒体键单击 / 双击 / 长按过滤正常，`VoiceKeyboardDebugReceiver` 中文剪贴板粘贴 `paste result=success`，悬浮输入条宽度正常显示。系统签名整机仍需按 `SystemPrivilege` 日志确认 `inject/trustedDisplay/secureDisplay/mediaKeys` 等能力全部 granted，并用 `apksigner verify --print-certs` 核对 APK 证书与 ROM platform 证书一致。

>
> **v2.101 变更记录**：① 修复竖屏长按三点不能与左右窗口交换位置：`DragCallback.getMovementFlags()` 竖屏由只允许 UP/DOWN 改为同时允许 `UP | DOWN | LEFT | RIGHT`，拖动可以跨越左右两列触发 `onMove()` 交换 adapter position。② 拖动结束继续同步 `items`、`ratios`、`portraitAspectRatios` 并 `persistOrder()`；实机竖屏将左侧窗口拖到右侧后窗口包名顺序交换，随后切横屏仍保持新顺序。③ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.100 变更记录**：① 竖屏长按底部比例横条时与横屏一致：`activateResize()` / `finishResize()` 调用 `setResizeHighlight()`，拖动中的窗口显示白色背景、APP 图标和“上下拖动调整窗口大小”文案；提示文案根据竖屏网格选择 vertical。② 竖屏顶部三点支持长按拖动排序：移除 `startWindowDrag()` 中的竖屏禁用，`DragCallback` 竖屏使用 UP|DOWN 方向；`WindowAdapter.moveItem()` 同步移动 `portraitAspectRatios`，拖拽结束调用 `persistOrder()`，切换横屏后窗口顺序和宽高比继续生效。③ 竖屏瀑布流底部预留滚动空间，最后一个应用窗口的比例横条可完整显示；“猜你想要”空窗口不显示比例横条。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.99 变更记录**：① 横屏切换到竖屏时操作栏默认显示：`ActionBarUiManager.applyOrientationDockState()` 的 `portrait` 分支目标改为 `false`（显示 Dock），不再强制隐藏；横屏仍恢复横屏方向上次的隐藏 / 显示状态。② 竖屏用户手动隐藏后，同方向内保持隐藏；再次从横屏进入竖屏会重新默认显示。③ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.98 变更记录**：① “猜你想要”快捷窗口始终隐藏顶部三点手柄：`updateDragHandleVisibility()` 判断 `empty && items.lastOrNull() === item`，只有最后一个空快捷窗口隐藏；其它空窗口仍显示三点并可关闭。`updateQuickLaunchVisibility()` 在窗口增删 / 排序时同步刷新手柄。② 窗口板拖动从三指改为四指：`WindowBoardView.dispatchTouchEvent()` 的横屏左右翻页与竖屏上下滚动都改为 `pointerCount >= 4`；引导文案同步改为“四指左右滑动 / 重播四指滑动演示”。③ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.97 变更记录**：① 竖屏瀑布流底部多预留 14dp 滚动空间（`handleSpace`），最后一个窗口的比例横条可以完整滚入可视区。② “猜你想要”空窗口（`currentPackageName == null`）不再绘制底部比例横条，也不会命中长按调比例。③ 空窗口恢复显示顶部三个点手柄：`updateDragHandleVisibility()` 对所有窗口都设为 VISIBLE；`WindowUiManager.showWindowMenu()` 不再因为窗口没有 APP 而直接返回，空窗口菜单至少提供“关闭窗口”，`WindowBoardView.closeWindow()` 也允许关闭空窗口。④ 空窗口不会显示“窗口高度”入口（横屏也只在有 APP 时显示），避免对空占位做无意义高度调整。⑤ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.96 变更记录**：① 修复横屏最右侧一直显示窗口分隔号：`ResizeDecoration.onDrawOver()` 原来把窗口右边缘的拖动分隔号 `coerceAtMost(parent.width - 2dp)` 钳制到屏幕右边；当第 4 个窗口右侧在屏幕外时，它会在屏幕最右侧画出一条固定分隔号。现在只有在分隔号位置仍位于窗口可视范围内才绘制（`x in 0..parent.width-2dp`），窗口右侧滑出屏幕时直接跳过；第五个 / 第 4 个窗口滑入可视区后分隔号自然跟随该窗口右边缘。② `findResizeIndex()` 同步改为跳过屏幕外分隔号，避免右侧不可见分隔号仍可命中拖动。③ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.95 变更记录**：① 修复竖屏 Dock item 不垂直居中：`applyScale()` 的横屏上下 margin 标签只在横屏生效，竖屏不再把旧 margin 应用到新布局，快捷应用、右侧按钮、时间电量等全部按 `Gravity.CENTER_VERTICAL` 居中。实测 Dock 中心 y=1868，Logo / 按钮 / 快捷图标 / 时间电量组合中心均在 1867~1868。② 竖屏底栏高度使用 `preferences.bottomBarWidthDp`（与横屏 Dock 宽度一致，实测均为 104px）；竖屏横向 item 间距统一 10dp。③ 竖屏恢复按钮改为布局中原有的 `dockRestoreBottom`（底部居中、贴底），横屏使用 `dockRestore`。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.94 变更记录**：① 竖屏恢复按钮改用布局中原有的 `dockRestoreBottom`（56×20dp、屏幕底部居中、贴底），横屏继续使用左侧 `dockRestore`；`ActionBarUiManager.updateRestoreButtons()` 按方向和隐藏状态切换两个按钮的可见性，两个按钮都绑定“恢复操作栏”。② 竖屏操作栏高度不再固定 68dp，改为与横屏 Dock 宽度一致（`preferences.bottomBarWidthDp`，默认 60dp）；高度随设置项同步变化。③ 竖屏 item 横向间距统一为 10dp（与横屏竖向 action 间距一致），右操作组内部按钮间距也从 8dp 调整为 10dp；所有模块通过 `Gravity.CENTER_VERTICAL` 垂直居中。④ Logo 保持原 48dp 图标大小。⑤ 实机（T1160）验证：竖屏底部顺序为（左→右）Logo → 隐藏（向下）→ 语音 → 接单 → 护眼 → 分隔号 → 菜单 → 快捷应用 → 时间电量；时间电量为上下同一 item 且垂直居中，底栏高度与横屏 Dock 宽度一致，恢复按钮使用贴底样式。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.93 变更记录**：① 操作栏顺序按需求重排。横屏从上到下：时间电量 → 快捷应用列表 → 菜单 → 分隔号 → 护眼 → 接单助手 → 语音助手 → 隐藏 → Logo；竖屏从右往左：时间电量 → 快捷应用列表 → 菜单 → 分隔号 → 护眼 → 接单助手 → 语音助手 → 隐藏 → Logo（即代码中的从左到右反向排列）。② 时间 + 电量仍是同一个上下排列 item，竖屏在底部栏垂直居中。③ Logo 恢复原 48dp 图标大小，不再放大。④ 竖屏护眼 / 接单 / 语音 / 隐藏按钮组内部顺序反转为“隐藏 → 语音 → 接单 → 护眼”，保证从右往左阅读顺序正确；隐藏按钮保持向下。⑤ `AppWindowHostView` 的临时 detach 释放延迟由 350ms 放宽到 2000ms，避免 RecyclerView 跨多帧重排时误释放虚拟屏导致窗口 APP 空白。⑥ 实机（T1160）验证横屏 / 竖屏操作栏顺序符合要求，时间电量同组并居中，Logo 原尺寸。⑦ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.92 变更记录**：① 操作栏恢复原来的模块交互布局：取消扁平 `DockItem` 适配器，横屏恢复左侧竖向模块（时间电量 → 菜单 → 快捷应用 → 分隔线 → 右侧操作 → Logo），竖屏恢复底部横向模块（Logo → 时间电量 → 菜单 → 快捷应用占满剩余宽度 → 右侧操作）。② 时间与电量合并为同一个 module item，竖屏 / 横屏都上下显示（`clockBatteryGroup`）；Logo 图标加大到 56dp。③ 竖屏隐藏按钮旋转 -90° 显示向下箭头；恢复按钮改为屏幕底部居中、`bottomMargin=0`，并使用底边直角 / 顶边圆角背景 `bg_dock_restore_bottom`，真正贴着屏幕底部。④ 竖屏隐藏天气时继续同步隐藏天气后的分隔线（`topDistanceDivider` 需 `showWeather && showDistance`）。⑤ 实机（T1160）验证：横屏左侧模块布局恢复正常，时间 / 电量同组；竖屏底部模块布局正常，快捷应用与右侧操作均可见，恢复按钮贴底居中、隐藏按钮向下。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.91 变更记录**：① 操作栏改为扁平 RecyclerView：新增 `DockItem` / `DockItemAdapter`，横屏纵向、竖屏横向，所有条目都是列表 item（Logo、时间+电量、菜单、每个快捷应用、护眼、接单、语音、隐藏）。Logo item 尺寸加大到 72/68dp，图标本身 56dp；时间与电量合并为同一个 item 上下显示；竖屏隐藏按钮旋转 -90° 显示向下箭头。② 快捷应用按每个 APP 独立 item 渲染，长按仍进入快捷启动设置；应用列表刷新时同步重建 item，避免底部栏缺少快捷应用。③ 竖屏恢复按钮改为屏幕底部居中显示。④ 竖屏隐藏天气时同步隐藏天气后的分隔线：`topDistanceDivider` 现在要求 `showWeather && showDistance` 才显示。⑤ 实机（T1160）验证：竖屏底部为横向 RecyclerView，可横向滚动查看全部快捷应用与右侧操作；Logo、时间/电量、菜单、快捷应用、隐藏按钮均正常；横屏恢复左侧纵向 list。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.90 变更记录**：① 竖屏两列改为瀑布流：`layoutPortraitGrid()` 使用左右两列各自的 Y 游标，把下一张卡片放进当前较矮的列，窗口顶部不再强制对齐；卡片高度继续按横屏记录的 `portraitAspectRatios` 计算，宽高比保持一致。② 每张竖屏窗口底部新增小横条：`ResizeDecoration.drawPortraitHandles()` 在卡片底部绘制 40dp × 4dp 横条，`findResizeIndex()` 在横条附近命中；`ResizeTouchListener` / `activateResize()` / `finishResize()` 增加竖屏分支，长按后上下拖动可改变卡片高度与宽高比（0.42–0.99），松手后保持。③ 竖屏拖动比例后切回横屏：`syncLandscapeRatiosFromPortraitAspects()` 用 aspect 反算横屏 ratios 并持久化，保证横竖屏窗口比例一致。④ 旋转不再重载窗口 APP：`AppWindowHostView.onDetachedFromWindow()` 改为延迟 350ms 释放虚拟屏，旋转时 RecyclerView 短暂 detach / attach 会取消释放；`onAttachedToWindow()` 取消待释放并复用原虚拟屏。实测横屏切竖屏日志只有“宿主窗口暂时隐藏 → 重新绑定 TextureView Surface”，没有释放 / 创建虚拟屏 / 绑定应用 / 首帧重新启动。⑤ 实机（T1160 / 1200×1920）验证：瀑布流两列、底部横条可见；旋转前后 APP 画面保持、虚拟屏尺寸不变。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.89 变更记录**：① 竖屏操作栏移到底部：`ActionBarUiManager.applyOrientationLayout()` 在竖屏把 `mainContent` 改为垂直排列、Dock 放到底部，模块改为横向：Logo、时间 / 电池、应用菜单、快捷启动、右侧操作；快捷启动 `RecyclerView` 改横向、`QuickLaunchAdapter` 支持动态 `setVertical()`，竖屏按宽度计算可见数量和图标大小。② 竖屏窗口改为上下滚动的两列网格：`WindowBoardView` 新增 `layoutPortraitGrid()`，每行两个窗口，卡片宽度取半屏，高度 = 宽度 / 横屏时记录的该窗口宽高比；`portraitAspectRatios` 在横屏布局时更新，保证横竖屏切换后窗口宽高比不变。③ 竖屏支持三指上下自由滚动：`beginVerticalGesture()` / `handleVerticalGesture()` 按三指质心 Y 位移更新 `scrollOffset`，松手停住不吸附；窗口板同时实现 `canScrollVertically()` / `scrollVerticallyBy()`，空白区域可原生上下滚动。④ 竖屏隐藏“窗口高度”入口（窗口高度由两列宽度和比例决定），横屏保留原高度调节。⑤ 竖屏每次进入仍强制隐藏底部操作栏，恢复按钮改为底部左侧；横屏恢复左侧操作栏及其上次隐藏状态。⑥ 实机（T1160 / 1200×1920）验证：竖屏显示两列窗口（宽度约 580，高度按 0.45~0.49 比例）、第三行向下滚动；底部 Dock 显示 Logo、时间、电量、菜单、5 个快捷应用和右侧操作；横屏切回左侧 Dock 与横向窗口，宽高比保持。⑦ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.88 变更记录**：① 竖屏每次进入都强制收起操作栏：`ActionBarUiManager.applyOrientationDockState()` 在 `portrait=true` 时固定 `setDockHidden(true)`；横屏仍恢复该方向上次的隐藏状态。② 竖屏 Dock 收放不再改变窗口尺寸：`WindowBoardView.applySidebarInsetPadding()` 在隐藏 Dock 时把 Dock 宽度平均分到左右内边距，可用宽度与显示 Dock 时一致，窗口只整体移动 / 居中，不触发 `VirtualDisplay.resize`。实测同一窗口在 Dock 显示 / 隐藏前后均为 `712×1597`。③ 高度调节不再进入白屏 / 图标遮罩过渡：`WindowUiManager.showWindowHeightAdjust()` 移除 `beginWindowResizeTransition()` / `finishWindowResizeTransition()`，窗口内容保持可见，只改变显示尺寸。④ `WindowDisplayController.resizeVirtualDisplay()` 增加取整容差（4px 且不超过旧宽度 1.5%），高度滑杆过程中窗口比例取整产生的微小差异不再调用 `VirtualDisplay.resize`；实测竖屏高度从 61% 调到 89%，虚拟屏仍保持 `1069×2400` / `1073×2400`，无 resize / 重载日志。⑤ 实机验证：竖屏手动显示 Dock 后切横屏再切回竖屏，Dock 重新强制隐藏、恢复按钮显示；高度调节期间窗口内容不再闪白或重新加载。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.87 变更记录**：① 操作栏隐藏状态按方向分别记忆：`ActionBarUiManager` 维护 `dockHiddenByOrientation`，横屏隐藏后切竖屏、再切回横屏仍保持横屏隐藏；用户在任一方向手动展开 / 收起也会更新该方向的状态。② 修复反复横竖屏切换窗口越来越宽：`WindowBoardView.onSizeChanged()` 先按新方向刷新 Dock 隐藏时的右侧内边距，再做宽高比换算，避免用旋转前旧 padding 算完比例、旋转后又按新宽度布局造成每次累加放大；实测连续两轮旋转窗口保持 `509×1142` / `558×1142` 不变。③ 竖屏窗口高度独立缓存：`DesktopPreferences` 新增 `portraitWindowHeightRatio`（0 表示自动保持横屏窗口大小），`WindowBoardView.resolveWindowHeight()` 竖屏优先使用该比例，100% 即填满剩余屏幕高度；横屏的 `windowHeightRatio` 不覆盖。高度弹窗按当前方向显示实际比例并写入对应缓存，取消时恢复两个方向的配置。④ 横屏切竖屏时记录横屏实际窗口高度作为“自动”基准，因此默认竖屏窗口仍与横屏像素大小一致。⑤ 实机（T1160 / 1200×1920）验证：横屏隐藏操作栏→竖屏→回横屏仍隐藏；连续旋转窗口尺寸稳定；竖屏高度滑杆从默认约 61% 调到 100% 后窗口约 826×1853，竖屏缓存 `0.995`，横屏缓存仍为 `1.0`。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.86 变更记录**：① 竖屏状态栏精简：`TopBarUiManager.applyElementVisibility()` 在竖屏强制隐藏天气、CPU / 内存 / 温度仪表，横屏仍按设置显示；用户设置项不修改，切回横屏自动恢复。② 竖屏操作栏默认收起：`ActionBarUiManager` 新增 `applyOrientationDockState(portrait)`，首次进入竖屏自动隐藏 Dock 并显示左侧恢复按钮，横屏自动恢复显示；记录上次方向，用户在竖屏手动展开后不会被 onResume / 配置回调强制再次收起。③ 竖屏窗口默认尺寸与横屏一致：`WindowBoardView.resolveWindowHeight()` 改为以窗口板“短边”为高度基准（横屏取可用高度、竖屏取可用宽度），默认窗口不再随竖屏更高的可用高度被放大。④ 竖屏内容不足一屏时把整组窗口水平居中（`contentCenterOffset`），窗口垂直方向继续居中；三指触摸命中窗口的坐标反算同步扣除居中偏移。⑤ 实机（T1160 / 1200×1920）验证：竖屏天气与三个性能仪表隐藏、Dock 收起且恢复按钮可见；同一窗口横屏 558×1142，切竖屏后仍为 558×1142，像素宽高完全一致并上下居中；竖屏 Dock 隐藏时不补右侧 Dock 宽度，窗口板使用完整屏幕宽度，默认窗口在内容不足一屏时水平居中。⑥ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.85 变更记录**：① 三指滑动窗口板改为完全跟手：保留 `pointerCentroidX` 位移到 `scrollOffset` 的 1:1 映射，松手时直接停在当前 offset，不再执行 `finishPageGesture()` 的整窗吸附 / 翻页动画。② 删除 `pageOffsets()`、`pageSnapAnimator`、`animateScrollTo()`、`pageGestureDirection` 与 `PAGE_SNAP_DURATION_MS`，避免竖屏下松手后自动滚到第一个 / 最后一个窗口使其完全显示。③ 松手后仅恢复窗口阴影，三指引导“已学会”判定、窗口位置持久化与方向切换后“上次触控窗口完整可见”逻辑保持不变。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.84 变更记录**：① 横竖屏切换保持窗口宽高比：`WindowBoardView.onSizeChanged()` 在检测到方向变化时，按上一布局的实际窗口像素宽度 ×（新窗口高度 / 旧窗口高度）换算每张卡片的 `ratios`，再反算回新方向的比例域，非默认宽度 / 已拖拽宽度窗口不再在竖屏被压窄或在横屏被拉宽。换算后的比例通过新增 `onAspectRatiosChanged` 只写入 `cardRatios`，不覆盖按 APP 包名缓存的宽度；空窗口仍按新方向默认 0.45 比例。② 旋转后上次触控窗口完整可见：`WindowBoardView.dispatchTouchEvent()` 记录 ACTION_DOWN 命中的窗口 index，方向切换时把它写入 `pendingVisibleWindow`，下一次布局按新窗口宽度自动调整 `scrollOffset`，保证该窗口完整落在可视区域内（宽度超过整个可视区域的极端卡片仍按左边界对齐）。③ 实机（T1160 / 1200×1920）验证：横屏窗口约 559×1142（比例 0.49），切竖屏后约 905×1844（比例仍约 0.49），再切回横屏恢复 0.31 的宽度比例并持久化；`card_ratios` 中空窗口比例按当前方向更新。3 个窗口时触摸第 2 个 TikTok 窗口后切竖屏，第 2 个窗口完整可见、第 1 个窗口只露出左侧一部分，确认“上次触控窗口完整可见”生效。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.83 变更记录**：① 定位并修复 `Input dispatching timed out (Application does not have a focused window)` ANR：根因是 `MainActivity.onResume()` 无条件给桌面宿主窗口设置 `FLAG_NOT_FOCUSABLE`，系统因此没有 focused window，任何按键 / 输入事件都可能等待焦点超时；堆栈中的 `TextureView.draw` 只是 ANR 抓取时主线程正在绘制，不是根因。② 改为 `FLAG_ALT_FOCUSABLE_IM`：桌面窗口保持可获焦、可接收按键，但默认不成为输入法目标，避免抢走窗口虚拟屏里应用的键盘；同时清理可能残留的 `FLAG_NOT_FOCUSABLE`。应用抽屉搜索框获得焦点时临时清除 `FLAG_ALT_FOCUSABLE_IM`，失焦 / 关闭抽屉 / 启动应用后恢复，保证宿主自己的搜索键盘可用。③ 实机（T1160 / 1200×1920）安装 debug 包验证：横屏、竖屏切换正常，按键事件后 logcat 不再出现 `Input dispatching timed out` / ANR。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.82 变更记录**：① 恢复平板横竖屏切换：删除 Manifest 中所有 Activity 的 `screenOrientation="landscape"`，移除 `LandscapeLock` 对 Activity / 系统自动旋转的强制锁定，新增 `ScreenRotationSupport` 在升级后一次性恢复 `ACCELEROMETER_ROTATION`；应用不再固定横屏。② 竖屏页面适配：`MainActivity.onConfigurationChanged()` 重新计算状态栏、窗口板和操作栏尺寸，并新增 `AppDrawerController.applyGridColumns()` 按当前屏幕宽度重新计算应用抽屉列数；`SettingsActivity` 竖屏时左侧导航由 180dp 收窄到 148dp、内容区左右留白由 32dp 收窄到 20dp；`MemberPurchaseActivity` 竖屏时把会员权益与套餐支付从左右 4:3 分栏改为上下 1:1 排列，横屏恢复原分栏。③ 各 Activity 继续使用 `configChanges` 处理方向变化，不重建页面；设置页、登录页、反馈页、WebView 等弹性布局保持可滚动，`AppDialogFragment` 在方向变化时重新计算弹窗宽度 / 高度并同步系统栏。④ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.81 变更记录**：① 灵动岛左侧语音识别 / 思考指示器的动画周期由 1100ms 放慢到 1800ms（`VoiceWaveIndicator.WAVE_DURATION_MS`），声波柱与思考三点的律动更平缓。② 设置页“账号管理”弹窗宽度由 900dp 收窄到 560dp 上限；竖屏 / 窄屏再按屏幕宽度 82% 收窄，避免弹窗几乎铺满屏幕，内容仍完整展示二维码、会员有效期与退出 / 注销操作。③ 验证：`:app:compileDebugKotlin` 通过。
>
> **v2.80 变更记录**：① 窗口选项菜单去掉“键盘输入”入口，只保留窗口高度与关闭窗口；输入框获得焦点时的 `WindowImeInputOverlay` 自动悬浮输入兜底不变，debug 广播验证入口保留。② “猜你想要”快捷启动 item 收紧：图标尺寸按窗口宽度自适应并限制在 26–50dp，item 宽度改为“图标 + 内边距”，整组应用按固定间距水平居中，不再均分窗口宽度导致图标过大、间距过散。③ 状态栏文字 / 图标缩放比例去掉旧的 0.75 / 0.9 下限，改为跟随高度比例缩放到最低 0.5（20dp 高度），解决状态栏调矮后内部 item 不跟着变小的问题。④ 修复从设置页返回桌面时窗口应用被重新打开一遍：`WindowDisplayController.onSurfaceTextureDestroyed()` 在宿主 View 仍然 attached（设置页等二级页面短暂覆盖）时不再释放虚拟屏，只释放输出 Surface 与 GL 渲染器，返回后由 `handleSurfaceAvailable()` 把新 Surface 重新绑定到原虚拟屏；真正 detach / 退出仍由 `onDetachedFromWindow()` 释放。`WindowUiManager.applyConfiguration()` 只在配置数量与当前窗口数、窗口板容量都不一致时才重建窗口板，避免关闭窗口后 `maxWindowCount` 偏大导致返回桌面时误触发 `configure()` → `clearApp()` → 重新启动全部应用。窗口内接单助手状态条打开设置页时，Activity 上下文不再额外添加 `FLAG_ACTIVITY_NEW_TASK`，避免设置页被当成新任务。⑤ 验证：`:app:compileDebugKotlin`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.79 变更记录**：兼容“只有系统签名、普通安装（不在 /system/priv-app）”的交付形态，同时复用原有 UserService 架构。① `SystemPrivilege` 改为能力判断：只有 APP 自身进程（包名 / uid 匹配，排除 MySuperServer 的 shell context）且持有 `INJECT_EVENTS` 时才启用 APP 进程内 `MyUserService`；平台签名、system app 只用于日志诊断。其余能力逐项判断：`canCreateTrustedDisplay`（ADD_TRUSTED_DISPLAY + INTERNAL_SYSTEM_WINDOW）、`canCreateSecureDisplay`（CAPTURE_SECURE_VIDEO_OUTPUT）、`canUseAlwaysUnlockedDisplay`、`canStartActivity`、`canWatchActivities`、`canQueryTasks`、`canWriteSecureSettings`、`canUseMediaKeys`；启动时日志输出每项 granted 状态，便于现场排查。② `UserServiceClient.bind()` 系统模式直接 `new MyUserService(applicationContext)` 并 `attachAppBinder(MyAppService)`，`IMyUserService` 原接口与 `UserServiceClient` 其余方法完全复用；`prewarm` 提前创建本地服务。③ `UserDisplayHelper` 按能力组合 flags：trusted + secure 齐全用 SECURE+TRUSTED；缺 secure 只创建 trusted 屏（FLAG_SECURE 页面黑屏但窗口可用）；缺 trusted 创建普通屏并自动走 `WindowImeInputOverlay` 主屏悬浮输入框兜底；`ALWAYS_UNLOCKED` 仅在权限存在时添加。④ `MyUserService` 只做进程内适配：`startActivity` 优先使用当前 RESUMED Activity + `ActivityOptions.setLaunchDisplayId`（无 `START_ACTIVITIES_FROM_BACKGROUND` 时前台 Activity 仍可启动），失败回退原 `startActivityAsUser`；`keyboardInput` 在有 `INJECT_EVENTS` 时用 `InProcessInputHelper`（ASCII KeyCharacterMap / 中文剪贴板粘贴），否则保留原 shell 队列；`setClipboardText` 系统模式用 `AppClipboard`；`injectTouch` 跨进程仍 recycle，本地由 `UserServiceClient` 复制 MotionEvent，避免重复回收。⑤ `attachAppBinder` 继续复用 `UserProcessLifeChecker`，但缺少 `SET_ACTIVITY_WATCHER` 时跳过窗口进程监听（不影响窗口显示 / 触摸；接单助手仍有 2 秒 `getTopActivity` 轮询兜底）；`updateAppConfig` 继续复用 `UserMediaKeyRouter`，缺少 `SET_MEDIA_KEY_LISTENER` / `MEDIA_CONTENT_CONTROL` 时只记录日志并返回 false，不影响其他功能。⑥ `MySuperServerClient.isConnected()` 系统模式恒 true；`startAsync / ensureStarted / createUserService` 不启动服务端；`AppInitializer` 系统模式跳过 MySuperServer，改为 `UserServiceClient.prewarm`。⑦ Manifest / `privapp-permissions-mycardesk.xml` 补充 `SET_ACTIVITY_WATCHER`、`SET_MEDIA_KEY_LISTENER`；普通安装时这些 signature|privileged 权限由平台签名直接授予，不需要预置 priv-app 白名单。⑧ 验证：`:app:compileDebugKotlin`、`:app:compileDebugJavaWithJavac`、`:app:assembleDebug`、`:app:assembleRelease`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；非系统签名设备走原 SuperServer 路径不受影响；系统签名普通安装需在对应整机镜像上查看 `SystemPrivilege` 日志确认各能力授予情况。

>
> **v2.78 变更记录**：修复首页启动时多个提示弹窗（权限引导、升级、蓝牙、登录、会员 / TTS 引导等）同时叠加的问题，改为严格轮流展示：先弹 A，A 关闭并回到宿主 Activity 后再弹 B。① 根因：`AppDialogManager` 原来按 token 存 `currentFragments`，不同 token 的弹窗会同时 add 到 FragmentManager，所有调用方各自弹各自的，没有全局串行约束。② `AppDialogManager` 重写为单实例队列：`queue` 按调用顺序保存待展示弹窗，`current` 最多一个；`showConfirm/showCustom` 先入队，`onDialogDismissed` 后再按 160ms 间隔取下一个。同一 token 重复 show 会替换排队项；正在显示同一 token 时关闭旧弹窗并在队首插入新配置。③ 每次 show 生成独立 `requestId`（`AppDialogFragment` 新增 `ARG_REQUEST_ID`），按钮回调 / dismiss 回调按 requestId 定位，旧 fragment 的延迟 `onDismiss` 不会误删同名新弹窗的回调；`onDismiss` 回调继续在原时机触发。④ 队列保存 `WeakReference<FragmentActivity>`；只有宿主处于 RESUMED 且是当前最上层 Activity 时才展示。弹窗确认按钮跳系统设置 / 蓝牙设置后，队列暂停；`LifecycleUtils.onActivityResumed` 与 `MainActivity.onResume` 触发 `AppDialogManager.onActivityResumed()`，回到桌面 150ms 后再继续 B。销毁的宿主请求自动丢弃；`showNextIfPossible` 优先选择当前 RESUMED 宿主的队首请求，避免不同 Activity 的请求互相阻塞。⑤ `AppUpdatePrompt` 的升级弹窗（自有 `UpdateDialog`）通过 `tryAcquireExternalPrompt()` / `releaseExternalPrompt()` 接入同一互斥：有提示弹窗 / 队列未清空时不显示，600ms 后重试；升级弹窗显示期间提示队列暂停，关闭 / 安装 / Activity 销毁时释放。⑥ debug 包新增 `AppDialogDebugReceiver`：`adb shell am broadcast -a com.sven.cardesk.DEBUG_DIALOG_QUEUE -p com.sven.cardesk` 连续入队 A/B/C；`DEBUG_DIALOG_QUEUE_RESUME` 验证 A 跳系统设置、B 等回到 MainActivity 后再显示。⑦ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；DMG-W00 实测只显示 A，关闭后依次显示 B、C；A 打开系统设置时 B 不显示，返回 MainActivity 后 B 正常弹出，`AppDialogDebugReceiver 弹窗 A 已关闭` / B 显示日志正常。
>
> **v2.77 变更记录**：修复 adb shell 非 root 模式下虚拟屏输入法完全不显示（`applyImePolicyLocal failed ... untrusted virtual display`），并补齐 CarPhoneExtention 同款悬浮输入兜底。① 根因：Android 12 起 `WindowManagerService#setDisplayImePolicy(DISPLAY_IME_POLICY_LOCAL)` 只允许 trusted virtual display；trusted 需要 `ADD_TRUSTED_DISPLAY`，AOSP Shell 有、华为等 ROM 是 signature-only，adb shell(uid=2000) 创建的虚拟屏必然 untrusted，系统键盘不会进入窗口。CarPhoneExtention 并不是把系统键盘放进虚拟屏，而是主屏弹出可获焦悬浮输入条 `MyImeInputFloatManager`，文字/按键通过 `NEW_PARAM_CAR_IME_INPUT` 注入目标 display。② `DisplayFlagHelper` 修正权限位 API 分界：`TRUSTED | OWN_DISPLAY_GROUP` 从 API 31（Android 12）开始，`ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED` 从 33，`OWN_FOCUS | DEVICE_DISPLAY_GROUP` 从 34；新增 `getDisplayFlagForTrusted()`（shell 持权限时只加最小特权位），`getDisplayFlag()` 改为纯基础 flags。此前从 33 才加 TRUSTED，导致 Android 12 / 12L 上即使 root 创建的虚拟屏也是 untrusted。③ `UserDisplayHelper` 按真实能力选 flags：root/system 用 root flags；shell 检查 `ADD_TRUSTED_DISPLAY`，有权限用 trusted flags，没有用基础 flags；带 trusted 创建失败自动降级重试，保证窗口至少能打开。建屏记录 trusted 状态；`applyImePolicyLocal(context, displayId)` 先判断 trusted，untrusted 只打一条可读日志并跳过，不再抛 SecurityException。④ 新增 `widget/WindowImeInputOverlay`：主屏 `TYPE_APPLICATION_OVERLAY` 悬浮输入条（顶部，避开底部系统键盘），EditText 组词结束（composing span 清除）后按增量计算插入/删除，插入走 `input -d <displayId> text`（ASCII）或剪贴板 + `keyevent 279`（中文），删除补发 DEL、回车发 66；提供退格 / 关闭按钮，窗口虚拟屏释放或主界面 `onPause` 时自动关闭；只有 untrusted 虚拟屏才自动启用。⑤ `OrderAccessibilityService` 无障碍配置新增 `typeViewFocused | typeViewTextSelectionChanged`；输入框获得焦点（`source.isEditable` 或焦点节点可编辑）自动弹悬浮条；系统键盘按 FALLBACK 显示在主屏、而用户最后操作的是 untrusted 虚拟屏时也切换为悬浮条（同一次键盘显示周期只弹一次，关闭后不强制回弹）；输入法窗口事件不再改写 `lastActiveDisplayId`。`AppWindowHostView` 的用户点击回调新增 `onWindowTapped(displayId, x, y)`：点击点落在焦点输入框内时补一次触发，覆盖不发焦点事件的 App。⑥ 窗口菜单新增“键盘输入”手动入口；新增 `ic_keyboard`。⑦ debug 包新增 `WindowImeDebugReceiver`：`adb shell am broadcast -a com.sven.cardesk.DEBUG_IME_OVERLAY --ei displayId <id> --es packageName <pkg>` / `DEBUG_IME_OVERLAY_CLOSE`。⑧ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；DMG-W00（Android 12 / adb shell uid=2000）实测滴滴搜索框获得焦点后自动弹出悬浮输入条，键盘显示在主屏，`input -d 529 text 123` 注入后滴滴手机号输入框显示 `123`，`WindowImeInputOverlay sendDiff` / `MyUserService keyboardInput inputText result=success` 日志正常。
>
> **v2.76 变更记录**：① `MediaKeyTapDelegate` 移除 `isBluetoothConnected` 参数和判断，MySuperServer 进程收到方向盘上下一曲即按单击 / 双击处理，不再依赖蓝牙连接状态。② `UserMediaKeyRouter` 删除 `queryBluetoothConnected`、蓝牙 Manager 字段、蓝牙 import 和注册日志中的 `bluetooth=`；root/shell 进程不再查询蓝牙。③ `BluetoothConnectionChecker` 仅保留给 APP 启动引导使用，删除仅供 MySuperServer 使用的 `ensureInitialized()`，并更新注释说明媒体键监听不检查蓝牙。④ APP 进程启动引导保持不变：未连接时仍弹窗引导去蓝牙设置，但按键功能本身不再等待 / 依赖该检测。⑤ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T70Pro 在未连接蓝牙时通过 adb 注入媒体键，单击日志 `single tap forward key=87` / `forward key=87 to com.netease.cloudmusic`，双击日志 `notify app media key action=voice_wake` 且 APP 正常触发语音识别。
>
> **v2.75 变更记录**：① 新增 `media/BluetoothConnectionChecker`：APP 与 MySuperServer 共用蓝牙连接判断，除 A2DP / HEADSET / HID_HOST / A2DP_SINK 外，再用已配对设备的 `BluetoothDevice#isConnected()` 兜底覆盖 HID / SPP 车机。② MySuperServer 是 app_process，没有执行 `ActivityThread#initializeMainlineModules()`，`UserMediaKeyRouter` 注册前调用 `BluetoothConnectionChecker.ensureInitialized()` 通过反射补设 `BluetoothFrameworkInitializer` 的 `BluetoothServiceManager`，修复 `BluetoothAdapter: BluetoothServiceManager is null`。③ `MediaKeyTapDelegate` 恢复蓝牙连接判断：未连接时媒体键直接放行，连接后才接管上下一曲，并恢复按下 / 抬起消费锁与重复键处理。④ `MainActivity` 每次启动在权限通过后检查一次蓝牙：未连接时弹窗“蓝牙未连接”，说明双击下一曲 / 上一曲功能，提供“去连接”跳转 `Settings.ACTION_BLUETOOTH_SETTINGS` 与“稍后”；从蓝牙设置返回且已连接时 Toast 提示；语音助手 / 接单助手都关闭时不弹窗。⑤ 新增对应字符串。⑥ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T70Pro 真机确认启动弹窗展示、`UserMediaKeyRouter registered uid=0 bluetooth=false`、未连接时 `media key code=87 consumed=false`，且 `BluetoothServiceManager is null` 日志消失。
>
> **v2.74 变更记录**：① 修复单击方向盘按键时 `UserMediaKeyRouter dispatch media key failed`（AudioManager 在 shell 上下文内部 `mContext` 为空导致 NPE）：单击转发改为通过 `MediaSessionManager#getActiveSessions(null)` 选择正在播放的 `MediaController`，直接调用 `transportControls.skipToNext()/skipToPrevious()`；没有可用媒体会话时只记录日志，不再调用 `AudioManager.dispatchMediaKeyEvent`。② APP -> UserService 参数改为统一通道：`IMyUserService` 用 `updateAppConfig(String json)`（事务码 18）替代 `setMediaKeyRoutingEnabled(...)`；JSON 当前包含 `mediaKeyRoutingEnabled` / `voiceAssistantEnabled` / `orderAssistantEnabled`，`MyUserService` 保存最近一次 `appConfig`，后续需要同步新参数时只扩展 JSON 字段并复用该接口。③ `MediaKeyRouter` 所有启停与开关变化统一调用 `syncUserServiceConfig(enable)`：启动、停止、设置页返回后都由同一个方法构建 JSON 并同步到 UserService，`buildConfigJson()` 是唯一的字段扩展点。新增公开 `syncConfig(context)` 供设置页 / 语音快捷指令复用；`VoiceAssistantSettingsHelper`（总开关、麦克风授权、会员校验）、`OrderAssistantSettingsHelper`（接单助手总开关）、`VoiceQuickCommandManager`（语音开关接单 / 语音助手）均已接入。`MainActivity.startFunctionalModules()` 中 `MediaKeyRouter.start()` 调整到会员校验与语音助手启停之后，保证首次同步的是最终开关状态。④ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T70Pro 真机验证 UserService 注册成功并收到媒体键。
>
> **v2.73 变更记录**：方向盘媒体键监听去掉 APP 进程通道，统一由 UserService 的 root/shell 进程负责。① `MediaKeyRouter` 删除 APP 进程 `MediaSessionManager#setOnMediaKeyListener` 注册、蓝牙广播监听、单击转发与双击判定，只保留：启动 / 停止 UserService 媒体键监听、同步语音助手 / 接单助手开关、接收 UserService 双击动作回调。② `MediaKeyTapDelegate` 只由 `UserMediaKeyRouter` 使用；单击转发、蓝牙连接判断、double tap 均在 MySuperServer 进程完成。③ 删除 APP Manifest 的 `SET_MEDIA_KEY_LISTENER`、`system/privapp-permissions-mycardesk.xml` 白名单项，以及 `HiddenApiAccess` 中的 `android/media/session` 豁免。④ 保留 `IMyUserService#setMediaKeyRoutingEnabled(enabled, voiceEnabled, orderAssistantEnabled)` 与 `media_key_action` 回调链路。⑤ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T70Pro 真机确认 `UserMediaKeyRouter registered uid=0` 且能收到 `media key code=87/88`。
>
> **v2.72 变更记录**：方向盘上下一曲监听改为双通道，普通安装也能使用。① 新增 `media/MediaKeyTapDelegate`：抽取单击 / 双击判定，供 APP 进程与 MySuperServer 进程共用；窗口仍为 400ms，双击后 600ms 内忽略多余按键。② `MediaKeyRouter` 启动时检查 `SET_MEDIA_KEY_LISTENER`：APP 进程持有时沿用原 `MediaSessionManager#setOnMediaKeyListener`；未持有时改由 `UserService` 在 MySuperServer 的 root/shell 进程中注册监听。③ `IMyUserService` 新增 `setMediaKeyRoutingEnabled(enabled, voiceEnabled, orderAssistantEnabled)`（事务码 18），`MyUserService` 新增 `UserMediaKeyRouter` 管理监听生命周期；APP 异常退出 / binder 死亡 / UserService destroy 时自动注销，`SERVICE_IMPL_VERSION` 升到 14。④ `UserMediaKeyRouter` 在 root/shell 进程完成蓝牙连接判断、单击转发（AudioManager 注入并带 downTime 防自拦截）和双击识别；双击下一曲 / 上一曲通过 `IMyAppService.sendMsg({"type":"media_key_action","action":"voice_wake|confirm_order"})` 通知 APP，`MyAppService` 在主线程调用 `VoiceAssistantService.startMediaKeyWake()` / `OrderAssistantEngine.autoConfirmOrderByMediaKey()`。⑤ 语音助手 / 接单助手开关通过 `MediaKeyRouter.start()` 重复调用同步给 UserService，关闭对应功能时该按键直接放行。⑥ MySuperServer 是 app_process，没有执行 `ActivityThread#initializeMainlineModules()`；`UserMediaKeyRouter` 在首次构造 `MediaSessionManager` 前通过反射补设 `MediaFrameworkPlatformInitializer` 的 `MediaServiceManager`，避免 `getMediaSessionServiceRegisterer()` 空指针。⑦ 日志补充 `SET_MEDIA_KEY_LISTENER` 与真实 cause，便于确认 root/shell 是否注册成功。⑧ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；T70Pro 真机（APP 普通安装、MySuperServer uid=0）已确认日志输出 `MediaServiceManager initialized` 与 `UserMediaKeyRouter registered uid=0`。
>
> **v2.71 变更记录**：新增蓝牙连接下的方向盘上下一曲按键路由。① 新增 `media/MediaKeyRouter`：通过反射注册系统隐藏接口 `MediaSessionManager#setOnMediaKeyListener`（新增 `SET_MEDIA_KEY_LISTENER` 权限及 privapp 白名单），并监听 `BluetoothAdapter` / `BluetoothA2dp` / `BluetoothHeadset` / ACL 广播；仅当蓝牙已连接（A2DP / HEADSET / HID_HOST / A2DP_SINK）时接管 `KEYCODE_MEDIA_NEXT` / `KEYCODE_MEDIA_PREVIOUS`，未连接或对应功能未开启时直接放行。② 400ms 内连续按两次“下一曲”调用 `VoiceAssistantService.startMediaKeyWake()`：无需唤醒词，播放“我在”后直接开始一轮语音识别；思考 / 播报中再次触发则废弃当前轮次重新开始。③ 400ms 内连续按两次“上一曲”调用 `OrderAssistantEngine.autoConfirmOrderByMediaKey()`，复用 `OrderResultManager.autoConfirmCurrentOrder()` 自动确认当前订单；触发后 600ms 内吞掉多余按键，避免三连击重复执行。④ 单击“下一曲 / 上一曲”先消费原按键，等待双击窗口结束后通过 `AudioManager.dispatchMediaKeyEvent` 转发给系统媒体会话，正常切歌；注入事件携带原始 `downTime`，监听端据此放行，避免被自身再次拦截形成循环。⑤ 删除 `OrderAssistantEngine.handleMediaKeyEvent` 及“双击下一曲确认订单”旧逻辑与 `MainActivity.dispatchKeyEvent` 中已注释的调用，改由 `MediaKeyRouter` 统一处理；`HiddenApiAccess` 增加 `android/media/session` 豁免。⑥ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过；真机需确认车机蓝牙遥控按键实际以媒体键形式进入 `MediaSessionService`。
>
> **v2.70 变更记录**：接单助手设置页新增“播报上车欢迎语”开关，默认开启。① `DesktopPreferences` 新增 `orderAssistantWelcomeEnabled`（`order_assistant_welcome_enabled`，默认 `true`）。② `settings_section_order_assistant.xml` 在欢迎语编辑区上方新增 `orderAssistantWelcomeSwitch`，关闭后欢迎语内容仍保留，仅停止播报；总开关关闭时该开关与编辑按钮一起置灰，关闭欢迎语播报时编辑按钮同步置灰。③ `OrderResultManager` 在尾号页返回行程消费 `welcomePending` 时检查开关；关闭则不生成 `welcomeText`，并清除待播状态；25 秒延迟播报前再次检查开关，避免用户中途关闭后仍播放。④ 提示文案同步更新为“关闭上方开关后不播报”。验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.69 变更记录**：优化上车欢迎语触发条件。① 只有整页 OCR 真正识别到手机尾号输入页（命中手机号 / 尾号提示）时才置 `welcomePending`；自动触发尾号语音、手动报四位尾号都会标记，单纯使用上次缓存键盘坐标不标记。② 只有底部 OCR 重新识别回 `TYPE_START_NEW_ORDER` / `TYPE_ARRIVE_END`（`fromType = FROM_BOTTOM`）时才消费 `welcomePending` 并保留原有 25 秒延迟播报欢迎语；整页尾号页巡检本身不会提前触发。③ 行程结束 / 收车状态继续清除 `welcomePending`，避免跨订单误播。验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.68 变更记录**：`my_car_config` 解析出的 `robotOrderRules` / `driverApps` 正式接入接单助手。① `MemberConfig` 新增 `robotOrderRules: List<MyRobotOrderRuleBean>?` 与 `robotPackageNameList: List<String>?`，Gson 直接解析后台配置。② `MemberRepository.loadConfigByKey("my_car_config")` 解析成功后调用 `OrderTextRules.updateRulesByConfig(robotOrderRules, robotPackageNameList)`，网络配置与本地缓存配置都会应用。③ `OrderTextRules.updateRulesByConfig` 沿用原有可变规则表写法：先用 `MyRobotOrderRuleBean.getInitDataList()` 重置内置规则，再按 type 追加后台 `robotOrderRules` 并去重；`driverApps` 保存到公开的 `robotPackageList`。④ `OrderTypes.isDriverApp()` 在原有内置包名之外增加 `OrderTextRules.robotPackageList.contains(packageName)`，后台下发的新接单 App 包名立即参与接单助手窗口判断。⑤ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.67 变更记录**：`OrderPageCoordinateCache` 的缓存比例不再根据当前窗口宽高实时计算，统一改用 `DesktopPreferences.windowWidthRatio(packageName)` 中按 APP 包名缓存的窗口宽度比例，key 继续包含包名 + 比例 + 动作。包名窗口比例变化时旧坐标失效：`onWindowSizeChanged` 对比新旧比例并清除旧 key，同时 `save/get` 时调用 `pruneOtherRatios` 清理同包名下其它比例的历史坐标，避免回调时机差异导致旧数据残留。APP 尚未缓存过包名窗口比例时使用固定 `w:default` 占位，不回退窗口宽高；等包名比例写入后自动切换并清理旧占位缓存。所有 `call_button` / `resume_listen` 坐标统一走该比例。验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.66 变更记录**：① 删除语音助手“给乘客发消息”快捷指令及全部相关逻辑：移除消息指令解析、默认消息文案、消息按钮 / 输入框 / 发送按钮坐标缓存、消息页整页 OCR、消息文本注入、消息热词与设置页说明；`VoiceKeyboardInput` 与无障碍发送按钮相关改动同步回退。② 行程页整页巡检只保留两类结果：手机尾号输入页、结束订单 / 继续接单页。拨号器页面继续作为误判保护，不被识别为尾号页。③ 手机尾号页命中后主动触发语音识别，改为 60 秒连续识别窗口：单次 ASR 没有提取到四位有效数字（空白 / 静音 / 提示音回声 / 识别失败）时在 60 秒内自动重新开麦；一旦识别到最后四位有效数字立即停止，并交给接单助手点击数字键盘输入。每次重试会按剩余时间设置看门狗，避免超过总窗口。④ 结束订单页：整页 OCR 识别“继续接单 / 继续听单 / 继续出车 / 开始听单 / 开始接单”等按钮，缓存百分比坐标与识别时间；语音“完成行程 / 结束行程”命中后优先直接点击该缓存按钮恢复听单，点击后再触发底部 OCR 校验；未识别到结束页时仍走原有“点击行程主按钮 + 延迟 OCR 恢复听单”流程。⑤ 按钮坐标缓存继续按 driver App 包名 + 窗口宽高比持久化，宽高比变化清除旧坐标。⑥ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.65 变更记录**：按现场使用方式重新收敛行程页 OCR 与坐标缓存。① OCR 重新统一先识别底部 `FROM_BOTTOM`，不再在行程中直接整页识别；只有底部结果 `type=-1` 且当前状态仍是 `TYPE_START_NEW_ORDER` / `TYPE_ARRIVE_END` 时，才按底部 hash 去重（同 hash 3 秒内不重复）发起 `FROM_TRIP_PAGE_STATE` 整页状态识别。移除进入行程 / 到达终点时的主动整页巡检。② 手机尾号页命中后仍直接触发语音识别，但语音指令会话单独使用 30 秒等待窗口（`PHONE_TAIL_START_MUTE_MS`）与 40 秒看门狗；识别结果允许“后四位 1234 / 尾号 1234”等说法，只取最后一组连续四位数字，并按 OCR 识别的前 / 后位要求和数字键盘坐标点击输入。③ 新增 `OrderPageCoordinateCache`：所有学习到的按钮坐标统一保存为占窗口宽高的百分比，写入 `order_page_coordinates` SharedPreferences，key 绑定 `driver App 包名 + 窗口宽高比`；窗口宽高比变化时清除旧宽高比下的全部动作坐标，重新由用户点击学习。④ 缓存动作包括：`call_button`、`message_button`、`message_input`、`message_send`、`resume_listen`。消息页整页 OCR 命中“请输入”时同步缓存输入框坐标与发送按钮坐标；用户真实点击进入消息页时缓存触发消息页的按钮坐标；语音“给乘客发消息”优先直接点击缓存消息按钮 + 输入框 + 发送按钮，不再等待 OCR，缓存缺失时才回退到整页 OCR 轮询。⑤ 结束订单页：整页 OCR 识别“继续听单 / 继续接单 / 继续出车 / 开始听单 / 开始接单”等按钮并缓存坐标与识别时间；15 秒内语音“结束行程”直接点击该恢复听单按钮，无需重新 OCR；进入新行程状态时清除结束页缓存。⑥ 打车电话坐标同样改为持久化百分比缓存，原有顶层电话 Activity 确认逻辑保留；点击未跳转电话页时删除缓存。⑦ 手机尾号页自动触发、消息页学习、结束页恢复听单均保留窗口顶部提示与日志。⑧ 验证：`:app:compileDebugKotlin`、`:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug` 通过。
>
> **v2.64 变更记录**：接单助手新增行程中页面级 OCR 判断与语音“给乘客发消息”。① 接单助手处于 `TYPE_START_NEW_ORDER` / `TYPE_ARRIVE_END` 时，底部 ROI 变化不再只识别底栏，而是入队 `FROM_TRIP_PAGE_STATE` 做整页 OCR；进入行程 / 到达终点时也会延迟 800ms 补一次整页巡检，避免页面跳转后底栏无变化而漏识别。整页结果仍走原底部规则更新订单状态，并新增页面状态判断。② 手机尾号页：整页 OCR 同时命中“手机 / 尾号 / 电话”提示和数字键盘时，接单助手通过 `VoiceAssistantService.startPhoneTailListening()` 直接触发一次语音识别（无需先说唤醒词），TTS 提示“请说手机尾号四位数字”；识别结果走 `OrderAssistantEngine.handleVoicePhoneTailDigits()`，允许“后四位 1234 / 尾号 1234”等说法，只取最后一组连续四位数字，再复用原 `FROM_VOICE_PHONE_TAIL` 点击键盘输入前 / 后两位。同一尾号页 15 秒内只触发一次。③ 消息页：用户真实点击行程窗口后，`onUserTap` 同时记录“打电话 / 发消息”候选坐标，并在 1s / 2.5s / 4s / 6s 多次整页巡检；OCR 在页面中下部命中“请输入 / 输入消息 / 输入内容”且未命中手机尾号提示时，把刚才点击位置缓存为 `messageButtonCache`，提示“已记录给乘客发消息位置”。④ 语音快捷指令：`VoiceQuickCommandManager` 新增“给乘客发消息 / 给乘客发送消息 / 发消息给乘客 / 告诉乘客”等匹配，正文取关键字后的原始识别文本，未带正文时默认“您好，我已达到您的上车位置”；命中后 `OrderResultManager.sendPassengerMessage()` 检查消息按钮坐标，没有时提示“还没有学习到发送消息的位置，请先手动点击一次给乘客发消息按钮”，有缓存则点击进入消息页。⑤ 发送链路：`FROM_MESSAGE_SEND` 在 0.5s / 1.2s / 2.2s / 3.5s / 5s 整页 OCR 轮询，命中输入框后先点击提示位置获得焦点，再调用 `VoiceKeyboardInput.submit(..., displayId=窗口 displayId, removePunctuation=false)` 写入文本，最后优先通过 `OrderAccessibilityService.clickSendButtonOnDisplay()` 点击“发送”按钮，失败时点击 OCR 识别的发送按钮，再退化为回车发送；日志与顶部提示覆盖学习、未学习、发送成功 / 失败。⑥ `VoiceKeyboardInput` 新增可指定 displayId 与保留标点参数；`OrderAccessibilityService.pasteToFocusedInput(displayId)` 支持直接指定虚拟屏，避免多窗口串写。⑦ 语音热词与设置页说明补充“给乘客发消息”；`order_assistant_help_content` 更新自动尾号与发消息说明。⑧ 验证：`:app:compileDebugKotlin` 通过；真机需验证不同平台尾号页、消息页和发送按钮的可访问性差异。
>
> **v2.63 变更记录**：把 `MyUserService` 里的剪贴板实现抽取到统一 helper，`MyUserService` 只保留转发。① 新增 `userservice/UserClipboardHelper.kt`：集中维护 `IClipboard` 反射调用、AIDL 参数适配（`(ClipData,pkg)` / `+userId` / `+attributionTag` / `+deviceId`）、`callingPackage="com.android.shell"`、shell uid 的读回校验、root 只写不读、`ClipboardManager` 兜底、代理缓存与全部日志。② `MyUserService` 删除 `ClipData` / `ClipboardManager` 导入、`clipboardProxy` 字段、`SHELL_PACKAGE` / `DEVICE_ID_DEFAULT` / `SHELL_UID` 常量及 6 个剪贴板私有方法；`setClipboardText()` 现在是单行委托 `UserClipboardHelper.write(context, text, targetUserId)`，`keyboardInput` 逻辑不变。③ `SERVICE_IMPL_VERSION` 升到 13。④ 真机验证（Android 16 / root 与 shell 两种 uid）：root 写 `UserClipboardHelper write uid=0 ... (skip read-back for non-shell uid)`，shell 读回内容正确、未被清空；shell 写 `readBack=15 match=true`；测试后已还原用户剪贴板内容。⑤ `:app:assembleDebug`、`:app:lintDebug` 通过。
>
>
> **v2.62 变更记录**：语音“键盘输入”的 shell 剪贴板链路修复，WebView / Flutter 输入框恢复可用。① 根因：`MyUserService` 运行在 MySuperServer（shell uid=2000 或 root uid=0），它的 Context 由 `ActivityThread.systemMain()` 派生，`getOpPackageName()` 是 **"android"**；`ClipboardManager.setPrimaryClip/getPrimaryClip` 会把 `callingPackage="android"` 传给 `ClipboardService`，系统先执行 `AppOpsManager.checkPackage(2000, "android")`，直接抛 `Package android does not belong to 2000`。uid=0（root）能通过该校验，所以表现为“root 可以、非 root 不行”。CarPhoneExtention 的 adbServer 能读写，是因为它直接调用 `IClipboard` 并显式传 `callingPackage="com.android.shell"`。② 修复：`MyUserService.setClipboardText` 改为反射调用隐藏的 `IClipboard`，参数按本机 AIDL 版本自动适配（`(ClipData,pkg)` / `+userId` / `+attributionTag` / `+deviceId` 四种重载），callingPackage 固定 `com.android.shell`；**只有 shell uid 才读回校验**——root 下 `getPrimaryClip("com.android.shell")` 会走 `addActiveOwnerLocked` 的包名归属校验，抛 `Calling uid 0 does not own package com.android.shell` 后系统主动清空剪贴板，导致粘贴为空（已实测复现：root 读一次后 shell 侧读回变成 null）；root 只写不读，并额外用 `ClipboardManager` 补写一次。`attachAppBinder` 记录调用方 uid / user，多用户设备写对应用户的剪贴板。③ `keyboardInput` 的 `input text` / `input keyevent 279` / `input keyevent <code>` 三条分支都补上 `-d <displayId>`——之前只改了 keyevent 分支，ASCII 与粘贴分支仍注入主屏，root 设备表现为“识别成功但没有输入”；剪贴板写入失败时不再发送粘贴键。④ `VoiceKeyboardInput` 改为 **shell 优先**，shell 不可用时才回退“APP 进程写剪贴板 + 无障碍 `ACTION_PASTE`”，因为部分 Flutter / WebView 控件不响应无障碍粘贴。⑤ `ShizukuApiHelper.setClipboardText` 改为 APP 进程优先、shell 兜底并删除错误的“读回内容 == 原文”成功判定（Android 10+ 后台读取返回 null）。⑥ `SERVICE_IMPL_VERSION` 升到 12。⑦ 真机验证（Android 16 / root，MySuperServer uid=0，framework `IClipboard` 5 参）：root 写剪贴板后日志 `skip read-back for non-shell uid`，shell 读回内容正确、不再被清空；shell uid 写剪贴板 `readBack=14 match=true`；生成的命令为 `input -d 93 keyevent 279` 与 `input -d 93 text 'abc 123'`。⑧ 构建：`:app:assembleDebug`、`:app:lintDebug` 通过。
>
> **v2.61 变更记录**：窗口触摸与键盘焦点链路优化。① `AppWindowHostView` 的触摸转发从 `onTouchEvent` 移到 `dispatchTouchEvent`：应用画面接管窗口时（`runningPackage != null`、虚拟屏有效、`appTexture` 可见、占位页不可见），在 `ACTION_DOWN` 决策一次并让整条手势（DOWN / MOVE / UP / CANCEL）独占转发给虚拟屏，不再调用 `super.dispatchTouchEvent`；占位页（猜你喜欢 / 全部应用 / 应用休眠恢复）与启动中仍按原样交给宿主 View 树，避免按钮点击被吞。② 目的：`onTouchEvent` 只有在没有子 View 消费 `ACTION_DOWN` 时才触发，宿主里的可点击控件（如接单助手状态条）会把整条手势抢走；且宿主 View 成为触摸目标后会参与按压态 / 长按 / 点击 / 触摸取焦点等 View 逻辑。改为 dispatch 层独占后，同一帧不会出现“宿主 View 与虚拟屏两个接收方”，手势归属从中途变化（半条手势被拆分）导致的触摸失效也一并消除；`requestDisallowInterceptTouchEvent(true/false)` 仍在手势开始 / 结束时成对调用，三指翻页接管时宿主会收到 `ACTION_CANCEL` 并转发给虚拟屏。③ 焦点 / 输入法仍由 WindowManager 决定（宿主 `FLAG_NOT_FOCUSABLE`、虚拟屏 `DISPLAY_IME_POLICY_LOCAL`），dispatch 改动不改变焦点归属，因此新增 `OrderAccessibilityService.imeVisibilityListener`：无障碍服务在 `TYPE_WINDOWS_CHANGED` / `TYPE_WINDOW_STATE_CHANGED` 事件里比较 `imeDisplayIds()`，键盘显示 / 隐藏变化时立即回调 `MainActivity.updateWindowInputFocusMode()`，把 300ms 轮询延迟压缩到下一帧，避免键盘刚弹出时宿主窗口抢焦点导致键盘被销毁；轮询保留为无障碍未连接时的兜底，`onPause` 注销回调。
>
> **v2.60 变更记录**：通知权限改为系统运行时弹窗授权。① 根因：`targetSdk 29` 在 Android 13+ 上调用 `requestPermissions(POST_NOTIFICATIONS)` 不会弹出系统授权框，而是立即回调未授权；跳转通知设置页的方案不符合交互要求。② 修复：`targetSdk` 由 29 提升到 33，通知权限恢复为普通运行时权限，`PermissionGuideController` 继续通过 `ActivityResultContracts.RequestPermission` 直接申请；用户点击“去授权”时系统弹出“允许 / 不允许”授权框，拒绝后仍按强制引导重试或前往设置。③ 兼容性检查：Manifest 组件已全部声明 `android:exported`，`PendingIntent` 已按 Android 12+ 要求区分 `FLAG_IMMUTABLE / FLAG_MUTABLE`，前台服务已声明 `foregroundServiceType`；升级到 target 33 后系统可能重置一次运行时权限，启动引导会自动重新收集并逐项申请。④ 验证：T70Pro（Android 16）实测点击通知步骤“去授权”弹出系统授权框，点击“允许”后日志出现 `PermissionGuide 权限已通过 notifications` 并自动进入下一步；升级安装后主界面、权限门禁、登录提示和桌面显示正常，无崩溃；`:app:assembleDebug` 通过。
>
> **v2.58 变更记录**：启动权限门禁补全，确保每项必要权限都必须经过弹窗说明并由用户开启后才能使用 APP。① `PermissionGuideController` 权限清单新增 Android 13+ `POST_NOTIFICATIONS`（通知）与 `WRITE_SETTINGS`（修改系统设置，固定横屏使用；系统没有“修改系统设置”入口时自动跳过，避免死循环），Manifest 同步声明 `POST_NOTIFICATIONS`。② 权限总览改为列出全部必要权限并标注“已开启 / 待开启”，拒绝提示文案明确“任意一项未开启都无法继续使用 APP”；拒绝后仍只提供“重新授权 / 去设置”，弹窗不可点击外部、不可返回键关闭，直到该权限通过。③ 新增 `PermissionGuideController.hasAllRequiredPermissions()`：`MainActivity` 在权限全部通过前不启动接单助手、语音助手、媒体监听和定时检测，避免用户在权限弹窗背后继续使用功能；全部通过后由 `onPermissionsChanged()` 立即启动；引导过程中权限被撤销会重新收集缺失项并回到对应步骤，已完成引导后若必要权限被关闭，回到 APP 会重新进入强制引导。④ 验证：`:app:compileDebugKotlin` / `:app:assembleDebug` 通过。
>
> **v2.57 变更记录**：① 新增 `system/make-superserver-magisk-module.sh` 与 `system/superserver-module/{service.sh,watchdog.sh}`：只把 `superserver.jar` 内置为 Magisk / KernelSU 模块，不再把 CarDesk APP 一起装成系统应用，APP 仍按普通 APK 安装、卸载、重装。② 开机链路：模块 `service.sh` 把 jar / `run_superserver.sh` / `watchdog.sh` 同步到稳定路径 `/data/adb/mycardesk`，生成 `config.sh`（`APP_UID=0`），写入 `/data/adb/service.d/cardesk-superserver.sh` 并启动 watchdog；稳定副本和 service.d 脚本都在模块目录之外，从 Magisk 禁用 / 删除模块后仍会在下次开机拉起。③ 单实例与保活：`run_superserver.sh` / `watchdog.sh` 改用“临时文件 + ln”原子锁文件，修复旧版 pidfile 被任意 supervisor 退出时误删、现场残留 11 个 supervisor / 2 个 MySuperServer 的问题；supervisor 循环重启 `app_process`，watchdog 每 10 秒检查并重启 supervisor，supervisor 每 5 秒反向检查 watchdog 形成双向看护；两者设置 `oom_score_adj=-1000`，且 TERM 信号会先清理锁再退出。④ APP 无 root 连接：`RootSuperServerManager.isModuleManaged()` 检测 `/data/local/tmp/mycardesk_superserver_module` 标记，模块模式下 APP 不再用自己的 raw jar 覆盖服务端；`MySuperServerClient.ensureStarted` 模块模式只等待 ContentProvider 回传 Binder，不依赖 APP 的 su 授权。⑤ APP 重装重连：`RootSuperServerManager.buildConfig` 固定 `APP_UID=0`；`RemoteBinderSender.isTargetUid` 在 UID 不匹配时按包名重新查询并刷新 APP UID，并移除“同 PID 不再发送”的优化，保证 APP 卸载重装后 UID 变化仍能收到 Binder；`createUserService` 继续按包名校验并从新 APK 路径加载 UserService。⑥ `stopExistingSupervisor` 改为扫描 `/proc` 并 `kill -9` 所有旧 watchdog / supervisor、清理锁文件和 MySuperServer，避免升级 / 部署时被旧看护进程重新拉起。⑦ 已实测 T70Pro（Magisk root）：模块脚本部署后只有一个 watchdog / supervisor / MySuperServer；kill MySuperServer 后由 supervisor 拉起，kill supervisor 后由 watchdog 拉起并接管已有服务端；APP `force-stop` 后重新启动仍通过 Binder 正常使用 root 服务，且 APP 未获得 su 授权、没有覆盖模块 jar。⑧ 产物：`system/build/CarDesk-superserver-1.0.5.zip`。
>
> **v2.56 变更记录**：① 新增 `core/system/LandscapeLock` 固定横屏：Manifest 中所有 Activity 已声明 `screenOrientation="landscape"`，本次在系统构建（具备 `WRITE_SETTINGS`）下再关闭 `ACCELEROMETER_ROTATION` 并按当前屏幕方向写入 `USER_ROTATION`，平板物理旋转时整块屏幕保持横屏；`MyApplication.onCreate`、`MainActivity.onCreate/onResume` 调用，用户从系统设置重新打开自动旋转后回到桌面会再次锁定；dev 构建无写入权限时只打一条降级日志，仍依赖 Activity 横屏声明。Manifest 新增 `WRITE_SETTINGS`（platform 签名构建自动授予，不需要 privapp 白名单）。② `UserProcessLifeChecker` 新增前台 Activity 推送：`onForegroundActivitiesChanged`（进入 / 退出前台都触发）后 250ms 合并查询一次任务栈，按已注册窗口 `displayId` 取最上层 Activity，只有真正变化时才通过 `IMyAppService.sendMsg` 发送 `{"type":"window_top_activity","packageName":...,"displayId":...,"topActivity":"pkg/cls"}`；注册窗口时记录基线、注销时清理，避免首条脏消息和重复刷屏。③ APP 侧新增 `WindowTopActivityEvent`，`MyAppService` 解析新消息类型并投递 EventBus；`OrderAssistantEngine` 在 start/stop 时注册 / 注销订阅并转发给 `OrderResultManager`。④ `OrderResultManager.onWindowTopActivity`：语音“打乘客电话”存在待处理请求时，收到电话页面立即执行拨号；用户手动点击学习打电话位置期间，收到电话页面立即缓存坐标并结束等待；原 2 秒 `getTopActivity` 轮询保留为兜底（同一进程内切换 Activity 时系统不一定回调 onForegroundActivitiesChanged）。⑤ `OrderPhonePageDetector` 兼容服务端只返回包名（没有 `/类名`）的情况。已通过 `:app:compileDebugKotlin` / `:app:compileDebugJavaWithJavac` 编译。
>
> **v2.55 变更记录**：① 窗口输入恢复为“手机基准 + 窗口比例”计算：`resolveDisplaySize(windowW, windowH)` 以主流手机高度 `2400` / `450dpi` 为基准，`r = windowW / windowH`（`r == 1` 按 0.99），`r ≤ 1` 时输入 = `2400×r × 2400`，`r > 1` 时输入 = `2400 × 2400/r`；默认窗口 0.45 仍得到 1080×2400 标准手机屏。拖宽窗口时虚拟屏宽度同步变化并 `VirtualDisplay.resize()`，APP 视口变宽、字号物理尺寸保持稳定；横屏时窗口板切卡片后按新的横屏窗口比例重新计算输入宽高。② `WindowGlRenderer.ocrFrameSize()` 改为按“逻辑画面在窗口中的实际显示尺寸”（contain 后的内容区域像素尺寸）建立 OCR FBO，不再直接用虚拟屏像素尺寸；并新增 `OCR_MAX_WIDTH=1280` / `OCR_MAX_HEIGHT=1600` 上限，避免超宽窗口生成过宽 bitmap。默认 630×1400 窗口的 OCR 位图从约 720×1600 降到 630×1400，小窗口按真实显示尺寸大幅缩小，减少 GPU 读回与 OCR 输入耗时。③ `OcrFrame` 仍上报逻辑画面的归一化 `ocrRect`，下游 `mapGroupsToFrame()` 按 frame 宽高与 `orderWidth/orderHeight` 映射，坐标链路不变。
>
> **v2.54 变更记录**：窗口输入（虚拟屏）改为固定参考市场主流手机，不再读取平板本机宽高 / dpi。① `WindowDisplayController` 删除 `LocalDisplayInfo` / `readLocalDisplayInfo()` / `virtualDisplayDpi`，新增常量 `PHONE_PORTRAIT_WIDTH=1080`、`PHONE_PORTRAIT_HEIGHT=2400`、`PHONE_DENSITY_DPI=450`；`resolveDisplaySize()` 只按窗口方向返回竖屏 1080×2400 或横屏 2400×1080，虚拟屏密度恒为 450dpi。② APP 始终按标准手机视口（约 384×853dp）排版，GL renderer 继续按 contain 等比映射到实际窗口；窗口拖宽 / 调高只改变显示大小与黑边，不改变 APP 视口，因此字号物理尺寸稳定、不会因平板低 dpi 被放大。③ 窗口横竖屏沿用之前的适配逻辑：`DisplayManager` + `displayInfo` 检测到虚拟屏逻辑宽高互换后通知 `WindowBoardView` 把卡片切成横屏 / 竖屏；由于输入固定为 1080×2400 ↔ 2400×1080，旋转本身不需要再 resize 虚拟屏，`resizeVirtualDisplay()` 只在窗口方向变化且目标尺寸与当前逻辑尺寸不同时调用 `VirtualDisplay.resize()`。④ GL 显示链路保持 v2.52 的 `VideoFilter + displayTransform + AffineOpenGLFilter`：旋转由 `displayTransform` 处理，触摸 / ROI 哈希 / OCR 全部在逻辑画面坐标系工作。⑤ 触摸速度补偿仍按“玻璃密度 ÷ contain 缩放比”计算；`touchDragSlopPx` 按 450dpi 计算。（v2.55 起输入宽度重新跟随窗口比例。）
>
> **v2.53 变更记录**：窗口虚拟屏密度增加下限 400dpi（已被 v2.54 的固定 450dpi 手机屏取代）。① `WindowDisplayController` 新增 `virtualDisplayDpi = max(主屏 densityDpi, MIN_VIRTUAL_DISPLAY_DPI)`，`MIN_VIRTUAL_DISPLAY_DPI = 400`；创建虚拟屏、resize、读取 displayInfo 重建几何时统一使用该值，保证低密度平板（实测 T70Pro 主屏 280dpi）的 window 虚拟屏仍按 400dpi 渲染，APP 的 dp/sp 布局与字号的物理尺寸更接近正常手机。② `touchDragSlopPx` 在虚拟屏未创建时也按 400dpi 兜底；`touchVelocityGain` 仍按“玻璃密度 ÷ contain 缩放比”计算，不受虚拟屏密度影响。③ 尺寸计算（NewDisplayCapture.prepare 的窗口比例公式）不变，仅密度变化：T70Pro 默认窗口 630×1400 时虚拟屏仍为 1008×2240，但逻辑视口从 576×1280dp 变为约 403×896dp，GL 仍按 0.625 等比映射到窗口。
>
> **v2.52 变更记录**：窗口画面严格按 CarPhoneExtention `NewDisplayCapture.prepare()/start()` 的流程实现，修复窗口内画面方向、比例、OCR/触摸坐标与显示不一致的问题。① 新增 `com.sven.cardesk.order.VideoFilter` / `Orientation`（逐行复制自 CarPhoneExtention），复用已有 `Size` / `AffineMatrix`；`WindowDisplayController.buildDisplayGeometry()` 按 prepare 计算：`VideoFilter(displaySize)` + `addOrientation(rotation, false, Orient0)` + `addAngle(0)` 得到 `videoSize / eventTransform`，尺寸不是 8 的倍数时 `round8` + `addResize`；`physicalSize` 按 rotation 奇偶取逻辑尺寸或互换后的 buffer 尺寸；`VideoFilter(physicalSize)` + `addRotation(rotation)` 得到显示旋转矩阵，`displayTransform = displayRotationMatrix * eventTransform`。桌面窗口没有视频推流，`maxSize` 固定为 0（不限制），其余流程与手机端一致。② 新增 `WindowRenderMapping`：携带 `physicalSize`（GL 输入纹理）、`videoSize`（逻辑画面）、窗口输出尺寸、`displayTransform` 以及 `displayTransform × 窗口 contain 映射` 合并后的 4x4 `userMatrix`；`OrderWindowRenderer.start/resize` 改为接收该映射。③ `WindowGlRenderer` 显示 shader 改为与 `AffineOpenGLFilter` 完全一致：`tex_coords = tex_matrix * user_matrix * tex_coords_in`，纹理坐标采用左下 (0,0) 的标准布局，删除手工 `flipY`；窗口 letterbox 由 `userMatrix` 越界判断输出黑色。④ ROI 哈希 / 黑屏检测在逻辑画面坐标系工作：hash shader 新增 `uDisplayMatrix`，先 `displayTransform` 再 `tex_matrix` 采样；OCR 的 FBO 按 `videoSize` 建立，user matrix 只做 `displayTransform`（不带窗口 contain），因此 `OcrFrame` 坐标 == 逻辑画面坐标，显示旋转后仍与 `orderWidth/orderHeight`、无障碍节点、点击注入对齐。⑤ `checkDisplayOrientation()` 每次 displayInfo 变化都重建 `physicalSize / videoSize / displayTransform` 并 `renderer.resize(mapping)`；resize 虚拟屏后等待 250ms（`RESIZE_SETTLE_MS`）再读取实际 rotation，避免用旧 displayInfo 覆盖；应用启动完成前每 300ms 重试读取，防止直接横屏启动的 APP 错过方向变化；只有横竖屏方向真正变化时才通知窗口板。⑥ 触摸 `transformToDisplay()` 改为“窗口像素 → 逻辑画面 contain → 逻辑分辨率”两段映射，与 GL 使用同一份几何，旋转时无需额外矩阵。⑦ 虚拟屏 resize 仍由窗口比例驱动，传入逻辑尺寸（与 prepare 一致），拖宽期间由 `setResizeDeferred(true)` 抑制，松手后一次性 resize。
>
> **v2.51 变更记录**：窗口虚拟屏改为“按窗口比例 + 平板本机 dpi”创建，参考 CarPhoneExtention `NewDisplayCapture.prepare()`。① `WindowDisplayController` 新增 `LocalDisplayInfo`：读取主屏 `getRealMetrics()`，按 `rotation` 还原自然方向尺寸，密度取主屏 `densityDpi`（T70Pro 为 1400×2240 / 280dpi）。② `resolveDisplaySize(windowWidth, windowHeight)` 按 prepare 逻辑计算：`r = 窗口宽/窗口高`（`r == 1` 按 0.99），`r ≤ 1` 时虚拟屏 = `主屏自然高度 × r` × `主屏自然高度`，`r > 1` 时 = `主屏自然高度` × `主屏自然高度 / r`；密度恒为主屏密度。③ `createVirtualDisplay()` 用该尺寸 / 密度创建；`resizeVirtualDisplay()` 每次窗口尺寸变化都重新计算，比例或取整尺寸变化时调用 `UserServiceClient.resizeVirtualDisplay()` 更新虚拟屏，并通过 `onDisplaySizeChanged` 通知接单助手重置识别；窗口拖宽期间仍由 `setResizeDeferred(true)` 抑制，松手后一次性 resize。④ 删除固定 1272×2800 / 450dpi 常量与 `VIRTUAL_DISPLAY_*`；GL contain 映射与触摸逆映射代码保持不变，虚拟屏与窗口同比例后黑边趋近 0。⑤ 预期效果（T70Pro 横屏 2240×1400、默认窗口 630×1400）：虚拟屏 1008×2240 / 280dpi（576×1280dp），GL 缩放约 0.625，APP 字号物理尺寸接近系统原生；拖宽窗口后虚拟屏宽度按新比例同步变化。
>
> **v2.50 变更记录**：**回退 v2.47 ~ v2.49 的全部窗口投屏改动**（密度策略调整、固定 1080×2400 / 450dpi 虚拟屏、GL letterbox / user_matrix 映射、OCR FBO 改造），代码恢复至 c88ef75 的 v1.75 密度策略 + 窗口像素尺寸虚拟屏方案（v2.44 记录的“短边恒 360dp”策略经核实从未落库，本仓库实际一直是 v1.75 代码）。① 回退原因：同一份 v1.75 代码在一加 Ace 2（1240×2772 / 451ppi / 竖屏桌面）上窗口投屏一切显示正常，在 14 寸平板（2240×1400 / 约 188ppi / 横屏桌面）上出现部分 APP 字体画面过大、WebView 字号异常。② 根因分析（详见 5.8 节与本次分析）：v1.75 密度公式 `density = clamp(0.42 × 行高px × 160/360 × 字号增长, 160, 420)` 的常数是按“20:9 竖屏高分辨率手机”校准的——在 Ace 2 上行高约 2400~2700px，公式输出 450~500dpi 被 420 上限截断后 ≈ 原生密度 450 的 93%，默认窗口逻辑宽度 ≈ 手机原生 dp 宽（±7%）、窗口宽高比 0.45 ≈ 屏幕宽高比，APP 看到的视口与真机几乎一致，所以“碰巧正确”；在平板上横屏桌面把窗口行高压到屏幕短边（约 1250px，只有手机的一半），公式输出约 233dpi 且偏离面板原生 ppi，调小窗口高度后行高约 560px、基础密度约 105 被 160dpi 下限强行截断，APP 逻辑宽度被压到约 253dp（比正常窄 30%），布局挤压、字号相对放大——这就是平板上“字体画面特别大”的主因；叠加低 ppi 面板（同 dp 字号物理尺寸比 Ace 2 大约 30%）与低密度宽视口触发的 WebView font boosting，构成平板特有的显示异常。③ 后续方向（未实施，先记录）：a) 若继续用窗口像素虚拟屏，需按“面板物理 ppi / 目标手机逻辑宽度”重推密度并重设 160/420 截断上下限（消除小窗口截断）；b) 或按 v2.48/v2.49 的“固定虚拟屏 + 等比映射”思路回归，但需先在平板上实测确认 APP 对固定视口的适配；c) 无论哪种方案，都应把“行高 px < 857 时触发 160dpi 截断”作为回归测试项（14 寸横屏两行窗口必然命中）。
>
> **v2.49 变更记录**：按 CarPhoneExtention `filter.draw(textureId, matrix)` 的模式重构窗口画面映射——映射全部放进 GL shader 的纹理坐标矩阵，不再经过 TextureView 变换，原始画面直接画满 hostView 的 surface。① `WindowGlRenderer`：顶点 quad 恒定全屏（`quadVertices`），新增 `uUserMatrix`（对应 AffineOpenGLFilter 的 `user_matrix`）——`updateUserMatrix()` 按 `min(outputW/inputW, outputH/inputH)` 等比 contain 计算 `uv_input = uv_output × (W/cw, H/ch) - (dx/cw, dy/ch)`，shader 采样坐标越界 [0,1] 时直接输出黑色（黑边），0.002 容差配合 `CLAMP_TO_EDGE` 避免内容边缘 1px 黑缝；全屏 quad 每像素都被写入，删除 `glClear`。v2.48 的内容四边形顶点方案（`updateContentQuad` / `contentVertices`）删除。② OCR 截图路径（`captureOcrFrameGl`）复用 displayProgram，必须显式传恒等 user matrix，否则 contain 缩放会污染截图坐标系；ROI 哈希 shader 直接采样输入纹理、与显示映射无关，不受影响。③ `WindowDisplayController`：删除 `updateTextureTransform()` 与 `textureScale / textureOffsetX / textureOffsetY` 缓存——TextureView 完全不做 `setTransform`；触摸逆映射改为 `transformToDisplay` / `touchVelocityGain` 按当前尺寸现场计算（新增 `containPixelScale()`），与 GL `user_matrix` 同一几何，窗口 px → 虚拟屏 px 恒等对应。④ 尺寸流转不变：窗口拖动只触发 `renderer.resize(input, output)` → GL 线程重算 `userMatrix` + 重建 EGL window surface；虚拟屏仍固定 1080×2400 / 450dpi，仅横竖屏切换互换宽高。
>
> **v2.48 变更记录**：参考 CarPhoneExtention 的 `OpenGLRunner` 管线重构窗口投屏显示——虚拟屏固定为 450dpi 手机屏，GL 等比映射到窗口 TextureView，从根上消灭变形与字号异常，画面与正常市面上的手机完全一致。① 架构：`WindowDisplayController` 创建的虚拟屏不再跟随窗口尺寸，固定为 **1080×2400 / 450dpi**（20:9 主流手机分辨率，宽高比 0.45 恰与默认窗口比例一致，默认窗口无黑边）；APP 在窗口内的 dp/sp 布局、字号、WebView 视口与真机完全相同。② 渲染：`WindowGlRenderer` 参考 CarPhoneExtention `OpenGLRunner + AffineOpenGLFilter` 模式改造——输入纹理 = 固定虚拟屏尺寸（`SurfaceTexture.setDefaultBufferSize`），输出 = 窗口 TextureView buffer；`updateContentQuad()` 计算等比 contain 的内容四边形，`drawDisplay()` 先 `glClear` 黑底再只画内容区域，比例不一致处留黑边，**不拉伸、不裁切、无变形**；TextureView buffer 恒等于窗口尺寸，`setTransform` 恒为单位矩阵（黑边画进 buffer，GL 只做一次重采样）。③ 尺寸流转：窗口拖宽 / 高度调整只调用 `renderer.resize(input, output)` 刷新 GL 映射与触摸逆变换，不再 resize 虚拟屏、APP 不再重排；仅当应用在窗口内旋转（`ROTATES_WITH_CONTENT` 逻辑宽高自动互换）时，`resizeVirtualDisplay` 把虚拟屏 resize 成固定手机屏的互换宽高（1080×2400 ↔ 2400×1080，密度恒 450），`onDisplaySizeChanged` 仅在此刻回调。④ 触摸：`textureScale / textureOffset` 改为 contain 缩放 + 黑边偏移（与 GL 内容四边形同源），`transformToDisplay` 逆映射保持不变；速度补偿改为按“有效玻璃密度 = 玻璃密度 ÷ contain 缩放比”计算 `sqrt(420 / 有效密度)`，窗口越小补偿越强，手感对齐 420dpi 真机。⑤ 接单助手：ROI 哈希 / 黑屏检测本就采样输入纹理归一化坐标，不受影响；OCR 截图 FBO 改为按虚拟屏宽高比整幅渲染（长边上限 1600，约 720×1600 RGBA），`OcrFrame` 坐标系 == 虚拟屏坐标系，`orderWidth/orderHeight` = 固定虚拟屏尺寸，无障碍节点 rect、点击注入、通话按钮学习坐标全部天然对齐，无需改动下游。⑥ 删除：`displayDensityDpi()` 及 `TARGET_WINDOW_WIDTH_DP / MIN_WINDOW_DENSITY_DPI / MAX_WINDOW_DENSITY_DPI / MAX_FONT_GROWTH_SCALE` 常量与 v1.75/v2.44 密度策略（含未落库实验），`displayDensityDpi` 相关日志由“创建虚拟屏成功 … dpi=450”与“虚拟屏方向切换”日志替代。⑦ 内存 / 性能：虚拟屏按 1080×2400 合成（与真机相当），每窗口输入纹理约 10MB；OCR FBO + 缓冲约 14MB；GL 每帧一次 contain 缩放。⑧ 待实机验证：各 APP 在固定 384×853dp 视口下的显示（滴滴 / 抖音 / 哔哩哔哩 / WebView 页面）、拖动窗口时的黑边比例、横屏 APP 的卡片倒置与 GL 映射、接单助手 OCR 点击精度、拖动惯性手感。
>
> **v2.47 变更记录**：本仓库补齐 v2.44 的“短边恒 360dp”虚拟屏密度策略，修复 14 寸 2240×1400 车机窗口内部分 APP 字体画面过大、WebView 字号异常的问题。① 现状核对：agent.md v2.44 已记录该策略与 T70Pro 实测数据，但本仓库 `WindowDisplayController.displayDensityDpi()` 实际仍是 v1.75 策略（按最窄窗口 0.42×行高保持 360dp 计算基础密度 + 字号随窗口宽度增长最多 1.3 倍 + 160/420dpi 上下限截断）；核查提交历史（bdd35c1 引入该策略，其后 507ffb5~c88ef75 均未改动该函数），v2.44 的代码变更从未落库。② 根因（2240×1400 / 约 188ppi 横屏车机）：一是“窗口高度”调小后的多行小窗口（行高约 562px）基础密度 0.42×562×160/360≈105dpi 被 160dpi 下限截断，APP 逻辑宽度从 360dp 被压缩到约 253dp，按窄屏排版后元素与字号相对窗口放大约 1.4 倍，表现为“字体画面特别大”；二是窗口拖宽 / 应用横屏时字号增长使 APP 逻辑宽度达到约 650dp，WebView 以约 650 CSS px 的宽视口排版触发字号自适应膨胀（font boosting），表现为“WebView 字体大小不正常”。③ 修复：`displayDensityDpi()` 改为 `density = min(widthPx, heightPx) × 160 / 360`，竖屏逻辑宽度恒 360dp、横屏逻辑高度恒 360dp；删除 `fontScale` 增长、`MAX_FONT_GROWTH_SCALE` 与横屏反推竖屏宽度的逻辑；密度上下限放宽为 96/1000dpi。④ 触摸补偿与 `touchDragSlopPx` 在 96~1000dpi 区间继续按原公式生效。⑤ 预期效果（2240×1400）：默认全高窗口 563×1250 由 380×844dp 变为 360×800dp 标准手机屏；两行小窗口 253×562 由 253×560dp 变为 360×800dp；宽窗口 / 横屏窗口逻辑宽（高）恒 360dp，WebView 视口与手机一致。⑥ 说明：本策略（v2.48）随后被“固定 450dpi 手机屏虚拟屏 + GL 等比映射”方案整体取代，`displayDensityDpi()` 已删除，记录保留供追溯。
>
> **v2.46 变更记录**：接单助手新增“学习打乘客电话位置”和语音快捷指令“打乘客电话”。① 用户真实点击追踪：`WindowInputHelper` 新增 `onUserTap`，只把“单指、600ms 内、位移不超过 2 倍拖动阈值”的手势视为点击，滑动 / 长按 / 多指手势不参与；`AppWindowHostView` 将虚拟屏坐标回调给 `OrderAssistantEngine.onUserTap()`。② 当前窗口必须是行程中窗口（`TYPE_START_NEW_ORDER` / `TYPE_ARRIVE_END`）才学习：记录点击坐标，延迟 2s 后查询该 display 最上层获得焦点的 Activity；**不再使用 OCR 判断拨号页**。③ 新增 `IMyUserService.getTopActivity(displayId)`：在 MySuperServer shell 进程先取 `getFocusedRootTaskInfo()`（displayId 匹配时直接返回），否则用 `ActivityManagerApis.getTasks()` 按 displayId 取最近运行的 task，返回 `packageName/className`；`UserServiceClient` / `ShizukuApiHelper` 提供封装，`OrderResultManager` 用独立后台线程查询，避免阻塞主线程。④ 新增 `OrderPhonePageDetector`：按 Activity 包名 / 类名判断电话页面（`com.android.dialer`、`incallui`、`com.android.phone`、类名含 Dial / InCall / CallActivity / Caller / Telecom 等），号码输入页、正在拨号页、通话中页都算；`isInCallActivity()` 用于区分已接通页面。⑤ 学习结果按“窗口实例 + APP 包名”缓存在 `OrderResultManager.callButtonCache`：2s 后是电话 Activity 就用刚才的点击坐标更新；不是电话 Activity 就清除旧坐标；窗口尺寸变化 / 窗口从窗口板移除时清除该窗口全部坐标，切换 APP 后切回仍可复用原坐标。⑥ 语音“打乘客电话”（兼容“拨打乘客电话 / 乘客的电话 / 联系乘客 / 给乘客打电话”）：`OrderResultManager.callPassenger()` 点击缓存坐标后延迟 2s 查询顶层 Activity；是电话页面时把顶层 Activity 的包名传给 `OrderAccessibilityService.clickDialButtonOnDisplay()`，只遍历该包的应用窗口、按 layer 从高到低查找并 `ACTION_CLICK` “拨号 / 呼叫”按钮（排除挂断 / 取消），避免误点桌面或系统悬浮窗；找不到按钮时注入 `KEYCODE_CALL` 兜底；如果已经是 in-call 页面（包名 / 类名或“挂断”按钮判断）则只提示“已拨通”；2s 后仍不是电话页面则清除坐标并提示。⑦ `VoiceCommandHotwords`、`sherpa/src/main/assets/hotwords.txt` 增加“打乘客电话”等热词，设置页语音快捷指令列表的接单助手分组补充“打乘客电话”；debug 包新增 `com.sven.cardesk.DEBUG_TOP_ACTIVITY` / `DEBUG_CLICK_DIAL_BUTTON` 广播用于验证；已在 T70Pro 实测顶层 Activity 返回 `com.android.dialer/com.android.dialer.main.impl.MainActivity`，无障碍点击 `content-desc="拨号"` 的绿色按钮后 telecom 状态变为 `ACTIVE`（随后已挂断）。
>
> **v2.45 变更记录**：语音快捷指令新增“键盘输入”。① `VoiceQuickCommandManager` 在四位数字尾号识别之前解析 `键盘输入` 关键字，取关键字后面的识别文本（繁体先转简体，仅去掉冒号 / 逗号等分隔符，保留文字与数字），因此“键盘输入 1234”不会再被误判成手机尾号；关键字允许同音误识别（通过 `VoiceCommandHotwordCorrector` 定位），但写入内容仍取转换后的原文，避免热词纠正改坏用户真正要输入的文字。② 新增 `VoiceKeyboardInput`：中文无法用 KeyEvent 直接输入，复用 `OrderAccessibilityService` 分三级注入——标准 EditText 用 `ACTION_SET_TEXT`；Flutter / WebView / 自定义输入框先用 `root.findFocus(FOCUS_INPUT)` 定位焦点节点，再走剪贴板 + `ACTION_PASTE`；仍失败时向目标 display 注入 `KEYCODE_PASTE`（对应 CarPhoneExtention 的 `input keyevent 279`）。无障碍服务未连接时先调用 `OrderAccessibilityHelper.ensureEnabled()` 并最多等待 3.5 秒完成绑定；无障碍树遍历、剪贴板与按键注入统一放到 IO 线程。③ 剪贴板由 shell 进程写入：`IMyUserService` 新增 `setClipboardText()`，`MyUserService` 用 shell 上下文的 `ClipboardManager` 实现，`UserServiceClient` / `ShizukuApiHelper` 提供封装；避免虚拟屏键盘弹出、宿主窗口不可获焦时被 Android 10+ 剪贴板前台限制拦截，shell 不可用时退回 APP 进程写入并读回校验。④ `OrderAccessibilityService.setTextToFocusedInput()` 按“用户最后聚焦 / 切换窗口的显示器 → 正在显示输入法键盘的显示器 → 当前焦点窗口 → layer 从高到低”的顺序查找输入框：新增 `lastActiveDisplayId`，从 `TYPE_VIEW_FOCUSED` / `TYPE_WINDOW_STATE_CHANGED` 事件解析 displayId，避免多个虚拟屏都保留键盘时把文字写进之前用过的窗口；先找已聚焦的输入框，全部窗口都没有时再退回第一个可见输入框；标准输入框有光标 / 选中文本时按光标位置插入，否则追加到末尾，空输入框直接写入；焦点节点是容器时继续找其下可编辑子节点。未找到可粘贴目标时播报“没有找到可输入的输入框，请先点击输入框”。⑤ `VoiceCommandHotwords` 与 `sherpa/src/main/assets/hotwords.txt` 增加“键盘输入”，设置页与桌面快捷设置弹窗的语音快捷指令列表新增“键盘”分组示例“键盘输入 你好、键盘输入 目的地地址”。⑥ 新增 debug-only `VoiceKeyboardDebugReceiver`（`com.sven.cardesk.DEBUG_KEYBOARD_INPUT`），可在不说话时用广播验证注入链路。已在 T70Pro 实测：高德地图原生搜索框 `ACTION_SET_TEXT` 成功；搜狗浏览器加载百度 WebView 输入框成功写入“WebView测试OK”；shell 剪贴板写入成功，多屏场景按最后交互显示选中正确窗口。
>
> **v2.44 变更记录**：修复窗口内第三方 APP（实测滴滴车主 `com.sdu.didi.gsui`）“生活”板块右侧被截断、部分文字偏小的问题，并统一所有窗口的 APP 逻辑尺寸。① 根因：v1.75 的密度策略按最窄窗口保持 360dp 计算基础密度，然后随窗口加宽把 APP 逻辑宽度继续放大到 460dp 以上；滴滴“生活”是固定约 360dp 宽度的 H5 / 混合页面，逻辑宽度大于设计宽度时内容不会拉伸，右侧被裁切并留下白边，字号相对窗口也偏小。② `WindowDisplayController.displayDensityDpi()` 改为“短边恒为 360dp 手机屏幕”：`density = min(widthPx, heightPx) × 160 / 360`；删除按窗口宽度增加逻辑宽度的 `fontScale` 增长。竖屏逻辑宽度恒为 360dp，横屏逻辑高度恒为 360dp；窗口越宽字号整体越大，而不是把 APP 变成更宽的平板布局。③ 密度范围放宽为 96–1000dpi（本机正常窗口约 103–540dpi），不再用原来的 160 / 420dpi 上下限截断，避免宽窗口逻辑宽度重新超过 360dp。④ 默认窗口 552×1226 现在约为 360×800dp 手机屏；本机 601×1226 窗口为 360×734dp / 267dpi。⑤ 车机实测（T70Pro，1400×2240 / 280dpi）：滴滴车主“生活”修复前 597×1226 / 237dpi 右侧约 92px 白边，第四张卡片、“领福利”和第五列图标被裁切；修复后 597×1226 / 265dpi、601×1226 / 267dpi 与 781×1226 / 347dpi 下四张卡片、领福利、五列图标全部完整，字号随窗口加宽放大；哔哩哔哩默认窗口 552×1226 / 245dpi 两列视频流与底部导航完整。⑥ 说明：窗口 resize 后个别 H5 页面需要几秒重新排版，属于目标 APP 自身的刷新延迟，不是画面裁切。
>
> **v2.43 变更记录**：修复三指滑动引导“手指动画在动、窗口列表不动”和“真实三指滑动后提示仍不消失”两个问题。① 实测车机横屏（2240×1400，窗口 552px 宽）下 4 个窗口只被裁掉 8px，`maxScrollOffset` 仅 22px，低于演示原有的 32dp 最小距离，导致 `playThreeFingerSwipeDemo()` 只移动手指图标；现在演示把“真实可滚动距离”写入 `scrollOffset`，剩余距离用临时视觉位移 `demoOffset`（布局时从窗口 left 中扣除）补齐到 48–140dp，因此无论窗口板是否已到边界，窗口列表都会跟着手指动画一起滑动，演示结束后两者一起复位。② 引导判定新增最小隐藏宽度 `GUIDE_MIN_HIDDEN_DP=12`：窗口只被裁掉几像素（等同完整显示）时不再弹出无意义的提示和演示。③ 三指“生效”判定从“scrollOffset 变化超过 10dp”改为“手指实际横向拖动超过 10dp”，避免新增窗口只剩一条边、可滚动距离不足 10dp 时提示永远不消失。④ 新增 `WindowBoardView.onScrollRoomChanged`：窗口关闭 / 数量变化后窗口板已无滚动空间时，`WindowUiManager` 自动淡出提示（不写入 `three_finger_scroll_guide_done`，之后新增窗口仍可再次引导）；进入窗口全屏时同样收起提示。⑤ 关闭窗口、进入全屏、配置重建时取消演示并复位 `demoOffset`，避免残留位移。已在 T70Pro 车机上用 5 窗口验证演示 `realScroll=245`、窗口跟随移动，并用注入的三指手势验证提示隐藏与 `three_finger_scroll_guide_done=true`。
>
> **v2.42 变更记录**：语音助手快捷设置弹窗 / 设置页的语音助手分组调整。① 总开关文案由“语音唤醒”改为“开启语音助手”，副标题改为“支持‘小伴小伴’语音唤醒；快速响应你的语音快捷指令（比如打开微信）；亦可通过大模型为你快速解答；”，总开关关闭提示同步改为“请先打开‘开启语音助手’开关”。② 设置项顺序调整为：开启语音助手 → 离线语音包下载 → 唤醒灵敏度 → 唤醒词；离线语音包仍保留状态、下载 / 更新按钮与进度条，唤醒词说明与引擎说明随唤醒词移动到末尾。③ 离线语音包标题由“离线语音包”改为“离线语音包下载”。仅调整共用布局 `settings_section_voice_assistant.xml` 与文案，设置页和桌面快捷设置弹窗同时生效，不改业务逻辑。
>
> **v2.41 变更记录**：离线语音包外置下载，APK 由 211.9MB 降到 **97.1MB**。① 从 `sherpa/src/main/assets` 删除 `tts-zh`（142.3MB）：模型、vocoder、lexicon、tokens、espeak-ng-data 与规则 FST 打成 `tts-zh-16k-2026.11.27.zip`（123.2MB）外置；`tts-package/` 提供 zip、`manifest.json`（version / fileName / sizeBytes / sha256 / minAppVersionCode）与阿里云 OSS 上传说明。② 新增 `voice/tts/TtsPackageRepository`：拉清单（5 分钟缓存）、断点续传（Range 206 + `.part` 复用）、SHA-256 校验、zip 解压（防 zip-slip）、原子切换 `filesDir/tts-zh/<version>`、校验通过前保留旧版本、清理旧版本与中间文件；`TtsPackageDownloadService` 前台服务 + 进度 / 取消通知。③ `SherpaOfflineTts` 改为从应用私有目录加载（`OfflineTts(config)` → `newFromFile`，不再读 assets、不再复制 espeak 数据），语音包变更时释放旧引擎并按新目录重建。④ `VoiceAssistantTts` 只在语音包已安装且系统 TTS 不可用时预热内置模型，未安装直接 `spoken=false`；`VoiceAssistantService` 新增 `ACTION_TTS_CHANGED` 只重建 TTS、不重启唤醒，删除语音包后立即释放模型内存。⑤ 引导优化：语音助手快捷设置新增“离线语音包”状态 / 下载 / 更新 / 删除 / 进度条；首次开启语音助手、服务内播报失败（24 小时冷却）都会弹“下载语音包（约 123MB，建议 Wi-Fi）”引导；移动网络二次确认，空间不足 / 断网 / App 版本过低 / 取消 / 失败分别提示；通知栏显示进度并可取消。⑥ 构建配置新增 `TTS_PACKAGE_BASE_URL`（默认 `https://www.imycar.cn/profile/tts`，可用 `local.properties` 的 `tts.packageBaseUrl` 覆盖；OSS 目录需匿名可读并支持 Range）；版本号 105 / 1.0.5。⑦ 车机实测（T70Pro，debug 97.1MB）：本地 HTTP 下载 123MB → SHA 校验 → 解压 → 安装约 5.7 秒（不含公网带宽），预置 50MB `.part` 后重启命中 206 并续传成功；首段音频 173ms、`spoken=true`；未下载时回答只显示文字并弹出下载引导；删除后模型目录清空、内存释放。⑧ debug 包新增 `DEBUG_TTS_PACKAGE`（从本地 zip 安装）与 `DEBUG_TTS_PACKAGE_DOWNLOAD`（直接启动下载服务）两个广播，便于无 OSS 联调。⑨ 许可：模型来源不变（ModelScope `dengcunqin/matcha_tts_zh_en_20251010`，未标注许可证，商用前确认）。
>
> **v2.40 变更记录**：修复内置离线 TTS“带方言口音（听感类似川普）”的问题。根因是 Piper 华言模型的训练集本身带口音，且 espeak 中文 G2P 对多音字 / 儿化处理较弱，调 `noiseScale` / `lengthScale` 无法修正。改用 sherpa-onnx **Matcha-TTS 中英女声 16kHz**（`matcha-icefall-zh-en`，ModelScope `dengcunqin/matcha_tts_zh_en_20251010`，3 步 ODE + `vocos-16khz-univ` 声码器）：① 标准普通话女声，吐字清晰；lexicon 覆盖中文与常用英文词，未登录英文词由 espeak-ng 前端兜底，支持“Taylor Swift 的 Love Story”这类中英混读；② `SherpaOfflineTts` 由 `OfflineTtsVitsModelConfig` 改为 `OfflineTtsMatchaModelConfig`（`acousticModel` / `vocoder` / `lexicon` / `tokens` / `dataDir`），规则 FST 改为 `phone-zh.fst` / `date-zh.fst` / `number-zh.fst`，`copyEspeakData()` 保留；③ assets 换成 `model-steps-3.onnx`（72MB fp32）、`vocos-16khz-univ.onnx`（51MB fp32）、`lexicon.txt`（1.3MB）、`tokens.txt`、`espeak-ng-data`（18MB），删除华言模型与旧 tokens/fst；声学模型与声码器都**不做 int8 量化**——实测动态量化后与 fp32 的频谱相关度仅 0.89（声学模型），声码器 int8 波形相关度 0.16、SNR -2dB，为保证口齿清晰保留 fp32；④ 车机实测（T70Pro，debug 包）：sherpa-onnx 1.12.39 加载模型约 5.5 秒（进程内只加载一次），模型加载后首段音频 **约 0.18–0.36 秒**（11 字），14 句 / 20.7 秒长文本 20.3 秒写完、`spoken=true`，无断流；⑤ 资源与体积：`assets/tts-zh` 约 143MB，debug APK 115MB → **222MB**，进程 PSS 约 223MB（原生堆约 172MB）；⑥ **许可提示**：模型作者为 ModelScope `dengcunqin`，仓库未明确标注许可证，商用前需确认；若后续必须压缩体积 / 内存，可评估 int8 声学模型（35.6MB）并重新做音质验收。
>
> **v2.39 变更记录**：新闻 / 热点 / 热搜统一改由大模型联网搜索回答。① `RealtimeIntent` 中新闻类意图（新闻 / 热点 / 热搜 / 头条 / 大事 / 发生了什么 / 最新消息 / 时事 / 资讯 / 新鲜事 / 今天发生 / 最近发生）现在直接置 `webSearch=true`；新闻与天气同时出现时允许两者都触发，保证回答完整。② 移除 `RealtimeInfoService` 的百度热搜专用链路及 `RealtimeInfoProperties.News` 配置：服务端只保留时间 / 城市 / 天气注入，新闻不再注入热搜标题，统一由 Qwen / 混元内置联网（或 `mode=server` 的 Tavily / SearXNG）返回。③ `application.yml` 删除 `cardesk.realtime.news.*`，新闻相关预算控制统一沿用 `cardesk.web-search.*`：强时效意图才触发、最近 4 条历史、160 输出 token、每用户 30 次 / 全服务 2000 次、`turbo / lite`。④ 更新测试：`RealtimeIntentTest` 断言新闻触发搜索；`RealtimeInfoServiceTest` 改为验证新闻不再注入热搜上下文；README / agent.md 同步删除百度热搜说明。
>
> **v2.38 变更记录**：语音 AI 联网改为模型厂商内置联网为主。① `cardesk.web-search.mode` 默认 `model`：Qwen 发 `enable_search=true` + `search_options.forced_search=true` + `search_strategy=turbo` + `enable_source=false` + `enable_citation=false` + `include_tool_usage=true`；混元发 `web_search_options.enable=true` + `search_source=lite`。`server` 模式保留 Tavily / SearXNG 摘要注入，`auto` 在模型不支持时回退，`off` 关闭。② 模型注册表新增 `search-style`（qwen / hunyuan / none）、`search-strategy`（默认 turbo）、`search-source`（默认 lite），`hy3` / `hy4` / `qwen37flash` 已在 `application.yml` 配好。③ token 控制：联网轮次只带最近 4 条历史消息，`max_tokens` 压到 160，系统提示要求 1~2 句、不超过 80 字，温度上限 0.4，回答长度 110 字；搜索问题仍只在强时效意图触发，笑话、闲聊、天气、热搜、时间日期不触发。④ 模型内置联网与 server 模式共用每用户 30 次 / 全服务 2000 次每日上限；HTTP 400/403/404 等搜索配置错误时自动降级为普通回答，不打断语音。⑤ 记录 `模型联网搜索` 日志（searchCount / resultCount）与 `AI token 用量`（prompt / completion / total / cached），便于核对是否真正触发搜索及成本。⑥ 新增 / 更新 `AiTalkServiceRealtimeTest`（Qwen turbo、混元 lite、server 模式）、`WebSearchServiceTest` 与 README 配置说明。
>
> **v2.37 变更记录**：语音 AI 低成本联网搜索。① 新增 `WebSearchService` / `WebSearchProperties`：只在识别到“最新 / 实时 / 价格 / 汇率 / 金价 / 股价 / 比分 / 赛程 / 政策 / 具体人物是谁 / 查一下”等强时效意图时调用 Tavily 或自建 SearXNG；普通闲聊、笑话、天气、热搜、时间日期不触发，避免无意义消耗。② 严格限制搜索结果：最多 3 条、每条摘要 300 字、合计 900 字（约 600~800 token），不抓网页正文；`https://api.tavily.com/search` 只用 `search_depth=basic`、`include_answer=false`、`include_raw_content=false`、`include_images=false`。③ 同一 query 缓存 10 分钟；每用户每天最多 30 次、全服务每天最多 2000 次真实搜索（`ConcurrentHashMap` 单机计数，多实例按实例独立）；未配置 Tavily Key / SearXNG 地址时自动跳过，不影响普通对话。④ `RealtimeIntent` 新增 `webSearch` 意图；新闻类问题若问具体事实（价格 / 比分 / 是谁等）改走通用搜索，否则继续用百度实时热搜，避免两套上下文重复注入。⑤ `AiTalkService` 合并实时信息与联网上下文，联网回答温度上限 0.4、回答长度放宽到 110 字；每次模型调用记录 `promptTokens / completionTokens / totalTokens / cachedTokens`，联网轮次记录 `webSearch / webContextChars` 便于核对预算。⑥ 新增 `cardesk.web-search.*` 配置与 `WebSearchServiceTest`、意图与主链路测试；README 补充 Tavily / SearXNG 配置和 token 预算建议。
>
> **v2.36 变更记录**：语音 AI 实时信息与趣味内容防重复。① 服务端新增 `RealtimeInfoService` / `RealtimeInfoProperties`：每次对话注入服务端生成的日期、星期、时间与当前城市；识别到天气意图时按客户端上报的坐标（无坐标时按城市反查）调用 Open-Meteo，返回当前温度 / 体感 / 天气 / 湿度 / 风速与今日高低温 / 降雨概率，按坐标缓存 10 分钟；识别到新闻 / 热点意图时拉取百度实时热搜，缓存 5 分钟；第三方失败只提示“暂时不可用”，不编造数据。② `AiTalkParam` 新增 `city` / `latitude` / `longitude`，App `AiTalkRepository` 在有定位坐标时上报坐标（城市显示为“当前位置”），没有坐标时上报上次解析城市；`AiTalkRequest` 同步扩展。③ 新增 `RealtimeIntent` 识别天气、新闻与趣味类型（笑话 / 脑筋急转弯 / 故事 / 夸奖），“再来一个 / 换一个 / 还有吗”沿用上一轮趣味类型。④ 新增 `AiReplyVarietyService`：趣味内容使用更高采样温度与放宽的长度上限，提示词加入随机创意方向（风格 + 场景）和最近回答黑名单；回答与最近内容相似时自动重讲一次，仍重复则使用本地精选笑话 / 脑筋急转弯兜底，保证每次不同；最近 10 条趣味回答按会话保存 7 天。⑤ 新增 `cardesk.realtime.*` 与 `AI_MAX_FUN_REPLY_CHARS` / `AI_FUN_TEMPERATURE` / `AI_RECENT_REPLIES` / `AI_CREATIVE_RETRIES` 配置；新增服务端单元测试覆盖意图识别、实时上下文注入与缓存、去重重讲及兜底。
>
> **v2.35 变更记录**：语音助手设置精简。① 去掉“唤醒应答”设置项，唤醒后固定播放应答音频“我在”再开始识别；删除 `voiceAssistantTtsReply` 偏好与 `settings_voice_assistant_tts*` 文案，`VoiceAssistantService.triggerWake()` 不再判断开关。② 去掉“声纹唤醒 / 录入声纹”设置项及相关逻辑：删除 `VoiceprintRecorder`、`SpeakerVerifier`、3D-Speaker 声纹模型资源与 `sherpa` 混淆保留规则；移除 `SherpaKwsEngine` 的 `verifySpeaker` 参数、唤醒音频环形缓冲及声纹校验分支（含已注释代码）；删除 `voiceAssistantVoiceprintEnabled` 偏好与全部 `settings_voice_assistant_voiceprint*` 文案。③ 语音助手设置页与桌面快捷设置弹窗现在只保留总开关、唤醒词、唤醒灵敏度及使用说明；声纹模型删除后 APK 约减少 27MB。

>
> **v2.34 变更记录**：① 修复“试试三指左右滑动可移动窗口位置”提示出现时手指动画不显示的问题。`WindowBoardView.playThreeFingerSwipeDemo()` 不再因窗口板当前没有可滚动空间而直接返回；没有滚动空间时仍播放手指图标移动动画，只移动图标、不移动窗口内容。演示图标绘制层级提升到窗口之上（`bringToFront` + 16dp elevation），避免被窗口内容遮挡。② 语音尾号输入增加数字键盘坐标缓存：`OrderWindowState` 新增 `numericKeypadCache` 与 `numericKeypadFront`，整页 OCR 成功识别数字键盘后缓存全部按键坐标和“前两位 / 后两位”方向；下次 OCR 未识别到提示页或数字键盘、甚至 OCR 返回空结果时，直接使用缓存坐标按同一方向点击输入。窗口尺寸变化时清空缓存，避免沿用旧分辨率坐标。③ 数字键盘改为按固定顺序反推完整坐标：1~9 从上到下、从左到右排列，0 位于最后一行中间；OCR 只识别到部分数字时，根据数字顺序与已识别按键估算列间距、行间距和网格原点，补齐 0~9 全部十个按键坐标，不再要求一次识别满 10 个数字。
>
> **v2.33 变更记录**：接单助手改为由语音助手说出的四位数字触发手机尾号输入，并保留上车欢迎语。① 删除 `OrderVoiceInputManager` 以及旧自动 / 手动尾号语音输入链路：不再在识别到尾号页面时自动启动录音，也不再通过媒体键「上一曲 / 播放 / 暂停」触发录音；「下一曲双击确认订单」保持不变，未被接单助手消费的媒体键恢复给系统音乐应用。② 新增 `OrderVoiceDigits`：语音助手识别结果统一转换阿拉伯 / 中文数字，只有整句数字总数为 4 且形成连续四位时才进入尾号流程；`VoiceQuickCommandManager` 在快捷指令 / AI 之前调用 `OrderAssistantEngine.handleVoicePhoneDigits()`，仅当存在正在行程中的窗口时生效，否则继续按原逻辑处理。③ 新增 `OrderTypes.FROM_VOICE_PHONE_TAIL` 与 `OcrEventEntry.phoneDigits`：对行程窗口做整页 OCR（跳过 ROI hash 缓存与无障碍快捷路径），`OrderTextRules.classifyPhoneTailPrompt()` 查找“手机 / 尾号 / 电话”关键字并判断“前 X 位 / 后 X 位”，找不到明确方向时按“后两位”处理。④ `OrderTextRules.locateNumericKeypad()` 从整页 OCR 的单数字按键文本中识别数字键盘坐标，兼容“1 ABC”按键与随机数字键盘；`OrderResultManager.dealWithVoicePhoneTailOcr()` 按坐标依次触控点击需要输入的两位数字，间隔 350ms，并在窗口顶部提示识别 / 输入结果。⑤ 上车欢迎语继续保留：恢复设置弹窗的展示与编辑入口、`orderAssistantWelcomeText` 偏好、`TYPE_ARRIVE_START_POS` 音频与 `robot_order_tts_welcome.mp3`；语音尾号页识别成功后置 `welcomePending`，行程开始时仍按原逻辑延迟播报欢迎语。⑥ 清理 `orderAssistantVoiceInput`、旧尾号识别常量、尾号固定音频 `robot_order_tts_phone_num.mp3`、无障碍 `setTextForPackage` / 按键注入与相关字符串；`PermissionGuideController` 仅在开启语音助手时申请麦克风。
>
> **v2.32 变更记录**：优化 Bugly 崩溃上报链路。① 新增 `core/log/BuglyCrashReporter` 统一初始化：隐私协议同意后，`MyApplication.onCreate` 在进程启动时即注册崩溃处理器，避免只在 `StartActivity` 之后初始化而漏掉启动阶段 / 二次启动进程的崩溃；`AppInitializer` 中把崩溃上报提前到其他 SDK 之前。② debug 包不再跳过 Bugly，`isDebug = BuildConfig.DEBUG`，测试包崩溃会立即上报并输出 Bugly 日志；debug 渠道名加 `_debug` 后缀，便于在控制台过滤。③ 显式配置 `UserStrategy`：Java / Native / ANR 监控全部开启，记录 ANR 主线程堆栈，上传所有进程崩溃，并开启 `uploadSpotCrash` 在崩溃发生后立即尝试上传，减少车机进程被回收后长时间不再打开 APP 导致报告滞留。④ 设置稳定设备 ID（`DeviceIdUtil`）与版本 / 渠道信息，便于按设备排查；删除旧 `AppInitializer.initBugly`，避免重复初始化。⑤ 新增 debug-only `CrashDebugReceiver`，可通过 `adb shell am broadcast -a com.sven.cardesk.DEBUG_CRASH_JAVA|NATIVE|ANR -p com.sven.cardesk` 快速验证 Java / Native / ANR 上报是否生效。⑥ 已在 Android 16 设备上用 debug 包验证：`DEBUG_CRASH_JAVA` 与 `DEBUG_CRASH_NATIVE` 触发的崩溃均被 Bugly 捕获，本地 `t_cr` 记录 `_up=1`（上传成功），Bugly 控制台可在 `CarDesk_debug` 渠道查看 “This Crash create for Test!” 测试崩溃及 Native 测试崩溃。
>
> **v2.31 变更记录**：语音助手快捷设置弹窗增加总开关联动，交互与接单助手保持一致。① `settings_section_voice_assistant.xml` 将“语音唤醒”总开关以下的唤醒词、唤醒灵敏度、唤醒应答、声纹唤醒等设置包进 `voiceAssistantOptions` 容器，并在总开关下方新增 `voiceAssistantMasterHint` 提示；语音快捷指令说明保留在置灰容器之外，关闭总开关时仍可阅读。② 总开关关闭时，`VoiceAssistantSettingsHelper.updateOptionsEnabled()` 把设置区 alpha 降为 0.4，唤醒词修改、灵敏度滑杆、唤醒应答开关、声纹录入 / 声纹开关全部 `isEnabled=false` 且 `isClickable=false`，不能修改；同时显示红色提示“语音助手总开关未打开，其他设置暂不可用；请先开启‘语音唤醒’”。③ 点击任意置灰设置会冒泡到 `voiceAssistantOptions` 容器并弹出 Toast“请先打开语音助手总开关”；总开关保持可点击，打开后所有设置立即恢复。④ 麦克风权限被拒绝导致总开关自动关闭时，也会同步刷新置灰状态。
>
> **v2.30 变更记录**：接单助手快捷设置弹窗增加总开关联动。① `settings_section_order_assistant.xml` 将总开关以下的所有设置包进 `orderAssistantOptions` 容器，并在总开关下方新增 `orderAssistantMasterHint` 提示。② 总开关关闭时，`OrderAssistantSettingsHelper.updateUi()` 把整块设置区 alpha 降为 0.4，自动收车 / 出车、语音识别自动输入、语音识别后自动确认、来单语音警示、顶部指示条样式、上车欢迎语、禁用应用等控件全部 `isEnabled=false` 且 `isClickable=false`，不能修改；同时显示红色提示“接单助手总开关未打开，其他设置暂不可用；请先开启‘开启接单助手’”。③ `isClickable=false` 让点击事件冒泡到 `orderAssistantOptions`，点击任意置灰设置都会弹出 Toast“请先打开接单助手总开关”；总开关保持可点击，打开后所有设置立即恢复。④ 使用教程位于置灰容器之外，关闭总开关时仍可阅读。
>
> **v2.29 变更记录**：① 主题固定为深色模式：移除设置页“外观”中的深色模式开关与 `DarkTheme` 偏好，`ThemeController` 固定调用 `AppCompatDelegate.MODE_NIGHT_YES`，全应用始终使用 `values-night` 资源；语音快捷指令中的“白天模式 / 夜晚模式”同步替换为“打开护眼模式 / 关闭护眼模式”。② 新增护眼模式（参考 CarPhoneExtention）：`core/eyecare/EyeCareController` 负责偏好读取、日出 / 日落时段判断与状态通知；`DesktopPreferences` 新增 `eyeCareEnabled`、`eyeCareIntensity`（0–100，默认 40）、`eyeCareAutoTimeEnabled`、`eyeCareSunriseTime`（默认 07:00）、`eyeCareSunsetTime`（默认 18:00）。③ 主页面 `activity_main.xml` 最上层新增不拦截触摸的 `eyeCareOverlay` 黑色遮罩，`MainActivity` 按当前设置设置 `alpha`；开启后整个桌面（含窗口与抽屉）亮度降低。④ 外观设置新增护眼模式区：总开关、护眼强度滑杆、定时自动切换开关、日出 / 日落时间选择；关闭护眼时强度与定时置灰，定时关闭时时间区置灰；时间通过 `EyeCareTimePickerDialog` 的时 / 分滚轮设置，日出限制 04:00–12:00、日落限制 16:00–23:59，越界保持弹窗并提示。⑤ 定时规则与 CarPhoneExtention 一致：日出至日落期间自动关闭，其余时间自动开启；`DesktopMonitorManager` 每 30 秒检查一次边界，跨过日出 / 日落时主页面遮罩自动刷新。
>
> **v2.28 变更记录**：用户主动退出 APP 改为彻底退出。新增 `core/system/AppExit` 统一退出入口：① 退出前抑制并隐藏桌面悬浮球，停止接单助手（OCR / TTS / 语音输入）与语音助手前台服务；② 通过 `LifecycleUtils.finishAll()` 结束所有仍存活的 Activity（主桌面、设置、登录、副屏宿主等）；③ 等待页面销毁后优先调用 `ActivityManager.forceStopPackage()` 强制停止自身进程（system / priv-app 构建具备 `FORCE_STOP_PACKAGES`，会同时移除前台通知、断开系统绑定服务并阻止组件被重新拉起）；④ dev 包没有该权限时降级为 `OrderAccessibilityHelper.disableSelf()` + `MediaNotificationAccess.unbindSelf()` + `Process.killProcess()`，避免无障碍 / 通知监听服务把进程重新拉起。设置页“退出车小伴”、语音“退出 APP / 退出应用”与隐私协议拒绝统一走该入口，`CommonUtils.exitApp()` 保留并委托给 `AppExit`，不再出现“页面关闭但 Service / 进程仍在后台”的情况。
>
> **v2.27 变更记录**：v2.26 的静态门控只处理“绝对安静”，车内持续的发动机 / 路噪会让每块音频都高于固定门限，模型仍会持续解码。现在改为噪声基线学习 + 能量比门控：① `SherpaKwsEngine` 每 200ms 计算音频块能量，门控使用约 200Hz 一阶高通后的能量（`GATE_HIGHPASS_ALPHA = 0.08`），压低低频轰鸣，避免低噪声占满 RMS、淹没 300~3400Hz 的人声增量；② 基线下降快（约 1s 跟随停车 / 关窗）、上升慢（约 30s 学习持续噪音），稳定路噪 / 发动机噪音收敛到基线后不再送入 ONNX 模型；基线跨 KWS 会话保留，唤醒交互后无需重新学习；③ 当前块能量高于基线约 3dB（`SPEECH_RMS_RATIO = 1.4`）才判定为人声，约 0dB 信噪比的人声即可触发（能量按功率叠加），同时保留最近 1s 前导音频（`MAX_PREROLL_CHUNKS = 5`），检测到人声时补喂，保证唤醒词起音不被吞掉；④ 人声后保持 2.5s 全量解码（`SPEECH_HOLD_MS`），覆盖唤醒词尾音、说话换气停顿与 KWS 判定所需的尾随静音，避免中途断流影响唤醒；⑤ 媒体播放时继续门控（AEC 已消掉外放回声，音乐动态会自然打开门控）；只有 TTS 播报中的打断唤醒（`forceAec`，短会话）保持全量解码，优先保证复杂声场下的唤醒率；⑥ 门控日志增加噪声基线 `floor=`，便于现场确认车内噪音是否已被学习并跳过。唤醒词、灵敏度、KWS 阈值与关键词加权保持不变。
>
> **v2.26 变更记录**：降低语音助手开启后的常驻 CPU 占用与功耗。① 唤醒：`SherpaKwsEngine` 新增静音门控 —— 按 200ms 音频块的 RMS 跟踪自适应本底噪声，低于门限（约 -60 ~ -48 dBFS）的音频块不再送入 ONNX 模型，同时保留最近 600ms 前导音频，检测到人声时补喂，避免吞掉唤醒词起音；安静 / 停车场景可跳过大部分模型推理。② 唤醒线程降到 `THREAD_PRIORITY_BACKGROUND`，让调度器优先使用小核 / 低频，降低持续功耗与发热。③ 去掉每 200ms 的数组分配：录音缓冲改为复用，声纹滚动缓冲仅在开启声纹唤醒时维护，并使用环形复用；减少常驻监听时的 GC。④ `VoiceMicSession` 只在确实有本机外放（媒体播放 / 打断唤醒）时才挂载 `AcousticEchoCanceler`；普通远场唤醒不再常驻 AEC，减少 DSP / CPU 开销并避免削弱远场人声。⑤ 灵动岛只在声波 / 思考指示器可见时运行动画，结果 / 错误状态立即停止 60fps 动画。⑥ `VoiceAssistantTts` 先初始化系统 TTS，2 秒后仍未就绪（车机没有系统 TTS）才预热内置离线模型，避免有系统 TTS 的设备无谓加载约 20MB 模型、增加开启瞬间的 CPU / 内存。⑦ 唤醒词、灵敏度、KWS 阈值与关键词加权保持不变，不改变原有唤醒率目标。
>
> **v2.25 变更记录**：统一二级页面的返回交互：返回图标与页面标题均可点击返回上一页。会员支付页、登录页的标题补充点击返回事件；扫码登录页新增“扫码登录”标题并支持点击返回，原有返回按钮保留；设置页、反馈页、WebView 页继续由可点击的顶部工具栏统一处理图标与标题返回。主桌面、启动页、副屏启动页不提供返回入口，保持原行为。
>
> **v2.24 变更记录**：会员支付页的“阅读并同意《用户协议》和《购买协议》”改为可点击协议文本：使用独立 `TextView` 承载协议文案，通过 `ClickableSpan` + `LinkMovementMethod` 将“用户协议”“购买协议”渲染为可点击链接，点击后使用内置 `WebViewActivity` 分别打开 `settings_agreement_user_url`（用户协议）与 `settings_agreement_member_url`（购买协议）；点击协议其他文字仍可切换协议勾选状态。新增 `settings_agreement_purchase`（购买协议）文案，协议勾选框保留独立 `MaterialCheckBox`，避免链接点击与勾选状态互相抢占。
>
> **v2.23 变更记录**：会员支付由底部弹窗改为独立页面 `MemberPurchaseActivity`。页面采用左右分层布局：左侧为“会员权益”标题、当前会员状态与权益瀑布流（`StaggeredGridLayoutManager` 两列，权益卡片高度随内容变化），右侧固定卡片内展示套餐价格网格（两列）、支付宝 / 微信支付方式、协议勾选与支付按钮；支付成功后刷新会员信息并返回设置页。新增 `activity_member_purchase.xml`、`item_member_benefit.xml`、`MemberBenefitAdapter`、3 个权益图标与会员状态 chip；`item_member_price.xml` 由固定 104dp 宽度改为网格自适应宽度；删除原 `MemberPurchaseDialog`、`dialog_member_purchase.xml` 及底部面板专用 drawable；`AccountSettingsHelper` 改为启动页面并在返回时强制刷新会员状态。
>
> **v2.22 变更记录**：按钮圆角统一为 12dp。新增 `res/values/dimens.xml` 的 `button_corner_radius`（12dp），`Widget.MyCarDesk.Button` / `Outlined` / `Text` 三种全局按钮样式默认使用该值；设置页 `settings_section_*.xml` 与所有弹窗 `dialog_*.xml` 中的按钮 `app:cornerRadius` 全部改为该资源，账户页原 8dp、会员购买原 16dp、窗口高度弹窗原 18dp 一并统一为 12dp；反馈页、扫码登录页等原先 14dp 的按钮以及窗口内快捷启动按钮同步改为该资源；快捷按钮与设置导航等按钮背景 drawable（`bg_quick_button`、`bg_pay_method`、`bg_settings_nav`、`selector_multi_app_item`）也改用该资源。后续新增按钮统一引用 `@dimen/button_corner_radius`，不再写 14dp。
>
> **v2.21 变更记录**：降低平板边充电边使用时的持续掉电。① 定位：`MySpeedMonitor` 的 GPS 更新间隔由 1s 提高到 3s，车速 / 停车检测仍有足够精度，GPS 芯片唤醒次数降为约 1/3。② 红绿灯：`TrafficLightManager` 轮询由 500ms 提高到 1000ms；新增 `setVehicleMoving()`，停车满 60 秒后暂停轮询并跳过原生位置上报，车辆行驶后立即恢复，红灯短停不会冻结倒计时。③ 桌面定时任务：状态栏采样由 2s 改为 5s（状态栏隐藏时 10s）；歌词任务播放中 250ms、无媒体时降为 1.5s；视频背景磨砂刷新由 1.5s 改为 5s。④ 动态背景：`VideoBackgroundView` / `DesktopBackgroundController` 新增暂停能力，只要任意应用窗口打开，视频 / GIF 背景立即暂停解码与渲染，磨砂底图也不再周期性重建；关闭所有窗口后恢复。⑤ 唤醒：KWS 音频块由 100ms 改为 200ms，减少 AudioRecord / 模型解码循环次数，唤醒延迟最多增加约 100ms。⑥ 接单助手 OCR：最小变更识别间隔 350ms→500ms，ROI 不稳定刷新 1.5s→2.5s，降低持续截帧 / OCR 功耗。⑦ 说明：如果车机充电器功率低于“屏幕 + 视频解码 + 扬声器”的实际功耗，软件优化只能降低掉电速度，无法让电量反向增长；建议使用 5V/3A 或更高功率的车充与合格数据线。
>
> **v2.20 变更记录**：新增声纹唤醒，只有已录入用户的嗓音能唤醒语音助手。① 引入 sherpa-onnx 声纹模型 `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`（3D-Speaker CAM++，约 28MB，Apache-2.0）到 `sherpa/src/main/assets/`，新增 `com.k2fsa.sherpa.speaker.SpeakerVerifier`：加载声纹模型、录入学声纹、提取 embedding 并用余弦相似度校验，默认阈值 0.55，声纹保存到 `filesDir/voiceprint/owner_voiceprint.bin`。② `SherpaKwsEngine` 新增 `verifySpeaker` 参数，内部保留最近 3 秒原始 AEC 音频；唤醒命中后取最近 2 秒提取声纹，与录入声纹不匹配时 `reset` 关键词流并清空缓冲，直接忽略本次唤醒，不启动 ASR。③ 语音助手设置新增“声纹唤醒”开关、状态与“录入/重新录入”按钮：录入前停止语音助手服务释放麦克风，提示用户连续说两次唤醒词，录制约 3 秒（录音期间临时静音媒体/通知/系统音量），成功后自动开启声纹校验并重启服务。④ 未录入声纹、声纹文件损坏或模型加载失败时放行（fail-open），避免把语音助手锁死；`VoiceAssistantService` 在启用声纹时后台预加载模型，减少首次唤醒延迟。⑤ 说明：声纹校验作用于“唤醒词”，通过后才启动 ASR；华为在线 ASR 不提供逐句说话人校验，唤醒后如果其他人紧接着说话仍可能被识别。如需对指令内容也做声纹过滤，需要改用可用声纹分段的本地 ASR 或增加逐句说话人验证。
>
> **v2.19 变更记录**：优化视频 / 音频播放时“小伴小伴”很难唤醒的问题。① 媒体场景阈值不再采用保守值，改为比常规略低以补偿 AEC 对人声的削弱：1～5 档 = 0.28 / 0.20 / 0.14 / 0.09 / 0.05（常规 0.30 / 0.22 / 0.16 / 0.10 / 0.06）；`keywordsScore` 由 2.0 提高到 2.5。② AEC 模式下恢复软件自动增益：目标 RMS 0.07、最大 3 倍（普通环境仍为目标 0.08、最大 4 倍），弥补通话通道回声消除后唤醒词过弱；接近静音不放大。③ `VoiceMicSession.isMediaActive()` 改为只在“媒体确实外放、音量大于 0、且没有走蓝牙 A2DP / 有线耳机”时返回 true；耳机 / 蓝牙播放时不再错误切到 VOICE_COMMUNICATION，保持远场唤醒灵敏度。④ 媒体状态检查间隔由 1.5s 缩短到 0.5s，媒体开始播放时立即切换 AEC；媒体停止后先观察 2s 再恢复普通远场采集，避免视频暂停 / 广告间隙导致 KWS 反复重建。⑤ KWS 麦克风日志增加实际 `aec` / `forceAec` / `localPlayback`，便于确认 AEC 是否真正生效。识别期间静音本机媒体流、通话门控、自回声过滤等 v2.18 行为保留。
>
> **v2.18 变更记录**：语音助手只接受真实环境人声，平板自身播放 / 通话声音不进入 ASR。① 唤醒：`SherpaKwsEngine` 在本机媒体播放时继续使用 `VOICE_COMMUNICATION` + AEC，但媒体场景阈值改为更保守的 0.36 / 0.28 / 0.22 / 0.15 / 0.10（常规仍为 0.30 / 0.22 / 0.16 / 0.10 / 0.06）；AEC 模式下不再做软件自动增益，避免放大残留回声；TTS 打断唤醒仍使用 `preferAec=true` + 常规阈值。② 识别：新增 `VoiceAudioState` 与 `muteLocalAudioForAsr()`，识别期间把 `STREAM_MUSIC` / `STREAM_NOTIFICATION` / `STREAM_SYSTEM` 压到 0，视频 / 音乐继续播放但不发声，识别结束立即恢复原音量；识别期间每 300ms 重新压回静音，防止其它应用调高音量。③ 音频焦点从 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` 改为 `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`，视频 / 音乐只 duck 不暂停；语音助手 TTS 也使用 `MAY_DUCK`，接单助手新订单警示仍使用 `GAIN_TRANSIENT`。④ `triggerWake` 等“我在”音频真正播放结束后再留 150ms 余音才开麦；记录最近 8 秒自身播报文本，ASR 结果与自身播报完全一致时丢弃并恢复监听。⑤ 通话门控：`AudioManager.mode` 为 `MODE_IN_CALL` / `MODE_RINGTONE` / `MODE_IN_COMMUNICATION` 时暂停唤醒与识别，每 2 秒检查，挂断后自动恢复。⑥ 说明：外部手机通过蓝牙 A2DP / 车机扬声器播放时会作为本机音频被静音 / AEC 处理；若外部手机直接用自身扬声器外放，单麦克风无法从声学上区分“真人”与“手机扬声器”，需要后续引入声纹识别。
>
> **v2.17 变更记录**：修复“语音识别结束后立即说小伴小伴，要等五六秒才能再次唤醒”。① 根因一：`showCommandOutcome` 在自然识别结束后无条件调用 `commandEngine.stop()`，`HuaweiAsrEngine` 随即同步执行 `destroy()`；华为 recognizer 销毁可能阻塞数秒，期间主线程与重新唤醒都被卡住。现在自然识别结束（`onResult`）不再销毁 recognizer，保留实例给下一轮复用；只有超时 / 无语音 / 识别错误 / 用户取消 / 服务销毁时才释放。② 根因二：即使华为在自然结束后已停止录音，旧逻辑仍会立即销毁并占用主线程。`HuaweiAsrEngine` 的 `destroy()` 改为后台线程执行，并增加 `releasing` 标志：销毁期间新的 ASR 启动按 100ms 重试；若 recognizer 已自然结束且无错误，`stop()` 直接保留实例，不再销毁。③ 打断唤醒改为识别结束立即启动（0ms），启动失败按 200ms × 次数快速重试（上限 1s），不再只对“麦克风”错误重试；思考 / 播报期间 KWS 使用 `preferAec=true` 走回声消除通道，TTS 播报中也能说“小伴小伴”打断。TTS 播报期间、AI 思考期间、无语音 / 识别错误提示期间都保持监听。④ 回答结束收起灵动岛后直接以 0ms 重启普通远场唤醒；接单助手释放麦克风后的恢复间隔由 800ms 缩短到 300ms；麦克风被短暂占用不再弹出错误提示，只静默快速重试。⑤ `SherpaKwsEngine.start()` 新增 `preferAec` 参数与 `isRunning()`，打断唤醒强制 AEC 时不再因媒体播放状态变化反复重建采集会话。
>
> **v2.16 变更记录**：语音助手唤醒率与播报音量优化。① 唤醒：`SherpaKwsEngine` 的 `keywordsScore` 由 1.0 提高到 2.0，灵敏度阈值整体下调（常规 1～5 档：0.30 / 0.22 / 0.16 / 0.10 / 0.06，媒体播放时：0.25 / 0.18 / 0.12 / 0.08 / 0.05），新增 `WakeLevelNormalizer` 对每个 100ms 音频块做软件自动增益：音量低于目标 RMS 0.08 且高于噪声门限时最多放大 4 倍，接近静音不放大，解决车机远场麦克风小音量唤醒词特征过弱的问题；系统 NS / AGC 仍优先启用。② 播报音量：动态文本（AI 回复、快捷指令回复）不再直接调用系统 `TextToSpeech.speak`，改为与唤醒应答“我在”完全相同的 `MyMediaTTSHelper` 链路（`TYPE_ASSISTANT` → `synthesizeToFile` → `MediaPlayer`），统一临时提升媒体音量到至少 55% 并挂载 +10dB `LoudnessEnhancer`；`MyMediaTTSHelper` 新增 `isTtsReady()` 供语音助手判断。③ 无系统 TTS 时的内置 `SherpaOfflineTts` 同步改为 `USAGE_MEDIA` 播放，临时提升 `STREAM_MUSIC` 到至少 55%，并挂载 +10dB `LoudnessEnhancer`，保证离线播报与“我在”音量一致。v1.96 的“直接 speak 降低首字延迟”方案因音量偏小被本版本替代。
>
> **v2.15 变更记录**：语音识别结果统一繁体转简体并增加快捷指令热词机制。① 新增 `core/text/TraditionalChineseConverter`：从 `assets/chinese/t2s.txt`（OpenCC `TSCharacters.txt`，3221 条逐字映射，按 Unicode 码点处理）加载繁体到简体映射，首次使用时常驻内存；`VoiceAsrRouter` 在 `onPartial` / `onResult` 统一转换，`VoiceAssistantService.showCommandOutcome` 在进入快捷指令 / AI 对话前再次兜底转换，`OrderVoiceInputManager` 的系统语音输入以及 `VoiceQuickCommandManager.normalize` 也先转简体，保证“請打開藍牙”“下一首”等繁体识别结果能命中简体指令与应用名。② 新增 `VoiceCommandHotwords` 快捷指令热词表与 `VoiceCommandHotwordCorrector`：华为在线 ASR 没有自定义热词接口，因此把识别文本和热词都转成不带声调拼音，对同音字（如“打开”->“大凯”、“接单助手”->“接单住手”）做归一化；长词允许 1～2 个近音字，短词只接受同音，长词优先且不重叠替换，避免改坏应用名 / 地点名。③ 本地 sherpa 兜底 ASR 的 `hotwords.txt` 由 15 行扩充到 68 行，加入打开 / 关闭、音乐、音量、主题、开关、接单助手、航班 / 列车等快捷指令词，从声学解码阶段提高命中率；`app` 模块增加 `pinyin4j` 依赖。
>
> **v2.14 变更记录**：修复窗口内滑动“惯性距离很短、抖音评论列表要滑很长距离才生效”。① 根因一：宿主主线程按帧派发触摸，一个 `ACTION_MOVE` 里合并了多条历史采样（`historySize`），`WindowInputHelper` / `ShizukuApiHelper` 只转发最后一个点，目标 App 的速度跟踪轨迹被抽稀，甩动速度明显偏小。现在 `ShizukuApiHelper.injectTouchHistory()` 按原时间顺序补发历史采样（上限 24 条），再注入当前点；同一段 300px / 120ms 滑动在 643×1094 / 222dpi 窗口里的滚动距离从约 240px 提升到约 940px。② 根因二：`buildDisplayEvent()` 虽然算好了 `downTime + offTime`，实际却仍用 `sourceEvent` 的原始时间戳，v2.12 / v2.13 的 offTime 时间轴与小窗口密度速度补偿全部没有生效。现在统一使用计算后的时间戳，并在其上叠加 `sqrt(420 / density)` 的拖动时间压缩，滚动距离再提升到约 1145px，与直接向虚拟屏注入的 1039px 基本一致。③ `buildDisplayEvent()` 统一使用虚拟触屏 deviceId（0）、清除 edgeFlags / flags / buttonState，pointerId 使用连续下标；pointerId、时间轴与历史采样补发共同保证目标 App 的 `VelocityTracker` 拿到完整轨迹。点击 / 长按不受速度补偿影响。已在车机（1400×2240 / 280dpi，窗口 643×1094 / 222dpi）上用 `input` 模拟手指与 `uiautomator` 读取滚动偏移实测验证。
>
> **v2.13 变更记录**：窗口触控时间轴改为完全对齐 `CarPhoneExtention` 的 `CarLinkCastHelper.getTouchData()` + `TouchEventHelper.handleTouch()`。宿主侧 `WindowInputHelper.forwardTouch()` 现在按 `offTime = event.eventTime - event.downTime` 计算本轮手势相对 DOWN 的毫秒偏移并随事件下发；注入侧 `ShizukuApiHelper` 在 DOWN 到达时取 `SystemClock.uptimeMillis()` 作为 `downTime`，MOVE / UP 统一使用 `downTime + offTime`，并保留 `lastInjectedEventTime` 单调保护，pointerId 改为和注入事件数组下标一致。v2.12 的小窗口速度补偿保留，但改为只压缩“拖动起点之后”的 offTime（记录 `dragStartOffset`），点击 / 长按的 offTime 原样透传；注入模式继续使用 ASYNC。
>
> **v2.12 变更记录**：继续修复窗口内滑动“惯性距离短、抖音要滑很长才翻页”，按 `CarPhoneExtention` 的实机经验补齐两处。① 注入模式统一改为 `INJECT_INPUT_EVENT_MODE_ASYNC`：CarPhoneExtention 曾专门提交“去掉 INJECT_MODE_WAIT_FOR_FINISH，会引发 ANR”，同步注入在目标 App 视频解码 / 页面切换时会阻塞注入线程，后续 MOVE 与 UP 排队后一次性涌入，手感发滞；APP 侧已用单线程按顺序提交，ASYNC 不会打乱手势顺序。② 新增小窗口拖动速度补偿：Android 的 `OverScroller / VelocityTracker` 按像素/秒计算，窗口虚拟屏 density 为铺满 360dp 会落在 160~420dpi，density 越低同样的手指速度对应的 px/s 越小，惯性距离按平方变短（窗口越小越明显），而 CarPhoneExtention 因为运行在手机原生分辨率所以接近手机手感。现在 `WindowDisplayController` 按 `sqrt(420 / 虚拟屏density)` 计算 `touchVelocityGain`（上限 2.0），`WindowInputHelper` 把它和 8dp 拖动阈值传给 `ShizukuApiHelper`；`injectTouch` 仅在位移超过拖动阈值后按该系数压缩事件时间增量，点击 / 长按保持原始时间不受影响，并限制注入时间戳最多落后墙钟 2s。事件时间轴仍以 DOWN 注入时刻为锚点，保留宿主真实采样间隔。
>
> **v2.11 变更记录**：修复窗口内触控“甩动距离很短、抖音要滑很长距离才翻页”。根因是 `ShizukuApiHelper.injectTouch()` 把每个 MOVE / UP 的 `eventTime` 都重写成注入时刻，宿主触摸的真实采样间隔被抹平：转发线程稍有排队，整段手势在目标 App 的 `VelocityTracker` 里就被拉长，算出的甩动速度明显偏小。现在 DOWN 仍使用注入时刻（避免华为图库等 App 把陈旧 DOWN 丢掉），同时记录“宿主时间线 → 注入时间线”的固定偏移；后续 MOVE / UP 使用 `宿主 eventTime + 偏移`，完整保留真实采样间隔和手势时长，偏移最多前移 100ms 以防队列积压时时间戳过度超前，并保留 `downTime / lastEventTime` 单调性保护，UP / CANCEL 后清理偏移状态。另外 `UserTouchHelper` 跳过 MOVE 事件的 VirtualDisplay 边界诊断并缓存 `InputEvent.getDisplayId()` 反射方法，`WindowInputHelper` 的注入线程提升到 DISPLAY 优先级，减少高刷滑动时的注入排队。
>
> **v2.10 变更记录**：语音“退出 APP / 退出应用”不再关闭当前窗口应用，改为退出整个车小伴 APP：`VoiceQuickCommandUiBridge.Handler.closeActiveApp()` 替换为 `exitApp()`，`MainActivity` 收到指令后停止接单助手、停止语音助手前台服务、抑制后台悬浮球并调用 `CommonUtils.exitApp()` 结束所有 Activity。删除 v2.09 新增的窗口激活跟踪（`onWindowActivated` / `onUserInteraction` / `lastActiveWindowIndex`）和 `WindowUiManager.closeActiveApp()`，避免保留无效的“当前窗口”状态。
>
> **v2.09 变更记录**：语音快捷指令增强。开关组新增“退出 APP / 退出应用”：`VoiceQuickCommandUiBridge.Handler` 增加 `closeActiveApp()`，`WindowUiManager` 记录最近触摸 / 启动的窗口（`AppWindowHostView` 触摸与窗口手柄点击统一回调 `onWindowActivated`），执行时优先关闭全屏窗口，其次最近交互窗口，最后回退到第一个已打开应用。接单助手组中“确认行程 / 确认订单”改为对订单底部主按钮执行一次点击或滑动（`clickMainButtonForTypes` 复用 `clickPoint`，按钮文案含“滑动”时滑动，否则点击）；“结束行程 / 完成行程 / 结束订单 / 完成订单”复用新方法 `endTripAndResumeListening()`：先点击行程中的底部按钮，再在 1.2s / 2.6s / 4.2s / 6s 检查该窗口是否已回到听单状态，未回到时以新增 `FROM_RESUME_LISTEN` 模式发起整页 OCR，识别“继续接单 / 继续听单 / 继续出车 / 重新接单 / 上线 / 出车”等按钮并点击，使该订单恢复听单。整页恢复识别跳过 ROI hash 缓存，避免行程页缓存导致 OCR 被直接跳过。
>
> **v2.08 变更记录**：接单助手快捷设置弹窗最后一项“使用教程”由按钮改为独立设置项：去掉点击弹出确认框的交互，改为分隔线 + “使用教程”标题 + 详细教程正文（复用 `order_assistant_help_content`）直接在弹窗内展示，用户打开弹窗即可看到完整说明；删除 `orderAssistantHelp` 按钮、`showHelp()` 逻辑及不再使用的 `order_assistant_teach_title` / `order_assistant_teach_message` 字符串。
>
> **v2.07 变更记录**：接单助手快捷设置弹窗移除“兼容车机音乐播放”和“辅助识别服务”两个设置项：媒体键固定由接单助手接管（双击下一曲确认订单、单击上一曲唤醒尾号语音输入），无障碍服务仍由代码在具备 `WRITE_SECURE_SETTINGS` 时自动开启，不再在弹窗中展示状态与跳转入口；删除 `orderAssistantMediaKeyCompat` 偏好及 `handleMediaKeyEvent` 中的兼容判断，相关布局、字符串和无障碍状态展示一并清理。`orderAssistantEnabled` 默认值改为 `true`，新安装及未手动关闭过的设备启动后默认开启接单助手。
>
> **v2.06 变更记录**：设置页移除“语音助手”和“接单助手”两个独立分组及左侧导航项，相关设置仍通过操作栏右侧按钮组的快捷设置弹窗进入；设置页导航调整为账号、外观、状态栏、操作栏、关于。界面文案统一调整：“标题栏”改称“状态栏”，“底部操作栏”改称“操作栏”（含设置页导航、分组标题、权限说明与使用帮助）。
>
> **v2.05 变更记录**：三指滑动引导新增自动演示动画。使用 `ic_three_finger_drag_left` / `ic_three_finger_drag_right` 两个手势图标叠加在 `WindowBoardView` 中央：先展示左滑图标向左移动、窗口内容同步向左滚动，到峰值后切换右滑图标并让窗口向右滚回原位，完整展示左右两个方向的手势与窗口移动效果；提示条右侧新增重播按钮，可随时再次观看。演示期间用户任何触摸都会立即取消演示并恢复原位，不会抢用户手势；演示本身不写入 `three_finger_scroll_guide_done`，只有用户真实三指滑动改变窗口位置后才记录并隐藏引导。打开窗口高度弹窗或窗口配置重建时也会取消演示。

> **v2.04 变更记录**：新增窗口因窗口板宽度不足而只显示一部分（或完全在屏幕外）时，窗口板顶部会显示一条主题色提示“三指左右滑动可移动窗口位置”。`WindowBoardView` 在 `reserveQuickWindowSlot()` / `closeWindow()` 新增末尾空窗口后，在下一次布局完成时检查该窗口是否完整可见；只有窗口宽度不超过可视区域且未完整显示时才回调 `onWindowPartiallyVisible` 展示提示。提示不拦截触摸，用户仍可直接三指滑动。三指手势真正改变 `scrollOffset`（累计超过 10dp）后回调 `onThreeFingerScrollUsed`，把 `three_finger_scroll_guide_done` 持久化为 true 并淡出提示，之后不再重复展示；即使提示尚未出现，先学会三指滑动也会记录。全屏窗口、宽度超过可视区域的窗口不展示该提示。

> **v2.03 变更记录**：底部操作栏右侧按钮组新增“窗口高度”按钮，点击后显示全屏透明弹窗，屏幕左侧出现竖向滑杆，拖动时实时预览所有窗口的高度并保持宽高比不变：`WindowBoardView` 按 `DesktopPreferences.windowHeightRatio`（45%–100%，默认 100%）计算窗口高度，窗口宽度同步乘以同一比例并垂直居中，因此第一屏可以放下更多窗口。弹窗全屏显示并隐藏系统状态栏，顶部主题色提示条内提供“确认 / 取消”按钮：调节期间所有窗口进入 resize deferred 状态，只显示白色背景 + 应用图标，虚拟屏不跟随缩放，避免 APP 循环重启；点击“确认”后才把比例写入 `window_height_ratio` 并恢复 APP 画面，点击“取消”/返回键 / 页面 onPause 恢复打开前的高度。之后所有窗口（包括新打开 / 恢复的窗口）都使用缓存高度；横向窗口仍按“行高² / 竖屏宽度”倒置宽度。分隔条拖动、按 APP 缓存的宽度比例都换算到同一个 ratios 定义域，改变高度后已缓存的宽度比例仍然有效。
>
> **v2.02 变更记录**：修复窗口板滑动时最后一个空窗口“猜你想要”内容缺失。根因是末尾空窗口由 `reserveQuickWindowSlot` / `closeWindow` 在屏幕外新增时，快捷应用列表本身没有变化，`ActionBarUiManager.updateCommonApps()` 不会触发 `onCommonAppsChanged`，新窗口的 `AppWindowHostView` 一直没有收到快捷应用列表。现在 `WindowUiManager.persistState()` 与 `onResume()` 主动把当前快捷应用同步给所有空窗口（不只最后一个），并在 `WindowContentUiHelper` 中用“暂无常用应用”占位兜底；睡眠 / 启动失败 / 非末尾空窗口等状态统一隐藏“猜你想要”容器。Dock 快捷启动在第三方应用不足 5 个时新增系统应用兜底：优先电话、短信、浏览器、图库、系统设置（先按标准 Intent 解析默认应用，再用常见包名兜底），其余系统应用按热度 / 名称补齐。
>
> **v2.01 变更记录**：产品要求 TTS 必须是**女声**。重新评估后：MeloTTS（MIT、44.1kHz 女声）在车机实测首句 **2.0 秒**、17 字总共 **11.3 秒**，Kokoro（Apache‑2.0、24kHz、约 140MB）在树莓派 4 上 RTF≈4.5，均不适合车机实时播报；AISHELL‑3 虽为 Apache‑2.0 但只有 8kHz，音质回退。按产品决定**暂时改用 Piper 华言 `zh_CN-huayan-medium`（女声、22.05kHz）**：使用 sherpa-onnx `tts-models` 的 fp32 权重自行 `quantize_dynamic(QUInt8)` 量化为 **18.7MB int8**；华言是 **espeak 音素**模型（`phoneme_type=espeak`、`has_espeak=1`），不需要 lexicon，但必须携带 `espeak-ng-data`（18MB）。Android 上 espeak 只接受真实文件路径，`SherpaOfflineTts` 新增 `copyEspeakData()`：首次加载时把 `assets/tts-zh/espeak-ng-data` 递归复制到 `filesDir/tts-zh/espeak-ng-data`（以 `phontab` 为就绪标记），再把绝对路径传给 `OfflineTtsVitsModelConfig.dataDir`。数字/日期/电话归一化复用原 `phone.fst`、`date.fst`、`number.fst`。车机实测：22.05kHz、首段音频 **约 0.29 秒**、含数字日期文本正常、`spoken=true`。**许可风险**：华言数据集原始仓库 `PlayVoice/HuaYan_TTS` 已删除，Piper MODEL_CARD 标注 **License: Unknown**，当前是产品明确接受的临时方案；长期需购买授权（如 BZNSYP/DataBaker）或基于 AISHELL‑3 自训 22kHz 女声。音频资源合计约 36MB，debug APK 约 145MB。
>
> **v2.00 变更记录**：v1.99 的 Piper 小雅（`zh_CN-xiao_ya-medium`）数据集 BZNSYP 仅限非商业，替换为**可商用的 Piper 超文 `zh_CN-chaowen-medium`**：数据集为 [OHF-Voice/voice-datasets](https://github.com/OHF-Voice/voice-datasets)（**CC0**），底模为英语 hifi_tts_92（Cori Samuel，Hi‑Fi TTS），Piper 于 **2026‑11‑09 重新训练**该音色（旧版是“从 Xiao Ya 微调”，属非商业衍生，不可用）。注意：sherpa-onnx 官方 `tts-models` 里 2026‑04‑27 打包的 chaowen tarball 是**旧版（Xiao Ya 衍生）**，不能直接用；本次从 HuggingFace `rhasspy/piper-voices` 当前版本下载 fp32 权重（63MB），按 sherpa 脚本同款方式 `onnxruntime.quantization.quantize_dynamic(weight_type=QUInt8)` 量化为 **18.7MB int8**，并写入元数据（`model_type=vits`、`comment=piper`、`language=Chinese`、`voice=zh`、`has_espeak=0`、`has_g2pw=1`、`n_speakers=1`、`sample_rate=22050`）；`tokens.txt` 由新版 `phoneme_id_map` 重新生成，`lexicon.txt` 与三份 FST 与旧包一致。`SherpaOfflineTts.MODEL_FILE` 改为 `zh_CN-chaowen-medium.onnx`，逐句合成/流式播放逻辑不变。车机实测：22.05kHz、首段音频 **约 0.29 秒**、整段播放 `spoken=true`。音色基频约 157Hz（偏低，偏男声）；若产品需要女声，可改用 Kokoro（Apache‑2.0、24kHz、约 140MB，体积与耗时明显更大）。
>
> **v1.99 变更记录**：车机实测 Qwen3-TTS-Flash 从唤醒到开口需 5–6 秒（网络 + 下载 WAV + MediaPlayer 缓冲），体验不可接受，撤销 Qwen 兜底，恢复 App 内置 sherpa-onnx 离线 TTS。中文模型由 8kHz 的 `vits-icefall-zh-aishell3` 换为 **Piper `zh_CN-xiao_ya-medium`（小雅，22.05kHz、单女声、int8 约 18MB，无需额外 vocoder）**，音色更自然；模型与 lexicon/tokens/phone/date/number FST 放在 `sherpa/src/main/assets/tts-zh`，`SherpaOfflineTts` 仍直接写 `AudioTrack` 播放（22.05kHz/16bit/mono），并按中文标点逐句合成、边合成边播放：实测“你好，我是小伴…”首段 **约 0.29 秒**开口，35 字长句首段约 1.0 秒，整段合成速度约为实时的 2.4 倍，模型加载后无网络依赖。**原生库升级**：原 `libsherpa-onnx-jni.so`（1.10.x + ONNX Runtime 1.17.1）加载 Piper int8 模型时在 `ConvInteger`/`Conv` 节点报 `Invalid input shape: {0}` 并 SIGABRT，故整体升级到 **sherpa-onnx v1.12.39 + ONNX Runtime 1.24.3**：替换 `sherpa/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libsherpa-onnx-jni.so` 与 `libonnxruntime.so`，`sherpa/libs/sherpa-onnx-classes.jar` 换成 v1.12.39 AAR 的完整 classes.jar（含 TTS API），删除手写的 `com.k2fsa.sherpa.onnx.Tts.kt`（避免与新 jar 重复类）；KWS 仍用同一份 jar/so，实测唤醒模型加载与录音正常。`SherpaOfflineTts` 启动时打印 `sherpa-onnx version/git` 便于排查。App 端删除 `core/tts/TtsApi.kt`、`TtsRepository.kt` 与 Qwen 播放逻辑，`VoiceAssistantTts` 恢复“系统 TTS 优先，未就绪/启动超时/播报失败回退 `SherpaOfflineTts`”；`TtsDebugReceiver` 改回验证离线 TTS。服务端 `QwenTtsService` / `POST /cardesk/car/getTts` 保留但 App 不再调用（可作为后续可选兜底，调用才计费）。**许可提示**：小雅模型数据集 BZNSYP 仅限非商业用途，商用需向 DataBaker 购买授权；若不能接受，可退回 aishell3 或改用已授权模型。debug APK 约 157MB（含两套 ABI 原生库）。
>
> **v1.98 变更记录**：移除 sherpa-onnx 离线 TTS，改为“本地 TTS 不可用时调用 Qwen3-TTS-Flash”。服务端新增 `QwenTtsService` 与 `POST /cardesk/car/getTts`：调用千问 3-TTS-Flash（`model=qwen3-tts-flash`，默认音色 `Cherry`，`language_type=Chinese`），返回 `audio.url`（24 小时有效的 WAV）与 `characters`；Key 优先用 `CARDESK_QWEN_TTS_KEY`，为空时复用 `cardesk.ai.models` 中 `qwen37flash` 的 `QWEN_API_KEY`；按“文本+音色+语言+模型”的 SHA-256 做 Redis 缓存（默认 3600 秒），相同回复不重复计费。价格 0.8 元/万字符，汉字按 2 字符计；官方北京地域 1 万字符/90 天免费额度。App 端 `VoiceAssistantTts` 在系统 TTS 未就绪、启动超时或播报出错时调用 `/car/getTts`，用 MediaPlayer 播放返回的 WAV URL（`usesCleartextTraffic=true` 已允许 HTTP）；`TtsRepository`/`TtsApi` 只传文本，Qwen Key 不下发车机。删除 `sherpa/src/main/assets/tts-zh`（31MB 模型）、`sherpa/src/main/java/com/k2fsa/sherpa/onnx/Tts.kt` 与 `SherpaOfflineTts`；sherpa 仅保留 KWS/ASR。调试广播改为验证 Qwen 合成链路（`TtsDebugReceiver`）。唤醒应答“我在”继续播放 `xiao_ban_echo.mp3`。
>
> **v1.97 变更记录**：车机没有系统 TTS 时，语音助手改用 App 内置的 sherpa-onnx + VITS 中文离线 TTS。新增 `sherpa/src/main/assets/tts-zh` 模型（`vits-icefall-zh-aishell3`，约 31MB，8000Hz、174 speakers，含 lexicon/tokens/phone/date/number FST）；补齐 `com.k2fsa.sherpa.onnx.Tts.kt`，并按工程内置老版本 `libsherpa-onnx-jni.so` 适配 `generateImpl` 返回 `Object[]`（[FloatArray, sampleRate]）而不是新版本 `GeneratedAudio`，避免 JNI 类型不匹配导致进程 abort。新增 `com.k2fsa.sherpa.tts.SherpaOfflineTts`：模型在独立线程预加载，`generate` 结果直接写入 `AudioTrack`（8000Hz/16bit/mono）播放，不生成临时音频文件，`stop` 可中断并抑制回调。`VoiceAssistantTts` 在系统 TTS 未就绪或 `speak` 失败时自动回退到离线 TTS，文本播报仍优先系统 TTS；唤醒应答继续播放 `xiao_ban_echo.mp3`。新增 debug-only `TtsDebugReceiver`（`adb shell am broadcast --receiver-foreground -p com.sven.cardesk -a com.sven.cardesk.DEBUG_TTS --es text "..."`）用于验证离线 TTS。APK 因模型增大约 31MB（debug 约 128MB）。`sherpa/consumer-rules.pro` 增加 `com.k2fsa.sherpa.tts.**` 保留规则。
>
> **v1.96 变更记录**：语音助手文本播报从“TTS 合成到缓存文件 + MediaPlayer 播放”回到直接 `TextToSpeech.speak`：`VoiceAssistantTts` 恢复独立 `TextToSpeech`（`USAGE_ASSISTANT`、`QUEUE_FLUSH`、按文本长度设置兜底超时），不再为每段回复生成临时 wav 文件，减少文件 IO 与首字延迟。唤醒应答“我在”仍直接播放 `res/raw/xiao_ban_echo.mp3`（`MyMediaTTSHelper.TYPE_ASSISTANT_WAKE` 的 raw 资源分支，不产生临时文件）。`speak` 回调保留 `spoken: Boolean`：未就绪/启动失败为 false，服务端文字停留 10 秒并提示“设备未安装语音引擎”；正常播完为 true。`MyMediaTTSHelper` 的 `onDone` 回调与 `stop(type)` 继续保留，供唤醒应答音频使用，不影响接单助手。
>
> **v1.95 变更记录**：修复设备未安装系统 TTS 引擎时“思考后没有播报、灵动岛马上收起”的问题。`MyMediaTTSHelper` 的播报完成回调改为 `(spoken: Boolean)`：`true` 表示实际播放完成，`false` 表示 TTS 未就绪 / 合成失败 / 播放失败；被 `stop` 取消时仍不回调。TTS 初始化失败时释放并置空引擎，便于用户在系统设置安装语音引擎后无需重启 App 即可重新初始化，并输出明确的“设备可能未安装语音引擎”日志。`VoiceAssistantService` 在 `spoken=false` 时保留文字回答 10 秒（`NO_TTS_RESULT_HOLD_MS`），首次出现时 Toast 提示“设备未安装语音引擎，已显示文字回答”；正常播报仍按原停留时长收起。唤醒应答 `xiao_ban_echo.mp3` 不受影响。已确认测试设备（T70Pro）`tts_default_synth=null` 且没有任何 TTS 引擎包，动态文本需要安装系统 TTS 或改用云端/离线 TTS。
>
> **v1.94 变更记录**：语音助手唤醒应答“我在”改为直接播放打包音频 `res/raw/xiao_ban_echo.mp3`，不再走 TTS 合成。`MyMediaTTSHelper` 新增 `TYPE_ASSISTANT_WAKE` 并在 `rawResFor` 中映射到该音频；`VoiceAssistantTts` 新增 `speakWake(onDone)`，唤醒时由 `triggerWake` 调用，播完音频后立即开麦；`stop()` 同时停止 `TYPE_ASSISTANT_WAKE` 与 `TYPE_ASSISTANT`，点击灵动岛 / 打断取消时不会残留唤醒应答音频。TTS 文本播报（AI 回复、快捷指令回复）仍走 `TYPE_ASSISTANT` 合成播放。
>
> **v1.93 变更记录**：语音助手 TTS 统一到接单助手的 `MyMediaTTSHelper`。`MyMediaTTSHelper` 新增 `TYPE_ASSISTANT`、`play(..., onDone)` 完成回调与 `stop(type)` 按类型停止：播报正常结束时回调，被 `stop` 取消时不回调；语音助手停止播报只清理自己的队列，不影响新订单警示。`VoiceAssistantTts` 不再单独持有 `TextToSpeech`，初始化、播报、停止全部委托 `MyMediaTTSHelper`，只停止 `TYPE_ASSISTANT`。恢复“听完我在再识别”：`triggerWake` 在“我在”播报完成回调后立即 `startCommand`，不再并行开麦、也不再额外等待余音；TTS 关闭时直接开麦；新增 12 秒唤醒应答兜底，避免 TTS 合成/播放卡住时一直停在 WAKING。移除“我在”回声前缀过滤与 `onSpeechStart` 停 TTS 逻辑。思考/播报期间再次唤醒打断、点击灵动岛取消保持 v1.92 行为。
>
> **v1.92 变更记录**：语音助手交互优化。唤醒命中后灵动岛一显示就立即启动指令识别，不再等待“我在”TTS 播报结束；`VoiceAssistantService.triggerWake` 直接调用 `startCommand`，“我在”与 ASR 并行播放，`onSpeechStart` 时立即停止 TTS，识别结果会去掉“我在”前缀，避免回声被当成指令。思考与播报阶段重新启动本地 KWS（`scheduleInterruptWake` / `startInterruptWake`，ASR 释放麦克风后延迟 250ms 启动），用户再次说唤醒词即可废弃当前 AI 请求、停止 TTS 并立即开始新一轮；`onExternalMicChanged` 在思考/播报时只暂停打断唤醒，不打断 AI 与播报。灵动岛悬浮窗移除 `FLAG_NOT_TOUCHABLE` 并增加点击回调，点击灵动岛会停止当前 ASR、取消 AI 协程、停止 TTS、释放音频焦点并回到唤醒监听。移除不再使用的 `AUDIO_FOCUS_SETTLE_MS` / `TTS_ECHO_TAIL_MS`，新增打断唤醒延迟常量。
>
> **v1.91 变更记录**：航班 / 列车查询支持同一城市内区分多个机场与车站。服务端新增 `TransportPlaceDictionary`（47 个机场、113 个车站，含默认地点与别名）：请求体 `TransportArrivalParam` 增加 `place`（如“浦东机场”“厦门北站”），`TransportArrivalService.query(city, type, place)` 先按“当前城市 + 类型”解析地点，支持“厦门站 / 厦门北站”“浦东机场 / 虹桥机场”“北京站 / 北京南 / 北京西”等；地点属于其他城市时返回“XX 不在当前城市 YY”，未找到时返回当前城市可查询地点列表；不传 `place` 时沿用默认机场 / 车站。`TransportArrivalVo` 增加 `placeName` / `placeCode`，客户端弹窗标题与语音播报使用实际查询地点。新增 `TransportArrivalCache`：按 `flight:<IATA>` / `train:<站名>` 做本机内存 + Redis 两级共享缓存，TTL 由 `cardesk.transport.cache-seconds` 控制（默认 3600 秒），同机场 / 车站在 1 小时内不同用户共用同一份结果，只有超过 1 小时才重新请求飞常准 / 12306；缓存到期时按 key 加锁避免并发回源。Android 端 `TransportArrivalRequest` 增加 `place`，`VoiceQuickCommandManager` 从“厦门北站列车信息”“浦东机场航班信息”等指令中提取地点后随请求下发，播报与弹窗使用服务端返回的 `placeName`。新增 `TransportPlaceDictionaryTest`、`TransportArrivalCacheSerializationTest`，并更新语音快捷指令示例文案。
>
> **v1.90 变更记录**：航班到站查询升级为机场到达大屏，数据形态对齐航旅纵横 / 机场官网大屏（航班号、始发地、计划 / 预计 / 实际到达、航站楼、到达口、行李转盘、状态）。服务端新增 `FlightBoardService`、`FlightBoardDictionary` 与 `VariFlightMcpClient`：默认接飞常准 MCP `https://c-gw.variflight.com/chat_message/mcp/api`（Streamable HTTP，`Authorization: Bearer <MCP Key>`），调用 `getAirportFlightBoard`（`local=机场三字码`、`out=1` 进港），通过 `CARDESK_FLIGHT_BOARD_KEY` 配置 MCP Key；`CARDESK_FLIGHT_BOARD_PROVIDER` / `CARDESK_VARIFLIGHT_MCP_URL` / `CARDESK_VARIFLIGHT_BOARD_TOOL` / `_LIMIT` / `_CACHE_SECONDS` 可覆盖，`provider=airlabs` 时改用 AirLabs `schedules` 备用源；未配置 Key、接口报错或无数据时自动回退原有 OpenSky 实时雷达，`TransportArrivalService` 为城市补充 IATA 三字码映射。`TransportArrivalVo` 新增 `source` / `boardType` / `airportCode` / `airportName`，`Item` 新增 `detail` / `statusCode` / 航司 / 始发地 / 计划·预计·实际时间 / 航站楼 / 到达口 / 行李转盘 / 延误分钟；大屏排序为即将到达 → 取消 → 已到达，已落地超过 2 小时与 8 小时以后的航班不展示，共享航班按实际承运航班去重。客户端 `TransportArrivalItem` 同步扩展，`TransportArrivalDialog` 标题使用机场名（`机场到达大屏 · 上海浦东`），行内新增明细行（计划 / 预计 / 实际 · 航站楼 · 到达口 · 行李转盘），状态按取消红、已到达绿、延误橙、其余青色着色。新增 `FlightBoardServiceTest` 与 `VariFlightMcpClientTest`，覆盖 AirLabs / 飞常准字段映射、排序过滤以及 MCP initialize + tools/call 的 SSE 会话交互。
>
> **v1.89 变更记录**：语音助手设置去掉“悬浮窗权限”项，新增“语音快捷指令”列表，展示音乐、音量、窗口、主题、开关、接单助手六组可直接执行的指令。新增 `VoiceQuickCommandManager`：语音识别结果先交给该管理类匹配快捷指令，命中后直接执行本地动作或专用接口，不再请求大模型；支持上一曲 / 下一曲 / 暂停 / 播放、音量增减与百分比设置、打开 / 关闭窗口应用、白天 / 夜晚模式、打开 / 关闭接单助手、打开 / 关闭语音助手、蓝牙、WiFi、收车 / 出车 / 确认行程 / 结束行程。窗口应用操作通过 `VoiceQuickCommandUiBridge` 交给 `MainActivity`，复用 `AppDrawerController` 应用列表与 `WindowUiManager`（新增 `closeAppByPackage`）；接单助手动作复用 `OrderResultManager.clickMainButtonForTypes` 与现有媒体键确认逻辑。航班 / 列车指令先由 `CityResolver` 反查当前城市（定位失败时使用上次城市 / 默认城市），再通过新增的服务端 `/cardesk/car/getTransportArrival` 获取到站信息，服务端代理第三方数据接口（航班使用 OpenSky 实时状态接口 `/api/states/all`，查询机场周边正在下降 / 刚落地的飞机并按距离与速度估算到站时间（官方 `/api/flights/arrival` 只有前一天及更早的批处理数据，不能用于实时到达）；通过 `OpenSkyTokenManager` 使用 OAuth2 Client Credentials 获取 access_token（配置 `CARDESK_OPENSKY_CLIENT_ID` / `CARDESK_OPENSKY_CLIENT_SECRET`），提前 30 秒自动刷新，401 时重新申请并重试一次，实时航班结果缓存 60 秒；列车默认南易 12306 网关，使用 `stationName` 中文站名查询，可通过 `CARDESK_TRANSPORT_TRAIN_KEY` 覆盖密钥），OpenSky 到达航班由夜间批处理生成，只提供前一天及更早的数据，查询窗口改为最近一个完整 UTC 日（无数据时向前重试一天），404 + 空响应按无数据处理；客户端通过 `TransportArrivalDialog` 弹窗展示，不经过大模型。服务端新增 `TransportArrivalParam` / `TransportArrivalVo` / `TransportArrivalService` 与 `cardesk.transport.*` 配置。
>
> **v1.88 变更记录**：底部操作栏最右侧按钮组在接单助手设置与设置按钮之间新增“语音助手设置”按钮（`dockVoiceAssistant`，复用 `ic_voice_assistant` 图标），点击弹出语音助手快捷设置弹窗。弹窗直接复用设置页的 `settings_section_voice_assistant.xml` 与 `VoiceAssistantSettingsHelper`：该 Helper 改为通用 `AppCompatActivity` + `DesktopPreferences` + 视图绑定提供者，设置页与弹窗共享语音唤醒开关、唤醒词修改、灵敏度滑块、唤醒应答与悬浮窗权限逻辑；弹窗仅移除设置页卡片多余的外层背景、描边与内边距，内部内容与设置页完全一致，并限制最大高度支持滚动。新增 `VoiceAssistantQuickSettingsDialog` 负责弹窗装配，`MainActivity` 在 `onCreate` 期间创建实例以完成麦克风权限 launcher 注册，底部操作栏通过 `onVoiceAssistantSettings` 回调打开弹窗；从悬浮窗权限等系统设置页返回时刷新弹窗状态。
>
> **v1.87 变更记录**：底部操作栏最右侧按钮组在设置按钮左侧新增“接单助手设置”按钮（`dockOrderAssistant`，复用 `ic_order_assistant_robot` 图标），点击弹出接单助手快捷设置弹窗。弹窗直接复用设置页的 `settings_section_order_assistant.xml` 与 `OrderAssistantSettingsHelper`：`OrderAssistantSettingsHelper` 改为通用 `AppCompatActivity` + `DesktopPreferences` + 视图绑定提供者，设置页与弹窗共享同一套开关、顶部指示条样式、上车欢迎语、禁用应用、无障碍服务与使用教程逻辑；`SettingsAppListHelper` 同样改为通用 Activity，供弹窗加载应用列表。弹窗仅移除设置页卡片自带的多余背景、描边与内边距，内部内容与设置页完全一致，并限制最大高度支持滚动。新增 `OrderAssistantQuickSettingsDialog` 负责弹窗装配，`MainActivity` 在 `onCreate` 期间创建实例以完成麦克风权限 launcher 注册，底部操作栏通过 `onOrderAssistantSettings` 回调打开弹窗。
>
> **v1.86 变更记录**：`MainEventHelper` 注册 `MySpeedMonitor.Listener`，在“来单语音警示已启动，正在实时探测订单中...”弹窗显示期间检测车速；车速达到 5km/h 后自动关闭弹窗、将 `orderAssistantNewOrderWarnTips` 置为 false 并停止新订单语音警示，避免车辆开始行驶后仍持续探测。探测弹窗改为独立 token 管理，重复收到启动事件时先关闭旧弹窗再显示新弹窗，避免旧弹窗的 dismiss 回调把新弹窗状态清掉。
>
> **v1.85 变更记录**：首次启动权限引导改为强制流程：权限总览与每个权限步骤不再提供“稍后”按钮，关闭外部点击与返回键，用户必须逐项完成授权才能离开；拒绝后只保留“重新授权 / 去设置”，直到权限通过。`permissionGuideCompleted` 只表示权限引导完成；每次启动都会重新检查必要权限，若用户后续关闭了已授权的必要权限，会重新进入强制引导。登录改为权限完成后的独立可选提示：弹窗提供“微信扫码登录”和“稍后再设置页面登录”，选择稍后直接进入桌面，可后续在设置页登录；选择扫码则复用 `LoginQrActivity`，登录成功后显示“设置完成 / 开始使用”，登录取消则回到登录提示。权限总览底部文案改为“可以选择微信扫码登录，也可以稍后在设置页登录”。
>
> **v1.84 变更记录**：首次启动引导在权限步骤之后新增“登录账号”步骤。权限完成后检测 `LoginStore`，未登录时展示登录引导弹窗，说明账号用于同步会员、桌面配置与快捷启动应用，点击“微信扫码登录”复用现有 `LoginQrActivity` 的微信扫码流程；登录成功返回后自动进入“设置完成”，未登录返回则保留登录步骤并显示红色提示。权限总览增加“权限完成后还需要微信扫码登录”的说明；步骤进度把登录步骤计入总步数；完成弹窗改为“必要权限已开启，账号已登录，现在可以开始使用车小伴了”。全部完成仍写入 `permissionGuideCompleted`。
>
> **v1.83 变更记录**：新增首次启动权限引导。`PermissionGuideController` 先汇总展示当前缺失的必要权限及用途（位置、麦克风、蓝牙、电话状态、悬浮窗、通知使用权，按设备能力与功能开关动态裁剪），用户点击“开始授权”后逐项引导；每项使用 `ActivityResultContracts` 单独申请，授权返回后重新检测，通过则自动进入下一项，未通过显示红色提示并保留当前步骤，可重新授权；运行时权限被永久拒绝或悬浮窗 / 通知使用权未开启时引导跳转系统设置，返回后自动复查。全部通过后写入 `permissionGuideCompleted` 并显示“设置完成”。弹窗复用 `AppDialogManager`，增加步骤文案与分段进度条，关闭外部点击和返回键，只保留“稍后 / 去授权 / 去设置”按钮。替换原先 `MainActivity` 启动时一次性申请全部运行时权限的逻辑；每次授权通过后刷新实时数据，麦克风授权后自动启动语音助手。
>
> **v1.82 变更记录**：修复 APP 冷启动串行恢复多个窗口时偶发某个窗口一直空白 / 不显示的问题。窗口启动不再以 `UserService.startActivity` 返回 true 作为完成条件，而是等待虚拟屏真正输出首帧：`WindowGlRenderer` 与 `TextureView.onSurfaceTextureUpdated` 共同上报首帧，`WindowDisplayController` 在每次 startActivity 前重置帧信号；首帧到达后才隐藏加载动画并通知 `WindowUiManager` 启动下一个窗口，保证严格串行。首帧 5 秒未到达时自动释放虚拟屏并重新打开一次（最多 1 次），仍失败才显示启动失败。虚拟屏创建失败增加 500ms 后自动重试一次；虚拟屏创建期间 TextureView Surface 被重建时，不再只释放旧 display 后返回，而是用新 Surface 自动重新创建（最多 2 次），避免窗口停留在“没有 display、也没有新创建任务”的空白状态。恢复窗口仍超时兜底 24 秒。
>
> **v1.81 变更记录**：完成首页性能与内存专项优化。应用图标缓存栅格化最长边限制为 192px，扫描缓存时复用内存中已解码图标，避免冷启动同一批图标解码两份；图标磁盘解码使用 `inSampleSize`，旧的大图标缓存通过版本升级自动重建。`AppLog` 改为后台串行队列写入，主线程只入队，文件 IO 与时间格式化全部在 `AppLogWriter` 线程完成。磨砂底图改为半分辨率生成，视频快照按底图尺寸截取，GlassView 绘制时再放大到全屏；桌面背景图片按屏幕尺寸解码，避免 4K 图片占用几十 MB。返回首页时仅在背景变化或视频背景时重建磨砂底图；窗口玻璃列表未变化时不再强制刷新。Dock / 标题栏在高度未变化时跳过重复的图标缩放与文字重设；常用应用列表、窗口宽度比例未变化时不再重建 View / requestLayout；应用列表 30 秒内不重复扫描。状态栏刷新只在时钟、连接、性能、电量实际变化时更新；电量改用 BatteryManager 属性读取，减少粘性广播；没有播放中的媒体时暂停 250ms 歌词刷新。实测同一设备（PHK110）冷启动后空闲：PSS 365.9MB → 159.2MB，Native Heap 282.7MB → 83.1MB，Bitmap 分配 221.5MB / 255 个 → 26.6MB / 130 个。
>
> **v1.80 变更记录**：底部操作栏的红绿灯灯态模块移到顶部标题栏，位置在巡航里程之后，继续显示左转 / 直行 / 右转圆灯、灯色与倒计时；新增到前方红绿灯的距离显示，直接读取 native SDK 的 `CrossTli.dist`，单位为米（如“距120米”，无数据时显示“距--米”），并随标题栏高度自动缩放。`TrafficLightUiState` 增加 `distanceMeters`，`TopBarUiManager` 统一负责灯态与距离渲染，`ActionBarUiManager` 移除红绿灯模块及对应布局。底部操作栏分隔线与媒体区宽度保持原样。
>
> **v1.79 变更记录**：新增按 APP 包名记忆窗口宽度。`DesktopPreferences` 增加 `window_width_ratio_<包名>` 缓存，只以应用包名为 key，与窗口位置 index、displayId 完全无关。窗口调宽结束（`onRatiosChanged` 最终回调、`ratios` 已成为显式宽度）时把当前各个已打开 APP 的窗口宽度比例写入缓存；打开 / 启动恢复应用时先读取该包名的缓存比例并通过 `WindowBoardView.setWindowRatio()` 应用到目标窗口，再启动应用。这样窗口关闭后重新打开该 APP、或 APP 因窗口排序 / 位置变化换到其他窗口，仍使用上次的宽度。首次默认宽度不写入缓存，避免把“默认宽度模式”误当成用户自定义比例；`cardRatios` 继续用于整体窗口布局持久化，窄窗口 / 宽窗口的最小最大宽度限制保持不变。
>
> **v1.78 变更记录**：修复从底部 Dock 快捷启动或应用抽屉直接点击应用时总是占用第 1 个窗口、把已打开应用顶掉的问题。根因是 `WindowUiManager.launchApp()` 固定使用 `targetWindowIndex`（默认 0），没有像空窗口快捷启动那样选择空闲窗口。现在 `launchApp()` 先检查应用是否已在某个窗口打开：已打开时滚动到该窗口并提示，不再重复启动；未打开时通过 `requestNextWindowIndex()` 选择第一个空闲窗口，空闲窗口判断同时参考窗口当前包名、待恢复包名和持久化包名，避免误用串行恢复中仍在等待启动的窗口；没有空闲窗口时按既有规则在末尾追加新的快捷启动窗口。不同 APP 会分别显示在不同窗口，原窗口内容保持不变。
>
> **v1.77 变更记录**：修复窗口内应用切换横屏时“反复跳动、最后显示异常”，以及“一进窗口就自动横屏时窗口仍是竖屏尺寸、画面却已横屏”的问题。根因有两点：① 虚拟屏 output buffer 的尺寸是未旋转的物理尺寸（base），`displayInfo.rotation` 为 90/270 时逻辑宽高与 buffer 宽高互换；之前直接把窗口宽高传给 `VirtualDisplay.resize()`，resize 后逻辑方向被再次翻转，方向检测来回触发形成循环；② `DisplayManager` 只在方向变化时回调有限次，原来的 800ms 冷却直接丢弃冷却期内的回调，最终停在“窗口竖屏、画面横屏”。现在 `WindowDisplayController` 记录 `displayInfo.rotation` 和真实 buffer 尺寸：旋转 90/270 时 `resize` 传互换后的 buffer 尺寸，保证应用逻辑尺寸始终等于窗口尺寸；`TextureView` 按 buffer 尺寸布局并整体反向旋转 `windowRotationDegrees`（90 → -90°、270 → +90°、180 → 180°），画面正立且与窗口重合，触控仍按逻辑尺寸 1:1 换算。方向检测以 rotation 为准；应用启动完成前每 200ms 重试（最多 30 次），冷却 / 自身 resize 期间检测到的变化改为延后重试而不是丢弃；窗口板无论是否允许横屏都同步最终方向给窗口。`orderCaptureBitmap()` 在旋转时自动把截图转正。
>
> **v1.76 变更记录**：优化窗口内容高频刷新带来的主界面重绘和日志刷屏。`WindowGlRenderer` 增加帧合并：`SurfaceTexture` 帧回调只标记待渲染，渲染线程按 `MAX_RENDER_FPS = 60` 合并积压帧，避免视频 / 地图持续出帧时重复 `eglSwapBuffers` 和反复重绘 TextureView。针对华为 / 荣耀 ROM 的 libhwui 在窗口视频播放时持续打印 `OpenGLRenderer: gpu complete is not signaled`（D 级调试日志，不影响功能），`UserServiceClient.prewarm` 在 UserService 就绪后通过 superServer shell 执行 `setprop log.tag.OpenGLRenderer INFO`，把该 tag 的调试日志压到 INFO（仅华为 / 荣耀机型执行）；实测同一台 DMG-W00 上抖音窗口播放时该日志由约 14 条/秒降为 0。
>
> **v1.75 变更记录**：优化窗口虚拟屏密度策略，修复窗口拖到最宽时 APP 字体过大的问题。`WindowDisplayController.displayDensityDpi()` 不再按窗口短边（随宽度变化）线性计算密度，而是以窗口行高为稳定基准：先按“最窄窗口（`WindowLayoutSpec.MIN_WIDTH_RATIO = 0.42 × 行高`）保持 360dp 手机逻辑宽度”计算基础密度，再根据窗口宽度从最窄到最宽的进度适度放大字号，最多放大 `MAX_FONT_GROWTH_SCALE = 1.2` 倍；剩余宽度用于增加 APP 逻辑宽度、展示更多内容（最宽约 700dp）。这样窄窗口字号保持不变，宽窗口字体只轻微变大，不再像之前那样按宽度成比例膨胀；横向窗口先按 `行高² / 宽度` 反推对应的竖屏宽度再计算比例，横竖屏切换字号连续。窗口宽高比常量集中到 `WindowLayoutSpec`，由 `WindowBoardView` 与虚拟屏密度共用，避免两处比例漂移。
>
> **v1.74 变更记录**：按 CarPhoneExtention 的 `NewDisplayCapture` + `OpenGLRunner` 重构窗口画面链路，并修复铺满模式顶点 clamp 导致的画面拉伸。`WindowDisplayController.resolveDisplaySize()` 在铺满模式（默认）下使用固定的手机逻辑宽度 `TARGET_WINDOW_WIDTH_DP = 360dp`，虚拟屏像素宽度 = `360dp × density / 160`，高度按窗口宽高比换算；虚拟屏宽高比与窗口完全一致，GL 输出 1:1，不裁切、不拉伸，APP 按窗口实际比例排版并填满窗口。窗口越宽，APP 字体物理尺寸越大；窗口宽度变化时高度和布局同步变化，抖音底部操作栏作为布局的一部分保留。适应模式使用设备原生尺寸虚拟屏 + letterbox，完整显示整个手机画面。此前把 GL 顶部顶点强制 clamp 到 1 会纵向压缩纹理（画面拉伸），现已改为保留真实顶点、由 viewport 裁剪。实测车机（400dpi）：虚拟屏 900×2142 / 900×1520，窗口内地图、头条、抖音均为正常手机布局，字体大小可读，底部操作栏可见；手机（560dpi）同样使用 360dp 逻辑宽度，方形窗口字体约 11.7dp，窄窗口受物理尺寸限制仍会偏小。
>
> **v1.73 变更记录**：修复窗口内 APP 字体放大的问题。此前如果直接把设备真实 DPI 传给“按窗口物理像素大小创建”的虚拟屏，窗口 419×932 @560dpi 时逻辑宽度只有约 120dp，APP 会被压进极窄布局，表现为字体和控件被放大。v1.73 采用固定逻辑高度方案（虚拟屏高度至少 800dp、宽度按窗口比例），保证同一行窗口字体比例一致；v1.74 进一步改为固定手机比例 + GL 中间层，虚拟屏不再随窗口比例变化。
>
> **v1.72 变更记录**：修复 Android 11 及以下（API < 31）启动 `MainActivity` 时 `GlassView` 解析崩溃：`android.content.res.TypedArray` 在 Android 12 之前没有实现 `AutoCloseable`，Kotlin 的 `use { }` 会在运行时抛出 `ClassCastException: TypedArray cannot be cast to AutoCloseable`。`GlassView` 改为手动 `try/finally` 并调用 `recycle()`。已在 Android 11（API 30）设备验证 `activity_main` / `view_dock` 正常解析并进入桌面。
>
> **v1.71 变更记录**：优化非 root 设备通过本地 ADB 重启 MySuperServer 的稳定性。`AdbConnection` 在连接线程退出时把 `connected` 置回 false，避免 adbd 重启 / socket 半关闭后 `isConnected()` 一直为 true、后续命令静默丢失；`openStreams` 改为 `ConcurrentHashMap`。`LocalAdbClient` 增加 `ensureHealthyConnection()`（`echo` 探针，无响应自动重建连接），旧 ADB 启动改为把 `app_process` 直接 `exec` 在受控 shell 流中并持续读取输出（不再使用 `setsid nohup ... &` 后台启动，规避部分 ROM 在 shell 流关闭时回收子进程）；同时记录最近一次 shell 输出用于失败诊断。`MySuperServerClient` 去掉调试包“检测到进程就 killall 再重启”的逻辑，启动后等待进程出现的时间由 2.4 秒放宽到 6 秒，ADB 启动未确认 / 进程未出现时重建连接补启动一次，失败时输出服务端日志与 app_process 列表；重启改为递增延迟（最长 15 秒、最多 8 次）。`RootShell` 对 root 不可用结果做 30 秒缓存，避免每次重启都依次尝试 5 个 su 路径。注意：非 root 的 ADB 降级模式下服务端与 APP 的 ADB shell 流绑定，APP 进程退出时服务端一起退出；root 常驻模式不受影响。
>
> **v1.70 变更记录**：修复 APP 进程调用 `rikka.hidden.compat.ActivityManagerApis` 时 `Services.activityManager.get()` 返回 null 的问题。根因是 `com.github.sven-xie.HiddenApi:stub` 以 `implementation` 打进 APK，`android.app.IActivityManager$Stub` 等存根被 R8 当作程序类，`Services` 的 ServiceCreator lambda 被优化成“调用 asInterface 后直接返回 null”。现将 `app` 与 `superserver` 的 `stub` 依赖改为 `compileOnly`，APP 增加 `rikka.hidden.compat.**` keep 规则与隐藏类 `-dontwarn`；反编译验证 APK 不再包含 `android.os.ServiceManager` / `android.app.ActivityThread` 存根，`Services.lambda$static$0` 正常返回 `asInterface` 结果。CarPhoneExtention 的 adbserver 使用 `proguard-android.txt`（不开启优化），所以同样打包存根但不会触发该优化。另：`registerProcessObserver` 需要 `SET_ACTIVITY_WATCHER` 系统权限，普通 APP 进程即使拿到 IActivityManager 也会 SecurityException，进程监听仍应放在 MySuperServer / UserService（shell/root）中。
>
> **v1.69 变更记录**：桌面悬浮球默认坐标改为与 Dock 最左侧 APP Logo 按钮的屏幕中心对齐（`MainActivity.onPause` 把 `dockLogoCenterOnScreen()` 传给 `AppFloatingBubble.updateAnchor`）；支持拖动，使用触摸阈值区分点击与拖动，松手后把窗口坐标写入 `DesktopPreferences`（`floating_bubble_x/y`），下次显示优先使用记忆位置；按钮背景改为 APP Logo 的蓝色渐变（`bg_floating_bubble_button`），保留高光描边、顶部柔光、径向阴影与按压水波纹。日志目录统一为 `/storage/emulated/0/Android/data/com.sven.cardesk/files/log`：`AppLog` 不再写公共 Documents，`MyLogUtils` / `UserMyLogUtils` 删除回退目录逻辑，APP 与 superServer 日志都落在同一目录。日志上报按文件修改时间从新到旧累计，总大小不超过 20MB；跨过上限的文件只取末尾最新内容，更旧的日志省略，`report.txt` 记录每个文件的完整 / 截断大小、日志总大小与省略数量。
>
> **v1.68 变更记录**：新增 APP 退到后台后的桌面悬浮球入口。`AppForegroundTracker` 通过 Activity started 计数判断 APP 是否完全退到后台；退到后台时 `AppFloatingBubble` 以 `TYPE_APPLICATION_OVERLAY` 显示磨玻璃圆形 APP Logo 按钮，点击后隐藏悬浮球并回到 `MainActivity` 首页，APP 回到前台自动隐藏；锁屏 / 息屏、未授予悬浮窗权限、用户主动“退出 APP”时不显示。Dock 最左侧 APP Logo 改为返回平板系统桌面，最右侧按钮改为设置按钮（`ic_settings`）并打开设置页。日志上报改为同时包含 superServer 日志：`LogReporter` 分别收集 APP 日志与 `super_*.log`，压缩包内统一写入 `log/`，`report.txt` 列出两类日志与读取失败清单；superServer 默认日志目录迁移到 APP 外部文件目录，不可读日志通过已连接的 UserService 复制兜底。日志压缩包构建移到 IO 线程。
>
> **v1.67 变更记录**：参考 CarPhoneExtention adbServer 的 `RemoteBinderSender` 重构 MySuperServer 的 Binder 回传。删除 `registerBinderForever` 的 5 秒周期轮询，新增 `superserver/RemoteBinderSender.java`：服务端启动后注册 `IProcessObserver`，在 APP 进程创建、回到前台、启动前台服务时主动发送 Binder；进程死亡时清空记录，APP 重建后自动补发。服务端启动时仍主动发送一次，并对 Provider 未就绪做有限次重试（0/300/800/1500/2500/4000ms），之后只依赖进程事件，不做常驻轮询。APP 侧 `MySuperServerClient` 新增 `ConnectionListener`，`WindowUiManager` 在 Binder 就绪前不恢复 / 打开窗口，手动启动应用也会暂缓并提示“正在连接系统服务”；Binder 断开时暂停所有窗口、取消 restore / watchdog，显示“系统服务重启中”，并依赖 `MySuperServerClient` 自动重启服务端；重连后各窗口释放旧虚拟屏状态、重新走创建虚拟屏 + 启动应用流程。已在 DMG-W00 验证：杀死 MySuperServer 后 APP 检测到断开、服务端自动重启、新 Binder 到达后百度地图窗口在 displayId=170 重新打开；force-stop APP 后新进程启动，服务端 `onProcessDied` / `onProcessStarted` 触发，新进程重新收到 Binder 并恢复窗口。
>
> **v1.66 变更记录**：修复副屏窗口偶发“打开失败、关闭后重新打开又正常”的问题。`AppWindowHostView` 的虚拟屏创建任务增加 generation 校验：旧任务的回调不再把新任务刚设置的 `creatingVirtualDisplay` 清成 false，避免看门狗误判“没有在创建”而提前报错；窗口 Surface 被系统重建时，把新的 TextureView Surface 重新绑定到现有 VirtualDisplay（GL 渲染器重启，失败时回退直接 Surface），避免虚拟屏继续向已销毁 Surface 合成导致黑屏 / 启动校验失败。启动失败（虚拟屏创建失败、兼容启动失败、启动看门狗超时）时自动执行一次“关闭再打开”恢复：force-stop 目标应用、释放虚拟屏、延迟 600ms 后重新创建并启动；仍失败才显示错误。`AppInitializer` 启动后后台预热 `UserServiceClient`，减少首次打开窗口等待 MySuperServer / UserService 冷启动的时间；看门狗在虚拟屏创建 / 重试期间等待到 20s，串行恢复超时同步放宽到 24s。
>
> **v1.65 变更记录**：修复“自定义唤醒词改成小伴小伴后，说默认的你好小伴仍然能唤醒”的问题。原因是 sherpa-onnx 的 `KeywordSpotter.createStream(keywords)` 会把传入关键词追加到 `keywordsFile` 的预置关键词之后，而 `SherpaKwsEngine` 之前使用 `keywords.txt`（内含默认唤醒词你好小伴）作为 `keywordsFile`，导致默认词和自定义词同时生效。现在 spotter 的 `keywordsFile` 改为 `kws/keywords_internal.txt`（内容为不可发音且阈值为 1.0 的 `<unk> #1.0 @__none__` 占位词），当前唤醒词统一由 `createStream()` 传入：默认词用 `KwsKeywordBuilder.DEFAULT_KEYWORDS`，自定义词用 `KwsKeywordBuilder.build()`；自定义词生成失败时直接报错，不再回退到默认词。注意不能使用 0 字节 keywords 文件，sherpa-onnx 读取空资产会 native 崩溃。
>
> **v1.64 变更记录**：优化平板播放视频 / 音乐时的语音唤醒与识别。新增 `sherpa` 模块的 `VoiceMicSession`，统一 KWS / ASR 录音：媒体播放中优先使用 `VOICE_COMMUNICATION` 音源并显式启用 `AcousticEchoCanceler` / `NoiseSuppressor` / `AutomaticGainControl`，把扬声器播放声从麦克风输入中尽量消掉（设备不支持音频音效时自动跳过，改由音频焦点暂停媒体兜底）；`SherpaKwsEngine` 启动后每 1.5 秒检测媒体播放状态，开始 / 停止播放时自动重建采集会话，并缓存常规 / 媒体两套阈值的 spotter，避免每次切换都重新加载 ONNX 模型（实测切换空窗由约 2.3 秒降到约 0.13 秒）；媒体播放期间将 KWS 阈值下调一档（1→0.32、2→0.25、3→0.18、4→0.12、5→0.10）以补偿背景声掩蔽。新增 `VoiceAudioFocus`：唤醒命中后请求 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`，让视频 / 音乐播放器主动暂停，ASR 与 TTS 结束（或异常 / 被接单助手抢占）后释放，媒体自动恢复；TTS 结束后增加 300ms 余音等待再启动 ASR，避免“我在”被识别成指令。Manifest 增加 `MODIFY_AUDIO_SETTINGS` 普通权限。
>
> **v1.63 变更记录**：设置页“关于”右上角退出按钮改为主题自适应的圆形图标按钮（`card_surface_alt` 背景、`card_stroke` 描边、`accent_red` 图标、无边界水波纹），深浅色主题下均清晰可见。修复语音助手自定义唤醒词无法保存的问题：pinyin4j 的三声输出使用 breve（ă / ĕ / ĭ / ŏ / ŭ），而 KWS 模型 `tokens.txt` 使用 caron（ǎ / ě / ǐ / ǒ / ǔ），导致所有包含三声的自定义唤醒词都被误判为不支持；`KwsKeywordBuilder` 增加声调字符归一化。唤醒词输入框打开时自动聚焦、全选原词并弹出键盘，避免在旧词后追加导致校验失败。
>
> **v1.62 变更记录**：设置页保留系统 Activity 切换动画。快捷启动应用合并到“底部操作栏”设置卡片内部，作为底部操作栏的子设置，不再单独占一张卡片。设置页首帧只装配账号分组，其余分组通过 ViewStub 在首帧绘制后分帧补齐；账号头像 / 会员信息初始化也延后到首帧后，避免 Glide 初始化阻塞打开。左侧导航点击时会按需补齐尚未装配的分组。测试机（Android 12）上设置页冷启动首帧由约 600–900ms 降到约 300–400ms，再次打开约 200ms。
>
> **v1.61 变更记录**：设置页移除“桌面与副屏”独立分组；快捷启动从左侧侧栏移除，并放到“底部操作栏”下方。设置页打开 / 返回性能优化：背景预览改为 IO 线程按预览尺寸降采样解码并缓存，桌面背景解码结果复用缓存，避免每次返回桌面重复解码大图。
>
> **v1.60 变更记录**：修复手机端升级 APK 提示“没有安装权限”的问题，并把升级过程统一收敛到升级弹窗内。用户确认更新后，升级弹窗内直接展示下载进度（百分比、进度条、已下载 / 总大小），普通更新可取消、强制更新不可取消；下载完成后才检查安装条件：系统签名应用拥有 `INSTALL_PACKAGES` 时静默安装；普通应用检查 `canRequestPackageInstalls()`，未授权时在弹窗内用红色文字提示并切换为“去设置”，返回后直接安装已下载的 APK，不重复下载。下载失败、取消下载、安装失败、权限未开启等错误全部用红色文字显示在同一个弹窗内，并提供“重试 / 关闭 / 去设置”按钮。Manifest 增加 `REQUEST_INSTALL_PACKAGES`；Android 12+ 的 PackageInstaller 回调 PendingIntent 改为 `FLAG_MUTABLE`。
>
> **v1.59 变更记录**：管理 APP `yunphonemember` 的“车小伴管理”改为三个入口：配置管理、会员管理、统计管理。配置管理以参数列表展示 `my_car_config` 的每个参数名、参数值与类型，支持逐项编辑参数名 / 值 / 类型、删除参数、新增参数；jsonObject / jsonArray 参数点击值进入下一级列表弹窗（对象按 key/value、数组按序号/value），可继续递归编辑并逐级保存；保存前会先组装 JSON 并校验最终字符串合法。配置信息详情页（`ConfigDetailActivity`，含 yun_phone / price_config / update_config_control / my_car_config）同步改为相同的参数列表 + 嵌套弹窗交互。会员管理支持输入或扫描会员码，查询会员时间、支付会员时间、支付状态与订单号；统计管理展示今天 / 昨天 / 最近 7 天 / 最近 30 天的新增会员、完成订单、退款订单和按当前价格估算的订单金额。服务端新增管理员接口 `/cardesk/car/getCarDeskMemberInfo` 与 `/cardesk/car/getCarDeskStatistics`，新增 `car_order_info` 实体与 Mapper。
>
> **v1.58 变更记录**：APP 启动检查更新改为读取 `cardesk/car/getConfigByKey` 的 `my_car_config.update`，不再请求独立的版本清单接口。启动后若 `versionCode` 大于当前版本则弹窗提示更新；`forceVersionCode` 大于当前版本时强制更新（弹窗不可取消），非强制更新点“稍后更新”后同一版本不再自动提示。服务端新增管理员接口 `/cardesk/car/updateConfigByKey`（`@PreAuthorize("@ss.hasPermi('system:user:list')")`），管理 APP `yunphonemember` 新增“车小伴管理”页面，可维护更新参数（versionCode / versionName / downloadUrl / sha256 / forceVersionCode / fileSize / changelog）、四档会员价格、分销奖励、代理状态与红绿灯 key；保存时保留配置中的未知字段。客户端配置 key 由 `car_common_config` 修正为 `my_car_config`；`my_car_config.trafficLight` 为空时回退读取 `car_common_config`，避免老设备丢失红绿灯授权 key。
>
> **v1.57 变更记录**：语音助手 AI 模型改为服务端统一控制。服务端 `cardesk.ai.models` 注册 hy3 / hy4 / qwen37flash 等模型，当前生效模型存 Redis `ai:active-model`；后台通过 `/car/setAiModel`（`X-AI-Admin-Token` 校验）直接切换，`/car/getAiModel` 查看当前模型，客户端不传 `model`，下一次语音对话立即生效。不同厂商的思考开关由 `thinking-style` 适配（混元 `thinking` 对象、Qwen `enable_thinking` 布尔）。灵动岛文案改为单行，超长时跑马灯滚动；Qwen3.7 Flash 需配置 `QWEN_API_KEY`。
>
> **v1.56 变更记录**：语音助手唤醒固定使用 `sherpa` 模块的 `SherpaKwsEngine`；自定义唤醒词由 `KwsKeywordBuilder` 转拼音 token 并校验模型是否支持。指令识别默认华为在线 ASR，网络 / 服务异常时降级 `SherpaAsrEngine` 本地流式识别。识别文本调用服务端 `/car/getAiTalk`（混元 OpenAI 兼容 Chat Completions，按 `userId` 保留多轮上下文，回答自动精简到 80 字内）；调用期间灵动岛左侧显示三点思考动画和“正在思考中...”，返回后展示回答、通过 TTS 播报，左侧变为绿色圆点。
>
> **v1.55 变更记录**：首次打开 APP 时，上次打开的窗口改为按从左到右的顺序串行恢复，不再同时创建多个虚拟屏。`AppWindowHostView` 新增 `onLaunchSettled` 回调，在首个窗口出现画面（或启动失败）后再启动下一个；`WindowUiManager` 使用 generation + 13 秒兜底保证严格串行。`WindowBoardView.normalizeEmptyWindows()` 识别尚未 launch 但已保存包名的窗口，避免串行恢复期间被当作空窗口删除；`persistState()` 对未启动窗口使用 `packageHint`，避免清空持久化包名。
>
> **v1.54 变更记录**：修复副屏打开 APP 偶发失败后一直 loading 的问题。虚拟屏创建与兼容启动拆分为独立线程，避免 `ScrcpyAppLauncher` 的长等待阻塞下一个窗口的显示创建；虚拟屏创建失败自动重试 2 次；加载动画增加总兜底 watchdog：5 秒无画面时重新创建虚拟屏 / 重新发起启动，10 秒仍无画面则显示启动失败提示，最长 12 秒结束，不再无限 loading；虚拟屏在打开过程中被重建时直接结束当前 loading，交给新会话处理。`MySuperServerClient` 默认等待 Binder 时间由 12 秒缩短为 8 秒。
>
> **v1.53 变更记录**：窗口打开加载动画最短显示时间改为 200ms，首帧检测间隔改为 50ms，TextureView 一旦出现非黑内容立即隐藏；窗口移动 / 缩放提示覆盖层背景改为纯白（`@color/white`），提示文字改为标题黑色（`@color/top_bar_black`），避免夜间主题下白字白底不可读。
>
> **v1.52 变更记录**：顶部标题栏 WiFi 未连接 / 无信号时，先绘制完整但变淡的 4 段 WiFi 弧线与圆点，再叠加 X 标记，不再只显示孤立 X。窗口打开第三方应用期间隐藏“猜你喜欢 / 全部应用”占位，改为显示“正在打开中”加载动画：新增 `WaveLoadingView`（参考 CarPhoneExtention 的 SpinKit Wave 5 柱正弦起伏）和深色圆角加载卡片；`AppWindowHostView` 在 `launchApp()` 时进入加载态，等 TextureView 出现首帧内容（或 5 秒超时）后再隐藏，兼容启动路径同样保持加载态。已在 DMG-W00（Android 12）平板验证断网 WiFi 图标和窗口加载态。
>
> **v1.51 变更记录**：MySuperServer 改为 root 环境固定常驻。APP 不再依赖 `127.0.0.1:5555` 的本地 ADB 推 Jar / 启动 `app_process`；首次启动时由 APP 通过固定内容的 `su` 命令把 `res/raw/superserver.jar`、看护脚本和开机脚本部署到 `/data/adb/mycardesk` 与 `/data/adb/service.d`，之后由看护循环和开机 service.d 保证 `MySuperServer` 以 uid=0 常驻，进程退出自动重启。`AppWindowHostView` 创建虚拟屏时显式传入 `DisplayFlagHelper.getDisplayFlagForRoot()`；UserService 仅在 root/system 身份接受 `FLAG_SECURE`、`FLAG_TRUSTED` 等特权 flag，shell 环境自动降级。已在 Android 15 + Magisk 设备验证：虚拟屏 owner 为 uid 0，DisplayInfo 带 `FLAG_SECURE / FLAG_TRUSTED`，`FLAG_SECURE` 测试 Activity 可在窗口内正常显示与触控。旧 ADB 启动路径仅作为非 root 调试设备的降级保留。
>
> **v1.50 变更记录**：空窗口的“猜你喜欢”只在最后一个固定窗口展示，其余新窗口仅显示“点击从应用列表启动”提示；“猜你喜欢”列表按容器实际可用宽度均分 item，保证所有应用完整显示。窗口支持随应用自动横竖屏：`AppWindowHostView` 通过 `DisplayManager.DisplayListener` 监听虚拟屏变化，用 `Display.getRealMetrics()` 判断当前宽高方向；横屏时窗口高度保持竖屏高度不变，宽度按竖屏宽高比例倒置计算（`availableHeight² / portraitWidth`，不是固定 16:9），虚拟屏随卡片 resize，触控坐标直接生效；应用恢复竖屏后窗口自动还原。
>
> **v1.49 变更记录**：新增独立 `:superserver` 模块，构建产物 `superserver.jar` 由 APP 通过 `127.0.0.1:5555` 的本地 ADB 推送到 `/data/local/tmp`，再由 `app_process` 启动名为 `MySuperServer` 的进程；启动前先通过 `pidof` / `ps` 判断进程是否已存在，已存在则不重复启动。服务端通过导出的 `ContentProvider`（`${applicationId}.binder`）周期性回传 `IMySuperServer` Binder，APP 侧新增 `ShizukuBinderWrapper` 与 `SystemServiceHelper`，可把系统服务 Binder 包装后经 MySuperServer 以 shell/root 身份转发事务（`TRANSACT_PROXY = 1000`）。同时参考 Shizuku UserService 增加 `IMyUserService`：APP APK 中定义 UserService 实现，MySuperServer 进程调用 `UserService.create` 加载并实例化该实现，把 Binder 返回 APP；APP 通过 UserService 直接使用 shell 权限执行 `execShell`、`startActivity` 和在 shell 进程创建 VirtualDisplay。`AppWindowHostView` 已改为只保存 superServer 返回的 displayId，VirtualDisplay 的创建、resize、切换 Surface 和销毁全部通过 UserService 完成，APP 进程不再调用 `DisplayManager.createVirtualDisplay`。
>
> **v1.48 变更记录**：设置页账号区域将“退出登录”改为“账号管理”，点击后弹窗展示头像、昵称、会员有效期和会员二维码，底部提供“退出登录”与“注销账号”两个操作；新增 `/cardesk/car/deleteAccount` 接口，服务端将 `car_user_info.state` 置为 2（注销）并删除当前 token，APP 注销成功后清理本地登录态与会员缓存。
>
> **v1.47 变更记录**：Dock 首页按钮图标由小汽车改为 `ic_home` 首页图标；WiFi 信号图标绘制范围调整为铺满图标区域，与蓝牙图标保持相同高度；WiFi 连接判断兼容 VPN / 默认网络不是 WiFi 的场景，改用 `WifiInfo` 的 `networkId` / `supplicantState` 作为补充判断。
>
> **v1.46 变更记录**：底部操作栏最右侧新增小汽车按钮，点击通过 `ACTION_MAIN + CATEGORY_HOME` 返回平板系统桌面；顶部 GPS / SIM 信号无信号时改为中央 X 标记；新增 `WifiSignalView`，WiFi 图标按 4 段弧线显示当前 WiFi 信号强度（RSSI 换算），未连接时显示 X；SIM 信号继续显示当前默认 SIM 信号强度。
>
> **v1.45 变更记录**：`MainActivity` 屏蔽返回键（应用抽屉打开时仅关闭抽屉），并拦截 Home / 最近任务离开：普通 Home 操作会将桌面任务重新拉回前台；从桌面主动打开设置页、系统设置或把窗口应用投到主屏时通过 `startActivity` 放行，虚拟副屏启动应用不触发放行。
>
> **v1.44 变更记录**：Dock 歌词改为按播放进度同步。在线歌词与媒体元数据歌词统一解析 LRC 时间标签（支持一行多时间标签），`MediaState` 增加播放位置 / 时长 / 播放速度快照；歌词轮播不再使用固定 4 秒定时器，而是每 250ms 根据 `position + 已播放时长` 二分查找当前歌词行，暂停 / 拖动进度 / 切歌后保持正确同步。
>
> **v1.43 变更记录**：重构首页 `MainActivity`，按模块拆分 UI 管理类：`TopBarUiManager`（标题栏）、`WindowUiManager`（窗口区域）、`ActionBarUiManager`（底部操作栏），并新增 `AppDrawerController` / `GlassBackdropController` 负责应用抽屉与磨砂底图。所有周期任务（时间、连接状态、性能、电量、GPS、天气、红绿灯、车速、歌词轮播、视频背景刷新）统一由 `DesktopMonitorManager` 在单一 `HandlerThread` 中调度，通过接口回调主线程刷新 UI；`MainActivity` 只保留生命周期、权限、模块装配与回调分发。
>
> **v1.43 变更记录**：APP 端网络层新增统一登录失效拦截器 `TokenInvalidInterceptor`，业务接口返回 `code=1001` 时自动清理本地登录态并通过全局弹窗引导用户重新登录；登录态变化通过 EventBus 通知设置页即时刷新。
>
> **v1.42 变更记录**：车机服务端按 `sql/cardesk_create.sql` 重建数据层并清理历史接口，仅保留 5 个新接口：`/car/getConfigByKey`、`/car/login`、`/car/getMemberInfo`、`/car/logout`、`/car/activeTraffic`。APP 端登录、会员状态、配置、退出登录、红绿灯激活全部改为对接上述接口；`car_user_info` 字段同步为 `pay_status` 等新结构。扫码登录旧 ticket 接口随历史服务一起移除，当前以微信客户端授权登录为准。
>
> **v1.41 变更记录**：首页顶部标题栏右侧新增手机状态栏风格电量指示：横向电池外框 + 内部电量进度条 + 居中数字（0–100）。浅色风格使用白色电池进度与灰色数字，深色风格使用黑色电池进度与灰色数字；电量随系统状态每 2 秒刷新。
>
> **v1.40 变更记录**：修复 Dock 歌词不显示问题。优先使用媒体元数据中的歌词；没有歌词时按歌曲名 / 歌手通过网易云音乐公开接口搜索并拉取 LRC 歌词，解析后按行轮播。
>
> **v1.39 变更记录**：Dock 快捷启动 APP 改为横向 `RecyclerView` 展示，使用统一圆角图标，仍固定 5 个且只显示图标。
>
> **v1.38 变更记录**：Dock 最右侧恢复 CPU、内存、温度三个仪表，并在其左侧增加分隔线；音乐播放模块改为 weight 填充 Logo、菜单、5 个快捷启动 APP 与性能区之间的剩余空间。
>
> **v1.37 变更记录**：Dock 从左到右调整为：APP Logo（点击进入设置）、应用菜单按钮（点击打开应用选择）、固定 5 个快捷启动 APP（仅图标，设置页配置；未配置时默认使用已安装的第三方 APP）、分隔线、音乐播放、内存 / 温度仪表。设置页快捷启动槽位由 3 个改为固定 5 个。窗口空态标题改为“猜你想要”，并隐藏“全部应用”入口。
>
> **v1.36 变更记录**：底部操作栏默认高度调整为 65dp；移除蓝牙 / WiFi / 音量模块和收起 / 隐藏按钮；设置页新增 Dock 背景颜色、透明度、图标按钮背景色与图标颜色设置，默认深色背景、70% 透明度。
>
> **v1.35 变更记录**：标题栏默认高度调整为 30dp，可设置范围调整为 20–45dp。
>
> **v1.34 变更记录**：标题栏颜色风格进一步明确：浅色风格主文字与信号格进度条为白色，第二文字 / 未连接状态及信号格未填充背景为 60% 白色；深色风格主文字与信号格进度条为黑色，第二文字 / 未连接状态及信号格未填充背景为 60% 黑色。
>
> **v1.33 变更记录**：标题栏颜色风格调整为：浅色风格使用白色主色，深色风格使用黑色主色；默认使用浅色风格。隐藏标题栏后，窗口顶部保留 8dp 间距。标题栏背景透明度默认 25%。
>
> **v1.32 变更记录**：统一标题栏状态配色：已连接 WiFi、蓝牙、GPS、通讯信号及信号柱使用标题栏主色；未连接 / 无服务使用灰色；GPS 弱信号或不可用保持红色。自动颜色模式根据应用主题与标题栏自定义背景色计算明暗。
>
> **v1.31 变更记录**：设置页导航与内容顺序调整为：账号、接单助手、快捷启动、桌面与副屏、外观、标题栏、底部操作栏、关于。标题栏设置新增字体 / 图标颜色风格（自动、深色、浅色）、背景颜色和背景透明度；默认无背景色。手动选择深色 / 浅色时覆盖自动适配。
>
> **v1.30 变更记录**：顶部标题栏取消背景色，改为透明覆盖在桌面背景上，并根据标题栏区域的平均背景亮度自动切换深色 / 浅色文字与图标；GPS / 通讯信号改为 5 格强度柱，并新增“GPS”“网络”标签提示。设置页新增“标题栏”设置项，支持显示 / 隐藏标题栏、调整标题栏高度（30–64dp），标题栏内文字和图标随高度自动缩放。
>
> **v1.29 变更记录**：首页顶部新增手机状态栏风格标题栏：左侧按顺序显示时间、日期、天气，右侧显示 WiFi、蓝牙、GPS（含信号强度）和通讯信号；标题栏高 40dp、紧贴屏幕顶部，使用 GlassView 磨玻璃背景 + 深色状态栏遮罩。WiFi / 蓝牙已连接为主题色、未连接为灰色并支持点击跳转设置；GPS 正常为主题色，信号弱或不可用为红色；通讯信号按手机信号强度显示。原 Dock 中的天气与时钟模块移除。图片加载接入 Glide，设置页微信头像、默认 APP 图标及后续远程图片统一通过 Glide 加载。
>
> **v1.28 变更记录**：设置页账号区登录后显示微信头像；无头像链接或加载失败时回退显示 APP 图标。APP 主按钮统一使用深色主题色 `common_main_btn_bg`（日间 `#6C5CE7` / 夜间 `#7A69F2`），包含登录、设置页操作、弹窗确认、反馈、会员购买等主按钮；危险操作与中性按钮保持原有语义色。
>
> **v1.27 变更记录**：设置页账号区新增会员中心：登录后显示会员有效期、会员二维码入口、购买/续费会员入口，并保留退出登录。会员状态通过 `cardesk/mycar/checkMyCarOrder` 获取并本地缓存；购买页参考 `CarPhoneExtention` 的 `dialog_pay`，支持价格档位选择、支付宝/微信支付、用户协议与购买协议确认、支付成功后刷新会员时间。新增 `com.sven.cardesk.member` 模块、ZXing 二维码生成和支付宝 SDK 依赖。
>
> **v1.26 变更记录**：统一采用 CarDesk 命名。`CarDeskServer` 的 Java 包名、MyBatis 映射目录、Spring 上下文路径由 `yunphone` 改为 `cardesk`（上下文路径 `/cardesk/`）；`CarDesktopApp` 与本文档中的接口地址同步改为 `cardesk/...`。历史部署环境如需兼容旧地址，应在网关层做 `/yunphone/*` 到 `/cardesk/*` 的转发。
>
> **v1.25 变更记录**：新增隐私初始化全局准则——所有第三方 SDK / 插件必须在用户于隐私弹窗点击“同意”后才能初始化；统一入口为 `core/AppInitializer` 与 `core/privacy/PrivacyConsent`，`MyApplication` 只保留与隐私无关的基础初始化。同时补充 release R8 混淆规则。
>
> **v1.24 变更记录**：MyCarDesk 不再注册 `HOME`，不再覆盖 / 替换系统 Launcher，仅作为 platform 签名的特权系统应用运行。按 Home 键进入系统桌面；再次打开 MyCarDesk 时复用原任务栈，窗口与第三方应用页面保持不变。本文档中早期“默认 HOME / 覆盖 Launcher3 / Home 回到 MyCarDesk”的表述均已失效，以本变更记录为准。

---

## 1. 项目定位

MyCarDesk 是一款运行在车机上的桌面型系统应用，负责把第三方应用及其系统页面调度到副屏显示；它不是系统 Launcher，不接管 Home 键。

它不是系统 Launcher，但仍承担以下职责：

1. 车机主屏桌面：顶部标题栏（天气 / 时间）、三个应用窗口、底部 Dock、应用抽屉、媒体等信息区。
2. 副屏应用容器：选择、启动、切换第三方应用，并保证应用的所有页面固定在副屏。
3. 多屏任务路由器：把从副屏触发的拨号、通话、设置、权限弹窗等系统页面也留在副屏。
4. 系统级窗口策略控制者：在具备系统签名 / priv-app 权限的前提下，处理 `FLAG_SECURE` 页面在副屏的显示与触控。

---

## 2. 五条核心需求（不可偏离）

### R1. 车机桌面 APP

- 必须支持平板 / 车机横竖屏切换，支持开机自启、无状态栏 / 导航栏干扰；按 Home 键进入系统桌面，不接管 HOME。
- 主界面采用 3–5 个 RecyclerView 窗口卡片，每个窗口通过独立虚拟副屏显示一个第三方 APP 的内容，底部 Dock。
- 窗口始终横向并列，单窗宽高比按 1080:1920，窗口间总间隙 10dp。窗口可以延伸到屏幕外；在窗口区域三指左右滑动可翻页，窗口跟随手指实时移动，松手后自动吸附到相邻窗口。
- 窗口内 APP 画面必须完整显示所有内容，禁止横向/纵向拉伸、禁止裁剪、禁止整体缩放；同时画面要正常填满窗口内容区。窗口宽度变化时，虚拟屏和 APP 必须按新尺寸重新布局（resize/reflow），不支持 resize 的 APP 由系统重新配置或重建，不得用缩放/裁剪兜底。
- 拖动窗口宽度期间不 resize 虚拟屏、不重排 APP，只隐藏 APP 画面并显示调整提示；松手后一次性 resize 虚拟屏，再重新显示 APP 画面，避免拖动过程中反复重配置导致卡顿。
- 窗口之间通过 ItemDecoration 绘制指示条，长按后拖动调整尺寸；窗口宽度按 APP 包名持久化，关闭后重新打开仍使用上次宽度。
- 窗口最多保留一个空窗口；已成功启动应用的窗口正常显示，其余空白槽位隐藏。
- 每个窗口有独立的应用虚拟副屏；空态显示“选择应用”，点击打开应用抽屉并指定目标窗口。
- 提供应用抽屉，可浏览、搜索、启动本机应用，启动目标为最近选中 / 空闲的窗口。
- 提供总设置页：更换桌面背景（图片 / GIF / 视频）、护眼模式（遮罩强度、日出 / 日落定时切换）；主题固定为深色模式。
- 支持日间 / 夜间模式、大字体、大触控目标，适合车内使用。
- 首版允许部分数据源使用模拟数据或可插拔 Provider，但 UI 结构、交互和状态管理必须完整。

### R2. 具有系统权限的 APP

- 以系统应用方式交付：platform 签名，安装到 `/system/priv-app/`。
- 使用系统权限 / 系统 API 完成多屏启动、任务移动、窗口策略、应用列表等能力。
- 必须提供 `dev` 与 `system` 两种构建形态：
  - `dev`：普通调试签名，可在模拟器 / 普通设备运行，非系统能力降级并明确提示。
  - `system`：platform 签名，启用完整系统能力。
- 所有系统权限必须有明确用途，禁止申请无关的危险权限；不得通过 root shell 或 `su` 绕过系统 API。
- 需要提供 privapp-permissions 白名单、系统签名配置和安装说明。

### R3. 副屏承载第三方 APP 与系统页面

- 用户从桌面 / 应用抽屉启动第三方 APP 时，该 APP 必须在副屏打开。
- 第三方 APP 的**所有 Activity / 所有页面**都必须固定在副屏，包括：
  - 应用内部新开的 Activity
  - 新任务（`FLAG_ACTIVITY_NEW_TASK`）
  - WebView、视频、游戏、文件选择、分享面板、浏览器自定义页等
  - 应用被系统重新拉起、从最近任务恢复、崩溃重启后的页面
- 副屏上触发拨号、通话、联系人、设置、权限授权等系统页面时，这些页面也必须显示在副屏。
- 第三方页面不得“泄漏”到主屏；主屏只保留 MyCarDesk 桌面与必须留在主屏的系统 UI。
- 副屏断开 / 重连时，不得把第三方应用静默迁移到主屏；应暂停副屏会话并在重连后恢复。
- 副屏上返回、Home、最近任务的行为必须可预期；Home 应回到副屏宿主 / 桌面，而不是主屏 SystemUI。

> 重要架构结论：仅靠一个系统签名 APP，无法拦截其他应用和系统服务发起的、未携带 `ActivityOptions` 的 Activity 启动请求。若要 100% 满足“第三方 APP 所有页面 + 系统页面都固定在副屏”，必须配合定制 ROM 的 framework 路由能力（见第 5 节）。不允许把“大多数情况下可用”当作 R3 已完成。

### R4. FLAG_SECURE 页面在副屏正常显示与触控

- 第三方 APP 设置 `WindowManager.LayoutParams.FLAG_SECURE` 的页面，在副屏必须正常可见、可点击、可滚动、可输入。
- 不得因为 `FLAG_SECURE` 导致副屏出现黑屏、黑块、无法点击或输入法不可用。
- 必须区分“显示 / 触控”和“截屏 / 录屏”：
  - 本需求要求副屏正常显示和触控，不要求绕过 `FLAG_SECURE` 的截屏保护。
  - 如果产品额外要求录屏 / 投屏包含安全内容，必须单独安全评审，并且只允许在受控副屏上通过系统权限实现。
- 优先使用物理副屏直出方案：物理显示输出本身不是屏幕捕获，`FLAG_SECURE` 页面可正常显示，触控由系统按 display 分发。
- 如果副屏是虚拟屏 / 镜像 / 投屏链路，必须使用安全虚拟显示或系统级安全捕获能力，不能使用普通 `VirtualDisplay` + 普通截屏，否则安全页面必然黑屏。
- 禁止全局关闭 `FLAG_SECURE` 或降低主屏安全性；任何例外必须限定在指定副屏并记录。

### R5. 风格与交互借鉴氢桌面

- 借鉴氢桌面的布局层级、卡片语言、色彩、留白、动效节奏和交互逻辑，但**不得复制**其商标、图标、字体、图片、代码等受版权保护的资源。
- 视觉参考 `氢桌面APP_1.png`，核心特征：
  - 横向三窗口布局：三个窗口分别承载一个第三方 APP 的虚拟副屏内容。
  - 大圆角浅色卡片、暖灰背景、红色 / 橙色强调色。
  - 每个窗口顶部中央有悬浮三点手柄，可拖动 / 点击弹窗；窗口之间有可拖动的宽度分隔条。
  - 顶部标题栏：手机状态栏风格，单行显示时间、日期、天气、WiFi、蓝牙、GPS 与通讯信号。
  - 底部 Dock：快捷控制按钮、当前媒体、信号 / Wi-Fi。
  - 大字号、强对比、信息密度适中，适合车机远距离阅读。
  - 设置页沿用同一套卡片、圆角、色板和透明遮罩，不另起一套视觉。
- 所有图标、插画、字体必须使用自有素材、系统素材或明确可商用的资源。
- 交互需适配触屏，并预留旋钮 / 方向键 / 方向盘按键操作能力。

---

## 3. 运行环境与前提假设

- 设备为定制 Android 车机；当前主界面通过三个应用窗口承载三个虚拟副屏。
- 物理副屏（HDMI / DSI / 车机内部第二路显示）作为可选兼容路径，显示 ID 不固定，禁止硬编码 `displayId = 1`。
- 设备允许安装 platform 签名应用，或项目直接编入 Android 源码作为 privileged system app；触控注入依赖 `INJECT_EVENTS`。
- 系统版本以 Android 12+ 为主要目标，向下兼容到 `minSdk 29`；不同版本的能力差异必须封装并降级。
- 设备可能没有 Google 服务；不得强依赖 GMS。
- 可能没有网络；天气、地图、在线媒体必须可降级或使用本地 / 系统数据。
- 定制 ROM 可提供 framework 路由补丁或系统服务；若无法提供，R3 只能做到 best-effort，必须在交付说明中明确，不得静默降级。
- 开发调试可以使用模拟器多显示器、`adb shell am start --display`、外接显示器等方式，但最终验收必须在真实车机双屏上完成。

---

## 4. 技术栈与工程结构

### 4.1 技术栈

- Kotlin 2.x
- Android View 体系：XML Layout + ViewBinding（**禁止使用 Jetpack Compose**）
- AndroidX AppCompat / Material Components / RecyclerView / Lifecycle
- Kotlin Coroutines + Flow
- SharedPreferences（主题、背景 URI、窗口宽度比例、每个 APP 的窗口宽度缓存、每个窗口的应用包名）
- 依赖注入优先使用轻量手动注入或 Hilt；引入新依赖前必须评估包体、系统兼容性和维护成本
- 媒体：`MediaSessionManager` / `MediaController`（按需）
- 背景：`ImageView` + `ImageDecoder` / `AnimatedImageDrawable`（图片、GIF），`VideoBackgroundView`（`TextureView` + `MediaPlayer`，center-crop）
- 副屏窗口：`AppWindowHostView`（`VirtualDisplay` + `TextureView` + 触控注入）
- Dock 系统控制：Bluetooth / WiFi / 音量 / CPU / 内存 / 温度
- 网络：Retrofit + Gson + Open-Meteo（免费开源天气 API）；服务端语音 AI 实时信息使用 Open-Meteo 天气 + 模型厂商内置联网搜索
- 工具类：`Utils.init(this)` 在 `MyApplication` 初始化；所有代码中的 dp/px 转换统一使用 `DisplayUtils`
- 图片：优先系统 Drawable + 轻量缓存；如需 Coil 再引入
- 测试：JUnit、AndroidX Test、Espresso

现有工程是单 `:app` 模块、XML + ViewBinding 工程。代码必须按下面的逻辑分层组织，避免所有逻辑堆在 `MainActivity`：

```text
com.sven.cardesk
├── MyApplication.kt             # Application：Utils.init / 主题 / hidden API
├── MainActivity.kt                 # 主屏桌面 / HOME
├── SettingsActivity.kt             # 总设置页
├── SecondaryLauncherActivity.kt    # 副屏宿主
├── BootReceiver.kt                 # 开机启动
├── account
│   ├── LoginActivity.kt            # 微信客户端 / 扫码登录
│   ├── LoginQrActivity.kt          # 扫码登录
│   ├── LoginRepository.kt          # ticket / login 接口
│   └── LoginStore.kt               # 登录态
├── wxapi
│   └── WXEntryActivity.kt          # 微信授权回调
├── core
│   ├── background                  # 图片 / GIF / 视频背景
│   ├── display                     # 显示器发现、副屏启动、窗口宽度
│   ├── location                    # 当前经纬度（LocationManager）
│   ├── weather                     # Retrofit + Open-Meteo
│   ├── routing                     # 副屏路由抽象、framework bridge（规划）
│   ├── system                      # 系统权限、隐藏 API 网关（规划）
│   └── theme                       # AppCompat 深浅主题
├── utils
│   ├── Utils.java                  # 全局 Context 初始化
│   └── DisplayUtils.java           # dp/px/sp 转换（所有代码必须使用）
├── data
│   ├── AppInfo.kt
│   ├── AppRepository.kt
│   ├── AppAdapter.kt
│   └── DesktopPreferences.kt       # SharedPreferences
├── adb
│   ├── AdbConnection.java          # 非 root 调试降级：本地 ADB Host（127.0.0.1:5555）
│   ├── AdbCrypto.java              # RSA key / 认证
│   ├── AdbStream.java
│   └── Push.java                   # 推送 superserver.jar（仅降级路径）
├── superserver
│   ├── RootShell.kt                # 固定内容 su 封装（部署 / 看护命令）
│   ├── RootSuperServerManager.kt   # 部署 Jar、看护脚本、service.d、版本同步
│   ├── MySuperServerClient.kt      # root 常驻优先 + Binder 接收 + ADB 降级
│   ├── MySuperServerBinderProvider.kt
│   ├── ShizukuBinderWrapper.java
│   ├── SystemServiceHelper.java
│   └── SuperServerApi.kt
├── widget
│   ├── WindowBoardView.kt          # RecyclerView 窗口、拖拽排序、ItemDecoration 调宽
│   ├── ResizeHandle.kt             # 分隔条手柄
│   ├── AppWindowHostView.kt        # 虚拟副屏 + 应用窗口 + 触控注入
│   ├── VideoBackgroundView.kt      # 视频背景 center-crop
│   └── CylinderGaugeView.kt        # CPU / 内存 / 温度圆柱仪表
├── system
│   ├── Android.bp                  # Android 源码集成（privileged system app）
│   ├── privapp-permissions-mycardesk.xml
│   └── default-permissions-mycardesk.xml
└── res
    ├── layout                      # Activity / 窗口 / Dock 模块 / 列表项
    ├── drawable                    # 矢量图标、背景 shape
    ├── values                      # 颜色、主题、字符串
    └── values-night                # 深色主题覆盖
```

独立 `:superserver` 模块（构建产物作为 `app/src/main/res/raw/superserver.jar`）：

```text
superserver/
├── build.gradle.kts
├── proguard-rules.pro
└── src/main
    ├── AndroidManifest.xml
    ├── aidl/com/sven/cardesk/superserver/IMySuperServer.aidl
    └── java/com/sven/cardesk/superserver
        ├── MySuperServer.java          # app_process 入口
        ├── RemoteBinderSender.java     # 进程监听 + 按需发送 Binder
        ├── MySuperServerService.java   # IMySuperServer / TRANSACT_PROXY
        └── SuperServerConstants.java
```

首页 UI 已拆分为 `ui/main` 下的 `TopBarUiManager`（标题栏）、`WindowUiManager`（窗口区域）、`ActionBarUiManager`（底部操作栏），应用抽屉与磨砂底图分别由 `AppDrawerController` / `GlassBackdropController` 负责；所有周期任务统一由 `DesktopMonitorManager` 在单一 `HandlerThread` 中调度并通过接口回调主线程。

### 4.2 构建形态

- `dev`：
  - 普通 debug 签名。
  - 不依赖 platform 签名。
  - 系统 API 不可用时使用降级实现，并在 UI / 日志中标记。
- `system`：
  - platform 签名。
  - 安装到 `/system/priv-app/MyCarDesk/`。
  - 启用 `com.sven.cardesk.system` 相关系统能力。
  - 提供 `privapp-permissions-mycardesk.xml`。
- 禁止把 keystore、密码、平台密钥提交到仓库；使用 `keystore.properties` / 环境变量，并加入 `.gitignore`。
- R8 / ProGuard：release 开启 R8，规则统一放在 `app/proguard-rules.pro`，覆盖 Gson / Retrofit / OkHttp / 微信 / Bugly / 友盟 / ML Kit / JavaMail / EventBus / Fragment / 自定义 View / 系统组件。基础规则使用 `proguard-android.txt` 并 `-dontoptimize`，避免字节码优化引发平台兼容问题；隐藏 API / 系统服务反射调用的是 framework 类，不需要额外 keep 应用类。
- 所有 Kotlin `data class` 数据模型必须继承 `com.sven.cardesk.data.BaseBean`；R8 使用 `-keep class * extends com.sven.cardesk.data.BaseBean { *; }` 统一保留类、字段和构造器，新增数据模型不得绕过该基类。

---

## 5. 副屏与任务路由设计（核心）

### 5.1 显示器发现与选择

- 通过 `DisplayManager.getDisplays()` 枚举显示器，排除 `Display.DEFAULT_DISPLAY`。
- 选择规则：
  1. 用户在设置中指定的显示器（按 `Display.uniqueId` / 名称持久化）。
  2. 无指定时选择第一个有效、处于 `STATE_ON`、非默认的显示器。
  3. 不硬编码显示 ID。
- 监听 `DisplayManager.registerDisplayListener()`：
  - `onDisplayAdded`：初始化副屏宿主。
  - `onDisplayRemoved`：暂停副屏会话，记录状态，不迁移应用到主屏。
  - `onDisplayChanged`：处理分辨率、密度、旋转、HDR 等变化。
- 使用 `createDisplayContext(display)` 获取副屏上下文；副屏 UI 必须在该 Context 下创建。
- 将显示器发现封装为 `SecondaryDisplayRepository`，对外暴露 `StateFlow<DisplayState>`。

### 5.2 副屏宿主

- 提供独立的 `SecondaryLauncherActivity`（名称可调整）：
  - `launchMode="singleTask"`
  - `excludeFromRecents="true"`
  - `resizeableActivity="true"`
  - 跟随所在屏幕方向，沉浸式、保持亮屏（按产品策略）
  - 作为副屏的“空态 / 应用退出后的落点”
- 启动副屏宿主时使用：

```kotlin
val options = ActivityOptions.makeBasic()
    .setLaunchDisplayId(secondaryDisplayId)
context.startActivity(intent, options.toBundle())
```

- 在 API 30+ 且系统 API 可用时，优先同时指定副屏的 RootTaskDisplayArea，确保任务落在正确的 DisplayArea：

```kotlin
// 通过系统 API / 受控隐藏 API 获取，集中封装在 core/routing 中
options.setLaunchTaskDisplayArea(secondaryTaskDisplayArea)
```

- 副屏宿主负责：
  - 展示副屏空态 / 应用启动 loading
  - 监听副屏任务变化
  - 应用退出后回到副屏宿主
  - 副屏断开时显示断开提示（若副屏仍可输出）
  - 记录当前前台应用，供主屏 Dock / 状态展示

### 5.3 第三方应用启动（物理副屏路径）

> 当前主界面使用 3–5 个 RecyclerView 窗口和 5.8 的虚拟副屏方案；本节保留物理副屏启动、任务移动和路由的通用要求。

- 应用列表来源：
  - `PackageManager.queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER)`
  - 只展示有启动入口的应用，按包名去重、按名称排序
  - 过滤自身；使用 `QUERY_ALL_PACKAGES`（系统应用 / 车机场景）确保可见性
- 启动流程统一走 `core/display/SecondaryDisplayManager`：

```kotlin
val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
    ?: return LaunchResult.NoLaunchIntent
launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
val options = ActivityOptions.makeBasic()
    .setLaunchDisplayId(display.displayId)
    .setLaunchBounds(SecondaryDisplayManager.boundsFor(context, display, widthRatio))
context.startActivity(launchIntent, options.toBundle())
```

- 宽度联动：
  - `widthRatio` 来自 `DesktopPreferences.secondaryWidthRatio`，默认与右侧副屏窗口卡片宽度一致。
  - 松手拖动分隔条或调整设置页 SeekBar 后，下一次启动使用新 bounds。
  - 运行中的任务通过 `ActivityTaskManager` 隐藏 API 尝试实时 resize；该能力依 ROM 而异，失败只记录日志。
- 额外处理：
  - 应用已在主屏任务栈中存在时，先移动到副屏（系统隐藏 API / framework bridge），或使用 `FLAG_ACTIVITY_CLEAR_TASK` 重建；不得直接复用主屏任务。
  - 应用不支持副屏尺寸时，使用 letterbox / 兼容模式；不得强行拉伸到不可用。
  - 启动失败、副屏未连接、应用被禁用时，给出明确 UI 反馈。
  - debug 构建允许把应用降级到主屏启动，并明确提示；release 构建不得把第三方应用启动到主屏。
  - 禁止把 `Intent` 直接暴露给外部调用；应用启动入口只允许桌面内部使用。

### 5.4 “所有页面固定副屏”的路由保证

这是 R3 最关键、也是仅靠 APP 无法完全保证的部分。必须实现分层方案：

#### 方案 A：framework 路由（推荐，唯一可 100% 满足 R3）

- 在定制 ROM 的 `system_server` / WindowManager 侧增加显示路由策略：
  - 在 `ActivityStarter` / `ActivityTaskSupervisor` 启动 Activity 前解析目标 display。
  - 规则优先级：
    1. 目标任务已在副屏 → 强制留在副屏。
    2. 调用方 / 来源任务在副屏 → 新页面留在副屏。
    3. 目标包在“副屏应用策略”中 → 路由到副屏。
    4. 系统页面（拨号、通话、设置、权限、分享、文件选择等）由副屏触发 → 路由到副屏。
    5. 其余页面留在主屏。
  - 对 `FLAG_ACTIVITY_NEW_TASK`、`singleTask`、`singleInstance`、`documentLaunchMode` 等启动模式都要覆盖。
  - 提供 Binder 服务或系统设置项，让 APP 配置：
    - 副屏 display ID
    - 路由开关
    - 包名白名单 / 黑名单
    - 系统页面路由策略
  - 禁止把 SystemUI、Keyguard、崩溃对话框等必须主屏显示的窗口误路由。
- APP 侧通过 `core/routing/DisplayRouter` 接口调用该系统服务：

```kotlin
interface DisplayRouter {
    fun setTargetDisplay(displayId: Int)
    fun routePackage(packageName: String, displayId: Int)
    fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean
    fun currentRoutePolicy(): RoutePolicy
}
```

- 实现：
  - `FrameworkDisplayRouter`：绑定系统服务；system 构建使用。
  - `ActivityOptionsDisplayRouter`：仅使用公开 / 受控 API 的降级实现；dev 构建或 framework 不可用时使用，并明确标记“不能保证所有页面”。

#### 方案 B：系统 APP + 隐藏 API（降级，不满足 100%）

- 仅对 MyCarDesk 自己发起的启动使用 `ActivityOptions.setLaunchDisplayId`。
- 通过 `ActivityTaskManager` 隐藏 API 移动任务、查询任务栈。
- 对应用内部启动，依赖 Android 的“子 Activity 继承任务 display”行为；对系统服务发起的页面无法保证。
- 该方案可作为开发阶段过渡，但验收 R3 时必须切换到方案 A，或由产品明确接受限制。

#### 方案 C：虚拟屏 / 镜像（不推荐作为主方案）

- 仅在没有物理副屏或必须录屏 / 投屏时考虑。
- 普通 `VirtualDisplay` 会导致 `FLAG_SECURE` 黑屏，且输入注入、性能、兼容性风险高。
- 如必须使用，见第 6 节的安全显示方案。

### 5.5 系统页面路由

必须覆盖以下由副屏触发的系统页面：

- 拨号盘、联系人选择、通话中页面（InCallUI）
- 设置页面（应用详情、权限设置、显示设置等）
- 运行时权限授权弹窗、权限管理页面
- 分享面板 / ResolverActivity / 文件选择器
- 应用安装器、卸载确认、系统错误 / ANR 对话框（按产品策略）
- 输入法窗口（IME）：在副屏输入框上必须正常弹出，并跟随副屏
- 自动填充、文本选择、复制粘贴浮层

实现要点：

- 从副屏启动 `ACTION_DIAL` / `ACTION_CALL` / `ACTION_VIEW` 等 Intent 时，主动携带副屏 `ActivityOptions`。
- 对没有携带 display 的系统启动，由 framework 路由策略根据调用方 display / 来源任务 / 包名 / Intent 类型判断。
- 来电等没有明确副屏来源的系统页面：
  - 默认策略需产品确认（主屏 / 副屏）。
  - 建议车机场景下通话页面固定副屏，避免主屏驾驶信息被遮挡；但必须可配置。
- SystemUI 级窗口（状态栏、通知栏、音量条、电源菜单、最近任务）不属于首版“系统页面”范围；如需副屏显示，需定制 SystemUI，单独排期。
- IME 必须在副屏可用；如果系统 IME 不支持副屏，需在 framework / InputMethodManager 侧修复，不得用自绘键盘冒充全部输入。

### 5.6 返回、Home、最近任务

- 返回：由当前副屏前台应用处理；应用退出后回到副屏宿主。
- Home：在副屏按 Home 应回到副屏宿主 / 副屏桌面，而不是主屏 Launcher。
  - 优先通过 framework 路由 / 任务栈策略实现。
  - 如只能做到 best-effort，必须记录为已知限制。
- 最近任务：首版可以不做副屏最近任务 UI；如果实现，只展示副屏任务，不得把主屏任务混入。
- 禁止第三方应用通过拖拽 / 分屏 / 自由窗口移动到主屏；副屏任务必须锁定在副屏。
- 应用崩溃、ANR、强制停止后重新启动时，仍按路由策略回到副屏。

### 5.7 副屏热插拔与会话恢复

- 副屏移除：
  - 标记副屏会话为 `Disconnected`。
  - 不把第三方应用迁移到主屏。
  - 主屏显示“副屏已断开”状态。
  - 保留当前应用包名、任务信息和桌面状态。
- 副屏重新连接：
  - 重新创建副屏宿主。
  - 恢复上次应用（按产品策略，可配置为自动恢复或回到副屏桌面）。
  - 重新应用路由策略。
- 分辨率 / 密度变化：
  - 重建副屏 UI，使用 `DisplayContext` 的资源配置。
  - 不缓存旧尺寸下的布局常量。

### 5.8 3–5 个窗口 = RecyclerView + 虚拟副屏（当前实现）

主界面的窗口使用 `WindowBoardView` 中的 `RecyclerView` 承载，每个窗口对应一个应用的虚拟副屏：

- `AppWindowHostView` 内部结构：
  - `TextureView`：显示虚拟副屏输出。
  - `virtualDisplayDisplayId`：只保存 superServer（UserService）返回的 displayId，不再在 APP 进程持有 `VirtualDisplay` 对象。
  - `MediaPlayer` 不参与；虚拟副屏由系统合成，应用通过 `ActivityOptions.setLaunchDisplayId` 启动。
- 创建参数：
  - 输入（虚拟屏）以市场主流手机为基准：高度 **2400** / **450dpi**（`PHONE_PORTRAIT_HEIGHT/DPI`），宽度按窗口宽高比计算（NewDisplayCapture.prepare）：`r ≤ 1` → `2400×r × 2400`，`r > 1` → `2400 × 2400/r`；默认 0.45 → 1080×2400。不读取平板本机宽高 / dpi（见 v2.55）。
  - 拖宽窗口时虚拟屏宽度同步变化并 resize，APP 视口变宽但字号物理尺寸保持稳定；横屏时窗口板切卡片后按新的横屏窗口比例重新计算输入宽高。GL 仍按 contain 映射到窗口。
  - 显示几何按 `NewDisplayCapture` 计算（见 v2.52）：`VideoFilter(displaySize)` + `addOrientation(rotation,false,Orient0)` + `addAngle(0)` → `videoSize / eventTransform`，非 8 倍数时 `round8 + addResize`；`physicalSize` 按 rotation 奇偶取逻辑尺寸或互换 buffer；`displayTransform = inverse(displayFilter(physicalSize, rotation)) × eventTransform`。桌面无视频推流，`maxSize = 0`。
  - GL 渲染器 shader 与 `AffineOpenGLFilter` 一致：`tex_coords = tex_matrix * user_matrix * tex_coords_in`，其中 `user_matrix = displayTransform × 窗口 contain`；ROI 哈希额外套 `displayTransform`。
  - OCR FBO 按“逻辑画面在窗口中的实际显示尺寸”建立，并限制 `OCR_MAX_WIDTH=1280` / `OCR_MAX_HEIGHT=1600`；不用虚拟屏全分辨率，减少读回与 OCR 耗时（见 v2.55）。
  - GL 渲染器合并 `SurfaceTexture` 帧回调，按最大 60fps 渲染，避免视频 / 地图高频出帧时重复 `eglSwapBuffers` 和触发主界面反复重绘；华为 / 荣耀 ROM 的 `OpenGLRenderer: gpu complete is not signaled` 调试日志由启动时的 shell 配置压到 INFO（见 v1.76）。
  - **唯一创建入口**是 MySuperServer 进程中的 `MyUserService.createVirtualDisplay`（`DisplayManagerGlobal + VirtualDisplayConfig`），APP 进程不再调用 `DisplayManager.createVirtualDisplay`。
  - Flags 优先级：
    1. `PUBLIC | SECURE | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL | TRUSTED | ALWAYS_UNLOCKED | OWN_FOCUS`
    2. 去掉 `OWN_FOCUS` / `ALWAYS_UNLOCKED` 的兼容组合
    3. 去 `TRUSTED` 的 `SECURE` 组合
    4. `PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL`
    5. `OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL`
  - trusted/secure flags 需要 shell/root 具备 `ADD_TRUSTED_DISPLAY` / `CAPTURE_SECURE_VIDEO_OUTPUT`；失败时自动尝试下一个兼容组合。
  - 同包任务 watchdog：窗口激活期间每 700ms 检查 display 0 上属于当前应用的 task，使用 `ActivityTaskManager.moveTaskToRootTask` / `moveRootTaskToDisplay` 移回虚拟屏。
  - 限制：其他包的系统弹窗（Resolver / 权限 / 文件选择器等）没有来源 display 信息，仍需 framework 路由；仅靠系统签名 APP 不能 100% 接管。
- 启动应用：
  - 从应用抽屉选择应用后，目标窗口调用 `launchApp(packageName, label)`。
  - 释放旧虚拟屏（清理旧任务）→ 通过 superServer 创建新虚拟屏 → `startActivity` 携带 `setLaunchDisplayId`。
  - 应用的所有 Activity 默认留在该虚拟屏，实现“所有页面固定在窗口内”。
  - 每个窗口保存自己的应用包名，进程重建后恢复。
- 窗口调宽：
  - 拖动分隔条期间 `setResizeDeferred(true)` 只隐藏 APP 画面并显示调整提示；松手后按 CarPhoneExtention prepare 的窗口比例公式重新计算输入宽高（基准高度 2400 / 450dpi），调用 `UserServiceClient.resizeVirtualDisplay()`，APP 视口变宽但字号物理尺寸保持稳定，再按 contain 映射到窗口。
  - 应用会收到配置变化；不同应用对窗口显示区域的适配能力不同，需逐个验证。
- 窗口横竖屏：
  - 应用在窗口内主动切换方向（如抖音视频全屏横屏）时，窗口自动适配为横屏。
  - `AppWindowHostView` 在 `onAttachedToWindow` 注册 `DisplayManager.DisplayListener`，监听虚拟屏的 `onDisplayChanged`；变化后延迟 50ms 合并回调，通过 SuperServer 读取该 display 的 `logicalWidth / logicalHeight / rotation`。
  - 应用在窗口内切换方向时，虚拟屏 `ROTATES_WITH_CONTENT` 的逻辑宽高随之互换；`WindowDisplayController` 通过 `DisplayManager.DisplayListener` + `UserServiceClient.getDisplayInfo()` 读取逻辑宽高（50ms 合并、800ms 冷却），每次变化都重建 `physicalSize / videoSize / displayTransform` 并更新 GL 映射；方向变化时通知 `WindowBoardView` 把卡片切成横屏 / 竖屏。
  - 输入基准为手机高度 `2400` / `450dpi`，宽度随窗口比例变化：应用横屏时窗口板切卡片后按新的横屏窗口比例重新计算输入宽高（`2400 × 2400/r`），GL 用 `displayTransform` 旋正（见 v2.55）。
  - 横屏时窗口高度保持竖屏高度不变，宽度按竖屏宽高比例倒置：`landscapeWidth / availableHeight = availableHeight / portraitWidth`，即 `landscapeWidth = availableHeight² / portraitWidth`；不是固定 16:9，也不是简单宽高互换。
  - 卡片宽度变化后由 `AppWindowHostView.onSizeChanged` 重新计算输入宽高并更新 GL 映射；竖屏时恢复原窗口宽度和高度。
  - 方向检测以 `displayInfo` 的逻辑宽高为准；800ms 冷却用于避免 resize 自身触发的 `onDisplayChanged` 被误判成应用再次旋转。
  - 触控按“窗口像素 → 逻辑画面 contain → 逻辑分辨率”两段映射注入，与 GL user matrix 使用同一份几何；显示旋转不需要额外矩阵（见 v2.52）。
- 空窗口：
  - “猜你想要”只在最后一个固定窗口展示；其余新开空窗口显示“点击从应用列表启动”，点击打开应用抽屉并指定目标窗口。
  - 新增窗口（包括启动应用后自动追加的快捷窗口、关闭窗口后补出的空窗口）若宽度不超过可视区域但被裁切超过 12dp，窗口板顶部展示主题色提示“试试三指左右滑动可移动窗口位置”；同时叠加手势演示：先显示 `ic_three_finger_drag_left` 向左移动、窗口内容同步左滑，到峰值后切换 `ic_three_finger_drag_right` 向右移动、窗口内容同步右滑回原位；提示条右侧提供重播按钮。窗口只被裁掉几像素时视为完整显示，不弹提示。演示始终让窗口跟着手指移动：真实可滚动距离写入 `scrollOffset`，已到边界时剩余距离由临时视觉位移 `demoOffset` 补齐（布局时扣减窗口 left），演示结束两者一起复位。提示不拦截触摸，用户真实三指横向拖动超过 10dp 即写入 `three_finger_scroll_guide_done` 并永久隐藏（不要求窗口板还能继续滚动）；演示动画本身不算生效。窗口关闭后窗口板已无滚动空间、或进入窗口全屏时自动收起提示但不写标记。宽度超过可视区域的窗口不提示。
  - 所有空窗口（包括在屏幕外新增的末尾窗口）都会同步一份快捷应用列表；窗口新增 / 关闭 / 恢复时由 `WindowUiManager.persistState()` 主动刷新，不能只依赖快捷应用列表变化回调，否则滑动到新窗口时“猜你想要”会空白。
  - 没有可推荐应用时展示“猜你想要 · 暂无常用应用”占位；睡眠提示、启动失败页和非末尾空窗口隐藏整个“猜你想要”容器。
  - “猜你喜欢”列表宽度适配容器，按可用宽度平均分配 item，图标尺寸同时受宽度和高度约束，保证所有应用完整显示。
- 触控：
  - 宿主 View 捕获触摸，将坐标按 `displayWidth / viewWidth` 缩放。
  - 通过 `ShizukuApiHelper.touch()` 把 `MotionEvent` 交给 MySuperServer 的 `MyUserService.injectTouch()`，在 shell 进程内设置 `displayId` 并调用 `InputManager.injectInputEvent`。
  - 必须补发宿主的批量历史采样：宿主主线程按帧派发触摸时，一个 `ACTION_MOVE` 里会带 `historySize` 条更早的采样，只转发 `getX()/getY()` 会把轨迹抽稀；目标 App 的 `VelocityTracker` 因此算不出真实甩动速度。`ShizukuApiHelper.injectTouchHistory()` 先按原时间顺序补发历史采样（上限 24 条），再注入当前点。
  - 事件时间必须保留宿主真实采样间隔，直接对齐 CarPhoneExtention：宿主侧计算 `offTime = event.eventTime - event.downTime`，注入侧 DOWN 到达时取 `SystemClock.uptimeMillis()` 作为 `downTime`，MOVE / UP 用 `downTime + offTime`。`buildDisplayEvent()` 必须使用这个算好的时间（不能再用 `sourceEvent` 自带的时间戳，否则补偿失效），否则 `VelocityTracker` 算出的速度偏小，表现为松手后甩不动、抖音需要滑很长距离才翻页。
  - 注入模式统一为 `INJECT_INPUT_EVENT_MODE_ASYNC`，不要用 WAIT_FOR_FINISH（CarPhoneExtention 实机验证会阻塞注入线程甚至 ANR）。
  - 小窗口需要速度补偿：虚拟屏 density 低于手机时，相同的 px/s 产生的惯性距离更短。`ShizukuApiHelper` 在拖动阶段按 `WindowDisplayController.touchVelocityGain`（`sqrt(420 / density)`，上限 2.0）压缩事件时间增量；点击 / 长按不受影响。
  - 实测方法：同一段 300px / 120ms 的上滑，在 643×1094 / 222dpi 的窗口里对比最终滚动距离。只发当前采样约 240px（几乎无惯性），补发历史采样后约 940px，再叠加时间补偿约 1145px，与直接向虚拟屏注入（`input -d <displayId> swipe`）的 1039px 基本一致。
  - 按键通过 `ShizukuApiHelper.injectKey()` -> `MyUserService.injectKey()` 注入。
  - `AppWindowHostView` 已移除 InputClient/InputServer 触控逻辑，不再使用 `su` 启动输入服务。
  - 需要 `INJECT_EVENTS`（signature / privileged）；当前由 shell 身份的 superServer 执行，APP 进程不再依赖隐藏 API。
- 清空 / 切换：
  - 切换应用时释放并重建虚拟屏，旧应用任务随之清理。
  - 释放统一调用 `UserServiceClient.releaseVirtualDisplay(displayId)`；APP 进程死亡时通过 `attachAppBinder` 的 DeathRecipient 自动释放全部 display。
  - 空态显示“选择应用”，点击打开应用抽屉并指定目标窗口。
- 系统页面：
  - 应用内部启动的页面通常随任务留在虚拟屏。
  - 由系统服务主动拉起的页面（来电、权限、Resolver 等）仍可能需要 framework 路由；见 5.4 / 5.5。
- 当前限制：
  - IME、硬件返回键、方向盘按键尚未注入虚拟屏。
  - 隐藏 API（触控注入、`setDisplayId`）需要 system / platform 签名或 hiddenapi 白名单。
  - `TextureView` 承载 `FLAG_SECURE` 内容必须在真实系统构建中验证；若黑屏，改用安全 SurfaceView / framework 合成。

---

## 6. FLAG_SECURE 与安全显示方案

### 6.1 首选：物理副屏直出

- 物理副屏输出不是“屏幕捕获”，`FLAG_SECURE` 窗口可以正常合成到物理显示。
- 触控由 Android InputFlinger 按 display 分发，正常点击、滑动、键盘输入不受 `FLAG_SECURE` 影响。
- 此方案下不要额外做屏幕捕获、镜像、录屏；否则会把安全窗口变黑。
- 验收时必须用真实 `FLAG_SECURE` 测试应用验证，而不是只看普通页面。

### 6.2 虚拟屏场景（当前三窗口方案）

- 每个窗口使用 `DisplayManager.createVirtualDisplay` 创建独立虚拟屏，优先使用 `VIRTUAL_DISPLAY_FLAG_SECURE`（失败时降级为不带 SECURE 的 flags）。
- 虚拟屏输出到窗口内的 `TextureView`；应用通过 `ActivityOptions.setLaunchDisplayId` 启动。
- `FLAG_SECURE` 应用必须在 `SECURE` 虚拟屏 + 系统签名 / `CAPTURE_SECURE_VIDEO_OUTPUT` 下验证；如果 TextureView 仍黑屏，改用安全 SurfaceView 或 framework 合成。
- 虚拟屏触控：
  - 宿主 View 捕获触摸，按窗口 / 虚拟屏尺寸缩放坐标。
  - 通过 `INJECT_EVENTS` + `InputEvent.setDisplayId` 注入；集中在 `AppWindowHostView`，禁止散落。
- 虚拟屏方案必须额外验证：三屏并行性能、延迟、DRM 视频、输入法、旋转、窗口 resize、应用切换清理。

### 6.3 安全边界

- 不全局清除 `FLAG_SECURE`。
- 不把主屏截图 / 录屏能力暴露给第三方。
- 不在日志中输出安全页面内容、密码、验证码、用户数据。
- 屏幕捕获相关能力必须可审计、可关闭，并限定在副屏。
- 如果“正常显示”与“截屏保护”冲突，以 R4 的定义为准：显示和触控优先，截屏保护默认保留。

---

## 7. 系统权限与 ROM 集成

### 7.1 签名与安装

- `system` 构建使用 platform 签名。
- 安装路径：`/system/priv-app/MyCarDesk/MyCarDesk.apk`。
- 提供 `system/Android.bp`：
  - `android_app_import` + `privileged: true`
  - `certificate: "platform"`（或 presigned APK）
  - **不配置 `overrides`**：MyCarDesk 不替换系统 Launcher
  - `required: ["privapp-permissions-mycardesk.xml"]`
- 提供 `system/privapp-permissions-mycardesk.xml`，由 `prebuilt_etc` 安装到 `/system/etc/permissions/`。
  - 已包含 `INJECT_EVENTS`、`BLUETOOTH_PRIVILEGED`、`NETWORK_SETTINGS`、`DEVICE_POWER`、`FORCE_STOP_PACKAGES` 等系统权限。
- 提供 `system/default-permissions-mycardesk.xml`，预授予 `BLUETOOTH_CONNECT` 和定位权限，避免首次启动弹权限框。
- 构建流程：
  1. 在本地 `keystore.properties` 配置平台签名（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`，文件不入库）。
  2. 执行 `./gradlew :app:packageSystemApk`，生成 platform 签名的 `system/MyCarDesk.apk`。
  3. 将 `system/` 加入产品 `PRODUCT_PACKAGES`，加入 `MyCarDesk`。
  4. 不设置默认 HOME：Manifest 仅保留 `LAUNCHER`，由用户或车机系统从桌面 / 应用列表启动。
- Root 设备安装：执行 `system/make-magisk-module.sh` 生成 Magisk / KernelSU 模块包，刷入后重启；或通过 `adb root && adb remount` 将 APK 和权限 XML 推入 `/system`。
- 平台证书必须与设备 ROM 的 platform 证书一致，否则签名级权限不会生效；可用 `apksigner verify --print-certs` 核对 APK 证书。
- `android:sharedUserId="android.uid.system"` 仅在确有 system_server 内部状态访问需求时使用；优先 platform 签名 + priv-app 权限，避免不必要的全局 UID 风险。
- 证书、密码、平台密钥不得入库。

### 7.2 权限清单（按实际需要启用）

以下为候选权限，最终以实际调用为准，禁止无依据堆砌：

| 权限 | 用途 |
| --- | --- |
| `android.permission.INTERNAL_SYSTEM_WINDOW` | 系统级窗口 / 虚拟副屏宿主 |
| `android.permission.MANAGE_ACTIVITY_TASKS` | 任务查询、移动、路由 |
| `android.permission.REORDER_TASKS` | 任务顺序管理 |
| `android.permission.START_ACTIVITIES_FROM_BACKGROUND` | 开机 / 恢复时启动窗口应用 |
| `android.permission.ADD_TRUSTED_DISPLAY` | 创建 trusted 虚拟屏 |
| `android.permission.CAPTURE_SECURE_VIDEO_OUTPUT` | 安全虚拟屏内容显示 |
| `android.permission.INSTALL_PACKAGES` | 系统级静默自更新 |
| `android.permission.MEDIA_CONTENT_CONTROL` | 读取 / 控制系统媒体会话 |
| `android.permission.MANAGE_NOTIFICATION_LISTENERS` | 自动启用媒体通知监听回退 |
| `android.permission.WRITE_SECURE_SETTINGS` | 写入通知监听回退配置 |
| `android.permission.READ_FRAME_BUFFER` | 屏幕捕获相关（仅必要场景） |
| `android.permission.INJECT_EVENTS` | 虚拟屏触控注入（核心） |
| `android.permission.WRITE_SECURE_SETTINGS` | 系统设置项 |
| `android.permission.STATUS_BAR` | 状态栏控制（如需要） |
| `android.permission.SYSTEM_ALERT_WINDOW` | 系统悬浮窗口（如需要） |
| `android.permission.INTERACT_ACROSS_USERS_FULL` | 跨用户任务 / 应用查询（如需要） |
| `android.permission.QUERY_ALL_PACKAGES` | 完整应用列表 |
| `android.permission.PACKAGE_USAGE_STATS` | 最近使用 / 应用统计（AppOps） |
| `android.permission.BIND_APPWIDGET` | 桌面小组件宿主（如需要） |
| `android.permission.RECEIVE_BOOT_COMPLETED` | 开机自启 |
| `android.permission.INTERNET` | Open-Meteo 实时天气 |
| `android.permission.ACCESS_NETWORK_STATE` | 网络状态 |
| `android.permission.ACCESS_FINE_LOCATION` | 获取当前经纬度 |
| `android.permission.ACCESS_COARSE_LOCATION` | 粗略定位兜底 |
| `android.permission.ACCESS_WIFI_STATE` | WiFi 开关状态 |
| `android.permission.CHANGE_WIFI_STATE` | WiFi 开关控制 |
| `android.permission.BLUETOOTH_CONNECT` | Android 12+ 蓝牙状态 / 开关 |
| `android.permission.BLUETOOTH_PRIVILEGED` | 系统级蓝牙开关（signature / privileged） |
| `android.permission.NETWORK_SETTINGS` | Android 10+ 系统级 WiFi 开关 |
| `android.permission.FOREGROUND_SERVICE` | 显示监听 / 路由服务 |
| `android.permission.POST_NOTIFICATIONS` | 必要通知（Android 13+） |
| `android.permission.CALL_PHONE` | 仅在桌面直接发起呼叫时需要；优先走系统拨号页 |
| `android.permission.READ_PHONE_STATE` | 通话状态（如需要） |
| `android.permission.MODIFY_PHONE_STATE` | 通话相关系统能力（如需要） |

- 运行时权限必须在首次使用时申请，并提供拒绝后的降级路径；蓝牙在 Android 12+ 首次启动请求 `BLUETOOTH_CONNECT`。
- 蓝牙 / WiFi 切换失败时回退系统设置页，不得静默失败。
- 背景图片 / GIF / 视频通过 SAF `OpenDocument` 选择，使用持久化 URI 权限，不申请 `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`。
- 开机启动由 `BootReceiver` 接收 `BOOT_COMPLETED` 后拉起应用；不会注册为默认 HOME。
- 使用隐藏 API 时集中在 `core/system` / `core/routing`，禁止在 UI 层直接反射。
- 当前触控注入使用 `HiddenApiAccess` 申请 `InputManager` / `MotionEvent` 等少量豁免；系统构建仍建议在 hiddenapi 白名单中登记 `com.sven.cardesk`。
- 隐藏 API 调用必须做版本判断和异常兜底；记录 Android 版本差异。

### 7.3 开机与后台

- 使用 `BOOT_COMPLETED` 启动主屏桌面 / 显示监听服务。
- 不注册 HOME；系统桌面由车机 ROM 自带的 Launcher 负责。
- 退到后台时不得释放窗口虚拟屏或结束第三方任务；返回应用时复用同一任务栈，保留窗口、翻页位置和第三方应用页面。
- `MainActivity` 保留在最近任务中，用户可从系统桌面图标或最近任务返回，均复用原实例。
- 不使用 `android:persistent`（持久化应用无法通过 PackageInstaller 自更新）；通过 `alwaysRetainTaskState`、复用任务栈和保留虚拟屏来维持页面状态。
- 常驻服务需有明确职责（显示器监听、路由状态同步），不得用常驻服务做无意义保活。
- 崩溃 / ANR 后应能自动恢复桌面，但不能陷入无限重启循环。

### 7.4 特权 app_process 服务：MySuperServer

用于在不依赖 system_server 定制的前提下，以 root 身份执行系统服务 Binder 调用。root 设备模拟定制平板 / 车机的固定运行环境：服务端由开机脚本和看护循环常驻，APP 打开后只等待 Binder 回传，不再依赖 ADB 启动 `app_process`。

- 独立模块：`:superserver`（Android application 模块），release 产物复制为 `app/src/main/res/raw/superserver.jar`。
- 构建约束：`superserver.jar` 不入库（`.gitignore`）；`:app:preBuild` 依赖 `:superserver:copyServerJar`，因此 Android Studio Run、`assembleDebug`、`assembleRelease`、`installDebug` 以及 `packageSystemApk` 都会先检查/构建服务端。`copyServerJar` 强制每次执行，`assembleRelease` 保持 Gradle 增量编译。
- root 常驻部署（主路径）：
  1. APP 首次进入 `AppInitializer` 后调用 `RootSuperServerManager.ensureStarted()`；仅此部署流程使用固定内容的 `su`，不向业务层暴露任意 root shell。
  2. 通过 `su` 把 Jar 写到 `/data/adb/mycardesk/superserver.jar`，并安装看护脚本 `/data/adb/mycardesk/run_superserver.sh`、配置 `config.sh`、版本文件 `version`。
  3. 安装开机脚本 `/data/adb/service.d/mycardesk-superserver.sh`，Magisk / KernelSU 开机时自动拉起看护进程。
  4. 看护脚本用 `setsid` 脱离 APP / 开机脚本，循环检查 `pidof MySuperServer`；进程不存在时以 root 执行 `CLASSPATH=... /system/bin/app_process ... MySuperServer <pkg> <token> <userId> <appUid> logDir=...`，退出后 2 秒自动重启。
  5. APP 升级导致 Jar 哈希变化时，APP 停止旧看护 / 服务进程并重新部署，保证服务端协议与 APP 一致。
- 非 root 调试降级：保留旧本地 ADB 路径（`127.0.0.1:5555` + `/data/local/tmp` Jar），仅在 root 不可用时使用，不作为量产依赖。
- Binder 回传：服务端通过 `IActivityManager#getContentProviderExternal` 访问应用导出的 `MySuperServerBinderProvider`（authority `${applicationId}.binder`），调用 `register_binder` 把 `IMySuperServer` Binder 交给应用；Provider 校验调用方 UID（root / system / shell / 自身）与固定 token。
- 进程复用：服务端通过 `RemoteBinderSender` 注册 `IProcessObserver`，在 APP 进程创建 / 回到前台 / 启动前台服务时发送一次 Binder，不再周期性轮询；APP 进程重启后无需重启服务进程即可重新拿到同一个 Binder。服务端启动时也会主动补发一次并做有限次重试，覆盖 APP 已存在、Provider 尚未就绪的时序。
- APP 侧生命周期：`MySuperServerClient` 向 `WindowUiManager` 等模块广播 Binder connected / disconnected；窗口恢复和手动启动都等待 Binder 就绪后再执行。Binder 断开时暂停窗口并等待服务端自动重启，重连后释放旧状态、重新创建虚拟屏并重新启动原应用。
- 代理协议：`ShizukuBinderWrapper` 把目标系统服务 Binder、原始事务码与数据打包后调用 MySuperServer 的 `TRANSACT_PROXY = 1000`；服务端 `Binder.clearCallingIdentity()` 后调用目标 Binder，从而以服务进程 uid 执行。
- 应用侧入口：`SuperServerApi.getSystemService(...)` / `getSystemServiceInterface(...)` 以及 `getActivityManager()` / `getPackageManager()` 等快捷方法；`MySuperServerClient.execShell()` 可直接执行特权 shell 命令。
- 现有接入点：`core/display/ScrcpyAppLauncher` 在公开 API 与 InputServer 启动失败后，会优先通过 `SuperServerApi.getActivityManager()` 以 shell/root 身份调用 `startActivityAsUser`，再回退到进程内 Binder。
- 约束：`:superserver` 关闭 R8（避免隐藏 framework 类名被改写成 class literal），其入口类和 AIDL 生成类直接保留；APP 侧 `RootSuperServerManager` / `RootShell` / `MySuperServerClient` / `ShizukuBinderWrapper` / `userservice` 包由 `app/proguard-rules.pro` 保留。root 未授权时记录日志并回退 ADB 调试路径；量产通过 Magisk 模块 `system/make-magisk-module.sh` 预置 Jar 与 `service.sh`，开机即常驻，无需 APP 首次 root 授权。root shell 仅允许执行本工程固定字符串的部署脚本，禁止接收 UI / 网络输入拼接命令。

### 7.5 UserService（Shizuku 风格）

参考 Shizuku 的 `rikka.shizuku.server.UserService`，把业务服务代码放在 APP APK 中，由 MySuperServer 进程加载并运行，从而让业务代码直接拥有 shell/root 身份。

- APP 侧定义：
  - `app/src/main/aidl/com/sven/cardesk/userservice/IMyUserService.aidl`
  - `app/src/main/java/com/sven/cardesk/userservice/MyUserService.kt`
  - `app/src/main/java/com/sven/cardesk/userservice/UserServiceClient.kt`
- 服务端侧：
  - `:superserver` 的 `UserService.java` 负责 `ActivityThread.systemMain()` + `createPackageContextAsUser()`；
  - 用 APP 的 classloader 加载 `MyUserService`，并把包上下文传给构造函数；root 常驻模式下进程 uid=0，虚拟屏 owner 为 uid 0，DisplayInfo 带 `FLAG_SECURE / FLAG_TRUSTED`；
  - `MySuperServerService.createUserService()` 在主线程执行 `UserService.create`（`ActivityThread.systemMain` 需要有 Looper），返回 `IBinder` 给 APP。
- 使用方式：
  ```kotlin
  val userService = UserServiceClient.bind(context)
  val uid = userService?.uid           // 0(root) / 2000(shell)
  val shell = userService?.execShell("id")
  val displayId = UserServiceClient.createVirtualDisplay(
      context, "MyDisplay", width, height, dpi, surface,
      DisplayFlagHelper.getDisplayFlagForRoot()
  )
  userService?.startActivity(intent, displayId)
  ```
- 已实现能力：
  - `getUid()`：返回 UserService 进程 uid（root=0 / shell=2000）；
  - `execShell()`：以 root/shell 身份执行命令；
  - `startActivity()`：通过 `IActivityManager.startActivityAsUser` 启动第三方 Activity；
  - `createVirtualDisplay()` / `createVirtualDisplayWithFlags()` / `releaseVirtualDisplay()`：在 MySuperServer 进程中创建/释放 VirtualDisplay，渲染到 APP 传入的 `Surface`；仅 uid 0 / 1000 接受调用方传入的 SECURE / TRUSTED flags，shell 自动降级；
  - `resizeVirtualDisplay()` / `setVirtualDisplaySurface()`：在 superServer 进程中调整尺寸和切换输出 Surface；
  - `injectTouch()`：APP 把 MotionEvent 交给 superServer，在 superServer 进程内设置 displayId 并调用 `InputManager.injectInputEvent`；`ShizukuApiHelper.touch()` 已改为优先走该路径，避免 APP 进程隐藏 API 限制；
  - `attachAppBinder()`：APP 进程死亡时自动释放该 APP 创建的全部 VirtualDisplay。
- 现有接入点：`core/display/ScrcpyAppLauncher` 优先通过 `UserServiceClient` 启动窗口应用，失败后再回退到 `SuperServerApi` + `ShizukuBinderWrapper`；`AppWindowHostView` 的 VirtualDisplay 创建/销毁/缩放全部改走 UserService，APP 只持有 displayId。
- 约束：`com.sven.cardesk.userservice.**` 必须在 APP R8 中保留；`MyUserService` 的 `Context` 构造函数、AIDL `Stub` 方法不能被裁剪。UserService 进程与 MySuperServer 是同一进程，因此 `destroy()` 只释放自身资源，不能调用 `System.exit()`。
- 日志：APP 日志与 superServer 内所有日志统一使用共享媒体目录 `/storage/emulated/0/Android/media/com.sven.cardesk/log`（APP 日志 `app-yyyy-MM-dd.log`，服务端日志 `super_yyyyMMdd.log`；旧目录 `/storage/emulated/0/Android/data/com.sven.cardesk/files/log` 仅作为历史日志只读兼容参与上报），写入后立即 flush，并放开文件读权限；该目录不可写时只记录错误，不回退到其它目录。启动参数支持 `logDir=<path>` 覆盖。反馈上报时按修改时间从新到旧累计日志，总大小不超过 20MB，超出部分只保留文件末尾最新内容。
- 非 root 降级启动：APP 通过 `127.0.0.1:5555` 的本地 ADB 连接，把 `app_process` 直接 `exec` 在受控 shell 流中并由客户端持续读取输出；启动前先用 `echo` 探针确认 shell 可用，失效自动重建 ADB 连接。APP 进程退出时该 shell 流关闭，服务端随之退出，APP 重启后重新拉起；root 常驻模式不受影响。

---

## 8. UI / UX 规范

### 8.1 基本布局

- 通用基准按 1920×1080 横屏设计，同时必须适配平板竖屏；页面在竖屏下允许分栏改上下、导航收窄或滚动。
- 全屏沉浸式，隐藏状态栏 / 导航栏；保留安全边距，避免被车机异形屏遮挡。
- 主界面结构：
  - 顶部：单行标题栏，左侧为 APP 图标与名称，右侧显示天气、日期和时间。
  - 中部：横向三个应用窗口，每个窗口承载一个应用虚拟副屏：
    - 无标题栏、无应用名称、无关闭按钮占位，内容区从顶部开始。
    - 顶部中央悬浮三点手柄，不占用内容高度。
    - 内容区：`AppWindowHostView` 的 `TextureView` 显示虚拟副屏内容。
    - 空态：顶部“猜你想要”，中间最多 3 个快捷启动 APP；不再显示“全部应用”入口。末尾空窗口在屏幕外新增时也要同步显示，不能等到下次应用列表变化。
    - 点击快捷 APP 直接在窗口内启动。
    - 点击空态其他区域不响应。
  - 底部：Dock（系统控制、性能仪表、媒体）
- 三点手柄：
  - 拖动可左右移动 / 交换窗口内容。
  - 点击弹出锚定在窗口上方的自定义 PopupWindow，按钮排列随窗口宽度自适应（1–3 列）。
  - 操作列表数据驱动、可扩展；当前包含“全屏 / 退出全屏”“选择应用”“关闭窗口”。
  - 按钮使用圆角 MaterialButton + 图标 + 文本，带 elevation 与阴影。
  - 全屏时只保留目标窗口，隐藏其他窗口和分隔条；退出时恢复宽度比例。
- 窗口之间放置可左右拖动的分隔条（`ResizeHandle`），视觉宽度 10dp。
- 只有分隔条中间指示条的高度范围可拖动；`ResizableCardRow.dispatchTouchEvent` 在该范围内左右各扩展 8dp 热区，其他高度区域不拦截窗口触控。
- 窗口圆角 14dp，外边距 2dp，窗口间距整体缩小。
- 窗口高度默认占满窗口板可用高度，可通过 Dock 的“窗口高度”按钮统一调小到 45%；高度变小时窗口宽度按同一比例缩小并垂直居中，宽高比保持不变，第一屏可容纳更多窗口。高度比例持久化，后续新开 / 恢复窗口继续使用。
- 拖动分隔条时实时调整相邻窗口宽度；`VirtualDisplay.resize` 同步改变窗口内副屏分辨率。
- 应用内容始终留在所属窗口的虚拟副屏内；切换应用到指定窗口时释放旧虚拟屏并重建。
- 首版固定三窗口，通过分隔条调整宽度；后续可支持窄屏折叠 / 隐藏部分窗口，但必须保证主操作在首屏。

### 8.2 视觉 Tokens

- 日间背景：暖灰渐变，实现值 `#F2F0EB → #E4E0D7`。
- 夜间背景：深灰黑，实现值 `#0D0E11 → #17191E`。
- 窗口：近白 / 深灰，圆角 14dp，外边距 2dp，分隔条 16dp，1dp 描边，无重阴影。
- 强调色：主按钮统一使用深色主题色 `#6C5CE7`（夜间 `#7A69F2`，对应 `common_main_btn_bg`）；辅助色使用青、粉、紫、蓝、灰、黄，对应 Dock 快捷按钮；危险操作保留红色。
- 按钮圆角统一为 12dp，统一引用 `@dimen/button_corner_radius`；设置页、弹窗及后续新增按钮不得再使用 14dp。
- 文字：大字号、粗字重；核心数字（车速等）可使用 72–96sp，正文 18–28sp。
- Dock 高度 92dp，快捷按钮 44dp；后续可扩大到 48dp 触控热区。
- 所有颜色、字号、圆角、间距集中在 `res/values/colors.xml`、`res/values-night/colors.xml`、`res/values/themes.xml`，禁止在布局中散落魔法值。
- 夜间模式必须保证对比度；不得使用低对比度灰色文字承载关键信息。
- 背景可替换为图片 / GIF / 视频；自定义背景上必须叠加可读性遮罩（`backgroundScrim`），卡片保持高不透明度。

### 8.3 交互

- 所有二级页面的返回图标与页面标题都必须可点击返回上一页；标题与返回图标保持同一套返回逻辑（支付中锁定等特殊状态由页面自身回调处理）。
- 左右拖动窗口之间的分隔条调整相邻窗口宽度；拖动时显示高亮，松手后持久化。
- 点击窗口中央三点手柄弹出“窗口高度 / 关闭窗口”选项，不再提供“键盘输入”入口；输入框获得焦点时仍自动弹出悬浮输入条；空态仅快捷 APP 可操作。
- 点击 Dock 的设置按钮进入总设置页（`SettingsActivity`）。
- APP 完全退到后台、平板显示系统桌面时，显示与 Dock 最左侧 APP Logo 坐标对齐的圆形悬浮球（APP Logo 蓝色背景 + 高光描边 + 柔和阴影）；支持拖动，松手后记忆位置，下次显示使用记忆坐标。点击后悬浮球隐藏并回到车小伴首页，APP 回到前台时自动隐藏。锁屏 / 息屏、未授予悬浮窗权限或用户主动退出 APP 时不显示。
- 点击 Dock 应用抽屉图标打开全屏应用抽屉，默认选择第一个空闲窗口或当前选中窗口：
  - 搜索框、快捷启动、全部应用网格（列数按屏幕宽度自适应，4–8 列）
  - 完整应用列表保留，按名称字母 / 拼音顺序排列（Collator）
  - 快捷启动最多 3 个：优先显示设置页配置的应用，排除当前已打开窗口的应用；不足 3 个时用最近打开的 APP 补齐
  - 应用列表异步加载，支持按名称过滤
  - 点击应用 → 在目标窗口的虚拟副屏启动，并写入最近打开记录
- 点击 Dock 快捷启动 APP 时优先使用第一个空闲窗口，不复用已有其他应用的窗口；应用已在某个窗口打开时滚动到该窗口并提示，不在新窗口重复启动。
- 快捷控制：设置、电源、窗口、亮度、最近任务、应用抽屉；未实现项必须给出明确 Toast，不允许无响应。
- 窗口内的触控通过系统注入转发；debug 安装无 `INJECT_EVENTS` 时只能显示、不能触控，必须提示为已知限制。
- Dock 媒体控制当前为本地演示状态；后续接入 `MediaSessionManager`。
- 支持触屏、鼠标、方向键 / 旋钮焦点导航；所有可点击元素有焦点态。
- 动效：
  - 窗口拖动、抽屉打开使用 150–300ms 缓动。
  - 避免高频闪烁和过度动画；后续提供“减少动效”设置。
- 驾驶安全：
  - 关键操作保持大触控目标、短路径。
  - 不在驾驶中强制弹出复杂键盘；需要输入时使用系统 IME 或语音入口。
  - 具体驾驶限制策略由产品确认，首版至少保证不遮挡核心驾驶信息。

### 8.4 应用抽屉与启动反馈

- 应用图标在 IO 线程通过 `PackageManager` 加载，避免主线程解码大图。
- 首版按名称排序并支持搜索；后续增加最近使用 / 自定义排序。
- 点击应用后：
  - 副屏未连接：release 版本提示“副屏未连接”，不启动到主屏。
  - 副屏未连接：debug 版本允许降级到主屏，并明确提示“调试模式：已在主屏启动”。
  - 启动失败：提示错误。
  - 后续增加副屏宿主 loading / 应用图标过渡。
- 应用退出后副屏回到宿主，不应回到主屏桌面。

### 8.5 可访问性

- 所有图标按钮有 `contentDescription`。
- 支持系统字体缩放（在车机允许范围内）。
- 保证颜色对比度；不仅靠颜色表达状态。
- 焦点顺序合理，支持键盘 / 旋钮操作。
- 默认 `zh-CN`；英文资源与完整无障碍走查作为后续完善项。

### 8.6 自定义背景

- 桌面根布局由“背景视频 / 背景图片 / 可读性遮罩 / 主内容”四层组成。
- 支持三种背景：
  - 静态图片：`ImageDecoder` 解码，`ImageView` `centerCrop` 铺满。
  - GIF / 动态 WebP：`ImageDecoder` 得到 `AnimatedImageDrawable`，无限循环播放。
  - 视频：`VideoBackgroundView`（`TextureView` + `MediaPlayer`）静音、循环，并用 Matrix 做 center-crop 铺满。
- 视频不得使用 `VideoView` 的默认测量：`VideoView` 会按视频比例测量 Surface，导致只显示左侧一截或被拉伸。
- 视频 Matrix 按 `max(viewW/videoW, viewH/videoH)` 缩放并居中平移，保证所有比例下铺满且不变形。
- 通过 `ActivityResultContracts.OpenDocument` 选择文件，使用 `takePersistableUriPermission` 持久化读取权限；不申请存储权限。
- 背景 URI、类型保存到 `SharedPreferences`；重启后恢复。
- 设置页提供背景预览、文件选择、恢复默认背景；预览失败时回退默认渐变并提示。
- 默认背景使用 `bg_desktop.xml` 暖灰渐变；夜间模式自动使用夜间颜色。
- 自定义背景必须叠加遮罩，确保卡片和 Dock 上的文字可读。
- 不允许把视频音频播放出来；背景视频必须静音。

### 8.7 总设置页

- 入口：底部 Dock 齿轮按钮。
- 设置页导航顺序：账号、外观、状态栏、操作栏、关于。语音助手与接单助手不再作为独立设置分组，相关设置通过操作栏右侧按钮组的快捷设置弹窗进入；快捷启动不占用左侧导航项，直接并入“操作栏”设置卡片内部展示，滚动到该区域时左侧仍高亮“操作栏”。
- 页面结构：
  - 外观：护眼模式开关、护眼强度 SeekBar、定时自动切换开关与日出 / 日落时间设置；图片 / GIF 选择；视频选择；恢复默认背景；背景预览。
  - 护眼模式：开启后主页面最上层叠加黑色遮罩（`eyeCareOverlay`），强度 0–100（默认 40）；定时开启后日出至日落期间自动关闭、其余时间自动开启；日出限制 04:00–12:00、日落限制 16:00–23:59。
  - 主题固定为深色模式，不再提供深浅色切换。
  - 状态栏：显示 / 隐藏开关；状态栏高度 SeekBar（20–45dp，默认 30dp）；字体图标颜色风格（自动 / 深色 / 浅色）；背景颜色色板和透明度 SeekBar；默认无背景色；文字和图标随高度自动缩放。
  - 快捷启动应用：固定 5 个槽位；点击选择打开与全部应用一致的 `AppPickerDialog`（搜索、字母排序、圆角图标）；持久化到 SharedPreferences；未配置槽位默认回退到第三方 APP。
  - `AppPickerDialog` 与窗口“全部应用”共用：默认输入框隐藏且无焦点；点击标题后的搜索图标才显示输入框并弹出键盘；点击弹窗外关闭键盘。
  - 操作栏：高度 SeekBar（默认 65dp）；背景颜色与透明度（默认深色、70%）；图标按钮背景色与图标颜色；卡片末尾包含快捷启动应用子设置。
  - 关于：版本号、包名、项目说明；右上角退出按钮确认后彻底退出 APP（结束全部 Activity、停止接单助手 / 语音助手等 Service、解绑无障碍与通知监听并结束进程，退出后不再显示桌面悬浮球）。
- 性能与动画：保留系统 Activity 切换动画。设置页首帧只装配账号分组，其余分组在首帧绘制后分帧补齐；左侧导航点击时按需补齐未装配分组；背景预览在 IO 线程按预览尺寸降采样解码；桌面背景解码结果缓存复用，返回首页不重复解码。
- 主题：
  - 使用 `AppCompatDelegate` + `Theme.MaterialComponents.DayNight.NoActionBar`。
  - 主题固定为深色模式：`ThemeController` 始终设置 `MODE_NIGHT_YES`，全应用使用 `values-night` 资源。
  - 设置页不再提供深浅色开关，桌面与设置页始终保持深色。
- 布局必须使用 XML + ViewBinding，不允许使用 Compose。
- 设置页需适配横屏和较窄屏幕，内容可滚动。

### 8.8 状态栏与操作栏（Dock）

- 状态栏：手机状态栏风格，单行布局，默认高度 30dp，可设置范围 20–45dp，紧贴屏幕顶部且无外边距；无背景色，直接覆盖在桌面背景上。隐藏状态栏后，窗口顶部保留 8dp 间距。
  - 默认配色（浅色风格）：主文字与已连接信号格进度条为白色；第二文字、未连接状态和信号格未填充背景为 60% 白色；天气图标保留自身彩色背景。
  - 深色风格：主文字与已连接信号格进度条为黑色；第二文字、未连接状态和信号格未填充背景为 60% 黑色。
  - GPS 弱信号或不可用为红色。
  - 颜色风格支持自动 / 深色 / 浅色，默认浅色；自动模式根据应用主题与状态栏自定义背景色计算明暗。
- 左侧信息区：按顺序显示时间、日期、天气（图标 + 温度 + 描述），不显示 APP 标题和图标。
  - 巡航里程之后显示到前方红绿灯的距离（单位米，如“距120米”；无数据为“距--米”）以及左转 / 直行 / 右转灯态圆灯与倒计时；灯色为红 / 绿 / 黄，无数据时圆灯为灰色。
- 右侧状态区：依次显示 WiFi、蓝牙、GPS（图标 + 信号强度）、通讯信号。
  - WiFi / 蓝牙：已连接使用主题色 `common_main_btn_bg`，未连接使用与背景适配的灰色；点击分别跳转系统 WiFi / 蓝牙设置。
  - GPS：正常为主题色，信号弱或不可用为红色，并通过 5 格信号柱显示强度；信号柱左上角显示字母“G”作为标题；点击跳转系统定位设置。
  - 通讯信号：使用 5 格信号柱显示 `SignalStrength.level`；无服务或不可用时为灰色；信号柱左上角显示字母“N”作为标题；点击跳转系统无线网络设置。
  - 电量：最右侧显示手机状态栏风格电池图标，横向外框 + 内部进度条 + 居中数字（满分 100）；浅色风格白色进度 / 灰色数字，深色风格黑色进度 / 灰色数字。
  - GPS 与通讯信号柱高度与蓝牙图标一致（默认 18dp），字母标题与最高信号柱同高；右侧 WiFi、蓝牙、G、N 四组状态使用统一尺寸和等距间距。
- 状态栏设置：设置页新增“状态栏”分区，可显示 / 隐藏状态栏，并调整 20–45dp 高度（默认 30dp）；字体图标颜色支持自动 / 深色 / 浅色，默认浅色；背景颜色和透明度可调，默认无背景色、透明度 25%；状态栏文字、天气图标、状态图标与信号柱随高度自动缩放。
- Dock 不再包含天气与时钟模块，避免信息重复。

- 模块化布局：操作栏从左到右由代码组合以下区域：
  - APP Logo：点击返回平板系统桌面。
  - 应用菜单按钮：点击打开应用选择弹窗。
  - 快捷启动 APP：固定 5 个，只显示图标，使用横向 `RecyclerView` 与圆角图标；设置页配置，未配置的槽位优先用第三方应用补齐；第三方应用不足 5 个时用系统应用补齐，优先电话、短信、浏览器、图库、系统设置，再按热度 / 名称补其他系统应用。
  - 窗口高度按钮：位于右侧按钮组最左侧，点击显示全屏透明弹窗并隐藏系统状态栏；屏幕左侧竖向滑杆实时预览所有窗口高度，顶部主题色提示条包含“确认 / 取消”。调节期间所有窗口只显示白色背景 + 应用图标，虚拟屏不跟随缩放；只有确认才持久化 `window_height_ratio` 并恢复 APP 画面，取消 / 返回键 / onPause 恢复原高度。范围 45%–100%，窗口宽度按同一比例缩放以保持宽高比。
  - 分隔线。
  - 音乐播放：专辑封面 / 歌曲信息 / 上一首 / 播放暂停 / 下一首；使用 weight 填充剩余空间。第二行先显示歌手，播放中读取媒体元数据歌词；没有元数据歌词时通过在线歌词接口按歌曲名 / 歌手搜索并轮播展示。
  - 分隔线。
  - 设置按钮：位于最右侧，使用 `ic_settings` 图标，点击打开设置页。
- 已移除蓝牙 / WiFi / 音量连接模块、收起按钮与隐藏按钮、独立设置按钮。
- 红绿灯灯态与到红绿灯距离已移到状态栏，操作栏不再显示红绿灯模块。
- 快捷启动槽位固定 5 个；设置页与 Dock 使用同一份配置。
- Dock 背景：支持背景颜色和透明度设置，默认深色 `#1B1C21`、透明度 70%；图标按钮支持设置背景色和图标颜色。
- Dock 高度：默认 65dp，可在设置页调整。
- 按钮图标尺寸为按钮尺寸的 50%：
  - `resizeView` 缩放按钮后，显式设置 `scaleType = FIT_CENTER`，按 `iconSize = min(buttonWidth, buttonHeight) / 2` 计算 padding。
  - XML 初始 padding 也按按钮尺寸的一半配置，避免首帧图标过大。
  - 收起按钮为 32dp 方形按钮，padding 8dp，图标同样为 50%。
- 蓝牙 / WiFi：
  - 只有图标按钮，不显示底部状态文字。
  - 开启：亮色背景 + 白色图标；关闭：`card_surface_alt` 背景 + 灰色图标。
  - 每 2 秒刷新状态；点击切换，长按打开系统设置。
  - 切换使用 `BluetoothAdapter.enable/disable`、`WifiManager.setWifiEnabled`；失败时提示并回退系统设置页。
  - 需要 `BLUETOOTH_CONNECT`、`BLUETOOTH_PRIVILEGED`、`NETWORK_SETTINGS` 等权限。
- 音量：
  - 只有“+ / -”两个按钮，不显示音量百分比文本。
  - 使用 `AudioManager.adjustStreamVolume(STREAM_MUSIC, ...)`。
- 性能仪表：
  - 移除 GPU 显示。
  - `CylinderGaugeView`：垂直圆柱轨道 + 自底部填充，最大 100。
  - CPU / 内存显示百分比；温度显示摄氏度，填充按 `temperature / 100°C` 计算并 clamp 到 100。
  - CPU 使用 `HardwarePropertiesManager`，内存使用 `ActivityManager.MemoryInfo`，温度使用 CPU thermal / 电池兜底。
- 天气：
  - 显示位置：首页状态栏右侧。
  - `LocationProvider` 使用 `LocationManager` 获取当前位置经纬度（GPS / NETWORK / PASSIVE）。
  - 需要 `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`；首次启动请求，系统构建可在 default-permissions 预授予。
  - 当前定位失败时回退到石狮默认坐标（24.73, 118.17），避免顶部天气区域空白。
  - Retrofit + Gson + Open-Meteo `https://api.open-meteo.com/`，无需 API Key。
  - 拉取 `temperature_2m`、`relative_humidity_2m`、`weather_code`、`wind_speed_10m`。
  - 刷新周期 10 分钟；首次失败 60 秒后重试；Activity `onResume` 立即刷新并请求当前位置。
  - 天气码映射晴 / 多云 / 阴 / 雾 / 雨 / 雪 / 雷雨，并切换图标与图标背景色。
  - 需要 `INTERNET` 权限；失败时显示“天气 --”，不阻塞桌面。
- Dock 缩放：
  - 以 84dp 设计高度为基准，按钮 / 仪表 / 字号统一按 `设置 Dock 高度 / 84dp` 缩放，限制 0.4–2.0。
  - 高度来自设置项 `bottomBarHeightDp`，不使用屏幕宽度覆盖高度缩放。
  - 媒体区使用 weight 吸收剩余宽度；窄屏时优先保证系统按钮、仪表与媒体区可见。

### 8.9 Dock 收起 / 展开

- 已移除。操作栏保持常驻显示，不再提供收起、隐藏按钮和 `dockToggle`。

### 8.11 ADB 设置

- 设置页左侧导航新增“ADB”，右侧卡片包含状态徽标、状态说明、三步操作引导与操作按钮。
- 仅非 root、非系统签名设备显示 ADB 设置；`AdbSettingsAvailability.shouldShow()` 判断平台签名 / root / Magisk 模块 / su 路径，命中时隐藏导航项与卡片。
- 点击「开始激活」仅校验开发者选项：未开启时弹窗引导「系统设置 → 关于本机 → 版本号」快速点击开启；已开启时弹出常驻通知，不自动跳转系统页面。
- 配对流程：通知底部始终保留「输入配对码」RemoteInput 按钮；服务轮询 `adb_wifi_enabled`，未开启时通知引导打开无线调试，开启后通知改为引导点击「使用配对码配对设备」并输入 6 位配对码；mDNS `_adb-tls-pairing._tcp` 发现配对端口后（支持提前输入并缓存配对码）调用 `CardeskAdbManager.pairDevice()` 配对 → 配对成功通知引导返回设置页，卡片进入“已配对”状态。
- 激活流程：用户在设置页点击「启动 ADB 服务」→ `AdbPairService.startActivate5555()` 通过 mDNS 发现 `_adb-tls-connect._tcp` 连接端口 → TLS 连接并 `tcpip:5555` → `AdbProbe` 校验 5555 → `MySuperServerClient.ensureStartedViaAdb()` 通过 shell 启动 ADB 服务（MySuperServer）。对用户统一显示为「ADB 服务」。
- 配对 TLS 与 5555 传统认证共用 `AdbIdentityStore` 密钥，避免重复授权；通知权限未开启时卡片提示跳转系统通知设置；支持卡片内手动输入端口 + 配对码兜底。
- Android 11 以下仅显示不支持提示，不启动配对流程。

### 8.10 微信登录

- 参考 `MyCar/CarPhoneExtention` 登录页：状态栏、微信登录按钮、扫码登录按钮、用户协议 / 隐私协议勾选。
- 登录方式：
  - 微信客户端授权：`SendAuth.Req`，scope `snsapi_userinfo`；`WXEntryActivity` 接收 code。
  - 微信扫码：后端获取 ticket，`DiffDevOAuth` 生成二维码；扫码授权后获取 code。
- 服务端：
  - 基础地址 `https://www.imycar.cn/`，上下文路径 `/cardesk/`。
  - `POST /cardesk/car/login`：使用 code + appId + phoneId 换取登录 token。
  - `POST /cardesk/car/getMemberInfo`：获取会员 / 设备绑定状态。
  - `POST /cardesk/car/getConfigByKey`：按 `configKey` 读取 `car_config` 配置；车小伴读取 `my_car_config`（会员价格、更新参数、红绿灯 key）。
  - `POST /cardesk/car/updateConfigByKey`：管理员新增 / 更新 `car_config` 配置（`configKey` + `jsonStr`），需要 RuoYi 管理员 token 与 `system:user:list` 权限；管理 APP「车小伴管理」使用该接口。管理 APP 的 token 来自 yunphone 后台，因此两个服务必须共用同一 Redis/database 与 `token.secret`；CarDeskServer 的 `login_tokens:` 不添加 `cardesk:` 前缀，并兼容读取旧的 `cardesk:login_tokens:`。
  - `POST /cardesk/car/getCarDeskMemberInfo`：管理员按会员码查询会员时间、支付会员时间与订单号。
  - `POST /cardesk/car/getCarDeskStatistics`：管理员查询今天 / 昨天 / 最近 7 天 / 最近 30 天的会员与订单统计。
  - `POST /cardesk/car/logout`：退出登录并删除服务端 token。
  - `POST /cardesk/car/activeTraffic`：红绿灯领航激活 / 续期，匿名接口，仅传 `deviceUUID`。
  - AppSecret 只能在服务端保存，客户端不得出现。
  - 旧 `/mycar/*`、`/member/*`、`/agora/*` 等历史接口已移除；扫码登录待重新接入开放平台后恢复。
- 登录态：`LoginStore` 保存 token / unionId / openId / nickname / avatar；设置页账号卡片展示。已登录且存在头像链接时通过 Glide 显示微信头像；头像链接为空或加载失败时通过 Glide 回退显示 APP 图标；未登录时显示 APP 图标。
- AppID：当前沿用 `wx16bfa9a29ac8fa00`。正式发布前必须在微信开放平台登记 `com.sven.cardesk` 的包名与平台签名，或替换为新的 AppID；否则微信客户端授权可能返回签名 / 应用不匹配。扫码登录使用开放平台应用 AppID。
- 未安装微信时提示使用扫码登录；授权取消 / 失败要有明确提示。
- 需在 Manifest 注册 `com.sven.cardesk.wxapi.WXEntryActivity`（exported），并声明微信包查询。

---

## 9. 关键流程

### 9.1 开机

1. `BootReceiver` 接收 `BOOT_COMPLETED`，启动 `StartActivity` / `MainActivity`；不是默认 HOME，不会拦截 Home 键。
2. 主屏加载 MyCarDesk 桌面与三个 `AppWindowHostView`。
3. 每个窗口创建虚拟副屏并恢复上次保存的应用包名。
4. 应用上次的窗口宽度、护眼模式和背景。

### 9.2 从桌面启动第三方应用

1. 用户点击某个窗口的“选择应用”或 Dock 应用抽屉。
2. 应用抽屉记录目标窗口（第一个空闲窗口或当前选中窗口）；Dock 快捷启动直接点击应用时同样选择第一个空闲窗口，不覆盖已打开应用。
3. 用户点击应用，`AppWindowHostView.launchApp` 执行：
   - 按 APP 包名读取上次窗口宽度缓存，把目标窗口调整为上次宽度。
   - 释放旧虚拟屏，清理旧任务。
   - 创建新的虚拟副屏（`SECURE | TRUSTED | OWN_CONTENT_ONLY | DESTROY_CONTENT_ON_REMOVAL` 等系统 flags）。
   - 使用 `ActivityOptions.setLaunchDisplayId` 启动应用。
4. 应用的所有同包 Activity 留在该窗口的虚拟副屏内；watchdog 会把误落到 display 0 的同包页面移回。
5. 应用包名写入 `SharedPreferences`；窗口不展示标题栏。
6. 窗口宽度变化时，`VirtualDisplay.resize` 同步改变应用可用区域。

### 9.3 从副屏触发系统页面

1. 应用在副屏发起拨号 / 设置 / 权限等 Intent。
2. 启动时携带副屏 display；framework 路由兜底。
3. 系统页面显示在副屏，输入法 / 权限弹窗也在副屏。
4. 返回后回到原应用，任务栈不跨屏。

### 9.4 副屏断开 / 重连

1. 监听 `onDisplayRemoved`，标记断开。
2. 不迁移应用到主屏；主屏显示断开状态。
3. 重连后重建宿主，按策略恢复应用。
4. 重新同步路由策略和副屏窗口宽度。

### 9.5 调整桌面窗口与副屏宽度

1. 用户左右拖动窗口之间的分隔条 `ResizeHandle`。
2. `ResizableCardRow` 实时调整相邻窗口权重。
3. 每个 `AppWindowHostView.onSizeChanged` 调用 `VirtualDisplay.resize(width, height, dpi)`，窗口内应用同步重新布局。
4. 松手后保存窗口宽度比例与右侧窗口比例到 `SharedPreferences`。
5. 触控坐标按新的窗口 / 虚拟屏尺寸比例换算，保证点击位置正确。

### 9.6 更换背景与护眼模式

1. 用户点击 Dock 齿轮进入设置页。
2. 选择图片 / GIF 或视频：
   - 通过 SAF 获取 URI 并持久化权限。
   - 保存 URI 与类型，刷新预览。
3. 返回桌面后 `DesktopBackgroundController` 重新应用背景；视频静音循环，GIF 无限循环。
4. 护眼模式：
   - 开关、强度滑杆、定时开关与日出 / 日落时间写入 `DesktopPreferences`。
   - `EyeCareController` 根据当前时间计算遮罩透明度，`MainActivity` 更新最上层 `eyeCareOverlay` 的 `alpha`。
   - 日出至日落期间自动关闭，其余时间自动开启；设置变化或跨过时段边界后立即生效。

---

## 10. 非功能要求

### 10.1 性能

- 桌面冷启动目标 < 2s（真实车机，不含系统启动）。
- 主界面稳定 60fps；窗口拖拽 resize、三虚拟屏内容、应用抽屉打开无明显掉帧。
- 应用图标加载、应用列表查询不得阻塞主线程。
- 避免主线程 Binder 调用；系统查询使用协程 / 后台线程。
- 控制内存，避免为每个应用长期持有大图标 Bitmap。
  - 应用图标栅格化 / 磁盘缓存统一限制最长边 192px，扫描时复用内存中已解码的图标，避免同一批图标存在两份。
  - 磨砂底图按半分辨率生成，视频快照按底图目标尺寸截取；背景图片按屏幕尺寸解码。
- 避免主线程文件 IO：`AppLog` 使用后台串行队列写入，调用线程只负责入队。
- 抑制无意义的重绘与 requestLayout：窗口比例、Dock 高度、标题栏高度未变化时跳过缩放 / 布局；玻璃列表未变化时不重建磨砂底图；常用应用列表未变化时不重建 View。
- 周期任务按需执行：标题栏隐藏时停止状态采样；没有播放中的媒体时停止歌词刷新；状态栏数据变化时才更新对应 UI。

### 10.2 稳定性

- 副屏热插拔、分辨率变化、应用崩溃不得导致桌面崩溃。
- 所有系统 API 调用必须有异常捕获和降级。
- 路由失败时给出可诊断日志，不静默失败。
- 避免无限重启、重复启动 Activity、任务栈泄漏。
- 多窗口串行恢复必须以“首帧已输出”为完成条件，而不是 startActivity 返回；首帧超时自动关闭重开一次，虚拟屏创建失败 / Surface 重建自动重试，避免窗口停留在空白状态。

### 10.3 安全与隐私

- 最小权限原则；签名权限仅用于明确系统能力。
- 不记录密码、验证码、安全页面内容、用户通信内容。
- 不暴露不必要的 exported 组件；对外组件使用签名权限保护。
- root shell 仅允许执行 `RootSuperServerManager` 中固定字符串的 MySuperServer 部署 / 看护命令；禁止把 UI、网络或第三方输入拼接进 root 命令；不动态加载未知代码。
- 网络请求使用 HTTPS；如无网络需求，默认关闭明文流量。
- 应用列表、使用记录只保存在本地。
- **隐私初始化全局准则**：所有第三方 SDK / 插件（统计、崩溃、定位、微信、OCR、TTS、更新等）以及会采集设备信息 / 位置 / 应用列表的能力，必须在用户于隐私弹窗点击“同意”后才能初始化。
- 首次启动在隐私协议同意后展示强制权限引导：先列出全部待授权权限及用途，再逐项申请；权限清单至少覆盖定位、麦克风、蓝牙、电话状态、悬浮窗、通知使用权、Android 13+ 通知和修改系统设置（按设备能力 / 功能开关裁剪，系统没有对应设置入口的权限自动跳过）；引导不可跳过，未通过时提示该权限为功能所需并只允许重试或前往系统设置，直到必要权限全部开启；权限全部通过前不得启动接单助手、语音助手、媒体监听、定时检测等常驻能力。每次启动重新检查，必要权限被关闭后重新强制引导。权限完成后单独提示微信扫码登录，可选择“稍后在设置页面登录”直接使用 APP；登录成功后才显示“开始使用”。
  - 统一入口：`core/privacy/PrivacyConsent` + `core/AppInitializer`。
  - `MyApplication` 只允许做 Context、生命周期、日志、主题等与隐私无关的基础初始化。
  - 各 SDK 自身入口也必须做 `PrivacyConsent.canInitialize(...)` 防御性检查，防止被直接调用绕过首次启动流程。
  - 新增 SDK 时必须同时补充 `app/proguard-rules.pro` 与本节说明。

### 10.4 可维护性

- 显示路由、系统 API、FLAG_SECURE 策略必须封装为接口，避免散落。
- 业务 UI 与系统能力解耦，dev 构建可运行。
- 版本差异集中处理，新增 Android 版本时只改适配层。
- 关键决策、限制、已知问题写入本文件或独立 `docs/`。

---

## 11. 验收标准

### 11.1 R1 桌面

- [ ] 可正常启动并在横屏 / 竖屏下全屏显示，无系统栏遮挡；不作为 HOME，不拦截系统 Home 键。
- [ ] 平板旋转时桌面、设置页、会员购买页等页面自动适配竖屏布局，应用抽屉列数、导航宽度和分栏方向随方向变化。
- [ ] 三个应用窗口 / 底部 Dock / 应用抽屉可用，视觉与参考图风格一致。
- [ ] 空态显示“猜你想要” + 最多 3 个快捷启动 APP；不显示“全部应用”入口；点击空白区域不响应。
- [ ] 滑动到屏幕外新增的末尾空窗口时，“猜你想要”内容已经就绪，不出现空白；没有可推荐应用时显示“暂无常用应用”。
- [ ] 新增窗口被裁切超过 12dp 时顶部出现“试试三指左右滑动可移动窗口位置”提示，并自动播放演示：`ic_three_finger_drag_left` 向左移动时窗口左滑，随后 `ic_three_finger_drag_right` 向右移动时窗口右滑回原位；即使窗口板已到边界，窗口列表也跟随演示滑动。提示条可重播演示、不拦截触摸，用户真实三指横向拖动后提示和演示结束且不再出现；窗口板已无可滚动空间时提示自动收起。
- [ ] 点击快捷 APP 在窗口内启动。
- [ ] 从 Dock 快捷启动 / 应用抽屉启动新应用时使用空闲窗口，不覆盖已打开应用的窗口。
- [ ] Dock 快捷启动第三方应用不足 5 个时用系统应用补齐，优先电话、短信、浏览器、图库、系统设置。
- [ ] 快捷启动图标尺寸随窗口宽度自适应（26–50dp），并使用固定间距居中排列。
- [ ] 只有分隔条中间指示条高度可拖动，左右各 8dp 热区；其他高度不拦截窗口触控。
- [ ] 窗口拖拽 / 调宽释放后，空窗口的快捷启动 APP 仍然显示。
- [ ] 应用选择弹窗保留完整应用列表（installed + LauncherApps + LAUNCHER），并按名称顺序排列。
- [ ] 所有应用列表图标均为圆角。
- [ ] 设置页“快捷启动应用”与窗口“全部应用”使用同一个弹窗：全部应用、搜索、字母排序、圆角图标。
- [ ] 弹窗默认无输入焦点 / 无键盘；点击标题后的搜索按钮才展开输入框并弹出键盘；滚动列表、点击弹窗内其他区域或点击弹窗外关闭焦点与键盘；输入为空失焦后恢复搜索按钮。
- [ ] 应用内容显示在对应窗口的虚拟副屏中。
- [ ] 三个窗口之间的分隔条可左右拖动，宽度比例实时变化并持久化。
- [ ] 窗口宽度按 APP 包名记忆：调整某 APP 的窗口宽度后关闭窗口，再次打开该 APP 仍使用上次宽度。
- [ ] Dock“窗口高度”按钮可打开全屏弹窗（隐藏系统状态栏），顶部主题色提示条 + 确认/取消按钮，左侧竖向滑杆实时预览所有窗口高度（45%–100%），窗口宽度按同一比例缩放、宽高比不变。
- [ ] 高度调节期间窗口只显示白色背景 + 应用图标，不触发 APP 反复重启；点击确认后缓存高度并恢复画面，点击取消后恢复原高度和原画面。
- [ ] 窗口高度调整后重启 APP，所有窗口仍使用缓存的高度比例；横向窗口宽度按该高度倒置计算。
- [ ] 窗口宽度变化时 `VirtualDisplay.resize` 生效，应用内容随之重新布局。
- [ ] 窗口内触控坐标正确；系统构建中点击 / 滑动有效。
- [ ] 窗口无标题 / 名称 / 关闭按钮占位；顶部中央悬浮三点手柄可拖动、可点击弹窗。
- [ ] 三点弹窗为锚定在窗口上方的自定义 PopupWindow，按钮按窗口宽度 1–3 列排列，可扩展操作列表。
- [ ] 窗口选项只保留“窗口高度 / 关闭窗口”，不再显示“键盘输入”；输入框获得焦点时仍自动弹出悬浮输入条。
- [ ] 从设置页等二级页面返回桌面时，已打开的窗口不释放虚拟屏、不重新启动应用；真正退出 / 窗口移除时才释放。
- [ ] 三点弹窗按钮样式为圆角 MaterialButton + 图标 + 文本。
- [ ] 窗口圆角 14dp、外边距 2dp，整体间距缩小。
- [ ] Dock 隐藏按钮位于设置按钮旁边；隐藏后只显示左下角半透明 Logo，点击 Logo 恢复操作栏。
- [ ] 收起 / 展开动画期间窗口显示占位图标且不刷新虚拟屏，动画结束后刷新一次。
- [ ] Dock 只降低到 `min(76dp, 设置高度)` 后直接隐藏，收起 / 展开窗口尺寸连续变化，无跳动闪烁。
- [ ] Dock 收起后窗口与屏幕底部保留与收起高度一致的间距（最大 76dp）。
- [ ] 应用抽屉快捷启动最多 3 个，优先设置项、排除当前已打开应用、不足时用最近打开补齐。
- [ ] 设置页可配置 5 个快捷启动应用。
- [ ] Dock 每个模块独立 XML 并由代码动态添加；模块间指示条高度为 Dock 高度 0.4。
- [ ] Dock 所有按钮图标为按钮尺寸的 50%。
- [ ] 蓝牙 / WiFi 为纯图标按钮，开启亮色、关闭灰色，无底部文字。
- [ ] 音量只有 +/- 两个按钮，与蓝牙 / WiFi 同组。
- [ ] CPU / 内存 / 温度使用圆柱仪表显示，GPU 提示已移除；温度最大 100°C。
- [ ] 天气使用当前定位经纬度请求 Open-Meteo 并显示在顶部标题栏；定位失败回退石狮，断网显示回退文案。
- [ ] 主题固定深色模式，桌面与设置页一致；护眼模式开关、强度与定时切换生效，主页面最上层遮罩随设置和时间段更新。
- [ ] 背景支持默认渐变、图片、GIF、视频；GIF 循环、视频静音循环。
- [ ] 视频背景铺满窗口且不变形，不出现只显示左侧一截或被拉伸。
- [ ] 设置页可更换背景、恢复默认背景，返回桌面即时生效。
- [ ] 触屏、方向键 / 旋钮可完成主要操作。
- [ ] 重启后自动恢复桌面、护眼模式、背景、窗口宽度和每个窗口的应用。
- [ ] 工程不依赖 Compose，全部页面使用 XML + ViewBinding。

### 11.2 R2 系统权限

- [ ] `system` 构建使用 platform 签名并安装到 `/system/priv-app/`。
- [ ] 提供 `system/Android.bp` 与 `privapp-permissions-mycardesk.xml`，可编入 Android 源码；不配置 Launcher `overrides`。
- [ ] `INJECT_EVENTS`、`MANAGE_ACTIVITY_TASKS`、`INTERNAL_SYSTEM_WINDOW`、`CAPTURE_SECURE_VIDEO_OUTPUT` 等签名权限生效。
- [ ] `BLUETOOTH_CONNECT` / `BLUETOOTH_PRIVILEGED` / `NETWORK_SETTINGS` 生效，蓝牙与 WiFi 开关可用。
- [ ] `INTERNET` 生效，Open-Meteo 天气请求成功。
- [ ] 定位权限生效，天气请求使用 `LocationManager` 返回的经纬度。
- [ ] privapp-permissions 白名单生效，无权限拒绝异常。
- [ ] `dev` 构建可在普通设备运行，虚拟窗口可显示；触控因无 `INJECT_EVENTS` 明确提示。
- [ ] 无 root shell、无密钥入库。

### 11.3 R3 副屏路由

- [ ] 从应用抽屉选择应用后，应用在目标窗口的虚拟副屏显示。
- [ ] 三窗口可同时运行三个不同应用，互不串屏。
- [ ] 选取至少 20 个应用（含 WebView、视频、游戏、浏览器、社交、工具类），每个应用至少进入 5 个页面，所有 Activity 的 display 均为目标窗口的虚拟副屏。
- [ ] 应用内部 `FLAG_ACTIVITY_NEW_TASK`、分享面板、文件选择、权限弹窗仍在对应虚拟屏。
- [ ] 切换窗口应用后，旧任务被清理，新应用在目标窗口显示。
- [ ] 窗口调宽后应用重新布局，触控坐标仍正确。
- [ ] 主屏不出现第三方应用页面（除系统必须 UI）。
- [ ] 返回 / Home / 最近任务行为符合第 5.6 节；系统页面路由按 5.4 / 5.5 验证。
- [ ] 通过 `adb shell dumpsys activity activities` / `dumpsys display` 验证任务与虚拟屏。

### 11.4 R4 FLAG_SECURE

- [x] 使用真实设置 `FLAG_SECURE` 的测试应用，在窗口虚拟副屏上内容可见、无黑屏（Android 15 + Magisk root 已验证）。
- [ ] 点击、滑动、长按正常；键盘 / IME 作为后续验证项。
- [ ] 主屏截图 / 录屏仍遵守 `FLAG_SECURE` 保护（除非产品明确要求并完成安全评审）。
- [x] 验证 `SECURE` 虚拟屏、`CAPTURE_SECURE_VIDEO_OUTPUT`、TextureView 组合下安全内容渲染（虚拟屏 owner uid=0，DisplayInfo 带 `FLAG_SECURE / FLAG_TRUSTED`）。
- [x] 不出现全局关闭 `FLAG_SECURE` 的实现。

### 11.5 R5 风格与新增交互

- [ ] 布局、窗口、Dock、配色、字号与参考图的设计语言一致，但不复制受版权保护资源。
- [ ] 窗口分隔条拖拽 / 应用抽屉 / 快捷控制 / 媒体控制等交互完整。
- [ ] 图片、GIF、视频背景均可正常显示，视频铺满不变形，切换不崩溃，重启可恢复。
- [ ] Dock 图标半尺寸、蓝牙 / WiFi 状态色、音量按钮、圆柱仪表符合 8.8。
- [ ] Dock 模块化 / 动态指示条高度符合 8.8。
- [ ] 窗口悬浮手柄、全屏弹窗、Dock 收起动画符合 8.1 / 8.9。
- [ ] 实时天气能使用当前位置请求 Open-Meteo，天气码映射、刷新和断网回退正常。
- [ ] 护眼模式遮罩不拦截触摸，强度 / 定时 / 日出日落时间在重启后恢复，深色主题无残留颜色错误。
- [ ] 设置页为左侧分类 + 右侧卡片结构，分类可滚动定位。
- [ ] 设置页账号卡片显示微信登录状态，可进入登录页 / 退出登录。
- [ ] 登录页支持微信客户端登录和微信扫码登录；需先勾选用户协议和隐私协议。
- [ ] 微信登录成功后 `LoginStore` 持久化 token / unionId / nickname。
- [ ] 视觉走查通过；主要交互 60fps。
- [ ] 默认中文资源、可访问性基本项通过；英文资源作为后续完善项。

### 11.6 工程

- [ ] `./gradlew :app:assembleDebug` 通过。
- [ ] `./gradlew :app:lintDebug` 无新增严重问题。
- [ ] 单元测试 / 仪器测试通过（按现有测试配置）。
- [ ] `system/Android.bp` 可在 Android 源码树中解析，`MyCarDesk` 可作为 privileged system app 编入。
- [ ] README / 本文件与实际实现保持同步。

---

## 12. 里程碑

| 阶段 | 内容 | 退出条件 |
| --- | --- | --- |
| M0 | 工程基线、构建形态、签名 / 权限配置、设计 Tokens | dev / system 可构建 |
| M1 | 主屏三窗口 UI、Dock、应用抽屉、设置页、主题、背景、拖拽调宽 | 真机 / 模拟器可交互 |
| M2 | 三窗口虚拟副屏、应用启动、窗口调宽联动、应用恢复 | 单应用多页面在窗口虚拟屏 |
| M3 | 三窗口同时运行应用、触控注入、切换清理 | 三应用并行可用 |
| M4 | framework 路由桥、系统页面路由、Home / 返回 / 最近任务 | R3 验收通过 |
| M5 | FLAG_SECURE 安全显示与触控验证 | R4 验收通过 |
| M6 | 视觉打磨、性能、稳定性、测试、系统安装文档 | 全量验收通过 |

> M3 可以先使用 `ActivityOptions` 降级方案开发，但 M4 必须接入 framework 路由，否则 R3 不能标记完成。

---

## 13. 风险与待决策项

1. **framework 路由是否可落地**（阻塞 R3）
   - 需要 ROM 团队提供 `system_server` 补丁或系统服务；如果无法修改 framework，R3 只能 best-effort。
2. **三窗口虚拟副屏是否稳定**（阻塞 R3 / R4）
   - 每个窗口一个 `VirtualDisplay`，需要验证多虚拟屏性能、应用兼容性、安全内容渲染和切换清理。
   - 物理副屏方案仍保留为可选路径。
3. **触控注入 / 隐藏 API**
   - `InputManager.injectInputEvent`、`InputEvent.setDisplayId` 依赖签名 / privileged 权限和 hiddenapi 策略。
   - 没有 `INJECT_EVENTS` 时只能显示应用，不能触控。
4. **platform 签名 / priv-app / hiddenapi 白名单**
   - 没有平台密钥时只能做 dev 验证，系统能力无法验收。
   - Android 源码集成使用 `system/Android.bp`，需确认 `overrides` 的默认 Launcher 模块名。
5. **通话页面归属**
   - 来电、去电、InCallUI 默认在主屏还是某个虚拟副屏，需要产品确认；建议可配置。
6. **SystemUI 窗口范围**
   - 状态栏、通知栏、音量条、电源菜单是否需要在虚拟副屏显示；首版默认不处理。
7. **第三方应用兼容性**
   - 部分应用硬编码 display、使用私有多屏逻辑、DRM / 安全视频，需要逐个验证。
8. **Home / 最近任务**
   - Android 没有公开的“按显示器设置 HOME”能力；可能需要 framework / SystemUI 配合。
9. **输入法 / 硬件按键**
   - 虚拟副屏 IME、返回键、方向盘按键尚未打通；需要 InputMethodManager / framework 配合。
10. **版权**
    - 氢桌面仅作为风格与交互参考，禁止复制其资源、商标和代码。
11. **Android 版本差异**
    - 隐藏 API、任务 API、虚拟屏、权限策略随版本变化，必须做适配层和回归测试。

---

## 14. Agent 工作规则

1. 开始任务前先阅读本文件，并检查 `CarDesktopApp/` 现有代码与构建状态。
2. **禁止引入 Jetpack Compose**；所有页面使用 XML Layout + ViewBinding。新增 Activity 必须使用 ViewBinding，禁止用 `findViewById` 堆砌页面逻辑（自定义 View / include 根视图除外）。
3. 不得硬编码副屏 `displayId`；不得假设设备一定有副屏。物理副屏发现 / 启动经过 `core/display`；窗口虚拟副屏集中在 `AppWindowHostView`。
4. 当前三窗口使用 `VirtualDisplay` + `TextureView`；不得把“截屏 / 镜像”作为应用窗口实现。物理副屏直出路径保留为可选方案。
5. 不得在 UI 层散落隐藏 API / 反射；触控注入、displayId 设置等集中在 `AppWindowHostView` / `core/system`，并提供失败降级。
6. 不得用全局关闭 `FLAG_SECURE`、任意 root shell、动态加载未知代码等方式“绕过”问题。root shell 仅用于 `RootSuperServerManager` 固定内容的 MySuperServer 部署与看护；业务权限通过 MySuperServer / UserService 的 Binder 接口完成。
7. 涉及 framework / ROM 的修改，先给出方案和影响范围，不在 APP 内直接改 `system_server`。
8. 新增依赖前先检查工程已有依赖与目标 Android 版本；优先使用 AndroidX 和系统能力。
9. 背景文件必须通过 SAF 选择并持久化 URI 权限；不得为了背景图片申请全盘存储权限。
10. 窗口宽度、每个窗口的应用包名、护眼模式、背景必须持久化；虚拟屏尺寸必须跟随窗口尺寸。
11. 触控注入需要 `INJECT_EVENTS` 与系统构建；不能把“只显示不触控”的 dev 行为当作完成 R3 / R4。
12. 每次提交前至少执行：
   - `./gradlew :app:assembleDebug`
   - `./gradlew :app:lintDebug`
   - 相关单元 / 仪器测试（如存在）
13. 不提交 keystore、密码、平台密钥、设备隐私数据。
14. 不复制氢桌面的图片、图标、字体、代码；只借鉴布局、层级、动效和交互逻辑。
15. 实现与本文档不一致时，先更新本文档并说明原因；不要静默改变需求。
16. 交付时说明：已完成项、未完成项、已知限制、验证方式、需要 ROM / 产品配合的事项。
17. **隐私初始化全局准则（不可绕过）**：
    - 任何第三方 SDK / 插件（统计、崩溃上报、定位、微信、OCR、TTS、推送、更新、广告等）以及会读取设备信息 / 位置 / 已安装应用列表的能力，必须在用户于隐私弹窗点击“同意”后才能初始化。
    - 统一使用 `core/privacy/PrivacyConsent` 判断是否已同意；所有 SDK 初始化集中在 `core/AppInitializer`。
    - `MyApplication` 只允许做与隐私无关的基础初始化（Context、Activity 生命周期、日志、主题），禁止启动定位、网络、统计、推送等 SDK；崩溃上报在隐私协议同意后可在 `MyApplication` 提前初始化，以覆盖启动阶段崩溃。
    - 每个 SDK 的初始化入口都要做 `PrivacyConsent.canInitialize(...)` 防御性检查，禁止依赖“调用顺序”保证合规。
    - 新增第三方 SDK 时必须同时：补充 ProGuard keep 规则、加入 `AppInitializer`、在 `PrivacyConsent` 同意后才执行，并更新本文档。
18. **数据模型统一基类**：所有 Kotlin `data class`（网络响应、缓存、EventBus 事件、UI/业务数据模型）必须继承 `com.sven.cardesk.data.BaseBean`；R8 统一通过 `-keep class * extends com.sven.cardesk.data.BaseBean { *; }` 保留，新增数据模型不得绕过该基类。

---

## 15. 当前工程状态与下一步

当前 `CarDesktopApp/` 已从 Compose 脚手架迁移为 XML + ViewBinding 单模块工程：

- 包名：`com.sven.cardesk`
- 已实现：
  - `MyApplication`：只做与隐私无关的基础初始化（`Utils.init`、`LifecycleUtils`、`AppLog`、主题）；所有第三方 SDK / 定位 / hidden API 在隐私同意后由 `AppInitializer` 初始化。
  - `PrivacyConsent` + `AppInitializer`：隐私协议同意前禁止任何 SDK / 插件初始化；Bugly、友盟、微信、车速定位、应用缓存、更新、隐藏 API 统一在同意后初始化；各 SDK 入口带防御性检查。Bugly 由 `BuglyCrashReporter` 统一初始化：首次同意后由 `AppInitializer` 立即注册，后续进程启动在 `MyApplication` 中提前注册，debug 包同样上报（渠道 `_debug`），并开启 Native / ANR / 即时上传。
  - `DisplayUtils`：所有代码 dp/px 转换统一通过该类（MainActivity / ResizableCardRow / ResizeHandle / CylinderGaugeView）。
  - `ToastUtils`：全局文本提示统一入口，顶部显示、18sp 大字、圆角深色背景；多条提示排队依次显示，相同内容取消上一条并重新计时。
  - `MainActivity`：系统应用入口、沉浸式全屏（横竖屏自适应）、三个应用窗口、底部 Dock、应用抽屉、搜索；不注册 HOME。
  - `ResizableCardRow` / `ResizeHandle`：三窗口左右拖拽调宽、宽度比例持久化。
  - `AppWindowHostView`：每个窗口一个 `VirtualDisplay` + `TextureView`，启动应用、随窗口 resize、触控注入、应用包名恢复。
  - `HiddenApiAccess`：集中申请输入注入所需 hidden API 豁免；系统构建仍建议配置 hiddenapi 白名单。
  - `SettingsActivity`：总设置页、深浅主题、图片 / GIF / 视频背景、背景预览、右侧窗口宽度。
  - `VideoBackgroundView`：`TextureView` + `MediaPlayer`，Matrix center-crop，修复视频只显示左侧一截 / 拉伸。
  - `DesktopBackgroundController`：图片 / GIF / 视频背景，SAF 持久化 URI，视频静音循环。
  - Dock：按钮图标 50% 尺寸；蓝牙 / WiFi 纯图标按钮（亮 / 灰）；音量 +/- 与连接按钮同组且使用圆形按钮背景；CPU / 内存 / 温度圆柱仪表；GPU 已移除。
  - `PerformanceMonitor`：CPU / 内存 / 温度采样（无 GPU）。
  - `LocationProvider`：`LocationManager` 获取当前经纬度，失败回退石狮。
  - `WeatherRepository`：Retrofit + Gson + Open-Meteo 实时天气，使用当前位置，10 分钟刷新、60 秒失败重试、天气码映射。
  - 语音 AI 实时信息：服务端注入日期时间 / 城市 / 实时天气；新闻 / 热点 / 热搜统一由模型内置联网回答；趣味内容防重复（随机风格 + 重讲 + 本地兜底）。
  - 语音 AI 低成本联网：默认走模型内置联网（Qwen turbo / 混元 lite），强时效意图触发；联网轮只带最近 4 条历史、输出 160 token、回答 80 字，每用户每天 30 次 / 全服务每天 2000 次；`server` 模式保留 Tavily / SearXNG 摘要注入。
  - Dock 模块化：4 个独立 layout 由代码动态添加；顶部单行标题栏显示天气、日期和时间；指示条高度 = Dock 高度 × 0.4。
  - 窗口：无标题栏，顶部悬浮三点手柄；点击弹出可扩展的操作 PopupWindow；圆角 14dp、间距缩小。
  - 窗口空态：末尾空窗口显示“猜你想要” + 最多 3 个快捷启动 APP，不显示“全部应用”入口；快捷启动使用 `RecyclerView + QuickLaunchAdapter`，item 宽高随窗口宽度自适应；数据变化只刷新列表；点击快捷 APP 直接启动到该窗口。
  - 窗口加载态：打开第三方应用期间隐藏快捷启动 / 全部应用占位，居中显示 `WaveLoadingView` + “正在打开中”；最短显示 200ms，每 50ms 检测 TextureView 首帧，内容可见立即隐藏，最长 5 秒兜底。虚拟屏创建失败自动重试 2 次；启动 watchdog 在 5 秒无画面时重新创建虚拟屏 / 重新发起启动；虚拟屏创建 / 重试仍进行时最多等待 20 秒，真正失败后自动执行一次“关闭再打开”恢复，仍失败才显示错误。
  - 窗口恢复：首次打开 APP 时按窗口顺序串行恢复上次应用，前一个窗口首帧出现 / 启动失败后才启动下一个；13 秒兜底避免单个窗口卡住全部恢复。
  - 窗口移动 / 缩放提示：`resizeOverlay` 使用纯白背景，提示文字使用 `top_bar_black` 标题色。
  - 窗口失败提示：`placeholderStatus` 固定在窗口底部，不再跟随空态内容居中。
  - 应用选择：完整应用列表保留，Collator 按名称排序；快捷启动应用设置 3 槽位，排除当前已打开应用，用最近打开补齐。
  - 设置页 / 窗口“全部应用”：统一使用 `AppPickerDialog`，与全部应用列表一致，支持搜索、字母排序、圆角图标。
  - 快捷启动图标尺寸按窗口宽度与槽位数动态计算（30–76dp），固定 10dp 间距居中；拖拽释放后刷新空窗口快捷启动。
  - Dock 收起 / 展开：隐藏按钮在设置旁；收起时底栏向下滑动、窗口同步向下扩展，最终停在 `dockToggle` 高度；展开反向滑动；动画期间延迟 `VirtualDisplay.resize`，结束后统一刷新。
  - Dock 首个按钮：使用 APP 启动图标，圆角固定 14dp，与相邻快捷按钮保持一致。
  - Dock 首尾按钮：最左侧 APP Logo 返回平板系统桌面；最右侧设置按钮打开设置页。
  - 桌面悬浮球：`AppForegroundTracker` 统计 Activity started 数量，APP 完全退到后台时由 `AppFloatingBubble` 添加 `TYPE_APPLICATION_OVERLAY` 悬浮窗；默认位置对齐 Dock 最左侧 APP Logo，支持拖动并记忆坐标，按钮使用 APP Logo 蓝色渐变背景；点击回到首页并隐藏，APP 回到前台、锁屏 / 息屏、未授权悬浮窗、主动退出时隐藏或不显示。
  - 日志上报：APP 日志与 superServer 的 `super_*.log` 统一保存在 APP 外部文件 `files/log`；上报按修改时间从新到旧累计，总大小不超过 20MB，超出部分只保留最新内容；`report.txt` 记录日志清单、截断大小与省略数量。
  - 玻璃背景：窗口卡片与 Dock 使用 `GlassView` 截取当前桌面背景局部、硬件 `RenderEffect` 模糊 + 半透明主题色叠加；窗口 14dp 圆角、Dock 直角；视频背景每 1.5 秒刷新一次磨砂底图。
  - 背景截图修复：背景图片使用 `ImageDecoder.ALLOCATOR_SOFTWARE`，避免硬件 Bitmap 无法绘制到软件 Canvas 导致玻璃底图全黑；窗口卡片不再绘制 stroke，并关闭 `cardPreventCornerOverlap`。
  - 设置页：参考野菜桌面，左侧分类导航 + 右侧卡片；账号分类接入微信登录；快捷启动支持多选和拖拽排序。
  - 设置页导航：右侧滚动时左侧分类同步高亮并自动滚入可视区；点击“关于”使用目标滚动位置锁定高亮，不再先闪回中间分类。
  - 登录：微信 OpenSDK + 扫码登录（后端 ticket / login 接口），`WXEntryActivity` 接收授权 code。
  - 窗口三点菜单：自定义 `WindowActionPopup`，锚定窗口上方，按窗口宽度 1–3 列排列，操作列表可扩展。
  - 快捷启动：设置页 3 个槽位；应用抽屉 / 空态优先显示快捷启动、排除当前已打开、用最近打开补齐。
  - 空态选择：仅图标 / “选择应用”文案响应点击；Dock 收起降至 76dp 后直接隐藏，避免窗口跳动。
  - 依赖：Retrofit 2.9.0、Gson 2.10.1、OkHttp 3.12.13、微信 OpenSDK 6.8.40。
  - Release 混淆：启用 R8（`optimization.enable = true`），`app/proguard-rules.pro` 覆盖 Gson / Retrofit / OkHttp / 微信 / Bugly / 友盟 / ML Kit / JavaMail / EventBus 及系统组件；所有 `data class` 继承 `BaseBean`，通过 `-keep class * extends BaseBean` 统一保留；基础规则使用 `proguard-android.txt` 并 `-dontoptimize`，规避 Android 14 上 Kotlin 集合优化引发的 IllegalAccessError。
  - 登录：`LoginActivity` + `LoginQrActivity` + `WXEntryActivity`；支持微信客户端授权和微信扫码登录，登录态存 `LoginStore`。
  - 设置页：左侧分类导航 + 右侧卡片；账号分类显示微信登录状态，支持登录 / 退出。
  - `SecondaryDisplayManager`：物理副屏发现与兼容路径（窗口使用虚拟副屏）。
  - `SecondaryLauncherActivity`：物理副屏宿主空态。
  - `BootReceiver`：开机启动。
  - 媒体：`MediaSessionMonitor` 通过 `MediaSessionManager` 监听系统媒体会话，Dock 显示标题 / 歌手 / 专辑图，并控制上一首 / 播放暂停 / 下一首；系统签名使用 `MEDIA_CONTENT_CONTROL`，非系统构建可用 `MediaNotificationListenerService` 通知使用权作为回退。
  - 无媒体信息时点击播放：直接发送 `KEYCODE_MEDIA_PLAY` 媒体键，不打开任何 APP 页面；随后短时轮询媒体会话，确保播放器创建 Session 后 Dock 能立即显示歌曲信息。
  - 有媒体会话时播放按钮执行播放 / 暂停。
  - Dock 播放按钮改为 54dp 主题色圆形按钮，上一首 / 下一首同步放大。
  - 媒体检测：系统签名优先使用 `MEDIA_CONTENT_CONTROL`；未授权时通过 `MANAGE_NOTIFICATION_LISTENERS` / `WRITE_SECURE_SETTINGS` 自动启用 `MediaNotificationListenerService` 通知使用权作为回退，确保正在播放的第三方音乐可以被识别和控制。
  - 设置页：移除根部 `fitsSystemWindows`，保持沉浸式全屏，不再保留状态栏高度占位。
  - 通知使用权：设置页“关于”卡片新增“媒体通知权限”状态和“去开启”按钮；无权限时点击 Dock 播放按钮会弹出申请对话框，可直接跳转系统通知使用权详情页。
  - 启动检查更新：`MainActivity` 启动后通过 `AppUpdatePrompt` 读取 `car/getConfigByKey` 的 `my_car_config.update`；`versionCode` 大于当前版本时弹出更新弹窗，可由用户选择“稍后更新”；`forceVersionCode` 大于当前版本（或 `force=true`）时强制更新，弹窗不可取消。非强制更新忽略后仅在服务端发布更高版本时再次提示；设置页“检查更新”为手动检查，不受忽略状态影响。
  - 更新参数：`update` 节点包含 `versionCode`、`versionName`、`downloadUrl`、`sha256`、`changelog`、`fileSize`、`forceVersionCode`、`force`；下载完成后校验 SHA-256、包名、versionCode 与签名，通过 `PackageInstaller` 安装；APK 必须使用与已安装系统 APP 相同的平台签名，且 versionCode 递增。
  - 安装权限：下载完成后才检查 `INSTALL_PACKAGES`（系统签名静默安装）或 `canRequestPackageInstalls()`；普通设备未开启“安装未知应用”时弹窗引导跳转设置，返回后直接安装已下载的 APK；Manifest 声明 `REQUEST_INSTALL_PACKAGES`；Android 12+ 的安装回调使用 `FLAG_MUTABLE` PendingIntent。
  - 下载进度：升级弹窗内展示百分比、进度条与已下载 / 总大小；普通更新可取消下载，强制更新不可取消；取消后删除未完成的 APK。
  - 升级错误：下载失败、取消下载、权限未开启、安装失败等错误在升级弹窗内以红色文字展示，并按状态切换“重试 / 关闭 / 去设置”按钮；系统安装确认页取消时由 `UpdateInstallReceiver` 回调弹窗显示失败信息。
  - 配置管理：管理 APP `yunphonemember` 的“车小伴管理”页面通过管理员接口 `/cardesk/car/updateConfigByKey` 维护 `my_car_config`，保存时合并已有 JSON，保留未知字段。
  - 测试服务器（仅 debug）：设置页“关于”新增测试服务器地址输入；保存到 `DesktopPreferences.testServerAddress`，登录 / 更新接口通过 `AppConfig.resolveBaseUrl()` 切换地址；release 版本始终使用正式服务器。
  - 应用列表：`AppRepository`（installed + LauncherApps + queryIntentActivities） + `AppAdapter` + RecyclerView Grid，Collator 排序。
  - 应用列表缓存：`AppRepository` 在隐私同意后后台扫描并持久化应用元数据与圆角图标到 `filesDir/app_cache`；下次启动先读缓存渲染快捷启动 / 全部应用，再后台刷新；按 `lastUpdateTime` 复用未变化应用的图标，30 秒内不重复扫描。打开应用抽屉、“全部应用”弹窗、设置页“快捷启动”弹窗时强制重新扫描并更新缓存，保证新安装应用立即可选。
  - 图标：`AppRepository` 按 icon 内在尺寸缓存系统返回的原始 PNG，不做白底移除、裁剪或缩放；`IconUtils.roundedForDisplay` 在应用抽屉 / 快捷启动 / 设置页 / 窗口图标显示时统一加圆角，原始缓存保持不变。
  - 圆柱仪表：填充区域使用轨道 Path 裁剪，任意百分比（含 1%）底部圆角都与轨道圆弧一致。
  - 应用选择：`AppPickerDialog` / `MultiAppPickerDialog` 复用 AppAdapter，支持搜索、全部应用、字母顺序、圆角图标。
  - 应用选择搜索：标题后的搜索图标点击后展开为输入框并弹出键盘；列表拖动、点击弹窗内其他区域或弹窗外关闭焦点与键盘；输入为空且失焦时自动收起输入框并恢复搜索按钮。
  - 应用选择入口：窗口顶部“全部应用”和底部 Dock 应用列表按钮统一使用同一个 `AppPickerDialog`；只有点击弹窗外或关闭按钮才关闭。
  - 快捷启动多选：应用图标右上角使用 24dp 圆形勾选标记，选中为填充主题色 + 白色对勾，未选中为描边圆圈；选中的应用整个 item 使用主题色半透明背景 + 描边高亮；列表增加水平内边距避免右侧截断。
  - 设置页 SeekBar：轨道加高到 8dp，使用主题色进度 / 滑块，提升可视性。
  - 首页窗口：改为 `WindowBoardView` + `RecyclerView`；初始 3/4/5 个窗口，打开应用后可持续追加且不设上限；始终横向并列，不再切换上下排列。窗口可延伸到屏幕外，左右贴边显示半透明竖向“上一页窗口 / 下一页窗口”按钮进行翻页；贴边侧为直角，内侧保留圆角。最后一个窗口固定为快捷启动窗口；从末尾快捷窗口启动应用时自动追加新的快捷窗口，打开窗口数量不设上限。
  - 窗口显示规则：应用窗口全部显示，未成功打开应用的空白窗口最多保留一个。
  - 三指滑动：吸附点改为按实际窗口起始位置计算，不再依赖屏幕宽度分页，避免不同宽高比设备计算差异；滑动超过 6dp 即切换，空窗口 / 启动失败窗口与正常运行窗口使用相同触摸契约。
  - 启动定位：从应用选择弹窗启动应用后，自动滚动窗口栏，确保目标窗口完整可见。
  - 重复启动：从应用抽屉 / 全部应用弹窗再次选择已在窗口打开的应用时，只提示“该应用已在窗口 N 打开”，不再重复创建窗口；从全部应用弹窗触发时保持弹窗打开。
  - 窗口排序：长按窗口顶部三点进入拖拽排序，拖拽时所有窗口增加深色遮罩。
  - 窗口调宽：窗口间总间隙 10dp；指示条宽 5dp，使用 CardView 风格多层柔和阴影和边框，由 `ItemDecoration` 绘制。仅指示条高度区域可触发，左右各 8dp（总 16dp）热区，长按后进入拖动。
  - 新增窗口：从末尾快捷启动窗口打开应用时，自动在应用窗口后追加新的快捷启动窗口；APP 窗口数量不设上限，末尾始终保留一个快捷启动窗口。Dock 快捷启动 / 应用抽屉直接点击应用同样优先复用空闲窗口，不会覆盖当前已有应用的窗口。
  - 拖动提示：进入调宽状态时，左右相邻窗口显示主题色半透明遮罩。
  - 默认窗口比例：横向排列且比例未自定义时按 1080:1920 设置单窗宽度；窗口增多时压缩宽度，最小宽度仍放不下则自动上下排列。
  - 顶部窗口只支持横向排列，不再自动切换上下排列；超出屏幕使用左右翻页按钮。
  - 设置页新增“窗口数量”SeekBar（3–5 个）；移除固定三窗口的 `ResizableCardRow`。
  - 窗口宽度与包名顺序绑定并持久化；窗口宽度最小为高度的 0.5（9:18），最大为 0.99；自定义比例不会因两个窗口都调到最大而重置。
  - 列表最后一个空窗口（快捷启动窗口）始终按 1080:1920 默认比例显示；关闭已打开 APP 时直接移除该窗口，后续窗口顶上来，并在需要时把空快捷启动窗口补到末尾。
  - 已打开 APP 启动失败时不显示“全部应用”，改为显示 APP 图标，错误文案使用应用名称而非包名。
  - 微信登录：登录页按车机可用宽高自适应卡片宽度，短屏自动切换紧凑间距 / 字号并支持滚动；扫码页二维码尺寸按可用宽高缩放。
  - `system/Android.bp` + `system/privapp-permissions-mycardesk.xml` + `system/default-permissions-mycardesk.xml`：Android 源码 privileged system app 集成，不作为 Launcher。
  - `UpdateInstallReceiver`：接收 `PackageInstaller` 安装结果；静默安装失败时记录日志并清理缓存 APK。
- 已移除 Compose 依赖、Kotlin Compose 主题文件、旧静态驾驶 / 媒体 / 地图卡片。
- 已验证：`./gradlew :app:assembleDebug`、`./gradlew :app:assembleRelease`（R8）、`./gradlew :app:lintDebug`、`./gradlew :app:testDebugUnitTest` 通过。
- 尚未实现 / 待完善：
  - 真实车机 / 定制平板验证三窗口并发、resize、触控坐标与开机自恢复。
  - 真实设备验证蓝牙 / WiFi 开关、CPU / 温度读取、定位与 Open-Meteo 网络请求。
  - IME / 硬件返回键 / 方向盘按键注入。
  - framework 级系统页面路由。
  - `dev` / `system` product flavor 与 platform 签名脚本。
  - 真实媒体数据源。
  - 方向键 / 旋钮完整焦点导航、无障碍细节。

建议下一步：

1. 用 `system/Android.bp` 编入 Android 源码，确认 privileged / `INJECT_EVENTS` / hiddenapi 策略。
2. 在真实车机验证三窗口同时运行应用、窗口 resize、触控坐标、切换清理。
3. 用 `system/make-magisk-module.sh` 生成模块，验证重启后 MySuperServer 自动以 root 常驻。
4. 接入 IME / 硬件按键注入和 framework 系统页面路由。
