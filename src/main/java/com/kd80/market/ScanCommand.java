package com.kd80.market;

import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.report.DailyRun;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.signal.QuoteWindow;
import com.kd80.store.InMemorySignalStore;
import com.kd80.store.JdbcSignalStore;
import com.kd80.store.SignalStore;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 盤中查詢候選股票，結果存進 snapshots_1300 後結束。只存行情，不建訊號、不改鎖定狀態。
 * 用法：java -jar target/kd80-0.1.0.jar scan [--list] [--allow-gap]
 *   --list      只列出今天的候選股票，不查富果、不寫資料庫（任何時間都能跑）
 *   --allow-gap 最新日K不是前一個交易日時仍然執行（只用在那天臨時停市、休市表沒有）
 * 13:00 前執行會等到 13:00。環境變數 FUGLE_API_KEY、DB_USER、DB_PASSWORD，可選 DB_URL。研究開始前還需要 KD80_RESEARCH_START。
 */
public final class ScanCommand {
    private ScanCommand() { }

    public static int run(List<String> args) {
        if (!args.stream().allMatch(a -> a.equals("--list") || a.equals("--allow-gap"))) {
            System.err.println("不認得的參數：" + String.join(" ", args));
            return 1;
        }
        boolean listOnly = args.contains("--list"), allowGap = args.contains("--allow-gap");
        ZoneId taipei = ZoneId.of("Asia/Taipei");
        LocalDate today = LocalDate.now(taipei);
        String key = System.getenv("FUGLE_API_KEY");
        TradingCalendar calendar = TradingCalendar.taiwan();
        if (!listOnly) {
            if (key == null || key.isBlank()) {
                System.err.println("沒有讀到環境變數 FUGLE_API_KEY（設定後要重開終端機）");
                return 1;
            }
            if (!calendar.isTradingDay(today)) {
                System.err.println(today + " 是休市日，不查詢");
                return 1;
            }
            if (!LocalTime.now(taipei).isBefore(QuoteWindow.END)) {
                System.err.println("已經過了查詢時段（" + QuoteWindow.END + "），今天的盤中資料補不回來");
                return 1;
            }
        }
        String url = CollectDaily.env("DB_URL", CollectDaily.DEFAULT_DB_URL);
        String user = CollectDaily.env("DB_USER", "kd80"), password = CollectDaily.env("DB_PASSWORD", "");
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            JdbcMarketData data = new JdbcMarketData(c, today);
            Optional<LocalDate> latest = data.latestDay();
            if (latest.isEmpty()) {
                System.err.println("資料庫沒有日K，請先執行 collect 和 backfill");
                return 1;
            }
            LocalDate expected = calendar.previousTradingDay(today);
            if (latest.get().isBefore(expected)) {
                String msg = "最新日K是 " + latest.get() + "，缺 " + expected + "；前一日 K 值可能不正確";
                if (!listOnly && !allowGap) {
                    System.err.println(msg + "。請先補日K；如果那天休市，加上 --allow-gap");
                    return 1;
                }
                System.out.println("警告：" + msg);
            }
            SignalStore signals = new JdbcSignalStore(() -> {
                try { return DriverManager.getConnection(url, user, password); }
                catch (SQLException e) { throw new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }
            });
            if (DailyRun.notStarted(signals)) {
                // 第一次 daily 之前資料庫還沒有鎖定狀態：只在記憶體裡套用推算結果，不寫入
                String start = CollectDaily.env("KD80_RESEARCH_START", "");
                if (start.isEmpty()) {
                    System.err.println("研究還沒開始，請設定環境變數 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
                    return 1;
                }
                InMemorySignalStore seeded = new InMemorySignalStore();
                for (String code : ResearchPipeline.lockedFromHistory(data, LocalDate.parse(start))) seeded.setLocked(code, true);
                signals = seeded;
            }
            ResearchPipeline pipeline = new ResearchPipeline(data, signals, data.tradingDays().get(0));
            pipeline.warmUp(today);
            List<StockInfo> candidates = pipeline.candidates();
            System.out.println("日K到 " + latest.get() + "，今天候選 " + candidates.size() + " / " + data.stocks().size() + " 檔");
            if (listOnly) {
                System.out.println(candidates.stream().map(s -> s.code() + " " + s.name()).collect(Collectors.joining("\n")));
                return 0;
            }
            List<StockInfo> todo = candidates.stream().filter(s -> !data.hasSnapshot(s.code(), today)).toList();
            if (todo.size() < candidates.size()) System.out.println("其中 " + (candidates.size() - todo.size()) + " 檔今天已經查過，略過");

            Duration wait = Duration.between(LocalTime.now(taipei), QuoteWindow.START);
            if (!wait.isNegative() && !wait.isZero()) {
                System.out.println("等到 " + QuoteWindow.START + " 開始查詢（約 " + (wait.toMinutes() + 1) + " 分鐘）");
                Thread.sleep(wait.toMillis() + 1);
            }
            JdbcBarStore issues = new JdbcBarStore();
            FugleClient api = new FugleClient(key);
            IntradayScan.Summary s = IntradayScan.run(todo, api::quote, new IntradayScan.Sink<SQLException>() {
                public void save(String code, Snapshot q) throws SQLException {
                    JdbcMarketData.saveSnapshot(c, code, today, q, "FUGLE");
                }

                public void failed(String code, String type, String detail) throws SQLException {
                    System.err.println(detail);
                    issues.issue(c, today, null, type, detail);
                }
            }, () -> LocalTime.now(taipei));
            System.out.println("完成：存下 " + s.saved() + "、沒有可用報價 " + s.noData().size() + "、失敗 " + s.failed().size()
                    + "、沒查到 " + s.notQueried().size());
            if (!s.noData().isEmpty()) System.out.println("沒有可用報價：" + String.join(" ", s.noData()));
            if (!s.notQueried().isEmpty()) System.out.println("沒查到：" + String.join(" ", s.notQueried()));
            if (s.stopped() != null) System.err.println("提早停止：" + s.stopped());
            return s.stopped() == null && s.failed().isEmpty() ? 0 : 1;
        } catch (java.time.format.DateTimeParseException e) {
            System.err.println("KD80_RESEARCH_START 格式要是 yyyy-MM-dd");
            return 1;
        } catch (SQLException | IllegalStateException e) {
            System.err.println("資料庫錯誤：" + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }
}
