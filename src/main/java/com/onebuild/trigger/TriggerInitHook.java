package com.onebuild.trigger;

import jakarta.persistence.Column;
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
 * 初始化钩子（INIT）：挂在「项目+环境」触发配置上的单一 SCRIPT 钩子。
 *
 * <p>先于系统自动合并与全部业务步骤执行；{@code config_json} 存 command/shell。
 */
@Entity
@Table(name = "trigger_init_hook")
@Getter
@Setter
@NoArgsConstructor
public class TriggerInitHook {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private Long triggerConfigId;
    private String name;
    private Boolean enabled;
    @Column(columnDefinition = "CLOB")
    private String configJson;
    private String workdir;
    @Column(columnDefinition = "CLOB")
    private String envJson;
    private Integer timeoutSeconds;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
