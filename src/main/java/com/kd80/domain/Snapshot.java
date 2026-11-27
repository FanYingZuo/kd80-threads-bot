package com.kd80.domain;

import java.time.LocalTime;

/**
 * 盤中查詢結果：查詢當下的當日開高低、最新價與累積量（張）。
 * queriedAt 是送出查詢的台北時間（不是最後成交時間：冷門股最後一筆成交可能早於 13:00）。
 */
public record Snapshot(double open, double high, double low, double price, long volume, LocalTime queriedAt) {
}
