package com.winlator.container;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import androidx.preference.PreferenceManager;
import com.winlator.box64.Box64PresetManager;
import com.winlator.core.EnvVars;
import com.winlator.core.WineRegistryEditor;
import com.winlator.core.WineThemeManager;
import com.winlator.core.WineInfo;
import com.winlator.core.WineInstaller;
import com.winlator.core.WineUtils;
import com.winlator.win32.WinVersions;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Portable settings archive, deliberately not a Wine prefix or game backup. */
public final class EnvironmentBackup {
    static final long MAX_FILE=8L*1024*1024, MAX_TOTAL=32L*1024*1024;
    static final int MAX_ENTRIES=2048;
    private static final String MANIFEST="manifest.json", CONFIG="container.json";
    private static final String DESKTOP="desktop/", ICONS="icons/", EXTERNAL="external/";
    private static final String WALLPAPER="wallpaper.png";
    private static final int[] ICON_SIZES={16,24,32,48,64,128,256};
    private static final String[] BOOL_PREFS={"nvda_auto_start","nvda_touch_mode","nvda_auto_edit_dialog","nvda_cancelled_risky_recovery","nvda_tts_custom_params","nvda_game_priority"};
    private static final String[] INT_PREFS={"nvda_swipe_distance_level","nvda_swipe_duration_level","nvda_swipe_angle_level","nvda_tts_rate","nvda_tts_pitch","nvda_tts_volume","nvda_game_volume","nvda_key_hold_ms"};
    private static final String[] STRING_PREFS={"nvda_tts_engine","nvda_tts_language","nvda_android_voice"};
    private static final String PRESETS="box64_custom_presets";
    private static final Set<String> PREFIX_STATE_EXTRA_KEYS=new HashSet<>(Arrays.asList(
        "appVersion","rfsVersion","wincomponents","dxwrapper","desktopTheme","startupSelection",
        "openAndroidBrowserFromWine","wineLocale","visualPerfTweaks","visualPerfBackupV2",
        "audioDriver","userRegLastModified","wineprefixNeedsUpdate","graphicsDriver"
    ));
    public static final class RestoreResult {
        public final int containerId;
        public final String message;
        public RestoreResult(int containerId,String message) {this.containerId=containerId;this.message=message;}
    }
    private EnvironmentBackup() {}
    static void stripPrefixStateExtraData(JSONObject config) {
        JSONObject extra=config.optJSONObject("extraData");
        if(extra==null)return;
        for(String key:PREFIX_STATE_EXTRA_KEYS)extra.remove(key);
        if(extra.length()==0)config.remove("extraData");
    }
    static String normalizeCpuList(String cpuList,int availableCores) {
        int cores=Math.max(1,availableCores);
        LinkedHashSet<Integer> valid=new LinkedHashSet<>();
        if(cpuList!=null&&!cpuList.isEmpty()) {
            for(String token:cpuList.split(",")) {
                String trimmed=token.trim();
                if(trimmed.isEmpty())continue;
                try {
                    int idx=Integer.parseInt(trimmed);
                    if(idx>=0&&idx<cores)valid.add(idx);
                }catch(NumberFormatException ignored) {}
            }
        }
        StringBuilder out=new StringBuilder();
        if(valid.isEmpty()) {
            for(int i=0;i<cores;i++) {if(i>0)out.append(',');out.append(i);}
        }else {
            int i=0;
            for(int idx:valid) {if(i++>0)out.append(',');out.append(idx);}
        }
        return out.toString();
    }
    private static void resolveWineVersion(Context context,JSONObject config) {
        String requested=config.optString("wineVersion","");
        if(requested.isEmpty()||WineInfo.isMainWineVersion(requested)) {
            config.remove("wineVersion");return;
        }
        for(WineInfo info:WineInstaller.getInstalledWineInfos(context)) {
            if(requested.equals(info.identifier()))return;
        }
        config.remove("wineVersion");
    }
    private static String string(byte[] data) {return new String(data,StandardCharsets.UTF_8);}
    private static byte[] bytes(String s) {return s.getBytes(StandardCharsets.UTF_8);}
    private static IOException problem(String message) {return new IOException(message);}
    private static byte[] read(InputStream in,long limit) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[16384];int n;
        while((n=in.read(buffer))!=-1) {
            if(out.size()+n>limit)throw problem("Tệp sao lưu vượt giới hạn dung lượng.");
            out.write(buffer,0,n);
        }
        return out.toByteArray();
    }
    private static byte[] readFile(File f) throws IOException {
        if(!f.isFile()||f.length()>MAX_FILE)throw problem("Không đọc được hoặc tệp quá lớn: "+f.getPath());
        try(InputStream in=new FileInputStream(f)){return read(in,MAX_FILE);}
    }
    private static void add(Map<String,byte[]> entries,String path,byte[] value) throws IOException {
        long total=value.length;
        for(byte[] data:entries.values())total+=data.length;
        if(value.length>MAX_FILE||total>MAX_TOTAL||entries.size()>=MAX_ENTRIES||entries.containsKey(path))
            throw problem("Bản sao lưu quá lớn hoặc trùng tệp.");
        entries.put(path,value);
    }
    static boolean safeRelative(String path) {
        if(path==null||path.isEmpty()||path.startsWith("/")||path.contains("\\")||path.indexOf(':')>=0)return false;
        for(String part:path.split("/",-1))if(part.isEmpty()||part.equals(".")||part.equals("..")||part.indexOf('\0')>=0)return false;
        return true;
    }
    static File inside(File root,String relative) throws IOException {
        if(!safeRelative(relative))throw problem("Đường dẫn không hợp lệ.");
        File base=root.getCanonicalFile(), file=new File(base,relative).getAbsoluteFile();
        if(!file.getCanonicalFile().equals(file)||!file.getPath().startsWith(base.getPath()+File.separator))
            throw problem("Không hỗ trợ đường dẫn liên kết hoặc nằm ngoài thư mục.");
        return file;
    }
    private static File desktop(Container c) {return new File(c.getUserDir(),"Desktop");}
    private static boolean shortcutFile(String path) {
        String lower=path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".desktop")||lower.endsWith(".lnk");
    }
    private static void collectDesktop(File root,String relative,Map<String,byte[]> out,int depth) throws IOException {
        if(depth>24)throw problem("Thư mục lối tắt quá sâu.");
        File dir=relative.isEmpty()?root:inside(root,relative);
        if(!dir.exists())return;
        File[] children=dir.listFiles();if(children==null)throw problem("Không đọc được thư mục lối tắt.");
        Arrays.sort(children,Comparator.comparing(File::getName));
        for(File child:children) {
            String rel=relative.isEmpty()?child.getName():relative+"/"+child.getName();
            if(!safeRelative(rel)||!inside(root,rel).equals(child.getAbsoluteFile().getCanonicalFile()))
                throw problem("Đường dẫn lối tắt không hợp lệ.");
            if(child.isDirectory())collectDesktop(root,rel,out,depth+1);
            else if(shortcutFile(rel))add(out,DESKTOP+rel,readFile(child));
        }
    }
    private static String shortcutExtra(String text,String key) {
        boolean extra=false;
        for(String line:text.split("\\r?\\n")) {
            if(line.startsWith("["))extra=line.equals("[Extra Data]");
            else if(extra&&line.startsWith(key+"="))return line.substring(key.length()+1);
        }
        return "";
    }
    private static String replaceShortcutPreset(String text,Map<String,String> remap) {
        String old=shortcutExtra(text,"box64Preset");
        if(!remap.containsKey(old)||old.equals(remap.get(old)))return text;
        StringBuilder b=new StringBuilder();boolean extra=false;
        String[] lines=text.split("\n",-1);
        for(int i=0;i<lines.length;i++) {
            String line=lines[i],clean=line.replace("\r","");
            if(clean.startsWith("["))extra=clean.equals("[Extra Data]");
            else if(extra&&clean.equals("box64Preset="+old))line="box64Preset="+remap.get(old)+(line.endsWith("\r")?"\r":"");
            if(i>0)b.append('\n');b.append(line);
        }
        return b.toString();
    }
    private static String iconName(String text) {
        boolean desktop=false;
        for(String line:text.split("\\r?\\n")) {
            if(line.startsWith("["))desktop=line.equals("[Desktop Entry]");
            else if(desktop&&line.startsWith("Icon=")) {
                String name=line.substring(5);
                if(safeRelative(name)&&!name.contains("/"))return name+".png";
            }
        }
        return "";
    }
    private static void collectIcons(Container c,Map<String,byte[]> entries) throws IOException {
        Set<String> names=new LinkedHashSet<>();
        for(Map.Entry<String,byte[]> e:entries.entrySet())if(e.getKey().startsWith(DESKTOP)&&e.getKey().endsWith(".desktop")) {
            String name=iconName(string(e.getValue()));if(!name.isEmpty())names.add(name);
        }
        for(int size:ICON_SIZES)for(String name:names) {
            File f=inside(c.getIconsDir(size),name);
            if(f.isFile())add(entries,ICONS+size+"/"+name,readFile(f));
        }
    }
    private static Set<String> presetIds(JSONObject config,Map<String,byte[]> entries) {
        Set<String> ids=new LinkedHashSet<>();
        ids.add(config.optString("box64Preset",""));
        for(Map.Entry<String,byte[]> e:entries.entrySet())if(e.getKey().startsWith(DESKTOP)&&e.getKey().endsWith(".desktop"))
            ids.add(shortcutExtra(string(e.getValue()),"box64Preset"));
        ids.removeIf(id->!id.startsWith("CUSTOM-"));return ids;
    }
    private static Map<String,String> presets(String raw) {
        Map<String,String> result=new LinkedHashMap<>();
        for(String record:raw.split(",")) {
            String[] fields=record.split("\\|",3);
            if(fields.length==3&&fields[0].matches("CUSTOM-[0-9]{1,8}"))result.put(fields[0],record);
        }
        return result;
    }
    private static JSONObject snapshotPrefs(SharedPreferences prefs) throws JSONException {
        JSONObject result=new JSONObject();
        boolean[] boolDefaults={true,true,true,false,false,true};
        int[] intDefaults={1,2,1,50,50,100,100,0};
        String[] strDefaults={"","vi-VN",""};
        for(int i=0;i<BOOL_PREFS.length;i++)result.put(BOOL_PREFS[i],prefs.getBoolean(BOOL_PREFS[i],boolDefaults[i]));
        for(int i=0;i<INT_PREFS.length;i++)result.put(INT_PREFS[i],prefs.getInt(INT_PREFS[i],intDefaults[i]));
        for(int i=0;i<STRING_PREFS.length;i++)result.put(STRING_PREFS[i],prefs.getString(STRING_PREFS[i],strDefaults[i]));
        return result;
    }
    private static void applyPrefs(SharedPreferences.Editor e,JSONObject prefs) throws JSONException {
        for(String key:BOOL_PREFS) {
            if(key.equals("nvda_game_priority") && !prefs.has(key))continue;
            e.putBoolean(key,prefs.getBoolean(key));
        }
        for(int i=0;i<INT_PREFS.length;i++) {
            if(i>=6 && !prefs.has(INT_PREFS[i]))continue; // Older settings archive.
            int value=prefs.getInt(INT_PREFS[i]);
            if(value<0||value>(i<3?2:100))throw new JSONException("Giá trị NVDA không hợp lệ.");
            e.putInt(INT_PREFS[i],value);
        }
        for(String key:STRING_PREFS)e.putString(key,prefs.getString(key));
    }
    private static JSONObject registry(Container c) throws JSONException {
        JSONObject result=new JSONObject();
        File user=new File(c.getRootDir(),".wine/user.reg"),system=new File(c.getRootDir(),".wine/system.reg");
        try(WineRegistryEditor reg=new WineRegistryEditor(user)) {
            result.put("dpi",reg.getDwordValue("Control Panel\\Desktop","LogPixels",96));
            result.put("mouse",reg.getStringValue("Software\\Wine\\DirectInput","MouseWarpOverride","disable"));
            byte[] font=reg.getHexValues("Control Panel\\Desktop\\WindowMetrics","CaptionFont");
            if(font!=null&&font.length>0)result.put("font",android.util.Base64.encodeToString(font,android.util.Base64.NO_WRAP));
            for(String name:new String[]{"CaptionFont","IconFont","MenuFont","MessageFont","SmCaptionFont","StatusFont"}) {
                byte[] value=reg.getHexValues("Control Panel\\Desktop\\WindowMetrics",name);
                if(value!=null&&value.length>0)result.put(name,android.util.Base64.encodeToString(value,android.util.Base64.NO_WRAP));
            }
        }
        try(WineRegistryEditor reg=new WineRegistryEditor(system)) {
            result.put("windows",reg.getStringValue("Software\\Microsoft\\Windows NT\\CurrentVersion","ProductName",""));
        }
        return result;
    }
    private static void stageRegistry(Context context,Container c,JSONObject data,Map<File,byte[]> writes) throws Exception {
        Path tmp=Files.createTempDirectory(context.getCacheDir().toPath(),"env-reg-");
        File root=tmp.toFile(), wine=new File(root,".wine");
        if(!wine.mkdir())throw problem("Không tạo được thư mục tạm.");
        File user=inside(c.getRootDir(),".wine/user.reg"),system=inside(c.getRootDir(),".wine/system.reg");
        File u=new File(wine,"user.reg"),s=new File(wine,"system.reg");
        try {
            if(!user.isFile()||!system.isFile())throw problem("Môi trường chưa có registry Wine.");
            Files.copy(user.toPath(),u.toPath());Files.copy(system.toPath(),s.toPath());
            try(WineRegistryEditor reg=new WineRegistryEditor(u)) {
                int dpi=data.getInt("dpi");
                if(dpi<48||dpi>768)throw problem("DPI không hợp lệ.");
                String mouse=data.getString("mouse");
                if(!Arrays.asList("disable","enable","force").contains(mouse))throw problem("Cấu hình chuột không hợp lệ.");
                reg.setDwordValue("Control Panel\\Desktop","LogPixels",dpi);
                reg.setStringValue("Software\\Wine\\DirectInput","MouseWarpOverride",mouse);
                for(String name:new String[]{"CaptionFont","IconFont","MenuFont","MessageFont","SmCaptionFont","StatusFont"})
                    if(data.has(name)) {
                        byte[] font=android.util.Base64.decode(data.getString(name),android.util.Base64.DEFAULT);
                        if(font.length>256)throw problem("Phông chữ không hợp lệ.");
                        reg.setHexValues("Control Panel\\Desktop\\WindowMetrics",name,font);
                    }
            }
            writes.put(user,readFile(u));
            String product=data.getString("windows").replace("Microsoft ","").replace(" Pro","");
            WinVersions.WinVersion[] versions=WinVersions.getWinVersions();
            for(int i=0;i<versions.length;i++)if(versions[i].description.equals(product)) {
                Container temp=new Container(c.id);temp.setRootDir(root);WineUtils.setWinVersion(temp,i);
                writes.put(system,readFile(s));break;
            }
        }finally {u.delete();s.delete();wine.delete();root.delete();}
    }
    private static String sharedRelative(String value,File shared) throws IOException {
        String path=value;
        if(path.startsWith("/sdcard/"))path=shared.getPath()+path.substring(7);
        if(path.startsWith("/storage/emulated/0/"))path=shared.getPath()+path.substring("/storage/emulated/0".length());
        String base=shared.getCanonicalPath()+"/";
        if(!path.startsWith(base))return null;
        String rel=path.substring(base.length());
        if(!safeRelative(rel)||rel.startsWith("Android/"))return null;
        return rel;
    }
    static boolean configFile(String name,String relative) {
        String lower=relative.toLowerCase(Locale.ROOT);
        if(lower.matches(".*\\.(exe|dll|so|apk|zip|7z|rar|tar|gz|bat|cmd|sh|lnk|desktop|jar|msi|com|bin|img|iso)$"))return false;
        return lower.matches(".*\\.(box64rc|box86rc|rc|ini|cfg|conf|config|json|xml|txt|toml|yaml|yml|properties|reg)$")
            ||name.endsWith("RCFILE")||name.endsWith("_CONFIG_FILE")||name.endsWith("_CONFIG");
    }
    private static void scanEnv(String raw,File shared,Set<String> result) throws IOException {
        if(raw==null||raw.isEmpty())return;
        EnvVars vars;
        try {vars=new EnvVars(raw);}catch(RuntimeException invalid){throw problem("Biến môi trường không hợp lệ; hãy kiểm tra cấu hình đã lưu.");}
        for(String name:vars) {
            String rel=sharedRelative(vars.get(name),shared);
            if(rel!=null&&configFile(name,rel))result.add(rel);
        }
    }
    private static Set<String> referencedFiles(JSONObject config,Map<String,byte[]> entries,Map<String,String> presets,File shared) throws IOException {
        Set<String> paths=new LinkedHashSet<>();
        scanEnv(config.optString("envVars"),shared,paths);
        for(Map.Entry<String,byte[]> e:entries.entrySet())if(e.getKey().startsWith(DESKTOP)&&e.getKey().endsWith(".desktop"))
            scanEnv(shortcutExtra(string(e.getValue()),"envVars"),shared,paths);
        for(String record:presets.values())scanEnv(record.split("\\|",3)[2],shared,paths);
        return paths;
    }
    public static String export(Context context,Container container,Uri uri) throws Exception {
        Map<String,byte[]> entries=new LinkedHashMap<>();
        JSONObject config=new JSONObject(string(readFile(container.getConfigFile())));
        stripPrefixStateExtraData(config);
        add(entries,CONFIG,bytes(config.toString()));
        collectDesktop(desktop(container),"",entries,0);collectIcons(container,entries);
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(context);
        Map<String,String> known=presets(prefs.getString(PRESETS,"")),selected=new LinkedHashMap<>();
        for(String id:presetIds(config,entries)) {
            if(!known.containsKey(id))throw problem("Không tìm thấy cấu hình Box64: "+id);
            selected.put(id,known.get(id));
        }
        File shared=Environment.getExternalStorageDirectory().getCanonicalFile();
        JSONArray external=new JSONArray();List<String> missing=new ArrayList<>();
        for(String rel:referencedFiles(config,entries,selected,shared)) {
            File file=inside(shared,rel);
            if(!file.isFile()||!file.canRead()) {missing.add(file.getPath());continue;}
            String key=EXTERNAL+external.length();
            add(entries,key,readFile(file));external.put(new JSONObject().put("entry",key).put("path",rel));
        }
        File wallpaper=WineThemeManager.getUserWallpaperFile(context);
        if(new WineThemeManager.ThemeInfo(container.getDesktopTheme()).wallpaperId.equals("user-wallpaper")&&wallpaper.isFile())
            add(entries,WALLPAPER,readFile(wallpaper));
        JSONObject manifest=new JSONObject().put("format","winlator-environment").put("version",1)
            .put("preferences",snapshotPrefs(prefs)).put("presets",new JSONObject(selected))
            .put("external",external).put("missing",new JSONArray(missing)).put("registry",registry(container));
        add(entries,MANIFEST,bytes(manifest.toString()));
        try(OutputStream output=context.getContentResolver().openOutputStream(uri,"wt")) {
            if(output==null)throw problem("Không mở được tệp xuất.");
            try(ZipOutputStream zip=new ZipOutputStream(output)) {
                for(Map.Entry<String,byte[]> e:entries.entrySet()) {
                    zip.putNextEntry(new ZipEntry(e.getKey()));zip.write(e.getValue());zip.closeEntry();
                }
            }
        }
        return "Đã xuất thành công."
            +(missing.isEmpty()?"":"\nKhông sao lưu được "+missing.size()+" tệp:\n"+String.join("\n",missing));
    }
    static Map<String,byte[]> readArchive(InputStream in) throws IOException {
        Map<String,byte[]> entries=new LinkedHashMap<>();
        try(ZipInputStream zip=new ZipInputStream(in)) {
            ZipEntry e;
            while((e=zip.getNextEntry())!=null) {
                if(e.isDirectory()||!safeRelative(e.getName()))throw problem("Mục ZIP không hợp lệ.");
                add(entries,e.getName(),read(zip,MAX_FILE));zip.closeEntry();
            }
        }
        return entries;
    }
    private static byte[] required(Map<String,byte[]> entries,String name) throws IOException {
        byte[] data=entries.get(name);if(data==null)throw problem("Thiếu dữ liệu: "+name);return data;
    }
    private static void writeFile(File target,byte[] data) throws IOException {
        if(data==null) {Files.deleteIfExists(target.toPath());return;}
        File parent=target.getParentFile();
        if(!parent.isDirectory()&&!parent.mkdirs())throw problem("Không tạo được thư mục: "+parent);
        Path tmp=Files.createTempFile(parent.toPath(),".winlator-backup-",".tmp");
        try {
            Files.write(tmp,data);
            Files.move(tmp,target.toPath(),StandardCopyOption.REPLACE_EXISTING);
        }finally {Files.deleteIfExists(tmp);}
    }
    private static void commit(Map<File,byte[]> writes,SharedPreferences.Editor prefs) throws IOException {
        Map<File,byte[]> previous=new LinkedHashMap<>();long total=0;
        for(File dest:writes.keySet()) {
            if(dest.exists()&&!dest.isFile())throw problem("Đích không phải tệp: "+dest);
            byte[] old=dest.isFile()?readFile(dest):null;
            if(old!=null)total+=old.length;
            if(total>MAX_TOTAL)throw problem("Cấu hình cũ quá lớn để sao lưu an toàn.");
            previous.put(dest,old);
        }
        List<File> changed=new ArrayList<>();
        try {
            for(Map.Entry<File,byte[]> e:writes.entrySet()) {
                changed.add(e.getKey());writeFile(e.getKey(),e.getValue());
            }
            if(!prefs.commit())throw problem("Không lưu được tùy chọn dùng chung.");
        }catch(Exception failure) {
            boolean rollback=true;
            Collections.reverse(changed);
            for(File dest:changed)try {writeFile(dest,previous.get(dest));}catch(Exception ignored){rollback=false;}
            throw problem((rollback?"Đã hoàn tác các tệp đã ghi. ":"Không thể hoàn tác toàn bộ tệp. ")+failure.getMessage());
        }
    }
    public static RestoreResult restoreNew(Context context,ContainerManager manager,Uri uri) throws Exception {
        Map<String,byte[]> entries=openArchive(context,uri);
        JSONObject manifest=parseManifest(entries);
        JSONObject config=parseConfig(context,entries);
        JSONObject seed=new JSONObject();
        seed.put("name",config.getString("name"));
        if(config.has("wineVersion"))seed.put("wineVersion",config.getString("wineVersion"));
        Container created=manager.createContainerSync(seed);
        if(created==null)throw problem("Không tạo được môi trường mới.");
        try {
            String message=restoreParsed(context,created,entries,manifest,config);
            return new RestoreResult(created.id,message);
        }catch(Exception failure) {
            manager.removeContainerSync(created);
            throw failure;
        }
    }
    private static Map<String,byte[]> openArchive(Context context,Uri uri) throws IOException {
        try(InputStream in=context.getContentResolver().openInputStream(uri)) {
            if(in==null)throw problem("Không mở được bản sao lưu.");
            return readArchive(in);
        }
    }
    private static JSONObject parseManifest(Map<String,byte[]> entries) throws Exception {
        JSONObject manifest=new JSONObject(string(required(entries,MANIFEST)));
        if(!"winlator-environment".equals(manifest.getString("format"))||manifest.getInt("version")!=1)
            throw problem("Định dạng sao lưu không được hỗ trợ.");
        return manifest;
    }
    private static JSONObject parseConfig(Context context,Map<String,byte[]> entries) throws Exception {
        JSONObject config=new JSONObject(string(required(entries,CONFIG)));
        for(String key:new String[]{"name","screenSize","envVars","graphicsDriver","dxwrapper","audioDriver","drives","box64Preset","desktopTheme"})config.getString(key);
        stripPrefixStateExtraData(config);
        resolveWineVersion(context,config);
        int cores=Runtime.getRuntime().availableProcessors();
        if(config.has("cpuList"))config.put("cpuList",normalizeCpuList(config.optString("cpuList",""),cores));
        if(config.has("cpuListWoW64"))config.put("cpuListWoW64",normalizeCpuList(config.optString("cpuListWoW64",""),cores));
        return config;
    }
    public static String restore(Context context,Container container,Uri uri) throws Exception {
        Map<String,byte[]> entries=openArchive(context,uri);
        JSONObject manifest=parseManifest(entries);
        JSONObject config=parseConfig(context,entries);
        return restoreParsed(context,container,entries,manifest,config);
    }
    private static String restoreParsed(Context context,Container container,Map<String,byte[]> entries,JSONObject manifest,JSONObject config) throws Exception {
        config.put("id",container.id);
        // Parse using production rules before touching existing files.
        Container candidate=new Container(container.id);candidate.setRootDir(container.getRootDir());candidate.loadData(new JSONObject(config.toString()));
        JSONObject savedPresets=manifest.getJSONObject("presets");
        Map<String,String> sourcePresets=new LinkedHashMap<>();
        for(Iterator<String> it=savedPresets.keys();it.hasNext();) {
            String id=it.next(),record=savedPresets.getString(id);
            if(!presets(record).containsKey(id)||record.contains(","))throw problem("Cấu hình Box64 không hợp lệ.");
            sourcePresets.put(id,record);
        }
        if(!sourcePresets.keySet().equals(presetIds(config,entries)))throw problem("Thiếu cấu hình Box64.");
        SharedPreferences prefs=PreferenceManager.getDefaultSharedPreferences(context);
        Map<String,String> local=presets(prefs.getString(PRESETS,""));Map<String,String> remap=new LinkedHashMap<>();
        for(Map.Entry<String,String> e:sourcePresets.entrySet()) {
            String id=e.getKey(),record=e.getValue(),chosen=id;
            if(local.containsKey(id)&&!local.get(id).equals(record)) {
                int next=1;while(local.containsKey("CUSTOM-"+next)||sourcePresets.containsKey("CUSTOM-"+next))next++;
                chosen="CUSTOM-"+next;record=chosen+record.substring(id.length());
            }
            local.put(chosen,record);remap.put(id,chosen);
        }
        String oldPreset=config.getString("box64Preset");
        if(remap.containsKey(oldPreset))config.put("box64Preset",remap.get(oldPreset));
        Map<File,byte[]> writes=new LinkedHashMap<>();
        File shared=Environment.getExternalStorageDirectory().getCanonicalFile();
        Set<String> refs=referencedFiles(config,entries,sourcePresets,shared);
        Set<String> used=new HashSet<>(Arrays.asList(MANIFEST,CONFIG));
        JSONArray external=manifest.getJSONArray("external");
        Set<String> restored=new HashSet<>();
        for(int i=0;i<external.length();i++) {
            JSONObject item=external.getJSONObject(i);String key=item.getString("entry"),rel=item.getString("path");
            if(!key.equals(EXTERNAL+i)||!refs.contains(rel)||!restored.add(rel))throw problem("Tệp ngoài không thuộc cấu hình.");
            writes.put(inside(shared,rel),required(entries,key));used.add(key);
        }
        // Overwrite only shortcuts, not other Desktop contents.
        Map<String,byte[]> previousDesktop=new LinkedHashMap<>();
        collectDesktop(desktop(container),"",previousDesktop,0);
        for(String key:previousDesktop.keySet())writes.put(inside(desktop(container),key.substring(DESKTOP.length())),null);
        Set<String> allowedIcons=new HashSet<>();
        for(Map.Entry<String,byte[]> e:entries.entrySet())if(e.getKey().startsWith(DESKTOP)) {
            String rel=e.getKey().substring(DESKTOP.length());
            if(!shortcutFile(rel))throw problem("Tệp lối tắt không hợp lệ.");
            byte[] data=e.getValue();
            if(rel.endsWith(".desktop")) {
                String content=string(data);
                if(!content.startsWith("[Desktop Entry]")&&!content.contains("\n[Desktop Entry]"))throw problem("Nội dung lối tắt không hợp lệ.");
                String name=iconName(content);if(!name.isEmpty())allowedIcons.add(name);
                data=bytes(replaceShortcutPreset(content,remap));
            }
            writes.put(inside(desktop(container),rel),data);used.add(e.getKey());
        }
        for(Map.Entry<String,byte[]> e:entries.entrySet())if(e.getKey().startsWith(ICONS)) {
            String[] parts=e.getKey().split("/",-1);
            if(parts.length!=3||!allowedIcons.contains(parts[2]))throw problem("Biểu tượng không hợp lệ.");
            int size=Integer.parseInt(parts[1]);boolean supported=false;
            for(int known:ICON_SIZES)if(known==size)supported=true;
            if(!supported)throw problem("Kích thước biểu tượng không hợp lệ.");
            writes.put(inside(container.getIconsDir(size),parts[2]),e.getValue());used.add(e.getKey());
        }
        if(entries.containsKey(WALLPAPER)) {
            if(!new WineThemeManager.ThemeInfo(config.getString("desktopTheme")).wallpaperId.equals("user-wallpaper"))throw problem("Hình nền không thuộc cấu hình.");
            writes.put(WineThemeManager.getUserWallpaperFile(context).getCanonicalFile(),entries.get(WALLPAPER));used.add(WALLPAPER);
        }
        if(!used.equals(entries.keySet()))throw problem("Bản sao lưu chứa mục không xác định.");
        stageRegistry(context,container,manifest.getJSONObject("registry"),writes);
        writes.put(inside(container.getRootDir(),".container"),bytes(config.toString()));
        SharedPreferences.Editor editor=prefs.edit();applyPrefs(editor,manifest.getJSONObject("preferences"));
        editor.putString(PRESETS,String.join(",",local.values()));
        commit(writes,editor);
        Set<String> missing=new LinkedHashSet<>(refs);missing.removeAll(restored);
        return "Đã khôi phục thành công."
            +(missing.isEmpty()?"":"\nThiếu "+missing.size()+" tệp cấu hình bên ngoài:\n"+String.join("\n",missing));
    }
}
