package ai.chat2db.plugin.bigquery;

import ai.chat2db.spi.ISqlBuilder;
import ai.chat2db.spi.model.request.PageLimitRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BigQueryPaginationTest {

    private final ISqlBuilder builder = new BigQueryPlugin().getSqlBuilder();

    @Test
    void appendsGoogleSqlPaginationAfterTheQuery() {
        String sql = "SELECT id FROM `my-project.dataset.events` ORDER BY id -- ordered";
        assertEquals(sql + "\n LIMIT 10", page(sql, 0, 10));
        assertEquals(sql + "\n LIMIT 10 OFFSET 20", page(sql, 20, 10));
    }

    @Test
    void preservesDefaultBoundsNormalization() {
        assertEquals("SELECT 1\n LIMIT 1", page("SELECT 1", -1, 0));
        assertEquals("SELECT 1\n LIMIT 1 OFFSET 5", page("SELECT 1", 5, -1));
    }

    @Test
    void keepsLargeOffsetsIndependentOfPageSize() {
        assertEquals("SELECT 1\n LIMIT 10 OFFSET 2147483647", page("SELECT 1", Integer.MAX_VALUE, 10));
    }

    private String page(String sql, int offset, int pageSize) {
        return builder.dql().buildPageLimit(PageLimitRequest.builder()
                .sql(sql).offset(offset).pageSize(pageSize).build());
    }
}
