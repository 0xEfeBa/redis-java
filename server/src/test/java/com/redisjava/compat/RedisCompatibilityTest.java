package com.redisjava.compat;

import com.redisjava.server.RedisServer;
import com.redisjava.server.ServerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Sends the same commands to real Redis and to redis-java and compares the raw
 * RESP replies.
 *
 * <p>Runs only when {@code -Dcompat.redis=host:port} points at a real Redis
 * (for example {@code docker run -p 6399:6379 redis:7.4}); otherwise skipped.
 * Writes a report to {@code target/compat-report.md}.</p>
 *
 * <p>Differences are graded:</p>
 * <ul>
 *   <li><b>wrong</b>: a different reply type or value — clients see another result;</li>
 *   <li><b>message</b>: both reply with an error of the same kind but different text.</li>
 * </ul>
 */
public class RedisCompatibilityTest {

    private static RedisServer server;
    private static RespClient redis;
    private static RespClient jredis;

    /** One scenario: commands run in order on a flushed database. */
    private record Case(String name, String[][] commands) {
    }

    private static Case c(String name, String... commands) {
        String[][] parsed = new String[commands.length][];
        for (int i = 0; i < commands.length; i++) {
            parsed[i] = commands[i].split(" ");
        }
        return new Case(name, parsed);
    }

    // Commands are split on single spaces; use "%20"-free values only.
    private static final List<Case> CASES = List.of(
            // ── Connection ─────────────────────────────────────────────
            c("ping", "PING", "PING hello", "ECHO hi", "ECHO"),

            // ── Strings ────────────────────────────────────────────────
            c("set-get", "SET k v", "GET k", "GET missing", "SET k v2", "GET k"),
            c("set-nx-xx", "SET k v NX", "SET k v2 NX", "GET k", "SET k2 v XX", "SET k v3 XX", "GET k",
                    "SET k v NX XX"),
            c("set-ex-px", "SET k v EX 100", "TTL k", "SET k v PX 100000", "TTL k", "SET k v", "TTL k"),
            c("set-bad-ttl", "SET k v EX 0", "SET k v EX -5", "SET k v EX abc", "SET k v PX 0", "EXISTS k",
                    "SET k v EX", "SET k v FOO"),
            c("set-exat", "SET k v EXAT 99999999999", "TTL k", "SET k v PXAT 1", "GET k"),
            c("setnx", "SETNX k v", "SETNX k v2", "GET k", "SETNX k"),
            c("set-wrong-args", "SET k", "GET", "GET a b"),
            c("get-wrongtype", "LPUSH l a", "GET l", "SET l v", "GET l"),

            // ── Counters ───────────────────────────────────────────────
            c("incr", "INCR n", "INCR n", "INCRBY n 10", "DECR n", "DECRBY n 5", "GET n"),
            c("incr-errors", "SET s abc", "INCR s", "INCRBY n abc", "SET big 9223372036854775807", "INCR big",
                    "SET f 1.5", "INCR f", "LPUSH l a", "INCR l"),
            c("incr-keeps-ttl", "SET n 1 EX 100", "INCR n", "TTL n"),
            c("incr-spaces", "SET n 007", "INCR n", "SET m -0", "INCR m"),

            // ── Keys ───────────────────────────────────────────────────
            c("del-exists", "SET a 1", "SET b 2", "EXISTS a b missing", "EXISTS a a", "DEL a missing b", "EXISTS a"),
            c("expire", "SET k v", "EXPIRE k 100", "TTL k", "EXPIRE missing 10", "TTL missing", "PERSIST k",
                    "TTL k", "PERSIST k"),
            c("expire-edge", "SET k v", "EXPIRE k 0", "EXISTS k", "SET k v", "EXPIRE k -1", "EXISTS k",
                    "SET k v", "EXPIRE k abc", "EXPIRE k"),
            c("pexpire-pttl", "SET k v", "PTTL k", "PTTL missing", "PEXPIRE k 100000", "TTL k", "PEXPIRE k 0", "EXISTS k", "PEXPIRE missing 10", "PEXPIRE k abc"),
            c("pexpireat", "SET k v", "PEXPIREAT k 99999999999999", "TTL k", "PEXPIREAT k 1", "EXISTS k"),
            c("flushall", "SET a 1", "LPUSH l x", "FLUSHALL", "EXISTS a l"),

            // ── Hashes ─────────────────────────────────────────────────
            c("hash", "HSET h f v", "HSET h f v2 g w", "HGET h f", "HGET h missing", "HGET missing f",
                    "HEXISTS h g", "HEXISTS h x", "HLEN h", "HDEL h f missing", "HLEN h", "HGETALL h",
                    "HGETALL missing"),
            c("hmset", "HMSET h a 1 b 2", "HGETALL h", "HMSET h a", "SET s v", "HMSET s a 1"),
            c("hash-empty-removed", "HSET h f v", "HDEL h f", "EXISTS h"),
            c("hash-errors", "HSET h f", "HSET h", "SET s v", "HSET s f v", "HGET s f", "HDEL h"),

            // ── Lists ──────────────────────────────────────────────────
            c("list", "LPUSH l a b c", "RPUSH l x y", "LRANGE l 0 -1", "LLEN l", "LPOP l", "RPOP l",
                    "LRANGE l 0 -1", "LRANGE l 1 1", "LRANGE l -2 -1", "LRANGE l 5 10", "LRANGE missing 0 -1"),
            c("list-pop-empty", "LPOP missing", "RPOP missing", "LPUSH l a", "LPOP l", "EXISTS l", "LLEN missing"),
            c("list-pop-count", "RPUSH l a b c d", "LPOP l 2", "RPOP l 5", "LPOP missing 2"),
            c("list-errors", "LPUSH l", "SET s v", "LPUSH s a", "LLEN s", "LRANGE l a b", "LRANGE l 0"),
            c("list-keeps-ttl", "RPUSH l a", "EXPIRE l 100", "RPUSH l b", "TTL l"),

            // ── Sorted sets ────────────────────────────────────────────
            c("zset", "ZADD z 1 a 2 b 3 c", "ZADD z 5 a", "ZSCORE z a", "ZRANK z a", "ZRANK z b", "ZCARD z",
                    "ZRANGE z 0 -1", "ZRANGE z 0 -1 WITHSCORES", "ZREM z b missing", "ZCARD z"),
            c("zset-score-format", "ZADD z 1.5 a 2.0 b 1e3 c -0 d", "ZSCORE z a", "ZSCORE z b", "ZSCORE z c",
                    "ZRANGE z 0 -1 WITHSCORES"),
            c("zset-inf", "ZADD z -inf lo +inf hi 0 mid", "ZRANGE z 0 -1", "ZSCORE z hi", "ZRANGEBYSCORE z -inf +inf"),
            c("zset-nx-xx", "ZADD z NX 1 a", "ZADD z NX 2 a", "ZSCORE z a", "ZADD z XX 3 a", "ZADD z XX 1 b",
                    "ZSCORE z a", "ZCARD z", "ZADD z NX XX 1 a"),
            c("zset-ranges", "ZADD z 1 a 2 b 3 c 4 d", "ZRANGEBYSCORE z 2 3", "ZRANGEBYSCORE z (2 3",
                    "ZRANGEBYSCORE z 2 (3", "ZRANGEBYSCORE z 1 4 WITHSCORES", "ZRANGEBYSCORE z 1 4 LIMIT 1 2",
                    "ZCOUNT z 2 3", "ZCOUNT z -inf +inf", "ZREMRANGEBYSCORE z 2 3", "ZRANGE z 0 -1"),
            c("zset-same-score-order", "ZADD z 1 c 1 a 1 b", "ZRANGE z 0 -1", "ZRANK z b"),
            c("zset-errors", "ZADD z abc a", "ZADD z 1", "ZADD z 1 a 2", "EXISTS z", "SET s v", "ZADD s 1 a",
                    "ZSCORE missing a", "ZRANK missing a", "ZRANGE z a b", "ZSCORE z"),
            c("zset-empty-removed", "ZADD z 1 a", "ZREM z a", "EXISTS z", "ZADD z 1 a", "ZREMRANGEBYSCORE z 0 5",
                    "EXISTS z"),

            // ── HyperLogLog ────────────────────────────────────────────
            c("hll", "PFADD h a b c", "PFADD h a", "PFCOUNT h", "PFADD h2 c d", "PFCOUNT h h2", "PFMERGE m h h2",
                    "PFCOUNT m", "PFCOUNT missing"),
            c("hll-errors", "SET s v", "PFADD s a", "PFCOUNT s"),

            // ── Pub/Sub (outside subscribe mode) ───────────────────────
            c("publish", "PUBLISH ch msg"),

            // ── Phase 3: strings ───────────────────────────────────────
            c("mget-mset", "MSET a 1 b 2", "MGET a b missing", "RPUSH l x", "MGET a l", "MSET a", "MSET a 1 b",
                    "MSETNX a 9 c 3", "MSETNX c 3 d 4", "MGET a c d"),
            c("append-strlen", "APPEND s hello", "APPEND s world", "GET s", "STRLEN s", "STRLEN missing",
                    "SET t v EX 100", "APPEND t x", "TTL t", "RPUSH l x", "APPEND l y", "STRLEN l"),
            c("getset-getdel", "GETSET k v1", "GETSET k v2", "GET k", "SET t v EX 100", "GETSET t w", "TTL t",
                    "GETDEL k", "GETDEL k", "EXISTS k", "RPUSH l x", "GETDEL l", "GETSET l v"),
            c("getrange", "SET s Hello", "GETRANGE s 0 3", "GETRANGE s -3 -1", "GETRANGE s 0 -1", "GETRANGE s 10 20",
                    "GETRANGE s -1 -5", "GETRANGE s 3 1", "GETRANGE missing 0 -1", "GETRANGE s a 1"),
            c("setex", "SETEX k 100 v", "TTL k", "GET k", "PSETEX p 100000 v", "TTL p", "SETEX k 0 v",
                    "SETEX k -1 v", "SETEX k abc v", "PSETEX p 0 v", "SETEX k 10"),
            c("incrbyfloat", "SET f 10.50", "INCRBYFLOAT f 0.1", "INCRBYFLOAT f -5", "INCRBYFLOAT f 2.0e2",
                    "INCRBYFLOAT n 3", "INCRBYFLOAT n 1.5", "SET s abc", "INCRBYFLOAT s 1", "INCRBYFLOAT f abc",
                    "SET t 1 EX 100", "INCRBYFLOAT t 1", "TTL t", "INCRBYFLOAT f inf"),

            // ── Phase 3: keyspace ──────────────────────────────────────
            c("keys", "MSET user:1 a user:2 b user:10 c other d", "KEYS user:?", "KEYS user:*", "KEYS *",
                    "KEYS user:[12]", "KEYS user:[^1]", "KEYS nomatch*", "KEYS u*r:1*"),
            c("scan", "MSET a 1 b 2 c 3", "RPUSH l x", "SCAN 0", "SCAN 0 MATCH a*", "SCAN 0 COUNT 100",
                    "SCAN 0 TYPE list", "SCAN abc", "SCAN 0 COUNT 0", "SCAN 0 FOO bar"),
            c("type", "SET s v", "RPUSH l x", "HSET h f v", "SADD st m", "ZADD z 1 m", "TYPE s", "TYPE l", "TYPE h",
                    "TYPE st", "TYPE z", "TYPE missing", "PFADD hll a", "TYPE hll"),
            c("rename", "SET a 1", "EXPIRE a 100", "RENAME a b", "EXISTS a", "GET b", "TTL b", "RENAME missing x",
                    "SET c 3", "RENAME b c", "GET c", "RENAME c c", "RENAMENX c d", "SET e 5", "RENAMENX d e",
                    "RENAMENX missing z"),
            c("dbsize-unlink", "DBSIZE", "MSET a 1 b 2 c 3", "DBSIZE", "UNLINK a b missing", "DBSIZE",
                    "RANDOMKEY", "UNLINK c", "RANDOMKEY"),
            c("expireat", "SET k v", "EXPIREAT k 99999999999", "PERSIST k", "EXPIREAT k 1", "EXISTS k",
                    "EXPIREAT missing 99999999999", "EXPIREAT k abc"),
            c("select-flushdb", "SELECT 0", "SELECT 16", "SELECT abc", "SET k v", "FLUSHDB", "DBSIZE"),

            // ── Phase 3: connection ────────────────────────────────────
            c("connection", "HELLO 4", "HELLO 1", "HELLO abc", "AUTH secret", "CLIENT SETNAME app", "CLIENT GETNAME",
                    "CLIENT SETINFO LIB-NAME lettuce", "CLIENT SETINFO LIB-VER 6.5", "CLIENT SETINFO FOO x",
                    "CLIENT NOSUCH", "CLIENT SETNAME bad\nname", "CLIENT SETNAME"),

            // ── Phase 3: hashes ────────────────────────────────────────
            c("hash-more", "HSET h a 1 b 2", "HMGET h a b missing", "HMGET missing a", "HKEYS h", "HVALS h",
                    "HKEYS missing", "HSTRLEN h a", "HSTRLEN h missing", "HSETNX h a 9", "HSETNX h c 3", "HGET h c",
                    "SET s v", "HMGET s a", "HKEYS s", "HSETNX s a 1"),
            c("hincrby", "HINCRBY h n 5", "HINCRBY h n -2", "HINCRBY h n abc", "HSET h s abc", "HINCRBY h s 1",
                    "HSET h big 9223372036854775807", "HINCRBY h big 1", "HINCRBYFLOAT h f 1.5",
                    "HINCRBYFLOAT h f 0.25", "HINCRBYFLOAT h s 1", "HINCRBYFLOAT h f abc", "HINCRBY e x abc",
                    "HINCRBY fresh x abc", "EXISTS fresh"),

            // ── Phase 3: lists ─────────────────────────────────────────
            c("list-index", "RPUSH l a b c d", "LINDEX l 0", "LINDEX l -1", "LINDEX l 10", "LINDEX missing 0",
                    "LINDEX l abc", "LSET l 1 B", "LSET l -1 D", "LSET l 10 x", "LSET missing 0 x", "LRANGE l 0 -1"),
            c("list-rem-trim", "RPUSH l a b a c a", "LREM l 2 a", "LRANGE l 0 -1", "RPUSH l a", "LREM l -1 a",
                    "LRANGE l 0 -1", "LREM l 0 a", "LRANGE l 0 -1", "LREM missing 0 a", "RPUSH t 1 2 3 4 5",
                    "LTRIM t 1 -2", "LRANGE t 0 -1", "LTRIM t 5 10", "EXISTS t", "LTRIM missing 0 1"),
            c("list-pushx", "LPUSHX l a", "EXISTS l", "RPUSH l b", "LPUSHX l a", "RPUSHX l c d", "LRANGE l 0 -1",
                    "SET s v", "LPUSHX s a"),
            c("list-wrap", "RPUSH l 1 2 3 4 5 6 7 8", "LPUSH l 0", "LPUSH l -1", "RPUSH l 9", "LPOP l", "RPOP l",
                    "LPUSH l x y z", "LRANGE l 0 -1", "LINDEX l 3", "LLEN l"),

            // ── Phase 3: sets ──────────────────────────────────────────
            c("set", "SADD s a b c", "SADD s a d", "SCARD s", "SISMEMBER s a", "SISMEMBER s z", "SMEMBERS s",
                    "SMISMEMBER s a z d", "SREM s a z", "SMEMBERS s", "SCARD missing", "SMEMBERS missing"),
            c("set-empty-removed", "SADD s a", "SREM s a", "EXISTS s", "SADD s only", "SPOP s", "EXISTS s",
                    "SPOP missing", "SPOP missing 2", "SADD s one", "SRANDMEMBER s", "SRANDMEMBER s 5",
                    "SRANDMEMBER s -3", "SRANDMEMBER missing", "SRANDMEMBER s 0", "SPOP s 5", "SPOP s -1"),
            c("set-algebra", "SADD a 1 2 3", "SADD b 2 3 4", "SINTER a b", "SUNION a b", "SDIFF a b",
                    "SDIFF b a", "SINTER a missing", "SUNION a missing", "SDIFF missing a"),
            c("set-errors", "SET str v", "SADD str a", "SMEMBERS str", "SISMEMBER str a", "SADD s a", "SINTER s str",
                    "SADD s", "SCARD str"),

            // ── Phase 3: sorted sets ───────────────────────────────────
            c("zset-more", "ZINCRBY z 2 a", "ZINCRBY z 1.5 a", "ZINCRBY z -10 b", "ZADD z 1 c", "ZREVRANGE z 0 -1",
                    "ZREVRANGE z 0 1 WITHSCORES", "ZREVRANGE z -1 -1", "ZREVRANGE z 5 10", "ZREVRANK z a",
                    "ZREVRANK z b", "ZREVRANK z missing", "ZINCRBY z abc a", "SET s v", "ZINCRBY s 1 a",
                    "ZREVRANGE missing 0 -1"),

            // ── Unknown command ────────────────────────────────────────
            c("unknown", "NOSUCHCOMMAND a b")
    );

    @BeforeAll
    public static void setUp() throws IOException {
        String target = System.getProperty("compat.redis");
        assumeTrue(target != null && !target.isBlank(),
                "set -Dcompat.redis=host:port to compare against a real Redis");
        String[] hostPort = target.split(":");
        redis = new RespClient(hostPort[0], Integer.parseInt(hostPort[1]));

        ServerConfig cfg = new ServerConfig();
        cfg.setPort(0);
        cfg.setBindAddress("127.0.0.1");
        cfg.setAofEnabled(false);
        server = new RedisServer(cfg);
        server.startInBackground();
        jredis = new RespClient("127.0.0.1", server.getPort());
    }

    @AfterAll
    public static void tearDown() throws IOException {
        if (redis != null) redis.close();
        if (jredis != null) jredis.close();
        if (server != null) server.stop();
    }

    @Test
    public void compareWithRealRedis() throws IOException {
        List<String> wrong = new ArrayList<>();
        List<String> message = new ArrayList<>();
        int compared = 0;

        for (Case testCase : CASES) {
            redis.call("FLUSHALL");
            jredis.call("FLUSHALL");
            for (String[] command : testCase.commands()) {
                String expected = redis.call(command);
                String actual = jredis.call(command);
                compared++;
                if (UNORDERED.contains(command[0].toUpperCase())) {
                    expected = sortInnerList(expected);
                    actual = sortInnerList(actual);
                }
                if (expected.equals(actual) || sameTtl(command, expected, actual)) {
                    continue;
                }
                String line = "| " + testCase.name() + " | `" + String.join(" ", command) + "` | `"
                        + expected + "` | `" + actual + "` |";
                if (isError(expected) && isError(actual) && errorKind(expected).equals(errorKind(actual))) {
                    message.add(line);
                } else {
                    wrong.add(line);
                }
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("# redis-java vs Redis ").append(redis.call("INFO", "server").replaceAll(
                "(?s).*redis_version:([^\\r\\n]*).*", "$1")).append("\n\n");
        report.append(compared).append(" commands compared, ")
                .append(compared - wrong.size() - message.size()).append(" identical, ")
                .append(wrong.size()).append(" wrong, ")
                .append(message.size()).append(" with different error text.\n\n");
        appendTable(report, "Wrong replies", wrong);
        appendTable(report, "Same error kind, different text", message);

        Path out = Path.of("target", "compat-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString());
        System.out.println(report);

        if (!wrong.isEmpty() || !message.isEmpty()) {
            fail(wrong.size() + " wrong replies, " + message.size()
                    + " different error texts; see " + out.toAbsolutePath());
        }
    }

    private static void appendTable(StringBuilder report, String title, List<String> rows) {
        if (rows.isEmpty()) return;
        report.append("## ").append(title).append("\n\n");
        report.append("| Case | Command | Redis | redis-java |\n|---|---|---|---|\n");
        rows.forEach(r -> report.append(r).append('\n'));
        report.append('\n');
    }

    /** Commands whose reply order is not defined by Redis. */
    private static final java.util.Set<String> UNORDERED = java.util.Set.of(
            "KEYS", "SCAN", "SMEMBERS", "SINTER", "SUNION", "SDIFF", "HKEYS", "HVALS");

    /** Sorts the items of the innermost list in a printed reply. */
    private static String sortInnerList(String reply) {
        int close = reply.indexOf(']');
        if (close < 0) return reply;
        int open = reply.lastIndexOf('[', close);
        String inner = reply.substring(open + 1, close);
        if (inner.isEmpty()) return reply;
        List<String> items = new ArrayList<>(List.of(inner.split(", ")));
        java.util.Collections.sort(items);
        return reply.substring(0, open + 1) + String.join(", ", items) + reply.substring(close);
    }

    /** TTL replies may differ by one second because the two calls are not simultaneous. */
    private static boolean sameTtl(String[] command, String expected, String actual) {
        if (!command[0].equalsIgnoreCase("TTL")) return false;
        if (!expected.startsWith(":") || !actual.startsWith(":")) return false;
        long a = Long.parseLong(expected.substring(1));
        long b = Long.parseLong(actual.substring(1));
        return a > 0 && b > 0 && Math.abs(a - b) <= 1;
    }

    private static boolean isError(String reply) {
        return reply.startsWith("-");
    }

    private static String errorKind(String reply) {
        int space = reply.indexOf(' ');
        return space < 0 ? reply : reply.substring(0, space);
    }

    /** Minimal RESP2 client that returns replies in a printable canonical form. */
    static final class RespClient implements AutoCloseable {
        private final Socket socket;
        private final OutputStream out;
        private final InputStream in;

        RespClient(String host, int port) throws IOException {
            socket = new Socket(host, port);
            socket.setSoTimeout(5_000);
            out = socket.getOutputStream();
            in = new BufferedInputStream(socket.getInputStream());
        }

        String call(String... args) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            buf.writeBytes(("*" + args.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            for (String arg : args) {
                byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
                buf.writeBytes(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.UTF_8));
                buf.writeBytes(bytes);
                buf.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(buf.toByteArray());
            out.flush();
            try {
                return read();
            } catch (java.net.SocketTimeoutException e) {
                return "<no reply>";
            }
        }

        private String read() throws IOException {
            int type = in.read();
            if (type < 0) throw new IOException("connection closed");
            String line = readLine();
            switch (type) {
                case '+':
                case '-':
                case ':':
                    return (char) type + line;
                case '$': {
                    int len = Integer.parseInt(line);
                    if (len < 0) return "(nil)";
                    byte[] data = in.readNBytes(len);
                    readLine();
                    return "\"" + new String(data, StandardCharsets.UTF_8) + "\"";
                }
                case '*': {
                    int len = Integer.parseInt(line);
                    if (len < 0) return "(nil array)";
                    StringBuilder sb = new StringBuilder("[");
                    for (int i = 0; i < len; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(read());
                    }
                    return sb.append(']').toString();
                }
                default:
                    return "<unknown type " + (char) type + line + ">";
            }
        }

        private String readLine() throws IOException {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\r') {
                    in.read(); // '\n'
                    break;
                }
                sb.append((char) b);
            }
            return sb.toString();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
