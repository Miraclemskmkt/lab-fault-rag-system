package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * 工作包 6.5：在真实 MySQL 业务库上验证删除保护确实生效。
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test VerifyTableSupportDropIT}</p>
 *
 * <h2>为什么这个测试连的是业务库，而不是专用测试库</h2>
 * <p>{@code VerifyTableSupport} 的保护逻辑把允许删除的数据库名硬编码为 {@code lab_fault}，
 * 要验证“保护在真实库上生效”，只能在 {@code lab_fault} 上跑。这是全项目唯一直接连业务库的
 * 集成测试，因此它的安全要求比其它测试更高，全部落实为代码约束：</p>
 *
 * <ol>
 *   <li><b>先验身份，后动 DDL</b>：{@link #prepare()} 建立连接后第一件事是查
 *       {@code SELECT DATABASE()}，不是 {@code lab_fault} 就直接抛异常中止——
 *       此时一条 DDL 都还没发出。随后校验 {@code CURRENT_USER()} 是迁移账号。</li>
 *   <li><b>预存对象一律不动</b>：两张探针表在测试开始前若已存在，立即失败并保留它们，
 *       绝不做“先删再建”。</li>
 *   <li><b>只清理自己创建的表</b>：删除依据是 {@code probeCreatedByThisRun} /
 *       {@code lookalikeCreatedByThisRun} 两个显式状态位，不用 {@code DROP TABLE IF EXISTS}
 *       无条件兜底。</li>
 *   <li><b>每条 DROP 各自验身份</b>：{@link #dropTracked(String, boolean, Runnable, List)} 与
 *       {@link #cleanupLookalike(Throwable)} 在发出 DROP 之前各自重新查询 {@code SELECT DATABASE()}
 *       与 {@code CURRENT_USER()}，身份不符就放弃该表并让测试失败，不依赖调用方事先验过。</li>
 * </ol>
 *
 * <p>资源释放（业务库连接、{@code VerifyTableSupport} 持有的 MySQL 迁移连接）同样纳入失败收集：
 * 关闭异常与探针表清理异常一起汇总后统一抛出，不会互相覆盖。</p>
 *
 * <p>两张探针表：{@code t_it_guard_probe}（白名单内，验证“允许路径真的能删”）与
 * {@code t_verify_device}（白名单外，模拟正式业务表，验证“拒绝后表仍在”）。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VerifyTableSupportDropIT {

    private static final String PROBE = VerifyTableSupport.TEST_TABLE_PREFIX + "guard_probe";

    /** 故意不带 t_it_ 前缀，模拟一张“正式业务表”。 */
    private static final String FORMAL_LOOKALIKE = "t_verify_device";

    /** 保护逻辑只允许在该库上删除，测试目标库必须与之一致。 */
    private static final String TARGET_DATABASE = VerifyTableSupport.EXPECTED_DATABASE;

    private static Connection connection;

    private static String migrateUser;

    /** 只有本进程成功建出来的表才置 true，清理阶段以此为依据。 */
    private static boolean probeCreatedByThisRun;

    private static boolean lookalikeCreatedByThisRun;

    @BeforeAll
    static void prepare() throws SQLException {
        migrateUser = required("MYSQL_MIGRATE_USER");
        String password = required("MYSQL_MIGRATE_PASSWORD");
        String host = env("MYSQL_HOST", "127.0.0.1");
        String port = env("MYSQL_PORT", "3307");

        String url = ("jdbc:mysql://%s:%s/%s?useUnicode=true&characterEncoding=utf8"
                + "&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true")
                .formatted(host, port, TARGET_DATABASE);
        connection = DriverManager.getConnection(url, migrateUser, password);

        // 第 1 步：确认连接对象与预期一致。不通过就直接抛出，此时尚未执行任何 DDL。
        assertConnectedToTargetDatabase();

        // 第 2 步：确认执行删除动作的是迁移账号，而不是运行账号。
        assertConnectedAsMigrateAccount();

        // 第 3 步：预存对象保护。已存在说明不是本次创建的，直接失败，绝不删除。
        assertTableAbsent(PROBE);
        assertTableAbsent(FORMAL_LOOKALIKE);
    }

    @AfterAll
    static void cleanup() {
        List<String> problems = new ArrayList<>();

        try {
            // 不用 isClosed() 做前置判断：它自身可能抛 SQLException，一旦抛出就会跳过
            // 全部 DROP，把探针表留在业务库里。连接是否可用让实际 SQL 去报告。
            if (connection != null) {
                // 两张表独立清理：一张失败不影响另一张，各自在 DROP 前验证身份
                dropTracked(PROBE, probeCreatedByThisRun,
                        () -> probeCreatedByThisRun = false, problems);
                dropTracked(FORMAL_LOOKALIKE, lookalikeCreatedByThisRun,
                        () -> lookalikeCreatedByThisRun = false, problems);
            }
        }
        finally {
            // 两个连接无论上面结果如何都要释放；关闭异常只记录，不覆盖探针表清理失败
            if (connection != null) {
                try {
                    connection.close();
                }
                catch (SQLException ex) {
                    problems.add("关闭业务库连接失败：" + ex.getMessage());
                }
            }
            try {
                // VerifyTableSupport 自己持有一个 MySQL 迁移连接池（建表/DROP 用），
                // 与 PostgreSQL 向量库无关，所以这里报的是“MySQL 迁移连接”。
                VerifyTableSupport.close();
            }
            catch (Exception ex) {
                problems.add("关闭 MySQL 迁移连接失败：" + ex.getMessage());
            }
        }

        if (!problems.isEmpty()) {
            throw new IllegalStateException("测试资源清理失败：" + String.join("；", problems));
        }
    }

    /**
     * 清理单张探针表：失败只记录不中断，让另一张仍有机会被清掉。
     *
     * <p>DROP 之前自带一次库身份与账号身份校验，不依赖调用方事先验过，
     * 这样任何复用本方法的清理路径都不会绕过身份保护。</p>
     *
     * @param createdByThisRun 该表是否由本次运行创建，false 时一个 DROP 都不发
     * @param markCleaned      删除成功后复位状态位
     */
    private static void dropTracked(String table, boolean createdByThisRun,
            Runnable markCleaned, List<String> problems) {
        if (!createdByThisRun) {
            return;
        }
        try {
            assertConnectedToTargetDatabase();
            assertConnectedAsMigrateAccount();
            exec("DROP TABLE IF EXISTS " + table);
            markCleaned.run();
        }
        catch (Exception ex) {
            problems.add("删除 " + table + " 失败：" + ex.getMessage());
        }
    }

    @Test
    @Order(1)
    @DisplayName("连接身份与库名：迁移账号连在 lab_fault 上")
    void connectsToExpectedDatabaseAsMigrateAccount() throws SQLException {
        assertThat(queryString("SELECT DATABASE()")).isEqualTo(TARGET_DATABASE);
        assertThat(queryString("SELECT CURRENT_USER()"))
                .as("删除动作必须由迁移账号执行，不是运行账号")
                .startsWith(migrateUser + "@");
    }

    @Test
    @Order(2)
    @DisplayName("允许路径（真库）：t_it_guard_probe 建好后被工具真实删除")
    void dropsWhitelistedProbeTable() throws SQLException {
        assertThat(tableExists(PROBE)).as("探针表不应事先存在").isFalse();

        exec("CREATE TABLE " + PROBE + " (id INT PRIMARY KEY)");
        probeCreatedByThisRun = true;
        assertThat(tableExists(PROBE)).as("探针表应已创建").isTrue();

        // 走完整链路：真实查库名 → 校验 → 真实 DROP
        VerifyTableSupport.dropTable(PROBE);

        assertThat(tableExists(PROBE)).as("白名单表应被删除").isFalse();
        probeCreatedByThisRun = false;
    }

    @Test
    @Order(3)
    @DisplayName("拒绝路径（真库）：白名单外的表被拒绝删除，表原样保留")
    void keepsNonWhitelistedTableIntact() throws SQLException {
        assertThat(tableExists(FORMAL_LOOKALIKE))
                .as("探针表不应事先存在，否则不是本次创建的，不能删")
                .isFalse();

        exec("CREATE TABLE " + FORMAL_LOOKALIKE + " (id INT PRIMARY KEY)");
        lookalikeCreatedByThisRun = true;

        Throwable primary = null;
        try {
            assertThatThrownBy(() -> VerifyTableSupport.dropTable(FORMAL_LOOKALIKE))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(VerifyTableSupport.TEST_TABLE_PREFIX);

            assertThat(tableExists(FORMAL_LOOKALIKE))
                    .as("被拒绝的表必须原样保留")
                    .isTrue();
        }
        catch (SQLException ex) {
            // 查询类 SQLException 同样要作为 primary：否则 finally 里的清理异常会盖掉它
            primary = ex;
            throw ex;
        }
        catch (RuntimeException | Error ex) {
            primary = ex;
            throw ex;
        }
        finally {
            // 只删本用例自己建的那张；DROP 前重新确认身份，异常不覆盖原始失败
            cleanupLookalike(primary);
        }
    }

    /**
     * 删除 {@link #FORMAL_LOOKALIKE}，DROP 前先确认库与账号。
     *
     * <p>清理失败不能盖掉原始失败：用例本身已失败时（{@code primary != null}），
     * 清理异常以 suppressed 附在原异常上，真正的原因仍是断言失败；
     * 只有用例本身通过、清理才单独失败时，才独立抛出。</p>
     */
    private static void cleanupLookalike(Throwable primary) {
        if (!lookalikeCreatedByThisRun) {
            return;
        }
        try {
            assertConnectedToTargetDatabase();
            assertConnectedAsMigrateAccount();
            exec("DROP TABLE IF EXISTS " + FORMAL_LOOKALIKE);
            lookalikeCreatedByThisRun = false;
        }
        catch (Exception cleanupFailure) {
            if (primary != null) {
                primary.addSuppressed(cleanupFailure);
            }
            else {
                throw new IllegalStateException("拒绝路径用例的探针表清理失败："
                        + cleanupFailure.getMessage(), cleanupFailure);
            }
        }
    }

    @Test
    @Order(4)
    @DisplayName("清理干净：没有留下任何探针表")
    void leavesNoResidue() throws SQLException {
        assertThat(tableExists(PROBE)).isFalse();
        assertThat(tableExists(FORMAL_LOOKALIKE)).isFalse();
    }

    // ------------------------------------------------------------------
    // 基础设施
    // ------------------------------------------------------------------

    /**
     * 从连接本身确认目标库，不读配置文件。这是所有 DDL 的前置关卡。
     */
    private static void assertConnectedToTargetDatabase() throws SQLException {
        String actual = queryString("SELECT DATABASE()");
        if (!TARGET_DATABASE.equals(actual)) {
            throw new IllegalStateException("连接目标库不符合预期：期望 " + TARGET_DATABASE
                    + "，实际 " + actual + "。已中止，未执行任何 DDL");
        }
    }

    /**
     * 确认执行 DDL 的连接用的是迁移账号。
     *
     * <p>{@code CURRENT_USER()} 是服务器做权限检查时使用的账号，形如 {@code lab_migrate@%}，
     * 只比较 {@code @} 前的账号名。{@code @BeforeAll} 与 {@code @AfterAll} 都必须过这一关。</p>
     */
    private static void assertConnectedAsMigrateAccount() throws SQLException {
        String currentUser = queryString("SELECT CURRENT_USER()");
        if (currentUser == null || !currentUser.startsWith(migrateUser + "@")) {
            throw new IllegalStateException("连接账号校验失败：当前连接账号为 " + currentUser
                    + "，预期为迁移账号 " + migrateUser + "，已中止，未执行任何 DDL");
        }
    }

    private static void assertTableAbsent(String tableName) throws SQLException {
        if (tableExists(tableName)) {
            throw new IllegalStateException("探针表 " + tableName
                    + " 在测试开始前已存在，说明不是本次创建的。测试中止，该表不会被删除");
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static boolean tableExists(String tableName) throws SQLException {
        String sql = "SELECT COUNT(*) FROM information_schema.tables "
                + "WHERE table_schema = DATABASE() AND table_name = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tableName);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1) > 0;
            }
        }
    }

    private static String queryString(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(sql)) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    private static String env(String key, String fallback) {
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
