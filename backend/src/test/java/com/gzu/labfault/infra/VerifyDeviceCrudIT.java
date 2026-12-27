package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.gzu.labfault.entity.VerifyDevice;
import com.gzu.labfault.service.VerifyDeviceService;

/**
 * 工作包 5：临时验证表的完整 CRUD 与事务验证（需要四个容器在线）。
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test VerifyDeviceCrudIT}</p>
 *
 * <p>表由迁移账号 {@code lab_migrate} 创建、由运行账号 {@code lab_app} 增删改查，
 * 这正好验证了两套账号的权限边界在真实数据上成立。
 * 测试结束后删表，不留下任何业务表。</p>
 */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class VerifyDeviceCrudIT {

    @Autowired
    private VerifyDeviceService service;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource businessDataSource;

    @BeforeAll
    static void createTable() {
        VerifyTableSupport.createTable();
    }

    @AfterAll
    static void dropTable() {
        VerifyTableSupport.dropTable();
        VerifyTableSupport.close();
    }

    @Test
    @Order(1)
    @DisplayName("建表后表存在，且运行账号能读（说明授权对新表自动生效）")
    void tableExistsAndIsReadableByAppAccount() {
        Integer exists = new JdbcTemplate(businessDataSource).queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                Integer.class, VerifyTableSupport.TABLE);
        assertThat(exists).isEqualTo(1);
    }

    @Test
    @Order(2)
    @DisplayName("新增：雪花主键生成、时间戳写入、回读一致")
    void createAndRead() {
        String code = "IT-CREATE-" + System.nanoTime();
        VerifyDevice created = service.create(code, "高速离心机", "NORMAL");

        assertThat(created.getId()).isNotNull();
        assertThat(created.getCreatedAt()).isNotNull();

        Optional<VerifyDevice> loaded = service.findById(created.getId());
        assertThat(loaded).isPresent();
        assertThat(loaded.get().getDeviceCode()).isEqualTo(code);
        assertThat(loaded.get().getDeviceName()).isEqualTo("高速离心机");
        assertThat(loaded.get().getStatus()).isEqualTo("NORMAL");

        assertThat(service.findByCode(code)).isPresent();
    }

    @Test
    @Order(3)
    @DisplayName("查询：按状态条件查询返回匹配集合")
    void queryByCondition() {
        String code = "IT-QUERY-" + System.nanoTime();
        VerifyDevice created = service.create(code, "示波器", "FAULT");

        List<VerifyDevice> faults = service.listByStatus("FAULT");
        assertThat(faults).extracting(VerifyDevice::getDeviceCode).contains(code);
        assertThat(faults).allMatch(d -> "FAULT".equals(d.getStatus()));

        // 清理，避免影响后续计数断言
        service.delete(created.getId());
    }

    @Test
    @Order(4)
    @DisplayName("修改：更新的字段生效，未更新字段不被覆盖")
    void updateStatus() {
        String code = "IT-UPDATE-" + System.nanoTime();
        VerifyDevice created = service.create(code, "恒温培养箱", "NORMAL");

        int rows = service.updateStatus(created.getId(), "REPAIRING");
        assertThat(rows).isEqualTo(1);

        VerifyDevice reloaded = service.findById(created.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo("REPAIRING");
        // 名称没在更新对象里传，必须保持原值（updateById 只更新非 null 字段）
        assertThat(reloaded.getDeviceName()).isEqualTo("恒温培养箱");
        assertThat(reloaded.getCreatedAt()).isEqualTo(created.getCreatedAt());
        assertThat(reloaded.getUpdatedAt()).isAfterOrEqualTo(created.getUpdatedAt());

        // 更新不存在的记录应返回 0 而不是抛异常
        assertThat(service.updateStatus(-1L, "NORMAL")).isZero();

        service.delete(created.getId());
    }

    @Test
    @Order(5)
    @DisplayName("删除：记录消失，重复删除返回 0")
    void delete() {
        String code = "IT-DELETE-" + System.nanoTime();
        VerifyDevice created = service.create(code, "电子天平", "NORMAL");

        assertThat(service.delete(created.getId())).isEqualTo(1);
        assertThat(service.findById(created.getId())).isEmpty();
        assertThat(service.delete(created.getId())).isZero();
    }

    @Test
    @Order(6)
    @DisplayName("事务：异常时业务库写入真正回滚（证明事务管理器绑定的是 MySQL）")
    void transactionRollsBackOnError() {
        String code = "IT-TX-" + System.nanoTime();
        TransactionTemplate template = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> template.execute(status -> {
            service.create(code, "回滚测试设备", "NORMAL");
            throw new IllegalStateException("模拟业务异常，必须触发回滚");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(service.findByCode(code))
                .as("异常后记录不应留存，否则说明事务管理器没绑定业务库")
                .isEmpty();
    }
}
