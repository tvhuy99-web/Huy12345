package com.winlator.accessibility;

import android.content.*;
import android.content.pm.PackageInfo;
import android.os.Build;
import androidx.core.content.FileProvider;
import java.io.*;
import java.nio.charset.StandardCharsets;

public final class NvdaGestureDiagnostics {
    private NvdaGestureDiagnostics() { }
    public static void deleteReport(Context context) {
        new File(new File(context.getFilesDir(),"diagnostics"),"nhat-ky-winlator.txt").delete();
    }
    static String report(Context context,String details) throws Exception {
        if(!NvdaDiagnosticLog.isEnabled())throw new IOException("Diagnostics disabled");
        PackageInfo info=context.getPackageManager().getPackageInfo(context.getPackageName(),0);
        String header="Nhật ký công cụ Winlator "+info.versionName+" ("+info.versionCode+")"
            +"\nThiết bị: "+Build.MANUFACTURER+" "+Build.MODEL
            +"; Android "+Build.VERSION.RELEASE+"; API "+Build.VERSION.SDK_INT
            +"\nPhiên môi trường hiện tại. Thời gian UTC. monoUs và producerMonoUs là đồng hồ riêng của Android và NVDA, không trừ trực tiếp hai số này. Nội dung gõ trực tiếp và ô mật khẩu được che."
            +"\nGhi nhật ký tại thời điểm xuất: "+(NvdaDiagnosticLog.isEnabled()?"bật":"tắt")
            +"\nCPU tính theo một lõi; số đo không khả dụng không phải số 0. Callback TTS không phải âm thanh tại loa."
            +"\nĐơn vị Us là micro giây. touch.cost cộng thời gian xử lý các sự kiện trong một cử chỉ. command.cost đo từ lúc luồng bắt đầu xử lý lệnh."
            +"\ncpuUs đo CPU của luồng hiện tại. nonCpuUs gồm cả chờ và thời gian bị tạm dừng. XPress chỉ xác nhận đã gửi phím, chưa xác nhận game hoàn tất."
            +"\nÂm thanh ALSA. pendingUs ước tính thời gian dữ liệu đang xếp hàng sau khi ghi. queueMeanUs là trung bình các mẫu của mọi luồng, chưa tính độ trễ tới loa."
            +"\n"+com.winlator.alsaserver.AudioDiagnosticState.formatSummary()+"\n"+details;
        return NvdaDiagnosticLog.shared().snapshot(header);
    }
    public enum ExportResult {COPIED,SHARED,FAILED}
    public static boolean copy(Context context,String details) {return copyResult(context,details)!=ExportResult.FAILED;}
    public static ExportResult copyResult(Context context,String details) {
        try {
            String value=report(context,details);

            if(value.length()>100000)return shareReport(context,value)?ExportResult.SHARED:ExportResult.FAILED;
            ClipboardManager clipboard=(ClipboardManager)context.getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("Nhật ký công cụ",value));
            NvdaDiagnosticLog.record("diagnostic.copy","Đã sao chép; ký tự="+value.length());return ExportResult.COPIED;
        }catch(Exception e) {NvdaDiagnosticLog.error("diagnostic.copy.failed",e);return ExportResult.FAILED;}
    }
    public static boolean share(Context context,String details) {
        try {return shareReport(context,report(context,details));}
        catch(Exception e) {NvdaDiagnosticLog.error("diagnostic.share.failed",e);return false;}
    }
    static File writeReport(Context context,String value) throws IOException {
        if(!NvdaDiagnosticLog.isEnabled())throw new IOException("Diagnostics disabled");
        if(value.length()>NvdaDiagnosticLog.MAX_CHARACTERS)throw new IOException("Diagnostic limit exceeded");
        File directory=new File(context.getFilesDir(),"diagnostics");
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("Cannot create diagnostic folder");
        File file=new File(directory,"nhat-ky-winlator.txt");
        try(Writer writer=new OutputStreamWriter(new FileOutputStream(file),StandardCharsets.UTF_8)) {writer.write(value);}
        return file;
    }
    private static boolean shareReport(Context context,String value) throws Exception {
        File file=writeReport(context,value);
        android.net.Uri uri=FileProvider.getUriForFile(context,context.getPackageName()+".FileProvider",file);
        Intent send=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM,uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri("Nhật ký công cụ",uri));
        Intent chooser=Intent.createChooser(send,"Chia sẻ nhật ký công cụ");
        if(!(context instanceof android.app.Activity))chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(chooser);
        NvdaDiagnosticLog.record("diagnostic.share","Đã mở bảng chia sẻ; ký tự="+value.length());return true;
    }
}
