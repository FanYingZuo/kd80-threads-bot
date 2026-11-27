package com.kd80.spring;

import com.kd80.market.JdbcMarketData;
import com.kd80.publish.ThreadsPublisher;
import com.kd80.report.DailyRun;
import com.kd80.scheduler.DailyScheduler;
import com.kd80.store.SignalStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.function.Supplier;

/** 每個交易日盤後：從資料庫載入行情 → 跑流程 → 組貼文 → 發文（dry-run 時只印出）。 */
@Component
public class DailyJob {
    private final DailyScheduler scheduler;
    private final Supplier<Connection> connections;
    private final SignalStore store;
    private final ThreadsPublisher publisher;
    private final LocalDate researchStart;
    private final LocalTime at;
    private final boolean dryRun;

    public DailyJob(DailyScheduler scheduler, Supplier<Connection> connections, SignalStore store, ThreadsPublisher publisher,
                    @Value("${kd80.research-start-date}") String researchStart,
                    @Value("${kd80.report-time}") String at, @Value("${kd80.threads.dry-run}") boolean dryRun) {
        if (researchStart.isBlank()) throw new IllegalStateException("請設定 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
        this.scheduler = scheduler; this.connections = connections; this.store = store; this.publisher = publisher;
        this.researchStart = LocalDate.parse(researchStart);
        this.at = LocalTime.parse(at); this.dryRun = dryRun;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() { scheduler.scheduleDaily("每日戰報", at, this::run); }

    /** 行情不齊（例如當天還沒 collect、或當天休市）時丟例外，由排程印出訊息，不寫入也不發文。 */
    void run(LocalDate day) {
        try {
            JdbcMarketData data;
            try (Connection c = connections.get()) {
                data = new JdbcMarketData(c, day.plusDays(1));
            }
            // 排程不允許缺日；休市日的下一個交易日用 daily --allow-gap 手動執行
            List<String> posts = DailyRun.run(data, store, researchStart, day, false);
            if (dryRun) posts.forEach(p -> System.out.println("[dry-run]\n" + p + "\n"));
            else publisher.publishDay(day, posts);
        } catch (Exception e) {
            throw new IllegalStateException("每日工作失敗：" + e.getMessage(), e);
        }
    }
}
