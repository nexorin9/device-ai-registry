package com.cf.deviceairegistry.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 启动期硬性凭据 / 目录自检（fail-fast）。
 *
 * <p>医院信息科上线前必须给出 6 个真实凭据位；任意一项为空、默认值未替换、或目录不可写，
 * 本类直接抛 {@link IllegalStateException} 并以非零退出码终止进程，绝不允许
 * 服务带着 placeholder 跑起来后再被半夜 03:00 的某次推送打挂。</p>
 *
 * <p>校验清单：</p>
 * <ol>
 *   <li>app.his.base-url 非空</li>
 *   <li>app.his.token 非空（不允许 placeholder 占位符）</li>
 *   <li>app.pacs.base-url 非空</li>
 *   <li>app.pacs.token 非空（不允许 placeholder 占位符）</li>
 *   <li>app.openai.base-url 非空</li>
 *   <li>app.openai.api-key 非空（不允许 placeholder 占位符）</li>
 *   <li>DB_PATH 父目录可创建 / 可写</li>
 *   <li>DLQ_PATH 父目录可写</li>
 *   <li>pipeline.yaml 配置文件存在</li>
 * </ol>
 */
@Component
@Order(0)
public class Bootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);

    private final ApplicationProperties props;

    public Bootstrap(ApplicationProperties props) {
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> errors = new ArrayList<>();

        // 凭据位 6 项
        checkNotEmpty("app.his.base-url", props.getHis().getBaseUrl(), errors);
        checkNotPlaceholder("app.his.token", props.getHis().getToken(), errors);
        checkNotEmpty("app.pacs.base-url", props.getPacs().getBaseUrl(), errors);
        checkNotPlaceholder("app.pacs.token", props.getPacs().getToken(), errors);
        checkNotEmpty("app.openai.base-url", props.getOpenai().getBaseUrl(), errors);
        checkNotPlaceholder("app.openai.api-key", props.getOpenai().getApiKey(), errors);

        // 目录可写性
        ensureDbPathWritable(props.getDb().getPath(), errors);
        ensureDlqPathWritable(props.getDlq().getPath(), errors);

        // pipeline.yaml 存在性
        File pipeline = new File(props.getPipelineConfig());
        if (!pipeline.exists() || !pipeline.isFile()) {
            errors.add("app.pipeline-config 指向的配置文件不存在或不是文件: " + props.getPipelineConfig());
        }

        if (!errors.isEmpty()) {
            log.error("════════════════════════════════════════════════════════════");
            log.error("Bootstrap 启动期硬性自检失败（fail-fast）。缺/错项如下：");
            for (String e : errors) {
                log.error("  ✗ {}", e);
            }
            log.error("════════════════════════════════════════════════════════════");
            log.error("请在启动前设置以下环境变量并重新启动：");
            log.error("  HIS_BASE_URL  HIS_TOKEN");
            log.error("  PACS_BASE_URL PACS_TOKEN");
            log.error("  OPENAI_BASE_URL OPENAI_API_KEY OPENAI_MODEL");
            log.error("（可参考 application.yml 中每个变量的默认值；placeholder-* 必须替换为真实值）");
            throw new IllegalStateException("Bootstrap fail-fast: " + errors.size() + " 项未通过");
        }

        log.info("════════════════════════════════════════════════════════════");
        log.info("Bootstrap 启动期硬性自检通过：");
        log.info("  ✓ HIS  endpoint={}", props.getHis().getBaseUrl());
        log.info("  ✓ PACS endpoint={}", props.getPacs().getBaseUrl());
        log.info("  ✓ OpenAI-compatible  endpoint={} model={}", props.getOpenai().getBaseUrl(), props.getOpenai().getModel());
        log.info("  ✓ DB     path={}", props.getDb().getPath());
        log.info("  ✓ DLQ    path={}", props.getDlq().getPath());
        log.info("  ✓ Pipeline config={}", props.getPipelineConfig());
        log.info("  ✓ Failure mode={} Retry count={}", props.getFailureMode(), props.getRetryCount());
        log.info("════════════════════════════════════════════════════════════");
    }

    private void checkNotEmpty(String field, String value, List<String> errors) {
        if (value == null || value.trim().isEmpty()) {
            errors.add(field + " 未配置（环境变量缺失）");
        }
    }

    private void checkNotPlaceholder(String field, String value, List<String> errors) {
        if (value == null || value.trim().isEmpty()) {
            errors.add(field + " 未配置（环境变量缺失）");
            return;
        }
        String v = value.trim().toLowerCase();
        if (v.startsWith("placeholder") || v.contains("changeme") || v.equals("replace-me")) {
            errors.add(field + " 仍为占位符（" + value + "），必须替换为真实凭据");
        }
    }

    private void ensureDbPathWritable(String dbPath, List<String> errors) {
        if (dbPath == null || dbPath.trim().isEmpty()) {
            errors.add("app.db.path 未配置");
            return;
        }
        try {
            Path p = Paths.get(dbPath).toAbsolutePath();
            Path parent = p.getParent();
            if (parent == null) {
                errors.add("app.db.path 解析不出父目录: " + dbPath);
                return;
            }
            Files.createDirectories(parent);
            // SQLite 自身支持创建空文件；这里只确认父目录可写
            if (!Files.isWritable(parent)) {
                errors.add("app.db.path 父目录不可写: " + parent);
            }
        } catch (Exception e) {
            errors.add("app.db.path 创建/校验失败: " + dbPath + " (" + e.getMessage() + ")");
        }
    }

    private void ensureDlqPathWritable(String dlqPath, List<String> errors) {
        if (dlqPath == null || dlqPath.trim().isEmpty()) {
            errors.add("app.dlq.path 未配置");
            return;
        }
        try {
            Path p = Paths.get(dlqPath).toAbsolutePath();
            Path parent = p.getParent();
            if (parent == null) {
                errors.add("app.dlq.path 解析不出父目录: " + dlqPath);
                return;
            }
            Files.createDirectories(parent);
            if (!Files.isWritable(parent)) {
                errors.add("app.dlq.path 父目录不可写: " + parent);
            }
        } catch (Exception e) {
            errors.add("app.dlq.path 创建/校验失败: " + dlqPath + " (" + e.getMessage() + ")");
        }
    }
}