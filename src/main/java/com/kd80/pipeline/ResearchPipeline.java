package com.kd80.pipeline;

import com.kd80.domain.*;
import com.kd80.indicator.*;
import com.kd80.signal.QuoteWindow;
import com.kd80.signal.TriggerRule;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.*;

/**
 * 每日盤後流程。對每一個交易日、每一檔股票依序：
 * 1. 結算前一個交易日建立的訊號（隔日四項報酬 → 投票資格 → 投票）
 * 2. 只對候選股票取盤中查詢結果（13:00～13:25）判斷 KD → 鎖定／解鎖 → 建立訊號
 * 3. 把今天的日K併入歷史，推進收盤 KD
 */
public final class ResearchPipeline {
    private static final class StockState {
        final StockHistory hist = new StockHistory();
        double closeK = 50, closeD = 50;        // KD-003：初始 50
    }

    private final MarketDataSource src;
    private final SignalStore store;
    private final List<LocalDate> days;
    private final Map<LocalDate, Integer> dayIndex = new HashMap<>();
    private final int researchStart;            // 這天之前只暖機（補日K、推進收盤 KD），不建訊號
    private final Map<String, StockState> states = new HashMap<>();
    private final Set<LocalDate> processed = new HashSet<>();

    public ResearchPipeline(MarketDataSource src, SignalStore store, LocalDate researchStartDay) {
        this.src = src;
        this.store = store;
        this.days = src.tradingDays();
        for (int i = 0; i < days.size(); i++) dayIndex.put(days.get(i), i);
        this.researchStart = dayIndex.get(researchStartDay);
    }

    /** 戰報的日數從這天算為 DAY 1（和研究起始日分開；研究起始日之前的交易日不計入）。 */
    public static final LocalDate REPORT_DAY_ONE = LocalDate.of(2026, 12, 1);

    /** 從 REPORT_DAY_ONE 起算的交易日序號（含當天）；當天以前的日期回傳 0。 */
    public int dayNumber(LocalDate day) {
        return (int) days.stream().filter(d -> !d.isBefore(REPORT_DAY_ONE) && !d.isAfter(day)).count();
    }

    public List<LocalDate> researchDays() { return days.subList(researchStart, days.size()); }

    /**
     * 同一天重跑不會有任何副作用（冪等）。
     * 每檔股票的結算、投票、鎖定、建訊號在同一個交易裡（TX-001）：中途失敗時那一檔完全沒有寫入，重跑即可。
     */
    public void runDay(LocalDate day) {
        if (!processed.add(day)) return;
        int idx = dayIndex.get(day);
        // 前一個交易日的待結算訊號一天只查一次（以前是每檔股票各載入一次全部訊號）
        Map<String, List<Signal>> due = new HashMap<>();
        if (idx > 0) for (Signal g : store.waiting(days.get(idx - 1))) due.computeIfAbsent(g.stockCode, k -> new ArrayList<>()).add(g);
        for (StockInfo st : src.stocks()) {
            List<Signal> mine = due.getOrDefault(st.code(), List.of());
            store.atomically(() -> processStock(st, day, idx, mine));
        }
    }

    /**
     * 用 day 之前的日K重建記憶體裡的日K歷史和收盤 KD（程式重啟後使用）。
     * 完全不碰 store：不建訊號、不改鎖定、不結算、不投票。已處理過的日子會略過，可重複呼叫。
     * 注意：停機期間漏跑的日子只會併入歷史，不會補建訊號或補判鎖定。
     */
    public void warmUp(LocalDate day) {
        for (LocalDate d : days) {
            if (!d.isBefore(day)) break;
            if (!processed.add(d)) continue;
            int idx = dayIndex.get(d);
            for (StockInfo st : src.stocks()) {
                StockState S = state(st);
                src.bar(st.code(), d).ifPresent(b -> advance(S, idx, b, nextCloseKd(S, b)));
            }
        }
    }

    public boolean hasData(LocalDate day) { return dayIndex.containsKey(day); }

    /**
     * 今天盤中要查的股票，依代號排序（每天查詢順序固定）。
     * 呼叫前必須已處理到前一個交易日（例如先 warmUp(今天)），否則前一日 K 不正確。
     */
    public List<StockInfo> candidates() {
        List<StockInfo> out = new ArrayList<>();
        for (StockInfo st : src.stocks()) {
            StockState S = state(st);
            if (S.hist.size() >= 60 && TriggerRule.needsQuote(store.isLocked(st.code()), S.closeK)) out.add(st);
        }
        out.sort(Comparator.comparing(StockInfo::code));
        return out;
    }

    /**
     * 研究開始前的鎖定狀態推算：用 before 之前的日K依序套用鎖定規則，回傳最後是鎖定中的股票代號。
     * 歷史沒有盤中值，用收盤 K 代替，所以和實際盤中判斷可能有出入；比第一根日K更早的鎖定看不到。
     * 量不足達到 80 也會鎖定，所以不看成交量。只讀行情，不碰 store。
     */
    public static Set<String> lockedFromHistory(MarketDataSource src, LocalDate before) {
        Set<String> out = new TreeSet<>();
        List<LocalDate> calendar = src.tradingDays();
        for (StockInfo st : src.stocks()) {
            StockState S = new StockState();
            boolean locked = false;
            for (int i = 0; i < calendar.size() && calendar.get(i).isBefore(before); i++) {
                Optional<Bar> ob = src.bar(st.code(), calendar.get(i));
                if (ob.isEmpty()) continue;
                KdValue kd = nextCloseKd(S, ob.get());
                locked = TriggerRule.lockedAfter(locked, TriggerRule.decide(locked, kd.k(), true));
                advance(S, i, ob.get(), kd);
            }
            if (locked) out.add(st.code());
        }
        return out;
    }

    private StockState state(StockInfo info) { return states.computeIfAbsent(info.code(), k -> new StockState()); }

    /** 收盤 KD：9 日視窗 = 前 8 根 + 今日。 */
    private static KdValue nextCloseKd(StockState S, Bar b) {
        double h9 = b.high(), l9 = b.low();
        for (Bar x : S.hist.last(8)) { h9 = Math.max(h9, x.high()); l9 = Math.min(l9, x.low()); }
        return KdCalculator.next(S.closeK, S.closeD, h9, l9, b.close());
    }

    private static void advance(StockState S, int idx, Bar b, KdValue closeNext) {
        S.hist.add(idx, b);
        S.closeK = closeNext.k();
        S.closeD = closeNext.d();
    }

    public void runAll() {
        for (LocalDate d : days) runDay(d);
    }

    private void processStock(StockInfo info, LocalDate day, int idx, List<Signal> due) {
        StockState S = state(info);
        Optional<Bar> ob = src.bar(info.code(), day);

        settle(due, day, ob);

        if (ob.isEmpty()) {                                  // 停牌：不判斷，鎖定狀態不變
            if (idx >= researchStart) store.log(day, info.code(), "SUSPENDED");
            return;
        }
        Bar b = ob.get();

        KdValue closeNext = nextCloseKd(S, b);

        if (idx >= researchStart) evaluate(info, S, day, idx, b, closeNext);

        advance(S, idx, b, closeNext);
    }

    private void evaluate(StockInfo info, StockState S, LocalDate day, int idx, Bar b, KdValue closeNext) {
        if (S.hist.size() < 60) return;                                              // 歷史不足 60 日，尚未納入
        boolean locked = store.isLocked(info.code());
        if (!TriggerRule.needsQuote(locked, S.closeK)) return;                       // 今天不可能有變化，不查

        Optional<Snapshot> os = src.snapshot(info.code(), day)
                .filter(q -> QuoteWindow.contains(q.queriedAt()));
        Snapshot s = os.orElse(null);
        KdValue intraday = null;
        if (s == null) store.log(day, info.code(), "MISSING_1300");                  // 沒有盤中值：建訊號只能靠收盤 K
        else {
            // 盤中 KD：9 日視窗 = 前 8 根日K + 今日截至查詢當下的高低（收盤價不參與判斷）
            double hh = s.high(), ll = s.low();
            for (Bar x : S.hist.last(8)) { hh = Math.max(hh, x.high()); ll = Math.min(ll, x.low()); }
            intraday = KdCalculator.next(S.closeK, S.closeD, hh, ll, s.price());
        }
        // 解鎖只看盤中值；建訊號時盤中沒達到 80 也可以改用收盤 K（v4）
        if (locked && intraday == null) return;
        double k;
        if (locked) k = intraday.k();                                                // 解鎖：盤中 K ≤ 60
        else if (intraday != null && intraday.k() >= TriggerRule.K_TRIGGER) k = intraday.k();
        else k = closeNext.k();                                                      // 盤中沒到 80，改看收盤 K

        List<Bar> last3 = S.hist.last(3);
        boolean liquid = last3.size() == 3;
        for (Bar x : last3) liquid &= x.volume() > TriggerRule.MIN_VOLUME_EXCLUSIVE;

        TriggerRule.Action a = TriggerRule.decide(locked, k, liquid);
        boolean after = TriggerRule.lockedAfter(locked, a);
        if (after != locked) store.setLocked(info.code(), after);
        if (a == TriggerRule.Action.UNLOCK) store.log(day, info.code(), "UNLOCK");
        if (a == TriggerRule.Action.LOCK_WITHOUT_SIGNAL) store.log(day, info.code(), "LOCK_NO_SIGNAL");
        if (a != TriggerRule.Action.CREATE_SIGNAL) return;

        boolean fromClose = intraday == null || intraday.k() < TriggerRule.K_TRIGGER;
        if (fromClose) store.log(day, info.code(), "CLOSE_TRIGGER");
        // 沒有盤中值時，盤中欄位以收盤代替；成本價：有盤中值用 (盤中價＋收盤)÷2，沒有就用收盤
        KdValue kd = intraday != null ? intraday : closeNext;
        double price = s != null ? s.price() : b.close();
        Snapshot ref = s != null ? s : new Snapshot(b.open(), b.high(), b.low(), b.close(), b.volume(), QuoteWindow.START);

        Bar y = S.hist.last(1).get(0);
        IndicatorSnapshot ind = IndicatorCalculator.compute(S.hist, idx, ref);
        Signal g = new Signal();
        g.stockCode = info.code();
        g.stockName = info.name();
        g.signalDate = day;
        g.k1300 = kd.k();
        g.d1300 = kd.d();
        g.rsv1300 = kd.rsv();
        g.price1300 = price;
        g.closePrice = b.close();
        g.cost = s != null ? (s.price() + b.close()) / 2 : b.close();   // COST-001（v4：無盤中值時用收盤）
        g.kClose = closeNext.k();
        g.chgPct = (b.close() / y.close() - 1) * 100;
        g.volChgPct = ((double) b.volume() / y.volume() - 1) * 100;
        g.indicators = ind;
        double p = price;
        g.buckets.put(Buckets.VOLUME, Buckets.volume(g.volChgPct));
        g.buckets.put(Buckets.MA5_DAYS, Buckets.ma5Days(ind.ma5RiseDays()));
        g.buckets.put(Buckets.MA_POS, Buckets.maPosition(p, ind.ma5(), ind.ma20(), ind.ma60()));
        g.buckets.put(Buckets.CDP, Buckets.cdp(p, ind));
        String fib = Buckets.fib(ind.retrace());
        if (fib != null) g.buckets.put(Buckets.FIB, fib);
        g.buckets.put(Buckets.BB, Buckets.bollinger(p, ind, y.close(), IndicatorCalculator.prevBbMid(S.hist)));
        store.insertIfAbsent(g);
    }

    /** 前一個交易日建立、還在等結果的訊號（這檔股票的），今天結算。 */
    private void settle(List<Signal> due, LocalDate day, Optional<Bar> ob) {
        for (Signal g : due) {
            if (g.status != Signal.Status.WAITING) continue;
            g.nextDate = day;
            if (ob.isEmpty()) {                       // 停牌／無成交：不計算報酬、不投票
                g.status = Signal.Status.NO_TRADE;
                store.saveResult(g);
                continue;
            }
            Bar nb = ob.get();
            g.status = Signal.Status.DONE;
            g.nextOpen = nb.open(); g.nextHigh = nb.high(); g.nextLow = nb.low(); g.nextClose = nb.close();
            g.rOpen = ret(nb.open(), g.cost);
            g.rHigh = ret(nb.high(), g.cost);
            g.rLow = ret(nb.low(), g.cost);
            g.rClose = ret(nb.close(), g.cost);
            // 漲跌停只是標記，理論報酬照算
            g.limitFlag = nb.open() >= nb.limitUp() ? "開盤漲停" : nb.close() >= nb.limitUp() ? "收盤漲停"
                    : nb.open() <= nb.limitDown() ? "開盤跌停" : nb.close() <= nb.limitDown() ? "收盤跌停" : "";
            g.vote = isWin(g.rOpen, day);             // VOTE-001 / VOTE-002
            store.saveResult(g);
            if (g.vote) g.buckets.forEach((cat, code) -> store.addVote(g.id, cat, code));
        }
    }

    /** VOTE-002 從這天（含）結算的訊號開始適用。之前結算的紀錄不重算。 */
    public static final LocalDate NET_WIN_FROM = LocalDate.of(2026, 12, 9);
    /** 獲利門檻（%）：約等於一買一賣的手續費 0.1425%×2 加證交稅 0.3%。 */
    public static final double NET_WIN_THRESHOLD = 0.6;

    /**
     * 是否算獲利（勝率與分類投票都用這個）。
     * VOTE-001（{@link #NET_WIN_FROM} 之前結算）：隔日開盤報酬 &gt; 0。
     * VOTE-002（之後結算）：隔日開盤報酬必須超過 {@link #NET_WIN_THRESHOLD}%，扣掉交易成本後仍然賺錢才算。
     */
    public static boolean isWin(double rOpen, LocalDate settleDate) {
        return rOpen > (settleDate.isBefore(NET_WIN_FROM) ? 0 : NET_WIN_THRESHOLD);
    }

    /** 四項報酬都以模擬成本為基準（COST-001）。 */
    public static double ret(double price, double cost) { return (price - cost) / cost * 100; }
}
