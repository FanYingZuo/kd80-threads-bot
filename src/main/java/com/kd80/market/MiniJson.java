package com.kd80.market;

import java.math.BigDecimal;
import java.util.*;

/** 最小的 JSON 解析器（核心只用 JDK）。回傳 Map、List、String、BigDecimal、Boolean 或 null。 */
final class MiniJson {
    private static final int MAX_DEPTH = 32;
    private final String s;
    private int i;

    private MiniJson(String s) { this.s = s; }

    static Object parse(String json) {
        MiniJson p = new MiniJson(json);
        Object v = p.value(0);
        p.skipSpace();
        if (p.i != p.s.length()) throw p.error("結尾有多餘內容");
        return v;
    }

    private Object value(int depth) {
        if (depth > MAX_DEPTH) throw error("巢狀太深");
        skipSpace();
        if (i >= s.length()) throw error("內容不完整");
        char c = s.charAt(i);
        if (c == '{') {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            if (eat('}')) return m;
            do {
                skipSpace();
                String key = string();
                expect(':');
                m.put(key, value(depth + 1));
            } while (eat(','));
            expect('}');
            return m;
        }
        if (c == '[') {
            i++;
            List<Object> l = new ArrayList<>();
            if (eat(']')) return l;
            do l.add(value(depth + 1)); while (eat(','));
            expect(']');
            return l;
        }
        if (c == '"') return string();
        if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
        if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
        if (s.startsWith("null", i)) { i += 4; return null; }
        int start = i;
        while (i < s.length() && "+-.eE0123456789".indexOf(s.charAt(i)) >= 0) i++;
        try {
            return new BigDecimal(s.substring(start, i));
        } catch (NumberFormatException e) {
            throw error("無法解析的值");
        }
    }

    private String string() {
        if (i >= s.length() || s.charAt(i) != '"') throw error("預期字串");
        i++;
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
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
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
        return new IllegalArgumentException("JSON 格式不符（位置 " + i + "）：" + why);
    }
}
