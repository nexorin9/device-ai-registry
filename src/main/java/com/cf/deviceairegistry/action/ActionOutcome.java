package com.cf.deviceairegistry.action;

/**
 * Action 节点执行结果。
 *
 * <p>三态语义：</p>
 * <ul>
 *   <li>{@link #PROCEED} —— 已推进到下一个 Action / 完成本 Action 的全部业务（不写 awaiting_two_man）</li>
 *   <li>{@link #AWAIT} —— 在等外部触发（双门禁 / 第三方确认），保持当前 events.status=awaiting_two_man</li>
 *   <li>{@link #REJECT} —— 不可恢复；调用方将事件转入 dlq</li>
 * </ul>
 */
public enum ActionOutcome {
    PROCEED,
    AWAIT,
    REJECT
}
