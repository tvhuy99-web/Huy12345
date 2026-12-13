package com.winlator.accessibility;

import org.json.JSONObject;
import java.util.*;

public final class NvdaGestureBindings {
    public static final String EXTRA="nvda_gestures";
    public static final String[] DIRECTIONS={"up","down","left","right"};
    public static final String[] ACTIONS={"none","up","down","left","right","tab","shift_tab","enter","space","escape","context_menu",
        "hold_ctrl","hold_windows","hold_alt","hold_shift","toggle_hold_mode","combo_2_keys","combo_3_keys","cancel_modifiers","menu","function_keys","digit_keys","keyboard",
        "focus","window","read_all","read_status_bar","toggle_browse_mode","read_current_line","read_current_word","read_current_char","inspect_controls","object_next","object_previous","object_activate","nav_current","nav_next","nav_previous","nav_parent","nav_first_child","nav_to_focus","focus_to_nav","nav_activate","dialog_details","repeat_last","copy_last","silence","nvda_menu","windows","files","desktop","win_run","start_menu","close_window",
        "alt_tab","alt_shift_tab","home","end","page_up","page_down","backspace","delete","permanent_delete","select_all","copy","cut","paste",
        "undo","redo","new_folder","rename","properties","address_bar","parent_folder","nav_back","nav_forward","refresh",
        "key:Ctrl+Z","key:Ctrl+Y","key:Ctrl+F","key:Ctrl+S","key:Alt+F4","key:F2","key:F5","tts_volume_up","tts_volume_down","music_volume_up","music_volume_down","help","toggle_display","create_shortcut","export_diagnostics","nvda_accessibility","restart","exit","assigned_gestures"};
    private static final LinkedHashMap<String,String> DEFAULTS=new LinkedHashMap<>();
    static {
        for(int fingers=1;fingers<=4;fingers++) {
            for(String direction:DIRECTIONS)DEFAULTS.put(id(fingers,direction),"none");
            if(fingers==1 || fingers==2)for(String first:DIRECTIONS)for(String second:DIRECTIONS)if(!first.equals(second))DEFAULTS.put(id(fingers,first+"_"+second),"none");
            for(String tap:new String[]{"tap","double","triple"})DEFAULTS.put(id(fingers,tap),"none");
            if(fingers<=3)DEFAULTS.put(id(fingers,"hold"),"none");
            if(fingers<=2)DEFAULTS.put(id(fingers,"double_hold"),"none");
            if(fingers==2) {
                DEFAULTS.put(id(2,"pinch_in"),"none");
                DEFAULTS.put(id(2,"pinch_out"),"none");
                DEFAULTS.put(id(2,"split_tap"),"none");
            }
        }
        defaults(1,new String[]{"up","down","left","right","tap","double"},new String[]{"up","down","left","right","silence","enter"});
        defaults(2,new String[]{"up","down","left","right","tap","double"},new String[]{"tab","shift_tab","hold_ctrl","hold_windows","focus","window"});
        defaults(3,new String[]{"up","down","left","right","tap","double"},new String[]{"function_keys","digit_keys","escape","space","menu","repeat_last"});
        defaults(4,new String[]{"up","down","left","right","tap"},new String[]{"desktop","copy_last","alt_tab","alt_shift_tab","none"});
    }
    private static void defaults(int fingers,String[] gestures,String[] actions) {for(int i=0;i<gestures.length;i++)DEFAULTS.put(id(fingers,gestures[i]),actions[i]);}
    public static String id(int fingers,String gesture) {return fingers+":"+gesture;}
    public static List<String> gestures() {return new ArrayList<>(DEFAULTS.keySet());}
    public static final int MAX_NOTE_LENGTH=100;
    private final Map<String,String> overrides=new LinkedHashMap<>();
    private final Map<String,String> notes=new LinkedHashMap<>();
    public NvdaGestureBindings(String data) {
        if(data==null || data.length()>65536)return;
        try {
            JSONObject document=new JSONObject(data);if(document.optInt("version")!=1)return;
            JSONObject values=document.optJSONObject("mappings");if(values==null)return;
            for(String id:DEFAULTS.keySet())if(values.has(id))try {set(id,values.getString(id));}catch(Exception ignored) { }
            readNotes(document.optJSONObject("notes"));
        } catch(Exception ignored) { }
    }
    public static NvdaGestureBindings parseStrict(String data) {
        if(data==null || data.trim().isEmpty() || data.length()>65536)throw new IllegalArgumentException("Invalid gesture file");
        try {
            JSONObject document=new JSONObject(data);
            if(document.optInt("version",-1)!=1)throw new IllegalArgumentException("Unsupported version");
            JSONObject values=document.optJSONObject("mappings");
            if(values==null)throw new IllegalArgumentException("Missing mappings");
            NvdaGestureBindings parsed=new NvdaGestureBindings("");
            for(String id:DEFAULTS.keySet())if(values.has(id))try {parsed.set(id,values.getString(id));}catch(Exception ignored) { }
            parsed.readNotes(document.optJSONObject("notes"));
            return parsed;
        } catch(IllegalArgumentException e) {throw e;}
        catch(Exception e) {throw new IllegalArgumentException("Invalid JSON",e);}
    }
    public String action(String id) {return overrides.containsKey(id)?overrides.get(id):DEFAULTS.getOrDefault(id,"none");}

    boolean allowCancelledTap(int fingers,String kind,NvdaShortcut effective,boolean allowRisky) {
        if(fingers<3||fingers>4||!Arrays.asList("tap","double","triple").contains(kind))return false;
        String action=action(id(fingers,kind));
        if(effective!=null) {
            boolean risky=Arrays.asList("delete","backspace").contains(effective.key)
                    ||(effective.key.equals("f4")&&effective.modifiers.contains("alt"))
                    ||(effective.key.equals("x")&&effective.modifiers.contains("control"));
            return !risky||allowRisky;
        }
        switch(action) {
            case "exit":case "restart":case "close_window":case "object_activate":case "nav_activate":return allowRisky;
            default:return true;
        }
    }
    // Reserve the entire stroke for a mapped turn unless the player
    // opted in and the recognizer confirmed a fast straight stroke.
    boolean canPredict(int fingers,String direction) {
        return movementKey(fingers,direction,true,true)!=null;
    }
    String liveMovement(int fingers,String direction,NvdaGesturePreferences settings,boolean direct) {
        return liveMovement(fingers,direction,settings,direct,false);
    }
    String liveMovement(int fingers,String direction,NvdaGesturePreferences settings,boolean direct,boolean quickStroke) {
        if(settings.speed==NvdaGesturePreferences.STANDARD)return null;
        boolean game=settings.speed==NvdaGesturePreferences.GAME;
        // A tap can start the normal NVDA round trip while the finger is moving.
        // A held key needs a synchronous press/release on the selected window.
        if(game&&settings.slide&&!direct)return null;
        boolean quick=quickStroke&&settings.quickMode();
        return movementKey(fingers,direction,game,quick);
    }
    String movementKey(String direction,boolean game) {
        return movementKey(1,direction,game);
    }
    boolean reservedTurn(int fingers,String direction) {
        for(String next:DIRECTIONS) {
            if(!direction.equals(next)&&!"none".equals(action(id(fingers,direction+"_"+next))))return true;
        }
        return false;
    }
    String movementKey(int fingers,String direction,boolean game) {
        return movementKey(fingers,direction,game,false);
    }
    private String movementKey(int fingers,String direction,boolean game,boolean quick) {
        if((fingers!=1&&fingers!=2)||(!quick&&reservedTurn(fingers,direction)))return null;
        String value=shortcutFor(action(id(fingers,direction)));
        if(value==null)return null;
        String key=value.toLowerCase(Locale.ROOT);
        // Explicit straight strokes may use custom game letters or digits.
        // Never accelerate chords, commands, holds or destructive shortcuts.
        if(quick&&key.length()==1&&"abcdefghijklmnopqrstuvwxyz0123456789".contains(key))return key;
        switch(key) {
            case "up":case "down":case "left":case "right":return key;
            case "w":case "a":case "s":case "d":return game?key:null;
            default:return null;
        }
    }
    boolean needsTripleWait(int fingers) {return !"none".equals(action(id(fingers,"triple")));}
    public boolean needsMultiTapWait(int fingers) {
        if(!"none".equals(action(id(fingers,"double"))))return true;
        if(needsTripleWait(fingers))return true;
        return fingers<=2 && !"none".equals(action(id(fingers,"double_hold")));
    }
    public void set(String id,String action) {
        if(!DEFAULTS.containsKey(id))throw new IllegalArgumentException();
        String value="gesture_diagnostics".equals(action)?"export_diagnostics":action;
        if(value.startsWith("key:"))value="key:"+NvdaShortcut.parse(value.substring(4)).display();
        else if(!Arrays.asList(ACTIONS).contains(value))throw new IllegalArgumentException();
        if(value.equals(DEFAULTS.get(id)))overrides.remove(id);else overrides.put(id,value);
    }
    private void readNotes(JSONObject values) {
        if(values==null)return;
        for(String id:DEFAULTS.keySet()) {
            Object value=values.opt(id);
            if(value instanceof String)try {setNote(id,(String)value);}catch(IllegalArgumentException ignored) { }
        }
    }
    public String note(String id) {return notes.getOrDefault(id,"");}
    public void setNote(String id,String note) {
        if(!DEFAULTS.containsKey(id)||note==null||note.length()>MAX_NOTE_LENGTH)throw new IllegalArgumentException();
        String value=note.replaceAll("[\\p{Cc}\\s]+"," ").trim();
        if(value.isEmpty())notes.remove(id);else notes.put(id,value);
    }
    public List<String> assignedGestures() {
        List<String> result=new ArrayList<>();
        for(String id:DEFAULTS.keySet())if(!"none".equals(action(id)))result.add(id);
        return result;
    }

    public String entryLabel(String id) {
        String gesture=gestureLabel(id);
        String[] counts={"một","hai","ba","bốn"};
        for(int i=1;i<=4;i++)gesture=gesture.replace(" bằng "+i+" ngón tay"," "+counts[i-1]+" ngón tay");
        String description=note(id);
        return (description.isEmpty()?gesture:description+", "+Character.toLowerCase(gesture.charAt(0))+gesture.substring(1))
            +", "+actionLabel(action(id));
    }
    public void reset() {overrides.clear();notes.clear();}
    void resetMappings() {overrides.clear();}
    void keepNotesFrom(NvdaGestureBindings previous) {notes.clear();notes.putAll(previous.notes);}

    public String json() {
        try {return new JSONObject().put("version",1).put("mappings",new JSONObject(overrides)).put("notes",new JSONObject(notes)).toString();}
        catch(Exception e) {throw new IllegalStateException(e);}
    }
    public String prettyJson() {
        try {return new JSONObject().put("version",1).put("mappings",new JSONObject(overrides)).put("notes",new JSONObject(notes)).toString(2);}
        catch(Exception e) {throw new IllegalStateException(e);}
    }
    public static String gestureLabel(String id) {
        String[] parts=id.split(":",2);String count=parts[0];String kind=parts[1];
        if(kind.equals("tap") || kind.equals("double") || kind.equals("triple"))return "Chạm "+(kind.equals("tap")?"một":kind.equals("double")?"hai":"ba")+" lần bằng "+count+" ngón tay";
        if(kind.equals("hold"))return "Nhấn giữ bằng "+count+" ngón tay";
        if(kind.equals("double_hold"))return "Chạm hai lần rồi giữ bằng "+count+" ngón tay";
        if(kind.equals("pinch_in"))return "Chụm hai ngón tay";
        if(kind.equals("pinch_out"))return "Tách hai ngón tay";
        if(kind.equals("split_tap"))return "Giữ ngón một rồi gõ ngón hai";
        String[] legs=kind.split("_");return "Vuốt "+direction(legs[0])+(legs.length>1?" rồi "+direction(legs[1]):"")+" bằng "+count+" ngón tay";
    }
    private static String direction(String value) {switch(value) {case "up":return "lên";case "down":return "xuống";case "left":return "sang trái";default:return "sang phải";}}
    public static String shortcutFor(String action) {
        if(action.startsWith("key:"))return action.substring(4);
        switch(action) {
            case "up":case "down":case "left":case "right":case "tab":case "enter":case "escape":case "space":case "home":case "end":case "backspace":case "delete":return action;
            case "shift_tab":return "Shift+Tab";case "context_menu":return "Shift+F10";case "page_up":return "PageUp";case "page_down":return "PageDown";
            case "select_all":return "Ctrl+A";case "copy":return "Ctrl+C";case "cut":return "Ctrl+X";case "paste":return "Ctrl+V";
            case "permanent_delete":return "Shift+Delete";case "undo":return "Ctrl+Z";case "redo":return "Ctrl+Y";
            case "new_folder":return "Ctrl+Shift+N";case "rename":return "F2";case "properties":return "Alt+Enter";
            case "address_bar":return "Alt+D";case "parent_folder":return "Alt+Up";case "nav_back":return "Alt+Left";case "nav_forward":return "Alt+Right";case "refresh":return "F5";
            case "alt_tab":return "Alt+Tab";case "alt_shift_tab":return "Alt+Shift+Tab";
            default:return null;
        }
    }
    static boolean isEscapeAction(String action) {
        String shortcut=shortcutFor(action);
        return shortcut!=null&&"escape".equalsIgnoreCase(shortcut);
    }
    public static String actionLabel(String action) {
        if(action.startsWith("key:"))return NvdaShortcut.parse(action.substring(4)).label();
        switch(action) {
            case "none":return "Không gán";
            case "assigned_gestures":return "Bảng cử chỉ";
            case "up":return "Mũi tên lên";case "down":return "Mũi tên xuống";case "left":return "Mũi tên trái";case "right":return "Mũi tên phải";
            case "tab":return "Tab";case "shift_tab":return "Shift+Tab";case "enter":return "Enter";case "space":return "Phím cách";case "escape":return "Escape";case "context_menu":return "Trình đơn ngữ cảnh";
            case "hold_ctrl":return "Ctrl";case "hold_windows":return "Windows";case "hold_alt":return "Alt";case "hold_shift":return "Shift";
            case "toggle_hold_mode":return "Chế độ nhấn giữ phím";
            case "combo_2_keys":return "Thao tác 2 phím liên tiếp";
            case "combo_3_keys":return "Thao tác 3 phím liên tiếp";
            case "cancel_modifiers":return "Nhả các phím đang giữ";
            case "menu":return "Menu điều khiển";case "function_keys":return "Bảng F1–F12";case "digit_keys":return "Bảng số 0–9";case "keyboard":return "Bàn phím chữ";
            case "inspect_controls":return "Duyệt thành phần";case "object_next":return "Thành phần tiếp theo";case "object_previous":return "Thành phần trước";case "object_activate":return "Kích hoạt thành phần";case "dialog_details":return "Đọc đầy đủ thông báo";
            case "nav_current":return "Đọc đối tượng điều hướng";case "nav_next":return "Đối tượng điều hướng tiếp";case "nav_previous":return "Đối tượng điều hướng trước";case "nav_parent":return "Đối tượng cha";case "nav_first_child":return "Đối tượng con đầu tiên";case "nav_to_focus":return "Chuyển điều hướng về tiêu điểm";case "focus_to_nav":return "Chuyển tiêu điểm tới điều hướng";case "nav_activate":return "Kích hoạt đối tượng điều hướng";
            case "focus":return "Đọc mục hiện tại";case "window":return "Đọc cửa sổ hiện tại";case "read_all":return "Đọc liên tục";
            case "read_status_bar":return "Đọc thanh trạng thái";case "toggle_browse_mode":return "Bật/tắt chế độ duyệt";case "read_current_line":return "Đọc dòng hiện tại";case "read_current_word":return "Đọc từ hiện tại";case "read_current_char":return "Đọc ký tự hiện tại";
            case "repeat_last":return "Đọc lại câu gần nhất";case "copy_last":return "Sao chép câu gần nhất";case "silence":return "Ngắt lời đọc";
            case "nvda_menu":return "Trình đơn NVDA";case "windows":return "Danh sách cửa sổ";case "files":return "Trình quản lý tệp";
            case "close_window":return "Đóng cửa sổ";case "desktop":return "Windows+D";case "win_run":return "Windows+R";case "start_menu":return "Trình đơn Start";case "alt_tab":return "Alt+Tab";case "alt_shift_tab":return "Alt+Shift+Tab";
            case "home":return "Home";case "end":return "End";case "page_up":return "Page Up";case "page_down":return "Page Down";
            case "backspace":return "Backspace";case "delete":return "Xóa (Delete)";case "permanent_delete":return "Xóa vĩnh viễn (Shift+Delete)";
            case "select_all":return "Chọn tất cả (Ctrl+A)";case "copy":return "Sao chép (Ctrl+C)";case "cut":return "Cắt (Ctrl+X)";case "paste":return "Dán (Ctrl+V)";
            case "undo":return "Hoàn tác (Ctrl+Z)";case "redo":return "Làm lại (Ctrl+Y)";
            case "new_folder":return "Tạo thư mục mới (Ctrl+Shift+N)";case "rename":return "Đổi tên (F2)";case "properties":return "Thuộc tính (Alt+Enter)";
            case "address_bar":return "Thanh địa chỉ (Alt+D)";case "parent_folder":return "Lên thư mục cha (Alt+Up)";
            case "nav_back":return "Quay lại thư mục trước (Alt+Left)";case "nav_forward":return "Tiến tới thư mục sau (Alt+Right)";case "refresh":return "Làm mới (F5)";
            case "tts_volume_up":return "Tăng âm lượng TTS";
            case "tts_volume_down":return "Giảm âm lượng TTS";
            case "music_volume_up":return "Tăng âm lượng nhạc";
            case "music_volume_down":return "Giảm âm lượng nhạc";
            case "toggle_display":return "Bật hoặc tắt hiển thị hình ảnh";
            case "create_shortcut":return "Tạo lối tắt";
            case "gesture_diagnostics":
            case "export_diagnostics":return "Nhật ký công cụ";
            case "nvda_accessibility":return "NVDA trợ năng";
            case "help":return "Hướng dẫn cử chỉ";case "restart":return "Khởi động lại NVDA";case "exit":return "Thoát môi trường";
            default:throw new IllegalArgumentException();
        }
    }
}
