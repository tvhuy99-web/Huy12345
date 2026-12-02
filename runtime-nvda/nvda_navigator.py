#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Standard NVDA object navigation (3.3) and screen-reading utilities (3.4).

Provides:
- Section 3.3 (Object Navigation):
  nav_current, nav_next, nav_previous, nav_parent, nav_first_child,
  nav_to_focus, focus_to_nav, nav_activate
- Section 3.4 (Screen Reading Utilities):
  read_status_bar, read_current_window, say_all, toggle_browse_mode,
  read_current_line, read_current_word, read_current_char
"""
from __future__ import annotations

import ctypes
from dataclasses import dataclass
import importlib
from typing import Any, Optional


@dataclass
class NavigatorResult:
    """Structured result of an NVDA navigation or screen-reading command."""

    ok: bool
    message: str
    obj: Any = None
    protected: bool = False
    effect: str = ""


# ---------------------------------------------------------------------------
# Lazy NVDA Module Loaders (safe outside NVDA runtime)
# ---------------------------------------------------------------------------

def _load_module(name: str, override: Any = None) -> Any:
    if override is not None:
        return override
    try:
        return importlib.import_module(name)
    except Exception:
        return None


def _emit_ui_message(message: str, ui_mod: Any = None, speak: bool = True) -> None:
    if not speak or not message:
        return
    ui = _load_module("ui", ui_mod)
    if ui is not None and hasattr(ui, "message"):
        try:
            ui.message(message)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# Protection & Object Formatting Helpers
# ---------------------------------------------------------------------------

def _get_protected_state_token(control_types: Any) -> Any:
    if control_types is None:
        return None
    state_enum = getattr(control_types, "State", None)
    if state_enum is not None and hasattr(state_enum, "PROTECTED"):
        return state_enum.PROTECTED
    return getattr(control_types, "STATE_PROTECTED", None)


def _is_protected(obj: Any, control_types: Any = None) -> bool:
    if obj is None:
        return False
    if getattr(obj, "protected", False) or getattr(obj, "isProtected", False):
        return True
    ct = _load_module("controlTypes", control_types)
    states = getattr(obj, "states", None)
    if not states:
        return False
    prot_token = _get_protected_state_token(ct)
    if prot_token is not None and prot_token in states:
        return True
    for s in states:
        if str(s).strip().lower() in ("protected", "state.protected"):
            return True
    return False


def _format_role(role: Any, control_types: Any = None) -> str:
    if role is None:
        return ""
    disp = getattr(role, "displayString", None)
    if isinstance(disp, str) and disp.strip():
        return disp.strip()
    name = getattr(role, "name", None)
    if isinstance(name, str) and name.strip():
        return name.strip().lower()
    ct = _load_module("controlTypes", control_types)
    role_labels = getattr(ct, "roleLabels", None) if ct is not None else None
    if isinstance(role_labels, dict) and role in role_labels:
        return str(role_labels[role])
    return str(role).strip()


def _format_states(states: Any, control_types: Any = None) -> str:
    if not states:
        return ""
    ct = _load_module("controlTypes", control_types)
    state_enum = getattr(ct, "State", None) if ct is not None else None

    mapping = [
        ("PROTECTED", "được bảo vệ"),
        ("UNAVAILABLE", "không khả dụng"),
        ("READONLY", "chỉ đọc"),
        ("CHECKED", "đã chọn"),
        ("HALFCHECKED", "chọn một phần"),
        ("FOCUSED", "đang có tiêu điểm"),
        ("SELECTED", "được chọn"),
        ("EXPANDED", "đang mở rộng"),
        ("COLLAPSED", "đang thu gọn"),
    ]
    labels: list[str] = []
    for attr, vi_text in mapping:
        token = getattr(state_enum, attr, None) if state_enum is not None else None
        if token is not None and token in states:
            labels.append(vi_text)
        elif any(str(s).strip().lower() in (attr.lower(), f"state.{attr.lower()}") for s in states):
            labels.append(vi_text)
    return ", ".join(labels)



def _describe_object(obj: Any, control_types: Any = None) -> tuple[str, bool]:
    if obj is None:
        return "", False
    ct = _load_module("controlTypes", control_types)
    protected = _is_protected(obj, ct)

    name = str(getattr(obj, "name", "") or "").strip()
    role_str = _format_role(getattr(obj, "role", None), ct)
    states_str = _format_states(getattr(obj, "states", None), ct)

    value_str = ""
    if not protected:
        try:
            raw_val = getattr(obj, "value", None)
            if raw_val not in (None, ""):
                val_clean = str(raw_val).strip()
                if val_clean and val_clean != name:
                    value_str = val_clean
        except Exception:
            value_str = ""

    parts = [p for p in (name, role_str, value_str, states_str) if p]
    return (", ".join(parts) if parts else "Đối tượng không tên"), protected


def _is_unavailable(obj: Any, control_types: Any = None) -> bool:
    ct = _load_module("controlTypes", control_types)
    states = getattr(obj, "states", None)
    if not states:
        return False
    state_enum = getattr(ct, "State", None) if ct is not None else None
    unavail = getattr(state_enum, "UNAVAILABLE", None) if state_enum is not None else None
    if unavail is not None and unavail in states:
        return True
    return any(str(s).strip().lower() in ("unavailable", "state.unavailable") for s in states)


# ---------------------------------------------------------------------------
# Section 3.3: Standard NVDA Object Navigation
# ---------------------------------------------------------------------------

def nav_current(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the current navigator object (name, role, states, and non-protected value)."""
    api = _load_module("api", api_mod)
    if api is None or not hasattr(api, "getNavigatorObject"):
        msg = "Không thể truy cập đối tượng điều hướng NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        nav = api.getNavigatorObject()
    except Exception as exc:
        msg = f"Lỗi lấy đối tượng điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if nav is None:
        msg = "Không có đối tượng điều hướng hiện tại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    desc, protected = _describe_object(nav, control_types)
    _emit_ui_message(desc, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=desc, obj=nav, protected=protected, effect="nav_current")


def _nav_move(
    attr: str,
    empty_msg: str,
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    api = _load_module("api", api_mod)
    if api is None or not hasattr(api, "getNavigatorObject") or not hasattr(api, "setNavigatorObject"):
        msg = "Không thể truy cập điều hướng đối tượng NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        nav = api.getNavigatorObject()
    except Exception as exc:
        msg = f"Lỗi lấy đối tượng điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if nav is None:
        msg = "Không có đối tượng điều hướng hiện tại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        target = getattr(nav, attr, None)
    except Exception as exc:
        msg = f"Không thể di chuyển điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    if target is None:
        _emit_ui_message(empty_msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=empty_msg, obj=nav)

    try:
        api.setNavigatorObject(target)
    except Exception as exc:
        msg = f"Không thể đặt đối tượng điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    desc, protected = _describe_object(target, control_types)
    _emit_ui_message(desc, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=desc, obj=target, protected=protected, effect=f"nav_{attr}")


def nav_next(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move navigator object to `obj.next`."""
    return _nav_move(
        "next",
        "Không có đối tượng tiếp theo.",
        api_mod=api_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def nav_previous(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move navigator object to `obj.previous`."""
    return _nav_move(
        "previous",
        "Không có đối tượng trước đó.",
        api_mod=api_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def nav_parent(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move navigator object to `obj.parent`."""
    return _nav_move(
        "parent",
        "Không có đối tượng cha.",
        api_mod=api_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def nav_first_child(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move navigator object to `obj.firstChild`."""
    return _nav_move(
        "firstChild",
        "Không có đối tượng con.",
        api_mod=api_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def nav_to_focus(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move navigator object to the current focus object (`api.getFocusObject()`)."""
    api = _load_module("api", api_mod)
    if api is None or not hasattr(api, "getFocusObject") or not hasattr(api, "setNavigatorObject"):
        msg = "Không thể truy cập tiêu điểm NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        focus = api.getFocusObject()
    except Exception as exc:
        msg = f"Lỗi lấy đối tượng tiêu điểm: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if focus is None:
        msg = "Không có đối tượng đang có tiêu điểm."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        api.setNavigatorObject(focus)
    except Exception as exc:
        msg = f"Không thể đưa điều hướng về tiêu điểm: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    desc, protected = _describe_object(focus, control_types)
    _emit_ui_message(desc, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=desc, obj=focus, protected=protected, effect="nav_to_focus")


def focus_to_nav(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Move keyboard focus to the current navigator object (`nav.setFocus()`)."""
    api = _load_module("api", api_mod)
    if api is None or not hasattr(api, "getNavigatorObject"):
        msg = "Không thể truy cập đối tượng điều hướng NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        nav = api.getNavigatorObject()
    except Exception as exc:
        msg = f"Lỗi lấy đối tượng điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if nav is None:
        msg = "Không có đối tượng điều hướng hiện tại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if _is_unavailable(nav, control_types) or getattr(nav, "isFocusable", True) is False:
        msg = "Đối tượng không thể nhận tiêu điểm."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    set_focus = getattr(nav, "setFocus", None)
    if not callable(set_focus):
        msg = "Đối tượng không hỗ trợ chuyển tiêu điểm."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    try:
        res = set_focus()
    except Exception as exc:
        msg = f"Không thể chuyển tiêu điểm: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    if res is False:
        msg = "Không chuyển được tiêu điểm tới đối tượng."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    desc, protected = _describe_object(nav, control_types)
    msg = f"Đã chuyển tiêu điểm tới {desc}."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=msg, obj=nav, protected=protected, effect="focus_to_nav")


def nav_activate(
    *,
    api_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Activate the current navigator object (`nav.doAction()`)."""
    api = _load_module("api", api_mod)
    if api is None or not hasattr(api, "getNavigatorObject"):
        msg = "Không thể truy cập đối tượng điều hướng NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    try:
        nav = api.getNavigatorObject()
    except Exception as exc:
        msg = f"Lỗi lấy đối tượng điều hướng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if nav is None:
        msg = "Không có đối tượng điều hướng hiện tại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if _is_unavailable(nav, control_types):
        msg = "Đối tượng không khả dụng."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    do_action = getattr(nav, "doAction", None)
    if not callable(do_action):
        msg = "Đối tượng không hỗ trợ kích hoạt."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    try:
        res = do_action()
    except Exception as exc:
        msg = f"Không kích hoạt được đối tượng: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    if res is False:
        msg = "Kích hoạt đối tượng thất bại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=nav)

    desc, protected = _describe_object(nav, control_types)
    msg = f"Đã kích hoạt {desc}."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=msg, obj=nav, protected=protected, effect="nav_activate")


# ---------------------------------------------------------------------------
# Section 3.4: Screen Reading Utilities
# ---------------------------------------------------------------------------

def _find_statusbar_text_win32(user32: Any) -> str:
    if user32 is None or not hasattr(user32, "GetForegroundWindow"):
        return ""
    try:
        fg_hwnd = int(user32.GetForegroundWindow() or 0)
    except Exception:
        return ""
    if not fg_hwnd or not hasattr(user32, "GetWindow"):
        return ""

    GW_CHILD = 5
    GW_HWNDNEXT = 2
    visited = {fg_hwnd}
    curr = int(user32.GetWindow(fg_hwnd, GW_CHILD) or 0)
    while curr and curr not in visited:
        visited.add(curr)
        cls_buf = ctypes.create_unicode_buffer(256)
        try:
            user32.GetClassNameW(curr, cls_buf, len(cls_buf))
            cls_low = cls_buf.value.strip().lower()
        except Exception:
            cls_low = ""
        if cls_low in ("msctls_statusbar32", "tstatusbar"):
            txt_buf = ctypes.create_unicode_buffer(512)
            try:
                user32.GetWindowTextW(curr, txt_buf, len(txt_buf))
                txt = txt_buf.value.strip()
                if txt:
                    return txt
            except Exception:
                pass
        curr = int(user32.GetWindow(curr, GW_HWNDNEXT) or 0)
    return ""


def read_status_bar(
    *,
    api_mod: Any = None,
    global_commands_mod: Any = None,
    user32: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the status bar via NVDA `reportStatusLine` or fallback to `msctls_statusbar32`."""
    gc = _load_module("globalCommands", global_commands_mod)
    commands = getattr(gc, "commands", None) if gc is not None else None
    if commands is not None and hasattr(commands, "script_reportStatusLine"):
        try:
            commands.script_reportStatusLine(None)
            return NavigatorResult(ok=True, message="Đã đọc thanh trạng thái.", effect="report_status_line")
        except Exception:
            pass

    api = _load_module("api", api_mod)
    if api is not None and hasattr(api, "getStatusBar"):
        try:
            sb = api.getStatusBar()
            if sb is not None:
                desc, _ = _describe_object(sb)
                _emit_ui_message(desc, ui_mod, speak=speak)
                return NavigatorResult(ok=True, message=desc, obj=sb, effect="status_bar_obj")
        except Exception:
            pass

    u32 = user32
    if u32 is None:
        windll = getattr(ctypes, "windll", None)
        u32 = windll.user32 if windll is not None else None
    sb_text = _find_statusbar_text_win32(u32)
    if sb_text:
        _emit_ui_message(sb_text, ui_mod, speak=speak)
        return NavigatorResult(ok=True, message=sb_text, effect="win32_statusbar")

    msg = "Không tìm thấy thanh trạng thái."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=False, message=msg)


def read_current_window(
    *,
    api_mod: Any = None,
    global_commands_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the current foreground window title/summary."""
    gc = _load_module("globalCommands", global_commands_mod)
    commands = getattr(gc, "commands", None) if gc is not None else None
    if commands is not None and hasattr(commands, "script_title"):
        try:
            commands.script_title(None)
            return NavigatorResult(ok=True, message="Đã đọc cửa sổ hiện tại.", effect="script_title")
        except Exception:
            pass

    api = _load_module("api", api_mod)
    if api is not None and hasattr(api, "getForegroundObject"):
        try:
            fg = api.getForegroundObject()
            if fg is not None:
                desc, protected = _describe_object(fg, control_types)
                _emit_ui_message(desc, ui_mod, speak=speak)
                return NavigatorResult(ok=True, message=desc, obj=fg, protected=protected, effect="foreground_obj")
        except Exception:
            pass

    msg = "Không xác định được cửa sổ hiện tại."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=False, message=msg)


def say_all(
    *,
    api_mod: Any = None,
    global_commands_mod: Any = None,
    say_all_mod: Any = None,
    text_infos_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Start continuous reading via NVDA `sayAll`, protecting password fields."""
    api = _load_module("api", api_mod)
    focus = None
    if api is not None and hasattr(api, "getFocusObject"):
        try:
            focus = api.getFocusObject()
        except Exception:
            focus = None

    if _is_protected(focus, control_types):
        msg = "Trường mật khẩu được bảo vệ, không đọc nội dung."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=focus, protected=True)

    gc = _load_module("globalCommands", global_commands_mod)
    commands = getattr(gc, "commands", None) if gc is not None else None
    if commands is not None and hasattr(commands, "script_sayAll"):
        try:
            commands.script_sayAll(None)
            return NavigatorResult(ok=True, message="Đang đọc liên tục.", obj=focus, effect="script_sayAll")
        except Exception:
            pass

    sa = _load_module("sayAll", say_all_mod)
    if sa is not None and hasattr(sa, "SayAllHandler") and hasattr(sa.SayAllHandler, "readText"):
        try:
            cursor = getattr(sa, "CURSOR_CARET", 0)
            sa.SayAllHandler.readText(cursor)
            return NavigatorResult(ok=True, message="Đang đọc liên tục.", obj=focus, effect="sayAll_handler")
        except Exception:
            pass

    ti_mod = _load_module("textInfos", text_infos_mod)
    if focus is not None and ti_mod is not None and hasattr(focus, "makeTextInfo"):
        try:
            pos_all = getattr(ti_mod, "POSITION_ALL", getattr(ti_mod, "POSITION_CARET", None))
            info = focus.makeTextInfo(pos_all)
            text = str(getattr(info, "text", "") or "").strip()
            if text:
                _emit_ui_message(text, ui_mod, speak=speak)
                return NavigatorResult(ok=True, message=text, obj=focus, effect="textinfo_fallback")
        except Exception:
            pass

    msg = "Không thể bắt đầu đọc liên tục."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=False, message=msg, obj=focus)


def toggle_browse_mode(
    *,
    api_mod: Any = None,
    global_commands_mod: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Toggle between browse mode and focus mode (`treeInterceptor.passThrough`)."""
    api = _load_module("api", api_mod)
    target = None
    ti = None
    if api is not None:
        for getter in ("getFocusObject", "getNavigatorObject"):
            if hasattr(api, getter):
                try:
                    obj = getattr(api, getter)()
                    if obj is not None:
                        target = obj
                        ti = getattr(obj, "treeInterceptor", None)
                        if ti is not None:
                            break
                except Exception:
                    pass

    if ti is not None and hasattr(ti, "passThrough"):
        try:
            new_state = not bool(ti.passThrough)
            ti.passThrough = new_state
            msg = "Chế độ tập trung." if new_state else "Chế độ duyệt."
            _emit_ui_message(msg, ui_mod, speak=speak)
            return NavigatorResult(
                ok=True,
                message=msg,
                obj=ti,
                effect="focus_mode" if new_state else "browse_mode",
            )
        except Exception as exc:
            msg = f"Không thể chuyển chế độ duyệt: {exc}"
            _emit_ui_message(msg, ui_mod, speak=speak)
            return NavigatorResult(ok=False, message=msg, obj=ti)

    gc = _load_module("globalCommands", global_commands_mod)
    commands = getattr(gc, "commands", None) if gc is not None else None
    if commands is not None and hasattr(commands, "script_toggleBrowseModePassThrough"):
        try:
            commands.script_toggleBrowseModePassThrough(None)
            return NavigatorResult(ok=True, message="Đã chuyển chế độ duyệt.", effect="script_toggle_browse")
        except Exception:
            pass

    msg = "Tài liệu hiện tại không hỗ trợ chế độ duyệt."
    _emit_ui_message(msg, ui_mod, speak=speak)
    return NavigatorResult(ok=False, message=msg, obj=target)


def _read_text_unit(
    unit_attr: str,
    *,
    api_mod: Any = None,
    text_infos_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    api = _load_module("api", api_mod)
    ti_mod = _load_module("textInfos", text_infos_mod)
    if api is None or ti_mod is None:
        msg = "Không thể truy cập TextInfo của NVDA."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    target = None
    for getter in ("getFocusObject", "getNavigatorObject"):
        if hasattr(api, getter):
            try:
                target = getattr(api, getter)()
                if target is not None:
                    break
            except Exception:
                pass

    if target is None:
        msg = "Không có đối tượng văn bản hiện tại."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg)

    if _is_protected(target, control_types):
        msg = "Trường mật khẩu được bảo vệ."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=target, protected=True)

    text_host = target
    ti = getattr(target, "treeInterceptor", None)
    if ti is not None and not getattr(ti, "passThrough", True) and hasattr(ti, "makeTextInfo"):
        text_host = ti

    if not hasattr(text_host, "makeTextInfo"):
        msg = "Đối tượng không hỗ trợ đọc theo đơn vị văn bản."
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=target)

    unit = getattr(ti_mod, unit_attr, None)
    pos_caret = getattr(ti_mod, "POSITION_CARET", None)
    pos_first = getattr(ti_mod, "POSITION_FIRST", None)

    try:
        try:
            info = text_host.makeTextInfo(pos_caret)
        except Exception:
            info = text_host.makeTextInfo(pos_first)
        if unit is not None and hasattr(info, "expand"):
            info.expand(unit)
        text = str(getattr(info, "text", "") or "")
    except Exception as exc:
        msg = f"Không đọc được văn bản: {exc}"
        _emit_ui_message(msg, ui_mod, speak=speak)
        return NavigatorResult(ok=False, message=msg, obj=target)

    spoken = text if text else "Trống."
    _emit_ui_message(spoken, ui_mod, speak=speak)
    return NavigatorResult(ok=True, message=spoken, obj=target, effect=unit_attr.lower())


def read_current_line(
    *,
    api_mod: Any = None,
    text_infos_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the current line via `TextInfo` (`UNIT_LINE`), blocking protected password fields."""
    return _read_text_unit(
        "UNIT_LINE",
        api_mod=api_mod,
        text_infos_mod=text_infos_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def read_current_word(
    *,
    api_mod: Any = None,
    text_infos_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the current word via `TextInfo` (`UNIT_WORD`), blocking protected password fields."""
    return _read_text_unit(
        "UNIT_WORD",
        api_mod=api_mod,
        text_infos_mod=text_infos_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


def read_current_char(
    *,
    api_mod: Any = None,
    text_infos_mod: Any = None,
    control_types: Any = None,
    ui_mod: Any = None,
    speak: bool = True,
) -> NavigatorResult:
    """Read the current character via `TextInfo` (`UNIT_CHARACTER`), blocking protected password fields."""
    return _read_text_unit(
        "UNIT_CHARACTER",
        api_mod=api_mod,
        text_infos_mod=text_infos_mod,
        control_types=control_types,
        ui_mod=ui_mod,
        speak=speak,
    )


NAV_AND_READING_ACTIONS = (
    "nav_current",
    "nav_next",
    "nav_previous",
    "nav_parent",
    "nav_first_child",
    "nav_to_focus",
    "focus_to_nav",
    "nav_activate",
    "read_status_bar",
    "toggle_browse_mode",
    "read_current_line",
    "read_current_word",
    "read_current_char",
)


def execute_navigator_action(action: str, **kwargs: Any) -> dict[str, Any]:
    dispatch_map = {
        "nav_current": nav_current,
        "nav_next": nav_next,
        "nav_previous": nav_previous,
        "nav_parent": nav_parent,
        "nav_first_child": nav_first_child,
        "nav_to_focus": nav_to_focus,
        "focus_to_nav": focus_to_nav,
        "nav_activate": nav_activate,
        "read_status_bar": read_status_bar,
        "toggle_browse_mode": toggle_browse_mode,
        "read_current_line": read_current_line,
        "read_current_word": read_current_word,
        "read_current_char": read_current_char,
    }
    fn = dispatch_map.get(action)
    if fn is None:
        return {"ok": False, "effect": "unsupported", "speech": "", "protected": False}
    res = fn(speak=False, **kwargs)
    if isinstance(res, NavigatorResult):
        ok = bool(res.ok)
        protected = bool(res.protected)
        effect = str(res.effect or ("ok" if ok else "unavailable"))
        speech = str(res.message or "")
        if protected and res.obj is not None:
            try:
                raw_val = getattr(res.obj, "value", None)
                val_str = str(raw_val).strip() if raw_val not in (None, "") else ""
                if val_str and (speech == val_str or (len(val_str) >= 4 and val_str in speech)):
                    speech = "Nội dung được bảo vệ."
            except Exception:
                pass
        return {
            "ok": ok,
            "effect": effect,
            "speech": speech,
            "protected": protected,
        }
    if isinstance(res, dict):
        ok = bool(res.get("ok"))
        return {
            "ok": ok,
            "effect": str(res.get("effect") or ("ok" if ok else "unavailable")),
            "speech": str(res.get("speech") or res.get("message") or ""),
            "protected": bool(res.get("protected", False)),
        }
    return {
        "ok": bool(res),
        "effect": "ok" if res else "unavailable",
        "speech": "",
        "protected": False,
    }
