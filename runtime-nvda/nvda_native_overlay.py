#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""NVDA native object overlay, per-app UIA timeout guard, and Browse Mode navigator.

Implements:
- 4.1: WinlatorNativeOverlay & should_apply_overlay(obj, cls_list, role_fn=...)
  to supplement missing/unknown NVDA object attributes without overwriting valid
  NVDA data, without replacing IAccessibleChildID != 0 children with HWND data,
  without exposing ES_PASSWORD/PROTECTED values, and without heavy VirtualAllocEx
  calls inside frequent property getters.
- 4.2: UIAConfigGuard tracking consecutive UIA timeouts/errors per
  (process_name, window_class) and isolating only the hanging target to MSAA/Win32
  fallback.
- 4.5: BrowseModeNavigator validating active treeInterceptor (VirtualBuffer /
  Browse Mode) and navigating headings, links, buttons, form fields, lists,
  tables, and paragraphs forward/backward.
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

from win32_common_controls import (
    BM_GETCHECK,
    BST_CHECKED,
    BST_INDETERMINATE,
    ES_PASSWORD,
    GWL_STYLE,
    PBM_GETPOS,
    TBM_GETPOS,
    WM_GETTEXT,
    WM_GETTEXTLENGTH,
    WS_DISABLED,
    classify_control_family,
)
from win32_xproc import SMTO_ABORTIFHUNG, Win32API, _decode_utf16_z
from winlator_safe_query import MASKED_VALUE


# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

ROLE_UNKNOWN_VALUES = (None, "", 0, "unknown", "Role.UNKNOWN")
DEFAULT_UIA_TIMEOUT_THRESHOLD = 2

SUPPORTED_BROWSE_ELEMENTS = (
    "heading",
    "link",
    "button",
    "form_field",
    "list",
    "table",
    "paragraph",
)

_ELEMENT_METHOD_MAP: Dict[str, Tuple[str, str]] = {
    "heading": ("nextHeading", "previousHeading"),
    "link": ("nextLink", "previousLink"),
    "button": ("nextButton", "previousButton"),
    "form_field": ("nextFormField", "previousFormField"),
    "list": ("nextList", "previousList"),
    "table": ("nextTable", "previousTable"),
    "paragraph": ("nextParagraph", "previousParagraph"),
}


# ---------------------------------------------------------------------------
# Lightweight Win32 Helpers (NO VirtualAllocEx)
# ---------------------------------------------------------------------------

def _is_unknown_role(role: Any) -> bool:
    if role in ROLE_UNKNOWN_VALUES:
        return True
    text = str(role).strip().lower()
    return text in ("unknown", "role.unknown", "0", "")


def _get_lightweight_class_name(u32: Any, hwnd: int) -> str:
    if u32 is None or not hasattr(u32, "GetClassNameW"):
        return ""
    buf = ctypes.create_unicode_buffer(256)
    length = int(u32.GetClassNameW(hwnd, buf, 256) or 0)
    return buf.value[:length] if length > 0 else ""


def _send_light_msg(
    u32: Any, hwnd: int, msg: int, wparam: int = 0, lparam: int = 0, timeout_ms: int = 200
) -> Tuple[bool, int]:
    if u32 is None or not hasattr(u32, "SendMessageTimeoutW"):
        return False, 0
    res = ctypes.c_size_t(0)
    ok = bool(
        u32.SendMessageTimeoutW(
            hwnd, msg, wparam, lparam, SMTO_ABORTIFHUNG, timeout_ms, ctypes.byref(res)
        )
    )
    return ok, int(res.value)


def _get_lightweight_text(u32: Any, hwnd: int, max_chars: int = 256) -> str:
    ok_len, length = _send_light_msg(u32, hwnd, WM_GETTEXTLENGTH, 0, 0)
    if not ok_len or length <= 0:
        return ""
    cap = min(length + 1, max_chars)
    buf = (ctypes.c_uint16 * cap)()
    ok_txt, copied = _send_light_msg(u32, hwnd, WM_GETTEXT, cap, ctypes.addressof(buf))
    if not ok_txt or copied <= 0:
        return ""
    return _decode_utf16_z(bytes(buf))[:copied]


def _is_password_protected(obj: Any, style: int) -> bool:
    if bool(getattr(obj, "protected", False)):
        return True
    if style & ES_PASSWORD:
        return True
    states = getattr(obj, "states", None) or ()
    for st in states:
        s = str(st).lower()
        if "protected" in s or "password" in s:
            return True
    return False


# ---------------------------------------------------------------------------
# 4.1: should_apply_overlay & WinlatorNativeOverlay
# ---------------------------------------------------------------------------

def should_apply_overlay(
    obj: Any,
    cls_list: Sequence[type],
    role_fn: Optional[Callable[[Any], Any]] = None,
) -> bool:
    """Return True only when NVDA's native object is missing role/name on an HWND root."""
    if WinlatorNativeOverlay in cls_list:
        return False

    hwnd = int(getattr(obj, "windowHandle", 0) or 0)
    if hwnd <= 0:
        return False

    # Never replace child IAccessible items (childID != 0) with HWND-level data.
    child_id = int(getattr(obj, "IAccessibleChildID", 0) or 0)
    if child_id != 0:
        return False

    role = role_fn(obj) if role_fn is not None else getattr(obj, "role", None)
    name = str(getattr(obj, "name", "") or "").strip()

    if _is_unknown_role(role) or not name:
        return True

    return False


class WinlatorNativeOverlay:
    """Lightweight NVDAObject overlay supplementing missing Win32 metadata safely.

    Never overwrites valid NVDA attributes, never uses HWND data for
    IAccessibleChildID != 0, never exposes ES_PASSWORD/PROTECTED values,
    and never performs VirtualAllocEx cross-process allocations.
    """

    def __init__(
        self,
        base_obj: Any = None,
        *,
        user32: Any = None,
        win32_light_reader: Optional[Callable[[int], Dict[str, Any]]] = None,
    ) -> None:
        self._base = base_obj
        self._user32 = user32
        self._light_reader = win32_light_reader

    def _target(self) -> Any:
        return self._base if self._base is not None else self

    def _is_child_iaccessible(self) -> bool:
        return int(getattr(self._target(), "IAccessibleChildID", 0) or 0) != 0

    def _hwnd(self) -> int:
        return int(getattr(self._target(), "windowHandle", 0) or 0)

    def _style(self) -> int:
        t = self._target()
        if hasattr(t, "windowStyle") and getattr(t, "windowStyle") is not None:
            return int(getattr(t, "windowStyle")) & 0xFFFFFFFF
        hwnd = self._hwnd()
        if hwnd > 0 and self._user32 is not None and hasattr(self._user32, "GetWindowLongW"):
            return int(self._user32.GetWindowLongW(hwnd, GWL_STYLE) or 0) & 0xFFFFFFFF
        return 0

    def _light_win32_snapshot(self) -> Dict[str, Any]:
        """Collect lightweight in-process/marshaled Win32 info (no VirtualAllocEx)."""
        if self._is_child_iaccessible():
            return {}
        hwnd = self._hwnd()
        if hwnd <= 0:
            return {}

        if self._light_reader is not None:
            try:
                return dict(self._light_reader(hwnd) or {})
            except Exception:
                return {}

        u32 = self._user32
        if u32 is None:
            return {}
        if hasattr(u32, "IsWindow") and not u32.IsWindow(hwnd):
            return {}

        style = self._style()
        cls = str(getattr(self._target(), "windowClassName", "") or "")
        if not cls:
            cls = _get_lightweight_class_name(u32, hwnd)
        family = classify_control_family(cls, style)
        if family == "unknown":
            return {}

        protected = _is_password_protected(self._target(), style)
        snap: Dict[str, Any] = {
            "role": family,
            "protected": protected,
            "states": [],
            "focusable": family not in ("groupbox", "statictext"),
            "actionable": family not in ("groupbox", "statictext"),
        }

        if style & WS_DISABLED:
            snap["states"].append("disabled")
            snap["actionable"] = False

        if protected:
            snap["value"] = MASKED_VALUE
            snap["states"].append("protected")
            return snap

        if family in ("button", "checkbox", "radiobutton", "groupbox", "statictext", "syslink"):
            txt = _get_lightweight_text(u32, hwnd)
            if txt:
                snap["name"] = txt.replace("&", "")
            if family in ("checkbox", "radiobutton"):
                ok_chk, chk = _send_light_msg(u32, hwnd, BM_GETCHECK, 0, 0)
                if ok_chk:
                    if chk == BST_CHECKED:
                        snap["states"].append("checked")
                    elif chk == BST_INDETERMINATE:
                        snap["states"].append("indeterminate")
                    else:
                        snap["states"].append("unchecked")
        elif family in ("edit", "richedit"):
            snap["value"] = _get_lightweight_text(u32, hwnd)
        elif family == "progressbar":
            ok_p, pos = _send_light_msg(u32, hwnd, PBM_GETPOS, 0, 0)
            if ok_p:
                snap["value"] = f"{pos}%"
        elif family == "trackbar":
            ok_t, pos = _send_light_msg(u32, hwnd, TBM_GETPOS, 0, 0)
            if ok_t:
                snap["value"] = str(pos)

        return snap

    def _get_role(self) -> Any:
        t = self._target()
        orig = getattr(t, "role", None)
        if not _is_unknown_role(orig):
            return orig
        if self._is_child_iaccessible():
            return orig
        snap = self._light_win32_snapshot()
        return snap.get("role", orig)

    def _get_name(self) -> str:
        t = self._target()
        orig = str(getattr(t, "name", "") or "")
        if orig.strip():
            return orig
        if self._is_child_iaccessible():
            return orig
        snap = self._light_win32_snapshot()
        return str(snap.get("name", orig) or "")

    def _get_value(self) -> Optional[str]:
        t = self._target()
        style = self._style()
        if _is_password_protected(t, style):
            return MASKED_VALUE
        orig = getattr(t, "value", None)
        if orig not in (None, ""):
            return str(orig)
        if self._is_child_iaccessible():
            return orig
        snap = self._light_win32_snapshot()
        return snap.get("value", orig)

    def _get_states(self) -> Set[str]:
        t = self._target()
        orig = set(getattr(t, "states", None) or ())
        if self._is_child_iaccessible():
            return orig
        snap = self._light_win32_snapshot()
        for st in snap.get("states", ()):
            orig.add(st)
        return orig

    def _get_isFocusable(self) -> bool:
        t = self._target()
        orig = getattr(t, "isFocusable", None)
        if orig is not None:
            return bool(orig)
        if self._is_child_iaccessible():
            return False
        snap = self._light_win32_snapshot()
        return bool(snap.get("focusable", False))

    def _get_actionable(self) -> bool:
        t = self._target()
        orig = getattr(t, "actionable", None)
        if orig is not None:
            return bool(orig)
        if self._is_child_iaccessible():
            return False
        snap = self._light_win32_snapshot()
        return bool(snap.get("actionable", False))


# ---------------------------------------------------------------------------
# 4.2: UIAConfigGuard (Per-process + Window-class UIA Timeout Isolation)
# ---------------------------------------------------------------------------

@dataclass
class UIATargetHealth:
    consecutive_failures: int = 0
    total_failures: int = 0
    isolated: bool = False
    last_error: str = ""


class UIAConfigGuard:
    """Tracks UIA timeouts/errors per (process_name, window_class) and isolates hangs."""

    def __init__(self, threshold: int = DEFAULT_UIA_TIMEOUT_THRESHOLD) -> None:
        if threshold <= 0:
            raise ValueError("threshold must be > 0")
        self.threshold = int(threshold)
        self._targets: Dict[Tuple[str, str], UIATargetHealth] = {}

    @staticmethod
    def _norm_key(process_name: str, window_class: str) -> Tuple[str, str]:
        return (
            (process_name or "").strip().lower(),
            (window_class or "").strip().lower(),
        )

    def record_failure(
        self, process_name: str, window_class: str, *, reason: str = "timeout"
    ) -> UIATargetHealth:
        key = self._norm_key(process_name, window_class)
        health = self._targets.setdefault(key, UIATargetHealth())
        health.consecutive_failures += 1
        health.total_failures += 1
        health.last_error = reason
        if health.consecutive_failures >= self.threshold:
            health.isolated = True
        return health

    def record_success(self, process_name: str, window_class: str) -> UIATargetHealth:
        key = self._norm_key(process_name, window_class)
        health = self._targets.setdefault(key, UIATargetHealth())
        health.consecutive_failures = 0
        return health

    def is_uia_isolated(self, process_name: str, window_class: str) -> bool:
        key = self._norm_key(process_name, window_class)
        health = self._targets.get(key)
        return bool(health and health.isolated)

    def allow_uia(self, process_name: str, window_class: str) -> bool:
        return not self.is_uia_isolated(process_name, window_class)

    def recommended_backend(self, process_name: str, window_class: str) -> str:
        if self.is_uia_isolated(process_name, window_class):
            return "msaa_win32"
        return "uia"

    def clear_isolation(self, process_name: str, window_class: str) -> None:
        key = self._norm_key(process_name, window_class)
        if key in self._targets:
            self._targets[key].isolated = False
            self._targets[key].consecutive_failures = 0

    def get_isolated_targets(self) -> List[Tuple[str, str]]:
        return [k for k, v in self._targets.items() if v.isolated]


# ---------------------------------------------------------------------------
# 4.5: BrowseModeNavigator (VirtualBuffer / treeInterceptor Navigation)
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class BrowseNavResult:
    """Outcome of a BrowseModeNavigator movement."""

    ok: bool
    element_type: str
    direction: str
    reason: str
    message: str
    target: Any = None


class BrowseModeNavigator:
    """Validates active treeInterceptor (Browse Mode) and navigates document elements."""

    def has_valid_browse_mode(self, focus_obj: Any) -> Tuple[bool, str]:
        if focus_obj is None:
            return False, "no_focus_object"
        ti = getattr(focus_obj, "treeInterceptor", None)
        if ti is None:
            return False, "no_tree_interceptor"
        if not bool(getattr(ti, "isAlive", True)):
            return False, "tree_interceptor_dead"
        if bool(getattr(ti, "passThrough", False)):
            return False, "browse_mode_passthrough"
        return True, "ok"

    def navigate(
        self,
        focus_obj: Any,
        element_type: str,
        *,
        direction: str = "next",
    ) -> BrowseNavResult:
        elem = (element_type or "").strip().lower()
        dir_norm = (direction or "next").strip().lower()
        if elem not in SUPPORTED_BROWSE_ELEMENTS:
            raise ValueError(f"Unsupported browse element type: {element_type!r}")
        if dir_norm not in ("next", "previous", "prev", "forward", "backward"):
            raise ValueError(f"Unsupported direction: {direction!r}")

        is_prev = dir_norm in ("previous", "prev", "backward")
        norm_dir = "previous" if is_prev else "next"

        valid, reason = self.has_valid_browse_mode(focus_obj)
        if not valid:
            return BrowseNavResult(
                ok=False,
                element_type=elem,
                direction=norm_dir,
                reason=reason,
                message="Tài liệu hiện tại không hỗ trợ chế độ duyệt.",
            )

        ti = getattr(focus_obj, "treeInterceptor")
        next_m, prev_m = _ELEMENT_METHOD_MAP[elem]
        method_name = prev_m if is_prev else next_m

        target: Any = None
        if hasattr(ti, method_name) and callable(getattr(ti, method_name)):
            target = getattr(ti, method_name)()
        elif hasattr(ti, "quickNav") and callable(getattr(ti, "quickNav")):
            target = ti.quickNav(elem, direction=norm_dir)
        elif hasattr(ti, "navigate") and callable(getattr(ti, "navigate")):
            target = ti.navigate(elem, previous=is_prev)
        else:
            return BrowseNavResult(
                ok=False,
                element_type=elem,
                direction=norm_dir,
                reason="navigation_not_supported",
                message="Tài liệu hiện tại không hỗ trợ điều hướng phần tử này.",
            )

        if target is None or target is False:
            return BrowseNavResult(
                ok=False,
                element_type=elem,
                direction=norm_dir,
                reason="no_more_elements",
                message=f"Không còn {elem} nào {'trước đó' if is_prev else 'tiếp theo'}.",
            )

        return BrowseNavResult(
            ok=True,
            element_type=elem,
            direction=norm_dir,
            reason="navigated",
            message="",
            target=target,
        )
