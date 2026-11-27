package com.kd80.indicator;

/** 觸發當下的原始指標數值（資料庫存這個，分格只是看法，可以重算）。retrace 可能為 null（60 日高低相同）。 */
public record IndicatorSnapshot(double ma5, double ma10, double ma20, double ma60,
                                double cdp, double ah, double nh, double nl, double al,
                                double high60, double low60, Double retrace,
                                double bbMid, double bbUpper, double bbLower, double percentB,
                                int ma5RiseDays) {
}
