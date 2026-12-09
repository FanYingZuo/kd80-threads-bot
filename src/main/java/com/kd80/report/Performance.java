package com.kd80.report;

import com.kd80.pipeline.ResearchPipeline;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 已結算交易的績效統計（PERF-001）。純計算，不讀資料庫、不讀行情。
 * <ul>
 *   <li>淨報酬 = 毛報酬 − {@link #ROUND_TRIP_COST}%（一買一賣的法定手續費與證交稅，無折扣）</li>
 *   <li>勝率信賴區間：Wilson 95%</li>
 *   <li>基準：同一組「訊號日收盤 → 隔日開盤」的全市場等權平均報酬（BENCH-001）；超額報酬 = 訊號毛報酬 − 當天基準</li>
 *   <li>權益曲線：每個結算日把當天結算的訊號等權平均成一筆日報酬，依序複利；最大回撤取自這條曲線</li>
 * </ul>
 */
public final class Performance {
    private Performance() { }

    /** 一買一賣的法定交易成本（%）：手續費 0.1425% × 2 + 證交稅 0.3%。 */
    public static final double ROUND_TRIP_COST = 0.585;
    private static final double Z95 = 1.959963984540054;

    /**
     * 一筆已結算（DONE）的交易。報酬都是毛報酬（%）。
     * @param bench         同日全市場隔夜平均報酬（%），沒有資料為 NaN
     * @param benchWinRatio 同日全市場隔夜報酬符合獲利門檻的比例（0～1），沒有資料為 NaN
     * @param fromClose     以收盤 K 觸發（CLOSE_TRIGGER），收盤前無法確知
     * @param signalLimitUp 訊號日收盤漲停，收盤那一半部位實際上可能買不到
     */
    public record Trade(LocalDate signalDate, LocalDate settleDate, double rOpen, double rClose, boolean win,
                        double bench, double benchWinRatio, boolean fromClose, boolean signalLimitUp) {
        public double netOpen() { return rOpen - ROUND_TRIP_COST; }
        public double netClose() { return rClose - ROUND_TRIP_COST; }
    }

    /** 子群組的筆數與勝率。 */
    public record Group(int n, int wins) {
        public double winRate() { return n == 0 ? Double.NaN : wins * 100.0 / n; }
    }

    /**
     * @param n          已結算交易數
     * @param wins       獲利筆數（依 VOTE-001／002）
     * @param ciLow      勝率 Wilson 95% 下限（%）
     * @param ciHigh     勝率 Wilson 95% 上限（%）
     * @param meanNet    平均淨報酬（隔日開盤賣出），也就是每筆的期望值
     * @param medianNet  淨報酬中位數
     * @param avgGain    淨報酬為正的平均；沒有為 NaN
     * @param avgLoss    淨報酬 ≤ 0 的平均；沒有為 NaN
     * @param worstNet   最大單筆虧損（最小淨報酬）
     * @param meanNetClose 持有到隔日收盤的平均淨報酬
     * @param benchMean  基準平均（只算有基準的交易）；沒有為 NaN
     * @param benchWin   基準勝率（%）；沒有為 NaN
     * @param excess     平均超額報酬（毛報酬 − 基準）；沒有為 NaN
     * @param cumulative 權益曲線累積報酬（%）
     * @param maxDrawdown 最大回撤（%，≤ 0）
     */
    public record Stats(int n, int wins, double ciLow, double ciHigh, double meanNet, double medianNet,
                        double avgGain, double avgLoss, double worstNet, double meanNetClose,
                        double benchMean, double benchWin, double excess, double cumulative, double maxDrawdown,
                        Group fromClose, Group limitUp, Group excludingLimitUp) {
        public static final Stats EMPTY = compute(List.of());
    }

    public static Stats compute(List<Trade> trades) {
        int n = trades.size();
        int wins = (int) trades.stream().filter(Trade::win).count();
        double[] ci = wilson(wins, n);

        List<Double> net = new ArrayList<>();
        double gainSum = 0, lossSum = 0, closeSum = 0, worst = Double.NaN;
        int gains = 0, losses = 0;
        for (Trade t : trades) {
            double x = t.netOpen();
            net.add(x);
            if (x > 0) { gains++; gainSum += x; } else { losses++; lossSum += x; }
            closeSum += t.netClose();
            if (Double.isNaN(worst) || x < worst) worst = x;
        }

        double benchSum = 0, benchWinSum = 0, excessSum = 0;
        int benchN = 0;
        for (Trade t : trades) {
            if (Double.isNaN(t.bench())) continue;
            benchN++;
            benchSum += t.bench();
            benchWinSum += t.benchWinRatio();
            excessSum += t.rOpen() - t.bench();
        }

        // 權益曲線：同一個結算日的交易等權平均
        Map<LocalDate, double[]> byDay = new TreeMap<>();
        for (Trade t : trades) {
            double[] a = byDay.computeIfAbsent(t.settleDate(), k -> new double[2]);
            a[0] += t.netOpen();
            a[1]++;
        }
        double equity = 1, peak = 1, mdd = 0;
        for (double[] a : byDay.values()) {
            equity *= 1 + a[0] / a[1] / 100;
            peak = Math.max(peak, equity);
            mdd = Math.min(mdd, (equity / peak - 1) * 100);
        }

        return new Stats(n, wins, ci[0], ci[1],
                n == 0 ? Double.NaN : net.stream().mapToDouble(Double::doubleValue).sum() / n,
                median(net),
                gains == 0 ? Double.NaN : gainSum / gains,
                losses == 0 ? Double.NaN : lossSum / losses,
                worst,
                n == 0 ? Double.NaN : closeSum / n,
                benchN == 0 ? Double.NaN : benchSum / benchN,
                benchN == 0 ? Double.NaN : benchWinSum / benchN * 100,
                benchN == 0 ? Double.NaN : excessSum / benchN,
                (equity - 1) * 100, mdd,
                group(trades, true, false), group(trades, false, true), groupExcludingLimitUp(trades));
    }

    private static Group group(List<Trade> trades, boolean fromClose, boolean limitUp) {
        int n = 0, w = 0;
        for (Trade t : trades) {
            if ((fromClose && t.fromClose()) || (limitUp && t.signalLimitUp())) { n++; if (t.win()) w++; }
        }
        return new Group(n, w);
    }

    private static Group groupExcludingLimitUp(List<Trade> trades) {
        int n = 0, w = 0;
        for (Trade t : trades) if (!t.signalLimitUp()) { n++; if (t.win()) w++; }
        return new Group(n, w);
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

    /**
     * 全市場隔夜報酬（BENCH-001）：每檔 (隔日開盤 − 訊號日收盤) ÷ 訊號日收盤 × 100，等權平均。
     * @param overnight 每檔股票的隔夜報酬（%）
     * @return {平均, 符合獲利門檻的比例}；沒有資料為 NaN
     */
    public static double[] benchmark(List<Double> overnight, LocalDate settleDate) {
        if (overnight.isEmpty()) return new double[]{Double.NaN, Double.NaN};
        double sum = 0;
        int win = 0;
        for (double r : overnight) {
            sum += r;
            if (ResearchPipeline.isWin(r, settleDate)) win++;
        }
        return new double[]{sum / overnight.size(), (double) win / overnight.size()};
    }
}
