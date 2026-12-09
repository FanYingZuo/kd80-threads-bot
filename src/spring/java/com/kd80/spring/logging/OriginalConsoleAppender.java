package com.kd80.spring.logging;

import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;

/**
 * 寫到「安裝 {@link ConsoleCapture} 之前」的主控台。Logback 內建的 ConsoleAppender 每次都寫到當下的 System.out，
 * 而 System.out 已經被攔截，會造成重複與循環，所以主控台一律用這個 appender。
 * <p>
 * 設定：{@code <target>out</target>} 或 {@code <target>err</target>}。編碼跟隨主控台。
 */
public class OriginalConsoleAppender<E> extends OutputStreamAppender<E> {
    private String target = "out";

    public void setTarget(String target) { this.target = target; }

    @Override public void start() {
        PrintStream console = "err".equalsIgnoreCase(target) ? ConsoleCapture.originalErr() : ConsoleCapture.originalOut();
        if (getEncoder() instanceof LayoutWrappingEncoder<E> enc && enc.getCharset() == null) enc.setCharset(consoleCharset());
        setOutputStream(new FilterOutputStream(console) {
            @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
            @Override public void close() throws IOException { flush(); }   // 不可關掉真正的主控台
        });
        super.start();
    }

    /** JDK 17 沒有 stdout.encoding 的公開 API；依序看啟動參數、主控台編碼、預設編碼。 */
    static Charset consoleCharset() {
        for (String key : new String[]{"stdout.encoding", "sun.stdout.encoding", "file.encoding"}) {
            String name = System.getProperty(key);
            if (name != null && Charset.isSupported(name)) return Charset.forName(name);
        }
        return Charset.defaultCharset();
    }
}
