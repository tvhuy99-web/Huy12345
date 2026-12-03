#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Win32 system dialog reader, classifier, speech formatter, and multi-page wizard tracker.

Implements sections 2.4 and 2.5:
- classify_dialog(hwnd, class_name, title, controls)
- read_dialog_snapshot(hwnd, user32=None, ...)
- format_dialog_speech(snapshot)
- WizardPageTracker
"""
from __future__ import annotations

import ctypes
from dataclasses import asdict, dataclass, field
import hashlib
import re
import time
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Tuple

from win32_labels import (
    BS_DEFPUSHBUTTON,
    BS_GROUPBOX,
    BS_TYPEMASK,
    ES_PASSWORD,
    GWL_STYLE,
    SMTO_ABORTIFHUNG,
    WS_VISIBLE,
    extract_control_states,
    resolve_control_label,
)


# ---------------------------------------------------------------------------
# Win32 Constants
# ---------------------------------------------------------------------------

BS_DEFSPLITBUTTON = 0x000D
BS_DEFCOMMANDLINK = 0x000F

DM_GETDEFID = 0x0400
DC_HASDEFID = 0x534B

GW_CHILD = 5
GW_HWNDNEXT = 2

PBM_GETRANGE = 0x0407
PBM_GETPOS = 0x0408

TCM_GETITEMCOUNT = 0x1304
TCM_GETCURSEL = 0x130B

DEFAULT_MAX_CONTROLS = 48
DEFAULT_MAX_CHARS = 4000
DEFAULT_TIMEOUT_MS = 1000

_SYSLINK_TAG_RE = re.compile(r"<[^>]+>")

_STANDARD_MSGBOX_BUTTONS = frozenset({
    "ok",
    "cancel",
    "yes",
    "no",
    "abort",
    "retry",
    "ignore",
    "try again",
    "continue",
    "help",
    "close",
    "có",
    "không",
    "hủy",
    "huỷ",
    "thử lại",
    "bỏ qua",
    "tiếp tục",
    "đóng",
    "trợ giúp",
})

_INSTALLER_TITLE_KEYWORDS = (
    "setup",
    "installer",
    "installshield",
    "installation",
    "uninstall",
    "wizard",
    "cài đặt",
    "gỡ cài đặt",
    "trình cài đặt",
)

_INSTALLER_BUTTON_KEYWORDS = (
    "next",
    "< back",
    "back >",
    "i agree",
    "install",
    "finish",
    "tiếp",
    "quay lại",
    "đồng ý",
    "cài đặt",
    "hoàn tất",
)

_CONFIRM_ERROR_KEYWORDS = (
    "error",
    "warning",
    "caution",
    "confirm",
    "confirmation",
    "alert",
    "failed",
    "fatal",
    "critical",
    "lỗi",
    "cảnh báo",
    "xác nhận",
    "thất bại",
    "nguy hiểm",
    "chú ý",
)

_CONFIRM_ACTION_BUTTONS = frozenset({
    "delete",
    "overwrite",
    "replace",
    "confirm",
    "discard",
    "xóa",
    "xoá",
    "ghi đè",
    "thay thế",
    "xác nhận",
    "bỏ thay đổi",
})

_OPEN_SAVE_TITLE_KEYWORDS = (
    "open",
    "save",
    "save as",
    "browse",
    "choose file",
    "select file",
    "mở",
    "lưu",
    "lưu thành",
    "chọn tệp",
    "tìm tệp",
)

_OPEN_SAVE_LABEL_KEYWORDS = (
    "file name",
    "save as type",
    "files of type",
    "look in",
    "save in",
    "tên tệp",
    "kiểu tệp",
    "lưu trong",
    "tìm trong",
)

_STATIC_CLASSES = frozenset({"static", "tstatictext", "tlabel"})
_EDIT_CLASSES = frozenset({
    "edit",
    "tedit",
    "tmaskedit",
    "tmemo",
    "richedit",
    "richedit20w",
    "richedit20a",
    "richedit50w",
})
_COMBO_CLASSES = frozenset({"combobox", "comboboxex32", "tcombobox"})
_TAB_CLASSES = frozenset({"systabcontrol32", "tpagecontrol", "ttabcontrol"})
_PROGRESS_CLASSES = frozenset({"msctls_progress32", "tprogressbar"})
_LINK_CLASSES = frozenset({"syslink"})


# ---------------------------------------------------------------------------
# Data Models
# ---------------------------------------------------------------------------

@dataclass
class DialogSnapshot:
    """Bounded, privacy-safe snapshot of a Win32 system dialog."""

    hwnd: int
    class_name: str = ""
    title: str = ""
    dialog_type: str = "generic_dialog"
    messages: List[str] = field(default_factory=list)
    default_button: Optional[str] = None
    links: List[str] = field(default_factory=list)
    progress: Optional[Dict[str, Any]] = None
    inputs: List[Dict[str, Any]] = field(default_factory=list)
    buttons: List[str] = field(default_factory=list)
    focused_control: Optional[Dict[str, Any]] = None
    tabs: List[str] = field(default_factory=list)
    controls: List[Dict[str, Any]] = field(default_factory=list)
    limited: bool = False

    def to_dict(self) -> Dict[str, Any]:
        return asdict(self)


@dataclass
class WizardPageUpdate:
    """Result of tracking a multi-page wizard/installer dialog update."""

    hwnd: int
    is_first_page: bool
    is_new_page: bool
    signature: str
    added_messages: List[str] = field(default_factory=list)
    progress_text: str = ""
    added_inputs: List[str] = field(default_factory=list)
    added_links: List[str] = field(default_factory=list)
    speech: str = ""


# ---------------------------------------------------------------------------
# Low-level Helpers
# ---------------------------------------------------------------------------

def _get_user32(user32: Any = None) -> Any:
    if user32 is not None:
        return user32
    windll = getattr(ctypes, "windll", None)
    if windll is not None:
        return windll.user32
    return None


def _clean_text(text: Any) -> str:
    if not isinstance(text, str):
        return ""
    return text.replace("\x00", "").strip()


def _clean_button_text(text: Any) -> str:
    raw = _clean_text(text)
    if not raw:
        return ""
    # Convert Win32 mnemonic prefix &X -> X while keeping && as &
    out = []
    i = 0
    while i < len(raw):
        if raw[i] == "&":
            if i + 1 < len(raw) and raw[i + 1] == "&":
                out.append("&")
                i += 2
                continue
            i += 1
            continue
        out.append(raw[i])
        i += 1
    return "".join(out).strip()


def _is_meaningful_text(text: str) -> bool:
    return bool(text) and any(ch.isalnum() for ch in text)


def _strip_syslink_markup(text: str) -> str:
    cleaned = _SYSLINK_TAG_RE.sub("", text or "")
    return _clean_text(cleaned)


def _ctrl_attr(ctrl: Any, key: str, default: Any = "") -> Any:
    if isinstance(ctrl, dict):
        return ctrl.get(key, default)
    return getattr(ctrl, key, default)


def _get_class_name(user32: Any, hwnd: int) -> str:
    if not user32 or not hwnd or not hasattr(user32, "GetClassNameW"):
        return ""
    buf = ctypes.create_unicode_buffer(256)
    try:
        user32.GetClassNameW(hwnd, buf, len(buf))
    except Exception:
        return ""
    return _clean_text(buf.value)


def _get_window_text(user32: Any, hwnd: int, max_chars: int = 512) -> str:
    if not user32 or not hwnd or not hasattr(user32, "GetWindowTextW"):
        return ""
    buf = ctypes.create_unicode_buffer(max(2, min(max_chars + 1, 2048)))
    try:
        user32.GetWindowTextW(hwnd, buf, len(buf))
    except Exception:
        return ""
    if not buf.value and hasattr(user32, "SendMessageTimeoutW"):
        try:
            res = ctypes.c_size_t(0)
            user32.SendMessageTimeoutW(
                hwnd, 0x000D, len(buf), ctypes.addressof(buf),
                SMTO_ABORTIFHUNG, DEFAULT_TIMEOUT_MS, ctypes.byref(res),
            )
        except Exception:
            pass
    return _clean_text(buf.value)


def _get_window_style(user32: Any, hwnd: int) -> int:
    if not user32 or not hwnd or not hasattr(user32, "GetWindowLongW"):
        return 0
    try:
        return int(user32.GetWindowLongW(hwnd, GWL_STYLE) or 0) & 0xFFFFFFFF
    except Exception:
        return 0


def _get_ctrl_id(user32: Any, hwnd: int) -> int:
    if not user32 or not hwnd or not hasattr(user32, "GetDlgCtrlID"):
        return 0
    try:
        return int(user32.GetDlgCtrlID(hwnd) or 0)
    except Exception:
        return 0


def _is_visible(user32: Any, hwnd: int) -> bool:
    if not user32 or not hwnd or not hasattr(user32, "IsWindowVisible"):
        return True
    try:
        return bool(user32.IsWindowVisible(hwnd))
    except Exception:
        return True


def _send_scalar_message(
    user32: Any,
    hwnd: int,
    msg: int,
    wparam: int = 0,
    lparam: int = 0,
    timeout_ms: int = DEFAULT_TIMEOUT_MS,
) -> Optional[int]:
    if not user32 or not hwnd:
        return None
    if hasattr(user32, "SendMessageTimeoutW"):
        result = ctypes.c_size_t(0)
        try:
            ok = user32.SendMessageTimeoutW(
                hwnd,
                msg,
                wparam,
                lparam,
                SMTO_ABORTIFHUNG,
                timeout_ms,
                ctypes.byref(result),
            )
            if ok:
                return int(result.value)
        except Exception:
            return None
    if hasattr(user32, "SendMessageW"):
        try:
            return int(user32.SendMessageW(hwnd, msg, wparam, lparam))
        except Exception:
            return None
    return None


def _enum_child_hwnds(user32: Any, root_hwnd: int, max_scan: int = 256) -> List[int]:
    if not user32 or not root_hwnd:
        return []
    children: List[int] = []
    if hasattr(user32, "EnumChildWindows"):
        try:
            from ctypes import wintypes

            callback_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

            @callback_type
            def _visit(child_hwnd, _lparam):
                if len(children) >= max_scan:
                    return False
                children.append(int(child_hwnd))
                return True

            user32.EnumChildWindows(root_hwnd, _visit, 0)
            return children
        except Exception:
            children.clear()

    if hasattr(user32, "GetWindow"):
        visited = {root_hwnd}
        curr = int(user32.GetWindow(root_hwnd, GW_CHILD) or 0)
        while curr and curr not in visited and len(children) < max_scan:
            visited.add(curr)
            children.append(curr)
            curr = int(user32.GetWindow(curr, GW_HWNDNEXT) or 0)
    return children


# ---------------------------------------------------------------------------
# Dialog Classification (2.4)
# ---------------------------------------------------------------------------

def classify_dialog(
    hwnd: int,
    class_name: str,
    title: str,
    controls: Sequence[Any],
) -> str:
    """Classify a dialog into one of:
    'messagebox', 'open_save', 'property_sheet', 'installer',
    'confirm_error_dialog', or 'generic_dialog'.
    """
    cls_low = _clean_text(class_name).lower()
    title_low = _clean_text(title).lower()

    classes: List[str] = []
    roles: List[str] = []
    button_texts: List[str] = []
    all_texts: List[str] = []
    ctrl_ids: set[int] = set()

    for ctrl in controls or ():
        c_cls = _clean_text(_ctrl_attr(ctrl, "class_name") or _ctrl_attr(ctrl, "kind")).lower()
        c_role = _clean_text(_ctrl_attr(ctrl, "role")).lower()
        c_text = _clean_button_text(_ctrl_attr(ctrl, "text") or _ctrl_attr(ctrl, "name")).lower()
        c_id = _ctrl_attr(ctrl, "ctrl_id", 0) or _ctrl_attr(ctrl, "id", 0)
        if c_cls:
            classes.append(c_cls)
        if c_role:
            roles.append(c_role)
        if c_text:
            all_texts.append(c_text)
        if c_cls in ("button", "tbutton", "tbitbtn") or c_role == "button":
            if c_text:
                button_texts.append(c_text)
        if isinstance(c_id, int) and c_id:
            ctrl_ids.add(c_id)

    has_tab = any(c in _TAB_CLASSES for c in classes) or any(r in ("tab", "tabcontrol") for r in roles)
    has_progress = any(c in _PROGRESS_CLASSES for c in classes) or any(r == "progressbar" for r in roles)
    has_edit = any(c in _EDIT_CLASSES for c in classes) or any(r in ("edit", "editabletext", "password") for r in roles)
    has_combo = any(c in _COMBO_CLASSES for c in classes) or any(r == "combobox" for r in roles)
    has_listview = any("listview" in c for c in classes) or any(r == "listview" for r in roles)
    has_syslink = any(c in _LINK_CLASSES for c in classes) or any(r == "syslink" for r in roles)
    has_checkbox = any(r == "checkbox" for r in roles)

    # 1. Installer (Inno Setup / MSI / NSIS / InstallShield / Wizard)
    if cls_low in ("twizardform", "tinnosetupldrwindow", "msidialogcloseclass", "msidialognocloseclass"):
        return "installer"
    if any(kw in title_low for kw in _INSTALLER_TITLE_KEYWORDS) and (
        has_progress
        or any(any(bk in bt for bk in _INSTALLER_BUTTON_KEYWORDS) for bt in button_texts)
        or not has_tab
    ):
        return "installer"
    if not has_tab and any(
        any(bk in bt for bk in ("next >", "< back", "i agree", "tiếp >", "< quay lại"))
        for bt in button_texts
    ):
        return "installer"

    # 2. PropertySheet
    if has_tab:
        return "property_sheet"
    if 12321 in ctrl_ids or any(bt in ("apply", "áp dụng") for bt in button_texts):
        return "property_sheet"

    # 3. Open / Save File Dialog
    has_file_labels = any(
        any(kw in txt for kw in _OPEN_SAVE_LABEL_KEYWORDS)
        for txt in all_texts
    )
    has_open_save_btn = any(bt in ("open", "save", "mở", "lưu") for bt in button_texts)
    if has_file_labels and (has_edit or has_combo or has_listview or has_open_save_btn):
        return "open_save"
    if any(kw in title_low for kw in _OPEN_SAVE_TITLE_KEYWORDS) and (
        (has_edit or has_combo) and (has_listview or has_open_save_btn)
    ):
        return "open_save"

    # 4. Confirm / Error Dialog vs MessageBox
    has_confirm_error_signal = (
        any(kw in title_low for kw in _CONFIRM_ERROR_KEYWORDS)
        or any(bt in _CONFIRM_ACTION_BUTTONS for bt in button_texts)
    )
    if has_confirm_error_signal and not has_edit and not has_tab:
        return "confirm_error_dialog"

    if (
        cls_low == "#32770"
        and not has_edit
        and not has_combo
        and not has_listview
        and not has_tab
        and not has_progress
        and button_texts
        and all(bt in _STANDARD_MSGBOX_BUTTONS for bt in button_texts)
    ):
        if has_syslink or has_checkbox or any(kw in title_low for kw in _CONFIRM_ERROR_KEYWORDS):
            return "confirm_error_dialog"
        return "messagebox"

    return "generic_dialog"


# ---------------------------------------------------------------------------
# Dialog Snapshot Reader & Formatter (2.4)
# ---------------------------------------------------------------------------

def _read_progressbar(user32: Any, hwnd: int, timeout_ms: int) -> Optional[Dict[str, Any]]:
    pos = _send_scalar_message(user32, hwnd, PBM_GETPOS, 0, 0, timeout_ms=timeout_ms)
    if pos is None:
        return None
    low = _send_scalar_message(user32, hwnd, PBM_GETRANGE, 1, 0, timeout_ms=timeout_ms)
    high = _send_scalar_message(user32, hwnd, PBM_GETRANGE, 0, 0, timeout_ms=timeout_ms)
    min_val = int(low) if low is not None else 0
    max_val = int(high) if high is not None else 100
    percent: Optional[int] = None
    if max_val > min_val:
        clamped = max(min_val, min(max_val, int(pos)))
        percent = int(round((clamped - min_val) * 100.0 / (max_val - min_val)))
    return {
        "pos": int(pos),
        "min": min_val,
        "max": max_val,
        "percent": percent,
    }


def _read_tab_summary(user32: Any, hwnd: int, timeout_ms: int) -> List[str]:
    count = _send_scalar_message(user32, hwnd, TCM_GETITEMCOUNT, 0, 0, timeout_ms=timeout_ms)
    cur = _send_scalar_message(user32, hwnd, TCM_GETCURSEL, 0, 0, timeout_ms=timeout_ms)
    if count is None or count <= 0:
        return []
    cur_idx = int(cur) if cur is not None and cur >= 0 else 0
    return [f"tab:{cur_idx + 1}/{int(count)}"]


def read_dialog_snapshot(
    hwnd: int,
    user32: Any = None,
    *,
    max_controls: int = DEFAULT_MAX_CONTROLS,
    max_chars: int = DEFAULT_MAX_CHARS,
    timeout_ms: int = DEFAULT_TIMEOUT_MS,
    clock: Callable[[], float] = time.monotonic,
) -> DialogSnapshot:
    """Safely collect bounded dialog metadata without reading Edit/password values."""
    u32 = _get_user32(user32)
    if not u32 or not hwnd:
        return DialogSnapshot(hwnd=int(hwnd or 0))

    deadline = clock() + (max(1, timeout_ms) / 1000.0)
    class_name = _get_class_name(u32, hwnd)
    title = _get_window_text(u32, hwnd)

    messages: List[str] = []
    seen_messages: set[str] = set()
    if title:
        seen_messages.add(title)

    links: List[str] = []
    buttons: List[str] = []
    inputs: List[Dict[str, Any]] = []
    tabs: List[str] = []
    controls: List[Dict[str, Any]] = []
    progress: Optional[Dict[str, Any]] = None
    default_button: Optional[str] = None
    default_ctrl_id = 0
    limited = False

    # Check DM_GETDEFID on dialog hwnd
    def_res = _send_scalar_message(u32, hwnd, DM_GETDEFID, 0, 0, timeout_ms=timeout_ms)
    if def_res is not None and ((def_res >> 16) & 0xFFFF) == DC_HASDEFID:
        default_ctrl_id = def_res & 0xFFFF

    focus_hwnd = int(u32.GetFocus() or 0) if hasattr(u32, "GetFocus") else 0
    focused_control: Optional[Dict[str, Any]] = None

    char_budget = max(1, int(max_chars))
    child_hwnds = _enum_child_hwnds(u32, hwnd, max_scan=max(max_controls * 4, 128))

    for child in child_hwnds:
        if len(controls) >= max_controls or char_budget <= 0 or clock() > deadline:
            limited = True
            break
        if not _is_visible(u32, child):
            continue

        c_cls = _get_class_name(u32, child)
        c_cls_low = c_cls.lower()
        c_style = _get_window_style(u32, child)
        c_id = _get_ctrl_id(u32, child)

        role = c_cls_low or "unknown"
        text = ""
        is_edit = c_cls_low in _EDIT_CLASSES
        is_combo = c_cls_low in _COMBO_CLASSES

        if is_edit:
            # NEVER read Edit or ES_PASSWORD text/value!
            role = "password" if (c_style & ES_PASSWORD) else "edit"
            label, _ = resolve_control_label(child, user32=u32)
            states = extract_control_states(child, role, user32=u32)
            inputs.append({
                "hwnd": child,
                "role": role,
                "label": label,
                "states": states,
                "protected": bool(c_style & ES_PASSWORD),
            })
            char_budget -= len(label)
            if child == focus_hwnd:
                focused_control = {
                    "hwnd": child,
                    "role": role,
                    "name": label,
                    "states": states,
                }
            controls.append({
                "hwnd": child,
                "class_name": c_cls,
                "role": role,
                "name": label,
                "ctrl_id": c_id,
            })
            continue

        if is_combo:
            role = "combobox"
            label, _ = resolve_control_label(child, user32=u32)
            states = extract_control_states(child, role, user32=u32)
            inputs.append({
                "hwnd": child,
                "role": role,
                "label": label,
                "states": states,
                "protected": False,
            })
            char_budget -= len(label)
            if child == focus_hwnd:
                focused_control = {
                    "hwnd": child,
                    "role": role,
                    "name": label,
                    "states": states,
                }
            controls.append({
                "hwnd": child,
                "class_name": c_cls,
                "role": role,
                "name": label,
                "ctrl_id": c_id,
            })
            continue

        raw_text = _get_window_text(u32, child, max_chars=min(512, char_budget))

        if c_cls_low in _STATIC_CLASSES:
            role = "static"
            text = raw_text
            if _is_meaningful_text(text) and text not in seen_messages:
                seen_messages.add(text)
                messages.append(text)
                char_budget -= len(text)
        elif c_cls_low in _LINK_CLASSES:
            role = "syslink"
            text = _strip_syslink_markup(raw_text)
            if _is_meaningful_text(text):
                links.append(text)
                char_budget -= len(text)
        elif c_cls_low in _PROGRESS_CLASSES:
            role = "progressbar"
            if progress is None:
                progress = _read_progressbar(u32, child, timeout_ms=timeout_ms)
        elif c_cls_low in _TAB_CLASSES:
            role = "tabcontrol"
            tabs.extend(_read_tab_summary(u32, child, timeout_ms=timeout_ms))
        elif c_cls_low in ("button", "tbutton", "tbitbtn", "tcheckbox", "tradiobutton", "tgroupbox"):
            btn_type = c_style & BS_TYPEMASK
            clean_btn = _clean_button_text(raw_text)
            if c_cls_low == "tgroupbox" or (c_cls_low == "button" and btn_type == BS_GROUPBOX):
                role = "groupbox"
                text = clean_btn
            elif c_cls_low == "tcheckbox" or (c_cls_low == "button" and btn_type in (2, 3, 5, 6)):
                role = "checkbox"
                text = clean_btn
            elif c_cls_low == "tradiobutton" or (c_cls_low == "button" and btn_type in (4, 9)):
                role = "radiobutton"
                text = clean_btn
            else:
                role = "button"
                text = clean_btn
                if _is_meaningful_text(text):
                    buttons.append(text)
                    char_budget -= len(text)
                    is_def_style = btn_type in (BS_DEFPUSHBUTTON, BS_DEFSPLITBUTTON, BS_DEFCOMMANDLINK)
                    if (default_ctrl_id and c_id == default_ctrl_id) or (
                        default_button is None and is_def_style
                    ):
                        default_button = text
        else:
            text = raw_text
            if text:
                char_budget -= len(text)

        if child == focus_hwnd:
            f_states = extract_control_states(child, role, user32=u32)
            focused_control = {
                "hwnd": child,
                "role": role,
                "name": text,
                "states": f_states,
            }

        controls.append({
            "hwnd": child,
            "class_name": c_cls,
            "role": role,
            "text": text,
            "ctrl_id": c_id,
        })

    dialog_type = classify_dialog(hwnd, class_name, title, controls)

    return DialogSnapshot(
        hwnd=int(hwnd),
        class_name=class_name,
        title=title,
        dialog_type=dialog_type,
        messages=messages,
        default_button=default_button,
        links=links,
        progress=progress,
        inputs=inputs,
        buttons=buttons,
        focused_control=focused_control,
        tabs=tabs,
        controls=controls,
        limited=limited,
    )


def format_dialog_speech(snapshot: DialogSnapshot) -> str:
    """Format a DialogSnapshot into concise, clear Vietnamese speech."""
    parts: List[str] = []

    type_prefix = {
        "messagebox": "Hộp thoại",
        "open_save": "Hộp thoại tệp",
        "property_sheet": "Thuộc tính",
        "installer": "Trình cài đặt",
        "confirm_error_dialog": "Thông báo xác nhận",
        "generic_dialog": "Hộp thoại",
    }.get(snapshot.dialog_type, "Hộp thoại")

    if snapshot.title:
        parts.append(f"{type_prefix}: {snapshot.title}")
    else:
        parts.append(type_prefix)

    if snapshot.messages:
        parts.append(" ".join(snapshot.messages))

    if snapshot.progress is not None:
        pct = snapshot.progress.get("percent")
        if pct is not None:
            parts.append(f"Tiến trình {pct}%")
        else:
            parts.append(f"Tiến trình {snapshot.progress.get('pos', 0)}")

    for link in snapshot.links:
        parts.append(f"Liên kết: {link}")

    for inp in snapshot.inputs:
        role_label = "Ô mật khẩu" if inp.get("protected") or inp.get("role") == "password" else (
            "Hộp chọn" if inp.get("role") == "combobox" else "Ô nhập"
        )
        lbl = inp.get("label") or ""
        parts.append(f"{role_label} {lbl}".strip())

    if snapshot.default_button:
        parts.append(f"Nút mặc định: {snapshot.default_button}")

    if snapshot.focused_control:
        f_name = snapshot.focused_control.get("name") or ""
        if f_name and f_name != snapshot.default_button:
            parts.append(f"Đang chọn: {f_name}")

    return ". ".join(p.rstrip(". ") for p in parts if p).strip() + ("." if parts else "")


# ---------------------------------------------------------------------------
# Multi-Page Installer / Wizard Tracker (2.5)
# ---------------------------------------------------------------------------

def _compute_page_signature(snapshot: DialogSnapshot) -> str:
    """Compute a stable page content hash excluding focus-only changes."""
    payload_parts: List[str] = [
        f"title:{snapshot.title.strip()}",
        f"type:{snapshot.dialog_type}",
    ]
    for msg in snapshot.messages:
        payload_parts.append(f"msg:{msg.strip()}")
    for lnk in snapshot.links:
        payload_parts.append(f"link:{lnk.strip()}")
    for inp in snapshot.inputs:
        payload_parts.append(f"input:{inp.get('role', '')}:{inp.get('label', '')}")
    for tab in snapshot.tabs:
        payload_parts.append(f"tab:{tab}")
    if snapshot.progress is not None:
        pct = snapshot.progress.get("percent")
        pos = snapshot.progress.get("pos")
        payload_parts.append(f"prog:{pct if pct is not None else pos}")
    raw = "\n".join(payload_parts).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


class WizardPageTracker:
    """Tracks multi-page wizard/installer dialogs keyed by HWND.

    Detects Next/Back page transitions even when the `#32770` HWND stays
    identical, returns only newly added content on page changes, and suppresses
    re-reading when only focus moves between controls on the same page.
    """

    def __init__(self) -> None:
        self._pages: Dict[int, Tuple[str, DialogSnapshot]] = {}

    def has_page(self, hwnd: int) -> bool:
        return int(hwnd) in self._pages

    def get_signature(self, hwnd: int) -> Optional[str]:
        entry = self._pages.get(int(hwnd))
        return entry[0] if entry else None

    def reset(self, hwnd: Optional[int] = None) -> None:
        if hwnd is None:
            self._pages.clear()
        else:
            self._pages.pop(int(hwnd), None)

    def update(self, snapshot: DialogSnapshot) -> WizardPageUpdate:
        hwnd = int(snapshot.hwnd)
        sig = _compute_page_signature(snapshot)
        prev_entry = self._pages.get(hwnd)

        if prev_entry is None:
            self._pages[hwnd] = (sig, snapshot)
            return WizardPageUpdate(
                hwnd=hwnd,
                is_first_page=True,
                is_new_page=True,
                signature=sig,
                added_messages=list(snapshot.messages),
                progress_text=self._format_progress(snapshot.progress),
                added_inputs=[i.get("label") or i.get("role", "") for i in snapshot.inputs],
                added_links=list(snapshot.links),
                speech=format_dialog_speech(snapshot),
            )

        prev_sig, prev_snap = prev_entry
        if sig == prev_sig:
            # Same page (e.g. only focus moved between controls) -> do NOT re-read page
            return WizardPageUpdate(
                hwnd=hwnd,
                is_first_page=False,
                is_new_page=False,
                signature=sig,
                speech="",
            )

        self._pages[hwnd] = (sig, snapshot)

        prev_msgs = set(prev_snap.messages)
        added_messages = [m for m in snapshot.messages if m not in prev_msgs]

        prev_links = set(prev_snap.links)
        added_links = [l for l in snapshot.links if l not in prev_links]

        prev_inputs = {(i.get("role", ""), i.get("label", "")) for i in prev_snap.inputs}
        added_inputs = [
            (i.get("label") or i.get("role", ""))
            for i in snapshot.inputs
            if (i.get("role", ""), i.get("label", "")) not in prev_inputs
        ]

        progress_text = ""
        if snapshot.progress != prev_snap.progress and snapshot.progress is not None:
            progress_text = self._format_progress(snapshot.progress)

        diff_parts: List[str] = []
        if snapshot.title and snapshot.title != prev_snap.title:
            diff_parts.append(snapshot.title)
        if added_messages:
            diff_parts.append(" ".join(added_messages))
        if progress_text:
            diff_parts.append(progress_text)
        if snapshot.tabs and snapshot.tabs != prev_snap.tabs:
            diff_parts.append(" ".join(snapshot.tabs))
        for lnk in added_links:
            diff_parts.append(f"Liên kết: {lnk}")
        for inp_label in added_inputs:
            if inp_label:
                diff_parts.append(f"Ô nhập {inp_label}")
        if snapshot.default_button and snapshot.default_button != prev_snap.default_button:
            diff_parts.append(f"Nút mặc định: {snapshot.default_button}")

        speech = ". ".join(p.rstrip(". ") for p in diff_parts if p).strip()
        if speech:
            speech += "."

        return WizardPageUpdate(
            hwnd=hwnd,
            is_first_page=False,
            is_new_page=True,
            signature=sig,
            added_messages=added_messages,
            progress_text=progress_text,
            added_inputs=added_inputs,
            added_links=added_links,
            speech=speech,
        )

    @staticmethod
    def _format_progress(progress: Optional[Dict[str, Any]]) -> str:
        if progress is None:
            return ""
        pct = progress.get("percent")
        if pct is not None:
            return f"Tiến trình {pct}%"
        return f"Tiến trình {progress.get('pos', 0)}"
