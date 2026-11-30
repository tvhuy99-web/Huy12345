package com.winlator.container;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ContainerPerformanceModeTest {
    @Test
    public void skipGraphicsRenderingDefaultsToTrue() {
        Container container = new Container(1);
        assertTrue(container.isSkipGraphicsRendering());
    }

    @Test
    public void loadsAndPersistsSkipGraphicsRenderingFlag() throws Exception {
        Container container = new Container(2);
        JSONObject disabledJson = new JSONObject();
        disabledJson.put("name", "Test");
        disabledJson.put("wincomponents", Container.DEFAULT_WINCOMPONENTS);
        disabledJson.put("skipGraphicsRendering", false);

        container.loadData(disabledJson);
        assertFalse(container.isSkipGraphicsRendering());

        JSONObject enabledJson = new JSONObject();
        enabledJson.put("name", "Test");
        enabledJson.put("wincomponents", Container.DEFAULT_WINCOMPONENTS);
        enabledJson.put("skipGraphicsRendering", true);

        container.loadData(enabledJson);
        assertTrue(container.isSkipGraphicsRendering());
    }

    @Test
    public void legacyContainerJsonWithoutFlagKeepsDefaultTrue() throws Exception {
        Container container = new Container(3);
        JSONObject legacyJson = new JSONObject();
        legacyJson.put("name", "Legacy");
        legacyJson.put("wincomponents", Container.DEFAULT_WINCOMPONENTS);

        container.loadData(legacyJson);
        assertTrue(container.isSkipGraphicsRendering());
        assertEquals(Container.SCREEN_ORIENTATION_PORTRAIT, container.getScreenOrientation());

        legacyJson.put("screenOrientation", Container.SCREEN_ORIENTATION_LANDSCAPE);
        container.loadData(legacyJson);
        assertEquals(Container.SCREEN_ORIENTATION_LANDSCAPE, container.getScreenOrientation());
    }
}
