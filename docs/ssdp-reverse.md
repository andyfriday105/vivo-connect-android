# vivo 私有 SSDP 协议逆向分析（投屏设备发现与唤醒）

本文档记录 vivo 办公套件「跨屏互联」设备发现协议的逆向结果，用于指导
vivo-connect-android 的实现。证据来自三个独立来源，互相印证：

| 来源 | 说明 |
| --- | --- |
| A | `pcsuite/vivoesService/x64/vivoesService_x64.exe` 字符串表（原生 C++ 服务，`SSDPSocket.cpp`，一手证据） |
| B | HanTangQWQ/vivo-connect `src/ssdp-scanner.js` / `src/vivo-connector.js`（桌面 Node 客户端，MIT） |
| C | 桌面客户端本地状态 `data/saved-devices.json`（真实手机连接记录，`lastMode: "es-ssdp"`） |

原生二进制内的符号：`SSDPSocket::parserSSDPData`、`SSDPSocket::parserResponseData`、
`SSDPSocket::parserOldResponseData`、`SSDPSocket::insertResponseDevice`、
`vivo::SSDPSafemap::eraseTimeOut`（设备缓存超时淘汰）、
`vivo::Worker::connectSSDP`、`MsgHandler::cancelSSDPScan`、
`DeviceWaitForPreConnectManager::addSSDPDevice`。

---

## 1. 传输层

- 组播地址 **239.255.255.250:2200**（vivo 私有端口，不是标准 SSDP 的 1900）。
- 单播应答：手机收到查询后，向来源 IP 单播 `RESPONSE`。
- 手机侧服务端口：**10380**（HTTP 握手 + 心跳 WS）、**10381**（投屏 WS）。
  这两个端口号不在 vivoesService 中（属手机端办公套件），SSDP 响应也不携带端口，
  端口是协议约定常量。

## 2. 线协议（三类报文，模板取自原生二进制字符串表）

行分隔符 CRLF；模板中 `%s`/`%d` 为运行时填充；引号为字面量（vivo 自己的怪格式）。

### 2.1 M-SEARCH（PC → 组播，发现 + 唤醒）

```
M-SEARCH * HTTP/1.1
Host:%s:%d                    -> Host:239.255.255.250:2200
Man:"ssdp:discover"
MX:5
ST:vivo_connect
deviceId:%s                   -> PC 端设备 ID（握手同款，见 §5）
openId:%s                     -> vivo 账号 openid，可为空
Service:com.vivo.share.CONNECT_PC
```

`Service:com.vivo.share.CONNECT_PC` 是「请求连接」语义：手机收到后不仅应答发现，
还会拉起 10380 连接服务（必要时弹出授权对话框）。这就是桌面端「连接前唤醒」的
原理——**唤醒报文就是一条携带 CONNECT_PC 服务名的 M-SEARCH**。
vivoesService 的 `connectSSDP(deviceId, token)` RPC 即发送该报文并等待手机
10380 就绪，返回 `{ip, name, id, ssid, mac, token, extra_info}`（RPC JSON 字段
见二进制字符串表）。

### 2.2 NOTIFY（手机 → 组播，在线广播）

```
NOTIFY * HTTP/1.1
Cache-Control:3600
Location:"http:%s"            -> 带字面引号，值形如 http://<ip>...
NT:vivo_connect
NTS:"ssdp:alive"
USN:00000837-0000-1000-8000-00805F9B34FB
deviceId:%s
Service:%s
```

- `USN` 是固定值 `00000837-0000-1000-8000-00805F9B34FB`（Bluetooth SIG base UUID
  的 vivo 变体，标识 vivo 跨屏服务）。
- `Cache-Control:3600`：与 `SSDPSafemap::eraseTimeOut` 对应，设备缓存约 1 小时
  淘汰。

### 2.3 RESPONSE（手机 → PC 单播应答，**非标准起始行**）

新固件（`parserResponseData`）：

```
RESPONSE * HTTP/1.1            -> 不是 "HTTP/1.1 200 OK"！
DATE:%s
compatGsonStr:%s               -> JSON，见 §3
```

旧固件（`parserOldResponseData`）——纯头字段，无 JSON：

```
RESPONSE * HTTP/1.1
deviceName:%s
account:%s
openId:%s
pcCustomizedData:%s
deviceId:%s
deviceType:mobile              -> 或 deviceType:pad
```

## 3. compatGsonStr JSON 字段（字段名取自二进制字符串表）

| 字段 | 含义 |
| --- | --- |
| `deviceId` | 手机设备 ID（另有 `bleId` 变体，桌面 JS 兼容取用） |
| `deviceName` | 设备名（JS 端兼容 `marketName` / `model`） |
| `deviceType` | `"mobile"` / `"pad"`（桌面 JS 也接受数字 `2` = pad） |
| `account` | vivo 账号 |
| `openId` | 账号 openId |
| `isOpenIdSame` | 与 PC 端 openId 是否同一账号（连接授权依据） |
| `isDeviceNameFull` / `isAccountFull` | 名称/账号信息是否完整 |
| `guide` | 引导状态（新机引导中会影响连接） |
| `pcCustomizedData` | PC 定制数据透传 |
| `serviceRecord` / `extra` | 扩展记录 |

手机日志（`insertResponseDevice`）：
`New SSDP device deviceId:%s account:%s openid:%s deviceName:%s guide:%s isOpenIdSame:%d, type:%s`。

## 4. 识别规则（哪些 UDP 包算 vivo 设备）

任一命中即认为是 vivo 跨屏设备（与桌面 JS `parseSsdpPacket` 一致，并补上
旧固件格式）：

1. `NT` 或 `ST` 含 `vivo_connect`；
2. `USN` 含 `00000837-0000-1000-8000-00805F9B34FB`；
3. 存在 `compatGsonStr` 头（大小写不敏感）；
4. `Service` 含 `com.vivo`；
5. 旧固件：`deviceId` 头存在且伴随 `deviceName`/`deviceType`/`account`/
   `openId`/`pcCustomizedData` 任一头。

## 5. 会话参数（SSDP 与握手共享）

- `connectToken` = SHA256(本机首个局域网 IPv4 + 4 位随机字母数字)；
- `connectionId` = `4位随机_Date.now()`；
- `pcDeviceId`（Windows）= SHA256(lowercase MachineGuid) + Win32 UUID（大写），
  兜底 SHA256(hostname-platform-arch) 前 16 位。
  同一个 `pcDeviceId` 同时出现在 M-SEARCH 的 `deviceId:` 与 `/version` 握手体里
  （手机据此关联「发现」与「连接」）。

## 6. 扫描/唤醒策略（桌面 JS 行为，Android 端同构实现）

1. 被动套接字 `SO_REUSEADDR` 绑 2200，逐 LAN 网卡加入组播组，收 NOTIFY；
2. 每个 LAN/热点网卡开临时端口套接字，指定组播出口网卡、TTL 4、关回环，
   向 239.255.255.250:2200 发 M-SEARCH 3 轮（0 / 800 / 1700 ms）；
3. 排除本机 IP；TUN（198.18.*）与 link-local（169.254.*）网卡降级；
4. 发现窗口默认 4s，设备去重键 `${ip}|${deviceId}`；
5. 唤醒：向目标 IP 单播 + 组播 + 255.255.255.255/子网广播发 `Service:
   com.vivo.share.CONNECT_PC` 的 M-SEARCH，同时轮询 TCP 10380 直到手机拉起服务
   （`ECONNREFUSED` = 未唤醒/休眠，超时后提示用户在手机上打开办公套件）。

## 7. 与 Android 实现的对照

| 协议要素 | 逆向证据 | Android 位置 | 状态 |
| --- | --- | --- | --- |
| 组播 239.255.255.250:2200 | A/B | `SsdpProtocol.MULTICAST_ADDR/PORT` | ✅ |
| M-SEARCH 模板（含 CONNECT_PC） | A 字符串表 | `SsdpProtocol.buildSearchPacket` | ✅ 逐字段一致 |
| NOTIFY/RESPONSE/HTTP 起始行解析 | A 三代解析器 | `SsdpProtocol.parsePacket` | ✅ |
| 旧固件头格式（§2.3） | A `parserOldResponseData` | `parsePacket` oldFormat 分支 | ✅ 本轮补齐 |
| `deviceType:pad` 头判定 | A | `parsePacket` rawType 回退 | ✅ 本轮补齐 |
| `account` 头优先于 `openId` | A | `parsePacket` account 回退 | ✅ 本轮补齐 |
| 3 轮 M-SEARCH + 被动监听 + 广播兜底 | B | `SsdpDiscovery.scan` | ✅ |
| MulticastLock | Android 特有 | `SsdpDiscovery.scan` | ✅ |
| 唤醒（单播/组播/广播 + TCP 轮询） | A `connectSSDP` 语义 | `WakeUp.tryWake` | ✅ |
| `compatGsonStr` 字段（guide/isOpenIdSame） | A | 暂未使用 | ⬜ 授权流程未复刻 |
| SSDP 缓存超时淘汰 | A `SSDPSafemap` | 无缓存，按次扫描 | 不需要 |

## 8. 已知差异与局限

- 手机必须在「设置 → 跨屏互联」或办公套件中开启服务；**没有原生近场桥**
  （vivoesService 的 BLE/es-ssdp 通道是 Windows 专有），无法像官方 PC 端那样
  在手机息屏休眠时凭 BLE 把 10380 唤醒。Android 端用 M-SEARCH CONNECT_PC 尝试
  唤醒，失败时引导用户先在手机上打开办公套件。
- `Location:"http:%s"`、`NTS:"ssdp:alive"`、`Man:"ssdp:discover"` 带字面引号，
  解析时按前缀/包含匹配即可，不要求去引号。
- 授权对话框（`req_authrity` / `res_authrity`）与账号匹配（`isOpenIdSame`）
  的完整复刻留待后续版本。

---

*协议依据：vivoesService_x64.exe 字符串表（逆向）与 HanTangQWQ/vivo-connect
（MIT）文档化协议的交叉验证；Android 实现为独立重写，未逐字复制任何代码。*
