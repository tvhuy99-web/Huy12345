package com.winlator.container;

import com.winlator.core.WineUtils;
import com.winlator.core.StringUtils;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.FileAlreadyExistsException;
import java.util.Locale;

/** Creates a desktop entry for an existing executable, never changes the executable. */
public final class ShortcutCreator {
    public enum Result { CREATED, EXISTS, INVALID_NAME, UNAVAILABLE }
    private ShortcutCreator() {}

    public static String suggestedName(String path) {
        String name=path.substring(path.lastIndexOf('\\')+1);
        return name.toLowerCase(Locale.ROOT).endsWith(".exe")?name.substring(0,name.length()-4):name;
    }

    public static boolean isAvailable(Container container,String path) {
        if(path==null||path.length()>2048||!path.matches("(?i)^[a-z]:\\\\[^\\r\\n\\p{Cntrl}]+\\.exe$"))return false;
        String base=suggestedName(path).toLowerCase(Locale.ROOT);
        if(java.util.Arrays.asList("wfm","winlator-launcher","nvda","nvdahelperremoteloader","explorer","services","winedevice","rpcss","start").contains(base))return false;
        String lower=path.toLowerCase(Locale.ROOT);
        if(lower.startsWith("c:\\windows\\")||lower.startsWith("c:\\winlator-nvda\\"))return false;
        try {
            String local=WineUtils.dosToUnixPath(path,container);
            return !local.isEmpty()&&new File(local).isFile();
        }catch(RuntimeException error){return false;}
    }

    public static Result create(Container container,String path,String requestedName) {
        if(!isAvailable(container,path))return Result.UNAVAILABLE;
        String name=requestedName==null?"":requestedName.trim();
        if(name.isEmpty()||name.length()>80||name.endsWith(".")||name.matches(".*[\\\\/:*?\"<>|\\p{Cntrl}].*")
                ||name.matches("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$"))return Result.INVALID_NAME;
        File desktop=new File(container.getUserDir(),"Desktop");
        if(!desktop.isDirectory()&&!desktop.mkdirs())return Result.UNAVAILABLE;
        File entry=new File(desktop,name+".desktop");
        // Existing Wine-created entries may have paired .lnk files. Never overwrite either.
        File[] existing=desktop.listFiles();
        if(existing==null)return Result.UNAVAILABLE;
        for(File file:existing)if(file.getName().equalsIgnoreCase(entry.getName())||
                file.getName().equalsIgnoreCase(name+".lnk"))return Result.EXISTS;
        String data="[Desktop Entry]\nType=Application\nName="+name+"\nExec=wine "+StringUtils.escapeDOSPath(path)
            +"\nX-Winlator-Executable="+path+"\n";
        try {
            Files.write(entry.toPath(),data.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            return Result.CREATED;
        }catch(FileAlreadyExistsException error){return Result.EXISTS;}
        catch(java.io.IOException|RuntimeException error){return Result.UNAVAILABLE;}
    }
}
