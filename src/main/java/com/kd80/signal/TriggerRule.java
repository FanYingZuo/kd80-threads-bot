package com.kd80.signal;

/** KD80 鎖定規則（SIGNAL-001／002／003）。純函式，方便單元測試。 */
public final class TriggerRule {
    private TriggerRule() { }

    public static final double K_TRIGGER = 80, K_UNLOCK = 50;
    public static final long MIN_VOLUME_EXCLUSIVE = 1000;   // 張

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

    public static boolean lockedAfter(boolean before, Action a) {
        return switch (a) {
            case CREATE_SIGNAL, LOCK_WITHOUT_SIGNAL -> true;
            case UNLOCK -> false;
            default -> before;
        };
    }
}
