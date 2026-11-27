package com.kd80.market;

import com.kd80.domain.Bar;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 逐檔回補歷史日K的批次流程。不碰網路和資料庫，兩者由呼叫端提供。 */
public final class Backfill {
    private Backfill() { }

    /** 連續這麼多檔失敗就停止（多半是斷線或服務故障，繼續打也沒用）。 */
    public static final int MAX_CONSECUTIVE_FAILURES = 5;

    public interface Source { List<Bar> bars(String code) throws IOException, InterruptedException; }

    /** 存檔失敗請直接丟例外，整批會中止。 */
    public interface Sink<E extends Exception> {
        JdbcBarStore.Saved save(String code, List<Bar> bars) throws E;
        void failed(String code, String type, String detail) throws E;
    }

    /** stopped 是提早停止的原因，null 代表每一檔都試過了。empty 是查無資料的股票。 */
    public record Summary(int done, int inserted, int unchanged, int conflicts, int empty, List<String> failed, String stopped) { }

    public static <E extends Exception> Summary run(List<String> codes, Source source, Sink<E> sink)
            throws E, InterruptedException {
        int done = 0, inserted = 0, unchanged = 0, conflicts = 0, empty = 0, streak = 0;
        List<String> failed = new ArrayList<>();
        String stopped = null;
        for (String code : codes) {
            List<Bar> bars;
            try {
                bars = source.bars(code);
            } catch (IOException | IllegalArgumentException e) {
                int status = e instanceof FugleClient.FugleException f ? f.status : 0;
                if (status == 401 || status == 403) {           // 金鑰錯或方案不支援，每一檔都會一樣
                    stopped = e.getMessage();
                    break;
                }
                failed.add(code);
                sink.failed(code, status == 429 ? "RATE_LIMIT" : e instanceof IOException ? "API_ERROR" : "INVALID_DATA",
                        code + " 回補失敗：" + e.getMessage());
                if (++streak >= MAX_CONSECUTIVE_FAILURES) {
                    stopped = "連續 " + streak + " 檔失敗，最後一個錯誤：" + e.getMessage();
                    break;
                }
                continue;
            }
            streak = 0;
            if (bars.isEmpty()) empty++;
            else {
                JdbcBarStore.Saved s = sink.save(code, bars);
                inserted += s.inserted();
                unchanged += s.unchanged();
                conflicts += s.conflicts();
            }
            done++;
        }
        return new Summary(done, inserted, unchanged, conflicts, empty, failed, stopped);
    }
}
