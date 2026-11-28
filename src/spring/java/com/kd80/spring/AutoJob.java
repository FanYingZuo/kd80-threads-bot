package com.kd80.spring;

import com.kd80.market.CollectDaily;
import com.kd80.market.JdbcMarketData;
import com.kd80.market.ScanCommand;
import com.kd80.publish.ThreadsPublisher;
import com.kd80.report.DailyRun;
import com.kd80.scheduler.AutoRunner;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.signal.QuoteWindow;
import com.kd80.store.SignalStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Supplier;

/** 自動排程的實際工作：盤中掃描；盤後收日K → 跑流程 → 組貼文 → 發文（dry-run 時只印出）。 */
@Component
public class AutoJob implements AutoRunner.Tasks {
    /** 當天日K少於這個數量視為還沒收齊（和 collect 的門檻相同）。 */
    private static final int MIN_BARS = 800;

    private final Supplier<Connection> connections;
    private final SignalStore store;
    private final ThreadsPublisher publisher;
    private final TradingCalendar calendar = TradingCalendar.taiwan();
    private final LocalDate researchStart;
    private final LocalTime afterCloseAt;
    private final boolean dryRun;

    public AutoJob(Supplier<Connection> connections, SignalStore store, ThreadsPublisher publisher,
                   @Value("${kd80.research-start-date}") String researchStart,
                   @Value("${kd80.after-close-time}") String afterCloseAt, @Value("${kd80.threads.dry-run}") boolean dryRun) {
        if (researchStart.isBlank()) throw new IllegalStateException("請設定 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
        this.connections = connections;
        this.store = store;
        this.publisher = publisher;
        this.researchStart = LocalDate.parse(researchStart);
        this.afterCloseAt = LocalTime.parse(afterCloseAt);
        this.dryRun = dryRun;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String key = System.getenv("FUGLE_API_KEY");
        if (key == null || key.isBlank()) log("警告：沒有讀到 FUGLE_API_KEY，盤中掃描會失敗");
        log("自動排程啟動：盤中掃描 " + QuoteWindow.START + "，盤後工作 " + afterCloseAt + " 起，研究起始日 " + researchStart
                + (dryRun ? "，dry-run（不發文）" : "，**會發文**"));
        new AutoRunner(calendar, researchStart, QuoteWindow.START, QuoteWindow.END, afterCloseAt, this, AutoJob::log)
                .start(Clock.system(AutoRunner.TAIPEI));
    }

    private static void log(String message) {
        System.out.println("[排程 " + LocalDateTime.now(AutoRunner.TAIPEI).format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
                + "] " + message);
    }

    @Override public boolean scan(LocalDate day) { return ScanCommand.run(List.of()) == 0; }

    /** 目標日的日K還沒進資料庫就先收一次；官方還沒更新時回傳 false，之後重試。 */
    @Override public boolean afterClose(LocalDate day) {
        try {
            if (barCount(day) < MIN_BARS) {
                CollectDaily.run();
                if (barCount(day) < MIN_BARS) {
                    log("還沒有 " + day + " 的日K（官方可能尚未更新；如果已經被下一個交易日蓋掉，用 backfill 補）");
                    return false;
                }
            }
            JdbcMarketData data;
            try (Connection c = connections.get()) {
                data = new JdbcMarketData(c, day.plusDays(1));
            }
            // 排程不允許缺日；臨時停市要先加進 holidays.txt
            List<String> posts = DailyRun.run(data, store, calendar, researchStart, day, false);
            if (dryRun) posts.forEach(p -> System.out.println("[dry-run]\n" + p + "\n"));
            else publisher.publishDay(day, posts);
            return true;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private int barCount(LocalDate day) throws SQLException {
        try (Connection c = connections.get();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM daily_bars WHERE trade_date=?")) {
            ps.setDate(1, java.sql.Date.valueOf(day));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
