package com.winlator.accessibility;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.view.*;
import android.widget.*;
import androidx.appcompat.view.WindowCallbackWrapper;
import com.winlator.XServerDisplayActivity;
import java.util.ArrayList;
import java.util.function.Consumer;

/** Navigate the actual controls in our own dialogs. Never send these touches
 * to X, synthesize global accessibility events or replace dialog listeners. */
final class NvdaDialogReader extends WindowCallbackWrapper implements View.OnAttachStateChangeListener {
    static void show(Context context,Dialog dialog) {
        if(context instanceof XServerDisplayActivity)dialog.setOwnerActivity((XServerDisplayActivity)context);
        dialog.show();
        if(context instanceof XServerDisplayActivity)
            ((XServerDisplayActivity)context).attachNvdaDialog(dialog);
    }

    private static final class Item {
        final View view;
        final int row;
        Item(View view,int row) {this.view=view;this.row=row;}
        boolean same(Item other) {return other!=null&&view==other.view&&row==other.row;}
        String label() {
            if(view instanceof ListView) {
                ListView list=(ListView)view;
                return String.valueOf(list.getItemAtPosition(row))+(list.isItemChecked(row)?". Đã chọn":"");
            }
            if(view instanceof EditText) {
                EditText input=(EditText)view;
                String hint=TextUtils.isEmpty(input.getHint())?"Ô nhập":input.getHint().toString();
                String value=isPassword(input)?"Mật khẩu. ":input.length()==0?"":input.getText()+". ";
                return hint+". "+value+input.length()+" ký tự. Chạm đúp để nhập";
            }
            CharSequence text=view.getContentDescription();
            if(TextUtils.isEmpty(text)&&view instanceof TextView)text=((TextView)view).getText();
            String name=text==null?"":text.toString().trim();
            if(view instanceof Spinner) {
                Object selected=((Spinner)view).getSelectedItem();
                return name+". "+(selected==null?"Chưa chọn":selected)+". Chạm đúp để chọn";
            }
            if(view instanceof Checkable)return name+(((Checkable)view).isChecked()?". Đang bật":". Đang tắt");
            if(view instanceof SeekBar&&name.isEmpty())name=String.valueOf(((SeekBar)view).getProgress());
            if(view instanceof SeekBar)return name+". Vuốt lên để tăng, xuống để giảm";
            if(view.isClickable())return name+". Nút";
            return name;
        }
        boolean canHold() {
            return view instanceof TextView&&!(view instanceof EditText)&&view.isLongClickable()&&view.isEnabled();
        }
        boolean enabled() {
            return view.isEnabled()&&(row<0||((ListView)view).getAdapter().isEnabled(row));
        }
    }
    private final Dialog dialog;
    private final View decor;
    private final Consumer<String> speak;
    private final Runnable detached;
    private final NvdaGestureRecognizer gestures;
    private final ArrayList<Item> items=new ArrayList<>();
    private final NvdaVirtualKeyboard keyboard=new NvdaVirtualKeyboard();
    private int index,choice=-1;
    private boolean enabled,captured,nativeTouch,windowFocused,introduced;
    private EditText editing;
    private final Runnable introduction=()->introduce();

    NvdaDialogReader(Dialog dialog,Consumer<String> speak,Runnable detached) {
        super(dialog.getWindow().getCallback());
        this.dialog=dialog;this.speak=speak;this.detached=detached;
        Window window=dialog.getWindow();
        decor=window.getDecorView();
        windowFocused=decor.hasWindowFocus();
        gestures=new NvdaGestureRecognizer(new Handler(Looper.getMainLooper()),
                decor.getResources().getDisplayMetrics().density,this::gesture);
        // Dialog gestures are independent of the current game's bindings.
        gestures.setSwipeSettings(NvdaGesturePreferences.navigation(NvdaGesturePreferences.DEFAULT_INTERVAL));
        gestures.setTapWaitPolicy(n->n==1);
        gestures.setTripleWaitPolicy(n->false);
        gestures.setTapContext(()->focused()?this:null);
        decor.addOnAttachStateChangeListener(this);
        window.setCallback(this);
    }
    static void reportError(Dialog dialog,EditText input) {
        Window.Callback callback=dialog.getWindow().getCallback();
        if(callback instanceof NvdaDialogReader&&input.getError()!=null)
            ((NvdaDialogReader)callback).say(input.getError().toString());
    }
    boolean owns(Dialog owner) {return dialog==owner;}
    boolean focused() {return enabled&&dialog.isShowing()&&windowFocused;}
    void setEnabled(boolean next) {
        if(enabled==next)return;
        gestures.cancel();editing=null;choice=-1;
        enabled=next;introduced=false;
        if(next&&nativeTouch) {
            long now=android.os.SystemClock.uptimeMillis();
            MotionEvent cancel=MotionEvent.obtain(now,now,MotionEvent.ACTION_CANCEL,0f,0f,0);
            try {super.dispatchTouchEvent(cancel);} finally {cancel.recycle();}
            nativeTouch=false;captured=true;
        }
        scheduleIntroduction();
    }
    private void scheduleIntroduction() {
        decor.removeCallbacks(introduction);
        if(focused())decor.post(introduction);
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        windowFocused=focus;
        super.onWindowFocusChanged(focus);
        if(!focus) {gestures.cancel();decor.removeCallbacks(introduction);}
        else scheduleIntroduction();
    }
    @Override public void onViewAttachedToWindow(View v) {}
    @Override public void onViewDetachedFromWindow(View v) {
        setEnabled(false);
        decor.removeOnAttachStateChangeListener(this);
        detached.run();
    }
    void close() {setEnabled(false);if(dialog.isShowing())dialog.dismiss();}
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if(!e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN))return super.dispatchTouchEvent(e);
        int action=e.getActionMasked();
        boolean end=action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL;
        if(action==MotionEvent.ACTION_DOWN){captured=enabled;nativeTouch=!enabled;}
        if(!captured&&!enabled) {
            if(end)nativeTouch=false;
            return super.dispatchTouchEvent(e);
        }
        if(captured&&focused()) {
            if(action==MotionEvent.ACTION_DOWN&&dialog.getOwnerActivity() instanceof XServerDisplayActivity) {
                XServerDisplayActivity activity=(XServerDisplayActivity)dialog.getOwnerActivity();
                gestures.setSwipeSettings(NvdaGesturePreferences.navigation(
                        NvdaGesturePreferences.read(activity.getPreferences()).intervalLevel));
            }
            gestures.onTouch(e);
        }
        if(end)captured=false;
        return true;
    }
    private void collect(View view) {
        if(view==null||view.getVisibility()!=View.VISIBLE)return;
        if(view instanceof ListView) {
            ListView list=(ListView)view;
            for(int i=0;i<list.getCount();i++)items.add(new Item(view,i));
        } else if(view instanceof Spinner||view instanceof SeekBar||view instanceof EditText) {
            items.add(new Item(view,-1));
        } else if(view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)collect(group.getChildAt(i));
        } else if(view instanceof TextView&&view.getImportantForAccessibility()!=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                &&!TextUtils.isEmpty(((TextView)view).getText()))items.add(new Item(view,-1));
    }
    private Item current() {return items.isEmpty()?null:items.get(index);}
    private boolean refresh() {
        Item old=current();
        items.clear();
        collect(decor.findViewById(android.R.id.content));
        if(items.isEmpty()){index=0;return false;}
        index=Math.min(index,items.size()-1);
        for(int i=0;i<items.size();i++)if(items.get(i).same(old)){index=i;break;}
        if(!current().same(old)){editing=null;choice=-1;}
        return true;
    }
    private void say(String text) {if(focused())speak.accept(text);}
    private void introduce() {
        if(!focused()||!refresh())return;
        if(!introduced) {
            android.view.inputmethod.InputMethodManager ime=(android.view.inputmethod.InputMethodManager)
                    decor.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if(ime!=null)ime.hideSoftInputFromWindow(decor.getWindowToken(),0);
        }
        if(editing!=null){say(keyboard.announceCurrent());return;}
        if(choice>=0){readChoice();return;}
        if(!introduced) {
            for(int i=0;i<items.size();i++)if(items.get(i).view.isAccessibilityFocused()){index=i;break;}
        }
        read(introduced?"":". Vuốt trái hoặc phải để duyệt. Chạm đúp để chọn. Hai ngón vuốt xuống để quay lại.");
        introduced=true;
    }
    private void read(String hint) {
        Item item=current();
        if(item==null)return;
        View view=item.view;
        if(view instanceof ListView)((ListView)view).setSelection(item.row);
        else view.requestRectangleOnScreen(new Rect(0,0,view.getWidth(),view.getHeight()),true);
        String holdHint=item.canHold()?". Giữ một giây để chuyển tiêu điểm":"";
        say(item.label()+(item.enabled()?"":". Không khả dụng")+". "+(index+1)+" trên "+items.size()+holdHint+hint);
    }
    private void readChoice() {
        Spinner spinner=(Spinner)current().view;
        int count=spinner.getCount();
        if(count==0){choice=-1;say("Không có lựa chọn");return;}
        choice=Math.floorMod(choice,count);
        say(spinner.getItemAtPosition(choice)+". "+(choice+1)+" trên "+count+". Chạm đúp để chọn");
    }
    private void activate(Item item) {
        View view=item.view;
        if(!item.enabled()){read("");return;}
        if(view instanceof ListView) {
            ListView list=(ListView)view;
            View child=list.getChildAt(item.row-list.getFirstVisiblePosition());
            list.performItemClick(child,item.row,list.getItemIdAtPosition(item.row));
            return;
        }
        if(view instanceof Spinner) {
            Spinner spinner=(Spinner)view;
            if(choice<0){choice=Math.max(0,spinner.getSelectedItemPosition());readChoice();return;}
            if(choice<spinner.getCount())spinner.setSelection(choice);
            choice=-1;
        } else if(view instanceof EditText) {
            editing=(EditText)view;keyboard.reset();
            if(editing.getSelectionStart()<0)editing.setSelection(editing.length());
            say("Bàn phím. Vuốt chọn, chạm đúp để nhập. Hai ngón vuốt trái để xóa, phải để cách, lên để xong. "+keyboard.announceCurrent());
            return;
        } else if(view.isClickable()) {
            view.performClick();
            // A preview or manual game action supplies its own speech.
            if(dialog instanceof AlertDialog&&view==((AlertDialog)dialog).getButton(AlertDialog.BUTTON_NEUTRAL)) {
                for(Item entry:items)if(entry.view instanceof EditText)reportError(dialog,(EditText)entry.view);
                return;
            }
            if(!view.isEnabled())return;
        }
        decor.post(()->{
            if(!focused()||!refresh())return;
            for(Item entry:items)if(entry.view instanceof EditText) {
                CharSequence error=((EditText)entry.view).getError();
                if(error!=null){say(error.toString());return;}
            }
            read("");
        });
    }
    void gesture(int count,String kind) {
        if(!focused())return;
        decor.removeCallbacks(introduction);
        boolean back=(count==2&&"down".equals(kind))||(count==3&&"left".equals(kind))
                ||(count==1&&"down_left".equals(kind));
        if(back) {
            if(editing!=null||choice>=0){editing=null;choice=-1;if(refresh())read("");}
            else dialog.cancel();
            return;
        }
        Item old=current();
        if(!refresh())return;
        Item item=current();
        if(editing!=null){type(count,kind);return;}
        int step="right".equals(kind)||"down".equals(kind)?1:"left".equals(kind)||"up".equals(kind)?-1:0;
        if(choice>=0) {
            if(count!=1)return;
            if("double".equals(kind)){activate(item);return;}
            choice+=step;readChoice();return;
        }
        if(count==2&&("left".equals(kind)||"right".equals(kind))) {
            index=step<0?0:items.size()-1;read("");return;
        }
        if(count!=1)return;
        if(step!=0) {
            if(item.view instanceof SeekBar&&item.enabled()&&("up".equals(kind)||"down".equals(kind))) {
                SeekBar bar=(SeekBar)item.view;
                int amount=bar.getMax()>10?Math.max(1,bar.getKeyProgressIncrement()):1;
                bar.setProgress(bar.getProgress()-step*amount);
            } else index=Math.floorMod(index+step,items.size());
            read("");
        } else if("double".equals(kind)&&item.same(old))activate(item);
        else if("hold".equals(kind)&&item.same(old)&&item.canHold()) {
            if(item.view.performLongClick())say("Đã yêu cầu chuyển tiêu điểm");
        } else read("");
    }
    static boolean isPassword(EditText input) {
        int variation=input.getInputType()&InputType.TYPE_MASK_VARIATION;
        return input.getTransformationMethod() instanceof PasswordTransformationMethod
                ||variation==InputType.TYPE_TEXT_VARIATION_PASSWORD
                ||variation==InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                ||variation==InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                ||((input.getInputType()&InputType.TYPE_MASK_CLASS)==InputType.TYPE_CLASS_NUMBER
                &&variation==InputType.TYPE_NUMBER_VARIATION_PASSWORD);
    }
    private void type(int count,String kind) {
        if(!editing.isEnabled()){say("Ô nhập không khả dụng");return;}
        if(count==2&&"up".equals(kind)){editing=null;read("");return;}
        if(count==1) {
            switch(kind) {
                case "left":say(keyboard.moveHorizontal(-1));return;
                case "right":say(keyboard.moveHorizontal(1));return;
                case "up":say(keyboard.moveVertical(-1));return;
                case "down":say(keyboard.moveVertical(1));return;
                case "up_down":case "down_up":say(keyboard.cycleCase("up_down".equals(kind)?1:-1));return;
                case "left_right":case "right_left":say(keyboard.switchLayout("left_right".equals(kind)?1:-1));return;
                case "tap":say(keyboard.announceCurrent());return;
            }
        }
        boolean erase=count==2&&"left".equals(kind),space=count==2&&"right".equals(kind);
        if(!erase&&!space&&!(count==1&&"double".equals(kind)))return;
        Editable text=editing.getText();
        int start=Math.max(0,Math.min(editing.getSelectionStart(),editing.getSelectionEnd()));
        int end=Math.max(start,Math.max(editing.getSelectionStart(),editing.getSelectionEnd()));
        if(erase&&start==end) {
            if(start==0){say("Đầu ô nhập");return;}
            start=Character.offsetByCodePoints(text,start,-1);
        }
        String insert=erase?"":space?" ":String.valueOf(keyboard.commit());
        int before=text.length();
        text.replace(start,end,insert);
        editing.setSelection(Math.min(text.length(),Math.max(0,text.length()-before+end)));
        if(!erase&&text.length()==before-(end-start)){say("Không thêm được ký tự");return;}
        editing.setError(null);
        say((erase?"Đã xóa":isPassword(editing)?"Đã nhập":space?"Dấu cách":insert)+". "+text.length()+" ký tự");
    }
}
