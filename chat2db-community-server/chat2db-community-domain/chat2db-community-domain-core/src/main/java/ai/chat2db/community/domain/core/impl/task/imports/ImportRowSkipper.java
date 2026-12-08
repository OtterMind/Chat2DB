package ai.chat2db.community.domain.core.impl.task.imports;

import ai.chat2db.community.domain.api.model.task.ImportTaskSpec;

public final class ImportRowSkipper {

    private long remaining;

    public ImportRowSkipper(long skipRows) {
        this.remaining = Math.max(0L, skipRows);
    }

    public ImportRowSkipper(ImportTaskSpec spec) {
        this(ImportResumability.resumeOffset(spec));
    }

    public boolean skipNext() {
        if (remaining <= 0L) {
            return false;
        }
        remaining--;
        return true;
    }
}
