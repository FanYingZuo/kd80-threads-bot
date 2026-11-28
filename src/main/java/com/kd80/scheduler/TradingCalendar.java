package com.kd80.scheduler;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public interface TradingCalendar {
    boolean isTradingDay(LocalDate date);

    /** 休市表有沒有這一年的資料。沒有的話只排除週末，國定假日會被當成交易日。 */
    default boolean covers(int year) { return true; }

    /** day 之前最近的一個交易日。 */
    default LocalDate previousTradingDay(LocalDate day) {
        LocalDate d = day.minusDays(1);
        while (!isTradingDay(d)) d = d.minusDays(1);
        return d;
    }

    /** 只排除週六週日，不知道任何假日。 */
    static TradingCalendar weekdaysOnly() {
        return d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    /** 排除週末和清單裡的日期。每行開頭是一個休市日期（yyyy-MM-dd），後面可接說明；空行和 # 開頭是註解。格式錯誤會丟例外。 */
    static TradingCalendar parse(List<String> lines) {
        Set<LocalDate> closed = lines.stream().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .map(l -> LocalDate.parse(l.split("\\s+")[0])).collect(Collectors.toSet());
        Set<Integer> years = closed.stream().map(LocalDate::getYear).collect(Collectors.toSet());
        TradingCalendar weekdays = weekdaysOnly();
        return new TradingCalendar() {
            @Override public boolean isTradingDay(LocalDate d) { return weekdays.isTradingDay(d) && !closed.contains(d); }
            @Override public boolean covers(int year) { return years.contains(year); }
        };
    }

    /** 打包在程式裡的證交所休市表 holidays.txt。 */
    static TradingCalendar taiwan() {
        try (InputStream in = TradingCalendar.class.getResourceAsStream("/holidays.txt")) {
            if (in == null) throw new IllegalStateException("找不到休市表 holidays.txt");
            return parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
