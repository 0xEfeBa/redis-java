package com.redisjava.spring;

import com.redisjava.server.RedisServer;
import com.redisjava.server.ServerConfig;
import org.springframework.beans.factory.DisposableBean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;

/**
 * The embedded J-Redis server of a Spring application context.
 *
 * <p>The engine allows one server per JVM. Spring's test framework keeps several
 * application contexts alive at once, so contexts that ask for the same server
 * (same port and settings) share it; it stops when the last of them closes. A
 * context asking for a different server while one runs gets a clear error.</p>
 */
public class RedisJavaServer implements DisposableBean {

    private static final Object LOCK = new Object();
    private static RedisServer shared;
    private static Settings sharedSettings;
    private static int users;

    private final RedisServer server;
    private boolean released;

    /** The settings that decide whether two contexts can share a server. */
    private record Settings(int port, String bind, long maxMemory, String eviction,
                            long idleTimeoutMs, boolean aof, String aofPath, String fsync,
                            int rewritePercentage, long rewriteMinSize) {
        static Settings of(ServerConfig c) {
            return new Settings(c.getPort(), c.getBindAddress(), c.getMaxMemory(),
                    String.valueOf(c.getEvictionPolicy()), c.getIdleTimeoutMs(), c.isAofEnabled(),
                    c.getAofPath(), String.valueOf(c.getAofFsyncPolicy()),
                    c.getAofRewritePercentage(), c.getAofRewriteMinSize());
        }
    }

    /**
     * Starts the server, or joins the one already running with the same settings.
     *
     * @param config Server settings.
     * @throws IllegalStateException if a server with other settings is running in this JVM.
     */
    public RedisJavaServer(ServerConfig config) {
        Settings wanted = Settings.of(config);
        synchronized (LOCK) {
            if (shared != null) {
                if (!Objects.equals(sharedSettings, wanted)) {
                    throw new IllegalStateException("An embedded J-Redis server with other settings is already "
                            + "running in this JVM (" + sharedSettings + "); only one can run at a time. "
                            + "Use the same redis-java.* settings in every application context.");
                }
            } else {
                RedisServer created;
                try {
                    created = new RedisServer(config);
                } catch (IOException e) {
                    throw new UncheckedIOException("Could not start the embedded J-Redis server on "
                            + config.getBindAddress() + ":" + config.getPort(), e);
                }
                created.startInBackground();
                shared = created;
                sharedSettings = wanted;
            }
            users++;
            server = shared;
        }
    }

    /** @return The port the server listens on. */
    public int getPort() {
        return server.getPort();
    }

    /** @return true while the server accepts connections. */
    public boolean isRunning() {
        return server.isRunning();
    }

    /** Leaves the server; the last context to leave stops it. */
    @Override
    public void destroy() {
        synchronized (LOCK) {
            if (released) return;
            released = true;
            if (--users == 0) {
                shared.stop();
                shared = null;
                sharedSettings = null;
            }
        }
    }
}
