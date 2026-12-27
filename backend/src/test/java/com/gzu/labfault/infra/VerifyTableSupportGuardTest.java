package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 工作包 6.5：临时表删除保护的白名单校验与失败关闭。
 *
 * <p>全部使用受控替身：库名由 Lambda 提供、DROP 由一个只做记录的 {@code DropExecutor} 承担。
 * 因此这里不连数据库、不碰任何真实表，却能证明“拒绝路径下一次 DROP 都没有发出”。</p>
 *
 * <p>覆盖 {@code 6.5.2} 的十个场景中的九个；第十个（正式业务表存在时保持不动）由
 * {@link VerifyTableSupportDropIT} 在真实数据库上用临时表验证。</p>
 */
class VerifyTableSupportGuardTest {

    private final List<String> dropped = new ArrayList<>();

    private final VerifyTableSupport.DropExecutor recorder = dropped::add;

    private void assertDropped(String tableName, String database) {
        VerifyTableSupport.dropTable(tableName, () -> database, recorder);
        assertThat(dropped).containsExactly(tableName);
    }

    private void assertRejected(String tableName, String database, String expectedMessagePart) {
        assertThatThrownBy(() -> VerifyTableSupport.dropTable(tableName, () -> database, recorder))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(expectedMessagePart);
        assertThat(dropped).as("被拒绝时不得发出任何 DROP").isEmpty();
    }

    @ParameterizedTest(name = "[{index}] lab_fault + {0} → 允许删除")
    @ValueSource(strings = {"t_it_device", "t_it_order", "t_it_verify_device"})
    @DisplayName("lab_fault 中的 t_it_ 表允许删除")
    void allowsPrefixedTableInLabFault(String tableName) {
        assertDropped(tableName, VerifyTableSupport.EXPECTED_DATABASE);
    }

    @Test
    @DisplayName("本工具自己的验证表名同样满足白名单，且 DROP 只发出一次")
    void allowsOwnVerifyTable() {
        assertDropped(VerifyTableSupport.TABLE, VerifyTableSupport.EXPECTED_DATABASE);
        assertThat(VerifyTableSupport.TABLE).startsWith(VerifyTableSupport.TEST_TABLE_PREFIX);
    }

    @ParameterizedTest(name = "[{index}] lab_fault + {0} → 拒绝")
    @ValueSource(strings = {"device", "lab_fault_device", "t_device", "verify_device", "t_it", "IT_t_it_device"})
    @DisplayName("缺少 t_it_ 前缀的表名一律拒绝")
    void rejectsTableWithoutPrefix(String tableName) {
        assertRejected(tableName, VerifyTableSupport.EXPECTED_DATABASE, VerifyTableSupport.TEST_TABLE_PREFIX);
    }

    @ParameterizedTest(name = "[{index}] {0} + t_it_device → 拒绝")
    @ValueSource(strings = {"lab_it_flyway", "lab_vector", "lab_fault_copy", "lab_fault ", "LAB_FAULT"})
    @DisplayName("不是 lab_fault 的数据库一律拒绝，名字相近也不行")
    void rejectsTableInOtherDatabase(String database) {
        assertRejected("t_it_device", database, VerifyTableSupport.EXPECTED_DATABASE);
    }

    @Test
    @DisplayName("表名为 null 时拒绝，且不发出 DROP")
    void rejectsNullTableName() {
        assertRejected(null, VerifyTableSupport.EXPECTED_DATABASE, "null");
    }

    @Test
    @DisplayName("表名为空串时拒绝，且不发出 DROP")
    void rejectsEmptyTableName() {
        assertRejected("", VerifyTableSupport.EXPECTED_DATABASE, "为空");
    }

    @Test
    @DisplayName("表名首尾有空白时拒绝，不做自动 trim 放过")
    void rejectsPaddedTableName() {
        assertRejected("  t_it_device", VerifyTableSupport.EXPECTED_DATABASE, "空白");
    }

    @ParameterizedTest(name = "[{index}] {0} → 拒绝")
    @ValueSource(strings = {
            "t_it_device; DROP TABLE lab_fault.t_device",
            "t_it_device`",
            "t_it_device t_device",
            "t_it_device'--",
            "t_it_device\\",
            "t_it_设备"
    })
    @DisplayName("含 SQL 特殊字符的表名一律拒绝，不允许拼进 SQL")
    void rejectsUnsafeIdentifier(String tableName) {
        assertRejected(tableName, VerifyTableSupport.EXPECTED_DATABASE, "字母、数字、下划线");
    }

    @Test
    @DisplayName("表名超过 MySQL 标识符上限时拒绝")
    void rejectsTooLongIdentifier() {
        String tableName = VerifyTableSupport.TEST_TABLE_PREFIX + "a".repeat(60);
        assertThat(tableName).hasSize(65);
        assertRejected(tableName, VerifyTableSupport.EXPECTED_DATABASE, "64");
    }

    @Test
    @DisplayName("当前库名查询不到（null）时拒绝：拿不到库名就不删")
    void rejectsNullDatabaseResult() {
        assertRejected("t_it_device", null, VerifyTableSupport.EXPECTED_DATABASE);
    }

    @Test
    @DisplayName("当前库名查询抛异常时失败关闭：抛 IllegalStateException 且不发出 DROP")
    void failsClosedWhenDatabaseLookupThrows() {
        assertThatThrownBy(() -> VerifyTableSupport.dropTable("t_it_device", () -> {
            throw new IllegalStateException("HikariPool-verify has been closed");
        }, recorder))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法确认当前数据库");
        assertThat(dropped).as("库名查不出来时不得发出任何 DROP").isEmpty();
    }

    @Test
    @DisplayName("非白名单表存在也不删：整表名不在白名单里，DROP 一次都不发")
    void neverDropsWhenTableIsNotWhitelisted() {
        // 对应“正式业务表存在时执行测试清理，正式表保持不变”：
        // 拒绝发生在拼装 SQL 之前，正式表连被引用的机会都没有。
        for (String formalTable : new String[] {"device", "device_order", "lab_fault_device"}) {
            assertThatThrownBy(() -> VerifyTableSupport.dropTable(formalTable, () -> VerifyTableSupport.EXPECTED_DATABASE, recorder))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("t_it_");
        }
        assertThat(dropped).isEmpty();
    }

    @Test
    @DisplayName("校验函数本身：合法返回 null，非法返回具体原因")
    void validateDropTargetReturnsReasonOnlyWhenRejected() {
        assertThat(VerifyTableSupport.validateDropTarget("t_it_device", "lab_fault")).isNull();
        assertThat(VerifyTableSupport.validateDropTarget("device", "lab_fault")).isNotNull();
        assertThat(VerifyTableSupport.validateDropTarget("t_it_device", "lab_it_flyway")).isNotNull();
    }
}
