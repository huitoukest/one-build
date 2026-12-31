package com.onebuild.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaIdempotencyTest {

    @Test
    void schemaSqlCanRunTwice() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:schema_idem;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));

        DatabasePopulatorUtils.execute(populator, dataSource);
        DatabasePopulatorUtils.execute(populator, dataSource);

        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        Integer tables = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.tables "
                        + "where table_schema = 'PUBLIC' and table_name = 'PROJECT'", Integer.class);
        assertTrue(tables != null && tables > 0);
        Integer indexes = jdbcTemplate.queryForObject(
                "select count(*) from information_schema.indexes "
                        + "where index_name = 'UK_TRIGGER_CONFIG_BATCH'", Integer.class);
        assertEquals(1, indexes);
        assertTrue(tableExists(jdbcTemplate, "BRANCH_CLEANUP_POLICY"));
        assertTrue(columnExists(jdbcTemplate, "BRANCH_CLEANUP_POLICY", "OWNER_ID"));
        assertEquals(1, indexCount(jdbcTemplate, "IDX_CLEANUP_POLICY_PROJECT"));
        for (String table : List.of("TRIGGER_TOKEN", "TRIGGER_RULE", "TRIGGER_HISTORY", "WEBHOOK_DELIVERY")) {
            assertTrue(tableExists(jdbcTemplate, table), "缺少 2.5 表 " + table);
        }
        for (String column : List.of("TRIGGER_RULE_ID", "TRIGGER_RULE_NAME", "TRIGGER_SOURCE",
                "TRIGGER_EVENT_TYPE", "TRIGGER_BRANCH", "TRIGGER_TAG", "TRIGGER_COMMIT_SHA",
                "TRIGGER_ACTOR", "TRIGGER_MR_ID", "TRIGGER_DELIVERY_ID", "TRIGGER_PARAMS")) {
            assertTrue(columnExists(jdbcTemplate, "MERGE_TASK", column), "缺少 merge_task." + column);
        }
        assertTrue(columnExists(jdbcTemplate, "TRIGGER_TOKEN", "ENVIRONMENT_IDS"));
        assertTrue(columnExists(jdbcTemplate, "APP_USER", "OWNER_ID"));
        assertTrue(columnExists(jdbcTemplate, "ENVIRONMENT", "ADMIN_ONLY"));
        for (String table : List.of("APP_USER", "PROJECT", "ENVIRONMENT", "CREDENTIAL",
                "TRIGGER_CONFIG", "TRIGGER_STEP", "PROJECT_VERIFY_CONFIG", "BRANCH_CLEANUP_POLICY",
                "TRIGGER_TOKEN", "TRIGGER_RULE")) {
            assertEquals("NO", jdbcTemplate.queryForObject(
                    "select is_nullable from information_schema.columns "
                            + "where table_schema = 'PUBLIC' and table_name = ? and column_name = 'OWNER_ID'",
                    String.class, table), table + ".owner_id 必须 NOT NULL（占位值 0）");
        }
        for (String constraint : List.of("UK_TRIGGER_RULE_CONDITION", "UK_TRIGGER_TOKEN_HASH",
                "UK_WEBHOOK_DELIVERY")) {
            assertEquals(1, jdbcTemplate.queryForObject(
                    "select count(*) from information_schema.table_constraints where constraint_name = ?",
                    Integer.class, constraint), "缺少唯一约束 " + constraint);
        }
        assertEquals("NO", jdbcTemplate.queryForObject(
                "select is_identity from information_schema.columns "
                        + "where table_name = 'TRIGGER_RULE' and column_name = 'ID'", String.class),
                "trigger_rule.id 不得为自增");
        assertEquals("NO", jdbcTemplate.queryForObject(
                "select is_identity from information_schema.columns "
                        + "where table_name = 'TRIGGER_HISTORY' and column_name = 'ID'", String.class),
                "trigger_history.id 不得为自增");
        assertEquals("NO", jdbcTemplate.queryForObject(
                "select is_identity from information_schema.columns "
                        + "where table_name = 'TRIGGER_TOKEN' and column_name = 'ID'", String.class),
                "trigger_token.id 不得为自增");
    }

    /** 旧库升级：schema v2 结构（新列/新索引均不存在）上执行 schema.sql 两次，须幂等且补齐全部新列与新索引。 */
    @Test
    void legacySchemaV2UpgradeRunsTwiceAndAddsNewColumnsAndIndexes() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:schema_legacy_upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        // 先构造旧库结构，并放一行旧 trigger_step 验证 ALTER 补列后默认值正确
        executeDdl(dataSource, LegacySchemaFixture.V2_DDL);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("insert into schema_version(version) values (2)");
        jdbc.update("insert into trigger_config(project_id, environment_id) values (1, 1)");
        jdbc.update("insert into trigger_step(trigger_config_id, step_index, name, step_type, config_json, "
                + "enabled, delete_batch_id) values (1, 7, '旧步骤', 'SCRIPT', '{}', true, 0)");

        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        DatabasePopulatorUtils.execute(populator, dataSource);
        DatabasePopulatorUtils.execute(populator, dataSource);

        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "STEP_CATEGORY"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "SORT_VALUE"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "BUILTIN_KEY"));
        assertTrue(columnExists(jdbc, "PROJECT", "AUTO_PUSH"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "STEP_CATEGORY"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "BUILTIN_KEY"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "CONFIG_STEP_INDEX"));
        assertTrue(columnExists(jdbc, "MERGE_TASK", "CONFLICT_BRANCH"));
        assertTrue(tableExists(jdbc, "BRANCH_CLEANUP_POLICY"));
        assertTrue(columnExists(jdbc, "PROJECT", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "ENVIRONMENT", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "CREDENTIAL", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "TRIGGER_CONFIG", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "PROJECT_VERIFY_CONFIG", "OWNER_ID"));
        assertEquals(1, indexCount(jdbc, "IDX_CLEANUP_POLICY_PROJECT"));
        assertEquals(1, indexCount(jdbc, "UK_TRIGGER_STEP_BUILTIN"));
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from information_schema.indexes where index_name = 'UK_TRIGGER_STEP_BATCH'",
                Integer.class));
        assertEquals(3, jdbc.queryForObject(
                "select step_category from trigger_step where name = '旧步骤'", Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from schema_version where version = 2",
                Integer.class));
        for (String table : List.of("TRIGGER_TOKEN", "TRIGGER_RULE", "TRIGGER_HISTORY", "WEBHOOK_DELIVERY")) {
            assertTrue(tableExists(jdbc, table), "旧库升级后缺少 2.5 表 " + table);
        }
        assertTrue(columnExists(jdbc, "MERGE_TASK", "TRIGGER_RULE_ID"));
        assertTrue(columnExists(jdbc, "MERGE_TASK", "TRIGGER_RULE_NAME"));
        assertTrue(columnExists(jdbc, "MERGE_TASK", "TRIGGER_PARAMS"));
    }

    /** 用户真实旧库（schema_version=1）升级：schema.sql 两次不报错，v1 缺失的全部列与索引补齐。 */
    @Test
    void legacySchemaV1UpgradeRunsTwiceAndAddsAllMissingColumns() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:schema_legacy_v1_upgrade;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        executeDdl(dataSource, LegacySchemaFixture.V1_DDL);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("insert into schema_version(version) values (1)");
        jdbc.update("insert into environment(name, env_key) values ('dev', 'dev')");
        jdbc.update("insert into trigger_config(project_id, environment_id) values (1, 1)");
        jdbc.update("insert into trigger_step(trigger_config_id, step_index, name, step_type, config_json, "
                + "enabled, delete_batch_id) values (1, 7, '旧步骤', 'SCRIPT', '{}', true, 0)");

        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        DatabasePopulatorUtils.execute(populator, dataSource);
        DatabasePopulatorUtils.execute(populator, dataSource);

        assertTrue(columnExists(jdbc, "ENVIRONMENT", "DELETE_BATCH_ID"));
        assertTrue(columnExists(jdbc, "ENVIRONMENT", "DELETED_AT"));
        assertTrue(columnExists(jdbc, "PROJECT", "AUTO_PUSH"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "STEP_CATEGORY"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "SORT_VALUE"));
        assertTrue(columnExists(jdbc, "TRIGGER_STEP", "BUILTIN_KEY"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "STEP_CATEGORY"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "BUILTIN_KEY"));
        assertTrue(columnExists(jdbc, "TASK_STEP", "CONFIG_STEP_INDEX"));
        assertTrue(columnExists(jdbc, "MERGE_TASK", "CONFLICT_BRANCH"));
        assertTrue(tableExists(jdbc, "BRANCH_CLEANUP_POLICY"));
        assertTrue(columnExists(jdbc, "PROJECT", "OWNER_ID"));
        assertTrue(columnExists(jdbc, "PROJECT_VERIFY_CONFIG", "OWNER_ID"));
        assertEquals(1, indexCount(jdbc, "IDX_CLEANUP_POLICY_PROJECT"));
        assertEquals(1, indexCount(jdbc, "UK_ENVIRONMENT_NAME_BATCH"));
        assertEquals(1, indexCount(jdbc, "UK_TRIGGER_STEP_BUILTIN"));
        assertEquals(1, indexCount(jdbc, "UK_TRIGGER_CONFIG_BATCH"));
        assertEquals(0, jdbc.queryForObject(
                "select delete_batch_id from environment where name = 'dev'", Integer.class));
        assertEquals(3, jdbc.queryForObject(
                "select step_category from trigger_step where name = '旧步骤'", Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from schema_version where version = 1",
                Integer.class));
    }

    private void executeDdl(DriverManagerDataSource dataSource, String ddl) {
        try (java.sql.Connection connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                    new InputStreamResource(new ByteArrayInputStream(ddl.getBytes(StandardCharsets.UTF_8))));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean columnExists(JdbcTemplate jdbc, String table, String column) {
        Integer count = jdbc.queryForObject("select count(*) from information_schema.columns "
                        + "where table_schema = 'PUBLIC' and table_name = ? and column_name = ?",
                Integer.class, table, column);
        return count != null && count == 1;
    }

    private boolean tableExists(JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject("select count(*) from information_schema.tables "
                        + "where table_schema = 'PUBLIC' and table_name = ?",
                Integer.class, table);
        return count != null && count == 1;
    }

    private int indexCount(JdbcTemplate jdbc, String index) {
        Integer count = jdbc.queryForObject(
                "select count(*) from information_schema.indexes where index_name = ?",
                Integer.class, index);
        return count == null ? 0 : count;
    }
}
