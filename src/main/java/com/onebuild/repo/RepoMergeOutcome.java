package com.onebuild.repo;

import java.util.List;

/** Provider 无关的合并结果（Git 映射 MergeOutcome；SVN 附带修订号）。 */
public record RepoMergeOutcome(Outcome outcome, String autoBranch, List<String> conflictFiles,
                               String conflictBranch, String baseCommitSha, String autoCommitSha,
                               Long baseRevision, Long targetRevision, String log) {

    public enum Outcome {
        SUCCESS, CONFLICT, FAILED
    }

    public boolean success() {
        return outcome == Outcome.SUCCESS;
    }
}
