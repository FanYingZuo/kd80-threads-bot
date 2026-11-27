package com.kd80.domain;

import java.util.ArrayList;
import java.util.List;

/** 單一股票「有交易的日子」的日K紀錄，依日期由舊到新。停牌日不會出現在這裡。 */
public final class StockHistory {
    private final List<Bar> bars = new ArrayList<>();
    private final List<Integer> days = new ArrayList<>();   // 交易日序號（整個交易日曆中的位置）

    public void add(int day, Bar bar) {
        bars.add(bar);
        days.add(day);
    }

    public int size() {
        return bars.size();
    }

    /** 最近 n 根（不足 n 根就回傳全部），由舊到新。 */
    public List<Bar> last(int n) {
        return bars.subList(Math.max(0, bars.size() - n), bars.size());
    }

    /** 嚴格早於 day 的最近一個有交易日序號；沒有則 -1。 */
    public int lastBarDayBefore(int day) {
        for (int i = days.size() - 1; i >= 0; i--) {
            if (days.get(i) < day) return days.get(i);
        }
        return -1;
    }

    /** 截至 day（含）的 MA：最近 n 根收盤價加總 ÷ n（不足 n 根時仍除以 n）。 */
    public double maClose(int day, int n) {
        int pos = -1;
        for (int i = days.size() - 1; i >= 0; i--) {
            if (days.get(i) <= day) { pos = i; break; }
        }
        double sum = 0;
        for (int i = Math.max(0, pos - n + 1); i <= pos; i++) sum += bars.get(i).close();
        return sum / n;
    }
}
