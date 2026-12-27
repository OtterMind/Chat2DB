package ai.chat2db.community.web.api.converter.db;

import ai.chat2db.community.domain.api.model.metadata.Database;
import ai.chat2db.community.domain.api.model.request.datasource.DbDatabaseCreateRequest;
import ai.chat2db.community.web.api.model.request.db.DatabaseCreateRequest;
import ai.chat2db.community.web.api.model.request.db.UpdateDatabaseRequest;
import org.apache.commons.lang3.StringUtils;
import org.mapstruct.BeanMapping;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

@Mapper(componentModel = "spring")
public abstract class DatabaseConverter {

    public abstract Database request2param(DatabaseCreateRequest request);

    @BeanMapping(ignoreByDefault = true)
    @Mapping(target = "dataSourceId", source = "dataSourceId")
    @Mapping(target = "name", source = "databaseName")
    @Mapping(target = "newName", source = "newDatabaseName")
    public abstract DbDatabaseCreateRequest updateRequest2param(UpdateDatabaseRequest request);

    public Database createRequest2param(DatabaseCreateRequest request) {
        Database database = request2param(request);
        if (database != null && StringUtils.isBlank(database.getName())) {
            database.setName(request.getDatabaseName());
        }
        return database;
    }
}
