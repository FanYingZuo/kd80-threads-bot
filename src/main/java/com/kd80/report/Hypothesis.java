package com.kd80.report;

import com.kd80.indicator.Buckets;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

/**
 * 預先登記的假設（HYP-001）：「KD80 訊號裡，符合某些分類條件的，表現比其他訊號好（或差）」。
 * <p>
 * 只用<b>登記日（含）之後建立</b>的訊號驗證，登記前的資料一律不算：條件是看過舊資料才挑的，
 * 拿同一批資料驗證一定會「顯著」。登記檔放在 git 裡，commit 時間就是登記的證明。
 * <p>
 * 檔案格式（hypotheses.txt）：每行 {@code 編號 | 登記日 | 條件 | 說明}，# 開頭與空行是註解。
 * 條件是 {@code 分類=區間}，多個條件用 {@code &} 連接（全部符合），同一分類可用逗號列出多個區間（符合其一）。
 * 例：{@code H1 | 2026-12-10 | CDP=NH_AH | 價格在 NH～AH 之間}
 */
public record Hypothesis(String id, LocalDate since, Map<String, Set<String>> conditions, String description) {

    public boolean matches(Map<String, String> buckets) {
        for (Map.Entry<String, Set<String>> c : conditions.entrySet()) {
            String b = buckets.get(c.getKey());
            if (b == null || !c.getValue().contains(b)) return false;
        }
        return true;
    }

    /** 解析登記檔。分類或區間代碼不存在、編號重複、格式錯誤都丟例外（寧可不跑，也不要默默算錯）。 */
    public static List<Hypothesis> parse(List<String> lines) {
        List<Hypothesis> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("\\|", 4);
            if (f.length != 4) throw new IllegalArgumentException("假設格式要是「編號 | 登記日 | 條件 | 說明」：" + line);
            String id = f[0].strip();
            if (id.isEmpty() || !ids.add(id)) throw new IllegalArgumentException("假設編號空白或重複：" + line);
            LocalDate since = LocalDate.parse(f[1].strip());
            Map<String, Set<String>> cond = new LinkedHashMap<>();
            for (String part : f[2].split("&")) {
                String[] kv = part.strip().split("=", 2);
                if (kv.length != 2) throw new IllegalArgumentException("條件要是「分類=區間」：" + part);
                String cat = kv[0].strip();
                if (!Buckets.ALL.containsKey(cat)) throw new IllegalArgumentException("沒有這個分類：" + cat + "（可用 " + Buckets.ALL.keySet() + "）");
                Set<String> codes = new LinkedHashSet<>();
                for (String code : kv[1].split(",")) {
                    String c = code.strip();
                    Buckets.label(cat, c);                          // 代碼不存在會丟 IllegalArgumentException
                    codes.add(c);
                }
                if (cond.put(cat, codes) != null) throw new IllegalArgumentException("同一個分類寫了兩次：" + cat);
            }
            out.add(new Hypothesis(id, since, cond, f[3].strip()));
        }
        return out;
    }

    /** 打包在程式裡的 hypotheses.txt；沒有這個檔案（例如核心測試）時是空的。 */
    public static List<Hypothesis> registered() {
        try (InputStream in = Hypothesis.class.getResourceAsStream("/hypotheses.txt")) {
            if (in == null) return List.of();
            return parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
