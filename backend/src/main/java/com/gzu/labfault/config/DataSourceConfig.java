package com.gzu.labfault.config;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 双数据源边界声明。
 *
 * <p>本项目不使用 Spring Boot 的 {@code spring.datasource} 单数据源自动配置，
 * 而是显式声明两个独立的连接池，避免“业务库被写死成默认库”这类隐患：</p>
 *
 * <ul>
 *   <li>{@code businessDataSource}（@Primary）：MySQL 8.4 / lab_fault，账号 lab_app（只有 DML）。</li>
 *   <li>{@code vectorDataSource}：PostgreSQL 16 + pgvector / lab_vector，账号 lab_app（非超级用户）。</li>
 * </ul>
 *
 * <p>MyBatis-Plus 的自动配置会取 {@code @Primary} 的 DataSource，因此 ORM 只会碰到 MySQL；
 * PG 侧通过独立的 {@link JdbcTemplate} 访问，两者互不越界。</p>
 */
@Configuration(proxyBeanMethods = false)
public class DataSourceConfig {

    /**
     * 业务库（MySQL）连接池，MyBatis-Plus 使用。
     */
    @Bean(name = "businessDataSource")
    @Primary
    @ConfigurationProperties(prefix = "app.datasource.business")
    public HikariDataSource businessDataSource() {
        return new HikariDataSource();
    }

    /**
     * 向量库（PostgreSQL + pgvector）连接池，仅由 vectorJdbcTemplate 使用。
     */
    @Bean(name = "vectorDataSource")
    @ConfigurationProperties(prefix = "app.datasource.vector")
    public HikariDataSource vectorDataSource() {
        return new HikariDataSource();
    }

    /**
     * 访问向量库的专用 JdbcTemplate。
     * 显式限定数据源，防止误用默认 JdbcTemplate 打到业务库上。
     */
    @Bean(name = "vectorJdbcTemplate")
    public JdbcTemplate vectorJdbcTemplate(@Qualifier("vectorDataSource") DataSource vectorDataSource) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(vectorDataSource);
        jdbcTemplate.setQueryTimeout(10);
        jdbcTemplate.setFetchSize(100);
        return jdbcTemplate;
    }

    /**
     * 业务库事务管理器。
     *
     * <p>Spring Boot 的事务自动配置以 {@code @ConditionalOnSingleCandidate(DataSource.class)}
     * 为前提，而该条件会考虑 {@code @Primary}——本项目已把 businessDataSource 标为
     * {@code @Primary}，自动配置其实仍会命中它。所以“多数据源必然导致事务失效”的说法并不成立。</p>
     *
     * <p>这里仍然显式声明，是为了让“事务落在哪个库”成为代码里的事实，而不是依赖
     * {@code @Primary} 的隐式推断：将来若有人调整 {@code @Primary} 或新增数据源，
     * 事务边界不会在没有任何提示的情况下悄悄换到另一个库上。</p>
     */
    @Bean(name = "transactionManager")
    @Primary
    public PlatformTransactionManager transactionManager(
            @Qualifier("businessDataSource") DataSource businessDataSource) {
        return new DataSourceTransactionManager(businessDataSource);
    }
}
