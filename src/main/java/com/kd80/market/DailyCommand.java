package com.kd80.market;

import com.kd80.report.DailyRun;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.store.JdbcSignalStore;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 用資料庫的日K和盤中查詢結果跑一天的盤後流程，只印貼文、不發文。
 * **會寫入訊號、鎖定狀態和投票。**
 * 用法：java -jar target/kd80-0.1.0.jar daily [yyyy-MM-dd] [--allow-gap]（不給日期就是今天）
 * 環境變數 KD80_RESEARCH_START（研究起始日）、DB_USER、DB_PASSWORD，可選 DB_URL。
 */
public final class DailyCommand {
    private DailyCommand() { }

    public static int run(List<String> args) {
        boolean allowGap = args.contains("--allow-gap");
        List<String> rest = args.stream().filter(a -> !a.equals("--allow-gap")).toList();
        String startText = CollectDaily.env("KD80_RESEARCH_START", "");
        if (startText.isEmpty()) {
            System.err.println("請設定環境變數 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
            return 1;
        }
        LocalDate start, day;
        try {
            if (rest.size() > 1) throw new DateTimeParseException("", "", 0);
            start = LocalDate.parse(startText);
            day = rest.isEmpty() ? LocalDate.now(ZoneId.of("Asia/Taipei")) : LocalDate.parse(rest.get(0));
        } catch (DateTimeParseException e) {
            System.err.println("日期格式要是 yyyy-MM-dd；用法：daily [日期] [--allow-gap]");
            return 1;
        }
        String url = CollectDaily.env("DB_URL", CollectDaily.DEFAULT_DB_URL);
        String user = CollectDaily.env("DB_USER", "kd80"), password = CollectDaily.env("DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            JdbcSignalStore store = new JdbcSignalStore(() -> {
                try { return DriverManager.getConnection(url, user, password); }
                catch (SQLException e) { throw new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }
            });
            JdbcMarketData data = new JdbcMarketData(c, day.plusDays(1));
            DailyRun.run(data, store, TradingCalendar.taiwan(), start, day, allowGap).forEach(p -> System.out.println("[dry-run]\n" + p + "\n"));
            return 0;
        } catch (SQLException | IllegalStateException e) {
            System.err.println("執行失敗：" + e.getMessage());
            return 1;
        }
    }
}
