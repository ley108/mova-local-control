# Docker 部署说明

服务器只有一个容器，所有行为由环境变量驱动，不改代码、不 exec 进容器改文件。

---

## 1. 为什么必须 host 网络

机器人固件里把云端地址写死了，端口不能变：

| 端口 | 协议 | 用途 |
|---|---|---|
| 19974 | MQTT over TLS | 控制与状态 |
| 13267 | HTTPS | REST 接口 |
| 8443 / 19980 | HTTPS / HTTP | 地图与日志上传 |
| 8099 | HTTP | Web 控制台 + App 接口 |

固件拿到的上传地址是「服务器 IP + 固定端口」，如果做了 `-p 8080:8099` 这类映射，回连地址就会错位，表现为「状态正常但地图一直不更新」。

因此：

```yaml
network_mode: host
```

代价是容器直接占用宿主端口，**宿主必须是 Linux**。Docker Desktop（macOS / Windows）的 host 网络是半成品，不适用。

---

## 2. 目录与卷

```
.
├── docker-compose.yml
├── .env                     ← 你的配置（不入库）
├── data/                    ← 运行数据：options 缓存、history.db、上传的地图
├── server/
│   ├── Dockerfile
│   ├── requirements.txt
│   ├── app/                 ← 源码，构建时 COPY 进镜像
│   └── certs/               ← 证书，运行时挂载（不入库）
│       ├── server_chain.pem
│       └── server.key
└── mosquitto/
    ├── mosquitto.conf       ← 仅方案 B
    └── data/
```

| 宿主机 | 容器 | 说明 |
|---|---|---|
| `./data` | `/data` | 必须持久化，否则清扫记录与自动获取的 DID 会丢 |
| `./server/certs` | `/app/certs:ro` | 只读挂载，改证书后重启容器生效 |
| `./mosquitto/mosquitto.conf` | `/mosquitto/config/mosquitto.conf:ro` | 仅方案 B |

---

## 3. 配置项

全部通过环境变量注入，变量名是配置键的大写形式。留空即使用默认值。

### 必填

| 变量 | 说明 | 示例 |
|---|---|---|
| `LAN_IP` | 服务器局域网 IP，机器人上传时回连它 | `192.168.1.10` |
| `DEVICE_MODEL` | 机型 | `dreame.vacuum.r9406` |
| `REGION` | 账号区域 | `cn` |

### 设备

| 变量 | 默认 | 说明 |
|---|---|---|
| `DEVICE_DID` | 空 | 留空则从机器人 MQTT CONNECT 自动获取并落盘 |
| `DEVICE_UID` | 空 | 同上，一般不用填 |
| `DEVICE_NAME` | `P10 Pro Ultra` | App / 网页显示名 |
| `DEVICE_IP` | 空 | 仅用于日志与诊断 |
| `MAC` | 空 | 机器人网卡 MAC，模式切换脚本会用到 |

### 端口

| 变量 | 默认 | 说明 |
|---|---|---|
| `BROKER_PORT` | `19973` | 冒充云 MQTT，示例配置用 `19974`，以抓包为准 |
| `API_PORT` | `13267` | 冒充云 REST |
| `WEB_PORT` | `8099` | 网页控制台 |
| `UPLOAD_PORT` | `8443` | HTTPS 上传 |
| `UPLOAD_HTTP_PORT` | `19980` | HTTP 上传 |
| `UPLOAD_SCHEME` | `http` | `http` 或 `https`，与固件请求一致 |
| `UPLOAD_HOST` | 空 | 留空则用 `LAN_IP`；固件不接受 IP 型 URL 时填域名 |

### Home Assistant（可选）

| 变量 | 默认 | 说明 |
|---|---|---|
| `MQTT_HOST` | 空 | **留空 = 不启用 HA 桥**，不需要 Broker |
| `MQTT_PORT` | `1883` | |
| `MQTT_USERNAME` / `MQTT_PASSWORD` | 空 | Broker 允许匿名时留空 |
| `DISCOVERY_PREFIX` | `homeassistant` | 与 HA MQTT 集成里的一致 |

### 其它

| 变量 | 默认 | 说明 |
|---|---|---|
| `LOG_LEVEL` | `info` | `debug` 会打印 MQTT 报文，排错时用 |
| `TZ` | `Asia/Shanghai` | 影响清扫记录的时间戳 |
| `DATA_DIR` | `/data` | 容器内数据目录 |

> 也可以用 `data/options.json` 配置（键名同上，小写下划线），但环境变量优先级更高。推荐只用 `.env`。

---

## 4. 启动方式

### 4.1 Compose（推荐）

```bash
# 方案 A：只跑服务器
docker compose up -d --build

# 方案 B：服务器 + Mosquitto
docker compose --profile ha up -d --build

# 只看服务器日志
docker compose logs -f mova-server

# 改完 .env 后重建
docker compose up -d --force-recreate mova-server
```

### 4.2 docker run

```bash
docker build -t mova-server ./server

docker run -d --name mova-server \
  --network host --restart unless-stopped \
  --env-file .env \
  -e TZ=Asia/Shanghai \
  -v "$PWD/data:/data" \
  -v "$PWD/server/certs:/app/certs:ro" \
  mova-server
```

### 4.3 指定镜像版本（便于回滚）

```bash
docker build -t mova-server:1.0.0 ./server
# .env 或 compose 里把 image 固定为 mova-server:1.0.0
```

回滚就是换回旧 tag 再 `up -d`。

---

## 5. 日常运维

```bash
# 状态
docker compose ps
docker stats --no-stream mova-server

# 日志（带时间戳，最近 200 行）
docker compose logs --tail 200 -t mova-server

# 进容器看看（只读排查用，别在里面改文件）
docker exec -it mova-server sh
ls -la /data

# 重启
docker compose restart mova-server
```

资源占用参考：空闲内存约 60–90MB，CPU 基本 0；清扫时地图渲染会有短时峰值。

### 备份

需要备份的只有三样：

```bash
tar czf mova-backup-$(date +%F).tgz .env data server/certs
```

`data/` 里有 `history.db`（清扫记录）与自动获取的 `device_did`；`server/certs/` 丢了要重新生成并重启机器人。

### 升级

```bash
git pull
docker compose up -d --build
```

`data/` 与证书都是挂载的，升级不会丢。

---

## 6. 平台注意

**群晖 / Unraid**：用「项目 / Compose」方式导入 `docker-compose.yml`，把 `./data` 换成绝对路径。群晖的 Docker GUI 不支持 host 网络时改用 SSH 执行 compose。

**OpenWrt / iStoreOS**：`opkg install docker-compose` 或直接用 `docker run`。注意软路由磁盘小，`data/` 别放 tmpfs。

**树莓派（arm64）**：`python:3.11-slim` 有 arm64 镜像，直接构建即可；地图渲染是纯 Python，性能足够。

**反向代理**：`8099` **没有鉴权**。如果一定要外网访问，请在 Nginx / Caddy 上加 Basic Auth + HTTPS，并且只代理 8099，**不要**把 19974 / 13267 / 8443 暴露出去。

---

## 7. 自己编译 App

需要 JDK 17、Android SDK 34、Gradle 8.7：

```bash
bash tools/build_apk.sh
# 产物：release/mova-local-control-debug.apk
adb install -r release/mova-local-control-debug.apk
```

App 零第三方依赖（不用 Compose、不用 Retrofit），构建很快，适合自己改 UI。
