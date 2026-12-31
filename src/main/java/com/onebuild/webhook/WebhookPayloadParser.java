package com.onebuild.webhook;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.onebuild.common.ApiException;
import com.onebuild.task.TriggerParamsService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 解析 GitHub / GitLab / Gitee / Gitea / 通用 HTTP Webhook payload 为统一 WebhookEvent。 */
@Component
public class WebhookPayloadParser {

    private final TriggerParamsService triggerParamsService;

    public WebhookPayloadParser(TriggerParamsService triggerParamsService) {
        this.triggerParamsService = triggerParamsService;
    }

    public WebhookEvent parse(String provider, Map<String, String> headers, String body) {
        JSONObject root;
        try {
            root = JSONUtil.parseObj(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw ApiException.badRequest("Webhook JSON 解析失败");
        }
        return switch (provider) {
            case "github" -> parseGitHub(headers, root);
            case "gitlab" -> parseGitLab(headers, root);
            case "gitee" -> parseGitee(headers, root);
            case "gitea" -> parseGitea(headers, root);
            case "generic" -> parseGeneric(headers, root);
            default -> throw ApiException.notFound("不支持的 Webhook 平台: " + provider);
        };
    }

    private WebhookEvent parseGitHub(Map<String, String> headers, JSONObject root) {
        String delivery = header(headers, "X-GitHub-Delivery");
        if (delivery == null) {
            delivery = firstText(root, "deliveryId");
        }
        String event = header(headers, "X-GitHub-Event");
        JSONObject repo = obj(root, "repository");
        String repoUrl = firstText(repo, "html_url", "clone_url", "url");
        String repoName = firstText(repo, "full_name", "name");
        String actor = firstText(obj(root, "pusher"), "name");
        if (actor == null) {
            actor = firstText(obj(root, "sender"), "login");
        }
        String commit = firstText(root, "after");
        String ref = text(root, "ref");
        if ("push".equalsIgnoreCase(event)) {
            if (ref != null && ref.startsWith("refs/tags/")) {
                String tag = ref.substring("refs/tags/".length());
                return new WebhookEvent("github", delivery, "TAG", repoUrl, repoName, null, tag,
                        firstText(root, "after"), actor, null, null, null, null,
                        "refs/tags/" + tag + " · " + nvl(firstText(root, "after")) + " · " + nvl(actor), null);
            }
            String branch = stripHeads(ref);
            return new WebhookEvent("github", delivery, "PUSH", repoUrl, repoName, branch, null,
                    firstText(root, "after"), actor, null, null, null, null,
                    nvl(ref) + " · " + nvl(firstText(root, "after")) + " · " + nvl(actor), null);
        }
        if ("pull_request".equalsIgnoreCase(event)) {
            JSONObject pr = obj(root, "pull_request");
            String action = text(root, "action");
            boolean merged = bool(pr, "merged");
            if ("closed".equalsIgnoreCase(action) && merged) {
                String source = firstText(obj(pr, "head"), "ref");
                String target = firstText(obj(pr, "base"), "ref");
                String mrId = pr == null || pr.get("number") == null ? null : String.valueOf(pr.get("number"));
                String mergeCommit = firstText(pr, "merge_commit_sha", "head");
                return new WebhookEvent("github", delivery, "MR_MERGED", repoUrl, repoName,
                        source, null, mergeCommit, actor, mrId, source, target, null,
                        "PR #" + nvl(mrId) + " merged " + nvl(source) + " -> " + nvl(target)
                                + " · " + nvl(actor), null);
            }
        }
        return new WebhookEvent("github", delivery, null, repoUrl, repoName, null, null, commit,
                actor, null, null, null, null, event, null);
    }

    private WebhookEvent parseGitLab(Map<String, String> headers, JSONObject root) {
        String delivery = header(headers, "X-Gitlab-Event-UUID");
        if (delivery == null) delivery = header(headers, "X-Request-Id");
        if (delivery == null) delivery = firstText(root, "deliveryId", "event_uuid");
        String event = header(headers, "X-Gitlab-Event");
        JSONObject project = obj(root, "project");
        String repoUrl = firstText(project, "web_url", "git_http_url", "http_url", "html_url", "url");
        String repoName = firstText(project, "path_with_namespace", "name");
        String actor = firstText(obj(root, "user"), "username");
        if (actor == null) actor = text(root, "user_name");
        String kind = text(root, "object_kind");
        String ref = text(root, "ref");
        String commit = firstText(root, "after", "checkout_sha");
        if ("Tag Push Hook".equalsIgnoreCase(event) || "tag_push".equalsIgnoreCase(kind)
                || (ref != null && ref.startsWith("refs/tags/"))) {
            String tag = ref == null ? null : ref.replaceFirst("^refs/tags/", "");
            return new WebhookEvent("gitlab", delivery, "TAG", repoUrl, repoName, null, tag,
                    commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
        }
        if ("Push Hook".equalsIgnoreCase(event) || "push".equalsIgnoreCase(kind)) {
            String branch = stripHeads(ref);
            return new WebhookEvent("gitlab", delivery, "PUSH", repoUrl, repoName, branch, null,
                    commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
        }
        if ("Merge Request Hook".equalsIgnoreCase(event) || "merge_request".equalsIgnoreCase(kind)) {
            JSONObject attrs = obj(root, "object_attributes");
            String action = firstText(attrs, "action");
            String state = firstText(attrs, "state");
            if ("merge".equalsIgnoreCase(action) || "merged".equalsIgnoreCase(action)
                    || "merged".equalsIgnoreCase(state)) {
                String source = firstText(attrs, "source_branch");
                String target = firstText(attrs, "target_branch");
                Object iid = attrs == null ? null : attrs.get("iid");
                String mrId = iid == null ? null : String.valueOf(iid);
                JSONObject last = obj(attrs, "last_commit");
                String lastCommit = last == null ? null : text(last, "id");
                return new WebhookEvent("gitlab", delivery, "MR_MERGED", repoUrl, repoName,
                        source, null, lastCommit, actor, mrId, source, target, null,
                        "MR !" + nvl(mrId) + " merged " + nvl(source) + " -> " + nvl(target)
                                + " · " + nvl(actor), null);
            }
        }
        return new WebhookEvent("gitlab", delivery, null, repoUrl, repoName, null, null, commit,
                actor, null, null, null, null, event, null);
    }

    private WebhookEvent parseGitee(Map<String, String> headers, JSONObject root) {
        String delivery = header(headers, "X-Gitee-Delivery");
        if (delivery == null) delivery = firstText(root, "deliveryId");
        if (delivery == null) delivery = header(headers, "X-Request-Id");
        String event = header(headers, "X-Gitee-Event");
        String eventLower = event == null ? "" : event.toLowerCase(Locale.ROOT);
        JSONObject repo = obj(root, "repository");
        if (repo == null) repo = obj(root, "project");
        String repoUrl = firstText(repo, "html_url", "web_url", "url", "git_http_url");
        String repoName = firstText(repo, "full_name", "path_with_namespace", "name");
        String actor = firstText(obj(root, "pusher"), "name");
        if (actor == null) actor = firstText(obj(root, "sender"), "login");
        if (actor == null) actor = firstText(obj(root, "user"), "name");
        String ref = text(root, "ref");
        String commit = firstText(root, "after", "checkout_sha");
        if (eventLower.contains("tag") || (ref != null && ref.startsWith("refs/tags/"))) {
            String tag = ref == null ? null : ref.replaceFirst("^refs/tags/", "");
            return new WebhookEvent("gitee", delivery, "TAG", repoUrl, repoName, null, tag,
                    commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
        }
        if (eventLower.contains("merge") || eventLower.contains("pull") || eventLower.contains("pr")) {
            JSONObject mr = obj(root, "merge_request");
            if (mr == null) mr = obj(root, "pull_request");
            if (mr != null) {
                JSONObject head = obj(mr, "head");
                JSONObject base = obj(mr, "base");
                String source = firstText(mr, "source_branch");
                if (source == null) source = firstText(head, "ref");
                String target = firstText(mr, "target_branch");
                if (target == null) target = firstText(base, "ref");
                String state = firstText(mr, "state");
                String action = text(root, "action");
                boolean merged = "merged".equalsIgnoreCase(state)
                        || "merge".equalsIgnoreCase(action) || "merged".equalsIgnoreCase(action)
                        || bool(mr, "merged") || bool(root, "merged");
                if (merged) {
                    Object number = mr.get("number");
                    if (number == null) number = mr.get("iid");
                    String mrId = number == null ? null : String.valueOf(number);
                    return new WebhookEvent("gitee", delivery, "MR_MERGED", repoUrl, repoName,
                            source, null, commit, actor, mrId, source, target, null,
                            "PR/MR #" + nvl(mrId) + " merged " + nvl(source) + " -> " + nvl(target)
                                    + " · " + nvl(actor), null);
                }
            }
        }
        if (eventLower.contains("push") || (ref != null && ref.startsWith("refs/heads/"))) {
            String branch = stripHeads(ref);
            return new WebhookEvent("gitee", delivery, "PUSH", repoUrl, repoName, branch, null,
                    commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
        }
        return new WebhookEvent("gitee", delivery, null, repoUrl, repoName, null, null, commit,
                actor, null, null, null, null, event, null);
    }

    private WebhookEvent parseGitea(Map<String, String> headers, JSONObject root) {
        String delivery = header(headers, "X-Gitea-Delivery");
        if (delivery == null) delivery = header(headers, "X-Gogs-Delivery");
        if (delivery == null) delivery = firstText(root, "deliveryId");
        String event = header(headers, "X-Gitea-Event");
        if (event == null) event = header(headers, "X-Gogs-Event");
        JSONObject repo = obj(root, "repository");
        String repoUrl = firstText(repo, "html_url", "clone_url", "web_url");
        String repoName = firstText(repo, "full_name", "name");
        String actor = firstText(obj(root, "pusher"), "username");
        if (actor == null) actor = firstText(obj(root, "sender"), "login");
        String ref = text(root, "ref");
        String commit = firstText(root, "after", "checkout_sha");
        if ("push".equalsIgnoreCase(event)) {
            if (ref != null && ref.startsWith("refs/tags/")) {
                String tag = ref.substring("refs/tags/".length());
                return new WebhookEvent("gitea", delivery, "TAG", repoUrl, repoName, null, tag,
                        commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
            }
            return new WebhookEvent("gitea", delivery, "PUSH", repoUrl, repoName, stripHeads(ref), null,
                    commit, actor, null, null, null, null, nvl(ref) + " · " + nvl(actor), null);
        }
        if ("pull_request".equalsIgnoreCase(event)) {
            JSONObject pr = obj(root, "pull_request");
            boolean merged = bool(pr, "merged");
            String action = text(root, "action");
            if (merged && ("closed".equalsIgnoreCase(action) || action == null)) {
                String source = firstText(obj(pr, "head"), "ref");
                String target = firstText(obj(pr, "base"), "ref");
                Object number = pr == null ? null : pr.get("number");
                String mrId = number == null ? null : String.valueOf(number);
                return new WebhookEvent("gitea", delivery, "MR_MERGED", repoUrl, repoName,
                        source, null, commit, actor, mrId, source, target, null,
                        "PR #" + nvl(mrId) + " merged " + nvl(source) + " -> " + nvl(target)
                                + " · " + nvl(actor), null);
            }
        }
        return new WebhookEvent("gitea", delivery, null, repoUrl, repoName, null, null, commit,
                actor, null, null, null, null, event, null);
    }

    private WebhookEvent parseGeneric(Map<String, String> headers, JSONObject root) {
        String delivery = header(headers, "X-OneBuild-Delivery");
        if (delivery == null) delivery = firstText(root, "deliveryId", "delivery_id");
        String event = firstText(root, "eventType", "event", "type");
        String ref = text(root, "ref");
        String rawBranch = firstText(root, "branch", "sourceBranch", "mrSource");
        String rawTag = text(root, "tag");
        String type = null;
        if (event != null) {
            String e = event.trim().toUpperCase(Locale.ROOT);
            if (e.equals("PUSH") || e.equals("PUSH_HOOK") || e.equals("PUSH_EVENT")) {
                type = "PUSH";
            } else if (e.contains("TAG")) {
                type = "TAG";
            } else if (e.equals("MR_MERGED") || e.equals("MR") || e.equals("PR")
                    || e.contains("MERGE") || e.contains("PULL")) {
                type = "MR_MERGED";
            }
        }
        if (type == null && ref != null) {
            if (ref.startsWith("refs/tags/")) {
                type = "TAG";
            } else if (ref.startsWith("refs/heads/")) {
                type = "PUSH";
            }
        }
        String tag = rawTag;
        if ("TAG".equals(type) && tag == null && ref != null) {
            tag = ref.replaceFirst("^refs/tags/", "");
        }
        String branch = rawBranch;
        if (("PUSH".equals(type) || "MR_MERGED".equals(type)) && branch == null && ref != null) {
            branch = stripHeads(ref);
        }
        Long projectId = parseGenericProjectId(root);
        String commit = firstText(root, "commit", "commitSha", "after", "sha");
        String actor = firstText(root, "actor", "sender", "user");
        String mrId = firstText(root, "mrId", "prId", "mergeRequestId");
        String mrSource = firstText(root, "mrSource", "sourceBranch");
        if (mrSource == null) {
            mrSource = branch;
        }
        String mrTarget = firstText(root, "mrTarget", "targetBranch");
        String repoName = firstText(root, "repoName", "repository");
        if (repoName == null && projectId == null) {
            repoName = text(root, "project");
        }
        String paramsJson = triggerParamsService.normalize(root.get("params"));
        List<String> parts = new ArrayList<>();
        if (type != null) {
            parts.add(type);
        }
        if (branch != null) {
            parts.add("branch=" + branch);
        }
        if (tag != null) {
            parts.add("tag=" + tag);
        }
        if (commit != null) {
            parts.add("commit=" + commit);
        }
        if (actor != null) {
            parts.add("actor=" + actor);
        }
        if (mrId != null) {
            parts.add("mr=" + mrId);
        }
        return new WebhookEvent("generic", delivery, type, firstText(root, "repoUrl", "repositoryUrl"),
                repoName, branch, tag, commit, actor, mrId, mrSource, mrTarget,
                projectId, String.join(" · ", parts), paramsJson);
    }

    private static Long parseGenericProjectId(JSONObject root) {
        Object pid = root.get("projectId");
        if (pid == null) {
            Object project = root.get("project");
            if (project instanceof JSONObject p) {
                pid = p.get("id");
            } else if (project != null) {
                String text = String.valueOf(project).trim();
                if (text.matches("\\d+")) {
                    pid = text;
                }
            }
        }
        if (pid == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(pid).trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("projectId 必须为数字");
        }
    }

    private static JSONObject obj(JSONObject obj, String key) {
        if (obj == null) return null;
        Object value = obj.get(key);
        if (value instanceof JSONObject o) return o;
        return null;
    }

    private static String text(JSONObject obj, String key) {
        if (obj == null) return null;
        Object value = obj.get(key);
        if (value == null || value instanceof JSONObject) return null;
        String s = String.valueOf(value);
        return s.isBlank() ? null : s;
    }

    private static String firstText(JSONObject obj, String... keys) {
        if (obj == null) return null;
        for (String key : keys) {
            String value = text(obj, key);
            if (value != null) return value;
        }
        return null;
    }

    private static boolean bool(JSONObject obj, String key) {
        if (obj == null) return false;
        Object value = obj.get(key);
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value));
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                String v = entry.getValue();
                return v == null || v.isBlank() ? null : v.trim();
            }
        }
        return null;
    }

    private static String stripHeads(String ref) {
        if (ref == null) return null;
        if (ref.startsWith("refs/heads/")) return ref.substring("refs/heads/".length());
        return ref;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
