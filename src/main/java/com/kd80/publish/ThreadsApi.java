package com.kd80.publish;

/** Threads 發文的兩步驟：先建立 container，再 publish。 */
public interface ThreadsApi {
    /** replyToId 為 null 代表主文，否則是回覆（留言）。回傳 container id。 */
    String createTextPost(String text, String replyToId) throws ThreadsException;

    /** 回傳正式貼文 id。 */
    String publish(String containerId) throws ThreadsException;
}
