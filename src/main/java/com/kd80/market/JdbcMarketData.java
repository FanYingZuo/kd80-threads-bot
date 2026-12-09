package com.kd80.market;

import com.kd80.domain.Bar;
import com.kd80.domain.PriceLimits;
import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;
import com.kd80.pipeline.MarketDataSource;

import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * MySQL 版行情來源：建立時把上市普通股、before 之前的日K、已存的盤中查詢結果一次讀進記憶體。
 * 之後寫入資料庫的新資料看不到，要重新建立。
 */
public final class JdbcMarketData implements MarketDataSource {
    private final List<StockInfo> stocks = new ArrayList<>();
    private final NavigableSet<LocalDate> days = new TreeSet<>();
    private final Map<String, Bar> bars = new HashMap<>();
    private final Map<String, Snapshot> snaps = new HashMap<>();

    public JdbcMarketData(Connection c, LocalDate before) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT stock_code,stock_name FROM stocks WHERE market='TWSE' AND stock_type='普通股' ORDER BY stock_code");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) stocks.add(new StockInfo(rs.getString(1), rs.getString(2)));
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT s.stock_code,b.trade_date,b.open_price,b.high_price,b.low_price,b.close_price,b.volume,b.limit_up,b.limit_down " +
                "FROM daily_bars b JOIN stocks s ON s.id=b.stock_id WHERE b.trade_date<?")) {
            ps.setDate(1, java.sql.Date.valueOf(before));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LocalDate d = rs.getDate(2).toLocalDate();
                    BigDecimal up = rs.getBigDecimal(8), down = rs.getBigDecimal(9);
                    days.add(d);
                    // 沒有漲跌停價：先填正無限大和 0（不標記），下面再用前一日收盤推算
                    bars.put(rs.getString(1) + "@" + d, new Bar(d, rs.getDouble(3), rs.getDouble(4), rs.getDouble(5), rs.getDouble(6),
                            rs.getLong(7), up == null ? Double.POSITIVE_INFINITY : up.doubleValue(), down == null ? 0 : down.doubleValue()));
                }
            }
        }
        fillPriceLimits();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT s.stock_code,q.trade_date,q.open_price,q.high_price,q.low_price,q.last_price,q.volume,q.fetched_at " +
                "FROM snapshots_1300 q JOIN stocks s ON s.id=q.stock_id")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) snaps.put(rs.getString(1) + "@" + rs.getDate(2).toLocalDate(), new Snapshot(rs.getDouble(3),
                        rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getLong(7),
                        rs.getObject(8, LocalDateTime.class).toLocalTime()));
            }
        }
    }

    /** 存一筆盤中查詢結果。同一檔同一天已經有就保留第一筆。market_time 目前和查詢時間相同（Snapshot 沒有帶行情時間）。 */
    public static void saveSnapshot(Connection c, String code, LocalDate day, Snapshot s, String source) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO snapshots_1300(stock_id,trade_date,open_price,high_price,low_price,last_price,volume,market_time,fetched_at,source) " +
                "SELECT id,?,?,?,?,?,?,?,?,? FROM stocks WHERE stock_code=? " +
                "ON DUPLICATE KEY UPDATE stock_id=snapshots_1300.stock_id")) {
            LocalTime at = s.queriedAt().withNano(0);       // 欄位只到秒；直接存會四捨五入，13:24:59.9 會變成 13:25
            ps.setDate(1, java.sql.Date.valueOf(day));
            double[] prices = {s.open(), s.high(), s.low(), s.price()};
            for (int i = 0; i < prices.length; i++) ps.setBigDecimal(i + 2, BigDecimal.valueOf(prices[i]));
            ps.setLong(6, s.volume());
            ps.setObject(7, at);
            ps.setObject(8, LocalDateTime.of(day, at));
            ps.setString(9, source);
            ps.setString(10, code);
            ps.executeUpdate();
        }
    }

    /**
     * LIMIT-001：官方資料沒有漲跌停價（證交所 MI_INDEX、富果都沒有）時，用前一根日K的收盤推算。
     * 前一根是停牌前的最後一天時，推算值可能和實際的參考價不同；每檔的第一根沒有前一日，維持不標記。
     */
    private void fillPriceLimits() {
        Map<String, Bar> prev = new HashMap<>();
        for (LocalDate d : days) {
            for (StockInfo st : stocks) {
                String key = st.code() + "@" + d;
                Bar b = bars.get(key);
                if (b == null) continue;
                Bar p = prev.put(st.code(), b);
                if (p == null || p.close() <= 0 || (!Double.isInfinite(b.limitUp()) && b.limitDown() > 0)) continue;
                double up = Double.isInfinite(b.limitUp()) ? PriceLimits.limitUp(p.close()) : b.limitUp();
                double down = b.limitDown() > 0 ? b.limitDown() : PriceLimits.limitDown(p.close());
                bars.put(key, new Bar(b.date(), b.open(), b.high(), b.low(), b.close(), b.volume(), up, down));
            }
        }
    }

    public boolean hasSnapshot(String code, LocalDate day) { return snaps.containsKey(code + "@" + day); }

    public Optional<LocalDate> latestDay() { return days.isEmpty() ? Optional.empty() : Optional.of(days.last()); }

    @Override public List<LocalDate> tradingDays() { return new ArrayList<>(days); }

    @Override public List<StockInfo> stocks() { return stocks; }

    @Override public Optional<Bar> bar(String code, LocalDate day) { return Optional.ofNullable(bars.get(code + "@" + day)); }

    @Override public Optional<Snapshot> snapshot(String code, LocalDate day) { return Optional.ofNullable(snaps.get(code + "@" + day)); }
}
