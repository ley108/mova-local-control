# MOVA P10 Pro Ultra 本地化控制

把 MOVA（追觅体系）扫地机的控制从厂商云搬到自己的局域网：自建本地服务器接管云端协议，配套原生 Android App 与网页控制台；需要的话再接 Home Assistant。

> 实测机型 `dreame.vacuum.r9406`（MOVA P10 Pro Ultra，固件 4.3.9 系列）。
> 个人自用项目，与 MOVA / 追觅无任何关联。

---

## 两种用法，按需要选

Home Assistant **是可选的**。只想要一个能用的 App，跑 Docker 就够了。

| | 方案 A：Docker + App | 方案 B：Docker + App + HA |
|---|---|---|
| 需要装的东西 | 一台 Linux 主机 + 手机 | 再加一个 Home Assistant |
| 能做什么 | 全部核心功能：地图、选房清扫、划区、基站控制、耗材、清扫记录、网页控制台 | 方案 A 全部 + HA 实体、仪表盘、自动化联动（离家清扫等） |
| 配置成本 | 一个 `.env` 文件 | 再加 MQTT Broker 与 HA 集成 |
| 适合谁 | 只想摆脱厂商云、用手机控制 | 已经有 HA，想让扫地机进自动化 |

两条路的前 6 步完全一样，区别只在最后的「可选：接入 Home Assistant」。

## 它解决什么问题

厂商业务收缩、服务器随时可能下线，而这类设备的控制链路仍走厂商云 MQTT（`*.iot.mova-tech.com`）。一旦云端关停，官方 App 与 HA 集成同时失效。

本项目的做法是：在局域网里**冒充厂商云**（DNS 劫持 + 自签证书 + 本地 MQTT/HTTP 服务），让机器人以为还在连云，实际把控制、地图、清扫记录全部落到本地。机器人固件不需要任何修改。

```
   机器人 192.168.1.20 ──→ 本地服务器（Docker，host 网络）
   （仍以为在连云）         ├─ MQTT Broker  19974/TLS   冒充云 MQTT
                           ├─ Dreame API   13267       冒充云 REST
                           ├─ 上传服务     8443/19980  冒充云 OSS
                           ├─ Web 控制台   8099        ← 手机/电脑浏览器
                           └─ HA 桥（可选）→ MQTT discovery → Home Assistant
```

## 能力

| 能力 | 说明 | 需要 HA |
|---|---|---|
| 实时状态 | 电量、状态、当前房间、面积/时长、故障码 | 否 |
| 地图 | 按官方配色渲染 PNG：房间纯色填充、家具、虚拟墙、充电座、机器人位置 | 否 |
| 房间清扫 | 按 segment 选房、设定每房间遍数 | 否 |
| 划区清扫 | 在地图上框选矩形区域 | 否 |
| 基站控制 | 洗拖布、集尘、补水 | 否 |
| 清扫记录 | 每 5 秒采样，自动结算「开始 → 回站」为一条历史 | 否 |
| 网页控制台 | 浏览器直接操作，无需装 App | 否 |
| HA 实体 | MQTT discovery 自动生成，实体名可中文化 | 是 |
| 自动化联动 | 离家清扫、低电量提醒等 | 是 |
| 模式切换 | App 内「本地 / 官方云」切换 | 否 |

## 下载 App

**[⬇ 下载最新版 APK](https://github.com/ley108/mova-local-control/releases/latest)**

- 要求 Android 8.0+，约 1.3 MB，无第三方依赖、无广告、不联网上报。
- 安装时系统会提示「未知来源」，允许即可（自编译安装包，未上架应用商店）。
- 首次打开：右上角菜单 → 设置 → 连接设置 → 选「本地服务器」→ 填 `http://<服务器IP>:8099`。

想自己编译见 [docs/DOCKER.md](docs/DOCKER.md) 末尾或 `tools/build_apk.sh`。

## 快速开始

```bash
git clone https://github.com/ley108/mova-local-control.git
cd mova-local-control

# 1. 生成证书（主体必须是厂商域名，设备按 SNI 校验）
./server/certs/gen_cert.sh

# 2. 写配置
cp .env.example .env && vi .env      # 至少改 LAN_IP；不接 HA 就留空 MQTT_HOST

# 3. 启动
docker compose up -d --build

# 4. 确认服务活着
curl http://127.0.0.1:8099/api/state
```

然后做两件事：把厂商域名在局域网 DNS 上指向这台主机，重启机器人让它连过来。详细步骤见 **[docs/DEPLOY.md](docs/DEPLOY.md)**。

## 部署方式

### 方式一：Docker Compose（推荐）

```bash
docker compose up -d --build          # 仅服务器 + App
docker compose --profile ha up -d     # 额外起 Mosquitto（要接 HA 时）
```

`docker-compose.yml` 里两个服务：`mova-server`（必需）与 `mosquitto`（`ha` profile，可选）。所有配置走 `.env`，不改代码、不碰容器内文件。

### 方式二：docker run

```bash
docker build -t mova-server ./server

docker run -d --name mova-server \
  --network host --restart unless-stopped \
  --env-file .env \
  -v "$PWD/data:/data" \
  -v "$PWD/server/certs:/app/certs:ro" \
  mova-server
```

必须用 `--network host`：端口由固件写死，做端口映射会让 TLS 与上传回调错位。因此宿主必须是 **Linux**（软路由 / NAS / 小主机 / 树莓派均可）。

### 方式三：交给 AI 部署

把 [docs/AI-DEPLOY.md](docs/AI-DEPLOY.md) 里的指令整段粘给 Claude Code / Cursor / CodeBuddy 等支持终端操作的 AI，它会先问你几个必要信息，再按步骤执行并自检。

## 目录结构

```
docker-compose.yml     服务器 + 可选 Mosquitto
.env.example           全部配置项与注释
server/                本地服务器
  app/                 源码：main / device / broker / api / web / ha / history
  certs/               自签证书生成脚本（私钥不入库）
  Dockerfile
ha/                    可选：Home Assistant 侧
  scripts/             mova_switch.py（模式切换）、check_state.py（体检）等
  packages/            包文件（实体中文化）
  lovelace-mova-card.yaml
android-app/           Android App（Kotlin，零第三方依赖）
docs/                  部署 / Docker / AI 指令 / 架构 / 排错
release/               预编译 APK
```

## 文档

| 文档 | 内容 |
|---|---|
| [docs/DEPLOY.md](docs/DEPLOY.md) | 完整部署流程，含 DNS 劫持、机器人切换、可选 HA 接入、验收清单 |
| [docs/DOCKER.md](docs/DOCKER.md) | Docker 细节：配置项、卷、升级、备份、日志、常见坑 |
| [docs/AI-DEPLOY.md](docs/AI-DEPLOY.md) | 可直接粘给 AI 的部署指令（两种方案各一份） |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 协议接管原理、地图渲染算法、MQTT discovery、切换设计 |
| [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) | 连不上 / 没地图 / 实体不出现等故障处理 |

## 前置条件

- 一台常开的 **Linux** 主机，能跑 Docker（x86_64 或 arm64）
- 能修改局域网 DNS（dnsmasq / AdGuard Home / OpenWrt / ikuai 均可）
- 机器人的局域网 IP（DHCP 静态绑定，否则 IP 变了要改配置）
- 可选：Home Assistant 2024.1+（方案 B）

`device_did` 可以不填——机器人连上来时服务端会从 MQTT CONNECT 报文里自动取。

## 已知限制

- **不要刷 Valetudo**。`r9406` 不在支持列表，硬刷变砖。
- 只能接管**已绑定账号**的设备；首次配网仍需官方 App。
- 地图渲染是像素级复刻官方配色，但不同固件版本的图层字段可能有差异。
- 自签证书需要设备信任；个别固件版本会校验证书链，处理方式见 `server/certs/README.md`。
- 切回官方云不是一键操作：需撤掉 DNS 劫持 → 重启机器人 → 官方 App 重新登录，详见 DEPLOY.md 第 8 节。
- 实时视频走厂商 P2P，本地服务器不中转，要看画面请用官方 App。

## 安全提示

- `8099` 网页控制台**没有登录鉴权**，默认只应在可信局域网内暴露。不要把该端口映射到公网；需要远程访问请走 VPN 或带认证的反向代理。
- `server/certs/server.key` 是冒充云端的关键文件，权限 600，已被 `.gitignore` 排除。
- MQTT Broker 默认允许匿名连接，同样仅限内网。

## 免责声明

仅供个人在自己的设备上使用，用于在厂商停止服务后维持设备可用。请勿用于商业分发或规避付费服务。因使用本方案导致的设备异常、数据丢失、保修失效，作者不承担责任。

## License

MIT
