package com.redisjava.persistence;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.Dict;
import com.redisjava.datastruct.RString;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.datastruct.SkipList;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Writes the current dataset as the shortest list of commands that rebuilds
 * it, like Redis's AOF rewrite: one SET per string, HSET/RPUSH/SADD/ZADD in
 * batches of 64 items per collection, PEXPIREAT for keys with a TTL.
 * <p>
 * Bloom filters and HyperLogLogs cannot be rebuilt from their members, so they
 * are stored with the internal {@code JREDIS.RESTORE} command.
 * </p>
 */
final class AofRewriter {

    /** Items per HSET/RPUSH/SADD/ZADD, as Redis's AOF_REWRITE_ITEMS_PER_CMD. */
    private static final int ITEMS_PER_CMD = 64;

    private static final byte[] SET = bytes("SET");
    private static final byte[] PXAT = bytes("PXAT");
    private static final byte[] HSET = bytes("HSET");
    private static final byte[] RPUSH = bytes("RPUSH");
    private static final byte[] SADD = bytes("SADD");
    private static final byte[] ZADD = bytes("ZADD");
    private static final byte[] PEXPIREAT = bytes("PEXPIREAT");
    private static final byte[] RESTORE = bytes("JREDIS.RESTORE");
    private static final byte[] BLOOM = bytes("BLOOM");
    private static final byte[] HLL = bytes("HLL");

    private final OutputStream out;

    private AofRewriter(OutputStream out) {
        this.out = out;
    }

    /**
     * Writes the dataset to {@code target} and syncs it to disk.
     *
     * @return bytes written.
     */
    static long write(Db db, Path target) throws IOException {
        try (FileOutputStream file = new FileOutputStream(target.toFile());
             BufferedOutputStream buffered = new BufferedOutputStream(file, 64 * 1024)) {
            AofRewriter writer = new AofRewriter(buffered);
            db.forEachLive(writer::writeKey);
            buffered.flush();
            file.getFD().sync();
            return file.getChannel().size();
        }
    }

    private void writeKey(byte[] key, RedisObject value, long expireAtMs) throws IOException {
        boolean ttlWritten = false;
        switch (value.getType()) {
            case STRING: {
                byte[] v = ((RString) value.getValue()).getBytes();
                if (expireAtMs > 0) {
                    command(SET, key, v, PXAT, bytes(Long.toString(expireAtMs)));
                    ttlWritten = true;
                } else {
                    command(SET, key, v);
                }
                break;
            }
            case HASH: {
                List<byte[]> items = new ArrayList<>();
                for (Dict.Entry e : value.asHash().entries()) {
                    items.add(e.getKey().getBytes());
                    items.add(((RString) e.getValue().getValue()).getBytes());
                }
                batches(HSET, key, items, 2);
                break;
            }
            case LIST:
                batches(RPUSH, key, List.of(value.asList().lrange(0, -1)), 1);
                break;
            case SET: {
                List<byte[]> items = new ArrayList<>();
                for (Iterator<byte[]> it = value.asSet().iterator(); it.hasNext(); ) items.add(it.next());
                batches(SADD, key, items, 1);
                break;
            }
            case ZSET: {
                List<byte[]> items = new ArrayList<>();
                for (SkipList.ZEntry e : value.asZset().zrange(0, -1)) {
                    items.add(bytes(score(e.score)));
                    items.add(e.member);
                }
                batches(ZADD, key, items, 2);
                break;
            }
            case BLOOM:
                command(RESTORE, key, BLOOM, value.asBloom().dump());
                break;
            case HLL:
                command(RESTORE, key, HLL, value.asHll().dump());
                break;
            default:
                throw new IOException("cannot rewrite value of type " + value.getType());
        }
        if (expireAtMs > 0 && !ttlWritten) {
            command(PEXPIREAT, key, bytes(Long.toString(expireAtMs)));
        }
    }

    /** Writes {@code name key item...} commands with at most 64 items (of {@code width} args) each. */
    private void batches(byte[] name, byte[] key, List<byte[]> args, int width) throws IOException {
        int perCmd = ITEMS_PER_CMD * width;
        for (int start = 0; start < args.size(); start += perCmd) {
            int end = Math.min(args.size(), start + perCmd);
            byte[][] cmd = new byte[2 + end - start][];
            cmd[0] = name;
            cmd[1] = key;
            for (int i = start; i < end; i++) cmd[2 + i - start] = args.get(i);
            command(cmd);
        }
    }

    /** A score that parses back to exactly the same double. */
    private static String score(double d) {
        if (d == Double.POSITIVE_INFINITY) return "inf";
        if (d == Double.NEGATIVE_INFINITY) return "-inf";
        return Double.toString(d);
    }

    private void command(byte[]... args) throws IOException {
        out.write('*');
        out.write(bytes(Integer.toString(args.length)));
        out.write('\r');
        out.write('\n');
        for (byte[] a : args) {
            out.write('$');
            out.write(bytes(Integer.toString(a.length)));
            out.write('\r');
            out.write('\n');
            out.write(a);
            out.write('\r');
            out.write('\n');
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
