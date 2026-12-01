package com.winlator.container;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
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
    public void threeModesMigrateAndPreferExplicitMode() throws Exception {
        Container container = new Container(4);
        JSONObject data = new JSONObject().put("name", "Mode").put("wincomponents", Container.DEFAULT_WINCOMPONENTS);
        data.put("skipGraphicsRendering", true);
        container.loadData(data);
        assertEquals(GraphicsPerformanceMode.COMPATIBLE, container.getGraphicsPerformanceMode());
        data.put("skipGraphicsRendering", false);
        container.loadData(data);
        assertEquals(GraphicsPerformanceMode.NORMAL, container.getGraphicsPerformanceMode());
        data.put("graphicsPerformanceMode", "maximum");
        container.loadData(data);
        assertEquals(GraphicsPerformanceMode.MAXIMUM, container.getGraphicsPerformanceMode());
        assertTrue(container.isSkipGraphicsRendering());
        data.put("graphicsPerformanceMode", "unrecognized");
        container.loadData(data);
        assertEquals(GraphicsPerformanceMode.NORMAL, container.getGraphicsPerformanceMode());
    }

    @Test
    public void onlyMaximumLimitsDesktopAndNeverUpscales() {
        assertArrayEquals(new int[]{1280,720}, GraphicsPerformanceMode.NORMAL.limitSize(1280,720));
        assertArrayEquals(new int[]{1280,720}, GraphicsPerformanceMode.COMPATIBLE.limitSize(1280,720));
        assertArrayEquals(new int[]{640,480}, GraphicsPerformanceMode.MAXIMUM.limitSize(1280,720));
        assertArrayEquals(new int[]{480,640}, GraphicsPerformanceMode.MAXIMUM.limitSize(720,1280));
        assertArrayEquals(new int[]{400,240}, GraphicsPerformanceMode.MAXIMUM.limitSize(400,240));
        assertFalse(GraphicsPerformanceMode.COMPATIBLE.isMaximum());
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
