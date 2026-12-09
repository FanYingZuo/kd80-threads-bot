package com.kd80.report;

import com.kd80.pipeline.ResearchPipeline;

import java.time.LocalDate;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * 已結算交易的績效統計（PERF-001）。純計算，不讀資料庫、不讀行情。
 * <ul>
 *   <li>獲利：一律以 隔日開盤報酬 &gt; 0.6%（VOTE-002 的門檻）判斷，包含 12/09 以前結算的交易，口徑一致</li>
 *   <li>淨報酬 = 毛報酬 − {@link #ROUND_TRIP_COST}%（一買一賣的法定手續費與證交稅，無折扣）</li>
 *   <li>勝率信賴區間：Wilson 95%</li>
 *   <li>基準：同一組「訊號日收盤 → 隔日開盤」的全市場等權平均（BENCH-001）與同日收盤 K ≥ 80 的全部股票（BENCH-002）</li>
 *   <li>權益曲線：每個結算日把當天結算的訊號等權平均成一筆日報酬，依序複利；最大回撤取自這條曲線</li>
 * </ul>
 */
public final class Performance {
    private Performance() { }

    /** 一買一賣的法定交易成本（%）：手續費 0.1425% × 2 + 證交稅 0.3%。 */
    public static final double ROUND_TRIP_COST = 0.585;
    private static final double Z95 = 1.959963984540054;

    /**
     * 一筆已結算（DONE）的交易。報酬都是毛報酬（%），沒有資料為 NaN。
     * @param win           隔日開盤報酬 &gt; 0.6%
     * @param rClose3       持有到第 3 個交易日收盤（T+1 是隔日）
     * @param rClose5       持有到第 5 個交易日收盤
     * @param bench         同日全市場隔夜平均報酬
     * @param benchWinRatio 同日全市場隔夜報酬 &gt; 0.6% 的比例（0～1）
     * @param highK         同日收盤 K ≥ 80 的全部股票（不論鎖定、量）隔夜平均報酬
     * @param highKWinRatio 同上，&gt; 0.6% 的比例
     * @param marketUp      訊號日全市場等權漲跌：1 上漲、-1 下跌（含平盤）、0 不知道
     * @param fromClose     以收盤 K 觸發（CLOSE_TRIGGER），收盤前無法確知
     * @param signalLimitUp 訊號日收盤漲停，收盤那一半部位實際上可能買不到
     */
    public record Trade(LocalDate signalDate, LocalDate settleDate, double rOpen, double rClose, double rClose3, double rClose5,
                        boolean win, double bench, double benchWinRatio, double highK, double highKWinRatio,
                        int marketUp, boolean fromClose, boolean signalLimitUp) {
        public double netOpen() { return rOpen - ROUND_TRIP_COST; }
    }

    /** 子群組的筆數、勝率與平均淨報酬。 */
    public record Group(int n, int wins, double meanNet) {
        public double winRate() { return n == 0 ? Double.NaN : wins * 100.0 / n; }
    }

    /** 某個量的平均與有資料的筆數。 */
    public record Mean(double value, int n) {
        static final Mean NONE = new Mean(Double.NaN, 0);
    }

    /**
     * @param ciLow/ciHigh 勝率 Wilson 95%（%）
     * @param meanNet      平均淨報酬（隔日開盤賣出），也就是每筆的期望值
     * @param close1/close3/close5 持有到 T+1／T+3／T+5 收盤的平均淨報酬
     * @param bench/benchWin       全市場隔夜平均與勝率（%）
     * @param highK/highKWin       同日 K ≥ 80 全部股票的隔夜平均與勝率（%）
     * @param excess       平均超額報酬（毛報酬 − 全市場基準）
     * @param days         訊號分布在幾個交易日
     * @param maxPerDay    單一交易日最多幾筆
     */
    public record Stats(int n, int wins, double ciLow, double ciHigh, double meanNet, double medianNet,
                        double avgGain, double avgLoss, double worstNet, Mean close1, Mean close3, Mean close5,
                        Mean bench, double benchWin, Mean highK, double highKWin, double excess,
                        double cumulative, double maxDrawdown, int days, int maxPerDay,
                        Group fromClose, Group limitUp, Group excludingLimitUp, Group upDays, Group downDays) {
        public static final Stats EMPTY = compute(List.of());
    }

    public static Stats compute(List<Trade> trades) {
        int n = trades.size();
        int wins = (int) trades.stream().filter(Trade::win).count();
        double[] ci = wilson(wins, n);

        List<Double> net = new ArrayList<>();
        double gainSum = 0, lossSum = 0, worst = Double.NaN;
        int gains = 0, losses = 0;
        for (Trade t : trades) {
            double x = t.netOpen();
            net.add(x);
            if (x > 0) { gains++; gainSum += x; } else { losses++; lossSum += x; }
            if (Double.isNaN(worst) || x < worst) worst = x;
        }

        double excessSum = 0;
        int excessN = 0;
        for (Trade t : trades) if (!Double.isNaN(t.bench())) { excessSum += t.rOpen() - t.bench(); excessN++; }

        // 權益曲線：同一個結算日的交易等權平均
        Map<LocalDate, double[]> byDay = new TreeMap<>();
        Map<LocalDate, Integer> perSignalDay = new HashMap<>();
        for (Trade t : trades) {
            double[] a = byDay.computeIfAbsent(t.settleDate(), k -> new double[2]);
            a[0] += t.netOpen();
            a[1]++;
            perSignalDay.merge(t.signalDate(), 1, Integer::sum);
        }
        double equity = 1, peak = 1, mdd = 0;
        for (double[] a : byDay.values()) {
            equity *= 1 + a[0] / a[1] / 100;
            peak = Math.max(peak, equity);
            mdd = Math.min(mdd, (equity / peak - 1) * 100);
        }

        return new Stats(n, wins, ci[0], ci[1], mean(net), median(net),
                gains == 0 ? Double.NaN : gainSum / gains,
                losses == 0 ? Double.NaN : lossSum / losses,
                worst,
                mean(trades, t -> t.rClose() - ROUND_TRIP_COST),
                mean(trades, t -> t.rClose3() - ROUND_TRIP_COST),
                mean(trades, t -> t.rClose5() - ROUND_TRIP_COST),
                mean(trades, Trade::bench), ratio(trades, Trade::bench, Trade::benchWinRatio),
                mean(trades, Trade::highK), ratio(trades, Trade::highK, Trade::highKWinRatio),
                excessN == 0 ? Double.NaN : excessSum / excessN,
                (equity - 1) * 100, mdd, perSignalDay.size(),
                perSignalDay.values().stream().mapToInt(Integer::intValue).max().orElse(0),
                group(trades, Trade::fromClose), group(trades, Trade::signalLimitUp), group(trades, t -> !t.signalLimitUp()),
                group(trades, t -> t.marketUp() > 0), group(trades, t -> t.marketUp() < 0));
    }

    static Group group(List<Trade> trades, Predicate<Trade> in) {
        int n = 0, w = 0;
        double sum = 0;
        for (Trade t : trades) {
            if (!in.test(t)) continue;
            n++;
            if (t.win()) w++;
            sum += t.netOpen();
        }
        return new Group(n, w, n == 0 ? Double.NaN : sum / n);
    }

    private static double mean(List<Double> xs) {
        return xs.isEmpty() ? Double.NaN : xs.stream().mapToDouble(Double::doubleValue).sum() / xs.size();
    }

    /** 忽略 NaN 的平均。 */
    private static Mean mean(List<Trade> trades, ToDoubleFunction<Trade> f) {
        double sum = 0;
        int n = 0;
        for (Trade t : trades) {
            double v = f.applyAsDouble(t);
            if (!Double.isNaN(v)) { sum += v; n++; }
        }
        return n == 0 ? Mean.NONE : new Mean(sum / n, n);
    }

    /** 有 key 的交易的 ratio 平均（%）。 */
    private static double ratio(List<Trade> trades, ToDoubleFunction<Trade> key, ToDoubleFunction<Trade> ratio) {
        double sum = 0;
        int n = 0;
        for (Trade t : trades) if (!Double.isNaN(key.applyAsDouble(t))) { sum += ratio.applyAsDouble(t); n++; }
        return n == 0 ? Double.NaN : sum / n * 100;
    }

    /** Wilson 95% 信賴區間（%）。n = 0 時回傳 NaN。 */
    public static double[] wilson(int wins, int n) {
        if (n == 0) return new double[]{Double.NaN, Double.NaN};
        double p = (double) wins / n, z2 = Z95 * Z95;
        double center = (p + z2 / (2 * n)) / (1 + z2 / n);
        double half = Z95 * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / (1 + z2 / n);
        return new double[]{Math.max(0, center - half) * 100, Math.min(1, center + half) * 100};
    }

    static double median(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        List<Double> s = new ArrayList<>(xs);
        s.sort(Comparator.naturalOrder());
        int m = s.size() / 2;
        return s.size() % 2 == 1 ? s.get(m) : (s.get(m - 1) + s.get(m)) / 2;
    }

    /** 獲利判斷（績效統一用 VOTE-002 的門檻，不分結算日）。 */
    public static boolean netWin(double rOpen) { return rOpen > ResearchPipeline.NET_WIN_THRESHOLD; }

    /**
     * 一群股票的隔夜報酬（%）→ {平均, &gt; 0.6% 的比例}；沒有資料為 NaN。
     */
    public static double[] benchmark(List<Double> overnight) {
        if (overnight.isEmpty()) return new double[]{Double.NaN, Double.NaN};
        double sum = 0;
        int win = 0;
        for (double r : overnight) {
            sum += r;
            if (netWin(r)) win++;
        }
        return new double[]{sum / overnight.size(), (double) win / overnight.size()};
    }
}
