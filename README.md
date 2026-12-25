# Redis-Java
A high-performance, zero-dependency, Redis-compatible in-memory database built from scratch in Java.

![license](https://img.shields.io/badge/license-MIT-blue.svg)
![tests](https://img.shields.io/badge/tests-443%20passing-green.svg)
![java](https://img.shields.io/badge/java-17-orange.svg)

## 🚀 Overview
Redis-Java is a custom-built, Redis-compatible server. It is designed to mirror Redis internals while eliminating JVM overhead through **off-heap memory management**. This is an engineering project focused on mastering low-latency data structures, asynchronous network I/O, and disk persistence.

## Core Features
- **Zero-Dependency Runtime:** Built purely on standard Java libraries.
- **Off-Heap Management:** Uses `sun.misc.Unsafe` to bypass JVM Garbage Collection, ensuring stable latency for high-throughput operations.
- **Custom Data Structures:** Implements SkipList (for Sorted Sets), Bloom Filter, HyperLogLog, and Slab Allocation.
- **RESP Protocol:** Fully compatible with standard Redis clients (redis-cli, Jedis, Lettuce).
- **Persistence:** AOF (Append Only File) written before replies are sent, compacted automatically or with `BGREWRITEAOF`; writes are refused (`MISCONF`) while the disk cannot be written.
- **Specialized Commands:** Includes custom commands like `TICKET.BUY` for high-concurrency ticket reservation scenarios.

## 📋 Supported Commands
| Group | Commands |
|---|---|
| Connection | `PING` `ECHO` `HELLO` (RESP2) `CLIENT` (SETNAME, GETNAME, ID, SETINFO) `AUTH` `SELECT 0` `QUIT` `COMMAND` `INFO` |
| Keys | `DEL` `UNLINK` `EXISTS` `TYPE` `KEYS` `SCAN` `RENAME` `RENAMENX` `DBSIZE` `RANDOMKEY` `EXPIRE` `PEXPIRE` `EXPIREAT` `PEXPIREAT` `TTL` `PTTL` `PERSIST` `FLUSHALL` `FLUSHDB` |
| Strings | `SET` (EX/PX/EXAT/PXAT/NX/XX) `SETNX` `SETEX` `PSETEX` `GET` `GETSET` `GETDEL` `GETRANGE` `MGET` `MSET` `MSETNX` `APPEND` `STRLEN` `INCR` `INCRBY` `INCRBYFLOAT` `DECR` `DECRBY` |
| Hashes | `HSET` `HMSET` `HSETNX` `HGET` `HMGET` `HGETALL` `HKEYS` `HVALS` `HDEL` `HEXISTS` `HLEN` `HSTRLEN` `HINCRBY` `HINCRBYFLOAT` |
| Lists | `LPUSH` `RPUSH` `LPUSHX` `RPUSHX` `LPOP` `RPOP` `LLEN` `LRANGE` `LINDEX` `LSET` `LREM` `LTRIM` |
| Sets | `SADD` `SREM` `SMEMBERS` `SISMEMBER` `SMISMEMBER` `SCARD` `SPOP` `SRANDMEMBER` `SINTER` `SUNION` `SDIFF` |
| Sorted sets | `ZADD` `ZINCRBY` `ZREM` `ZSCORE` `ZRANK` `ZREVRANK` `ZCARD` `ZCOUNT` `ZRANGE` `ZREVRANGE` `ZRANGEBYSCORE` `ZREMRANGEBYSCORE` |
| Pub/Sub | `SUBSCRIBE` `UNSUBSCRIBE` `PUBLISH` |
| Probabilistic | `PFADD` `PFCOUNT` `PFMERGE` `BF.ADD` `BF.EXISTS` `BF.RESERVE` |
| Persistence | `BGREWRITEAOF` |

Not supported: RESP3, multiple databases (`SELECT` other than 0), transactions (`MULTI`/`EXEC`), Lua scripts, blocking commands (`BLPOP` …), streams.

Replies are checked against a real Redis by `RedisCompatibilityTest`: 507 of 507 commands identical with
Redis 7.4 on Linux. Against Redis 8 built for macOS on Apple Silicon, 504 of 507 are identical: there
`INCRBYFLOAT` prints `10.59999999999999964` instead of `10.6`, because `long double` is only 64 bits on
that platform; redis-java matches Redis on Linux.

```bash
docker run -d --rm -p 6390:6379 redis:7.4
./mvnw test -pl server -Dtest=RedisCompatibilityTest -Dcompat.redis=127.0.0.1:6390
```

## ⚡ Performance Benchmarks
If Redis's speed is **100**, this is how fast redis-java is:

| Command | Normal use | Pipelined (16 at once) |
| :--- | ---: | ---: |
| PING | 100 | 103 |
| GET | 98 | 97 |
| SET | 97 | 86 |
| INCR | 98 | 73 |
| HSET | 97 | 88 |
| LPUSH / RPUSH | 96 | 99–117 |
| LPOP / RPOP | 98 | 101–102 |
| SADD | 96 | 75 |
| SPOP | 99 | 99 |
| LRANGE (100 elements) | 94 | 71 |
| MSET (10 keys) | 94 | 82 |
| ZADD | 79 | 38 |

In normal use (one request, wait for the reply — how a typical Spring app talks to Redis) redis-java is
almost as fast as Redis. The weak spot is `ZADD` (sorted sets), especially under pipelined load.

How it was measured: Redis's own `redis-benchmark` tool, Redis 8.12.2 and redis-java on the same machine
(Apple M2, JDK 25), 50 clients, 200,000 requests per test, median of 5 rounds, no persistence.
Full numbers: [benchmark/results.md](benchmark/results.md). Run it yourself (needs `brew install redis`):

```bash
./benchmark/run.sh
```

## 🏗 System Architecture
The server follows a single-threaded event loop architecture (**AeEventLoop**) powered by Java NIO Selectors. It handles concurrent I/O operations without the overhead of context switching.

### Data Flow & Component Interaction
```text
+-----------------------+      +-------------------------------------------+
|      CLIENTS          | <--> |  AeEventLoop (Java NIO Selector)          |
+-----------------------+      +---------------------+---------------------+
                                                     |
                                                     v
+-----------------------+      +-------------------------------------------+
|    AOF PERSISTENCE    | <--- |      ProtocolHandler (RespParser)         |
| (AofManager/Rewriter) |      +---------------------+---------------------+
+-----------------------+                            |
                                                     v
+-----------------------+      +-------------------------------------------+
|    MEMORY MANAGER     | <--- |   CommandRegistry (O(1) Dispatcher)       |
| (Slab/PageMap/Unsafe) |      +---------------------+---------------------+
+-----------------------+                            |
                                                     v
+-----------------------+      +-------------------------------------------+
|    DATA STRUCTURES    | <--- |    Command Implementations (100+ Cmds)    |
| (Dict/SkipList/HLL/BF)|      +---------------------+---------------------+
+-----------------------+                            |
                                                     |
                       [ LRU Eviction & TtlReaper ] <+
```

### Component Breakdown
- **AeEventLoop:** Non-blocking I/O multiplexing.
- **ProtocolHandler:** Uses a state machine to reconstruct RESP frames from fragmented TCP packets.
- **CommandRegistry:** Fast-path dispatching based on the first byte of the command.
- **Memory Manager:** Manages off-heap memory via `sun.misc.Unsafe`, utilizing `SlabCache` for fixed-size allocations and `PageMap` for O(1) address lookup.
- **Persistence:** `AofManager` collects the commands of each event-loop round and writes them before any reply goes out (`appendfsync always`, `everysec` or `no`, as in Redis).
  - **Rewrite:** when the file has doubled since the last rewrite and is over 64 MB (or on `BGREWRITEAOF`), `AofRewriter` writes the dataset as the shortest list of commands to a temporary file and swaps it in. Unlike Redis, which forks, the rewrite blocks the event loop while it runs.
  - **Write errors:** if a write or fsync fails, the unwritten data is kept and retried every second, and write commands get `-MISCONF` until the disk works again, as in Redis. With `appendfsync always`, clients whose writes did not reach the disk are disconnected instead of being told `OK`.
- **Data Structures:** Custom `Dict` with incremental rehashing, `SkipList` for ordered sets, and `BloomFilter` / `HyperLogLog` for space-efficient probabilistic counting.

## 🛠 Getting Started

### Prerequisites
- JDK 17
- Maven 3.x

### Build & Run
```bash
# Clone the repository
git clone https://github.com/0xEfeBa/redis-java
cd redis-java

# Build
./mvnw package -DskipTests

# Run the server
java -jar server/target/j-redis-server-1.0-SNAPSHOT.jar --port 6379
```

## 🌱 Using it in a Spring Boot application

Add the starter and Redis runs **inside your application**: no separate server,
no Docker. Spring Data Redis (`RedisTemplate`, `StringRedisTemplate`,
`@Cacheable`, ...) is pointed at it automatically. Works with Spring Boot 3.x and 4.x.

1. Clone this repository and install the library into your local Maven repository
   (it is not on Maven Central yet):

```bash
git clone https://github.com/0xEfeBa/redis-java.git
cd redis-java
./mvnw install -DskipTests
```

2. Add the dependency to your application's `pom.xml`:

```xml
<dependency>
    <groupId>com.redisjava</groupId>
    <artifactId>redis-java-starter</artifactId>
    <version>1.0-SNAPSHOT</version>
</dependency>
```

3. Use Redis as usual:

```java
@Service
class SessionService {
    private final StringRedisTemplate redis;

    SessionService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void save(String id, String user) {
        redis.opsForValue().set("session:" + id, user, Duration.ofMinutes(30));
    }
}
```

### Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `redis-java.enabled` | `true` | `false` turns the embedded server off, e.g. to use a real Redis in production |
| `redis-java.port` | `spring.data.redis.port`, else `6379` | `0` picks a free port (handy in tests) |
| `redis-java.bind` | `127.0.0.1` | `0.0.0.0` accepts connections from other machines |
| `redis-java.max-memory` | `64MB` | Redis's `maxmemory` |
| `redis-java.eviction-policy` | `allkeys-lru` | `noeviction`, `allkeys-lru` or `volatile-lru` |
| `redis-java.idle-timeout` | `0` | close idle clients after this long; `0` never |
| `redis-java.aof.enabled` | `false` | keep data across restarts in an append-only file |
| `redis-java.aof.path` | `data/appendonly.aof` | |
| `redis-java.aof.fsync` | `everysec` | `always`, `everysec` or `no` |
| `redis-java.aof.rewrite-percentage` | `100` | compact the file when it has grown this much since the last rewrite; `0` never |
| `redis-java.aof.rewrite-min-size` | `64MB` | no automatic compaction below this size |

One embedded server runs per JVM. Application contexts with the same
`redis-java.*` settings (for example Spring's cached test contexts) share it.

## 📝 Roadmap & Future Goals
- **VPS Benchmarking:** Large-scale performance validation on production-grade VPS environments using identical hardware.
- **Replication:** Implementation of Master-Slave replication.
- **Extended Persistence:** Full RDB snapshotting support.
- **Memory Defragmentation:** Implement active defragmentation for off-heap slabs.
