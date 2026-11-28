package com.kd80.scheduler;

import java.time.*;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 自動排程：定期看現在時間，決定要不要做事。不用「幾點觸發一次」的計時器，
 * 所以電腦睡眠、程式重啟之後，下一次檢查就會接著做還沒完成的工作。
 * 1. 交易日的盤中查詢時段：盤中掃描，失敗就每 2 分鐘重試
 * 2. 盤後工作的目標日 = 今天（交易日且已到盤後時間），否則是前一個交易日（用來補跑）。
 *    失敗或資料還沒更新就每 15 分鐘重試
 * 完成狀態只記在記憶體；重啟後會再跑一次，盤中掃描和盤後流程本身可以安全重跑。
 */
public final class AutoRunner {
    public static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final Duration SCAN_RETRY = Duration.ofMinutes(2), CLOSE_RETRY = Duration.ofMinutes(15);
    private static final Duration CHECK_EVERY = Duration.ofSeconds(30);

    /** 回傳 true 代表完成，不用再做；false 代表之後要重試。 */
    public interface Tasks {
        boolean scan(LocalDate day);
        boolean afterClose(LocalDate day);
    }

    private final TradingCalendar calendar;
    private final LocalDate researchStart;
    private final LocalTime scanFrom, scanUntil, afterCloseAt;
    private final Tasks tasks;
    private final Consumer<String> log;

    private final Job scan = new Job(SCAN_RETRY), close = new Job(CLOSE_RETRY);
    private final Set<Integer> warnedYears = new HashSet<>();

    public AutoRunner(TradingCalendar calendar, LocalDate researchStart, LocalTime scanFrom, LocalTime scanUntil,
                      LocalTime afterCloseAt, Tasks tasks, Consumer<String> log) {
        if (afterCloseAt.isBefore(scanUntil)) throw new IllegalArgumentException("盤後時間不能早於盤中查詢時段結束：" + afterCloseAt);
        this.calendar = calendar;
        this.researchStart = researchStart;
        this.scanFrom = scanFrom;
        this.scanUntil = scanUntil;
        this.afterCloseAt = afterCloseAt;
        this.tasks = tasks;
        this.log = log;
    }

    /** now 是台北時間。盤後補跑排在盤中掃描之前：掃描要用到前一個交易日的鎖定狀態。 */
    public void tick(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        LocalTime time = now.toLocalTime();
        if (!calendar.covers(today.getYear()) && warnedYears.add(today.getYear()))
            log.accept("警告：休市表沒有 " + today.getYear() + " 年的資料，請更新 holidays.txt");
        boolean tradingToday = calendar.isTradingDay(today);
        LocalDate target = tradingToday && !time.isBefore(afterCloseAt) ? today : calendar.previousTradingDay(today);
        if (!target.isBefore(researchStart)) close.runIfDue(now, target, "盤後工作", () -> tasks.afterClose(target));
        if (tradingToday && !today.isBefore(researchStart) && !time.isBefore(scanFrom) && time.isBefore(scanUntil))
            scan.runIfDue(now, today, "盤中掃描", () -> tasks.scan(today));
    }

    /** 一種工作的完成狀態和重試間隔；換成新的日期時立刻可以執行。 */
    private final class Job {
        private final Duration retry;
        private LocalDate done, tried;
        private LocalDateTime triedAt;

        Job(Duration retry) { this.retry = retry; }

        void runIfDue(LocalDateTime now, LocalDate day, String name, BooleanSupplier work) {
            if (day.equals(done) || (day.equals(tried) && now.isBefore(triedAt.plus(retry)))) return;
            tried = day;
            triedAt = now;
            String what = name + " " + day;
            log.accept("開始" + what);
            try {
                boolean ok = work.getAsBoolean();
                log.accept(what + (ok ? " 完成" : " 未完成，稍後重試"));
                if (ok) done = day;
            } catch (RuntimeException e) {
                log.accept(what + " 失敗，稍後重試：" + e.getMessage());
            }
        }
    }

    /** 啟動後持續檢查（非 daemon 執行緒，會讓程式一直開著）。 */
    public void start(Clock clock) {
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(() -> {
            try {
                tick(LocalDateTime.now(clock));
            } catch (Throwable e) {                 // 丟出例外會讓排程停掉
                log.accept("排程錯誤：" + e);
            }
        }, 0, CHECK_EVERY.toSeconds(), TimeUnit.SECONDS);
    }
}
