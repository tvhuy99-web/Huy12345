package com.winlator.accessibility;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.view.WindowManager;
import android.view.KeyEvent;
import android.widget.*;
import com.winlator.R;
import java.util.*;

public final class NvdaGestureActionDialog implements AutoCloseable {
    public interface Executor {
        void performManual(String action,Presentation presentation);
        boolean sendManualShortcut(String shortcut);
        boolean sendManualText(String text);
        default boolean sendManualTextAndEnter(String text) { return sendManualText(text); }
        default boolean sendManualKeySequence(String text) { return false; }
        default boolean sendManualKeySequence(String text,boolean revealInDiagnostics) {
            return sendManualKeySequence(text);
        }
        default NvdaGestureBindings assignedBindings() {return new NvdaGestureBindings("");}
        default void performAssigned(String id,String expectedAction,Presentation presentation) {
            String current=assignedBindings().action(id);
            if(current.equals(expectedAction)&&!"none".equals(current))performManual(current,presentation);
        }
        void clearManualModifiers();
        void returnToWindows();
    }
    @FunctionalInterface public interface AutoTextSender {
        void send(String value,boolean enter,java.util.function.Consumer<Boolean> finished);
    }
    public interface Presentation {
        void menu();
        void keyboard();
        void keys(boolean functions);
        void confirmExit(Runnable exit);
        void assignedGestures();
    }
    private final Context context;
    private final Executor executor;
    private AlertDialog root,assigned;
    private final List<AlertDialog> dialogs=new ArrayList<>();
    private final Presentation presentation=new Presentation() {
        public void menu() {NvdaGestureActionDialog.this.menu();}
        public void keyboard() {NvdaGestureActionDialog.this.keyboard();}
        public void keys(boolean functions) {NvdaGestureActionDialog.this.keys(functions);}
        public void confirmExit(Runnable exit) {NvdaGestureActionDialog.this.confirmExit(exit);}
        public void assignedGestures() {NvdaGestureActionDialog.this.showAssigned();}
    };
    public NvdaGestureActionDialog(Context context,Executor executor) {this.context=context;this.executor=executor;}
    public void show() {
        List<String> actions=new ArrayList<>(Arrays.asList(NvdaGestureBindings.ACTIONS));actions.remove("none");
        ListView list=new ListView(context);list.setId(android.R.id.list);
        List<String> labels=new ArrayList<>();for(String action:actions)labels.add(NvdaGestureBindings.actionLabel(action));
        list.setAdapter(new ArrayAdapter<>(context,android.R.layout.simple_list_item_1,labels));
        list.setOnItemClickListener((parent,view,position,id)->executor.performManual(actions.get(position),presentation));
        root=new AlertDialog.Builder(context).setTitle(R.string.nvda_gesture_actions).setView(list)
            .setNeutralButton(R.string.nvda_gesture_custom,null).setNegativeButton(R.string.nvda_gesture_close,null).create();
        root.setOnShowListener(d->root.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->editor(false)));
        display(root,true);
    }
    public void showAssigned() {
        if(assigned!=null&&assigned.isShowing())return;
        NvdaGestureBindings profile=executor.assignedBindings();
        List<String> ids=profile.assignedGestures(),actions=new ArrayList<>(),labels=new ArrayList<>();
        for(String id:ids) {actions.add(profile.action(id));labels.add(profile.entryLabel(id));}
        ListView list=new ListView(context);list.setId(android.R.id.list);
        list.setAdapter(new ArrayAdapter<>(context,android.R.layout.simple_list_item_1,labels));
        list.setOnItemClickListener((parent,view,position,id)->{
            if(position<0||position>=ids.size())return;
            String action=actions.get(position);
            if(!action.equals(executor.assignedBindings().action(ids.get(position)))) {

                executor.performAssigned(ids.get(position),action,presentation);return;
            }
            if(NvdaGestureBindings.isEscapeAction(action)) {returnFromAssigned();return;}
            if(!"assigned_gestures".equals(action))executor.performAssigned(ids.get(position),action,presentation);
        });
        AlertDialog.Builder builder=new AlertDialog.Builder(context).setTitle(R.string.nvda_assigned_gestures)
            .setNegativeButton(R.string.nvda_touch_return,(d,w)->returnFromAssigned());
        if(ids.isEmpty())builder.setMessage(R.string.nvda_assigned_empty);else builder.setView(list);
        assigned=builder.create();
        assigned.setOnCancelListener(d->returnFromAssigned());
        assigned.setOnKeyListener((d,key,event)->{
            if(key!=KeyEvent.KEYCODE_ESCAPE)return false;
            if(event.getAction()==KeyEvent.ACTION_UP&&!event.isCanceled())returnFromAssigned();
            return true;
        });
        display(assigned,true);
    }
    private void returnFromAssigned() {
        close();
        executor.returnToWindows();
    }
    private void editor(boolean text) { editor(text, false); }
    private void editor(boolean text, boolean password) {editor(text,password,null);}
    private boolean editor(boolean text, boolean password, AutoTextSender sender) {
        boolean automatic=sender!=null;
        EditText input=new EditText(context);input.setId(android.R.id.edit);input.setSingleLine(!text || password);
        int inputType = InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        if (text && password) inputType |= InputType.TYPE_TEXT_VARIATION_PASSWORD;
        else if(text)inputType |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        input.setInputType(inputType);
        if(automatic)input.setHint(password?"Nhập mật khẩu Windows":"Nhập văn bản Windows");
        else if(text)input.setHint("Nhập văn bản hoặc chuỗi phím");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(text?256:80)});
        if(!text)input.setHint("Ctrl+C");
        LinearLayout box=new LinearLayout(context);box.setOrientation(LinearLayout.VERTICAL);
        int pad=Math.round(20*context.getResources().getDisplayMetrics().density);
        box.setPadding(pad,0,pad,0);box.addView(input,new LinearLayout.LayoutParams(-1,-2));
        Button sendKeysButton=null;
        // Do not expose this control in password or automatically opened input dialogs.
        final CheckBox revealKeys=text&&!password&&!automatic&&NvdaDiagnosticLog.isEnabled()
            ?new CheckBox(context):null;
        if(revealKeys!=null) {
            revealKeys.setTag("manual_key_sequence_log");
            revealKeys.setText("Ghi rõ chuỗi phím vào nhật ký (không dùng cho mật khẩu)");
            revealKeys.setChecked(false);
            box.addView(revealKeys,new LinearLayout.LayoutParams(-1,-2));
        }
        if(text&&!password&&!automatic) {
            sendKeysButton=new Button(context);
            sendKeysButton.setText("Gửi từng phím");
            sendKeysButton.setTag("manual_key_sequence_send");
            sendKeysButton.setMinHeight(Math.round(48*context.getResources().getDisplayMetrics().density));
            LinearLayout.LayoutParams btnParams=new LinearLayout.LayoutParams(-1,-2);
            btnParams.topMargin=Math.round(8*context.getResources().getDisplayMetrics().density);
            box.addView(sendKeysButton,btnParams);
        }
        AlertDialog.Builder builder=new AlertDialog.Builder(context).setTitle(text?R.string.nvda_keyboard:R.string.nvda_gesture_custom)
            .setView(box).setPositiveButton(R.string.nvda_gesture_send,null).setNegativeButton(android.R.string.cancel,null);
        if (text) builder.setNeutralButton(R.string.nvda_gesture_send_enter,null);
        AlertDialog dialog=builder.create();
        if(sendKeysButton!=null) {
            sendKeysButton.setOnClickListener(v->{
                if(executor.sendManualKeySequence(input.getText().toString(),
                        revealKeys!=null&&revealKeys.isChecked()))dialog.dismiss();
                else {
                    input.setError("Chỉ hỗ trợ chữ không dấu, số và ký hiệu cơ bản.");
                    NvdaDialogReader.reportError(dialog,input);
                }
            });
        }
        dialog.setOnShowListener(d->{
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                if(automatic) {submitAuto(dialog,input,sender,false);return;}
                boolean sent=text?executor.sendManualText(input.getText().toString()):executor.sendManualShortcut(input.getText().toString());
                if(sent)dialog.dismiss();else input.setError(context.getString(R.string.nvda_gesture_invalid_shortcut));
            });
            if (text) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
                    if(automatic) {submitAuto(dialog,input,sender,true);return;}
                    if(executor.sendManualTextAndEnter(input.getText().toString()))dialog.dismiss();
                });
            }
        });
        boolean internal=context instanceof com.winlator.XServerDisplayActivity
                &&!((com.winlator.XServerDisplayActivity)context).isGuestTouchExplorationEnabled();
        if (dialog.getWindow() != null&&!internal) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        display(dialog,false,automatic);input.requestFocus();
        if(automatic) {
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.shown","showing="+dialog.isShowing()+"; password="+password);
            if(!internal)input.postDelayed(()->{
                if(!dialog.isShowing()||(context instanceof com.winlator.XServerDisplayActivity
                        &&!((com.winlator.XServerDisplayActivity)context).isGuestTouchExplorationEnabled()))return;
                input.requestFocus();
                AccessibilitySupport.focusDialog(input);
                android.view.inputmethod.InputMethodManager ime=(android.view.inputmethod.InputMethodManager)context.getSystemService(Context.INPUT_METHOD_SERVICE);
                boolean requested=ime!=null&&ime.showSoftInput(input,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.keyboard.request","requested="+requested+"; inputFocus="+input.hasFocus()+"; windowFocus="+input.hasWindowFocus());
                String diagnosticEpoch=NvdaDiagnosticLog.activeEpoch();
                if(diagnosticEpoch!=null)input.postDelayed(()->{
                    if(!NvdaDiagnosticLog.current(diagnosticEpoch)||!dialog.isShowing()||android.os.Build.VERSION.SDK_INT<30)return;
                    android.view.WindowInsets insets=input.getRootWindowInsets();
                    if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.keyboard.visibility",insets==null?"unknown":"visible="+insets.isVisible(android.view.WindowInsets.Type.ime()));
                },400);
            },150);
        }
        return dialog.isShowing();
    }
    private void submitAuto(AlertDialog dialog,EditText input,AutoTextSender sender,boolean enter) {
        String value=input.getText().toString();
        if(value.isEmpty()&&!enter) {input.setError("Chưa nhập văn bản.");return;}
        Button send=dialog.getButton(AlertDialog.BUTTON_POSITIVE),sendEnter=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        send.setEnabled(false);sendEnter.setEnabled(false);input.setEnabled(false);
        sender.send(value,enter,ok->{
            if(!dialog.isShowing())return;
            if(ok) {dialog.dismiss();return;}
            input.setEnabled(true);send.setEnabled(true);sendEnter.setEnabled(true);
            input.setError("Chưa xác nhận gửi văn bản. Kiểm tra ô nhập liệu Windows trước khi thử lại.");
            NvdaDialogReader.reportError(dialog,input);
            input.requestFocus();AccessibilitySupport.focusDialog(input);
        });
    }
    public void keyboard() {editor(true, false);}
    public void showTextInput(boolean password) {editor(true, password);}
    public boolean showTextInput(boolean password,AutoTextSender sender) {return editor(true,password,Objects.requireNonNull(sender));}
    public void keys(boolean functions) {
        String[] labels=new String[functions?12:10];
        for(int i=0;i<labels.length;i++)labels[i]=functions?"F"+(i+1):String.valueOf(i);
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(functions?R.string.nvda_function_keys:R.string.nvda_number_keys)
            .setItems(labels,(d,i)->executor.sendManualShortcut(labels[i])).setNegativeButton(android.R.string.cancel,null).create();
        display(dialog,false);
    }
    public void confirmExit(Runnable exit) {
        AlertDialog dialog=new AlertDialog.Builder(context).setMessage(R.string.nvda_exit_environment)
            .setPositiveButton(R.string.nvda_exit_environment,(d,w)->exit.run()).setNegativeButton(android.R.string.cancel,null).create();
        display(dialog,false);
    }
    public void menu() {menu("");}
    private void menu(String group) {
        String[] actions=NvdaTouchController.menuItems(group),labels=new String[actions.length];
        for(int i=0;i<labels.length;i++)labels[i]=NvdaTouchController.actionLabel(actions[i]);
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(group.isEmpty()?context.getString(R.string.nvda_control_menu):NvdaTouchController.actionLabel(group))
            .setItems(labels,(choice,i)->{
                String action=actions[i];
                if(NvdaTouchController.isMenuGroup(action))menu(action);
                else if(action.equals("close"))executor.returnToWindows();
                else executor.performManual(action,presentation);
            }).setNegativeButton(android.R.string.cancel,null).create();
        display(dialog,false);
    }
    private void display(AlertDialog dialog,boolean main) {display(dialog,main,false);}
    private void display(AlertDialog dialog,boolean main,boolean automatic) {
        dialogs.add(dialog);
        dialog.setOnDismissListener(d->{
            dialogs.remove(dialog);if(main)executor.clearManualModifiers();
            if(automatic)NvdaDiagnosticLog.record("ui.edit.dismissed","Android editor dismissed");
        });
        NvdaDialogReader.show(context,dialog);
    }
    public boolean isShowing() {for(AlertDialog dialog:dialogs)if(dialog.isShowing())return true;return false;}
    @Override public void close() {
        List<AlertDialog> open=new ArrayList<>(dialogs);Collections.reverse(open);
        for(AlertDialog dialog:open)dialog.dismiss();
        dialogs.clear();executor.clearManualModifiers();
    }
}
