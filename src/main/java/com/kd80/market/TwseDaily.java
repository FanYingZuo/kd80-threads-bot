package com.kd80.market;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * 把證交所 OpenAPI 的兩份回應整理成「上市普通股日K」。純函式，不連網路。
 * 普通股的判斷：代號在上市公司基本資料（t187ap03_L）裡，而且產業別不是 91（台灣存託憑證 TDR）。
 * 這樣 ETF、特別股、TDR 都不會收進來。
 */
public final class TwseDaily {
    private TwseDaily() { }

    private static final String TDR_INDUSTRY = "91";

    /** volume 單位：張（成交股數 ÷ 1000，捨去零股）。價格保留官方原值。 */
    public record Row(String code, String name, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, long volume) { }

    /** 沒有收進日K的普通股，type 是 data_issues.error_type。 */
    public record Issue(String code, String type, String detail) { }

    public record Result(LocalDate date, List<Row> rows, List<Issue> issues, String source) { }

    public static Set<String> commonStockCodes(String companyJson) {
        Set<String> codes = new HashSet<>();
        for (Map<String, String> m : FlatJson.parse(companyJson)) {
            String code = field(m, "公司代號");
            if (!field(m, "產業別").equals(TDR_INDUSTRY)) codes.add(code);
        }
        return codes;
    }

    public static Result parse(String quoteJson, Set<String> commonStocks) {
        return parseRows(FlatJson.parse(quoteJson), commonStocks, "TWSE_OPENAPI");
    }

    /** 已整理成 OpenAPI 欄位名稱（Date、Code、OpeningPrice…）的行情列。 */
    public static Result parseRows(List<Map<String, String>> quotes, Set<String> commonStocks, String source) {
        LocalDate date = null;
        List<Row> rows = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        for (Map<String, String> m : quotes) {
            LocalDate d = rocDate(field(m, "Date"));
            if (date == null) date = d;
            else if (!date.equals(d)) throw new IllegalArgumentException("同一份行情出現兩個日期：" + date + "、" + d);

            String code = field(m, "Code");
            if (!commonStocks.contains(code)) continue;
            String o = field(m, "OpeningPrice"), h = field(m, "HighestPrice"), l = field(m, "LowestPrice"),
                    c = field(m, "ClosingPrice"), v = field(m, "TradeVolume");
            if (o.isEmpty() || h.isEmpty() || l.isEmpty() || c.isEmpty()) {
                issues.add(new Issue(code, "INCOMPLETE_DATA", code + " 沒有開高低收（成交股數 " + v + "）"));
                continue;
            }
            try {
                Row r = new Row(code, field(m, "Name"), new BigDecimal(o), new BigDecimal(h), new BigDecimal(l),
                        new BigDecimal(c), Long.parseLong(v) / 1000);
                if (r.low().signum() <= 0 || r.low().compareTo(r.open().min(r.close())) > 0
                        || r.high().compareTo(r.open().max(r.close())) < 0 || r.volume() < 0)
                    issues.add(new Issue(code, "INVALID_DATA", code + " 開高低收不合理：" + o + "/" + h + "/" + l + "/" + c));
                else rows.add(r);
            } catch (NumberFormatException e) {
                issues.add(new Issue(code, "INVALID_DATA", code + " 數字格式錯誤：" + o + "/" + h + "/" + l + "/" + c + "/" + v));
            }
        }
        if (date == null) throw new IllegalArgumentException("行情回應是空的");
        return new Result(date, rows, issues, source);
    }

    /** 民國日期 1151126 → 2026-11-26 */
    static LocalDate rocDate(String s) {
        if (!s.matches("\\d{7}")) throw new IllegalArgumentException("日期格式不符：" + s);
        return LocalDate.of(Integer.parseInt(s.substring(0, 3)) + 1911,
                Integer.parseInt(s.substring(3, 5)), Integer.parseInt(s.substring(5)));
    }

    private static String field(Map<String, String> m, String key) {
        String v = m.get(key);
        if (v == null) throw new IllegalArgumentException("回應缺少欄位：" + key);
        return v.trim();
    }
}
