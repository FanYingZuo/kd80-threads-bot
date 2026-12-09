package com.kd80.spring;

import com.kd80.publish.HttpThreadsClient;
import com.kd80.publish.ThreadsApi;

/**
 * 帳號介紹文（主文＋一則回覆），只執行一次。
 * 用法：java -jar app.jar publish-intro   （需要環境變數 THREADS_USER_ID、THREADS_TOKEN）
 * 這是單次發文，不經過每日盤後流程；執行前請確認文字內容。
 */
final class IntroPost {
    private IntroPost() { }

    static final String MAIN = """
            【KD80 追蹤紀錄】

            這裡公開追蹤 KD80 選股規則的實際結果，每個交易日記錄一次。

            研究從 2026/11/27 開始，目前還在累積樣本，尚無可以下結論的勝率。

            每個交易日盤後會發出戰報：
            ・今日選股（代號、名稱、K 值、成本價）
            ・前一交易日訊號的隔日開盤與隔日最高報酬
            ・訊號條件的統計分布

            規則與計算方式會完整公開，之後有調整也會註明日期。""";

    static final String REPLY = "本帳號為研究紀錄，不提供投資建議。買賣有風險，請自行判斷。";

    /** 只補發回覆（主文已經發出時使用），不重發主文。 */
    static int replyOnly(String rootId) {
        String userId = System.getenv("THREADS_USER_ID"), token = System.getenv("THREADS_TOKEN");
        if (userId == null || userId.isBlank() || token == null || token.isBlank()) {
            System.err.println("沒有讀到 THREADS_USER_ID 或 THREADS_TOKEN");
            return 1;
        }
        ThreadsApi api = new HttpThreadsClient("https://graph.threads.net", userId, token);
        try {
            String replyId = api.publish(api.createTextPost(REPLY, rootId));
            System.out.println("回覆已發出，id=" + replyId);
            return 0;
        } catch (Exception e) {
            System.err.println("發文失敗：" + e.getMessage());
            return 1;
        }
    }

    static int run() {
        String userId = System.getenv("THREADS_USER_ID"), token = System.getenv("THREADS_TOKEN");
        if (userId == null || userId.isBlank() || token == null || token.isBlank()) {
            System.err.println("沒有讀到 THREADS_USER_ID 或 THREADS_TOKEN");
            return 1;
        }
        ThreadsApi api = new HttpThreadsClient("https://graph.threads.net", userId, token);
        try {
            String rootContainer = api.createTextPost(MAIN, null);
            String rootId = api.publish(rootContainer);
            System.out.println("主文已發出，id=" + rootId);
            String replyContainer = api.createTextPost(REPLY, rootId);
            String replyId = api.publish(replyContainer);
            System.out.println("回覆已發出，id=" + replyId);
            return 0;
        } catch (Exception e) {
            System.err.println("發文失敗：" + e.getMessage());
            return 1;
        }
    }
}
