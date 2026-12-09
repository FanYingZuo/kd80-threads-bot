package com.kd80.spring;

import com.kd80.alert.Alerter;
import com.kd80.market.CollectDaily;
import com.kd80.publish.HttpThreadsClient;
import com.kd80.market.JdbcMarketData;
import com.kd80.market.ScanCommand;
import com.kd80.publish.ThreadsException;
import com.kd80.publish.ThreadsPublisher;
import com.kd80.report.DailyRun;
import com.kd80.scheduler.AutoRunner;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.signal.QuoteWindow;
import com.kd80.store.SignalStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 自動排程的實際工作：盤中掃描；盤後收日K → 跑流程 → 組貼文 → 發文（dry-run 時只印出）。
 * 每次執行的結果（含失敗原因）寫進 job_runs：job_name = scan / daily / post。
 */
@Component
public class AutoJob implements AutoRunner.Tasks {
    /** 當天日K少於這個數量視為還沒收齊（和 collect 的門檻相同）。 */
    private static final int MIN_BARS = 800;
    private static final Logger LOG = LoggerFactory.getLogger(AutoJob.class);

    private final Supplier<Connection> connections;
    private final SignalStore store;
    private final ThreadsPublisher publisher;
    private final TradingCalendar calendar = TradingCalendar.taiwan();
    private final LocalDate researchStart;
    private final LocalTime afterCloseAt;
    private final boolean dryRun;
    /** 流程已完成但還沒發出去的貼文。重啟後會從資料庫重新組出（DailyRun.composePosts）。 */
    private final Map<LocalDate, List<String>> pendingPosts = new HashMap<>();
    private final Alerter alerter;
    private final HttpThreadsClient threads;
    /** 已檢查過 Threads token 的日子（一天一次）。 */
    private LocalDate tokenCheckedOn;
    /** 盤後工作到這個時間日K還沒更新就推播。 */
    private static final LocalTime WAITING_ALERT_AFTER = LocalTime.of(18, 0);

    public AutoJob(Supplier<Connection> connections, SignalStore store, ThreadsPublisher publisher,
                   Alerter alerter, HttpThreadsClient threads,
                   @Value("${kd80.research-start-date}") String researchStart,
                   @Value("${kd80.after-close-time}") String afterCloseAt, @Value("${kd80.threads.dry-run}") boolean dryRun) {
        if (researchStart.isBlank()) throw new IllegalStateException("請設定 KD80_RESEARCH_START（研究起始日，yyyy-MM-dd）");
        this.connections = connections;
        this.store = store;
        this.publisher = publisher;
        this.alerter = alerter;
        this.threads = threads;
        this.researchStart = LocalDate.parse(researchStart);
        this.afterCloseAt = LocalTime.parse(afterCloseAt);
        this.dryRun = dryRun;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String key = System.getenv("FUGLE_API_KEY");
        if (key == null || key.isBlank()) LOG.warn("沒有讀到 FUGLE_API_KEY，盤中掃描會失敗");
        LOG.info("自動排程啟動：盤中掃描 {}，盤後工作 {} 起，研究起始日 {}，{}，失敗推播{}", QuoteWindow.START, afterCloseAt, researchStart,
                dryRun ? "dry-run（不發文）" : "正式發文", alerter.enabled() ? "已開啟" : "未設定（見 docs/operations.md）");
        LocalDateTime now = LocalDateTime.now(AutoRunner.TAIPEI);
        warnMissedDays(now);
        checkThreadsToken(now.toLocalDate());
        AutoRunner.Log runLog = new AutoRunner.Log() {
            @Override public void info(String m) { LOG.info(m); }
            @Override public void warn(String m) { LOG.warn(m); }
            @Override public void error(String m, Throwable e) {
                LOG.error(m, e);
                if (m.startsWith("排程錯誤")) alerter.alert("scheduler:" + describe(e), "排程本身發生錯誤：" + describe(e));
            }
        };
        new AutoRunner(calendar, researchStart, QuoteWindow.START, QuoteWindow.END, afterCloseAt, this, runLog)
                .start(Clock.system(AutoRunner.TAIPEI));
    }

    @Override public boolean scan(LocalDate day) {
        MDC.put("job", "[scan " + day + "] ");
        try {
            int rc = ScanCommand.run(List.of());
            recordRun("scan", day, rc == 0 ? "DONE" : "FAILED", rc == 0 ? null : "scan 結束代碼 " + rc);
            if (rc == 0) alerter.resolved("scan:" + day, "盤中掃描 " + day + " 已完成");
            else alerter.alert("scan:" + day, "盤中掃描 " + day + " 沒有全部完成（代碼 " + rc + "），2 分鐘後重試；13:25 前沒補到的股票只能用收盤 K 判斷");
            return rc == 0;
        } catch (RuntimeException e) {
            recordRun("scan", day, "FAILED", describe(e));
            alerter.alert("scan:" + day, "盤中掃描 " + day + " 失敗：" + describe(e));
            throw e;
        } finally {
            checkThreadsToken(day);         // 盤中先確認 token，失效的話 14:30 發文前還有時間處理
            MDC.remove("job");
        }
    }

    /** 一天檢查一次 Threads token；失效就推播。dry-run 不檢查。 */
    void checkThreadsToken(LocalDate day) {
        if (dryRun || day.equals(tokenCheckedOn)) return;
        tokenCheckedOn = day;
        try {
            threads.checkToken();
            alerter.resolved("threads-token", "Threads token 已恢復正常");
        } catch (ThreadsException e) {
            if (HttpThreadsClient.isTokenError(e)) {
                LOG.error("Threads token 已失效，今天的發文會失敗；請執行 threads_token.ps1 後重啟排程：{}", e.getMessage());
                alerter.alert("threads-token", "Threads token 已失效，今天 14:30 的發文會失敗。請執行 threads_token.ps1 更新 .env，"
                        + "再執行 docker compose --profile auto up -d scheduler");
            } else {
                LOG.warn("無法確認 Threads token（可能是網路問題）：{}", e.getMessage());
                tokenCheckedOn = null;      // 不是 token 的問題：下次再試
            }
        }
    }

    /** 目標日的日K還沒進資料庫就先收一次；官方還沒更新時回傳 false，之後重試。 */
    @Override public boolean afterClose(LocalDate day) {
        MDC.put("job", "[daily " + day + "] ");
        try {
            boolean ok = runAfterClose(day);
            if (ok) alerter.resolved("daily:" + day, "盤後工作 " + day + " 已完成");
            return ok;
        } catch (Exception e) {
            recordRun("daily", day, "FAILED", describe(e));
            alerter.alert("daily:" + day, "盤後工作 " + day + " 失敗，15 分鐘後重試：" + describe(e));
            throw e instanceof RuntimeException re ? re : new IllegalStateException(e.getMessage(), e);
        } finally {
            MDC.remove("job");
        }
    }

    private boolean runAfterClose(LocalDate day) throws Exception {
        // 程式重啟後記憶體的完成狀態會消失；已經跑過的日子不能再跑（會再次改動鎖定狀態）
        if (isDone(day)) {
            // 流程已經跑完；只剩發文沒成功的話重試發文（不重跑流程）
            List<String> pending = pendingPosts.get(day);
            if (pending == null && !dryRun && !postDone(day)) {
                // 程式重啟過，記憶體裡的貼文不見了：從資料庫重新組出來。已發的部分由發文紀錄略過，不會重複
                try (Connection c = connections.get()) {
                    pending = DailyRun.composePosts(new JdbcMarketData(c, day.plusDays(1)), store, researchStart, day);
                }
                LOG.info("{} 的流程已完成但沒有發文成功紀錄，從資料庫重新組出 {} 則貼文", day, pending.size());
                pendingPosts.put(day, pending);
            }
            if (pending == null) {
                LOG.info("盤後工作 {} 已經完成過，略過", day);
                return true;
            }
            return publish(day, pending);
        }
        if (barCount(day) < MIN_BARS) {
            CollectDaily.run();
            if (barCount(day) < MIN_BARS) {
                LOG.warn("還沒有 {} 的日K（官方可能尚未更新；如果已經被下一個交易日蓋掉，用 backfill 補）", day);
                recordRun("daily", day, "WAITING", "日K 未更新");
                LocalDateTime now = LocalDateTime.now(AutoRunner.TAIPEI);
                if (now.toLocalDate().isAfter(day) || !now.toLocalTime().isBefore(WAITING_ALERT_AFTER))
                    alerter.alert("daily:" + day, "盤後工作 " + day + "：證交所日K到現在還沒更新，請確認；如果已經被下一個交易日蓋掉，要用 backfill 補");
                return false;
            }
        }
        // 收盤後才能回查當天 13:00 的盤中值（電腦沒開、錯過 13:00 時用；已存的會略過）
        if (day.equals(LocalDate.now(AutoRunner.TAIPEI))) {
            int rc = ScanCommand.run(List.of("--backfill"));
            if (rc != 0) LOG.warn("13:00 盤中值回查沒有全部完成（代碼 {}），沒有的股票只用收盤 K 判斷", rc);
        }
        JdbcMarketData data;
        try (Connection c = connections.get()) {
            data = new JdbcMarketData(c, day.plusDays(1));
        }
        // 排程不允許缺日；臨時停市要先加進 holidays.txt
        List<String> posts = DailyRun.run(data, store, calendar, researchStart, day, false);
        // 流程一跑完就標記，發文失敗時不會重跑流程（重跑會再次改動鎖定狀態）
        markDone(day);
        LOG.info("盤後流程完成，產生 {} 則貼文", posts.size());
        if (dryRun) {
            posts.forEach(p -> LOG.info("[dry-run]\n{}\n", p));
            return true;
        }
        pendingPosts.put(day, posts);
        return publish(day, posts);
    }

    /** 發文成功回傳 true；失敗回傳 false，之後重試（ThreadsPublisher 會記錄已發的，重試只補沒發的）。 */
    private boolean publish(LocalDate day, List<String> posts) {
        try {
            int n = publisher.publishDay(day, posts);
            pendingPosts.remove(day);
            LOG.info("發文完成 {}（新發 {} 則）", day, n);
            recordRun("post", day, "DONE", "新發 " + n + " 則");
            alerter.resolved("post:" + day, "發文 " + day + " 已完成");
            return true;
        } catch (RuntimeException | ThreadsException e) {
            LOG.error("發文失敗 {}，15 分鐘後重試（重啟後也會從資料庫重新組出貼文再發）", day, e);
            recordRun("post", day, "FAILED", describe(e));
            alerter.alert("post:" + day, HttpThreadsClient.isTokenError(e)
                    ? "發文 " + day + " 失敗：Threads token 已失效。請執行 threads_token.ps1 更新 .env，再執行 "
                      + "docker compose --profile auto up -d scheduler；必須在下一個交易日 14:30 前補發"
                    : "發文 " + day + " 失敗，15 分鐘後重試：" + describe(e));
            return false;
        }
    }

    /**
     * 啟動時檢查有沒有漏跑的交易日。排程只會自動補「最近一個」目標日，更早漏掉的日子會被跳過，而且之後無法回頭補，
     * 所以要大聲提醒。只檢查排程第一次成功之後的日子；有事件或訊號紀錄的日子（手動 daily 跑過）也算處理過。
     */
    void warnMissedDays(LocalDateTime now) {
        try {
            Set<LocalDate> done = new HashSet<>();
            try (Connection c = connections.get();
                 PreparedStatement ps = c.prepareStatement("SELECT run_date FROM job_runs WHERE job_name='daily' AND status='DONE'");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) done.add(rs.getDate(1).toLocalDate());
            }
            if (done.isEmpty()) return;
            // 手動 daily 跑過的日子沒有排程紀錄，但會留下事件或訊號，也算處理過
            try (Connection c = connections.get();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT event_date FROM trigger_events UNION SELECT signal_date FROM signals");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) done.add(rs.getDate(1).toLocalDate());
            }
            LocalDate from = Collections.min(done).isBefore(researchStart) ? researchStart : Collections.min(done);
            LocalDate target = AutoRunner.afterCloseTarget(calendar, now, afterCloseAt);
            List<LocalDate> missed = new ArrayList<>();
            for (LocalDate d = from; d.isBefore(target); d = d.plusDays(1)) {
                if (calendar.isTradingDay(d) && !done.contains(d)) missed.add(d);
            }
            if (!missed.isEmpty()) {
                LOG.warn("這些交易日的盤後工作沒有排程完成紀錄：{}。排程只會補 {}；如果沒有手動跑過，這幾天的訊號與貼文已經漏掉",
                        missed, target);
                alerter.alert("missed:" + missed, "這些交易日的盤後工作沒有完成紀錄：" + missed + "。排程只會補 " + target
                        + "；要補的話必須在下一次盤後工作之前手動執行 daily");
            }
        } catch (Exception e) {
            LOG.warn("無法檢查漏跑的交易日：{}", e.getMessage());
        }
    }

    /**
     * 把每次執行的結果寫進 job_runs（一個工作一天一列，記最後一次）。已經 DONE 的不會被後來的失敗蓋掉。
     * 寫不進去（例如資料庫斷線）只記警告，不影響工作本身。
     */
    private void recordRun(String job, LocalDate day, String status, String note) {
        String text = note == null ? null : note.length() > 500 ? note.substring(0, 497) + "..." : note;
        try (Connection c = connections.get();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO job_runs(job_name,run_date,started_at,finished_at,status,note) VALUES(?,?,NOW(),NOW(),?,?) AS n "
                             + "ON DUPLICATE KEY UPDATE finished_at=NOW(), "
                             + "note=IF(job_runs.status='DONE' AND n.status<>'DONE', job_runs.note, n.note), "
                             + "status=IF(job_runs.status='DONE', 'DONE', n.status)")) {
            ps.setString(1, job);
            ps.setDate(2, java.sql.Date.valueOf(day));
            ps.setString(3, status);
            ps.setString(4, text);
            ps.executeUpdate();
        } catch (Exception e) {
            LOG.warn("無法寫入 job_runs（{} {} {}）：{}", job, day, status, e.getMessage());
        }
    }

    /** 例外的類型和訊息，包含最底層的原因（例如 SQLException 包在 IllegalStateException 裡）。 */
    static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String top = e.getClass().getSimpleName() + ": " + e.getMessage();
        return root == e ? top : top + " ← " + root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    private boolean isDone(LocalDate day) throws SQLException { return jobDone("daily", day); }

    private boolean postDone(LocalDate day) throws SQLException { return jobDone("post", day); }

    private boolean jobDone(String job, LocalDate day) throws SQLException {
        try (Connection c = connections.get();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM job_runs WHERE job_name=? AND run_date=? AND status='DONE'")) {
            ps.setString(1, job);
            ps.setDate(2, java.sql.Date.valueOf(day));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    private void markDone(LocalDate day) {
        try (Connection c = connections.get();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO job_runs(job_name,run_date,started_at,finished_at,status) VALUES('daily',?,NOW(),NOW(),'DONE') "
                             + "ON DUPLICATE KEY UPDATE status='DONE', finished_at=NOW()")) {
            ps.setDate(1, java.sql.Date.valueOf(day));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("無法記錄盤後工作完成：" + e.getMessage(), e);
        }
    }

    private int barCount(LocalDate day) throws SQLException {
        try (Connection c = connections.get();
             PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM daily_bars WHERE trade_date=?")) {
            ps.setDate(1, java.sql.Date.valueOf(day));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
