package com.kd80.indicator;

import com.kd80.domain.Bar;
import com.kd80.domain.Snapshot;
import com.kd80.domain.StockHistory;

import java.util.List;

/** 以「前面的日K」加上「13:00 價」算出各項指標。只讀 hist（不含今日），不會用到 13:00 之後的資料。 */
public final class IndicatorCalculator {
    private IndicatorCalculator() { }

    public static IndicatorSnapshot compute(StockHistory h, int day, Snapshot s) {
        List<Bar> hist = h.last(60);
        double p = s.price();
        double[] c = new double[hist.size()];
        for (int i = 0; i < c.length; i++) c[i] = hist.get(i).close();

        double ma5 = ma(c, p, 5), ma10 = ma(c, p, 10), ma20 = ma(c, p, 20), ma60 = ma(c, p, 60);

        // MA5 連續上升天數：今日(13:00) MA5 > 昨日收盤 MA5 > 前日…，嚴格大於（MA-001）
        double cur = ma5;
        int j = h.lastBarDayBefore(day), rise = 0;
        while (j >= 4 && rise < 60) {
            double prev = h.maClose(j, 5);
            if (!(cur > prev)) break;
            rise++;
            cur = prev;
            j = h.lastBarDayBefore(j);
        }

        // CDP：前一交易日 H、L、C（CDP-001）
        Bar y = hist.get(hist.size() - 1);
        double cdp = (y.high() + y.low() + 2 * y.close()) / 4;
        double ah = cdp + (y.high() - y.low());
        double nh = 2 * cdp - y.low();
        double nl = 2 * cdp - y.high();
        double al = cdp - (y.high() - y.low());

        // 費波那契：近 60 日（含今日至 13:00）最高與最低（FIB-001）
        List<Bar> w59 = h.last(59);
        double hi = s.high(), lo = s.low();
        for (Bar b : w59) { hi = Math.max(hi, b.high()); lo = Math.min(lo, b.low()); }
        Double retrace = hi == lo ? null : (hi - p) / (hi - lo);

        // 布林：20 日 SMA、2 倍母體標準差，今日以 13:00 價代入（BB-001）
        double sum = 0;
        for (int i = Math.max(0, c.length - 19); i < c.length; i++) sum += c[i];
        double mid = (sum + p) / 20;
        double sq = 0;
        for (int i = Math.max(0, c.length - 19); i < c.length; i++) sq += (c[i] - mid) * (c[i] - mid);
        sq += (p - mid) * (p - mid);
        double sd = Math.sqrt(sq / 20);
        double up = mid + 2 * sd, low = mid - 2 * sd;
        double pctB = up == low ? 0.5 : (p - low) / (up - low);

        return new IndicatorSnapshot(ma5, ma10, ma20, ma60, cdp, ah, nh, nl, al, hi, lo, retrace,
                mid, up, low, pctB, rise);
    }

    /** 「前面 n-1 根收盤 + 今日 13:00 價」的平均。 */
    private static double ma(double[] c, double p, int n) {
        double sum = 0;
        for (int i = Math.max(0, c.length - (n - 1)); i < c.length; i++) sum += c[i];
        return (sum + p) / n;
    }

    /** 昨日布林中軌（不含今日價），給「突破中軌」判斷用。 */
    public static double prevBbMid(StockHistory h) {
        List<Bar> w = h.last(20);
        double sum = 0;
        for (Bar b : w) sum += b.close();
        return sum / 20;
    }
}
