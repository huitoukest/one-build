package com.onebuild.git;

/**
 * 远程 Git 认证上下文打开失败（缺凭证、类型不匹配、解密失败、配置非法）。
 *
 * <p>消息在构造前必须已经过脱敏，不得携带密文或秘密原文；调用方把它转成 400 / FAILED。
 */
public class GitAuthException extends RuntimeException {

    public GitAuthException(String message) {
        super(message);
    }

    public GitAuthException(String message, Throwable cause) {
        super(message, cause);
    }
}
