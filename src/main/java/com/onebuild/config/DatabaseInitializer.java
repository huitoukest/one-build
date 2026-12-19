package com.onebuild.config;

import com.onebuild.trigger.StepCatalogService;
import com.onebuild.trigger.TriggerConfig;
import com.onebuild.trigger.TriggerConfigRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/**
 * 数据库结构版本初始化（schema.sql 幂等 DDL 已由 Spring SQL init 先执行）。
 *
 * <p>单一 ApplicationRunner，固定顺序：a) 旧数据迁移（schema_version&lt;3，旧 INIT→类型 1、
 * 旧步骤补类别/排序、删旧表、升级版本）→ b) 全部活跃配置 ensureBuiltins → c) 全部活跃配置
 * recomputeStepIndex。可双跑幂等。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DatabaseInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseInitializer.class);
    private static final int SCHEMA_VERSION = 3;
    private static final int INIT_TEMP_BASE = -300000;

    private final JdbcTemplate jdbcTemplate;
    private final DataSource dataSource;
    private final StepCatalogService stepCatalogService;
    private final TriggerConfigRepository configRepository;
    private final TransactionTemplate txTemplate;

    public DatabaseInitializer(JdbcTemplate jdbcTemplate, DataSource dataSource,
                               StepCatalogService stepCatalogService,
                               TriggerConfigRepository configRepository,
                               PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.dataSource = dataSource;
        this.stepCatalogService = stepCatalogService;
        this.configRepository = configRepository;
        // 独立新事务：self-invocation 不经代理，用 TransactionTemplate 保证迁移与版本原子提交
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void run(ApplicationArguments args) {
        runMigrations();
        ensureBuiltinsAllActiveConfigs();
        recomputeAllActiveConfigs();
        log.info("数据库初始化完成 schema_version={}", SCHEMA_VERSION);
    }

    /**
     * a) 仅 schema_version&lt;3 时执行旧数据迁移；双跑幂等。
     *
     * <p>版本判定、旧 INIT 迁移、旧步骤映射、版本=3 插入在同一 REQUIRES_NEW 事务内完成：
     * 任一迁移步骤失败则整体回滚（version 不会被置 3），下次启动自动重入；version 插入严格
     * 位于全部迁移成功之后（design §2.4 顺序）。</p>
     */
    private void runMigrations() {
        txTemplate.executeWithoutResult(status -> {
            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from schema_version where version = ?", Integer.class, SCHEMA_VERSION);
            if (count != null && count > 0) {
                return;
            }
            try {
                migrateInitHooks();
                migrateLegacySteps();
                jdbcTemplate.update("insert into schema_version(version) values (?)", SCHEMA_VERSION);
            } catch (RuntimeException e) {
                log.error("旧数据迁移失败，事务回滚（schema_version 不置 3，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", SCHEMA_VERSION);
        });
    }

    /** 旧 trigger_init_hook 活跃行 → 类型 1 trigger_step；随后删表。 */
    private void migrateInitHooks() {
        if (!tableExists("trigger_init_hook")) {
            return;
        }
        List<InitRow> rows = jdbcTemplate.query(
                "select trigger_config_id, name, enabled, config_json, workdir, env_json, "
                        + "timeout_seconds, created_by, updated_by, created_at, updated_at "
                        + "from trigger_init_hook where trigger_config_id is not null",
                (rs, i) -> new InitRow(rs.getLong(1), rs.getString(2), rs.getBoolean(3),
                        rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getObject(7, Integer.class), rs.getString(8), rs.getString(9),
                        rs.getTimestamp(10), rs.getTimestamp(11)));
        int index = 0;
        for (InitRow row : rows) {
            jdbcTemplate.update("insert into trigger_step(trigger_config_id, step_index, step_category, "
                            + "sort_value, builtin_key, name, step_type, config_json, workdir, env_json, "
                            + "timeout_seconds, poll_interval_seconds, enabled, delete_batch_id, "
                            + "created_by, updated_by, created_at, updated_at) "
                            + "values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    row.configId, INIT_TEMP_BASE - index, 1, 0, null,
                    row.name == null || row.name.isBlank() ? "初始化" : row.name, "SCRIPT",
                    row.configJson, row.workdir == null ? "." : row.workdir, row.envJson,
                    row.timeoutSeconds, 0, row.enabled, 0L,
                    row.createdBy, row.updatedBy, row.createdAt, row.updatedAt);
            index++;
        }
        jdbcTemplate.execute("drop table if exists trigger_init_hook");
        log.info("迁移初始化钩子 {} 行为类型 1 步骤", rows.size());
    }

    /** 旧 trigger_step 行补 step_category=3、sort_value=min(1000, oldStepIndex)。 */
    private void migrateLegacySteps() {
        jdbcTemplate.update("update trigger_step set step_category = 3 where step_category is null");
        jdbcTemplate.update("update trigger_step set sort_value = case when step_index > 1000 then 1000 "
                + "else step_index end where builtin_key is null and (sort_value is null or sort_value = 0) "
                + "and step_index > 0");
    }

    /** b) 全部活跃配置补齐内置步骤。 */
    private void ensureBuiltinsAllActiveConfigs() {
        for (TriggerConfig config : activeConfigs()) {
            stepCatalogService.ensureBuiltins(config.getId());
        }
    }

    /** c) 全部活跃配置重算 step_index。 */
    private void recomputeAllActiveConfigs() {
        for (TriggerConfig config : activeConfigs()) {
            stepCatalogService.recomputeStepIndex(config.getId());
        }
    }

    private List<TriggerConfig> activeConfigs() {
        return configRepository.findAll().stream()
                .filter(c -> Long.valueOf(0L).equals(c.getDeleteBatchId()))
                .toList();
    }

    private boolean tableExists(String tableName) {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            try (ResultSet rs = meta.getTables(null, null, tableName.toUpperCase(),
                    new String[]{"TABLE"})) {
                return rs.next();
            }
        } catch (SQLException e) {
            log.warn("检测表 {} 是否存在失败: {}", tableName, e.getMessage());
            return false;
        }
    }

    private record InitRow(Long configId, String name, boolean enabled, String configJson,
                           String workdir, String envJson, Integer timeoutSeconds,
                           String createdBy, String updatedBy, java.sql.Timestamp createdAt,
                           java.sql.Timestamp updatedAt) {
    }
}
