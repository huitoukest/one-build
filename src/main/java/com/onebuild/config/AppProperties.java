package com.onebuild.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "one-build")
public class AppProperties {

    private Admin admin = new Admin();
    private String home;
    private Security security = new Security();
    private Git git = new Git();
    private Workspace workspace = new Workspace();
    private Merge merge = new Merge();
    private Step step = new Step();
    private Trigger trigger = new Trigger();
    private Init init = new Init();
    private Project project = new Project();
    private Instance instance = new Instance();
    private Scheduler scheduler = new Scheduler();
    private Verify verify = new Verify();
    private Cleanup cleanup = new Cleanup();
    private Retention retention = new Retention();
    private Id id = new Id();

    /** 雪花 ID 配置（2.5）：5 位数据中心 + 5 位工作节点（0..31），单机默认 0/0。 */
    @Data
    public static class Id {
        private int datacenterId = 0;
        private int workerId = 0;
    }

    @Data
    public static class Admin {
        private String username = "admin";
        private String password = "admin123";
    }

    @Data
    public static class Security {
        private String masterKey;
        private String sessionTimeout = "8h";
        private int loginFailLimit = 5;
        private int loginLockMinutes = 10;
    }

    @Data
    public static class Git {
        private String identityName = "one-build";
        private String identityEmail = "one-build@local";
        private String repoCacheDir = "repos";
        private String pushOption = "";
        private int commandTimeoutSeconds = 600;
        private String sshKnownHosts = "accept-new";
        private String knownHostsFile = "";
        private String sshProgram = "ssh";
    }

    /** 远程持久工作空间根配置。 */
    @Data
    public static class Workspace {
        public static final String DEFAULT_ROOT = "/home/one-build";
        /** 默认 /home/one-build；空白→默认；相对→相对 one-build.home；不做 ~ 展开。 */
        private String root = DEFAULT_ROOT;
    }

    @Data
    public static class Merge {
        private String branchPrefix = "auto_merge/";
        private int maxBranches = 20;
        private int maxBranchNameLength = 200;
    }

    @Data
    public static class Step {
        private int defaultTimeoutSeconds = 600;
        private int defaultPollIntervalSeconds = 2;
        private int minPollIntervalMillis = 100;
        private int maxLogBytesPerStep = 2097152;
        private int maxLogLinesPerStep = 3000;
        private int excerptMaxChars = 65536;
        private int envOutputMaxChars = 8000;
        private int envOutputTotalMaxChars = 24576;
        private String shell = "auto";
    }

    @Data
    public static class Trigger {
        private int defaultOverallTimeoutSeconds = 3600;
    }

    @Data
    public static class Init {
        private int defaultTimeoutSeconds = 300;
        private String dir = "init";
    }

    @Data
    public static class Project {
        private int recycleRetentionDays = 30;
    }

    @Data
    public static class Instance {
        private String lockFile = "one-build.lock";
    }

    @Data
    public static class Scheduler {
        private String timezone = "Asia/Shanghai";
    }

    /** 部署后验证步骤默认值（2.4）。 */
    @Data
    public static class Verify {
        private int defaultTimeoutSeconds = 60;
        private int defaultIntervalSeconds = 2;
        private int defaultDelaySeconds = 0;
        private int defaultRequestTimeoutSeconds = 5;
        private int maxResponseBytes = 65536;
    }

    /** 分支清理全局默认（2.4）。 */
    @Data
    public static class Cleanup {
        private boolean enabled = true;
        private int retentionDays = 30;
        private String timeBasis = "LAST_COMMIT_OR_LAST_USED";
        private String triggerEvents = "DAILY";
        private String includeRegex = "";
        private String excludeRegex = "";
        private int keepLatestCount = 20;
        private String dailyCron = "0 0 3 * * *";
    }

    /** 任务与日志保留清理（2.4）。 */
    @Data
    public static class Retention {
        private int taskDays = 180;
        private String cleanupCron = "0 30 3 * * *";
    }
}
