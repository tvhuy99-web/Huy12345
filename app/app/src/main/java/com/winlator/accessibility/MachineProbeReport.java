package com.winlator.accessibility;

import java.util.*;

final class MachineProbeReport {
    static final String[] KEYS={"com","wmi","cpu","disk","volume","guid","uuid"};
    static final String[] LABELS={"Khởi tạo COM","Kết nối WMI","Mã định danh CPU","Số sê-ri ổ đĩa","Mã phân vùng C:","MachineGuid","UUID hệ thống"};
    final Map<String,String> values;
    private MachineProbeReport(Map<String,String> values){this.values=values;}
    static MachineProbeReport parse(String text) {
        String[] lines=text.trim().split("\\r?\\n");
        if(lines.length!=KEYS.length+2||!lines[0].equals("WINLATOR-MACHINE-PROBE-1")||!lines[lines.length-1].equals("END"))throw new IllegalArgumentException("Invalid report");
        Map<String,String> values=new LinkedHashMap<>();
        for(int i=1;i<lines.length-1;i++){
            String[] pair=lines[i].split("=",2);
            if(pair.length!=2||!Arrays.asList(KEYS).contains(pair[0])||values.containsKey(pair[0]))throw new IllegalArgumentException("Invalid field");
            boolean plain=pair[0].equals("com")||pair[0].equals("wmi");
            String pattern=plain?"ok|unavailable|error:[0-9a-f]{8}":"ok:[0-9a-f]{64}|empty|unavailable|hash-error|error:[0-9a-f]{8}";
            if(!pair[1].matches(pattern))throw new IllegalArgumentException("Invalid value");
            values.put(pair[0],pair[1]);
        }
        return new MachineProbeReport(values);
    }
    String describe(Map<String,String> previous){
        StringBuilder b=new StringBuilder("Chẩn đoán tương thích Windows (chỉ đọc).\n");
        for(int i=0;i<KEYS.length;i++){
            String key=KEYS[i],v=values.get(key);
            b.append(LABELS[i]).append(": ");
            if(v.equals("ok"))b.append("Hoạt động");
            else if(v.startsWith("ok:")){
                b.append("Đọc được");
                String old=previous.get(key);
                b.append(old==null?"; chưa có mốc so sánh":old.equals(v)?"; không đổi so với lần trước":"; đã thay đổi so với lần trước");
            }else if(v.equals("empty"))b.append("Không có giá trị");
            else if(v.equals("unavailable"))b.append("Không khả dụng");
            else if(v.equals("hash-error"))b.append("Không tạo được dấu kiểm tra");
            else b.append("Lỗi 0x").append(v.substring(6));
            b.append(".\n");
        }
        return b.append("Kết quả chỉ phản ánh API của Wine, không xác nhận game đã được cấp phép. Không xuất mã định danh gốc.").toString();
    }
}
