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
 * - 6 业务页 + 登录/兼容页本地 Bootstrap、无 CDN；6 tab / 无侧栏 / 激活态 / admin.html 重定向。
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

    /** 6 个业务页及其 body[data-page] / 导航 key。 */
    private static final List<String> SHELL_PAGES = List.of(
            "index.html", "tasks.html", "steps.html", "environments.html", "credentials.html", "settings.html");
    private static final List<String> PAGE_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "settings");
    private static final List<String> NAV_KEYS = List.of(
            "projects", "tasks", "steps", "environments", "credentials", "settings");
    /** 各页业务脚本（admin.js 已删除，不在此列）。 */
    private static final List<String> PAGE_SCRIPTS = List.of(
            "projects.js", "tasks.js", "steps.js", "environments.js", "credentials.js", "settings.js");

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

    /** 6 业务页统一 6 tab、无侧栏、body[data-page]、面包屑/退出；激活态由 common.js + app.css 提供。 */
    @Test
    void shellHasSixTabsAndNoSidebar() throws IOException {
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

    /** W3 INIT：配置区 ID、执行编排与时间线、-1 日志深链、远程类型文案静态契约。 */
    @Test
    void initHookFrontendContract() throws IOException {
        hasIds(page("steps.html"), "steps.html INIT",
                "initHookCard", "initEnabled", "initName", "initCommand", "initShell",
                "initWorkdir", "initTimeout", "initEnv", "initSave", "initDelete", "initMsg");
        String steps = js("steps.js");
        contains(steps, "+ '/init'", "steps.js INIT 接口");
        contains(steps, "saveInit", "steps.js INIT 保存");
        contains(steps, "deleteInit", "steps.js INIT 删除");

        String tasks = js("tasks.js");
        contains(tasks, "'INITIALIZING'", "tasks.js 初始化中状态");
        contains(tasks, "⓪ 初始化钩子", "tasks.js INIT 时间线卡");
        contains(tasks, "step: -1", "tasks.js INIT 日志下标");
        contains(tasks, "index < 0", "tasks.js 业务步骤仅 >=0");
        contains(tasks, "params.set('step', String(raw))", "tasks.js step 深链参数");

        String projects = js("projects.js");
        contains(projects, "/^-?\\d+$/", "projects.js -1 日志路由");
        contains(projects, "step--1", "projects.js INIT 阶段卡");
        contains(projects, "failedStage === 'INIT'", "projects.js INIT 失败阶段");
        contains(projects, "Number(step.stepIndex) >= 0", "projects.js 进度排除 INIT");

        String index = page("index.html");
        contains(index, "GIT_HTTP", "index.html 远程 HTTP 类型");
        contains(index, "GIT_SSH", "index.html 远程 SSH 类型");
        absent(index, "预留", "index.html 远程类型不应标预留");
        contains(js("projects.js"), "repoType: el('pjFRepoType').value", "projects.js 校验带类型");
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
