#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Bounded multi-level MSAA/UIA + Win32 object browser and standard activator.

Implements:
- 3.1: ObjectBrowser with nested Win32 + MSAA/UIA traversal bounded by
  max_items=96, max_depth=6, and time_budget=0.25s with incremental continuation,
  visibility/interactivity prioritization, deduplication by (hwnd, child_id,
  role, name), password protection, and automatic refresh on (root_hwnd, pid,
  structure_sig) changes.
- 3.2: activate_browsed_object with pre-action re-verification (GetAncestor,
  IsWindowVisible, IsWindowEnabled, GetDlgCtrlID, class/role) and standard
  per-control activation without fabricating success.
- 3.5: Automatic Win32 fallback (via win32_common_controls) when MSAA/UIA data
  is missing, without changing focus or triggering actions during browsing.
"""
from __future__ import annotations

from collections import deque
import ctypes
from dataclasses import dataclass, field
import time
from typing import Any, Callable, Deque, Dict, List, Optional, Sequence, Set, Tuple

from win32_common_controls import (
    BM_GETCHECK,
    BST_CHECKED,
    BST_INDETERMINATE,
    ES_PASSWORD,
    GWL_STYLE,
    classify_control_family,
    read_common_control,
)
from win32_xproc import SMTO_ABORTIFHUNG, Win32API
from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


# ---------------------------------------------------------------------------
# Win32 Constants
# ---------------------------------------------------------------------------

GA_ROOT = 2
GW_CHILD = 5
GW_HWNDNEXT = 2

BM_CLICK = 0x00F5
CB_SHOWDROPDOWN = 0x014F
TCM_SETCURSEL = 0x130C
TB_PRESSBUTTON = 0x0403

DEFAULT_MAX_ITEMS = 96
DEFAULT_MAX_DEPTH = 6
DEFAULT_TIME_BUDGET = 0.25


# ---------------------------------------------------------------------------
# Data Models
# ---------------------------------------------------------------------------

@dataclass
class BrowsedObject:
    """Normalized entry discovered by ObjectBrowser."""

    hwnd: int
    child_id: int = 0
    role: str = ""
    name: str = ""
    value: Optional[str] = None
    states: List[str] = field(default_factory=list)
    visible: bool = True
    focusable: bool = False
    actionable: bool = False
    protected: bool = False
    source: str = "win32"
    depth: int = 0
    control_id: int = 0
    class_name: str = ""
    position: Optional[Tuple[int, int]] = None
    command_id: int = 0
    do_action: Optional[Callable[[], bool]] = None
    set_focus: Optional[Callable[[], bool]] = None
    get_state: Optional[Callable[[], List[str]]] = None

    @property
    def dedup_key(self) -> Tuple[int, int, str, str]:
        return (self.hwnd, self.child_id, self.role.lower(), self.name)

    @property
    def is_informative(self) -> bool:
        if self.protected:
            return bool(self.name or self.role)
        return bool(self.name or (self.value not in (None, "")))


@dataclass
class BrowseResult:
    """Result of a bounded ObjectBrowser pass."""

    items: List[BrowsedObject]
    has_more: bool
    root_hwnd: int
    pid: int
    structure_sig: Any
    refreshed: bool
    elapsed_s: float


@dataclass
class ActivationResult:
    """Outcome of activate_browsed_object."""

    ok: bool
    reason: str
    method: str = ""
    post_states: List[str] = field(default_factory=list)


# ---------------------------------------------------------------------------
# Low-level Win32 Helpers
# ---------------------------------------------------------------------------

def _resolve_user32(user32: Any) -> Any:
    if user32 is not None:
        return user32
    return Win32API().user32


def _get_class_name(u32: Any, hwnd: int, max_chars: int = 256) -> str:
    if not hasattr(u32, "GetClassNameW"):
        return ""
    buf = ctypes.create_unicode_buffer(max_chars)
    length = int(u32.GetClassNameW(hwnd, buf, max_chars) or 0)
    if length <= 0:
        return ""
    return buf.value[:length]


def _get_ctrl_id(u32: Any, hwnd: int) -> int:
    if hasattr(u32, "GetDlgCtrlID"):
        return int(u32.GetDlgCtrlID(hwnd) or 0)
    return 0


def _send_msg(
    u32: Any,
    hwnd: int,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
    timeout_ms: int = 1000,
) -> Tuple[bool, int]:
    res = ctypes.c_size_t(0)
    ok = bool(
        u32.SendMessageTimeoutW(
            hwnd, msg, wparam, lparam, SMTO_ABORTIFHUNG, timeout_ms, ctypes.byref(res)
        )
    )
    return ok, int(res.value)


def _iter_child_hwnds(u32: Any, parent_hwnd: int) -> List[int]:
    """Enumerate direct child HWNDs without changing focus."""
    if not hasattr(u32, "GetWindow"):
        return []
    children: List[int] = []
    seen: Set[int] = set()
    cur = int(u32.GetWindow(parent_hwnd, GW_CHILD) or 0)
    while cur and cur not in seen:
        seen.add(cur)
        children.append(cur)
        cur = int(u32.GetWindow(cur, GW_HWNDNEXT) or 0)
    return children


def _is_protected_node(role: str, states: Sequence[str], style: int) -> bool:
    r = (role or "").lower()
    st_set = {s.lower() for s in states}
    if r == "password" or "password" in st_set or "protected" in st_set:
        return True
    if (style & ES_PASSWORD) and r in ("edit", "richedit", ""):
        return True
    return False


# ---------------------------------------------------------------------------
# 3.1 & 3.5: ObjectBrowser
# ---------------------------------------------------------------------------

class ObjectBrowser:
    """Bounded, incremental multi-level browser across Win32 and MSAA/UIA trees."""

    def __init__(
        self,
        *,
        max_items: int = DEFAULT_MAX_ITEMS,
        max_depth: int = DEFAULT_MAX_DEPTH,
        time_budget: float = DEFAULT_TIME_BUDGET,
        user32: Any = None,
        api: Optional[Win32API] = None,
        msaa_provider: Optional[Callable[[int, int], Sequence[Dict[str, Any]]]] = None,
        win32_reader: Optional[Callable[[int], Optional[Win32ControlInfo]]] = None,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if max_items <= 0:
            raise ValueError("max_items must be > 0")
        if max_depth < 0:
            raise ValueError("max_depth must be >= 0")
        if time_budget <= 0:
            raise ValueError("time_budget must be > 0")

        self.max_items = int(max_items)
        self.max_depth = int(max_depth)
        self.time_budget = float(time_budget)
        self._api = api or Win32API(user32=user32)
        self._user32 = user32 if user32 is not None else self._api.user32
        self._msaa_provider = msaa_provider
        self._win32_reader = win32_reader
        self._clock = clock

        self._session_key: Optional[Tuple[int, int, Any]] = None
        self._queue: Deque[Tuple[str, Any, int]] = deque()
        self._seen_keys: Set[Tuple[int, int, str, str]] = set()
        self._seen_hwnds: Set[int] = set()
        self._collected: List[BrowsedObject] = []

    def reset(self) -> None:
        self._session_key = None
        self._queue.clear()
        self._seen_keys.clear()
        self._seen_hwnds.clear()
        self._collected.clear()

    def _try_win32_fallback(self, hwnd: int) -> Optional[Win32ControlInfo]:
        if not hwnd or not self._user32.IsWindow(hwnd):
            return None
        if self._win32_reader is not None:
            try:
                return self._win32_reader(hwnd)
            except Exception:
                return None
        try:
            return read_common_control(hwnd, api=self._api)
        except Exception:
            return None

    def _build_win32_entry(self, hwnd: int, depth: int) -> Optional[BrowsedObject]:
        if not hwnd or not self._user32.IsWindow(hwnd):
            return None
        visible = bool(self._user32.IsWindowVisible(hwnd)) if hasattr(self._user32, "IsWindowVisible") else True
        enabled = bool(self._user32.IsWindowEnabled(hwnd)) if hasattr(self._user32, "IsWindowEnabled") else True
        style = int(self._user32.GetWindowLongW(hwnd, GWL_STYLE) or 0) & 0xFFFFFFFF
        cls = _get_class_name(self._user32, hwnd)
        ctrl_id = _get_ctrl_id(self._user32, hwnd)

        info = self._try_win32_fallback(hwnd)
        if info is None:
            family = classify_control_family(cls, style)
            if family == "unknown":
                return None
            protected = _is_protected_node(family, [], style)
            return BrowsedObject(
                hwnd=hwnd,
                child_id=0,
                role=family,
                name="",
                value=MASKED_VALUE if protected else None,
                states=["protected"] if protected else [],
                visible=visible,
                focusable=enabled and family not in ("groupbox", "statictext"),
                actionable=enabled and family not in ("groupbox", "statictext"),
                protected=protected,
                source="win32",
                depth=depth,
                control_id=ctrl_id,
                class_name=cls,
            )

        protected = bool(info.protected) or _is_protected_node(info.role, info.states, style)
        value = MASKED_VALUE if protected else info.value
        states = list(info.states)
        if not enabled and "disabled" not in states:
            states.append("disabled")

        pos: Optional[Tuple[int, int]] = None
        if isinstance(info.position, tuple) and len(info.position) == 2:
            pos = (int(info.position[0]), int(info.position[1]))
        elif isinstance(info.position, dict):
            pos = (int(info.position.get("index", 0)), int(info.position.get("total", 0)))

        return BrowsedObject(
            hwnd=hwnd,
            child_id=0,
            role=info.role,
            name=info.name,
            value=value,
            states=states,
            visible=visible,
            focusable=bool(info.focusable) and enabled,
            actionable=bool(info.actionable) and enabled,
            protected=protected,
            source=info.source,
            depth=depth,
            control_id=ctrl_id,
            class_name=cls,
            position=pos,
        )

    def _build_msaa_entry(self, node: Dict[str, Any], depth: int) -> Optional[BrowsedObject]:
        hwnd = int(node.get("hwnd", 0) or 0)
        child_id = int(node.get("child_id", 0) or 0)
        role = str(node.get("role", "") or "")
        name = str(node.get("name", "") or "")
        states = list(node.get("states", []) or [])
        visible = bool(node.get("visible", True))
        focusable = bool(node.get("focusable", False))
        actionable = bool(node.get("actionable", False))
        source = str(node.get("source", "msaa") or "msaa")

        style = 0
        cls = str(node.get("class_name", "") or "")
        ctrl_id = int(node.get("control_id", 0) or 0)
        if hwnd and self._user32.IsWindow(hwnd):
            style = int(self._user32.GetWindowLongW(hwnd, GWL_STYLE) or 0) & 0xFFFFFFFF
            if not cls:
                cls = _get_class_name(self._user32, hwnd)
            if not ctrl_id:
                ctrl_id = _get_ctrl_id(self._user32, hwnd)
            if "visible" not in node and hasattr(self._user32, "IsWindowVisible"):
                visible = bool(self._user32.IsWindowVisible(hwnd))

        protected = bool(node.get("protected", False)) or _is_protected_node(role, states, style)
        raw_val = node.get("value")
        value = MASKED_VALUE if protected else (str(raw_val) if raw_val is not None else None)

        # 3.5: Missing MSAA/UIA data -> check Win32 source before declaring unavailable
        if (not name or not role) and hwnd:
            w32 = self._try_win32_fallback(hwnd)
            if w32 is not None:
                if not name and w32.name:
                    name = w32.name
                if not role and w32.role:
                    role = w32.role
                if not protected and value is None and not w32.protected and w32.value is not None:
                    value = w32.value
                if w32.protected:
                    protected = True
                    value = MASKED_VALUE
                focusable = focusable or bool(w32.focusable)
                actionable = actionable or bool(w32.actionable)
                source = "win32"

        if not role and not name:
            role = "unavailable"

        return BrowsedObject(
            hwnd=hwnd,
            child_id=child_id,
            role=role,
            name=name,
            value=value,
            states=states,
            visible=visible,
            focusable=focusable,
            actionable=actionable,
            protected=protected,
            source=source,
            depth=depth,
            control_id=ctrl_id,
            class_name=cls,
            position=node.get("position"),
            command_id=int(node.get("command_id", 0) or 0),
            do_action=node.get("do_action"),
            set_focus=node.get("set_focus"),
            get_state=node.get("get_state"),
        )

    def _should_keep(self, entry: BrowsedObject) -> bool:
        if entry.actionable or entry.focusable:
            return entry.visible or entry.is_informative
        return entry.is_informative

    def _sort_key(self, entry: BrowsedObject) -> Tuple[int, int, int]:
        vis_rank = 0 if entry.visible else 1
        inter_rank = 0 if (entry.actionable or entry.focusable) else 1
        return (vis_rank, inter_rank, entry.depth)

    def browse(
        self,
        root_hwnd: int,
        *,
        pid: int = 0,
        structure_sig: Any = None,
        continue_existing: bool = False,
        force_refresh: bool = False,
    ) -> BrowseResult:
        """Browse Win32 + MSAA/UIA hierarchy within bounded items, depth, and time."""
        session = (int(root_hwnd), int(pid), structure_sig)
        refreshed = False

        if force_refresh or not continue_existing or self._session_key != session:
            self.reset()
            self._session_key = session
            refreshed = True
            if root_hwnd and self._user32.IsWindow(root_hwnd):
                self._queue.append(("hwnd", int(root_hwnd), 0))

        start = self._clock()
        pass_limit = len(self._collected) + self.max_items

        while self._queue:
            if len(self._collected) >= pass_limit:
                break
            if (self._clock() - start) >= self.time_budget:
                break

            kind, payload, depth = self._queue.popleft()
            if depth > self.max_depth:
                continue

            if kind == "hwnd":
                hwnd = int(payload)
                if hwnd in self._seen_hwnds:
                    continue
                self._seen_hwnds.add(hwnd)

                # Enqueue MSAA/UIA nodes for this hwnd
                if self._msaa_provider is not None:
                    try:
                        msaa_nodes = self._msaa_provider(hwnd, depth) or []
                    except Exception:
                        msaa_nodes = []
                    for node in msaa_nodes:
                        self._queue.append(("msaa", node, depth))

                # Build Win32 entry for this hwnd (skip root container if unknown)
                entry = self._build_win32_entry(hwnd, depth)
                if entry is not None and self._should_keep(entry):
                    if entry.dedup_key not in self._seen_keys:
                        self._seen_keys.add(entry.dedup_key)
                        self._collected.append(entry)

                # Enqueue nested child HWNDs
                if depth < self.max_depth:
                    for child_hwnd in _iter_child_hwnds(self._user32, hwnd):
                        if child_hwnd not in self._seen_hwnds:
                            self._queue.append(("hwnd", child_hwnd, depth + 1))

            elif kind == "msaa":
                node = payload
                entry = self._build_msaa_entry(node, depth)
                if entry is not None and self._should_keep(entry):
                    if entry.dedup_key not in self._seen_keys:
                        self._seen_keys.add(entry.dedup_key)
                        self._collected.append(entry)

                if depth < self.max_depth:
                    for child_node in node.get("children", []) or []:
                        self._queue.append(("msaa", child_node, depth + 1))

        ordered = sorted(self._collected, key=self._sort_key)
        return BrowseResult(
            items=ordered,
            has_more=bool(self._queue),
            root_hwnd=int(root_hwnd),
            pid=int(pid),
            structure_sig=structure_sig,
            refreshed=refreshed,
            elapsed_s=max(0.0, self._clock() - start),
        )


# ---------------------------------------------------------------------------
# 3.2: Standard Per-Control Verification & Activation
# ---------------------------------------------------------------------------

def _verify_entry_target(
    u32: Any, entry: BrowsedObject, root_hwnd: int
) -> Optional[str]:
    """Return None if valid, or an error reason string if stale/invalid."""
    hwnd = int(entry.hwnd)
    if hwnd <= 0:
        if entry.do_action is not None:
            return None
        return "invalid_hwnd"

    if not u32.IsWindow(hwnd):
        return "window_destroyed"

    if root_hwnd and hasattr(u32, "GetAncestor"):
        anc = int(u32.GetAncestor(hwnd, GA_ROOT) or 0)
        if anc != root_hwnd and hwnd != root_hwnd:
            return "ancestor_mismatch"

    if hasattr(u32, "IsWindowVisible") and not u32.IsWindowVisible(hwnd):
        return "window_not_visible"

    if hasattr(u32, "IsWindowEnabled") and not u32.IsWindowEnabled(hwnd):
        return "window_disabled"

    if entry.control_id:
        cur_id = _get_ctrl_id(u32, hwnd)
        if cur_id != entry.control_id:
            return "control_id_changed"

    if entry.class_name:
        cur_cls = _get_class_name(u32, hwnd)
        if cur_cls and cur_cls.lower() != entry.class_name.lower():
            return "class_name_changed"

    return None


def _do_focus(u32: Any, entry: BrowsedObject, focus_fn: Optional[Callable[[int], bool]]) -> bool:
    if focus_fn is not None:
        return bool(focus_fn(entry.hwnd))
    if entry.set_focus is not None:
        return bool(entry.set_focus())
    if hasattr(u32, "SetFocus"):
        return bool(u32.SetFocus(entry.hwnd))
    return False


def activate_browsed_object(
    entry: BrowsedObject,
    root_hwnd: int,
    user32: Any = None,
    focus_fn: Optional[Callable[[int], bool]] = None,
) -> ActivationResult:
    """Re-verify target validity and execute standard activation for its control role."""
    u32 = _resolve_user32(user32)
    err = _verify_entry_target(u32, entry, root_hwnd)
    if err is not None:
        return ActivationResult(ok=False, reason=err)

    role = (entry.role or "").lower()

    if role == "button":
        if entry.do_action is not None:
            ok = bool(entry.do_action())
            return ActivationResult(
                ok=ok, reason="activated" if ok else "do_action_failed", method="doAction"
            )
        ok, _ = _send_msg(u32, entry.hwnd, BM_CLICK, 0, 0)
        return ActivationResult(
            ok=ok, reason="clicked" if ok else "bm_click_failed", method="BM_CLICK"
        )

    if role in ("checkbox", "radiobutton"):
        if entry.do_action is not None:
            ok = bool(entry.do_action())
            method = "doAction"
        else:
            ok, _ = _send_msg(u32, entry.hwnd, BM_CLICK, 0, 0)
            method = "BM_CLICK"
        if not ok:
            return ActivationResult(ok=False, reason="toggle_failed", method=method)

        post_states: List[str] = []
        if entry.get_state is not None:
            post_states = list(entry.get_state())
        elif entry.hwnd > 0:
            chk_ok, chk_val = _send_msg(u32, entry.hwnd, BM_GETCHECK, 0, 0)
            if chk_ok:
                if chk_val == BST_CHECKED:
                    post_states.append("checked")
                elif chk_val == BST_INDETERMINATE:
                    post_states.append("indeterminate")
                else:
                    post_states.append("unchecked")
        return ActivationResult(
            ok=True, reason="toggled", method=method, post_states=post_states
        )

    if role in ("tab", "tabcontrol"):
        if entry.do_action is not None:
            ok = bool(entry.do_action())
            return ActivationResult(
                ok=ok, reason="tab_selected" if ok else "do_action_failed", method="doAction"
            )
        tab_idx = (entry.position[0] - 1) if entry.position else max(0, entry.child_id - 1)
        ok, _ = _send_msg(u32, entry.hwnd, TCM_SETCURSEL, tab_idx, 0)
        return ActivationResult(
            ok=ok,
            reason="tab_selected" if ok else "tcm_setcursel_failed",
            method="TCM_SETCURSEL",
        )

    if role in ("combobox", "comboboxex"):
        focused = _do_focus(u32, entry, focus_fn)
        if not focused:
            return ActivationResult(ok=False, reason="focus_failed", method="focus+CB_SHOWDROPDOWN")
        ok, _ = _send_msg(u32, entry.hwnd, CB_SHOWDROPDOWN, 1, 0)
        return ActivationResult(
            ok=ok,
            reason="dropdown_opened" if ok else "cb_showdropdown_failed",
            method="CB_SHOWDROPDOWN",
        )

    if role in ("link", "syslink", "menuitem"):
        if entry.do_action is None:
            return ActivationResult(ok=False, reason="no_standard_do_action")
        ok = bool(entry.do_action())
        return ActivationResult(
            ok=ok, reason="activated" if ok else "do_action_failed", method="doAction"
        )

    if role in ("toolbar", "toolbarbutton"):
        if entry.do_action is not None:
            ok = bool(entry.do_action())
            return ActivationResult(
                ok=ok, reason="activated" if ok else "do_action_failed", method="doAction"
            )
        if entry.command_id:
            ok, _ = _send_msg(u32, entry.hwnd, TB_PRESSBUTTON, entry.command_id, 1)
            return ActivationResult(
                ok=ok,
                reason="pressed" if ok else "tb_pressbutton_failed",
                method="TB_PRESSBUTTON",
            )
        return ActivationResult(ok=False, reason="no_toolbar_command_or_action")

    if role in ("edit", "richedit", "listview", "treeview", "listitem", "treeviewitem", "slider", "trackbar"):
        ok = _do_focus(u32, entry, focus_fn)
        return ActivationResult(
            ok=ok, reason="focused" if ok else "focus_failed", method="focus"
        )

    return ActivationResult(ok=False, reason="unsupported_control_role")
