package com.kd80.domain;

import com.kd80.indicator.IndicatorSnapshot;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/** 一筆 KD80 訊號。建立後觸發當下的欄位不再修改；隔日結果另外填入。 */
public final class Signal {
    public enum Status { WAITING, DONE, NO_TRADE }

    // ---- 觸發當下（建立後不可變動）----
    public String id;                       // 由 store 指派
    public String stockCode;
    public String stockName;
    public LocalDate signalDate;
    public double k1300, d1300, rsv1300;    // 盤中查詢當下的 KD（欄位名稱沿用 1300）
    public double price1300;
    public double closePrice;
    public double cost;                     // (盤中查詢價 + 收盤) ÷ 2
    public double kClose;                   // 收盤 K（貼文顯示用）
    public double chgPct;                   // 當日收盤相對前一日收盤
    public double volChgPct;                // 當日成交量相對前一日（盤後資料，只用於報表）
    public IndicatorSnapshot indicators;    // 原始指標數值
    public final Map<String, String> buckets = new LinkedHashMap<>();   // 分類 → 區間代碼

    // ---- 隔日結果 ----
    public Status status = Status.WAITING;
    public LocalDate nextDate;
    public double nextOpen, nextHigh, nextLow, nextClose;
    public double rOpen, rHigh, rLow, rClose;
    public String limitFlag = "";
    public boolean vote;                    // 獲利（ResearchPipeline.isWin：VOTE-001 / VOTE-002）
}
