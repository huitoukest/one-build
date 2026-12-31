package com.onebuild.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 前端静态契约测试（M7 终版）。
 *
 * - 9 业务页 + 登录/兼容页本地 Bootstrap、无 CDN；9 tab / 无侧栏 / 激活态 / admin.html 重定向。
 * - 时间格式 YYYY-MM-DD HH:MM:SS、耗时、分页、弹窗等共享组件。
 * - 页面级关键区块（项目/任务/步骤/环境/凭证/设置）存在性。
 * - R1 关键逻辑字符串守卫（admin.js 已迁移→指向 environments.js/steps.js）；admin.js 删除后无引用。
 * - 文档约束用文本包含断言，不硬编码行号。
 * - 不启动 Spring 上下文，纯静态文件断言。
 */
class FrontendContractTest {

    private static final String STATIC_DIR = "src/main/resources/static";
    private static final String BOOTSTRAP_CSS = "/vendor/bootstrap/5.3/bootstrap.min.css";
    private static final String BOOTSTRAP_JS = "/vendor/bootstrap/5.3/bootstrap.bundle.min.js";
    private static final String NEW_DOC_WORDING = "允许本地内置 Bootstrap 5.3";

    /** 9 个业务页及其 body[data-page] / 导航 key（Sprint 2.5：触发顶层 tab）。 */
    private static final List<String> SHELL_PAGES = List.of(
            "index.html", "tasks.html", "steps.html", "environments.html", "credentials.html",
            "triggers.html", "audit.html", "users.html", "settings.html");
    private static final List<String> PAGE_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "triggers",
            "audit", "users", "settings");
    private static final List<String> NAV_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "triggers",
            "audit", "users", "settings");
    /** 各页业务脚本（admin.js 已删除，不在此列）。 */
    private static final List<String> PAGE_SCRIPTS = List.of(
            "projects.js", "tasks.js", "steps.js", "environments.js", "credentials.js",
            "triggers.js", "audit.js", "users.js", "settings.js");

    /** 读取项目根相对路径的文本文件。 */
    private static String read(String relativePath) throws IOException {
        return Files.readString(Path.of(relativePath));
    }

    /** 读取静态资源目录下的页面。 */
    private static String page(String name) throws IOException {
        return Files.readString(Path.of(STATIC_DIR, name));
    }

    /** 读取静态资源目录下的 JS。 */
    private static String js(String name) throws IOException {
        return Files.readString(Path.of(STATIC_DIR, "js", name));
    }

    /** 读取静态资源目录下的 CSS。 */
    private static String css() throws IOException {
        return read(Path.of(STATIC_DIR, "css", "app.css").toString());
    }

    /** 断言文本包含指定片段，失败信息标明来源。 */
    private static void contains(String source, String expected, String label) {
        assertTrue(source.contains(expected), label + " 应包含: " + expected);
    }

    /** 断言文本不包含指定片段，失败信息标明来源。 */
    private static void absent(String source, String forbidden, String label) {
        assertFalse(source.contains(forbidden), label + " 不应包含: " + forbidden);
    }

    /** 断言一段 HTML/源码含多个 id= 关键区块。 */
    private static void hasIds(String source, String label, String... ids) {
        for (String id : ids) {
            contains(source, "id=\"" + id + "\"", label);
        }
    }

    /** 统计子串出现次数（供文档约束多点断言使用，避免硬编码行号）。 */
    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    /** vendor 三文件已由 W0 落地。 */
    @Test
    void vendorAssetsExist() {
        assertTrue(Files.isRegularFile(Path.of(STATIC_DIR, "vendor/bootstrap/5.3/bootstrap.min.css")),
                "bootstrap.min.css 应存在");
        assertTrue(Files.isRegularFile(Path.of(STATIC_DIR, "vendor/bootstrap/5.3/bootstrap.bundle.min.js")),
                "bootstrap.bundle.min.js 应存在");
        assertTrue(Files.isRegularFile(Path.of(STATIC_DIR, "vendor/bootstrap/5.3/LICENSE")),
                "LICENSE 应存在");
    }

    /** 9 业务页 + 登录页引用本地 Bootstrap；自有静态资源（含 admin.html 兼容页）无外部 CDN。 */
    @Test
    void pagesReferenceLocalBootstrapWithoutCdn() throws IOException {
        List<String> localBootstrapPages = new java.util.ArrayList<>(SHELL_PAGES);
        localBootstrapPages.add("login.html");
        for (String name : localBootstrapPages) {
            String html = page(name);
            contains(html, BOOTSTRAP_CSS, name);
            contains(html, BOOTSTRAP_JS, name);
            absent(html, "https://", name);
            absent(html, "cdn.jsdelivr", name);
            absent(html, "cdnjs", name);
            absent(html, "unpkg", name);
        }
        // admin.html 仅作兼容重定向，不含 Bootstrap 引用，但同样受无 CDN 约束（由下方全目录扫描覆盖）。
        Path staticRoot = Path.of(STATIC_DIR);
        try (Stream<Path> paths = Files.walk(staticRoot)) {
            List<Path> cdnRefs = paths.filter(Files::isRegularFile)
                    .filter(path -> !path.toString().replace('\\', '/').contains("/vendor/"))
                    .filter(path -> {
                        try {
                            return Files.readString(path).contains("https://");
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }).toList();
            assertTrue(cdnRefs.isEmpty(), "自有静态资源不应有 https:// CDN 引用: " + cdnRefs);
        }
    }

    /** 9 业务页统一 9 tab、无侧栏、body[data-page]、面包屑/退出；激活态由 common.js + app.css 提供。 */
    @Test
    void shellHasNineTabsAndNoSidebar() throws IOException {
        for (int i = 0; i < SHELL_PAGES.size(); i++) {
            String name = SHELL_PAGES.get(i);
            String html = page(name);
            contains(html, "data-page=\"" + PAGE_KEYS.get(i) + "\"", name);
            contains(html, "ob-topbar", name);
            contains(html, "id=\"breadcrumb\"", name);
            contains(html, "id=\"logoutLink\"", name);
            int lastNavPos = -1;
            for (String nav : NAV_KEYS) {
                String marker = "data-nav=\"" + nav + "\"";
                contains(html, marker, name);
                int pos = html.indexOf(marker);
                assertTrue(pos > lastNavPos, name + " 导航顺序应为项目/任务/步骤/环境/凭证/触发/审计日志/用户管理/个人设置");
                lastNavPos = pos;
            }
            absent(html, "id=\"appSidebar\"", name);
            absent(html, "id=\"sidebarToggle\"", name);
            absent(html, "data-bs-toggle", name);
        }
        String login = page("login.html");
        absent(login, "id=\"appSidebar\"", "login.html");
        absent(login, "id=\"breadcrumb\"", "login.html");
        absent(login, "data-page=", "login.html");
        // 激活态：common.js 给当前 data-nav 加 active，app.css 提供 2px 蓝色下划线。
        contains(js("common.js"), "classList.add('active')", "common.js 激活态");
        contains(css(), ".ob-tab.active::after", "app.css 激活态下划线");
    }

    /** 登录页结构、锁定提示与 obReturnTo 回跳。 */
    @Test
    void loginPageStructureAndReturnTo() throws IOException {
        String login = page("login.html");
        contains(login, "<h1>登录</h1>", "login.html");
        contains(login, "one-build 内部自动化构建工具", "login.html");
        for (String id : List.of("loginForm", "username", "password", "msg")) {
            contains(login, "id=\"" + id + "\"", "login.html");
        }
        contains(login, "type=\"submit\"", "login.html");
        contains(login, "连续登录失败 5 次后账号锁定 30 分钟（ip+username 维度）", "login.html");
        contains(login, "X-XSRF-TOKEN", "login.html");
        contains(login, "OB.returnTo()", "login.html");
        contains(js("common.js"), "obReturnTo", "common.js");
    }

    /** admin.html 按 hash 前缀重定向到新页面（兼容页）。 */
    @Test
    void adminHtmlRedirectsByHash() throws IOException {
        String admin = page("admin.html");
        contains(admin, "environments.html#/environments", "admin.html");
        contains(admin, "credentials.html#/credentials", "admin.html");
        contains(admin, "steps.html#/steps", "admin.html");
        contains(admin, "index.html#/recycle", "admin.html");
        contains(admin, "index.html#/projects", "admin.html");
        contains(admin, "location.replace", "admin.html");
        absent(admin, "id=\"appSidebar\"", "admin.html");
        absent(admin, "data-tab=\"environments\"", "admin.html");
        absent(admin, "https://", "admin.html");
    }

    /** common.js 共享组件：秒级时间/耗时/分页/弹窗/badge/日志/外壳绑定。 */
    @Test
    void commonJsSharedComponents() throws IOException {
        String common = js("common.js");
        contains(common, "YYYY-MM-DD HH:MM:SS", "common.js");
        contains(common, "function fmtTime", "common.js");
        contains(common, "function fmtDuration", "common.js");
        contains(common, "function pager", "common.js");
        contains(common, "function modal", "common.js");
        contains(common, "function badge", "common.js");
        contains(common, "function logLines", "common.js");
        contains(common, "function bindShell", "common.js");
        contains(common, "data-nav", "common.js");
        contains(common, "get user()", "common.js");
        contains(common, "DOMContentLoaded", "common.js");
        contains(common, "bindSidebar", "common.js");
        contains(common, "renderBreadcrumb", "common.js");
        absent(common, "毫秒", "common.js");
        absent(common, "年' + Number", "common.js");
    }

    /** 各业务脚本仍绑定共享外壳函数（admin.js 已删除）。 */
    @Test
    void pageScriptsBindCommon() throws IOException {
        for (String name : PAGE_SCRIPTS) {
            String script = js(name);
            contains(script, "OB.bindSidebar()", name);
            contains(script, "OB.renderBreadcrumb()", name);
        }
    }

    /** app.css 新 token/外壳样式，并保留通用类。 */
    @Test
    void appCssNewTokensAndLegacyClasses() throws IOException {
        String style = css();
        contains(style, "html { font-size: 14px; }", "app.css");
        contains(style, "--fs-base: 14px", "app.css");
        contains(style, "--ob-primary: #0D6EFD", "app.css");
        contains(style, "--ob-bg: #F8F9FA", "app.css");
        contains(style, "--ob-text: #212529", "app.css");
        contains(style, "--ob-muted: #6C757D", "app.css");
        contains(style, "--ob-border: #DEE2E6", "app.css");
        contains(style, "height: 2px", "app.css");
        contains(style, "background: #0D6EFD", "app.css");
        contains(style, "max-width: 1920px", "app.css");
        contains(style, "padding: 24px 48px", "app.css");
        contains(style, "padding: 24px 16px", "app.css");
        contains(style, "z-index: 150", "app.css");
        contains(style, "max-height: 65vh", "app.css");
        contains(style, ".log-level", "app.css");
        contains(style, "font-weight: 700", "app.css");
        absent(style, "margin-left: 220px", "app.css");
        for (String cls : List.of(".panel", ".kv", ".ob-project-grid", ".env-chips", "pre.log",
                ".ob-badge", ".ob-progress-bar", ".ob-breadcrumb", ".ob-toast",
                ".ob-modal-overlay", ".ob-modal-card", ".ob-modal-body", ".ob-tabs", ".ob-btn")) {
            contains(style, cls, "app.css");
        }
        Matcher matcher = Pattern.compile("\\.[A-Za-z][A-Za-z0-9_-]*").matcher(style);
        Set<String> classes = new HashSet<>();
        while (matcher.find()) {
            classes.add(matcher.group());
        }
        for (String bare : List.of(".badge", ".progress", ".progress-bar", ".breadcrumb", ".toast",
                ".modal-overlay", ".modal-card", ".modal-body", ".tabs", ".btn")) {
            assertFalse(classes.contains(bare), "app.css 不应有未加 ob- 前缀的同名类: " + bare);
        }
    }

    /** 页面级关键区块：项目列表/详情、任务表/详情、步骤表/详情、环境表/个人变量、凭证表、设置改密。 */
    @Test
    void pageLevelKeyBlocks() throws IOException {
        // 项目页：左列表 + 右详情（来源 chips / 部署环境 / 分支表 / 进度卡）
        hasIds(page("index.html"), "index.html",
                "pjSearch", "pjList", "pjListPager", "pjNewTop",
                "pjDetail", "pjName", "pjSourceChips", "pjEnvChips",
                "pjBranchBody", "pjProgressCard", "pjSourceCount");
        // 任务页：筛选 chips + 表 + 详情时间线 + 复制 URL
        hasIds(page("tasks.html"), "tasks.html",
                "tkSearch", "tkResultChips", "tkTypeChips", "tkTaskBody", "tkPager",
                "tkDetailView", "tkSteps", "tkSummary", "tkCopyUrl");
        // 步骤页：项目/环境选择 + 步骤表 + 详情命令弹窗 + 新增弹窗入口
        hasIds(page("steps.html"), "steps.html",
                "projectChips", "envChips", "statusChips", "typeChips", "stepNew",
                "stepBody", "stepsPager", "viewCommand",
                "stepsDetail", "detailCommand", "detailCopyConfig", "envResolveList");
        // 环境页：环境表 + 个人变量卡（按环境一套）
        hasIds(page("environments.html"), "environments.html",
                "evNew", "evBody", "evPager",
                "evPersonalSelect", "evPersonalConfig", "evPersonalList");
        // 凭证页：凭证表（类型/名称/脱敏值/引用项目）
        hasIds(page("credentials.html"), "credentials.html",
                "crNew", "crBody", "crPager");
        // 设置页：账号信息 + 改密表单（原/新/确认/保存）+ 时间格式展示
        hasIds(page("settings.html"), "settings.html",
                "stUsername", "stRole", "stOld", "stNew", "stConfirm", "stPwdErr", "stSavePwd", "stSession");
        contains(page("settings.html"), "YYYY-MM-DD HH:MM:SS", "settings.html 时间格式");
    }

    /** 简单用户管理：用户管理顶层管理员 tab（独立 users.html）+ 普通用户隐藏配置导航/项目配置按钮与路由守卫。 */
    @Test
    void simpleUserManagementFrontendContract() throws IOException {
        String usersHtml = page("users.html");
        hasIds(usersHtml, "users.html", "usNewUsername", "usNewPassword",
                "usAddUser", "usUserMsg", "usUserBody");
        contains(usersHtml, "data-page=\"users\"", "users.html 页面 key");
        contains(usersHtml, "data-nav=\"users\" data-admin-only", "users.html 用户管理顶层 tab 仅管理员");
        contains(usersHtml, "bcrypt", "users.html 新密码 bcrypt 存储说明");
        contains(usersHtml, "兼容旧 md5", "users.html 旧 md5 兼容说明");

        String settingsHtml = page("settings.html");
        absent(settingsHtml, "stUsersPanel", "settings.html 用户管理已迁移为顶层 tab");
        absent(settingsHtml, "stNewUsername", "settings.html 不再包含用户管理表单");
        contains(settingsHtml, "bcrypt", "settings.html 新密码 bcrypt 存储说明");
        contains(settingsHtml, "兼容旧 md5", "settings.html 旧 md5 兼容说明");

        String common = js("common.js");
        contains(common, "data-admin-only", "common.js 角色可见性");
        contains(common, "function isAdminUser", "common.js 管理员判断");
        contains(common, "page === 'users'", "common.js 用户管理页管理员守卫");
        contains(common, "location.replace('/index.html#/projects')", "common.js 非管理员配置页重定向");

        for (String name : SHELL_PAGES) {
            String html = page(name);
            contains(html, "data-nav=\"steps\" data-admin-only", name + " 步骤导航仅管理员");
            contains(html, "data-nav=\"environments\" data-admin-only", name + " 环境导航仅管理员");
            contains(html, "data-nav=\"credentials\" data-admin-only", name + " 凭证导航仅管理员");
            contains(html, "data-nav=\"triggers\" data-admin-only", name + " 触发导航仅管理员");
            contains(html, "href=\"triggers.html#/triggers\"", name + " 触发导航入口");
            contains(html, "data-nav=\"audit\" data-admin-only", name + " 审计日志导航仅管理员");
            contains(html, "data-nav=\"users\" data-admin-only", name + " 用户管理导航仅管理员");
        }

        String index = page("index.html");
        contains(index, "id=\"pjNewTop\" type=\"button\" class=\"btn ob-btn primary\" data-admin-only",
                "index.html 新建项目仅管理员");
        contains(index, "id=\"pjRecycle\" type=\"button\" class=\"btn ob-btn\" data-admin-only",
                "index.html 回收站仅管理员");
        contains(index, "普通用户可登录、修改自身密码、项目选入/切换环境、部署/触发与查看任务和日志",
                "index.html 普通用户权限说明");

        contains(js("projects.js"), "OB.isAdmin()", "projects.js 管理员路由/表单守卫");
        contains(js("tasks.js"), "仅任务发起人或管理员可取消", "tasks.js 取消权限提示");
        String users = js("users.js");
        for (String needle : List.of("/api/users", "newPassword", "重置密码", "初始密码")) {
            contains(users, needle, "users.js 用户管理");
        }
        absent(js("settings.js"), "/api/users", "settings.js 不再包含用户管理逻辑");
    }

    /** 统一加载态 + 项目页 A 方案（先渲染选入再异步加载分支）+ SSH 私钥帮助按钮契约。 */
    @Test
    void loadingUxAndSshKeyHelpFrontendContract() throws IOException {
        String common = js("common.js");
        contains(common, "function loading", "common.js 统一加载态");
        contains(common, "function tableLoading", "common.js 表格加载行");
        contains(common, "ob-loading-spinner", "common.js 加载图标");
        contains(common, "obGlobalLoading", "common.js 全局加载条");
        contains(common, "beginGlobalLoading", "common.js 全局加载计数");

        String style = css();
        contains(style, ".ob-loading-spinner", "app.css 加载图标");
        contains(style, "@keyframes ob-spin", "app.css 旋转动画");
        contains(style, ".ob-global-loading", "app.css 全局加载条");

        for (String name : List.of("index.html", "tasks.html", "environments.html",
                "credentials.html", "users.html")) {
            contains(page(name), "ob-loading-spinner", name + " 初始统一加载态");
        }
        contains(js("steps.js"), "OB.tableLoading(9, '正在加载步骤…')", "steps.js 统一加载态");

        String projects = js("projects.js");
        contains(projects, "branchesPromise", "projects.js 分支列表异步加载");
        contains(projects, "OB.loading('正在加载选入…')", "projects.js 选入加载态");
        contains(projects, "OB.tableLoading(4, '正在加载分支列表…')", "projects.js 分支加载态");
        // A 方案：deployment-context 返回后立即渲染选入，再启动分支拉取
        int renderChip = projects.indexOf("// 先展示选入/目标分支/上下文");
        int loadBranch = projects.indexOf("const branchesPromise = loadBranches(0);");
        assertTrue(renderChip > 0 && loadBranch > renderChip,
                "projects.js 应先渲染来源分支选入，再异步加载分支列表");

        String credentials = js("credentials.js");
        contains(credentials, "crKeyHelp", "credentials.js 私钥帮助按钮");
        contains(credentials, "openSshKeyHelp", "credentials.js 私钥帮助弹窗");
        contains(credentials, "SSH 私钥标准格式示例", "credentials.js 标准格式示例标题");
        contains(credentials, "字面量", "credentials.js 常见格式转换说明");
        contains(page("credentials.html"), "点击值旁 ? 查看标准示例", "credentials.html 帮助说明");
        contains(read(Path.of(STATIC_DIR, "css", "credentials.css").toString()),
                ".cr-help-btn", "credentials.css 帮助按钮样式");
    }

    /** 合并冲突显示冲突分支 + 保留冲突分支之前已合入状态的前端契约。 */
    @Test
    void conflictBranchDisplayFrontendContract() throws IOException {
        String projects = js("projects.js");
        contains(projects, "conflictBranchOf", "projects.js 冲突分支解析");
        contains(projects, "pj-conflict-branch", "projects.js 冲突分支高亮");
        contains(projects, "冲突分支：", "projects.js 冲突分支展示");
        contains(projects, "'git merge origin/' + source", "projects.js 处理命令使用实际冲突分支");
        contains(projects, "renderTaskNotice(state.lastTask)", "projects.js 刷新后恢复冲突提示");

        String tasks = js("tasks.js");
        contains(tasks, "conflictBranchOf", "tasks.js 冲突分支解析");
        contains(tasks, "['冲突分支'", "tasks.js 任务详情冲突分支行");
        contains(tasks, "tk-conflict-banner", "tasks.js 冲突提示条");
        contains(tasks, "tk-conflict-branch", "tasks.js 任务列表冲突分支");

        contains(read(Path.of(STATIC_DIR, "css", "projects.css").toString()),
                ".pj-conflict-branch", "projects.css 冲突分支样式");
        contains(read(Path.of(STATIC_DIR, "css", "tasks.css").toString()),
                ".tk-conflict-banner", "tasks.css 冲突提示条样式");
    }

    /** R1 已验功能的关键逻辑字符串保留（admin.js 守卫迁移后指向 environments.js / steps.js）。 */
    @Test
    void r1LogicStringsRetained() throws IOException {
        String common = js("common.js");
        contains(common, "X-XSRF-TOKEN", "common.js");
        contains(common, "response.status === 401", "common.js");
        contains(common, "data.code !== 0", "common.js");
        contains(common, "return new Promise", "common.js");
        contains(common, "bar.style.width = percent", "common.js");
        // 原 admin.js 的 raw || 'environments' 默认路由守卫 → common.js 面包屑/路由映射保留。
        contains(common, "function ensureRoute", "common.js 默认路由守卫");
        contains(common, "environments: '环境'", "common.js 环境路由映射");

        String projects = js("projects.js");
        contains(projects, "e.code === 4001", "projects.js");
        contains(projects, "data.taskId", "projects.js");
        contains(projects, "afterId", "projects.js");
        contains(projects, "3000", "projects.js");
        contains(projects, "OB.ensureRoute('projects')", "projects.js");
        contains(projects, "progressLabel", "projects.js");

        String tasks = js("tasks.js");
        contains(tasks, "OB.ensureRoute('tasks')", "tasks.js");
        contains(tasks, "afterId", "tasks.js");
        contains(tasks, "await OB.confirm", "tasks.js");
        contains(tasks, "data-open", "tasks.js");
        contains(tasks, "data-log", "tasks.js");

        // admin.js 已删除；其 R1 守卫迁移到 environments.js（环境/个人变量），步骤复制守卫在 steps.js。
        String environments = js("environments.js");
        contains(environments, "applyRemoteDeferUi", "environments.js");
        contains(environments, "renderTargetValues", "environments.js");
        contains(environments, "pickEnvironment", "environments.js");
        contains(environments, "copyTargetEnv", "environments.js");
        contains(environments, "await OB.confirm", "environments.js");

        String steps = js("steps.js");
        contains(steps, "OB.ensureRoute('steps')", "steps.js");
        contains(steps, "pickEnvironment", "steps.js");
        contains(steps, "copyTargetEnv", "steps.js");
        contains(steps, "copyRelPath", "steps.js");
        contains(steps, "copyAbsPath", "steps.js");
        contains(steps, "useWorkdir", "steps.js");
        contains(steps, "await OB.confirm", "steps.js");

        contains(read("src/main/java/com/onebuild/environment/EnvAssembler.java"),
                "OB_KNOWN_HOSTS", "EnvAssembler.java");
    }

    /** admin.js 迁移后删除，静态资源不得再引用它。 */
    @Test
    void adminJsRemovedWithoutReferences() throws IOException {
        assertFalse(Files.isRegularFile(Path.of(STATIC_DIR, "js", "admin.js")),
                "js/admin.js 应在 R1 守卫迁移后删除");
        Path staticRoot = Path.of(STATIC_DIR);
        try (Stream<Path> paths = Files.walk(staticRoot)) {
            List<Path> refs = paths.filter(Files::isRegularFile)
                    .filter(path -> {
                        try {
                            return Files.readString(path).contains("admin.js");
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }).toList();
            assertTrue(refs.isEmpty(), "静态资源不应再引用 admin.js: " + refs);
        }
    }

    /** SecurityConfig 已对 vendor 静态资源放行。 */
    @Test
    void securityConfigPermitsVendor() throws IOException {
        contains(read("src/main/java/com/onebuild/config/SecurityConfig.java"),
                "\"/vendor/**\"", "SecurityConfig.java");
    }

    /**
     * W3 统一步骤模型静态契约（REQ-10 / AC-23）。
     *
     * <p>旧 INIT 卡片、{@code /init}、{@code /steps/order}、{@code step:-1}、硬编码 ⓪/① 卡片与
     * {@code step--1} 守卫已按设计 §11.2 删除；此处断言新 UI 的真实标识与仍适用的共享守卫。</p>
     */
    @Test
    void unifiedStepsFrontendContract() throws IOException {
        // 步骤页：无 INIT 卡片与旧排序值文案；类别筛选 / 排序值 / 内置 / AUTO 关键标识真实存在
        String stepsHtml = page("steps.html");
        absent(stepsHtml, "initHookCard", "steps.html 不应保留独立 INIT 配置卡片");
        absent(stepsHtml, "排序值（≥1）", "steps.html 不应保留旧「排序值 ≥1」文案");
        hasIds(stepsHtml, "steps.html", "typeChips", "stepBody", "stepNew", "stepsPager",
                "viewCommand", "stepsDetail", "detailCommand", "detailCopyConfig", "envResolveList",
                "detailSortValue", "copyRelPath", "copyAbsPath", "useWorkdir", "treeBreadcrumb",
                "treeList", "treeMsg");
        for (String label : List.of("预处理", "自动处理", "自定义步骤", "结束前步骤")) {
            contains(stepsHtml, label, "steps.html 类别标签");
        }
        contains(stepsHtml, "排序值 0–1000", "steps.html 排序值 0-1000 口径");
        contains(stepsHtml, "AUTO1≤AUTO2≤AUTO3", "steps.html 内置排序值约束");
        contains(stepsHtml, "autoPush", "steps.html AUTO3 与 autoPush 映射");
        contains(stepsHtml, "自动推送目标分支到远端", "steps.html autoPush 开关文案");
        contains(stepsHtml, "FILE_PATH", "steps.html 工作空间/FILE_PATH 规则");

        String steps = js("steps.js");
        absent(steps, "+ '/init'", "steps.js 不应调用 /init");
        absent(steps, "steps/order", "steps.js 不应调用 /steps/order");
        absent(steps, "saveInit", "steps.js 不应保留 INIT 保存逻辑");
        absent(steps, "deleteInit", "steps.js 不应保留 INIT 删除逻辑");
        absent(steps, "reorderAfterInsert", "steps.js 不应保留旧自由重排");
        for (String field : List.of("stepCategory", "sortValue", "builtinKey", "systemManaged",
                "effectiveEnabled", "categoryLabel")) {
            contains(steps, field, "steps.js 统一步骤字段");
        }
        contains(steps, "排序值必须为 0-1000 的整数", "steps.js 排序值前端校验");
        contains(steps, "AUTO1≤AUTO2≤AUTO3", "steps.js 内置排序值约束");
        contains(steps, "由项目自动推送开关控制", "steps.js AUTO3 有效启用文案");
        contains(steps, "预处理", "steps.js 类别文案");
        contains(steps, "结束前步骤", "steps.js 类别文案");
        // 仍适用的共享守卫（设计 §9.2 / §11.2）
        contains(steps, "OB.ensureRoute('steps')", "steps.js 路由守卫");
        contains(steps, "pickEnvironment", "steps.js 复制配置环境选择");
        contains(steps, "copyTargetEnv", "steps.js 复制配置守卫");
        contains(steps, "copyRelPath", "steps.js 目录树复制相对路径");
        contains(steps, "copyAbsPath", "steps.js 目录树复制绝对路径");
        contains(steps, "useWorkdir", "steps.js 目录树填入工作目录");
        contains(steps, "await OB.confirm", "steps.js 二次确认");

        // 任务页：移除硬编码 INIT/合并卡与 -1 索引，按 task.steps 统一渲染
        String tasks = js("tasks.js");
        absent(tasks, "⓪ 初始化钩子", "tasks.js 不应有 INIT 时间线卡");
        absent(tasks, "① 自动合并", "tasks.js 不应有硬编码合并卡");
        absent(tasks, "step: -1", "tasks.js 不应有 -1 日志下标");
        absent(tasks, "index < 0", "tasks.js 不应有仅 >=0 特判");
        absent(tasks, "mergeCardStatus", "tasks.js 不应保留合并卡状态函数");
        contains(tasks, "detail.steps", "tasks.js 统一时间线渲染");
        contains(tasks, "steps.slice()", "tasks.js 按 task stepIndex 排序渲染");
        contains(tasks, "stepCategory", "tasks.js 类别徽标");
        contains(tasks, "builtinKey", "tasks.js 内置标签");
        contains(tasks, "OB.ensureRoute('tasks')", "tasks.js 路由守卫");
        contains(tasks, "afterId", "tasks.js 日志增量");
        contains(tasks, "await OB.confirm", "tasks.js 二次确认");
        contains(tasks, "data-open", "tasks.js 任务打开守卫");
        contains(tasks, "data-log", "tasks.js 日志深链守卫");
        contains(tasks, "params.set('step', String(raw))", "tasks.js 统一 step 深链参数");

        // 项目页：autoPush 开关与详情、无 INIT/-1 特判、统一阶段卡与日志过滤
        String projects = js("projects.js");
        contains(projects, "pjFAutoPush", "projects.js 自动推送开关");
        contains(projects, "pjAutoPush", "projects.js 项目详情自动推送");
        contains(projects, "autoPush", "projects.js 提交 autoPush 字段");
        absent(projects, "step--1", "projects.js 不应有 INIT 阶段卡");
        absent(projects, "failedStage === 'INIT'", "projects.js 不应有 INIT 失败阶段特判");
        absent(projects, "Number(step.stepIndex) >= 0", "projects.js 不应有排除 INIT 的进度特判");
        absent(projects, "/^-?\\d+$/", "projects.js 不应有 -1 日志路由");
        contains(projects, "OB.ensureRoute('projects')", "projects.js 路由守卫");
        contains(projects, "progressLabel", "projects.js 进度标签");
        contains(projects, "repoType: el('pjFRepoType').value", "projects.js 校验带类型");

        String index = page("index.html");
        hasIds(index, "index.html", "pjFAutoPush", "pjAutoPush");
        contains(index, "自动推送目标分支到远端", "index.html autoPush 开关标签");
        contains(index, "FILE_PATH", "index.html FILE_PATH 工作空间警告");
        contains(index, "GIT_HTTP", "index.html 远程 HTTP 类型");
        contains(index, "GIT_SSH", "index.html 远程 SSH 类型");
        absent(index, "预留", "index.html 远程类型不应标预留");
    }

    /** Sprint 2.4 前端静态契约：审计顶层 tab、验证步骤(自定义 Header)、步骤网格、清理/强制取消与缓存刷新（撤销功能已取消）。 */
    @Test
    void sprint24FrontendContract() throws IOException {
        String auditHtml = page("audit.html");
        hasIds(auditHtml, "audit.html", "auAction", "auTargetType", "auKeyword", "auFrom", "auTo",
                "auSearch", "auReset", "auBody", "auPager");
        contains(auditHtml, "data-nav=\"audit\" data-admin-only", "audit.html 审计顶层 tab");
        contains(js("audit.js"), "/api/audit-logs?", "audit.js 审计接口");
        contains(js("common.js"), "page === 'audit'", "common.js 审计页管理员守卫");
        absent(js("common.js"), "openUndoModal", "common.js 不应含已取消的撤销弹窗");
        absent(auditHtml, "value=\"UNDO\"", "audit.html 不应含已取消的 UNDO 审计筛选");
        absent(js("audit.js"), "UNDO", "audit.js 不应含已取消的 UNDO 审计映射");

        String settingsHtml = page("settings.html");
        absent(settingsHtml, "stAudit", "settings.html 不再包含审计面板");

        String steps = js("steps.js");
        contains(steps, "VERIFY_HTTP", "steps.js 验证步骤模式");
        contains(steps, "data-role=\"headers\"", "steps.js 自定义请求头编辑");
        for (String field : List.of("expectedStatus", "expectedContent", "delaySeconds",
                "timeoutSeconds", "intervalSeconds", "requestTimeoutSeconds")) {
            contains(steps, field, "steps.js 验证配置字段 " + field);
        }

        String tasks = js("tasks.js");
        contains(tasks, "tk-step-grid", "tasks.js 步骤方框网格");
        contains(tasks, "force-cancel", "tasks.js 强制取消接口");
        contains(tasks, "forceCancelled", "tasks.js 强制取消标识");
        contains(tasks, "stepIndex", "tasks.js 统一 stepIndex");
        absent(page("tasks.html"), "tkUndoBtn", "tasks.html 不应含已取消的撤销按钮");
        absent(tasks, "undoOfTaskId", "tasks.js 不应含已取消的撤销来源标识");
        absent(tasks, "openUndoModal", "tasks.js 不应含已取消的撤销弹窗");

        String projects = js("projects.js");
        contains(projects, "/branches/refresh", "projects.js 手动刷新缓存接口");
        contains(projects, "/cleanup-policy", "projects.js 清理策略接口");
        contains(projects, "/cleanup/run", "projects.js 手动清理接口");
        contains(projects, "dryRun", "projects.js dry-run 预览");
        contains(projects, "pj-step-grid", "projects.js 部署日志阶段步骤网格");
        absent(projects, "撤销最近成功来源", "projects.js 不应含已取消的撤销入口");
        absent(projects, "openUndoModal", "projects.js 不应含已取消的撤销弹窗");
        contains(read("src/main/resources/static/css/tasks.css"), ".tk-step-grid", "tasks.css 步骤网格样式");

        String style = css();
        contains(style, ".ob-modal-card", "app.css 弹窗");
        absent(style, ".ob-undo-", "app.css 不应含已取消的撤销弹窗样式");
        // 原型的说明块不得进入实际界面
        String staticAudit = js("audit.js") + js("users.js") + steps + tasks + projects;
        absent(staticAudit, "原型说明（非界面元素）", "前端不应渲染原型说明块");
        absent(page("audit.html") + page("settings.html") + page("users.html"),
                "原型说明（非界面元素）", "页面不应渲染原型说明块");
    }

    /** 全局弹窗尺寸约束：所有 ob-modal-card 变体宽高 ≤ 视口 90%，超出时仅内容区内部滚动。 */
    @Test
    void modalViewportConstraints() throws IOException {
        String style = css();
        // 高度上限与窄屏 min-width 收敛
        contains(style, "max-height: 90vh", "app.css 弹窗高度上限 90vh");
        contains(style, "min(360px, 90vw)", "app.css 弹窗 min-width 窄屏收敛");
        // 各宽度变体：原上限与 90vw 取小（基础/lg/sm/日志/进度）
        contains(style, "min(720px, 90vw)", "app.css 基础弹窗宽度上限");
        contains(style, "min(1120px, 90vw)", "app.css lg 弹窗宽度上限");
        contains(style, "min(480px, 90vw)", "app.css sm 弹窗宽度上限");
        contains(style, "min(1320px, 90vw)", "app.css 日志弹窗宽度上限");
        contains(style, "min(520px, 90vw)", "app.css 进度弹窗宽度上限");
        // 卡片 flex 列：标题/操作区固定不伸缩，内容区 flex 收缩并可纵向滚动
        contains(style, "display: flex; flex-direction: column; overflow: hidden", "app.css 弹窗卡片 flex 列");
        contains(style, "flex: 0 0 auto", "app.css 标题/操作区不伸缩");
        contains(style, "flex: 1 1 auto; min-height: 0; overflow: auto", "app.css 内容区内部滚动");
        contains(style, "padding: min(5vh, 20px) 5vw", "app.css overlay 内边距");
        // 日志弹窗 pre 纳入 flex、可滚动，保留 65vh 上限（<90vh，外层再封顶）
        contains(style,
                "pre.log.log-modal-body { flex: 1 1 auto; min-height: 200px; max-height: 65vh; overflow: auto; }",
                "app.css 日志弹窗滚动");
        // 全局 border-box：padding 不撑破 90vw/90vh
        contains(style, "* { box-sizing: border-box; }", "app.css border-box");
    }

    /** Sprint 2.5 前端静态契约：9 tab 触发页、规则/历史/令牌/Webhook/开放 API 与任务触发来源。 */
    @Test
    void sprint25TriggersFrontendContract() throws IOException {
        String triggersHtml = page("triggers.html");
        contains(triggersHtml, "data-page=\"triggers\"", "triggers.html 页面 key");
        contains(triggersHtml, "data-nav=\"triggers\" data-admin-only", "triggers.html 触发顶层 tab 仅管理员");
        contains(triggersHtml, "/css/triggers.css", "triggers.html 私有样式");
        contains(triggersHtml, "/js/triggers.js", "triggers.html 业务脚本");
        contains(triggersHtml, "<h2>触发规则</h2>", "triggers.html 页面标题");
        hasIds(triggersHtml, "triggers.html",
                "trgRuleNew", "trgEnvFilter", "trgProjectFilter", "trgEventFilter", "trgEnabledFilter",
                "trgKeyword", "trgRulesBody", "trgRulesPager",
                "trgHistoryStats", "trgHistoryBody", "trgHistoryPager",
                "trgTokenNew", "tkTokenValue", "trgTokensBody", "trgTokensPager",
                "trgWebhookUrl", "trgWebhookCopy", "trgPlatformTabs", "trgPlatformBody",
                "trgOpenApiUrl", "trgOpenApiCopy");
        for (String key : List.of("triggers", "trigger-history", "trigger-tokens",
                "trigger-webhook", "trigger-openapi")) {
            contains(triggersHtml, "data-subtab=\"" + key + "\"", "triggers.html 子 tab " + key);
        }
        contains(triggersHtml, "Authorization: Bearer &lt;token&gt;", "triggers.html Bearer 头部说明");
        contains(triggersHtml, "auto_merge/", "triggers.html 忽略自动合并分支说明");
        contains(triggersHtml, "\"ruleId\": \"1842000000000000012\"", "triggers.html 雪花 ruleId 示例");
        contains(triggersHtml, "令牌值（精确等值，如 env_…）", "triggers.html 令牌值精确查询输入");

        String common = js("common.js");
        contains(common, "page === 'triggers'", "common.js 触发页管理员守卫");
        contains(common, "triggers: '触发'", "common.js 面包屑映射");
        for (String label : List.of("'triggers.html': '触发'", "'trigger-rules': '触发规则'",
                "'trigger-history': '触发历史'", "'trigger-tokens': '令牌管理'",
                "'trigger-webhook': 'Webhook 接入'", "'trigger-openapi': '开放 API'")) {
            contains(common, label, "common.js 触发相关标签 " + label);
        }

        String auditHtml = page("audit.html");
        String audit = js("audit.js");
        contains(auditHtml, "value=\"TRIGGER_RULE\"", "audit.html 规则审计对象类型");
        contains(auditHtml, "value=\"TOKEN\"", "audit.html 令牌审计对象类型");
        contains(auditHtml, "value=\"TOGGLE\"", "audit.html 启停审计动作");
        contains(audit, "'TRIGGER_RULE', 'TOKEN'", "audit.js 规则与令牌对象类型");
        contains(audit, "'TOGGLE'", "audit.js 启停审计动作");

        String triggers = js("triggers.js");
        contains(triggers, "OB.ensureRoute('triggers')", "triggers.js 默认子路由");
        contains(triggers, "OB.api('/api/environments')", "triggers.js 环境下拉");
        contains(triggers, "/api/projects?page=0&size=500", "triggers.js 项目下拉");
        contains(triggers, "/branches?page=0&size=200", "triggers.js 分支建议");
        contains(triggers, "/api/trigger-rules", "triggers.js 规则接口");
        contains(triggers, "/api/trigger-rules/cron-preview", "triggers.js Cron 预览接口");
        contains(triggers, "'/api/trigger-rules/' + encodeURIComponent(rule.id) + '/enabled'", "triggers.js 规则启停接口");
        contains(triggers, "'/api/trigger-rules/' + encodeURIComponent(rule.id) + '/run'", "triggers.js 立即执行接口");
        contains(triggers, "String(rule.id || '')", "triggers.js 规则 ID 按字符串处理");
        contains(triggers, "0 0 9 * * 1-5", "triggers.js Cron 预置");
        contains(triggers, "下次执行", "triggers.js Cron 下次时间预览");
        contains(triggers, "/api/trigger-histories", "triggers.js 触发历史接口");
        contains(triggers, "TASK_CREATED", "triggers.js 历史结果映射");
        contains(triggers, "BUSY_SKIPPED", "triggers.js 忙碌跳过结果");
        contains(triggers, "SIGNATURE_FAILED", "triggers.js 验签失败结果");
        contains(triggers, "tasks.html#/task/", "triggers.js 历史跳转任务");

        contains(triggers, "el('trgTokenNew')", "triggers.js 新增令牌按钮绑定与 HTML ID 一致");
        contains(triggers, "'/api/trigger-tokens/search', {\n                method: 'POST'",
                "triggers.js 令牌搜索必须使用 POST body");
        contains(triggers, "token: t.token", "triggers.js 令牌精确搜索提交 body.token");
        absent(triggers, "/trigger-tokens?token=", "triggers.js 令牌值不得出现在 URL 查询串");
        absent(triggers, "/api/trigger-tokens?token", "triggers.js 令牌值不得出现在 URL 查询串");
        contains(triggers, "'/api/trigger-tokens/' + encodeURIComponent(id) + '/plaintext'",
                "triggers.js 多次查看令牌明文");
        contains(triggers, "'/api/trigger-tokens/' + encodeURIComponent(item.id) + '/revoke'",
                "triggers.js 吊销令牌");
        contains(triggers, "***************", "triggers.js 默认掩码为前缀 + 15 个 *");
        contains(triggers, "Authorization: Bearer <token>", "triggers.js 开放 API Bearer 说明");
        contains(triggers, "/api/webhooks/github", "triggers.js GitHub Webhook 端点");
        contains(triggers, "X-Hub-Signature-256", "triggers.js GitHub 验签");
        contains(triggers, "X-Gitlab-Token", "triggers.js GitLab 验签");
        contains(triggers, "X-Gitee-Token", "triggers.js Gitee 验签");
        contains(triggers, "X-Gitee-Timestamp", "triggers.js Gitee 签名模式");
        contains(triggers, "deliveryId", "triggers.js deliveryId 去重");
        contains(triggers, "/api/open/trigger", "triggers.js 开放 API 端点");

        String tasks = js("tasks.js");
        contains(tasks, "triggerSourceText", "tasks.js 触发来源摘要");
        contains(tasks, "task.triggerSource", "tasks.js 任务触发来源字段");
        contains(tasks, "TRIGGER_SOURCE_LABELS", "tasks.js 触发来源映射");
        contains(tasks, "'触发来源'", "tasks.js 任务详情触发来源行");
        contains(tasks, "task.triggerCommitSha", "tasks.js 触发 commit 展示");
        contains(tasks, "esc(String(row[1]))", "tasks.js 详情摘要统一转义");

        assertTrue(Files.isRegularFile(Path.of(STATIC_DIR, "css", "triggers.css")),
                "css/triggers.css 应存在");
        contains(read(Path.of(STATIC_DIR, "css", "triggers.css").toString()),
                ".trg-panel", "triggers.css 面板样式");
        absent(triggersHtml + triggers + auditHtml + audit,
                "原型说明（非界面元素）", "触发/审计前端不应渲染原型说明块");
    }

    /**
     * Sprint 2.5 用户体验优化静态契约：
     * 过期时间文本输入（无 datetime-local 溢出）、项目令牌限定环境多选、PUSH 分支过滤可选、
     * 「复制为 curl」弹窗、表单/单选/复选对齐与 ID 引用一致性。
     */
    @Test
    void sprint25UxPolishFrontendContract() throws IOException {
        String triggersHtml = page("triggers.html");
        String triggers = js("triggers.js");
        String triggersCss = read(Path.of(STATIC_DIR, "css", "triggers.css").toString());

        // 1) 日期溢出修复：文本输入 + 明确格式校验 + 「永不过期」快捷按钮，不再使用原生 datetime-local。
        absent(triggers, "datetime-local", "triggers.js 不再使用原生 datetime-local");
        contains(triggers, "id=\"tkFExpiresAt\" type=\"text\"", "triggers.js 过期时间文本输入");
        contains(triggers, "placeholder=\"yyyy-MM-dd HH:mm:ss\"", "triggers.js 过期时间格式提示");
        contains(triggers, "id=\"tkFExpiresNever\"", "triggers.js 永不过期快捷按钮");
        contains(triggers, "过期时间格式应为 yyyy-MM-dd HH:mm:ss", "triggers.js 过期时间格式校验");
        contains(triggers, "过期时间必须晚于当前时间", "triggers.js 过期时间需晚于当前时间校验");
        contains(triggers, "normalizeExpiresAt", "triggers.js 过期时间规范化");

        // 2) 项目令牌限定环境（多选）：仅 PROJECT 显示并提交 environmentIds。
        contains(triggers, "id=\"tkFEnvScopeWrap\"", "triggers.js 限定环境区域");
        contains(triggers, "限定环境（可选，不选表示该项目所有环境可用）", "triggers.js 限定环境说明");
        contains(triggers, "id=\"tkFEnvList\"", "triggers.js 环境多选列表");
        contains(triggers, "data-env-pick", "triggers.js 环境多选复选框");
        contains(triggers, "id=\"tkFEnvClear\"", "triggers.js 清空已选环境");
        contains(triggers, "environmentIds", "triggers.js 提交 environmentIds");
        contains(triggers, "scopeType === 'PROJECT'", "triggers.js 仅项目令牌限定环境");
        contains(triggers, "state.environments", "triggers.js 环境选项来自 state.environments");
        contains(triggers, "scopeLabel", "triggers.js 令牌列表沿用后端 scopeLabel");
        contains(triggersCss, ".trg-env-option", "triggers.css 环境多选样式");

        // 3) PUSH 分支过滤可选：已填来源分支时可留空；来源分支为空时前端提示错误。
        contains(triggers, "未填写来源分支集合时必须填写分支过滤。", "triggers.js PUSH 来源分支为空必填提示");
        contains(triggers, "已填写来源分支集合，可留空；留空时按来源分支集合匹配。",
                "triggers.js PUSH 来源分支非空可选提示");
        absent(triggers, "可选；留空时仅匹配来源分支集合", "triggers.js 不再显示语义矛盾的 PUSH 提示");
        contains(triggers, "syncPushBranchHint", "triggers.js PUSH 分支过滤动态提示");
        contains(triggers, "!body.branchFilter && !sourceBranches.length", "triggers.js 来源分支为空时才要求分支过滤");
        contains(triggers, "PUSH 事件未填写来源分支集合时必须填写分支过滤", "triggers.js PUSH 前端校验提示");
        absent(triggers, "PUSH 事件必须填写分支过滤", "triggers.js 不再固定要求 PUSH 分支过滤");

        // 4) 「复制为 curl」弹窗：6 平台按钮、预取 snippets、点击即复制、不展示明文。
        contains(triggers, "data-copy-as=\"' + esc(id) + '\"", "triggers.js 令牌行复制为按钮");
        contains(triggers, ">复制为</button>", "triggers.js 复制为按钮文案");
        for (String key : List.of("github", "gitlab", "gitee", "gitea", "generic", "openapi")) {
            contains(triggers, "data-snippet=\"" + key + "\"", "triggers.js 复制为弹窗按钮 " + key);
        }
        for (String desc : List.of("X-Hub-Signature-256 + push 示例", "X-Gitlab-Token + push 示例",
                "X-Gitee-Token + push 示例", "X-Gitea-Signature + push 示例",
                "Bearer + 归一化 JSON", "Bearer + ruleId 示例")) {
            contains(triggers, desc, "triggers.js 复制为平台简要说明 " + desc);
        }
        contains(triggers, "复制为 curl", "triggers.js 复制为弹窗标题");
        contains(triggers, "'/snippets?origin=' + encodeURIComponent(location.origin)",
                "triggers.js snippets 接口 origin 参数");
        contains(triggers, "encodeURIComponent(item.id)", "triggers.js snippets 仅按令牌 ID 请求");
        contains(triggers, "OB.copyText(text)", "triggers.js 点击即复制预取命令");
        contains(triggers, "已复制 ' + (SNIPPET_LABELS[key] || key) + ' curl 命令",
                "triggers.js 复制为成功提示");
        contains(triggers, "仅写入剪贴板，不在页面展示", "triggers.js 复制为不展示明文");
        absent(triggers, "/snippets?token", "triggers.js snippets URL 不携带令牌值");
        contains(triggersCss, ".trg-snippet-grid", "triggers.css 复制为按钮网格");
        contains(triggersCss, ".trg-snippet-btn:disabled", "triggers.css 复制为按钮禁用态");
        contains(triggersCss, ".trg-snippet-status", "triggers.css 复制为加载/失败提示");

        // 5) 全局 UI 细节：label 与必填 * 同行、单选/复选对齐、操作列换行不溢出。
        contains(triggersCss, ".trg-field > label", "triggers.css label 行内布局");
        contains(triggersCss, "align-items: center", "triggers.css label/单选垂直居中");
        contains(triggersCss, ".trg-req", "triggers.css 必填星号样式");
        contains(triggersCss, ".trg-radio input", "triggers.css 单选控件尺寸");
        contains(triggersCss, ".trg-check input", "triggers.css 复选控件尺寸");
        contains(triggersCss, ".trg-actions", "triggers.css 操作列换行布局");
        contains(triggersCss, "padding: 2px 7px", "triggers.css 操作按钮紧凑内边距");
        contains(triggersCss, "max-width: 100%; overflow-x: auto", "triggers.css 表格容器内滚动");
        contains(triggersHtml, "width:236px", "triggers.html 规则表操作列宽度");
        contains(triggersHtml, "width:260px", "triggers.html 令牌表操作列宽度");
        contains(triggersCss, ".trg-field .hint", "triggers.css hint 紧邻控件");

        // 6) 关键 DOM ID 与 triggers.js el('...') 引用一致（避免 tkTokenNew 类笔误）。
        Matcher idMatcher = Pattern.compile("\\bel\\('([^']+)'\\)").matcher(triggers);
        Set<String> referencedIds = new HashSet<>();
        while (idMatcher.find()) {
            referencedIds.add(idMatcher.group(1));
        }
        assertFalse(referencedIds.isEmpty(), "triggers.js 应至少引用一个静态 DOM ID");
        for (String id : referencedIds) {
            contains(triggersHtml, "id=\"" + id + "\"", "triggers.html 应包含 triggers.js 引用的 ID " + id);
        }

        // 7) 保持 9 页/9 tab、本地 Bootstrap、无 CDN、无旧令牌文案与原型说明块守卫。
        assertTrue(SHELL_PAGES.size() == 9, "应保持 9 个业务页");
        assertTrue(read("src/main/resources/static/triggers.html").contains("data-page=\"triggers\""),
                "triggers.html 应保持 data-page=triggers");
        for (String key : List.of("projects", "tasks", "steps", "environments", "credentials", "triggers",
                "audit", "users", "settings")) {
            contains(triggersHtml, "data-nav=\"" + key + "\"", "triggers.html 应保持 9 主 tab " + key);
        }
        Path staticRoot = Path.of(STATIC_DIR);
        try (Stream<Path> paths = Files.walk(staticRoot)) {
            List<Path> legacyRefs = paths.filter(Files::isRegularFile)
                    .filter(path -> !path.toString().replace('\\', '/').contains("/vendor/"))
                    .filter(path -> {
                        try {
                            String text = Files.readString(path);
                            return text.contains("X-OneBuild-Token")
                                    || text.contains("ob_tk_")
                                    || text.contains("glb");
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }).toList();
            assertTrue(legacyRefs.isEmpty(), "静态资源不应残留旧令牌文案: " + legacyRefs);
        }
        absent(triggersHtml + triggers + triggersCss, "原型说明（非界面元素）", "触发前端不应渲染原型说明块");
    }

    /** 文档约束已同步：文本包含断言，不硬编码行号。 */
    @Test
    void documentConstraintsSynchronized() throws IOException {
        String requirements = read("doc/需求文档.md");
        contains(requirements, NEW_DOC_WORDING, "需求文档.md");
        assertTrue(countOccurrences(requirements, NEW_DOC_WORDING) >= 3,
                "需求文档.md 应在 §4.14 / §11 / §12 三处保留本地 Bootstrap 约束");
        String sprint = read("doc/sprint1.md");
        contains(sprint, NEW_DOC_WORDING, "sprint1.md");
        for (String file : List.of("doc/需求文档.md", "doc/sprint1.md", "README.md")) {
            String text = read(file);
            for (String oldWording : List.of("不使用框架", "无外部前端依赖", "原生 HTML/CSS/JS + fetch")) {
                absent(text, oldWording, file);
            }
        }
    }

    /** Sprint 2.6 SVN 全链路前端契约：SVN 类型/路径浏览/任务冲突/触发规则/Token hook/文档。 */
    @Test
    void sprint26SvnFrontendContract() throws IOException {
        String index = page("index.html");
        contains(index, "<option value=\"SVN\">SVN</option>", "index.html SVN 类型");
        hasIds(index, "index.html SVN 前端锚点", "pjSvnBrowse", "pjBaseLabel", "pjAutoBranchLabel",
                "pjFBaseLabel", "pjSourceTitleText", "pjBranchTableTitle", "pjBranchColName");

        String projects = js("projects.js");
        contains(projects, "SVN: 'SVN'", "projects.js repoTypeLabel SVN");
        contains(projects, "openSvnBrowser", "projects.js SVN 路径浏览");
        contains(projects, "/svn-paths", "projects.js SVN 路径接口");
        contains(projects, "SVN 不适用", "projects.js autoPush SVN 不适用提示");
        contains(projects, "svn checkout", "projects.js SVN 冲突处理命令");
        contains(projects, "svn merge --accept postpone", "projects.js SVN 合并命令");
        contains(projects, "svn resolve --accept working", "projects.js SVN resolve 命令");
        contains(projects, "svn:mergeinfo", "projects.js SVN mergeinfo 提示");
        contains(projects, "冲突来源路径", "projects.js SVN 冲突来源路径");
        contains(projects, "路径浏览", "projects.js 路径浏览入口");
        contains(projects, "禁止 --force", "projects.js SVN 冲突指引禁止 force");
        contains(projects, "getAttribute('data-event')", "projects.js 清理触发事件取值");

        String tasks = js("tasks.js");
        contains(tasks, "SVN_POLL", "tasks.js SVN 轮询来源");
        contains(tasks, "冲突来源路径", "tasks.js 任务冲突来源路径");
        contains(tasks, "svn checkout", "tasks.js SVN 冲突命令");
        contains(tasks, "svn merge --accept postpone", "tasks.js SVN 合并命令");
        contains(tasks, "svn resolve --accept working", "tasks.js SVN resolve 命令");
        contains(tasks, "triggerRevision", "tasks.js 事件修订号");
        contains(tasks, "triggerChangedPaths", "tasks.js 变更路径");
        contains(tasks, "baseRevision", "tasks.js 基准修订号");

        String triggersHtml = page("triggers.html");
        contains(triggersHtml, "<option value=\"SVN_COMMIT\">SVN_COMMIT</option>", "triggers.html SVN_COMMIT 事件选项");
        contains(triggersHtml, "<option value=\"SVN_POLL\">SVN_POLL</option>", "triggers.html SVN_POLL 来源选项");
        contains(triggersHtml, "/api/webhooks/svn", "triggers.html SVN hook 端点说明");
        contains(triggersHtml, "trgSvnHookTemplate", "triggers.html SVN hook 模板");
        contains(triggersHtml, "trgSvnHookUrl", "triggers.html SVN hook URL");
        hasIds(triggersHtml, "triggers.html SVN hook 锚点", "trgSvnHookUrl", "trgSvnHookUrlCopy", "trgSvnHookTemplate");

        String triggers = js("triggers.js");
        contains(triggers, "SVN_COMMIT", "triggers.js SVN_COMMIT 事件");
        contains(triggers, "SVN_POLL", "triggers.js SVN_POLL 来源");
        contains(triggers, "pathFilter", "triggers.js 路径过滤字段");
        contains(triggers, "trgFPathFilter", "triggers.js 路径过滤输入");
        contains(triggers, "trgSvnHookUrl", "triggers.js SVN hook URL 绑定");
        contains(triggers, "trgSvnHookTemplate", "triggers.js SVN hook 模板绑定");
        contains(triggers, "--max-time 10", "triggers.js SVN hook 短超时模板");

        String requirements = read("doc/需求文档.md");
        contains(requirements, "> 版本：v1.19", "doc/需求文档.md 版本 v1.19");
        for (String needle : List.of("SVN_COMMIT", "/api/webhooks/svn", "/branches/auto_merge/",
                "--password-from-stdin", "svn status --xml", "svn revert -R", "SVN_POLL", "Schema v6",
                "SUPER_ADMIN", "app_user.owner_id", "Schema v7", "Sprint 2.8",
                "adminOnly", "admin_only", "Schema v8", "QUEUED", "PROJECT_BUSY", "PROJECT_QUEUE_FULL",
                "keep-on-failure-days", "triggerParams", "OB_TRIGGER_PARAMS", "trigger_params",
                "BUSY_SKIPPED", "10.14")) {
            contains(requirements, needle, "doc/需求文档.md 口径: " + needle);
        }
        String sprint26 = read("doc/sprint2.6.md");
        contains(sprint26, "需求已对齐", "doc/sprint2.6.md 需求对齐");
        contains(sprint26, "SVN_COMMIT", "doc/sprint2.6.md SVN 触发事件");
        contains(sprint26, "/api/webhooks/svn", "doc/sprint2.6.md hook 端点");
        String sprint27 = read("doc/sprint2.7.md");
        contains(sprint27, "需求已对齐", "doc/sprint2.7.md 需求对齐");
        contains(sprint27, "SUPER_ADMIN", "doc/sprint2.7.md 唯一超管");
        contains(sprint27, "owner_id", "doc/sprint2.7.md 归属隔离");
        String sprint28 = read("doc/sprint2.8.md");
        for (String needle : List.of("keep-on-failure-days", "adminOnly", "admin_only", "Schema v8",
                "QUEUED", "PROJECT_BUSY", "PROJECT_QUEUE_FULL", "OB_TRIGGER_PARAMS", "triggerParams",
                "需求已对齐", "独立验收复审通过", "PASS WITH NOTES", "Sprint 2.8")) {
            contains(sprint28, needle, "doc/sprint2.8.md 口径: " + needle);
        }
        String devSpec = read("doc/开发规范.md");
        contains(devSpec, "Sprint 2.6 SVN 固定口径", "doc/开发规范.md SVN 固定口径");
        contains(devSpec, "--password-from-stdin", "doc/开发规范.md SVN 安全注入");
        contains(devSpec, "Sprint 2.7 权限与归属固定口径", "doc/开发规范.md 2.7 固定口径");
        contains(devSpec, "app_user.owner_id", "doc/开发规范.md 2.7 用户归属");
        for (String needle : List.of("Sprint 2.8 固定口径", "adminOnly", "admin_only", "Schema v8",
                "QUEUED", "PROJECT_QUEUE_FULL", "keep-on-failure-days", "OB_TRIGGER_PARAMS",
                "triggerParams", ".code/tmp/surefire", "396 tests")) {
            contains(devSpec, needle, "doc/开发规范.md 2.8 口径: " + needle);
        }
        String readme = read("README.md");
        for (String needle : List.of("OB_TRIGGER_PARAMS", "PROJECT_BUSY", "QUEUED",
                "仅管理员可见/可部署", "失败工作空间保留清理")) {
            contains(readme, needle, "README.md 能力口径: " + needle);
        }
        for (String file : List.of("doc/use/功能使用手册_v1.md", "doc/use/后端启动与配置说明.md",
                "doc/use/前端配置说明.md")) {
            String text = read(file);
            for (String needle : List.of("OB_TRIGGER_PARAMS", "QUEUED", "仅管理员")) {
                contains(text, needle, file + " 2.8 使用口径: " + needle);
            }
        }
    }

    /** Sprint 2.7 三级角色、唯一超管、用户/资源归属与移交前端契约。 */
    @Test
    void sprint27PermissionFrontendContract() throws IOException {
        String common = js("common.js");
        contains(common, "function isSuperAdminUser", "common.js 超管判定");
        contains(common, "data-super-admin-only", "common.js 超管专属可见性");
        contains(common, "function openOwnershipTransfer", "common.js 移交归属弹窗");
        contains(common, "/api/ownership/transfer", "common.js 移交接口");
        contains(common, "isSuperAdmin: function", "common.js isSuperAdmin");

        String usersHtml = page("users.html");
        contains(usersHtml, "id=\"usNewRole\"", "users.html 角色选择");
        contains(usersHtml, "data-super-admin-only", "users.html 超管专属控件");
        contains(usersHtml, "归属", "users.html 归属列");
        String users = js("users.js");
        contains(users, "data-role", "users.js 调整角色");
        contains(users, "data-owner", "users.js 分配归属");
        contains(users, "/role", "users.js 角色接口");
        contains(users, "/owner", "users.js 归属接口");
        contains(users, "SUPER_ADMIN", "users.js 超管只读展示");

        String settingsHtml = page("settings.html");
        contains(settingsHtml, "id=\"stSuperAdminPwdHint\"", "settings.html 超管改密提示");
        contains(js("settings.js"), "OB.isSuperAdmin()", "settings.js 超管隐藏改密");

        String index = page("index.html");
        contains(index, "id=\"pjOwner\"", "index.html 项目归属展示");
        contains(index, "id=\"pjTransfer\"", "index.html 项目移交按钮");
        contains(js("projects.js"), "openOwnershipTransfer('PROJECT'", "projects.js 项目移交");

        String envs = js("environments.js");
        contains(envs, "openOwnershipTransfer('ENVIRONMENT'", "environments.js 环境移交");
        String creds = js("credentials.js");
        contains(creds, "openOwnershipTransfer('CREDENTIAL'", "credentials.js 凭证移交");
        String triggers = js("triggers.js");
        contains(triggers, "openOwnershipTransfer('TRIGGER_RULE'", "triggers.js 规则移交");
        contains(triggers, "openOwnershipTransfer('TRIGGER_TOKEN'", "triggers.js 令牌移交");
    }

    /** Sprint 2.7 严格按钮/操作权限守卫契约：角色可见性、超管专属控件与越权入口隐藏。 */
    @Test
    void sprint27PermissionBoundaryFrontendContract() throws IOException {
        String common = js("common.js");
        contains(common, "role === 'SUPER_ADMIN'", "common.js 超管角色判定");
        contains(common, "role === 'ADMIN'", "common.js 普通管理员角色判定");
        contains(common, "querySelectorAll('[data-super-admin-only]')", "common.js 超管专属可见性 selector");
        contains(common, "node.style.display = superAdmin ? '' : 'none'", "common.js 超管专属显隐");
        contains(common, "if (!OB.isSuperAdmin()) {\n            toast('仅超级管理员可移交归属', true);",
                "common.js 移交弹窗超管守卫");
        contains(common, "method: 'PUT'", "common.js 移交使用 PUT");
        contains(common, "/api/ownership/transfer", "common.js 移交接口");

        // 超管专属按钮/字段必须受 OB.isSuperAdmin() 或 data-super-admin-only 保护
        String users = js("users.js");
        contains(users, "if (OB.isSuperAdmin()) {", "users.js 超管专属操作分支");
        contains(users, "roleField.style.display = 'none'", "users.js 普通管理员隐藏角色字段");
        contains(users, "ownerField.style.display = 'none'", "users.js 普通管理员隐藏归属字段");
        contains(users, "data-role=", "users.js 调整角色按钮锚点");
        contains(users, "data-owner=", "users.js 归属按钮锚点");
        String usersHtml = page("users.html");
        contains(usersHtml, "data-super-admin-only id=\"usNewRoleField\"", "users.html 角色字段超管专属");
        contains(usersHtml, "data-super-admin-only id=\"usNewOwnerField\"", "users.html 归属字段超管专属");
        contains(usersHtml, "超级管理员唯一且由 application.yml 启动配置决定", "users.html 超管配置口令规则提示");
        contains(users, "超管账号由启动配置管理", "users.js 超管只读提示");

        String settingsHtml = page("settings.html");
        contains(settingsHtml, "id=\"stPwdSection\"", "settings.html 改密区块存在");
        contains(settingsHtml, "id=\"stSuperAdminPwdHint\"", "settings.html 超管改密提示");
        String settings = js("settings.js");
        contains(settings, "const superAdmin = OB.isSuperAdmin();", "settings.js 超管判定");
        contains(settings, "pwdSection.style.display = superAdmin ? 'none' : ''", "settings.js 超管隐藏改密");
        contains(settings, "if (OB.isSuperAdmin()) {", "settings.js 改密提交守卫");

        String projects = js("projects.js");
        contains(projects, "transferBtn.style.display = OB.isSuperAdmin() ? '' : 'none'",
                "projects.js 移交按钮仅超管显示");
        contains(projects, "if (!project || !OB.isSuperAdmin()) {", "projects.js 移交点击守卫");
        String envs = js("environments.js");
        contains(envs, "OB.isSuperAdmin()", "environments.js 移交按钮仅超管显示");
        contains(envs, "data-act=\"transfer\"", "environments.js 移交按钮锚点");
        String creds = js("credentials.js");
        contains(creds, "OB.isSuperAdmin()", "credentials.js 移交按钮仅超管显示");
        contains(creds, "data-act=\"transfer\"", "credentials.js 移交按钮锚点");
        String triggers = js("triggers.js");
        contains(triggers, "OB.isSuperAdmin()", "triggers.js 移交按钮仅超管显示");
        contains(triggers, "data-transfer=", "triggers.js 规则移交按钮锚点");
        contains(triggers, "data-transfer-token=", "triggers.js 令牌移交按钮锚点");
        // 普通管理员不应看到角色/归属/移交专属按钮的文案或入口
        contains(users, "canManageRow(user)", "users.js 行级可管理判断");
        contains(users, "超管账号由启动配置管理", "users.js 超管账号不可操作提示");
    }

    /** Sprint 2.8 触发参数与项目队列前端契约：参数校验、QUEUED 进度/队列展示与 ID 防漂移。 */
    @Test
    void sprint28QueueAndTriggerParamsFrontendContract() throws IOException {
        String index = page("index.html");
        String projects = js("projects.js");
        String common = js("common.js");
        String tasks = js("tasks.js");
        String projectsCss = read(Path.of(STATIC_DIR, "css", "projects.css").toString());

        // 1) 项目页手动触发参数稳定控件（默认隐藏且不写内联 display 阻塞）
        hasIds(index, "index.html 触发参数与队列锚点",
                "pjParamsToggle", "pjParamsPanel", "pjTriggerParams",
                "pjParamsError", "pjParamsClear", "pjQueueInfo");
        contains(index, "id=\"pjParamsPanel\" class=\"pj-params-panel\" hidden",
                "index.html 参数面板默认 hidden");
        contains(index, "触发参数", "index.html 参数切换按钮文案");
        contains(index, "{\"version\":\"1.2.3\"}", "index.html 参数 JSON 示例");
        contains(index, "OB_TRIGGER_PARAMS", "index.html 脚本读取变量名说明");
        contains(index, "脱敏", "index.html 敏感键脱敏说明");
        contains(projectsCss, ".pj-params-panel[hidden], .pj-queue-info[hidden] { display: none; }",
                "projects.css hidden 面板显隐控制");
        contains(projectsCss, ".pj-queue-list", "projects.css 排队队列样式");

        // 2) 参数校验与 POST body.params；保留 4001 忙碌分支与后端 message
        contains(projects, "function parseTriggerParams", "projects.js 触发参数解析");
        contains(projects, "JSON.parse(raw)", "projects.js 触发参数 JSON 校验");
        contains(projects, "Array.isArray(parsed)", "projects.js 拒绝数组参数");
        contains(projects, "body.params = parsed.params", "projects.js 提交 body.params");
        contains(projects, "setParamsError(parsed.message)", "projects.js 参数错误提示并中止");
        contains(projects, "function resetTriggerParams", "projects.js 切换项目清空参数");
        contains(projects, "e.code === 4001", "projects.js 保留 4001 忙碌判断");
        contains(projects, "data.taskId", "projects.js 保留 data.taskId 轮询");
        contains(projects, "e.message || '项目正在部署，请勿重复触发'",
                "projects.js 忙碌提示优先展示后端 message");
        absent(projects, "原型说明（非界面元素）", "projects.js 不应渲染原型说明块");

        // 3) QUEUED 进度、排队位置与 availability 队列列表
        for (String needle : List.of("QUEUED", "queuePosition", "queueLabel", "info.queued",
                "function renderQueueInfo", "state.queued = Array.isArray(info.queued) ? info.queued : []",
                "state.queuedCount", "(running ? '忙碌' : '排队')", "排队队列",
                "项目存在运行中任务，当前环境将排队")) {
            contains(projects, needle, "projects.js 排队契约: " + needle);
        }
        contains(projects, "'/api/projects/' + id + '/availability'", "projects.js availability 接口");
        contains(projects, "QUEUED: '排队中'", "projects.js 分支状态 QUEUED 文案");

        // 4) 共享徽标与任务页 QUEUED 分组/详情
        contains(common, "QUEUED: ['排队中', 'info']", "common.js QUEUED 徽标");
        contains(tasks, "'QUEUED', 'PENDING'", "tasks.js QUEUED 加入运行中分组");
        contains(tasks, "status === 'QUEUED' ? 'QUEUED' : resultGroup(status)",
                "tasks.js QUEUED 徽标显示排队中");
        contains(tasks, "['触发参数', task.triggerParams]", "tasks.js 触发参数详情行");
        contains(tasks, "['排队位置', '第 ' + task.queuePosition + ' 位']", "tasks.js 排队位置详情行");
        contains(tasks, "triggerSourceText", "tasks.js 触发来源摘要");

        // 5) el('...') 引用 ID 与对应 HTML 一致（避免新增控件 ID 漂移）
        for (String[] pair : new String[][] {
                {"projects.js", "index.html", projects, index},
                {"tasks.js", "tasks.html", tasks, page("tasks.html")}
        }) {
            Matcher matcher = Pattern.compile("\\bel\\('([^']+)'\\)").matcher(pair[2]);
            Set<String> ids = new HashSet<>();
            while (matcher.find()) {
                ids.add(matcher.group(1));
            }
            assertFalse(ids.isEmpty(), pair[0] + " 应至少引用一个静态 DOM ID");
            for (String id : ids) {
                contains(pair[3], "id=\"" + id + "\"", pair[1] + " 应包含 " + pair[0] + " 引用的 ID " + id);
            }
        }
    }

    /** Sprint 2.8 环境 adminOnly 前端契约：表单/提交/启停保留/列表徽标与项目页 chip 防御过滤。 */
    @Test
    void sprint28AdminOnlyEnvironmentFrontendContract() throws IOException {
        String envHtml = page("environments.html");
        String envs = js("environments.js");
        String envCss = read(Path.of(STATIC_DIR, "css", "environments.css").toString());
        String projects = js("projects.js");
        String projectsCss = read(Path.of(STATIC_DIR, "css", "projects.css").toString());

        // 1) 环境表单：稳定 ID evAdminOnly、文案与 hint、编辑回填 / 新建默认不勾选
        contains(envs, "id=\"evAdminOnly\" type=\"checkbox\"", "environments.js 仅管理员复选框");
        contains(envs, "仅管理员可见/可部署", "environments.js 仅管理员字段标签");
        contains(envs, "勾选后普通用户不可见、不可部署（如生产环境）", "environments.js 仅管理员 hint");
        contains(envs, "超管全量可见可管，普通管理员仅可见/可管理归属本人的环境",
                "environments.js 管理员权限边界 hint");
        contains(envs, "isEdit && item.adminOnly === true ? ' checked' : ''",
                "environments.js 编辑回填 adminOnly");
        contains(envs, "adminOnly: modal.element.querySelector('#evAdminOnly').checked",
                "environments.js 表单读取 adminOnly");
        contains(envs, "adminOnly: !!form.adminOnly", "environments.js buildBody 提交 adminOnly");
        contains(envs, "adminOnly: item.adminOnly === true", "environments.js toggleEnv 保留 adminOnly");
        contains(envCss, ".ev-admin-only", "environments.css 仅管理员徽标与表单样式");
        contains(envHtml, "仅管理员可见/可部署", "environments.html 业务规则说明");
        contains(envHtml, "普通管理员仅可见/可管理归属本人的环境", "environments.html 管理员权限边界说明");

        // 2) 环境列表徽标：仅 adminOnly 显示，列数不变
        contains(envs, "item.adminOnly === true", "environments.js 列表 adminOnly 判断");
        contains(envs, "<span class=\"ob-badge warn ev-admin-only\">仅管理员</span>",
                "environments.js 列表仅管理员徽标");
        contains(envHtml, "colspan=\"7\"", "environments.html 环境列表保持 7 列");

        // 3) 项目部署环境 chip：仅管理员提示与防御性过滤
        contains(projects, "const admin = OB.isAdmin();", "projects.js 管理员判断");
        contains(projects, "if (env.adminOnly && !admin) {", "projects.js adminOnly chip 防御过滤");
        contains(projects, "(env.adminOnly ? '（仅管理员）' : '')", "projects.js adminOnly chip 文案");
        contains(projects, "(current.adminOnly && !OB.isAdmin())", "projects.js 当前环境 adminOnly 校验");
        contains(projects, "!(env.adminOnly && !admin)", "projects.js 默认环境跳过 adminOnly");
        contains(projectsCss, ".pj-chip.env.admin-only", "projects.css adminOnly chip 样式");

        // 4) environments.js el('...') ID 与 environments.html 一致（弹窗内控件由 querySelector 绑定）
        Matcher idMatcher = Pattern.compile("\\bel\\('([^']+)'\\)").matcher(envs);
        Set<String> ids = new HashSet<>();
        while (idMatcher.find()) {
            ids.add(idMatcher.group(1));
        }
        assertFalse(ids.isEmpty(), "environments.js 应至少引用一个静态 DOM ID");
        for (String id : ids) {
            contains(envHtml, "id=\"" + id + "\"", "environments.html 应包含 environments.js 引用的 ID " + id);
        }
    }
}
