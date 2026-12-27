package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 工作包 6 整体审查 P1：测试环境身份校验的单元测试。
 *
 * <p>这些规则决定“测试会不会去清空一个不该清空的库 / 删掉一个不该删的 schema”，
 * 因此必须逐条钉死，不能只在集成测试里间接依赖。</p>
 */
@DisplayName("测试环境身份校验")
class TestDatabaseGuardTest {

    // ------------------------------------------------------------------
    // MySQL 测试库
    // ------------------------------------------------------------------

    @Test
    @DisplayName("合法测试库通过：lab_it_flyway 与 lab_fault 不同")
    void acceptsIsolatedTestDatabase() {
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_it_flyway", "lab_fault")).isNull();
    }

    @Test
    @DisplayName("测试库等于业务库时拒绝，大小写不同也拒绝")
    void rejectsTestDatabaseEqualToBusinessDatabase() {
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_fault", "lab_fault"))
                .contains("不得与业务库同名");
        assertThat(TestDatabaseGuard.testDatabaseViolation("LAB_FAULT", "lab_fault"))
                .contains("不得与业务库同名");
    }

    @ParameterizedTest(name = "[{index}] {0} → 拒绝")
    @ValueSource(strings = {"lab_vector", "lab", "it_flyway", "test1", "lab_it"})
    @DisplayName("没有 lab_it_ 前缀的库名一律拒绝")
    void rejectsDatabaseWithoutTestPrefix(String database) {
        assertThat(TestDatabaseGuard.testDatabaseViolation(database, "lab_fault"))
                .contains("lab_it_");
    }

    @Test
    @DisplayName("前缀大小写不敏感：Lab_It_Flyway 视为合法测试库")
    void acceptsMixedCasePrefix() {
        assertThat(TestDatabaseGuard.testDatabaseViolation("Lab_It_Flyway", "lab_fault")).isNull();
    }

    @Test
    @DisplayName("空值与 null 拒绝")
    void rejectsEmptyTestDatabase() {
        assertThat(TestDatabaseGuard.testDatabaseViolation(null, "lab_fault")).contains("未配置");
        assertThat(TestDatabaseGuard.testDatabaseViolation("", "lab_fault")).contains("未配置");
        assertThat(TestDatabaseGuard.testDatabaseViolation("   ", "lab_fault")).contains("未配置");
    }

    @Test
    @DisplayName("业务库名缺失时拒绝：证明不了隔离就不能清库")
    void rejectsWhenBusinessDatabaseUnknown() {
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_it_flyway", null))
                .contains("无法确认业务库名");
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_it_flyway", "  "))
                .contains("无法确认业务库名");
    }

    @ParameterizedTest(name = "[{index}] {0} → 拒绝")
    @ValueSource(strings = {"lab_it_flyway;", "lab-it-flyway", "lab it flyway", "lab_it_flyway`", "lab_it_flyway'"})
    @DisplayName("含 SQL 特殊字符的库名拒绝")
    void rejectsUnsafeDatabaseName(String database) {
        assertThat(TestDatabaseGuard.testDatabaseViolation(database, "lab_fault"))
                .contains("字母、数字、下划线");
    }

    @Test
    @DisplayName("库名首尾有空白时拒绝，不做自动 trim 放过")
    void rejectsPaddedDatabaseName() {
        assertThat(TestDatabaseGuard.testDatabaseViolation(" lab_it_flyway", "lab_fault"))
                .contains("空白");
    }

    @Test
    @DisplayName("库名超过 64 字符拒绝")
    void rejectsTooLongDatabaseName() {
        String name = "lab_it_" + "a".repeat(60);
        assertThat(name).hasSize(67);
        assertThat(TestDatabaseGuard.testDatabaseViolation(name, "lab_fault"))
                .contains("64");
    }

    @Test
    @DisplayName("表名合法通过，非法拒绝")
    void validatesTableName() {
        assertThat(TestDatabaseGuard.mysqlTableViolation("t_it_probe")).isNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation("flyway_it_history")).isNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation("t_it_probe`")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation("t_it probe")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation("")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation(null)).isNotNull();
    }

    @Test
    @DisplayName("表名首尾带空白时拒绝，不做自动 trim 放过")
    void rejectsPaddedTableName() {
        assertThat(TestDatabaseGuard.mysqlTableViolation(" t_it_probe"))
                .contains("只允许字母、数字、下划线");
        assertThat(TestDatabaseGuard.mysqlTableViolation("t_it_probe "))
                .contains("只允许字母、数字、下划线");
        assertThat(TestDatabaseGuard.mysqlTableViolation("t_it_probe\t")).isNotNull();
    }

    @Test
    @DisplayName("MySQL 账号名合法通过，非法拒绝")
    void validatesMysqlAccount() {
        assertThat(TestDatabaseGuard.mysqlAccountViolation("lab_migrate")).isNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("lab_migrate'@'%")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("lab-migrate")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("a".repeat(33))).isNotNull();
    }

    @Test
    @DisplayName("MySQL 账号名空值与长度边界：null/空串/纯空白拒绝，32 字符通过、33 字符拒绝")
    void validatesMysqlAccountBoundaries() {
        assertThat(TestDatabaseGuard.mysqlAccountViolation(null)).isNotNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("   ")).isNotNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("a".repeat(32))).isNull();
        assertThat(TestDatabaseGuard.mysqlAccountViolation("a".repeat(33))).isNotNull();
    }

    @Test
    @DisplayName("业务库名首尾带空白时拒绝，不做自动 strip 放过")
    void rejectsPaddedBusinessDatabase() {
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_it_flyway", " lab_fault "))
                .contains("业务库名首尾含空白");
        assertThat(TestDatabaseGuard.testDatabaseViolation("lab_it_flyway", "lab_fault "))
                .contains("业务库名首尾含空白");
    }

    @Test
    @DisplayName("边界长度：表名 64 字符通过、65 字符拒绝")
    void validatesTableNameLengthBoundary() {
        assertThat(TestDatabaseGuard.mysqlTableViolation("t".repeat(64))).isNull();
        assertThat(TestDatabaseGuard.mysqlTableViolation("t".repeat(65))).contains("64");
    }

    // ------------------------------------------------------------------
    // PostgreSQL
    // ------------------------------------------------------------------

    @ParameterizedTest(name = "[{index}] {0} → 通过")
    @ValueSource(strings = {"lab_vector_migrate", "lab_app", "it_fw_scope_abcd1234", "_internal"})
    @DisplayName("合法 PostgreSQL 标识符通过")
    void acceptsPgIdentifier(String identifier) {
        assertThat(TestDatabaseGuard.pgIdentifierViolation(identifier, "标识符")).isNull();
    }

    @ParameterizedTest(name = "[{index}] {0} → 拒绝")
    @ValueSource(strings = {"Lab_App", "lab-app", "lab app", "1lab", "lab;drop", "lab\"x", ""})
    @DisplayName("大写、连字符、空格、数字开头、注入字符一律拒绝")
    void rejectsPgIdentifier(String identifier) {
        assertThat(TestDatabaseGuard.pgIdentifierViolation(identifier, "标识符")).isNotNull();
    }

    @Test
    @DisplayName("PostgreSQL 标识符首尾带空白时按空白拒绝，不做自动 strip 放过")
    void rejectsPaddedPgIdentifier() {
        assertThat(TestDatabaseGuard.pgIdentifierViolation(" lab", "标识符"))
                .contains("首尾含空白字符");
        assertThat(TestDatabaseGuard.pgIdentifierViolation("lab ", "标识符"))
                .contains("首尾含空白字符");
        assertThat(TestDatabaseGuard.pgIdentifierViolation("\tlab", "标识符"))
                .contains("首尾含空白字符");
    }

    @Test
    @DisplayName("PostgreSQL 标识符 null 直接拒绝")
    void rejectsNullPgIdentifier() {
        assertThat(TestDatabaseGuard.pgIdentifierViolation(null, "标识符")).contains("为空");
    }

    @Test
    @DisplayName("PostgreSQL 标识符超过 63 字符拒绝")
    void rejectsTooLongPgIdentifier() {
        assertThat(TestDatabaseGuard.pgIdentifierViolation("a".repeat(64), "标识符"))
                .contains("63");
    }

    @Test
    @DisplayName("边界长度：PostgreSQL 标识符 63 字符通过、64 字符拒绝")
    void validatesPgIdentifierLengthBoundary() {
        assertThat(TestDatabaseGuard.pgIdentifierViolation("a".repeat(63), "标识符")).isNull();
        assertThat(TestDatabaseGuard.pgIdentifierViolation("a".repeat(64), "标识符")).isNotNull();
    }

    @Test
    @DisplayName("null 后缀与 null schema 名：生成名仍合法，校验直接拒绝")
    void handlesNullSuffixAndNullSchema() {
        assertThat(TestDatabaseGuard.tempSchemaViolation(null)).isNotNull();
        String schema = TestDatabaseGuard.newTempSchemaName(null);
        assertThat(schema).startsWith("it_fw_tmp_");
        assertThat(TestDatabaseGuard.tempSchemaViolation(schema)).isNull();
    }

    @Test
    @DisplayName("临时 schema 名必须带 it_fw_ 前缀")
    void validatesTempSchema() {
        assertThat(TestDatabaseGuard.tempSchemaViolation("it_fw_scope_1234abcd")).isNull();
        assertThat(TestDatabaseGuard.tempSchemaViolation("scope_1234abcd")).contains("it_fw_");
        assertThat(TestDatabaseGuard.tempSchemaViolation("it_fw_Scope")).isNotNull();
    }

    @Test
    @DisplayName("生成的临时 schema 名合法、每次不同、长度不超限")
    void generatedTempSchemaNameIsValidAndUnique() {
        String first = TestDatabaseGuard.newTempSchemaName("scope");
        String second = TestDatabaseGuard.newTempSchemaName("scope");

        assertThat(first).isNotEqualTo(second);
        assertThat(TestDatabaseGuard.tempSchemaViolation(first)).isNull();
        assertThat(TestDatabaseGuard.tempSchemaViolation(second)).isNull();
        assertThat(first.length()).isLessThanOrEqualTo(56);
        assertThat(first).startsWith("it_fw_scope_");
    }

    @Test
    @DisplayName("临时 schema 名 56 字符通过、57 字符拒绝")
    void validatesTempSchemaLengthBoundary() {
        String allowed = "it_fw_" + "a".repeat(50);
        assertThat(allowed).hasSize(56);
        assertThat(TestDatabaseGuard.tempSchemaViolation(allowed)).isNull();

        String rejected = "it_fw_" + "a".repeat(51);
        assertThat(rejected).hasSize(57);
        assertThat(TestDatabaseGuard.tempSchemaViolation(rejected)).contains("56");
    }

    @Test
    @DisplayName("后缀超过 20 字符时被截断，生成名仍合法且不超长")
    void truncatesOverlongSuffix() {
        String schema = TestDatabaseGuard.newTempSchemaName("a".repeat(30));
        assertThat(schema).startsWith("it_fw_" + "a".repeat(20) + "_");
        assertThat(schema).hasSize(35);
        assertThat(TestDatabaseGuard.tempSchemaViolation(schema)).isNull();
    }

    @Test
    @DisplayName("后缀里的非法字符被清掉，不会污染 schema 名")
    void sanitizesSuffix() {
        String schema = TestDatabaseGuard.newTempSchemaName("Scope-DROP;TABLE");
        assertThat(TestDatabaseGuard.tempSchemaViolation(schema)).isNull();
        assertThat(schema).doesNotContain("-").doesNotContain(";");
    }

    @ParameterizedTest(name = "[{index}] {0} + {1} → {2}")
    @CsvSource({
            "lab_it_flyway, lab_fault, true",
            "lab_it_flyway, lab_it_flyway, false",
            "lab_it_flyway, LAB_IT_FLYWAY, false",
            "lab_fault, lab_fault, false",
            "lab_it_a, lab_fault, true"
    })
    @DisplayName("隔离判定矩阵")
    void isolationMatrix(String itDatabase, String businessDatabase, boolean accepted) {
        boolean ok = TestDatabaseGuard.testDatabaseViolation(itDatabase, businessDatabase) == null;
        assertThat(ok).isEqualTo(accepted);
    }
}
