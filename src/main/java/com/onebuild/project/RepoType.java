package com.onebuild.project;

/**
 * 仓库地址类型。
 *
 * Sprint 2.1 起 {@link #FILE_PATH} / {@link #GIT_HTTP} / {@link #GIT_SSH} 均可用；
 * Sprint 2.6 新增 {@link #SVN}。
 */
public enum RepoType {
    FILE_PATH,
    GIT_HTTP,
    GIT_SSH,
    SVN;

    /**
     * 解析地址类型，非法值回退 FILE_PATH。
     *
     * @param value 原始值
     * @return 地址类型
     */
    public static RepoType of(String value) {
        if (value == null || value.isBlank()) {
            return FILE_PATH;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的地址类型: " + value);
        }
    }

    /**
     * 是否为可用类型（保留方法兼容旧调用；当前四种类型均可用）。
     *
     * @return 始终返回 true
     */
    public boolean available() {
        return true;
    }
}
