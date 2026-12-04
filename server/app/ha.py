"""Home-Assistant-Anbindung per MQTT-Discovery."""
from __future__ import annotations

import json
import logging
from typing import Any

import paho.mqtt.client as mqtt

from device import Device, MODE, SUCTION, WATER, MODE_NAMES, SUCTION_NAMES, WATER_NAMES

log = logging.getLogger("ha")



def _last_clean_ts() -> str:
    """最近一次清扫完成时间（ISO8601），来自本地 recorder history。"""
    import datetime, pathlib
    try:
        h = json.loads(pathlib.Path("/data/history.json").read_text())
        if isinstance(h, list) and h:
            end = h[-1].get("end")
            if end:
                return datetime.datetime.fromtimestamp(
                    int(end), datetime.timezone.utc
                ).isoformat()
    except Exception:
        pass
    return ""

class HaBridge:
    def __init__(self, device: Device, cfg: dict[str, Any], loop=None) -> None:
        self.dev = device
        self.loop = loop
        self.host = cfg.get("mqtt_host", "core-mosquitto")
        self.port = int(cfg.get("mqtt_port", 1883))
        self.user = cfg.get("mqtt_username") or None
        self.password = cfg.get("mqtt_password") or None
        self.base = f"dreame_local/{device.did}"
        self.name = cfg.get("device_name") or "Dreame"
        self.discovery = cfg.get("discovery_prefix", "homeassistant")
        self.client: mqtt.Client | None = None
        self.connected = False

    # ------------------------------------------------------------------ setup
    def start(self) -> None:
        try:
            self.client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=f"dreame_local_{self.dev.did}")
        except (AttributeError, TypeError):  # paho < 2
            self.client = mqtt.Client(client_id=f"dreame_local_{self.dev.did}")
        if self.user:
            self.client.username_pw_set(self.user, self.password)
        self.client.will_set(f"{self.base}/availability", "offline", retain=True)
        self.client.on_connect = self._on_connect
        self.client.on_message = self._on_message
        self.client.reconnect_delay_set(2, 30)
        self.client.connect_async(self.host, self.port, keepalive=45)
        self.client.loop_start()
        log.info("MQTT-Discovery verbindet zu %s:%s", self.host, self.port)

    def stop(self) -> None:
        if self.client:
            self.client.loop_stop()
            try:
                self.client.disconnect()
            except Exception:
                pass

    # --------------------------------------------------------------- callbacks
    def _on_connect(self, client, userdata, flags, rc, props=None):
        if getattr(rc, "value", rc) not in (0, "Success"):
            log.warning("MQTT-Verbindung abgelehnt: %s", rc)
            return
        self.connected = True
        log.info("MQTT verbunden")
        self._discovery()
        client.publish(f"{self.base}/availability", "online", retain=True)
        for topic in (
            f"{self.base}/vacuum/command",
            f"{self.base}/select/suction/set",
            f"{self.base}/select/water/set",
            f"{self.base}/select/mode/set",
            f"{self.base}/button/+/press",
        ):
            client.subscribe(topic)
        self.publish_state()

    def _on_message(self, client, userdata, msg):
        payload = msg.payload.decode(errors="replace").strip()
        topic = msg.topic
        log.info("HA-Kommando %s = %s", topic, payload)
        try:
            if topic.endswith("/vacuum/command"):
                self._vacuum_command(payload)
            elif topic.endswith("/select/suction/set"):
                self._select("SUCTION_LEVEL", payload, SUCTION_NAMES)
            elif topic.endswith("/select/water/set"):
                self._select("WATER_VOLUME", payload, WATER_NAMES)
            elif topic.endswith("/select/mode/set"):
                self._select("CLEANING_MODE", payload, MODE_NAMES)
            elif "/button/" in topic and topic.endswith("/press"):
                name = topic.split("/")[-2]
                self._button(name)
        except Exception:
            log.exception("Kommando fehlgeschlagen")

    # ---------------------------------------------------------------- commands
    def _vacuum_command(self, payload: str) -> None:
        mapping = {
            "start": ("START", None),
            "stop": ("STOP", None),
            "pause": ("PAUSE", None),
            "return_to_base": ("CHARGE", None),
            "locate": ("LOCATE", None),
        }
        if payload in mapping:
            import asyncio

            action, _ = mapping[payload]
            asyncio.run_coroutine_threadsafe(self.dev.action(action), self.loop)

    def _select(self, prop: str, payload: str, names: dict[int, str]) -> None:
        import asyncio

        rev = {v.lower(): k for k, v in names.items()}
        if payload in rev:
            asyncio.run_coroutine_threadsafe(self.dev.set_property(prop, rev[payload]), self.loop)

    def _button(self, name: str) -> None:
        import asyncio

        actions = {"locate": "LOCATE", "auto_empty": "START_AUTO_EMPTY", "wash": "START_WASHING"}
        if name in actions:
            asyncio.run_coroutine_threadsafe(self.dev.action(actions[name]), self.loop)


    # --------------------------------------------------------------- discovery
    def _device_block(self) -> dict[str, Any]:
        return {
            "identifiers": [f"dreame_local_{self.dev.did}"],
            "name": "扫地机器人",
            "manufacturer": "Dreame",
            "model": self.dev.model,
            "sw_version": self.dev.ver or "unbekannt",
        }

    def _discovery(self) -> None:
        assert self.client
        dev = self._device_block()
        uid = f"dreame_local_{self.dev.did}"

        def cfg(component: str, obj: str, payload: dict) -> None:
            payload.setdefault("device", dev)
            payload.setdefault("availability_topic", f"{self.base}/availability")
            self.client.publish(
                f"{self.discovery}/{component}/{uid}_{obj}/config",
                json.dumps(payload, ensure_ascii=False),
                retain=True,
            )

        cfg(
            "vacuum",
            "vacuum",
            {
                "unique_id": f"{uid}_vacuum",
                "name": "扫地机器人",
                "schema": "state",
                "state_topic": f"{self.base}/vacuum/state",
                "command_topic": f"{self.base}/vacuum/command",
                "json_attributes_topic": f"{self.base}/vacuum/attributes",
                "battery_level_topic": f"{self.base}/sensor/battery/state",
                "battery_level_template": "{{ value }}",
                "supported_features": ["start", "stop", "pause", "return_home", "locate"],
                "payload_start": "start",
                "payload_stop": "stop",
                "payload_pause": "pause",
                "payload_return_to_base": "return_to_base",
                "payload_locate": "locate",
            },
        )

        sensors = {
            "battery": ("电量", "battery", "%", "battery"),
            "state_text": ("状态", "state", None, None),
            "error": ("故障", "error", None, None),
            "area": ("已清扫面积", "cleaned_area", "m²", None),
            "time": ("清扫时长", "cleaning_time", "min", "duration"),
            "suction": ("吸力档位", "suction", None, None),
            "water": ("水量档位", "water", None, None),
            "mode": ("清扫模式", "mode", None, None),
            "main_brush": ("主刷寿命", "main_brush", "%", None),
            "side_brush": ("边刷寿命", "side_brush", "%", None),
            "filter": ("滤网寿命", "filter", "%", None),
            "sensor": ("传感器清洁", "sensor", "%", None),
            "total_area": ("累计面积", "total_area", None, None),
            "total_time": ("累计时长", "total_time", None, None),
            "total_count": ("清扫次数", "total_count", None, None),
            "last_clean": ("最近清扫时间", "last_clean", None, "timestamp"),
        }
        for obj, (name, key, unit, dclass) in sensors.items():
            p: dict[str, Any] = {
                "name": name,
                "unique_id": f"{uid}_{obj}",
                "state_topic": f"{self.base}/sensor/{obj}/state",
                "value_template": "{{ value }}",
            }
            if unit:
                p["unit_of_measurement"] = unit
            if dclass:
                p["device_class"] = dclass
            if obj == "battery":
                p["device_class"] = "battery"
            cfg("sensor", obj, p)

        for obj, name, options, topic in (
            ("suction", "吸力档位", [v.lower() for v in SUCTION_NAMES.values() if v != "UNKNOWN"], "suction"),
            ("water", "水量档位", [v.lower() for v in WATER_NAMES.values() if v != "UNKNOWN"], "water"),
            ("mode", "模式", [v.lower() for v in MODE_NAMES.values() if v != "UNKNOWN"], "mode"),
        ):
            cfg(
                "select",
                obj,
                {
                    "name": name,
                    "unique_id": f"{uid}_select_{obj}",
                    "options": options,
                    "state_topic": f"{self.base}/sensor/{topic}/state",
                    "command_topic": f"{self.base}/select/{obj}/set",
                },
            )

        for obj, name in (("locate", "寻找机器人"), ("auto_empty", "基站集尘"), ("wash", "清洗拖布")):
            cfg(
                "button",
                obj,
                {
                    "name": name,
                    "unique_id": f"{uid}_button_{obj}",
                    "command_topic": f"{self.base}/button/{obj}/press",
                    "payload_press": "press",
                },
            )

    # ------------------------------------------------------------------- state
    def publish_state(self) -> None:
        if not (self.client and self.connected):
            return
        s = self.dev.snapshot()
        c = self.client
        # Attribute kompakt halten (kein 371-Property-Dump im Recorder)
        attrs = {k: v for k, v in s.items() if k not in ("props",)}
        attrs["props"] = {k: v for k, v in s["props"].items() if v is not None}
        c.publish(f"{self.base}/vacuum/state", json.dumps({"state": s["ha_state"]}), retain=True)
        c.publish(f"{self.base}/vacuum/attributes", json.dumps(attrs, ensure_ascii=False), retain=True)
        values = {
            "battery": s.get("battery"),
            "state_text": s.get("state"),
            "error": s.get("error") or "kein Fehler",
            "area": s.get("cleaned_area"),
            "time": s.get("cleaning_time"),
            "suction": s.get("suction"),
            "water": s.get("water"),
            "mode": s.get("mode"),
            "main_brush": s.get("main_brush"),
            "side_brush": s.get("side_brush"),
            "filter": s.get("filter"),
            "sensor": s.get("sensor"),
            "total_area": s.get("total_area"),
            "total_time": s.get("total_time"),
            "total_count": s.get("total_count"),
            "last_clean": _last_clean_ts(),
        }
        for obj, value in values.items():
            c.publish(f"{self.base}/sensor/{obj}/state", "" if value is None else str(value), retain=True)
        c.publish(f"{self.base}/availability", "online" if s["online"] else "offline", retain=True)
