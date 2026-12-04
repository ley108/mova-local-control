# 排错

## 机器人连不上服务器

**症状**：`/api/state` 一直是空，日志没有 MQTT CONNECT。

按顺序查：

1. `nslookup 20000.mt.cn.iot.mova-tech.com` 是否返回服务器 IP。返回旧 IP 说明 DNS 没生效或客户端有缓存，重启机器人。
2. 机器人是否重启过。它只在启动时解析域名，DNS 改了但没重启不会重连。
3. 服务器 19974 是否在听：`ss -lntp | grep 19974`。
4. 防火墙是否放行 19974 / 13267 / 8443 / 19980。
5. 证书主体是否匹配域名：`openssl x509 -in server/certs/server_chain.pem -noout -subject` 应含 `20000.mt.cn.iot.mova-tech.com`。

## 连上了但地图不显示

- 先看 `/api/uploads` 有没有帧文件。没有说明机器人没上传，检查 8443/19980 是否可达、`lan_ip` 是否填了真实地址。
- 帧文件有但页面空白：看 `/api/mapcheck`，它会报告帧解析结果。
- 地图 ID 不匹配时（实时帧用临时 map id，保存的卡是另一个 id），服务端会把转给 HA 的帧 id 重写成保存的卡 id；如果改了固件版本，这个逻辑可能要跟着调。

## HA 里实体不出现

1. MQTT 集成是否连上（设置 → 设备与服务 → MQTT → 配置）。
2. `mqtt_host` 是否指向 mosquitto 而不是服务器自己。
3. discovery 前缀是否一致（默认 `homeassistant`）。
4. 日志里搜 `discovery`。若报 JSON 解析错误，多半是 `vacuum` 的 state 不是 JSON。
5. 改过实体名又被打回：中文名必须改 `ha.py` 的 discovery 描述，改 HA 注册表会被下一次 discovery 覆盖。

## vacuum 实体报 `supported_features` 非法

HA 的 `vacuum` 只接受 `start / stop / pause / return_home / locate` 等标准特性。加了 `battery`、`status` 之类自定义项会让整条 discovery 失效，实体直接不出现。

## 切回官方后 HA 里实体全没了

云端集成在设备"从账号消失"时会**自己删掉 config entry**。这不是坏了，是它认为设备不在了。

处理：

1. 从备份恢复条目：`ha/scripts/restore_entry.py`（读取 `core.config_entries.bak_*`）
2. 先让机器人连回厂商云（摘 DNS → 长按电源键重启）
3. 再在 HA 里重新添加集成并登录

所以「切回官方」不要做成一键，必须分步。

## 直接改 HA `.storage/*.json` 不生效

HA 正常退出时会用内存副本覆盖磁盘，改文件等于白改。正确做法：

- 实体/条目：走 WebSocket API（`config/entity_registry/update`、`config_entries/*`）
- 配置：改 yaml 后重启
- 万不得已要改文件：先停容器，改完再起

## 面板/App 里看不到地图实体

控制面板有自己的实体过滤名单（`settings.json` 的 `blacklist`），被加进去的实体会静默隐藏，看起来像功能坏了。先查名单。

## 服务器时间不对导致历史记录错乱

`history.py` 按时间戳结算清扫记录。宿主机时区错会导致记录时间偏移，用 `date` 核对，容器里设置 `TZ`。

## 拉取依赖超时

国内直连 GitHub 很慢，安装包/镜像走镜像站，例如 `https://ghfast.top/https://github.com/...`。

## 其它经验

- 机器人 IP 建议在路由器里按 MAC 绑静态，否则 DHCP 换 IP 后 `device_ip` 失效。
- 服务器重启后如果地图不更新，先确认机器人有没有重新连（MQTT session 断了它不一定立刻重连，重启机器人最快）。
- 抓包排查时注意：设备与服务器之间是 TLS，抓包只能看连接与端口，看不到明文。
