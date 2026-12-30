package com.onebuild.project;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 项目实体。
 *
 * 来源信息（仓库地址类型、凭证）已并入项目，不再维护独立来源。
 */
@Entity
@Table(name = "project")
@Getter
@Setter
@NoArgsConstructor
public class Project {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    private String repoUrl;
    private String repoType;
    private Long credentialId;
    private String baseBranch;
    /** 自动推送目标分支到远端；null 归一为 true（仅远程生效）。 */
    private Boolean autoPush;
    private Boolean enabled;
    private LocalDateTime deletedAt;
    private Long deleteBatchId;
    private LocalDateTime lastActivityAt;
    private String lastCommitAuthor;
    /** SVN 轮询最后已处理修订号（2.6）。 */
    private Long svnLastRevision;
    /** 资源归属（2.7 启用过滤；0=超管/系统占位值，NOT NULL DEFAULT 0）。 */
    private Long ownerId = 0L;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
