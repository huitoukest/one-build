package com.onebuild.git;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitErrorMapperTest {

    @Test
    void classifiesHttpsAuthFailure() {
        String text = describe("remote: Authentication failed for 'http://127.0.0.1:1/repo.git'", "GIT_HTTP");
        assertTrue(text.contains("远程认证失败"), text);
    }

    @Test
    void classifiesSshAuthenticationAndHostKey() {
        assertTrue(describe("Permission denied (publickey).", "GIT_SSH").contains("SSH 认证失败"));
        assertTrue(describe("Host key verification failed.", "GIT_SSH").contains("SSH 认证失败"));
        assertTrue(describe("REMOTE HOST IDENTIFICATION HAS CHANGED!", "GIT_SSH").contains("SSH 认证失败"));
    }

    @Test
    void classifiesNetworkAndTimeout() {
        assertTrue(describe("Could not resolve host: example.invalid", "GIT_HTTP")
                .contains("无法连接远程仓库"));
        assertTrue(describe("fatal: unable to access: Failed to connect", "GIT_HTTP")
                .contains("无法连接远程仓库"));
        assertTrue(describe("deadline exceeded\n[命令超时]", "GIT_HTTP").contains("无法连接远程仓库"));
    }

    @Test
    void classifiesPushRejectionAndRepoNotFound() {
        assertTrue(describe("[remote rejected] master -> master (pre-receive hook declined)", "GIT_HTTP")
                .contains("推送被拒绝"));
        assertTrue(describe("error: denyCurrentBranch", "GIT_HTTP").contains("推送被拒绝"));
        assertTrue(describe("remote: Repository not found", "GIT_HTTP").contains("仓库不存在"));
    }

    @Test
    void fallbackContainsScrubbedSummaryAndExitCode() {
        GitResult result = new GitResult(1, "fatal: bad token abc123XYZ here");
        String text = GitErrorMapper.describe(result, "GIT_HTTP", List.of("abc123XYZ"), "克隆仓库失败");
        assertTrue(text.contains("退出码 1"), text);
        assertTrue(text.contains("克隆仓库失败"), text);
        assertFalse(text.contains("abc123XYZ"), text);
        assertTrue(text.contains("***"), text);
    }

    @Test
    void scrubRemovesSecretsAndGenericPatterns() {
        String text = GitErrorMapper.scrub("token=topsecret Authorization: Bearer abc", List.of("topsecret"));
        assertFalse(text.contains("topsecret"), text);
        assertFalse(text.contains("Bearer abc"), text);
        assertTrue(text.contains("***"), text);
    }

    private static String describe(String output, String repoType) {
        return GitErrorMapper.describe(new GitResult(128, output), repoType, List.of(), "git 操作");
    }
}
