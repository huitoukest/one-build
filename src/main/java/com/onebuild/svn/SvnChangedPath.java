package com.onebuild.svn;

/** SVN 提交变更路径（仓库根相对，带前导 /）。 */
public record SvnChangedPath(String path, String action, String kind) {
}
