package com.kd80.market;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 證交所官網「每日收盤行情」（MI_INDEX）的解析。OpenAPI 端點有時比官網慢，這裡當備援來源。
 * 純函式，不連網路。回傳的列會轉成和 OpenAPI 相同的欄位名稱，交給 {@link TwseDaily#parseRows} 處理。
 */
public final class TwseIndexQuotes {
    private TwseIndexQuotes() { }

    public static final String URL_FORMAT =
            "https://www.twse.com.tw/exchangeReport/MI_INDEX?response=json&date=%s&type=ALLBUT0999";

    private static final String CODE = "證券代號", NAME = "證券名稱", VOLUME = "成交股數",
            OPEN = "開盤價", HIGH = "最高價", LOW = "最低價", CLOSE = "收盤價";

    /** 解析結果：date 是西元日期，rows 已轉成 OpenAPI 欄位名稱。 */
    public record Quotes(LocalDate date, List<Map<String, String>> rows) { }

    /** 該日還沒公布、休市或回應不是預期格式時回傳 null（不拋例外，讓呼叫端改用 OpenAPI）。 */
    public static Quotes parse(String json) {
        Object root;
        try {
            root = MiniJson.parse(json);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!(root instanceof Map<?, ?> top) || !"OK".equals(top.get("stat"))) return null;
        Object dateObj = top.get("date");
        if (!(dateObj instanceof String ds) || !ds.matches("\\d{8}")) return null;
        LocalDate date = LocalDate.of(Integer.parseInt(ds.substring(0, 4)),
                Integer.parseInt(ds.substring(4, 6)), Integer.parseInt(ds.substring(6, 8)));

        // 個股行情表：有「證券代號」欄位的表格中，列數最多的那一張（即全部個股）
        List<?> best = null;
        List<String> bestFields = null;
        if (top.get("tables") instanceof List<?> tables) {
            for (Object t : tables) {
                if (!(t instanceof Map<?, ?> table)) continue;
                if (!(table.get("fields") instanceof List<?> fl) || !(table.get("data") instanceof List<?> data)) continue;
                List<String> fields = new ArrayList<>();
                for (Object f : fl) fields.add(String.valueOf(f));
                if (!fields.contains(CODE) || data.isEmpty()) continue;
                if (best == null || data.size() > best.size()) {
                    best = data;
                    bestFields = fields;
                }
            }
        }
        if (best == null) return null;

        int iCode = bestFields.indexOf(CODE), iName = bestFields.indexOf(NAME), iVol = bestFields.indexOf(VOLUME),
                iOpen = bestFields.indexOf(OPEN), iHigh = bestFields.indexOf(HIGH), iLow = bestFields.indexOf(LOW),
                iClose = bestFields.indexOf(CLOSE);
        if (List.of(iCode, iName, iVol, iOpen, iHigh, iLow, iClose).contains(-1)) return null;

        String roc = String.format("%03d%02d%02d", date.getYear() - 1911, date.getMonthValue(), date.getDayOfMonth());
        List<Map<String, String>> rows = new ArrayList<>();
        for (Object r : best) {
            if (!(r instanceof List<?> cells)) return null;
            Map<String, String> m = new LinkedHashMap<>();
            m.put("Date", roc);
            m.put("Code", cell(cells, iCode));
            m.put("Name", cell(cells, iName));
            m.put("TradeVolume", cell(cells, iVol));
            m.put("OpeningPrice", cell(cells, iOpen));
            m.put("HighestPrice", cell(cells, iHigh));
            m.put("LowestPrice", cell(cells, iLow));
            m.put("ClosingPrice", cell(cells, iClose));
            rows.add(m);
        }
        return new Quotes(date, rows);
    }

    /** 去掉千分位逗號；官網用 "--" 表示沒有成交，轉成空字串，之後會被記為缺漏。 */
    private static String cell(List<?> cells, int i) {
        if (i >= cells.size() || cells.get(i) == null) return "";
        String v = String.valueOf(cells.get(i)).replace(",", "").trim();
        return v.equals("--") ? "" : v;
    }
}
