package com.kd80.publish;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Threads Graph API 客戶端（只用 JDK，不需要任何套件）。
 * 端點：POST /v1.0/{user}/threads、POST /v1.0/{user}/threads_publish、GET /refresh_access_token。
 * 限制：單則 500 字、每個帳號 24 小時最多 250 則 API 貼文。
 */
public final class HttpThreadsClient implements ThreadsApi {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl, userId;
    private volatile String token;

    public HttpThreadsClient(String baseUrl, String userId, String token) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.userId = userId;
        this.token = token;
    }

    @Override public String createTextPost(String text, String replyToId) throws ThreadsException {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("media_type", "TEXT");
        f.put("text", text);
        if (replyToId != null) f.put("reply_to_id", replyToId);
        f.put("access_token", token);
        return idOf(post("/v1.0/" + userId + "/threads", f));
    }

    @Override public String publish(String containerId) throws ThreadsException {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("creation_id", containerId);
        f.put("access_token", token);
        return idOf(post("/v1.0/" + userId + "/threads_publish", f));
    }

    /** 長效 token 有效 60 天，建議每週刷新一次（token 必須已存在 24 小時以上才能刷新）。 */
    public String refreshToken() throws ThreadsException {
        String url = baseUrl + "/refresh_access_token?grant_type=th_refresh_token&access_token="
                + URLEncoder.encode(token, StandardCharsets.UTF_8);
        String body = send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build());
        Matcher m = Pattern.compile("\"access_token\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        if (!m.find()) throw new ThreadsException("刷新 token 回應沒有 access_token：" + body);
        token = m.group(1);
        return token;
    }

    public String currentToken() { return token; }

    /**
     * 確認 token 還能用（GET /v1.0/me）。失效時丟出例外，訊息含 Threads 的錯誤內容。
     * 排程在盤中先檢查一次，token 失效可以在 14:30 發文前就收到通知。
     */
    public void checkToken() throws ThreadsException {
        String url = baseUrl + "/v1.0/me?fields=id&access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        idOf(send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build()));
    }

    /** Threads 回應是不是「token 失效／過期」（OAuthException，code 190）。 */
    public static boolean isTokenError(Throwable e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("\"code\":190") || m.contains("OAuthException");
    }

    private String post(String path, Map<String, String> form) throws ThreadsException {
        StringBuilder sb = new StringBuilder();
        form.forEach((k, v) -> {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(sb.toString(), StandardCharsets.UTF_8)).build();
        return send(req);
    }

    private String send(HttpRequest req) throws ThreadsException {
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() / 100 != 2) throw new ThreadsException("HTTP " + res.statusCode() + "：" + res.body());
            return res.body();
        } catch (IOException e) {
            throw new ThreadsException("連線失敗：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ThreadsException("被中斷", e);
        }
    }

    private static String idOf(String body) throws ThreadsException {
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        if (!m.find()) throw new ThreadsException("回應沒有 id：" + body);
        return m.group(1);
    }
}
