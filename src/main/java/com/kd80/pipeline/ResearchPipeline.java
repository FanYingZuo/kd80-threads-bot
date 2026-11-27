package com.kd80.pipeline;

import com.kd80.domain.*;
import com.kd80.indicator.*;
import com.kd80.signal.TriggerRule;
import com.kd80.store.SignalStore;

import java.time.LocalDate;
import java.util.*;

/**
 * 每日盤後流程。對每一個交易日、每一檔股票依序：
 * 1. 結算前一個交易日建立的訊號（隔日四項報酬 → 投票資格 → 投票）
 * 2. 用 13:00 快照判斷 KD → 鎖定／解鎖 → 建立訊號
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

    public int dayNumber(LocalDate day) { return dayIndex.get(day) - researchStart + 1; }

    public List<LocalDate> researchDays() { return days.subList(researchStart, days.size()); }

    /** 同一天重跑不會有任何副作用（冪等）。 */
    public void runDay(LocalDate day) {
        if (!processed.add(day)) return;
        int idx = dayIndex.get(day);
        for (StockInfo st : src.stocks()) processStock(st, day, idx);
    }

    public void runAll() {
        for (LocalDate d : days) runDay(d);
    }

    private void processStock(StockInfo info, LocalDate day, int idx) {
        StockState S = states.computeIfAbsent(info.code(), k -> new StockState());
        Optional<Bar> ob = src.bar(info.code(), day);

        if (idx > 0) settle(info, day, idx, ob);

        if (ob.isEmpty()) {                                  // 停牌：不判斷，鎖定狀態不變
            if (idx >= researchStart) store.log(day, info.code(), "SUSPENDED");
            return;
        }
        Bar b = ob.get();

        // 收盤 KD：9 日視窗 = 前 8 根 + 今日
        List<Bar> w8 = S.hist.last(8);
        double h9 = b.high(), l9 = b.low();
        for (Bar x : w8) { h9 = Math.max(h9, x.high()); l9 = Math.min(l9, x.low()); }
        KdValue closeNext = KdCalculator.next(S.closeK, S.closeD, h9, l9, b.close());

        if (idx >= researchStart) evaluate(info, S, day, idx, b, closeNext);

        S.hist.add(idx, b);
        S.closeK = closeNext.k();
        S.closeD = closeNext.d();
    }

    private void evaluate(StockInfo info, StockState S, LocalDate day, int idx, Bar b, KdValue closeNext) {
        Optional<Snapshot> os = src.snapshot(info.code(), day);
        if (os.isEmpty()) { store.log(day, info.code(), "MISSING_1300"); return; }   // 缺漏：當日不判斷
        if (S.hist.size() < 60) return;                                              // 歷史不足 60 日，尚未納入

        Snapshot s = os.get();
        // 13:00 KD：9 日視窗 = 前 8 根日K + 今日截至 13:00 的高低
        double hh = s.high(), ll = s.low();
        for (Bar x : S.hist.last(8)) { hh = Math.max(hh, x.high()); ll = Math.min(ll, x.low()); }
        KdValue kd = KdCalculator.next(S.closeK, S.closeD, hh, ll, s.price());

        List<Bar> last3 = S.hist.last(3);
        boolean liquid = last3.size() == 3;
        for (Bar x : last3) liquid &= x.volume() > TriggerRule.MIN_VOLUME_EXCLUSIVE;

        boolean locked = store.isLocked(info.code());
        TriggerRule.Action a = TriggerRule.decide(locked, kd.k(), liquid);
        boolean after = TriggerRule.lockedAfter(locked, a);
        if (after != locked) store.setLocked(info.code(), after);
        if (a == TriggerRule.Action.UNLOCK) store.log(day, info.code(), "UNLOCK");
        if (a == TriggerRule.Action.LOCK_WITHOUT_SIGNAL) store.log(day, info.code(), "LOCK_NO_SIGNAL");
        if (a != TriggerRule.Action.CREATE_SIGNAL) return;

        Bar y = S.hist.last(1).get(0);
        IndicatorSnapshot ind = IndicatorCalculator.compute(S.hist, idx, s);
        Signal g = new Signal();
        g.stockCode = info.code();
        g.stockName = info.name();
        g.signalDate = day;
        g.k1300 = kd.k();
        g.d1300 = kd.d();
        g.rsv1300 = kd.rsv();
        g.price1300 = s.price();
        g.closePrice = b.close();
        g.cost = (s.price() + b.close()) / 2;                       // COST-001
        g.kClose = closeNext.k();
        g.chgPct = (b.close() / y.close() - 1) * 100;
        g.volChgPct = ((double) b.volume() / y.volume() - 1) * 100;
        g.indicators = ind;
        double p = s.price();
        g.buckets.put(Buckets.VOLUME, Buckets.volume(g.volChgPct));
        g.buckets.put(Buckets.MA5_DAYS, Buckets.ma5Days(ind.ma5RiseDays()));
        g.buckets.put(Buckets.MA_POS, Buckets.maPosition(p, ind.ma5(), ind.ma20(), ind.ma60()));
        g.buckets.put(Buckets.CDP, Buckets.cdp(p, ind));
        String fib = Buckets.fib(ind.retrace());
        if (fib != null) g.buckets.put(Buckets.FIB, fib);
        g.buckets.put(Buckets.BB, Buckets.bollinger(p, ind, y.close(), IndicatorCalculator.prevBbMid(S.hist)));
        store.insertIfAbsent(g);
    }

    /** 前一個交易日建立、還在等結果的訊號，今天結算。 */
    private void settle(StockInfo info, LocalDate day, int idx, Optional<Bar> ob) {
        LocalDate prev = days.get(idx - 1);
        for (Signal g : store.allSignals()) {
            if (g.status != Signal.Status.WAITING || !g.stockCode.equals(info.code()) || !g.signalDate.equals(prev)) continue;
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
            g.vote = g.rOpen > 0;                      // VOTE-001
            store.saveResult(g);
            if (g.vote) g.buckets.forEach((cat, code) -> store.addVote(g.id, cat, code));
        }
    }

    /** 四項報酬都以模擬成本為基準（COST-001）。 */
    public static double ret(double price, double cost) { return (price - cost) / cost * 100; }
}
