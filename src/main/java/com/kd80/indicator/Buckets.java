package com.kd80.indicator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 統計分格。一筆訊號在每個分類只會落在一格。
 * 區間邊界：量減的區間是「(下限, 上限]」，量增的區間是「[下限, 上限)」。
 */
public final class Buckets {
    private Buckets() { }

    public static final String VOLUME = "VOLUME", MA5_DAYS = "MA5_DAYS", MA_POS = "MA_POS",
            CDP = "CDP", FIB = "FIB", BB = "BB";

    public record Bucket(String code, String label) { }

    /** 分類標題，依貼文顯示順序。 */
    public static final Map<String, String> TITLES = new LinkedHashMap<>();
    /** 各分類的區間，依貼文顯示順序。 */
    public static final Map<String, List<Bucket>> ALL = new LinkedHashMap<>();

    static {
        TITLES.put(VOLUME, "1. 買進日與前一日成交量");
        TITLES.put(MA5_DAYS, "2. 5MA 遞增天數");
        TITLES.put(MA_POS, "3. 均線位置（5MA／20MA／60MA）");
        TITLES.put(CDP, "4. CDP 區間");
        TITLES.put(FIB, "5. 費波那契區間");
        TITLES.put(BB, "6. 布林通道");

        ALL.put(VOLUME, List.of(new Bucket("DN_50P", "量減 50% 以上"), new Bucket("DN_30_50", "量減 30～50%"),
                new Bucket("DN_10_30", "量減 10～30%"), new Bucket("DN_0_10", "量減 0～10%"),
                new Bucket("UP_0_10", "量增 0～10%"), new Bucket("UP_10_30", "量增 10～30%"),
                new Bucket("UP_30_50", "量增 30～50%"), new Bucket("UP_50_100", "量增 50～100%"),
                new Bucket("UP_100_200", "量增 100～200%"), new Bucket("UP_200P", "量增 200% 以上")));
        ALL.put(MA5_DAYS, List.of(new Bucket("D0_2", "0～2 日"), new Bucket("D3_4", "3～4 日"),
                new Bucket("D5_6", "5～6 日"), new Bucket("D7_9", "7～9 日"), new Bucket("D10P", "10 日以上")));
        ALL.put(MA_POS, List.of(new Bucket("A_5_20_60", "站上 5、20、60"), new Bucket("A_5_20", "站上 5、20，跌破 60"),
                new Bucket("A_5_60", "站上 5、60，跌破 20"), new Bucket("A_20_60", "站上 20、60，跌破 5"),
                new Bucket("A_5", "站上 5，跌破 20、60"), new Bucket("A_20", "站上 20，跌破 5、60"),
                new Bucket("A_60", "站上 60，跌破 5、20"), new Bucket("A_NONE", "跌破 5、20、60")));
        ALL.put(CDP, List.of(new Bucket("GE_AH", "≥ AH"), new Bucket("NH_AH", "NH～AH"), new Bucket("MID_NH", "CDP～NH"),
                new Bucket("NL_MID", "NL～CDP"), new Bucket("LT_NL", "< NL")));
        ALL.put(FIB, List.of(new Bucket("LT_236", "回撤 < 23.6%"), new Bucket("R236_382", "回撤 23.6～38.2%"),
                new Bucket("R382_500", "回撤 38.2～50%"), new Bucket("R500_618", "回撤 50～61.8%"),
                new Bucket("GE_618", "回撤 ≥ 61.8%")));
        ALL.put(BB, List.of(new Bucket("BREAK_UP", "突破上軌"), new Bucket("UPPER", "上軌"), new Bucket("BREAK_MID", "突破中軌"),
                new Bucket("MID", "中軌"), new Bucket("ABOVE_LOWER", "下軌以上"), new Bucket("BREAK_LOWER", "跌破下軌")));
    }

    public static String label(String category, String code) {
        for (Bucket b : ALL.get(category)) if (b.code().equals(code)) return b.label();
        throw new IllegalArgumentException(category + "/" + code);
    }

    public static String volume(double v) {
        if (v <= -50) return "DN_50P";
        if (v <= -30) return "DN_30_50";
        if (v <= -10) return "DN_10_30";
        if (v < 0) return "DN_0_10";
        if (v < 10) return "UP_0_10";
        if (v < 30) return "UP_10_30";
        if (v < 50) return "UP_30_50";
        if (v < 100) return "UP_50_100";
        if (v < 200) return "UP_100_200";
        return "UP_200P";
    }

    public static String ma5Days(int days) {
        if (days <= 2) return "D0_2";
        if (days <= 4) return "D3_4";
        if (days <= 6) return "D5_6";
        if (days <= 9) return "D7_9";
        return "D10P";
    }

    /** 價格嚴格大於該均線才算「站上」。 */
    public static String maPosition(double p, double ma5, double ma20, double ma60) {
        boolean a5 = p > ma5, a20 = p > ma20, a60 = p > ma60;
        if (a5 && a20 && a60) return "A_5_20_60";
        if (a5 && a20) return "A_5_20";
        if (a5 && a60) return "A_5_60";
        if (a20 && a60) return "A_20_60";
        if (a5) return "A_5";
        if (a20) return "A_20";
        if (a60) return "A_60";
        return "A_NONE";
    }

    public static String cdp(double p, IndicatorSnapshot i) {
        if (p >= i.ah()) return "GE_AH";
        if (p >= i.nh()) return "NH_AH";
        if (p >= i.cdp()) return "MID_NH";
        if (p >= i.nl()) return "NL_MID";
        return "LT_NL";
    }

    /** 回撤比例 = (波段高 − 價) ÷ (波段高 − 波段低)；高低相同時回傳 null（不分格）。 */
    public static String fib(Double r) {
        if (r == null) return null;
        if (r < 0.236) return "LT_236";
        if (r < 0.382) return "R236_382";
        if (r < 0.5) return "R382_500";
        if (r < 0.618) return "R500_618";
        return "GE_618";
    }

    /** 由上往下判斷，符合第一個就停。突破中軌 = 昨日收盤在中軌下方、今日站上中軌。 */
    public static String bollinger(double p, IndicatorSnapshot i, double prevClose, double prevMid) {
        if (p > i.bbUpper()) return "BREAK_UP";
        if (i.percentB() >= 0.8) return "UPPER";
        if (prevClose < prevMid && p >= i.bbMid()) return "BREAK_MID";
        if (i.percentB() >= 0.5) return "MID";
        if (p >= i.bbLower()) return "ABOVE_LOWER";
        return "BREAK_LOWER";
    }
}
