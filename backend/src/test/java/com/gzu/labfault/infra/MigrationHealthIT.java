package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.HealthContributors;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 工作包 6.4.10：健康检查口径。
 *
 * <p>要证明三件事：</p>
 * <ol>
 *   <li>容器里仍然是四个 DataSource、两个 Flyway，迁移能力没有被削弱</li>
 *   <li>{@code db} 健康指标只包含两个业务数据源，迁移池不在其中</li>
 *   <li>健康结果不带连接地址、账号、异常文本；迁移池不可用时业务健康仍是 UP，
 *       业务池不可用时对应组件必须变 DOWN</li>
 * </ol>
 */
@SpringBootTest
@DisplayName("6.4.10 健康检查")
class MigrationHealthIT {

    @Autowired
    private ApplicationContext context;

    @Autowired
    @Qualifier("dbHealthContributor")
    private HealthContributor dbHealthContributor;

    @Test
    @DisplayName("四个数据源与两个 Flyway 实例仍然都在容器里")
    void allDataSourcesAndFlywayInstancesRemain() {
        String[] dataSources = context.getBeanNamesForType(DataSource.class);
        assertThat(dataSources).hasSize(4)
                .contains("businessDataSource", "vectorDataSource",
                        "businessMigrateDataSource", "vectorMigrateDataSource");

        assertThat(context.containsBean("businessFlyway")).isTrue();
        assertThat(context.containsBean("vectorFlyway")).isTrue();
    }

    @Test
    @DisplayName("db 健康指标只覆盖 business 与 vector 两个业务数据源")
    void dbHealthCoversBusinessDataSourcesOnly() {
        Map<String, HealthContributor> components = components();

        assertThat(components.keySet()).containsExactly("business", "vector");
        assertThat(components).doesNotContainKeys("businessMigrate", "vectorMigrate");
    }

    @Test
    @DisplayName("健康结果只返回 UP/DOWN，不带连接地址、账号或异常文本")
    void healthDetailsCarryNoSensitiveInfo() {
        for (Map.Entry<String, HealthContributor> entry : components().entrySet()) {
            Health health = ((HealthIndicator) entry.getValue()).health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            // 关键断言：没有任何 detail，自然不会有 jdbc url / 用户名 / 异常堆栈
            assertThat(health.getDetails()).isEmpty();
        }
    }

    /**
     * 迁移池关闭（等价于"迁移账号运行时不可用"）不应把业务健康拉下水。
     *
     * <p>关闭 Hikari 池后本上下文不可再用，用 {@code @DirtiesContext} 让后续测试重建。</p>
     */
    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    @DisplayName("迁移连接池不可用时，业务健康仍为 UP")
    void migratePoolOutageDoesNotAffectBusinessHealth() {
        HikariDataSource migratePool = context.getBean("vectorMigrateDataSource", HikariDataSource.class);
        migratePool.close();
        assertThat(migratePool.isClosed()).isTrue();

        for (Map.Entry<String, HealthContributor> entry : components().entrySet()) {
            Health health = ((HealthIndicator) entry.getValue()).health();
            assertThat(health.getStatus())
                    .as("数据源 %s 的健康状态", entry.getKey())
                    .isEqualTo(Status.UP);
        }
    }

    /**
     * 业务池关闭（等价于"业务库真的连不上"）：对应组件必须变 DOWN，且仍然不带任何详情。
     *
     * <p>与上一个用例互补：正常时不能误报 DOWN，故障时不能误报 UP。</p>
     *
     * <p>关闭 Hikari 池后本上下文不可再用，同样用 {@code @DirtiesContext} 让后续测试重建。</p>
     */
    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    @DisplayName("业务数据源不可用时，对应组件变 DOWN 且不带任何异常详情")
    void businessOutageTurnsDownWithoutLeakingDetails() {
        HikariDataSource businessPool = context.getBean("businessDataSource", HikariDataSource.class);
        businessPool.close();
        assertThat(businessPool.isClosed()).isTrue();

        Health health = ((HealthIndicator) components().get("business")).health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        // DOWN 时同样不能带 jdbc url / 账号 / 异常文本
        assertThat(health.getDetails()).isEmpty();
    }

    private Map<String, HealthContributor> components() {
        Map<String, HealthContributor> components = new LinkedHashMap<>();
        for (HealthContributors.Entry entry : (CompositeHealthContributor) dbHealthContributor) {
            components.put(entry.name(), entry.contributor());
        }
        return components;
    }
}
