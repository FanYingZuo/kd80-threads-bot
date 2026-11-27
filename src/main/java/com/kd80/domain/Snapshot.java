package com.kd80.domain;

/** 13:00 快照：行情時間 ≤ 13:00:00 的累積開高低、最新價與累積量（張）。 */
public record Snapshot(double open, double high, double low, double price, long volume) {
}
