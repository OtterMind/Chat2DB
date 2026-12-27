package ai.chat2db.community.domain.core.impl.db;

import ai.chat2db.community.domain.api.config.DBConfig;
import ai.chat2db.community.domain.api.model.metadata.Schema;
import ai.chat2db.community.domain.api.model.request.datasource.DbDatabaseCreateRequest;
import ai.chat2db.community.tools.exception.BusinessException;
import ai.chat2db.spi.DefaultDBManager;
import ai.chat2db.spi.IDbManager;
import ai.chat2db.spi.IPlugin;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DbDatabaseServiceImplTest {

    @Test
    void renamePassesOriginalAndTargetNamesToThePluginInOrder() {
        String type = "DATABASE_RENAME_TEST";
        Connection connection = connectionWithoutUrl();
        List<String> names = new ArrayList<>();
        IPlugin previous = Chat2DBContext.PLUGIN_MAP.put(type, new IPlugin() {
            @Override
            public DBConfig getDBConfig() {
                return new DBConfig();
            }

            @Override
            public IDbManager getDbManager() {
                return new DefaultDBManager() {
                    @Override
                    public void modifyDatabase(Connection actual, String source, String target) {
                        assertSame(connection, actual);
                        names.add(source);
                        names.add(target);
                    }
                };
            }
        });
        try {
            ConnectInfo info = new ConnectInfo();
            info.setDbType(type);
            info.setConnection(connection);
            Chat2DBContext.putContext(info);
            new DbDatabaseServiceImpl().modifyDatabase(DbDatabaseCreateRequest.builder()
                    .dataSourceId(42L).name("Sales DB").newName("sales db").build());
            assertEquals(List.of("Sales DB", "sales db"), names);
        } finally {
            Chat2DBContext.removeContext();
            if (previous == null) {
                Chat2DBContext.PLUGIN_MAP.remove(type);
            } else {
                Chat2DBContext.PLUGIN_MAP.put(type, previous);
            }
        }
    }

    @Test
    void rejectsMissingOrIdenticalTargetBeforeOpeningAConnection() {
        DbDatabaseServiceImpl service = new DbDatabaseServiceImpl();
        DbDatabaseCreateRequest param = new DbDatabaseCreateRequest(42L, "app", null, null, null);
        assertEquals("common.paramError", assertThrows(BusinessException.class,
                () -> service.modifyDatabase(param)).getCode());
        param.setNewName("app");
        assertEquals("common.paramError", assertThrows(BusinessException.class,
                () -> service.modifyDatabase(param)).getCode());
    }

    @Test
    void unsupportedPluginCannotReportSuccess() {
        BusinessException error = assertThrows(BusinessException.class,
                () -> new DefaultDBManager().modifyDatabase(null, "old", "new"));
        assertEquals("database.rename.unsupported", error.getCode());
    }

    @Test
    void unsupportedJdbcUrlDoesNotDiscardSchemas() throws Throwable {
        List<Schema> schemas = new ArrayList<>();
        schemas.add(Schema.builder().name("analytics").build());
        schemas.add(Schema.builder().name("default").build());

        invokeSortSchema(new DbDatabaseServiceImpl(), schemas, connectionWithoutUrl());

        assertEquals(List.of("analytics", "default"), schemas.stream().map(Schema::getName).toList());
    }

    private static void invokeSortSchema(DbDatabaseServiceImpl service, List<Schema> schemas,
                                         Connection connection) throws Throwable {
        Method method = DbDatabaseServiceImpl.class.getDeclaredMethod("sortSchema", List.class, Connection.class);
        method.setAccessible(true);
        try {
            method.invoke(service, schemas, connection);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private static Connection connectionWithoutUrl() {
        DatabaseMetaData metaData = proxy(DatabaseMetaData.class, (proxy, method, args) -> {
            if ("getURL".equals(method.getName())) {
                throw new SQLException("Method not supported");
            }
            return defaultValue(method.getReturnType());
        });
        return proxy(Connection.class, (proxy, method, args) -> {
            if ("getMetaData".equals(method.getName())) {
                return metaData;
            }
            return defaultValue(method.getReturnType());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        return 0D;
    }
}
