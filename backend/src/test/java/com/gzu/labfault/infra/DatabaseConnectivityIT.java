package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 工作包 2：双数据库连接验证（需要四个容器在线）。
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test DatabaseConnectivityIT}</p>
 *
 * <p>验证重点不是“能连上”这么简单，而是确认三个容易出错的地方：</p>
 * <ol>
 *   <li>两个 DataSource 没有接反（MySQL 与 PG 各自绑定到正确的库和端口）</li>
 *   <li>MyBatis-Plus 只绑定业务库，不会误连向量库</li>
 *   <li>运行账号真的是最小权限（建表必须被拒绝）</li>
 * </ol>
 */
@SpringBootTest
class DatabaseConnectivityIT {

    @Autowired
    @Qualifier("businessDataSource")
    private DataSource businessDataSource;

    @Autowired
    @Qualifier("vectorDataSource")
    private DataSource vectorDataSource;

    @Autowired
    @Qualifier("vectorJdbcTemplate")
    private JdbcTemplate vectorJdbcTemplate;

    @Autowired
    private SqlSessionFactory sqlSessionFactory;

    /** 业务库的 JdbcTemplate 在测试内自建：正式代码里业务访问统一走 MyBatis-Plus。 */
    private JdbcTemplate businessJdbc() {
        return new JdbcTemplate(businessDataSource);
    }

    /**
     * 取最内层原因的消息。
     *
     * <p>MySQL 与 PostgreSQL 的“权限不足”SQLState 分别是 42000 / 42501，
     * Spring 会统一翻译成 BadSqlGrammarException，顶层消息只有 “bad SQL grammar”，
     * 真正原因（command denied / permission denied）在最内层 cause 上。</p>
     */
    private static String rootMessage(Throwable throwable) {
        return Throwables.rootMessage(throwable);
    }

    @Test
    @DisplayName("两个数据源分别连到正确的数据库产品与端口")
    void dataSourcesPointToExpectedTargets() throws SQLException {
        try (Connection business = businessDataSource.getConnection();
             Connection vector = vectorDataSource.getConnection()) {

            assertThat(business.getMetaData().getDatabaseProductName()).isEqualTo("MySQL");
            assertThat(vector.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");

            // 端口不能串：容器版 MySQL 是 3307，PG 是 5433
            assertThat(business.getMetaData().getURL()).contains(":3307/").contains("lab_fault");
            assertThat(vector.getMetaData().getURL()).contains(":5433/").contains("lab_vector");

            assertThat(business.isValid(3)).isTrue();
            assertThat(vector.isValid(3)).isTrue();
        }
    }

    @Test
    @DisplayName("MySQL：版本 8.4、运行账号 lab_app、会话时区 +08、库字符集 utf8mb4")
    void mysqlVersionAccountAndSession() {
        JdbcTemplate jdbc = businessJdbc();

        String version = jdbc.queryForObject("SELECT VERSION()", String.class);
        assertThat(version).startsWith("8.4.");

        String user = jdbc.queryForObject("SELECT SUBSTRING_INDEX(CURRENT_USER(), '@', 1)", String.class);
        assertThat(user).isEqualTo("lab_app");

        // 应用账号不应该是 root，也不应该是迁移账号
        assertThat(user).isNotEqualTo("root").isNotEqualTo("lab_migrate");

        String offset = jdbc.queryForObject("SELECT TIMEDIFF(NOW(), UTC_TIMESTAMP())", String.class);
        assertThat(offset).isEqualTo("08:00:00");

        String charset = jdbc.queryForObject("SELECT @@character_set_database", String.class);
        assertThat(charset).isEqualTo("utf8mb4");

        Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
        assertThat(one).isEqualTo(1);
    }

    @Test
    @DisplayName("MySQL：lab_app 没有 DDL 权限，建表必须失败")
    void mysqlAppAccountCannotCreateTable() {
        JdbcTemplate jdbc = businessJdbc();
        String table = "t_permission_probe";

        assertThatThrownBy(() -> jdbc.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY)"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(t -> assertThat(rootMessage(t)).containsIgnoringCase("denied"));

        // 确认表确实没被创建
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                Integer.class, table);
        assertThat(exists).isZero();
    }

    @Test
    @DisplayName("PG：版本 16、pgvector 扩展 1.0.0、向量距离运算可用")
    void postgresVersionAndPgvector() {
        String version = vectorJdbcTemplate.queryForObject("SHOW server_version", String.class);
        assertThat(version).startsWith("16.");

        String user = vectorJdbcTemplate.queryForObject("SELECT current_user", String.class);
        assertThat(user).isEqualTo("lab_app");

        String extVersion = vectorJdbcTemplate.queryForObject(
                "SELECT extversion FROM pg_extension WHERE extname = 'vector'", String.class);
        assertThat(extVersion).isEqualTo("1.0.0");

        // 真正的能力验证：余弦/欧氏距离运算符在 SQL 层可用
        Double distance = vectorJdbcTemplate.queryForObject(
                "SELECT '[1,2,3]'::vector <-> '[1,2,4]'::vector", Double.class);
        assertThat(distance).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("PG：lab_app 无建表权限，且不是超级用户")
    void postgresAppAccountIsLeastPrivileged() {
        Boolean isSuper = vectorJdbcTemplate.queryForObject(
                "SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class);
        assertThat(isSuper).isFalse();

        assertThatThrownBy(() -> vectorJdbcTemplate.execute("CREATE TABLE t_permission_probe (id int)"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(t -> assertThat(rootMessage(t)).containsIgnoringCase("permission denied"));
    }

    @Test
    @DisplayName("MyBatis-Plus 只绑定业务库，不会误连向量库")
    void mybatisPlusIsBoundToBusinessDataSource() {
        DataSource bound = sqlSessionFactory.getConfiguration().getEnvironment().getDataSource();
        assertThat(bound).isSameAs(businessDataSource);

        try (Connection c = bound.getConnection()) {
            assertThat(c.getMetaData().getDatabaseProductName()).isEqualTo("MySQL");
        }
        catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("Hikari 连接池参数按 application.yml 生效")
    void hikariPoolsAreConfigured() {
        HikariDataSource business = (HikariDataSource) businessDataSource;
        HikariDataSource vector = (HikariDataSource) vectorDataSource;

        assertThat(business.getPoolName()).isEqualTo("business-pool");
        assertThat(business.getMaximumPoolSize()).isEqualTo(10);
        assertThat(vector.getPoolName()).isEqualTo("vector-pool");
        assertThat(vector.getMaximumPoolSize()).isEqualTo(6);

        // 连接池可用性：从池中取连接再归还，不抛异常即通过
        try (Connection c = business.getConnection()) {
            assertThat(c.isValid(3)).isTrue();
        }
        catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
