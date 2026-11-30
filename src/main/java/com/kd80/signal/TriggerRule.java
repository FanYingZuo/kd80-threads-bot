package com.kd80.signal;

/** KD80 鎖定規則（SIGNAL-001／002／003）。純函式，方便單元測試。 */
public final class TriggerRule {
    private TriggerRule() { }

    public static final double K_TRIGGER = 80, K_UNLOCK = 50;
    public static final long MIN_VOLUME_EXCLUSIVE = 500;    // 張（前 3 日每日都要大於此值）

    public enum Action {
        NOTHING,              // 未鎖定、K 未達 80
        STAY_LOCKED,          // 已鎖定、K > 50
        UNLOCK,               // 已鎖定、K ≤ 50（解鎖當日不觸發）
        CREATE_SIGNAL,        // 未鎖定、K ≥ 80、量夠 → 建立訊號並鎖定
        LOCK_WITHOUT_SIGNAL   // 未鎖定、K ≥ 80、量不足 → 不建訊號，仍然鎖定
    }

    public static Action decide(boolean locked, double k, boolean liquid) {
        if (locked) return k <= K_UNLOCK ? Action.UNLOCK : Action.STAY_LOCKED;
        if (k >= K_TRIGGER) return liquid ? Action.CREATE_SIGNAL : Action.LOCK_WITHOUT_SIGNAL;
        return Action.NOTHING;
    }

    private static final double EPS = 1e-9;     // 浮點誤差：邊界值寧可多查

    /**
     * 盤中要不要查這檔：回傳 false 代表不論今天價格如何，鎖定狀態都不會變、也不會有訊號。
     * 依據 K = ⅔×前K + ⅓×RSV 且 0 ≤ RSV ≤ 100（最高等於最低時 K = 前K，也在這個範圍內成立）：
     * 未鎖定要 K ≥ 80，前 K 至少 70；已鎖定要 K ≤ 50，前 K 至多 75。
     * 不看成交量：量不足的股票達到 80 仍然要鎖定。
     */
    public static boolean needsQuote(boolean locked, double prevCloseK) {
        return locked ? prevCloseK <= K_UNLOCK * 3 / 2 + EPS
                      : prevCloseK >= (K_TRIGGER * 3 - 100) / 2 - EPS;
    }

    public static boolean lockedAfter(boolean before, Action a) {
        return switch (a) {
            case CREATE_SIGNAL, LOCK_WITHOUT_SIGNAL -> true;
            case UNLOCK -> false;
            default -> before;
        };
    }
}
