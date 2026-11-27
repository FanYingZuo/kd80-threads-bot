package com.kd80.indicator;

/** flat = 9 日最高等於最低，RSV 無法計算，K、D 維持前一日（KD-002）。 */
public record KdValue(double k, double d, double rsv, boolean flat) {
}
