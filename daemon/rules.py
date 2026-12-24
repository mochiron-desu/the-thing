from __future__ import annotations

import logging
import time
from typing import Any, Dict, List, Optional, Set, Tuple

log = logging.getLogger("the_thing.rules")

SUPPORTED_CONDITIONS = {
    "primary_state",
    "base",
    "agent_state",
    "agent_source",
    "agent_phase",
    "screen_locked",
    "mic_active",
    "media_playing",
    "water_active",
    "build_status",
    "test_status",
    "cpu_percent_above",
    "cpu_temp_above",
    "battery_below",
}
NUMERIC_CONDITIONS = {
    "cpu_percent_above",
    "cpu_temp_above",
    "battery_below",
}
SUPPORTED_ACTIONS = {"notify", "buzz", "reaction", "led"}


def _as_bool(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return False


def _matches(value: Any, expected: Any) -> bool:
    if isinstance(expected, (list, tuple, set)):
        return any(_matches(value, e) for e in expected)
    if isinstance(expected, bool):
        return _as_bool(value) is expected
    if isinstance(value, bool):
        return _as_bool(expected) is value
    return str(value).strip().lower() == str(expected).strip().lower()


def _in_window(now: float, during: Any) -> bool:
    if not isinstance(during, str) or "-" not in during:
        return True
    try:
        start_s, end_s = during.split("-", 1)
        sh, sm = [int(x) for x in start_s.strip().split(":")]
        eh, em = [int(x) for x in end_s.strip().split(":")]
        start = sh * 60 + sm
        end = eh * 60 + em
    except Exception:
        return True
    lt = time.localtime(now)
    cur = lt.tm_hour * 60 + lt.tm_min
    if start == end:
        return True
    if start < end:
        return start <= cur < end
    return cur >= start or cur < end  # window crosses midnight


def _condition_holds(cond: Dict[str, Any], ctx: Dict[str, Any], now: float) -> bool:
    for key, expected in cond.items():
        k = str(key)
        if k not in SUPPORTED_CONDITIONS:
            return False
        if k in NUMERIC_CONDITIONS:
            raw = ctx.get(k.rsplit("_", 1)[0])
            if raw is None:
                return False
            try:
                num = float(raw)
                threshold = float(expected)
            except Exception:
                return False
            if k.endswith("_above") and not (num > threshold):
                return False
            if k.endswith("_below") and not (num < threshold):
                return False
            continue
        if k == "agent_source":
            if not _matches(ctx.get(k, ""), expected):
                return False
            continue
        if not _matches(ctx.get(k), expected):
            return False
    return True


def _normalize_actions(raw: Any) -> List[Dict[str, Any]]:
    if raw is None:
        return []
    if isinstance(raw, dict):
        raw = [raw]
    if not isinstance(raw, list):
        return []
    out: List[Dict[str, Any]] = []
    for item in raw:
        if isinstance(item, str):
            out.append({"action": item})
        elif isinstance(item, dict) and item.get("action"):
            if str(item["action"]).lower() in SUPPORTED_ACTIONS:
                out.append({**item, "action": str(item["action"]).lower()})
    return out


def _normalize_rule(raw: Any, index: int) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict):
        return None
    cond = raw.get("when")
    if not isinstance(cond, dict) or not cond:
        return None
    if any(str(k) not in SUPPORTED_CONDITIONS for k in cond):
        return None
    actions = _normalize_actions(raw.get("then") if "then" in raw else raw.get("actions"))
    if not actions:
        return None
    try:
        for_sec = max(0.0, float(raw.get("for_sec", 0.0) or 0.0))
        hold_sec = max(0.0, float(raw.get("hold_sec", 4.0) if raw.get("hold_sec") is not None else 4.0))
        cooldown = max(0.0, float(raw.get("cooldown_sec", 0.0) or 0.0))
        priority = int(raw.get("priority", 5) or 5)
    except Exception:
        for_sec, hold_sec, cooldown, priority = 0.0, 4.0, 0.0, 5
    return {
        "id": str(raw.get("id") or f"rule_{index + 1}"),
        "name": str(raw.get("name") or raw.get("id") or f"Rule {index + 1}"),
        "enabled": bool(raw.get("enabled", True)),
        "when": cond,
        "then": actions,
        "for_sec": for_sec,
        "hold_sec": hold_sec,
        "cooldown_sec": cooldown,
        "priority": priority,
        "during": raw.get("during"),
        "while_active": bool(raw.get("while_active", True)),
    }


class RuleEngine:
    """Config-driven when -> then rules for The Thing.

    Evaluates every poll tick. A rule fires its actions once on the rising edge
    (after `for_sec`), holds for `hold_sec` after the condition clears, and waits
    `cooldown_sec` between firings. Rules with an active `led` action expose a
    text override while they hold.
    """

    def __init__(self, rules: Optional[List[Any]] = None, release_sec: float = 4.0) -> None:
        self.release_sec = max(0.0, float(release_sec))
        self._rules: List[Dict[str, Any]] = []
        self._state: Dict[str, Dict[str, Any]] = {}
        self._last_fired: Dict[str, float] = {}
        self.set_rules(rules or [])

    def set_rules(self, rules: List[Any]) -> None:
        parsed: List[Dict[str, Any]] = []
        seen: Set[str] = set()
        for i, raw in enumerate(rules if isinstance(rules, list) else []):
            rule = _normalize_rule(raw, i)
            if rule is None:
                log.warning("Ignoring invalid rule at index %d", i)
                continue
            rid = rule["id"]
            if rid in seen:
                rid = f"{rid}_{i + 1}"
                rule["id"] = rid
            seen.add(rid)
            parsed.append(rule)
        self._rules = parsed
        self._state = {k: v for k, v in self._state.items() if any(r["id"] == k for r in parsed)}

    @property
    def rule_ids(self) -> Set[str]:
        return {r["id"] for r in self._rules}

    def update(self, ctx: Dict[str, Any], now: Optional[float] = None) -> Tuple[List[str], List[Dict[str, Any]]]:
        ts = time.time() if now is None else now
        active_ids: List[str] = []
        fired: List[Dict[str, Any]] = []
        for rule in self._rules:
            if not rule["enabled"]:
                continue
            rid = rule["id"]
            st = self._state.setdefault(
                rid,
                {"holding": False, "true_since": 0.0, "active": False, "false_since": 0.0},
            )
            if not _in_window(ts, rule.get("during")):
                cond = False
            else:
                cond = _condition_holds(rule["when"], ctx, ts)

            if cond:
                st["false_since"] = 0.0
                if not st["holding"]:
                    st["holding"] = True
                    st["true_since"] = ts
                if not st["active"] and (ts - st["true_since"]) >= rule["for_sec"]:
                    st["active"] = True
                    last = self._last_fired.get(rid)
                    if last is None or (ts - last) >= rule["cooldown_sec"]:
                        self._last_fired[rid] = ts
                        for action in rule["then"]:
                            fired.append({"rule": rid, "priority": rule["priority"], **action})
            else:
                if st["active"]:
                    if st["false_since"] == 0.0:
                        st["false_since"] = ts
                    hold = rule["hold_sec"] if rule.get("hold_sec") is not None else self.release_sec
                    if (ts - st["false_since"]) >= hold:
                        st["active"] = False
                        st["holding"] = False
                        st["false_since"] = 0.0
                else:
                    st["holding"] = False
                    st["false_since"] = 0.0

            if st["active"]:
                active_ids.append(rid)

        # Highest priority first, then rule order.
        order = {r["id"]: (r["priority"], idx) for idx, r in enumerate(self._rules)}
        active_ids.sort(key=lambda rid: (-order[rid][0], order[rid][1]))
        return active_ids, fired

    def led_text(self, active_ids: List[str]) -> Optional[str]:
        order = {r["id"]: (r["priority"], idx) for idx, r in enumerate(self._rules)}
        by_id = {r["id"]: r for r in self._rules}
        for rid in sorted(active_ids, key=lambda x: (-order[x][0], order[x][1])):
            rule = by_id.get(rid)
            if not rule:
                continue
            for action in rule["then"]:
                if action.get("action") == "led" and str(action.get("text") or "").strip():
                    return str(action["text"]).strip()
        return None
