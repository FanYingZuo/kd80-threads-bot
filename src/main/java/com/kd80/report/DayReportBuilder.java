package com.kd80.report;

import com.kd80.domain.Bar;
import com.kd80.domain.Signal;
import com.kd80.domain.StockInfo;
import com.kd80.pipeline.MarketDataSource;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.*;

/** 由資料庫狀態與行情組出當日戰報的資料。不寫入任何東西。 */
public final class DayReportBuilder {
    private DayReportBuilder() { }

    /** 勝率統計的起始日：v4 規則從 11/30 起算，之前的訊號（11/27 的 v2）不計入累計交易。 */
    public static final LocalDate STATS_START = LocalDate.of(2026, 11, 30);

    /**
     * @param src 行情：用來算全市場基準與訊號日是否漲停。只會用到 date（含）以前的日K
     */
    public static DayReport build(SignalStore store, MarketDataSource src, LocalDate date, int dayNumber) {
        List<DayReport.Pick> picks = new ArrayList<>();
        List<DayReport.Result> results = new ArrayList<>();
        List<Signal> settled = new ArrayList<>();
        int cum = 0;
        for (Signal s : store.allSignals()) {
            if (!s.signalDate.isAfter(date)) cum++;
            if (s.signalDate.equals(date)) picks.add(new DayReport.Pick(s.stockName, s.stockCode, s.chgPct, s.cost, s.kClose));
            if (date.equals(s.nextDate)) {
                results.add(new DayReport.Result(s.stockName, s.stockCode, s.status == Signal.Status.NO_TRADE, s.rOpen, s.rHigh, s.limitFlag));
            }
            // 累計交易只算 v4 規則的訊號（11/30 起）；11/27 之前的 v2 訊號不計入勝率
            if (s.signalDate.isBefore(STATS_START)) continue;
            if (s.status == Signal.Status.DONE && !s.nextDate.isAfter(date)) settled.add(s);
        }
        int win = (int) settled.stream().filter(s -> s.vote).count();
        return new DayReport(date, dayNumber, picks, cum, results, bucketStats(settled), win, settled.size(),
                Performance.compute(trades(settled, store, src)));
    }

    /** STAT-002：每個區間的獲利筆數與已結算總筆數（取代只數獲利票的 v_vote_tally）。 */
    static Map<String, Map<String, DayReport.Cell>> bucketStats(List<Signal> settled) {
        Map<String, Map<String, DayReport.Cell>> out = new LinkedHashMap<>();
        for (Signal s : settled) {
            for (Map.Entry<String, String> e : s.buckets.entrySet()) {
                out.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>())
                        .merge(e.getValue(), new DayReport.Cell(s.vote ? 1 : 0, 1),
                                (a, b) -> new DayReport.Cell(a.wins() + b.wins(), a.total() + b.total()));
            }
        }
        return out;
    }

    private static List<Performance.Trade> trades(List<Signal> settled, SignalStore store, MarketDataSource src) {
        Set<String> closeTriggers = new HashSet<>();
        for (String e : store.events()) if (e.endsWith(" CLOSE_TRIGGER")) closeTriggers.add(e.substring(0, e.lastIndexOf(' ')));
        Map<LocalDate, double[]> bench = new HashMap<>();
        List<Performance.Trade> out = new ArrayList<>();
        for (Signal s : settled) {
            double[] b = bench.computeIfAbsent(s.signalDate, d -> benchmark(src, d, s.nextDate));
            boolean limitUp = src.bar(s.stockCode, s.signalDate).map(x -> x.close() >= x.limitUp()).orElse(false);
            out.add(new Performance.Trade(s.signalDate, s.nextDate, s.rOpen, s.rClose, s.vote, b[0], b[1],
                    closeTriggers.contains(s.signalDate + " " + s.stockCode), limitUp));
        }
        return out;
    }

    /** BENCH-001：同一個訊號日 → 結算日，全市場（同一個股票池）每檔的隔夜報酬。 */
    private static double[] benchmark(MarketDataSource src, LocalDate day, LocalDate next) {
        List<Double> overnight = new ArrayList<>();
        for (StockInfo st : src.stocks()) {
            Optional<Bar> a = src.bar(st.code(), day), b = src.bar(st.code(), next);
            if (a.isEmpty() || b.isEmpty() || a.get().close() <= 0 || b.get().open() <= 0) continue;
            overnight.add((b.get().open() - a.get().close()) / a.get().close() * 100);
        }
        return Performance.benchmark(overnight, next);
    }
}
