package com.onebuild.auth;

import com.onebuild.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "logging.file.name=target/test-home-authpwd/logs/one-build.log",
        "one-build.workspace.root=target/test-home-authpwd/workspace-root",
        "test.context=authpwd"})
@AutoConfigureMockMvc
class AuthPasswordIntegrationTest {

    static {
        try {
            Path home = Paths.get("target", "test-home-authpwd").toAbsolutePath().normalize();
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
    private AppUserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private AppProperties props;

    @BeforeEach
    void resetAdmin() {
        String username = props.getAdmin().getUsername();
        AppUser user = userRepository.findByUsername(username).orElseGet(AppUser::new);
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode("admin123"));
        user.setRole("SUPER_ADMIN");
        user.setEnabled(true);
        user.setOwnerId(0L);
        user.setSessionVersion(0);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userRepository.saveAndFlush(user);
    }

    @Test
    void superAdminPasswordIsConfigOnlyAndCannotBeChangedViaApi() throws Exception {
        MockHttpSession session = new MockHttpSession();
        login("admin", "admin123", session);

        mockMvc.perform(post("/api/auth/password").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"admin123\",\"newPassword\":\"newpass123\"}"))
                .andExpect(status().isForbidden());

        AppUser user = userRepository.findByUsername("admin").orElseThrow();
        assertTrue(passwordEncoder.matches("admin123", user.getPasswordHash()));
        assertEquals(0, user.getSessionVersion());
        login("admin", "admin123", new MockHttpSession());
    }

    @Test
    void changePasswordPersistsIncrementsVersionAndInvalidatesCurrentSession() throws Exception {
        String username = "pwd-" + System.nanoTime();
        createRegularUser(username, "admin123");
        MockHttpSession session = new MockHttpSession();
        login(username, "admin123", session);

        mockMvc.perform(post("/api/auth/password").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"admin123\",\"newPassword\":\"newpass123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        assertTrue(session.isInvalid(), "改密后当前会话应失效");
        AppUser user = userRepository.findByUsername(username).orElseThrow();
        assertTrue(passwordEncoder.matches("newpass123", user.getPasswordHash()));
        assertEquals(1, user.getSessionVersion());

        login(username, "newpass123", new MockHttpSession());
        mockMvc.perform(post("/api/auth/login").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"admin123\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(4011));
    }

    @Test
    void wrongOldPasswordIsRejectedWithoutChangingData() throws Exception {
        String username = "pwdwrong-" + System.nanoTime();
        createRegularUser(username, "admin123");
        MockHttpSession session = new MockHttpSession();
        login(username, "admin123", session);
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"wrong-pass\",\"newPassword\":\"newpass123\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(4011));

        AppUser user = userRepository.findByUsername(username).orElseThrow();
        assertTrue(passwordEncoder.matches("admin123", user.getPasswordHash()));
        assertEquals(0, user.getSessionVersion());
    }

    @Test
    void shortNewPasswordIsRejected() throws Exception {
        String username = "pwdshort-" + System.nanoTime();
        createRegularUser(username, "admin123");
        MockHttpSession session = new MockHttpSession();
        login(username, "admin123", session);
        mockMvc.perform(post("/api/auth/password").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"admin123\",\"newPassword\":\"short\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        AppUser user = userRepository.findByUsername(username).orElseThrow();
        assertTrue(passwordEncoder.matches("admin123", user.getPasswordHash()));
        assertEquals(0, user.getSessionVersion());
    }

    private void createRegularUser(String username, String password) {
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setRole("USER");
        user.setEnabled(true);
        user.setOwnerId(0L);
        user.setSessionVersion(0);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userRepository.saveAndFlush(user);
    }

    @Test
    @WithMockUser(username = "admin", roles = "SUPER_ADMIN")
    void staleSessionVersionIsRejectedAndMeReportsEightHours() throws Exception {
        AppUser admin = userRepository.findByUsername("admin").orElseThrow();
        int current = admin.getSessionVersion();

        MockHttpSession stale = new MockHttpSession();
        stale.setAttribute(SessionVersionFilter.SESSION_VERSION_ATTRIBUTE, current + 100);
        mockMvc.perform(get("/api/auth/me").session(stale))
                .andExpect(status().isUnauthorized());

        MockHttpSession fresh = new MockHttpSession();
        fresh.setAttribute(SessionVersionFilter.SESSION_VERSION_ATTRIBUTE, current);
        mockMvc.perform(get("/api/auth/me").session(fresh))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"))
                .andExpect(jsonPath("$.data.sessionTimeoutMinutes").value(480));
    }

    @Test
    void legacyMd5PasswordIsUpgradedToBcryptOnSuccessfulLogin() throws Exception {
        String username = "legacy-" + System.nanoTime();
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(new Md5SaltPasswordEncoder().encode("legacyPass123"));
        user.setRole("USER");
        user.setEnabled(true);
        user.setSessionVersion(2);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userRepository.saveAndFlush(user);

        MockHttpSession session = new MockHttpSession();
        login(username, "legacyPass123", session);
        assertEquals(2, session.getAttribute(SessionVersionFilter.SESSION_VERSION_ATTRIBUTE));
        AppUser upgraded = userRepository.findByUsername(username).orElseThrow();
        assertTrue(upgraded.getPasswordHash().startsWith("$2"));
        assertEquals(2, upgraded.getSessionVersion());
        assertTrue(passwordEncoder.matches("legacyPass123", upgraded.getPasswordHash()));
    }

    private void login(String username, String password, MockHttpSession session) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
        mockMvc.perform(post("/api/auth/login").with(csrf()).session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.sessionTimeoutMinutes").value(480));
    }
}
