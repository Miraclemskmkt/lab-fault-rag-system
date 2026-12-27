package com.gzu.labfault.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 两套 Flyway 实例的配置。
 *
 * <p>对应 {@code application.yml} 的 {@code app.flyway.*}。这里刻意不复用
 * Spring Boot 的 {@code spring.flyway.*}：项目里没有 spring-boot-flyway 模块，
 * Boot 的 Flyway 自动配置根本不存在，用独立前缀可以避免“以为配了其实是死配置”。</p>
 */
@ConfigurationProperties(prefix = "app.flyway")
public class FlywayProperties {

    /**
     * 总开关。普通单元测试置 false，避免 {@code mvn test} 去连真实数据库。
     */
    private boolean enabled = true;

    private Target mysql = new Target();

    private Target postgresql = new Target();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Target getMysql() {
        return mysql;
    }

    public void setMysql(Target mysql) {
        this.mysql = mysql;
    }

    public Target getPostgresql() {
        return postgresql;
    }

    public void setPostgresql(Target postgresql) {
        this.postgresql = postgresql;
    }

    /**
     * 单个数据库的迁移参数。
     */
    public static class Target {

        /** 迁移脚本目录，例如 {@code classpath:db/migration/mysql}。 */
        private String locations;

        /** 迁移历史表名，两个库各自独立，同名但不在同一个库/schema 中。 */
        private String table = "flyway_schema_history";

        /**
         * 是否允许对非空库自动 baseline。保持 false：
         * 库里已有结构却没有历史表时，必须人工判断，不能让 Flyway 自己补一条 baseline 掩盖问题。
         */
        private boolean baselineOnMigrate = false;

        /** 仅 PostgreSQL 使用：迁移所在 schema。 */
        private String defaultSchema;

        /** 仅 PostgreSQL 使用：Flyway 管理的 schema 列表，逗号分隔。 */
        private String schemas;

        public String getLocations() {
            return locations;
        }

        public void setLocations(String locations) {
            this.locations = locations;
        }

        public String getTable() {
            return table;
        }

        public void setTable(String table) {
            this.table = table;
        }

        public boolean isBaselineOnMigrate() {
            return baselineOnMigrate;
        }

        public void setBaselineOnMigrate(boolean baselineOnMigrate) {
            this.baselineOnMigrate = baselineOnMigrate;
        }

        public String getDefaultSchema() {
            return defaultSchema;
        }

        public void setDefaultSchema(String defaultSchema) {
            this.defaultSchema = defaultSchema;
        }

        public String getSchemas() {
            return schemas;
        }

        public void setSchemas(String schemas) {
            this.schemas = schemas;
        }
    }
}
