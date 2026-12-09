package com.kd80.spring;

import com.kd80.market.BackfillCommand;
import com.kd80.market.CollectDaily;
import com.kd80.market.DailyCommand;
import com.kd80.market.FugleCheck;
import com.kd80.market.ReportCommand;
import com.kd80.market.ScanCommand;
import com.kd80.spring.logging.ConsoleCapture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.List;
import java.util.function.IntSupplier;

/**
 * 進入點。不帶參數啟動自動排程（Spring）；帶指令時只執行該指令就結束，不啟動 Spring、不排程、不發文
 * （publish-intro 除外）。所有輸出都會寫進 logs/，見 logback.xml。
 */
@SpringBootApplication
public class Kd80Application {
    private static final Logger LOG = LoggerFactory.getLogger("command");

    public static void main(String[] args) {
        ConsoleCapture.install();                   // 一定要最先：之後所有 System.out / err 都會進日誌
        // 第一個參數是 --xxx（Spring 設定，例如 --kd80.threads.dry-run=true）時一樣啟動排程
        String cmd = args.length > 0 && !args[0].startsWith("-") ? args[0] : "";
        List<String> rest = args.length > 0 ? List.of(args).subList(1, args.length) : List.of();
        IntSupplier command = switch (cmd) {
            case "collect" -> CollectDaily::run;                                        // 收集一次上市日K
            case "fugle-check" -> () -> FugleCheck.run(rest.isEmpty() ? "2330" : rest.get(0));   // 確認富果 API Key
            case "backfill" -> () -> BackfillCommand.run(rest);                         // 用富果回補歷史日K
            case "scan" -> () -> ScanCommand.run(rest);                                 // 盤中查詢候選股票
            case "daily" -> () -> DailyCommand.run(rest);                               // 跑一天盤後流程，只印貼文
            case "report" -> () -> ReportCommand.run(rest);                             // 唯讀：用資料庫狀態組出戰報並印出
            case "publish-intro" -> IntroPost::run;                                     // 帳號介紹文（單次，會發文）
            case "publish-intro-reply" -> () -> rest.isEmpty() ? usage("publish-intro-reply <主文 id>") : IntroPost.replyOnly(rest.get(0));
            case "" -> null;
            default -> () -> usage("collect | fugle-check [代號] | backfill [代號...] | scan [--list] [--backfill] [--allow-gap]"
                    + " | daily [yyyy-MM-dd] [--allow-gap] | report [yyyy-MM-dd] | publish-intro | publish-intro-reply <id>；不帶參數＝自動排程");
        };
        if (command == null) {
            SpringApplication.run(Kd80Application.class, args);
            return;
        }
        System.exit(runCommand(String.join(" ", args), command));
    }

    /** 執行單次指令並記錄結束代碼；未處理的例外連同堆疊寫進錯誤日誌，結束代碼 1。 */
    static int runCommand(String name, IntSupplier command) {
        LOG.info("執行指令：{}", name);
        long t0 = System.nanoTime();
        int code;
        try {
            code = command.getAsInt();
        } catch (RuntimeException e) {
            LOG.error("指令 {} 發生未處理的錯誤", name, e);
            code = 1;
        }
        long sec = (System.nanoTime() - t0) / 1_000_000_000L;
        if (code == 0) LOG.info("指令 {} 完成（{} 秒）", name, sec);
        else LOG.warn("指令 {} 結束代碼 {}（{} 秒）", name, code, sec);
        return code;
    }

    private static int usage(String text) {
        System.err.println("用法：" + text);
        return 2;
    }
}
