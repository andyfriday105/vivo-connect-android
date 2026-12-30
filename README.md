# vivo 投屏控制（非官方 Android 客户端）

独立 Android 应用（纯 Java，minSdk 26，几乎零第三方依赖）：通过 vivo 手机办公套件（`com.vivo.pcsuite`）在局域网开放的 `:10380` / `:10381` 服务，让**任意安卓手机**发现并连接 vivo 手机，进行全屏投屏预览与触控/按键反控。原始 M-SEARCH 只能尽力探测已开放的服务，不能替代桌面端原生近场唤醒桥接。

当前版本：**v0.1.10**（versionCode 11）。

> **免责声明**：本项目为个人逆向协议学习与独立重实现，**与 vivo 公司无任何隶属、授权或背书关系**。没有 vivo 官方二进制文件，也没有任何账号凭据、密钥或 token 硬编码。请仅在你自己的设备和授权网络下使用。

## 已实现功能

- 中文界面：手动输入 IPv4（支持全角/中文标点粘贴清洗）、SSDP UDP `239.255.255.250:2200` 设备发现（`NT:vivo_connect`，被动监听 + 逐网卡主动 M-SEARCH 3 次 + 广播兜底，输出每网卡发包/收包统计）、连接/断开、状态日志、连接诊断、复制/分享日志、配对授权指引。
- **连接前探测**：`10380` 平时可能处于休眠，点「连接」会先向目标 IP 单播 + 组播 `239.255.255.250` + 广播 `255.255.255.255` + 子网广播发送 M-SEARCH 并轮询 TCP 10380，UDP 套接字绑定到本机 LAN 地址，最多等待约 12 秒；TCP 已开放时跳过等待。桌面端官方 `es-ssdp`/`es-ble` 的真正唤醒由 Windows `vivoesService` 原生桥接完成，纯 APK 内无法复制该流程。
- `:10380` 三步握手：`POST /version`（3 次重试，每次 5s 超时、间隔 1.2s；仅 TLS 类错误才由 HTTPS 降级 HTTP）→ `POST /base-info`（等待用户点手机端「允许」，读超时 45s）→ `WSS /ws/heart-beat`（子协议 `["v1.hc.vivo.com.cn", connectToken]`，每 5 秒 `{"state":"normal"}`）；自签 TLS 忽略校验。
- `:10381` 投屏：`/mirror/screen` 发送 `SCREEN_START`，解析 `FRAME:` 封装或裸 Annex-B H.264/H.265 NALU，构建 avcC/hvcC，用 `MediaCodec` 解码到 `SurfaceView`；支持 `DEVICE_INFO:` 分辨率与 `sessionId` 跟踪、SPS/PPS/VPS 缓存补齐、分辨率变化检测、等待关键帧时发送关键帧请求；旋转/全屏切换导致 Surface 重建时自动重建解码器并请求关键帧。
- **沉浸式全屏投屏**：连接即进入全屏（也可用「全屏预览」在未连接时预览布局）；隐藏状态栏/导航栏（API 30+ `WindowInsetsController`，API 26–29 兼容旧 flag），`SurfaceView` 按视频宽高比等比 fit + letterbox 黑边，不拉伸；触摸坐标映射会扣除黑边偏移与缩放，黑边区域点击忽略。悬浮控制条（返回/主页/多任务/音量+/音量-/断开/退出全屏）半透明自动隐藏，双击屏幕或点击上下边缘唤出，控制条外触摸继续转发给 vivo 手机。系统返回键全屏时先退出全屏（保持连接），非全屏时正常退出；「断开」同时退出全屏。
- 输入反控：`/mirror/control` 发送 `MOUSE_EVENT`（按下/移动/抬起、归一化坐标映射到 vivo 屏幕坐标）、`KEYCODE_EVENT`（返回 4 / 主页 3 / 多任务 187 / 音量+ 24 / 音量- 25）、`SCROLL_EVENT`、`TEXT_EVENT`、`RESOLUTION_SETTINGS`、`PHONE_SCREENSHOT`、`PC_MIRROR_CONFIG` 隐私切换（字符串 `"true"`/`"false"`）。
- 分阶段连接日志：`[1/6]` 唤醒/TCP 10380、`[2/6]` TLS 探测、`[3/6]` `/version`、`[4/6]` `/base-info`（提示看 vivo 手机点允许）、`[5/6]` 心跳 WS、`[6/6]` 10381 投屏；每阶段给出成功/失败原因与异常类名/message，token 只显示前 8 位。
- 「连接诊断」按钮：对输入 IP 依次探测 TCP 10380/10381（区分 refused/timeout/成功并带耗时）、TLS 握手、`POST /version`（HTTP 状态与 body 片段）、一轮 UDP SSDP（发/收包数），中文逐行输出结论与排查清单。
- 优雅中文报错：IP 格式错误、TCP 拒绝（10380 休眠/未开办公套件）、TCP 超时（非同 Wi-Fi/AP 隔离/IP 错）、TLS 失败、HTTP 状态、业务码（`0004`/`0007`/`0009`/`0010`/`0016`/`0020`），失败自动回到主界面显示完整日志，不崩溃。
- 单元测试：31 项纯 JVM JUnit 测试，覆盖 connectToken 计算、握手 JSON（`pcSystemType` 字符串、`connectionId` 格式）、header 拆分、帧解析、avcC/hvcC、控制报文、坐标映射、letterbox 坐标换算、SSDP 报文/解析（含原生最小 `RESPONSE` 与旧固件头格式）、WebSocket 帧编解码、本机 IP 同网段选择、全角 IP 清洗、TLS 降级分类、唤醒目标地址。
- 本地协议验证工具：`tools/mock_vivo.py`（Python 自签 TLS `:10380` + WSS 心跳 + `:10381` 投屏/控制 + UDP 2200 SSDP），仅用于验证客户端协议逻辑，不代表真 vivo 设备行为。

## 真机排查（重点：10380 平时休眠）

按参考项目 `docs/protocol.md` 与 `src/vivo-connector.js`，vivo 手机端 `:10380` 服务**平时处于休眠状态**，所有近场发现/唤醒方式的目标都是获取 IP 并拉起 `10380`。因此「直接输入 IP 点连接失败」很可能是前置条件未满足，而不是 IP 输错：

1. **服务需先处于活动状态**：在 vivo 手机上打开「办公套件 / 互传」并进入连接电脑页面；官方 `ES-SSDP` 模式下，桌面端原生 `vivoesService` 通过 `connectSSDP` 拉起 `10380`，APK 发出的原始 M-SEARCH 不能替代这一步。保持手机解锁、电脑端或手机办公套件尚未关闭连接后，再立即在 APK 填 IP 重试。
2. 两台手机连接**同一个 Wi-Fi**（建议同 2.4G/5G 频段），关闭路由器 AP 隔离、访客网络或客户端隔离。
3. IP 以 vivo「设置 → WLAN → 点击当前网络」显示为准；不要填网关地址。也可以在控制端点「SSDP 发现」，发现后点设备行填入 IP。
4. vivo 两端尽量登录**同一个 vivo 账号**；vivo 平板通常不开放 `:10381` 投屏服务。
5. 点「连接」后**看 vivo 手机屏幕**，出现授权弹窗时及时点「允许 / 信任此设备」（`/base-info` 最多等待 45 秒）；若提示 `0016` 表示授权超时，重新连接并及时点允许。
6. 失败时回主界面看分阶段日志，或点「**连接诊断**」按步骤定位：TCP 拒绝 → `10380` 休眠/未开办公套件；TCP 超时 → 网络不通/AP 隔离/IP 错；TLS 失败 → 证书/协议不匹配；HTTP/业务码 → 手机端拒绝或授权问题。
7. 仍失败请点「**复制日志**」或「**分享日志**」把完整日志发给开发者；日志中 token 只保留前 8 位，不含完整凭据。

> Android 14+ 部分 ROM 需要 `ACCESS_FINE_LOCATION` 才允许应用读取 Wi-Fi SSID/扫描结果；本应用不读取 SSID，也不申请定位权限，SSDP 依靠组播/广播套接字与 MulticastLock。若某些 ROM 仍拦截组播，请优先尝试手动输入 IP 并确保已按上面步骤唤醒 `10380`。

## 全屏行为说明

- 点「连接」或「全屏预览」进入沉浸式全屏；全屏时隐藏状态栏/导航栏，画面等比缩放居中并留黑边（不拉伸）。
- 触摸投屏区域：单击/长按/滑动转发到 vivo 手机；落在黑边区域忽略。
- 悬浮控制条默认显示 4 秒后自动隐藏；双击屏幕或点击屏幕上下边缘（约 20dp 区域）再次唤出；控制条区域外触摸仍转发。
- 系统返回键：全屏时**先退出全屏，不断开连接**；再按一次才退出应用。控制条「退出全屏」同样保持连接；控制条「断开」会断开并返回主界面。
- 旋转屏幕会重算等比显示矩形；Surface 销毁时暂停解码器，重建后重新配置并发送关键帧请求。

## 未实现 / 实验性 / 未验证

- **单机自环回测试时「能看不能摸」**：若 APK 与被控 vivo 手机是同一台设备，触摸注入会落回本 App 自身窗口，视觉上无响应——这是拓扑假象，非缺陷；触控反控管线已实测工作（触摸点击/滑动日志+MOUSE_EVENT 发出）。请将 APK 安装到**第二台 Android 设备**（平板/另一台手机）进行真实跨设备操控，详见 [docs/real-device-test.md](docs/real-device-test.md) §8。
- 无桌面端 `vivoesService` 原生近场桥接：`es-ssdp` / `es-preconnect` / `es-ble` 发现与 `connectSSDP` 唤醒依赖 Windows 原生服务及其私有信令，APK 只能直连已经开放的 `:10380`；无 BLE/Wi-Fi Direct、扫码云端连接、USB ADB forward、文件管理、电脑模式、键鼠协同、音频输出（投屏请求中 `no_audio: true`）。
- 关键帧请求按钮发送 `{"type":"request_keyframe"}` + `RESOLUTION_SETTINGS`（best-effort，参考桌面查看器协议，未确认手机端 `/mirror/control` 必然响应）。
- `PC_MIRROR_CONFIG` 隐私过滤依赖 OriginOS `:10381` 引擎；vivo 平板通常不开放 `:10381`。
- 屏幕旋转按视频尺寸自动适配横竖屏；手动 90° 旋转坐标映射代码保留，但 UI 未暴露手动旋转开关。
- 自签名 TLS 全局忽略校验且 LAN 明文放行（详见下面安全注意事项）。

## 构建与安装

```bash
# JDK 17 + Android SDK 34 + Gradle 8.9
gradle assembleDebug test --no-daemon \
  -Pandroid.aapt2FromMavenOverride=/usr/bin/aapt2   # 仅当本机 aapt2 与 AGP 版本不匹配时需要

adb connect 127.0.0.1:5555
adb -s 127.0.0.1:5555 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s 127.0.0.1:5555 shell am start -n com.vivoconnect.android/.MainActivity
```

也可直接使用 GitHub Actions（`.github/workflows/build.yml`）构建并下载 Debug APK，或在 `workflow_dispatch` / `v*` tag 触发的 Release 中获取 `app-debug.apk`。

本地协议验证（可选，仅开发机）：

```bash
python3 tools/mock_vivo.py --host 0.0.0.0 --events /tmp/mock_vivo_events.log
```

## 安全注意事项

`TrustAllSsl` 与 `network_security_config.xml` 为了兼容 vivo 局域网自签证书与 HTTP fallback，**关闭了 TLS 证书/主机名校验并允许明文流量**。同一局域网内的攻击者可能伪造设备端点。本应用不发送任何账号密码、云 token 或用户数据，但仍建议只在可信私有 Wi-Fi 下使用；生产化应收紧到私有网段白名单并引入证书固定。

## 协议依据与致谢

协议细节依据公开项目 **HanTangQWQ/vivo-connect-A-lightweight-client-for-vivo-Office-Kit**（MIT License，commit `77168cec`）的文档与源码重新用 Java 实现，非逐字复制；若存在衍生的消息格式/字段编排，保留原项目 MIT 致谢：

- `docs/protocol.md`：端口表、10380 三步握手、`:10380` 休眠与唤醒说明、`SCREEN_START` 与 `PC_MIRROR_CONFIG` 隐私字段差异、设备边界。
- `src/vivo-connector.js`：`SHA256(pcIp[0]+randomStr(4))`、`connectionId` 格式 `${randomAlnum(4)}_${timestamp}`、`/version` 3 次重试与 5s 超时、`/base-info` header 拆分、`pcSystemType` 映射、`/ws/heart-beat` 心跳。
- `src/ssdp-scanner.js`：被动 2200 + 逐网卡主动临时端口、M-SEARCH 3 轮（0/800/1700ms）、TTL/loopback 设置、响应解析。
- `src/web-mirror.js`：`extractAnnexBPayload` 帧剥离、WS 连接与子协议、`SCREEN_START` 字段、控制消息（`MOUSE_EVENT`/`KEYCODE_EVENT`/`SCROLL_EVENT`/`TEXT_EVENT`/`RESOLUTION_SETTINGS`/`PC_MIRROR_CONFIG`/`PHONE_SCREENSHOT`）。
- `public/mirror.html`：鼠标 action 0/1/2、Android keycode 映射、`mapToDeviceCoords` 坐标换算。

此外，对官方 `vivoesService` 原生二进制字符串表的逆向交叉验证了 SSDP 线协议（`M-SEARCH`/`NOTIFY`/`RESPONSE` 报文模板、旧固件头格式、`compatGsonStr` JSON 字段、`connectSSDP` 唤醒语义），完整证据与字段对照见 [docs/ssdp-reverse.md](docs/ssdp-reverse.md)。

真机（vivo X50 / Android 13）实测验证了 10380 握手、`req_authrity` 投屏授权与 10381 镜像通道的线上行为（含 `res_authrity` 无冒号响应格式、锁屏业务码 `0007`、解锁态自动授权无弹窗、`SCREEN_START` 后 H.264 流直通），完成了 APK 端到端验证（v0.1.10：修复授权后 10381 秒级启动延迟导致的连接竞态，投屏画面 1080x2376 稳定出流），并实证触控反控管线（`adb input tap/swipe` 注入 → logView「触摸点击/滑动 …耗时 Xms」→ `MOUSE_EVENT` 经 `/mirror/control` 发出；协议层 MOUSE_EVENT/KEYCODE_EVENT 注入此前已验证能打开手机 App、返回桌面），详见 [docs/real-device-test.md](docs/real-device-test.md)。

本项目 LICENSE 为 MIT。
