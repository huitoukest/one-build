package com.onebuild.git;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** workspace.root 配置解析（默认/空白/绝对/相对）与路径分流（REQ-8/AC-18/25，只读不落盘）。 */
class WorkspaceRootConfigTest {

    @TempDir
    Path temp;

    private GitService service(String root) {
        AppProperties props = new AppProperties();
        props.setHome(temp.resolve("home").toString());
        props.getWorkspace().setRoot(root);
        return new GitService(props, new GitCommandRunner(props));
    }

    private Project project(long id, String name, String type, String url) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        p.setRepoType(type);
        p.setRepoUrl(url);
        return p;
    }

    @Test
    void defaultRootIsHomeOneBuild() {
        assertEquals(Paths.get("/home/one-build").toAbsolutePath().normalize(), service("").workspaceRoot());
        assertEquals(Paths.get("/home/one-build").toAbsolutePath().normalize(), service(null).workspaceRoot());
    }

    @Test
    void absoluteAndRelativeRoots() {
        Path absolute = temp.resolve("abs").toAbsolutePath().normalize();
        assertEquals(absolute, service(absolute.toString()).workspaceRoot());
        assertEquals(temp.resolve("home").resolve("rel").toAbsolutePath().normalize(),
                service("rel").workspaceRoot());
    }

    @Test
    void workspacePathDelegatesByRepoType() {
        GitService svc = service(temp.resolve("root").toString());
        Project remote = project(9L, "Hello World!", "GIT_SSH", "ssh://host/x");
        Project local = project(10L, "ignored", "FILE_PATH", temp.resolve("src").toString());
        assertEquals(temp.resolve("root").resolve("9_HelloWorld").toAbsolutePath().normalize(),
                svc.workspacePath(remote));
        assertEquals(svc.repoPath(local), svc.workspacePath(local));
        assertTrue(svc.isRemote(remote) && !svc.isRemote(local));
    }
}
