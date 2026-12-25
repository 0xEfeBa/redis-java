package com.redisjava.spring;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A Spring Boot application with only the starter on its classpath talks to the
 * embedded server through Spring Data Redis, with no other setup.
 */
@SpringBootTest(properties = "redis-java.port=0")
class EmbeddedServerTest {

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    RedisJavaServer server;

    @Autowired
    Environment environment;

    @Autowired
    TestApplication.PriceService prices;

    @BeforeEach
    void flush() {
        redis.execute(connection -> {
            connection.serverCommands().flushAll();
            return null;
        }, true);
    }

    @Test
    void serverRunsOnRandomPort_andClientPointsAtIt() {
        assertTrue(server.isRunning());
        assertNotEquals(0, server.getPort());
        assertEquals(server.getPort(), environment.getProperty("spring.data.redis.port", Integer.class));
    }

    @Test
    void strings() {
        redis.opsForValue().set("greeting", "merhaba");
        assertEquals("merhaba", redis.opsForValue().get("greeting"));
        assertNull(redis.opsForValue().get("missing"));
        assertTrue(redis.hasKey("greeting"));
        assertTrue(redis.delete("greeting"));
        assertFalse(redis.hasKey("greeting"));

        assertTrue(redis.opsForValue().setIfAbsent("once", "1"));
        assertFalse(redis.opsForValue().setIfAbsent("once", "2"));
        assertEquals("1", redis.opsForValue().get("once"));
    }

    @Test
    void ttl() {
        redis.opsForValue().set("session", "abc", Duration.ofSeconds(100));
        long ttl = redis.getExpire("session");
        assertTrue(ttl > 90 && ttl <= 100, "ttl " + ttl);

        redis.opsForValue().set("plain", "x");
        assertEquals(-1, redis.getExpire("plain"));
        assertTrue(redis.expire("plain", Duration.ofSeconds(50)));
        assertTrue(redis.getExpire("plain") > 40);
        assertTrue(redis.persist("plain"));
        assertEquals(-1, redis.getExpire("plain"));
    }

    @Test
    void counters() {
        assertEquals(1, redis.opsForValue().increment("hits"));
        assertEquals(11, redis.opsForValue().increment("hits", 10));
        assertEquals(10, redis.opsForValue().decrement("hits"));
    }

    @Test
    void lists() {
        redis.opsForList().rightPushAll("queue", "a", "b", "c");
        redis.opsForList().leftPush("queue", "z");
        assertEquals(List.of("z", "a", "b", "c"), redis.opsForList().range("queue", 0, -1));
        assertEquals(4, redis.opsForList().size("queue"));
        assertEquals("z", redis.opsForList().leftPop("queue"));
        assertEquals("c", redis.opsForList().rightPop("queue"));
    }

    @Test
    void hashes() {
        redis.opsForHash().put("user:1", "name", "Efe");
        redis.opsForHash().putAll("user:1", Map.of("city", "Istanbul"));
        assertEquals("Efe", redis.opsForHash().get("user:1", "name"));
        assertEquals(Map.of("name", "Efe", "city", "Istanbul"), redis.opsForHash().entries("user:1"));
        assertTrue(redis.opsForHash().hasKey("user:1", "city"));
        assertEquals(1, redis.opsForHash().delete("user:1", "city"));
        assertEquals(1, redis.opsForHash().size("user:1"));
    }

    @Test
    void sortedSets() {
        redis.opsForZSet().add("board", "ali", 30);
        redis.opsForZSet().add("board", "efe", 50);
        redis.opsForZSet().add("board", "can", 10);
        assertEquals(List.of("can", "ali", "efe"), List.copyOf(redis.opsForZSet().range("board", 0, -1)));
        assertEquals(50.0, redis.opsForZSet().score("board", "efe"));
        assertEquals(1, redis.opsForZSet().rank("board", "ali"));
        assertEquals(2, redis.opsForZSet().count("board", 20, 60));
        assertEquals(3, redis.opsForZSet().zCard("board"));
    }

    @Test
    void phase3_commandsSpringUses() {
        var values = redis.opsForValue();
        values.multiSet(Map.of("m:1", "a", "m:2", "b"));
        assertEquals(List.of("a", "b"), values.multiGet(List.of("m:1", "m:2")));
        assertEquals(3, values.append("m:1", "bc"));
        assertEquals("ab", values.get("m:1", 0, 1));
        assertEquals(2.5, values.increment("f", 2.5));
        values.set("short", "v", Duration.ofSeconds(100));
        assertTrue(redis.getExpire("short") > 90);
        assertEquals(java.util.Set.of("m:1", "m:2"), redis.keys("m:*"));
        redis.rename("m:2", "m:3");
        assertEquals("b", values.get("m:3"));

        var sets = redis.opsForSet();
        assertEquals(3, sets.add("tags", "java", "redis", "spring"));
        assertTrue(sets.isMember("tags", "redis"));
        assertEquals(java.util.Set.of("java", "redis", "spring"), sets.members("tags"));
        assertEquals(1, sets.remove("tags", "java"));
        assertEquals(2, sets.size("tags"));

        var hashes = redis.<String, String>opsForHash();
        assertEquals(5, hashes.increment("h", "n", 5));
        assertEquals(List.of("5"), hashes.multiGet("h", List.of("n")));
        assertEquals(java.util.Set.of("n"), hashes.keys("h"));

        var list = redis.opsForList();
        list.rightPushAll("l", "a", "b", "c");
        assertEquals("b", list.index("l", 1));
        list.set("l", 0, "A");
        list.trim("l", 0, 1);
        assertEquals(List.of("A", "b"), list.range("l", 0, -1));

        redis.opsForZSet().incrementScore("z", "m", 2);
        assertEquals(java.util.Set.of("m"), redis.opsForZSet().reverseRange("z", 0, -1));

        try (var cursor = redis.scan(org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match("m:*").count(1).build())) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            cursor.forEachRemaining(seen::add);
            assertEquals(java.util.Set.of("m:1", "m:3"), seen);
        }
    }

    @Test
    void springCache_storesResultsInJRedis() throws InterruptedException {
        assertEquals("kalem:105", prices.price("kalem"));
        // Spring Data Redis 4 writes cache entries asynchronously, on another connection:
        // wait for the entry, as a real Redis would need too
        long deadline = System.currentTimeMillis() + 2_000;
        while (!redis.hasKey("prices::kalem") && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals("kalem:105", prices.price("kalem"));
        assertEquals(1, prices.calls(), "second call served from the cache");
        assertTrue(redis.hasKey("prices::kalem"), "cache entry stored in J-Redis");
    }
}
