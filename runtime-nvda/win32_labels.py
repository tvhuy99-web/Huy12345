#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Win32/MSAA/UIA control label resolution, state extraction, and enrichment.

Implements section 1.5:
- resolve_control_label(hwnd, msaa_name="", uia_name="", user32=None) -> tuple[str, str]
- extract_control_states(hwnd, role, user32=None, msaa_states=None) -> list[str]
- enrich_control_info(info, msaa_name="", uia_name="", msaa_states=None, ...) -> Win32ControlInfo
"""
from __future__ import annotations

import ctypes
import re
from typing import Any, Iterable, List, Optional, Tuple

from winlator_safe_query import MASKED_VALUE, Win32ControlInfo


# ---------------------------------------------------------------------------
# Win32 / MSAA Constants
# ---------------------------------------------------------------------------

GW_HWNDPREV = 3
GA_PARENT = 1
GWL_STYLE = -16

SMTO_ABORTIFHUNG = 0x0002
DEFAULT_SEND_TIMEOUT_MS = 1000

# Window styles
WS_VISIBLE = 0x10000000
WS_DISABLED = 0x08000000
WS_TABSTOP = 0x00010000
WS_GROUP = 0x00020000

# Button styles (low nibble: style & 0xF)
BS_TYPEMASK = 0x000F
BS_PUSHBUTTON = 0x0000
BS_DEFPUSHBUTTON = 0x0001
BS_CHECKBOX = 0x0002
BS_AUTOCHECKBOX = 0x0003
BS_RADIOBUTTON = 0x0004
BS_3STATE = 0x0005
BS_AUTO3STATE = 0x0006
BS_GROUPBOX = 0x0007
BS_AUTORADIOBUTTON = 0x0009

# Edit styles
ES_PASSWORD = 0x0020
ES_READONLY = 0x0800

# Button messages & check states
BM_GETCHECK = 0x00F0
BST_UNCHECKED = 0
BST_CHECKED = 1
BST_INDETERMINATE = 2

# MSAA STATE_SYSTEM_* flags
STATE_SYSTEM_UNAVAILABLE = 0x00000001
STATE_SYSTEM_SELECTED = 0x00000002
STATE_SYSTEM_FOCUSED = 0x00000004
STATE_SYSTEM_CHECKED = 0x00000010
STATE_SYSTEM_MIXED = 0x00000020
STATE_SYSTEM_READONLY = 0x00000040
STATE_SYSTEM_PROTECTED = 0x20000000

_STATIC_CLASSES = frozenset({"static", "tstatictext", "tlabel"})
_OWN_TEXT_CLASSES = frozenset({"button", "tbutton", "tbitbtn", "tcheckbox", "tradiobutton", "tgroupbox"})
_EDIT_CLASSES = frozenset({"edit", "tedit", "tmemo", "richedit", "richedit20w", "richedit20a", "richedit50w"})
_EDIT_ROLES = frozenset({"edit", "editabletext", "text", "textbox", "password", "richedit", "combobox"})
_CHECKABLE_ROLES = frozenset({"checkbox", "check", "radiobutton", "radio", "togglebutton", "3state", "auto3state"})

_MAX_SIBLING_WALK = 64

_CANONICAL_STATE_ORDER = (
    "enabled",
    "unavailable",
    "readonly",
    "checked",
    "unchecked",
    "indeterminate",
    "focused",
    "selected",
    "protected",
)


# ---------------------------------------------------------------------------
# Internal Win32 Helpers
# ---------------------------------------------------------------------------

def _get_user32(user32: Any = None) -> Any:
    if user32 is not None:
        return user32
    windll = getattr(ctypes, "windll", None)
    if windll is not None:
        return windll.user32
    return None


def _clean_label(text: Any) -> str:
    if not isinstance(text, str):
        return ""
    return text.replace("\x00", "").strip()


def _is_valid_label(text: str) -> bool:
    if not text:
        return False
    # Reject punctuation-only dividers such as ":", "---", "..."
    return any(ch.isalnum() for ch in text)


def _normalize_class_name(cls_name: str) -> str:
    low = cls_name.strip().lower()
    m = re.match(r"^windowsforms10\.([a-z0-9_]+)\.", low)
    if m:
        low = m.group(1)
    if low == "_el_label":
        return "static"
    return low


def _get_class_name(user32: Any, hwnd: int) -> str:
    if not user32 or not hwnd or not hasattr(user32, "GetClassNameW"):
        return ""
    buf = ctypes.create_unicode_buffer(256)
    try:
        length = int(user32.GetClassNameW(hwnd, buf, len(buf)) or 0)
    except Exception:
        return ""
    if length <= 0 and not buf.value:
        return ""
    return _normalize_class_name(buf.value)


def _get_window_text(user32: Any, hwnd: int) -> str:
    if not user32 or not hwnd or not hasattr(user32, "GetWindowTextW"):
        return ""
    buf = ctypes.create_unicode_buffer(512)
    try:
        user32.GetWindowTextW(hwnd, buf, len(buf))
    except Exception:
        return ""
    if not buf.value and hasattr(user32, "SendMessageTimeoutW"):
        try:
            res = ctypes.c_size_t(0)
            user32.SendMessageTimeoutW(
                hwnd, 0x000D, len(buf), ctypes.addressof(buf),
                SMTO_ABORTIFHUNG, DEFAULT_SEND_TIMEOUT_MS, ctypes.byref(res),
            )
        except Exception:
            pass
    return _clean_label(buf.value)


def _get_window_style(user32: Any, hwnd: int) -> int:
    if not user32 or not hwnd or not hasattr(user32, "GetWindowLongW"):
        return 0
    try:
        return int(user32.GetWindowLongW(hwnd, GWL_STYLE) or 0) & 0xFFFFFFFF
    except Exception:
        return 0


def _is_window_visible(user32: Any, hwnd: int) -> bool:
    if not user32 or not hwnd or not hasattr(user32, "IsWindowVisible"):
        return True
    try:
        return bool(user32.IsWindowVisible(hwnd))
    except Exception:
        return True


def _get_parent_hwnd(user32: Any, hwnd: int) -> int:
    if not user32 or not hwnd:
        return 0
    if hasattr(user32, "GetAncestor"):
        try:
            parent = int(user32.GetAncestor(hwnd, GA_PARENT) or 0)
            if parent:
                return parent
        except Exception:
            pass
    if hasattr(user32, "GetParent"):
        try:
            return int(user32.GetParent(hwnd) or 0)
        except Exception:
            pass
    return 0


def _is_groupbox(cls_name: str, style: int) -> bool:
    if cls_name == "tgroupbox":
        return True
    if cls_name == "button" and (style & BS_TYPEMASK) == BS_GROUPBOX:
        return True
    return False


def _is_static_class(cls_name: str) -> bool:
    return cls_name in _STATIC_CLASSES


def _send_bm_getcheck(user32: Any, hwnd: int) -> Optional[int]:
    if not user32 or not hwnd:
        return None
    if hasattr(user32, "SendMessageTimeoutW"):
        result = ctypes.c_size_t(0)
        try:
            ok = user32.SendMessageTimeoutW(
                hwnd,
                BM_GETCHECK,
                0,
                0,
                SMTO_ABORTIFHUNG,
                DEFAULT_SEND_TIMEOUT_MS,
                ctypes.byref(result),
            )
            if ok:
                return int(result.value)
        except Exception:
            return None
    if hasattr(user32, "SendMessageW"):
        try:
            return int(user32.SendMessageW(hwnd, BM_GETCHECK, 0, 0))
        except Exception:
            return None
    return None


def _get_groupbox_context(
    user32: Any,
    hwnd: int,
    target_parent: int,
    start_prev_hwnd: int,
) -> str:
    """Find enclosing GroupBox text via parent HWND or preceding GroupBox sibling."""
    if target_parent:
        parent_cls = _get_class_name(user32, target_parent)
        parent_style = _get_window_style(user32, target_parent)
        if _is_groupbox(parent_cls, parent_style) and _is_window_visible(user32, target_parent):
            text = _get_window_text(user32, target_parent)
            if _is_valid_label(text):
                return text

    if not hasattr(user32, "GetWindow"):
        return ""

    visited = {hwnd}
    curr = start_prev_hwnd
    steps = 0
    while curr and curr not in visited and steps < _MAX_SIBLING_WALK:
        visited.add(curr)
        steps += 1
        if target_parent and _get_parent_hwnd(user32, curr) != target_parent:
            curr = int(user32.GetWindow(curr, GW_HWNDPREV) or 0)
            continue
        if _is_window_visible(user32, curr):
            cls_name = _get_class_name(user32, curr)
            style = _get_window_style(user32, curr)
            if _is_groupbox(cls_name, style):
                text = _get_window_text(user32, curr)
                if _is_valid_label(text):
                    return text
                return ""
        curr = int(user32.GetWindow(curr, GW_HWNDPREV) or 0)
    return ""


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------

def resolve_control_label(
    hwnd: int,
    msaa_name: str = "",
    uia_name: str = "",
    user32: Any = None,
) -> Tuple[str, str]:
    """Resolve a control's accessible label and source.

    Priority:
    1. Non-empty, valid `uia_name` -> `(label, "uia")`
    2. Non-empty, valid `msaa_name` -> `(label, "msaa")`
    3. Win32 fallback -> `(label, "win32")`:
       - For controls with intrinsic label text (Button/CheckBox/RadioButton/Static),
         uses `GetWindowTextW(hwnd)` and preserves GroupBox context if present.
       - Otherwise walks `GW_HWNDPREV` within the same parent HWND to find an
         immediately preceding valid `Static`/`TStaticText` not separated by any
         other interactive control, preserving GroupBox context if present.
       - Never matches labels by coordinate distance.
    """
    cleaned_uia = _clean_label(uia_name)
    if _is_valid_label(cleaned_uia):
        return cleaned_uia, "uia"

    cleaned_msaa = _clean_label(msaa_name)
    if _is_valid_label(cleaned_msaa):
        return cleaned_msaa, "msaa"

    u32 = _get_user32(user32)
    if not u32 or not hwnd:
        return "", "win32"

    target_parent = _get_parent_hwnd(u32, hwnd)
    target_cls = _get_class_name(u32, hwnd)
    target_style = _get_window_style(u32, hwnd)

    # Controls that carry their own label text (Button, CheckBox, RadioButton, Static)
    if target_cls in _OWN_TEXT_CLASSES or _is_static_class(target_cls):
        own_text = _get_window_text(u32, hwnd)
        if _is_valid_label(own_text):
            if not _is_groupbox(target_cls, target_style):
                prev_hwnd = int(u32.GetWindow(hwnd, GW_HWNDPREV) or 0) if hasattr(u32, "GetWindow") else 0
                group_label = _get_groupbox_context(u32, hwnd, target_parent, prev_hwnd)
                if group_label and group_label != own_text:
                    return f"{group_label}: {own_text}", "win32"
            return own_text, "win32"

    # Walk GW_HWNDPREV within the same parent HWND without crossing interactive controls
    if not hasattr(u32, "GetWindow"):
        return "", "win32"

    visited = {hwnd}
    curr = int(u32.GetWindow(hwnd, GW_HWNDPREV) or 0)
    steps = 0
    while curr and curr not in visited and steps < _MAX_SIBLING_WALK:
        visited.add(curr)
        steps += 1

        if target_parent and _get_parent_hwnd(u32, curr) != target_parent:
            curr = int(u32.GetWindow(curr, GW_HWNDPREV) or 0)
            continue

        if not _is_window_visible(u32, curr):
            curr = int(u32.GetWindow(curr, GW_HWNDPREV) or 0)
            continue

        cls_name = _get_class_name(u32, curr)
        style = _get_window_style(u32, curr)

        if _is_static_class(cls_name):
            label_text = _get_window_text(u32, curr)
            if _is_valid_label(label_text):
                prev_after_static = int(u32.GetWindow(curr, GW_HWNDPREV) or 0)
                group_label = _get_groupbox_context(u32, hwnd, target_parent, prev_after_static)
                if group_label and group_label != label_text:
                    return f"{group_label}: {label_text}", "win32"
                return label_text, "win32"
            # Skip empty/decorative static and continue searching
            curr = int(u32.GetWindow(curr, GW_HWNDPREV) or 0)
            continue

        if _is_groupbox(cls_name, style):
            # Reached enclosing GroupBox without finding a preceding Static label
            break

        # Any other visible control is an interactive barrier: stop searching
        break

    return "", "win32"


def extract_control_states(
    hwnd: int,
    role: str,
    user32: Any = None,
    msaa_states: Any = None,
) -> List[str]:
    """Extract normalized control states from Win32 and/or MSAA state flags.

    Supported states:
    - enabled / unavailable
    - readonly
    - checked / unchecked / indeterminate
    - focused
    - selected
    - protected
    """
    u32 = _get_user32(user32)
    norm_role = (role or "").strip().lower()
    cls_name = _get_class_name(u32, hwnd) if (u32 and hwnd) else ""
    style = _get_window_style(u32, hwnd) if (u32 and hwnd) else 0

    msaa_mask = 0
    msaa_names: set[str] = set()
    if isinstance(msaa_states, int) and not isinstance(msaa_states, bool):
        msaa_mask = msaa_states
    elif isinstance(msaa_states, Iterable) and not isinstance(msaa_states, (str, bytes)):
        msaa_names = {str(s).strip().lower() for s in msaa_states if str(s).strip()}

    states: List[str] = []

    # 1. enabled / unavailable
    win32_enabled = True
    if u32 and hwnd and hasattr(u32, "IsWindowEnabled"):
        try:
            win32_enabled = bool(u32.IsWindowEnabled(hwnd))
        except Exception:
            win32_enabled = True
    if not win32_enabled or (msaa_mask & STATE_SYSTEM_UNAVAILABLE) or ("unavailable" in msaa_names):
        states.append("unavailable")
    else:
        states.append("enabled")

    # 2. readonly (ES_READONLY applies to edit-like controls, or MSAA STATE_SYSTEM_READONLY)
    is_edit_like = (norm_role in _EDIT_ROLES) or (cls_name in _EDIT_CLASSES) or (
        norm_role == "" and cls_name not in _OWN_TEXT_CLASSES and not _is_static_class(cls_name)
    )
    if (
        (is_edit_like and bool(style & ES_READONLY))
        or bool(msaa_mask & STATE_SYSTEM_READONLY)
        or ("readonly" in msaa_names)
    ):
        states.append("readonly")

    # 3. checked / unchecked / indeterminate (BM_GETCHECK or MSAA checked/mixed)
    is_checkable_role = norm_role in _CHECKABLE_ROLES or (
        cls_name == "button" and (style & BS_TYPEMASK) in (
            BS_CHECKBOX,
            BS_AUTOCHECKBOX,
            BS_RADIOBUTTON,
            BS_3STATE,
            BS_AUTO3STATE,
            BS_AUTORADIOBUTTON,
        )
    )
    check_state: Optional[str] = None
    if (msaa_mask & STATE_SYSTEM_MIXED) or ("indeterminate" in msaa_names) or ("mixed" in msaa_names):
        check_state = "indeterminate"
    elif (msaa_mask & STATE_SYSTEM_CHECKED) or ("checked" in msaa_names):
        check_state = "checked"
    elif "unchecked" in msaa_names:
        check_state = "unchecked"

    if is_checkable_role and u32 and hwnd:
        bm_val = _send_bm_getcheck(u32, hwnd)
        if bm_val == BST_INDETERMINATE:
            check_state = "indeterminate"
        elif bm_val == BST_CHECKED:
            check_state = "checked"
        elif bm_val == BST_UNCHECKED and check_state is None:
            check_state = "unchecked"

    if check_state is not None:
        states.append(check_state)

    # 4. focused
    win32_focused = False
    if u32 and hwnd and hasattr(u32, "GetFocus"):
        try:
            win32_focused = int(u32.GetFocus() or 0) == int(hwnd)
        except Exception:
            win32_focused = False
    if win32_focused or bool(msaa_mask & STATE_SYSTEM_FOCUSED) or ("focused" in msaa_names):
        states.append("focused")

    # 5. selected
    if bool(msaa_mask & STATE_SYSTEM_SELECTED) or ("selected" in msaa_names):
        states.append("selected")

    # 6. protected (ES_PASSWORD on edit-like controls, password role, or STATE_SYSTEM_PROTECTED)
    if (
        (is_edit_like and bool(style & ES_PASSWORD))
        or norm_role == "password"
        or bool(msaa_mask & STATE_SYSTEM_PROTECTED)
        or ("protected" in msaa_names)
    ):
        states.append("protected")

    return states


def _merge_states(existing: Iterable[str], extracted: Iterable[str]) -> List[str]:
    combined = {str(s).strip().lower() for s in existing if str(s).strip()}
    combined.update(str(s).strip().lower() for s in extracted if str(s).strip())

    if "unavailable" in combined:
        combined.discard("enabled")
    if "indeterminate" in combined:
        combined.discard("checked")
        combined.discard("unchecked")
    elif "checked" in combined:
        combined.discard("unchecked")

    ordered = [s for s in _CANONICAL_STATE_ORDER if s in combined]
    extras = sorted(s for s in combined if s not in _CANONICAL_STATE_ORDER)
    return ordered + extras


def enrich_control_info(
    info: Win32ControlInfo,
    msaa_name: str = "",
    uia_name: str = "",
    msaa_states: Any = None,
    hwnd: int = 0,
    user32: Any = None,
) -> Win32ControlInfo:
    """Enrich a Win32ControlInfo with resolved label, normalized states, and protection masking."""
    label, label_source = resolve_control_label(
        hwnd,
        msaa_name=msaa_name,
        uia_name=uia_name,
        user32=user32,
    )
    new_name = label if label else info.name
    new_source = label_source if label else info.source

    if hwnd or msaa_states is not None:
        extracted_states = extract_control_states(
            hwnd,
            info.role,
            user32=user32,
            msaa_states=msaa_states,
        )
        merged_states = _merge_states(info.states, extracted_states)
    else:
        merged_states = _merge_states(info.states, ())

    is_protected = (
        bool(info.protected)
        or ("protected" in merged_states)
        or ((info.role or "").strip().lower() == "password")
    )
    if is_protected and "protected" not in merged_states:
        merged_states = _merge_states(merged_states, ("protected",))

    new_value = info.value
    if is_protected and new_value not in (None, ""):
        new_value = MASKED_VALUE

    position_copy: Any = info.position
    if isinstance(info.position, dict):
        position_copy = dict(info.position)
    elif isinstance(info.position, tuple):
        position_copy = tuple(info.position)

    return Win32ControlInfo(
        name=new_name,
        role=info.role,
        value=new_value,
        states=merged_states,
        position=position_copy,
        parent_hwnd=info.parent_hwnd,
        child_count=info.child_count,
        focusable=info.focusable,
        actionable=info.actionable,
        source=new_source,
        protected=is_protected,
    )
