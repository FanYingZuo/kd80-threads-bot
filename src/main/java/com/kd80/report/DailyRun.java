package com.kd80.report;

import com.kd80.pipeline.MarketDataSource;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.List;

/**
 * 跑一天的盤後流程並組出貼文。每次都用剛載入的行情建立新的流程，狀態（鎖定、訊號、票數）全部在 store。
 */
public final class DailyRun {
    private DailyRun() { }

    /**
     * @param src           必須包含 day 當天（含）以前的日K，不可包含之後的
     * @param researchStart 研究起始日，這天之前只暖機。決定第幾天的編號，開始後不要改
     * @param allowGap      前一個交易日沒有日K時仍然執行（只用在那天臨時停市、休市表沒有）
     * @throws IllegalStateException 不能安全執行時；此時 store 完全沒有被修改
     */
    public static List<String> run(MarketDataSource src, SignalStore store, TradingCalendar calendar,
                                   LocalDate researchStart, LocalDate day, boolean allowGap) {
        List<LocalDate> days = src.tradingDays();
        if (day.isBefore(researchStart)) throw new IllegalStateException(day + " 早於研究起始日 " + researchStart);
        int idx = days.indexOf(day);
        if (idx < 0) throw new IllegalStateException(day + " 沒有日K，請先執行 collect");
        if (idx != days.size() - 1) throw new IllegalStateException("行情包含 " + day + " 之後的資料");
        LocalDate expected = calendar.previousTradingDay(day);
        if (!allowGap && (idx == 0 || days.get(idx - 1).isBefore(expected)))
            throw new IllegalStateException("缺 " + expected + " 的日K，請先補齊；如果那天休市，要允許缺日");
        LocalDate later = latestProcessed(store);
        if (later != null && later.isAfter(day))
            throw new IllegalStateException("資料庫已經處理到 " + later + "，回頭跑 " + day + " 會弄亂鎖定狀態");

        LocalDate start = days.stream().filter(d -> !d.isBefore(researchStart)).findFirst().orElseThrow();
        ResearchPipeline pipeline = new ResearchPipeline(src, store, start);
        // 還沒有任何紀錄：先推算研究開始前的鎖定狀態。有紀錄之後不再推算，才不會蓋掉實際判斷的結果
        if (later == null) {
            var seeded = ResearchPipeline.lockedFromHistory(src, researchStart);
            store.atomically(() -> seeded.forEach(code -> store.setLocked(code, true)));
        }
        pipeline.warmUp(day);
        pipeline.runDay(day);
        return PostComposer.compose(DayReportBuilder.build(store, src, day, pipeline.dayNumber(day)));
    }

    /**
     * 用資料庫裡已經處理好的狀態重新組出某天的貼文，不重跑流程、不改動 store。
     * 用在流程已完成、但貼文還沒發出去程式就重啟的情況（待發貼文平常放在記憶體）。
     * 統計是「目前」的累計值，所以 day 之後的日子已經處理過時拒絕執行，避免混入之後的資料。
     */
    public static List<String> composePosts(MarketDataSource src, SignalStore store, LocalDate researchStart, LocalDate day) {
        LocalDate later = latestProcessed(store);
        if (later != null && later.isAfter(day))
            throw new IllegalStateException("資料庫已經處理到 " + later + "，無法重新組出 " + day + " 當時的貼文");
        List<LocalDate> days = src.tradingDays();
        if (!days.contains(day)) throw new IllegalStateException(day + " 沒有日K");
        LocalDate start = days.stream().filter(d -> !d.isBefore(researchStart)).findFirst().orElseThrow();
        int dayNumber = new ResearchPipeline(src, store, start).dayNumber(day);   // 建構子不會改動 store
        return PostComposer.compose(DayReportBuilder.build(store, src, day, dayNumber));
    }

    /** 研究還沒開始：沒有任何訊號和事件紀錄。 */
    public static boolean notStarted(SignalStore store) { return latestProcessed(store) == null; }

    /** 訊號和事件紀錄裡最新的日期；完全沒有紀錄回傳 null。 */
    private static LocalDate latestProcessed(SignalStore store) {
        LocalDate max = null;
        for (String e : store.events()) {                       // 格式："日期 代號 事件"
            LocalDate d = LocalDate.parse(e.substring(0, 10));
            if (max == null || d.isAfter(max)) max = d;
        }
        for (var s : store.allSignals()) if (max == null || s.signalDate.isAfter(max)) max = s.signalDate;
        return max;
    }
}
