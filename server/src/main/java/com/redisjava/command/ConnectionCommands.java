package com.redisjava.command;

import com.redisjava.network.Connection;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.is;
import static com.redisjava.command.Cmd.str;

/**
 * HELLO, CLIENT, AUTH, QUIT and COMMAND: what client libraries (Lettuce, Jedis,
 * redis-cli) send when they connect. Only RESP2 is spoken.
 */
final class ConnectionCommands {

    /** The Redis version reported to clients. */
    static final String VERSION = "7.4.0";

    private ConnectionCommands() {
    }

    static void register(Map<String, Command> m) {
        m.put("HELLO", Cmd.read((c, a) -> {
            int i = 1;
            if (a.length > 1) {
                Long version = IncrCommand.parseStrictLong(arg(a, 1));
                if (version == null) {
                    error(c, "ERR Protocol version is not an integer or out of range");
                    return;
                }
                if (version != 2) {
                    // RESP3 is not implemented; clients then fall back to RESP2
                    error(c, "NOPROTO unsupported protocol version");
                    return;
                }
                i = 2;
            }
            byte[] name = null;
            for (; i < a.length; i++) {
                if (is(a, i, "AUTH") && i + 2 < a.length) {
                    i += 2; // no users or passwords: every login is accepted
                } else if (is(a, i, "SETNAME") && i + 1 < a.length) {
                    name = arg(a, ++i);
                    if (!validName(name)) {
                        error(c, "ERR Client names cannot contain spaces, newlines or special characters.");
                        return;
                    }
                } else {
                    error(c, "ERR Syntax error in HELLO option '" + str(a, i) + "'");
                    return;
                }
            }
            if (name != null) c.setClientName(name);
            c.writeArrayStart(14);
            c.writeBulkString(bytes("server"));
            c.writeBulkString(bytes("redis"));
            c.writeBulkString(bytes("version"));
            c.writeBulkString(bytes(VERSION));
            c.writeBulkString(bytes("proto"));
            c.writeInteger(2);
            c.writeBulkString(bytes("id"));
            c.writeInteger(c.getId());
            c.writeBulkString(bytes("mode"));
            c.writeBulkString(bytes("standalone"));
            c.writeBulkString(bytes("role"));
            c.writeBulkString(bytes("master"));
            c.writeBulkString(bytes("modules"));
            c.writeArrayStart(0);
        }));

        m.put("CLIENT", Cmd.read(ConnectionCommands::client));

        m.put("AUTH", Cmd.read((c, a) -> {
            if (a.length > 3) {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            if (a.length == 2) {
                error(c, "ERR AUTH <password> called without any password configured for the default user. "
                        + "Are you sure your configuration is correct?");
                return;
            }
            c.write(Responses.OK); // AUTH user pass: no ACLs, so the default user always logs in
        }));

        m.put("QUIT", Cmd.read((c, a) -> {
            c.write(Responses.OK);
            c.closeAfterReply();
        }));

        m.put("COMMAND", Cmd.read((c, a) -> {
            if (a.length == 1 || is(a, 1, "DOCS") || is(a, 1, "INFO")) {
                c.writeArrayStart(0);
            } else if (is(a, 1, "COUNT")) {
                c.writeInteger(CommandArity.count());
            } else {
                error(c, "ERR unknown subcommand '" + str(a, 1) + "'. Try COMMAND HELP.");
            }
        }));
    }

    private static void client(Connection c, com.redisjava.protocol.RespToken[] a) {
        String sub = str(a, 1);
        switch (sub.toUpperCase()) {
            case "SETNAME":
                if (a.length != 3) break;
                if (!validName(arg(a, 2))) {
                    error(c, "ERR Client names cannot contain spaces, newlines or special characters.");
                    return;
                }
                c.setClientName(arg(a, 2));
                c.write(Responses.OK);
                return;
            case "GETNAME":
                if (a.length != 2) break;
                c.writeBulkString(c.getClientName());
                return;
            case "ID":
                if (a.length != 2) break;
                c.writeInteger(c.getId());
                return;
            case "SETINFO":
                if (a.length != 4) break;
                if (!is(a, 2, "LIB-NAME") && !is(a, 2, "LIB-VER")) {
                    error(c, "ERR Unrecognized option '" + str(a, 2) + "'");
                    return;
                }
                c.write(Responses.OK);
                return;
            case "NO-EVICT":
            case "NO-TOUCH":
                if (a.length != 3) break;
                if (!is(a, 2, "ON") && !is(a, 2, "OFF")) {
                    c.write(Responses.ERR_SYNTAX);
                    return;
                }
                c.write(Responses.OK);
                return;
            default:
                error(c, "ERR unknown subcommand '" + sub + "'. Try CLIENT HELP.");
                return;
        }
        error(c, "ERR wrong number of arguments for 'client|" + sub.toLowerCase() + "' command");
    }

    private static boolean validName(byte[] name) {
        for (byte b : name) {
            if (b < '!' || b > '~') return false;
        }
        return true;
    }
}
