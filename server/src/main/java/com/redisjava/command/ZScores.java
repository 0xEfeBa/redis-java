package com.redisjava.command;

/**
 * Score parsing and formatting shared by the sorted-set commands, following
 * Redis's rules.
 */
final class ZScores {

    static final byte[] ERR_MIN_MAX = "-ERR min or max is not a float\r\n".getBytes();

    private ZScores() {
    }

    /**
     * Parses a range bound of ZRANGEBYSCORE, ZCOUNT and ZREMRANGEBYSCORE:
     * a number, {@code -inf}/{@code +inf}/{@code inf}, optionally prefixed with
     * {@code (} for an exclusive bound.
     *
     * @param data  Bound bytes.
     * @param isMin true for the lower bound.
     * @return the inclusive bound to use, or null if invalid.
     */
    static Double parseBound(byte[] data, boolean isMin) {
        if (data == null || data.length == 0) return null;
        boolean exclusive = data[0] == '(';
        byte[] number = exclusive ? java.util.Arrays.copyOfRange(data, 1, data.length) : data;
        Double value = ZAddCommand.parseScore(number);
        if (value == null) return null;
        if (!exclusive || Double.isInfinite(value)) {
            return exclusive && value == (isMin ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY)
                    ? (isMin ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY) : value;
        }
        // An exclusive bound equals the next representable double: exact, no epsilon
        return isMin ? Math.nextUp(value) : Math.nextDown(value);
    }

    /**
     * Formats a score as Redis replies it: {@code inf}/{@code -inf}, integers
     * without a decimal point, other numbers in their shortest form.
     */
    static String format(double score) {
        if (score == Double.POSITIVE_INFINITY) return "inf";
        if (score == Double.NEGATIVE_INFINITY) return "-inf";
        if (score == Math.rint(score) && Math.abs(score) < 1e17) {
            return Long.toString((long) score);
        }
        String s = Double.toString(score);
        int e = s.indexOf('E');
        if (e < 0) return s;
        // Java "1.5E20" → Redis "1.5e+20"; Java "1.0E-5" → Redis "1e-05"
        String mantissa = s.substring(0, e);
        if (mantissa.endsWith(".0")) mantissa = mantissa.substring(0, mantissa.length() - 2);
        int exp = Integer.parseInt(s.substring(e + 1));
        return mantissa + "e" + (exp < 0 ? "-" : "+") + (Math.abs(exp) < 10 ? "0" : "") + Math.abs(exp);
    }
}
