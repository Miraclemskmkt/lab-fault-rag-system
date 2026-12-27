package com.gzu.labfault.config;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * 两套 Flyway 实例的显式装配。
 *
 * <p><b>为什么不用自动配置：</b>Spring Boot 4 的 Flyway 自动配置在独立模块
 * {@code spring-boot-flyway} 中，本项目没有引入，依赖树里也不存在，所以容器里没有
 * {@code FlywayAutoConfiguration}。这正好避免它只认 {@code @Primary} 的业务数据源、
 * 替我们建一个“用 lab_app 跑 DDL”的错误实例。</p>
 *
 * <p><b>为什么两个实例：</b>MySQL 与 PostgreSQL 各自拥有独立的迁移账号、迁移脚本目录和
 * 历史表，是两个互不相关的迁移单元。Flyway 不提供跨库分布式事务，一个成功一个失败是
 * 允许出现且必须能被识别的状态——下次启动时各自按自己的历史表继续，不做跨库补偿。</p>
 *
 * <p><b>执行时机：</b>两个 Flyway Bean 都用 {@code initMethod = "migrate"}，属于单例
 * 初始化阶段，发生在 Spring 容器 refresh 期间；而内嵌 Web 服务器是在 refresh 的最后一步
 * 才绑定端口。因此迁移一定在应用对外提供 HTTP 服务之前完成。任一实例抛异常都会导致
 * Bean 创建失败，进而使整个应用启动失败，不会出现“带着半迁移状态对外服务”的情况。</p>
 *
 * <p><b>给后续业务代码的约定：</b>不要在 {@code @PostConstruct}、构造函数或
 * {@code InitializingBean} 里查询业务表。那时 Flyway 可能尚未执行完，查询会因表不存在而失败。
 * 需要预热数据请用 {@code ApplicationRunner} 或 {@code ApplicationReadyEvent}。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(FlywayProperties.class)
public class FlywayConfig {

    private static final Logger log = LoggerFactory.getLogger(FlywayConfig.class);

    /**
     * MySQL 业务库迁移。使用 lab_migrate，不是 lab_app。
     */
    @Bean(name = "businessFlyway", initMethod = "migrate")
    @ConditionalOnProperty(prefix = "app.flyway", name = "enabled", havingValue = "true", matchIfMissing = true)
    public Flyway businessFlyway(@Qualifier("businessMigrateDataSource") DataSource migrateDataSource,
                                 FlywayProperties properties) {
        log.info("初始化 Flyway[mysql]：locations={}, table={}, baselineOnMigrate={}",
                properties.getMysql().getLocations(), properties.getMysql().getTable(),
                properties.getMysql().isBaselineOnMigrate());
        return build(migrateDataSource, properties.getMysql());
    }

    /**
     * PostgreSQL 向量库迁移。使用 lab_vector_migrate，仅对 labfault 有 DDL 权限。
     *
     * <p>显式声明 {@code @DependsOn} 不需要：两个实例互不依赖，日志顺序按声明顺序即可。</p>
     */
    @Bean(name = "vectorFlyway", initMethod = "migrate")
    @ConditionalOnProperty(prefix = "app.flyway", name = "enabled", havingValue = "true", matchIfMissing = true)
    public Flyway vectorFlyway(@Qualifier("vectorMigrateDataSource") DataSource migrateDataSource,
                               FlywayProperties properties) {
        log.info("初始化 Flyway[postgresql]：locations={}, table={}, defaultSchema={}, schemas={}",
                properties.getPostgresql().getLocations(), properties.getPostgresql().getTable(),
                properties.getPostgresql().getDefaultSchema(), properties.getPostgresql().getSchemas());
        return build(migrateDataSource, properties.getPostgresql());
    }

    private Flyway build(DataSource migrateDataSource, FlywayProperties.Target target) {
        var configuration = Flyway.configure()
                .dataSource(migrateDataSource)
                .table(target.getTable())
                // 绝不允许自动 baseline：库里有结构却没有历史表时，宁可直接失败让人来看
                .baselineOnMigrate(target.isBaselineOnMigrate())
                // 禁掉 clean，避免任何代码路径把业务库清空
                .cleanDisabled(true)
                // 目录写错要立刻报错，而不是静默“没有迁移”
                .failOnMissingLocations(true)
                .validateOnMigrate(true);

        if (StringUtils.hasText(target.getLocations())) {
            configuration.locations(target.getLocations());
        }
        if (StringUtils.hasText(target.getDefaultSchema())) {
            configuration.defaultSchema(target.getDefaultSchema());
        }
        if (StringUtils.hasText(target.getSchemas())) {
            configuration.schemas(StringUtils.commaDelimitedListToStringArray(target.getSchemas()));
        }
        return configuration.load();
    }
}
