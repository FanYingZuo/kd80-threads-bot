package com.kd80;

import com.kd80.domain.Signal;
import com.kd80.indicator.Buckets;
import com.kd80.indicator.KdCalculator;
import com.kd80.indicator.KdValue;
import com.kd80.market.TwseDaily;
import com.kd80.market.TwseIndexQuotes;
import com.kd80.market.FugleClient;
import com.kd80.domain.Bar;
import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;
import com.kd80.pipeline.MarketDataSource;
import com.kd80.pipeline.CsvMarketData;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.publish.*;
import com.kd80.report.DailyRun;
import com.kd80.report.DayReport;
import com.kd80.report.DayReportBuilder;
import com.kd80.report.Performance;
import com.kd80.report.PostComposer;
import com.kd80.scheduler.AutoRunner;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.signal.TriggerRule;
import com.kd80.signal.TriggerRule.Action;
import com.kd80.store.InMemorySignalStore;
import com.sun.net.httpserver.HttpServer;

import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 不依賴任何套件的測試跑法：java -cp out:testout com.kd80.TestRunner。之後可原樣搬到 JUnit。 */
public final class TestRunner {
    static int passed = 0, failed = 0;

    static void check(boolean ok, String name) {
        if (ok) passed++;
        else { failed++; System.out.println("  FAIL  " + name); }
    }

    static void eq(Object exp, Object act, String name) {
        check(Objects.equals(exp, act), name + "  期望=" + exp + " 實際=" + act);
    }

    static void section(String s) { System.out.println("● " + s); }

    /** fixtures 裡的 posts_*／signals_* 是 v3 規則（解鎖 50、收盤 K 不建訊號）的 JS 模擬引擎輸出；v4 規則下不再比對。 */
    static final boolean V3_FIXTURES = false;

    public static void main(String[] a) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        String fx = a.length > 0 ? a[0] : "fixtures";
        triggerRule();
        kd();
        buckets();
        returns();
        postFormat();
        if (V3_FIXTURES) crossCheck(fx);
        idempotency(fx);
        restartRecovery(fx);
        dailyRun(fx);
        publisher();
        tradingCalendar();
        autoRunner();
        winRule();
        performance();
        reportStats(fx);
        hypothesisFile();
        priceLimits();
        transactions(fx);
        alerter();
        twseDaily();
        quoteRules(fx);
        fugle();
        backfill();
        intradayScan();
        System.out.println("\n通過 " + passed + "　失敗 " + failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ---------- 鎖定規則（對照交接文件 4.3 的例子）----------
    static void triggerRule() {
        section("鎖定規則");
        double[] ks = {82, 86, 75, 50, 68, 80, 90};
        boolean locked = false;
        List<Action> got = new ArrayList<>();
        for (double k : ks) {
            Action act = TriggerRule.decide(locked, k, true);
            got.add(act);
            locked = TriggerRule.lockedAfter(locked, act);
        }
        eq(List.of(Action.CREATE_SIGNAL, Action.STAY_LOCKED, Action.STAY_LOCKED, Action.UNLOCK, Action.NOTHING,
                Action.CREATE_SIGNAL, Action.STAY_LOCKED), got, "D1~D7：建訊號 A、解鎖、D6 建訊號 B");
        eq(Action.LOCK_WITHOUT_SIGNAL, TriggerRule.decide(false, 85, false), "量不足：不建訊號");
        check(TriggerRule.lockedAfter(false, Action.LOCK_WITHOUT_SIGNAL), "量不足仍然鎖定");
        eq(Action.NOTHING, TriggerRule.decide(false, 79.99, true), "K=79.99 不觸發");
        eq(Action.CREATE_SIGNAL, TriggerRule.decide(false, 80, true), "K=80 觸發");
        eq(Action.UNLOCK, TriggerRule.decide(true, 60, true), "v4：K=60 解鎖");
        eq(Action.STAY_LOCKED, TriggerRule.decide(true, 60.01, true), "v4：K=60.01 維持鎖定");
        eq(Action.STAY_LOCKED, TriggerRule.decide(true, 95, true), "鎖定中 K≥80 不重複建立");
    }

    // ---------- KD ----------
    static void kd() {
        section("KD 計算");
        KdValue v = KdCalculator.next(50, 50, 100, 0, 90);
        check(Math.abs(v.rsv() - 90) < 1e-12 && Math.abs(v.k() - 63.333333333333336) < 1e-9 && Math.abs(v.d() - 54.44444444444445) < 1e-9, "K、D 公式");
        KdValue f = KdCalculator.next(77, 66, 10, 10, 10);
        check(f.flat() && f.k() == 77 && f.d() == 66, "最高=最低：K、D 維持前一日");
    }

    // ---------- 分格 ----------
    static void buckets() {
        section("分格邊界");
        eq("DN_50P", Buckets.volume(-50), "量 -50% 歸「減 50% 以上」");
        eq("DN_30_50", Buckets.volume(-49.99), "-49.99");
        eq("DN_30_50", Buckets.volume(-30), "-30 歸 30～50");
        eq("DN_0_10", Buckets.volume(-0.01), "-0.01");
        eq("UP_0_10", Buckets.volume(0), "0 歸增 0～10");
        eq("UP_10_30", Buckets.volume(10), "10 歸增 10～30");
        eq("UP_200P", Buckets.volume(200), "200 歸增 200 以上");
        Set<String> valid = new HashSet<>();
        Buckets.ALL.get(Buckets.VOLUME).forEach(b -> valid.add(b.code()));
        boolean allValid = true;
        for (double x = -120; x <= 400; x += 0.5) allValid &= valid.contains(Buckets.volume(x));
        check(allValid, "量能每個值都落在某一格");
        eq("D0_2", Buckets.ma5Days(2), "2 日");
        eq("D3_4", Buckets.ma5Days(3), "3 日");
        eq("D10P", Buckets.ma5Days(10), "10 日");
        eq("A_5_20", Buckets.maPosition(10, 9, 9, 11), "站上 5、20，跌破 60");
        eq("A_NONE", Buckets.maPosition(10, 10, 10, 10), "價等於均線算跌破");
        eq("LT_236", Buckets.fib(0.2359), "回撤 23.59%");
        eq("R236_382", Buckets.fib(0.236), "回撤 23.6% 歸下一格");
        eq("GE_618", Buckets.fib(0.618), "回撤 61.8%");
        eq(null, Buckets.fib(null), "高低相同不分格");
    }

    // ---------- 報酬（文件 6.4 範例）----------
    static void returns() {
        section("報酬率");
        double cost = (100 + 102) / 2.0;
        eq(101.0, cost, "模擬成本 101");
        check(Math.abs(ResearchPipeline.ret(105, cost) - 3.9604) < 1e-3, "開盤 +3.96%");
        check(Math.abs(ResearchPipeline.ret(110, cost) - 8.9109) < 1e-3, "最高 +8.91%");
        check(Math.abs(ResearchPipeline.ret(99, cost) - -1.9802) < 1e-3, "最低 -1.98%");
        check(Math.abs(ResearchPipeline.ret(108, cost) - 6.9307) < 1e-3, "收盤 +6.93%");
    }

    // ---------- 和 JavaScript 模擬引擎逐項、逐字比對 ----------
    static void crossCheck(String fx) throws Exception {
        section("與模擬引擎交叉比對（8 組資料、每個交易日的貼文逐字相同）");
        int totalPosts = 0, totalSignals = 0;
        for (int seed = 1; seed <= 8; seed++) {
            CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_" + seed + ".csv"));
            InMemorySignalStore store = new InMemorySignalStore();
            ResearchPipeline pipe = new ResearchPipeline(src, store, src.tradingDays().get(60));
            Map<String, List<String>> expectedPosts = readPosts(Path.of(fx, "posts_" + seed + ".txt"));
            for (LocalDate d : src.tradingDays()) {
                pipe.runDay(d);
                if (pipe.dayNumber(d) < 1) continue;
                List<String> got = PostComposer.compose(DayReportBuilder.build(store, src, d, pipe.dayNumber(d)));
                List<String> exp = expectedPosts.get(d.toString());
                totalPosts += got.size();
                if (!got.equals(exp)) {
                    check(false, "seed " + seed + " " + d + " 貼文不同");
                    for (int i = 0; i < Math.min(got.size(), exp.size()); i++) if (!got.get(i).equals(exp.get(i))) { System.out.println("--- Java 第 " + (i + 1) + " 則\n" + got.get(i) + "\n--- JS\n" + exp.get(i)); break; }
                } else check(true, "");
                for (String p : got) check(p.codePointCount(0, p.length()) <= 500, "seed " + seed + " " + d + " 超過 500 字");
            }
            // 訊號逐筆比對
            List<String> lines = Files.readAllLines(Path.of(fx, "signals_" + seed + ".csv"), StandardCharsets.UTF_8);
            List<Signal> sigs = store.allSignals();
            eq(lines.size(), sigs.size(), "seed " + seed + " 訊號筆數");
            for (int i = 0; i < Math.min(lines.size(), sigs.size()); i++) {
                String[] f = lines.get(i).split(",");
                Signal s = sigs.get(i);
                String tag = "seed " + seed + " " + f[0];
                eq(f[0], s.id, tag + " 編號");
                eq(f[2], s.signalDate.toString(), tag + " 日期");
                check(Math.abs(Double.parseDouble(f[3]) - s.k1300) < 1e-6, tag + " K");
                check(Math.abs(Double.parseDouble(f[4]) - s.d1300) < 1e-6, tag + " D");
                check(Math.abs(Double.parseDouble(f[5]) - s.cost) < 1e-5, tag + " 成本");
                eq(f[6], s.status.name(), tag + " 狀態");
                if (f[6].equals("DONE")) check(Math.abs(Double.parseDouble(f[7]) - s.rOpen) < 1e-6, tag + " 開盤報酬");
                eq(f[8], s.vote ? "1" : "0", tag + " 投票資格");
                eq(Integer.parseInt(f[9]), s.indicators.ma5RiseDays(), tag + " 5MA 遞增日數");
                eq(f[10], Buckets.label(Buckets.MA_POS, s.buckets.get(Buckets.MA_POS)), tag + " 均線位置");
                eq(f[11], Buckets.label(Buckets.BB, s.buckets.get(Buckets.BB)), tag + " 布林");
                totalSignals++;
            }
            // 每個分類的票數加總必須等於獲利交易數（FIB 在高低相同時不分格，除外）
            long win = sigs.stream().filter(s -> s.status == Signal.Status.DONE && s.vote).count();
            for (String cat : Buckets.ALL.keySet()) {
                int sum = store.tally().getOrDefault(cat, Map.of()).values().stream().mapToInt(Integer::intValue).sum();
                if (!cat.equals(Buckets.FIB)) eq((int) win, sum, "seed " + seed + " " + cat + " 票數加總 = 獲利交易數");
            }
        }
        System.out.println("  比對了 " + totalSignals + " 筆訊號、" + totalPosts + " 則貼文");
    }

    // ---------- 重啟後用歷史日K暖機 ----------
    static void restartRecovery(String fx) throws Exception {
        section("重啟暖機（每個交易日都重啟一次，貼文仍逐字相同）");
        for (int seed = 1; seed <= 8; seed++) {
            CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_" + seed + ".csv"));
            InMemorySignalStore store = new InMemorySignalStore();
            LocalDate start = src.tradingDays().get(60);
            Map<String, List<String>> expectedPosts = readPosts(Path.of(fx, "posts_" + seed + ".txt"));
            for (LocalDate d : src.tradingDays()) {
                if (d.isBefore(start)) continue;
                ResearchPipeline pipe = new ResearchPipeline(src, store, start);    // 重啟：記憶體狀態全部歸零
                String before = snapshot(store);
                pipe.warmUp(d);
                eq(before, snapshot(store), "seed " + seed + " " + d + " 暖機不得寫入");
                pipe.runDay(d);
                List<String> got = PostComposer.compose(DayReportBuilder.build(store, src, d, pipe.dayNumber(d)));
                if (V3_FIXTURES) eq(expectedPosts.get(d.toString()), got, "seed " + seed + " " + d + " 重啟後貼文");
                pipe.warmUp(d);                                                      // 重複暖機無副作用
            }
            if (V3_FIXTURES) eq(Files.readAllLines(Path.of(fx, "signals_" + seed + ".csv")).size(), store.allSignals().size(),
                    "seed " + seed + " 重啟後訊號筆數");
        }
        CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_1.csv"));
        ResearchPipeline pipe = new ResearchPipeline(src, new InMemorySignalStore(), src.tradingDays().get(60));
        check(pipe.hasData(src.tradingDays().get(0)), "有行情的日期");
        check(!pipe.hasData(LocalDate.of(1999, 1, 4)), "沒有行情的日期");
    }

    static String snapshot(InMemorySignalStore store) {
        StringBuilder sb = new StringBuilder(store.events().size() + " " + store.tally());
        for (Signal s : store.allSignals()) sb.append(' ').append(s.id).append(s.status);
        return sb.toString();
    }


    // ---------- 每日盤後執行 ----------
    /** 每天重建流程（正式排程的做法）要和連續執行的貼文相同；不能安全執行時不可寫入任何東西。 */
    static void postFormat() {
        section("戰報格式（DAY 編號、0 值統計、勝率、無資料區塊不出現）");
        List<String> empty = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 1), 1, List.of(), 12, List.of(), Map.of(), 0, 0));
        eq("今日戰報 12/01 DAY 1\n※ 公開研究紀錄，非投資建議\n\n股數：0 / 12", empty.get(0), "沒有選股時主文只剩標題、免責聲明與股數");
        check(empty.stream().noneMatch(p -> p.contains("今日選股") || p.startsWith("報酬")), "沒有資料的區塊整段不出現");
        eq("績效（扣交易成本 0.585%；獲利＝隔日開盤報酬 > 0.6%）\n尚無已結算交易", empty.get(1), "沒有已結算交易時績效只有一行說明");
        check(empty.get(2).startsWith("統計："), "沒有已結算交易時不出現比較");
        check(empty.stream().anyMatch(p -> p.contains("統計：累計交易 0 筆／獲利 0 筆，勝率 0%")), "統計標題含累計交易、獲利與勝率");
        check(empty.stream().noneMatch(p -> p.contains("續")), "不出現「續」");
        check(empty.stream().anyMatch(p -> p.contains("　０／　０　量減 50% 以上")), "0 值統計照常顯示（獲利／交易）");
        Map<String, Map<String, DayReport.Cell>> cells = Map.of(Buckets.VOLUME, Map.of("UP_0_10", new DayReport.Cell(2, 5)));
        List<String> withCells = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 1), 1, List.of(), 12, List.of(), cells, 2, 5));
        check(withCells.stream().anyMatch(p -> p.contains("　２／　５　量增 0～10%")), "每格顯示獲利／交易筆數");
        check(withCells.stream().anyMatch(p -> p.contains("　０／　０　量減 50% 以上")), "沒有交易的格子顯示 0／0");
        check(empty.stream().noneMatch(p -> p.contains("1/2") || p.contains("2/2")), "統計沒有分頁編號");
        List<String> withWins = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 1), 1, List.of(), 12, List.of(), Map.of(), 3, 12));
        check(withWins.stream().anyMatch(p -> p.contains("統計：累計交易 12 筆／獲利 3 筆，勝率 25%")), "勝率 = 獲利 ÷ 已結算交易");
        eq("0", PostComposer.winRate(new DayReport(LocalDate.of(2026, 12, 1), 1, List.of(), 0, List.of(), Map.of(), 0, 0)), "沒有選股時勝率為 0.0");
        for (String p : empty) check(p.codePointCount(0, p.length()) <= 500, "每則不超過 500 字");

        List<DayReport.Pick> picks = new java.util.ArrayList<>();
        List<DayReport.Result> results = new java.util.ArrayList<>();
        for (int i = 0; i < 53; i++) {
            picks.add(new DayReport.Pick("測試股", String.valueOf(9000 + i), 1.5, 100, 85));
            results.add(new DayReport.Result("測試股", String.valueOf(8000 + i), false, 1, 2, ""));
        }
        List<String> many = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 3), 3, picks, 73, results, Map.of(), 0, 0));
        check(many.stream().allMatch(p -> p.codePointCount(0, p.length()) <= 500), "選股很多時每則仍不超過 500 字");
        eq("今日戰報 12/03 DAY 3\n※ 公開研究紀錄，非投資建議\n\n股數：53 / 73", many.get(0), "選股區塊放不下時主文只有標題、免責聲明與股數");
        String joined = String.join("\n\n", many);
        for (DayReport.Pick p : picks) eq(1, (int) many.stream().filter(t -> t.contains(p.code() + "\n漲跌幅：+1.50%\n成本價：100.00\nK值：85.00")).count(), "每檔選股完整出現一次 " + p.code());
        for (DayReport.Result x : results) check(joined.contains(x.code() + "\n開盤報酬率"), "每筆報酬都在且沒被切開 " + x.code());
    }

    static void dailyRun(String fx) throws Exception {
        section("每日盤後執行");
        CsvMarketData full = new CsvMarketData(Path.of(fx, "bars_4.csv"));
        List<LocalDate> days = full.tradingDays();
        LocalDate start = days.get(60);
        // 對照組：推算開始前的鎖定後，同一個流程連續跑完
        InMemorySignalStore continuousStore = new InMemorySignalStore();
        Set<String> seeded = ResearchPipeline.lockedFromHistory(full, start);
        seeded.forEach(code -> continuousStore.setLocked(code, true));
        ResearchPipeline continuous = new ResearchPipeline(full, continuousStore, start);
        InMemorySignalStore store = new InMemorySignalStore();
        boolean same = true;
        for (LocalDate d : days) {
            continuous.runDay(d);
            if (d.isBefore(start)) continue;
            List<String> expected = PostComposer.compose(DayReportBuilder.build(continuousStore, full, d, continuous.dayNumber(d)));
            // 模擬資料的日期可能跳過平日，所以允許缺日
            same &= expected.equals(DailyRun.run(until(full, d), store, TradingCalendar.weekdaysOnly(), start, d, true));
        }
        check(same, "每天重建流程的貼文和連續執行相同");
        check(!seeded.isEmpty(), "模擬資料推算出有鎖定的股票");
        lockSeeding();
        LocalDate last = days.get(days.size() - 1);
        String before = snapshot(store);
        List<String> lastPosts = DailyRun.run(until(full, last), store, TradingCalendar.weekdaysOnly(), start, last, true);
        eq(before, snapshot(store), "同一天重跑沒有副作用");
        refused(() -> DailyRun.run(until(full, days.get(70)), store, TradingCalendar.weekdaysOnly(), start, days.get(70), true), "已處理較新的日子時拒絕回頭跑");
        eq(before, snapshot(store), "拒絕回頭跑時沒有寫入");
        // 重啟後補發：從資料庫重新組出貼文
        eq(lastPosts, DailyRun.composePosts(until(full, last), store, start, last), "重新組出的貼文和流程產生的完全相同");
        eq(before, snapshot(store), "重新組貼文沒有寫入");
        refused(() -> DailyRun.composePosts(until(full, days.get(70)), store, start, days.get(70)), "已處理較新的日子時拒絕重組舊貼文");

        InMemorySignalStore empty = new InMemorySignalStore();
        refused(() -> DailyRun.run(full, empty, TradingCalendar.weekdaysOnly(), start, days.get(70), true), "行情包含之後的日子時拒絕");
        refused(() -> DailyRun.run(until(full, last), empty, TradingCalendar.weekdaysOnly(), start, last.plusDays(1), true), "當天沒有日K時拒絕");
        refused(() -> DailyRun.run(until(full, days.get(59)), empty, TradingCalendar.weekdaysOnly(), start, days.get(59), true), "早於研究起始日時拒絕");
        LocalDate monday = LocalDate.of(2026, 11, 23), friday = monday.minusDays(3), thursday = monday.minusDays(4);
        refused(() -> DailyRun.run(calendarOnly(List.of(thursday, monday)), empty, TradingCalendar.weekdaysOnly(), thursday, monday, false), "缺前一個平日的日K時拒絕");
        check(empty.events().isEmpty() && empty.allSignals().isEmpty(), "拒絕時沒有寫入");
        check(!DailyRun.run(calendarOnly(List.of(thursday, monday)), empty, TradingCalendar.weekdaysOnly(), thursday, monday, true).isEmpty(), "允許缺日時照常執行");
        check(!DailyRun.run(calendarOnly(List.of(friday, monday)), empty, TradingCalendar.weekdaysOnly(), friday, monday, false).isEmpty(), "跨週末不算缺日");
    }

    /** 收盤都在最高點時 K 依序為 66.7、77.8、85.2；之後收在最低點為 56.8、37.9。 */
    static void lockSeeding() {
        LocalDate first = LocalDate.of(2026, 11, 2);                  // 週一
        double[] closes = {110, 110, 110, 90, 90};
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < closes.length; i++)
            bars.add(new Bar(first.plusDays(i), 100, 110, 90, closes[i], 10, 999, 0));   // 量很小也要鎖定
        MarketDataSource src = new MarketDataSource() {
            public List<LocalDate> tradingDays() { return bars.stream().map(Bar::date).toList(); }
            public List<StockInfo> stocks() { return List.of(new StockInfo("1111", "測試")); }
            public Optional<Bar> bar(String c, LocalDate d) { return bars.stream().filter(b -> b.date().equals(d)).findFirst(); }
            public Optional<Snapshot> snapshot(String c, LocalDate d) { return Optional.empty(); }
        };
        eq(Set.of(), ResearchPipeline.lockedFromHistory(src, first.plusDays(2)), "K 未達 80：不鎖定");
        eq(Set.of("1111"), ResearchPipeline.lockedFromHistory(src, first.plusDays(3)), "K 達到 80：鎖定");
        eq(Set.of(), ResearchPipeline.lockedFromHistory(src, first.plusDays(4)), "v4：K 掉到 56.8 ≤ 60：解鎖");
        eq(Set.of(), ResearchPipeline.lockedFromHistory(src, first.plusDays(5)), "K 掉到 37.9：解鎖");

        InMemorySignalStore store = new InMemorySignalStore();
        LocalDate day = first.plusDays(3);
        DailyRun.run(until(src, day), store, TradingCalendar.weekdaysOnly(), day, day, false);
        check(store.isLocked("1111"), "第一次執行套用推算的鎖定");
        store.log(day, "1111", "MISSING_1300");
        store.setLocked("1111", false);                                   // 假設研究期間已經解鎖
        DailyRun.run(until(src, day), store, TradingCalendar.weekdaysOnly(), day, day, false);
        check(!store.isLocked("1111"), "已有紀錄後不再推算，不蓋掉實際狀態");
    }

    static void refused(Runnable r, String name) {
        try { r.run(); check(false, name); }
        catch (IllegalStateException e) { check(true, name); }
    }

    static MarketDataSource until(MarketDataSource s, LocalDate last) {
        return new MarketDataSource() {
            public List<LocalDate> tradingDays() { return s.tradingDays().stream().filter(d -> !d.isAfter(last)).toList(); }
            public List<StockInfo> stocks() { return s.stocks(); }
            public Optional<Bar> bar(String c, LocalDate d) { return s.bar(c, d); }
            public Optional<Snapshot> snapshot(String c, LocalDate d) { return s.snapshot(c, d); }
        };
    }

    static MarketDataSource calendarOnly(List<LocalDate> days) {
        return new MarketDataSource() {
            public List<LocalDate> tradingDays() { return days; }
            public List<StockInfo> stocks() { return List.of(); }
            public Optional<Bar> bar(String c, LocalDate d) { return Optional.empty(); }
            public Optional<Snapshot> snapshot(String c, LocalDate d) { return Optional.empty(); }
        };
    }

    // ---------- 候選股票篩選與盤中時段 ----------
    static void quoteRules(String fx) throws Exception {
        section("候選股票篩選與盤中查詢時段");
        int wrong = 0, skipped = 0;
        for (int i = 0; i <= 10000; i++) {
            double prev = i / 100.0;
            for (int rsv = -1; rsv <= 100; rsv++) {                 // -1 代表最高等於最低
                KdValue v = rsv < 0 ? KdCalculator.next(prev, 50, 10, 10, 10) : KdCalculator.next(prev, 50, 100, 0, rsv);
                for (boolean locked : new boolean[]{false, true}) {
                    if (TriggerRule.needsQuote(locked, prev)) continue;
                    skipped++;
                    for (boolean liquid : new boolean[]{false, true}) {
                        Action act = TriggerRule.decide(locked, v.k(), liquid);
                        if (act != Action.NOTHING && act != Action.STAY_LOCKED) wrong++;
                    }
                }
            }
        }
        check(skipped > 0, "有被篩掉的情況");
        eq(0, wrong, "被篩掉的股票不可能觸發、鎖定或解鎖");
        check(TriggerRule.needsQuote(false, 70) && !TriggerRule.needsQuote(false, 69.99), "未鎖定邊界 70");
        check(TriggerRule.needsQuote(true, 90) && !TriggerRule.needsQuote(true, 90.01), "v4：已鎖定邊界 90");

        long queried = 0, all = 0;
        int maxPerDay = 0;
        for (int seed = 1; seed <= 8; seed++) {
            CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_" + seed + ".csv"));
            List<String> asked = new ArrayList<>();
            InMemorySignalStore store = new InMemorySignalStore();
            LocalDate start = src.tradingDays().get(60);
            ResearchPipeline pipe = new ResearchPipeline(quoting(src, null, asked), store, start);
            for (LocalDate d : src.tradingDays()) {
                pipe.warmUp(d);
                Set<String> expect = new HashSet<>();
                pipe.candidates().forEach(s -> expect.add(s.code()));
                asked.clear();
                pipe.runDay(d);
                if (d.isBefore(start)) continue;
                // 停牌股可能列在候選裡（盤前不知道會停牌），但流程不會向來源查
                src.stocks().forEach(s -> { if (src.bar(s.code(), d).isEmpty()) expect.remove(s.code()); });
                eq(expect, new HashSet<>(asked), "seed " + seed + " " + d + " 查詢的股票 = 候選股票");
                eq(expect.size(), asked.size(), "seed " + seed + " " + d + " 每檔只查一次");
                queried += asked.size();
                all += src.stocks().size();
                maxPerDay = Math.max(maxPerDay, asked.size());
            }
        }
        System.out.println("  模擬資料：查詢 " + queried + " / " + all + " 檔次，單日最多 " + maxPerDay + " 檔");

        int normal = signalsWithQuoteAt(fx, LocalTime.of(13, 0));
        check(normal > 0, "13:00 查到有訊號");
        eq(normal, signalsWithQuoteAt(fx, LocalTime.of(13, 24, 59)), "13:24:59 仍在時段內");
        // v4：時段外的盤中值不採用，結果等同完全沒有查到（收盤 K 仍可建訊號）
        int none = signalsWithoutQuotes(fx);
        check(none > 0, "v4：盤中沒有值時，收盤 K ≥ 80 仍可建訊號");
        eq(none, signalsWithQuoteAt(fx, LocalTime.of(12, 59, 59)), "13:00 前查的不採用");
        eq(none, signalsWithQuoteAt(fx, LocalTime.of(13, 25)), "13:25 起查的不採用");
        eq(none, signalsWithQuoteAt(fx, LocalTime.of(13, 30)), "收盤後查的不採用");
    }

    /** 包裝資料來源：記下被查詢的股票；at 不是 null 時把查詢時間改成 at。 */
    static MarketDataSource quoting(MarketDataSource in, LocalTime at, List<String> asked) {
        return new MarketDataSource() {
            public List<LocalDate> tradingDays() { return in.tradingDays(); }
            public List<StockInfo> stocks() { return in.stocks(); }
            public Optional<Bar> bar(String code, LocalDate day) { return in.bar(code, day); }
            public Optional<Snapshot> snapshot(String code, LocalDate day) {
                asked.add(code);
                return in.snapshot(code, day).map(q -> at == null ? q
                        : new Snapshot(q.open(), q.high(), q.low(), q.price(), q.volume(), at));
            }
        };
    }

    static int signalsWithoutQuotes(String fx) throws Exception {
        CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_1.csv"));
        MarketDataSource none = new MarketDataSource() {
            public List<LocalDate> tradingDays() { return src.tradingDays(); }
            public List<StockInfo> stocks() { return src.stocks(); }
            public Optional<Bar> bar(String c, LocalDate d) { return src.bar(c, d); }
            public Optional<Snapshot> snapshot(String c, LocalDate d) { return Optional.empty(); }
        };
        InMemorySignalStore store = new InMemorySignalStore();
        new ResearchPipeline(none, store, src.tradingDays().get(60)).runAll();
        return store.allSignals().size();
    }

    static int signalsWithQuoteAt(String fx, LocalTime at) throws Exception {
        CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_1.csv"));
        InMemorySignalStore store = new InMemorySignalStore();
        new ResearchPipeline(quoting(src, at, new ArrayList<>()), store, src.tradingDays().get(60)).runAll();
        return store.allSignals().size();
    }

    // ---------- 富果客戶端（本機假伺服器；回應內容依官方文件欄位手寫）----------
    static void fugle() throws Exception {
        section("富果行情客戶端（假伺服器）");
        Deque<Object[]> replies = new ArrayDeque<>();           // {狀態碼, 內容}
        List<String> requests = new ArrayList<>(), keys = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            requests.add(ex.getRequestURI().toString());
            keys.add(ex.getRequestHeaders().getFirst("X-API-KEY"));
            Object[] r = replies.isEmpty() ? new Object[]{500, ""} : replies.poll();
            byte[] body = ((String) r[1]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders((int) r[0], body.length == 0 ? -1 : body.length);
            if (body.length > 0) ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            List<Duration> sleeps = new ArrayList<>();
            Instant[] now = {ZonedDateTime.of(2026, 11, 27, 13, 0, 5, 0, ZoneId.of("Asia/Taipei")).toInstant()};
            Clock clock = new Clock() {
                public ZoneId getZone() { return ZoneId.of("Asia/Taipei"); }
                public Clock withZone(ZoneId z) { return this; }
                public Instant instant() { return now[0]; }
            };
            FugleClient api = new FugleClient("http://127.0.0.1:" + server.getAddress().getPort() + "/v1.0/stock",
                    "SECRETKEY", clock, d -> { sleeps.add(d); now[0] = now[0].plus(d); });

            String q = "{\"date\":\"2026-11-27\",\"symbol\":\"2330\",\"name\":\"台積電\",\"openPrice\":100,\"highPrice\":105.5,"
                    + "\"lowPrice\":99,\"closePrice\":104,\"lastPrice\":999,\"bids\":[{\"price\":103.5,\"size\":2}],"
                    + "\"total\":{\"tradeVolume\":1234,\"time\":1685322000049353},\"isTrial\":false,\"x\":null}";
            replies.add(new Object[]{200, q});
            Snapshot s = api.quote("2330").orElseThrow();
            eq(new Snapshot(100, 105.5, 99, 104, 1234, LocalTime.of(13, 0, 5)), s, "現價用 closePrice，不用含試撮的 lastPrice");
            eq("/v1.0/stock/intraday/quote/2330", requests.get(0), "報價網址");
            eq("SECRETKEY", keys.get(0), "金鑰放在標頭");
            check(!requests.get(0).contains("SECRETKEY"), "金鑰不進網址");
            check(sleeps.isEmpty(), "第一次不用等");

            replies.add(new Object[]{200, q.replace("2026-11-27", "2026-11-26")});
            check(api.quote("2330").isEmpty(), "回的是前一天的資料：不採用");
            eq(Duration.ofMillis(1050), sleeps.get(0), "同類請求至少間隔 1.05 秒");
            replies.add(new Object[]{200, q.replace("\"x\":null", "\"tradingHalt\":{\"isHalted\":true}")});
            check(api.quote("2330").isEmpty(), "暫停交易：不採用");
            replies.add(new Object[]{200, "{\"date\":\"2026-11-27\",\"symbol\":\"2330\",\"total\":{\"tradeVolume\":0}}"});
            check(api.quote("2330").isEmpty(), "今天還沒成交：不採用");
            replies.add(new Object[]{404, "{}"});
            check(api.quote("2330").isEmpty(), "404：沒有資料");

            sleeps.clear();
            replies.add(new Object[]{429, "{}"});
            replies.add(new Object[]{200, q});
            Snapshot retried = api.quote("2330").orElseThrow();
            check(sleeps.contains(Duration.ofSeconds(60)), "429 等 60 秒再試");
            check(retried.queriedAt().isAfter(LocalTime.of(13, 1)), "查詢時間記重試成功那次");

            for (int status : new int[]{401, 403}) {
                int before = requests.size();
                replies.add(new Object[]{status, "{}"});
                eq(status, fugleStatus(() -> api.quote("2330")), status + " 丟出例外");
                eq(before + 1, requests.size(), status + " 不重試");
            }
            int before = requests.size();
            eq(500, fugleStatus(() -> api.quote("2330")), "伺服器一直出錯");
            eq(before + 3, requests.size(), "5xx 最多試 3 次");
            replies.add(new Object[]{200, "<html>"});
            eq(0, fugleStatus(() -> api.quote("2330")), "看不懂的回應");
            replies.add(new Object[]{200, q.replace("\"lowPrice\":99", "\"lowPrice\":200")});
            eq(0, fugleStatus(() -> api.quote("2330")), "開高低收不合理");

            replies.add(new Object[]{200, "{\"symbol\":\"2330\",\"data\":["
                    + "{\"date\":\"2026-11-26\",\"open\":10,\"high\":11,\"low\":9,\"close\":10.5,\"volume\":2500999},"
                    + "{\"date\":\"2026-11-25\",\"open\":10,\"high\":10,\"low\":10,\"close\":10,\"volume\":999}]}"});
            List<Bar> bars = api.dailyBars("2330", LocalDate.of(2025, 11, 28), LocalDate.of(2026, 11, 27));
            eq(2, bars.size(), "日K筆數");
            eq(LocalDate.of(2026, 11, 25), bars.get(0).date(), "由舊到新");
            eq(2500L, bars.get(1).volume(), "股換張");
            eq(0L, bars.get(0).volume(), "不足一張捨去");
            String url = requests.get(requests.size() - 1);
            check(url.contains("from=2025-11-28&to=2026-11-27") && url.contains("adjusted=false") && url.contains("timeframe=D"), "日K參數");
            replies.add(new Object[]{404, "{}"});
            check(api.dailyBars("2330", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2)).isEmpty(), "查無資料回空清單");
            check(rejects(() -> uncheck(() -> api.dailyBars("2330", LocalDate.of(2025, 11, 27), LocalDate.of(2026, 11, 27)))), "滿一年要拒絕");
            // 收盤後回查 13:00：1 分K，只取 13:00（含）以前；13:01 那根不採用
            String candles = "{\"date\":\"2026-11-27\",\"symbol\":\"2330\",\"timeframe\":\"1\",\"data\":["
                    + "{\"date\":\"2026-11-27T09:00:00.000+08:00\",\"open\":100,\"high\":102,\"low\":99,\"close\":101,\"volume\":5},"
                    + "{\"date\":\"2026-11-27T12:59:00.000+08:00\",\"open\":101,\"high\":105,\"low\":100,\"close\":104,\"volume\":3},"
                    + "{\"date\":\"2026-11-27T13:00:00.000+08:00\",\"open\":104,\"high\":104,\"low\":103,\"close\":103.5,\"volume\":2},"
                    + "{\"date\":\"2026-11-27T13:01:00.000+08:00\",\"open\":103.5,\"high\":110,\"low\":103,\"close\":109,\"volume\":9}]}";
            replies.add(new Object[]{200, candles});
            Snapshot at1300 = api.minuteSnapshotAt1300("2330", LocalDate.of(2026, 11, 27)).orElseThrow();
            eq(new Snapshot(100, 105, 99, 103.5, 10, LocalTime.of(13, 0)), at1300, "13:00 盤中值：開高低取 13:00 前、現價取 13:00 那根收盤");
            check(requests.get(requests.size() - 1).equals("/v1.0/stock/intraday/candles/2330?timeframe=1&sort=asc"), "分K網址");
            replies.add(new Object[]{200, candles.replace("2026-11-27", "2026-11-26")});
            check(api.minuteSnapshotAt1300("2330", LocalDate.of(2026, 11, 27)).isEmpty(), "分K日期不是該天：不採用");
            replies.add(new Object[]{200, "{\"date\":\"2026-11-27\",\"data\":[{\"date\":\"2026-11-27T13:01:00.000+08:00\",\"open\":104,\"high\":104,\"low\":103,\"close\":103.5,\"volume\":2}]}"});
            check(api.minuteSnapshotAt1300("2330", LocalDate.of(2026, 11, 27)).isEmpty(), "13:00 前沒有成交：回空值");
            replies.add(new Object[]{404, "{}"});
            check(api.minuteSnapshotAt1300("2330", LocalDate.of(2026, 11, 27)).isEmpty(), "分K 404：回空值");
            check(rejects(() -> uncheck(() -> api.quote("../secret"))), "不合法代號要拒絕");
            check(rejects(() -> new FugleClient(" ")), "沒有金鑰要拒絕");
        } finally {
            server.stop(0);
        }
    }

    // ---------- 回補批次流程 ----------
    static void backfill() throws Exception {
        section("回補歷史日K批次流程");
        List<String> saved = new ArrayList<>(), issues = new ArrayList<>(), asked = new ArrayList<>();
        com.kd80.market.Backfill.Sink<RuntimeException> sink = new com.kd80.market.Backfill.Sink<>() {
            public com.kd80.market.JdbcBarStore.Saved save(String code, List<Bar> bars) {
                saved.add(code);
                return new com.kd80.market.JdbcBarStore.Saved(2, 1, 1);
            }
            public void failed(String code, String type, String detail) { issues.add(code + ":" + type); }
        };
        List<Bar> one = List.of(new Bar(LocalDate.of(2026, 11, 26), 10, 11, 9, 10, 5, Double.POSITIVE_INFINITY, 0));

        var s = com.kd80.market.Backfill.run(List.of("A", "B", "C", "D"), code -> {
            if (code.equals("B")) throw new java.io.IOException("斷線");
            if (code.equals("C")) return List.of();
            return one;
        }, sink);
        eq(List.of("A", "D"), saved, "失敗和查無資料的不寫入，其他繼續");
        eq(List.of("B:API_ERROR"), issues, "失敗有記錄");
        eq(List.of("B"), s.failed(), "回報失敗代號");
        eq(3, s.done(), "完成檔數含查無資料");
        eq(1, s.empty(), "查無資料檔數");
        eq(4, s.inserted(), "新增加總");
        eq(2, s.unchanged(), "已存在加總");
        eq(2, s.conflicts(), "衝突加總");
        check(s.stopped() == null, "跑完沒有提早停止");

        var down = com.kd80.market.Backfill.run(List.of("1", "2", "3", "4", "5", "6", "7"), code -> {
            asked.add(code);
            throw new java.io.IOException("斷線");
        }, sink);
        eq(com.kd80.market.Backfill.MAX_CONSECUTIVE_FAILURES, asked.size(), "連續失敗就停止");
        check(down.stopped() != null, "有停止原因");

        asked.clear();
        var reset = com.kd80.market.Backfill.run(List.of("1", "2", "3", "4", "5", "6", "7", "8", "9"), code -> {
            asked.add(code);
            if (code.equals("5")) return one;
            throw new java.io.IOException("斷線");
        }, sink);
        eq(9, asked.size(), "中間成功一次，連續次數重算");
        check(reset.stopped() == null, "不算提早停止");
    }

    // ---------- 盤中掃描流程 ----------
    static void intradayScan() throws Exception {
        section("盤中掃描流程");
        List<StockInfo> list = new ArrayList<>();
        for (String code : new String[]{"A", "B", "C", "D"}) list.add(new StockInfo(code, code));
        List<String> saved = new ArrayList<>(), issues = new ArrayList<>(), asked = new ArrayList<>();
        com.kd80.market.IntradayScan.Sink<RuntimeException> sink = new com.kd80.market.IntradayScan.Sink<>() {
            public void save(String code, Snapshot s) { saved.add(code); }
            public void failed(String code, String type, String detail) { issues.add(code + ":" + type); }
        };
        LocalTime[] now = {LocalTime.of(13, 0)};

        var s = com.kd80.market.IntradayScan.run(list, code -> {
            if (code.equals("B")) throw new java.io.IOException("斷線");
            if (code.equals("C")) return Optional.empty();
            return Optional.of(new Snapshot(1, 1, 1, 1, 1, code.equals("D") ? LocalTime.of(13, 25) : now[0]));
        }, sink, () -> now[0]);
        eq(List.of("A"), saved, "只存時段內查到的");
        eq(List.of("C", "D"), s.noData(), "沒報價和回應超出時段");
        eq(List.of("B"), s.failed(), "失敗代號");
        eq(List.of("B:API_ERROR"), issues, "失敗有記錄");
        check(s.stopped() == null && s.notQueried().isEmpty(), "全部查完");

        var late = com.kd80.market.IntradayScan.run(list, code -> {
            asked.add(code);
            Snapshot q = new Snapshot(1, 1, 1, 1, 1, now[0]);
            now[0] = now[0].plusMinutes(13);
            return Optional.of(q);
        }, sink, () -> now[0]);
        eq(List.of("A", "B"), asked, "13:25 起不再查");
        eq(List.of("C", "D"), late.notQueried(), "回報沒查到的");
        check(late.stopped() != null, "有停止原因");

        asked.clear();
        var early = com.kd80.market.IntradayScan.run(list, code -> { asked.add(code); return Optional.empty(); },
                sink, () -> LocalTime.of(12, 59, 59));
        check(asked.isEmpty() && early.notQueried().size() == 4, "13:00 前不查");

        List<StockInfo> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) many.add(new StockInfo("X" + i, "X"));
        var down = com.kd80.market.IntradayScan.run(many, code -> { throw new java.io.IOException("斷線"); },
                sink, () -> LocalTime.of(13, 1));
        eq(com.kd80.market.Backfill.MAX_CONSECUTIVE_FAILURES, down.failed().size(), "連續失敗就停止");
        eq(4, down.notQueried().size(), "其餘列為沒查到");
    }

    static int fugleStatus(java.util.concurrent.Callable<?> call) throws Exception {
        try {
            call.call();
            return -1;
        } catch (FugleClient.FugleException e) {
            check(!e.getMessage().contains("SECRETKEY"), "例外訊息不含金鑰");
            return e.status;
        }
    }

    static void uncheck(java.util.concurrent.Callable<?> call) {
        try { call.call(); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ---------- 證交所日K解析（資料是仿照官方格式手寫的）----------
    static String quote(String date, String code, String volume, String o, String h, String l, String c) {
        return "{\"Date\":\"" + date + "\",\"Code\":\"" + code + "\",\"Name\":\"測試" + code + "\",\"TradeVolume\":\"" + volume
                + "\",\"OpeningPrice\":\"" + o + "\",\"HighestPrice\":\"" + h + "\",\"LowestPrice\":\"" + l
                + "\",\"ClosingPrice\":\"" + c + "\"}";
    }

    static boolean rejects(Runnable r) {
        try { r.run(); return false; } catch (IllegalArgumentException e) { return true; }
    }

    static void twseDaily() {
        section("證交所日K解析");
        String companies = "[{\"公司代號\":\"1101\",\"產業別\":\"01\",\"住址\":\"a \\\"b\\\" {c}, \\u53f0\"},"
                + "{\"公司代號\":\"2321\",\"產業別\":\"27\"},{\"公司代號\":\"9103\",\"產業別\":\"91\"},"
                + "{\"公司代號\":\"2330\",\"產業別\":\"24\"},{\"公司代號\":\"2317\",\"產業別\":\"31\"}]";
        Set<String> common = TwseDaily.commonStockCodes(companies);
        eq(Set.of("1101", "2321", "2330", "2317"), common, "排除 TDR（產業別 91）");

        String quotes = " [ " + String.join(",",
                quote("1151126", "00400A", "47211651", "10.88", "11.23", "10.88", "11.17"),
                quote("1151126", "9103", "5000", "1.00", "1.10", "0.90", "1.00"),
                quote("1151126", "1101", "12345999", "30.10", "30.50", "29.90", "30.00"),
                quote("1151126", "2321", "141", "", "", "", ""),
                quote("1151126", "2330", "2000", "100", "99", "98", "99"),
                quote("1151126", "2317", "2000", "100", "101", "99", "--")) + " ] ";
        TwseDaily.Result r = TwseDaily.parse(quotes, common);
        eq(LocalDate.of(2026, 11, 26), r.date(), "民國日期轉西元");
        eq(1, r.rows().size(), "ETF、TDR 不收，缺漏與異常不存成日K");
        TwseDaily.Row row = r.rows().get(0);
        eq("1101", row.code(), "代號");
        eq(12345L, row.volume(), "股換張，零股捨去");
        eq("30.10", row.open().toPlainString(), "開盤價保留原值");
        eq("29.90", row.low().toPlainString(), "最低價");
        eq(List.of("2321:INCOMPLETE_DATA", "2330:INVALID_DATA", "2317:INVALID_DATA"),
                r.issues().stream().map(i -> i.code() + ":" + i.type()).toList(), "缺漏與異常分類");

        check(rejects(() -> TwseDaily.parse("[]", common)), "空回應要拒絕");
        check(rejects(() -> TwseDaily.parse("<html>error</html>", common)), "非 JSON 要拒絕");
        check(rejects(() -> TwseDaily.parse("[{\"Date\":\"1151126\"", common)), "截斷的回應要拒絕");
        check(rejects(() -> TwseDaily.parse("[{\"Date\":\"1151126\"}]", common)), "缺欄位要拒絕");
        check(rejects(() -> TwseDaily.parse("[" + quote("1151125", "1101", "1", "1", "1", "1", "1") + ","
                + quote("1151126", "2330", "1", "1", "1", "1", "1") + "]", common)), "混到兩個日期要拒絕");
        check(rejects(() -> TwseDaily.parse("[" + quote("20261126", "1101", "1", "1", "1", "1", "1") + "]", common)), "日期格式改變要拒絕");

        // 證交所官網 MI_INDEX 備援：只取個股表、去掉千分位、"--" 視為缺漏
        String mi = "{\"stat\":\"OK\",\"date\":\"20261130\",\"tables\":["
                + "{\"title\":\"指數\",\"fields\":[\"指數\",\"收盤指數\"],\"data\":[[\"發行量加權股價指數\",\"45,131.20\"]]},"
                + "{\"title\":\"每日收盤行情\",\"fields\":[\"證券代號\",\"證券名稱\",\"成交股數\",\"開盤價\",\"最高價\",\"最低價\",\"收盤價\"],"
                + "\"data\":[[\"1101\",\"台泥\",\"12,345,999\",\"30.10\",\"30.50\",\"29.90\",\"30.00\"],"
                + "[\"2317\",\"鴻海\",\"2,000\",\"100\",\"101\",\"99\",\"--\"],"
                + "[\"2330\",\"台積電\",\"2,000\",\"100\",\"101\",\"98\",\"99\"]]}]}";
        TwseIndexQuotes.Quotes q = TwseIndexQuotes.parse(mi);
        eq(LocalDate.of(2026, 11, 30), q.date(), "MI_INDEX 日期");
        TwseDaily.Result mr = TwseDaily.parseRows(q.rows(), common, "TWSE_MI_INDEX");
        eq(LocalDate.of(2026, 11, 30), mr.date(), "MI_INDEX 轉成 OpenAPI 欄位後日期正確");
        eq(2, mr.rows().size(), "MI_INDEX：2317 收盤為 -- 記為缺漏，1101 與 2330 正常收");
        eq(12345L, mr.rows().get(0).volume(), "MI_INDEX 千分位去掉後換算成張");
        check(TwseIndexQuotes.parse("{\"stat\":\"很抱歉，沒有符合條件的資料!\"}") == null, "MI_INDEX 沒資料時回傳 null");
        check(TwseIndexQuotes.parse("<html>error</html>") == null, "MI_INDEX 非 JSON 回傳 null");
    }

    static Map<String, List<String>> readPosts(Path f) throws Exception {
        Map<String, List<String>> m = new LinkedHashMap<>();
        String day = null;
        List<String> cur = null;
        StringBuilder sb = null;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            if (line.startsWith("@@DAY ")) {
                if (sb != null) cur.add(sb.toString());
                sb = null;
                day = line.substring(6);
                cur = new ArrayList<>();
                m.put(day, cur);
            } else if (line.startsWith("@@POST ")) {
                if (sb != null) cur.add(sb.toString());
                sb = new StringBuilder();
            } else {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        if (sb != null) cur.add(sb.toString());
        return m;
    }

    // ---------- 冪等 ----------
    static void idempotency(String fx) throws Exception {
        section("冪等（重跑不會重複建訊號、重複投票）");
        CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_4.csv"));
        InMemorySignalStore store = new InMemorySignalStore();
        ResearchPipeline pipe = new ResearchPipeline(src, store, src.tradingDays().get(60));
        pipe.runAll();
        int n = store.allSignals().size();
        String tallyBefore = store.tally().toString();
        for (LocalDate d : src.tradingDays()) pipe.runDay(d);          // 全部重跑一次
        eq(n, store.allSignals().size(), "訊號筆數不變");
        eq(tallyBefore, store.tally().toString(), "票數不變");
        Signal first = store.allSignals().get(0);
        check(!store.addVote(first.id, Buckets.VOLUME, first.buckets.get(Buckets.VOLUME)) || !first.vote, "同一訊號同一分類不能再投票");
        Signal dup = new Signal();
        dup.stockCode = first.stockCode;
        dup.signalDate = first.signalDate;
        check(store.insertIfAbsent(dup) == first, "同股票同日不會建立第二筆訊號");
        eq(n, store.allSignals().size(), "插入重複後筆數不變");
    }

    // ---------- Threads 發文（用本機假伺服器，不會連到真的 Threads）----------
    static void publisher() throws Exception {
        section("Threads 發文與去重");
        AtomicInteger creates = new AtomicInteger(), publishes = new AtomicInteger(), failNext = new AtomicInteger(0);
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp;
            int code = 200;
            if (path.endsWith("/threads")) {
                bodies.add(java.net.URLDecoder.decode(body, StandardCharsets.UTF_8));
                if (failNext.get() > 0 && creates.get() == failNext.get()) { failNext.set(0); code = 500; resp = "{\"error\":\"boom\"}"; }
                else resp = "{\"id\":\"C" + creates.incrementAndGet() + "\"}";
            } else if (path.endsWith("/threads_publish")) resp = "{\"id\":\"P" + publishes.incrementAndGet() + "\"}";
            else if (path.endsWith("/refresh_access_token")) resp = "{\"access_token\":\"NEWTOKEN\",\"token_type\":\"bearer\",\"expires_in\":5184000}";
            else if (path.endsWith("/v1.0/me")) {
                if (ex.getRequestURI().getQuery().contains("access_token=BAD")) {
                    code = 400;
                    resp = "{\"error\":{\"message\":\"Error validating access token\",\"type\":\"OAuthException\",\"code\":190}}";
                } else resp = "{\"id\":\"U1\"}";
            }
            else { code = 404; resp = "{}"; }
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            HttpThreadsClient api = new HttpThreadsClient(base, "U1", "TOKEN");
            InMemoryPostLedger ledger = new InMemoryPostLedger();
            ThreadsPublisher pub = new ThreadsPublisher(api, ledger, 0);     // 測試不等待
            LocalDate day = LocalDate.of(2026, 11, 27);
            List<String> posts = List.of("主文：今日戰報 價格 +1.23%", "留言一", "留言二");

            failNext.set(1);                                            // 第 1 則成功後，第 2 次建立 container 失敗
            boolean threw = false;
            try { pub.publishDay(day, posts); } catch (ThreadsException e) { threw = true; }
            check(threw, "第 2 則失敗時拋出例外");
            eq(1, publishes.get(), "失敗前只發出 1 則");
            eq(2, pub.publishDay(day, posts), "重跑只補發剩下 2 則");
            eq(3, publishes.get(), "總共 3 則，沒有重複");
            eq(0, pub.publishDay(day, posts), "再重跑一次不會再發");
            eq(3, publishes.get(), "仍然 3 則");
            check(bodies.stream().anyMatch(b -> b.contains("reply_to_id=P1")), "第 2 則回覆到主文 P1");
            check(bodies.stream().anyMatch(b -> b.contains("reply_to_id=P2")), "第 3 則回覆到第 2 則 P2（串接，順序不會亂）");
            check(bodies.stream().noneMatch(b -> b.contains("text=主文") && b.contains("reply_to_id")), "主文本身不是回覆");
            check(bodies.get(0).contains("text=主文：今日戰報 價格 +1.23%"), "中文與符號沒有被破壞");
            eq("NEWTOKEN", api.refreshToken(), "刷新 token");
            eq("NEWTOKEN", api.currentToken(), "刷新後客戶端改用新 token");
            boolean tokenOk = true;
            try { api.checkToken(); } catch (ThreadsException e) { tokenOk = false; }
            check(tokenOk, "token 有效時檢查通過");
            try { new HttpThreadsClient(base, "U1", "BAD").checkToken(); check(false, "token 失效要丟例外"); }
            catch (ThreadsException e) { check(HttpThreadsClient.isTokenError(e), "辨識出 token 失效（code 190）"); }
            check(!HttpThreadsClient.isTokenError(new ThreadsException("連線失敗：timeout")), "連線失敗不算 token 失效");
        } finally {
            srv.stop(0);
        }
    }

    // ---------- 排程 ----------
    static void tradingCalendar() throws Exception {
        section("休市日曆");
        TradingCalendar cal = TradingCalendar.parse(Files.readAllLines(Path.of("src/spring/resources/holidays.txt")));
        check(!cal.isTradingDay(LocalDate.of(2026, 12, 25)), "12/25 休市");
        check(!cal.isTradingDay(LocalDate.of(2026, 11, 28)), "週六休市");
        check(cal.isTradingDay(LocalDate.of(2026, 11, 30)), "一般週一開市");
        eq(LocalDate.of(2026, 11, 27), cal.previousTradingDay(LocalDate.of(2026, 11, 30)), "週一的前一個交易日是週五");
        eq(LocalDate.of(2026, 12, 24), cal.previousTradingDay(LocalDate.of(2026, 12, 28)), "跨假日和週末");
        eq(LocalDate.of(2027, 2, 1), cal.previousTradingDay(LocalDate.of(2027, 2, 11)), "跨春節連假");
        check(cal.covers(2026) && cal.covers(2027) && !cal.covers(2028), "涵蓋年度");
        eq(false, TradingCalendar.parse(List.of("# 註解", "", "2026-11-30 颱風假")).isTradingDay(LocalDate.of(2026, 11, 30)), "手動加的停市日");
        try { TradingCalendar.parse(List.of("11/30")); check(false, "日期格式錯誤要丟例外"); }
        catch (java.time.format.DateTimeParseException e) { check(true, ""); }
    }

    static void winRule() {
        section("獲利門檻（VOTE-002）");
        LocalDate before = LocalDate.of(2026, 12, 8), from = LocalDate.of(2026, 12, 9);
        check(ResearchPipeline.isWin(0.01, before), "12/09 之前結算：報酬 > 0 就算獲利");
        check(!ResearchPipeline.isWin(0, before), "12/09 之前結算：報酬 0 不算獲利");
        check(!ResearchPipeline.isWin(0.3, from), "12/09 起結算：+0.3% 不算獲利");
        check(!ResearchPipeline.isWin(0.6, from), "12/09 起結算：剛好 +0.6% 不算獲利（必須超過）");
        check(ResearchPipeline.isWin(0.61, from), "12/09 起結算：+0.61% 算獲利");
        check(ResearchPipeline.isWin(0.61, from.plusYears(1)), "之後的日子一樣適用");
        check(!ResearchPipeline.isWin(-1, from), "虧損不算獲利");
    }

    // ---------- 績效（PERF-001）----------
    static Performance.Trade trade(String settle, double rOpen, double rClose, double bench, int up, boolean fromClose, boolean limitUp) {
        LocalDate d = LocalDate.parse(settle);
        return new Performance.Trade(d.minusDays(1), d, rOpen, rClose, Double.NaN, rClose + 1, Performance.netWin(rOpen),
                bench, Double.isNaN(bench) ? Double.NaN : 0.25, Double.isNaN(bench) ? Double.NaN : bench + 1, 0.5, up, fromClose, limitUp);
    }

    static boolean near(double a, double b) { return Math.abs(a - b) < 1e-9; }

    static void performance() {
        section("績效統計（淨報酬、信賴區間、基準、回撤、出場時點、分組）");
        double[] w = Performance.wilson(12, 20);
        check(Math.abs(w[0] - 38.66) < 0.05 && Math.abs(w[1] - 78.12) < 0.05, "Wilson 95%：12/20 ≈ 38.7%～78.1%（methodology 5.4 的例子）");
        double[] w0 = Performance.wilson(0, 10);
        check(w0[0] == 0 && w0[1] > 25 && w0[1] < 35, "0/10 下限為 0");
        check(Double.isNaN(Performance.wilson(0, 0)[0]), "n = 0 沒有區間");
        check(!Performance.netWin(0.6) && Performance.netWin(0.61), "獲利一律 > 0.6%");

        List<Performance.Trade> ts = List.of(
                trade("2026-12-01", 2.585, 1.585, 0.5, 1, false, false),    // 淨 +2
                trade("2026-12-01", -0.415, 0.585, 0.5, 1, true, false),   // 淨 −1
                trade("2026-12-02", 0.585, -0.415, -1, -1, false, true),   // 淨 0
                trade("2026-12-03", -2.415, 0.585, Double.NaN, 0, false, false)); // 淨 −3，沒有基準
        Performance.Stats p = Performance.compute(ts);
        eq(4, p.n(), "筆數");
        eq(1, p.wins(), "獲利筆數");
        check(near(-0.5, p.meanNet()), "平均淨報酬（期望值）= (2 − 1 + 0 − 3) ÷ 4");
        check(near(-0.5, p.medianNet()), "中位數 = (−1 + 0) ÷ 2");
        check(near(2, p.avgGain()), "平均獲利只算淨報酬 > 0");
        check(near(-4 / 3.0, p.avgLoss()), "平均虧損算淨報酬 ≤ 0");
        check(near(-3, p.worstNet()), "最大單筆虧損");
        check(near(0, p.close1().value()) && p.close1().n() == 4, "持有到隔日收盤");
        eq(0, p.close3().n(), "第 3 日還沒到期");
        check(near(1, p.close5().value()) && p.close5().n() == 4, "持有到第 5 日收盤");
        check(near((0.5 + 0.5 - 1) / 3, p.bench().value()) && p.bench().n() == 3, "全市場基準只算有資料的交易");
        check(near(25, p.benchWin()), "全市場基準勝率");
        check(near((1.5 + 1.5 + 0) / 3, p.highK().value()) && near(50, p.highKWin()), "K≥80 對照組");
        check(near(((2.585 - 0.5) + (-0.415 - 0.5) + (0.585 + 1)) / 3, p.excess()), "超額報酬 = 毛報酬 − 基準");
        // 權益：12/01 平均 +0.5% → 12/02 0% → 12/03 −3%
        check(near((1.005 * 0.97 - 1) * 100, p.cumulative()), "累積報酬：同一天等權、逐日複利");
        check(near(-3, p.maxDrawdown()), "最大回撤");
        eq(3, p.days(), "訊號分布在 3 個交易日");
        eq(2, p.maxPerDay(), "單日最多 2 筆");
        eq(new Performance.Group(1, 0, -1.0), p.fromClose(), "收盤觸發子群組");
        eq(1, p.limitUp().n(), "訊號日漲停子群組");
        eq(3, p.excludingLimitUp().n(), "排除漲停後");
        check(p.upDays().n() == 2 && p.upDays().wins() == 1 && near(0.5, p.upDays().meanNet()), "大盤上漲日");
        eq(1, p.downDays().n(), "大盤下跌日（不知道漲跌的不算）");
        eq(0, Performance.Stats.EMPTY.n(), "沒有交易");

        List<String> posts = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 3), 3, List.of(), 4, List.of(), Map.of(), 1, 4, p, List.of()));
        String a = posts.get(1), c = posts.get(2);
        check(a.startsWith("績效（扣交易成本 0.585%；獲利＝隔日開盤報酬 > 0.6%）"), "績效是第 2 則");
        check(a.contains("淨勝率 25%（95% 信賴區間 "), "淨勝率與信賴區間");
        check(a.contains("n=4，來自 3 個交易日，單日最多 2 筆"), "揭露訊號集中度");
        check(a.contains("平均 −0.50%　中位數 −0.50%"), "平均與中位數");
        check(a.contains("最大單筆虧損 −3.00%"), "最大單筆虧損");
        check(a.contains("第 3 日收盤 —（尚未到期）") && a.contains("第 5 日收盤 +1.00%（n=4）"), "出場時點" + a);
        check(c.startsWith("比較（同一天收盤 → 隔日開盤，未扣成本）"), "比較是第 3 則");
        check(c.contains("KD80 訊號：平均 +0.0") && c.contains("%，勝率 25%\n同日"), "KD80 毛報酬（0.085% 附近）" + c);
        check(c.contains("全市場：平均 0.00%，勝率 25%"), "全市場基準");
        check(c.contains("同日 K≥80 全部股票：平均 +1.00%，勝率 50%"), "K≥80 對照組");
        check(c.contains("收盤觸發 1 筆｜0%｜−1.00%"), "分組格式");
        check(c.contains("大盤上漲日 2 筆｜50%｜+0.50%"), "大盤上漲日");
        for (String x : posts) check(x.codePointCount(0, x.length()) <= PostComposer.LIMIT, "每則不超過 500 字");
        double[] b = Performance.benchmark(List.of(1.0, 0.5, -1.0, 0.7));
        check(near(0.3, b[0]) && near(0.5, b[1]), "基準：平均、超過 0.6% 的比例");
    }

    /** 用模擬資料跑完整流程，檢查戰報統計和訊號資料一致。 */
    static void reportStats(String fx) throws Exception {
        section("戰報統計與訊號一致（每格獲利／交易、績效、假設）");
        List<com.kd80.report.Hypothesis> hs = com.kd80.report.Hypothesis.parse(List.of(
                "HA | 2026-01-01 | CDP=NH_AH,GE_AH | 測試 A", "HB | 2026-01-01 | MA_POS=A_5_20_60 & BB=UPPER,BREAK_UP | 測試 B"));
        int totalSettled = 0;
        for (int seed = 1; seed <= 8; seed++) {
            CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_" + seed + ".csv"));
            InMemorySignalStore store = new InMemorySignalStore();
            ResearchPipeline pipe = new ResearchPipeline(src, store, src.tradingDays().get(60));
            pipe.runAll();
            List<LocalDate> days = src.tradingDays();
            LocalDate last = days.get(days.size() - 1), first = days.get(0);
            DayReport r = DayReportBuilder.build(store, src, last, pipe.dayNumber(last), hs, first);
            String tag = "seed " + seed;
            List<Signal> settled = store.allSignals().stream().filter(s -> s.status == Signal.Status.DONE).toList();
            totalSettled += settled.size();
            eq(settled.size(), r.settledSignals(), tag + " 已結算交易數");
            eq(r.settledSignals(), r.perf().n(), tag + " 績效筆數 = 已結算交易數");
            eq((int) settled.stream().filter(s -> s.rOpen > 0.6).count(), r.perf().wins(), tag + " 績效獲利 = 開盤報酬 > 0.6% 的筆數");
            for (String cat : Buckets.ALL.keySet()) {
                Map<String, DayReport.Cell> m = r.buckets().getOrDefault(cat, Map.of());
                int total = m.values().stream().mapToInt(DayReport.Cell::total).sum();
                int wins = m.values().stream().mapToInt(DayReport.Cell::wins).sum();
                if (!cat.equals(Buckets.FIB)) {
                    eq(r.settledSignals(), total, tag + " " + cat + " 各格交易數加總 = 已結算交易數");
                    eq(r.winCount(), wins, tag + " " + cat + " 各格獲利數加總 = 獲利數");
                }
                check(m.values().stream().allMatch(c -> c.wins() <= c.total()), tag + " " + cat + " 獲利 ≤ 交易");
            }
            Performance.Stats p = r.perf();
            if (p.n() > 0) {
                check(p.bench().n() == p.n(), tag + " 每筆都有全市場基準");
                check(p.highK().n() > 0 && p.highKWin() >= 0 && p.highKWin() <= 100, tag + " 有 K≥80 對照組");
                check(p.close1().n() == p.n(), tag + " 每筆都有隔日收盤");
                check(p.close5().n() <= p.close3().n() && p.close3().n() <= p.n(), tag + " 持有越久、到期的筆數越少");
                eq(p.n(), p.upDays().n() + p.downDays().n(), tag + " 大盤漲跌日分組涵蓋全部");
                eq(p.n(), p.limitUp().n() + p.excludingLimitUp().n(), tag + " 漲停分組涵蓋全部");
                check(p.days() >= 1 && p.maxPerDay() >= 1 && p.maxPerDay() <= p.n(), tag + " 集中度");
            }
            for (DayReport.HypothesisResult h : r.hypotheses()) {
                eq(p.n(), h.match().n() + h.rest().n(), tag + " " + h.hypothesis().id() + " 符合＋其他 = 全部");
            }
            long a = settled.stream().filter(s -> Set.of("NH_AH", "GE_AH").contains(s.buckets.get(Buckets.CDP))).count();
            eq((int) a, r.hypotheses().get(0).match().n(), tag + " 假設 A 的符合筆數");
            long b = settled.stream().filter(s -> "A_5_20_60".equals(s.buckets.get(Buckets.MA_POS))
                    && Set.of("UPPER", "BREAK_UP").contains(s.buckets.get(Buckets.BB))).count();
            eq((int) b, r.hypotheses().get(1).match().n(), tag + " 假設 B（兩個條件都要符合）");
            for (String x : PostComposer.compose(r)) check(x.codePointCount(0, x.length()) <= 500, tag + " 每則不超過 500 字");
            // 登記日在所有訊號之後：一筆都不算
            DayReport late = DayReportBuilder.build(store, src, last, pipe.dayNumber(last),
                    com.kd80.report.Hypothesis.parse(List.of("HZ | " + last.plusDays(1) + " | CDP=NH_AH | 未來")), first);
            eq(0, late.hypotheses().get(0).match().n() + late.hypotheses().get(0).rest().n(), tag + " 登記日之前的訊號不算");
        }
        check(totalSettled > 50, "模擬資料有足夠的已結算交易可以驗證（" + totalSettled + "）");
    }

    static void priceLimits() {
        section("漲跌停價推算（LIMIT-001）");
        // 真實案例：2026-11-30～12-08 收漲停的訊號（前一日收盤 → 官方漲停價）
        eq(75.9, com.kd80.domain.PriceLimits.limitUp(69.0), "6919：69.0 → 75.9（升降單位 0.1）");
        eq(25.4, com.kd80.domain.PriceLimits.limitUp(23.1), "2030：23.1 → 25.41 往下取到 0.05 = 25.40");
        eq(738.0, com.kd80.domain.PriceLimits.limitUp(671.0), "3167：671 → 738.1 往下取到 1 = 738");
        eq(48.6, com.kd80.domain.PriceLimits.limitUp(44.2), "6614：44.2 → 48.62 往下取到 0.05 = 48.60");
        eq(619.0, com.kd80.domain.PriceLimits.limitUp(563.0), "3563：563 → 619.3 → 619");
        eq(1100.0, com.kd80.domain.PriceLimits.limitUp(1000.0), "1000 → 1100（升降單位 5）");
        eq(5.5, com.kd80.domain.PriceLimits.limitUp(5.0), "5 → 5.50（升降單位 0.01）");
        eq(62.1, com.kd80.domain.PriceLimits.limitDown(69.0), "跌停 69.0 → 62.1");
        eq(20.8, com.kd80.domain.PriceLimits.limitDown(23.1), "跌停 23.1 → 20.79 往上取到 0.05 = 20.80");
        eq(10.0, com.kd80.domain.PriceLimits.limitDown(11.11), "跌停 11.11 → 9.999 往上取，跨到 10 以上的價位");
        eq(new java.math.BigDecimal("0.5"), com.kd80.domain.PriceLimits.tick(new java.math.BigDecimal("100")), "100 元的升降單位 0.5");
    }

    static void hypothesisFile() throws Exception {
        section("假設登記檔");
        List<com.kd80.report.Hypothesis> hs = com.kd80.report.Hypothesis.parse(
                Files.readAllLines(Path.of("src/spring/resources/hypotheses.txt"), StandardCharsets.UTF_8));
        check(!hs.isEmpty(), "正式登記檔可以解析（" + hs.size() + " 個假設）");
        check(hs.stream().allMatch(h -> !h.since().isBefore(LocalDate.of(2026, 12, 10))), "登記日都在挑選資料之後");
        String[] bad = {"H1 | 2026-12-10 | CDP=XX | 代碼錯", "H1 | 2026-12-10 | NOPE=NH_AH | 分類錯", "H1 | 2026/12/10 | CDP=NH_AH | 日期錯",
                "H1 | 2026-12-10 | CDP=NH_AH", "H1 | 2026-12-10 | CDP=NH_AH & CDP=GE_AH | 同分類兩次"};
        for (String line : bad) {
            boolean threw;
            try { com.kd80.report.Hypothesis.parse(List.of(line)); threw = false; } catch (RuntimeException e) { threw = true; }
            check(threw, "格式錯誤要拒絕：" + line);
        }
        boolean dup;
        try { com.kd80.report.Hypothesis.parse(List.of("H1 | 2026-12-10 | CDP=NH_AH | a", "H1 | 2026-12-11 | CDP=GE_AH | b")); dup = false; }
        catch (RuntimeException e) { dup = true; }
        check(dup, "編號重複要拒絕");
        var h = com.kd80.report.Hypothesis.parse(List.of("# 註解", "", "H9 | 2026-12-10 | CDP=NH_AH,GE_AH & BB=UPPER | 說明 | 可以有直線")).get(0);
        eq("說明 | 可以有直線", h.description(), "說明可以包含直線");
        check(h.matches(Map.of("CDP", "GE_AH", "BB", "UPPER")), "同分類符合其一即可");
        check(!h.matches(Map.of("CDP", "GE_AH", "BB", "MID")), "& 的條件都要符合");
        check(!h.matches(Map.of("CDP", "GE_AH")), "缺分類不算符合");

        List<DayReport.HypothesisResult> rs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            var hy = com.kd80.report.Hypothesis.parse(List.of("H" + i + " | 2026-12-10 | CDP=NH_AH | 一個相當長的假設說明文字，用來測試貼文拆分是否正確")).get(0);
            rs.add(new DayReport.HypothesisResult(hy, Performance.Stats.EMPTY, Performance.Stats.EMPTY));
        }
        List<String> posts = PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 10), 8, List.of(), 0, List.of(), Map.of(), 0, 0,
                Performance.Stats.EMPTY, rs));
        List<String> hp = posts.stream().filter(x -> x.contains("（12/10 起）")).toList();
        check(hp.size() >= 2, "假設很多時拆成多則");
        check(hp.get(0).startsWith("假設追蹤（登記後的新訊號才算；筆數｜勝率｜平均淨報酬）"), "假設標題");
        for (int i = 0; i < 12; i++) { int k = i; eq(1, (int) hp.stream().filter(x -> x.contains("H" + k + " 一個")).count(), "每個假設出現一次 H" + i); }
        check(hp.stream().allMatch(x -> x.codePointCount(0, x.length()) <= 500), "假設每則不超過 500 字");
        check(hp.get(0).contains("　符合 0 筆\n　其他 0 筆"), "還沒有資料時顯示 0 筆");
        check(PostComposer.compose(new DayReport(LocalDate.of(2026, 12, 10), 8, List.of(), 0, List.of(), Map.of(), 0, 0))
                .stream().noneMatch(x -> x.startsWith("假設追蹤")), "沒有登記假設時不出現");
    }

    /** 每檔股票的處理在 store.atomically 裡；待結算訊號一天只查一次。 */
    static void transactions(String fx) throws Exception {
        section("每檔股票一個交易、結算只查一次");
        CsvMarketData src = new CsvMarketData(Path.of(fx, "bars_4.csv"));
        int[] depth = {0}, calls = {0}, outside = {0}, waitingCalls = {0}, allCalls = {0};
        InMemorySignalStore inner = new InMemorySignalStore();
        com.kd80.store.SignalStore store = new com.kd80.store.SignalStore() {
            void guard() { if (depth[0] == 0) outside[0]++; }
            public boolean isLocked(String c) { return inner.isLocked(c); }
            public void setLocked(String c, boolean l) { guard(); inner.setLocked(c, l); }
            public Signal insertIfAbsent(Signal s) { guard(); return inner.insertIfAbsent(s); }
            public void saveResult(Signal s) { guard(); inner.saveResult(s); }
            public List<Signal> allSignals() { allCalls[0]++; return inner.allSignals(); }
            public List<Signal> waiting(LocalDate d) { waitingCalls[0]++; return inner.waiting(d); }
            public boolean addVote(String id, String c, String b) { guard(); return inner.addVote(id, c, b); }
            public Map<String, Map<String, Integer>> tally() { return inner.tally(); }
            public void log(LocalDate d, String c, String e) { guard(); inner.log(d, c, e); }
            public List<String> events() { return inner.events(); }
            public void atomically(Runnable w) { calls[0]++; depth[0]++; try { w.run(); } finally { depth[0]--; } }
        };
        ResearchPipeline pipe = new ResearchPipeline(src, store, src.tradingDays().get(60));
        pipe.runAll();
        check(!inner.allSignals().isEmpty(), "有建立訊號");
        eq(0, outside[0], "所有寫入都在交易裡");
        eq(src.tradingDays().size() * src.stocks().size(), calls[0], "每天每檔各一個交易");
        eq(src.tradingDays().size() - 1, waitingCalls[0], "每天只查一次待結算訊號（第一天沒有前一天）");
        eq(0, allCalls[0], "流程不再載入全部訊號");

        // 交易內失敗：例外往外丟，流程中止（JDBC 版會整檔 rollback）
        InMemorySignalStore boomInner = new InMemorySignalStore();
        com.kd80.store.SignalStore boom = new com.kd80.store.SignalStore() {
            public boolean isLocked(String c) { return boomInner.isLocked(c); }
            public void setLocked(String c, boolean l) { throw new IllegalStateException("資料庫斷線"); }
            public Signal insertIfAbsent(Signal s) { return boomInner.insertIfAbsent(s); }
            public void saveResult(Signal s) { boomInner.saveResult(s); }
            public List<Signal> allSignals() { return boomInner.allSignals(); }
            public boolean addVote(String id, String c, String b) { return boomInner.addVote(id, c, b); }
            public Map<String, Map<String, Integer>> tally() { return boomInner.tally(); }
            public void log(LocalDate d, String c, String e) { boomInner.log(d, c, e); }
            public List<String> events() { return boomInner.events(); }
        };
        refused(() -> new ResearchPipeline(src, boom, src.tradingDays().get(60)).runAll(), "寫入失敗時例外不會被吞掉");
    }

    // ---------- 失敗推播（本機假伺服器）----------
    static void alerter() throws Exception {
        section("失敗推播（webhook、Telegram、去重、恢復通知）");
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            got.add(ex.getRequestURI().getPath() + " " + body);
            int code = body.contains("FAIL") ? 500 : 200;
            ex.sendResponseHeaders(code, -1);
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            check(!com.kd80.alert.Alerter.fromEnv(Map.of()).enabled(), "沒有設定時不推播");
            check(!com.kd80.alert.Alerter.fromEnv(Map.of("KD80_ALERT_TELEGRAM_TOKEN", "T")).enabled(), "Telegram 缺 chat id 時不啟用");
            com.kd80.alert.Alerter a = com.kd80.alert.Alerter.fromEnv(Map.of("KD80_ALERT_WEBHOOK_URL", base + "/hook",
                    "KD80_ALERT_TELEGRAM_TOKEN", "123:ABC", "KD80_ALERT_TELEGRAM_CHAT_ID", "42"), base);
            check(a.enabled(), "設定後啟用");
            check(a.alert("post:2026-12-09", "發文失敗 \"quoted\"\n第二行"), "第一次推播");
            check(!a.alert("post:2026-12-09", "發文失敗（重試）"), "同一個 key 不重複推");
            eq(2, got.size(), "兩個管道各一則");
            String hook = got.stream().filter(s -> s.startsWith("/hook ")).findFirst().orElse("");
            check(hook.contains("\"content\":\"[KD80] ⚠️ 發文失敗 \\\"quoted\\\"\\n第二行\""), "webhook 是合法 JSON（引號、換行跳脫）" + hook);
            check(hook.contains("\"text\":"), "webhook 同時帶 Slack 的 text 欄位");
            String tg = got.stream().filter(s -> s.startsWith("/bot123:ABC/sendMessage ")).findFirst().orElse("");
            check(tg.contains("chat_id=42&text="), "Telegram 帶 chat id");
            a.resolved("post:2026-12-09", "發文已完成");
            eq(4, got.size(), "恢復時各推一則");
            check(got.get(2).contains("✅") || got.get(3).contains("✅"), "恢復通知");
            a.resolved("post:2026-12-09", "再一次");
            eq(4, got.size(), "已恢復的不再推");
            check(a.alert("post:2026-12-09", "又失敗"), "恢復後再失敗會再推");
            check(a.alert("x", "FAIL"), "管道回應錯誤時不丟例外");
        } finally {
            srv.stop(0);
        }
    }

    static void autoRunner() {
        section("自動排程");
        TradingCalendar cal = TradingCalendar.parse(List.of("2026-12-25 行憲紀念日"));
        List<String> calls = new ArrayList<>();
        boolean[] scanOk = {true}, closeOk = {true};
        AutoRunner.Tasks tasks = new AutoRunner.Tasks() {
            public boolean scan(LocalDate d) { calls.add("scan " + d); return scanOk[0]; }
            public boolean afterClose(LocalDate d) { calls.add("close " + d); return closeOk[0]; }
        };
        LocalDate fri = LocalDate.of(2026, 11, 27), mon = LocalDate.of(2026, 11, 30), tue = mon.plusDays(1);

        AutoRunner r = runner(cal, fri, tasks);
        ticks(r, calls, fri.atTime(9, 0), "研究起始日當天早上：沒有要做的事");
        ticks(r, calls, fri.atTime(12, 59, 59), "13:00 前不掃描");
        ticks(r, calls, fri.atTime(13, 0), "13:00 掃描", "scan " + fri);
        ticks(r, calls, fri.atTime(13, 10), "掃描完成後不重複");
        ticks(r, calls, fri.atTime(14, 29), "14:30 前不做盤後工作");
        ticks(r, calls, fri.atTime(14, 30), "14:30 盤後工作", "close " + fri);
        ticks(r, calls, fri.atTime(20, 0), "完成後不重複");
        ticks(r, calls, fri.plusDays(1).atTime(13, 5), "週六什麼都不做");
        ticks(r, calls, mon.atTime(13, 0), "週一只掃描", "scan " + mon);

        closeOk[0] = false;                                   // 官方資料還沒更新
        ticks(r, calls, mon.atTime(14, 30), "資料還沒出來", "close " + mon);
        ticks(r, calls, mon.atTime(14, 44, 59), "15 分鐘內不重試");
        ticks(r, calls, mon.atTime(14, 45), "15 分鐘後重試", "close " + mon);
        closeOk[0] = true;
        ticks(r, calls, mon.atTime(18, 0), "更新後完成", "close " + mon);
        ticks(r, calls, mon.atTime(19, 0), "完成後停止重試");

        scanOk[0] = false;
        ticks(r, calls, tue.atTime(13, 0), "掃描失敗", "scan " + tue);
        ticks(r, calls, tue.atTime(13, 1, 59), "2 分鐘內不重試");
        ticks(r, calls, tue.atTime(13, 2), "2 分鐘後重試", "scan " + tue);
        ticks(r, calls, tue.atTime(13, 25), "13:25 起不再掃描");

        scanOk[0] = true;
        // 重啟（完成紀錄在記憶體）：先補盤後工作，再掃描
        ticks(runner(cal, fri, tasks), calls, tue.atTime(13, 5), "重啟後先補前一日再掃描", "close " + mon, "scan " + tue);
        ticks(runner(cal, fri, tasks), calls, fri.plusDays(1).atTime(10, 0), "週末啟動補跑週五", "close " + fri);
        ticks(runner(cal, fri, tasks), calls, LocalDate.of(2026, 12, 25).atTime(13, 5), "假日不掃描，只補前一個交易日",
                "close " + LocalDate.of(2026, 12, 24));
        ticks(runner(cal, mon, tasks), calls, fri.atTime(15, 0), "研究起始日之前什麼都不做");

        AutoRunner thrower = runner(cal, fri, new AutoRunner.Tasks() {
            public boolean scan(LocalDate d) { calls.add("scan " + d); throw new IllegalStateException("斷線"); }
            public boolean afterClose(LocalDate d) { calls.add("close " + d); throw new IllegalStateException("斷線"); }
        });
        ticks(thrower, calls, mon.atTime(13, 0), "盤後工作丟例外不影響掃描", "close " + fri, "scan " + mon);

        List<String> logs = new ArrayList<>();
        AutoRunner uncovered = new AutoRunner(cal, fri, LocalTime.of(13, 0), LocalTime.of(13, 25), LocalTime.of(14, 30), tasks, logs::add);
        uncovered.tick(LocalDate.of(2028, 3, 4).atTime(10, 0));
        uncovered.tick(LocalDate.of(2028, 3, 4).atTime(10, 1));
        eq(1L, logs.stream().filter(l -> l.contains("休市表沒有 2028")).count(), "缺年度只警告一次");

        // 失敗時把例外本身交給紀錄（保留堆疊），不是只有訊息文字
        List<Throwable> errors = new ArrayList<>();
        AutoRunner.Log capture = new AutoRunner.Log() {
            public void info(String m) { }
            public void error(String m, Throwable e) { errors.add(e); }
        };
        new AutoRunner(cal, fri, LocalTime.of(13, 0), LocalTime.of(13, 25), LocalTime.of(14, 30), new AutoRunner.Tasks() {
            public boolean scan(LocalDate d) { throw new IllegalStateException("斷線"); }
            public boolean afterClose(LocalDate d) { throw new IllegalStateException("斷線"); }
        }, capture).tick(mon.atTime(13, 0));
        eq(2, errors.size(), "盤後工作和掃描的例外都交給紀錄");
        check(errors.stream().allMatch(e -> e instanceof IllegalStateException && "斷線".equals(e.getMessage())), "紀錄收到原始例外");

        LocalTime close = LocalTime.of(14, 30);
        eq(mon, AutoRunner.afterCloseTarget(cal, mon.atTime(14, 30), close), "盤後時間到：目標是今天");
        eq(fri, AutoRunner.afterCloseTarget(cal, mon.atTime(14, 29), close), "盤後時間前：目標是前一個交易日");
        eq(fri, AutoRunner.afterCloseTarget(cal, fri.plusDays(1).atTime(20, 0), close), "週末：目標是週五");
        calls.clear();
    }

    static AutoRunner runner(TradingCalendar cal, LocalDate start, AutoRunner.Tasks tasks) {
        return new AutoRunner(cal, start, LocalTime.of(13, 0), LocalTime.of(13, 25), LocalTime.of(14, 30), tasks, m -> { });
    }

    static void ticks(AutoRunner r, List<String> calls, LocalDateTime at, String name, String... expected) {
        calls.clear();
        r.tick(at);
        eq(List.of(expected), calls, name);
    }
}
