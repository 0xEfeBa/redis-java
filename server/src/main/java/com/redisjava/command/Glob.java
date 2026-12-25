package com.redisjava.command;

/**
 * Redis glob-style pattern matching (KEYS, SCAN MATCH): {@code *}, {@code ?},
 * {@code [abc]}, {@code [^a-z]} and {@code \} escapes.
 */
final class Glob {

    private Glob() {
    }

    static boolean matches(byte[] pattern, byte[] text) {
        return match(pattern, 0, text, 0);
    }

    private static boolean match(byte[] p, int pi, byte[] s, int si) {
        while (pi < p.length) {
            byte c = p[pi];
            switch (c) {
                case '*':
                    while (pi + 1 < p.length && p[pi + 1] == '*') pi++;
                    if (pi + 1 == p.length) return true;
                    for (int k = si; k <= s.length; k++) {
                        if (match(p, pi + 1, s, k)) return true;
                    }
                    return false;
                case '?':
                    if (si >= s.length) return false;
                    si++;
                    break;
                case '[': {
                    if (si >= s.length) return false;
                    pi++;
                    boolean not = pi < p.length && p[pi] == '^';
                    if (not) pi++;
                    boolean found = false;
                    while (pi < p.length && p[pi] != ']') {
                        if (p[pi] == '\\' && pi + 1 < p.length) {
                            pi++;
                            if (p[pi] == s[si]) found = true;
                        } else if (pi + 2 < p.length && p[pi + 1] == '-' && p[pi + 2] != ']') {
                            int lo = p[pi] & 0xff;
                            int hi = p[pi + 2] & 0xff;
                            if (lo > hi) { int t = lo; lo = hi; hi = t; }
                            int ch = s[si] & 0xff;
                            if (ch >= lo && ch <= hi) found = true;
                            pi += 2;
                        } else if (p[pi] == s[si]) {
                            found = true;
                        }
                        pi++;
                    }
                    if (not) found = !found;
                    if (!found) return false;
                    si++;
                    break; // pi points at ']' (or the end), skipped below
                }
                case '\\':
                    if (pi + 1 < p.length) pi++;
                    // fall through: match the escaped byte literally
                default:
                    if (si >= s.length || p[pi] != s[si]) return false;
                    si++;
                    break;
            }
            pi++;
        }
        return si == s.length;
    }
}
