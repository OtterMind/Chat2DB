package ai.chat2db.plugin.mysql;

import static ai.chat2db.spi.constant.SQLConstants.CLOSE_PARENTHESIS;
import static ai.chat2db.spi.constant.SQLConstants.OPEN_PARENTHESIS;

final class MysqlIndexExpression {

    private MysqlIndexExpression() {
    }

    static String format(String raw) {
        // STATISTICS.EXPRESSION escapes the entire key, including quoted identifiers.
        // Decode one metadata layer without consuming escapes belonging to the SQL literal.
        String sql = raw.replace("\\'", "'").replace("\\\\", "\\").strip();
        return hasOuterPair(sql) ? sql : OPEN_PARENTHESIS + sql + CLOSE_PARENTHESIS;
    }

    private static boolean hasOuterPair(String sql) {
        if (!sql.startsWith(OPEN_PARENTHESIS) || !sql.endsWith(CLOSE_PARENTHESIS)) {
            return false;
        }
        // Parentheses in quoted content do not affect nesting. (a + b) * (c + d) needs a pair.
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote != '`') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i == sql.length() - 1;
            }
        }
        return false;
    }
}
