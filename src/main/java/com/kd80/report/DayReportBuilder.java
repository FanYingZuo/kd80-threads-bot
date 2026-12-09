package com.kd80.report;

import com.kd80.domain.Bar;
import com.kd80.domain.Signal;
import com.kd80.domain.StockInfo;
import com.kd80.indicator.KdCalculator;
import com.kd80.indicator.KdValue;
import com.kd80.pipeline.MarketDataSource;
import com.kd80.signal.TriggerRule;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.*;

/** 由資料庫狀態與行情組出當日戰報的資料。不寫入任何東西。 */
public final class DayReportBuilder {
    private DayReportBuilder() { }

    /** 勝率統計的起始日：v4 規則從 11/30 起算，之前的訊號（11/27 的 v2）不計入累計交易。 */
    public static final LocalDate STATS_START = LocalDate.of(2026, 11, 30);

    /** 使用打包在程式裡的假設登記檔（hypotheses.txt）。 */
    public static DayReport build(SignalStore store, MarketDataSource src, LocalDate date, int dayNumber) {
        return build(store, src, date, dayNumber, Hypothesis.registered());
    }

    /**
     * @param src 行情：用來算基準、持有多日的報酬、訊號日是否漲停。只會用到 date（含）以前的日K
     */
    public static DayReport build(SignalStore store, MarketDataSource src, LocalDate date, int dayNumber,
                                  List<Hypothesis> hypotheses) {
        return build(store, src, date, dayNumber, hypotheses, STATS_START);
    }

    /** @param statsStart 統計從這天（含）建立的訊號起算；正式流程固定是 {@link #STATS_START}，測試可以指定 */
    public static DayReport build(SignalStore store, MarketDataSource src, LocalDate date, int dayNumber,
                                  List<Hypothesis> hypotheses, LocalDate statsStart) {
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
            if (s.signalDate.isBefore(statsStart)) continue;
            if (s.status == Signal.Status.DONE && !s.nextDate.isAfter(date)) settled.add(s);
        }
        int win = (int) settled.stream().filter(s -> s.vote).count();

        Market m = new Market(src, date);
        Set<String> closeTriggers = new HashSet<>();
        for (String e : store.events()) if (e.endsWith(" CLOSE_TRIGGER")) closeTriggers.add(e.substring(0, e.lastIndexOf(' ')));
        Map<Signal, Performance.Trade> trades = new LinkedHashMap<>();
        for (Signal s : settled) trades.put(s, m.trade(s, closeTriggers.contains(s.signalDate + " " + s.stockCode)));

        List<DayReport.HypothesisResult> hyp = new ArrayList<>();
        for (Hypothesis h : hypotheses) {
            List<Performance.Trade> in = new ArrayList<>(), out = new ArrayList<>();
            trades.forEach((s, t) -> {
                if (s.signalDate.isBefore(h.since())) return;               // 登記前的訊號不算
                (h.matches(s.buckets) ? in : out).add(t);
            });
            hyp.add(new DayReport.HypothesisResult(h, Performance.compute(in), Performance.compute(out)));
        }
        return new DayReport(date, dayNumber, picks, cum, results, bucketStats(settled), win, settled.size(),
                Performance.compute(new ArrayList<>(trades.values())), hyp);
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

    /** 報表用的行情計算（全部只用 date 以前的日K），同一天的結果有快取。 */
    private static final class Market {
        private final MarketDataSource src;
        private final List<LocalDate> days = new ArrayList<>();
        private final Map<LocalDate, Integer> index = new HashMap<>();
        private final Map<LocalDate, double[]> bench = new HashMap<>(), highK = new HashMap<>();
        private final Map<LocalDate, Integer> marketUp = new HashMap<>();
        private Map<LocalDate, Set<String>> highKStocks;

        Market(MarketDataSource src, LocalDate date) {
            this.src = src;
            for (LocalDate d : src.tradingDays()) if (!d.isAfter(date)) { index.put(d, days.size()); days.add(d); }
        }

        Performance.Trade trade(Signal s, boolean fromClose) {
            double[] b = bench.computeIfAbsent(s.signalDate, d -> Performance.benchmark(overnight(d, s.nextDate, null)));
            double[] k = highK.computeIfAbsent(s.signalDate, d -> Performance.benchmark(overnight(d, s.nextDate, highK().getOrDefault(d, Set.of()))));
            int up = marketUp.computeIfAbsent(s.signalDate, this::marketDirection);
            boolean limitUp = src.bar(s.stockCode, s.signalDate).map(x -> x.close() >= x.limitUp()).orElse(false);
            return new Performance.Trade(s.signalDate, s.nextDate, s.rOpen, s.rClose, holdClose(s, 3), holdClose(s, 5),
                    Performance.netWin(s.rOpen), b[0], b[1], k[0], k[1], up, fromClose, limitUp);
        }

        /** 持有到訊號日之後第 n 個交易日收盤的毛報酬；還沒到或那天沒成交為 NaN。 */
        private double holdClose(Signal s, int n) {
            Integer i = index.get(s.signalDate);
            if (i == null || i + n >= days.size()) return Double.NaN;
            return src.bar(s.stockCode, days.get(i + n)).map(b -> (b.close() - s.cost) / s.cost * 100).orElse(Double.NaN);
        }

        /** BENCH-001／002：day 收盤 → next 開盤，每檔的隔夜報酬。only = null 代表全部股票。 */
        private List<Double> overnight(LocalDate day, LocalDate next, Set<String> only) {
            List<Double> out = new ArrayList<>();
            for (StockInfo st : src.stocks()) {
                if (only != null && !only.contains(st.code())) continue;
                Optional<Bar> a = src.bar(st.code(), day), b = src.bar(st.code(), next);
                if (a.isEmpty() || b.isEmpty() || a.get().close() <= 0 || b.get().open() <= 0) continue;
                out.add((b.get().open() - a.get().close()) / a.get().close() * 100);
            }
            return out;
        }

        /** 訊號日全市場等權漲跌：1 上漲、-1 下跌或平盤、0 沒有前一日資料。 */
        private int marketDirection(LocalDate day) {
            Integer i = index.get(day);
            if (i == null || i == 0) return 0;
            LocalDate prev = days.get(i - 1);
            double sum = 0;
            int n = 0;
            for (StockInfo st : src.stocks()) {
                Optional<Bar> a = src.bar(st.code(), prev), b = src.bar(st.code(), day);
                if (a.isEmpty() || b.isEmpty() || a.get().close() <= 0) continue;
                sum += b.get().close() / a.get().close() - 1;
                n++;
            }
            return n == 0 ? 0 : sum > 0 ? 1 : -1;
        }

        /**
         * BENCH-002：每天收盤 K ≥ 80 的股票（不論鎖定與成交量，歷史至少 60 根日K，和訊號的條件相同）。
         * 收盤 KD 的算法和 ResearchPipeline 相同：初始 50，9 日視窗 = 前 8 根 + 今日，停牌日跳過。
         */
        private Map<LocalDate, Set<String>> highK() {
            if (highKStocks != null) return highKStocks;
            highKStocks = new HashMap<>();
            for (StockInfo st : src.stocks()) {
                double k = 50, d = 50;
                Deque<Bar> window = new ArrayDeque<>();
                int count = 0;
                for (LocalDate day : days) {
                    Optional<Bar> ob = src.bar(st.code(), day);
                    if (ob.isEmpty()) continue;
                    Bar b = ob.get();
                    double h9 = b.high(), l9 = b.low();
                    for (Bar x : window) { h9 = Math.max(h9, x.high()); l9 = Math.min(l9, x.low()); }
                    KdValue v = KdCalculator.next(k, d, h9, l9, b.close());
                    k = v.k();
                    d = v.d();
                    if (count >= 60 && k >= TriggerRule.K_TRIGGER) highKStocks.computeIfAbsent(day, x -> new HashSet<>()).add(st.code());
                    count++;
                    window.addLast(b);
                    if (window.size() > 8) window.removeFirst();
                }
            }
            return highKStocks;
        }
    }
}
