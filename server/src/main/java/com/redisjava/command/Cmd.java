package com.redisjava.command;

import com.redisjava.datastruct.RString;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.persistence.AofManager;
import com.redisjava.protocol.RespToken;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A command written as a lambda, with its flags, plus small helpers the
 * command families share.
 */
final class Cmd implements Command {

    @FunctionalInterface
    interface Body {
        void run(Connection conn, RespToken[] args);
    }

    private final Body body;
    private final boolean write;
    private final boolean denyOom;
    private final boolean propagatesItself;

    private Cmd(Body body, boolean write, boolean denyOom, boolean propagatesItself) {
        this.body = body;
        this.write = write;
        this.denyOom = denyOom;
        this.propagatesItself = propagatesItself;
    }

    /** A command that changes nothing. */
    static Cmd read(Body body) {
        return new Cmd(body, false, false, false);
    }

    /** A write that cannot grow memory; the command line goes to the AOF as is. */
    static Cmd write(Body body) {
        return new Cmd(body, true, false, false);
    }

    /** A write that may grow memory (refused when over maxmemory). */
    static Cmd grow(Body body) {
        return new Cmd(body, true, true, false);
    }

    /** A write that may grow memory and writes its own effects to the AOF. */
    static Cmd growSelf(Body body) {
        return new Cmd(body, true, true, true);
    }

    /** A write that writes its own effects to the AOF. */
    static Cmd writeSelf(Body body) {
        return new Cmd(body, true, false, true);
    }

    @Override public void execute(Connection conn, RespToken[] args) { body.run(conn, args); }
    @Override public boolean isWrite() { return write; }
    @Override public boolean denyOom() { return denyOom; }
    @Override public boolean propagatesItself() { return propagatesItself; }

    // ── shared helpers ───────────────────────────────────────────────────

    static byte[] arg(RespToken[] args, int i) {
        return args[i].getData();
    }

    static String str(RespToken[] args, int i) {
        return new String(args[i].getData(), StandardCharsets.UTF_8);
    }

    static boolean is(RespToken[] args, int i, String word) {
        return str(args, i).equalsIgnoreCase(word);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** @return The bytes of a string value. */
    static byte[] stringValue(RedisObject obj) {
        return ((RString) obj.getValue()).getBytes();
    }

    static void error(Connection conn, String message) {
        conn.writeError(message);
    }

    static void bulkArray(Connection conn, List<byte[]> items) {
        conn.writeArrayStart(items.size());
        for (byte[] item : items) {
            conn.writeBulkString(item);
        }
    }

    /** Appends a command to the AOF, if it is on. */
    static void propagate(byte[]... args) {
        AofManager aof = AofManager.getInstance();
        if (aof != null && aof.isEnabled()) {
            aof.appendCommand(args);
        }
    }

    /**
     * Parses a float the way Redis does for INCRBYFLOAT: no spaces, no NaN.
     *
     * @return the value, or null if the text is not a valid float.
     */
    static Double parseFloat(byte[] data) {
        if (data == null || data.length == 0) return null;
        String s = new String(data, StandardCharsets.US_ASCII);
        if (Character.isWhitespace(s.charAt(0)) || Character.isWhitespace(s.charAt(s.length() - 1))) {
            return null;
        }
        String lower = s.toLowerCase();
        if (lower.equals("inf") || lower.equals("+inf") || lower.equals("infinity") || lower.equals("+infinity")) {
            return Double.POSITIVE_INFINITY;
        }
        if (lower.equals("-inf") || lower.equals("-infinity")) {
            return Double.NEGATIVE_INFINITY;
        }
        if (lower.endsWith("d") || lower.endsWith("f") || lower.contains("x") || lower.contains("n")) {
            return null; // Java accepts 1d, 1f, hex and NaN; Redis does not
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Formats a float result like Redis's INCRBYFLOAT: plain digits, no trailing zeros. */
    static String formatFloat(double v) {
        if (v == 0) return "0";
        String plain = new java.math.BigDecimal(Double.toString(v)).stripTrailingZeros().toPlainString();
        return plain.equals("-0") ? "0" : plain;
    }
}
