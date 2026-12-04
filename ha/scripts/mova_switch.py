#!/usr/bin/env python3
"""MOVA 模式切换：官方云端 / 本地 MQTT。

用法（在 HA 容器内执行）：
  python3 /config/mova_switch.py status
  python3 /config/mova_switch.py official [--dry-run]
  python3 /config/mova_switch.py local    [--dry-run]

做的事：
  1. 开/关 dreame_vacuum 云端集成那条 config entry（discovery 由对方负责）；
  2. 把主 vacuum 实体的 entity_id 在「云端」和「本地」之间互换，
     让仪表盘 / 自动化 / 控制面板里写死的 vacuum.p10s_pro_ultra 始终指向当前生效的那套；
  3. 官方模式下把本地 MQTT 那批实体整体禁用，本地模式下反过来启用，
     避免卡片里出现「两台机器人」。
"""
# ---------------------------------------------------------------
# 首次使用前，把下面两个占位符替换成你自己的值：
#   AA:BB:CC:DD:EE:FF  → 机器人网卡 MAC（与 options.json 的 mac 一致）
#   YOUR_DEVICE_DID    → 机器人 DID（与 options.json 的 device_did 一致）
# ---------------------------------------------------------------
import json
import os
import shutil
import sys
import time

CFG = "/config/.storage/core.config_entries"
REG = "/config/.storage/core.entity_registry"
MODE_FILE = "/config/mova_mode.txt"

CLOUD_DOMAIN = "dreame_vacuum"
CLOUD_VACUUM_UID = "AA:BB:CC:DD:EE:FF_dreame_vacuum"
LOCAL_VACUUM_UID = "dreame_local_YOUR_DEVICE_DID_vacuum"
LOCAL_PREFIX = "dreame_local_YOUR_DEVICE_DID_"

MAIN_ID = "vacuum.p10s_pro_ultra"
CLOUD_ID = "vacuum.p10s_pro_ultra_cloud_old"
LOCAL_ID = "vacuum.p10s_pro_ultra_local"


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def save(path, data):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, path)


def backup(path):
    dst = "%s.bak_mova_mode_%s" % (path, time.strftime("%Y%m%d-%H%M%S"))
    shutil.copy2(path, dst)
    return dst


def find_entry(cfg):
    for e in cfg["data"]["entries"]:
        if e.get("domain") == CLOUD_DOMAIN:
            return e
    return None


def by_uid(reg, uid):
    for e in reg["data"]["entities"]:
        if e.get("unique_id") == uid:
            return e
    return None


def report(step, msg):
    print("  %-9s %s" % (step, msg))


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    dry = "--dry-run" in sys.argv
    action = args[0] if args else "status"

    cfg = load(CFG)
    reg = load(REG)
    entry = find_entry(cfg)
    if entry is None:
        print(json.dumps({"ok": False, "error": "dreame_vacuum config entry 不存在"}))
        return 2
    cloud_vac = by_uid(reg, CLOUD_VACUUM_UID)
    local_vac = by_uid(reg, LOCAL_VACUUM_UID)

    cur = "local" if entry.get("disabled_by") else "official"
    if action == "status":
        print(json.dumps({
            "ok": True,
            "mode": cur,
            "entry_disabled_by": entry.get("disabled_by"),
            "cloud_entity": cloud_vac and cloud_vac.get("entity_id"),
            "local_entity": local_vac and local_vac.get("entity_id"),
            "local_entities_disabled": sum(
                1 for e in reg["data"]["entities"]
                if str(e.get("unique_id", "")).startswith(LOCAL_PREFIX) and e.get("disabled_by")
            ),
            "local_entities_total": sum(
                1 for e in reg["data"]["entities"]
                if str(e.get("unique_id", "")).startswith(LOCAL_PREFIX)
            ),
            "mode_file": (open(MODE_FILE).read().strip() if os.path.exists(MODE_FILE) else ""),
        }, ensure_ascii=False, indent=1))
        return 0

    if action not in ("official", "local"):
        print(json.dumps({"ok": False, "error": "未知动作 %s" % action}))
        return 2
    if action == cur:
        print(json.dumps({"ok": True, "mode": cur, "changed": False, "note": "已经是该模式"}))

    # ---------- 1. config entry ----------
    new_disabled = None if action == "official" else "user"
    if entry.get("disabled_by") != new_disabled:
        report("entry", "disabled_by %r -> %r" % (entry.get("disabled_by"), new_disabled))
        entry["disabled_by"] = new_disabled

    # ---------- 2. 主 vacuum 实体互换 id（先落到临时名，避免撞车） ----------
    want_cloud = MAIN_ID if action == "official" else CLOUD_ID
    want_local = MAIN_ID if action == "local" else LOCAL_ID
    if cloud_vac and local_vac:
        if cloud_vac.get("entity_id") != want_cloud or local_vac.get("entity_id") != want_local:
            cloud_vac["entity_id"] = "vacuum.__swap_cloud"
            local_vac["entity_id"] = "vacuum.__swap_local"
            cloud_vac["entity_id"] = want_cloud
            local_vac["entity_id"] = want_local
            report("vacuum", "云端 -> %s / 本地 -> %s" % (want_cloud, want_local))
    elif local_vac:
        # 云端条目丢了（或从未注册过实体）时，至少保证本地那条占住主 id
        if local_vac.get("entity_id") != want_local:
            local_vac["entity_id"] = "vacuum.__swap_local"
            local_vac["entity_id"] = want_local
        report("vacuum", "只有本地实体：-> %s（云端未注册）" % want_local)
    else:
        report("vacuum", "警告：主实体都没找到")

    # ---------- 3. 本地 MQTT 实体整体启用/禁用 ----------
    n = 0
    for e in reg["data"]["entities"]:
        if str(e.get("unique_id", "")).startswith(LOCAL_PREFIX):
            want = "user" if action == "official" else None
            if e.get("disabled_by") != want:
                e["disabled_by"] = want
                n += 1
    report("entities", "本地实体改动 %d 个（目标 disabled_by=%r）" % (n, "user" if action == "official" else None))

    if dry:
        report("dry-run", "不写盘")
        return 0

    b1 = backup(CFG)
    b2 = backup(REG)
    save(CFG, cfg)
    save(REG, reg)
    with open(MODE_FILE, "w", encoding="utf-8") as f:
        f.write(action + "\n")
    report("saved", "备份 %s / %s" % (os.path.basename(b1), os.path.basename(b2)))
    print(json.dumps({"ok": True, "mode": action, "changed": True}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
