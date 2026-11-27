package com.kd80.publish;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public final class InMemoryPostLedger implements PostLedger {
    private final Map<String, String> ids = new HashMap<>();

    @Override public Optional<String> postedId(LocalDate date, int seq) { return Optional.ofNullable(ids.get(date + "#" + seq)); }

    @Override public void record(LocalDate date, int seq, String text, String threadsId) { ids.put(date + "#" + seq, threadsId); }
}
