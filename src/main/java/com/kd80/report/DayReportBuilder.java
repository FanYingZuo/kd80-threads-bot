package com.kd80.report;

import com.kd80.domain.Signal;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 由資料庫狀態組出當日戰報的資料，不做任何計算。 */
public final class DayReportBuilder {
    private DayReportBuilder() { }

    /** 勝率統計的起始日：v4 規則從 11/30 起算，之前的訊號（11/27 的 v2）不計入累計交易。 */
    public static final LocalDate STATS_START = LocalDate.of(2026, 11, 30);

    public static DayReport build(SignalStore store, LocalDate date, int dayNumber) {
        List<DayReport.Pick> picks = new ArrayList<>();
        List<DayReport.Result> results = new ArrayList<>();
        int cum = 0, win = 0, settled = 0;
        for (Signal s : store.allSignals()) {
            if (!s.signalDate.isAfter(date)) cum++;
            if (s.signalDate.equals(date)) picks.add(new DayReport.Pick(s.stockName, s.stockCode, s.chgPct, s.cost, s.kClose));
            if (date.equals(s.nextDate)) {
                results.add(new DayReport.Result(s.stockName, s.stockCode, s.status == Signal.Status.NO_TRADE, s.rOpen, s.rHigh, s.limitFlag));
            }
            // 累計交易只算 v4 規則的訊號（11/30 起）；11/27 之前的 v2 訊號不計入勝率
            if (s.signalDate.isBefore(STATS_START)) continue;
            if (s.status == Signal.Status.DONE && !s.nextDate.isAfter(date)) settled++;
            if (s.status == Signal.Status.DONE && s.vote && !s.nextDate.isAfter(date)) win++;
        }
        return new DayReport(date, dayNumber, picks, cum, results, store.tally(), win, settled);
    }
}
