package com.kd80.pipeline;

import com.kd80.domain.Bar;
import com.kd80.domain.Snapshot;
import com.kd80.domain.StockInfo;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 行情來源。正式版接證交所／櫃買；測試版讀 CSV。 */
public interface MarketDataSource {
    /** 交易日曆（由舊到新）。 */
    List<LocalDate> tradingDays();

    List<StockInfo> stocks();

    /** 當日官方日K；沒有 = 停牌或沒成交。 */
    Optional<Bar> bar(String stockCode, LocalDate day);

    /** 13:00 快照；沒有 = 快照缺漏（過了 13:00 就補不回來）。 */
    Optional<Snapshot> snapshot(String stockCode, LocalDate day);
}
