package com.redisjava.server;

import com.redisjava.memory.EvictionPolicy;
import com.redisjava.persistence.AofFsyncPolicy;

/**
 * Redis server configuration.
 * <p>
 * Holds all configurable parameters for the server.
 * Values can be overridden via command line arguments.
 * </p>
 */
public class ServerConfig {

    /** Default Redis port */
    public static final int DEFAULT_PORT = 6379;

    /** Default max memory (64MB) */
    public static final long DEFAULT_MAX_MEMORY = 64 * 1024 * 1024;

    /** Default idle timeout (60 seconds) */
    public static final long DEFAULT_IDLE_TIMEOUT_MS = 60_000;

    /** Default eviction policy */
    public static final EvictionPolicy DEFAULT_EVICTION_POLICY = EvictionPolicy.ALLKEYS_LRU;

    /** Default bind address (all interfaces, like the standalone server always did) */
    public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";

    /** Default AOF file name */
    public static final String DEFAULT_AOF_PATH = "appendonly.aof";

    private int port;
    private long maxMemory;
    private long idleTimeoutMs;
    private EvictionPolicy evictionPolicy;
    private String bindAddress;
    private boolean aofEnabled;
    private String aofPath;
    private AofFsyncPolicy aofFsyncPolicy;
    private int aofRewritePercentage = 100;
    private long aofRewriteMinSize = 64L * 1024 * 1024;

    /**
     * Creates a new configuration with default values.
     */
    public ServerConfig() {
        this.port = DEFAULT_PORT;
        this.maxMemory = DEFAULT_MAX_MEMORY;
        this.idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS;
        this.evictionPolicy = DEFAULT_EVICTION_POLICY;
        this.bindAddress = DEFAULT_BIND_ADDRESS;
        this.aofEnabled = true;
        this.aofPath = DEFAULT_AOF_PATH;
        this.aofFsyncPolicy = AofFsyncPolicy.EVERYSEC;
    }

    // ===== Getters =====

    public int getPort() {
        return port;
    }

    public long getMaxMemory() {
        return maxMemory;
    }

    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    public EvictionPolicy getEvictionPolicy() {
        return evictionPolicy;
    }

    public String getBindAddress() {
        return bindAddress;
    }

    public boolean isAofEnabled() {
        return aofEnabled;
    }

    public String getAofPath() {
        return aofPath;
    }

    public AofFsyncPolicy getAofFsyncPolicy() {
        return aofFsyncPolicy;
    }

    // ===== Setters =====

    public void setPort(int port) {
        this.port = port;
    }

    public void setMaxMemory(long maxMemory) {
        this.maxMemory = maxMemory;
    }

    public void setIdleTimeoutMs(long idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
    }

    public void setEvictionPolicy(EvictionPolicy evictionPolicy) {
        this.evictionPolicy = evictionPolicy;
    }

    /**
     * @param bindAddress Address to listen on, e.g. "127.0.0.1" or "0.0.0.0".
     */
    public void setBindAddress(String bindAddress) {
        this.bindAddress = bindAddress;
    }

    /**
     * @param aofEnabled false to keep data in memory only (no AOF file is read or written).
     */
    public void setAofEnabled(boolean aofEnabled) {
        this.aofEnabled = aofEnabled;
    }

    /**
     * @param aofPath Path of the AOF file; parent directories are created on start.
     */
    public void setAofPath(String aofPath) {
        this.aofPath = aofPath;
    }

    /**
     * @param aofFsyncPolicy When the AOF is forced to disk (Redis's appendfsync).
     */
    public void setAofFsyncPolicy(AofFsyncPolicy aofFsyncPolicy) {
        this.aofFsyncPolicy = aofFsyncPolicy;
    }

    /** @return growth (percent) since the last rewrite that triggers an automatic AOF rewrite; 0 = never. */
    public int getAofRewritePercentage() {
        return aofRewritePercentage;
    }

    /**
     * @param aofRewritePercentage Redis's auto-aof-rewrite-percentage; 0 turns automatic rewrites off.
     */
    public void setAofRewritePercentage(int aofRewritePercentage) {
        this.aofRewritePercentage = aofRewritePercentage;
    }

    /** @return smallest AOF size in bytes that is rewritten automatically. */
    public long getAofRewriteMinSize() {
        return aofRewriteMinSize;
    }

    /**
     * @param aofRewriteMinSize Redis's auto-aof-rewrite-min-size, in bytes.
     */
    public void setAofRewriteMinSize(long aofRewriteMinSize) {
        this.aofRewriteMinSize = aofRewriteMinSize;
    }

    /**
     * Parses command line arguments.
     *
     * @param args Command line arguments.
     */
    public void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (i + 1 >= args.length)
                continue;

            switch (args[i]) {
                case "--port":
                    this.port = Integer.parseInt(args[++i]);
                    break;
                case "--maxmemory":
                    this.maxMemory = parseMemorySize(args[++i]);
                    break;
                case "--timeout":
                    this.idleTimeoutMs = parseTimeMs(args[++i]);
                    break;
                case "--maxmemory-policy":
                    this.evictionPolicy = EvictionPolicy.parse(args[++i]);
                    break;
                case "--bind":
                    this.bindAddress = args[++i];
                    break;
                case "--appendonly":
                    this.aofEnabled = parseYesNo(args[++i]);
                    break;
                case "--appendfilename":
                    this.aofPath = args[++i];
                    break;
                case "--appendfsync":
                    this.aofFsyncPolicy = AofFsyncPolicy.parse(args[++i]);
                    break;
                case "--auto-aof-rewrite-percentage":
                    this.aofRewritePercentage = Integer.parseInt(args[++i]);
                    break;
                case "--auto-aof-rewrite-min-size":
                    this.aofRewriteMinSize = parseMemorySize(args[++i]);
                    break;
            }
        }
    }

    private boolean parseYesNo(String value) {
        switch (value.toLowerCase()) {
            case "yes":
            case "true":
                return true;
            case "no":
            case "false":
                return false;
            default:
                throw new IllegalArgumentException("Expected yes or no, got: " + value);
        }
    }

    private long parseMemorySize(String value) {
        value = value.toLowerCase();
        long multiplier = 1;
        // Redis units: k/kb/m/mb/g/gb (all powers of 1024 here)
        String[][] units = {{"kb", "1024"}, {"mb", "1048576"}, {"gb", "1073741824"},
                {"k", "1024"}, {"m", "1048576"}, {"g", "1073741824"}, {"b", "1"}};
        for (String[] unit : units) {
            if (value.endsWith(unit[0])) {
                multiplier = Long.parseLong(unit[1]);
                value = value.substring(0, value.length() - unit[0].length());
                break;
            }
        }
        return Long.parseLong(value) * multiplier;
    }

    private long parseTimeMs(String value) {
        value = value.toLowerCase();
        long multiplier = 1;
        if (value.endsWith("ms")) {
            value = value.substring(0, value.length() - 2);
        } else if (value.endsWith("s")) {
            multiplier = 1000;
            value = value.substring(0, value.length() - 1);
        }
        return Long.parseLong(value) * multiplier;
    }
}
