package com.kd80.store;

import com.kd80.domain.Signal;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 訊號、鎖定狀態、投票的儲存介面。正式版用 MySQL 實作，測試用記憶體版。 */
public interface SignalStore {
    boolean isLocked(String stockCode);

    void setLocked(String stockCode, boolean locked);

    /** 以（股票, 訊號日）為唯一鍵。已存在就回傳舊的、不覆蓋（冪等）。新訊號由 store 指派編號。 */
    Signal insertIfAbsent(Signal s);

    void saveResult(Signal s);

    List<Signal> allSignals();

    /** 以（訊號編號, 分類）為唯一鍵。回傳 false 代表已經投過，票數不增加。 */
    boolean addVote(String signalId, String category, String bucketCode);

    /** 分類 → 區間 → 累積票數。 */
    Map<String, Map<String, Integer>> tally();

    void log(LocalDate date, String stockCode, String event);

    List<String> events();
}
