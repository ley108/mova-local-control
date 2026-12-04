#!/usr/bin/env python3
"""一次性体检：HA 里 MOVA 相关的关键实体/脚本是否存在。"""
import json
import sys

sys.path.insert(0, "/config")
from ha_call import call  # noqa: E402

TARGETS = [
    "sensor.time",
    "vacuum.p10s_pro_ultra",
    "vacuum.p10s_pro_ultra_local",
    "vacuum.p10s_pro_ultra_cloud_old",
    "script.mova_switch_official",
    "script.mova_switch_local",
]

out = {}
for t in TARGETS:
    code, text = call("GET", "/api/states/" + t)
    if code == 200:
        d = json.loads(text)
        out[t] = {"state": d.get("state"), "name": d.get("attributes", {}).get("friendly_name")}
    else:
        out[t] = "MISSING(%d)" % code

code, text = call("GET", "/api/states")
try:
    allst = json.loads(text)
    if isinstance(allst, list):
        out["_total_states"] = len(allst)
except Exception:
    out["_total_states"] = text[:80]

code, text = call("GET", "/api/services")
try:
    svcs = json.loads(text)
    for dom in svcs:
        if dom.get("domain") == "shell_command":
            out["shell_command"] = [s for s in dom.get("services", {})]
except Exception:
    pass

print(json.dumps(out, ensure_ascii=False, indent=1))
