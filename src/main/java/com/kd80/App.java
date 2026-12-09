package com.kd80;

import com.kd80.pipeline.CsvMarketData;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.report.DayReport;
import com.kd80.report.DayReportBuilder;
import com.kd80.report.PostComposer;
import com.kd80.store.InMemorySignalStore;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

/**
 * 示範：用模擬資料把整條流程跑一遍，印出指定日期的貼文（只印、不發）。
 * 用法：java -cp out com.kd80.App fixtures/bars_4.csv [60] [2026-11-26]
 *       第 2 個參數是研究期從第幾個交易日開始（前面只暖機），預設 60。
 */
public final class App {
    public static void main(String[] args) throws Exception {
        CsvMarketData src = new CsvMarketData(Path.of(args[0]));
        int start = args.length > 1 ? Integer.parseInt(args[1]) : 60;
        InMemorySignalStore store = new InMemorySignalStore();
        ResearchPipeline pipe = new ResearchPipeline(src, store, src.tradingDays().get(start));
        LocalDate show = args.length > 2 ? LocalDate.parse(args[2]) : src.tradingDays().get(src.tradingDays().size() - 1);
        for (LocalDate d : src.tradingDays()) {
            pipe.runDay(d);
            if (d.equals(show)) {
                DayReport r = DayReportBuilder.build(store, src, d, pipe.dayNumber(d));
                List<String> posts = PostComposer.compose(r);
                for (int i = 0; i < posts.size(); i++) {
                    System.out.println("=== " + (i == 0 ? "主文" : "留言 " + i) + "（" + posts.get(i).length() + " / " + PostComposer.LIMIT + " 字）===");
                    System.out.println(posts.get(i) + "\n");
                }
            }
        }
        System.out.println("累積訊號 " + store.allSignals().size() + " 筆，事件紀錄 " + store.events().size() + " 筆");
    }
}
