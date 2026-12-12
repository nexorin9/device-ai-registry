package com.cf.deviceairegistry.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 业务配置项（app.* 命名空间）。
 *
 * <p>所有凭据位必须从环境变量注入；本类仅承载字段定义，不允许在代码里硬编码任何
 * 默认凭据。Bootstrap 在启动期会校验每个字段非空；任一为空即 fail-fast。</p>
 */
@ConfigurationProperties(prefix = "app")
public class ApplicationProperties {

    private Db db = new Db();
    private Dlq dlq = new Dlq();
    private His his = new His();
    private Pacs pacs = new Pacs();
    private OpenAi openai = new OpenAi();

    private String failureMode = "CONTINUE";
    private int retryCount = 0;
    private String pipelineConfig = "config/pipeline.yaml";

    public Db getDb() { return db; }
    public void setDb(Db db) { this.db = db; }
    public Dlq getDlq() { return dlq; }
    public void setDlq(Dlq dlq) { this.dlq = dlq; }
    public His getHis() { return his; }
    public void setHis(His his) { this.his = his; }
    public Pacs getPacs() { return pacs; }
    public void setPacs(Pacs pacs) { this.pacs = pacs; }
    public OpenAi getOpenai() { return openai; }
    public void setOpenai(OpenAi openai) { this.openai = openai; }
    public String getFailureMode() { return failureMode; }
    public void setFailureMode(String failureMode) { this.failureMode = failureMode; }
    public int getRetryCount() { return retryCount; }
    public void setRetryCount(int retryCount) { this.retryCount = retryCount; }
    public String getPipelineConfig() { return pipelineConfig; }
    public void setPipelineConfig(String pipelineConfig) { this.pipelineConfig = pipelineConfig; }

    public static class Db {
        private String path = "data/ai_meta.db";
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
    }

    public static class Dlq {
        private String path = "logs/failed_events.log";
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
    }

    public static class His {
        private String baseUrl;
        private String token;
        private int timeoutMs = 5000;
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    public static class Pacs {
        private String baseUrl;
        private String token;
        private int timeoutMs = 5000;
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    public static class OpenAi {
        private String baseUrl;
        private String apiKey;
        private String model;
        private int timeoutMs = 30000;
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }
}