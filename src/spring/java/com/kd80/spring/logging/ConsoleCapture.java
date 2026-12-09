package com.kd80.spring.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 把 System.out / System.err 接到日誌系統。
 * <p>
 * 核心程式（src/main）刻意只用 JDK，進度和錯誤都用 System.out / System.err 印出。安裝之後每一行都會：
 * 照原樣印在主控台（Docker logs 看起來不變），並帶時間戳記寫進 logs/kd80.log；System.err 的行以 WARN
 * 記錄，所以也會進 logs/kd80-error.log。
 * <p>
 * 主控台輸出由 {@link OriginalConsoleAppender} 寫到安裝前保存的原始串流，不會再被這裡攔截，所以不會無限循環。
 */
public final class ConsoleCapture {
    private static volatile PrintStream originalOut = System.out;
    private static volatile PrintStream originalErr = System.err;
    private static boolean installed;

    private ConsoleCapture() { }

    /** 安裝前的 System.out（主控台 appender 用）。 */
    public static PrintStream originalOut() { return originalOut; }

    /** 安裝前的 System.err（主控台 appender 用）。 */
    public static PrintStream originalErr() { return originalErr; }

    /** 在 main 一開始呼叫一次；重複呼叫沒有作用。 */
    public static synchronized void install() {
        if (installed) return;
        originalOut = System.out;
        originalErr = System.err;
        Charset cs = StandardCharsets.UTF_8;          // 只在這個 PrintStream 和 LineSink 之間使用，兩邊一致即可
        LineSink out = new LineSink(LoggerFactory.getLogger("console.out"), false, cs, originalOut);
        LineSink err = new LineSink(LoggerFactory.getLogger("console.err"), true, cs, originalErr);
        System.setOut(new PrintStream(out, true, cs));
        System.setErr(new PrintStream(err, true, cs));
        Thread.setDefaultUncaughtExceptionHandler((t, e) ->
                LoggerFactory.getLogger("uncaught").error("執行緒 " + t.getName() + " 發生未處理的例外", e));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { out.drain(); err.drain(); }, "console-capture-flush"));
        installed = true;
    }

    /** 收集位元組，遇到換行就把整行交給 logger。 */
    static final class LineSink extends OutputStream {
        /** 同一個執行緒正在寫日誌時又印東西（例如日誌系統本身的錯誤訊息），直接印到原始串流，避免遞迴。 */
        private static final ThreadLocal<Boolean> BUSY = ThreadLocal.withInitial(() -> false);
        private static final int MAX_LINE = 16 * 1024;

        private final Logger logger;
        private final boolean warn;
        private final Charset charset;
        private final PrintStream fallback;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);

        LineSink(Logger logger, boolean warn, Charset charset, PrintStream fallback) {
            this.logger = logger;
            this.warn = warn;
            this.charset = charset;
            this.fallback = fallback;
        }

        @Override public synchronized void write(int b) {
            if (b == '\n') { emit(); return; }
            buf.write(b);
            if (buf.size() >= MAX_LINE) emit();
        }

        @Override public synchronized void write(byte[] b, int off, int len) {
            int start = off, end = off + len;
            for (int i = off; i < end; i++) {
                if (b[i] == '\n') {
                    buf.write(b, start, i - start);
                    emit();
                    start = i + 1;
                }
            }
            buf.write(b, start, end - start);
            if (buf.size() >= MAX_LINE) emit();
        }

        /** 結束前把沒有換行的最後一段也寫出去。 */
        synchronized void drain() { if (buf.size() > 0) emit(); }

        private void emit() {
            String line = buf.toString(charset);
            buf.reset();
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (BUSY.get()) { fallback.println(line); return; }
            BUSY.set(true);
            try {
                if (warn) logger.warn(line);
                else logger.info(line);
            } finally {
                BUSY.set(false);
            }
        }
    }
}
