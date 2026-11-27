package com.kd80.scheduler;

import java.time.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 每天固定時間（台北時間）執行一件工作；非交易日略過；工作丟例外不會讓排程停掉。 */
public final class DailyScheduler {
    public static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);
    private final Clock clock;
    private final TradingCalendar calendar;

    public DailyScheduler(Clock clock, TradingCalendar calendar) {
        this.clock = clock;
        this.calendar = calendar;
    }

    /** 距離下一次「at」還有多久。剛好等於現在也算下一次的明天，避免同一分鐘重複觸發。 */
    public static Duration delayUntilNext(Clock clock, LocalTime at) {
        ZonedDateTime now = ZonedDateTime.now(clock);
        ZonedDateTime next = now.with(at);
        if (!next.isAfter(now)) next = next.plusDays(1);
        return Duration.between(now, next);
    }

    public void scheduleDaily(String name, LocalTime at, Consumer<LocalDate> job) {
        long delay = delayUntilNext(clock, at).toMillis();
        pool.schedule(() -> {
            LocalDate today = LocalDate.now(clock);
            try {
                if (calendar.isTradingDay(today)) job.accept(today);
                else System.out.println("[" + name + "] " + today + " 非交易日，略過");
            } catch (Throwable t) {
                System.err.println("[" + name + "] 失敗：" + t);
            } finally {
                scheduleDaily(name, at, job);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    public void shutdown() { pool.shutdownNow(); }
}
