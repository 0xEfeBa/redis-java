package com.redisjava.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.exceptions.JedisConnectionException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RedisServer — gömülü kullanım (arka planda başlat / durdur / yeniden başlat) testleri.
 * Gerçek TCP soketi ve Jedis istemcisi kullanır.
 */
public class RedisServerLifecycleTest {

    @TempDir
    Path tempDir;

    private RedisServer server;

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private static ServerConfig embeddedConfig() {
        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(false);
        return cfg;
    }

    private static RedisServer startServer(ServerConfig cfg) throws IOException {
        RedisServer s = new RedisServer(cfg);
        s.startInBackground();
        return s;
    }

    @Test
    public void testStartInBackground_acceptsCommandsOnChosenPort() throws IOException {
        server = startServer(embeddedConfig());

        assertTrue(server.isRunning());
        assertTrue(server.getPort() > 0, "port 0 should resolve to a real port");

        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("PONG", jedis.ping());
            assertEquals("OK", jedis.set("k", "v"));
            assertEquals("v", jedis.get("k"));
        }
    }

    @Test
    public void testStop_releasesPortAndIsIdempotent() throws IOException {
        server = startServer(embeddedConfig());
        int port = server.getPort();

        server.stop();
        server.stop(); // second call must be a no-op

        assertFalse(server.isRunning());
        // The port is free again
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        }
        try (Jedis jedis = new Jedis("127.0.0.1", port)) {
            assertThrows(JedisConnectionException.class, jedis::ping);
        }
    }

    @Test
    public void testRestart_inSameJvm_startsWithEmptyData() throws IOException {
        server = startServer(embeddedConfig());
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            jedis.set("k", "v");
        }
        server.stop();

        server = startServer(embeddedConfig());
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertNull(jedis.get("k"), "without AOF a new server starts empty");
            assertEquals("OK", jedis.set("k", "v2"));
            assertEquals("v2", jedis.get("k"));
        }
    }

    @Test
    public void testSecondServer_whileFirstRuns_isRejected() throws IOException {
        server = startServer(embeddedConfig());
        assertThrows(IllegalStateException.class, () -> new RedisServer(embeddedConfig()));

        // The first server is unaffected
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    public void testFailedBind_releasesEngineForNextServer() throws IOException {
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress("127.0.0.1", 0));
            ServerConfig cfg = embeddedConfig();
            cfg.setPort(taken.getLocalPort());
            assertThrows(IOException.class, () -> new RedisServer(cfg));
        }

        // A failed constructor must not block later servers
        server = startServer(embeddedConfig());
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    public void testStopWithoutStart_releasesPortAndEngine() throws IOException {
        RedisServer unstarted = new RedisServer(embeddedConfig());
        int port = unstarted.getPort();
        unstarted.stop();

        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        }
        server = startServer(embeddedConfig());
        assertTrue(server.isRunning());
    }

    @Test
    public void testStartTwice_isRejected() throws IOException {
        server = startServer(embeddedConfig());
        assertThrows(IllegalStateException.class, server::startInBackground);
    }

    @Test
    public void testAofDisabled_writesNoFile() throws IOException {
        Path aof = tempDir.resolve("appendonly.aof");
        ServerConfig cfg = embeddedConfig();
        cfg.setAofPath(aof.toString());

        server = startServer(cfg);
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            jedis.set("k", "v");
        }
        server.stop();

        assertFalse(Files.exists(aof));
    }

    @Test
    public void testAofEnabled_customPath_restoresDataAfterRestart() throws IOException {
        Path aof = tempDir.resolve("nested/dir/data.aof");
        ServerConfig cfg = embeddedConfig();
        cfg.setAofEnabled(true);
        cfg.setAofPath(aof.toString());

        server = startServer(cfg);
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            jedis.set("persisted", "yes");
        }
        server.stop();
        assertTrue(Files.exists(aof), "AOF file and missing parent directories are created");

        server = startServer(cfg);
        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("yes", jedis.get("persisted"));
        }
    }

    @Test
    public void testIdleTimeoutZero_keepsIdleConnectionsOpen() throws Exception {
        ServerConfig cfg = embeddedConfig();
        cfg.setIdleTimeoutMs(0);
        server = startServer(cfg);

        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("PONG", jedis.ping());
            Thread.sleep(2_100); // idle check runs every second
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    public void testShortIdleTimeout_closesIdleConnection() throws Exception {
        ServerConfig cfg = embeddedConfig();
        cfg.setIdleTimeoutMs(200);
        server = startServer(cfg);

        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            assertEquals("PONG", jedis.ping());
            Thread.sleep(2_100);
            assertThrows(JedisConnectionException.class, jedis::ping);
        }
    }

    @Test
    public void testGetOverTcp_pipelinedAndLargeValues_keepResponseOrder() throws IOException {
        server = startServer(embeddedConfig());
        // Values are capped at the 16 KB slab size today, but several 8 KB replies in
        // one pipeline still overflow the 16 KB write buffer and go through the queue.
        String large = "x".repeat(8_000);

        try (Jedis jedis = new Jedis("127.0.0.1", server.getPort())) {
            jedis.set("large", large);
            assertEquals(large, jedis.get("large"));

            Pipeline p = jedis.pipelined();
            List<Response<String>> gets = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                p.set("key:" + i, "value:" + i);
                gets.add(p.get("key:" + i));
            }
            List<Response<String>> largeInPipeline = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                largeInPipeline.add(p.get("large"));
                largeInPipeline.add(p.get("key:" + i));
            }
            Response<String> missing = p.get("missing");
            p.sync();

            for (int i = 0; i < 100; i++) {
                assertEquals("value:" + i, gets.get(i).get());
            }
            for (int i = 0; i < 5; i++) {
                assertEquals(large, largeInPipeline.get(2 * i).get());
                assertEquals("value:" + i, largeInPipeline.get(2 * i + 1).get());
            }
            assertNull(missing.get());
        }
    }
}
