# 部署指南

从零到可用，按顺序做完 1–6 步即可。**第 7 步（Home Assistant）是可选的**，不做也完全能用。

```
1 准备  →  2 部署服务器  →  3 DNS 劫持  →  4 机器人连上来
        →  5 装 App      →  6 网页控制台（可选）
        →  7 Home Assistant（可选）  →  8 切回官方  →  9 验收
```

---

## 0. 先选形态

| | 方案 A：Docker + App | 方案 B：再加 HA |
|---|---|---|
| 做哪些步骤 | 1 2 3 4 5 6 9 | 全部 |
| `.env` 里的 `MQTT_HOST` | 留空 | 填主机 IP |
| 启动命令 | `docker compose up -d --build` | `docker compose --profile ha up -d --build` |

下面凡是标了 **【仅方案 B】** 的内容，方案 A 直接跳过。

---

## 1. 准备

### 1.1 主机

- **Linux**，能跑 Docker（OpenWrt 软路由 / iStoreOS / 群晖 / Unraid / Debian / 树莓派均可）
- 建议 ≥ 512MB 可用内存，磁盘占用 < 200MB
- 必须与机器人在同一局域网，且 IP 固定

> 为什么必须 Linux：固件把云端端口写死了（19974 / 13267 / 8443 / 19980），必须 `network_mode: host` 原样占用。Docker Desktop（macOS / Windows）的 host 网络不完整，不适合。

### 1.2 收集信息

| 信息 | 怎么拿 | 是否必填 |
|---|---|---|
| 服务器局域网 IP | `ip addr`，例 `192.168.1.10` | 必填 |
| 机器人型号 | 官方 App 设备信息，P10 Pro Ultra = `dreame.vacuum.r9406` | 必填 |
| 账号区域 | 官方 App 登录区，国内 = `cn` | 必填 |
| 机器人局域网 IP | 路由器 DHCP 列表，例 `192.168.1.20` | 建议填 |
| device_did | 官方 App 设备信息里的一串数字 | **可不填**，服务端会自动获取 |

### 1.3 给机器人固定 IP

在路由器上把机器人 MAC 绑定到固定 IP。IP 变了要改 `.env` 并重启容器，很麻烦。

---

## 2. 部署本地服务器

### 2.1 端口规划

机器人会主动连厂商云的三个服务，必须全部由本地服务器接管：

| 端口 | 协议 | 用途 | 谁连 |
|---|---|---|---|
| 19974 | MQTT over TLS | 控制指令与状态上报 | 机器人 |
| 13267 | HTTPS | 账号/设备 REST 接口 | 机器人 |
| 8443 / 19980 | HTTPS / HTTP | 地图与日志上传 | 机器人 |
| 8099 | HTTP | Web 控制台 + App 数据接口 | 你 |
| 1883 | MQTT | 服务器 → HA 的实体桥 | HA（仅方案 B） |

端口是写死在固件里的，容器必须用 `network_mode: host`，不能做端口映射。

### 2.2 获取代码

```bash
git clone https://github.com/ley108/mova-local-control.git
cd mova-local-control
```

### 2.3 生成自签证书

设备按 SNI 校验证书**主体必须是厂商域名**，所以不能随便生成。

```bash
./server/certs/gen_cert.sh
```

产出 `server/certs/server_chain.pem` 与 `server/certs/server.key`（权限 600，已在 `.gitignore` 里）。

### 2.4 写配置

```bash
cp .env.example .env
vi .env
```

最小改动三行：

```ini
LAN_IP=192.168.1.10              # 改成你的服务器 IP
DEVICE_MODEL=dreame.vacuum.r9406 # 你的型号
REGION=cn                        # 你的账号区域
```

方案 A（不接 HA）额外确认：

```ini
MQTT_HOST=                       # 保持空
```

完整配置项说明见 [DOCKER.md](DOCKER.md#3-配置项)。

### 2.5 启动

```bash
docker compose up -d --build      # 方案 A
# docker compose --profile ha up -d --build   # 方案 B
```

首次构建约 1–3 分钟（拉 python:3.11-slim + 装 aiohttp / paho-mqtt / cryptography）。

### 2.6 验证服务

```bash
docker compose ps
docker compose logs -f --tail 50 mova-server
```

正常应看到监听日志（broker 19974 / api 13267 / web 8099 / upload 8443）。

```bash
curl -s http://127.0.0.1:8099/api/state | head -c 300
```

能返回 JSON 即服务器就绪（此时机器人还没连上，字段多为空或 offline，正常）。

---

## 3. DNS 劫持

目的：让机器人解析厂商域名时得到**你的服务器 IP**，从而连到本地。

### 3.1 需要劫持的域名

```
20000.mt.cn.iot.mova-tech.com
```

不同固件/区域前缀可能不同（`mt` / `mt-cn` 等）。最稳的做法是先看机器人实际查了什么域名，再精确劫持；图省事可以按后缀通配。

### 3.2 按你的 DNS 服务选一种

**dnsmasq（OpenWrt / iStoreOS / 大多数软路由）**

```bash
# /etc/config/dhcp 的 dnsmasq 段，或直接在 LuCI 的「DHCP/DNS → 自定义」里加
# 精确：
address=/20000.mt.cn.iot.mova-tech.com/192.168.1.10
# 或通配（省事，覆盖该域下所有子域）：
address=/iot.mova-tech.com/192.168.1.10
```

```bash
/etc/init.d/dnsmasq restart
```

**AdGuard Home**：过滤器 → DNS 重写 → 添加 `20000.mt.cn.iot.mova-tech.com` → `192.168.1.10`

**其它（Pi-hole / ikuai / 路由器自带自定义解析）**：找到「本地 DNS 记录 / 静态解析」加一条 A 记录即可。

### 3.3 验证

在局域网内任意一台机器：

```bash
nslookup 20000.mt.cn.iot.mova-tech.com 192.168.1.1
# 期望返回 192.168.1.10
```

> 如果返回的还是公网 IP，说明劫持没生效或客户端走了别的 DNS（比如手机开了加密 DNS、路由器上有 DoH）。先把这一步做对，后面才有意义。

---

## 4. 让机器人连上来

DNS 改了但机器人还连着旧连接，必须让它重新解析。

**重启机器人**：长按机身电源键关机，等 5 秒再开机（或在官方 App 里重启，但劫持生效后官方 App 可能已连不上，以物理按键为准）。

然后看日志：

```bash
docker compose logs -f mova-server | grep -iE "connect|client|device"
```

成功标志：

- 出现 MQTT 客户端连接（`CONNECT` / client id）
- `curl http://127.0.0.1:8099/api/state` 里 `battery`、`state` 有真实值

```bash
curl -s http://127.0.0.1:8099/api/state | python3 -m json.tool | head -20
```

> 首次连接如果 `device_did` 为空，服务端会从 CONNECT 报文里自动取并落盘，之后就不用管了。

---

## 5. 安装并连接 App

### 5.1 下载

从 [Releases](https://github.com/ley108/mova-local-control/releases/latest) 下载 APK，传到手机安装（允许「未知来源」）。

自己编译：

```bash
bash tools/build_apk.sh
adb install -r release/mova-local-control-debug.apk
```

### 5.2 配置

1. 打开 App → 右上角菜单 → **设置**
2. **连接设置** → 模式选 **「本地服务器」**
3. 服务器地址填 `http://192.168.1.10:8099`（换成你的 IP）
4. 保存，返回首页

### 5.3 验证

- 首页显示电量、状态「在基站」、地图
- 点「清扫」能启动，底部按钮能在 基站 / 暂停 / 回充 之间切换
- 地图上能看到房间色块、家具、虚拟墙、充电座

若地图空白但状态正常，见 [TROUBLESHOOTING.md](TROUBLESHOOTING.md)。

---

## 6. 网页控制台（可选）

浏览器打开 `http://192.168.1.10:8099/`，功能与 App 基本一致：状态、地图、选房、划区、基站、清扫记录（`/api/history.csv` 可导出）。

> **没有登录鉴权**。只在可信内网使用，不要映射到公网。

---

## 7. 【仅方案 B】接入 Home Assistant

### 7.1 起 MQTT Broker

```bash
docker compose --profile ha up -d
docker compose ps          # 应看到 mova-mqtt 在跑
```

Broker 监听 `1883`，允许匿名（仅内网）。

### 7.2 让服务器往 Broker 发状态

改 `.env`：

```ini
MQTT_HOST=192.168.1.10     # 这台主机的局域网 IP，不是 127.0.0.1
MQTT_PORT=1883
```

```bash
docker compose up -d mova-server    # 重建生效
```

### 7.3 HA 添加 MQTT 集成

HA → 设置 → 设备与服务 → 添加集成 → **MQTT** → broker 填 `192.168.1.10`，端口 `1883`，无账号密码。

保存后，服务端会通过 MQTT discovery 自动推送实体（前缀 `homeassistant`），约 10 秒内出现：

- `vacuum.<设备名>`：主实体（启动 / 暂停 / 回充 / 定位）
- 一批 `sensor.*`：电量、状态、当前房间、面积、时长、耗材、故障码
- `camera.*_map`：地图静态图
- `button.*` / `select.*`：基站动作、水量档位等

实体中文名由服务端 `ha.py` 的 discovery 定义决定。想改名改那里——改 HA 注册表会被下次 discovery 覆盖。

### 7.4 验证

HA → 开发者工具 → 状态，搜 `vacuum.`：

- 状态应为 `docked` / `cleaning` 等
- 属性里 `battery_level` 有值

### 7.5 仪表盘与卡片

- 地图卡片：用 `xiaomi-vacuum-map-card` 或任意 `picture-entity` 指向 `camera.*_map`
- 现成模板：`ha/lovelace-mova-card.yaml`、`ha/packages/`（实体中文化、输入辅助）

### 7.6 自动化示例：离家清扫

```yaml
alias: 离家开启清扫
trigger:
  - platform: state
    entity_id: person.me
    to: "not_home"
    for: "00:05:00"
condition:
  - condition: time
    after: "07:15:00"
    before: "21:00:00"
action:
  - service: vacuum.start
    target:
      entity_id: vacuum.p10s_pro_ultra
```

想加「今天没扫过才扫」「电量 ≥ 20%」等条件，参考 `ha/scripts/` 里的模板判断写法。

### 7.7 模式切换脚本（可选）

`ha/scripts/mova_switch.py` 用于在「本地 / 官方云」之间切换实体归属，需要 HA 长期访问令牌。首次使用先改文件顶部的两个值（MAC 与 DID）。**注意**：切回官方云不是一键能完成的，见下一节。

---

## 8. 切回官方云

顺序不能乱，否则 HA 里会出现实体全空：

1. 删掉 DNS 劫持条目，重启 dnsmasq
2. 长按电源键重启机器人（它会重新解析到公网）
3. 官方 App 重新登录，确认能看到设备
4. 若用 HA：在集成里重新添加 Dreame Vacuum 并登录账号

> 官方集成在设备离线时会**自行删除自己的 config entry**，所以「先撤 DNS 再重启机器人」这个顺序很重要。

---

## 9. 验收清单

| 检查项 | 方案 A | 方案 B |
|---|---|---|
| `docker compose ps` 服务全部 Up（B 含 mova-mqtt） | ✅ | ✅ |
| `curl :8099/api/state` 返回真实电量 | ✅ | ✅ |
| `nslookup 20000.mt.cn.iot.mova-tech.com` → 服务器 IP | ✅ | ✅ |
| 日志里有机器人 MQTT 连接 | ✅ | ✅ |
| App「本地服务器」模式能控制 | ✅ | ✅ |
| 地图有房间色块 + 家具 + 虚拟墙 + 充电座 | ✅ | ✅ |
| 网页控制台 `:8099/` 可打开 | ✅ | ✅ |
| HA 出现 `vacuum.*` 且状态正常 | — | ✅ |
| HA 地图卡片出图 | — | ✅ |
| 清扫记录能在 App / 网页里看到 | ✅ | ✅ |

---

## 10. 升级与卸载

```bash
# 升级
git pull && docker compose up -d --build

# 看日志
docker compose logs -f --tail 100 mova-server

# 备份（配置 + 清扫记录 + 证书）
tar czf mova-backup-$(date +%F).tgz .env data server/certs

# 卸载（保留数据）
docker compose down
# 连数据一起删
docker compose down && rm -rf data mosquitto/data
```

卸载后记得**删掉 DNS 劫持**，否则机器人会一直连不上官方云。
