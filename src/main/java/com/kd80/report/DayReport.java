package com.kd80.report;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public record DayReport(LocalDate date, int dayNumber, List<Pick> picks, int cumulativeSignals,
                        List<Result> results, Map<String, Map<String, Integer>> tally, int winCount, int settledSignals) {

    public record Pick(String name, String code, double chgPct, double cost, double kClose) { }

    /** noTrade = 隔日停牌／無成交。 */
    public record Result(String name, String code, boolean noTrade, double rOpen, double rHigh, String limit) { }
}
