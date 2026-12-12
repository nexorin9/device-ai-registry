package com.cf.deviceairegistry.event;

/**
 * 同一事件 + 同一角色 + 同一 session_id 的二次确认会被识别为重放，
 * 抛出该异常。HTTP 层映射为 409 Conflict，body 写明 operator_id / session_id。
 *
 * <p>抛此异常**不**进 DLQ——这是合法的幂等边界，不属于业务失败。</p>
 */
public class DuplicateConfirmException extends RuntimeException {
    private final String operatorId;
    private final String operatorRole;
    private final String sessionId;
    private final String eventId;

    public DuplicateConfirmException(String eventId, String operatorId, String operatorRole, String sessionId) {
        super(String.format("重复确认：event_id=%s operator=%s(%s) session_id=%s",
                eventId, operatorId, operatorRole, sessionId));
        this.eventId = eventId;
        this.operatorId = operatorId;
        this.operatorRole = operatorRole;
        this.sessionId = sessionId;
    }

    public String getEventId() { return eventId; }
    public String getOperatorId() { return operatorId; }
    public String getOperatorRole() { return operatorRole; }
    public String getSessionId() { return sessionId; }
}
