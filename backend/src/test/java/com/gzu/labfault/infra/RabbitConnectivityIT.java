package com.gzu.labfault.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import com.rabbitmq.client.Channel;

/**
 * 工作包 4：RabbitMQ 接入验证（容器版，127.0.0.1:5673，AMQP 0-9-1）。
 *
 * <p>运行方式：{@code .\scripts\run-integration-tests.ps1 -Test RabbitConnectivityIT}</p>
 *
 * <p>验证范围：交换机/队列/绑定声明、同步收发、监听消费与手动 ack、
 * 发布确认（publisher confirm）、消费异常不无限重投、消息持久化标记。
 * 本工作包不实现 Transactional Outbox，那属于业务表结构确定后的独立工作。</p>
 */
@SpringBootTest
class RabbitConnectivityIT {

    static final String EXCHANGE = "labfault.it.exchange";

    static final String QUEUE_DIRECT = "labfault.it.direct";

    static final String QUEUE_OK = "labfault.it.ok";

    static final String QUEUE_POISON = "labfault.it.poison";

    static final String RK_DIRECT = "labfault.it.direct.rk";

    static final String RK_OK = "labfault.it.ok.rk";

    static final String RK_POISON = "labfault.it.poison.rk";

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TestConsumer testConsumer;

    @TestConfiguration
    static class DeclarationConfig {

        @Bean
        Declarables labfaultItDeclarables() {
            DirectExchange exchange = new DirectExchange(EXCHANGE, true, false);
            Queue direct = QueueBuilder.durable(QUEUE_DIRECT).build();
            Queue ok = QueueBuilder.durable(QUEUE_OK).build();
            Queue poison = QueueBuilder.durable(QUEUE_POISON).build();

            Binding b1 = BindingBuilder.bind(direct).to(exchange).with(RK_DIRECT);
            Binding b2 = BindingBuilder.bind(ok).to(exchange).with(RK_OK);
            Binding b3 = BindingBuilder.bind(poison).to(exchange).with(RK_POISON);

            return new Declarables(exchange, direct, ok, poison, b1, b2, b3);
        }

        @Bean
        TestConsumer testConsumer() {
            return new TestConsumer();
        }
    }

    /** 手动 ack 的消费者：正常队列记录消息并 ack，毒消息队列抛异常用于验证不重投。 */
    static class TestConsumer {

        final BlockingQueue<String> okMessages = new LinkedBlockingQueue<>();

        final AtomicInteger poisonInvocations = new AtomicInteger();

        @RabbitListener(queues = QUEUE_OK)
        public void onOk(String payload, Channel channel,
                @org.springframework.messaging.handler.annotation.Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag)
                throws IOException {
            okMessages.add(payload);
            channel.basicAck(deliveryTag, false);
        }

        @RabbitListener(queues = QUEUE_POISON)
        public void onPoison(String payload, Channel channel,
                @org.springframework.messaging.handler.annotation.Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag)
                throws IOException {
            poisonInvocations.incrementAndGet();
            // 手动 ack 模式下容器不会替我们 reject：抛异常只会让消息停在 unacked，
            // 直到 channel 关闭才重回队列（看起来“没重投”，其实是被挂住了）。
            // 所以失败必须由监听器显式 nack，requeue=false 表示直接丢弃。
            channel.basicNack(deliveryTag, false, false);
        }
    }

    @Test
    @DisplayName("交换机、队列、绑定均已声明（含消费者在线）")
    void topologyIsDeclared() throws InterruptedException {
        assertThat(amqpAdmin.getQueueInfo(QUEUE_DIRECT)).isNotNull();
        assertThat(amqpAdmin.getQueueInfo(QUEUE_OK)).isNotNull();
        assertThat(amqpAdmin.getQueueInfo(QUEUE_POISON)).isNotNull();

        // 监听容器是异步启动的，等它挂上消费者再断言
        await(Duration.ofSeconds(15), () -> consumerCount(QUEUE_OK) == 1);
        assertThat(consumerCount(QUEUE_OK)).isEqualTo(1);
    }

    @Test
    @DisplayName("同步收发：消息持久化标记为 PERSISTENT，路由键正确")
    void sendAndReceiveSynchronously() {
        String payload = "sync-" + System.nanoTime();
        rabbitTemplate.convertAndSend(EXCHANGE, RK_DIRECT, payload);

        Message received = rabbitTemplate.receive(QUEUE_DIRECT, 5000);
        assertThat(received).isNotNull();
        assertThat(new String(received.getBody(), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(payload);
        assertThat(received.getMessageProperties().getReceivedRoutingKey()).isEqualTo(RK_DIRECT);
        // 收到的消息用 receivedDeliveryMode 表示投递模式，deliveryMode 只在发送侧设置
        assertThat(received.getMessageProperties().getReceivedDeliveryMode())
                .isEqualTo(MessageDeliveryMode.PERSISTENT);
    }

    @Test
    @DisplayName("监听消费 + 手动 ack：消息被消费后队列清空")
    void listenerConsumesAndAcks() throws InterruptedException {
        String payload = "listen-" + System.nanoTime();
        rabbitTemplate.convertAndSend(EXCHANGE, RK_OK, payload);

        String received = testConsumer.okMessages.poll(10, TimeUnit.SECONDS);
        assertThat(received).isEqualTo(payload);

        // ack 之后消息应从队列中移除（不是 unacked 堆积）
        await(Duration.ofSeconds(5), () -> messageCount(QUEUE_OK) == 0);
    }

    @Test
    @DisplayName("消费失败处理：监听器 nack(requeue=false) 后消息被丢弃，队列不堆积")
    void failedMessageIsNotRequeued() throws InterruptedException {
        int before = testConsumer.poisonInvocations.get();
        String payload = "poison-" + System.nanoTime();
        rabbitTemplate.convertAndSend(EXCHANGE, RK_POISON, payload);

        await(Duration.ofSeconds(10), () -> testConsumer.poisonInvocations.get() == before + 1);
        // 再等一会儿，确认没有反复重投
        Thread.sleep(2000);

        assertThat(testConsumer.poisonInvocations.get())
                .as("同一失败消息只应投递一次，否则会形成死循环")
                .isEqualTo(before + 1);
        // ready 与 unacked 都必须为 0：只断言 ready 会被 unacked 蒙过去
        await(Duration.ofSeconds(5),
                () -> messageCount(QUEUE_POISON) == 0 && unackedCount(QUEUE_POISON) == 0);
        assertThat(messageCount(QUEUE_POISON)).isZero();
        assertThat(unackedCount(QUEUE_POISON)).isZero();
    }

    @Test
    @DisplayName("发布确认：broker 返回 ack")
    void publisherConfirmIsAcked() throws Exception {
        org.springframework.amqp.rabbit.connection.CorrelationData correlation =
                new org.springframework.amqp.rabbit.connection.CorrelationData("it-confirm-" + System.nanoTime());

        rabbitTemplate.convertAndSend(EXCHANGE, RK_DIRECT, "confirm-payload", correlation);

        org.springframework.amqp.rabbit.connection.CorrelationData.Confirm confirm =
                correlation.getFuture().get(5, TimeUnit.SECONDS);
        assertThat(confirm.isAck()).isTrue();
        assertThat(confirm.getReason()).isNull();

        rabbitTemplate.receive(QUEUE_DIRECT, 5000);
    }

    /** 清理测试残留：清空队列里的消息，但不删除队列本身。 */
    @AfterEach
    void purgeTestQueues() {
        for (String queue : new String[] { QUEUE_DIRECT, QUEUE_OK, QUEUE_POISON }) {
            try {
                amqpAdmin.purgeQueue(queue, true);
            }
            catch (RuntimeException ignored) {
                // 队列不存在时忽略，清理失败不应让测试结果变红
            }
        }
    }

    private long messageCount(String queue) {
        org.springframework.amqp.core.QueueInformation info = amqpAdmin.getQueueInfo(queue);
        return info == null ? 0L : info.getMessageCount();
    }

    private int consumerCount(String queue) {
        org.springframework.amqp.core.QueueInformation info = amqpAdmin.getQueueInfo(queue);
        return info == null ? 0 : info.getConsumerCount();
    }

    /**
     * 查询 unacked 数量。
     *
     * <p>AMQP 的 queueDeclarePassive 只返回 ready 数量，看不到“投递出去但没 ack”的消息，
     * 而“手动 ack 模式下异常消息停在 unacked”恰恰是这套代码最容易踩的坑，
     * 所以这里走 RabbitMQ 管理 API 取 messages_unacknowledged，避免断言被 ready=0 蒙过去。</p>
     */
    private long unackedCount(String queue) {
        String user = System.getenv("RABBITMQ_DEFAULT_USER");
        String pass = System.getenv("RABBITMQ_DEFAULT_PASS");
        String port = System.getenv().getOrDefault("RABBITMQ_MANAGEMENT_PORT", "15673");
        if (user == null || pass == null) {
            throw new IllegalStateException("缺少 RABBITMQ_DEFAULT_USER/PASS，请用 run-integration-tests.ps1 运行");
        }
        try {
            String auth = Base64.getEncoder()
                    .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/queues/%2F/" + queue))
                    .header("Authorization", "Basic " + auth)
                    .timeout(java.time.Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("\"messages_unacknowledged\"\\s*:\\s*(\\d+)")
                    .matcher(response.body());
            if (!matcher.find()) {
                throw new IllegalStateException("管理接口未返回 messages_unacknowledged，状态码 " + response.statusCode());
            }
            return Long.parseLong(matcher.group(1));
        }
        catch (IOException e) {
            throw new IllegalStateException("查询管理接口失败: " + e.getMessage(), e);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("查询管理接口被中断", e);
        }
    }

    private static void await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        fail("等待超时：" + timeout);
    }
}
