package com.onebuild.git.support;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 测试用 fake-ssh：被 {@code GIT_SSH_COMMAND} 指向，校验注入参数后把
 * {@code git-upload-pack} / {@code git-receive-pack} 转给本地 shell（无真实 SSH 依赖）。
 *
 * <p>参数由系统属性 {@code ob.fake.ssh.marker} 指定的文件记录（先写 VALID/INVALID 状态行），
 * 供测试断言 {@code -i / IdentitiesOnly / BatchMode / PasswordAuthentication} 等注入项。
 */
public final class FakeSsh {

    private FakeSsh() {
    }

    public static void main(String[] args) throws Exception {
        List<String> clean = new ArrayList<>();
        for (String arg : args) {
            clean.add(unquote(arg));
        }
        String key = null;
        boolean identitiesOnly = false;
        boolean batchMode = false;
        boolean passwordAuthOff = false;
        boolean strictChecked = false;
        boolean knownHosts = false;
        int index = 0;
        while (index < clean.size() && clean.get(index).startsWith("-")) {
            String token = clean.get(index);
            if ("-i".equals(token) && index + 1 < clean.size()) {
                key = clean.get(++index);
            } else if ("-o".equals(token) && index + 1 < clean.size()) {
                String option = clean.get(++index);
                identitiesOnly |= option.startsWith("IdentitiesOnly=yes");
                batchMode |= option.startsWith("BatchMode=yes");
                passwordAuthOff |= option.startsWith("PasswordAuthentication=no");
                strictChecked |= option.startsWith("StrictHostKeyChecking=");
                knownHosts |= option.startsWith("UserKnownHostsFile=");
            }
            index++;
        }
        boolean valid = key != null && Files.exists(Path.of(key))
                && identitiesOnly && batchMode && passwordAuthOff && strictChecked && knownHosts;
        record(valid, clean);
        if (!valid) {
            System.exit(2);
        }
        // git 在选项后追加 host，再追加 git-upload-pack / git-receive-pack 命令。
        if (index < clean.size() && !clean.get(index).startsWith("-")) {
            index++;
        }
        List<String> command = new ArrayList<>();
        for (; index < clean.size(); index++) {
            // Windows 下 git 把整条远端命令作为一个参数透传（含空格与单引号），需拆开。
            for (String part : clean.get(index).trim().split("\\s+")) {
                String arg = normalizePath(unquote(part));
                if (!arg.isEmpty()) {
                    command.add(arg);
                }
            }
        }
        if (command.isEmpty()) {
            System.exit(3);
        }
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        System.exit(pb.start().waitFor());
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("'") && value.endsWith("'"))
                || (value.startsWith("\"") && value.endsWith("\"")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** Windows 下 ssh://D:/... 会被 git 传成 /D:/...，去掉多余的根斜杠。 */
    private static String normalizePath(String value) {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")
                && value.length() >= 3 && value.charAt(0) == '/'
                && Character.isLetter(value.charAt(1)) && value.charAt(2) == ':') {
            return value.substring(1);
        }
        return value;
    }

    private static void record(boolean valid, List<String> args) {
        String marker = System.getProperty("ob.fake.ssh.marker");
        if (marker == null) {
            return;
        }
        try {
            StringBuilder text = new StringBuilder(valid ? "VALID" : "INVALID");
            for (String arg : args) {
                text.append('\n').append(arg);
            }
            Files.writeString(Path.of(marker), text.append('\n').toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }
}
