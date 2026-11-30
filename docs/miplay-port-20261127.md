# 在 ColorOS 复刻小米妙播的小爱音箱 Pro 播放切换

2026-11-27。目标是在只有 ColorOS 手机和 LX06 音箱时，从控制中心把当前 App 的声音切到音箱，也能控制播放、移除音箱和切回手机。小米 13 Ultra 用作行为参照。本文记录的是移植分析，项目版本仍为 `0.6.0-preview`。

**该 LX06 在小米控制中心走传统 IDM 发现。** 原生妙播的设备选择、音频路由和网络发送分属不同组件。ColorOS 已有可接入的原生输出面板，小米的选择和回退行为也有明确的参考实现。要让 LX06 以原生妙播方式接收受支持播放器的声音，还需要能在目标平台运行的 MiPlay 发送端，以及能够把当前播放会话交给它的音频路由。本次找到的公开 SDK 只提供宿主选择器和投射状态。DLNA 单音箱播放有独立的验证路径。

## 1. 真机上看到了什么

小米参照机为 `ishtar`，Android 15 / API 35，构建号 `OS2.0.214.4.VOBCNXM`。从锁屏展开控制中心，点击媒体卡片自己的 `device_icon`，详情中出现了本机和小爱音箱。退出详情后恢复到原先的 Dozing 状态。前后的 `Settings.Global.miplay_audio_cast_state` 都为 0。

| 在哪里观察 | 结果 | 能确认的行为 |
|---|---|---|
| 小米手机的服务绑定 | `com.milink.service:audio` 承载 `com.xiaomi.miplay.mylibrary.MiPlayAudioService`。同机还观察到该进程绑定小米互联的 `ContinuityServiceManagerService` 和 `NetBusService` | 音频服务和互联服务都在工作。绑定存在本身不能判断某台音箱走了哪个发现分支 |
| 展开面板期间的音频进程日志 | 11:31 至 11:32，多次 `MiPlayAudioClient.onServiceFound` 回调含小爱音箱名称。对应回调的 `deviceType=4`、`hasLyraByIDM=false`、`hasLyraByMiplay=false`。同窗口出现型号 LX06 | 这次音箱由传统 IDM 上报。这里的 4 是 IDM 端点类型，面板中的 MiPlay 设备类型是 1 |
| 设备信息与播放状态 | 同名设备记录的 `lyraDeviceId` 为空，出现 `mCmdSessionState=1`、`mHasDeviceInfo=1`，`deviceConnectState` 仍为 0。设备能力解析出现 `alonePlayCapacity=1`，该音箱记录也出现 `mCanAlonePlayCtrl=1` | 获取能力和建立控制会话发生在实际投放之前。此次只查看设备列表，没有开始音频镜像或验证听感 |
| 电脑同一局域网，定向查询两个 mDNS 服务 | `_mi-connect._udp.local.` 的 SRV 记录含 LX06 型号线索，端口 56666，TXT 中 `sec=2`。本轮 `_miplay_lan._tcp.local.` 应答数为 0 | 可以据此识别广播。单凭端口或 TXT 无法判断播放连接、身份验证规则或媒体编码 |
| SSDP 设备描述和只读 UPnP 调用 | 同一地址上的 MediaRenderer 报 `Mi, Inc.`、`modelName=S12`、`modelNumber=S12`。服务描述含 AVTransport、RenderingControl、ConnectionManager、QPlay 和小米队列扩展。`GetTransportInfo(0)` 返回 `STOPPED`，`GetProtocolInfo` 的 Sink 为 `http-get:*:*:*` | 已验证标准控制面可以读通。发现阶段若只匹配 `modelName == LX06` 会漏掉这台音箱。通配 Sink 不能证明某种容器、无固定长度的 HTTP 流或无缝切换可以播放 |

同一地址只用于本轮交叉识别。实现中，DLNA 应以描述中的 UDN 维护设备身份，地址随网络更新。小米的型号表另有明确映射 `CirculateConstants.SOUND_XIAOAI_PRO = "LX06"`。小米官方也将小爱音箱 Pro 列为妙播音频投射接收设备。[小米支持设备和使用条件](https://os.mi.com/continuity/abilities/ab0006)

## 2. 小米从点击到切回的调用链

1. **打开列表。** 控制中心插件的 `MiPlayMediaPlayerAdapter.onDeviceClicked()` 调用 `showDetail`，插件创建 `QSControlMiPlayDetailContent`。详情显示时刷新媒体会话和设备，并开始监听发现。另有供音乐 App 使用的入口，SDK 的 `openRoutePicker()` 经过 MiLink 后启动 `miui.intent.action.ACTIVITY_MIPLAY_DETAIL`。在本机上该 Intent 解析到 `miui.systemui.plugin/miui.systemui.miplay.MiPlayDetailActivity`。这解释了两个入口为何能展示相同的详情视图。
2. **取得设备与当前播放器。** 插件通过 MiLink 的 Binder 取得 `AudioDeviceTokenV2`，接收 `onAudioDeviceListChangeV2`。每个设备带有自己的控制器。ViewModel 将本机、MiPlay、蓝牙和其他投放端分类展示。音频服务的 `ActiveAudioSessionManager` 监听系统活动 `MediaSession`，从播放器包名关联 UID，跟踪媒体信息与播控状态。知道曲名、进度和包名并不意味着拥有可供音箱读取的歌曲地址。
3. **发起切换。** 点击未选中的音箱，有当前元数据时调用 `IAudioDeviceController.selectDeviceWithMetaData`，否则调用 `selectDeviceWithType`。服务端入口在 `DeviceRecord.AudioDeviceControllerStub`。普通音频镜像最终进入音频服务的播放处理和 `MiplayMultiDisplayManage.onPlay`。
4. **建立第一台镜像。** `onPlay` 准备当前 UID 列表和采集参数，为目标分配端口并启动 `MirrorServer`。此时 `startCapture(null)` 先保存参数。native 层要求开始采集时才创建录音器。`multiDisplayPrepared` 将端口与目标配对，并经已有命令会话发送 `openDevice`。`multiDisplayConnected` 才上报设备连接状态 1、更新已连接集合并同步播放状态和元数据。
5. **更新勾选和音量。** 插件按设备、媒体类型分别保存选择和连接状态。`MiPlayExtentionsKt.isSelectedDevice` 要求 `selectStatus` 为 1 或 3，且 `connectionState == 1`。列表变化和 `onDeviceConnectionStateChange` 会触发重绘。`onPlay` 在建链前就可以把全局投射标志写成 1，故全局值和 Binder 返回值都不能作为 LX06 已接通的依据。UI 中的 5 秒窗口用于比较选择结果并做统计，不能当成传输超时。多台已选时，支持该能力的设备有独立音量控制。
6. **移除音箱、切回本机。** 点已选音箱走 `cancelSelectDevice()`，点本机扬声器走同一套选择接口。已有镜像时添加设备走 `addMirror`，移除一台而仍有其他设备时走 `deleteMirror`，最后一台才走 `stopMirror` 释放共享采集。断连回调更新远端状态。UI 的 `forecastNextSelectedDevices` 预期移除最后一台后回到最近的本地或蓝牙设备，没有历史记录时回本机扬声器。这是选择预测，实际落点还要看回调。

异常断线和用户主动退出也要分别处理。`multiDisplayError` 检查主动停止记录。有停止记录时报告错误并进入清理，其他情况下对特定错误码 `-6` 尝试有限次数的 `reConnectMirror`，其余错误走上报和清理。正常连接后的 `relayNeedPlay` 也先检查是否已有要求恢复播放的配置，再操作本机活动播放器。这两个分支对复刻很重要，刚被用户移除的音箱不应自动连回，原先暂停的歌曲也不应因切换设备而自行播放。

### 发现和命令连接

传统分支由 `MiPlayClient.init/startDiscovery` 创建 `IDMClient`，后者绑定独立包 `com.xiaomi.mi_connect_service/.MiConnectService`，查找 `miplay-audio` 的 IDM 服务。端点回调提供设备信息、命令连接所需的地址和端口。另一分支由 `LyraClient` 通过 Continuity / NetBus 发现设备。支持 Lyra 的设备在相应条件下会交给该分支处理，避免重复上报。两条路径均使用小米互联组件。

本台 LX06 的运行记录与传统分支吻合。`MiPlayAudioService.startCommandChannel` 对带 Lyra 标识的设备另用对应会话材料。账号变更时也有面向特定能力设备的 `VerifySameAccount` 调用。已有证据既不能把 Lyra 列为这台音箱的必经环节，也不能据此推断一台独立的 ColorOS 发送端已具备建立受信会话的条件。

## 3. 音频来自哪里，哪种播放可以接力

| 功能 | 实际承担方 | 对复刻的影响 |
|---|---|---|
| 手机当前音频投向音箱 | `MiplayMultiDisplayManage → MirrorServer → CaptureService.runMultiCaptureAudio → MicRecorder → MiuiRecorder`。正常路径将活动 UID 对应的音频交给编码器。此版准备 48 kHz、双声道、PCM 16 位，AAC 编码路径加 ADTS，再交给 `MultiMirrorControl` 和 `libaudiomirror-jni.so` | 播放器和进度仍在手机，可以跟随源 App 变化。网络库内可见 RTSP、RTP 和 WFD 相关实现，本次未建立媒体流，实际协商参数及延迟待测 |
| 音箱自己的播放器 | 音箱报告独立播放能力，控制端另有 `aloneMediaPlayer*` 命令，如播放、暂停、上一首、下一首、跳进度和读取状态 | 需要区分手机播放会话与音箱队列。能控制音箱曲库，不能推出任意第三方音乐 App 的当前曲目都可交给它继续播放 |
| 应用把内容交给接收端 | `external.MediaControlImpl.play` 接收应用提供的 URL、元数据和位置，调用 `openAVDevice`。这套实现还包含面向视频的能力判断和结束接力后恢复镜像的流程 | 需要内容提供方配合以及接收端能力。不能把这条 URL 流转路径作为普通音频点击 LX06 的通用实现。提交成功后仍需远端的播放状态 |

### 小米与 ColorOS 的采集接口

MiLink 调的是 HyperOS 的 `miui.media.MiuiAudioPlaybackRecorder`。继续查看真机的 `miui-framework.jar`，其 `createRecorder` 内部确实使用系统 `MediaProjection`，并用匹配媒体用途与 UID 的 `AudioMix` 注册 `AudioPolicy`、创建录音端。`updateUid` 更新混音规则，`releaseRecorder` 注销策略。MiLink 中另有旧式 `REMOTE_SUBMIX` 分支，屏幕镜像里的 VirtualDisplay 属于另一条路径。普通 App 申请屏幕共享授权并不能自动获得上述系统音频路由行为。

两边的 framework DEX 给出了一个可直接复核的差异。小米的 `AudioMix.Builder` 定义了录音类调用的 `setPriority(int)`。PMA120 同版 `framework.jar` 中相同 Builder 定义了 `setFormat`、`setRouteFlags`，没有 `setPriority`。在检查的三个 ColorOS 框架 JAR 中也没有小米录音类的定义。把这份录音类和原生库原样复制，会遇到具体的方法链接问题。小米真机上 MiLink 实际获授 `CAPTURE_AUDIO_OUTPUT`、`MODIFY_AUDIO_ROUTING`、`MANAGE_MEDIA_PROJECTION`。ColorOS 上经过授权、行为等价的系统音频输出能力仍需从目标端验证。

公开的 `AudioPlaybackCapture` 可用于用户授权且源应用允许的音频。它复制播放数据，本机扬声器是否仍出声必须单独验证。源应用采集策略、媒体用途、用户资料和授权撤销都会影响结果。仅将媒体音量调为零无法证明远端有声、本机无声或回切后音量正确。[Android 播放音频采集说明](https://developer.android.com/media/platform/av-capture)

小米列出的应用侧接口包括 `supportMiPlay`、`openRoutePicker` 和投射状态读取。现场 MiLink 的 `CoreService` 在 `:audio` 进程提供 Binder，`MiPlayServiceAgent` 对设备查询、扫描等内部操作另做调用方签名检查。`mi_connect_service` 使用小米系统的共享 UID。公开 AAR、MiLink 单个 APK 或镜像 JNI 库都没有提供完整的跨厂商发送端。即使 JNI 库的直接动态依赖可以满足，它仍需上层提供音频、命令会话和目标管理。[小米音频 SDK 开发指南](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1944)

## 4. ColorOS 原生“播放设备”接在哪里

从离线保存的 PMA120 `17.0.1.200(CN01)` 固件核对。SystemUI 17.99.02 的 SHA-256 与项目 11 月 27 日基线完全一致。

| 环节 | 在目标版本中定位到的实现 |
|---|---|
| 点控制中心媒体卡片的输出按钮 | `MediaActionBinderKt$mediaSwitcherAction$targetAction$1.run → MediaOutputDialogManager.create`，传入当前 `MediaData.packageName`。以 `OUTPUT` 创建或复用 `MediaSwitchingController` |
| 打开、刷新和关闭页面 | `OplusMediaSwitchingDialog.showSysUIDetailDialog → OplusMediaOutputPageController.createDetailView → OplusMediaOutputSwitchingPage`。页面显示时启动 controller，关闭时停止。设备列表来自 SettingsLib 的 `LocalMediaManager / RouterInfoMediaManager` |
| 形成可显示列表 | `InfoMediaManager.getAvailableRoutes` 合并当前 session 的已选、可选和可转移路由，按 route ID 与去重标识处理。源 App 提供 `RouteListingPreference` 时还有单独的展示与排序逻辑 |
| 点设备和收到结果 | `MediaOutputAdapterBase.MediaDeviceViewHolderBase.transferOutput → MediaSwitchingController.connectDevice → LocalMediaManager.connectDevice → RouterInfoMediaManager.transferToRoute → MediaRouter2.transferTo`。成功和失败分别回到 `onSelectedDeviceStateChanged`、`onRequestFailed` 并刷新页面 |

ColorOS 针对当前媒体 App 调用 `MediaRouter2.getInstance(context, packageName, user)`，得到代理路由器。`ProxyMediaRouter2Impl.createRouteCallbackRecord` 直接使用 `RouteDiscoveryPreference.EMPTY`，其 `registerRouteCallback()` 方法体为空。真正的包级发现偏好由 `onDiscoveryPreferenceChangedOnHandler` 从目标包的更新接收。`getRoutes()` 返回经过偏好过滤的列表。只改 SystemUI 在注册回调时传入的参数，不能启动该包的远程音频发现。

服务端的 `MediaRoute2ProviderServiceProxy.shouldBind` 也有独立条件。对没有现有 session 的普通 Provider，仅有页面的 `requestScan()` 并不充分，需要适用的、含有 feature 的发现请求。本版 `MediaRoute2ProviderWatcher` 创建普通服务代理时，系统级媒体路由支持值为 false。新建远端 session 时，`MediaRouter2ServiceImpl.requestCreateSessionWithManagerLocked` 还会查找源播放包对应的 router，找不到就回报失败。即便 Provider 成功收到建会话请求，输入也是客户端包名、目标 route 和 hints，PCM 或一条可播放 URL 仍需播放后端提供。[Android 媒体路由](https://developer.android.com/media/routing) · [MediaRoute2ProviderService](https://developer.android.com/reference/android/media/MediaRoute2ProviderService)

主动使用 MediaRouter2、声明远程音频发现的播放器，可优先验证标准 Provider，并沿用原生选择与音量回调。要覆盖只提供 `MediaSession` 的普通播放器，可以在现有模块的 SystemUI 作用域内给**原生输出页**增加桥接音箱项，把这一项的点击交给模块播放后端。后端报告连接、失败或断开时再更新该项。本机、蓝牙和已有厂商路由由 ColorOS 处理。这个设计仍需目标真机验证。

## 5. 实现顺序与验收边界

原生发送端的最小验证应围绕这台 LX06。先取得其正常 IDM 设备与命令会话，再给发送端一段由测试 App 自己产生的音频。这样可以分别核对命令已受理、镜像已连接和音箱确实发声。该步通过后再接其他播放器的 UID 和输出切换，即使失败也能区分传输问题和系统音频路由问题。

DLNA 路线则由音箱主动读取 URL。有限长度媒体先走 `SetAVTransportURI → Play`，结合音箱发起的 HTTP 请求和 `GetTransportInfo` 判断是否开始播放。独立 URL 的进度与音量分别对应 AVTransport 的 `GetPositionInfo / Seek` 和 RenderingControl 的 `GetVolume / SetVolume`。实时镜像时，上一首、下一首、歌曲内跳转应发给手机源播放器。若内容由音箱自己播放，切回同首歌曲还需要源应用能重新打开该内容并定位，仅停止音箱不足以恢复播放进度。

| 阶段 | 可以实施的工作 | 通过的判据 |
|---|---|---|
| 先验证系统面板 | 用模块自己的测试播放器和可控的测试 route 校验普通 Provider，再以一个只提供 MediaSession 的播放器检验原生页桥接项 | 设备只出现一次。点击后有连接中、完成和失败三种可区分结果。关闭再开仍显示同一会话。失败和过期回调都能恢复正确选中项 |
| 原生妙播单音箱 | 在有目标平台可用、经过授权的 IDM / MiPlay 发送组件和音频路由条件下，先打通一个自有测试音源与 LX06 的完整镜像链。该机型优先验证传统 IDM | 有目标设备的连接回调，音箱实际发声，本机输出符合预期，暂停、恢复、调音量和主动切回均可复现。再测试源 App 切换和异常断网 |
| 独立验证 DLNA 兼容播放 | 先用音箱可达、受控的有限长度媒体 URL。通过后再测持续 HTTP 音频流及音箱真正接受的编码、容器、缓冲与断流行为 | 以音箱实际取流、播放状态及出声共同判定。记录首音时间、是否双响、停止是否拖尾、切回后的本机音量。对可接力的 URL 验证进度，对实时流验证源播放器播控 |
| 完整复刻的回归 | 单音箱通过后分别覆盖锁屏、App 切换、源 App 暂停、音量、Wi-Fi 丢失、重连、最近蓝牙设备回退、音箱独立队列和多音箱同步 | 回退只撤销本次接管的输出。曲名与进度对应真实播放者。多台音箱中移除一台时其余继续，最后一台释放采集。多机时钟和同步误差需实际测量 |

现阶段可直接着手的是面板状态和会话边界。原生 MiPlay 的 ColorOS 发送能力、DLNA 实时音频格式和端到端延迟均没有实测结论。此轮未启动真实播放、安装模块或连接 ColorOS 手机。

### 2026-11-30 补充：镜像流的时钟同步与后台冻结

LX06 收到镜像流后，按与发送端同步的时钟安排每帧的播放时刻。只送 RTP/TS 而不提供时钟时，音箱回报 `first-audiopcm`、状态为 2，但只播开头约 1 秒。以下结构来自小米参照机 MiLink 的 `libaudiomirror-jni.so`（arm64，按符号与引用字符串定位）。

| 环节 | MiLink 发送端的做法 | 定位 |
|---|---|---|
| 授时服务 | UDP，IP_TOS 0xfc。每收到 40 字节请求，在偏移 0x18 写接收时刻、0x10 写发送时刻（`ALooper::GetNowUs`，小端微秒），其余字段原样回送。LX06 的请求在 0x00 放自己的时间、0x20 放序号 | `TimerService::Init` / `TimerService::Sync` |
| 告知端口 | M1 OPTIONS 追加 `wfd_timer_server_port:%u:%d`（IPv4 按主机序的无符号整数）和 `lib_version: audio-display-release2.1 2.1.4111518`。音箱 `onOptionsRequest` 用 `%u:%d` 解析后启动 TimerClient 并立即对时 | `WifiDisplaySource::sendM1`、`WifiDisplaySink::onOptionsRequest` |
| 时间偏移 | `TimeOffset = 服务端当前时间 − sendPos + playDelayTime`，`playDelayTime` 默认 1 000 000 µs。回复 SETUP 前以 `TIME_OFFSET rtsp://localhost/wfd1.0 RTSP/1.0` 请求的 `TimeOffset:` 头发送，音箱回 200。PLAY/PAUSE 触发里另有 `wfd_timeoffset:` 用于续播和切换音源 | `MultiMirrorDisplay::updateTimeOffset`、`WifiDisplaySource::onSetupRequest` / `sendTimeOffset` / `sendTrigger` |

电脑端对同一台 LX06 做了 A/B 实测：不带授时，音箱一次也不对时；带授时后音箱在 M1 之后立即开始对时（10 秒内约 30 次），10 秒提示音完整播放。模块在 MiPlayService 进程里实现授时服务，因为 SystemUI 没有 `ACCESS_LOCAL_NETWORK`，Android 17 的本地网络限制会拦截它到 192.168.x 的流量。

同一轮真机日志还确认：mediaPlayback 前台服务不能阻止 ColorOS HANS 冻结模块进程。冻结时会执行 `destroyAllSocketForUid`，命令通道、RTSP 和授时连接一并断开，SystemUI 的 3 秒看门狗随即切回手机。HANS 只按其重要性规则豁免，如音频焦点、导航、白名单和用户的「完全允许后台行为」。开启后者后，连续推流超过 50 秒未再被冻结。

### 样本指纹和复核方法

| 样本 | 版本或位置 | SHA-256 |
|---|---|---|
| MiLinkOS2CN.apk | `com.milink.service` 16.3.0.3.2504181951 | `57b60092173b0e9f9d0519ab16383f3c7c50773a95a96ab9f0aaa462b493912c` |
| mi_connect_service.apk | `com.xiaomi.mi_connect_service` 4.2.127.10 | `8e3fd4d71f3be0f2a801182f9b9940a0bc666ff54835ee054a105e4f33da9877` |
| MIUISystemUIPlugin.apk | `miui.systemui.plugin` 16.0.4.28.1 | `115f7ac9e04d7e0a4f9bc73fa53af0b507dfbaf2d0a272d5d4a15d9e5dcb3e02` |
| MiuiSystemUI.apk | `com.android.systemui` 20240808.0 | `b3ab2f306bf5e62917adb03e39661733a757cd277275134df7fa220e932b694c` |
| 小米 miui-framework.jar / framework.jar | 私有录音类 / Android 音频类 | `f9cf4e6eba1b0dc22b539d0cad3f8e287a1ebdb8080686e59a11b302cd284260` / `43cbed81163c8744a5c0c2af7060a5e2e96962a22260d2343bb5143f11f56432` |
| ColorOS SystemUI.apk | PMA120，17.99.02 | `5d9f6bb80f56267f1139e152dae8bafb8d7da35d614db4db87e095c8b895acec` |
| ColorOS framework.jar / services.jar | 同批 PMA120 样本 | `504ca4bf13cec52f4ba7c4e65087fcd60d4738ab26472800d6cad66c1df75dba` / `016c7b843d52c69531f4713361076b40228f2fe49d0404f76e2bd4f5c7483306` |

四个小米 APK 均与手机分区文件的 SHA-256 对过。MiLink 和小米互联通过本机 `apksigner` 校验。该参照机的 SystemUI 和插件由 `apksigner` 报 v3 内容摘要不匹配，UI 结论以本机实际显示和该机字节码为准。静态检查使用包内 Manifest、DEX 方法表、JADX 定位到的具名方法与 ELF 直接依赖。JADX 的 MiLink 全包反编译有未成功的方法。上表给出位置和指纹，便于后续固件按类名、方法和设备回调复核。
