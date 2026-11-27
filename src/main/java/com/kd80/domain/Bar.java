package com.kd80.domain;

import java.time.LocalDate;

/** 一檔股票一天的官方日K（盤後資料）。volume 單位：張。 */
public record Bar(LocalDate date, double open, double high, double low, double close,
                  long volume, double limitUp, double limitDown) {
}
