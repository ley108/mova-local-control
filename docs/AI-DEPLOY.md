# AI 部署指令

把下面的指令整段复制给能操作终端的 AI（Claude Code、Cursor、CodeBuddy、Codex CLI 等），它会先问清必要信息，再按步骤部署并自检。

> AI 只有聊天能力、不能执行命令时也能用：让它按 `docs/DEPLOY.md` 输出逐步命令，你自己粘贴执行。

---

## 方案 A：只部署 Docker + App（不接 Home Assistant）

```
【任务】在这台 Linux 主机上用 Docker 部署 MOVA P10 Pro Ultra 扫地机的本地服务器。
采用方案 A：只跑本地服务器 + 手机 App，不接 Home Assistant。

【项目】https://github.com/ley108/mova-local-control

【动手前先问我，一次问完，等我回答再开始】
1. 这台主机的局域网 IP 是多少？（用 ip addr 确认后跟我核对）
2. 扫地机型号是否为 dreame.vacuum.r9406？账号区域是否为 cn？
3. 扫地机的局域网 IP 是多少？（不知道可以跳过）
4. 局域网 DNS 由什么提供：dnsmasq/OpenWrt/iStoreOS、AdGuard Home、Pi-hole、ikuai、还是其它？
5. 8099、19974、13267、8443、19980 这几个端口当前是否被占用？（ss -lntp 查一下）

【执行要求】
- 严格按仓库 docs/DEPLOY.md 的第 1–6 步执行，不要跳步、不要自创流程。
- 每一步做完先验证，验证不通过就停下来报告，不要硬往下走。
- 不要刷机、不要改固件、不要动官方 App 的账号数据。
- 不要删除或改动主机上已有的 Docker 容器、镜像、网络；新容器统一命名 mova-server。
- 改任何系统配置（DNS、防火墙）前先备份：cp 原文件 原文件.bak-$(date +%F)。
- 需要重启机器人、重启路由器、断网这类操作，先告诉我原因并等我确认。
- 不要执行 rm -rf；清理只针对本项目产生的临时文件。
- 涉及写 .env 时，除 LAN_IP / DEVICE_MODEL / REGION 外保持默认，MQTT_HOST 必须留空。

【每步汇报格式】
做了什么 → 验证命令 → 实际输出（贴关键几行）→ 结论（通过/不通过）

【全部完成后输出】
1. docs/DEPLOY.md 第 9 节的验收清单，逐项 ✅/❌ 并附证据
2. 手机 App 要填的地址（形如 http://<IP>:8099）
3. 还需要我手动做什么（例如长按电源键重启机器人）
4. 备份文件路径与恢复方法
```

---

## 方案 B：Docker + App + Home Assistant

```
【任务】在这台 Linux 主机上用 Docker 部署 MOVA P10 Pro Ultra 扫地机本地服务器，
并接入 Home Assistant（方案 B：Docker + App + HA）。

【项目】https://github.com/ley108/mova-local-control

【动手前先问我，一次问完，等我回答再开始】
1. 这台主机的局域网 IP 是多少？
2. 扫地机型号是否 dreame.vacuum.r9406？账号区域是否 cn？扫地机 IP？
3. Home Assistant 跑在哪里：本机 Docker、另一台机器、还是 HAOS？访问地址与端口？
4. 是否已有可用的 MQTT Broker（Mosquitto / EMQX / HA 自带 add-on）？
   有的话给我地址与账号；没有就用仓库自带的 mosquitto。
5. 局域网 DNS 由什么提供？
6. 8099、19974、13267、8443、19980、1883 是否被占用？

【执行要求】
- 严格按 docs/DEPLOY.md 第 1–7 步执行；第 7 步（HA）做完再做第 9 步验收。
- 起 Mosquitto 用 docker compose --profile ha，容器名 mova-mqtt，端口 1883。
- .env 里 MQTT_HOST 必须填这台主机的局域网 IP，不能写 127.0.0.1。
- 不要改动我现有的 HA 配置、仪表盘、自动化；只做「添加 MQTT 集成」这一件事。
  如果需要改 HA 的 yaml，先把改动内容给我看，我同意后再写。
- 不要删除或改动主机上已有的 Docker 容器与镜像；新容器只允许 mova-server 与 mova-mqtt。
- 改系统配置前备份原文件；不要执行 rm -rf。
- 需要重启机器人/路由器时先问我。

【HA 部分要求】
- 添加 MQTT 集成后，等 10 秒再查实体，确认出现 vacuum.* 与 camera.*_map。
- 如果实体没出现，先看 docker compose logs mova-server 里有没有 MQTT 连接错误，
  再检查 HA 的 MQTT 集成是否连到了正确的 broker。
- 不要试图通过改 HA 的 .storage 文件来改实体名（会被 discovery 覆盖）。

【全部完成后输出】
1. 验收清单（第 9 节）逐项 ✅/❌ 附证据
2. App 连接地址、HA 里真空实体 ID、地图实体 ID
3. 还需要我手动做什么
4. 备份路径与回滚步骤
```

---

## 一句话版本

懒得写长指令时，直接发这句：

```
读 https://github.com/ley108/mova-local-control 的 docs/AI-DEPLOY.md，
按「方案 A」帮我部署，先问我需要的信息，每步验证后再继续。
```

要接 HA 就把「方案 A」换成「方案 B」。

---

## AI 需要向你确认的信息

| 信息 | 用途 | 备注 |
|---|---|---|
| 服务器局域网 IP | 写进 `LAN_IP`，机器人上传回连地址 | 必填 |
| 机型 | `DEVICE_MODEL` | P10 Pro Ultra = `dreame.vacuum.r9406` |
| 账号区域 | `REGION` | 国内 `cn` |
| 机器人 IP | `DEVICE_IP`，仅诊断 | 建议 DHCP 绑定 |
| DNS 提供方 | 决定用哪种方式做劫持 | 决定第 3 步命令 |
| 端口占用 | 冲突要提前发现 | `ss -lntp` |
| HA 地址（方案 B） | 添加 MQTT 集成 | — |
| 现有 Broker（方案 B） | 复用还是新建 | — |

---

## 给 AI 的硬性边界

这几条建议写进任何部署指令里，能避免大部分事故：

1. **不刷机、不改固件**。`r9406` 不在 Valetudo 支持列表，硬刷变砖。
2. **不碰已有容器**。只新建 `mova-server`（和方案 B 的 `mova-mqtt`）。
3. **改系统配置先备份**，尤其是 `/etc/config/dhcp`、`/etc/dnsmasq.conf`。
4. **重启类操作要人工确认**：机器人、路由器、HA。
5. **不用 `rm -rf`**，不清理非本项目文件。
6. **不写死敏感信息**到仓库文件里，配置只进 `.env`。
7. **验证优先**：每步都有可执行的验证命令，没通过不继续。

---

## 常见失败与对应动作

| 现象 | AI 应做什么 |
|---|---|
| `docker compose up` 报端口占用 | `ss -lntp \| grep <端口>` 找出占用进程，报告给用户，不要 kill |
| 容器起来但 `:8099/api/state` 连不上 | 看 `docker compose logs mova-server`，多半是证书缺失或 `.env` 没读到 |
| 机器人一直不连 | 先验 `nslookup 域名` 是否指向服务器；再确认机器人已重启；再查防火墙 |
| 状态有值但地图不更新 | 检查 `LAN_IP` 是否是机器人可达地址、`UPLOAD_SCHEME` 是否与固件一致 |
| HA 实体不出现 | 查 `MQTT_HOST` 是否为局域网 IP、broker 是否在跑、discovery 前缀是否一致 |
| 实体出现但名字是英文 | 说明 discovery 生效了，改名要改 `server/app/ha.py` 后重启容器 |

更细的排查见 [TROUBLESHOOTING.md](TROUBLESHOOTING.md)。

---

## 部署完成后

1. 手机装 App：从 [Releases](https://github.com/ley108/mova-local-control/releases/latest) 下载，连接设置里选「本地服务器」，地址填 `http://<服务器IP>:8099`。
2. 想让 AI 继续做自动化、改 UI、加功能，直接把本仓库路径给它，`AGENTS.md` 里有项目约定。
3. 定期备份：`tar czf mova-backup-$(date +%F).tgz .env data server/certs`。
