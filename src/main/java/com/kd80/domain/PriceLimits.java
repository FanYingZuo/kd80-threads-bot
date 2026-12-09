package com.kd80.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 台股上市股票的漲跌停價推算（LIMIT-001）：前一日收盤 ±10%，漲停往下、跌停往上取到該價位的升降單位。
 * 官方資料沒有提供漲跌停價時使用（證交所 MI_INDEX、富果日K都沒有）。
 * <p>
 * 不處理的特殊情況：新上市前 5 日無漲跌幅限制、除權息參考價、處置股等。這些日子推算值可能不準，
 * 只影響「漲跌停」的標記與分組，不影響報酬計算。
 */
public final class PriceLimits {
    private PriceLimits() { }

    private static final BigDecimal UP = new BigDecimal("1.1"), DOWN = new BigDecimal("0.9");

    /** 證交所股票升降單位。 */
    public static BigDecimal tick(BigDecimal price) {
        if (price.compareTo(BigDecimal.TEN) < 0) return new BigDecimal("0.01");
        if (price.compareTo(new BigDecimal("50")) < 0) return new BigDecimal("0.05");
        if (price.compareTo(new BigDecimal("100")) < 0) return new BigDecimal("0.1");
        if (price.compareTo(new BigDecimal("500")) < 0) return new BigDecimal("0.5");
        if (price.compareTo(new BigDecimal("1000")) < 0) return BigDecimal.ONE;
        return new BigDecimal("5");
    }

    public static double limitUp(double prevClose) { return round(BigDecimal.valueOf(prevClose).multiply(UP), RoundingMode.FLOOR); }

    public static double limitDown(double prevClose) { return round(BigDecimal.valueOf(prevClose).multiply(DOWN), RoundingMode.CEILING); }

    private static double round(BigDecimal raw, RoundingMode mode) {
        BigDecimal t = tick(raw);
        BigDecimal p = raw.divide(t, 0, mode).multiply(t);
        // 跌停往上取整時可能跨到較高的價位區間（例如 9.999 → 10.00），改用該區間的升降單位再取一次
        BigDecimal t2 = tick(p);
        if (t2.compareTo(t) != 0) p = raw.divide(t2, 0, mode).multiply(t2);
        return p.doubleValue();
    }
}
