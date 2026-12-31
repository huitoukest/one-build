package com.onebuild.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** schema v8：environment.admin_only 幂等建列、NOT NULL DEFAULT FALSE 与旧式 insert 行为。 */
class SchemaV8Test {

    @Test
    void schemaSqlRunsTwiceAndAdminOnlyDefaultsToFalse() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:schema_v8;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        ResourceDatabasePopulator populator =
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));

        DatabasePopulatorUtils.execute(populator, dataSource);
        DatabasePopulatorUtils.execute(populator, dataSource);

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String meta = "select is_nullable, column_default from information_schema.columns "
                + "where table_schema = 'PUBLIC' and table_name = 'ENVIRONMENT' and column_name = 'ADMIN_ONLY'";
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from information_schema.columns "
                        + "where table_schema = 'PUBLIC' and table_name = 'ENVIRONMENT' "
                        + "and column_name = 'ADMIN_ONLY'", Integer.class));
        assertEquals("NO", jdbc.queryForObject(meta, (rs, i) -> rs.getString(1)));
        assertEquals("FALSE", jdbc.queryForObject(meta, (rs, i) -> rs.getString(2)));

        // 旧式 insert 不提供 admin_only → 默认 false；显式 true → true
        jdbc.update("insert into environment(name, env_key) values ('dev-v8', 'dev_v8')");
        jdbc.update("insert into environment(name, env_key, admin_only) values ('prod-v8', 'prod_v8', true)");
        assertEquals(false, jdbc.queryForObject(
                "select admin_only from environment where name = 'dev-v8'", Boolean.class));
        assertEquals(true, jdbc.queryForObject(
                "select admin_only from environment where name = 'prod-v8'", Boolean.class));
    }
}
