package com.kd80.market;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Set;

/**
 * 收集一次「最新一個交易日」的上市普通股日K，寫進 MySQL 後結束。
 * 用法：java -jar target/kd80-0.1.0.jar collect　（環境變數 DB_USER、DB_PASSWORD，可選 DB_URL）
 * 注意：這個端點只提供最新一天、沒有日期參數，漏跑的日子之後無法用它補回。
 */
public final class CollectDaily {
    private CollectDaily() { }

    private static final String BASE = "https://openapi.twse.com.tw/v1";
    private static final String COMPANIES = BASE + "/opendata/t187ap03_L";
    private static final String QUOTES = BASE + "/exchangeReport/STOCK_DAY_ALL";
    /** 清單或行情少於這個數量就視為回應不完整，整批不寫入（實際約 1000 檔以上）。 */
    private static final int MIN_STOCKS = 800;
    private static final int ATTEMPTS = 3;
    static final String DEFAULT_DB_URL =
            "jdbc:mysql://localhost:3306/kd80?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Taipei";

    public static void main(String[] args) {
        System.exit(run());
    }

    public static int run() {
        ZoneId taipei = ZoneId.of("Asia/Taipei");
        JdbcBarStore store = new JdbcBarStore();
        // 先確認資料庫連得上，再去下載
        try (Connection c = DriverManager.getConnection(env("DB_URL", DEFAULT_DB_URL), env("DB_USER", "kd80"), env("DB_PASSWORD", ""))) {
            try {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
                Set<String> common = TwseDaily.commonStockCodes(fetch(http, COMPANIES));
                requireEnough(common.size(), "上市普通股清單");
                TwseDaily.Result day = latestQuotes(http, common, LocalDate.now(taipei));
                requireEnough(day.rows().size(), "普通股行情");
                JdbcBarStore.Saved s = store.save(c, day, LocalDateTime.now(taipei));
                System.out.println("資料日期 " + day.date() + "：新增 " + s.inserted() + "、已存在 " + s.unchanged()
                        + "、和舊資料不同 " + s.conflicts() + "、缺漏或異常 " + day.issues().size());
                return 0;
            } catch (IOException | IllegalArgumentException e) {
                String type = e instanceof java.net.http.HttpTimeoutException ? "API_TIMEOUT"
                        : e instanceof IOException ? "API_ERROR" : "INVALID_DATA";
                store.issue(c, LocalDate.now(taipei), null, type, "上市日K收集失敗：" + e.getMessage());
                System.err.println("收集失敗（" + type + "）：" + e.getMessage());
                return 1;
            }
        } catch (SQLException e) {
            System.err.println("資料庫錯誤：" + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }

    /**
     * 先用 OpenAPI 的最新一天；若官網 MI_INDEX 已有更晚的交易日，改用它。
     * 從今天往回找（最多 7 天），第一個比 OpenAPI 新而且有資料的日期就是要的。
     * MI_INDEX 失敗時退回 OpenAPI 的結果，不讓整次收集失敗。
     */
    static TwseDaily.Result latestQuotes(HttpClient http, Set<String> common, LocalDate today) throws IOException, InterruptedException {
        TwseDaily.Result openApi = TwseDaily.parse(fetch(http, QUOTES), common);
        for (int back = 0; back < 7; back++) {
            LocalDate d = today.minusDays(back);
            if (!d.isAfter(openApi.date())) break;
            try {
                TwseIndexQuotes.Quotes q = TwseIndexQuotes.parse(
                        fetch(http, String.format(TwseIndexQuotes.URL_FORMAT, d.format(DateTimeFormatter.BASIC_ISO_DATE))));
                if (q == null || !q.date().equals(d)) continue;
                TwseDaily.Result fromIndex = TwseDaily.parseRows(q.rows(), common, "TWSE_MI_INDEX");
                System.out.println("OpenAPI 最新為 " + openApi.date() + "，改用證交所官網行情 " + d);
                return fromIndex;
            } catch (IOException | IllegalArgumentException e) {
                System.out.println("證交所官網行情 " + d + " 讀取失敗，沿用 OpenAPI：" + e.getMessage());
                break;
            }
        }
        return openApi;
    }

    private static String fetch(HttpClient http, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .header("Accept", "application/json").build();
        IOException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (res.statusCode() == 200) return res.body();
                last = new IOException("HTTP " + res.statusCode() + "：" + url);
                if (res.statusCode() < 500) break;      // 4xx 重試也不會好
            } catch (IOException e) {
                last = e;
            }
            if (attempt < ATTEMPTS) Thread.sleep(5000L * attempt);
        }
        throw last;
    }

    private static void requireEnough(int n, String what) {
        if (n < MIN_STOCKS) throw new IllegalArgumentException(what + "只有 " + n + " 檔，疑似回應不完整");
    }

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? fallback : v;
    }
}
