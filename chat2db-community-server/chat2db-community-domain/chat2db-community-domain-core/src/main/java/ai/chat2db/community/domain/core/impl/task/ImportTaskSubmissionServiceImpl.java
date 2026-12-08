package ai.chat2db.community.domain.core.impl.task;

import ai.chat2db.community.domain.api.model.task.ImportTaskSpec;
import ai.chat2db.community.domain.api.service.file.IImportFileStagingService;
import ai.chat2db.community.domain.api.service.task.IImportTaskSubmissionService;
import ai.chat2db.community.domain.api.service.task.TaskService;
import ai.chat2db.community.tools.exception.BusinessException;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

@Service
public class ImportTaskSubmissionServiceImpl implements IImportTaskSubmissionService {

    private static final String ERROR_UNREADABLE = "import.preview.fileUnreadable";

    private final TaskService taskService;

    private final IImportFileStagingService importFileStagingService;

    public ImportTaskSubmissionServiceImpl(TaskService taskService,
            IImportFileStagingService importFileStagingService) {
        this.taskService = taskService;
        this.importFileStagingService = importFileStagingService;
    }

    @Override
    public Long submit(ImportTaskSpec spec, String stagedFileId) {
        if (StringUtils.isBlank(stagedFileId)) {
            validateDesktopSourceFile(spec);
            return taskService.submitImport(spec);
        }

        File stagedFile = importFileStagingService.resolve(stagedFileId);
        importFileStagingService.claimForTask(stagedFileId);
        spec.setSourceFile(stagedFile.getAbsolutePath());
        spec.setImportFileId(stagedFileId);
        try {
            return taskService.submitImport(spec);
        } catch (RuntimeException e) {
            importFileStagingService.release(stagedFileId);
            throw e;
        }
    }

    private static void validateDesktopSourceFile(ImportTaskSpec spec) {
        if (spec == null || StringUtils.isBlank(spec.getSourceFile())) {
            throw new BusinessException(ERROR_UNREADABLE);
        }
        try {
            Path source = Path.of(spec.getSourceFile()).toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(source)) {
                throw new BusinessException(ERROR_UNREADABLE);
            }
        } catch (IOException | InvalidPathException e) {
            throw new BusinessException(ERROR_UNREADABLE, null, e);
        }
    }
}
