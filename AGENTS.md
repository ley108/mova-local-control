# AGENTS.md

给 AI 编码助手的项目约定。人类读者请看 [README.md](README.md)。

## 这是什么

MOVA / 追觅扫地机的本地化控制：在局域网冒充厂商云，接管 MQTT / REST / 上传三个服务，提供网页控制台与 Android App；Home Assistant 接入是可选的。

## 动手前

- 部署类任务读 [docs/DEPLOY.md](docs/DEPLOY.md)，AI 专用指令见 [docs/AI-DEPLOY.md](docs/AI-DEPLOY.md)。
- 改代码前先读 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)，尤其是地图渲染与 MQTT discovery 两节。
- 故障优先查 [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)。

## 代码地图

| 位置 | 内容 | 改动注意 |
|---|---|---|
| `server/app/main.py` | 启动、端口、选项加载 | `mqtt_host` 为空即关闭 HA 桥，别改成必填 |
| `server/app/device.py` | 机器人状态机与指令 | 状态字段直接决定 App / HA 显示 |
| `server/app/broker.py` | 冒充云 MQTT | TLS 证书路径固定 `/app/certs` |
| `server/app/api.py` | 冒充云 REST | 端口 13267 |
| `server/app/web.py` | 网页控制台 + App 接口 | 路由集中在 `add_routes` |
| `server/app/ha.py` | MQTT discovery | 实体中文名在这里定义，改注册表无效 |
| `server/app/history.py` | 清扫记录结算 | 依赖 5 秒采样 |
| `android-app/.../MainActivity.kt` | App 主界面与设置 | 模式 `server` / `cloud` / `ha` 三态 |

## 硬性约束

1. 容器必须 `network_mode: host`。端口由固件写死，做映射会导致上传回调错位。
2. 不要引入前端构建链。网页控制台是单文件内联，App 是原生 View、零第三方依赖。
3. 不刷机、不改固件。`dreame.vacuum.r9406` 不在 Valetudo 支持列表。
4. 配置只走环境变量（`.env`）或 `data/options.json`，不要把密钥、IP、DID 写进代码。
5. 修改 HA 实体名改 `ha.py` 的 discovery，不要改 HA 的 `.storage`。
6. `8099` 无鉴权，任何「暴露到公网」的建议都要附带认证方案。

## 验证方式

```bash
# 服务端语法
python3 -m py_compile server/app/*.py

# 起服务后自检
curl -s http://127.0.0.1:8099/api/state
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8099/api/map.png

# App 编译
bash tools/build_apk.sh
```

改完服务端要重建容器才生效：`docker compose up -d --build mova-server`。
