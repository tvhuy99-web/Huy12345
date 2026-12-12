package com.winlator.accessibility;

import java.util.Locale;

final class NvdaVirtualKeyboard {
    private static final Locale VI_LOCALE = Locale.forLanguageTag("vi");

    static final class Row {
        final String label;
        final String chars;

        Row(String label, String chars) {
            this.label = label;
            this.chars = chars;
        }
    }

    enum Layout {
        QWERTY("Chữ và số", 1, new Row[] {
            new Row("Hàng số", "1234567890"),
            new Row("Hàng Q", "qwertyuiop"),
            new Row("Hàng A", "asdfghjkl"),
            new Row("Hàng Z", "zxcvbnm")
        }),
        SYMBOLS("Biểu tượng", 0, new Row[] {
            new Row("Dấu câu", ".,:;!?\"'"),
            new Row("Toán và ngoặc", "()-_+=/\\[]"),
            new Row("Ký hiệu khác", "@#%&*$<>~^")
        }),
        VIETNAMESE("Tiếng Việt", 0, new Row[] {
            new Row("Nhóm A", "ăâáàảãạắằẳẵặấầẩẫậ"),
            new Row("Nhóm E", "êéèẻẽẹếềểễệ"),
            new Row("Nhóm O", "ôơóòỏõọốồổỗộớờởỡợ"),
            new Row("Nhóm U", "ưúùủũụứừửữự"),
            new Row("Nhóm I, Y, Đ", "đíìỉĩịýỳỷỹỵ")
        });

        final String label;
        final int defaultRow;
        final Row[] rows;

        Layout(String label, int defaultRow, Row[] rows) {
            this.label = label;
            this.defaultRow = defaultRow;
            this.rows = rows;
        }
    }

    enum CaseMode {
        LOWER("Chữ thường"),
        SHIFT("Viết hoa một chữ"),
        CAPS("Viết hoa liên tục");

        final String label;

        CaseMode(String label) {
            this.label = label;
        }
    }

    private Layout layout = Layout.QWERTY;
    private CaseMode caseMode = CaseMode.LOWER;
    private int row = Layout.QWERTY.defaultRow;
    private int col = 0;
    private int preferredCol = 0;

    void reset() {
        layout = Layout.QWERTY;
        caseMode = CaseMode.LOWER;
        row = layout.defaultRow;
        col = 0;
        preferredCol = 0;
    }

    Layout layout() {
        return layout;
    }

    CaseMode caseMode() {
        return caseMode;
    }

    int rowIndex() {
        return row;
    }

    int colIndex() {
        return col;
    }

    String rowLabel() {
        return layout.rows[row].label;
    }

    char currentChar() {
        char base = layout.rows[row].chars.charAt(col);
        if (layout != Layout.SYMBOLS && caseMode != CaseMode.LOWER) {
            String upper = String.valueOf(base).toUpperCase(VI_LOCALE);
            if (!upper.isEmpty()) return upper.charAt(0);
        }
        return base;
    }

    String spokenChar() {
        char ch = currentChar();
        if (Character.isUpperCase(ch)) return ch + " hoa";
        return String.valueOf(ch);
    }

    String moveHorizontal(int delta) {
        String chars = layout.rows[row].chars;
        col = Math.floorMod(col + delta, chars.length());
        preferredCol = col;
        return spokenChar();
    }

    String moveVertical(int delta) {
        Row[] rows = layout.rows;
        row = Math.floorMod(row + delta, rows.length);
        col = Math.min(preferredCol, rows[row].chars.length() - 1);
        return rowLabel() + ". " + spokenChar();
    }

    String cycleCase(int delta) {
        CaseMode[] values = CaseMode.values();
        caseMode = values[Math.floorMod(caseMode.ordinal() + delta, values.length)];
        return caseMode.label + ". " + spokenChar();
    }

    String switchLayout(int delta) {
        Layout[] values = Layout.values();
        layout = values[Math.floorMod(layout.ordinal() + delta, values.length)];
        row = layout.defaultRow;
        col = 0;
        preferredCol = 0;
        return announceCurrent();
    }

    String announceCurrent() {
        StringBuilder sb = new StringBuilder(layout.label);
        if (layout != Layout.SYMBOLS && caseMode != CaseMode.LOWER) {
            sb.append(", ").append(caseMode.label);
        }
        sb.append(". ").append(rowLabel()).append(". ").append(spokenChar());
        return sb.toString();
    }

    String displayTitle() {
        return layout.label + " • " + rowLabel() + ": " + currentChar();
    }

    char commit() {
        char ch = currentChar();
        if (caseMode == CaseMode.SHIFT && Character.isLetter(ch)) {
            caseMode = CaseMode.LOWER;
        }
        return ch;
    }
}
