package com.redisjava.server;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisList;
import com.redisjava.persistence.AofFsyncPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 3 commands: what a client library sees on connect, and that the new
 * write commands survive a restart through the AOF.
 */
public class Phase3CommandsTest {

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

    private Jedis start(boolean aof) throws IOException {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(aof);
        cfg.setAofPath(tempDir.resolve("appendonly.aof").toString());
        cfg.setAofFsyncPolicy(AofFsyncPolicy.ALWAYS);
        server = new RedisServer(cfg);
        server.startInBackground();
        return new Jedis("127.0.0.1", server.getPort());
    }

    private void restart() {
        server.stop();
        server = null;
    }

    @Test
    public void testHello2_describesServer() throws IOException {
        try (Jedis jedis = start(false)) {
            Object reply = jedis.sendCommand(() -> "HELLO".getBytes(StandardCharsets.US_ASCII), "2", "SETNAME", "app");
            List<?> items = (List<?>) reply;
            assertEquals(14, items.size());
            assertEquals("proto", new String((byte[]) items.get(4)));
            assertEquals(2L, items.get(5));
            assertEquals("app", jedis.clientGetname());
            assertTrue(jedis.clientId() > 0);
        }
    }

    @Test
    public void testQuit_repliesThenCloses() throws IOException {
        start(false).close();
        try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            out.write("*1\r\n$4\r\nQUIT\r\n*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] all = in.readAllBytes(); // returns at EOF: the server closed the socket
            assertEquals("+OK\r\n", new String(all, StandardCharsets.US_ASCII));
        }
    }

    @Test
    public void testScan_returnsEveryKeyOnce() throws IOException {
        try (Jedis jedis = start(false)) {
            for (int i = 0; i < 500; i++) {
                jedis.set("k" + i, "v");
            }
            jedis.sadd("set", "m");
            Set<String> seen = new HashSet<>();
            String cursor = ScanParams.SCAN_POINTER_START;
            do {
                ScanResult<String> page = jedis.scan(cursor, new ScanParams().match("k*").count(10));
                seen.addAll(page.getResult());
                cursor = page.getCursor();
            } while (!cursor.equals("0"));
            assertEquals(500, seen.size());
        }
    }

    @Test
    public void testNewWriteCommands_surviveRestart() throws IOException {
        try (Jedis jedis = start(true)) {
            jedis.mset("a", "1", "b", "2");
            jedis.append("a", "0");
            jedis.setex("ttl", 1000, "v");
            jedis.incrByFloat("f", 2.5);
            jedis.rename("b", "renamed");
            jedis.hset("h", "n", "1");
            jedis.hincrBy("h", "n", 4);
            jedis.rpush("l", "a", "b", "c", "b");
            jedis.lrem("l", 0, "b");
            jedis.lset("l", 0, "A");
            jedis.sadd("s", "x", "y", "z");
            String popped = jedis.spop("s");
            jedis.zincrby("z", 3, "m");
            jedis.expireAt("gone", 1);

            restart();
            try (Jedis again = start(true)) {
                assertEquals(List.of("10", "2.5"), again.mget("a", "f"));
                assertNull(again.get("b"));
                assertEquals("2", again.get("renamed"));
                long ttl = again.ttl("ttl");
                assertTrue(ttl > 990 && ttl <= 1000, "ttl " + ttl);
                assertEquals("5", again.hget("h", "n"));
                assertEquals(List.of("A", "c"), again.lrange("l", 0, -1));
                Set<String> rest = new HashSet<>(Set.of("x", "y", "z"));
                rest.remove(popped);
                assertEquals(rest, again.smembers("s"), "SPOP replays the member that was picked");
                assertEquals(3.0, again.zscore("z", "m"));
            }
        }
    }

    @Test
    public void testSetMemory_isChargedAndReleased() throws IOException {
        try (Jedis jedis = start(false)) {
            long before = Db.getInstance().getUsedMemory();
            for (int i = 0; i < 1000; i++) {
                jedis.sadd("s", "member-" + i);
            }
            long grown = Db.getInstance().getUsedMemory() - before;
            assertTrue(grown > 1000 * 50, "set members are counted: " + grown);
            jedis.del("s");
            assertTrue(Db.getInstance().getUsedMemory() - before < 1000, "released on delete");
        }
    }

    @Test
    public void testRedisList_ringBufferWrapsAndTrims() {
        RedisList list = new RedisList();
        for (int i = 0; i < 20; i++) {
            if (i % 2 == 0) list.lpush(("" + i).getBytes()); else list.rpush(("" + i).getBytes());
        }
        assertEquals(20, list.llen());
        assertEquals("18", new String(list.index(0)));
        assertEquals("19", new String(list.index(-1)));
        list.trim(2, -3);
        assertEquals(16, list.llen());
        assertEquals("14", new String(list.index(0)));
        assertEquals(1, list.remove(0, "1".getBytes()));
        assertNull(list.index(15));
        list.trim(5, 1);
        assertTrue(list.isEmpty());
    }
}
