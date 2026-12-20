package com.onebuild.credential;

import com.onebuild.common.ApiException;
import com.onebuild.common.CryptoService;
import com.onebuild.config.AppProperties;
import com.onebuild.environment.EnvironmentRepository;
import com.onebuild.project.Project;
import com.onebuild.project.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CredentialServiceTest {

    private CredentialRepository repository;
    private CryptoService crypto;
    private ProjectRepository projectRepository;
    private CredentialService service;

    @BeforeEach
    void setUp() {
        repository = mock(CredentialRepository.class);
        AppProperties props = new AppProperties();
        props.getSecurity().setMasterKey("unit-test-master-key");
        crypto = new CryptoService(props);
        projectRepository = mock(ProjectRepository.class);
        service = new CredentialService(repository, crypto,
                projectRepository, mock(EnvironmentRepository.class));
        when(repository.save(any(Credential.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void viewMasksSecretAndListsLiveReferenceProjects() {
        Credential credential = credential(7L, "TOKEN", crypto.encrypt("tok-1234-value-abcd"));
        when(repository.findAllByOrderByIdDesc()).thenReturn(List.of(credential));
        Project live = new Project();
        live.setName("live-project");
        when(projectRepository.findByCredentialIdAndDeletedAtIsNull(7L)).thenReturn(List.of(live));

        Map<String, Object> view = service.list().get(0);

        assertEquals("to****abcd", view.get("maskedValue"));
        assertEquals(List.of("live-project"), view.get("referenceProjects"));
        assertEquals(true, view.get("hasSecret"));
    }

    @Test
    void viewMasksSshKeyAndFallsBackOnDecryptFailure() {
        Credential ssh = credential(8L, "SSH_KEY", crypto.encrypt("ssh-rsa AAAAB3NzaC1yc2Eabcd"));
        when(repository.findAllByOrderByIdDesc()).thenReturn(List.of(ssh));
        Map<String, Object> sshView = service.list().get(0);
        assertEquals("ssh-rsa ****abcd", sshView.get("maskedValue"));

        Credential broken = credential(9L, "TOKEN", "enc:not-valid-base64!!!");
        when(repository.findAllByOrderByIdDesc()).thenReturn(List.of(broken));
        Map<String, Object> brokenView = service.list().get(0);
        assertEquals("****", brokenView.get("maskedValue"));
    }

    @Test
    void testSuccessWritesResultAndTime() {
        Credential credential = credential(1L, "TOKEN", crypto.encrypt("token-value"));
        when(repository.findById(1L)).thenReturn(Optional.of(credential));

        Map<String, Object> data = service.test(1L);

        assertTrue(String.valueOf(data.get("message")).contains("可解密"));
        assertNotNull(credential.getLastTestedAt());
        assertNotNull(credential.getLastTestResult());
        assertTrue(credential.getLastTestResult().contains("有效"));
        verify(repository).save(credential);
    }

    @Test
    void testDecryptFailureWritesInvalidResult() {
        Credential credential = credential(2L, "TOKEN", "enc:not-valid-base64!!!");
        when(repository.findById(2L)).thenReturn(Optional.of(credential));

        Map<String, Object> data = service.test(2L);

        assertNotNull(credential.getLastTestedAt());
        assertTrue(credential.getLastTestResult().contains("失效"));
        assertTrue(String.valueOf(data.get("message")).contains("失效"));
        verify(repository).save(credential);
    }

    @Test
    void testMissingCredentialThrowsNotFound() {
        when(repository.findById(404L)).thenReturn(Optional.empty());
        ApiException error = assertThrows(ApiException.class, () -> service.test(404L));
        assertEquals("NOT_FOUND", error.getCode());
    }

    @Test
    void createNormalizesSshPrivateKeyBeforeEncryption() {
        String raw = "-----BEGIN OPENSSH PRIVATE KEY-----\r\nAAAAB3NzaC1\r\n"
                + "-----END OPENSSH PRIVATE KEY-----";
        when(repository.existsByName("ssh-created")).thenReturn(false);
        Map<String, Object> created = service.create("ssh-created", "SSH_KEY", null, raw);
        assertEquals("ssh-created", created.get("name"));
        assertEquals(false, created.containsKey("secret"));
        org.mockito.ArgumentCaptor<Credential> captor =
                org.mockito.ArgumentCaptor.forClass(Credential.class);
        verify(repository).save(captor.capture());
        String decrypted = crypto.decrypt(captor.getValue().getSecretCipher());
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAB3NzaC1\n"
                + "-----END OPENSSH PRIVATE KEY-----\n", decrypted);
    }

    @Test
    void createRejectsPublicKeyOrPpkAsSshKey() {
        ApiException pub = assertThrows(ApiException.class,
                () -> service.create("ssh-pub", "SSH_KEY", null, "ssh-ed25519 AAAAC3NzaC1 user@host"));
        assertEquals("BAD_REQUEST", pub.getCode());
        ApiException ppk = assertThrows(ApiException.class,
                () -> service.create("ssh-ppk", "SSH_KEY", null, "PuTTY-User-Key-File-2: ssh-rsa"));
        assertEquals("BAD_REQUEST", ppk.getCode());
    }

    @Test
    void testSshKeyFormatValidation() {
        Credential credential = credential(3L, "SSH_KEY", crypto.encrypt("not-a-pem"));
        when(repository.findById(3L)).thenReturn(Optional.of(credential));

        service.test(3L);

        assertNotNull(credential.getLastTestedAt());
        assertTrue(credential.getLastTestResult().contains("失效"));
    }

    private static Credential credential(Long id, String authType, String cipher) {
        Credential credential = new Credential();
        credential.setId(id);
        credential.setName("cred-" + id);
        credential.setAuthType(authType);
        credential.setUsername("unit");
        credential.setSecretCipher(cipher);
        return credential;
    }
}
