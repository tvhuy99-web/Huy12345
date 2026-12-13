package com.winlator.accessibility;

import android.content.*;
import android.os.*;
import androidx.appcompat.app.AlertDialog;
import com.winlator.XServerDisplayActivity;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Consumer;

public final class MachineProbe implements AutoCloseable {
    private final XServerDisplayActivity activity;
    private final Handler main=new Handler(Looper.getMainLooper());
    private boolean running,closed;
    private String report;
    private File result,temp;
    private long deadline;
    private Consumer<String> completion;
    private AlertDialog dialog;
    private final Runnable poll=this::pollResult;
    public MachineProbe(XServerDisplayActivity activity){this.activity=activity;}
    private static String token(){return UUID.randomUUID().toString().replace("-","");}
    private SharedPreferences prefs(){return activity.getSharedPreferences("machine_probe_local",Context.MODE_PRIVATE);}
    private String prefix(){return "container."+activity.getContainer().id+".";}
    public void show(){
        if(closed||activity.isFinishing())return;
        if(dialog!=null&&dialog.isShowing())return;
        dialog=new AlertDialog.Builder(activity).setTitle("Kiểm tra mã máy Windows")
            .setMessage(report==null?"Kiểm tra WMI, COM và các API nhận diện phần cứng. Chỉ đọc; không sửa game hoặc mã máy. Chạy lại sau khi khởi động lại để so sánh.":report)
            .setPositiveButton("Kiểm tra lại",null)
            .setNeutralButton("Sao chép báo cáo",null)
            .setNegativeButton("Đóng",null).create();
        dialog.setOnDismissListener(d->dialog=null);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->start(this::updateDialog));
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->copy());
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(report!=null);
        if(running)updateDialog("Đang kiểm tra thông tin Windows...");
    }
    private void updateDialog(String text){
        if(dialog!=null&&dialog.isShowing()){
            dialog.setMessage(text);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!running);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(report!=null);
        }
    }
    public void start(Consumer<String> callback){
        if(closed)return;
        if(running){callback.accept("Đang có một lần kiểm tra; hãy mở lại công cụ để xem kết quả.");return;}
        if(activity.getContainer()==null||!activity.getWinHandler().isReady()){
            callback.accept("Windows chưa sẵn sàng. Hãy mở môi trường trước.");return;
        }
        try{
            File directory=new File(activity.getContainer().getRootDir(),".wine/drive_c/winlator-diagnostics");
            if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("diagnostic directory");
            if(Files.isSymbolicLink(directory.toPath()))throw new IOException("unexpected directory link");
            File exe=new File(directory,"machine-probe.exe");
            if(Files.isSymbolicLink(exe.toPath()))throw new IOException("unexpected executable link");
            try(InputStream in=activity.getAssets().open("accessibility/machine-probe.exe");OutputStream out=new FileOutputStream(exe)){
                byte[] buf=new byte[65536];int count;while((count=in.read(buf))!=-1)out.write(buf,0,count);
            }
            String key=prefix()+"salt",salt=prefs().getString(key,"");
            if(!salt.matches("[0-9a-f]{32}")){salt=token();if(!prefs().edit().putString(key,salt).commit())throw new IOException("local baseline");}
            String nonce=token();
            result=new File(directory,nonce+".txt");temp=new File(directory,nonce+".tmp");
            running=true;completion=callback;
            deadline=SystemClock.uptimeMillis()+55000;
            activity.getWinHandler().exec("C:\\winlator-diagnostics\\machine-probe.exe",nonce+" "+salt);
            updateDialog("Đang kiểm tra thông tin Windows...");
            main.postDelayed(poll,250);
        }catch(IOException|RuntimeException e){
            NvdaDiagnosticLog.error("machine.probe",e);
            completion=callback;
            finish("Không thể khởi chạy công cụ kiểm tra Windows.");
        }
    }
    private void pollResult(){
        if(closed||!running)return;
        if(result.isFile()){
            try{
                if(result.length()>4096||Files.isSymbolicLink(result.toPath()))throw new IOException("invalid report");
                MachineProbeReport parsed=MachineProbeReport.parse(new String(Files.readAllBytes(result.toPath()),StandardCharsets.US_ASCII));
                Map<String,String> previous=new HashMap<>();
                SharedPreferences.Editor editor=prefs().edit();
                for(String key:MachineProbeReport.KEYS){
                    String value=parsed.values.get(key);
                    if(value.startsWith("ok:")){
                        String old=prefs().getString(prefix()+key,null);
                        if(old!=null)previous.put(key,old);
                        editor.putString(prefix()+key,value);
                    }
                }
                editor.apply();
                finish(parsed.describe(previous));
            }catch(IOException|RuntimeException e){
                NvdaDiagnosticLog.error("machine.probe",e);
                finish("Báo cáo Windows không hợp lệ hoặc không đọc được.");
            }
        }else if(SystemClock.uptimeMillis()>=deadline)finish("Công cụ không trả kết quả trong 55 giây. Wine hoặc WMI có thể đang bận hoặc không phản hồi. Chưa xác định được nguyên nhân.");
        else main.postDelayed(poll,250);
    }
    private void finish(String text){
        running=false;report=text;main.removeCallbacks(poll);
        if(result!=null)result.delete();if(temp!=null)temp.delete();
        result=null;temp=null;
        Consumer<String> callback=completion;completion=null;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("machine.probe",text);
        updateDialog(text);
        if(callback!=null)callback.accept(text);
    }
    public String copy(){
        if(report==null)return "Chưa có báo cáo kiểm tra.";
        ClipboardManager clipboard=(ClipboardManager)activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if(clipboard==null)return "Không thể truy cập bộ nhớ tạm.";
        clipboard.setPrimaryClip(ClipData.newPlainText("Winlator Windows diagnostics",report));
        String message="Đã sao chép báo cáo kiểm tra.";
        if(dialog!=null&&dialog.isShowing())android.widget.Toast.makeText(activity,message,android.widget.Toast.LENGTH_SHORT).show();
        return message;
    }
    @Override public void close(){closed=true;main.removeCallbacks(poll);completion=null;running=false;if(dialog!=null)dialog.dismiss();if(result!=null)result.delete();if(temp!=null)temp.delete();}
}
