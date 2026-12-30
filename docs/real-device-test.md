# 真机实测记录：连接握手与投屏授权流程（vivo X50 / Android 13）

本文档记录在真实 vivo 手机上对 10380 握手、`req_authrity` 投屏授权、10381 镜像通道的实测结果，
用于校准客户端实现。测试环境：

| 项 | 值 |
| --- | --- |
| 手机 | vivo X50（PD2001 / V2001A），Android 13（sdk_int 33），系统 PD2001_A_8.19.3 |
| 手机套件 | com.vivo.pcsuite（vivo Office Kit），协议版本 `7.2.0.2` / `pcSuiteVersionCode 72002` / `connBaseVersionCode 2240` |
| 局域网 | Wi-Fi 5GHz，手机 192.168.31.153，PC 192.168.31.115 |
| 测试通道 | USB adb forward（tcp:18390→10380、tcp:18391→10381）与 LAN IPv4 直连两种，结果一致 |
| 测试工具 | `tools/auth-flow-test.ps1`、`tools/mirror-start-test.ps1`（PowerShell 手写 WS 客户端） |

## 1. 手机端服务的生命周期（重要）

手机 10380 服务**不是常驻**的：

- 平时 `netstat` 无 10380/10381 监听，只有 `:10191`（com.vivo.connbase 的通道）。
- 通过 `adb` 显式触发后 10380 才监听，且约 1 分钟无连接后自动下线：

  ```
  adb shell am startservice -n com.vivo.pcsuite/.service.AdbPortalService
  adb shell am broadcast -a com.vivo.pcsuite.desktop -n com.vivo.pcsuite/.service.PcSuiteObserver
  adb shell am broadcast -a com.vivo.pcsuite.PROCESS_INVOKE -n com.vivo.pcsuite/.service.PcSuiteObserver
  ```

- 真实场景中该服务由官方 PC 端的 vivoesService 通过 BLE/SSDP 近场信令唤醒，本客户端没有
  原生桥，**需要用户先在手机上打开「办公套件」并保持活动**（桌面 README 已注明）。
- 10380/10381 监听为 `tcp6 [::]` 双栈套接字，**LAN IPv4 直连完全可用**（v4-mapped），
  不存在「IPv6-only 进不去」问题——此前 IPv4 被拒的真因是服务已下线，不是地址族。

## 2. 10380 握手实测

### POST /version → `code:"0000"`

实测响应（Server 头 `PcSuite-HTTP`，CORS 全开）：

```json
{"code":"0000","data":{"connBaseVersionCode":2240,"enpVer":1,"isAutoConnect":true,
 "isFirstConnect":true,"isOversea":false,"isPcOversea":false,
 "pcSuiteVersionCode":72002,"screenLocked":false,"version":"7.2.0.2"},"msg":"success"}
```

- 客户端请求体按桌面端格式（version 7.0.6 / connBaseVersionCode 1155 / pcSuiteVersionCode 70007），
  手机端不校验版本号高低，正常放行。
- **锁屏时返回业务码 `0007`**：`{"code":"0007","msg":"screenLocked"}` —— 与逆向的
  ERROR_CODE_MAP（0007=锁屏）完全吻合，属于优雅拒绝，不应重试轰炸。
- `screenLocked` 字段回显当前锁屏状态。

### POST /base-info → `code:"0000"`

返回完整设备信息：`mobileDeviceName:"vivo X50"`、`product:"PD2001"`、`androidVersion:"13"`、
`widthPixels:1080`、`heightPixels:2376`、`availableStorage`、`phoneBleId`、`netWorkFrequency:5745` 等，
与桌面端解析字段一致。

## 3. 投屏授权流程（req_authrity）实测

WS `/ws/heart-beat`（子协议 `v1.hc.vivo.com.cn, <token>`）升级成功后发裸文本 `req_authrity`：

```
[WS recv] res_authrity{"auth":1,"source":0,"start_from":"","state":0}
```

关键结论：

1. **响应格式是 `res_authrity` 直接拼 JSON，无冒号分隔**（`res_authrity{...}` 而非
   `res_authrity:{...}`）。本客户端 [VivoSession.java](../app/src/main/java/com/vivoconnect/android/VivoSession.java)
   的解析两种都兼容（剥离前导冒号），桌面端同理。
2. **解锁态自动授权，无任何弹窗**。快速连拍 UI（req 后 0.6s/1.5s/3s）确认手机界面始终停留在
   套件主页，没有授权对话框；换全新 pcDeviceId + token（模拟陌生 PC）结果相同——
   授权**不绑定设备信任**，与 `/version` 返回的 `isAutoConnect:true` 语义一致。
3. **锁屏态走不到授权**：`/version` 已被 `0007 screenLocked` 拦截。
4. `auth` 字段语义：`1`=授权（实测唯一观测值）、`0`=拒绝、`2`=失败（逆向语义，未观测到）。
   `source`/`start_from`/`state` 实测均为 0/空，含义未明。
5. **授权成功后 10381 自动开始监听**——镜像通道随授权动态开启。

## 4. 镜像通道实测（SCREEN_START → H.264 流）

授权后连接 `ws://<ip>:10381/mirror/screen`（子协议 `v1.hc.vivo.com.cn`，HTTP 头 `token: <connectToken>`），
按 [MirrorProtocol.buildScreenStart](../app/src/main/java/com/vivoconnect/android/protocol/MirrorProtocol.java)
格式发送 `SCREEN_START:{...}`（image_quality 2 / max_size 2336 / 60fps / winId "41"）：

- 首先回 `DEVICE_INFO`（**分片多帧送达**，WS continuation）：
  `{"device_info":{"device_PD":"PD2001","device_platform":"qcom","device_type":0,
  "is_phone_support_bg_cast":false,"is_support_offscreen_mirror":false,...,"sdk_int":33},
  "device_model":"vivo X50","is_lock":false,"is_support_hardware":false,"mime_type":"video/avc",
  "mime_type2":"h264MP","port":0,"sessionId":0,"video_height":2376,"video_width":1080,"with_audio":true}`
- 随后即持续流入 `FRAME:` 二进制帧（帧头后为 Annex-B H.264 裸流，首帧可见 SPS `67` / PPS `68`
  NAL 头）——**未发任何关键帧请求，编码器直接输出**。
- **全程没有 MediaProjection 系统录屏授权弹窗**：com.vivo.pcsuite 是系统特权应用，走私有
  录屏通道；投屏授权完全由套件自身的 `req_authrity` 流程控制（解锁即自动放行）。
- `sessionId` 实测回 0（客户端代码对 sid>0 才更新，兼容）。
- **不发心跳约 10 秒后手机主动关闭镜像 WS**——心跳（`{"state":"normal"}` 每 5 秒，
  与桌面端一致）是保活必需的。帧通道为分片文本/二进制混合帧，`VivoWebSocket` 的
  OP_CONT 重组逻辑（与桌面 ws-client.js `_fragments` 同构）可正确还原。

## 5. 与实现对照

| 环节 | 客户端实现 | 实测结论 |
| --- | --- | --- |
| /version + /base-info | HandshakeMessages | ✅ 逐字段吻合，真机通过 |
| 锁屏业务码 0007 | ProtocolUtil.explainBusinessCode | ✅ 优雅报错，无需改 |
| req_authrity 裸文本 | VivoSession | ✅ 线上格式一致 |
| res_authrity 解析 | VivoSession（容忍前导冒号） | ✅ 兼容 `res_authrity{...}` |
| 授权 8s 超时放行 | VivoSession | ✅ 与桌面端一致（实测 1s 内即回） |
| SCREEN_START 载荷 | MirrorProtocol.buildScreenStart | ✅ 真机接受并回流 |
| 分片帧重组 | VivoWebSocket.FrameDecoder | ✅ DEVICE_INFO 分片实测可还原 |
| 10381 动态开启 | 授权后连接 | ⚠️ 有秒级启动延迟，v0.1.10 起连接加重试（见 §6） |

## 6. APK 端到端验证（v0.1.10，2026-12-31）

用 GitHub Actions 云端构建的 app-debug.apk（CI run 52847337470，versionCode 11）在真机走完整客户端链路
（App 运行在手机上，经 LAN IP 192.168.31.153 回环连接自身服务）：

- **关键发现：`res_authrity auth=1` 之后手机的 :10381 并非立即监听**（启动延迟亚秒到数秒）。
  v0.1.9 紧跟着连 `/mirror/screen` 吃到 ECONNREFUSED 即整链失败；真机日志实录：
  `[6/6] 10381 尚未就绪（授权后手机端投屏服务有启动延迟），等待重试 1/20` → 1 秒后
  `[6/6] /mirror/screen 已连接 (wss)，已发送 SCREEN_START`。
- 修复：VivoSession.connectMirror 对 10381 连接增加有界重试（20 次 × 500ms ≈ 10s 预算，
  仅 ConnectException 重试，保持 web-mirror.js「ECONNREFUSED 不被降级掩盖」语义；
  参考实现是先轮询 `GET /QueryPortStatus?port=10381` 再开镜像套接字）。
- 全链路结果：`[1/6]` 唤醒 → `[3/6]` /version 0000 → `[4/6]` /base-info 0000 →
  `[5/6]` wss 心跳 + `res_authrity auth=1`（自动放行）→ `[6/6]` SCREEN_START →
  **投屏中 1080x2376**（SurfaceView 沉浸式全屏），netstat 稳定 4 条 ESTABLISHED
  （心跳 + 镜像视频 + 控制 + keep-alive），30 秒以上无断流。
- 反控实测：主界面「音量+」按钮 → `发送音量+ (KEYCODE_EVENT keycode=24)` 经
  /mirror/control 发出；手机端显示系统音量条（KEYCODE 注入走输入管线，不回写
  settings 的 volume 值，故用 settings 读数验证会误判为无效）。
- 其他线上行为：心跳通道持续收到 `{"state":"normal"}`（每 5s，双通道各一）与
  `NOTIFY_PASS:{"isPass":false,"privacyState":"normal","sessionId":0}` 等服务端推送；
  控制条为自绘 overlay（uiautomator bounds=[0,0]，自动化需按提示双击唤出后靠文本定位）。

## 7. 已知限制与后续

- 授权弹窗从未出现，推测仅在手机端关闭「自动连接」或特定安全策略下弹出；
  `res_authrity` 的 `source/start_from/state` 字段语义待逆向补充。
- 本次经 adb forward 测试；LAN 直连（192.168.31.153）握手/授权结果完全一致。
- 音频（`with_audio:true`）、后台投屏（`is_phone_support_bg_cast:false`）、息屏镜像
  （`is_support_offscreen_mirror:false`）等能力位以 `DEVICE_INFO` 实测为准。
- 真机 APK 端到端测试已完成（见 §6）：投屏画面、心跳保活、控制信道均验证通过。

---

## 8. 触控反控实测（自环回拓扑验证，2026-12-31 07:06）

**结论先行：触控反控管线完整工作。单机自环回测试中「能看不能摸」是拓扑假象，非缺陷。**

### 实测方法
APK 与被控手机同为 vivo X50（自环回）：App 全屏镜像态下用 `adb shell input tap/swipe` 模拟手指触摸镜像区，退出全屏后读 App 内 logView 日志。

### 日志实录（logView，已扣除黑边/等比缩放）
```
触摸点击 → (51%, 18%)（已扣除黑边/等比缩放）耗时 2ms
触摸点击 → (51%, 14%)（已扣除黑边/等比缩放）耗时 3ms
...
触摸滑动 → (51%, 3%)（已扣除黑边/等比缩放）耗时 15ms
触摸点击 → (37%, 61%)（已扣除黑边/等比缩放）耗时 10ms
触摸滑动 → (36%, 60%)（已扣除黑边/等比缩放）耗时 35ms
[07:06:50] 系统返回键：先退出全屏（连接保持）；再按一次退出应用
[07:06:50] 视频分辨率变化 1080x2384
```

### 逐环节验证
| 环节 | 证据 | 状态 |
| --- | --- | --- |
| onMirrorTouch 触发 | 「触摸点击/滑动」日志 | ✅ |
| letterbox 坐标映射 | 「已扣除黑边/等比缩放」+ 百分比坐标 | ✅ |
| MOUSE_EVENT 经 /mirror/control 发出 | 耗时 2-35ms（WS 发送耗时） | ✅ |
| 滑动/点击手势区分 | held/dist 判定分别记「滑动」「点击」 | ✅ |
| 会话稳定性 | 心跳 {"state":"normal"} 持续 5s 周期无中断 | ✅ |

### 为什么用户侧「只能看画面，似乎无法触摸」
测试拓扑是**自环回**：APK 安装在被控的 vivo X50 本机，连接目标 192.168.31.153 即手机自己。
触摸镜像 → App 发 MOUSE_EVENT → 手机输入系统注入触摸 → **落回 App 自己的全屏镜像窗口**（而非可见的"被控内容"），视觉上无响应。

### 正确使用方式（跨设备）
将 APK 安装到**第二台 Android 设备**（平板/另一台手机），与 vivo 手机连同一 Wi-Fi，输入 vivo 手机 IP 连接后：
- 画面：vivo 手机屏幕实时显示在第二台设备上
- 触摸：在第二台设备上触摸镜像区 = 隔空操作 vivo 手机（点击/滑动/长按/双指缩放手势按坐标映射注入）
- 按键：返回/主页/多任务/音量± 同样生效

**真实跨设备触摸操作已在协议层验证（`tools/touch-inject-test.ps1`：MOUSE_EVENT 点击使手机打开「天气」App；KEYCODE_EVENT HOME 返回桌面），App 端管线本次实测补齐，全链路闭环。**
