package com.kd80.store;

import com.kd80.domain.Signal;
import com.kd80.indicator.IndicatorSnapshot;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Supplier;

/**
 * MySQL 版 SignalStore（只用 java.sql，不依賴任何套件）。
 * 已在 MySQL 8.0.46 用 8 組模擬資料驗證過，貼文和預期結果逐字相同。
 * 每個方法各自取一條連線、自動 commit；insertIfAbsent、saveResult 內各是一個交易。
 * 在 {@link #atomically} 裡呼叫時，所有方法共用同一條連線與同一個交易（TX-001）。
 */
public final class JdbcSignalStore implements SignalStore {
    private static final String CALC_VERSION = "v4";   // v4：解鎖 50 → 60；收盤 K ≥ 80 也可建訊號（無盤中值時盤中欄位以收盤代替）。v3：量足門檻 1000 → 500 張（v2 是 1000 張；v1 是固定 13:00 快照）
    private final Supplier<Connection> connections;
    /** 目前執行緒的交易連線；不在交易中為 null。 */
    private final ThreadLocal<Connection> tx = new ThreadLocal<>();

    /** @param connections 每次呼叫回傳一條新連線（例如 DriverManager 或連線池），本類別負責關閉 */
    public JdbcSignalStore(Supplier<Connection> connections) { this.connections = connections; }

    /**
     * 取得連線。在交易中回傳交易連線的包裝：close、commit、rollback、setAutoCommit 都不做事，
     * 交由 {@link #atomically} 決定整個交易要 commit 或 rollback。
     */
    private Connection conn() {
        Connection t = tx.get();
        if (t == null) return connections.get();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "close", "commit", "rollback", "setAutoCommit" -> null;
                    default -> {
                        try { yield m.invoke(t, args); }
                        catch (InvocationTargetException e) { throw e.getCause(); }
                    }
                });
    }

    @Override public void atomically(Runnable work) {
        if (tx.get() != null) { work.run(); return; }          // 巢狀：併入外層交易
        try (Connection c = connections.get()) {
            c.setAutoCommit(false);
            tx.set(c);
            try {
                work.run();
                c.commit();
            } catch (RuntimeException | Error e) {
                try { c.rollback(); } catch (SQLException r) { e.addSuppressed(r); }
                throw e;
            } finally {
                tx.remove();
                c.setAutoCommit(true);                          // 連線池重複使用前恢復
            }
        } catch (SQLException e) { throw wrap(e); }
    }

    private RuntimeException wrap(SQLException e) { return new IllegalStateException("資料庫錯誤：" + e.getMessage(), e); }

    private long stockId(Connection c, String code, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM stocks WHERE stock_code=?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong(1);
                    if (name != null) fillName(c, id, name);
                    return id;
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT IGNORE INTO stocks(stock_code, stock_name, market, stock_type) VALUES (?,?,?,?)")) {
            ps.setString(1, code); ps.setString(2, name == null ? code : name);
            ps.setString(3, "TWSE"); ps.setString(4, "普通股");
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM stocks WHERE stock_code=?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        }
    }

    /** setLocked、log 可能在還不知道名稱時就建立股票（名稱暫填代號），拿到名稱後在這裡補上。 */
    private void fillName(Connection c, long id, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE stocks SET stock_name=? WHERE id=? AND stock_name=stock_code")) {
            ps.setString(1, name); ps.setLong(2, id); ps.executeUpdate();
        }
    }

    @Override public boolean isLocked(String code) {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT t.is_locked FROM stock_trigger_states t JOIN stocks s ON s.id=t.stock_id WHERE s.stock_code=?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() && rs.getInt(1) == 1; }
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public void setLocked(String code, boolean locked) {
        try (Connection c = conn()) {
            long sid = stockId(c, code, null);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO stock_trigger_states(stock_id,is_locked) VALUES (?,?) " +
                    "ON DUPLICATE KEY UPDATE is_locked=VALUES(is_locked), updated_at=CURRENT_TIMESTAMP")) {
                ps.setLong(1, sid); ps.setInt(2, locked ? 1 : 0);
                ps.executeUpdate();
            }
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public Signal insertIfAbsent(Signal s) {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                long sid = stockId(c, s.stockCode, s.stockName);
                Signal old = findByKey(c, sid, s.signalDate);
                if (old != null) { c.rollback(); return old; }
                long id;
                String temp = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO signals(signal_no,stock_id,signal_date,k_1300,d_1300,rsv_1300,price_1300,close_price," +
                        "simulated_cost,k_close,chg_pct,vol_chg_pct,calc_version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    int i = 1;
                    ps.setString(i++, temp); ps.setLong(i++, sid); ps.setDate(i++, java.sql.Date.valueOf(s.signalDate));
                    ps.setDouble(i++, s.k1300); ps.setDouble(i++, s.d1300); ps.setDouble(i++, s.rsv1300);
                    ps.setDouble(i++, s.price1300); ps.setDouble(i++, s.closePrice); ps.setDouble(i++, s.cost);
                    ps.setDouble(i++, s.kClose); ps.setDouble(i++, s.chgPct); ps.setDouble(i++, s.volChgPct);
                    ps.setString(i, CALC_VERSION);
                    ps.executeUpdate();
                    try (ResultSet k = ps.getGeneratedKeys()) { k.next(); id = k.getLong(1); }
                }
                String no = String.format("S%03d", id);
                try (PreparedStatement ps = c.prepareStatement("UPDATE signals SET signal_no=? WHERE id=?")) {
                    ps.setString(1, no); ps.setLong(2, id); ps.executeUpdate();
                }
                writeIndicators(c, id, s.indicators);
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO signal_buckets(signal_id,indicator_code,bucket_code) VALUES (?,?,?)")) {
                    for (Map.Entry<String, String> e : s.buckets.entrySet()) {
                        ps.setLong(1, id); ps.setString(2, e.getKey()); ps.setString(3, e.getValue());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                c.commit();
                s.id = no;
                return s;
            } catch (SQLException | RuntimeException e) { c.rollback(); throw e; }
        } catch (SQLException e) { throw wrap(e); }
    }

    private void writeIndicators(Connection c, long id, IndicatorSnapshot x) throws SQLException {
        if (x == null) return;
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO signal_indicators(signal_id,ma5,ma10,ma20,ma60,ma5_rise_days,cdp,ah,nh,nl,al," +
                "high_60,low_60,retrace,bb_mid,bb_upper,bb_lower,percent_b) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            int i = 1;
            ps.setLong(i++, id);
            for (double v : new double[]{x.ma5(), x.ma10(), x.ma20(), x.ma60()}) ps.setDouble(i++, v);
            ps.setInt(i++, x.ma5RiseDays());
            for (double v : new double[]{x.cdp(), x.ah(), x.nh(), x.nl(), x.al(), x.high60(), x.low60()}) ps.setDouble(i++, v);
            if (x.retrace() == null) ps.setNull(i++, Types.DECIMAL); else ps.setDouble(i++, x.retrace());
            for (double v : new double[]{x.bbMid(), x.bbUpper(), x.bbLower(), x.percentB()}) ps.setDouble(i++, v);
            ps.executeUpdate();
        }
    }

    private static final String SELECT_SIGNAL =
        "SELECT g.id,g.signal_no,s.stock_code,s.stock_name,g.signal_date,g.k_1300,g.d_1300,g.rsv_1300,g.price_1300," +
        "g.close_price,g.simulated_cost,g.k_close,g.chg_pct,g.vol_chg_pct,g.status," +
        "r.next_date,r.open_price,r.high_price,r.low_price,r.close_price,r.return_open,r.return_high,r.return_low," +
        "r.return_close,r.limit_flag,r.vote_eligible " +
        "FROM signals g JOIN stocks s ON s.id=g.stock_id LEFT JOIN signal_results r ON r.signal_id=g.id ";

    private Signal findByKey(Connection c, long stockId, LocalDate date) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT_SIGNAL + "WHERE g.stock_id=? AND g.signal_date=?")) {
            ps.setLong(1, stockId); ps.setDate(2, java.sql.Date.valueOf(date));
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? read(c, rs) : null; }
        }
    }

    private Signal read(Connection c, ResultSet rs) throws SQLException {
        Signal s = readRow(rs);
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT indicator_code,bucket_code FROM signal_buckets WHERE signal_id=? ORDER BY indicator_code")) {
            ps.setLong(1, rs.getLong("id"));
            try (ResultSet b = ps.executeQuery()) { while (b.next()) s.buckets.put(b.getString(1), b.getString(2)); }
        }
        return s;
    }

    /** 一次查出多筆訊號：分類一次全部讀進來，避免每筆訊號各查一次（N+1）。 */
    private List<Signal> readAll(Connection c, String where, Object... params) throws SQLException {
        Map<Long, Signal> byId = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT_SIGNAL + where + " ORDER BY g.id")) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) byId.put(rs.getLong("id"), readRow(rs)); }
        }
        if (byId.isEmpty()) return new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT b.signal_id,b.indicator_code,b.bucket_code FROM signal_buckets b JOIN signals g ON g.id=b.signal_id "
                        + where + " ORDER BY b.signal_id,b.indicator_code")) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet b = ps.executeQuery()) {
                while (b.next()) {
                    Signal s = byId.get(b.getLong(1));
                    if (s != null) s.buckets.put(b.getString(2), b.getString(3));
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    private Signal readRow(ResultSet rs) throws SQLException {
        Signal s = new Signal();
        s.id = rs.getString("signal_no"); s.stockCode = rs.getString("stock_code"); s.stockName = rs.getString("stock_name");
        s.signalDate = rs.getDate("signal_date").toLocalDate();
        s.k1300 = rs.getDouble("k_1300"); s.d1300 = rs.getDouble("d_1300"); s.rsv1300 = rs.getDouble("rsv_1300");
        s.price1300 = rs.getDouble("price_1300"); s.closePrice = rs.getDouble(10); s.cost = rs.getDouble("simulated_cost");
        s.kClose = rs.getDouble("k_close"); s.chgPct = rs.getDouble("chg_pct"); s.volChgPct = rs.getDouble("vol_chg_pct");
        s.status = Signal.Status.valueOf(rs.getString("status"));
        java.sql.Date nd = rs.getDate("next_date");
        if (nd != null) {
            s.nextDate = nd.toLocalDate();
            s.nextOpen = rs.getDouble(17); s.nextHigh = rs.getDouble(18); s.nextLow = rs.getDouble(19); s.nextClose = rs.getDouble(20);
            s.rOpen = rs.getDouble("return_open"); s.rHigh = rs.getDouble("return_high");
            s.rLow = rs.getDouble("return_low"); s.rClose = rs.getDouble("return_close");
            s.limitFlag = rs.getString("limit_flag"); s.vote = rs.getInt("vote_eligible") == 1;
        }
        return s;
    }

    @Override public void saveResult(Signal s) {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                long id = idOf(c, s.id);
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO signal_results(signal_id,next_date,open_price,high_price,low_price,close_price," +
                        "return_open,return_high,return_low,return_close,limit_flag,vote_eligible) VALUES (?,?,?,?,?,?,?,?,?,?,?,?) " +
                        "ON DUPLICATE KEY UPDATE signal_id=signal_id")) {   // 已有結果就不覆蓋
                    int i = 1;
                    ps.setLong(i++, id); ps.setDate(i++, java.sql.Date.valueOf(s.nextDate));
                    for (double v : new double[]{s.nextOpen, s.nextHigh, s.nextLow, s.nextClose, s.rOpen, s.rHigh, s.rLow, s.rClose}) ps.setDouble(i++, v);
                    ps.setString(i++, s.limitFlag == null ? "" : s.limitFlag); ps.setInt(i, s.vote ? 1 : 0);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = c.prepareStatement("UPDATE signals SET status=? WHERE id=?")) {
                    ps.setString(1, s.status.name()); ps.setLong(2, id); ps.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) { c.rollback(); throw e; }
        } catch (SQLException e) { throw wrap(e); }
    }

    private long idOf(Connection c, String signalNo) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM signals WHERE signal_no=?")) {
            ps.setString(1, signalNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("找不到訊號 " + signalNo);
                return rs.getLong(1);
            }
        }
    }

    @Override public List<Signal> allSignals() {
        try (Connection c = conn()) {
            return readAll(c, "");
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public List<Signal> waiting(LocalDate signalDate) {
        try (Connection c = conn()) {
            return readAll(c, "WHERE g.signal_date=? AND g.status='WAITING'", java.sql.Date.valueOf(signalDate));
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public boolean addVote(String signalId, String category, String bucketCode) {
        try (Connection c = conn()) {
            long id = idOf(c, signalId);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT IGNORE INTO signal_votes(signal_id,indicator_code,bucket_code) VALUES (?,?,?)")) {
                ps.setLong(1, id); ps.setString(2, category); ps.setString(3, bucketCode);
                return ps.executeUpdate() == 1;      // 0 = 唯一鍵撞到，已經投過
            }
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public Map<String, Map<String, Integer>> tally() {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        try (Connection c = conn(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT indicator_code,bucket_code,votes FROM v_vote_tally")) {
            while (rs.next()) out.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getString(2), rs.getInt(3));
            return out;
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public void log(LocalDate date, String code, String event) {
        try (Connection c = conn()) {
            long sid = stockId(c, code, null);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT IGNORE INTO trigger_events(stock_id,event_date,event_type) VALUES (?,?,?)")) {
                ps.setLong(1, sid); ps.setDate(2, java.sql.Date.valueOf(date)); ps.setString(3, event);
                ps.executeUpdate();
            }
        } catch (SQLException e) { throw wrap(e); }
    }

    @Override public List<String> events() {
        List<String> out = new ArrayList<>();
        try (Connection c = conn(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT e.event_date,s.stock_code,e.event_type FROM trigger_events e " +
                     "JOIN stocks s ON s.id=e.stock_id ORDER BY e.id")) {
            while (rs.next()) out.add(rs.getDate(1).toLocalDate() + " " + rs.getString(2) + " " + rs.getString(3));
            return out;
        } catch (SQLException e) { throw wrap(e); }
    }
}
