package com.kd80.spring;

import com.kd80.pipeline.ResearchPipeline;
import com.kd80.publish.ThreadsPublisher;
import com.kd80.report.DayReport;
import com.kd80.report.DayReportBuilder;
import com.kd80.report.PostComposer;
import com.kd80.scheduler.DailyScheduler;
import com.kd80.store.SignalStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** 每個交易日盤後：跑流程 → 組貼文 → 發文（dry-run 時只印出）。 */
@Component
public class DailyJob {
    private final DailyScheduler scheduler;
    private final ResearchPipeline pipeline;
    private final SignalStore store;
    private final ThreadsPublisher publisher;
    private final LocalTime at;
    private final boolean dryRun;

    public DailyJob(DailyScheduler scheduler, ResearchPipeline pipeline, SignalStore store, ThreadsPublisher publisher,
                    @Value("${kd80.report-time}") String at, @Value("${kd80.threads.dry-run}") boolean dryRun) {
        this.scheduler = scheduler; this.pipeline = pipeline; this.store = store; this.publisher = publisher;
        this.at = LocalTime.parse(at); this.dryRun = dryRun;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() { scheduler.scheduleDaily("每日戰報", at, this::run); }

    void run(LocalDate day) {
        if (!pipeline.hasData(day) || pipeline.dayNumber(day) < 1) {
            System.out.println("[每日戰報] " + day + " 沒有行情資料或早於研究起始日，略過、不發文");
            return;
        }
        try {
            pipeline.warmUp(day);       // 重啟後補回歷史；平常執行時沒有事可做
            pipeline.runDay(day);
            DayReport report = DayReportBuilder.build(store, day, pipeline.dayNumber(day));
            List<String> posts = PostComposer.compose(report);
            if (dryRun) posts.forEach(p -> System.out.println("[dry-run]\n" + p + "\n"));
            else publisher.publishDay(day, posts);
        } catch (Exception e) {
            throw new IllegalStateException("每日工作失敗：" + e.getMessage(), e);
        }
    }
}
