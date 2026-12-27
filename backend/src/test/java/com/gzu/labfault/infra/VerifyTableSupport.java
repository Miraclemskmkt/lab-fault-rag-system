package com.gzu.labfault.infra;

import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *
 * <h2>删除保护（工作包 6.5）</h2>
 * <p>这个工具持有一个能执行 DDL 的迁移账号连接，一旦表名写错或者连到了错误的数据库，
 * 就可能删掉正式数据。因此 {@link #dropTable(String)} 在真正发出 {@code DROP} 之前必须同时满足：</p>
 * <ol>
 *   <li>当前连接的数据库是 {@link #EXPECTED_DATABASE}（{@code lab_fault}）；</li>
 *   <li>表名以 {@link #TEST_TABLE_PREFIX}（{@code t_it_}）开头，且只含字母、数字、下划线。</li>
 * </ol>
 * <p>校验放在真正执行 DROP 的底层方法里，而不是只放在调用方——新增<b>生产</b>入口无法绕过。
 * 带 {@code Supplier} / {@code DropExecutor} 参数的重载是测试专用缝：调用方可以伪造库名、
 * 替换 DROP 动作，因此生产代码禁止使用它们，只能用不接受外部库名的入口。详见各方法注释。
 * 数据库名查不出来、查询抛异常、连接不可用，一律按失败关闭处理：抛异常且不执行 DROP。</p>
 */
final class VerifyTableSupport {

    /** 临时测试表统一前缀：只有以此开头的表才允许被本工具删除。 */
    static final String TEST_TABLE_PREFIX = "t_it_";

    /** 唯一允许执行删除的数据库，与 MySQL 业务库名保持严格一致，不做参数化。 */
    static final String EXPECTED_DATABASE = "lab_fault";

    /** 临时验证表名，带 {@code t_it_} 前缀，满足删除保护的前置条件。 */
    static final String TABLE = TEST_TABLE_PREFIX + "verify_device";

    private static final Logger LOG = LoggerFactory.getLogger(VerifyTableSupport.class);

    /** MySQL 标识符长度上限。 */
    private static final int MAX_IDENTIFIER_LENGTH = 64;

    /** 只允许字母、数字、下划线：通过校验的名字再套反引号，无法构成注入。 */
    private static final String SAFE_IDENTIFIER = "[A-Za-z0-9_]+";

    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS t_it_verify_device (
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

    /**
     * 真正执行 {@code DROP TABLE} 的动作。抽成函数式接口是为了让测试能传入记录型替身，
     * 在不连数据库、不动真实表的前提下证明“拒绝路径一次 DROP 都没发出”。
     */
    @FunctionalInterface
    interface DropExecutor {

        void drop(String tableName);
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

    /** 删除临时验证表（{@link #TABLE}）。 */
    static void dropTable() {
        dropTable(TABLE);
    }

    /** 删除指定的测试表，库名从当前连接实时查询。 */
    static void dropTable(String tableName) {
        dropTable(tableName, VerifyTableSupport::queryCurrentDatabase);
    }

    /**
     * 删除指定的测试表，库名由调用方提供。
     *
     * <p><b>测试专用入口，生产代码不得调用。</b>库名来自外部 {@code Supplier}，调用方可以传一个
     * 恒定值（例如 {@code () -> "lab_fault"}）让库身份校验通过，因此本重载<b>不具备</b>
     * “必须连在 lab_fault 上”的保护。生产代码只能使用 {@link #dropTable()} 或
     * {@link #dropTable(String)}，它们通过 {@link #queryCurrentDatabase()} 从连接实时查询库名。</p>
     */
    static void dropTable(String tableName, Supplier<String> databaseSupplier) {
        dropTable(tableName, databaseSupplier, VerifyTableSupport::runDrop);
    }

    /**
     * 删除指定测试表的唯一实现入口：先校验，再删除。
     *
     * <p><b>测试专用入口，生产代码不得调用。</b>{@code databaseSupplier} 与 {@code executor}
     * 都由调用方注入：前者可以被伪造成任意库名，后者可以被替换成不执行 DROP 的替身。
     * 单元测试正是靠这一点在不连库的前提下验证拒绝路径。生产代码请使用
     * {@link #dropTable()} 或 {@link #dropTable(String)}。</p>
     *
     * <p>任何一项校验不通过都不会执行 DROP。参数非法抛 {@link IllegalArgumentException}，
     * 环境不可信（查不到库名）抛 {@link IllegalStateException}，两种都不会静默通过。</p>
     */
    static void dropTable(String tableName, Supplier<String> databaseSupplier, DropExecutor executor) {
        String database;
        try {
            database = databaseSupplier.get();
        } catch (RuntimeException ex) {
            // 失败关闭：连当前库名都确认不了，就不能相信这条连接能安全删除任何表。
            LOG.error("拒绝删除表 {}：无法确认当前数据库（{}），未执行 DROP",
                    describe(tableName), ex.getClass().getSimpleName());
            throw new IllegalStateException(
                    "无法确认当前数据库，已按失败关闭策略拒绝删除表 " + describe(tableName), ex);
        }

        String violation = validateDropTarget(tableName, database);
        if (violation != null) {
            LOG.error("拒绝删除表 {}：{}（当前数据库 {}）", describe(tableName), violation, describe(database));
            throw new IllegalArgumentException("拒绝删除表 " + describe(tableName) + "：" + violation);
        }

        LOG.info("删除测试表 {}（当前数据库 {}）", tableName, database);
        executor.drop(tableName);
    }

    /**
     * 纯校验逻辑：返回拒绝原因，返回 {@code null} 表示允许删除。
     *
     * <p>不查库、不改状态，因此可以被单元测试逐条覆盖，不需要连真实数据库。</p>
     */
    static String validateDropTarget(String tableName, String database) {
        if (tableName == null) {
            return "表名为 null";
        }
        if (tableName.isEmpty()) {
            return "表名为空";
        }
        if (!tableName.equals(tableName.strip())) {
            return "表名首尾含空白字符";
        }
        if (!EXPECTED_DATABASE.equals(database)) {
            return "只允许在 " + EXPECTED_DATABASE + " 上删除测试表";
        }
        if (!tableName.startsWith(TEST_TABLE_PREFIX)) {
            return "表名必须以 " + TEST_TABLE_PREFIX + " 开头";
        }
        if (!tableName.matches(SAFE_IDENTIFIER)) {
            return "表名只允许字母、数字、下划线";
        }
        if (tableName.length() > MAX_IDENTIFIER_LENGTH) {
            return "表名长度超过 MySQL 标识符上限 " + MAX_IDENTIFIER_LENGTH;
        }
        return null;
    }

    static void close() {
        if (migrateDataSource != null && !migrateDataSource.isClosed()) {
            migrateDataSource.close();
        }
    }

    /** 从连接本身取当前库名，不用配置文件里的值，避免“配置说 lab_fault、实际连到别的库”。 */
    private static String queryCurrentDatabase() {
        return new JdbcTemplate(migrateDataSource()).queryForObject("SELECT DATABASE()", String.class);
    }

    private static void runDrop(String tableName) {
        new JdbcTemplate(migrateDataSource()).execute("DROP TABLE IF EXISTS `" + tableName + "`");
    }

    private static String describe(String value) {
        return value == null ? "null" : "'" + value + "'";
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
