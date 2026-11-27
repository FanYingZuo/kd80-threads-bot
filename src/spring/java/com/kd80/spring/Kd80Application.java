package com.kd80.spring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class Kd80Application {
    public static void main(String[] args) {
        // `collect`：只收集一次上市日K就結束，不啟動 Spring，也不會排程或發文
        if (args.length > 0 && args[0].equals("collect")) System.exit(com.kd80.market.CollectDaily.run());
        SpringApplication.run(Kd80Application.class, args);
    }
}
