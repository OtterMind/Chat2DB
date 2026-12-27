package ai.chat2db.plugin.bigquery.builder;

import ai.chat2db.spi.DefaultSqlBuilder;
import ai.chat2db.spi.constant.SQLConstants;
import ai.chat2db.spi.model.request.PageLimitRequest;

public final class BigQuerySqlBuilder extends DefaultSqlBuilder {

    @Override
    public String buildPageLimit(PageLimitRequest request) {
        String sql = request.getSql() + SQLConstants.LINE_SEPARATOR_LIMIT_SQL + Math.max(1, request.getPageSize());
        int offset = request.getOffset();
        return offset > 0 ? sql + SQLConstants.OFFSET_SQL + offset : sql;
    }
}
