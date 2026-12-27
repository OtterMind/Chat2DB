package ai.chat2db.plugin.bigquery;

import ai.chat2db.plugin.bigquery.builder.BigQuerySqlBuilder;
import ai.chat2db.plugin.generic.GenericMetaData;
import ai.chat2db.spi.IDbMetaData;
import ai.chat2db.spi.ISqlBuilder;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class BigQueryMetaData extends GenericMetaData implements IDbMetaData {

    @Override
    public ISqlBuilder getSqlBuilder() {
        return new BigQuerySqlBuilder();
    }
}
