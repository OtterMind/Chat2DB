package ai.chat2db.plugin.mysql;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLExtractExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryExpr;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Validate a single scalar key part without reformatting JSON paths or charset introducers. */
public final class MysqlIndexExpressionValidator {

    private static final int MAX_DEPTH = 64;
    private static final Pattern ARRAY_CAST = Pattern.compile("(?is)^cast\\s*\\(.*\\barray\\s*\\)$");
    private static final String SCALAR_TYPE = "(?:(?:un)?signed(?:\\s+integer)?|date|(?:datetime|time|char)"
            + "(?:\\s*\\(\\s*\\d+\\s*\\))?|decimal(?:\\s*\\(\\s*\\d+\\s*(?:,\\s*\\d+\\s*)?\\))?)";
    private static final Pattern ARRAY_TYPE = Pattern.compile("(?i)\\bas\\s+" + SCALAR_TYPE + "\\s+array\\s*\\)$");
    private static final String STRING_LITERAL = "'(?:[^'\\\\]++|\\\\.|'')*+'";
    // SHOW INDEX may prefix the literal in a DEFAULT clause with its character set.
    private static final String JSON_ACTION = "(?:^|\\s+)(?:null|error|default\\s+(?:_[a-z0-9]+)?"
            + STRING_LITERAL + ")\\s+on\\s+";
    // Druid treats JSON_VALUE as a generic function. Check the suffix separately.
    private static final Pattern JSON_OPTIONS = Pattern.compile("(?is)(?:returning\\s+(?:" + SCALAR_TYPE
            + "|double|float|json))?(?:" + JSON_ACTION + "empty)?(?:" + JSON_ACTION + "error)?(?=\\s*\\))");
    private static final Pattern TOKEN = Pattern.compile(
            STRING_LITERAL + "|`(?:[^`]++|``)*+`|[a-zA-Z0-9_$]++|\\s++|[-+*/%(),.<>!=&|^]",
            Pattern.DOTALL);
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)", Pattern.DOTALL);

    private MysqlIndexExpressionValidator() {
    }

    // SHOW INDEX can wrap arithmetic expressions. Only remove pairs that enclose the
    // entire key part, leaving (a + b) * (c + d) and quoted parentheses untouched.
    static String unwrap(String value) {
        String sql = value.trim();
        if (!sql.startsWith("(") || !sql.endsWith(")")) {
            return sql;
        }
        int[] firstClose = new int[MAX_DEPTH];
        int depth = 0;
        int end = 0;
        Matcher tokens = TOKEN.matcher(sql);
        while (tokens.region(end, sql.length()).lookingAt()) {
            char c = sql.charAt(end);
            end = tokens.end();
            if (c == '(' && ++depth > MAX_DEPTH) {
                return sql;
            }
            if (c == ')') {
                if (--depth < 0) {
                    return sql;
                }
                if (firstClose[depth] == 0) {
                    firstClose[depth] = end;
                }
            }
        }
        if (end != sql.length() || depth != 0) {
            return sql;
        }
        int start = 0;
        for (int close : firstClose) {
            if (start >= end || sql.charAt(start) != '(' || close != end) {
                break;
            }
            start++;
            end--;
            while (start < end && Character.isWhitespace(sql.charAt(start))) {
                start++;
            }
            while (start < end && Character.isWhitespace(sql.charAt(end - 1))) {
                end--;
            }
        }
        return sql.substring(start, end);
    }

    public static boolean isMultiValued(String sql) {
        return ARRAY_CAST.matcher(unwrap(sql)).matches();
    }

    public static String validate(String value) {
        String sql = unwrap(value);
        boolean array = ARRAY_CAST.matcher(sql).matches();
        String version = MysqlVersionSupport.currentMysqlVersion();
        if (!MysqlVersionSupport.supportsFunctionalIndexes(version)) {
            throw new IllegalArgumentException("Functional indexes require MySQL 8.0.13 or later");
        }
        if (array && !MysqlVersionSupport.supportsMultiValuedIndexes(version)) {
            throw new IllegalArgumentException("Multi-valued indexes require MySQL 8.0.17 or later");
        }
        StringBuilder expression = new StringBuilder();
        String input = checkTokens(sql, array, expression);
        SQLExpr parsed;
        try {
            parsed = SQLUtils.toSQLExpr(input, DbType.mysql);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid MySQL index expression", e);
        }
        if (array && (!(parsed instanceof SQLCastExpr) || !ARRAY_TYPE.matcher(sql).find())) {
            throw new IllegalArgumentException("Invalid MySQL multi-valued index cast");
        }
        if (!(parsed instanceof SQLCastExpr || parsed instanceof SQLMethodInvokeExpr || parsed instanceof SQLExtractExpr
                || parsed instanceof SQLBinaryOpExpr || parsed instanceof SQLUnaryExpr || parsed instanceof SQLCaseExpr)) {
            throw new IllegalArgumentException("Expected a scalar MySQL index expression");
        }
        var check = new ColumnCheck(version);
        parsed.accept(check);
        if (!check.hasColumn) {
            throw new IllegalArgumentException("Index expression must reference a column");
        }
        return expression.toString();
    }

    private static final class ColumnCheck extends SQLASTVisitorAdapter {
        private final String version;
        private boolean hasColumn;

        private ColumnCheck(String version) {
            this.version = version;
        }

        @Override
        public boolean visit(SQLIdentifierExpr identifier) {
            hasColumn = true;
            return false;
        }

        @Override
        public boolean visit(SQLAggregateExpr aggregate) {
            throw new IllegalArgumentException("Aggregates are not allowed in MySQL index expressions");
        }

        @Override
        public boolean visit(SQLMethodInvokeExpr method) {
            if ("JSON_VALUE".equalsIgnoreCase(method.getMethodName())
                    && !MysqlVersionSupport.supportsJsonValue(version)) {
                throw new IllegalArgumentException("JSON_VALUE requires MySQL 8.0.21 or later");
            }
            if (method.getArguments().isEmpty() || "RAND".equalsIgnoreCase(method.getMethodName())) {
                throw new IllegalArgumentException("Expected a deterministic scalar function of a column");
            }
            return true;
        }
    }

    // The parser can discard comments. Check the original tokens before embedding the
    // expression in DDL, independently bounding nesting and rejecting statement separators.
    private static String checkTokens(String sql, boolean array, StringBuilder expression) {
        Matcher tokens = TOKEN.matcher(sql);
        StringBuilder checked = new StringBuilder();
        boolean[] jsonValue = new boolean[MAX_DEPTH + 1];
        String previous = "";
        int depth = 0;
        int count = 0;
        int end = 0;
        while (tokens.region(end, sql.length()).lookingAt()) {
            String token = tokens.group();
            if ("(".equals(token)) {
                if (++depth == jsonValue.length) {
                    throw new IllegalArgumentException("MySQL index expression is too deeply nested");
                }
                jsonValue[depth] = "JSON_VALUE".equalsIgnoreCase(previous);
            } else if (")".equals(token)) {
                depth--;
            }
            if (depth < 0 || ++count > 512 || sql.startsWith("--", end) || sql.startsWith("/*", end)
                    || "SELECT".equalsIgnoreCase(token) || "ARRAY".equalsIgnoreCase(token) && (!array || depth != 1)
                    || ",".equals(token) && depth == 0) {
                throw new IllegalArgumentException("Invalid MySQL index expression");
            }
            if (jsonValue[depth] && previous.startsWith("'")
                    && ("RETURNING".equalsIgnoreCase(token) || "DEFAULT".equalsIgnoreCase(token)
                    || "NULL".equalsIgnoreCase(token) || "ERROR".equalsIgnoreCase(token))) {
                Matcher suffix = JSON_OPTIONS.matcher(sql).region(end, sql.length());
                if (!suffix.lookingAt()) {
                    throw new IllegalArgumentException("Invalid JSON_VALUE return type or options");
                }
                expression.append(normalizeQuotes(suffix.group()));
                previous = token;
                end = suffix.end();
                continue;
            }
            if (token.startsWith("'")) {
                token = normalizeQuotes(token);
            }
            if (!token.isBlank()) {
                previous = token;
            }
            expression.append(token);
            checked.append(token);
            end = tokens.end();
        }
        if (end != sql.length() || depth != 0 || count == 0) {
            throw new IllegalArgumentException("Invalid MySQL index expression");
        }
        return checked.toString();
    }

    private static String normalizeQuotes(String sql) {
        // A doubled quote stays inside the string even with NO_BACKSLASH_ESCAPES.
        return ESCAPE.matcher(sql).replaceAll(m -> "'".equals(m.group(1)) ? "''" : Matcher.quoteReplacement(m.group()));
    }
}
