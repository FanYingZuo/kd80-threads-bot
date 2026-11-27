package com.kd80.market;

import com.kd80.domain.Bar;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 用富果歷史日K回補近一年（到昨天為止），寫進 MySQL 後結束。
 * 用法：java -jar target/kd80-0.1.0.jar backfill [代號...]　（不給代號＝資料庫裡所有上市普通股，要先跑過 collect）
 * 環境變數 FUGLE_API_KEY、DB_USER、DB_PASSWORD，可選 DB_URL。
 */
public final class BackfillCommand {
    private BackfillCommand() { }

    public static int run(List<String> requested) {
        String key = System.getenv("FUGLE_API_KEY");
        if (key == null || key.isBlank()) {
            System.err.println("沒有讀到環境變數 FUGLE_API_KEY（設定後要重開終端機）");
            return 1;
        }
        ZoneId taipei = ZoneId.of("Asia/Taipei");
        // 不含今天：今天的日K收盤前還會變，收盤後由 collect 收
        LocalDate to = LocalDate.now(taipei).minusDays(1);
        LocalDate from = to.minusYears(1).plusDays(1);
        JdbcBarStore store = new JdbcBarStore();
        try (Connection c = DriverManager.getConnection(CollectDaily.env("DB_URL", CollectDaily.DEFAULT_DB_URL),
                CollectDaily.env("DB_USER", "kd80"), CollectDaily.env("DB_PASSWORD", ""))) {
            List<String> stored = store.listedCodes(c);
            List<String> codes = requested.isEmpty() ? stored : requested;
            if (codes.isEmpty()) {
                System.err.println("資料庫裡還沒有股票，請先執行 collect");
                return 1;
            }
            List<String> unknown = codes.stream().filter(s -> !stored.contains(s)).toList();
            if (!unknown.isEmpty()) {
                System.err.println("資料庫裡沒有這些上市普通股（請先執行 collect）：" + String.join("、", unknown));
                return 1;
            }
            System.out.println("回補 " + codes.size() + " 檔，" + from + "～" + to + "，約需 " + (codes.size() * 21 / 20 / 60 + 1) + " 分鐘");
            FugleClient api = new FugleClient(key);
            Backfill.Summary s = Backfill.run(codes, code -> api.dailyBars(code, from, to), new Backfill.Sink<SQLException>() {
                private int count;

                public JdbcBarStore.Saved save(String code, List<Bar> bars) throws SQLException {
                    JdbcBarStore.Saved saved = store.saveHistory(c, code, bars, LocalDateTime.now(taipei));
                    if (++count % 50 == 0) System.out.println("  已寫入 " + count + " 檔");
                    return saved;
                }

                public void failed(String code, String type, String detail) throws SQLException {
                    System.err.println(detail);
                    store.issue(c, LocalDate.now(taipei), null, type, detail);
                }
            });
            System.out.println("完成 " + s.done() + " / " + codes.size() + " 檔：新增 " + s.inserted() + "、已存在 " + s.unchanged()
                    + "、和舊資料不同 " + s.conflicts() + "、查無資料 " + s.empty() + "、失敗 " + s.failed().size());
            if (!s.failed().isEmpty()) System.out.println("失敗代號：" + String.join(" ", s.failed()));
            if (s.stopped() != null) System.err.println("提早停止：" + s.stopped());
            return s.stopped() == null && s.failed().isEmpty() ? 0 : 1;
        } catch (SQLException e) {
            System.err.println("資料庫錯誤：" + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }
}
