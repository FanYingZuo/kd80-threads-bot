package com.kd80.alert;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 失敗推播（ALERT-001，只用 JDK）。可同時設定兩種管道，都沒設定時什麼都不做：
 * <ul>
 *   <li>{@code KD80_ALERT_WEBHOOK_URL}：Discord 或 Slack 的 incoming webhook（送出 {"content","text"} 兩個欄位）</li>
 *   <li>{@code KD80_ALERT_TELEGRAM_TOKEN} + {@code KD80_ALERT_TELEGRAM_CHAT_ID}：Telegram bot</li>
 * </ul>
 * 同一個 key 只推一次（例如「發文 2026-12-09」每 15 分鐘重試失敗也只推第一次）；
 * 之後成功時呼叫 {@link #resolved} 會推一則「已恢復」並清掉，下次失敗會再推。
 * 推播本身失敗只寫到 System.err，不影響排程。
 */
public final class Alerter {
    /** 一個推播管道。 */
    public interface Channel {
        void send(String text) throws Exception;
    }

    private static final String PREFIX = "[KD80] ";
    private final List<Channel> channels;
    private final Set<String> open = ConcurrentHashMap.newKeySet();

    public Alerter(List<Channel> channels) { this.channels = List.copyOf(channels); }

    /** 依環境變數建立；沒有設定任何管道時回傳不會推播的 Alerter。 */
    public static Alerter fromEnv(Map<String, String> env) {
        return fromEnv(env, "https://api.telegram.org");
    }

    /** @param telegramBase Telegram API 位址（測試用假伺服器） */
    public static Alerter fromEnv(Map<String, String> env, String telegramBase) {
        List<Channel> ch = new ArrayList<>();
        String hook = env.getOrDefault("KD80_ALERT_WEBHOOK_URL", "").trim();
        if (!hook.isEmpty()) ch.add(webhook(hook));
        String tg = env.getOrDefault("KD80_ALERT_TELEGRAM_TOKEN", "").trim();
        String chat = env.getOrDefault("KD80_ALERT_TELEGRAM_CHAT_ID", "").trim();
        if (!tg.isEmpty() && !chat.isEmpty()) ch.add(telegram(telegramBase, tg, chat));
        return new Alerter(ch);
    }

    public boolean enabled() { return !channels.isEmpty(); }

    /** 推一則警告；同一個 key 還沒 resolved 前不重複推。回傳是否真的送出（或在沒有管道時本來要送出）。 */
    public boolean alert(String key, String text) {
        if (!open.add(key)) return false;
        sendAll("⚠️ " + text);
        return true;
    }

    /** key 之前推過警告的話，推一則恢復通知並清掉；沒推過就什麼都不做。 */
    public void resolved(String key, String text) {
        if (open.remove(key)) sendAll("✅ " + text);
    }

    private void sendAll(String text) {
        for (Channel c : channels) {
            try {
                c.send(PREFIX + text);
            } catch (Exception e) {
                System.err.println("推播失敗（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
            }
        }
    }

    // ---------- 管道 ----------

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static Channel webhook(String url) {
        return text -> {
            String q = json(text);
            post(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"content\":" + q + ",\"text\":" + q + "}", StandardCharsets.UTF_8)));
        };
    }

    static Channel telegram(String base, String token, String chatId) {
        return text -> post(HttpRequest.newBuilder(URI.create(base + "/bot" + token + "/sendMessage"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("chat_id=" + URLEncoder.encode(chatId, StandardCharsets.UTF_8)
                        + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8), StandardCharsets.UTF_8)));
    }

    private static void post(HttpRequest.Builder b) throws Exception {
        HttpResponse<String> res = HTTP.send(b.timeout(Duration.ofSeconds(15)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        // 錯誤訊息不帶網址：webhook 網址和 bot token 本身就是密鑰
        if (res.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + res.statusCode());
    }

    /** JSON 字串（含引號）。 */
    static String json(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
