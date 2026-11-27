package com.kd80.market;

import com.kd80.domain.Bar;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * 用一檔股票各打一次歷史日K和盤中報價，確認 API Key 和欄位解析。只印出結果，不寫資料庫。
 * 用法：java -jar target/kd80-0.1.0.jar fugle-check [代號]　（環境變數 FUGLE_API_KEY）
 */
public final class FugleCheck {
    private FugleCheck() { }

    public static int run(String symbol) {
        String key = System.getenv("FUGLE_API_KEY");
        if (key == null || key.isBlank()) {
            System.err.println("沒有讀到環境變數 FUGLE_API_KEY（設定後要重開終端機）");
            return 1;
        }
        try {
            FugleClient client = new FugleClient(key);
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
            List<Bar> bars = client.dailyBars(symbol, today.minusYears(1).plusDays(1), today);
            System.out.println(symbol + " 近一年日K " + bars.size() + " 根（成交量單位：張）");
            bars.subList(Math.max(0, bars.size() - 3), bars.size()).forEach(b -> System.out.println(
                    "  " + b.date() + " 開 " + b.open() + " 高 " + b.high() + " 低 " + b.low() + " 收 " + b.close() + " 量 " + b.volume()));
            System.out.println("盤中報價：" + client.quote(symbol).map(Object::toString).orElse("沒有今天的可用資料（非交易日、開盤前或暫停交易都會這樣）"));
            return 0;
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("檢查失敗：" + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }
}
