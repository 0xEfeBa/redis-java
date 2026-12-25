package com.redisjava.server;

import com.redisjava.datastruct.Db;
import com.redisjava.memory.EvictionPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.SetParams;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Listelerin ve sıralı kümelerin bellek sayımı, push sonrası TTL'nin
 * korunması ve volatile-lru politikası — gerçek TCP ve Jedis üzerinden.
 */
public class MemoryPolicyTest {

    private static final int MB = 1024 * 1024;

    private RedisServer server;

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private Jedis start(long maxMemory, EvictionPolicy policy) throws IOException {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(false);
        cfg.setMaxMemory(maxMemory);
        cfg.setEvictionPolicy(policy);
        server = new RedisServer(cfg);
        server.startInBackground();
        return new Jedis("127.0.0.1", server.getPort(), 30_000);
    }

    private static long used() {
        return Db.getInstance().getUsedMemory();
    }

    @Test
    public void testListElements_countInUsedMemory() throws IOException {
        try (Jedis jedis = start(64L * MB, EvictionPolicy.NO_EVICTION)) {
            long before = used();
            String element = "x".repeat(1000);
            for (int i = 0; i < 1000; i++) {
                jedis.rpush("list", element);
            }
            long withList = used();
            assertTrue(withList - before >= 1000L * 1000, "list counted: " + (withList - before));

            for (int i = 0; i < 500; i++) {
                jedis.lpop("list");
            }
            long half = used();
            assertTrue(half < withList - 400L * 1000, "popped elements released");

            jedis.del("list");
            assertTrue(used() < before + 1000, "deleted list fully released: " + (used() - before));
        }
    }

    @Test
    public void testSortedSetMembers_countInUsedMemory() throws IOException {
        try (Jedis jedis = start(64L * MB, EvictionPolicy.NO_EVICTION)) {
            long before = used();
            for (int i = 0; i < 1000; i++) {
                jedis.zadd("zset", i, "member-" + "y".repeat(500) + i);
            }
            long withSet = used();
            assertTrue(withSet - before >= 1000L * 500, "zset counted: " + (withSet - before));

            jedis.zrem("zset", "member-" + "y".repeat(500) + 0);
            assertTrue(used() < withSet, "removed member released");

            jedis.del("zset");
            assertTrue(used() < before + 1000, "deleted zset fully released: " + (used() - before));
        }
    }

    @Test
    public void testListWrites_areRejectedOverMaxmemory() throws IOException {
        try (Jedis jedis = start(2L * MB, EvictionPolicy.NO_EVICTION)) {
            String element = "z".repeat(10_000);
            JedisDataException oom = assertThrows(JedisDataException.class, () -> {
                for (int i = 0; i < 1_000; i++) { // 10 MB, far above the 2 MB limit
                    jedis.rpush("list", element);
                }
            });
            assertTrue(oom.getMessage().startsWith("OOM"), oom.getMessage());
            assertTrue(jedis.llen("list") < 1_000);
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    public void testPushAndZadd_keepExistingTtl() throws IOException {
        try (Jedis jedis = start(64L * MB, EvictionPolicy.NO_EVICTION)) {
            jedis.rpush("list", "a");
            jedis.expire("list", 100);
            jedis.rpush("list", "b");
            jedis.lpush("list", "c");
            assertTrue(jedis.ttl("list") > 90, "LPUSH/RPUSH keep the TTL");

            jedis.zadd("zset", 1, "a");
            jedis.expire("zset", 100);
            jedis.zadd("zset", 2, "b");
            assertTrue(jedis.ttl("zset") > 90, "ZADD keeps the TTL");
        }
    }

    @Test
    public void testZadd_invalidScore_addsNothing() throws IOException {
        try (Jedis jedis = start(64L * MB, EvictionPolicy.NO_EVICTION)) {
            JedisDataException e = assertThrows(JedisDataException.class,
                    () -> jedis.sendCommand(redis.clients.jedis.Protocol.Command.ZADD,
                            "zset", "1", "a", "notanumber", "b"));
            assertTrue(e.getMessage().contains("not a valid float"), e.getMessage());
            assertFalse(jedis.exists("zset"), "no member added when one score is invalid");

            jedis.sendCommand(redis.clients.jedis.Protocol.Command.ZADD, "zset", "-inf", "low", "+inf", "high");
            assertEquals(java.util.List.of("low", "high"), jedis.zrange("zset", 0, -1));
        }
    }

    @Test
    public void testVolatileLru_evictsOnlyKeysWithTtl() throws Exception {
        try (Jedis jedis = start(16L * MB, EvictionPolicy.VOLATILE_LRU)) {
            byte[] tenMb = new byte[10 * MB];
            jedis.set("persistent".getBytes(), tenMb); // older, but has no TTL
            Thread.sleep(5);
            jedis.set("temp".getBytes(), tenMb, SetParams.setParams().ex(1000));

            assertEquals("OK", jedis.set("small", "x")); // over maxmemory: evicts
            assertTrue(jedis.exists("persistent"), "keys without TTL are never evicted by volatile-lru");
            assertFalse(jedis.exists("temp"), "the key with a TTL was evicted");
        }
    }

    @Test
    public void testVolatileLru_withoutVolatileKeys_returnsOom() throws IOException {
        try (Jedis jedis = start(16L * MB, EvictionPolicy.VOLATILE_LRU)) {
            byte[] tenMb = new byte[10 * MB];
            jedis.set("a".getBytes(), tenMb);
            jedis.set("b".getBytes(), tenMb);

            JedisDataException e = assertThrows(JedisDataException.class, () -> jedis.set("c", "x"));
            assertTrue(e.getMessage().startsWith("OOM"), e.getMessage());
            assertTrue(jedis.exists("a"));
            assertTrue(jedis.exists("b"));
        }
    }
}
