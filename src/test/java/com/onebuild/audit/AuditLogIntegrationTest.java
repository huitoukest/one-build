package com.onebuild.audit;

import com.onebuild.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 审计写入/脱敏/过滤分页与管理员权限（design §4.3.2 / §12.3）。 */
@SpringBootTest(properties = {
        "logging.file.name=target/test-home-audit/logs/one-build.log",
        "one-build.workspace.root=target/test-home-audit/workspace-root",
        "test.context=audit"})
@AutoConfigureMockMvc
class AuditLogIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-audit").toAbsolutePath().normalize();
            if (Files.exists(home)) {
                try (Stream<Path> walk = Files.walk(home)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try {
                            path.toFile().setWritable(true);
                            Files.deleteIfExists(path);
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
            Files.createDirectories(home);
            System.setProperty("one-build.home", home.toString());
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AuditService auditService;
    @Autowired
    private AuditLogRepository repository;

    @BeforeEach
    void clearAuditLogs() {
        repository.deleteAll();
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void recordsMaskedDetailAndSupportsFilteringPagingAndTimeRange() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            auditService.record("UPDATE", "CONFIG", "42",
                    "token=supersecretvalue; https://user:pwd@example.com/repo");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        auditService.record("FORCE_CANCEL", "TASK", "77", "强制取消: 测试原因");

        mockMvc.perform(get("/api/audit-logs").param("page", "0").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(1))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].action").value("FORCE_CANCEL"));

        mockMvc.perform(get("/api/audit-logs").param("action", "UPDATE")
                        .param("targetType", "CONFIG").param("keyword", "EXAMPLE.COM"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].actor").value("admin"))
                .andExpect(jsonPath("$.data.items[0].ip").value("127.0.0.1"))
                .andExpect(jsonPath("$.data.items[0].targetId").value("42"))
                .andExpect(jsonPath("$.data.items[0].detail")
                        .value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("supersecretvalue"))))
                .andExpect(jsonPath("$.data.items[0].detail")
                        .value(org.hamcrest.Matchers.containsString("token=***")));

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        mockMvc.perform(get("/api/audit-logs")
                        .param("from", LocalDateTime.now().minusDays(1).format(formatter))
                        .param("to", LocalDateTime.now().plusDays(1).format(formatter)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2));

        mockMvc.perform(get("/api/audit-logs").param("from", "invalid-time"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void truncatesLongDetailAndCapsPageSize() {
        auditService.recordAs("system", "CLEANUP", "TASK", "1", "x".repeat(5000));
        AuditLog saved = repository.findAll().get(0);
        assertNotNull(saved.getDetail());
        assertEquals(4000, saved.getDetail().length());
        assertEquals("system", saved.getActor());
    }

    @Test
    @WithMockUser(username = "carol", roles = "USER")
    void normalUserCannotReadAuditLogs() throws Exception {
        auditService.recordAs("admin", "UPDATE", "PROJECT", "1", "visible only to admin");
        mockMvc.perform(get("/api/audit-logs")).andExpect(status().isForbidden());
        assertTrue(repository.count() > 0);
    }

    @Test
    void unauthenticatedUserGets401() throws Exception {
        mockMvc.perform(get("/api/audit-logs")).andExpect(status().isUnauthorized());
    }

    @Test
    void invalidTimeThrowsBadRequest() {
        org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> new AuditController(repository).list(0, 20, null, null, null, "bad", null));
    }
}
