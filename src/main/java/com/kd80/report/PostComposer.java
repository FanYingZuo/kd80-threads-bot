package com.kd80.report;

import com.kd80.indicator.Buckets;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把當日戰報組成 Threads 貼文串：第 1 則是主文（選股＋報酬），其餘是留言（統計，每 3 項一則）。
 * 每則上限 500 字，放不下就自動往下拆。
 */
public final class PostComposer {
    public static final int LIMIT = 500;
    private static final String SP = "　";     // 全形空格

    private PostComposer() { }

    public static List<String> compose(DayReport r) {
        List<String> blocks = new ArrayList<>();
        if (r.picks().isEmpty()) blocks.add("今日無符合條件股票");
        for (DayReport.Pick p : r.picks()) {
            blocks.add("▍" + p.name() + " " + p.code() + "\n漲跌幅：" + signed(p.chgPct()) + "\n成本價：" + fix(p.cost(), 2)
                    + "\nK值：" + fix(p.kClose(), 2));
        }
        blocks.add("報酬");
        if (r.results().isEmpty()) blocks.add("昨日無選股");
        for (DayReport.Result x : r.results()) {
            String body = x.noTrade() ? "停牌，不計算報酬"
                    : "開盤報酬率 " + signed(x.rOpen()) + "\n最高報酬率 " + signed(x.rHigh()) + (x.limit().isEmpty() ? "" : "（" + x.limit() + "）");
            blocks.add("▍" + x.name() + " " + x.code() + "\n" + body);
        }

        List<String> posts = new ArrayList<>();
        String mmdd = r.date().toString().substring(5).replace('-', '/');
        StringBuilder cur = new StringBuilder("今日戰報 " + mmdd + " Day(" + r.dayNumber() + ")\n\n股數：" + r.picks().size() + " / "
                + r.cumulativeSignals() + "\n\n今日選股");
        for (String b : blocks) {
            if (len(cur + "\n\n" + b) > LIMIT) {
                posts.add(cur.toString());
                cur = new StringBuilder("今日戰報（續）\n\n" + b);
            } else {
                cur.append("\n\n").append(b);
            }
        }
        posts.add(cur.toString());

        // 統計：每 3 項一則；某則超過上限時再往下拆
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, String> e : Buckets.TITLES.entrySet()) {
            StringBuilder sb = new StringBuilder(e.getValue());
            Map<String, Integer> counts = r.tally().getOrDefault(e.getKey(), Map.of());
            for (Buckets.Bucket b : Buckets.ALL.get(e.getKey())) {
                sb.append('\n').append(b.label()).append(SP).append(counts.getOrDefault(b.code(), 0));
            }
            sections.add(sb.toString());
        }
        List<List<String>> packs = new ArrayList<>();
        for (int i = 0; i < sections.size(); i += 3) {
            List<String> p = new ArrayList<>();
            for (String x : sections.subList(i, Math.min(i + 3, sections.size()))) {
                List<String> trial = new ArrayList<>(p);
                trial.add(x);
                if (!p.isEmpty() && len("統計（獲利交易 000 筆）00/00\n\n" + String.join("\n\n", trial)) > LIMIT) {
                    packs.add(p);
                    p = new ArrayList<>();
                }
                p.add(x);
            }
            packs.add(p);
        }
        for (int i = 0; i < packs.size(); i++) {
            posts.add("統計（獲利交易 " + r.winCount() + " 筆） " + (i + 1) + "/" + packs.size() + "\n\n" + String.join("\n\n", packs.get(i)));
        }
        return posts;
    }

    static int len(String t) { return t.codePointCount(0, t.length()); }

    /** 以浮點數的精確值四捨五入（和 JavaScript 的 toFixed 一致，避免 Java 對 10.015 這類值的差異）。 */
    static String fix(double x, int dp) {
        return new BigDecimal(x).setScale(dp, RoundingMode.HALF_UP).toPlainString();
    }

    static String signed(double x) {
        return (x > 0 ? "+" : x < 0 ? "−" : "") + fix(Math.abs(x), 2) + "%";
    }
}
