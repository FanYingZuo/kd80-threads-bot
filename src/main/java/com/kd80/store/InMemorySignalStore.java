package com.kd80.store;

import com.kd80.domain.Signal;

import java.time.LocalDate;
import java.util.*;

public final class InMemorySignalStore implements SignalStore {
    private final Map<String, Boolean> locks = new HashMap<>();
    private final Map<String, Signal> byKey = new LinkedHashMap<>();
    private final Set<String> voteKeys = new HashSet<>();
    private final Map<String, Map<String, Integer>> tally = new LinkedHashMap<>();
    private final List<String> events = new ArrayList<>();
    private int seq = 0;

    @Override public boolean isLocked(String code) { return locks.getOrDefault(code, false); }

    @Override public void setLocked(String code, boolean locked) { locks.put(code, locked); }

    @Override public Signal insertIfAbsent(Signal s) {
        String key = s.stockCode + "@" + s.signalDate;
        Signal old = byKey.get(key);
        if (old != null) return old;
        s.id = String.format("S%03d", ++seq);
        byKey.put(key, s);
        return s;
    }

    @Override public void saveResult(Signal s) { /* 物件已在記憶體中，資料庫版要在這裡 UPDATE */ }

    @Override public List<Signal> allSignals() { return new ArrayList<>(byKey.values()); }

    @Override public boolean addVote(String signalId, String category, String bucketCode) {
        if (!voteKeys.add(signalId + "|" + category)) return false;
        tally.computeIfAbsent(category, k -> new LinkedHashMap<>()).merge(bucketCode, 1, Integer::sum);
        return true;
    }

    @Override public Map<String, Map<String, Integer>> tally() { return tally; }

    @Override public void log(LocalDate date, String code, String event) { events.add(date + " " + code + " " + event); }

    @Override public List<String> events() { return events; }
}
