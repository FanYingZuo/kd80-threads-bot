package com.kd80.spring;

import com.kd80.pipeline.CsvMarketData;
import com.kd80.pipeline.MarketDataSource;
import com.kd80.pipeline.ResearchPipeline;
import com.kd80.publish.*;
import com.kd80.scheduler.DailyScheduler;
import com.kd80.scheduler.TradingCalendar;
import com.kd80.store.JdbcSignalStore;
import com.kd80.store.SignalStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.function.Supplier;

/** 把已測試過的核心類別接成 Spring Bean。這個檔案尚未編譯過（環境無法下載 Spring）。 */
@Configuration
public class Kd80Config {

    @Bean Supplier<Connection> connections(DataSource ds) {
        return () -> { try { return ds.getConnection(); } catch (SQLException e) { throw new IllegalStateException(e); } };
    }

    @Bean SignalStore signalStore(Supplier<Connection> c) { return new JdbcSignalStore(c); }

    @Bean PostLedger postLedger(Supplier<Connection> c) { return new JdbcPostLedger(c); }

    /** 暫時用模擬 CSV；之後換成證交所／櫃買實作，其餘程式不用改。 */
    @Bean MarketDataSource marketData(@Value("${kd80.csv}") String csv) throws Exception { return new CsvMarketData(Path.of(csv)); }

    @Bean ResearchPipeline pipeline(MarketDataSource src, SignalStore store, @Value("${kd80.research-start-index}") int start) {
        return new ResearchPipeline(src, store, src.tradingDays().get(start));
    }

    @Bean HttpThreadsClient threadsClient(@Value("${kd80.threads.base-url}") String url,
                                          @Value("${kd80.threads.user-id}") String user,
                                          @Value("${kd80.threads.token}") String token) {
        return new HttpThreadsClient(url, user, token);
    }

    @Bean ThreadsPublisher publisher(HttpThreadsClient api, PostLedger ledger) { return new ThreadsPublisher(api, ledger); }

    @Bean DailyScheduler scheduler() { return new DailyScheduler(Clock.system(DailyScheduler.TAIPEI), TradingCalendar.weekdaysOnly()); }
}
