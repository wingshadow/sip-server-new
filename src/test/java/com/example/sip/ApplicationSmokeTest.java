package com.example.sip;

import com.example.sip.api.config.OpenApiProperties;
import com.example.sip.core.signal.registry.DeviceRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E1 冒烟集成测试：证明完整 Spring 上下文可在**无 ZLM、无 ffmpeg**的机器上装配并对外服务。
 *
 * <p>这是 K2（引擎归一）的第一道回归网——拆 bean、改实现类时，只要装配错，
 * {@link #contextLoads()} 立即失败，无需等真机冒烟。
 *
 * <p>刻意的取舍：
 * <ul>
 *   <li>{@code sip.server.port=0}：Netty 绑随机端口，避免与本机 5060 或并行测试冲突</li>
 *   <li>不启动点播：只验证装配与 HTTP 契约，不触碰 ZLM / ffmpeg 这些外部依赖</li>
 *   <li>保留默认 {@code sip.media.mode=zlm}：验证的是**产品默认形态**能起来</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sip.server.port=0",
        "app.retention.enabled=false",
        "logging.file.name=target/it-logs/sip.log"
})
class ApplicationSmokeTest {

    private static final String DEVICE_ID = "34020000001320000001";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private DeviceRegistry registry;

    @Autowired
    private OpenApiProperties openApiProps;

    /** 装配冒烟：无外部媒体依赖也必须能起上下文 */
    @Test
    void contextLoads() {
        assertNotNull(registry, "设备注册表未装配");
        assertNotNull(openApiProps, "Open API 配置未装配");
    }

    @Test
    void actuatorHealthIsUp() {
        ResponseEntity<String> resp = rest.getForEntity("/actuator/health", String.class);
        assertEquals(200, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().contains("\"UP\""), "health 非 UP: " + resp.getBody());
    }

    /** Open API 无 Key 必须 401：鉴权拦截器覆盖 /api/v1/** 的契约 */
    @Test
    void openApiWithoutKeyReturns401() {
        ResponseEntity<String> resp = rest.getForEntity(
                "/api/v1/devices/" + DEVICE_ID + "/status", String.class);
        assertEquals(401, resp.getStatusCode().value());
    }

    /** 带 Key 且设备在册：返回 200 与设备信息（打通 Api → Registry 链路） */
    @Test
    void openApiWithKeyQueriesRegisteredDevice() {
        registry.register(DEVICE_ID, "127.0.0.1", 5060);

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", openApiProps.getApiKeys().get(0));
        ResponseEntity<String> resp = rest.exchange(
                "/api/v1/devices/" + DEVICE_ID + "/status",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);

        assertEquals(200, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().contains(DEVICE_ID), "响应缺设备号: " + resp.getBody());
    }
}
