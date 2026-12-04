#!/usr/bin/env python3
"""用控制面板保存的 HA 令牌调用 HA REST API（仅用于本地验证，不打印令牌）。

用法：python3 /config/ha_call.py GET /api/states/vacuum.p10s_pro_ultra
      python3 /config/ha_call.py POST /api/services/script/turn_on '{"entity_id":"script.mova_switch_local"}'
"""
import json
import sys
import urllib.error
import urllib.request

from cryptography.fernet import Fernet

KEY = "/config/.mova/secret.key"
SETTINGS = "/config/.mova/settings.json"


def token():
    key = open(KEY, "rb").read().strip()
    cfg = json.load(open(SETTINGS, encoding="utf-8"))
    return Fernet(key).decrypt(cfg["tokenEncrypted"].encode()).decode()


def call(method, path, body=None):
    url = "http://127.0.0.1:8123" + path
    data = body.encode() if isinstance(body, str) else (
        json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token())
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:600]


def main():
    method = sys.argv[1]
    path = sys.argv[2]
    body = sys.argv[3] if len(sys.argv) > 3 else None
    code, text = call(method, path, body)
    if len(text) > 3000:
        try:
            data = json.loads(text)
            if isinstance(data, list):
                text = json.dumps(data[:12], ensure_ascii=False, indent=1) + "\n...total %d" % len(data)
        except Exception:
            text = text[:3000]
    print(code, text)


if __name__ == "__main__":
    main()
