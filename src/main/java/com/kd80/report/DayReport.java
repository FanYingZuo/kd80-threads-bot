package com.kd80.report;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * @param buckets    分類 → 區間 → 該區間已結算交易的獲利筆數與總筆數（STAT-002）
 * @param perf       已結算交易的績效（PERF-001）
 * @param hypotheses 預先登記的假設與目前結果（HYP-001）
 */
public record DayReport(LocalDate date, int dayNumber, List<Pick> picks, int cumulativeSignals,
                        List<Result> results, Map<String, Map<String, Cell>> buckets, int winCount, int settledSignals,
                        Performance.Stats perf, List<HypothesisResult> hypotheses) {

    /** 沒有績效與假設資料時的便利建構子（測試、示範用）。 */
    public DayReport(LocalDate date, int dayNumber, List<Pick> picks, int cumulativeSignals,
                     List<Result> results, Map<String, Map<String, Cell>> buckets, int winCount, int settledSignals) {
        this(date, dayNumber, picks, cumulativeSignals, results, buckets, winCount, settledSignals, Performance.Stats.EMPTY, List.of());
    }

    public record Pick(String name, String code, double chgPct, double cost, double kClose) { }

    /** noTrade = 隔日停牌／無成交。 */
    public record Result(String name, String code, boolean noTrade, double rOpen, double rHigh, String limit) { }

    /** 一個統計區間：獲利筆數／已結算筆數。 */
    public record Cell(int wins, int total) {
        public static final Cell ZERO = new Cell(0, 0);
    }

    /** 一個假設：登記日之後的訊號裡，符合條件的（match）與不符合的（rest）。 */
    public record HypothesisResult(Hypothesis hypothesis, Performance.Stats match, Performance.Stats rest) { }
}
