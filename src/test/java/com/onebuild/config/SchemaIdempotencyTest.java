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
