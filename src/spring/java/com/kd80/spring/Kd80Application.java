package com.kd80.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Kd80Application {
    public static void main(String[] args) {
        // `collect`：只收集一次上市日K就結束，不啟動 Spring，也不會排程或發文
        if (args.length > 0 && args[0].equals("collect")) System.exit(com.kd80.market.CollectDaily.run());
        // `fugle-check [代號]`：確認富果 API Key 和回應欄位
        if (args.length > 0 && args[0].equals("fugle-check")) System.exit(com.kd80.market.FugleCheck.run(args.length > 1 ? args[1] : "2330"));
        // `backfill [代號...]`：用富果回補歷史日K
        if (args.length > 0 && args[0].equals("backfill"))
            System.exit(com.kd80.market.BackfillCommand.run(java.util.List.of(args).subList(1, args.length)));
        // `scan [--list] [--allow-gap]`：盤中查詢候選股票
        if (args.length > 0 && args[0].equals("scan"))
            System.exit(com.kd80.market.ScanCommand.run(java.util.List.of(args).subList(1, args.length)));
        // `daily [日期] [--allow-gap]`：用資料庫行情跑一天盤後流程，只印貼文
        if (args.length > 0 && args[0].equals("daily"))
            System.exit(com.kd80.market.DailyCommand.run(java.util.List.of(args).subList(1, args.length)));
        // `publish-intro`：帳號介紹文（單次）
        if (args.length > 0 && args[0].equals("publish-intro")) System.exit(IntroPost.run());
        if (args.length > 1 && args[0].equals("publish-intro-reply")) System.exit(IntroPost.replyOnly(args[1]));
        SpringApplication.run(Kd80Application.class, args);
    }
}
