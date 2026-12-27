package com.gzu.labfault.config;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 健康检查口径：只反映业务运行时的可用性，不反映迁移账号的运行时状态。
 *
 * <p>背景：Spring Boot 的 {@code DataSourceHealthContributorAutoConfiguration} 会把容器里
 * <b>所有</b> DataSource 塞进一个名为 {@code db} 的复合指标。我们接入 Flyway 后多了
 * {@code businessMigrateDataSource} 与 {@code vectorMigrateDataSource}，如果沿用自动配置，
 * 迁移账号的连接池一旦空闲回收或短暂不可用，整个 {@code /actuator/health} 就会变成 DOWN，
 * 而这个账号的职责只是应用启动阶段执行 DDL，与业务能否对外服务无关。</p>
 *
 * <p>因此这里用同名 Bean {@code dbHealthContributor} 覆盖自动配置（自动配置带
 * {@code @ConditionalOnMissingBean(name = "dbHealthContributor")}，会让位给本类），
 * 只保留 {@code business} 与 {@code vector} 两个业务数据源。迁移数据源不做任何改动：
 * 该建 Bean 还是建，Flyway 照常用它连接、照常因迁移失败而阻止启动。</p>
 *
 * <p>另外刻意不给健康结果写 detail：{@code /actuator/health} 在
 * {@code show-details=always}（local profile）下会把 details 原样返回，异常文本里常带
 * JDBC URL、账号名、SQL 片段，属于不该出现在健康响应里的信息。这里只返回 UP/DOWN。</p>
 */
@Configuration(proxyBeanMethods = false)
public class HealthConfig {

    @Bean(name = "dbHealthContributor")
    public HealthContributor dbHealthContributor(
            @Qualifier("businessDataSource") DataSource businessDataSource,
            @Qualifier("vectorDataSource") DataSource vectorDataSource) {

        Map<String, HealthContributor> components = new LinkedHashMap<>();
        components.put("business", probe(businessDataSource));
        components.put("vector", probe(vectorDataSource));

        return CompositeHealthContributor.fromMap(components);
    }

    /**
     * 只做"能不能取到一条可用连接"的判断，不输出任何连接信息。
     */
    private static HealthIndicator probe(DataSource dataSource) {
        return () -> {
            try (Connection connection = dataSource.getConnection()) {
                return connection.isValid(2) ? Health.up().build() : Health.down().build();
            }
            catch (Exception ex) {
                // 故意不写 ex 的消息：健康端点会把 detail 直接吐给调用方
                return Health.down().build();
            }
        };
    }
}
