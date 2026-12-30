package com.onebuild.svn;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地 SVN 测试夹具：使用真实 svn/svnadmin CLI 与 file:// 仓库（离线、无需服务）。
 * 每个实例独立目录，首次构造创建标准布局 trunk/branches/tags。
 */
public final class SvnTestFixture {

    private final Path root;
    private final Path repoDir;
    private final String repoUrl;
    private int checkoutSeq;

    public SvnTestFixture(Path root) throws Exception {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
        this.repoDir = this.root.resolve("repo");
        run("svnadmin", "create", repoDir.toString());
        this.repoUrl = "file:///" + repoDir.toString().replace('\\', '/');
        svn("mkdir", "-m", "init layout", repoUrl + "/trunk", repoUrl + "/branches", repoUrl + "/tags");
    }

    public Path root() {
        return root;
    }

    public Path repoDir() {
        return repoDir;
    }

    public String repoUrl() {
        return repoUrl;
    }

    public String url(String repoPath) {
        return repoUrl + repoPath;
    }

    /** 写入文件到 trunk 并提交。 */
    public long writeTrunk(String relativePath, String content, String message) throws Exception {
        Path wc = trunkWorkingCopy();
        writeAndAdd(wc, relativePath, content);
        return commit(wc, message);
    }

    public long addToTrunk(String relativePath, String content) throws Exception {
        return writeTrunk(relativePath, content, "add " + relativePath);
    }

    /** 从指定路径复制分支（如 /trunk -> /branches/a1）。 */
    public long copyBranch(String fromPath, String toPath) throws Exception {
        return svnExit("copy", "-m", "branch " + toPath, url(fromPath), url(toPath));
    }

    /** 在已有分支/路径检出副本中修改并提交；relativePath 为分支内相对路径。 */
    public long modifyInBranch(String branchPath, String relativePath, String content, String message)
            throws Exception {
        Path wc = checkout(branchPath, "branch");
        writeAndAdd(wc, relativePath, content);
        return commit(wc, message);
    }

    public long addInBranch(String branchPath, String relativePath, String content, String message)
            throws Exception {
        return modifyInBranch(branchPath, relativePath, content, message);
    }

    public String readUri(String repoPath, String relativeFile) throws Exception {
        Path tmp = Files.createTempDirectory(root, "read-");
        try {
            ProcessResult r = run("svn", "cat", "--non-interactive", url(repoPath) + "/" + relativeFile);
            if (r.exitCode != 0) {
                throw new IllegalStateException("svn cat failed: " + r.output);
            }
            return r.output;
        } finally {
            deleteRecursively(tmp);
        }
    }

    public boolean pathExists(String repoPath) throws Exception {
        ProcessResult r = run("svn", "info", "--non-interactive", "--xml", url(repoPath));
        return r.exitCode == 0;
    }

    public String branchContent(String repoPath, String relativeFile) throws Exception {
        return readUri(repoPath, relativeFile);
    }

    public ProcessResult svnRaw(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("svn");
        cmd.add("--non-interactive");
        cmd.addAll(List.of(args));
        return run(cmd);
    }

    private long svnExit(String... args) throws Exception {
        ProcessResult r = svnRaw(args);
        if (r.exitCode != 0) {
            throw new IllegalStateException("svn failed (" + r.exitCode + "): " + r.output);
        }
        return parseCommitted(r.output);
    }

    private void svn(String... args) throws Exception {
        svnExit(args);
    }

    private Path trunkWorkingCopy() throws Exception {
        return checkout("/trunk", "trunk");
    }

    private Path checkout(String repoPath, String label) throws Exception {
        Path wc = root.resolve("wc-" + label + "-" + (++checkoutSeq));
        ProcessResult r = run("svn", "checkout", "--non-interactive", url(repoPath), wc.toString());
        if (r.exitCode != 0) {
            throw new IllegalStateException("svn checkout failed: " + r.output);
        }
        return wc;
    }

    private void writeAndAdd(Path wc, String relativePath, String content) throws Exception {
        Path file = wc.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        ProcessResult add = run("svn", "add", "--non-interactive", "--parents", file.toString());
        // 文件可能已受版本控制（修改场景）
        if (add.exitCode != 0 && !add.output.contains("already under version control")) {
            // ignore already-versioned error
        }
    }

    private long commit(Path wc, String message) throws Exception {
        ProcessResult r = run("svn", "commit", "--non-interactive", "-m", message, wc.toString());
        if (r.exitCode != 0) {
            throw new IllegalStateException("svn commit failed: " + r.output);
        }
        return parseCommitted(r.output);
    }

    private static long parseCommitted(String output) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("Committed revision (\\d+)\\.").matcher(output == null ? "" : output);
        if (!m.find()) {
            throw new IllegalStateException("无法解析提交修订号: " + output);
        }
        return Long.parseLong(m.group(1));
    }

    private static ProcessResult run(String... command) throws Exception {
        return run(List.of(command));
    }

    private static ProcessResult run(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        return new ProcessResult(code, output);
    }

    private static void deleteRecursively(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    p.toFile().setWritable(true);
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    public record ProcessResult(int exitCode, String output) {
    }
}
