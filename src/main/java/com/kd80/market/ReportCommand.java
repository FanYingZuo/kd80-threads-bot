package com.kd80.market;

import com.kd80.report.DailyRun;
import com.kd80.store.JdbcSignalStore;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 用資料庫裡已處理好的狀態組出某天的戰報並印出。<b>唯讀</b>：不跑流程、不寫入、不發文。
 * 用來預覽戰報格式或檢查統計。只能組「最新處理到的那一天」（統計是目前的累計值）。
 * 用法：report [yyyy-MM-dd]（不給日期＝資料庫裡最新的日K日期）
 */
public final class ReportCommand {
    private ReportCommand() { }

    public static int run(List<String> args) {
        String startText = CollectDaily.env("KD80_RESEARCH_START", "");
        if (startText.isEmpty()) {
            System.err.println("請設定環境變數 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
            return 1;
        }
        String url = CollectDaily.env("DB_URL", CollectDaily.DEFAULT_DB_URL);
        String user = CollectDaily.env("DB_USER", "kd80"), password = CollectDaily.env("DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            LocalDate day;
            if (args.isEmpty()) {
                day = new JdbcMarketData(c, LocalDate.now(ZoneId.of("Asia/Taipei")).plusDays(1)).latestDay()
                        .orElseThrow(() -> new IllegalStateException("資料庫沒有日K"));
            } else day = LocalDate.parse(args.get(0));
            JdbcSignalStore store = new JdbcSignalStore(() -> {
                try { return DriverManager.getConnection(url, user, password); }
                catch (SQLException e) { throw new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }
            });
            List<String> posts = DailyRun.composePosts(new JdbcMarketData(c, day.plusDays(1)), store, LocalDate.parse(startText), day);
            for (int i = 0; i < posts.size(); i++) {
                String p = posts.get(i);
                System.out.println("=== 第 " + (i + 1) + " 則（" + p.codePointCount(0, p.length()) + " 字）===\n" + p + "\n");
            }
            return 0;
        } catch (DateTimeParseException e) {
            System.err.println("日期格式要是 yyyy-MM-dd；用法：report [日期]");
            return 1;
        } catch (SQLException | IllegalStateException e) {
            System.err.println("執行失敗：" + e.getMessage());
            return 1;
        }
    }
}
