package com.kd80.market;

import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;
import com.kd80.signal.QuoteWindow;

import java.io.IOException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/** 盤中逐檔查詢候選股票。不碰網路和資料庫，兩者與時間都由呼叫端提供。 */
public final class IntradayScan {
    private IntradayScan() { }

    public interface Quoter { Optional<Snapshot> quote(String code) throws IOException, InterruptedException; }

    /** 查到一檔就立刻存（盤中資料事後補不回來，不能等整批跑完）。 */
    public interface Sink<E extends Exception> {
        void save(String code, Snapshot s) throws E;
        void failed(String code, String type, String detail) throws E;
    }

    /** noData＝沒有可用報價或回應時間超出時段；notQueried＝時段結束或提早停止而沒查到的。 */
    public record Summary(int saved, List<String> noData, List<String> failed, List<String> notQueried, String stopped) { }

    public static <E extends Exception> Summary run(List<StockInfo> candidates, Quoter quoter, Sink<E> sink,
                                                    Supplier<LocalTime> now) throws E, InterruptedException {
        int saved = 0, streak = 0, next = 0;
        List<String> noData = new ArrayList<>(), failed = new ArrayList<>();
        String stopped = null;
        for (; next < candidates.size() && stopped == null; next++) {
            if (!QuoteWindow.contains(now.get())) {
                stopped = "不在查詢時段（" + QuoteWindow.START + "～" + QuoteWindow.END + "）";
                break;
            }
            String code = candidates.get(next).code();
            try {
                Optional<Snapshot> s = quoter.quote(code).filter(q -> QuoteWindow.contains(q.queriedAt()));
                streak = 0;
                if (s.isEmpty()) noData.add(code);
                else { sink.save(code, s.get()); saved++; }
            } catch (IOException | IllegalArgumentException e) {
                int status = e instanceof FugleClient.FugleException f ? f.status : 0;
                failed.add(code);
                sink.failed(code, status == 429 ? "RATE_LIMIT" : e instanceof IOException ? "API_ERROR" : "INVALID_DATA",
                        code + " 盤中查詢失敗：" + e.getMessage());
                if (status == 401 || status == 403) stopped = e.getMessage();
                else if (++streak >= Backfill.MAX_CONSECUTIVE_FAILURES) stopped = "連續 " + streak + " 檔失敗，最後一個錯誤：" + e.getMessage();
            }
        }
        List<String> rest = candidates.subList(next, candidates.size()).stream().map(StockInfo::code).toList();
        return new Summary(saved, noData, failed, rest, stopped);
    }

    /** day 之前最近的一個平日（不知道國定假日）。 */
    public static LocalDate previousWeekday(LocalDate day) {
        LocalDate d = day.minusDays(1);
        while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) d = d.minusDays(1);
        return d;
    }
}
