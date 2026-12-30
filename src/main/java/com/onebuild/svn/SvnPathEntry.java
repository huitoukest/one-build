package com.onebuild.svn;

/** SVN 路径浏览条目（仓库根相对路径，带前导 /）。 */
public record SvnPathEntry(String path, String name, String kind, long revision, String author,
                           long epochSeconds, String commitTime) {
}
