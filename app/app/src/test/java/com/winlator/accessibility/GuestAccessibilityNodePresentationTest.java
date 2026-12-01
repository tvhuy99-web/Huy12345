package com.winlator.accessibility;

import android.content.Context;
import com.winlator.R;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "en")
public class GuestAccessibilityNodePresentationTest {
    private GuestSnapshot.Node node(int role, int state, String name, String value, boolean click, boolean edit, boolean password) throws Exception {
        JSONObject n = new JSONObject()
                .put("id", 1)
                .put("role", role)
                .put("state", state)
                .put("name", name)
                .put("value", value)
                .put("source", "msaa")
                .put("click", click)
                .put("edit", edit)
                .put("password", password);
        JSONObject root = new JSONObject()
                .put("version", 1)
                .put("revision", 1)
                .put("result", 0)
                .put("title", "Window")
                .put("window", "1001")
                .put("limited", false)
                .put("nodes", new JSONArray().put(n))
                .put("windows", new JSONArray().put(new JSONObject().put("id", "1001").put("name", "Window")));
        return new GuestSnapshot(root.toString()).nodes.get(0);
    }

    @Test
    public void mapsAllMsaaRolesInEnglish() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        int[][] cases = {
                {0x3C, R.string.guest_role_tab_list},
                {0x25, R.string.guest_role_tab},
                {0x16, R.string.guest_role_toolbar},
                {0x17, R.string.guest_role_statusbar},
                {0x30, R.string.guest_role_progress},
                {0x33, R.string.guest_role_slider},
                {0x34, R.string.guest_role_spinbutton},
                {0x1E, R.string.guest_role_link},
                {0x03, R.string.guest_role_scrollbar},
                {0x19, R.string.guest_role_columnheader},
                {0x23, R.string.guest_role_tree},
                {0x21, R.string.guest_role_list},
        };
        for (int[] entry : cases) {
            assertEquals(entry[1], GuestAccessibilityDialog.roleString(entry[0]));
            String text = GuestAccessibilityDialog.summary(context, node(entry[0], 0, "Item", "", false, false, false));
            assertTrue(text.contains(context.getString(entry[1])));
        }
    }

    @Test
    @Config(qualifiers = "vi")
    public void mapsAllMsaaRolesInVietnamese() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x3C, 0, "Tab", "", false, false, false)).contains("Danh sách thẻ"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x25, 0, "Chung", "", true, false, false)).contains("Thẻ"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x16, 0, "Chính", "", false, false, false)).contains("Thanh công cụ"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x17, 0, "Trạng thái", "", false, false, false)).contains("Thanh trạng thái"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x30, 0, "Tải", "50%", false, false, false)).contains("Tiến độ"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x33, 0, "Âm lượng", "75", false, false, false)).contains("Thanh trượt"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x34, 0, "Số lượng", "2", false, false, false)).contains("Nút tăng giảm"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x1E, 0, "Trang chủ", "", true, false, false)).contains("Liên kết"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x03, 0, "Cuộn dọc", "", false, false, false)).contains("Thanh cuộn"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x19, 0, "Tên", "", true, false, false)).contains("Tiêu đề cột"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x23, 0, "Thư mục", "", false, false, false)).contains("Cây thư mục"));
        assertTrue(GuestAccessibilityDialog.summary(context, node(0x21, 0, "Tệp", "", false, false, false)).contains("Danh sách"));
    }

    @Test
    public void presentsAllStatesInEnglish() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        int mixedAndUnavailable = 0x01 | 0x20 | 0x02 | 0x40 | 0x04;
        String mixedSummary = GuestAccessibilityDialog.summary(
                context, node(44, mixedAndUnavailable, "Option", "", true, false, false));
        assertTrue(mixedSummary.contains("unavailable"));
        assertTrue(mixedSummary.contains("mixed"));
        assertFalse(mixedSummary.contains(", checked"));
        assertTrue(mixedSummary.contains("selected"));
        assertTrue(mixedSummary.contains("read-only"));
        assertTrue(mixedSummary.contains("Windows input focus"));

        String checkedSummary = GuestAccessibilityDialog.summary(
                context, node(44, 0x10, "Accept", "", true, false, false));
        assertTrue(checkedSummary.contains("checked"));
    }

    @Test
    @Config(qualifiers = "vi")
    public void presentsAllStatesInVietnamese() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        int states = 0x01 | 0x20 | 0x02 | 0x40 | 0x04;
        String summary = GuestAccessibilityDialog.summary(
                context, node(44, states, "Tùy chọn", "", true, false, false));
        assertTrue(summary.contains("không khả dụng"));
        assertTrue(summary.contains("đánh dấu một phần"));
        assertTrue(summary.contains("đang chọn"));
        assertTrue(summary.contains("chỉ đọc"));
        assertTrue(summary.contains("Đang có tiêu điểm nhập liệu Windows"));

        String checkedSummary = GuestAccessibilityDialog.summary(
                context, node(44, 0x10, "Đồng ý", "", true, false, false));
        assertTrue(checkedSummary.contains("đã đánh dấu"));
    }

    @Test
    public void protectedAndReadOnlyFieldsNeverAllowEditOrExposePasswordValue() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        GuestSnapshot.Node protectedByState = node(42, 0x20000000, "PIN", "123456", false, true, false);
        assertTrue(protectedByState.isProtected());
        assertEquals("", protectedByState.value);
        assertFalse(protectedByState.edit);
        assertFalse(GuestAccessibilityDialog.canEdit(protectedByState));
        String summary = GuestAccessibilityDialog.summary(context, protectedByState);
        assertFalse(summary.contains("123456"));
        assertTrue(summary.contains(context.getString(R.string.guest_password)));

        GuestSnapshot.Node readOnlyEdit = node(42, 0x40, "Log", "abc", false, true, false);
        assertTrue(readOnlyEdit.readOnly());
        assertFalse(GuestAccessibilityDialog.canEdit(readOnlyEdit));
        assertTrue(GuestAccessibilityDialog.summary(context, readOnlyEdit).contains("read-only"));

        GuestSnapshot.Node normalEdit = node(42, 0, "Name", "Alice", false, true, false);
        assertTrue(GuestAccessibilityDialog.canEdit(normalEdit));
    }
}
