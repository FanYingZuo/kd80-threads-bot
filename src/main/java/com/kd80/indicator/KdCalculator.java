package com.kd80.indicator;

/** KD(9,3,3)：K = ⅔×前K + ⅓×RSV，D = ⅔×前D + ⅓×K（KD-001）。 */
public final class KdCalculator {
    private KdCalculator() { }

    public static KdValue next(double prevK, double prevD, double highest, double lowest, double price) {
        if (highest == lowest) return new KdValue(prevK, prevD, Double.NaN, true);
        double rsv = (price - lowest) / (highest - lowest) * 100;
        double k = 2.0 / 3 * prevK + 1.0 / 3 * rsv;
        double d = 2.0 / 3 * prevD + 1.0 / 3 * k;
        return new KdValue(k, d, rsv, false);
    }
}
