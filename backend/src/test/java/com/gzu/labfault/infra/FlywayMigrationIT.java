package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 工作包 6.4：迁移机制验证。
 *
 * <h2>隔离手段</h2>
 * <ul>
 *   <li><b>MySQL</b>：专用测试库 {@code lab_it_flyway}（由 {@code run-integration-tests.ps1}
 *       预建并授权给 {@code lab_migrate}）。每个 MySQL 用例开始前把该库里的表全部 DROP，
 *       等价于"空库"；用完不删库。<b>不碰</b> {@code lab_fault}。</li>
 *   <li><b>PostgreSQL</b>：每个用例新建唯一命名的临时 schema {@code it_fw_<后缀>_<随机>}
 *       （owner 为 {@code lab_vector_migrate}），用完 DROP SCHEMA。<b>不碰</b> {@code labfault}
 *       与 {@code public}。</li>
 *   <li><b>迁移脚本</b>：{@code Files.createTempDirectory} 建临时目录，用
 *       {@code filesystem:} location 交给 Flyway，用完删目录。</li>
 * </ul>
 *
 * <h2>工作包 6 整体审查后的四条硬约束</h2>
 * <ol>
 *   <li><b>不预删</b>：临时 schema 命名唯一，创建前只做“存在即失败”，永不
 *       {@code DROP SCHEMA IF EXISTS} 之后再建。测试不能假定一个固定名字的 schema 一定是自己创建的。</li>
 *   <li><b>双重身份校验</b>：MySQL 侧先校验配置（前缀、与业务库不同名），连接建立后再查
 *       {@code SELECT DATABASE()}；PostgreSQL 侧查 {@code current_database()} 与 {@code current_user}。</li>
 *   <li><b>环境异常即失败</b>：不用 {@code assumeTrue} 把“库连不上 / 权限不足 / 配置写错”
 *       变成跳过。跳过会让整组迁移用例静默不执行，而报告仍显示成功。</li>
 *   <li><b>清理必须报告</b>：临时 schema 与临时目录清理失败会作为测试失败抛出，不再静默吞掉。</li>
 * </ol>
 *
 * <p>不使用 {@code @SpringBootTest}：这些用例要验证 Flyway 自身行为（首次迁移、重复执行、
 * 版本递增、失败语义、checksum、两库独立性），需要能自由构造空库和任意脚本；
 * 走 Spring 上下文只能用固定配置。健康检查相关用例在 {@code MigrationHealthIT}。</p>
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test FlywayMigrationIT}</p>
 */
@DisplayName("6.4 迁移机制")
class FlywayMigrationIT {

    /** 专用测试库：由脚本预建，测试只清表不建库（lab_migrate 没有建库权限，也不该有）。 */
    private static final String MYSQL_IT_DATABASE_DEFAULT = "lab_it_flyway";

    private final List<String> createdSchemas = new ArrayList<>();

    private final List<Path> createdDirs = new ArrayList<>();

    private final String mysqlHost = envOrDefault("MYSQL_HOST", "127.0.0.1");

    private final String mysqlPort = envOrDefault("MYSQL_PORT", "3307");

    private final String mysqlItDatabase = envOrDefault("MYSQL_IT_DATABASE", MYSQL_IT_DATABASE_DEFAULT);

    private final String mysqlBusinessDatabase = envOrDefault("MYSQL_DATABASE", "lab_fault");

    private final String pgHost = envOrDefault("PG_HOST", "127.0.0.1");

    private final String pgPort = envOrDefault("PG_PORT", "5433");

    private final String pgDatabase = envOrDefault("PG_DATABASE", "lab_vector");

    /** 凭据按数据库分开读取：缺哪一套，只让用到它的用例失败，不影响另一套。 */
    private String mysqlMigrateUser;

    private String mysqlMigratePassword;

    private String pgAdminUser;

    private String pgAdminPassword;

    private String pgMigrateUser;

    private String pgMigratePassword;

    /** 本次用例是否动过 MySQL 测试库；动过就在结束时清空，避免留下最后一批表。 */
    private boolean mysqlTouched;

    // ==================================================================
    // 环境准备：按数据库分开，任一环节不通过都直接失败
    // ==================================================================

    /**
     * MySQL 侧准备：校验配置 → 连接后校验实际库名 → 清空测试库。
     *
     * <p>两步校验缺一不可。第一层看配置，第二层看连接：配置文件写着
     * {@code lab_it_flyway}，JDBC 实际连的也可能是别的库。</p>
     */
    private void prepareMysql() {
        mysqlMigrateUser = requireEnv("MYSQL_MIGRATE_USER");
        mysqlMigratePassword = requireEnv("MYSQL_MIGRATE_PASSWORD");

        String databaseViolation = TestDatabaseGuard.testDatabaseViolation(mysqlItDatabase, mysqlBusinessDatabase);
        if (databaseViolation != null) {
            throw new IllegalStateException("拒绝在非隔离的测试库上执行清理：" + databaseViolation);
        }
        String accountViolation = TestDatabaseGuard.mysqlAccountViolation(mysqlMigrateUser);
        if (accountViolation != null) {
            throw new IllegalStateException(accountViolation);
        }

        // 建立一次真实连接，在该连接上同时确认「连的是哪个库」和「服务器认的是哪个账号」。
        // 只查 DATABASE() 不够：配置里写的迁移账号，不代表 MySQL 权限检查用的就是它。
        try (Connection connection = DriverManager.getConnection(
                mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword)) {
            assertMysqlIdentity(connection, "测试库连接身份校验失败");
        }
        catch (SQLException e) {
            throw new IllegalStateException("连接 MySQL 测试库失败：" + e.getMessage(), e);
        }

        // 身份校验全部通过，接下来一定会动测试库：先置位，再清空。
        // 置位早于任何 DDL，因此下面三种情况都会被 @AfterEach 覆盖：
        //   1. 清空测试库中途失败（库里可能已删掉一部分表）；
        //   2. 用例主体中 Flyway 迁移只执行了一半就失败（MySQL DDL 隐式提交，已生效的结构不会回滚）；
        //   3. 用例断言失败但迁移已经跑过。
        mysqlTouched = true;
        clearMysqlTestDatabase();
    }

    /**
     * 把测试库里的表全部删掉，得到"空库"起点。
     *
     * <p>不做整库 DROP/CREATE，因为 lab_migrate 没有建库权限——这也是权限设计正确的表现。</p>
     *
     * <p>查询表名与执行 DROP 用的是<b>同一个连接</b>，且该连接在执行任何语句之前自己确认
     * 一次库名与账号。清理路径（{@code @AfterEach}）与准备路径走的是同一段代码，
     * 因此清理同样不会跳过身份校验——不把"前面某个连接验过了"当作结论。</p>
     */
    private void clearMysqlTestDatabase() {
        // 这个方法里的库名会被拼进 information_schema 查询，先过一遍隔离规则，
        // 不依赖调用方是否已经校验过
        String violation = TestDatabaseGuard.testDatabaseViolation(mysqlItDatabase, mysqlBusinessDatabase);
        if (violation != null) {
            throw new IllegalStateException("拒绝清理非隔离测试库：" + violation);
        }

        try (Connection connection = DriverManager.getConnection(
                mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword);
             Statement statement = connection.createStatement()) {

            // 第一件事是确认身份，此时还没有发出任何 DDL
            assertMysqlIdentity(connection, "清空测试库前身份校验失败");

            // information_schema.tables 里同时有 BASE TABLE 和 VIEW，
            // 只按名字统一执行 DROP TABLE 遇到视图会失败。
            // 专用测试库只允许出现普通表：查出非 BASE TABLE 对象就整体拒绝清理，
            // 不猜"这个对象能不能 DROP"，也不为了兼容视图去写第二种删除语句。
            List<String> tables = new ArrayList<>();
            List<String> unsupported = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery(
                    "SELECT table_name AS name, table_type AS type FROM information_schema.tables"
                            + " WHERE table_schema = '" + mysqlItDatabase + "'")) {
                while (resultSet.next()) {
                    String type = resultSet.getString("type");
                    if ("BASE TABLE".equals(type)) {
                        tables.add(resultSet.getString("name"));
                    }
                    else {
                        unsupported.add(resultSet.getString("name") + "(" + type + ")");
                    }
                }
            }
            if (!unsupported.isEmpty()) {
                throw new IllegalStateException("测试库 " + mysqlItDatabase + " 中出现非普通表对象 "
                        + unsupported + "，清理器只处理 BASE TABLE，拒绝继续清理");
            }

            for (String table : tables) {
                String tableViolation = TestDatabaseGuard.mysqlTableViolation(table);
                if (tableViolation != null) {
                    throw new IllegalStateException("测试库 " + mysqlItDatabase + " 中出现不合法表名 "
                            + table + "（" + tableViolation + "），拒绝继续清理");
                }
            }
            if (tables.isEmpty()) {
                return;
            }

            dropTablesIgnoringForeignKeys(statement, tables);
        }
        catch (SQLException e) {
            throw new IllegalStateException("清空测试库失败：" + e.getMessage(), e);
        }
    }

    /**
     * 关掉外键检查、逐个 DROP、恢复外键检查。
     *
     * <p>恢复语句失败不能盖掉 DROP 的原始异常：DROP 已经出错时，把恢复失败记成
     * {@code suppressed}，最初的失败原因仍然是主异常；DROP 全部成功而恢复失败时，
     * 恢复异常本身照常抛出，不被吞掉。</p>
     *
     * <p>取包可见而不是 private：三条异常路径可以用 {@link Statement} 测试替身验证，
     * 不必在真实库里制造破坏性故障。</p>
     */
    static void dropTablesIgnoringForeignKeys(Statement statement, List<String> tables) throws SQLException {
        Throwable dropFailure = null;
        statement.execute("SET FOREIGN_KEY_CHECKS = 0");
        try {
            for (String table : tables) {
                statement.execute("DROP TABLE IF EXISTS `" + table + "`");
            }
        }
        catch (SQLException dropEx) {
            dropFailure = dropEx;
            throw dropEx;
        }
        catch (RuntimeException dropEx) {
            dropFailure = dropEx;
            throw dropEx;
        }
        finally {
            try {
                statement.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
            catch (SQLException restoreEx) {
                if (dropFailure != null) {
                    dropFailure.addSuppressed(restoreEx);
                }
                else {
                    throw restoreEx;
                }
            }
        }
    }

    /**
     * 在实际执行 DDL 的连接上确认身份。
     *
     * <p>{@code CURRENT_USER()} 是 MySQL 用于权限检查的账号（形如 {@code lab_migrate@%}），
     * 与"配置里写了谁"是两件事；{@code DATABASE()} 是连接实际选中的库。
     * 两个都查，缺一个都可能出现"以为在测试库上、实际打在业务库上"。</p>
     */
    private void assertMysqlIdentity(Connection connection, String context) throws SQLException {
        String database = scalarOf(connection, "SELECT DATABASE()");
        if (!mysqlItDatabase.equals(database)) {
            throw new IllegalStateException(context + "：实际连接库不符，期望 " + mysqlItDatabase
                    + "，实际 " + database + "，已中止，未执行任何 DDL");
        }
        String currentUser = scalarOf(connection, "SELECT CURRENT_USER()");
        String account = currentUser == null ? null : currentUser.split("@", 2)[0];
        if (!mysqlMigrateUser.equals(account)) {
            throw new IllegalStateException(context + "：当前连接账号不符，期望 " + mysqlMigrateUser
                    + "，实际 " + currentUser + "，已中止，未执行任何 DDL");
        }
    }

    /** 在已有连接上取单值：验的必须是即将执行 DDL 的那条连接，不能另开一条。 */
    private static String scalarOf(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            return resultSet.next() ? resultSet.getString(1) : null;
        }
    }

    /**
     * PostgreSQL 侧准备：读取凭据 → 标识符白名单 → 校验实际库名与账号。
     *
     * <p>{@code PG_MIGRATE_USER} 会被拼进 {@code CREATE SCHEMA ... AUTHORIZATION}，
     * 属于标识符上下文，必须先过白名单；环境变量是外部输入，不能默认它一定是
     * {@code lab_vector_migrate}。</p>
     */
    private void preparePg() {
        pgAdminUser = requireEnv("PG_USER");
        pgAdminPassword = requireEnv("PG_PASSWORD");
        pgMigrateUser = requireEnv("PG_MIGRATE_USER");
        pgMigratePassword = requireEnv("PG_MIGRATE_PASSWORD");

        String adminViolation = TestDatabaseGuard.pgIdentifierViolation(pgAdminUser, "PG_USER");
        if (adminViolation != null) {
            throw new IllegalStateException(adminViolation);
        }
        String migrateViolation = TestDatabaseGuard.pgIdentifierViolation(pgMigrateUser, "PG_MIGRATE_USER");
        if (migrateViolation != null) {
            throw new IllegalStateException(migrateViolation);
        }

        assertPgIdentity(pgAdminUser);
    }

    /** 连接后核对实际库名与账号，不依赖 JDBC URL 字符串。 */
    private void assertPgIdentity(String expectedUser) {
        String database = queryScalar(pgUrl(), pgAdminUser, pgAdminPassword, "SELECT current_database()");
        if (!pgDatabase.equals(database)) {
            throw new IllegalStateException("PostgreSQL 实际连接库不符：期望 " + pgDatabase
                    + "，实际 " + database + "，已中止，未创建或删除任何 schema");
        }
        String user = queryScalar(pgUrl(), pgAdminUser, pgAdminPassword, "SELECT current_user");
        if (!expectedUser.equals(user)) {
            throw new IllegalStateException("PostgreSQL 当前账号不符：期望 " + expectedUser
                    + "，实际 " + user + "，已中止，未创建或删除任何 schema");
        }
    }

    // ==================================================================
    // 清理
    // ==================================================================

    /**
     * 无论用例成功还是中途失败，都清掉本次创建的临时 schema 与临时脚本目录。
     *
     * <p>清理失败必须让测试变红：残留的 schema 会影响后续用例，报告全绿但库里有残留
     * 是最难排查的情形。这里把失败原因收集起来一次性断言，JUnit 会把它作为
     * {@code @AfterEach} 的失败附在原测试结果之后，不会覆盖原始失败。</p>
     */
    @AfterEach
    void cleanUp() {
        List<String> problems = new ArrayList<>();

        for (String schema : List.copyOf(createdSchemas)) {
            try {
                // 清理前再确认一次数据库身份，身份不符就不发 DROP
                assertPgIdentity(pgAdminUser);
                exec(pgUrl(), pgAdminUser, pgAdminPassword,
                        "DROP SCHEMA IF EXISTS " + quotePg(schema) + " CASCADE");
                createdSchemas.remove(schema);
            }
            catch (RuntimeException ex) {
                problems.add("清理临时 schema " + schema + " 失败：" + ex.getMessage());
            }
        }

        for (Path dir : List.copyOf(createdDirs)) {
            try {
                deleteRecursively(dir);
                createdDirs.remove(dir);
            }
            catch (Exception ex) {
                problems.add("清理临时目录 " + dir + " 失败：" + ex);
            }
        }

        // 动过 MySQL 测试库就在本用例结束时清空，不留最后一批表
        if (mysqlTouched) {
            try {
                clearMysqlTestDatabase();
                mysqlTouched = false;
            }
            catch (RuntimeException ex) {
                problems.add("清空 MySQL 测试库 " + mysqlItDatabase + " 失败：" + ex.getMessage());
            }
        }

        assertThat(problems).as("测试清理未完成（残留会污染后续用例）").isEmpty();
    }

    // ------------------------------------------------------------------
    // 6.4.1 MySQL 首次迁移
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.1 MySQL：空库执行 V1，历史表记录版本、成功标记与执行账号")
    void mysqlFirstMigrationFromEmptyDatabase() throws IOException {
        prepareMysql();
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__create_probe.sql", """
                CREATE TABLE t_it_probe (
                    id   bigint      not null primary key,
                    name varchar(32) not null
                );
                CREATE INDEX idx_t_it_probe_name ON t_it_probe (name);
                """);

        MigrateResult result = mysqlFlyway("flyway_it_history", scripts).migrate();

        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(result.targetSchemaVersion).isEqualTo("1");

        List<Map<String, Object>> history = query(mysqlUrl(mysqlItDatabase), mysqlMigrateUser,
                mysqlMigratePassword,
                "SELECT version, description, type, success, installed_by FROM flyway_it_history"
                        + " ORDER BY installed_rank");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("version")).isEqualTo("1");
        assertThat(history.get(0).get("type")).isEqualTo("SQL");
        assertThat(flag(history.get(0).get("success"))).isEqualTo(1);
        // 落款必须是迁移账号，不能是 lab_app
        assertThat(String.valueOf(history.get(0).get("installed_by"))).contains(mysqlMigrateUser);

        assertThat(tableExistsMysql("t_it_probe")).isTrue();
        assertThat(count(mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword,
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = '"
                        + mysqlItDatabase + "' AND table_name = 't_it_probe'"
                        + " AND index_name = 'idx_t_it_probe_name'"))
                .isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 6.4.2 PostgreSQL 首次迁移
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.2 PostgreSQL：空 schema 执行 V1，历史表与对象都落在受管 schema")
    void postgresqlFirstMigrationFromEmptySchema() throws IOException {
        preparePg();
        String schema = createPgSchema("first");
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__create_probe.sql", """
                CREATE TABLE %s.t_it_probe (
                    id   bigint      not null primary key,
                    name varchar(32) not null
                );
                CREATE INDEX idx_t_it_probe_name ON %s.t_it_probe (name);
                """.formatted(quotePg(schema), quotePg(schema)));

        MigrateResult result = pgFlyway(schema, "flyway_it_history", scripts).migrate();

        assertThat(result.migrationsExecuted).isEqualTo(1);
        assertThat(result.targetSchemaVersion).isEqualTo("1");

        List<Map<String, Object>> history = query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version, description, type, success, installed_by FROM " + quotePg(schema)
                        + ".flyway_it_history ORDER BY installed_rank");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("version")).isEqualTo("1");
        assertThat(flag(history.get(0).get("success"))).isEqualTo(1);
        assertThat(history.get(0).get("installed_by")).isEqualTo(pgMigrateUser);

        assertThat(tableExistsPg(schema, "t_it_probe")).isTrue();
        assertThat(count(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT COUNT(*) FROM pg_indexes WHERE schemaname = '" + schema
                        + "' AND indexname = 'idx_t_it_probe_name'"))
                .isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 6.4.3 重复启动
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.3 重复启动：第二次 migrate 不重复执行，历史表不新增记录")
    void repeatedMigrateDoesNothing() throws IOException {
        prepareMysql();
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__create_probe.sql", "CREATE TABLE t_it_probe (id bigint primary key);\n");

        assertThat(mysqlFlyway("flyway_it_history", scripts).migrate().migrationsExecuted).isEqualTo(1);
        List<Map<String, Object>> before = query(mysqlUrl(mysqlItDatabase), mysqlMigrateUser,
                mysqlMigratePassword,
                "SELECT installed_rank, version, checksum, installed_on FROM flyway_it_history"
                        + " ORDER BY installed_rank");

        // 用同一份脚本再启动一次，模拟应用重启
        MigrateResult second = mysqlFlyway("flyway_it_history", scripts).migrate();
        assertThat(second.migrationsExecuted).isZero();

        List<Map<String, Object>> after = query(mysqlUrl(mysqlItDatabase), mysqlMigrateUser,
                mysqlMigratePassword,
                "SELECT installed_rank, version, checksum, installed_on FROM flyway_it_history"
                        + " ORDER BY installed_rank");
        assertThat(after).hasSize(1).isEqualTo(before);
    }

    // ------------------------------------------------------------------
    // 6.4.4 新增版本迁移
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.4 新增版本：加 V2 后只执行 V2，V1 记录原样不动")
    void addingSecondVersionOnlyRunsTheNewOne() throws IOException {
        preparePg();
        String schema = createPgSchema("versions");
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__create_probe.sql",
                "CREATE TABLE " + quotePg(schema) + ".t_it_probe (id bigint primary key);\n");
        assertThat(pgFlyway(schema, "flyway_it_history", scripts).migrate().migrationsExecuted).isEqualTo(1);

        Map<String, Object> v1Before = query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version, checksum, installed_on FROM " + quotePg(schema)
                        + ".flyway_it_history WHERE version = '1'").get(0);

        writeScript(scripts, "V2__add_detail.sql",
                "CREATE TABLE " + quotePg(schema) + ".t_it_probe_detail (id bigint primary key);\n");
        MigrateResult second = pgFlyway(schema, "flyway_it_history", scripts).migrate();

        assertThat(second.migrationsExecuted).isEqualTo(1);
        assertThat(second.targetSchemaVersion).isEqualTo("2");

        List<Map<String, Object>> history = query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version, checksum, installed_on FROM " + quotePg(schema)
                        + ".flyway_it_history ORDER BY installed_rank");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("version")).isEqualTo("1");
        // V1 的校验和与执行时间都不能被动过
        assertThat(history.get(0).get("checksum")).isEqualTo(v1Before.get("checksum"));
        assertThat(history.get(0).get("installed_on")).isEqualTo(v1Before.get("installed_on"));
        assertThat(history.get(1).get("version")).isEqualTo("2");
        assertThat(tableExistsPg(schema, "t_it_probe_detail")).isTrue();
    }

    // ------------------------------------------------------------------
    // 6.4.5 迁移失败：两个库的 DDL 事务行为不同，必须分别记录
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.5a MySQL：V1 中途失败 → 已执行 DDL 不回滚（隐式提交），历史表留 failed 记录")
    void mysqlFailureKeepsAlreadyExecutedDdl() throws IOException {
        prepareMysql();
        Path scripts = newScriptsDir();
        // 第一条语句合法，第二条故意语法错误
        writeScript(scripts, "V1__half_broken.sql", """
                CREATE TABLE t_it_fail_first (id bigint primary key);
                CREATE TABLE t_it_fail_second (id bigint, ;
                """);

        assertThatThrownBy(() -> mysqlFlyway("flyway_it_history", scripts).migrate())
                .isInstanceOf(FlywayException.class);

        List<Map<String, Object>> history = query(mysqlUrl(mysqlItDatabase), mysqlMigrateUser,
                mysqlMigratePassword, "SELECT version, success FROM flyway_it_history");
        assertThat(history).hasSize(1);
        assertThat(flag(history.get(0).get("success"))).isZero();

        // MySQL 的 DDL 隐式提交：失败前那条建表语句已经生效，不会被回滚
        assertThat(tableExistsMysql("t_it_fail_first")).isTrue();
        assertThat(tableExistsMysql("t_it_fail_second")).isFalse();
    }

    @Test
    @DisplayName("6.4.5b PostgreSQL：V1 中途失败 → 整个脚本在一个事务内回滚，历史表也不留记录")
    void postgresqlFailureRollsBackWholeScript() throws IOException {
        preparePg();
        String schema = createPgSchema("fail");
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__half_broken.sql", """
                CREATE TABLE %s.t_it_fail_first (id bigint primary key);
                CREATE TABLE %s.t_it_fail_second (id bigint, ;
                """.formatted(quotePg(schema), quotePg(schema)));

        assertThatThrownBy(() -> pgFlyway(schema, "flyway_it_history", scripts).migrate())
                .isInstanceOf(FlywayException.class);

        // PostgreSQL 把"执行迁移 + 写历史记录"放在同一个事务里：回滚后历史表不保留 failed 行。
        // 这与 MySQL 的行为不同（MySQL 会留下 success=0 的记录），是可被观测的真实差异。
        assertThat(query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version FROM " + quotePg(schema) + ".flyway_it_history")).isEmpty();

        // 第一条建表语句也被一起回滚
        assertThat(tableExistsPg(schema, "t_it_fail_first")).isFalse();
        assertThat(tableExistsPg(schema, "t_it_fail_second")).isFalse();
    }

    // ------------------------------------------------------------------
    // 6.4.6 Checksum 校验
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.6 Checksum：改写已执行的 V1 后 validate 与 migrate 都必须失败")
    void modifiedMigrationScriptIsRejected() throws IOException {
        prepareMysql();
        Path scripts = newScriptsDir();
        Path v1 = scripts.resolve("V1__create_probe.sql");
        writeScript(scripts, "V1__create_probe.sql", "CREATE TABLE t_it_probe (id bigint primary key);\n");
        assertThat(mysqlFlyway("flyway_it_history", scripts).migrate().migrationsExecuted).isEqualTo(1);

        // 模拟有人事后改了已执行的脚本：多加一列
        Files.writeString(v1, "CREATE TABLE t_it_probe (id bigint primary key, name varchar(32));\n",
                StandardCharsets.UTF_8);

        Flyway flyway = mysqlFlyway("flyway_it_history", scripts);
        assertThatThrownBy(flyway::validate)
                .isInstanceOf(FlywayException.class)
                .hasMessageContaining("checksum");
        assertThatThrownBy(flyway::migrate)
                .isInstanceOf(FlywayException.class)
                .hasMessageContaining("checksum");
    }

    // ------------------------------------------------------------------
    // 6.4.7 两库独立性
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.7 两库独立：MySQL 迁移失败不改动 PostgreSQL 的历史表与结构")
    void mysqlFailureDoesNotTouchPostgresql() throws IOException {
        prepareMysql();
        preparePg();
        String schema = createPgSchema("isolated");
        Path pgScripts = newScriptsDir();
        writeScript(pgScripts, "V1__create_probe.sql",
                "CREATE TABLE " + quotePg(schema) + ".t_it_probe (id bigint primary key);\n");
        assertThat(pgFlyway(schema, "flyway_it_history", pgScripts).migrate().migrationsExecuted).isEqualTo(1);

        Map<String, Object> pgBefore = query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version, checksum, installed_on FROM " + quotePg(schema)
                        + ".flyway_it_history").get(0);

        // 让 MySQL 侧失败
        Path myScripts = newScriptsDir();
        writeScript(myScripts, "V1__broken.sql", "CREATE TABLE t_it_broken (id bigint, ;\n");
        assertThatThrownBy(() -> mysqlFlyway("flyway_it_history", myScripts).migrate())
                .isInstanceOf(FlywayException.class);

        // PG 侧记录与表结构完全不受影响
        List<Map<String, Object>> pgAfter = query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT version, checksum, installed_on, success FROM " + quotePg(schema)
                        + ".flyway_it_history");
        assertThat(pgAfter).hasSize(1);
        assertThat(pgAfter.get(0).get("version")).isEqualTo(pgBefore.get("version"));
        assertThat(pgAfter.get(0).get("checksum")).isEqualTo(pgBefore.get("checksum"));
        assertThat(pgAfter.get(0).get("installed_on")).isEqualTo(pgBefore.get("installed_on"));
        assertThat(flag(pgAfter.get(0).get("success"))).isEqualTo(1);
        assertThat(tableExistsPg(schema, "t_it_probe")).isTrue();

        // 而 MySQL 侧确实写入了失败记录，两边的历史表彼此独立
        assertThat(query(mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword,
                "SELECT version FROM flyway_it_history WHERE success = 0")).hasSize(1);
    }

    // ------------------------------------------------------------------
    // 6.4.8 Schema 限定
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.8 Schema 限定：显式写 schema 的对象进该 schema，未限定的对象进 Flyway 受管 schema")
    void explicitSchemaQualificationWinsOverFlywayDefaultSchema() throws IOException {
        preparePg();
        // 后面要断言"labfault 与 public 里没有本次建的对象"。这两个 schema 若不存在，
        // information_schema 查不到任何行，断言会恒真——先确认它们真实存在，
        // 让断言的前提是"两个真实存在的 schema 里确实没被写入"。
        assertThat(pgSchemaExists("labfault")).as("业务 schema labfault 必须存在").isTrue();
        assertThat(pgSchemaExists("public")).as("public schema 必须存在").isTrue();
        // 两个 schema 都由本次测试创建：一个当"显式限定的目标"，一个当"Flyway 受管 schema"。
        // 不在真实 labfault 里建任何对象。
        String explicitTarget = createPgSchema("explicit");
        String managed = createPgSchema("managed");

        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__explicit_prefix.sql", """
                CREATE TABLE %s.t_it_schema_probe (
                    id   bigint      not null primary key,
                    note varchar(32)
                );
                CREATE TABLE t_it_managed_probe (
                    id bigint not null primary key
                );
                """.formatted(quotePg(explicitTarget)));

        assertThat(pgFlyway(managed, "flyway_it_history", scripts).migrate().migrationsExecuted)
                .isEqualTo(1);

        // 显式限定：落在指定 schema，不受 Flyway search_path 影响
        assertThat(tableExistsPg(explicitTarget, "t_it_schema_probe")).isTrue();
        // 未限定：落在 Flyway 受管 schema
        assertThat(tableExistsPg(managed, "t_it_managed_probe")).isTrue();
        // 两个 schema 互不串
        assertThat(tableExistsPg(managed, "t_it_schema_probe")).isFalse();
        assertThat(tableExistsPg(explicitTarget, "t_it_managed_probe")).isFalse();
        // 历史表跟着受管 schema 走
        assertThat(tableExistsPg(managed, "flyway_it_history")).isTrue();

        // 真实业务 schema 与 public 都没有被写入
        assertThat(tableExistsPg("labfault", "t_it_schema_probe")).isFalse();
        assertThat(tableExistsPg("labfault", "t_it_managed_probe")).isFalse();
        assertThat(tableExistsPg("public", "t_it_schema_probe")).isFalse();
        assertThat(tableExistsPg("public", "t_it_managed_probe")).isFalse();
        assertThat(tableExistsPg("public", "flyway_it_history")).isFalse();
    }

    // ------------------------------------------------------------------
    // 6.4.9 pgvector 类型解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("6.4.9 public.vector：迁移脚本显式写 public.vector(n) 能建表、插入并做距离运算")
    void pgvectorTypeResolvesWithFullyQualifiedName() throws IOException {
        preparePg();
        String schema = createPgSchema("vector");
        Path scripts = newScriptsDir();
        writeScript(scripts, "V1__create_vector_table.sql", """
                CREATE TABLE %s.t_it_vec (
                    id        bigserial primary key,
                    embedding public.vector(4) not null
                );
                INSERT INTO %s.t_it_vec (embedding) VALUES ('[1,2,3,4]');
                """.formatted(quotePg(schema), quotePg(schema)));

        assertThat(pgFlyway(schema, "flyway_it_history", scripts).migrate().migrationsExecuted).isEqualTo(1);

        assertThat(query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT ROUND((embedding <-> '[1,2,3,5]'::public.vector)::numeric, 6) AS d FROM "
                        + quotePg(schema) + ".t_it_vec").get(0).get("d").toString())
                .isEqualTo("1.000000");

        // 列类型必须真的是 public.vector(4)
        assertThat(query(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT format_type(a.atttypid, a.atttypmod) AS t FROM pg_attribute a "
                        + "WHERE a.attrelid = '" + schema + ".t_it_vec'::regclass AND a.attname = 'embedding'")
                .get(0).get("t").toString())
                .isEqualTo("vector(4)");
    }

    // ==================================================================
    // 基础设施：临时 schema / 临时脚本目录 / Flyway 构造 / 连接与查询
    // ==================================================================

    /**
     * 创建唯一命名的临时 schema。
     *
     * <p>与原实现的关键差别：<b>创建前不做 {@code DROP SCHEMA IF EXISTS}</b>。
     * 固定名字 + 先删后建，等于一旦库里有同名 schema 就把它的对象全删了；
     * 唯一命名让它不可能与既有对象重名，偶然重名也只失败、不删除。</p>
     */
    private String createPgSchema(String suffix) {
        if (pgAdminUser == null) {
            throw new IllegalStateException("PostgreSQL 环境未准备：请先在用例开头调用 preparePg()");
        }
        // 每次建 schema 前重新确认连接身份，不沿用上一次的假设
        assertPgIdentity(pgAdminUser);

        String schema = TestDatabaseGuard.newTempSchemaName(suffix);
        String violation = TestDatabaseGuard.tempSchemaViolation(schema);
        if (violation != null) {
            throw new IllegalStateException(violation);
        }
        if (pgSchemaExists(schema)) {
            throw new IllegalStateException("临时 schema " + schema
                    + " 已存在，拒绝覆盖或删除既有对象，测试中止");
        }

        exec(pgUrl(), pgAdminUser, pgAdminPassword,
                "CREATE SCHEMA " + quotePg(schema) + " AUTHORIZATION " + quotePg(pgMigrateUser));
        createdSchemas.add(schema);
        return schema;
    }

    private boolean pgSchemaExists(String schema) {
        return count(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT COUNT(*) FROM pg_namespace WHERE nspname = '" + schema + "'") > 0;
    }

    /**
     * PostgreSQL 标识符引用：先过白名单，再加双引号。
     * 白名单字符集里没有双引号，因此不可能闭合标识符。
     */
    private static String quotePg(String identifier) {
        String violation = TestDatabaseGuard.pgIdentifierViolation(identifier, "PostgreSQL 标识符");
        if (violation != null) {
            throw new IllegalArgumentException(violation);
        }
        return "\"" + identifier + "\"";
    }

    private Path newScriptsDir() throws IOException {
        Path dir = Files.createTempDirectory("flyway-it-");
        createdDirs.add(dir);
        return dir;
    }

    private static void writeScript(Path dir, String fileName, String sql) throws IOException {
        Files.writeString(dir.resolve(fileName), sql, StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private Flyway mysqlFlyway(String table, Path scripts) {
        return Flyway.configure()
                .dataSource(mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword)
                .locations("filesystem:" + scripts.toAbsolutePath())
                .table(table)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .failOnMissingLocations(true)
                .validateOnMigrate(true)
                .load();
    }

    private Flyway pgFlyway(String schema, String table, Path scripts) {
        return Flyway.configure()
                .dataSource(pgUrl(), pgMigrateUser, pgMigratePassword)
                .locations("filesystem:" + scripts.toAbsolutePath())
                .table(table)
                .defaultSchema(schema)
                .schemas(schema)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .failOnMissingLocations(true)
                .validateOnMigrate(true)
                .load();
    }

    private String mysqlUrl(String database) {
        return "jdbc:mysql://" + mysqlHost + ":" + mysqlPort + "/" + (database == null ? "" : database)
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&useSSL=false&allowPublicKeyRetrieval=true";
    }

    private String pgUrl() {
        return "jdbc:postgresql://" + pgHost + ":" + pgPort + "/" + pgDatabase;
    }

    private boolean tableExistsMysql(String table) {
        return count(mysqlUrl(mysqlItDatabase), mysqlMigrateUser, mysqlMigratePassword,
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '"
                        + mysqlItDatabase + "' AND table_name = '" + table + "'") > 0;
    }

    private boolean tableExistsPg(String schema, String table) {
        return count(pgUrl(), pgAdminUser, pgAdminPassword,
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '"
                        + schema + "' AND table_name = '" + table + "'") > 0;
    }

    /**
     * Flyway 在 PostgreSQL 上把 {@code success} 建成 boolean，MySQL 是 tinyint(1)，
     * JDBC 的 getObject 可能给出 Boolean 也可能给出 Number，这里统一归一。
     */
    private static int flag(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        throw new IllegalArgumentException("无法识别的布尔列值：" + value);
    }

    private int count(String url, String user, String password, String sql) {
        return Integer.parseInt(queryScalar(url, user, password, sql));
    }

    private String queryScalar(String url, String user, String password, String sql) {
        Object value = query(url, user, password, sql).get(0).values().iterator().next();
        return value == null ? null : String.valueOf(value);
    }

    private List<Map<String, Object>> query(String url, String user, String password, String sql) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {

            ResultSetMetaData meta = rs.getMetaData();
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    row.put(meta.getColumnLabel(i), rs.getObject(i));
                }
                rows.add(row);
            }
            return rows;
        }
        catch (SQLException e) {
            throw new IllegalStateException("查询失败：" + e.getMessage(), e);
        }
    }

    private void exec(String url, String user, String password, String... statements) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
        catch (SQLException e) {
            throw new IllegalStateException("执行失败：" + e.getMessage(), e);
        }
    }

    private static String envOrDefault(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String requireEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + key
                    + "：集成测试不再把环境缺失当作跳过，请通过 .\\scripts\\run-integration-tests.ps1 运行");
        }
        return value;
    }
}
