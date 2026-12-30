package com.onebuild.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Schema v6（Sprint 2.6）：SVN 字段/索引幂等存在。 */
class SchemaV6Test {

    @Test
    void schemaV6ColumnsAndIndexIdempotent() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:schema_v6_idem;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
                new ClassPathResource("schema.sql"));
        populator.execute(ds);
        populator.execute(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        for (String[] col : new String[][]{
                {"trigger_rule", "PATH_FILTER"},
                {"project", "SVN_LAST_REVISION"},
                {"merge_task", "TRIGGER_REVISION"},
                {"merge_task", "TRIGGER_CHANGED_PATHS"},
                {"merge_task", "BASE_REVISION"},
                {"merge_task", "TARGET_REVISION"},
                {"merge_task", "CONFLICT_SOURCE"},
                {"merge_task", "CONFLICT_FILES"}}) {
            Integer count = jdbc.queryForObject(
                    "select count(*) from information_schema.columns "
                            + "where table_schema='PUBLIC' and table_name=? and column_name=?",
                    Integer.class, col[0].toUpperCase(), col[1]);
            assertEquals(1, count, "缺少列 " + col[0] + "." + col[1]);
        }
        Integer idx = jdbc.queryForObject(
                "select count(*) from information_schema.indexes where index_name=?",
                Integer.class, "IDX_TASK_TRIGGER_REVISION");
        assertEquals(1, idx);
        // 既有核心表仍存在且未引入自增主键改造（2.5 雪花表保持非自增）
        Integer identity = jdbc.queryForObject(
                "select count(*) from information_schema.columns "
                        + "where table_schema='PUBLIC' and table_name='TRIGGER_RULE' and column_name='ID' "
                        + "and is_identity='YES'", Integer.class);
        assertEquals(0, identity, "trigger_rule.id 不应改为自增");
    }
}
