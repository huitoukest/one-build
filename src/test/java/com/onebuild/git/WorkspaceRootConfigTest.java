package com.onebuild.git;

import com.onebuild.config.AppProperties;
import com.onebuild.project.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** workspace.root 配置解析（默认/空白/绝对/相对/Windows 盘）与路径分流（REQ-8/AC-18/25，只读不落盘）。 */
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

    /** 独立推导 OS 默认根：非 Windows /home/one-build；Windows <appDrive>:\home\one-build。 */
    private static Path defaultRoot() {
        if (!GitService.isWindows()) {
            return Paths.get("/home/one-build").toAbsolutePath().normalize();
        }
        String drive = GitService.appDriveRoot("C:\\one-build-home");
        assertNotNull(drive, "Windows 下应能推断应用盘");
        Path root = Paths.get(drive).resolve("home").resolve("one-build").normalize();
        assertTrue(root.toString().matches("(?i)^[A-Za-z]:\\\\home\\\\one-build$"));
        return root;
    }

    @Test
    void defaultRootIsHomeOneBuild() {
        Path expected = defaultRoot();
        assertEquals(expected, service("").workspaceRoot());
        assertEquals(expected, service(null).workspaceRoot());
        assertEquals(expected, service("   ").workspaceRoot());
    }

    @Test
    void absoluteAndRelativeRoots() {
        Path absolute = temp.resolve("abs").toAbsolutePath().normalize();
        assertEquals(absolute, service(absolute.toString()).workspaceRoot());
        assertEquals(temp.resolve("home").resolve("rel").toAbsolutePath().normalize(),
                service("rel").workspaceRoot());
    }

    @Test
    void windowsRootRelativeResolvesAgainstAppDrive() {
        assumeTrue(GitService.isWindows(), "仅 Windows 断言盘符解析");
        assertEquals(Paths.get("D:\\home\\one-build"),
                GitService.resolveWorkspaceRoot("/home/one-build", "C:\\home", "D:\\", true));
        assertEquals(Paths.get("D:\\data\\ws"),
                GitService.resolveWorkspaceRoot("/data/ws", "C:\\home", "D:\\", true));
        assertEquals(Paths.get("D:\\data\\ws"),
                GitService.resolveWorkspaceRoot("\\data\\ws", "C:\\home", "D:\\", true));
        // 默认字面显式配置同样按应用盘，不依赖 cwd 盘
        assertEquals(Paths.get("D:\\home\\one-build"),
                GitService.resolveWorkspaceRoot(AppProperties.Workspace.DEFAULT_ROOT, "C:\\home", "D:\\", true));
    }

    @Test
    void explicitConfigSemanticsUnchanged() {
        assumeTrue(GitService.isWindows());
        // 显式绝对（盘符/UNC）原样 normalize
        assertEquals(Paths.get("D:\\explicit\\ws").normalize(),
                GitService.resolveWorkspaceRoot("D:\\explicit\\ws", "C:\\home", "D:\\", true));
        assertEquals(Paths.get("\\\\server\\share\\ws").normalize(),
                GitService.resolveWorkspaceRoot("\\\\server\\share\\ws", "C:\\home", "D:\\", true));
        // 相对路径仍相对 one-build.home
        assertEquals(Paths.get("C:\\home\\rel").normalize(),
                GitService.resolveWorkspaceRoot("rel", "C:\\home", "D:\\", true));
        // 非 Windows：根相对保持 toAbsolutePath 行为（真正根路径），默认仍 /home/one-build
        assertEquals(Paths.get("/data/ws").toAbsolutePath().normalize(),
                GitService.resolveWorkspaceRoot("/data/ws", "/home", "D:\\", false));
        assertEquals(Paths.get("/home/one-build").toAbsolutePath().normalize(),
                GitService.resolveWorkspaceRoot(null, "/home", null, false));
    }

    @Test
    void appDriveDetectionAndFallbacks() {
        assumeTrue(GitService.isWindows());
        assertEquals("D:\\", GitService.driveRoot(Paths.get("D:\\apps\\one-build.jar")));
        assertNull(GitService.driveRoot(Paths.get("\\\\server\\share\\one-build.jar")));
        assertNull(GitService.driveRoot(null));
        // 嵌套 jar URI 取内层 file 部分所在盘
        Path jarPath = GitService.pathFromUri(URI.create("jar:file:/D:/apps/one-build.jar!/BOOT-INF/classes/"));
        assertEquals("D:\\", GitService.driveRoot(jarPath));
        assertNull(GitService.pathFromUri(null));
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
