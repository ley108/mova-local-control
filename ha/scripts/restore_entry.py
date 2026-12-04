#!/usr/bin/env python3
"""把被切换弄丢的 dreame_vacuum 条目从备份里捞回来（取包含该条目的最新备份）。"""
import glob
import json
import os
import shutil

TARGET = "/config/.storage/core.config_entries"


def has_entry(path):
    try:
        d = json.load(open(path, encoding="utf-8"))
    except Exception:
        return False
    return any(e.get("domain") == "dreame_vacuum" for e in d["data"]["entries"])


cands = sorted(glob.glob(TARGET + ".bak_*"), key=os.path.getmtime, reverse=True)
print("备份文件:", [os.path.basename(c) for c in cands[:6]])
for c in cands:
    if has_entry(c):
        shutil.copy2(TARGET, TARGET + ".broken_" + os.path.basename(c).split(".")[-1])
        shutil.copy2(c, TARGET)
        d = json.load(open(TARGET, encoding="utf-8"))
        e = [x for x in d["data"]["entries"] if x.get("domain") == "dreame_vacuum"][0]
        print("已恢复自:", os.path.basename(c))
        print(json.dumps({k: e.get(k) for k in ("title", "disabled_by", "unique_id", "version")},
                         ensure_ascii=False))
        break
else:
    print("没有找到含 dreame_vacuum 的备份")
