package com.redisjava.persistence;

import com.redisjava.datastruct.Db;
import com.redisjava.server.RedisServer;
import com.redisjava.server.ServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** AOF rewrite (compaction) and refusing writes while the AOF cannot be written. */
public class AofRewriteTest {

    @TempDir
    Path tempDir;

    private RedisServer server;

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
        Db db = Db.getInstanceSafe();
        if (db != null) {
            db.shutdown();
        }
    }

    private Path aof() {
        return tempDir.resolve("appendonly.aof");
    }

    private Jedis start(AofFsyncPolicy policy, int rewritePercentage, long rewriteMinSize) throws IOException {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(true);
        cfg.setAofPath(aof().toString());
        cfg.setAofFsyncPolicy(policy);
        cfg.setAofRewritePercentage(rewritePercentage);
        cfg.setAofRewriteMinSize(rewriteMinSize);
        server = new RedisServer(cfg);
        server.startInBackground();
        return new Jedis("127.0.0.1", server.getPort());
    }

    private Jedis start() throws IOException {
        return start(AofFsyncPolicy.ALWAYS, 0, 0);
    }

    private void restart() {
        server.stop();
        server = null;
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out");
            Thread.sleep(20);
        }
    }

    // ── Rewrite ──────────────────────────────────────────────────────────

    @Test
    public void testRewrite_shrinksCounterHistoryToOneCommand() throws Exception {
        try (Jedis jedis = start(AofFsyncPolicy.EVERYSEC, 0, 0)) {
            redis.clients.jedis.Pipeline p = jedis.pipelined();
            for (int i = 0; i < 20_000; i++) {
                p.incr("counter");
            }
            p.sync();
            long before = Files.size(aof());
            assertEquals("Background append only file rewriting started", jedis.bgrewriteaof());
            jedis.ping(); // next round: the rewrite has run
            long after = Files.size(aof());
            assertTrue(before > 500_000, "history is big: " + before);
            assertTrue(after < 100, "rewritten file is one SET: " + after);
        }
        restart();
        try (Jedis jedis = start()) {
            assertEquals("20000", jedis.get("counter"));
        }
    }

    @Test
    public void testRewrite_keepsEveryTypeAndTtl() throws Exception {
        long expireAt = System.currentTimeMillis() + 500_000;
        try (Jedis jedis = start()) {
            jedis.set("s", "text");
            jedis.set("s-ttl", "v");
            jedis.pexpireAt("s-ttl", expireAt);
            for (int i = 0; i < 200; i++) {
                jedis.hset("h", "f" + i, "v" + i);
                jedis.rpush("l", "e" + i);
                jedis.sadd("set", "m" + i);
                jedis.zadd("z", i + 0.25, "z" + i);
            }
            jedis.zadd("z", Double.POSITIVE_INFINITY, "top");
            jedis.zadd("z", Double.NEGATIVE_INFINITY, "bottom");
            jedis.pexpireAt("l", expireAt);
            jedis.pfadd("hll", "a", "b", "c", "d");
            jedis.sendCommand(() -> "BF.ADD".getBytes(StandardCharsets.US_ASCII), "bf", "x");
            jedis.set("gone", "v");
            jedis.pexpire("gone", 1);
            Thread.sleep(5);

            jedis.bgrewriteaof();
            jedis.ping();
            String file = Files.readString(aof(), StandardCharsets.ISO_8859_1);
            assertFalse(file.contains("gone"), "expired keys are not written");
        }
        restart();
        try (Jedis jedis = start()) {
            assertEquals("text", jedis.get("s"));
            assertTrue(jedis.ttl("s-ttl") > 490);
            assertEquals(200, jedis.hlen("h"));
            assertEquals("v199", jedis.hget("h", "f199"));
            List<String> list = jedis.lrange("l", 0, -1);
            assertEquals(200, list.size());
            assertEquals("e0", list.get(0));
            assertEquals("e199", list.get(199));
            assertTrue(jedis.ttl("l") > 490);
            assertEquals(200, jedis.scard("set"));
            assertEquals(202, jedis.zcard("z"));
            assertEquals(199.25, jedis.zscore("z", "z199"));
            assertEquals(Double.POSITIVE_INFINITY, jedis.zscore("z", "top"));
            assertEquals("bottom", jedis.zrange("z", 0, 0).get(0));
            assertEquals(4, jedis.pfcount("hll"));
            assertEquals(1L, jedis.sendCommand(() -> "BF.EXISTS".getBytes(StandardCharsets.US_ASCII), "bf", "x"));
            assertFalse(jedis.exists("gone"));
        }
    }

    @Test
    public void testRewrite_thenNewWritesAreAppended() throws Exception {
        try (Jedis jedis = start()) {
            jedis.set("a", "1");
            jedis.bgrewriteaof();
            jedis.ping();
            jedis.set("b", "2");
            jedis.incr("a");
        }
        restart();
        try (Jedis jedis = start()) {
            assertEquals(List.of("2", "2"), jedis.mget("a", "b"));
        }
    }

    @Test
    public void testAutoRewrite_runsWhenFileDoubles() throws Exception {
        try (Jedis jedis = start(AofFsyncPolicy.EVERYSEC, 100, 10_000)) {
            for (int i = 0; i < 5_000; i++) {
                jedis.set("same", "value-" + i);
            }
            // Every SET is ~40 bytes: without rewrites the file would be ~200 KB
            assertTrue(Files.size(aof()) < 25_000, "auto rewrite kept it small: " + Files.size(aof()));
        }
        restart();
        try (Jedis jedis = start()) {
            assertEquals("value-4999", jedis.get("same"));
        }
    }

    @Test
    public void testBgrewriteaof_withoutAof_isAnError() throws Exception {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(false);
        server = new RedisServer(cfg);
        server.startInBackground();
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertThrows(JedisDataException.class, jedis::bgrewriteaof);
        }
    }

    // ── Write errors ─────────────────────────────────────────────────────

    /** Swaps the AOF's file channel, to make writes fail and work again. */
    private static void setChannel(FileChannel channel) throws Exception {
        Field f = AofManager.class.getDeclaredField("channel");
        f.setAccessible(true);
        f.set(AofManager.getInstance(), channel);
    }

    @Test
    public void testWriteError_refusesWritesUntilDiskWorksAgain() throws Exception {
        try (Jedis jedis = start(AofFsyncPolicy.EVERYSEC, 0, 0)) {
            jedis.set("k1", "before");

            FileChannel broken = FileChannel.open(aof(), StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            broken.close(); // every write now throws ClosedChannelException
            setChannel(broken);

            jedis.set("k2", "kept-in-buffer"); // its write fails after it ran
            JedisDataException refused = assertThrows(JedisDataException.class, () -> jedis.set("k3", "refused"));
            assertTrue(refused.getMessage().startsWith("MISCONF Errors writing to the AOF file"), refused.getMessage());
            assertEquals("before", jedis.get("k1"), "reads still work");

            setChannel(FileChannel.open(aof(), StandardOpenOption.WRITE, StandardOpenOption.APPEND));
            waitFor(() -> {
                try {
                    return "OK".equals(jedis.set("k4", "after"));
                } catch (JedisDataException stillRefused) {
                    return false;
                }
            });
        }
        restart();
        try (Jedis jedis = start()) {
            assertEquals("before", jedis.get("k1"));
            assertEquals("kept-in-buffer", jedis.get("k2"), "the buffered write was retried, not lost");
            assertNull(jedis.get("k3"));
            assertEquals("after", jedis.get("k4"));
        }
    }

    @Test
    public void testWriteError_withFsyncAlways_neverRepliesOk() throws Exception {
        try (Jedis jedis = start(AofFsyncPolicy.ALWAYS, 0, 0)) {
            jedis.set("k1", "v");
            FileChannel broken = FileChannel.open(aof(), StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            broken.close();
            setChannel(broken);

            assertThrows(JedisConnectionException.class, () -> jedis.set("k2", "v"),
                    "the client is dropped instead of reading OK");
        }
        try (Jedis other = new Jedis("127.0.0.1", server.getPort())) {
            JedisDataException refused = assertThrows(JedisDataException.class, () -> other.set("k3", "v"));
            assertTrue(refused.getMessage().startsWith("MISCONF"));
        }
    }
}
