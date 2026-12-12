package com.cf.deviceairegistry.model;

/**
 * M3 ModelGateway 业务层信号异常 —— 区分 4 类失败模式，调用方按 errorType 决定降级 vs 拒绝。
 *
 * <p>4 类枚举：</p>
 * <ul>
 *   <li>{@link ErrorType#TIMEOUT} — HTTP 客户端等待超时（含 connect / read / response timeout）</li>
 *   <li>{@link ErrorType#UNAVAILABLE} — 服务端 5xx 或网络不可达（连接被拒 / DNS 失败）</li>
 *   <li>{@link ErrorType#UNPARSEABLE} — 服务端 200 但 body 非 JSON / 缺字段 / 字段类型错</li>
 *   <li>{@link ErrorType#VALIDATION_FAILED} — 服务端 200 + JSON 合法但业务字段值越界（如 score 字段类型错）</li>
 * </ul>
 *
 * <p>业务层（{@code HttpModelGateway}）catch 后根据 errorType 走确定性降级并写 audit_log，
 * 绝**不**把异常透传到 Action 链触发事务回滚 —— 防止"模型抖动 = 整个变更被静默驳回"。</p>
 */
public class ModelGatewayException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorType errorType;

    public ModelGatewayException(ErrorType errorType, String message) {
        super(message);
        this.errorType = errorType;
    }

    public ModelGatewayException(ErrorType errorType, String message, Throwable cause) {
        super(message, cause);
        this.errorType = errorType;
    }

    public ErrorType getErrorType() {
        return errorType;
    }

    public enum ErrorType {
        /** HTTP 等待超时。 */
        TIMEOUT,
        /** 5xx / 网络不可达 / 连接被拒。 */
        UNAVAILABLE,
        /** 200 但 body 非 JSON 或字段缺失。 */
        UNPARSEABLE,
        /** 200 + JSON 合法但业务字段值越界。 */
        VALIDATION_FAILED
    }
}
