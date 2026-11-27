package com.kd80.report;

import com.kd80.pipeline.MarketDataSource;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.store.SignalStore;

import java.time.DayOfWeek;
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
     * @param allowGap      前一個平日沒有日K時仍然執行（只用在那天是休市日）
     * @throws IllegalStateException 不能安全執行時；此時 store 完全沒有被修改
     */
    public static List<String> run(MarketDataSource src, SignalStore store, LocalDate researchStart, LocalDate day, boolean allowGap) {
        List<LocalDate> days = src.tradingDays();
        if (day.isBefore(researchStart)) throw new IllegalStateException(day + " 早於研究起始日 " + researchStart);
        int idx = days.indexOf(day);
        if (idx < 0) throw new IllegalStateException(day + " 沒有日K，請先執行 collect");
        if (idx != days.size() - 1) throw new IllegalStateException("行情包含 " + day + " 之後的資料");
        LocalDate expected = previousWeekday(day);
        if (!allowGap && (idx == 0 || days.get(idx - 1).isBefore(expected)))
            throw new IllegalStateException("缺 " + expected + " 的日K，請先補齊；如果那天休市，要允許缺日");
        LocalDate later = latestProcessed(store);
        if (later != null && later.isAfter(day))
            throw new IllegalStateException("資料庫已經處理到 " + later + "，回頭跑 " + day + " 會弄亂鎖定狀態");

        LocalDate start = days.stream().filter(d -> !d.isBefore(researchStart)).findFirst().orElseThrow();
        ResearchPipeline pipeline = new ResearchPipeline(src, store, start);
        // 還沒有任何紀錄：先推算研究開始前的鎖定狀態。有紀錄之後不再推算，才不會蓋掉實際判斷的結果
        if (later == null) ResearchPipeline.lockedFromHistory(src, researchStart).forEach(code -> store.setLocked(code, true));
        pipeline.warmUp(day);
        pipeline.runDay(day);
        return PostComposer.compose(DayReportBuilder.build(store, day, pipeline.dayNumber(day)));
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

    private static LocalDate previousWeekday(LocalDate d) {
        LocalDate p = d.minusDays(1);
        while (p.getDayOfWeek() == DayOfWeek.SATURDAY || p.getDayOfWeek() == DayOfWeek.SUNDAY) p = p.minusDays(1);
        return p;
    }
}
