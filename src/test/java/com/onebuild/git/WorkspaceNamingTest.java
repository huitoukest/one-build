package com.onebuild.git;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 远程工作空间命名/根配置/清洗向量（REQ-8/AC-18）。 */
class WorkspaceNamingTest {

    @TempDir
    Path temp;

    private GitService service(String root) {
        AppProperties props = new AppProperties();
        props.setHome(temp.resolve("home").toString());
        props.getWorkspace().setRoot(root);
        return new GitService(props, new GitCommandRunner(props));
    }

    private Project project(long id, String name, String type) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        p.setRepoType(type);
        p.setRepoUrl(temp.resolve("src-" + id).toString());
        return p;
    }

    @Test
    void sanitizeVectors() {
        assertEquals("HelloWorld", GitService.sanitizeWorkspaceName("Hello World!"));
        assertEquals("发布测试v20", GitService.sanitizeWorkspaceName("发布-测试 v2.0"));
        // 设计 §7.3 示例 "alphabettagamma测试" 含笔误（beta 后无第二个 t），按算法应为 alphabetagamma测试
        assertEquals("alphabetagamma测试", GitService.sanitizeWorkspaceName("alpha,beta / gamma（测试）"));
        assertEquals("这是一个超过二十个字符的项目名称用于测试",
                GitService.sanitizeWorkspaceName("这是一个超过二十个字符的项目名称用于测试截断"));
        assertEquals("project", GitService.sanitizeWorkspaceName("!!!   ..."));
        assertEquals("project", GitService.sanitizeWorkspaceName(null));
        assertEquals("ABCD", GitService.sanitizeWorkspaceName("A_B-C.D"));
        assertTrue(GitService.sanitizeWorkspaceName("é").codePointCount(0,
                GitService.sanitizeWorkspaceName("é").length()) <= 20);
    }

    @Test
    void workspaceRootDefaultBlankAndRelative() {
        GitService def = service("");
        Path expectedDefault = GitService.isWindows()
                ? Paths.get(GitService.appDriveRoot(temp.toString())).resolve("home").resolve("one-build")
                        .normalize()
                : Path.of("/home/one-build").toAbsolutePath().normalize();
        assertEquals(expectedDefault, def.workspaceRoot());
        GitService abs = service(temp.resolve("abs-root").toString());
        assertEquals(temp.resolve("abs-root").toAbsolutePath().normalize(), abs.workspaceRoot());
        GitService rel = service("my-workspace");
        assertEquals(temp.resolve("home").resolve("my-workspace").toAbsolutePath().normalize(),
                rel.workspaceRoot());
    }

    @Test
    void workspacePathByRepoType() {
        GitService svc = service(temp.resolve("root").toString());
        Project remote = project(12L, "Hello World!", "GIT_HTTP");
        assertEquals(temp.resolve("root").resolve("12_HelloWorld").toAbsolutePath().normalize(),
                svc.workspacePath(remote));
        Project local = project(7L, "anything", "FILE_PATH");
        assertEquals(svc.repoPath(local), svc.workspacePath(local));
        assertTrue(svc.isRemote(remote));
        assertTrue(!svc.isRemote(local));
    }
}
