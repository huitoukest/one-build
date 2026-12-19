package com.onebuild.trigger;

import java.util.List;

/** 三个系统内置自动步骤的键、默认名、默认排序值与描述。 */
public final class BuiltinStepKeys {

    public static final String AUTO_CHECK_OR_PULL = "AUTO_CHECK_OR_PULL";
    public static final String AUTO_MERGE_LOCAL = "AUTO_MERGE_LOCAL";
    public static final String AUTO_PUSH_REMOTE = "AUTO_PUSH_REMOTE";

    /** 按默认排序值顺序（10→20→30）排列，便于幂等种子按 id 递增插入。 */
    public static final List<Builtin> ALL = List.of(
            new Builtin(AUTO_CHECK_OR_PULL, "本地文件存在性检查 / 远程拉取最新数据", 10,
                    "FILE_PATH 校验本地路径存在、为目录且为非 bare 工作仓库（不 fetch）；远程项目克隆（首次）并拉取最新远端数据到本地工作空间与 bare 缓存"),
            new Builtin(AUTO_MERGE_LOCAL, "本地空间分支合并处理", 20,
                    "在本地完成基准/来源分支合并并落盘本地目标（远程 bare 缓存引用；FILE_PATH 本地仓库目标分支），随后准备本地工作空间（checkout 目标分支 + reset --hard + clean -fd）"),
            new Builtin(AUTO_PUSH_REMOTE, "远程分支自动推送", 30,
                    "仅远程项目且项目开启自动推送（autoPush）且来源非空时，把本地目标分支普通推送远端"));

    private BuiltinStepKeys() {
    }

    public record Builtin(String key, String name, int defaultSortValue, String description) {
    }

    public static Builtin byKey(String key) {
        for (Builtin builtin : ALL) {
            if (builtin.key().equals(key)) {
                return builtin;
            }
        }
        return null;
    }

    public static boolean isBuiltinKey(String key) {
        return key != null && byKey(key) != null;
    }
}
