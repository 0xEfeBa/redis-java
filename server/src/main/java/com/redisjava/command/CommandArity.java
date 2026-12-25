package com.redisjava.command;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Argument counts of the commands, as in Redis's command table: a positive
 * arity is the exact number of arguments (command name included), a negative
 * one the minimum. Checked once before a command runs, so every command
 * replies with Redis's exact error text.
 */
public final class CommandArity {

    private static final Map<String, Integer> ARITY = new HashMap<>();

    static {
        // connection & server
        ARITY.put("ping", -1);
        ARITY.put("echo", 2);
        ARITY.put("info", -1);
        ARITY.put("flushall", -1);
        // strings & counters
        ARITY.put("set", -3);
        ARITY.put("get", 2);
        ARITY.put("setnx", 3);
        ARITY.put("incr", 2);
        ARITY.put("incrby", 3);
        ARITY.put("decr", 2);
        ARITY.put("decrby", 3);
        // keys
        ARITY.put("del", -2);
        ARITY.put("exists", -2);
        ARITY.put("expire", -3);
        ARITY.put("pexpireat", -3);
        ARITY.put("ttl", 2);
        ARITY.put("pttl", 2);
        ARITY.put("pexpire", -3);
        ARITY.put("persist", 2);
        // hashes
        ARITY.put("hset", -4);
        ARITY.put("hmset", -4);
        ARITY.put("hget", 3);
        ARITY.put("hdel", -3);
        ARITY.put("hexists", 3);
        ARITY.put("hgetall", 2);
        ARITY.put("hlen", 2);
        // lists
        ARITY.put("lpush", -3);
        ARITY.put("rpush", -3);
        ARITY.put("lpop", -2);
        ARITY.put("rpop", -2);
        ARITY.put("llen", 2);
        ARITY.put("lrange", 4);
        // sorted sets
        ARITY.put("zadd", -4);
        ARITY.put("zrem", -3);
        ARITY.put("zrank", -3);
        ARITY.put("zrange", -4);
        ARITY.put("zscore", 3);
        ARITY.put("zcard", 2);
        ARITY.put("zrangebyscore", -4);
        ARITY.put("zremrangebyscore", 4);
        ARITY.put("zcount", 4);
        // pub/sub
        ARITY.put("subscribe", -2);
        ARITY.put("unsubscribe", -1);
        ARITY.put("publish", 3);
        // probabilistic
        ARITY.put("pfadd", -2);
        ARITY.put("pfcount", -2);
        ARITY.put("pfmerge", -2);
        ARITY.put("bf.add", 3);
        ARITY.put("bf.exists", 3);
        ARITY.put("bf.reserve", -4);
        // strings (phase 3)
        ARITY.put("mget", -2);
        ARITY.put("mset", -3);
        ARITY.put("msetnx", -3);
        ARITY.put("append", 3);
        ARITY.put("strlen", 2);
        ARITY.put("getset", 3);
        ARITY.put("getdel", 2);
        ARITY.put("getrange", 4);
        ARITY.put("setex", 4);
        ARITY.put("psetex", 4);
        ARITY.put("incrbyfloat", 3);
        // keyspace
        ARITY.put("keys", 2);
        ARITY.put("scan", -2);
        ARITY.put("type", 2);
        ARITY.put("rename", 3);
        ARITY.put("renamenx", 3);
        ARITY.put("dbsize", 1);
        ARITY.put("randomkey", 1);
        ARITY.put("unlink", -2);
        ARITY.put("expireat", -3);
        ARITY.put("flushdb", -1);
        ARITY.put("select", 2);
        // connection
        ARITY.put("hello", -1);
        ARITY.put("client", -2);
        ARITY.put("auth", -2);
        ARITY.put("quit", -1);
        ARITY.put("command", -1);
        // hashes
        ARITY.put("hmget", -3);
        ARITY.put("hkeys", 2);
        ARITY.put("hvals", 2);
        ARITY.put("hstrlen", 3);
        ARITY.put("hsetnx", 4);
        ARITY.put("hincrby", 4);
        ARITY.put("hincrbyfloat", 4);
        // lists
        ARITY.put("lindex", 3);
        ARITY.put("lset", 4);
        ARITY.put("lrem", 4);
        ARITY.put("ltrim", 4);
        ARITY.put("lpushx", -3);
        ARITY.put("rpushx", -3);
        // sets
        ARITY.put("sadd", -3);
        ARITY.put("srem", -3);
        ARITY.put("smembers", 2);
        ARITY.put("sismember", 3);
        ARITY.put("smismember", -3);
        ARITY.put("scard", 2);
        ARITY.put("spop", -2);
        ARITY.put("srandmember", -2);
        ARITY.put("sinter", -2);
        ARITY.put("sunion", -2);
        ARITY.put("sdiff", -2);
        // sorted sets
        ARITY.put("zincrby", 4);
        ARITY.put("zrevrange", -4);
        ARITY.put("zrevrank", -3);
        // persistence
        ARITY.put("bgrewriteaof", 1);
        ARITY.put("jredis.restore", 4);
    }

    /** The same arities, for lookups that allocate nothing. */
    private static final NameTable<Integer> FAST = new NameTable<>();

    static {
        ARITY.forEach(FAST::put);
    }

    private CommandArity() {
    }

    /**
     * Returns Redis's error for a wrong argument count, or null if the count is
     * valid (or the command has no arity entry).
     *
     * @param name  Command name bytes, any case.
     * @param argc  Number of arguments including the command name.
     */
    /** @return How many commands are known (COMMAND COUNT). */
    public static int count() {
        return ARITY.size();
    }

    public static byte[] check(byte[] name, int argc) {
        Integer arity = FAST.get(name, 0, name.length);
        if (arity == null) return null;
        boolean ok = arity >= 0 ? argc == arity : argc >= -arity;
        if (ok) return null;
        String lower = new String(name, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        return ("-ERR wrong number of arguments for '" + lower + "' command\r\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Returns Redis's error for an unknown command.
     *
     * @param args The command and its arguments.
     */
    public static byte[] unknownCommand(byte[][] args) {
        StringBuilder sb = new StringBuilder("-ERR unknown command '")
                .append(sanitize(args[0])).append("', with args beginning with: ");
        for (int i = 1; i < args.length; i++) {
            sb.append('\'').append(sanitize(args[i])).append("' ");
        }
        return sb.append("\r\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String sanitize(byte[] arg) {
        if (arg == null) return "";
        String s = new String(arg, 0, Math.min(arg.length, 128), StandardCharsets.UTF_8);
        return s.replace('\r', ' ').replace('\n', ' ');
    }
}
