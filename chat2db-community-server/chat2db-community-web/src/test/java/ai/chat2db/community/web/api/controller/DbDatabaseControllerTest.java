package ai.chat2db.community.web.api.controller;

import ai.chat2db.community.domain.api.model.request.datasource.DbDatabaseCreateRequest;
import ai.chat2db.community.domain.api.service.db.IDbDatabaseService;
import ai.chat2db.community.web.api.config.exception.EasyControllerExceptionHandler;
import ai.chat2db.community.web.api.converter.db.DatabaseConverter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class DbDatabaseControllerTest {
    private static final String MODIFY = "/api/rdb/database/modify_database";
    private final IDbDatabaseService service = mock(IDbDatabaseService.class);

    private MockMvc controller() {
        DbDatabaseController controller = new DbDatabaseController();
        controller.databaseConverter = Mappers.getMapper(DatabaseConverter.class);
        ReflectionTestUtils.setField(controller, "databaseService", service);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new EasyControllerExceptionHandler()).build();
    }

    @Test
    void modifyPreservesSourceTargetAndDatasource() throws Exception {
        controller().perform(post(MODIFY).contentType(MediaType.APPLICATION_JSON).content("""
                {"dataSourceId":42,"databaseName":"Old DB","newDatabaseName":"New DB"}
                """)).andExpect(jsonPath("$.success").value(true));

        ArgumentCaptor<DbDatabaseCreateRequest> param = ArgumentCaptor.forClass(DbDatabaseCreateRequest.class);
        verify(service).modifyDatabase(param.capture());
        assertEquals("Old DB", param.getValue().getName());
        assertEquals("New DB", param.getValue().getNewName());
        assertEquals(42L, param.getValue().getDataSourceId());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"dataSourceId\":42,\"databaseName\":\"old\"}",
            "{\"dataSourceId\":42,\"newDatabaseName\":\"new\"}",
            "{\"dataSourceId\":42,\"databaseName\":\"old\",\"newDatabaseName\":\" \"}",
            "{\"dataSourceId\":42,\"databaseName\":\" \",\"newDatabaseName\":\"new\"}"})
    void rejectsMissingAndBlankNamesBeforeCallingService(String body) throws Exception {
        controller().perform(post(MODIFY).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("common.paramError"));
        verifyNoInteractions(service);
    }
}
