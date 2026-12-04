"""清扫记录：会话识别 + SQLite 落库 + 云端导入。

为什么不是"直接读云端历史"：
    这个机型在厂商云上没有可查询的任务列表接口（/iotstatus/history 恒返回
    空数组，cleanRecord 之类路径 404），官方 App 的"清洁记录"页读的是手机
    本地库。所以本地这一层必须自己产出记录——机器人的实时状态里已经有
    面积、时长、档位，足够还原一次完整的清扫。

两条数据入口：
    1. observe(snapshot)：后台每 5 秒采样一次，识别"开始清扫 → 回站"的会话，
       结算成一条记录（source=local）；
    2. import_records(records)：云端能拿到的任何记录（消息中心/归档/手工
       JSON）都从这里进，去重后落库（source=cloud）。

兼容性：除了 SQLite，还会同步写 /data/history.json（升序，最新在最后）。
ha.py 的"上次清扫完成时间"传感器读的就是这个文件，格式不能改。
"""
from __future__ import annotations

import asyncio
import json
import logging
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any, Iterable

log = logging.getLogger("history")

# 这两个 ha_state 视为"一次清扫仍在进行"。paused 也算，否则暂停回来会断成两条。
ACTIVE_HA = {"cleaning", "paused"}
# 回站/充电/待机都算会话结束；离线时（online=False）保持会话不动。
END_HA = {"docked", "idle", "error"}
# 结束判定要连续两次采样一致，避开厂商云瞬时抖动
END_GRACE = 2
# 太短的会话不记账（误触启动、中途取消）
MIN_SECONDS = 60
MIN_AREA = 1

COLUMNS = (
    "start", "end", "duration", "area", "minutes", "rooms", "mode", "suction",
    "water", "error", "source", "battery_start", "battery_end",
)


def _as_int(v: Any, default: int = 0) -> int:
    try:
        if isinstance(v, bool):
            return int(v)
        if isinstance(v, (int, float)):
            return int(v)
        if isinstance(v, str):
            return int(float(v))
    except (TypeError, ValueError):
        pass
    return default


class HistoryRecorder:
    """清扫会话记录器。线程内同步调用，HTTP 侧直接读 SQLite。"""

    def __init__(self, device: Any, data_dir: Path, interval: float = 5.0) -> None:
        self.dev = device
        self.data_dir = Path(data_dir)
        self.db_path = self.data_dir / "history.db"
        self.json_path = self.data_dir / "history.json"
        self.interval = interval
        self._lock = threading.Lock()
        self._session: dict[str, Any] | None = None
        self._idle_ticks = 0
        self._init_db()

    # ------------------------------------------------------------ 存储

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path, timeout=10)
        conn.row_factory = sqlite3.Row
        return conn

    def _init_db(self) -> None:
        try:
            self.data_dir.mkdir(parents=True, exist_ok=True)
            with self._connect() as conn:
                conn.execute(
                    """
                    CREATE TABLE IF NOT EXISTS cleans (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        start INTEGER NOT NULL,
                        end INTEGER NOT NULL,
                        duration INTEGER NOT NULL DEFAULT 0,
                        area INTEGER NOT NULL DEFAULT 0,
                        minutes INTEGER NOT NULL DEFAULT 0,
                        rooms TEXT NOT NULL DEFAULT '',
                        mode TEXT NOT NULL DEFAULT '',
                        suction TEXT NOT NULL DEFAULT '',
                        water TEXT NOT NULL DEFAULT '',
                        error TEXT NOT NULL DEFAULT '',
                        source TEXT NOT NULL DEFAULT 'local',
                        battery_start INTEGER NOT NULL DEFAULT -1,
                        battery_end INTEGER NOT NULL DEFAULT -1
                    )
                    """
                )
                conn.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS cleans_uniq "
                    "ON cleans(start, end, source)"
                )
                conn.execute("CREATE INDEX IF NOT EXISTS cleans_start ON cleans(start DESC)")
        except Exception as exc:  # pragma: no cover - 磁盘异常只记日志
            log.warning("记录库初始化失败：%s", exc)

    @staticmethod
    def _row(r: sqlite3.Row) -> dict[str, Any]:
        return {k: r[k] for k in COLUMNS}

    def records(self, limit: int = 100, offset: int = 0) -> list[dict[str, Any]]:
        limit = max(1, min(limit, 1000))
        try:
            with self._lock, self._connect() as conn:
                rows = conn.execute(
                    f"SELECT {', '.join(COLUMNS)} FROM cleans "
                    "ORDER BY start DESC LIMIT ? OFFSET ?",
                    (limit, max(0, offset)),
                ).fetchall()
            return [self._row(r) for r in rows]
        except Exception as exc:
            log.warning("读取记录失败：%s", exc)
            return []

    def summary(self) -> dict[str, Any]:
        try:
            with self._lock, self._connect() as conn:
                row = conn.execute(
                    "SELECT COUNT(*) c, COALESCE(SUM(area),0) a, "
                    "COALESCE(SUM(minutes),0) m, MIN(start) f, MAX(start) l FROM cleans"
                ).fetchone()
                per_source = {
                    r["source"]: r["c"]
                    for r in conn.execute(
                        "SELECT source, COUNT(*) c FROM cleans GROUP BY source"
                    ).fetchall()
                }
            return {
                "count": _as_int(row["c"]),
                "area": _as_int(row["a"]),
                "minutes": _as_int(row["m"]),
                "first": _as_int(row["f"]),
                "last": _as_int(row["l"]),
                "sources": per_source,
            }
        except Exception as exc:
            log.warning("统计记录失败：%s", exc)
            return {"count": 0, "area": 0, "minutes": 0, "first": 0, "last": 0, "sources": {}}

    INT_COLUMNS = {"start", "end", "duration", "area", "minutes", "battery_start", "battery_end"}

    def _insert(self, rec: dict[str, Any]) -> int:
        cols = ", ".join(COLUMNS)
        marks = ", ".join("?" for _ in COLUMNS)
        values = tuple(
            _as_int(rec.get(c), -1 if c.startswith("battery") else 0)
            if c in self.INT_COLUMNS
            else str(rec.get(c) or "")
            for c in COLUMNS
        )
        with self._lock, self._connect() as conn:
            cur = conn.execute(
                f"INSERT OR IGNORE INTO cleans ({cols}) VALUES ({marks})", values
            )
            return cur.rowcount or 0

    def _sync_json(self) -> None:
        """给 ha.py 的兼容视图：升序、最多 500 条、最新在最后。"""
        try:
            rows = self.records(limit=500)
            rows.sort(key=lambda r: (r.get("start") or 0, r.get("end") or 0))
            self.json_path.write_text(json.dumps(rows, ensure_ascii=False))
        except Exception as exc:
            log.debug("同步 history.json 失败：%s", exc)

    def add(self, rec: dict[str, Any], source: str = "local") -> bool:
        rec = dict(rec)
        rec["source"] = source
        inserted = self._insert(rec)
        if inserted:
            self._sync_json()
        return bool(inserted)

    def clear(self, source: str | None = None) -> int:
        try:
            with self._lock, self._connect() as conn:
                if source:
                    cur = conn.execute("DELETE FROM cleans WHERE source = ?", (source,))
                else:
                    cur = conn.execute("DELETE FROM cleans")
                deleted = cur.rowcount or 0
        except Exception as exc:
            log.warning("清空记录失败：%s", exc)
            return 0
        self._sync_json()
        return deleted

    # ------------------------------------------------------------ 云端导入

    @staticmethod
    def _normalize(item: dict[str, Any], source: str) -> dict[str, Any] | None:
        """把各种来源的字段名归一。云端给什么都不保证，所以尽量猜。"""
        if not isinstance(item, dict):
            return None
        start = _as_int(
            item.get("start") or item.get("start_time") or item.get("startTs")
            or item.get("begin") or item.get("time") or item.get("ts")
        )
        if start > 10_000_000_000:  # 毫秒
            start //= 1000
        end = _as_int(item.get("end") or item.get("end_time") or item.get("endTs") or item.get("finish"))
        if end > 10_000_000_000:
            end //= 1000
        duration = _as_int(item.get("duration") or item.get("seconds") or item.get("cost_time"))
        minutes = _as_int(item.get("minutes"))
        if not minutes and duration:
            minutes = duration // 60
        if not duration and minutes:
            duration = minutes * 60
        if not start and end:
            start = end - duration
        if not start:
            return None
        if not end:
            end = start + duration
        area = _as_int(
            item.get("area") or item.get("cleaned_area") or item.get("clean_area")
            or item.get("cleanArea")
        )
        rooms = item.get("rooms") or item.get("room") or item.get("segments") or ""
        if isinstance(rooms, (list, tuple)):
            rooms = "、".join(str(r) for r in rooms if r not in (None, ""))
        return {
            "start": start,
            "end": end,
            "duration": duration or max(0, end - start),
            "area": area,
            "minutes": minutes,
            "rooms": str(rooms)[:200],
            "mode": str(item.get("mode") or "")[:40],
            "suction": str(item.get("suction") or "")[:40],
            "water": str(item.get("water") or "")[:40],
            "error": str(item.get("error") or "")[:80],
            "source": source,
            "battery_start": _as_int(item.get("battery_start"), -1),
            "battery_end": _as_int(item.get("battery_end"), -1),
        }

    def import_records(
        self, items: Iterable[dict[str, Any]], source: str = "cloud"
    ) -> dict[str, int]:
        """批量导入。相同 (start, end, source) 只留一条，可反复执行。"""
        inserted = skipped = 0
        for item in items or []:
            rec = self._normalize(item, source)
            if not rec:
                skipped += 1
                continue
            if self._insert(rec):
                inserted += 1
            else:
                skipped += 1
        if inserted:
            self._sync_json()
        return {"inserted": inserted, "skipped": skipped}

    # ------------------------------------------------------------ 会话识别

    def observe(self, snap: dict[str, Any]) -> dict[str, Any] | None:
        """采样一次。返回刚结算的记录（如果有），否则 None。"""
        if not isinstance(snap, dict):
            return None
        # 离线/无状态码：保持当前会话，避免把一次清扫切断
        if snap.get("online") is False or snap.get("state_code") is None:
            return None

        ha = str(snap.get("ha_state") or "")
        state = str(snap.get("state") or "")
        area = _as_int(snap.get("cleaned_area"))
        seconds = _as_int(snap.get("cleaning_time"))
        battery = _as_int(snap.get("battery"), -1)

        if ha in ACTIVE_HA:
            self._idle_ticks = 0
            s = self._session
            if s is None:
                self._session = {
                    "start": int(time.time()),
                    "area": max(0, area),
                    "seconds": max(0, seconds),
                    "battery_start": battery,
                    "mode": str(snap.get("mode") or ""),
                    "suction": str(snap.get("suction") or ""),
                    "water": str(snap.get("water") or ""),
                }
                log.info("清扫会话开始（%s，%s m²）", state, area)
                return None
            s["area"] = max(s["area"], area)
            s["seconds"] = max(s["seconds"], seconds)
            # 档位可能在清扫中调整，记最后一次
            s["mode"] = str(snap.get("mode") or s["mode"])
            s["suction"] = str(snap.get("suction") or s["suction"])
            s["water"] = str(snap.get("water") or s["water"])
            return None

        # ha == returning：正在回站，仍属同一次任务，等它落站
        if ha == "returning" and self._session is not None:
            s = self._session
            s["area"] = max(s["area"], area)
            s["seconds"] = max(s["seconds"], seconds)
            return None

        if self._session is None:
            return None

        # 已离开清扫态但还没落站：给两拍宽限，防止云侧状态抖动切段
        if ha not in END_HA:
            self._idle_ticks += 1
            if self._idle_ticks < END_GRACE:
                return None
        return self._settle(snap)

    def _settle(self, snap: dict[str, Any]) -> dict[str, Any] | None:
        s = self._session
        self._session = None
        self._idle_ticks = 0
        if not s:
            return None
        end = int(time.time())
        duration = max(0, end - int(s["start"]))
        area = max(_as_int(s.get("area")), _as_int(snap.get("cleaned_area")))
        seconds = max(_as_int(s.get("seconds")), _as_int(snap.get("cleaning_time")))
        minutes = seconds // 60
        error = str(snap.get("error") or "")
        if duration < MIN_SECONDS and area < MIN_AREA:
            log.info("会话过短（%ds / %dm²），不记账", duration, area)
            return None
        rec = {
            "start": int(s["start"]),
            "end": end,
            "duration": duration,
            "area": area,
            "minutes": minutes,
            "rooms": "",
            "mode": str(s.get("mode") or ""),
            "suction": str(s.get("suction") or ""),
            "water": str(s.get("water") or ""),
            "error": error,
            "source": "local",
            "battery_start": _as_int(s.get("battery_start"), -1),
            "battery_end": _as_int(snap.get("battery"), -1),
        }
        if self._insert(rec):
            self._sync_json()
            log.info(
                "清扫记录落库：%s 起，%d 分钟，%d m²%s",
                time.strftime("%m-%d %H:%M", time.localtime(rec["start"])),
                minutes, area, f"，故障 {error}" if error else "",
            )
            return rec
        return None

    async def run(self) -> None:
        log.info("清扫记录器启动（每 %.0fs 采样）", self.interval)
        while True:
            try:
                self.observe(self.dev.snapshot())
            except asyncio.CancelledError:  # pragma: no cover
                raise
            except Exception as exc:
                log.debug("采样失败：%s", exc)
            await asyncio.sleep(self.interval)
