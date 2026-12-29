# vivo 投屏控制（非官方 Android 客户端）

独立 Android 应用（Java，minSdk 26，几乎零第三方依赖）：通过 vivo 手机办公套件（`com.vivo.pcsuite`）在局域网开放的 `:10380` / `:10381` 服务，让**任意安卓手机**发现并连接 vivo 手机，进行投屏预览与触控/按键反控。

> **免责声明**：本项目为个人逆向协议学习与独立重实现，**与 vivo 公司无任何隶属、授权或背书关系**。没有 vivo 官方二进制文件，也没有任何账号凭据、密钥或 token 硬编码。请仅在你自己的设备和授权网络下使用。

## 已实现功能

- 中文界面：手动输入 IPv4、SSDP UDP `239.255.255.250:2200` 设备发现（`NT:vivo_connect`）、连接/断开、状态日志、配对授权指引。
- `:10380` 三步握手：`POST /version` → `POST /base-info`（`newToken` + `X-ES-HTTP-VERSION: 1`）→ `WSS /ws/heart-beat`（子协议 `["v1.hc.vivo.com.cn", connectToken]`，每 5 秒 `{"state":"normal"}`）；自签 TLS 忽略校验，HTTPS/WSS ↔ HTTP/WS 自动降级。
- `:10381` 投屏：`/mirror/screen` 发送 `SCREEN_START`，解析 `FRAME:` 封装或裸 Annex-B H.264/H.265 NALU，构建 avcC/hvcC，用 `MediaCodec` 解码到 `SurfaceView`；支持 `DEVICE_INFO:` 分辨率与 `sessionId` 跟踪、SPS/PPS/VPS 缓存补齐、分辨率变化检测、等待关键帧时发送关键帧请求。
- 输入反控：`/mirror/control` 发送 `MOUSE_EVENT`（按下/移动/抬起、归一化坐标映射到 vivo 屏幕坐标）、`KEYCODE_EVENT`（返回 4 / 主页 3 / 多任务 187 / 音量+ 24 / 音量- 25）、`SCROLL_EVENT`、`TEXT_EVENT`、`RESOLUTION_SETTINGS`、`PHONE_SCREENSHOT`、`PC_MIRROR_CONFIG` 隐私切换（字符串 `"true"`/`"false"`）。
- 优雅中文报错：IP 格式错误、连接超时、权限/授权业务码（`0004`/`0007`/`0009`/`0010`/`0016`/`0020`）、无 `:10381` 服务均给出中文说明，不崩溃。
- 单元测试：21 项纯 JVM JUnit 测试，覆盖 connectToken 计算、握手 JSON、帧解析、avcC/hvcC、控制报文、坐标映射、SSDP、WebSocket 帧编解码。

## 未实现 / 实验性 / 未验证

- **尚未在真 vivo 手机上验证投屏与反控**：开发环境只有云手机，无真实 vivo 设备，故真实握手、视频解码和触控效果均未经实机确认。
- 无 BLE/Wi-Fi Direct、扫码云端连接、USB ADB forward、文件管理、电脑模式、键鼠协同、音频输出（投屏请求中 `no_audio: true`）。
- 关键帧请求按钮发送 `{"type":"request_keyframe"}` + `RESOLUTION_SETTINGS`（best-effort，参考桌面查看器协议，未确认手机端 `/mirror/control` 必然响应）。
- `PC_MIRROR_CONFIG` 隐私过滤依赖 OriginOS `:10381` 引擎；vivo 平板通常不开放 `:10381`。
- 屏幕旋转采用 `DEVICE_INFO` 与解码输出尺寸适配，手动 90° 旋转坐标映射代码已提供但 UI 未暴露旋转开关。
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

## vivo 手机端准备步骤

1. 控制端安卓手机与 vivo 手机连接**同一个 Wi-Fi**（或连接 vivo 手机热点）；双频 Wi-Fi 建议同频段，避免 AP 隔离。
2. 在 vivo 手机打开「**办公套件** / **互传**」，允许局域网互联，保持屏幕解锁；首次使用按提示登录 vivo 账号（两端同账号通常必需）。
3. 在 vivo 手机「设置 → WLAN → 点击当前网络」查看 IP 地址，或在控制端点击「**SSDP 发现**」自动获取。
4. 在控制端填入 IP 并点击「连接」，vivo 手机弹出设备授权弹窗时点击「**允许 / 信任此设备**」；若提示 `0016` 授权超时，重新连接并及时点允许。
5. 连接成功后，可在黑色投屏区域点击/滑动/长按，或使用下方返回、主页、多任务、音量等按钮。

## 安全注意事项

`TrustAllSsl` 与 `network_security_config.xml` 为了兼容 vivo 局域网自签证书与 HTTP fallback，**关闭了 TLS 证书/主机名校验并允许明文流量**。同一局域网内的攻击者可能伪造设备端点。本应用不发送任何账号密码、云 token 或用户数据，但仍建议只在可信私有 Wi-Fi 下使用；生产化应收紧到私有网段白名单并引入证书固定。

## 协议依据与致谢

协议细节依据公开项目 **HanTangQWQ/vivo-connect-A-lightweight-client-for-vivo-Office-Kit**（MIT License，commit `77168cec`）的文档与源码重新用 Java 实现，非逐字复制；若存在衍生的消息格式/字段编排，保留原项目 MIT 致谢：

- `docs/protocol.md`：端口表、10380 三步握手、`SCREEN_START` 与 `PC_MIRROR_CONFIG` 隐私字段差异、设备边界。
- `src/vivo-connector.js`：`SHA256(pcIp[0]+randomStr(4))`、`/version`、`/base-info`、`/ws/heart-beat` 心跳。
- `src/web-mirror.js`：`extractAnnexBPayload` 帧剥离、WS 连接与子协议、`SCREEN_START` 字段、控制消息（`MOUSE_EVENT`/`KEYCODE_EVENT`/`SCROLL_EVENT`/`TEXT_EVENT`/`RESOLUTION_SETTINGS`/`PC_MIRROR_CONFIG`/`PHONE_SCREENSHOT`）。
- `public/mirror.html`：鼠标 action 0/1/2、Android keycode 映射、`mapToDeviceCoords` 坐标换算。
- `src/ssdp-scanner.js`：`M-SEARCH` 报文与 SSDP 响应解析。

本项目 LICENSE 为 MIT。
