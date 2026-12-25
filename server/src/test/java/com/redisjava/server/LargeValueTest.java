package com.redisjava.server;

import com.redisjava.datastruct.Db;
import com.redisjava.memory.EvictionPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.exceptions.JedisDataException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Büyük değerler ve bellek sınırı — gerçek TCP ve Jedis üzerinden.
 */
public class LargeValueTest {

    private static final int MB = 1024 * 1024;

    @TempDir
    Path tempDir;

    private RedisServer server;

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private Jedis start(ServerConfig cfg) throws IOException {
        server = new RedisServer(cfg);
        server.startInBackground();
        return new Jedis("127.0.0.1", server.getPort(), 30_000);
    }

    private static ServerConfig config() {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(false);
        return cfg;
    }

    private static byte[] value(int size, int seed) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) ('a' + (i * 31 + seed) % 26);
        }
        return data;
    }

    @Test
    public void testManySizes_onDefault64MbLimit() throws IOException {
        int[] sizes = {20, 50, 100, 200, 400, 800, 1600, 4000, 9000, 16_000, 100_000, MB, 10 * MB};
        try (Jedis jedis = start(config())) {
            for (int size : sizes) {
                assertEquals("OK", jedis.set(("k" + size).getBytes(), value(size, size)), "SET " + size);
            }
            for (int size : sizes) {
                assertArrayEquals(value(size, size), jedis.get(("k" + size).getBytes()), "GET " + size);
            }
        }
    }

    @Test
    public void testDeleteAndOverwrite_returnMemory() throws IOException {
        try (Jedis jedis = start(config())) {
            long before = Db.getInstance().getUsedMemory();
            jedis.set("big".getBytes(), value(5 * MB, 1));
            long withValue = Db.getInstance().getUsedMemory();
            assertTrue(withValue - before >= 5 * MB);

            jedis.set("big".getBytes(), value(10, 2)); // overwrite with a small value
            assertTrue(Db.getInstance().getUsedMemory() < before + MB, "old 5 MB value was freed");

            jedis.set("big".getBytes(), value(5 * MB, 3));
            assertEquals(1, jedis.del("big"));
            assertTrue(Db.getInstance().getUsedMemory() < before + MB, "deleted value was freed");
        }
    }

    @Test
    public void testOom_noEviction_rejectsWriteButKeepsConnection() throws IOException {
        ServerConfig cfg = config();
        cfg.setMaxMemory(16L * MB);
        cfg.setEvictionPolicy(EvictionPolicy.NO_EVICTION);
        try (Jedis jedis = start(cfg)) {
            // Like Redis, a write is allowed while used memory is below maxmemory,
            // even if it takes the server above it
            assertEquals("OK", jedis.set("a".getBytes(), value(10 * MB, 1)));
            assertEquals("OK", jedis.set("b".getBytes(), value(10 * MB, 2)));

            JedisDataException e = assertThrows(JedisDataException.class,
                    () -> jedis.set("c".getBytes(), value(10, 3)));
            assertTrue(e.getMessage().startsWith("OOM"), e.getMessage());

            // Other off-heap writes return OOM too instead of dropping the connection
            JedisDataException hashOom = assertThrows(JedisDataException.class,
                    () -> jedis.hset("hash".getBytes(), "field".getBytes(), value(8 * MB, 3)));
            assertTrue(hashOom.getMessage().startsWith("OOM"), hashOom.getMessage());

            assertEquals("PONG", jedis.ping());
            assertArrayEquals(value(10 * MB, 1), jedis.get("a".getBytes()));

            // Commands that free memory are still allowed
            assertEquals(1, jedis.del("a"));
            assertEquals("OK", jedis.set("c".getBytes(), value(10, 3)));
        }
    }

    @Test
    public void testOom_allkeysLru_evictsToMakeRoom() throws IOException {
        ServerConfig cfg = config();
        cfg.setMaxMemory(16L * MB);
        cfg.setEvictionPolicy(EvictionPolicy.ALLKEYS_LRU);
        try (Jedis jedis = start(cfg)) {
            assertEquals("OK", jedis.set("old".getBytes(), value(10 * MB, 1)));
            sleepQuietly(5); // LRU clock has millisecond resolution
            assertEquals("OK", jedis.set("new".getBytes(), value(10 * MB, 2)));
            // Over maxmemory now: the next write evicts before it runs
            assertEquals("OK", jedis.set("small", "x"));
            assertFalse(jedis.exists("old"), "least recently used key evicted");
            assertTrue(jedis.exists("new"));
            assertTrue(Arrays.equals(value(10 * MB, 2), jedis.get("new".getBytes())));
        }
    }

    @Test
    public void testPipelinedLargeReplies_exceedOldOneMbQueueLimit() throws IOException {
        try (Jedis jedis = start(config())) {
            byte[] big = value(2 * MB, 5);
            jedis.set("big".getBytes(), big);

            Pipeline p = jedis.pipelined();
            Response<byte[]> r1 = p.get("big".getBytes());
            Response<byte[]> r2 = p.get("big".getBytes());
            Response<String> after = p.get("missing");
            p.sync();

            assertArrayEquals(big, r1.get());
            assertArrayEquals(big, r2.get());
            assertNull(after.get());
        }
    }

    @Test
    public void testAof_restoresValuesLargerThanLoaderBuffer() throws IOException {
        ServerConfig cfg = config();
        cfg.setAofEnabled(true);
        cfg.setAofPath(tempDir.resolve("big.aof").toString());

        byte[] big = value(3 * MB, 9);
        try (Jedis jedis = start(cfg)) {
            jedis.set("big".getBytes(), big);
            jedis.set("after".getBytes(), "x".getBytes());
        }
        server.stop();

        try (Jedis jedis = start(cfg)) {
            assertTrue(Arrays.equals(big, jedis.get("big".getBytes())));
            assertEquals("x", jedis.get("after"));
        }
    }

    @Test
    public void testRepliesLargerThanWriteBuffer_fromNonStringCommands() throws IOException {
        // These replies are written as one array; anything above the 16 KB write
        // buffer used to stay queued forever and hang the client.
        try (Jedis jedis = start(config())) {
            for (int size : new int[]{10_000, 20_000, MB}) {
                byte[] v = value(size, size);
                jedis.hset("h".getBytes(), "f".getBytes(), v);
                assertArrayEquals(v, jedis.hget("h".getBytes(), "f".getBytes()), "HGET " + size);
            }

            for (int i = 0; i < 2_000; i++) {
                jedis.rpush("list", "element-number-" + i);
            }
            java.util.List<String> all = jedis.lrange("list", 0, -1);
            assertEquals(2_000, all.size());
            assertEquals("element-number-1999", all.get(1999));
            assertEquals("PONG", jedis.ping());
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
