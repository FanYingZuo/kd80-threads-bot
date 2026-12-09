package com.kd80.report;

import com.kd80.indicator.Buckets;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把當日戰報組成 Threads 貼文串：第 1 則是主文（日期、股數、選股、報酬），其餘是留言（統計，每 3 項一則）。
 * 沒有資料的區塊（沒有選股、沒有昨日選股）整段不出現；統計即使是 0 也照常顯示。
 * 每則上限 500 字，放不下就自動往下拆。
 */
public final class PostComposer {
    private static final String SP = "　";     // 全形空格
    public static final int LIMIT = 500;

    private PostComposer() { }

    public static List<String> compose(DayReport r) {
        String mmdd = r.date().toString().substring(5).replace('-', '/');
        List<List<String>> blocks = new ArrayList<>();       // 每個區塊是一串不可切開的段落，第 1 段帶標題
        if (!r.picks().isEmpty()) {
            List<String> picks = new ArrayList<>();
            for (DayReport.Pick p : r.picks()) {
                picks.add("▍" + p.name() + " " + p.code() + "\n漲跌幅：" + signed(p.chgPct()) + "\n成本價：" + fix(p.cost(), 2)
                        + "\nK值：" + fix(p.kClose(), 2));
            }
            blocks.add(titled("今日選股", picks));
        }
        if (!r.results().isEmpty()) {
            List<String> results = new ArrayList<>();
            for (DayReport.Result x : r.results()) {
                String body = x.noTrade() ? "停牌，不計算報酬"
                        : "開盤報酬率 " + signed(x.rOpen()) + "\n最高報酬率 " + signed(x.rHigh()) + (x.limit().isEmpty() ? "" : "（" + x.limit() + "）");
                results.add("▍" + x.name() + " " + x.code() + "\n" + body);
            }
            blocks.add(titled("報酬", results));
        }

        List<String> posts = new ArrayList<>();
        StringBuilder cur = new StringBuilder("今日戰報 " + mmdd + " DAY " + r.dayNumber() + "\n\n股數：" + r.picks().size() + " / "
                + r.cumulativeSignals());
        for (List<String> block : blocks) {
            String whole = String.join("\n\n", block);
            if (len(cur + "\n\n" + whole) <= LIMIT) {
                cur.append("\n\n").append(whole);
                continue;
            }
            posts.add(cur.toString());                      // 放不下：區塊從新的一則開始
            cur = new StringBuilder(block.get(0));
            for (String part : block.subList(1, block.size())) {
                if (len(cur + "\n\n" + part) > LIMIT) {     // 區塊本身超過上限：在股票之間拆開
                    posts.add(cur.toString());
                    cur = new StringBuilder(part);
                } else {
                    cur.append("\n\n").append(part);
                }
            }
        }
        posts.add(cur.toString());

        // 統計：每 3 個分類一則；某則超過上限時再往下拆。全部是 0 也要顯示。
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, String> e : Buckets.TITLES.entrySet()) {
            StringBuilder sb = new StringBuilder(e.getValue());
            Map<String, Integer> counts = r.tally().getOrDefault(e.getKey(), Map.of());
            for (Buckets.Bucket b : Buckets.ALL.get(e.getKey())) {
                sb.append('\n').append(statCount(counts.getOrDefault(b.code(), 0))).append(SP).append(b.label());
            }
            sections.add(sb.toString());
        }
        String first = "統計：累計交易 " + r.settledSignals() + " 筆／獲利 " + r.winCount() + " 筆，勝率 " + winRate(r) + "%";
        List<List<String>> packs = new ArrayList<>();
        for (int i = 0; i < sections.size(); i += 3) {
            List<String> p = new ArrayList<>();
            for (String x : sections.subList(i, Math.min(i + 3, sections.size()))) {
                List<String> trial = new ArrayList<>(p);
                trial.add(x);
                String head = packs.isEmpty() ? first + "\n\n" : "";
                if (!p.isEmpty() && len(head + String.join("\n\n", trial)) > LIMIT) {
                    packs.add(p);
                    p = new ArrayList<>();
                }
                p.add(x);
            }
            packs.add(p);
        }
        for (int i = 0; i < packs.size(); i++) {
            posts.add((i == 0 ? first + "\n\n" : "") + String.join("\n\n", packs.get(i)));
        }
        return posts;
    }

    private static List<String> titled(String title, List<String> entries) {
        List<String> out = new ArrayList<>(entries);
        out.set(0, title + "\n\n" + out.get(0));
        return out;
    }

    /** 勝率 = 獲利交易數（見 ResearchPipeline.isWin）÷ 累計已結算交易數（隔日已結算、有成交），最多到小數一位，整數不顯示小數；沒有已結算的交易時為 0。 */
    public static String winRate(DayReport r) {
        if (r.settledSignals() == 0) return "0";
        String s = fix(r.winCount() * 100.0 / r.settledSignals(), 1);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** 次數用全形數字、靠左補全形空白到兩格；全形字等寬，各列的名稱才會對齊。 */
    static String statCount(int n) {
        StringBuilder sb = new StringBuilder();
        for (char c : String.valueOf(n).toCharArray()) sb.append((char) (0xFF10 + (c - '0')));
        while (sb.length() < 2) sb.insert(0, SP);
        return sb.toString();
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
