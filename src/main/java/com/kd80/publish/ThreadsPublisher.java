package com.kd80.publish;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 把一天的貼文串發出去：第 1 則是主文，之後每則都回覆在「上一則」底下（串成一條，畫面順序就是發文順序）。
 * 建立 container 後要等它處理完才能發布，太快發布會回「找不到影音素材」，所以中間會等待並重試。
 * 中途失敗，重跑時只會補發還沒發的（已發的記在 ledger）。
 */
public final class ThreadsPublisher {
    private static final long DEFAULT_WAIT_MILLIS = 30_000;
    private static final int PUBLISH_ATTEMPTS = 3;

    private final ThreadsApi api;
    private final PostLedger ledger;
    private final long waitMillis;

    public ThreadsPublisher(ThreadsApi api, PostLedger ledger) {
        this(api, ledger, DEFAULT_WAIT_MILLIS);
    }

    public ThreadsPublisher(ThreadsApi api, PostLedger ledger, long waitMillis) {
        this.api = api;
        this.ledger = ledger;
        this.waitMillis = waitMillis;
    }

    /** 回傳實際新發出的則數。 */
    public int publishDay(LocalDate date, List<String> texts) throws ThreadsException {
        String previous = null;
        int sent = 0;
        for (int i = 0; i < texts.size(); i++) {
            Optional<String> posted = ledger.postedId(date, i);
            if (posted.isPresent()) {                     // 已發過：下一則接在它後面
                previous = posted.get();
                continue;
            }
            String container = api.createTextPost(texts.get(i), previous);
            pause();
            String id = publishWithRetry(container);
            ledger.record(date, i, texts.get(i), id);
            previous = id;
            sent++;
        }
        return sent;
    }

    private String publishWithRetry(String container) throws ThreadsException {
        for (int attempt = 1; ; attempt++) {
            try {
                return api.publish(container);
            } catch (ThreadsException e) {
                if (attempt >= PUBLISH_ATTEMPTS) throw e;
                pause();
            }
        }
    }

    private void pause() throws ThreadsException {
        if (waitMillis <= 0) return;
        try {
            Thread.sleep(waitMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ThreadsException("等待 Threads 處理時被中斷", e);
        }
    }
}
