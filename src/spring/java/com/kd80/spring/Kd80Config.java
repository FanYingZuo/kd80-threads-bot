package com.kd80.spring;

import com.kd80.alert.Alerter;
import com.kd80.publish.*;
import com.kd80.store.JdbcSignalStore;
import com.kd80.store.SignalStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

/** 把已測試過的核心類別接成 Spring Bean。 */
@Configuration
public class Kd80Config {

    @Bean Supplier<Connection> connections(DataSource ds) {
        return () -> { try { return ds.getConnection(); } catch (SQLException e) { throw new IllegalStateException(e); } };
    }

    @Bean SignalStore signalStore(Supplier<Connection> c) { return new JdbcSignalStore(c); }

    @Bean PostLedger postLedger(Supplier<Connection> c) { return new JdbcPostLedger(c); }

    @Bean HttpThreadsClient threadsClient(@Value("${kd80.threads.base-url}") String url,
                                          @Value("${kd80.threads.user-id}") String user,
                                          @Value("${kd80.threads.token}") String token) {
        return new HttpThreadsClient(url, user, token);
    }

    @Bean ThreadsPublisher publisher(HttpThreadsClient api, PostLedger ledger) { return new ThreadsPublisher(api, ledger); }

    /** 失敗推播：KD80_ALERT_WEBHOOK_URL、KD80_ALERT_TELEGRAM_TOKEN + KD80_ALERT_TELEGRAM_CHAT_ID（都沒設定就不推）。 */
    @Bean Alerter alerter() { return Alerter.fromEnv(System.getenv()); }
}
