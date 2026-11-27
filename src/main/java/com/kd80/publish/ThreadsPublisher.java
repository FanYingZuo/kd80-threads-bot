package com.kd80.publish;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** 把一天的貼文串發出去：第 1 則是主文，其餘回覆在主文底下。中途失敗，重跑時只會補發還沒發的。 */
public final class ThreadsPublisher {
    private final ThreadsApi api;
    private final PostLedger ledger;

    public ThreadsPublisher(ThreadsApi api, PostLedger ledger) {
        this.api = api;
        this.ledger = ledger;
    }

    /** 回傳實際新發出的則數。 */
    public int publishDay(LocalDate date, List<String> texts) throws ThreadsException {
        Optional<String> root = ledger.postedId(date, 0);
        int sent = 0;
        for (int i = 0; i < texts.size(); i++) {
            if (ledger.postedId(date, i).isPresent()) continue;
            String container = api.createTextPost(texts.get(i), i == 0 ? null : root.orElseThrow());
            String id = api.publish(container);
            ledger.record(date, i, texts.get(i), id);
            if (i == 0) root = Optional.of(id);
            sent++;
        }
        return sent;
    }
}
