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
 * <p>单一 ApplicationRunner，固定顺序：a) 按版本递进迁移（先 v3 旧 INIT→类型 1、旧步骤补类别/排序、
 * 删旧表，再 v4 校验新表/列/索引）→ b) 全部活跃配置 ensureBuiltins → c) 全部活跃配置
 * recomputeStepIndex。版本插入严格位于对应迁移成功之后，可双跑幂等。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DatabaseInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DatabaseInitializer.class);
    private static final int V3_VERSION = 3;
    private static final int V4_VERSION = 4;
    private static final int V5_VERSION = 5;
    private static final int V6_VERSION = 6;
    private static final int V7_VERSION = 7;
    private static final int V8_VERSION = 8;
    private static final int SCHEMA_VERSION = V8_VERSION;
    private static final int INIT_TEMP_BASE = -300000;
    private static final List<String> OWNER_TABLES = List.of(
            "project", "environment", "credential", "trigger_config", "trigger_step",
            "project_verify_config", "branch_cleanup_policy", "trigger_token", "trigger_rule");

    private final JdbcTemplate jdbcTemplate;
    private final DataSource dataSource;
    private final StepCatalogService stepCatalogService;
    private final TriggerConfigRepository configRepository;
    private final TransactionTemplate txTemplate;
    private final AppProperties props;

    public DatabaseInitializer(JdbcTemplate jdbcTemplate, DataSource dataSource,
                               StepCatalogService stepCatalogService,
                               TriggerConfigRepository configRepository,
                               PlatformTransactionManager transactionManager,
                               AppProperties props) {
        this.jdbcTemplate = jdbcTemplate;
        this.dataSource = dataSource;
        this.stepCatalogService = stepCatalogService;
        this.configRepository = configRepository;
        this.props = props;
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
     * a) 按版本递进迁移：无 3 则执行 v3 旧数据迁移并置 3，无 4 则校验 v4 结构并置 4；双跑幂等。
     *
     * <p>每个版本在独立 REQUIRES_NEW 事务内完成版本判定、迁移与版本插入：任一迁移步骤失败则
     * 该版本事务整体回滚（version 不会被置该版本），下次启动自动重入；版本插入严格位于对应
     * 迁移成功之后（design §3.2 顺序）。</p>
     */
    private void runMigrations() {
        migrateToV3();
        migrateToV4();
        migrateToV5();
        migrateToV6();
        migrateToV7();
        migrateToV8();
    }

    private void migrateToV3() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V3_VERSION)) {
                return;
            }
            try {
                migrateInitHooks();
                migrateLegacySteps();
                jdbcTemplate.update("insert into schema_version(version) values (?)", V3_VERSION);
            } catch (RuntimeException e) {
                log.error("v3 旧数据迁移失败，事务回滚（schema_version 不置 3，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V3_VERSION);
        });
    }

    /** v4 无旧数据转换；仅校验 schema.sql 幂等建表/补列/索引已生效，再记录版本。 */
    private void migrateToV4() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V4_VERSION)) {
                return;
            }
            try {
                verifyV4Schema();
                jdbcTemplate.update("insert into schema_version(version) values (?)", V4_VERSION);
            } catch (RuntimeException e) {
                log.error("v4 结构校验失败，事务回滚（schema_version 不置 4，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V4_VERSION);
        });
    }

    /** v5 无旧数据转换；校验 2.5 新表与 merge_task 触发上下文字段已由 schema.sql 幂等创建，再记录版本。 */
    private void migrateToV5() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V5_VERSION)) {
                return;
            }
            try {
                verifyV5Schema();
                jdbcTemplate.update("insert into schema_version(version) values (?)", V5_VERSION);
            } catch (RuntimeException e) {
                log.error("v5 结构校验失败，事务回滚（schema_version 不置 5，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V5_VERSION);
        });
    }

    /** v6（Sprint 2.6）：校验 SVN 触发规则/任务/SVN 轮询字段已由 schema.sql 幂等创建，再记录版本。 */
    private void migrateToV6() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V6_VERSION)) {
                return;
            }
            try {
                verifyV6Schema();
                jdbcTemplate.update("insert into schema_version(version) values (?)", V6_VERSION);
            } catch (RuntimeException e) {
                log.error("v6 结构校验失败，事务回滚（schema_version 不置 6，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V6_VERSION);
        });
    }

    /** v7（Sprint 2.7）：用户/资源归属占位值回填（NULL→0、超管 id→0）并统一 NOT NULL DEFAULT 0。 */
    private void migrateToV7() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V7_VERSION)) {
                return;
            }
            try {
                verifyV7Schema();
                List<Long> superAdminIds = superAdminOwnerIds();
                for (String table : OWNER_TABLES) {
                    jdbcTemplate.update("update " + table + " set owner_id = 0 where owner_id is null");
                    for (Long superAdminId : superAdminIds) {
                        jdbcTemplate.update("update " + table + " set owner_id = 0 where owner_id = ?",
                                superAdminId);
                    }
                    jdbcTemplate.execute("alter table " + table
                            + " alter column owner_id set default 0");
                    jdbcTemplate.execute("alter table " + table
                            + " alter column owner_id set not null");
                }
                jdbcTemplate.update("update app_user set owner_id = 0 where owner_id is null");
                for (Long superAdminId : superAdminIds) {
                    jdbcTemplate.update("update app_user set owner_id = 0 where owner_id = ?",
                            superAdminId);
                }
                jdbcTemplate.execute("alter table app_user alter column owner_id set default 0");
                jdbcTemplate.execute("alter table app_user alter column owner_id set not null");
                jdbcTemplate.update("insert into schema_version(version) values (?)", V7_VERSION);
            } catch (RuntimeException e) {
                log.error("v7 结构迁移失败，事务回滚（schema_version 不置 7，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V7_VERSION);
        });
    }

    /** v8（Sprint 2.8）：环境仅管理员可见/可部署开关，回填 NULL 并统一 NOT NULL DEFAULT FALSE。 */
    private void migrateToV8() {
        txTemplate.executeWithoutResult(status -> {
            if (versionExists(V8_VERSION)) {
                return;
            }
            try {
                verifyV8Schema();
                jdbcTemplate.update("update environment set admin_only = false where admin_only is null");
                jdbcTemplate.execute("alter table environment alter column admin_only set default false");
                jdbcTemplate.execute("alter table environment alter column admin_only set not null");
                jdbcTemplate.update("insert into schema_version(version) values (?)", V8_VERSION);
            } catch (RuntimeException e) {
                log.error("v8 结构迁移失败，事务回滚（schema_version 不置 8，下次启动重试）", e);
                throw e;
            }
            log.info("数据库迁移至 schema_version={} 完成", V8_VERSION);
        });
    }

    /**
     * v7 迁移需归一为占位值 0 的超管/历史超管账号 id 集合：
     * 配置管理员（无论旧 role）+ 所有既有 role=SUPER_ADMIN 的历史超管。
     */
    private List<Long> superAdminOwnerIds() {
        java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
        String username = props == null || props.getAdmin() == null ? null : props.getAdmin().getUsername();
        if (username != null && !username.isBlank()) {
            try {
                ids.addAll(jdbcTemplate.queryForList(
                        "select id from app_user where username = ?", Long.class, username));
            } catch (RuntimeException ignored) {
                // ignore
            }
        }
        try {
            ids.addAll(jdbcTemplate.queryForList(
                    "select id from app_user where role = 'SUPER_ADMIN'", Long.class));
        } catch (RuntimeException ignored) {
            // ignore
        }
        return List.copyOf(ids);
    }

    private boolean versionExists(int version) {
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from schema_version where version = ?", Integer.class, version);
        return count != null && count > 0;
    }

    private void verifyV4Schema() {
        if (!tableExists("branch_cleanup_policy")) {
            throw new IllegalStateException("缺少 branch_cleanup_policy 表，v4 迁移中止");
        }
        for (String table : List.of("project", "environment", "credential",
                "trigger_config", "trigger_step", "project_verify_config")) {
            if (!columnExists(table, "OWNER_ID")) {
                throw new IllegalStateException("缺少 " + table + ".owner_id 列，v4 迁移中止");
            }
        }
        Integer indexCount = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.indexes where index_name = ?",
                Integer.class, "IDX_CLEANUP_POLICY_PROJECT");
        if (indexCount == null || indexCount < 1) {
            throw new IllegalStateException("缺少 idx_cleanup_policy_project 索引，v4 迁移中止");
        }
    }

    private void verifyV5Schema() {
        for (String table : List.of("trigger_token", "trigger_rule", "trigger_history", "webhook_delivery")) {
            if (!tableExists(table)) {
                throw new IllegalStateException("缺少 " + table + " 表，v5 迁移中止");
            }
        }
        if (!tableExists("trigger_token") || !columnExists("trigger_token", "ENVIRONMENT_IDS")) {
            throw new IllegalStateException("缺少 trigger_token.environment_ids 列，v5 迁移中止");
        }
        for (String column : List.of("TRIGGER_RULE_ID", "TRIGGER_RULE_NAME", "TRIGGER_SOURCE", "TRIGGER_EVENT_TYPE",
                "TRIGGER_BRANCH", "TRIGGER_TAG", "TRIGGER_COMMIT_SHA", "TRIGGER_ACTOR",
                "TRIGGER_MR_ID", "TRIGGER_DELIVERY_ID", "TRIGGER_PARAMS")) {
            if (!columnExists("merge_task", column)) {
                throw new IllegalStateException("缺少 merge_task." + column + " 列，v5 迁移中止");
            }
        }
        for (String constraint : List.of("UK_TRIGGER_RULE_CONDITION", "UK_TRIGGER_TOKEN_HASH",
                "UK_WEBHOOK_DELIVERY")) {
            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.table_constraints where constraint_name = ?",
                    Integer.class, constraint);
            if (count == null || count < 1) {
                throw new IllegalStateException("缺少唯一约束 " + constraint + "，v5 迁移中止");
            }
        }
    }

    private void verifyV6Schema() {
        if (!columnExists("trigger_rule", "PATH_FILTER")) {
            throw new IllegalStateException("缺少 trigger_rule.path_filter 列，v6 迁移中止");
        }
        if (!columnExists("project", "SVN_LAST_REVISION")) {
            throw new IllegalStateException("缺少 project.svn_last_revision 列，v6 迁移中止");
        }
        for (String column : List.of("TRIGGER_REVISION", "TRIGGER_CHANGED_PATHS", "BASE_REVISION",
                "TARGET_REVISION", "CONFLICT_SOURCE", "CONFLICT_FILES")) {
            if (!columnExists("merge_task", column)) {
                throw new IllegalStateException("缺少 merge_task." + column + " 列，v6 迁移中止");
            }
        }
        Integer indexCount = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.indexes where index_name = ?",
                Integer.class, "IDX_TASK_TRIGGER_REVISION");
        if (indexCount == null || indexCount < 1) {
            throw new IllegalStateException("缺少 idx_task_trigger_revision 索引，v6 迁移中止");
        }
    }

    private void verifyV7Schema() {
        if (!columnExists("app_user", "OWNER_ID")) {
            throw new IllegalStateException("缺少 app_user.owner_id 列，v7 迁移中止");
        }
        for (String table : OWNER_TABLES) {
            if (!columnExists(table, "OWNER_ID")) {
                throw new IllegalStateException("缺少 " + table + ".owner_id 列，v7 迁移中止");
            }
        }
        for (String index : List.of("IDX_APP_USER_OWNER", "IDX_PROJECT_OWNER", "IDX_CREDENTIAL_OWNER",
                "IDX_TRIGGER_RULE_OWNER", "IDX_TRIGGER_TOKEN_OWNER")) {
            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.indexes where index_name = ?",
                    Integer.class, index);
            if (count == null || count < 1) {
                throw new IllegalStateException("缺少 " + index + " 索引，v7 迁移中止");
            }
        }
    }

    private void verifyV8Schema() {
        if (!columnExists("environment", "ADMIN_ONLY")) {
            throw new IllegalStateException("缺少 environment.admin_only 列，v8 迁移中止");
        }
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

    private boolean columnExists(String tableName, String columnName) {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            try (ResultSet rs = meta.getColumns(null, null, tableName.toUpperCase(), columnName)) {
                return rs.next();
            }
        } catch (SQLException e) {
            log.warn("检测列 {}.{} 是否存在失败: {}", tableName, columnName, e.getMessage());
            return false;
        }
    }

    private record InitRow(Long configId, String name, boolean enabled, String configJson,
                           String workdir, String envJson, Integer timeoutSeconds,
                           String createdBy, String updatedBy, java.sql.Timestamp createdAt,
                           java.sql.Timestamp updatedAt) {
    }
}
