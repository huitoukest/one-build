package com.onebuild.exec;

import java.util.List;
import java.util.Locale;

public final class OsShellResolver {

    private OsShellResolver() {
    }

    public static List<String> resolve(String shell, String command) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String resolved = resolvedName(shell);
        return switch (resolved) {
            case "cmd" -> List.of("cmd", "/c", command);
            case "powershell", "pwsh" -> List.of(windows ? "powershell" : "pwsh", "-Command", command);
            case "bash" -> List.of("bash", "-c", command);
            default -> List.of("sh", "-c", command);
        };
    }

    /**
     * 解析实际 shell 名称（auto 在 Windows 为 cmd，其他为 sh）。
     *
     * @param shell 配置值
     * @return 实际 shell
     */
    public static String resolvedName(String shell) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return (shell == null || shell.isBlank() || "auto".equalsIgnoreCase(shell))
                ? (windows ? "cmd" : "sh")
                : shell.toLowerCase(Locale.ROOT);
    }

    /**
     * 是否 Windows cmd（cmd /c 不支持参数内的换行脚本）。
     *
     * @param shell 配置值
     * @return cmd 返回 true
     */
    public static boolean isCmd(String shell) {
        return "cmd".equals(resolvedName(shell));
    }
}
