package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 工作包 3：Redis 接入验证（容器版，127.0.0.1:6380，必须带口令）。
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test RedisConnectivityIT}</p>
 *
 * <p>重点验证四件事：连的是 6380 的容器而不是 6379 的原生实例、口令确实生效、
 * 基本读写删与过期行为正确、连接配置与 application.yml 一致。</p>
 */
@SpringBootTest
class RedisConnectivityIT {

    private static final String KEY_PREFIX = "labfault:it:";

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Test
    @DisplayName("连接指向容器版 Redis：127.0.0.1:6380")
    void pointsToContainerRedis() {
        assertThat(redisConnectionFactory).isInstanceOf(LettuceConnectionFactory.class);
        LettuceConnectionFactory lettuce = (LettuceConnectionFactory) redisConnectionFactory;

        assertThat(lettuce.getHostName()).isEqualTo("127.0.0.1");
        // 6380 是关键：6379 是本机原生 Redis，连错不会报错，只会静默读写另一套数据
        assertThat(lettuce.getPort()).isEqualTo(6380);
        assertThat(lettuce.getDatabase()).isZero();
    }

    @Test
    @DisplayName("服务端版本为 7.4（与容器镜像 redis:7.4 一致）")
    void serverVersionIsSevenFour() {
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            Properties info = connection.serverCommands().info("server");
            assertThat(info).isNotNull();
            String version = info.getProperty("redis_version");
            assertThat(version).startsWith("7.4.");
        }
    }

    @Test
    @DisplayName("口令生效：不带口令连接 6380 必须被拒绝（NOAUTH）")
    void connectionWithoutPasswordIsRejected() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("127.0.0.1", 6380);
        LettuceConnectionFactory noAuthFactory = new LettuceConnectionFactory(config);
        noAuthFactory.afterPropertiesSet();
        try {
            assertThatThrownBy(() -> {
                try (RedisConnection connection = noAuthFactory.getConnection()) {
                    connection.ping();
                }
            }).satisfies(t -> assertThat(Throwables.fullMessage(t).toUpperCase())
                    .containsAnyOf("NOAUTH", "AUTHENTICATION"));
        }
        finally {
            noAuthFactory.destroy();
        }
    }

    @Test
    @DisplayName("写入-读取-修改-删除全链路，键带业务前缀")
    void writeReadUpdateDelete() {
        String key = KEY_PREFIX + "greeting";
        try {
            stringRedisTemplate.opsForValue().set(key, "hello");
            assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("hello");
            assertThat(stringRedisTemplate.hasKey(key)).isTrue();

            stringRedisTemplate.opsForValue().set(key, "world");
            assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("world");

            assertThat(stringRedisTemplate.delete(key)).isTrue();
            assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        }
        finally {
            stringRedisTemplate.delete(key);
        }
    }

    @Test
    @DisplayName("过期时间生效：TTL 可读，到期后键自动消失")
    void expirationWorks() throws InterruptedException {
        String key = KEY_PREFIX + "ttl";
        try {
            stringRedisTemplate.opsForValue().set(key, "temp", Duration.ofSeconds(30));

            Long ttl = stringRedisTemplate.getExpire(key);
            assertThat(ttl).isNotNull().isBetween(1L, 30L);

            // 真正的过期验证：给 2 秒 TTL，等 3 秒后必须查不到
            stringRedisTemplate.opsForValue().set(key, "short", Duration.ofSeconds(2));
            Thread.sleep(3000);
            assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        }
        finally {
            stringRedisTemplate.delete(key);
        }
    }

    @Test
    @DisplayName("Hash 结构可用（后续缓存故障诊断上下文会用）")
    void hashOperationsWork() {
        String key = KEY_PREFIX + "hash";
        try {
            stringRedisTemplate.opsForHash().put(key, "deviceId", "LAB-PC-001");
            stringRedisTemplate.opsForHash().put(key, "status", "FAULT");
            stringRedisTemplate.expire(key, Duration.ofSeconds(60));

            assertThat(stringRedisTemplate.opsForHash().get(key, "deviceId")).isEqualTo("LAB-PC-001");
            assertThat(stringRedisTemplate.opsForHash().size(key)).isEqualTo(2L);
        }
        finally {
            stringRedisTemplate.delete(key);
        }
    }
}
