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
    public static final String SQL_CREATE_UNIQUE_INDEX = "CREATE UNIQUE%s INDEX %s ON %s (%s)%s;";
    public static final String SQL_NULLS_NOT_DISTINCT = " NULLS NOT DISTINCT";
    public static final String SQL_NULLS_ALL_DISTINCT = " NULLS ALL DISTINCT";
    public static final String SQL_NULLS_DISTINCT = " NULLS DISTINCT";
    public static final String SQL_INCLUDE = " INCLUDE (%s)";
    public static final String SQL_PRIMARY_KEY = "CONSTRAINT %s PRIMARY KEY";
    public static final String SQL_UNIQUE_KEY = "CONSTRAINT %s UNIQUE";
    public static final String SQL_ADD_CONSTRAINT = "ALTER TABLE %s ADD %s (%s)%s;";
    public static final String SQL_INDEX = " INDEX ";
    public static final String SQL_DESC = " DESC";
    // Probe the active catalog rather than the driver version: H2 2.x can expose legacy metadata.
    public static final String INDEX_METADATA_SQL = "SELECT * FROM INFORMATION_SCHEMA.INDEXES WHERE 1 = 0";
    public static final String KEY_CONSTRAINTS_SQL = """
        SELECT I.*, C.CONSTRAINT_NAME, C.CONSTRAINT_TYPE, U.COLUMN_NAME
        FROM INFORMATION_SCHEMA.INDEXES I
        LEFT JOIN INFORMATION_SCHEMA.TABLE_CONSTRAINTS C
          ON C.TABLE_SCHEMA = I.TABLE_SCHEMA AND C.TABLE_NAME = I.TABLE_NAME AND C.INDEX_NAME = I.INDEX_NAME
          AND C.CONSTRAINT_TYPE IN ('PRIMARY KEY', 'UNIQUE')
        LEFT JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE U
          ON U.CONSTRAINT_SCHEMA = C.CONSTRAINT_SCHEMA AND U.CONSTRAINT_NAME = C.CONSTRAINT_NAME
        WHERE I.TABLE_SCHEMA = ? AND I.TABLE_NAME = ?
        ORDER BY C.CONSTRAINT_TYPE, C.CONSTRAINT_NAME, U.ORDINAL_POSITION
        """;
    // H2 1.4 has no INDEX_NAME on either TABLE_CONSTRAINTS or KEY_COLUMN_USAGE.
    public static final String LEGACY_KEY_CONSTRAINTS_SQL = """
        SELECT DISTINCT C.CONSTRAINT_NAME, C.CONSTRAINT_TYPE, C.UNIQUE_INDEX_NAME AS INDEX_NAME,
                        I.IS_GENERATED, U.COLUMN_NAME, U.ORDINAL_POSITION
        FROM INFORMATION_SCHEMA.CONSTRAINTS C
        JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE U USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
        JOIN INFORMATION_SCHEMA.INDEXES I
          ON I.TABLE_SCHEMA = C.TABLE_SCHEMA AND I.TABLE_NAME = C.TABLE_NAME AND I.INDEX_NAME = C.UNIQUE_INDEX_NAME
        WHERE C.TABLE_SCHEMA = ? AND C.TABLE_NAME = ? AND C.CONSTRAINT_TYPE IN ('PRIMARY KEY', 'UNIQUE')
        ORDER BY C.CONSTRAINT_TYPE, C.CONSTRAINT_NAME, U.ORDINAL_POSITION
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
