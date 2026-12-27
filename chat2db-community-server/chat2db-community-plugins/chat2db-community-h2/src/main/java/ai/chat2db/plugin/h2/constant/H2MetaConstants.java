package ai.chat2db.plugin.h2.constant;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.*;
import java.util.stream.Collectors;

import ai.chat2db.plugin.h2.builder.H2SqlBuilder;
import ai.chat2db.spi.IDbMetaData;
import ai.chat2db.spi.ISqlBuilder;
import ai.chat2db.spi.DefaultMetaService;
import ai.chat2db.community.domain.api.model.account.*;
import ai.chat2db.community.domain.api.config.*;
import ai.chat2db.spi.model.datasource.*;
import ai.chat2db.community.domain.api.model.form.*;
import ai.chat2db.community.domain.api.model.metadata.*;
import ai.chat2db.community.domain.api.model.result.*;
import ai.chat2db.community.domain.api.model.sql.*;
import ai.chat2db.spi.model.value.*;
import ai.chat2db.community.domain.api.model.view.*;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.spi.util.SortUtils;
import jakarta.validation.constraints.NotEmpty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;


public final class H2MetaConstants {

    public static final String SQL_COMMENT = " COMMENT '";
    public static final String SQL_CREATE_INDEX = "CREATE INDEX %s ON %s (%s);";
    public static final String SQL_CREATE_UNIQUE_INDEX = "CREATE UNIQUE INDEX %s ON %s (%s)%s;";
    public static final String SQL_INCLUDE = " INCLUDE (%s)";
    public static final String SQL_PRIMARY_KEY = "CONSTRAINT %s PRIMARY KEY";
    public static final String SQL_UNIQUE_KEY = "CONSTRAINT %s UNIQUE";
    public static final String SQL_ADD_CONSTRAINT = "ALTER TABLE %s ADD %s (%s)%s;";
    public static final String SQL_INDEX = " INDEX ";
    public static final String SQL_DESC = " DESC";
    // INDEX_NAME belongs to TABLE_CONSTRAINTS in H2 2.x and KEY_COLUMN_USAGE in legacy mode.
    // Legacy INDEXES also contains one row per column, hence DISTINCT.
    public static final String KEY_CONSTRAINTS_SQL = """
        SELECT DISTINCT K.CONSTRAINT_NAME, K.CONSTRAINT_TYPE, K.INDEX_NAME, I.IS_GENERATED,
                        K.COLUMN_NAME, K.ORDINAL_POSITION
        FROM (
            SELECT C.CONSTRAINT_NAME, C.CONSTRAINT_TYPE, C.TABLE_SCHEMA, C.TABLE_NAME,
                   INDEX_NAME, U.COLUMN_NAME, U.ORDINAL_POSITION
            FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS C
            JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE U USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
            WHERE C.TABLE_SCHEMA = ? AND C.TABLE_NAME = ? AND C.CONSTRAINT_TYPE IN ('PRIMARY KEY', 'UNIQUE')
        ) K
        JOIN INFORMATION_SCHEMA.INDEXES I USING (TABLE_SCHEMA, TABLE_NAME, INDEX_NAME)
        ORDER BY K.CONSTRAINT_TYPE, K.CONSTRAINT_NAME, K.ORDINAL_POSITION
        """;
    public static final String SQL_CREATE_TABLE = "CREATE TABLE ";
    public static final String ROUTINES_SQL = "SELECT SPECIFIC_NAME, ROUTINE_DEFINITION FROM information_schema.routines WHERE "
            + "routine_type = '%s' AND ROUTINE_SCHEMA ='%s'  AND "
            + "routine_name = '%s';";
    public static final String TRIGGER_SQL = "SELECT TRIGGER_NAME,JAVA_CLASS  FROM INFORMATION_SCHEMA.TRIGGERS where "
        + "TRIGGER_SCHEMA = '%s' AND TRIGGER_NAME = '%s';";
    public static final String TRIGGER_SQL_LIST = "SELECT TRIGGER_NAME FROM INFORMATION_SCHEMA.TRIGGERS where TRIGGER_CATALOG = '%s' AND TRIGGER_SCHEMA = '%s';";
    public static final String VIEW_SQL = "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS WHERE TABLE_CATALOG = '%s' AND TABLE_SCHEMA = '%s' "
        + "AND TABLE_NAME = '%s';";
    public static final List<String> SYSTEM_SCHEMAS = List.of("INFORMATION_SCHEMA");


    private H2MetaConstants() {
    }
}
