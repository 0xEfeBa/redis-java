package com.redisjava.persistence;

import com.redisjava.datastruct.Db;
import com.redisjava.memory.MemoryManager;
import com.redisjava.server.RedisServer;
import com.redisjava.server.ServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AOF dayanıklılığı: komutlar cevaptan önce dosyada, kill -9 sonrası kurtarma,
 * appendfsync modları, sonu kesik ve bozuk AOF dosyaları.
 */
public class AofDurabilityTest {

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

    private ServerConfig config(Path aof, AofFsyncPolicy policy) {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(true);
        cfg.setAofPath(aof.toString());
        cfg.setAofFsyncPolicy(policy);
        return cfg;
    }

    private Jedis start(ServerConfig cfg) throws IOException {
        server = new RedisServer(cfg);
        server.startInBackground();
        return new Jedis("127.0.0.1", server.getPort());
    }

    private static String setCommand(String key, String value) {
        return "*3\r\n$3\r\nSET\r\n$" + key.length() + "\r\n" + key + "\r\n$" + value.length() + "\r\n" + value + "\r\n";
    }

    // ── Komut, cevabı gönderilmeden önce dosyada ─────────────────────────

    @Test
    public void testCommandIsInFileBeforeReply_everyPolicy() throws IOException {
        for (AofFsyncPolicy policy : AofFsyncPolicy.values()) {
            Path aof = tempDir.resolve(policy.name() + ".aof");
            try (Jedis jedis = start(config(aof, policy))) {
                assertEquals("OK", jedis.set("key-" + policy, "value"));
                // No stop, no sleep: the reply was only sent after the AOF write
                String content = Files.readString(aof, StandardCharsets.ISO_8859_1);
                assertTrue(content.contains(setCommand("key-" + policy, "value")), policy + ": " + content);
            }
            server.stop();

            try (Jedis jedis = start(config(aof, policy))) {
                assertEquals("value", jedis.get("key-" + policy), policy + " restores");
            }
            server.stop();
            server = null;
        }
    }

    @Test
    public void testEverysec_fsyncThreadStopsWithServer() throws Exception {
        Path aof = tempDir.resolve("thread.aof");
        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            jedis.set("k", "v");
            assertTrue(fsyncThreadAlive(), "fsync thread runs while server is up");
        }
        server.stop();
        server = null;
        assertFalse(fsyncThreadAlive(), "fsync thread stopped with the server");
    }

    private static boolean fsyncThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().equals("aof-fsync") && t.isAlive());
    }

    // ── Süreç çökmesi (kill -9) sonrası kurtarma ─────────────────────────

    @Test
    public void testKill9_dataSurvivesInNextServer() throws Exception {
        Path aof = tempDir.resolve("crash.aof");
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "com.redisjava.server.RedisServer",
                "--port", String.valueOf(port), "--bind", "127.0.0.1",
                "--appendfilename", aof.toString(), "--appendfsync", "everysec")
                .redirectErrorStream(true)
                .redirectOutput(tempDir.resolve("child.log").toFile())
                .start();
        try {
            waitForPort(port, child);
            try (Jedis jedis = new Jedis("127.0.0.1", port)) {
                for (int i = 0; i < 500; i++) {
                    assertEquals("OK", jedis.set("key:" + i, "value:" + i));
                }
                jedis.del("key:0");
            }
        } finally {
            child.destroyForcibly(); // SIGKILL: no shutdown hook, no final AOF sync
            child.waitFor();
        }

        ServerConfig cfg = config(aof, AofFsyncPolicy.EVERYSEC);
        try (Jedis jedis = start(cfg)) {
            assertNull(jedis.get("key:0"));
            for (int i = 1; i < 500; i++) {
                assertEquals("value:" + i, jedis.get("key:" + i), "key:" + i);
            }
        }
    }

    private static void waitForPort(int port, Process child) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (!child.isAlive()) {
                fail("child server exited with " + child.exitValue());
            }
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException notYet) {
                Thread.sleep(100);
            }
        }
        fail("child server did not start");
    }

    // ── Sonu kesik AOF ────────────────────────────────────────────────────

    @Test
    public void testTruncatedTail_loadsCompleteCommandsAndCutsTail() throws IOException {
        String complete = setCommand("a", "1") + setCommand("b", "22");
        String partial = setCommand("c", "hello").substring(0, 20);
        Path aof = tempDir.resolve("truncated.aof");
        Files.write(aof, (complete + partial).getBytes(StandardCharsets.ISO_8859_1));

        Db.init(new MemoryManager(4));
        int loaded = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> AofLoader.load(aof, Db.getInstance()));

        assertEquals(2, loaded);
        assertEquals(complete.length(), Files.size(aof), "incomplete tail removed");
        assertArrayEquals("22".getBytes(), Db.getInstance().get("b".getBytes()));
        assertNull(Db.getInstance().get("c".getBytes()));
    }

    @Test
    public void testTruncatedTail_everyCutPoint_neverHangs() throws IOException {
        String commands = setCommand("first", "1") + setCommand("second", "x".repeat(100)) + setCommand("third", "3");
        byte[] all = commands.getBytes(StandardCharsets.ISO_8859_1);
        int firstEnd = setCommand("first", "1").length();
        int secondEnd = firstEnd + setCommand("second", "x".repeat(100)).length();

        for (int cut = 0; cut <= all.length; cut++) {
            Path aof = tempDir.resolve("cut-" + cut + ".aof");
            Files.write(aof, Arrays.copyOf(all, cut));

            Db.init(new MemoryManager(4));
            int loaded = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> AofLoader.load(aof, Db.getInstance()), "cut at " + cut);

            int expected = cut >= all.length ? 3 : cut >= secondEnd ? 2 : cut >= firstEnd ? 1 : 0;
            assertEquals(expected, loaded, "cut at " + cut);
            long expectedSize = expected == 3 ? all.length : expected == 2 ? secondEnd : expected == 1 ? firstEnd : 0;
            assertEquals(expectedSize, Files.size(aof), "file size after cut at " + cut);
        }
    }

    @Test
    public void testTruncatedTail_serverAppendsCleanlyAfterRepair() throws IOException {
        Path aof = tempDir.resolve("repair.aof");
        Files.write(aof, (setCommand("a", "1") + setCommand("b", "2").substring(0, 10))
                .getBytes(StandardCharsets.ISO_8859_1));

        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            assertEquals("1", jedis.get("a"));
            jedis.set("c", "3");
        }
        server.stop();

        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            assertEquals("1", jedis.get("a"));
            assertNull(jedis.get("b"));
            assertEquals("3", jedis.get("c"), "command written after the repair is readable");
        }
    }

    // ── Ortası bozuk AOF ──────────────────────────────────────────────────

    @Test
    public void testCorruptMiddle_refusesToStartAndKeepsFile() throws IOException {
        Path aof = tempDir.resolve("corrupt.aof");
        byte[] content = (setCommand("a", "1") + "garbage\r\n" + setCommand("b", "2"))
                .getBytes(StandardCharsets.ISO_8859_1);
        Files.write(aof, content);

        assertThrows(IllegalStateException.class, () -> new RedisServer(config(aof, AofFsyncPolicy.EVERYSEC)));
        assertArrayEquals(content, Files.readAllBytes(aof), "corrupt file is not modified");

        // The failed start released the engine
        Path other = tempDir.resolve("other.aof");
        try (Jedis jedis = start(config(other, AofFsyncPolicy.EVERYSEC))) {
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    public void testParseAppendFsync() {
        ServerConfig cfg = new ServerConfig();
        assertEquals(AofFsyncPolicy.EVERYSEC, cfg.getAofFsyncPolicy());
        for (String value : List.of("always", "everysec", "no", "ALWAYS")) {
            cfg.parseArgs(new String[]{"--appendfsync", value});
            assertEquals(AofFsyncPolicy.parse(value), cfg.getAofFsyncPolicy());
        }
        assertThrows(IllegalArgumentException.class, () -> cfg.parseArgs(new String[]{"--appendfsync", "sometimes"}));
    }

    // ── Tüm veri tipleri ve TTL'ler yeniden başlatmada geri gelir ─────────

    private static Object send(Jedis jedis, String command, String... args) {
        return jedis.sendCommand(() -> command.getBytes(StandardCharsets.UTF_8), args);
    }

    @Test
    public void testRestart_restoresEveryDataType() throws IOException {
        Path aof = tempDir.resolve("types.aof");
        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            jedis.set("str", "v");
            jedis.set("gone", "x");
            jedis.del("gone");
            jedis.incr("counter");
            jedis.incrBy("counter", 10);
            jedis.decr("counter");
            jedis.decrBy("counter", 2);
            jedis.rpush("list", "a", "b", "c");
            jedis.lpush("list", "z");
            jedis.lpop("list");
            jedis.rpop("list");
            jedis.hset("hash", "f1", "1");
            jedis.hset("hash", "f2", "2");
            jedis.hdel("hash", "f1");
            jedis.zadd("zset", 1, "one");
            jedis.zadd("zset", 2, "two");
            jedis.zadd("zset", 3, "three");
            jedis.zrem("zset", "two");
            jedis.pfadd("hll", "a", "b", "c");
            send(jedis, "BF.ADD", "bloom", "item");
            jedis.set("persisted", "p");
            jedis.expire("persisted", 100);
            jedis.persist("persisted");
        }
        server.stop();

        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            assertEquals("v", jedis.get("str"));
            assertNull(jedis.get("gone"));
            assertEquals("8", jedis.get("counter"));
            assertEquals(List.of("a", "b"), jedis.lrange("list", 0, -1));
            assertNull(jedis.hget("hash", "f1"));
            assertEquals("2", jedis.hget("hash", "f2"));
            assertEquals(List.of("one", "three"), jedis.zrange("zset", 0, -1));
            assertEquals(3, jedis.pfcount("hll"));
            assertEquals(1L, send(jedis, "BF.EXISTS", "bloom", "item"));
            assertEquals(-1, jedis.ttl("persisted"));
        }
    }

    @Test
    public void testRestart_keepsTtlsInsteadOfRestartingThem() throws Exception {
        Path aof = tempDir.resolve("ttl.aof");
        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            jedis.set("ex", "v", redis.clients.jedis.params.SetParams.setParams().ex(100));
            jedis.set("short", "v", redis.clients.jedis.params.SetParams.setParams().px(1_000));
            jedis.set("expire", "v");
            jedis.expire("expire", 100);
        }
        server.stop();

        String content = Files.readString(aof, StandardCharsets.ISO_8859_1);
        assertTrue(content.contains("PXAT"), "relative SET TTL logged as absolute PXAT");
        assertTrue(content.contains("PEXPIREAT"), "EXPIRE logged as absolute PEXPIREAT");
        assertFalse(content.contains("\r\nEXPIRE\r\n"), "no relative EXPIRE in the file");

        Thread.sleep(1_500); // "short" expires while the server is down

        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            assertNull(jedis.get("short"), "TTL ran out while the server was down");
            long exTtl = jedis.ttl("ex");
            assertTrue(exTtl > 90 && exTtl <= 99, "TTL continues instead of restarting: " + exTtl);
            long expireTtl = jedis.ttl("expire");
            assertTrue(expireTtl > 90 && expireTtl <= 99, "EXPIRE continues: " + expireTtl);
        }
    }

    @Test
    public void testRestart_evictedKeysStayEvicted() throws Exception {
        Path aof = tempDir.resolve("evict.aof");
        ServerConfig cfg = config(aof, AofFsyncPolicy.EVERYSEC);
        cfg.setMaxMemory(16L * 1024 * 1024);
        cfg.setEvictionPolicy(com.redisjava.memory.EvictionPolicy.ALLKEYS_LRU);
        byte[] tenMb = new byte[10 * 1024 * 1024];
        try (Jedis jedis = start(cfg)) {
            jedis.set("old".getBytes(), tenMb);
            Thread.sleep(5);
            jedis.set("new".getBytes(), tenMb);
            jedis.set("small", "x"); // over maxmemory: evicts "old"
            assertFalse(jedis.exists("old"));
        }
        server.stop();

        try (Jedis jedis = start(cfg)) {
            assertFalse(jedis.exists("old"), "eviction was logged as DEL");
            assertTrue(jedis.exists("new"));
            assertEquals("x", jedis.get("small"));
        }
    }

    @Test
    public void testRestart_commandRejectedWithOomIsNotReplayed() throws IOException {
        Path aof = tempDir.resolve("oom.aof");
        ServerConfig cfg = config(aof, AofFsyncPolicy.EVERYSEC);
        cfg.setMaxMemory(16L * 1024 * 1024);
        cfg.setEvictionPolicy(com.redisjava.memory.EvictionPolicy.NO_EVICTION);
        try (Jedis jedis = start(cfg)) {
            jedis.set("big".getBytes(), new byte[20 * 1024 * 1024]);
            assertThrows(redis.clients.jedis.exceptions.JedisDataException.class,
                    () -> jedis.hset("rejected", "f", "v"));
        }
        server.stop();

        try (Jedis jedis = start(cfg)) {
            assertFalse(jedis.exists("rejected"), "rejected write must not appear after restart");
            assertTrue(jedis.exists("big"));
        }
    }

    @Test
    public void testRestart_ticketBuyEffectsAreRestored() throws Exception {
        Path aof = tempDir.resolve("ticket.aof");
        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            jedis.zadd("waiting", 1, "alice");
            jedis.zadd("waiting", 2, "bob");
            jedis.set("tickets", "10");
            Object reply = send(jedis, "TICKET.BUY", "waiting", "tickets", "alice", "100");
            assertEquals("OK", new String((byte[]) reply, StandardCharsets.UTF_8));
        }
        server.stop();

        Thread.sleep(1_100);
        try (Jedis jedis = start(config(aof, AofFsyncPolicy.EVERYSEC))) {
            assertEquals("9", jedis.get("tickets"));
            assertEquals(List.of("bob"), jedis.zrange("waiting", 0, -1));
            assertEquals("1", jedis.get("reservation:alice"));
            long ttl = jedis.ttl("reservation:alice");
            assertTrue(ttl > 90 && ttl <= 99, "reservation TTL continues: " + ttl);
        }
    }
}
