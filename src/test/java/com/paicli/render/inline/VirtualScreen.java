package com.paicli.render.inline;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试用的极简终端：按渲染层实际用到的那几个控制序列回放输出，得到屏幕上最后留下的每一行。
 *
 * <p>活动区只擦自己画的行，对错要看「回放之后屏幕上剩什么」，比对输出字符串看不出来。
 * 支持 \r、\n（按终端 ONLCR 当回车换行）、ESC[nA、ESC[r;cH、ESC[2K、ESC[K、ESC[J、ESC 7/8，
 * 其余序列（颜色、光标显隐、滚动区）忽略。不处理宽字符和自动折行，测试里的行都比屏幕窄。</p>
 */
final class VirtualScreen {

    private final List<StringBuilder> rows = new ArrayList<>();
    private int row;
    private int col;
    private int savedRow;
    private int savedCol;

    static VirtualScreen replay(String output) {
        VirtualScreen screen = new VirtualScreen();
        screen.feed(output);
        return screen;
    }

    /** 去掉行尾空白后的每一行，末尾的空行不算。 */
    List<String> lines() {
        List<String> result = new ArrayList<>();
        for (StringBuilder line : rows) {
            result.add(line.toString().stripTrailing());
        }
        while (!result.isEmpty() && result.get(result.size() - 1).isEmpty()) {
            result.remove(result.size() - 1);
        }
        return result;
    }

    private void feed(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\u001b') {
                i = escape(text, i);
            } else if (ch == '\r') {
                col = 0;
            } else if (ch == '\n') {
                row++;
                col = 0;
            } else {
                put(ch);
            }
        }
    }

    private int escape(String text, int start) {
        if (start + 1 >= text.length()) {
            return start;
        }
        char next = text.charAt(start + 1);
        if (next == '7') {
            savedRow = row;
            savedCol = col;
            return start + 1;
        }
        if (next == '8') {
            row = savedRow;
            col = savedCol;
            return start + 1;
        }
        if (next != '[') {
            return start + 1;
        }
        int i = start + 2;
        StringBuilder params = new StringBuilder();
        while (i < text.length() && !Character.isLetter(text.charAt(i))) {
            params.append(text.charAt(i));
            i++;
        }
        if (i >= text.length()) {
            return i;
        }
        char command = text.charAt(i);
        String p = params.toString();
        switch (command) {
            case 'A' -> row = Math.max(0, row - number(p, 1));
            case 'H' -> {
                String[] parts = p.split(";");
                row = Math.max(0, number(parts[0], 1) - 1);
                col = parts.length > 1 ? Math.max(0, number(parts[1], 1) - 1) : 0;
            }
            case 'K' -> {
                StringBuilder line = line(row);
                if ("2".equals(p)) {
                    line.setLength(0);
                } else if (line.length() > col) {
                    line.setLength(col);
                }
            }
            case 'J' -> {
                StringBuilder line = line(row);
                if (line.length() > col) {
                    line.setLength(col);
                }
                for (int r = row + 1; r < rows.size(); r++) {
                    rows.get(r).setLength(0);
                }
            }
            default -> {
                // 颜色、光标显隐、滚动区等与屏幕内容无关
            }
        }
        return i;
    }

    private static int number(String value, int fallback) {
        if (value == null || value.isBlank() || value.startsWith("?")) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void put(char ch) {
        StringBuilder line = line(row);
        while (line.length() < col) {
            line.append(' ');
        }
        if (col < line.length()) {
            line.setCharAt(col, ch);
        } else {
            line.append(ch);
        }
        col++;
    }

    private StringBuilder line(int index) {
        while (rows.size() <= index) {
            rows.add(new StringBuilder());
        }
        return rows.get(index);
    }
}
