package com.winlator.accessibility;

import android.graphics.*;
import android.os.*;
import android.speech.tts.TextToSpeech;
import android.view.*;
import android.widget.FrameLayout;
import com.winlator.R;
import com.winlator.XServerDisplayActivity;
import java.util.*;

public final class NvdaTouchController implements AutoCloseable, NvdaGestureActionDialog.Executor {
    private enum Mode { NORMAL, MENU, KEYBOARD, FUNCTIONS, DIGITS, EXIT, ASSIGNED, NVDA_ACCESSIBILITY, EDIT_CHOICE, EDIT_NUMBER }
    private final XServerDisplayActivity activity;private final NvdaController nvda;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Surface surface;private final NvdaGestureRecognizer gestures;
    private final NvdaTouchDispatcher touchInput;
    private final NvdaWindowTouchInterceptor windowTouch;
    private final NvdaModifierState modifiers=new NvdaModifierState();
    private boolean holdMode,rescueUsed;
    private NvdaGesturePreferences touchSettings=NvdaGesturePreferences.defaults();
    private int pendingComboRemaining;
    private final List<NvdaShortcut> pendingComboSteps=new ArrayList<>();
    private final ArrayDeque<String> menuStack=new ArrayDeque<>(),menuSources=new ArrayDeque<>();
    private TextToSpeech rescueVoice;private boolean closed,active=true,enabled,rescueReady;
    private Mode mode=Mode.NORMAL;
    private NvdaGestureActionDialog manualActions,autoEditor;
    private NvdaEditPromptState.Target editTarget;
    private int editNumber;
    private boolean editSending;
    private final Set<Integer> editKeysDown=new HashSet<>();
    private android.app.AlertDialog shortcutNameDialog;
    private boolean shortcutPending;
    private int selection,a11yPage,voiceGeneration,keySequenceGeneration;
    private static final int A11Y_ROOT=0, A11Y_VOICE=1, A11Y_SETTINGS=2;
    private final NvdaVirtualKeyboard virtualKeyboard=new NvdaVirtualKeyboard();
    private boolean assignedEscapeDown;
    private String pendingRescue,profileData="";
    private String currentGesture="chưa có";
    private String lastMultiGesture="chưa có",lastMultiAction="chưa có";
    private NvdaGestureBindings bindings=new NvdaGestureBindings("");
    private List<String> assignedIds=Collections.emptyList();
    private static final String[] ROOT={"assigned_gestures","navigation","editing","keys","reading","windows_group","tools","exit","close"};
    private static final Map<String,String[]> MENUS=new LinkedHashMap<>();
    static {
        MENUS.put("navigation",new String[]{"up","down","left","right","tab","shift_tab","enter","space","escape","context_menu","home","end","page_up","page_down"});
        MENUS.put("editing",new String[]{"select_all","copy","cut","paste","undo","redo","new_folder","rename","properties","address_bar","parent_folder","nav_back","nav_forward","refresh","key:Ctrl+F","key:Ctrl+S","backspace","delete","permanent_delete"});
        MENUS.put("keys",new String[]{"hold_ctrl","hold_alt","hold_shift","hold_windows","toggle_hold_mode","combo_2_keys","combo_3_keys","cancel_modifiers","function_keys","digit_keys","keyboard","manual_text_input","key:F2","key:F5"});
        MENUS.put("reading",new String[]{"focus","window","read_all","read_status_bar","toggle_browse_mode","read_current_line","read_current_word","read_current_char","inspect_controls","object_next","object_previous","object_activate","nav_current","nav_next","nav_previous","nav_parent","nav_first_child","nav_to_focus","focus_to_nav","nav_activate","dialog_details","repeat_last","copy_last","silence","nvda_menu"});
        MENUS.put("windows_group",new String[]{"windows","files","alt_tab","alt_shift_tab","desktop","win_run","start_menu","close_window"});
        MENUS.put("tools",new String[]{"nvda_accessibility","tts_volume_up","tts_volume_down","music_volume_up","music_volume_down","help","toggle_display","create_shortcut","export_diagnostics","machine_probe","machine_probe_copy","restart","disable"});
    }
    public NvdaTouchController(XServerDisplayActivity activity,NvdaController nvda,FrameLayout root) {
        this.activity=activity;this.nvda=nvda;
        gestures=new NvdaGestureRecognizer(main,activity.getResources().getDisplayMetrics().density,this::gesture);
        gestures.setTapWaitPolicy(this::shouldWaitForMultiTap);
        gestures.setTripleWaitPolicy(fingers->mode==Mode.NORMAL&&bindings.needsTripleWait(fingers));
        gestures.setLiveSwipe(new NvdaGestureRecognizer.LiveSwipe() {
            public boolean start(String dir,boolean hold) {return movement(1,dir,hold,false);}
            public boolean startPair(String dir,boolean hold) {return movement(2,dir,hold,false);}
            public boolean turn(String dir) {return movement(1,dir,true,true);}
            public boolean turnPair(String dir) {return movement(2,dir,true,true);}
            public boolean canPredict(int fingers,String direction) {
                return movementContext()&&bindings.canPredict(fingers,direction);
            }
            public void turnReady(int fingers) {signalTurnReady(fingers);}
            public void refresh(long down,long event) {nvda.refreshSwipe(down,event);}
            public void release() {nvda.endSlide();}
        });
        gestures.setCancelledTapPolicy(this::allowCancelledTap);
        gestures.setTapContext(this::tapContext);
        windowTouch=new NvdaWindowTouchInterceptor(activity.getWindow());
        surface=new Surface();
        touchInput=new NvdaTouchDispatcher(gestures,disallow->{
            windowTouch.request(disallow);
            ViewParent parent=surface.getParent();
            if(parent!=null)parent.requestDisallowInterceptTouchEvent(disallow);
        });surface.setVisibility(View.GONE);surface.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(surface,new FrameLayout.LayoutParams(-1,-1));
        rescueVoice=new TextToSpeech(activity,status->main.post(()->{
            if(closed||status!=TextToSpeech.SUCCESS)return;
            rescueReady=rescueVoice.setLanguage(new Locale("vi","VN"))>=TextToSpeech.LANG_AVAILABLE;
            if(rescueReady&&pendingRescue!=null) {String text=pendingRescue;pendingRescue=null;if(readers.isEmpty())rescue(text);else speakDialog(text);}
        }));
    }
    private final List<NvdaDialogReader> readers=new ArrayList<>();
    private boolean exploring=true,returningToMenu,returningToWindows;
    public void onWindowFocused() {
        if(!returningToMenu&&!returningToWindows)return;
        boolean menu=returningToMenu;
        returningToMenu=returningToWindows=false;
        if(!isEnabled()||!readers.isEmpty()||activity.isFinishing())return;
        if(menu&&mode==Mode.NVDA_ACCESSIBILITY)speakDialog(a11yItemLabel());
        else if(!menu&&mode==Mode.NORMAL)speakDialog(activity.getString(R.string.nvda_touch_return));
    }
    private void dialogDetached(android.app.Dialog dialog) {
        readers.removeIf(entry->entry.owns(dialog));
        if(!readers.isEmpty())return;
        stopDialogSpeech();
        pendingRescue=null;
        returningToMenu=isEnabled()&&mode==Mode.NVDA_ACCESSIBILITY;
        returningToWindows=isEnabled()&&mode==Mode.NORMAL&&(nvda.ownsPanel(dialog)||activity.ownsWindowsAccessibilityPanel(dialog));
        if((returningToMenu||returningToWindows)&&activity.hasWindowFocus())onWindowFocused();
    }
    public void attachDialog(android.app.Dialog dialog) {
        if(closed||dialog.getWindow()==null||dialog.getWindow().getCallback() instanceof NvdaDialogReader)return;
        returningToMenu=returningToWindows=false;
        pendingRescue=null;
        voiceGeneration++;
        NvdaDialogReader reader=new NvdaDialogReader(dialog,this::speakDialog,()->dialogDetached(dialog));
        readers.add(reader);
        reader.setEnabled(active&&!exploring);
    }
    private boolean dialogSpeaking;
    private void stopDialogSpeech() {
        if(!dialogSpeaking)return;
        dialogSpeaking=false;
        pendingRescue=null;
        NvdaAndroidSpeech speech=nvda.speech();
        if(speech!=null)speech.stopDialog();
        if(rescueUsed){rescueUsed=false;rescueVoice.stop();}
    }
    private void speakDialog(String text) {
        if(closed||!active||exploring)return;
        dialogSpeaking=true;
        NvdaAndroidSpeech speech=nvda.speech();
        if(speech!=null&&speech.isReady()) {
            speech.announceDialog(text);
        } else if(rescueReady) {
            rescueUsed=true;
            rescueVoice.speak(text,TextToSpeech.QUEUE_FLUSH,null,"nvda-dialog");
        } else pendingRescue=text;
    }
    public boolean isEnabled() {return enabled&&active&&!closed;}
    public void update(boolean exploration) {
        exploring=exploration;
        if(exploring||!active) {
            returningToMenu=returningToWindows=false;
            stopDialogSpeech();
            pendingRescue=null;
            nvda.discardSpeechFeedback();
        }
        for(NvdaDialogReader reader:new ArrayList<>(readers))reader.setEnabled(active&&!exploration&&!closed);
        boolean next=active&&!exploration&&activity.getPreferences().getBoolean(NvdaController.TOUCH_MODE,true);
        if(next==enabled)return;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("touch.mode","enabled="+next+"; exploration="+exploration+"; active="+active);
        enabled=next;resetEditOverlay();touchInput.cancel();mode=Mode.NORMAL;menuStack.clear();modifiers.clear();clearHoldAndCombo(true);surface.setVisibility(next?View.VISIBLE:View.GONE);
        if(next) {surface.releasePointerCapture();if(readers.isEmpty())announce(activity.getString(R.string.nvda_touch_started));}
        else {voiceGeneration++;pendingRescue=null;rescueVoice.stop();}
    }
    public void setActive(boolean active,boolean exploration) {this.active=active;if(!active){keySequenceGeneration++;closeManualActions();closeShortcutDialog();}update(exploration);if(!active){modifiers.clear();clearHoldAndCombo(true);}}
    private String settingsEpoch="";
    public boolean dispatchTouchEvent(MotionEvent event) {
        if(!readers.isEmpty()&&!exploring&&active&&event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN))return true;
        boolean available=isEnabled()&&activity.hasWindowFocus()&&!activity.isFinishing();
        if(available&&event.getActionMasked()==MotionEvent.ACTION_DOWN) {
            touchSettings=NvdaGesturePreferences.read(activity.getPreferences());
            if(mode==Mode.NVDA_ACCESSIBILITY||mode==Mode.MENU||mode==Mode.ASSIGNED)
                touchSettings=NvdaGesturePreferences.navigation(touchSettings.intervalLevel);
            if(touchSettings.slide)touchSettings=touchSettings.effective(nvda.directGameKeys());
            gestures.setSwipeSettings(touchSettings);
            if(NvdaDiagnosticLog.isEnabled()&&!NvdaDiagnosticLog.currentEpoch().equals(settingsEpoch)) {
                settingsEpoch=NvdaDiagnosticLog.currentEpoch();
                NvdaDiagnosticLog.shared().appendIfCurrent(settingsEpoch,"gesture.initial",
                    touchSettings.diagnostics()+"; direct="+nvda.directGameKeys());
            }
            if(mode==Mode.NORMAL&&event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                if(touchSettings.speed!=NvdaGesturePreferences.STANDARD)surface.requestUnbufferedDispatch(event);
                if((touchSettings.speed==NvdaGesturePreferences.GAME||nvda.directGameKeys())&&!holdMode
                        &&pendingComboRemaining==0&&!modifiers.isHeld()&&!nvda.hasHeldKeys()
                        &&!activity.getXServer().keyboard.getModifiersMask().isSet(CHORD_MODIFIERS))
                    nvda.prepareSwipe(event.getEventTime());
            }
        }
        if(event.getActionMasked()==MotionEvent.ACTION_POINTER_DOWN&&event.getPointerCount()==3)
            nvda.cancelSwipe();
        boolean consumed=touchInput.dispatch(event,available);
        if(!consumed||event.getActionMasked()==MotionEvent.ACTION_UP||event.getActionMasked()==MotionEvent.ACTION_CANCEL)
            nvda.cancelSwipe();
        return consumed;
    }
    public void cancelTouchInput() {nvda.discardSpeechFeedback();nvda.cancelSwipe();touchInput.cancel();if(manualActions==null||!manualActions.isShowing()){modifiers.clear();clearHoldAndCombo(true);}}
    public void openMenu() {openMenu("nút Quay lại");}
    private void openMenu(String source) {
        if(!isEnabled())return;
        stopDialogSpeech();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("touch.menu",source);
        if(NvdaDiagnosticLog.isEnabled()) {if(menuSources.size()==4)menuSources.removeFirst();menuSources.addLast(source);}
        gestures.cancel();modifiers.interruptSequence();mode=Mode.MENU;menuStack.clear();selection=0;
        surface.invalidate();announce("Menu điều khiển. "+item());
    }
    private String[] menuItems() {return menuItems(menuStack.isEmpty()?"":menuStack.peek());}
    static String[] menuItems(String group) {return (group.isEmpty()?ROOT:MENUS.get(group)).clone();}
    static boolean isMenuGroup(String action) {return MENUS.containsKey(action);}
    static String actionLabel(String action) {
        switch(action) {
            case "navigation":return "Điều hướng";case "editing":return "Chỉnh sửa";case "keys":return "Phím";
            case "reading":return "Đọc màn hình";case "windows_group":return "Cửa sổ";case "tools":return "Công cụ";
            case "machine_probe":return "Kiểm tra mã máy Windows";
            case "machine_probe_copy":return "Sao chép báo cáo kiểm tra mã máy";
            case "disable":return "Tắt cử chỉ";case "close":return "Trở lại Windows";
            default:return NvdaGestureBindings.actionLabel(action);
        }
    }
    private String item() {String[] items=menuItems();return actionLabel(items[selection])+". "+(selection+1)+" / "+items.length;}
    private void announce(String text) {announce(text,false);}
    private void announce(String text,boolean manual) {
        int request=++voiceGeneration;boolean speech=nvda.hasSpeech();
        nvda.command("message",text,ok->{if(!closed&&request==voiceGeneration&&(!ok||!speech)) {
            if(manual)android.widget.Toast.makeText(activity,text,android.widget.Toast.LENGTH_SHORT).show();else rescue(text);
        }});
    }
    private void rescue(String text) {if(isEnabled()) {NvdaDiagnosticLog.record("speech.rescue",mode==Mode.KEYBOARD?"[bàn phím chữ]":text);if(rescueReady){rescueUsed=true;rescueVoice.speak(text,TextToSpeech.QUEUE_FLUSH,null,"nvda-rescue");}else pendingRescue=text;}}
    private void command(String action) {command(action,"",false);}
    private void command(String action,String text) {command(action,text,false);}
    private void command(String action,String text,boolean manual) {
        final int ticket=voiceGeneration;
        nvda.command(action,text,ok->{if(!ok&&!closed&&(manual||ticket==voiceGeneration))failure(manual);});
    }
    private long lastFailureNotice,lastBusyNotice;
    private void failure(boolean manual) {
        long now=SystemClock.uptimeMillis();if(now-lastFailureNotice<1500)return;lastFailureNotice=now;
        if(manual)android.widget.Toast.makeText(activity,R.string.nvda_command_failed,android.widget.Toast.LENGTH_SHORT).show();
        else if(isEnabled())rescue(activity.getString(nvda.isStarting()?R.string.nvda_starting:R.string.nvda_command_failed));
    }
    private void key(String value) {key(value,false);}
    private void clearHoldAndCombo(boolean releaseKeys) {
        holdMode=false;pendingComboRemaining=0;pendingComboSteps.clear();
        if(releaseKeys)nvda.releaseHeldKeys();
    }
    private void startCombo(int count,boolean manual) {
        if(pendingComboRemaining>0) {
            pendingComboRemaining=0;pendingComboSteps.clear();
            announce("Đã hủy thao tác nhiều phím.",manual);
            return;
        }
        pendingComboSteps.clear();
        pendingComboRemaining=count;
        announce("Chọn "+count+" phím liên tiếp.",manual);
    }
    static String physicalKeyFor(char ch,boolean withModifier) {
        if(ch>='a'&&ch<='z')return String.valueOf(ch);
        if(ch>='A'&&ch<='Z')return withModifier?String.valueOf(Character.toLowerCase(ch)):"Shift+"+Character.toLowerCase(ch);
        if(ch>='0'&&ch<='9')return String.valueOf(ch);
        switch(ch) {
            case '.':return "period";
            case ',':return "comma";
            case '-':return "minus";
            case '=':return "equal";
            case '/':return "slash";
            case '\\':return "backslash";
            case ';':return "semicolon";
            case '\'':return "apostrophe";
            case '[':return "bracketleft";
            case ']':return "bracketright";
            default:return null;
        }
    }
    private void key(String value,boolean manual) {
        try {
            NvdaShortcut shortcut=modifiers.consume(NvdaShortcut.parse(value));
            if(pendingComboRemaining>0) {
                NvdaShortcut step=shortcut.hold?shortcut.withHold(false):shortcut;
                pendingComboSteps.add(step);
                pendingComboRemaining--;
                if(pendingComboRemaining>0) {
                    announce("Phím "+pendingComboSteps.size()+": "+step.displayWithoutHold()+". Chọn thêm "+pendingComboRemaining+" phím.",manual);
                    return;
                }
                NvdaShortcut combined=NvdaShortcut.sequence(pendingComboSteps);
                pendingComboSteps.clear();
                sendShortcut(combined,manual);
                return;
            }
            if(shortcut.hold||(holdMode&&!shortcut.isSequence())) {
                boolean held=nvda.toggleHoldShortcut(shortcut);
                announce(activity.getString(held?R.string.nvda_modifier_held:R.string.nvda_modifier_released,shortcut.displayWithoutHold()),manual);
                return;
            }
            sendShortcut(shortcut,manual);
        }catch(IllegalArgumentException e) {modifiers.clear();announce(activity.getString(R.string.nvda_gesture_invalid_shortcut),manual);}
    }
    private void sendShortcut(NvdaShortcut shortcut,boolean manual) {
        final int ticket=voiceGeneration;
        nvda.shortcut(shortcut,new NvdaController.CommandResult() {
            public void done(boolean ok) {
                if(!manual&&ticket!=voiceGeneration)return;
                if(!ok&&!closed)failure(manual);
                else if(ok&&!closed&&(manual||isEnabled())&&shortcut.isSingleKeyTap()&&shortcut.modifiers.isEmpty()&&Arrays.asList("control","windows","alt","shift").contains(shortcut.key))announce("Đã nhấn "+shortcut.display()+".",manual);
            }
            public void busy() {
                long now=SystemClock.uptimeMillis();if(closed||(!manual&&ticket!=voiceGeneration)||now-lastBusyNotice<1500)return;lastBusyNotice=now;
                String notice="Đang xử lý thao tác trước. Hãy chờ.";
                if(manual)android.widget.Toast.makeText(activity,notice,android.widget.Toast.LENGTH_SHORT).show();else rescue(notice);
            }
        },manual?-1:gestures.downMs(),manual?-1:gestures.eventMs());
    }
    public void showAssignedGestures() {
        if(closed||!active||activity.isFinishing())return;
        if(isEnabled()&&readers.isEmpty()) {nvda.dismissForTouch();openAssigned();return;}
        closeManualActions();manualActions=new NvdaGestureActionDialog(activity,this);manualActions.showAssigned();
    }
    @Override public NvdaGestureBindings assignedBindings() {syncBindings();return bindings;}
    @Override public void performAssigned(String id,String expectedAction,NvdaGestureActionDialog.Presentation presentation) {
        if(closed||!active||activity.isFinishing())return;
        syncBindings();
        String action=bindings.action(id);
        if(!action.equals(expectedAction)||"none".equals(action)) {
            android.widget.Toast.makeText(activity,R.string.nvda_gesture_profile_changed,android.widget.Toast.LENGTH_SHORT).show();return;
        }
        nvda.discardSpeechFeedback();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("assigned.execute","source=manual; gesture="+id);
        performManual(action,presentation);
    }
    public void showManualActions() {NvdaDiagnosticLog.record("ui.manual","Mở Thao tác cử chỉ");closeManualActions();manualActions=new NvdaGestureActionDialog(activity,this);manualActions.show();}
    public boolean showEditChoice(long root,long hwnd,long pid,boolean password) {
        if(!isEnabled()||!activity.hasWindowFocus()||activity.isFinishing()||mode!=Mode.NORMAL
                ||(manualActions!=null&&manualActions.isShowing())||shortcutPending
                ||(shortcutNameDialog!=null&&shortcutNameDialog.isShowing()))return false;
        touchInput.cancel();modifiers.clear();
        editTarget=new NvdaEditPromptState.Target(root,hwnd,pid,password);
        editNumber=0;editSending=false;selection=0;mode=Mode.EDIT_CHOICE;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.choice","hwnd="+hwnd);
        surface.invalidate();announce("Chọn phương thức nhập liệu. "+editLabel());
        return true;
    }
    private boolean editOverlayActive() {return mode==Mode.EDIT_CHOICE||mode==Mode.EDIT_NUMBER;}
    private String editLabel() {return selection==0?"Nhập thủ công":"Nhập số nhanh";}
    private void resetEditOverlay() {
        if(editOverlayActive()) {touchInput.cancel();normal(false);}
        editTarget=null;editSending=false;
    }
    public boolean closeEditOverlay() {
        if(!editOverlayActive())return false;
        if(editSending)return true;
        touchInput.cancel();
        if(mode==Mode.EDIT_NUMBER) {
            mode=Mode.EDIT_CHOICE;selection=1;surface.invalidate();announce(editLabel());
        }else {
            nvda.cancelEditChoice(editTarget);resetEditOverlay();announce("Đã hủy nhập liệu.");
        }
        return true;
    }
    private void editControl(String key) {
        if(!editOverlayActive()||editSending)return;
        if("escape".equals(key)) {closeEditOverlay();return;}
        if(mode==Mode.EDIT_CHOICE) {
            if(Arrays.asList("up","down","left","right").contains(key)) {
                selection=1-selection;surface.invalidate();announce(editLabel());
            }else if("enter".equals(key)) {
                if(selection==0) {
                    NvdaEditPromptState.Target target=editTarget;resetEditOverlay();
                    if(!nvda.chooseManualEdit(target))announce("Ô nhập liệu đã thay đổi.");
                }else {mode=Mode.EDIT_NUMBER;editNumber=0;surface.invalidate();announce("0");}
            }else if("tap".equals(key))announce(editLabel());
            return;
        }
        if("enter".equals(key)) {
            final NvdaEditPromptState.Target target=editTarget;
            editSending=true;
            nvda.sendQuickEdit(target,editNumber,ok->{
                if(!target.equals(editTarget)||mode!=Mode.EDIT_NUMBER)return;
                editSending=false;
                if(ok)resetEditOverlay();
                else announce("Chưa xác nhận gửi số. Kiểm tra ô nhập liệu.");
            });
            return;
        }
        editNumber=NvdaQuickNumber.adjust(editNumber,key);
        if(Arrays.asList("up","down","left","right","tap").contains(key)) {
            surface.invalidate();announce(Integer.toString(editNumber));
        }
    }
    public boolean dispatchEditKey(KeyEvent event) {
        int code=event.getKeyCode();
        if(event.getAction()==KeyEvent.ACTION_UP&&editKeysDown.remove(code))return true;
        if(event.getAction()!=KeyEvent.ACTION_DOWN||!editOverlayActive()||!isEnabled())return false;
        if(code==KeyEvent.KEYCODE_VOLUME_UP||code==KeyEvent.KEYCODE_VOLUME_DOWN||code==KeyEvent.KEYCODE_POWER||code==KeyEvent.KEYCODE_BACK)return false;
        editKeysDown.add(code);
        switch(code) {
            case KeyEvent.KEYCODE_DPAD_UP:editControl("up");break;
            case KeyEvent.KEYCODE_DPAD_DOWN:editControl("down");break;
            case KeyEvent.KEYCODE_DPAD_LEFT:editControl("left");break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:editControl("right");break;
            case KeyEvent.KEYCODE_ENTER:case KeyEvent.KEYCODE_NUMPAD_ENTER:case KeyEvent.KEYCODE_DPAD_CENTER:
                if(event.getRepeatCount()==0)editControl("enter");break;
            case KeyEvent.KEYCODE_ESCAPE:if(event.getRepeatCount()==0)editControl("escape");break;
            default:break;
        }
        return true;
    }
    public boolean showAutoTextInput(long root,long hwnd,long pid,boolean password) {
        if(closed||!active||activity.isFinishing()||!activity.hasWindowFocus()
                ||(!activity.isGuestTouchExplorationEnabled()&&!isEnabled())
                ||(manualActions!=null&&manualActions.isShowing()))return false;
        if(autoEditor!=null&&autoEditor.isShowing())return false;
        closeAutoTextInput();
        modifiers.clear();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.auto_edit","hwnd="+hwnd+"; password="+password+"; exploration=true");
        autoEditor=new NvdaGestureActionDialog(activity,this);
        try {
            boolean shown=autoEditor.showTextInput(password,(value,enter,finished)->
                nvda.sendAutoEdit(root,hwnd,pid,password,value,enter,finished));
            if(!shown)closeAutoTextInput();
            return shown;
        }catch(RuntimeException error) {
            NvdaDiagnosticLog.error("ui.edit.open.failed",error);closeAutoTextInput();return false;
        }
    }
    public void closeAutoTextInput() {
        resetEditOverlay();
        if(autoEditor!=null) {autoEditor.close();autoEditor=null;}
    }
    private void closeManualActions() {closeAutoTextInput();if(manualActions!=null)manualActions.close();manualActions=null;}
    @Override public void returnToWindows() {closeManualActions();nvda.dismissForTouch();}
    @Override public void performManual(String action,NvdaGestureActionDialog.Presentation presentation) {
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.manual.action",action.startsWith("key:")?NvdaDiagnosticLog.shortcut(action.substring(4)):action);
        if(!action.startsWith("hold_"))modifiers.interruptSequence();
        switch(action) {
            case "nvda_accessibility":nvda.show();return;
            case "menu":presentation.menu();return;
            case "assigned_gestures":presentation.assignedGestures();return;
            case "keyboard":case "manual_text_input":presentation.keyboard();return;
            case "function_keys":presentation.keys(true);return;
            case "digit_keys":presentation.keys(false);return;
            case "exit":modifiers.clear();presentation.confirmExit(activity::exitFromNvdaTouch);return;
            default:perform(action,true);
        }
    }
    @Override public boolean sendManualShortcut(String value) {
        try {NvdaShortcut.parse(value);}catch(IllegalArgumentException e) {return false;}
        key(value,true);return true;
    }
    @Override public boolean sendManualText(String text) {
        if(text.isEmpty()||text.length()>256)return false;
        if(modifiers.isHeld()) {
            if(text.length()!=1||text.charAt(0)>127)return false;
            return sendManualShortcut(text);
        }
        command("text",text,true);return true;
    }
    @Override public boolean sendManualTextAndEnter(String text) {
        command("text_enter",text==null?"":text,true);return true;
    }
    static final int MANUAL_KEY_SEQUENCE_DELAY_MS=500;
    private static final int MANUAL_KEY_SEQUENCE_BUSY_RETRY_MS=100;

    @Override public boolean sendManualKeySequence(String text) {
        return sendManualKeySequence(text,false);
    }
    @Override public boolean sendManualKeySequence(String text,boolean revealInDiagnostics) {
        List<NvdaShortcut> steps=parsePhysicalKeySequence(text);
        if(steps==null||steps.isEmpty())return false;
        modifiers.clear();
        int seqGen=++keySequenceGeneration;
        // Keep the global input redaction intact. Only an explicitly opted-in
        // manual sequence may reveal key names, and only in this diagnostic epoch.
        String trace=NvdaDiagnosticLog.activeEpoch();
        boolean reveal=revealInDiagnostics&&trace!=null;
        StringBuilder details=new StringBuilder("sequence=").append(seqGen)
            .append("; total=").append(steps.size())
            .append("; interKeyDelayMs=").append(MANUAL_KEY_SEQUENCE_DELAY_MS)
            .append("; reveal=").append(reveal);
        if(reveal) {
            details.append("; planned=");
            for(int i=0;i<steps.size();i++) {
                if(i>0)details.append(' ');
                details.append(steps.get(i).canonical());
            }
        }
        traceKeySequence(trace,"keys.sequence.start",details.toString());
        main.postDelayed(()->sendKeySequenceStep(seqGen,steps,0,0,trace,reveal),180);
        return true;
    }
    private static void traceKeySequence(String epoch,String category,String details) {
        if(epoch!=null)NvdaDiagnosticLog.shared().appendIfCurrent(epoch,category,details);
    }
    private void sendKeySequenceStep(int seqGen,List<NvdaShortcut> steps,int index,int retries,
                                     String trace,boolean reveal) {
        if(closed||!active||seqGen!=keySequenceGeneration||index>=steps.size())return;
        NvdaShortcut step=steps.get(index);
        String details="sequence="+seqGen+"; index="+(index+1)+"/"+steps.size()
            +"; attempt="+(retries+1)+"; key="+(reveal?step.canonical():"[đã che]");
        traceKeySequence(trace,"keys.sequence.step",details);
        nvda.shortcut(step,new NvdaController.CommandResult() {
            public void done(boolean ok) {
                if(closed||!active||seqGen!=keySequenceGeneration)return;
                // The callback acknowledges delivery/routing, not game acceptance.
                traceKeySequence(trace,"keys.sequence.result",details+"; callbackOk="+ok);
                if(!ok) {
                    traceKeySequence(trace,"keys.sequence.end","sequence="+seqGen
                        +"; status=failed; callbackOkCount="+index+"; total="+steps.size());
                    announce("Đã dừng gửi chuỗi phím.",true);return;
                }
                if(index+1<steps.size()) {
                    main.postDelayed(()->sendKeySequenceStep(seqGen,steps,index+1,0,trace,reveal),
                        MANUAL_KEY_SEQUENCE_DELAY_MS);
                }else{
                    traceKeySequence(trace,"keys.sequence.end","sequence="+seqGen
                        +"; status=completed; callbackOkCount="+steps.size()+"; total="+steps.size()
                        +"; applicationAcceptance=unconfirmed");
                }
            }
            public void busy() {
                if(closed||!active||seqGen!=keySequenceGeneration)return;
                traceKeySequence(trace,"keys.sequence.result",details+"; status=busy");
                if(retries<8)main.postDelayed(()->sendKeySequenceStep(seqGen,steps,index,retries+1,trace,reveal),
                    MANUAL_KEY_SEQUENCE_BUSY_RETRY_MS);
                else{
                    traceKeySequence(trace,"keys.sequence.end","sequence="+seqGen
                        +"; status=busy_timeout; callbackOkCount="+index+"; total="+steps.size());
                    announce("Đã dừng gửi chuỗi phím.",true);
                }
            }
        });
    }
    static List<NvdaShortcut> parsePhysicalKeySequence(String text) {
        if(text==null||text.isEmpty()||text.length()>256)return null;
        List<NvdaShortcut> steps=new ArrayList<>(text.length());
        for(int i=0;i<text.length();i++) {
            char ch=text.charAt(i);
            if(ch=='\r')continue;
            String spec=physicalKeyForSequence(ch);
            if(spec==null)return null;
            steps.add(NvdaShortcut.parse(spec));
        }
        return steps.isEmpty()?null:steps;
    }
    private static String physicalKeyForSequence(char ch) {
        String base=physicalKeyFor(ch,false);
        if(base!=null)return base;
        switch(ch) {
            case ' ':return "space";
            case '\n':return "enter";
            case '\t':return "tab";
            case '!':return "Shift+1";
            case '@':return "Shift+2";
            case '#':return "Shift+3";
            case '$':return "Shift+4";
            case '%':return "Shift+5";
            case '^':return "Shift+6";
            case '&':return "Shift+7";
            case '*':return "Shift+8";
            case '(':return "Shift+9";
            case ')':return "Shift+0";
            case '_':return "Shift+minus";
            case '+':return "Shift+equal";
            case '{':return "Shift+bracketleft";
            case '}':return "Shift+bracketright";
            case '|':return "Shift+backslash";
            case ':':return "Shift+semicolon";
            case '"':return "Shift+apostrophe";
            case '<':return "Shift+comma";
            case '>':return "Shift+period";
            case '?':return "Shift+slash";
            default:return null;
        }
    }
    private void openManualTextInput() {
        if(closed||!active||activity.isFinishing()||!activity.hasWindowFocus())return;
        closeAutoTextInput();
        modifiers.clear();
        autoEditor=new NvdaGestureActionDialog(activity,this);
        autoEditor.showTextInput(false);
    }
    @Override public void clearManualModifiers() {modifiers.clear();}
    private void normal(boolean keepModifiers) {mode=Mode.NORMAL;menuStack.clear();if(!keepModifiers)modifiers.clear();surface.invalidate();}
    private void leaveOverlay() {
        boolean held=modifiers.isHeld();normal(false);announce(activity.getString(R.string.nvda_touch_return)+(held?". Đã nhả các phím.":""));
    }
    private void syncBindings() {
        String profile=activity.getContainer().getExtra(NvdaGestureBindings.EXTRA);
        if(!profile.equals(profileData)) {profileData=profile;bindings=new NvdaGestureBindings(profile);}
    }
    private boolean shouldWaitForMultiTap(int fingers) {
        if(mode!=Mode.NORMAL)return true;
        syncBindings();
        return bindings.needsMultiTapWait(fingers);
    }
    private Object tapContext() {
        if(!isEnabled()||!activity.hasWindowFocus()||activity.isFinishing()||activity.getXServer()==null)return null;
        syncBindings();

        return Arrays.asList(mode,activity.getXServer().windowManager.getFocusedWindow(),profileData,
                modifiers.snapshot(),NvdaGesturePreferences.allowRiskyRecovery(activity.getPreferences()));
    }
    private boolean allowCancelledTap(int fingers,String kind) {
        if(tapContext()==null||mode!=Mode.NORMAL||activity.getXServer().windowManager.getFocusedWindow()==null)return false;
        String action=bindings.action(NvdaGestureBindings.id(fingers,kind));
        String shortcut=NvdaGestureBindings.shortcutFor(action);
        NvdaShortcut effective=shortcut==null?null:modifiers.preview(NvdaShortcut.parse(shortcut));
        boolean allowed=bindings.allowCancelledTap(fingers,kind,effective,
                NvdaGesturePreferences.allowRiskyRecovery(activity.getPreferences()));
        if(!allowed)rescue(activity.getString(R.string.nvda_cancelled_risky_notice));
        return allowed;
    }
    private static final int CHORD_MODIFIERS=1|4|8|64;
    private boolean deferMovement(int fingers,String reason) {
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.deferred",
                "fingers="+fingers+"; reason="+reason+"; downToMoveMs="+(gestures.eventMs()-gestures.downMs()));
        return false;
    }
    private void signalTurnReady(int fingers) {
        if(!movementContext())return;
        for(String dir:new String[]{"left","right","up","down"})if(bindings.reservedTurn(fingers,dir)) {
            surface.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            return;
        }
    }
    private boolean movementContext() {
        return mode==Mode.NORMAL&&!holdMode&&pendingComboRemaining==0&&!modifiers.isHeld()&&!nvda.hasHeldKeys()
                &&!activity.getXServer().keyboard.getModifiersMask().isSet(CHORD_MODIFIERS)
                &&activity.getXServer().windowManager.getFocusedWindow()!=null;
    }
    private boolean movement(int fingers,String direction,boolean hold,boolean turn) {
        if(!movementContext())return deferMovement(fingers,"context");
        boolean direct=nvda.directGameKeys();
        String key=bindings.liveMovement(fingers,direction,touchSettings,direct,touchSettings.quickMode());
        if(key==null) {
            if(!turn&&NvdaDiagnosticLog.isEnabled())deferMovement(fingers,hold&&!direct?"slideRequiresDirect":
                !touchSettings.quickMode()&&bindings.reservedTurn(fingers,direction)?"reservedTurn":"binding");
            return false;
        }
        if(hold&&!nvda.slide(key,turn,gestures.downMs(),gestures.eventMs()))return false;
        if(!turn) {
            beginGesture(fingers,direction);
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.early",
                "fingers="+fingers+"; direct="+direct+"; hold="+hold+"; quickSwipe="+touchSettings.quickMode()+"; downToMoveMs="+(gestures.eventMs()-gestures.downMs()));
            if(!hold)sendShortcut(NvdaShortcut.parse(key),false);
        }
        if(hold) {
            if(turn)nvda.discardSpeechFeedback();
            nvda.slideFeedback(key,gestures.downMs());
        }
        return true;
    }
    private void beginGesture(int fingers,String kind) {
        stopDialogSpeech();
        voiceGeneration++;pendingRescue=null;
        if(rescueUsed) {rescueUsed=false;rescueVoice.stop();}
        nvda.discardSpeechFeedback();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recognized","fingers="+fingers+"; kind="+kind+"; mode="+mode);
        if(!nvda.directGameKeys()&&!(kind.startsWith("up")||kind.startsWith("down")||kind.startsWith("left")||kind.startsWith("right")))
            nvda.cancelSwipe();
        currentGesture=NvdaGestureBindings.id(fingers,kind);
    }
    private void gesture(int fingers,String kind) {
        if(!isEnabled())return;
        beginGesture(fingers,kind);
        if(mode!=Mode.NORMAL) {overlay(fingers,kind);return;}
        syncBindings();
        String id=NvdaGestureBindings.id(fingers,kind),action=bindings.action(id);
        if(NvdaDiagnosticLog.isEnabled()&&fingers>=3) {lastMultiGesture=id;lastMultiAction=action.startsWith("key:")?"tổ hợp tùy chỉnh":action;}
        perform(action);
    }
    private void perform(String action) {perform(action,false);}
    private void perform(String action,boolean manual) {
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("action", "source="+(manual?"manual":"gesture")+"; mode="+mode+"; action="+(action.startsWith("key:")?NvdaDiagnosticLog.shortcut(action.substring(4)):action));
        if(action.startsWith("hold_")) {
            String modifier=action.substring(5);if(modifier.equals("ctrl"))modifier="control";
            NvdaModifierState.Effect effect=modifiers.toggle(modifier,SystemClock.uptimeMillis());
            String name=modifier.equals("control")?"Ctrl":modifier.equals("windows")?"Windows":modifier.equals("shift")?"Shift":"Alt";
            if(effect==NvdaModifierState.Effect.PRESS_ONCE) {modifiers.clear();key(modifier,manual);}
            else announce(activity.getString(effect==NvdaModifierState.Effect.HELD?R.string.nvda_modifier_held:R.string.nvda_modifier_released,name),manual);
            return;
        }
        modifiers.interruptSequence();
        String shortcut=NvdaGestureBindings.shortcutFor(action);
        if(shortcut!=null) {key(shortcut,manual);return;}
        switch(action) {
            case "none":announce(activity.getString(R.string.nvda_gesture_no_command),manual);return;
            case "menu":openMenu("phép gán "+currentGesture);return;
            case "assigned_gestures":openAssigned();return;
            case "toggle_hold_mode": {
                holdMode=!holdMode;
                if(!holdMode) {
                    int released=nvda.releaseHeldKeys();
                    announce(released>0?"Đã tắt chế độ nhấn giữ phím. Đã nhả các phím.":"Đã tắt chế độ nhấn giữ phím.",manual);
                }else announce("Đã bật chế độ nhấn giữ phím.",manual);
                return;
            }
            case "combo_2_keys":startCombo(2,manual);return;
            case "combo_3_keys":startCombo(3,manual);return;
            case "cancel_modifiers":modifiers.clear();clearHoldAndCombo(true);announce(activity.getString(R.string.nvda_modifiers_cleared),manual);return;
            case "keyboard":mode=Mode.KEYBOARD;virtualKeyboard.reset();speakKeyboard(virtualKeyboard.announceCurrent());return;
            case "manual_text_input":openManualTextInput();return;
            case "function_keys":case "digit_keys":mode=action.equals("function_keys")?Mode.FUNCTIONS:Mode.DIGITS;selection=0;surface.invalidate();announce(selectedKey());return;
            case "create_shortcut":createShortcut(manual);return;
            case "gesture_diagnostics":
            case "export_diagnostics":exportDiagnostics();return;
            case "nvda_accessibility":openNvdaAccessibility();return;
            case "machine_probe":normal(false);announce("Đang kiểm tra thông tin Windows.",manual);activity.getMachineProbe().start(text->announce(text,manual));return;
            case "machine_probe_copy":announce(activity.getMachineProbe().copy(),manual);return;
            case "copy_last": {
                int ticket=voiceGeneration;
                nvda.copyRecentSpeech(ok->{if(!ok&&(manual||(isEnabled()&&ticket==voiceGeneration)))announce(activity.getString(R.string.nvda_no_recent_speech),manual);});
                return;
            }
            case "exit":modifiers.clear();clearHoldAndCombo(true);mode=Mode.EXIT;surface.invalidate();announce(activity.getString(R.string.nvda_exit_confirm));return;
            case "restart":modifiers.clear();clearHoldAndCombo(true);nvda.restart();announce(activity.getString(R.string.nvda_starting),manual);return;
            case "help":announce(activity.getString(R.string.nvda_touch_help),manual);return;
            case "tts_volume_up":announce("Âm lượng TTS "+nvda.adjustTtsVolume(10)+"%",manual);return;
            case "tts_volume_down":announce("Âm lượng TTS "+nvda.adjustTtsVolume(-10)+"%",manual);return;
            case "music_volume_up":announce(adjustMusicVolume(1),manual);return;
            case "music_volume_down":announce(adjustMusicVolume(-1),manual);return;
            case "toggle_display":announce(activity.toggleGuestDisplay(),manual);return;
            case "disable":
                modifiers.clear();clearHoldAndCombo(true);announce(activity.getString(R.string.nvda_touch_disabled),manual);
                activity.getPreferences().edit().putBoolean(NvdaController.TOUCH_MODE,false).apply();main.postDelayed(activity::updateNvdaTouchMode,1800);return;
            default:command(action,"",manual);
        }
    }
    private String adjustMusicVolume(int direction) {
        android.media.AudioManager audio = (android.media.AudioManager) activity.getSystemService(android.content.Context.AUDIO_SERVICE);
        if (audio == null) return "Không điều chỉnh được âm lượng nhạc";
        int stream = android.media.AudioManager.STREAM_MUSIC;
        int max = audio.getStreamMaxVolume(stream);
        if (max <= 0) return "Âm lượng nhạc 0%";
        int current = audio.getStreamVolume(stream);
        int step = Math.max(1, (int) Math.round(max * 0.1));
        int next = Math.max(0, Math.min(max, current + (direction > 0 ? step : -step)));
        audio.setStreamVolume(stream, next, 0);
        int percent = Math.round((next * 100f) / max);
        return "Âm lượng nhạc " + percent + "%";
    }
    private void createShortcut(boolean manual) {
        if(shortcutPending||(shortcutNameDialog!=null&&shortcutNameDialog.isShowing()))return;
        normal(false);
        shortcutPending=true;
        nvda.getShortcutTarget(path->{
            shortcutPending=false;
            if(closed||!active||activity.isFinishing())return;
            if(path==null||!com.winlator.container.ShortcutCreator.isAvailable(activity.getContainer(),path)) {
                announce("Không tìm thấy tệp EXE hợp lệ. Hãy chọn một tệp EXE trong trình quản lý tệp Windows hoặc mở chương trình cần tạo lối tắt.",manual);
                return;
            }
            android.widget.EditText input=new android.widget.EditText(activity);
            input.setId(android.R.id.edit);input.setSingleLine(true);
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
            input.setHint("Tên lối tắt");input.setText(com.winlator.container.ShortcutCreator.suggestedName(path));
            input.selectAll();
            android.widget.FrameLayout box=new android.widget.FrameLayout(activity);
            int pad=Math.round(20*activity.getResources().getDisplayMetrics().density);
            box.setPadding(pad,0,pad,0);box.addView(input,new android.widget.FrameLayout.LayoutParams(-1,-2));
            android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(activity)
                .setTitle("Tạo lối tắt").setView(box).setPositiveButton("Tạo",null)
                .setNegativeButton(android.R.string.cancel,null).create();
            shortcutNameDialog=dialog;
            dialog.setOnDismissListener(d->{if(shortcutNameDialog==dialog)shortcutNameDialog=null;});
            dialog.setOnShowListener(d->{
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                    com.winlator.container.ShortcutCreator.Result result=
                        com.winlator.container.ShortcutCreator.create(activity.getContainer(),path,input.getText().toString());
                    if(result==com.winlator.container.ShortcutCreator.Result.CREATED) {
                        dialog.dismiss();announce("Đã tạo lối tắt. Bạn có thể mở trong mục Lối tắt.",true);
                    }else {
                        String error=result==com.winlator.container.ShortcutCreator.Result.EXISTS?"Tên lối tắt đã tồn tại.":
                            result==com.winlator.container.ShortcutCreator.Result.INVALID_NAME?"Tên không hợp lệ.":
                            "Không thể tạo lối tắt. Hãy kiểm tra tệp chương trình.";
                        input.setError(error);input.requestFocus();AccessibilitySupport.focusDialog(input);
                    }
                });
            });
            if(dialog.getWindow()!=null&&exploring)dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            NvdaDialogReader.show(activity,dialog);input.requestFocus();input.selectAll();AccessibilitySupport.focusDialog(input);
        });
    }
    private void closeShortcutDialog() {
        shortcutPending=false;
        if(shortcutNameDialog!=null){shortcutNameDialog.dismiss();shortcutNameDialog=null;}
    }

    public boolean closeAssignedOverlay() {
        if(mode!=Mode.ASSIGNED||!isEnabled())return false;
        touchInput.cancel();
        voiceGeneration++;pendingRescue=null;
        if(rescueUsed) {rescueUsed=false;rescueVoice.stop();}
        nvda.discardSpeechFeedback();
        NvdaDiagnosticLog.record("assigned.close","local");
        leaveOverlay();
        return true;
    }
    public boolean dispatchAssignedEscape(KeyEvent event) {
        if(event.getKeyCode()!=KeyEvent.KEYCODE_ESCAPE)return false;
        if(event.getAction()==KeyEvent.ACTION_DOWN) {
            if(event.getRepeatCount()==0)assignedEscapeDown=mode!=Mode.NORMAL&&isEnabled();
            if(!assignedEscapeDown)return false;
            if(event.getRepeatCount()==0) {
                if(mode==Mode.ASSIGNED)closeAssignedOverlay();
                else if(editOverlayActive())editControl("escape");
                else if(mode==Mode.MENU&&!menuStack.isEmpty()) {menuStack.pop();selection=0;surface.invalidate();announce(item());}
                else if(mode==Mode.NVDA_ACCESSIBILITY&&a11yPage!=A11Y_ROOT) {a11yPage=A11Y_ROOT;selection=0;surface.invalidate();announce("NVDA trợ năng. "+a11yItemLabel());}
                else leaveOverlay();
            }
            return true;
        }
        if(event.getAction()==KeyEvent.ACTION_UP&&assignedEscapeDown) {
            assignedEscapeDown=false;return true;
        }
        return false;
    }
    static boolean assignedExitGesture(NvdaGestureBindings bindings,int fingers,String kind) {

        if(fingers==3&&kind.equals("left"))return true;
        if(fingers==3&&kind.equals("tap"))return false;
        if(fingers==1&&Arrays.asList("up","down","left","right","tap","double").contains(kind))return false;
        return NvdaGestureBindings.isEscapeAction(bindings.action(NvdaGestureBindings.id(fingers,kind)));
    }
    private void openAssigned() {
        if(!isEnabled())return;
        syncBindings();assignedIds=bindings.assignedGestures();
        gestures.cancel();menuStack.clear();mode=Mode.ASSIGNED;selection=0;
        surface.invalidate();announce(assignedIds.isEmpty()?activity.getString(R.string.nvda_assigned_empty)+". "+assignedItem():assignedItem());
    }
    private String assignedItem() {
        return selection==assignedIds.size()?actionLabel("close"):bindings.entryLabel(assignedIds.get(selection));
    }
    private void assignedOverlay(int fingers,String kind) {
        String oldProfile=profileData;syncBindings();
        if(!oldProfile.equals(profileData)) {
            assignedIds=bindings.assignedGestures();selection=0;surface.invalidate();announce(assignedItem());return;
        }
        if(assignedExitGesture(bindings,fingers,kind)) {closeAssignedOverlay();return;}
        if(fingers!=1)return;
        if(kind.equals("tap")) {announce(assignedItem());return;}
        if(Arrays.asList("up","down","left","right").contains(kind)) {
            selection=Math.floorMod(selection+(kind.equals("down")||kind.equals("right")?1:-1),assignedIds.size()+1);
            surface.invalidate();announce(assignedItem());return;
        }
        if(!kind.equals("double"))return;
        if(selection==assignedIds.size()) {closeAssignedOverlay();return;}
        String id=assignedIds.get(selection),action=bindings.action(id);
        if(NvdaGestureBindings.isEscapeAction(action)) {closeAssignedOverlay();return;}
        if("none".equals(action))return;
        if("assigned_gestures".equals(action)) {announce(assignedItem());return;}
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("assigned.execute","source=gesture; gesture="+id);
        currentGesture=id;

        if(Arrays.asList("menu","keyboard","manual_text_input","function_keys","digit_keys","exit","create_shortcut","nvda_accessibility").contains(action))normal(true);
        perform(action);
    }
    private String selectedKey() {return mode==Mode.FUNCTIONS?"F"+(selection+1):String.valueOf(selection);}
    private void overlay(int fingers,String kind) {
        if(editOverlayActive()) {
            syncBindings();
            if(assignedExitGesture(bindings,fingers,kind))editControl("escape");
            else if(fingers==1)editControl(kind.equals("double")?"enter":kind);
            return;
        }
        if(mode==Mode.KEYBOARD) {keyboardOverlay(fingers,kind);return;}
        if(mode==Mode.NVDA_ACCESSIBILITY) {nvdaAccessibilityOverlay(fingers,kind);return;}
        if(fingers==3&&kind.equals("tap")) {openMenu("chạm ba ngón trong bảng");return;}
        syncBindings();
        boolean escape=assignedExitGesture(bindings,fingers,kind);
        if(escape) {
            if(closeAssignedOverlay())return;
            if(mode==Mode.MENU&&!menuStack.isEmpty()) {menuStack.pop();selection=0;surface.invalidate();announce(item());}
            else {leaveOverlay();}
            return;
        }
        if(mode==Mode.ASSIGNED) {assignedOverlay(fingers,kind);return;}
        if(mode==Mode.EXIT) {if(fingers==1&&kind.equals("double"))activity.exitFromNvdaTouch();else announce(activity.getString(R.string.nvda_exit_confirm));return;}
        if(fingers==1&&(kind.equals("up")||kind.equals("down")||kind.equals("left")||kind.equals("right"))) {
            int count=mode==Mode.MENU?menuItems().length:mode==Mode.FUNCTIONS?12:10;
            selection=Math.floorMod(selection+(kind.equals("down")||kind.equals("right")?1:-1),count);
            surface.invalidate();announce(mode==Mode.MENU?item():selectedKey());
        }else if(fingers==1&&kind.equals("double")) {
            if(mode==Mode.MENU) {
                String action=menuItems()[selection];
                if(MENUS.containsKey(action)) {menuStack.push(action);selection=0;surface.invalidate();announce(item());}
                else if(action.equals("close")) {leaveOverlay();}
                else {normal(true);perform(action);}
            }else {String value=selectedKey();normal(true);key(value);}
        }else if(fingers==1&&kind.equals("tap"))announce(mode==Mode.MENU?item():selectedKey());
    }
    private String diagnosticDetails() {
        android.view.accessibility.AccessibilityManager accessibility=(android.view.accessibility.AccessibilityManager)activity.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE);
        String details="Cử chỉ đang bật: "+isEnabled()+"; khám phá bằng chạm: "+(accessibility!=null&&accessibility.isTouchExplorationEnabled())
            +"\nĐộ nhạy cử chỉ: "+NvdaGesturePreferences.read(activity.getPreferences()).diagnostics()
            +"\nCử chỉ nhiều ngón gần nhất: "+lastMultiGesture+"; phép gán: "+lastMultiAction
            +"\nNguồn mở menu: "+(menuSources.isEmpty()?"chưa mở":String.join(" -> ",menuSources))+"\n"+touchInput.diagnostics()+"\n"+windowTouch.diagnostics()+"\n"+gestures.diagnostics();
        return details;
    }
    private void resetTouchDiagnostics() {
        menuSources.clear();lastMultiGesture=lastMultiAction="chưa có";
        settingsEpoch="";touchInput.clearDiagnostics();windowTouch.clearDiagnostics();gestures.clearDiagnostics();
    }
    public void exportDiagnostics() {
        android.widget.LinearLayout box=new android.widget.LinearLayout(activity);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad=(int)(16*activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad,pad,pad,pad);
        android.widget.Switch enabled=new android.widget.Switch(activity);
        enabled.setText(R.string.tool_diagnostics_enabled);
        enabled.setChecked(NvdaDiagnosticLog.isEnabled());
        box.addView(enabled,new android.widget.LinearLayout.LayoutParams(-1,-2));
        android.widget.Button clear=new android.widget.Button(activity);
        clear.setText(R.string.tool_diagnostics_clear);box.addView(clear,new android.widget.LinearLayout.LayoutParams(-1,-2));
        android.widget.Button export=new android.widget.Button(activity);
        export.setText(R.string.tool_diagnostics_export);box.addView(export,new android.widget.LinearLayout.LayoutParams(-1,-2));
        View previousFocus=AccessibilitySupport.captureFocus(activity);
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.nvda_export_log).setView(box).create();
        java.util.function.Consumer<Boolean> controlsAvailable=available->{
            enabled.setEnabled(available);
            clear.setEnabled(available&&NvdaDiagnosticLog.isEnabled());
            export.setEnabled(available&&NvdaDiagnosticLog.isEnabled());
        };
        java.util.function.Consumer<Boolean> policyResult=ok->{
            if(!dialog.isShowing())return;
            enabled.setChecked(NvdaDiagnosticLog.isEnabled());
            controlsAvailable.accept(true);
            if(!ok) {
                android.widget.Toast.makeText(activity,R.string.tool_diagnostics_policy_failed,android.widget.Toast.LENGTH_LONG).show();
                if(dialog.getWindow().getDecorView().hasWindowFocus())speakDialog(activity.getString(R.string.tool_diagnostics_policy_failed));
            }
        };
        controlsAvailable.accept(true);
        enabled.setOnCheckedChangeListener((v,checked)->{
            if(checked==NvdaDiagnosticLog.isEnabled()&&enabled.isEnabled())return;
            if(!enabled.isEnabled())return;
            controlsAvailable.accept(false);
            resetTouchDiagnostics();
            nvda.setDiagnosticsEnabled(checked,ok->{
                policyResult.accept(ok);
                if(ok&&dialog.isShowing()&&dialog.getWindow().getDecorView().hasWindowFocus())
                    speakDialog(enabled.isChecked()?"Đã bật nhật ký":"Đã tắt nhật ký");
            });
        });
        clear.setOnClickListener(v->{controlsAvailable.accept(false);
            resetTouchDiagnostics();
            nvda.clearDiagnostics(ok->{policyResult.accept(ok);
                if(ok&&dialog.isShowing()) {
                    android.widget.Toast.makeText(activity,R.string.tool_diagnostics_cleared,android.widget.Toast.LENGTH_SHORT).show();
                    if(dialog.getWindow().getDecorView().hasWindowFocus())speakDialog(activity.getString(R.string.tool_diagnostics_cleared));
                }
            });
        });
        export.setOnClickListener(v->{
            if(!NvdaDiagnosticLog.isEnabled())return;
            nvda.collectDiagnostics();
            String details=NvdaDiagnosticLog.isEnabled()?diagnosticDetails():"";
            if(NvdaGestureDiagnostics.share(activity,details))dialog.dismiss();
            else {
                android.widget.Toast.makeText(activity,R.string.nvda_gesture_diagnostics_failed,android.widget.Toast.LENGTH_SHORT).show();
                speakDialog(activity.getString(R.string.nvda_gesture_diagnostics_failed));
            }
        });
        dialog.setOnDismissListener(v->AccessibilitySupport.restoreFocus(previousFocus));
        NvdaDialogReader.show(activity,dialog);
        AccessibilitySupport.focusDialog(box);
    }
    private void keyboardOverlay(int fingers,String kind) {
        if(fingers==1) {
            switch(kind) {
                case "left":case "right":speakKeyboard(virtualKeyboard.moveHorizontal(kind.equals("right")?1:-1));return;
                case "up":case "down":speakKeyboard(virtualKeyboard.moveVertical(kind.equals("down")?1:-1));return;
                case "up_down":case "down_up":speakKeyboard(virtualKeyboard.cycleCase(kind.equals("up_down")?1:-1));return;
                case "left_right":case "right_left":speakKeyboard(virtualKeyboard.switchLayout(kind.equals("left_right")?1:-1));return;
                case "tap":speakKeyboard(virtualKeyboard.announceCurrent());return;
                case "double": {
                    char ch=virtualKeyboard.commit();
                    surface.invalidate();
                    String physical=physicalKeyFor(ch,modifiers.isHeld());
                    if(physical!=null)key(physical);
                    else if(modifiers.isHeld())key(String.valueOf(ch));
                    else command("text",String.valueOf(ch));
                    return;
                }
            }
        }
        if(fingers==2&&kind.equals("up")) {
            normal(false);
            key("Enter");
            return;
        }
        syncBindings();
        String id=NvdaGestureBindings.id(fingers,kind);
        String action=bindings.action(id);
        if(NvdaGestureBindings.isEscapeAction(action)||"keyboard".equals(action)) {leaveOverlay();return;}
        if(!"none".equals(action)) {currentGesture=id;perform(action);}
    }
    private void speakKeyboard(String text) {surface.invalidate();announce(text);}
    private void openNvdaAccessibility() {
        mode=Mode.NVDA_ACCESSIBILITY;a11yPage=A11Y_ROOT;selection=0;
        surface.invalidate();announce("NVDA trợ năng. "+a11yItemLabel());
    }
    private int a11yItemCount() {
        if(a11yPage==A11Y_VOICE)return 12;
        if(a11yPage==A11Y_SETTINGS)return 19;
        return 9;
    }
    private String a11yLevelLabel(int level,int[] resIds) {
        return activity.getString(resIds[NvdaGesturePreferences.clamp(level)]);
    }
    private String a11yItemLabel() {
        return a11yItemName()+". "+(selection+1)+" trên "+a11yItemCount();
    }
    private String a11yItemName() {
        android.content.SharedPreferences prefs=activity.getPreferences();
        if(a11yPage==A11Y_ROOT) {
            switch(selection) {
                case 0:return "Trạng thái: "+nvda.statusText();
                case 1:return activity.getString(nvda.isRunningOrStarting()?R.string.nvda_stop:R.string.nvda_start);
                case 2:return activity.getString(R.string.nvda_assigned_gestures);
                case 3:return activity.getString(R.string.nvda_voice_menu);
                case 4:return activity.getString(R.string.nvda_settings_menu);
                case 5:return activity.getString(R.string.nvda_export_log);
                case 6:return activity.getString(R.string.nvda_actions);
                case 7:return activity.getString(R.string.guest_title);
                default:return "Đóng NVDA trợ năng";
            }
        }
        if(a11yPage==A11Y_VOICE) {
            NvdaAndroidSpeech speech=nvda.speech();
            int rate=speech!=null?speech.getSavedRate():50;
            int pitch=speech!=null?speech.getSavedPitch():50;
            int vol=speech!=null?speech.getSavedVolume():100;
            switch(selection) {
                case 0:return "Giọng hiện tại: "+(speech!=null?speech.description():activity.getString(R.string.nvda_android_missing));
                case 1:return "Tăng tốc độ nói. Hiện tại "+rate+"%";
                case 2:return "Giảm tốc độ nói. Hiện tại "+rate+"%";
                case 3:return "Tăng cao độ giọng. Hiện tại "+pitch+"%";
                case 4:return "Giảm cao độ giọng. Hiện tại "+pitch+"%";
                case 5:return "Tăng âm lượng giọng đọc. Hiện tại "+vol+"%";
                case 6:return "Giảm âm lượng giọng đọc. Hiện tại "+vol+"%";
                case 7:return "Tăng âm lượng nhạc";
                case 8:return "Giảm âm lượng nhạc";
                case 9:return "Đổi giọng đọc kế tiếp";
                case 10:return "Chọn bộ máy, ngôn ngữ, giọng đọc và nghe thử";
                default:return "Quay lại NVDA trợ năng";
            }
        }
        NvdaGesturePreferences gp=NvdaGesturePreferences.read(prefs);
        int holdMs=NvdaKeySender.readKeyHoldMs(prefs);
        switch(selection) {
            case 0:return activity.getString(R.string.nvda_auto_start)+": "+(NvdaController.autoStart(prefs)?"Đang bật":"Đang tắt");
            case 1:return activity.getString(R.string.nvda_auto_edit_dialog)+": "+(prefs.getBoolean(NvdaController.AUTO_EDIT_DIALOG,true)?"Đang bật":"Đang tắt");
            case 2:return "Thời gian giữ phím: "+(holdMs==0?activity.getString(R.string.nvda_key_hold_instant):holdMs+" ms");
            case 3:return activity.getString(R.string.nvda_swipe_distance_value,
                    activity.getString(NvdaGestureSensitivityControls.DISTANCES[gp.distanceIndex()]));
            case 4:return "Thời gian vuốt tối đa: "+a11yLevelLabel(gp.durationLevel,new int[]{R.string.nvda_swipe_duration_quick,R.string.nvda_swipe_duration_standard,R.string.nvda_swipe_duration_deliberate});
            case 5:return "Góc vuốt: "+a11yLevelLabel(gp.angleLevel,new int[]{R.string.nvda_swipe_angle_strict,R.string.nvda_swipe_angle_standard,R.string.nvda_swipe_angle_flexible});
            case 6:return activity.getString(R.string.nvda_cancelled_risky_recovery)+": "+(NvdaGesturePreferences.allowRiskyRecovery(prefs)?"Đang bật":"Đang tắt");
            case 7:return activity.getString(R.string.nvda_swipe_reset);
            case 8:return activity.getString(R.string.nvda_direct_game_keys)+". "+(nvda.directGameKeys()?"Đang bật":"Đang tắt");
            case 9:return NvdaGestureSensitivityControls.speedLabel(activity,gp);
            case 10:return activity.getString(R.string.nvda_slide_hold)+". "+(gp.slide?(nvda.directGameKeys()?"Đang bật":"Tạm dừng vì chưa gửi phím trực tiếp"):"Đang tắt");
            case 11:return activity.getString(R.string.nvda_smart_double)+". "+(gp.smartDouble?"Đang bật":"Đang tắt");
            case 12:return nvda.touchTiming();
            case 13:return activity.getString(R.string.nvda_quick_swipe)+". "+(gp.quickSwipe?"Đang bật":"Đang tắt");
            case 14:return activity.getString(R.string.nvda_turn_delay,gp.turnDelayMs());
            case 15:return activity.getString(R.string.nvda_tap_interval,gp.tapIntervalMs());
            case 16:return "Gán cử chỉ, nhập hoặc xuất cấu hình";
            case 17:return "Mở toàn bộ cài đặt trợ năng";
            default:return "Quay lại NVDA trợ năng";
        }
    }
    private void nvdaAccessibilityOverlay(int fingers,String kind) {
        syncBindings();
        String id=NvdaGestureBindings.id(fingers,kind);
        String action=bindings.action(id);
        if((fingers==2&&"down".equals(kind))||assignedExitGesture(bindings,fingers,kind)||("nvda_accessibility".equals(action)
                &&!(fingers==1&&Arrays.asList("tap","double","left","right","up","down").contains(kind)))) {
            if(a11yPage!=A11Y_ROOT) {selection=a11yPage==A11Y_VOICE?3:4;a11yPage=A11Y_ROOT;surface.invalidate();announce("NVDA trợ năng. "+a11yItemLabel());}
            else leaveOverlay();
            return;
        }
        if(fingers!=1)return;
        if(kind.equals("tap")) {announce(a11yItemLabel());return;}
        if(Arrays.asList("up","down","left","right").contains(kind)) {
            selection=Math.floorMod(selection+(kind.equals("down")||kind.equals("right")?1:-1),a11yItemCount());
            surface.invalidate();announce(a11yItemLabel());return;
        }
        if(!kind.equals("double"))return;
        activateNvdaAccessibilityItem();
    }
    private void activateNvdaAccessibilityItem() {
        android.content.SharedPreferences prefs=activity.getPreferences();
        if(a11yPage==A11Y_ROOT) {
            switch(selection) {
                case 0:announce(a11yItemLabel());return;
                case 1:
                    if(nvda.isRunningOrStarting()) {nvda.stop();announce("Đã tắt NVDA.");}
                    else {nvda.start();announce("Đang khởi động NVDA.");}
                    surface.invalidate();return;
                case 2:openAssigned();return;
                case 3:a11yPage=A11Y_VOICE;selection=0;surface.invalidate();announce("Giọng đọc. "+a11yItemLabel());return;
                case 4:a11yPage=A11Y_SETTINGS;selection=0;surface.invalidate();announce("Cài đặt trợ năng. "+a11yItemLabel());return;
                case 5:exportDiagnostics();return;
                case 6:showManualActions();return;
                case 7:activity.showWindowsAccessibility();return;
                default:leaveOverlay();return;
            }
        }
        if(a11yPage==A11Y_VOICE) {
            NvdaAndroidSpeech speech=nvda.speech();
            switch(selection) {
                case 0:announce(a11yItemLabel());return;
                case 10:
                    if(speech==null)announce(activity.getString(R.string.nvda_android_missing));
                    else nvda.showVoiceSettings();
                    return;
                case 1:case 2:
                    if(speech==null) {announce(activity.getString(R.string.nvda_android_missing));return;}
                    int nextRate=Math.max(0,Math.min(100,speech.getSavedRate()+(selection==1?10:-10)));
                    speech.applySettings(speech.getEnginePackage(),speech.getLanguageTag(),speech.getVoiceName(),nextRate,speech.getSavedPitch(),speech.getSavedVolume());
                    surface.invalidate();announce("Tốc độ nói "+nextRate+"%");return;
                case 3:case 4:
                    if(speech==null) {announce(activity.getString(R.string.nvda_android_missing));return;}
                    int nextPitch=Math.max(0,Math.min(100,speech.getSavedPitch()+(selection==3?10:-10)));
                    speech.applySettings(speech.getEnginePackage(),speech.getLanguageTag(),speech.getVoiceName(),speech.getSavedRate(),nextPitch,speech.getSavedVolume());
                    surface.invalidate();announce("Cao độ giọng "+nextPitch+"%");return;
                case 5:case 6:
                    announce("Âm lượng TTS "+nvda.adjustTtsVolume(selection==5?10:-10)+"%");surface.invalidate();return;
                case 7:case 8:
                    announce(adjustMusicVolume(selection==7?1:-1));return;
                case 9:
                    if(speech==null) {announce(activity.getString(R.string.nvda_android_missing));return;}
                    String[] voices=speech.voiceNames();
                    if(voices.length==0) {announce("Không có giọng đọc khả dụng.");return;}
                    int current=speech.currentVoiceIndex();
                    if(current>=0&&voices.length==1) {announce("Chỉ có một giọng đọc. "+voices[0]);return;}
                    int choices=current<0?voices.length:voices.length-1;
                    for(int step=1;step<=choices;step++) {
                        int next=(current+step)%voices.length;
                        if(speech.selectVoice(next)) {
                            surface.invalidate();announce("Đã chọn giọng "+voices[next]);return;
                        }
                    }
                    announce("Không thể chuyển giọng đọc. Vẫn giữ giọng hiện tại.");return;
                default:
                    a11yPage=A11Y_ROOT;selection=3;surface.invalidate();announce("NVDA trợ năng. "+a11yItemLabel());return;
            }
        }
        NvdaGesturePreferences gp=NvdaGesturePreferences.read(prefs);
        switch(selection) {
            case 0: {
                boolean next=!NvdaController.autoStart(prefs);
                prefs.edit().putBoolean(NvdaController.AUTO_START,next).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            }
            case 1: {
                boolean next=!prefs.getBoolean(NvdaController.AUTO_EDIT_DIALOG,true);
                prefs.edit().putBoolean(NvdaController.AUTO_EDIT_DIALOG,next).apply();
                nvda.onAutoEditPreferenceChanged(next);
                surface.invalidate();announce(a11yItemLabel());return;
            }
            case 2: {
                int current=NvdaKeySender.readKeyHoldMs(prefs), idx=0;
                for(int i=0;i<NvdaKeySender.KEY_HOLD_OPTIONS.length;i++)if(NvdaKeySender.KEY_HOLD_OPTIONS[i]==current){idx=i;break;}
                int next=NvdaKeySender.KEY_HOLD_OPTIONS[(idx+1)%NvdaKeySender.KEY_HOLD_OPTIONS.length];
                nvda.setKeyHoldMs(next);
                surface.invalidate();announce(a11yItemLabel());return;
            }
            case 3:
                prefs.edit().putInt(NvdaGesturePreferences.DISTANCE,NvdaGesturePreferences.DISTANCE_ORDER[(gp.distanceIndex()+1)%4]).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            case 4:
                prefs.edit().putInt(NvdaGesturePreferences.DURATION,(gp.durationLevel+1)%3).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            case 5:
                prefs.edit().putInt(NvdaGesturePreferences.ANGLE,(gp.angleLevel+1)%3).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            case 6:
                prefs.edit().putBoolean(NvdaGesturePreferences.RISKY_RECOVERY,!NvdaGesturePreferences.allowRiskyRecovery(prefs)).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            case 7: {
                NvdaGesturePreferences.reset(prefs);
                surface.invalidate();announce(activity.getString(R.string.nvda_swipe_reset_done));return;
            }
            case 8: {
                boolean enable=!nvda.directGameKeys();
                boolean actual=nvda.setDirectGameKeys(enable);
                surface.invalidate();announce(enable && !actual?activity.getString(R.string.nvda_command_failed):a11yItemLabel());return;
            }
            case 9:
                NvdaGesturePreferences.preset(prefs,(gp.speed+1)%3);
                surface.invalidate();announce(a11yItemLabel());return;
            case 10:
                if(!gp.slide&&!nvda.directGameKeys()) {announce("Cần bật gửi phím trực tiếp cho cửa sổ hiện tại trước.");return;}
                NvdaGesturePreferences.setSlide(prefs,!gp.slide);
                surface.invalidate();announce(a11yItemLabel());return;
            case 11:
                prefs.edit().putBoolean(NvdaGesturePreferences.SMART,!gp.smartDouble).apply();
                surface.invalidate();announce(a11yItemLabel());return;
            case 12:announce(a11yItemLabel());return;
            case 13:
                NvdaGesturePreferences.setQuick(prefs,!gp.quickSwipe);
                surface.invalidate();announce(a11yItemLabel());return;
            case 14:
                gp.cycleDelay(prefs);
                surface.invalidate();announce(a11yItemLabel());return;
            case 16:new NvdaGestureSettingsDialog(activity,activity.getContainer()).show();return;
            case 17:nvda.showAccessibilitySettings();return;
            case 15:
                gp.cycleInterval(prefs);
                surface.invalidate();announce(a11yItemLabel());return;
            default:
                a11yPage=A11Y_ROOT;selection=4;surface.invalidate();announce("NVDA trợ năng. "+a11yItemLabel());return;
        }
    }
    private final class Surface extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        Surface() {super(activity);setKeepScreenOn(true);}
        @Override public boolean onTouchEvent(MotionEvent event) {return NvdaTouchController.this.dispatchTouchEvent(event);}
        @Override protected void onDraw(Canvas canvas) {
            if(mode==Mode.NORMAL)return;
            canvas.drawColor(0xED101820);paint.setColor(Color.WHITE);paint.setTextSize(20*getResources().getDisplayMetrics().scaledDensity);
            String title=mode==Mode.EDIT_CHOICE?editLabel():mode==Mode.EDIT_NUMBER?Integer.toString(editNumber):mode==Mode.EXIT?activity.getString(R.string.nvda_exit_environment):mode==Mode.KEYBOARD?
                virtualKeyboard.displayTitle():mode==Mode.NVDA_ACCESSIBILITY?a11yItemLabel():mode==Mode.MENU?actionLabel(menuItems()[selection]):mode==Mode.ASSIGNED?assignedItem():selectedKey();
            canvas.drawText(title,24,getHeight()/2f,paint);
        }
    }
    @Override public void close() {if(closed)return;closed=true;for(NvdaDialogReader reader:new ArrayList<>(readers))reader.close();readers.clear();closeManualActions();closeShortcutDialog();voiceGeneration++;modifiers.clear();touchInput.cancel();main.removeCallbacksAndMessages(null);rescueVoice.stop();rescueVoice.shutdown();surface.setVisibility(View.GONE);}
}
