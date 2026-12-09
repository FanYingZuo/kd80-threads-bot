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

    /** signalDate 當天建立、還在等結果（WAITING）的訊號。每天結算只查一次，不必載入全部訊號。 */
    default List<Signal> waiting(LocalDate signalDate) {
        return allSignals().stream().filter(s -> s.status == Signal.Status.WAITING && s.signalDate.equals(signalDate)).toList();
    }

    /**
     * 在同一個交易裡執行 work：全部寫入或全部不寫入（TX-001）。用在每檔股票的每日處理，
     * 避免「已鎖定卻沒建訊號」「已結算卻沒投票」這種寫到一半的狀態。可以巢狀呼叫（內層併入外層）。
     * 記憶體版沒有交易，直接執行。
     */
    default void atomically(Runnable work) { work.run(); }

    /** 以（訊號編號, 分類）為唯一鍵。回傳 false 代表已經投過，票數不增加。 */
    boolean addVote(String signalId, String category, String bucketCode);

    /** 分類 → 區間 → 累積票數。 */
    Map<String, Map<String, Integer>> tally();

    void log(LocalDate date, String stockCode, String event);

    List<String> events();
}
