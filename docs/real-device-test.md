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
| 10381 动态开启 | 授权后连接 | ✅ 无需预先探测 |

## 6. 已知限制与后续

- 授权弹窗从未出现，推测仅在手机端关闭「自动连接」或特定安全策略下弹出；
  `res_authrity` 的 `source/start_from/state` 字段语义待逆向补充。
- 本次经 adb forward 测试；LAN 直连（192.168.31.153）握手/授权结果完全一致。
- 音频（`with_audio:true`）、后台投屏（`is_phone_support_bg_cast:false`）、息屏镜像
  （`is_support_offscreen_mirror:false`）等能力位以 `DEVICE_INFO` 实测为准。
- 真机 APK 端到端测试（客户端 App 走完整链路）待 Gradle 工具链就绪后进行。
