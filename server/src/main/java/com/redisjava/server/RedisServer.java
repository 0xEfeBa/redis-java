package com.redisjava.server;

import com.redisjava.datastruct.Db;
import com.redisjava.memory.EvictionManager;
import com.redisjava.memory.MemoryManager;
import com.redisjava.network.AeEventLoop;
import com.redisjava.persistence.AofLoader;
import com.redisjava.persistence.AofManager;
import com.redisjava.persistence.TtlReaper;
import com.redisjava.protocol.RedisProtocolHandler;
import com.redisjava.pubsub.PubSubRegistry;
import com.redisjava.stats.ServerStats;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis server main class.
 * <p>
 * Initializes all components and runs the event loop. It can be used two ways:
 * </p>
 * <ul>
 *   <li>Standalone: {@code java -jar j-redis-server.jar [--port 6379]}, where
 *       {@link #start()} blocks the calling thread.</li>
 *   <li>Embedded in another application: {@link #startInBackground()} runs the
 *       event loop on its own thread and returns once the server accepts
 *       connections; {@link #stop()} shuts it down and frees its memory.</li>
 * </ul>
 * <p>
 * The storage engine keeps its state in process-wide singletons, so only one
 * server may run per JVM at a time. A stopped server releases them, so another
 * server can then be created (for example between tests or Spring contexts).
 * </p>
 */
public class RedisServer {

    private static final System.Logger LOG = System.getLogger(RedisServer.class.getName());

    /** How long {@link #stop()} waits for the event loop to finish its current work. */
    private static final long STOP_TIMEOUT_MS = 10_000;

    /** Only one server may own the engine singletons at a time. */
    private static final AtomicBoolean ENGINE_IN_USE = new AtomicBoolean(false);

    private enum State { NEW, RUNNING, STOPPED }

    private final ServerConfig config;
    private final AeEventLoop eventLoop;
    private final MemoryManager memoryManager;

    private State state = State.NEW;
    private Thread loopThread;

    /**
     * Creates a new Redis server with the given configuration and binds its port.
     *
     * @param config Server configuration.
     * @throws IOException           If the server cannot bind to the port or open the AOF.
     * @throws IllegalStateException If another server is already running in this JVM.
     */
    public RedisServer(ServerConfig config) throws IOException {
        if (!ENGINE_IN_USE.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "A J-Redis server is already running in this JVM; stop it before creating another");
        }
        this.config = config;

        MemoryManager memory = null;
        AeEventLoop loop = null;
        try {
            // Initialize memory manager with the configured limit
            memory = MemoryManager.withMaxMemory(config.getMaxMemory());

            // Initialize database with memory manager
            Db.init(memory);

            // Initialize eviction manager with configured policy
            EvictionManager.init(memory, config.getEvictionPolicy());

            if (config.isAofEnabled()) {
                Path aofPath = Paths.get(config.getAofPath()).toAbsolutePath();
                Path parent = aofPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                AofManager.init(aofPath, config.getAofFsyncPolicy());

                // Load existing AOF data
                int loaded = AofLoader.load(aofPath, Db.getInstance());
                if (loaded > 0) {
                    LOG.log(System.Logger.Level.INFO, "Loaded " + loaded + " commands from AOF " + aofPath);
                }

                // Open AOF for appending new commands
                AofManager.getInstance().setAutoRewrite(
                        config.getAofRewritePercentage(), config.getAofRewriteMinSize());
                AofManager.getInstance().open();
            }

            // Create protocol handler and event loop (binds the port)
            RedisProtocolHandler handler = new RedisProtocolHandler();
            InetSocketAddress address = new InetSocketAddress(config.getBindAddress(), config.getPort());
            loop = new AeEventLoop(address, handler, config.getIdleTimeoutMs());
        } catch (IOException | RuntimeException e) {
            releaseEngine(memory);
            throw e;
        }

        this.memoryManager = memory;
        this.eventLoop = loop;
    }

    /**
     * Runs the server on the calling thread. Blocks until {@link #stop()} is
     * called from another thread (for example a shutdown hook).
     */
    public void start() {
        synchronized (this) {
            requireNew();
            state = State.RUNNING;
            loopThread = Thread.currentThread();
        }
        LOG.log(System.Logger.Level.INFO, "J-Redis listening on " + config.getBindAddress() + ":" + getPort());
        eventLoop.run();
    }

    /**
     * Runs the server on a background thread and returns immediately. The port
     * is already bound by the constructor, so clients can connect right away.
     */
    public synchronized void startInBackground() {
        requireNew();
        Thread thread = new Thread(eventLoop::run, "jredis-event-loop");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((t, e) ->
                LOG.log(System.Logger.Level.ERROR, "J-Redis event loop crashed", e));
        state = State.RUNNING;
        loopThread = thread;
        thread.start();
        LOG.log(System.Logger.Level.INFO, "J-Redis listening on " + config.getBindAddress() + ":" + getPort());
    }

    /**
     * Stops the server, syncs the AOF and frees all off-heap memory.
     * Safe to call more than once and from any thread.
     */
    public void stop() {
        Thread runningOn;
        synchronized (this) {
            if (state == State.STOPPED) {
                return;
            }
            boolean wasRunning = state == State.RUNNING;
            state = State.STOPPED;
            runningOn = wasRunning ? loopThread : null;
        }

        if (runningOn == null) {
            // Never started: just release the bound socket
            eventLoop.closeUnstarted();
        } else {
            eventLoop.stop();
            boolean finished = awaitLoop();
            if (!finished) {
                // The loop thread may still touch off-heap memory; freeing it now could
                // crash the JVM. Keep the engine reserved and leak instead.
                LOG.log(System.Logger.Level.ERROR,
                        "J-Redis event loop did not stop within " + STOP_TIMEOUT_MS
                                + " ms; memory is not released");
                return;
            }
        }

        // Flush and close AOF
        AofManager aof = AofManager.getInstance();
        if (aof != null) {
            aof.sync();
            aof.close();
        }

        releaseEngine(memoryManager);
        LOG.log(System.Logger.Level.INFO, "J-Redis stopped");
    }

    private boolean awaitLoop() {
        // stop() may be called on the loop thread itself (from a command); it cannot wait for itself
        if (Thread.currentThread() == loopThread) {
            return false;
        }
        try {
            return eventLoop.awaitTermination(STOP_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Frees the database memory and resets every engine singleton so a new
     * server can start cleanly in the same JVM.
     */
    private static void releaseEngine(MemoryManager memory) {
        Db db = Db.getInstanceSafe();
        if (db != null) {
            db.shutdown();
        } else if (memory != null) {
            memory.shutdown();
        }
        AofManager.reset();
        EvictionManager.reset();
        PubSubRegistry.getInstance().reset();
        TtlReaper.getInstance().reset();
        ServerStats.getInstance().reset();
        ENGINE_IN_USE.set(false);
    }

    private void requireNew() {
        if (state != State.NEW) {
            throw new IllegalStateException("Server was already started; create a new RedisServer to restart");
        }
    }

    /**
     * @return The port the server is listening on (the chosen one if configured as 0).
     */
    public int getPort() {
        return eventLoop.getPort();
    }

    /**
     * @return true between a start call and {@link #stop()}.
     */
    public synchronized boolean isRunning() {
        return state == State.RUNNING;
    }

    /**
     * @return The configuration this server was created with.
     */
    public ServerConfig getConfig() {
        return config;
    }

    /**
     * Main entry point.
     */
    public static void main(String[] args) {
        ServerConfig config = new ServerConfig();
        config.parseArgs(args);

        RedisServer server;
        try {
            server = new RedisServer(config);
        } catch (IOException e) {
            System.err.println("Failed to start server: " + e.getMessage());
            System.exit(1);
            return;
        }

        // Add shutdown hook for graceful shutdown
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "jredis-shutdown"));

        System.out.println("Redis-Java starting...");
        System.out.println("Port: " + server.getPort());
        System.out.println("Max Memory: " + (config.getMaxMemory() / 1024 / 1024) + "MB");
        System.out.println("AOF: " + (config.isAofEnabled()
                ? config.getAofPath() + " (appendfsync " + config.getAofFsyncPolicy().name().toLowerCase() + ")"
                : "disabled"));
        System.out.println();
        System.out.println("Ready to accept connections");

        server.start();
    }
}
