package com.winlator.container;

import java.io.File;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28)
public class ShortcutCreatorTest {
    @Test public void createsNamedEntryAndPreservesTargetAndExistingShortcut() throws Exception {
        File root=Files.createTempDirectory("shortcut-test").toFile();
        Container container=new Container(1);
        container.setRootDir(root);
        File program=new File(root,".wine/drive_c/Games/Thư mục/Game.exe");
        assertTrue(program.getParentFile().mkdirs());
        assertTrue(program.createNewFile());
        String path="C:\\Games\\Thư mục\\Game.exe";
        assertEquals("Game",ShortcutCreator.suggestedName(path));
        assertEquals(ShortcutCreator.Result.INVALID_NAME,ShortcutCreator.create(container,path,"../bad"));
        assertEquals(ShortcutCreator.Result.CREATED,ShortcutCreator.create(container,path,"Trò chơi"));
        File entry=new File(container.getUserDir(),"Desktop/Trò chơi.desktop");
        assertTrue(entry.isFile());
        Shortcut shortcut=new Shortcut(container,entry);
        assertEquals(path,shortcut.path);
        assertEquals("Trò chơi",shortcut.name);
        assertEquals(ShortcutCreator.Result.EXISTS,ShortcutCreator.create(container,path,"Trò chơi"));
        assertTrue(program.isFile());
        shortcut.remove();
        assertTrue(program.isFile());
        assertFalse(entry.exists());
        assertEquals(ShortcutCreator.Result.UNAVAILABLE,ShortcutCreator.create(container,"C:\\Games\\Missing.exe","Missing"));
    }
}
