#!/bin/sh
# MOVA 模式跟随器：让 dnsmasq 的劫持条目与 HA 记录的当前模式保持一致。
#
#   /opt/docker/Configs/HomeAssistant/mova_mode.txt  ← HA 端 mova_switch.py 写入
#     official → 删掉劫持，机器人重启后回官方云
#     local    → 加上劫持，机器人重启后连本地 broker
#
# 由 cron 每分钟跑一次，只在模式变化时动 dnsmasq。

MODE_FILE=/opt/docker/Configs/HomeAssistant/mova_mode.txt
STATE_FILE=/opt/docker/MOVA-Local/mova_dns_mode
LOG=/opt/docker/MOVA-Local/mova_mode_dns.log
HOST_RULE='/20000.mt.cn.iot.mova-tech.com/192.168.1.10'

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"
    # 日志留最近 200 行
    tail -n 200 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG"
}

[ -f "$MODE_FILE" ] || exit 0
mode=$(tr -d ' \t\r\n' < "$MODE_FILE")
case "$mode" in
    official|local) ;;
    *) exit 0 ;;
esac

prev=$(cat "$STATE_FILE" 2>/dev/null)
[ "$mode" = "$prev" ] && exit 0

has_rule() {
    uci -q get dhcp.@dnsmasq[0].address | grep -qF "$HOST_RULE"
}

case "$mode" in
    official)
        if has_rule; then
            uci -q del_list dhcp.@dnsmasq[0].address="$HOST_RULE"
            uci -q commit dhcp
            /etc/init.d/dnsmasq restart >/dev/null 2>&1
            log "切到 official：已移除劫持 $HOST_RULE"
        else
            log "切到 official：劫持本就不存在"
        fi
        ;;
    local)
        if has_rule; then
            log "切到 local：劫持已存在"
        else
            uci -q add_list dhcp.@dnsmasq[0].address="$HOST_RULE"
            uci -q commit dhcp
            /etc/init.d/dnsmasq restart >/dev/null 2>&1
            log "切到 local：已恢复劫持 $HOST_RULE"
        fi
        ;;
esac

echo "$mode" > "$STATE_FILE"
exit 0
