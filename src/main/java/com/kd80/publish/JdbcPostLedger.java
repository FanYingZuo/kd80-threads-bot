package com.kd80.publish;

import java.sql.*;
import java.time.LocalDate;
import java.util.Optional;
import java.util.function.Supplier;

/** MySQL 版貼文紀錄。（日期, 第幾則）唯一，重複 record 不會報錯也不會覆蓋。已在 MySQL 8.0.46 驗證過寫入、查詢與重複寫入。 */
public final class JdbcPostLedger implements PostLedger {
    private final Supplier<Connection> connections;

    public JdbcPostLedger(Supplier<Connection> connections) { this.connections = connections; }

    @Override public Optional<String> postedId(LocalDate date, int seq) {
        try (Connection c = connections.get(); PreparedStatement ps = c.prepareStatement(
                "SELECT threads_id FROM post_ledger WHERE post_date=? AND seq=?")) {
            ps.setDate(1, Date.valueOf(date)); ps.setInt(2, seq);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty(); }
        } catch (SQLException e) { throw new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }
    }

    @Override public void record(LocalDate date, int seq, String text, String threadsId) {
        try (Connection c = connections.get(); PreparedStatement ps = c.prepareStatement(
                "INSERT IGNORE INTO post_ledger(post_date,seq,body,threads_id) VALUES (?,?,?,?)")) {
            ps.setDate(1, Date.valueOf(date)); ps.setInt(2, seq); ps.setString(3, text); ps.setString(4, threadsId);
            ps.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }
    }
}
