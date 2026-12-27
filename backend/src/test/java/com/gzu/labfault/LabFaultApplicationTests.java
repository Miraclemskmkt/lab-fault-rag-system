package com.gzu.labfault;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 上下文冒烟测试。
 *
 * <p>使用 test 配置（{@code application-test.yml}）提供占位连接信息，
 * 不依赖本机 Docker 是否启动，保证 {@code mvn test} 在任何机器上都能跑通。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class LabFaultApplicationTests {

    @Test
    void contextLoads() {
    }
}
