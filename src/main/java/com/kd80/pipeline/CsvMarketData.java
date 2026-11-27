package com.kd80.pipeline;

import com.kd80.domain.Bar;
import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;
import com.kd80.signal.QuoteWindow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

/** 讀模擬資料 CSV（S=股票、B=日K與13:00快照）。測試與示範用，不是正式資料來源。 */
public final class CsvMarketData implements MarketDataSource {
    private final List<StockInfo> stocks = new ArrayList<>();
    private final List<LocalDate> days = new ArrayList<>();
    private final Map<String, Bar> bars = new HashMap<>();
    private final Map<String, Snapshot> snaps = new HashMap<>();

    public CsvMarketData(Path file) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            String[] f = line.split(",");
            if (f[0].equals("S")) {
                stocks.add(new StockInfo(f[2], f[3]));
            } else if (f[0].equals("B")) {
                String code = stocks.get(Integer.parseInt(f[1])).code();
                LocalDate d = LocalDate.parse(f[3]);
                if (stocks.indexOf(stocks.get(0)) == Integer.parseInt(f[1])) days.add(d);
                if (f[4].equals("0")) continue;
                bars.put(code + "@" + d, new Bar(d, num(f[5]), num(f[6]), num(f[7]), num(f[8]), (long) num(f[9]), num(f[10]), num(f[11])));
                if (f[12].equals("1")) snaps.put(code + "@" + d, new Snapshot(num(f[13]), num(f[14]), num(f[15]), num(f[16]), (long) num(f[17]),
                        QuoteWindow.START));          // 模擬資料是 13:00 的值
            }
        }
    }

    private static double num(String s) { return Double.parseDouble(s); }

    @Override public List<LocalDate> tradingDays() { return days; }

    @Override public List<StockInfo> stocks() { return stocks; }

    @Override public Optional<Bar> bar(String code, LocalDate day) { return Optional.ofNullable(bars.get(code + "@" + day)); }

    @Override public Optional<Snapshot> snapshot(String code, LocalDate day) { return Optional.ofNullable(snaps.get(code + "@" + day)); }
}
