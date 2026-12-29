package com.onebuild.git;

import com.onebuild.common.ApiException;
import com.onebuild.project.Project;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BranchCacheServiceTest {

    private GitService gitService;
    private BranchCacheService cacheService;
    private Project remote;
    private Project local;

    @BeforeEach
    void setUp() {
        gitService = mock(GitService.class);
        cacheService = new BranchCacheService(gitService);
        remote = new Project();
        remote.setId(7L);
        remote.setRepoType("GIT_HTTP");
        local = new Project();
        local.setId(8L);
        local.setRepoType("FILE_PATH");
        when(gitService.isRemote(remote)).thenReturn(true);
        when(gitService.isRemote(local)).thenReturn(false);
    }

    @Test
    void remoteFirstCallCachesAndReuses() {
        List<BranchInfo> first = List.of(new BranchInfo("dev", 100L, "2026-01-01 00:00:00", "a"));
        when(gitService.listBranches(remote)).thenReturn(first);

        assertEquals(first, cacheService.list(remote));
        assertNotNull(cacheService.fetchedAt(7L));
        assertEquals(first, cacheService.list(remote));
        verify(gitService, times(1)).listBranches(remote);

        List<BranchInfo> returned = cacheService.list(remote);
        returned.add(new BranchInfo("extra", 1L, "t", "b"));
        assertEquals(1, cacheService.snapshot(7L).branches().size());
    }

    @Test
    void filePathReadsDirectlyWithoutCaching() {
        BranchInfo branch = new BranchInfo("master", 100L, "t", "a");
        when(gitService.listBranches(local)).thenReturn(List.of(branch));

        assertEquals(List.of(branch), cacheService.list(local));
        assertEquals(List.of(branch), cacheService.list(local));
        assertNull(cacheService.snapshot(8L));
        verify(gitService, times(2)).listBranches(local);
    }

    @Test
    void refreshUpdatesCacheAndInvalidateRemoves() {
        BranchInfo old = new BranchInfo("dev", 100L, "t1", "a");
        BranchInfo fresh = new BranchInfo("dev", 200L, "t2", "a");
        when(gitService.listBranches(remote)).thenReturn(List.of(old)).thenReturn(List.of(fresh));

        cacheService.list(remote);
        assertEquals(List.of(fresh), cacheService.refresh(remote));
        assertEquals(List.of(fresh), cacheService.list(remote));
        cacheService.invalidate(7L);
        assertNull(cacheService.snapshot(7L));
        verify(gitService, times(2)).listBranches(remote);
    }

    @Test
    void failedRefreshKeepsOldCacheAndThrowsMaskedError() {
        BranchInfo old = new BranchInfo("dev", 100L, "t1", "a");
        when(gitService.listBranches(remote))
                .thenReturn(new ArrayList<>(List.of(old)))
                .thenThrow(ApiException.badRequest("fetch 失败: token=abc123"));

        cacheService.list(remote);
        LocalDateTime before = cacheService.fetchedAt(7L);
        ApiException ex = assertThrows(ApiException.class, () -> cacheService.refresh(remote));
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("已保留旧列表"));
        assertTrue(!ex.getMessage().contains("abc123"));
        assertEquals(List.of(old), cacheService.list(remote));
        assertEquals(before, cacheService.fetchedAt(7L));
    }
}
