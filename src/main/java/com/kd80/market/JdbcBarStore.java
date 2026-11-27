package com.kd80.market;

import com.kd80.domain.Bar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 寫入 stocks、daily_bars、data_issues。已存的日K是原始資料，不覆蓋；重跑同一天不會重複寫入。 */
public final class JdbcBarStore {
    private static final String SOURCE = "TWSE_OPENAPI";

    public record Saved(int inserted, int unchanged, int conflicts) { }

    /** 一天的資料在同一個交易裡寫入：全部成功或全部不寫。 */
    public Saved save(Connection c, TwseDaily.Result day, LocalDateTime fetchedAt) throws SQLException {
        c.setAutoCommit(false);
        int inserted = 0, unchanged = 0, conflicts = 0;
        try {
            for (TwseDaily.Row r : day.rows()) {
                long id = stockId(c, r);
                String diff = compare(c, id, day.date(), r);
                if (diff == null) { insert(c, id, day.date(), r, SOURCE, fetchedAt); inserted++; }
                else if (diff.isEmpty()) unchanged++;
                else {
                    conflicts++;
                    issue(c, day.date(), id, "INVALID_DATA", r.code() + " 新下載的行情和已存資料不同（保留舊值）：" + diff);
                }
            }
            for (TwseDaily.Issue i : day.issues()) issue(c, day.date(), null, i.type(), i.detail());
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        return new Saved(inserted, unchanged, conflicts);
    }

    public List<String> listedCodes(Connection c) throws SQLException {
        List<String> codes = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT stock_code FROM stocks WHERE market='TWSE' AND stock_type='普通股' ORDER BY stock_code");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) codes.add(rs.getString(1));
        }
        return codes;
    }

    /** 回補一檔的富果歷史日K（股票必須已存在）。一檔一個交易；已存的日K同樣不覆蓋。 */
    public Saved saveHistory(Connection c, String code, List<Bar> bars, LocalDateTime fetchedAt) throws SQLException {
        c.setAutoCommit(false);
        int inserted = 0, unchanged = 0, conflicts = 0;
        try {
            long id;
            String name;
            try (PreparedStatement ps = c.prepareStatement("SELECT id,stock_name FROM stocks WHERE stock_code=?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new SQLException("stocks 沒有這個代號：" + code);
                    id = rs.getLong(1);
                    name = rs.getString(2);
                }
            }
            for (Bar b : bars) {
                TwseDaily.Row r = new TwseDaily.Row(code, name, price(b.open()), price(b.high()), price(b.low()), price(b.close()), b.volume());
                String diff = compare(c, id, b.date(), r);
                if (diff == null) { insert(c, id, b.date(), r, "FUGLE", fetchedAt); inserted++; }
                else if (diff.isEmpty()) unchanged++;
                else {
                    conflicts++;
                    issue(c, b.date(), id, "INVALID_DATA", code + " 富果日K和已存資料不同（保留舊值）：" + diff);
                }
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
        return new Saved(inserted, unchanged, conflicts);
    }

    private static BigDecimal price(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    /** 同一天、同類型、同內容的問題只記一筆。 */
    public void issue(Connection c, LocalDate date, Long stockId, String type, String detail) throws SQLException {
        String text = detail.length() > 500 ? detail.substring(0, 500) : detail;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM data_issues WHERE issue_date=? AND error_type=? AND detail=? LIMIT 1")) {
            ps.setDate(1, Date.valueOf(date)); ps.setString(2, type); ps.setString(3, text);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) return; }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO data_issues(issue_date,stock_id,error_type,detail) VALUES (?,?,?,?)")) {
            ps.setDate(1, Date.valueOf(date));
            if (stockId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, stockId);
            ps.setString(3, type); ps.setString(4, text);
            ps.executeUpdate();
        }
    }

    private long stockId(Connection c, TwseDaily.Row r) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO stocks(stock_code,stock_name,market,stock_type) VALUES (?,?,'TWSE','普通股') " +
                "ON DUPLICATE KEY UPDATE stock_name=?")) {
            ps.setString(1, r.code()); ps.setString(2, r.name()); ps.setString(3, r.name());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM stocks WHERE stock_code=?")) {
            ps.setString(1, r.code());
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        }
    }

    /** @return null＝還沒存過；空字串＝和已存的相同；否則是差異說明 */
    private String compare(Connection c, long stockId, LocalDate date, TwseDaily.Row r) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT open_price,high_price,low_price,close_price,volume FROM daily_bars WHERE stock_id=? AND trade_date=?")) {
            ps.setLong(1, stockId); ps.setDate(2, Date.valueOf(date));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                BigDecimal[] now = {r.open(), r.high(), r.low(), r.close()};
                boolean same = rs.getLong(5) == r.volume();
                for (int i = 0; i < now.length; i++) same &= rs.getBigDecimal(i + 1).compareTo(now[i]) == 0;
                if (same) return "";
                return "舊 " + rs.getString(1) + "/" + rs.getString(2) + "/" + rs.getString(3) + "/" + rs.getString(4) + "/" + rs.getLong(5)
                        + "，新 " + r.open() + "/" + r.high() + "/" + r.low() + "/" + r.close() + "/" + r.volume();
            }
        }
    }

    private void insert(Connection c, long stockId, LocalDate date, TwseDaily.Row r, String source, LocalDateTime fetchedAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO daily_bars(stock_id,trade_date,open_price,high_price,low_price,close_price,volume,source,fetched_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, stockId); ps.setDate(2, Date.valueOf(date));
            ps.setBigDecimal(3, r.open()); ps.setBigDecimal(4, r.high()); ps.setBigDecimal(5, r.low()); ps.setBigDecimal(6, r.close());
            ps.setLong(7, r.volume()); ps.setString(8, source); ps.setObject(9, fetchedAt);
            ps.executeUpdate();
        }
    }
}
