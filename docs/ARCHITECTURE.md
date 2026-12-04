# 架构与实现要点

## 为什么这么做

这类设备（`dreame.vacuum.r9406`）的控制不走局域网 miIO，而是走厂商云 MQTT：

- 域名 `20000.mt.cn.iot.mova-tech.com`，端口 19974（TLS）
- 账号体系下发 `device_did`，但没有可用的 32 位 device token
- 地图原始帧上传到厂商 OSS

所以"本地化"最省事的路径不是破解固件，而是**在局域网里冒充厂商云**：DNS 指向本地、自签证书、实现云端那几个协议端点。机器人侧零改动。

## 进程与端口

`main.py` 启动四件事：

```
MqttBroker(:19974, TLS)     机器人 MQTT 接入（冒充云 MQTT）
DreameApi(:13267, HTTPS)    账号/设备 REST（冒充云 API）
UploadServer(:8443/:19980)  地图帧上传（冒充云 OSS）
Web(:8099)                  控制台 + App 接口
        │
        └── HaBridge ──→ 外部 mosquitto(:1883) ──→ HA MQTT discovery
```

| 模块 | 职责 |
|---|---|
| `device.py` | 设备状态机：解析上报、维护属性、下发指令 |
| `broker.py` | 最小 MQTT broker（TLS），只服务机器人一个客户端 |
| `api.py` | 冒充 Dreame 云 REST：登录、设备列表、属性读写 |
| `web.py` | 控制台页面 + `/api/*` 接口 + 地图 PNG 渲染 |
| `ha.py` | MQTT discovery + 状态发布 + 命令回传 |
| `history.py` | 每 5 秒采样，结算「开始清扫 → 回站」写入 `history.db` / `history.json` |

## 地图渲染

机器人的地图是 297×253 栅格，`scale=4` 放大到 1188×1012。

- 房间按类型纯色填充（官方 App 就是纯色，没有纹理/描边）
- 坐标换算：`显示y = (height - 1 - raw_y) * scale`，毫米转像素 `(mm - origin) / grid`
- `origin = (-3850, -6300)`，`grid = 50`
- 家具为灰色矩形，虚拟墙按 `zones.line` 画红色线段，充电座蓝点，机器人位置按实时坐标叠加

官方配色（取自官方 App 缓存的 `MapInfo.image`）：

| 区域 | RGB |
|---|---|
| 房间 A | `(171, 199, 248)` / `(184, 227, 255)` |
| 房间 B | `(249, 224, 125)` |
| 房间 C | `(184, 217, 141)` |
| 未清扫/墙外 | `(159, 159, 159)` |

## HA 集成方式（可选）

这一层是可选的：`.env` 里 `MQTT_HOST` 留空时 `main.py` 不会创建 `HaBridge`，服务器只提供 App / 网页接口，不需要任何 Broker。填了才走下面的 discovery。

不用自定义组件，纯 MQTT discovery：

- 设备 base topic：`mova/<did>`（见 `ha.py`）
- `vacuum` 的 `state_topic` 必须是 JSON：`{"state": "docked"}`
- `supported_features` 只保留 `start / stop / pause / return_home / locate`
- 实体中文名写死在 `ha.py` 的 discovery 描述里；改注册表会被下一次 discovery 覆盖

## 双模式切换

HA 里同时存在两套实体（云端集成 + 本地 MQTT）。切换时：

1. 开关对应的 config entry
2. 把两条 `vacuum` 实体的 `entity_id` 互换，保证 `vacuum.p10s_pro_ultra` 永远指向生效那套
3. 禁用/启用另一套的实体

这样仪表盘、自动化、面板里写死的实体名不用改。切换脚本每次执行前自动备份 `.storage`。

## 设计取舍

| 取舍 | 原因 |
|---|---|
| 容器用 host 网络 | 端口写死在固件里，映射容易漏；且上传 URL 需要真实 LAN IP |
| 自签证书 | 设备只校验域名主体，不校验 CA；自签最省事 |
| 服务端渲染地图 PNG | 客户端只需显示图片，App/网页/面板三端共用一份实现 |
| App 零依赖 | 离线可编译，安装包小，避免依赖升级破坏兼容 |
| 用 MQTT 而不是 REST 接 HA | HA 原生支持 discovery，实体增删不用改配置 |
