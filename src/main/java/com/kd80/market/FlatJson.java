package com.kd80.market;

import java.util.*;

/** 解析證交所 OpenAPI 的回應格式：一個陣列，裡面是值全為字串的扁平物件。其他格式一律拒絕。 */
final class FlatJson {
    private final String s;
    private int i;

    private FlatJson(String s) { this.s = s; }

    static List<Map<String, String>> parse(String json) {
        FlatJson p = new FlatJson(json);
        List<Map<String, String>> out = new ArrayList<>();
        p.expect('[');
        if (!p.eat(']')) {
            do out.add(p.object()); while (p.eat(','));
            p.expect(']');
        }
        p.skipSpace();
        if (p.i != p.s.length()) throw p.error("陣列後面還有內容");
        return out;
    }

    private Map<String, String> object() {
        Map<String, String> m = new HashMap<>();
        expect('{');
        if (eat('}')) return m;
        do {
            String key = string();
            expect(':');
            m.put(key, string());
        } while (eat(','));
        expect('}');
        return m;
    }

    private String string() {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c != '\\') { b.append(c); continue; }
            if (i >= s.length()) break;
            char e = s.charAt(i++);
            switch (e) {
                case 'n' -> b.append('\n');
                case 't' -> b.append('\t');
                case 'r' -> b.append('\r');
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'u' -> {
                    if (i + 4 > s.length()) throw error("\\u 不完整");
                    b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                }
                default -> b.append(e);
            }
        }
        throw error("字串沒有結束");
    }

    private void skipSpace() {
        while (i < s.length() && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == '﻿')) i++;
    }

    private boolean eat(char c) {
        skipSpace();
        if (i < s.length() && s.charAt(i) == c) { i++; return true; }
        return false;
    }

    private void expect(char c) {
        if (!eat(c)) throw error("預期 " + c);
    }

    private IllegalArgumentException error(String why) {
        return new IllegalArgumentException("回應格式不符（位置 " + i + "）：" + why);
    }
}
