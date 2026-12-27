package ai.chat2db.community.web.api.model.request.db;

import ai.chat2db.community.web.api.model.request.data.source.DataSourceBaseRequest;
import jakarta.validation.constraints.NotBlank;

import lombok.Data;


@Data
public class UpdateDatabaseRequest extends DataSourceBaseRequest {

    @NotBlank
    private String newDatabaseName;

    @Override
    @NotBlank
    public String getDatabaseName() {
        return super.getDatabaseName();
    }
}
