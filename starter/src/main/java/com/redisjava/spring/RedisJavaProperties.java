package com.redisjava.spring;

import com.redisjava.memory.EvictionPolicy;
import com.redisjava.persistence.AofFsyncPolicy;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * Settings of the embedded J-Redis server, under {@code redis-java.*}.
 *
 * <pre>
 * redis-java.enabled=true          # start the embedded server (default)
 * redis-java.port=6379             # default: spring.data.redis.port, else 6379; 0 = random free port
 * redis-java.bind=127.0.0.1
 * redis-java.max-memory=64MB
 * redis-java.eviction-policy=allkeys-lru
 * redis-java.aof.enabled=false
 * </pre>
 */
@ConfigurationProperties(prefix = RedisJavaProperties.PREFIX)
public class RedisJavaProperties {

    public static final String PREFIX = "redis-java";

    /** Whether to start the embedded server. */
    private boolean enabled = true;

    /**
     * Port to listen on. Defaults to spring.data.redis.port, else 6379. 0 picks a
     * free port and sets spring.data.redis.port to it.
     */
    private Integer port;

    /** Address to listen on. The default accepts local connections only. */
    private String bind = "127.0.0.1";

    /** Memory limit (Redis's maxmemory). */
    private DataSize maxMemory = DataSize.ofMegabytes(64);

    /** What to do when max-memory is reached: noeviction, allkeys-lru or volatile-lru. */
    private EvictionPolicy evictionPolicy = EvictionPolicy.ALLKEYS_LRU;

    /** Close client connections idle this long; 0 never closes them (Redis's default). */
    private Duration idleTimeout = Duration.ZERO;

    private final Aof aof = new Aof();

    /** Append-only file persistence. Off by default: data lives as long as the application. */
    public static class Aof {

        /** Whether to keep data across restarts in an append-only file. */
        private boolean enabled = false;

        /** Path of the append-only file. */
        private String path = "data/appendonly.aof";

        /** When the file is forced to disk: always, everysec or no. */
        private AofFsyncPolicy fsync = AofFsyncPolicy.EVERYSEC;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public AofFsyncPolicy getFsync() {
            return fsync;
        }

        public void setFsync(AofFsyncPolicy fsync) {
            this.fsync = fsync;
        }

        /** Rewrite (compact) the file when it has grown by this percentage since the last rewrite; 0 = never. */
        private int rewritePercentage = 100;

        /** No automatic rewrite while the file is smaller than this. */
        private DataSize rewriteMinSize = DataSize.ofMegabytes(64);

        public int getRewritePercentage() {
            return rewritePercentage;
        }

        public void setRewritePercentage(int rewritePercentage) {
            this.rewritePercentage = rewritePercentage;
        }

        public DataSize getRewriteMinSize() {
            return rewriteMinSize;
        }

        public void setRewriteMinSize(DataSize rewriteMinSize) {
            this.rewriteMinSize = rewriteMinSize;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Integer getPort() {
        return port;
    }

    public void setPort(Integer port) {
        this.port = port;
    }

    public String getBind() {
        return bind;
    }

    public void setBind(String bind) {
        this.bind = bind;
    }

    public DataSize getMaxMemory() {
        return maxMemory;
    }

    public void setMaxMemory(DataSize maxMemory) {
        this.maxMemory = maxMemory;
    }

    public EvictionPolicy getEvictionPolicy() {
        return evictionPolicy;
    }

    public void setEvictionPolicy(EvictionPolicy evictionPolicy) {
        this.evictionPolicy = evictionPolicy;
    }

    public Duration getIdleTimeout() {
        return idleTimeout;
    }

    public void setIdleTimeout(Duration idleTimeout) {
        this.idleTimeout = idleTimeout;
    }

    public Aof getAof() {
        return aof;
    }
}
