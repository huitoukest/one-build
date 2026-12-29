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
 * - 8 业务页 + 登录/兼容页本地 Bootstrap、无 CDN；8 tab / 无侧栏 / 激活态 / admin.html 重定向。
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

    /** 8 个业务页及其 body[data-page] / 导航 key（Sprint 2.4：审计日志与用户管理顶层 tab）。 */
    private static final List<String> SHELL_PAGES = List.of(
            "index.html", "tasks.html", "steps.html", "environments.html", "credentials.html",
            "audit.html", "users.html", "settings.html");
    private static final List<String> PAGE_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "audit", "users", "settings");
    private static final List<String> NAV_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "audit", "users", "settings");
    /** 各页业务脚本（admin.js 已删除，不在此列）。 */
    private static final List<String> PAGE_SCRIPTS = List.of(
            "projects.js", "tasks.js", "steps.js", "environments.js", "credentials.js",
            "audit.js", "users.js", "settings.js");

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

    /** 6 业务页 + 登录页引用本地 Bootstrap；自有静态资源（含 admin.html 兼容页）无外部 CDN。 */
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

    /** 8 业务页统一 8 tab、无侧栏、body[data-page]、面包屑/退出；激活态由 common.js + app.css 提供。 */
    @Test
    void shellHasEightTabsAndNoSidebar() throws IOException {
        for (int i = 0; i < SHELL_PAGES.size(); i++) {
            String name = SHELL_PAGES.get(i);
            String html = page(name);
            contains(html, "data-page=\"" + PAGE_KEYS.get(i) + "\"", name);
            contains(html, "ob-topbar", name);
            contains(html, "id=\"breadcrumb\"", name);
            contains(html, "id=\"logoutLink\"", name);
            for (String nav : NAV_KEYS) {
                contains(html, "data-nav=\"" + nav + "\"", name);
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
}
