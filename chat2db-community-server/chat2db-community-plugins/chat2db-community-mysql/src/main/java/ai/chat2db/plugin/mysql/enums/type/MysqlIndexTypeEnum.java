package ai.chat2db.plugin.mysql.enums.type;

import ai.chat2db.plugin.mysql.MysqlIndexExpressionValidator;
import ai.chat2db.plugin.mysql.MysqlSqlGuards;
import ai.chat2db.plugin.mysql.identifier.MysqlIdentifierProcessor;
import ai.chat2db.community.domain.api.enums.plugin.EditStatusEnum;
import ai.chat2db.community.domain.api.model.metadata.IndexType;
import ai.chat2db.community.domain.api.model.metadata.TableIndex;
import ai.chat2db.community.domain.api.model.metadata.TableIndexColumn;
import lombok.Getter;
import ai.chat2db.spi.constant.SQLConstants;
import org.apache.commons.lang3.StringUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import static ai.chat2db.plugin.mysql.constant.MysqlSqlConstants.SQL_COMMENT_SPACE_SINGLE_QUOTE;
import static ai.chat2db.plugin.mysql.constant.MysqlSqlConstants.SQL_DROP_PRIMARY_KEY;
import static ai.chat2db.plugin.mysql.constant.MysqlSqlConstants.SQL_INVISIBLE;
import static ai.chat2db.plugin.mysql.constant.MysqlSqlConstants.SQL_ALTER_INDEX;
import static ai.chat2db.plugin.mysql.constant.MysqlSqlConstants.SQL_VISIBLE;

@Getter
public enum MysqlIndexTypeEnum {

    PRIMARY_KEY("Primary", "PRIMARY KEY"),

    NORMAL("Normal", "INDEX"),

    UNIQUE("Unique", "UNIQUE INDEX"),

    FULLTEXT("Fulltext", "FULLTEXT INDEX"),

    SPATIAL("Spatial", "SPATIAL INDEX");


    private String name;


    private String keyword;

    public void setIndexType(IndexType indexType) {
        this.indexType = indexType;
    }

    private IndexType indexType;

    MysqlIndexTypeEnum(String name, String keyword) {
        this.name = name;
        this.keyword = keyword;
        this.indexType = new IndexType(name);
    }


    public static MysqlIndexTypeEnum getByType(String type) {
        for (MysqlIndexTypeEnum value : MysqlIndexTypeEnum.values()) {
            if (value.name.equalsIgnoreCase(type)) {
                return value;
            }
        }
        return null;
    }

    public String buildIndexScript(TableIndex tableIndex) {
        StringBuilder script = new StringBuilder();

        script.append(keyword);

        String indexName = buildIndexName(tableIndex);
        if (StringUtils.isNotBlank(indexName)) {
            script.append(" ").append(indexName);
        }

        script.append(" ").append(buildIndexColumn(tableIndex));

        String indexMethod = buildIndexMethod(tableIndex);
        if (StringUtils.isNotBlank(indexMethod)) {
            script.append(" ").append(indexMethod);
        }

        String indexComment = buildIndexComment(tableIndex);
        if (StringUtils.isNotBlank(indexComment)) {
            script.append(" ").append(indexComment);
        }

        if (tableIndex.getVisible() != null && !tableIndex.getVisible()
                && !PRIMARY_KEY.equals(this)) {
            script.append(SQLConstants.SPACE).append(SQL_INVISIBLE);
        }

        return script.toString();
    }

    private String buildIndexMethod(TableIndex tableIndex) {
        if (!PRIMARY_KEY.equals(this) && !NORMAL.equals(this) && !UNIQUE.equals(this)) {
            return StringUtils.EMPTY;
        }
        String method = tableIndex.getMethod();
        if (!"BTREE".equalsIgnoreCase(method) && !"HASH".equalsIgnoreCase(method)) {
            return StringUtils.EMPTY;
        }
        return "USING " + method.toUpperCase(Locale.ROOT);
    }

    private String buildIndexComment(TableIndex tableIndex) {
        if(StringUtils.isBlank(tableIndex.getComment())){
            return "";
        }else {
            return StringUtils.join(SQL_COMMENT_SPACE_SINGLE_QUOTE, MysqlIdentifierProcessor.INSTANCE.escapeString(tableIndex.getComment()),"'");
        }

    }

    private String buildIndexColumn(TableIndex tableIndex) {
        if (tableIndex.getColumnList() == null || tableIndex.getColumnList().isEmpty()) {
            throw new IllegalArgumentException("Missing MySQL index key parts");
        }
        StringJoiner parts = new StringJoiner(",", "(", ")");
        boolean hasArray = false;
        for (TableIndexColumn column : tableIndex.getColumnList()) {
            String part;
            boolean prefix = column.getSubPart() != null && column.getSubPart() > 0;
            if (column.getExpression() != null) {
                if ((this != NORMAL && this != UNIQUE) || column.getColumnName() != null || prefix) {
                    throw new IllegalArgumentException("Invalid functional index key part");
                }
                String expression = MysqlIndexExpressionValidator.validate(column.getExpression());
                if (MysqlIndexExpressionValidator.isMultiValued(expression)) {
                    if (hasArray || StringUtils.isNotBlank(column.getAscOrDesc())) {
                        throw new IllegalArgumentException("Only one unordered array key part is allowed per index");
                    }
                    hasArray = true;
                }
                part = "(" + expression + ")";
            } else {
                if (StringUtils.isBlank(column.getColumnName())) {
                    throw new IllegalArgumentException("Missing MySQL index column name");
                }
                part = MysqlIdentifierProcessor.INSTANCE.quoteIdentifierAlways(column.getColumnName());
                if (prefix) {
                    part += "(" + column.getSubPart() + ")";
                }
            }
            if (StringUtils.isNotBlank(column.getAscOrDesc()) && this != PRIMARY_KEY) {
                part += " " + MysqlSqlGuards.requireAscOrDesc(column.getAscOrDesc());
            }
            parts.add(part);
        }
        return parts.toString();
    }

    private String buildIndexName(TableIndex tableIndex) {
        if(this.equals(PRIMARY_KEY)){
            return "";
        }else {
            return MysqlIdentifierProcessor.INSTANCE.quoteIdentifierAlways(tableIndex.getName());
        }
    }

    public String buildModifyIndex(TableIndex tableIndex) {
        if (EditStatusEnum.DELETE.name().equals(tableIndex.getEditStatus())) {
            return buildDropIndex(tableIndex);
        }
        if (EditStatusEnum.MODIFY.name().equals(tableIndex.getEditStatus())) {
            return StringUtils.join(buildDropIndex(tableIndex),",\n", "ADD ", buildIndexScript(tableIndex));
        }
        if (EditStatusEnum.ADD.name().equals(tableIndex.getEditStatus())) {
            return StringUtils.join("ADD ", buildIndexScript(tableIndex));
        }
        return "";
    }

    public String buildAlterIndexVisibility(TableIndex tableIndex) {
        String visibility = Boolean.FALSE.equals(tableIndex.getVisible()) ? SQL_INVISIBLE : SQL_VISIBLE;
        return StringUtils.join(SQL_ALTER_INDEX,
                MysqlIdentifierProcessor.INSTANCE.quoteIdentifierAlways(tableIndex.getName()),
                SQLConstants.SPACE, visibility);
    }

    private String buildDropIndex(TableIndex tableIndex) {
        if (MysqlIndexTypeEnum.PRIMARY_KEY.getName().equals(tableIndex.getType())) {
            return StringUtils.join(SQL_DROP_PRIMARY_KEY);
        }
        return StringUtils.join("DROP INDEX ", MysqlIdentifierProcessor.INSTANCE.quoteIdentifierAlways(tableIndex.getOldName()));
    }
    public static List<IndexType> getIndexTypes() {
        return Arrays.asList(MysqlIndexTypeEnum.values()).stream().map(MysqlIndexTypeEnum::getIndexType).collect(java.util.stream.Collectors.toList());
    }
}
