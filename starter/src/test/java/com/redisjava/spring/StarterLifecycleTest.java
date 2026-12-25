package com.redisjava.spring;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Starting, sharing, disabling and persisting the embedded server across application contexts. */
class StarterLifecycleTest {

    private static ConfigurableApplicationContext start(String... properties) {
        return new SpringApplicationBuilder(TestApplication.class)
                .web(WebApplicationType.NONE)
                .properties(properties)
                .run();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void disabled_startsNoServer() {
        try (ConfigurableApplicationContext ctx = start("redis-java.enabled=false")) {
            assertTrue(ctx.getBeansOfType(RedisJavaServer.class).isEmpty());
        }
    }

    @Test
    void usesSpringDataRedisPort_whenNoOwnPortIsSet() throws IOException {
        int port = freePort();
        try (ConfigurableApplicationContext ctx = start("spring.data.redis.port=" + port)) {
            assertEquals(port, ctx.getBean(RedisJavaServer.class).getPort());
            StringRedisTemplate redis = ctx.getBean(StringRedisTemplate.class);
            redis.opsForValue().set("k", "v");
            assertEquals("v", redis.opsForValue().get("k"));
        }
    }

    @Test
    void contextsWithSameSettings_shareTheServer() throws IOException {
        String port = "redis-java.port=" + freePort();
        try (ConfigurableApplicationContext first = start(port)) {
            first.getBean(StringRedisTemplate.class).opsForValue().set("shared", "yes");
            try (ConfigurableApplicationContext second = start(port)) {
                assertEquals("yes", second.getBean(StringRedisTemplate.class).opsForValue().get("shared"));
            }
            // Closing the second context leaves the server running for the first
            assertTrue(first.getBean(RedisJavaServer.class).isRunning());
            assertEquals("yes", first.getBean(StringRedisTemplate.class).opsForValue().get("shared"));
        }
    }

    @Test
    void contextWithOtherSettings_failsWithClearMessage() throws IOException {
        try (ConfigurableApplicationContext first = start("redis-java.port=" + freePort())) {
            Exception e = assertThrows(Exception.class, () -> start("redis-java.port=" + freePort()));
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            assertTrue(root.getMessage().contains("other settings is already running"), root.getMessage());
        }
        // After the first context closed, a server with other settings can start
        try (ConfigurableApplicationContext again = start("redis-java.port=" + freePort())) {
            assertTrue(again.getBean(RedisJavaServer.class).isRunning());
        }
    }

    @Test
    void aofEnabled_keepsDataAcrossRestarts() throws IOException {
        Path dir = Files.createTempDirectory("jredis-starter");
        String[] props = {
                "redis-java.port=" + freePort(),
                "redis-java.aof.enabled=true",
                "redis-java.aof.path=" + dir.resolve("app.aof"),
        };
        try (ConfigurableApplicationContext ctx = start(props)) {
            ctx.getBean(StringRedisTemplate.class).opsForList().rightPushAll("orders", "1", "2");
        }
        try (ConfigurableApplicationContext ctx = start(props)) {
            assertEquals(java.util.List.of("1", "2"),
                    ctx.getBean(StringRedisTemplate.class).opsForList().range("orders", 0, -1));
        }
    }
}
