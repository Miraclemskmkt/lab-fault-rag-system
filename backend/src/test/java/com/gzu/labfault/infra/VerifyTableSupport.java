package com.gzu.labfault.infra;

import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 临时验证表的建表/删表工具。
 *
 * <p>为什么单独用一套连接？因为运行账号 {@code lab_app} 只有 DML 权限，不能建表。
 * 建表必须用迁移账号 {@code lab_migrate}，这也顺带验证了“运行时账号与迁移账号分离”
 * 这套设计是真的生效，而不是纸面约定。</p>
 *
 * <p>连接信息全部来自环境变量（由 scripts\run-integration-tests.ps1 从 deploy\.env 注入），
 * 不在代码里写任何口令。</p>
 */
final class VerifyTableSupport {

    static final String TABLE = "t_verify_device";

    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS t_verify_device (
                id          BIGINT       NOT NULL COMMENT '雪花算法主键',
                device_code VARCHAR(64)  NOT NULL COMMENT '设备编号',
                device_name VARCHAR(128) NOT NULL COMMENT '设备名称',
                status      VARCHAR(32)  NOT NULL COMMENT '状态 NORMAL/FAULT/REPAIRING',
                remark      VARCHAR(255) NULL     COMMENT '备注',
                created_at  DATETIME(3)  NOT NULL COMMENT '创建时间（毫秒精度）',
                updated_at  DATETIME(3)  NOT NULL COMMENT '更新时间（毫秒精度）',
                PRIMARY KEY (id),
                UNIQUE KEY uk_verify_device_code (device_code)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
            COMMENT='临时验证表，CRUD 验证后删除'
            """;

    private static HikariDataSource migrateDataSource;

    private VerifyTableSupport() {
    }

    private static synchronized HikariDataSource migrateDataSource() {
        if (migrateDataSource == null || migrateDataSource.isClosed()) {
            String host = envOrDefault("MYSQL_HOST", "127.0.0.1");
            String port = envOrDefault("MYSQL_PORT", "3307");
            String database = envOrDefault("MYSQL_DATABASE", "lab_fault");

            HikariConfig config = new HikariConfig();
            config.setPoolName("verify-migrate-pool");
            config.setJdbcUrl("jdbc:mysql://%s:%s/%s?useUnicode=true&characterEncoding=utf8"
                    .formatted(host, port, database)
                    + "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true");
            config.setUsername(required("MYSQL_MIGRATE_USER"));
            config.setPassword(required("MYSQL_MIGRATE_PASSWORD"));
            config.setDriverClassName("com.mysql.cj.jdbc.Driver");
            config.setMaximumPoolSize(2);
            config.setMinimumIdle(0);
            migrateDataSource = new HikariDataSource(config);
        }
        return migrateDataSource;
    }

    static void createTable() {
        new JdbcTemplate(migrateDataSource()).execute(CREATE_SQL);
    }

    static void dropTable() {
        new JdbcTemplate(migrateDataSource()).execute("DROP TABLE IF EXISTS " + TABLE);
    }

    static void close() {
        if (migrateDataSource != null && !migrateDataSource.isClosed()) {
            migrateDataSource.close();
        }
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "缺少环境变量 " + key + "：请通过 .\\scripts\\run-integration-tests.ps1 运行集成测试");
        }
        return value;
    }
}
