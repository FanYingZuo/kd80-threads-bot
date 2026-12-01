package com.kd80.market;

import com.kd80.domain.Bar;
import com.kd80.domain.Snapshot;
import com.kd80.signal.QuoteWindow;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/**
 * 富果行情 REST API v1.0（盤中報價、歷史日K）。依官方文件撰寫。
 * 免費方案：日內行情、歷史行情各 60 次/分鐘，這裡每類請求至少間隔 1.05 秒。
 * API Key 只放在 X-API-KEY 標頭，不寫進網址、log 或例外訊息。
 */
public final class FugleClient {
    public static final String BASE_URL = "https://api.fugle.tw/marketdata/v1.0/stock";
    private static final Duration MIN_INTERVAL = Duration.ofMillis(1050);
    private static final Duration RATE_LIMIT_WAIT = Duration.ofSeconds(60);
    private static final Duration SERVER_ERROR_WAIT = Duration.ofSeconds(3);
    private static final int ATTEMPTS = 3;
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    /** 測試時換掉，不用真的等。 */
    public interface Sleeper { void sleep(Duration d) throws InterruptedException; }

    /** status = 0 代表沒收到回應或回應內容看不懂。401（金鑰錯）、403（方案不支援）重試沒用。 */
    public static final class FugleException extends IOException {
        public final int status;
        FugleException(int status, String message) { super(message); this.status = status; }
    }

    private enum Category { INTRADAY, HISTORICAL }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl, apiKey;
    private final Clock clock;
    private final Sleeper sleeper;
    private final Map<Category, Instant> lastSent = new EnumMap<>(Category.class);

    public FugleClient(String apiKey) {
        this(BASE_URL, apiKey, Clock.system(TAIPEI), d -> Thread.sleep(d.toMillis()));
    }

    public FugleClient(String baseUrl, String apiKey, Clock clock, Sleeper sleeper) {
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("沒有設定富果 API Key");
        this.baseUrl = baseUrl;
        this.apiKey = apiKey.trim();
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * 盤中查詢一檔。回傳空值代表這次沒有可用的資料：查無代號、回應不是今天的、暫停交易、或今天還沒成交。
     * 現價用 closePrice（最後成交價）；lastPrice 含試撮價，不使用。
     * queriedAt 是實際送出（含重試）那次請求的時間；是否在 13:00～13:25 由 QuoteWindow 判斷。
     */
    public synchronized Optional<Snapshot> quote(String symbol) throws IOException, InterruptedException {
        Response r = get(Category.INTRADAY, "/intraday/quote/" + checkSymbol(symbol));
        if (r.status == 404) return Optional.empty();
        try {
            Map<?, ?> m = object(r.body);
            if (!LocalDate.parse(text(m, "date")).equals(LocalDate.ofInstant(r.sentAt, TAIPEI))) return Optional.empty();
            if (m.get("tradingHalt") instanceof Map<?, ?> halt && Boolean.TRUE.equals(halt.get("isHalted"))) return Optional.empty();
            if (m.get("openPrice") == null || m.get("highPrice") == null || m.get("lowPrice") == null
                    || m.get("closePrice") == null || !(m.get("total") instanceof Map<?, ?> total)) return Optional.empty();
            double open = number(m, "openPrice"), high = number(m, "highPrice"), low = number(m, "lowPrice"),
                    price = number(m, "closePrice");
            checkPrices(open, high, low, price);
            // 盤中累積量單位推論為「張」（文件沒有明寫）；目前訊號判斷不使用這個值
            long volume = (long) number(total, "tradeVolume");
            return Optional.of(new Snapshot(open, high, low, price, volume, LocalTime.ofInstant(r.sentAt, TAIPEI)));
        } catch (RuntimeException e) {
            throw new FugleException(0, symbol + " 報價回應看不懂：" + e.getMessage());
        }
    }

    /**
     * 收盤後回查當天 13:00 的盤中值（用 1 分K）。文件沒有日期參數，只能查今天的資料，所以 day 必須是今天。
     * 開高低＝09:00～13:00（含 13:00 那一分）的第一根開盤、最高、最低；現價＝13:00 以前最後一根的收盤；
     * 量＝累積量（單位推論為張，同 quote）；queriedAt 固定為 13:00。
     * 沒有 13:00 以前的成交、或回應不是 day 的資料，回傳空值。
     */
    public synchronized Optional<Snapshot> minuteSnapshotAt1300(String symbol, LocalDate day) throws IOException, InterruptedException {
        Response r = get(Category.INTRADAY, "/intraday/candles/" + checkSymbol(symbol) + "?timeframe=1&sort=asc");
        if (r.status == 404) return Optional.empty();
        try {
            Map<?, ?> m = object(r.body);
            if (!LocalDate.parse(text(m, "date")).equals(day)) return Optional.empty();
            if (!(m.get("data") instanceof List<?> data)) throw new IllegalArgumentException("缺少 data");
            LocalDateTime cutoff = LocalDateTime.of(day, QuoteWindow.START);
            double open = 0, high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY, price = 0;
            long volume = 0;
            boolean any = false;
            for (Object o : data) {
                Map<?, ?> d = (Map<?, ?>) o;
                LocalDateTime at = OffsetDateTime.parse(text(d, "date")).atZoneSameInstant(TAIPEI).toLocalDateTime();
                if (!at.toLocalDate().equals(day)) throw new IllegalArgumentException("K線日期不是 " + day + "：" + at);
                if (at.isAfter(cutoff)) continue;
                double o1 = number(d, "open"), h1 = number(d, "high"), l1 = number(d, "low"), c1 = number(d, "close");
                if (!any) open = o1;
                high = Math.max(high, h1);
                low = Math.min(low, l1);
                price = c1;
                volume += (long) number(d, "volume");
                any = true;
            }
            if (!any) return Optional.empty();
            checkPrices(open, high, low, price);
            return Optional.of(new Snapshot(open, high, low, price, volume, QuoteWindow.START));
        } catch (RuntimeException e) {
            throw new FugleException(0, symbol + " 分K回應看不懂：" + e.getMessage());
        }
    }

    /**
     * 歷史日K（未還原股價），由舊到新。from～to 必須小於一年。成交量由股換成張（捨去零股）。
     * 沒有漲跌停價，Bar 的 limitUp 填正無限大、limitDown 填 0（代表不標記漲跌停）。
     * 查無資料時 API 回 404，這裡回傳空清單。
     */
    public synchronized List<Bar> dailyBars(String symbol, LocalDate from, LocalDate to) throws IOException, InterruptedException {
        if (from.isAfter(to) || !to.isBefore(from.plusYears(1)))
            throw new IllegalArgumentException("查詢區間必須由舊到新且小於一年：" + from + "～" + to);
        Response r = get(Category.HISTORICAL, "/historical/candles/" + checkSymbol(symbol) + "?from=" + from + "&to=" + to
                + "&timeframe=D&adjusted=false&fields=open,high,low,close,volume&sort=asc");
        if (r.status == 404) return List.of();
        try {
            Map<?, ?> m = object(r.body);
            if (!(m.get("data") instanceof List<?> data)) throw new IllegalArgumentException("缺少 data");
            TreeMap<LocalDate, Bar> bars = new TreeMap<>();
            for (Object o : data) {
                Map<?, ?> d = (Map<?, ?>) o;
                LocalDate date = LocalDate.parse(text(d, "date"));
                double open = number(d, "open"), high = number(d, "high"), low = number(d, "low"), close = number(d, "close");
                checkPrices(open, high, low, close);
                Bar bar = new Bar(date, open, high, low, close, (long) number(d, "volume") / 1000, Double.POSITIVE_INFINITY, 0);
                if (bars.put(date, bar) != null) throw new IllegalArgumentException("日期重複：" + date);
            }
            return new ArrayList<>(bars.values());
        } catch (RuntimeException e) {
            throw new FugleException(0, symbol + " 日K回應看不懂：" + e.getMessage());
        }
    }

    private record Response(int status, String body, Instant sentAt) { }

    private Response get(Category category, String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(15))
                .header("X-API-KEY", apiKey).header("Accept", "application/json").build();
        FugleException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            throttle(category);
            Instant sentAt = clock.instant();
            lastSent.put(category, sentAt);
            Duration wait = SERVER_ERROR_WAIT;
            try {
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = res.statusCode();
                if (status == 200 || status == 404) return new Response(status, res.body(), sentAt);
                last = new FugleException(status, "富果 API 回 HTTP " + status + "：" + path);
                if (status == 429) wait = RATE_LIMIT_WAIT;
                else if (status < 500) break;
            } catch (IOException e) {
                last = new FugleException(0, "連不上富果 API：" + e.getClass().getSimpleName() + "：" + path);
            }
            if (attempt < ATTEMPTS) sleeper.sleep(wait);
        }
        throw last;
    }

    private void throttle(Category category) throws InterruptedException {
        Instant prev = lastSent.get(category);
        if (prev == null) return;
        Duration remaining = MIN_INTERVAL.minus(Duration.between(prev, clock.instant()));
        if (remaining.compareTo(Duration.ZERO) > 0) sleeper.sleep(remaining);
    }

    private static String checkSymbol(String symbol) {
        if (!symbol.matches("[0-9A-Za-z]{4,10}")) throw new IllegalArgumentException("股票代號格式不符");
        return symbol;
    }

    private static Map<?, ?> object(String json) {
        if (MiniJson.parse(json) instanceof Map<?, ?> m) return m;
        throw new IllegalArgumentException("回應不是 JSON 物件");
    }

    private static String text(Map<?, ?> m, String key) {
        if (m.get(key) instanceof String v) return v;
        throw new IllegalArgumentException("缺少欄位 " + key);
    }

    private static double number(Map<?, ?> m, String key) {
        if (m.get(key) instanceof BigDecimal v) return v.doubleValue();
        throw new IllegalArgumentException("缺少數字欄位 " + key);
    }

    private static void checkPrices(double open, double high, double low, double price) {
        if (low <= 0 || low > Math.min(open, price) || high < Math.max(open, price))
            throw new IllegalArgumentException("開高低收不合理：" + open + "/" + high + "/" + low + "/" + price);
    }
}
