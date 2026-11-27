package com.kd80.scheduler;

import java.time.DayOfWeek;
import java.time.LocalDate;

public interface TradingCalendar {
    boolean isTradingDay(LocalDate date);

    /** 只排除週六週日。國定假日、颱風假、臨時休市還沒有，正式版要換成證交所的休市日曆。 */
    static TradingCalendar weekdaysOnly() {
        return d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;
    }
}
