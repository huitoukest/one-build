package com.onebuild.audit;

import com.onebuild.common.CurrentUser;
import com.onebuild.common.Masking;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;

/**
 * 审计写入：脱敏后落库；写入异常仅告警，不阻断主业务。
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final int MAX_DETAIL_LENGTH = 4000;

    private final AuditLogRepository repository;

    public AuditService(AuditLogRepository repository) {
        this.repository = repository;
    }

    /** 记录当前操作人的审计事件。 */
    public void record(String action, String targetType, String targetId, String detail) {
        recordAs(CurrentUser.username(), action, targetType, targetId, detail);
    }

    /** 以指定操作人记录审计事件（供系统任务/测试使用）。 */
    public void recordAs(String actor, String action, String targetType, String targetId, String detail) {
        try {
            AuditLog entry = new AuditLog();
            entry.setActor(actor);
            entry.setAction(action);
            entry.setTargetType(targetType);
            entry.setTargetId(targetId);
            entry.setDetail(limit(Masking.mask(detail)));
            entry.setIp(currentIp());
            entry.setCreatedAt(LocalDateTime.now());
            repository.save(entry);
        } catch (Exception e) {
            log.warn("审计写入失败 action={} targetType={} targetId={}: {}",
                    action, targetType, targetId, e.getMessage());
        }
    }

    private String currentIp() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            return request == null ? null : request.getRemoteAddr();
        }
        return null;
    }

    private static String limit(String value) {
        if (value == null || value.length() <= MAX_DETAIL_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_DETAIL_LENGTH);
    }
}
