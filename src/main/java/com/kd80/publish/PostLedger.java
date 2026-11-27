package com.kd80.publish;

import java.time.LocalDate;
import java.util.Optional;

/** 已發出的貼文紀錄，以（日期, 第幾則）為唯一鍵。用來保證同一天同一則不會發兩次。 */
public interface PostLedger {
    Optional<String> postedId(LocalDate date, int seq);

    void record(LocalDate date, int seq, String text, String threadsId);
}
