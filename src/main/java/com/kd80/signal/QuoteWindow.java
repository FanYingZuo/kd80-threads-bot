package com.kd80.signal;

import java.time.LocalTime;

/** 盤中查詢時段（v2 規則）：13:00 起、13:25 前。13:25 起是收盤集合競價；只有收盤才達到 80 的不算。 */
public final class QuoteWindow {
    private QuoteWindow() { }

    public static final LocalTime START = LocalTime.of(13, 0), END = LocalTime.of(13, 25);

    public static boolean contains(LocalTime t) { return !t.isBefore(START) && t.isBefore(END); }
}
