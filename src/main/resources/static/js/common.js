window.OB = (function () {
    const RETURN_TO_KEY = 'obReturnTo';

    let cachedUser = null;
    let activeRequests = 0;
    let globalLoadingTimer = null;
    let globalLoadingEl = null;

    function getCookie(name) {
        const match = document.cookie.match(new RegExp('(?:^|; )' + name.replace(/([.*+?^${}()|[\]\\])/g, '\\$1') + '=([^;]*)'));
        return match ? decodeURIComponent(match[1]) : '';
    }

    async function ensureCsrf() {
        try {
            await fetch('/api/auth/csrf', { credentials: 'same-origin' });
        } catch (e) {
            // ignore
        }
    }

    function ensureGlobalLoadingEl() {
        if (globalLoadingEl && document.body && document.body.contains(globalLoadingEl)) {
            return globalLoadingEl;
        }
        if (!document.body) {
            return null;
        }
        const bar = document.createElement('div');
        bar.id = 'obGlobalLoading';
        bar.className = 'ob-global-loading';
        bar.setAttribute('aria-hidden', 'true');
        bar.innerHTML = '<span></span>';
        document.body.appendChild(bar);
        globalLoadingEl = bar;
        return bar;
    }

    function beginGlobalLoading() {
        activeRequests += 1;
        if (globalLoadingTimer) {
            return;
        }
        globalLoadingTimer = setTimeout(function () {
            globalLoadingTimer = null;
            if (activeRequests > 0) {
                const bar = ensureGlobalLoadingEl();
                if (bar) {
                    bar.classList.add('show');
                }
            }
        }, 120);
    }

    function endGlobalLoading() {
        activeRequests = Math.max(0, activeRequests - 1);
        if (activeRequests === 0) {
            if (globalLoadingTimer) {
                clearTimeout(globalLoadingTimer);
                globalLoadingTimer = null;
            }
            if (globalLoadingEl) {
                globalLoadingEl.classList.remove('show');
            }
        }
    }

    /** 统一加载态（内联/弹窗/提示格）：旋转图标 + 文案。 */
    function loading(text) {
        return '<span class="ob-loading" role="status" aria-live="polite">'
            + '<span class="ob-loading-spinner" aria-hidden="true"></span>'
            + '<span>' + escapeHtml(text || '加载中…') + '</span></span>';
    }

    /** 统一表格加载行：colspan 为列数。 */
    function tableLoading(colspan, text) {
        const cols = Number(colspan) > 0 ? Number(colspan) : 1;
        return '<tr class="ob-loading-row"><td colspan="' + cols + '">' + loading(text) + '</td></tr>';
    }

    async function api(path, options) {
        const opts = options || {};
        const method = (opts.method || 'GET').toUpperCase();
        const headers = Object.assign({}, opts.headers || {});
        if (opts.body !== undefined && !headers['Content-Type']) {
            headers['Content-Type'] = 'application/json';
        }
        if (method !== 'GET' && method !== 'HEAD') {
            headers['X-XSRF-TOKEN'] = getCookie('XSRF-TOKEN');
        }
        beginGlobalLoading();
        let response;
        try {
            response = await fetch(path, Object.assign({}, opts, {
                method: method,
                headers: headers,
                credentials: 'same-origin'
            }));
        } finally {
            endGlobalLoading();
        }
        if (response.status === 401) {
            sessionStorage.setItem(RETURN_TO_KEY, location.pathname + location.hash);
            location.href = '/login.html';
            throw new Error('未登录');
        }
        const data = await response.json().catch(function () {
            return { code: response.status, message: response.statusText };
        });
        if (!response.ok || data.code !== 0) {
            const err = new Error(data.message || ('HTTP ' + response.status));
            err.code = data.code;
            err.data = data.data;
            throw err;
        }
        return data.data;
    }

    function el(id) {
        return document.getElementById(id);
    }

    function escapeHtml(value) {
        if (value === null || value === undefined) {
            return '';
        }
        return String(value).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    }

    function toast(message, isError) {
        let box = el('toast');
        if (!box) {
            box = document.createElement('div');
            box.id = 'toast';
            box.className = 'toast ob-toast';
            document.body.appendChild(box);
        }
        box.textContent = message;
        box.className = 'toast ob-toast show' + (isError ? ' ob-toast-error' : '');
        clearTimeout(box._timer);
        box._timer = setTimeout(function () {
            box.className = 'toast ob-toast';
        }, 4000);
    }

    /** OB.fmtTime → YYYY-MM-DD HH:MM:SS ：秒精度，兼容 ISO 字符串与数组。 */
    function fmtTime(value) {
        if (!value) {
            return '-';
        }
        if (Array.isArray(value)) {
            return value.map(fmtTime).join('、');
        }
        const text = String(value);
        const match = text.match(/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})/);
        if (!match) {
            return text;
        }
        return match[1] + '-' + match[2] + '-' + match[3] + ' '
            + match[4] + ':' + match[5] + ':' + match[6];
    }

    /** Xm Ys / Xs：单参数为秒数；双参数为起止时间（Date/ISO/时间戳）。 */
    function fmtDuration(start, end) {
        let seconds;
        if (typeof start === 'number') {
            seconds = start;
        } else {
            const from = new Date(start).getTime();
            const to = (end === undefined || end === null) ? Date.now() : new Date(end).getTime();
            if (isNaN(from) || isNaN(to)) {
                return '-';
            }
            seconds = Math.max(0, Math.floor((to - from) / 1000));
        }
        if (!isFinite(seconds) || seconds < 0) {
            return '-';
        }
        seconds = Math.floor(seconds);
        const minutes = Math.floor(seconds / 60);
        const rest = seconds % 60;
        return minutes > 0 ? (minutes + 'm ' + rest + 's') : (rest + 's');
    }

    /** 通用分页：共 N 条 · page/pages + 上一页/下一页（size 默认 20）。 */
    function pager(container, options) {
        if (!container) {
            return null;
        }
        const opts = options || {};
        const size = opts.size > 0 ? opts.size : 20;
        const total = opts.total > 0 ? opts.total : 0;
        const pages = Math.max(1, Math.ceil(total / size));
        let page = opts.page > 0 ? Math.min(opts.page, pages) : 1;
        const state = { page: page, pages: pages, total: total };

        function render() {
            container.innerHTML = '<span class="ob-pager-info">共 ' + total + ' 条 · '
                + page + '/' + pages + '</span>'
                + '<button type="button" data-act="prev"' + (page <= 1 ? ' disabled' : '') + '>上一页</button>'
                + '<button type="button" data-act="next"' + (page >= pages ? ' disabled' : '') + '>下一页</button>';
            const prev = container.querySelector('[data-act="prev"]');
            const next = container.querySelector('[data-act="next"]');
            prev.addEventListener('click', function () {
                if (page > 1) {
                    page -= 1;
                    state.page = page;
                    if (typeof opts.onChange === 'function') {
                        opts.onChange(page);
                    }
                    render();
                }
            });
            next.addEventListener('click', function () {
                if (page < pages) {
                    page += 1;
                    state.page = page;
                    if (typeof opts.onChange === 'function') {
                        opts.onChange(page);
                    }
                    render();
                }
            });
        }

        render();
        return state;
    }

    /** 通用表单/信息弹窗：actions=[{label,kind,onClick}]，body 允许 HTML。 */
    function modal(options) {
        const opts = options || {};
        const size = opts.size === 'lg' ? ' ob-modal-lg' : (opts.size === 'sm' ? ' ob-modal-sm' : '');
        const overlay = document.createElement('div');
        overlay.className = 'ob-modal-overlay';
        overlay.innerHTML = '<div class="ob-modal-card' + size + '">'
            + '<div class="modal-title">' + escapeHtml(opts.title || '') + '</div>'
            + '<div class="ob-modal-body">' + (opts.body || '') + '</div>'
            + '<div class="modal-actions"></div></div>';
        document.body.appendChild(overlay);
        const actionsBox = overlay.querySelector('.modal-actions');
        (opts.actions || []).forEach(function (action) {
            const button = document.createElement('button');
            button.type = 'button';
            button.textContent = action.label || '确定';
            if (action.kind) {
                button.className = action.kind;
            }
            button.addEventListener('click', function () {
                if (typeof action.onClick === 'function') {
                    action.onClick();
                }
            });
            actionsBox.appendChild(button);
        });
        function close() {
            overlay.remove();
        }
        overlay.addEventListener('click', function (event) {
            if (event.target === overlay) {
                close();
            }
        });
        return { close: close, element: overlay };
    }

    function confirmModal(message, title) {
        return new Promise(function (resolve) {
            const overlay = document.createElement('div');
            overlay.className = 'ob-modal-overlay';
            overlay.innerHTML = '<div class="ob-modal-card">'
                + '<div class="modal-title">' + escapeHtml(title || '确认操作') + '</div>'
                + '<div class="ob-modal-body">' + escapeHtml(message) + '</div>'
                + '<div class="modal-actions">'
                + '<button data-act="cancel">取消</button>'
                + '<button data-act="ok" class="danger">确定</button>'
                + '</div></div>';
            document.body.appendChild(overlay);
            overlay.querySelector('[data-act="cancel"]').addEventListener('click', function () {
                overlay.remove();
                resolve(false);
            });
            overlay.querySelector('[data-act="ok"]').addEventListener('click', function () {
                overlay.remove();
                resolve(true);
            });
        });
    }

    async function copyText(text) {
        try {
            await navigator.clipboard.writeText(text);
        } catch (e) {
            const area = document.createElement('textarea');
            area.value = text;
            document.body.appendChild(area);
            area.select();
            document.execCommand('copy');
            area.remove();
        }
        toast('已复制');
    }

    function copyUrl(hash) {
        const target = location.origin + location.pathname + (hash || location.hash || '');
        return copyText(target);
    }

    function progressModal() {
        const overlay = document.createElement('div');
        overlay.className = 'ob-modal-overlay progress-overlay';
        overlay.innerHTML = '<div class="ob-modal-card progress-card">'
            + '<div class="modal-title">执行中</div>'
            + '<div class="progress progress-track"><div class="progress-bar ob-progress-bar"></div></div>'
            + '<div class="progress-text" data-role="text">准备中…</div>'
            + '<div class="progress-count" data-role="count">0 / 0</div>'
            + '</div>';
        document.body.appendChild(overlay);
        const bar = overlay.querySelector('.progress-bar');
        const text = overlay.querySelector('[data-role="text"]');
        const count = overlay.querySelector('[data-role="count"]');
        return {
            update: function (done, total, label) {
                const safeTotal = total > 0 ? total : 1;
                const percent = Math.max(0, Math.min(100, Math.round(done * 100 / safeTotal)));
                bar.style.width = percent + '%';
                text.textContent = label || '执行中…';
                count.textContent = done + ' / ' + total;
            },
            close: function () {
                overlay.remove();
            }
        };
    }

    function highlightLog(text) {
        const escaped = escapeHtml(text);
        return escaped.replace(/\b(INFO|WARN|WARNING|ERROR|DEBUG|TRACE)\b/gi,
            '<span class="log-level">$1</span>');
    }

    /** 白底浅色日志行，级别加粗（沿用 highlightLog）。 */
    function logLines(lines) {
        return (lines || []).map(function (line) {
            return '<div class="ob-log-line">' + highlightLog(String(line)) + '</div>';
        }).join('');
    }

    function openLogModal(title, lines) {
        const overlay = document.createElement('div');
        overlay.className = 'ob-modal-overlay';
        overlay.innerHTML = '<div class="ob-modal-card log-card">'
            + '<div class="modal-title">' + escapeHtml(title) + '</div>'
            + '<pre class="log log-modal-body">' + highlightLog(lines.join('\n')) + '</pre>'
            + '<div class="modal-actions"><button data-act="close">关闭</button></div>'
            + '</div>';
        document.body.appendChild(overlay);
        const close = function () {
            overlay.remove();
        };
        overlay.querySelector('[data-act="close"]').addEventListener('click', close);
        overlay.addEventListener('click', function (event) {
            if (event.target === overlay) {
                close();
            }
        });
    }

    const BADGE_MAP = {
        SUCCESS: ['成功', 'ok'],
        FAILED: ['失败', 'bad'],
        CANCELLED: ['已取消', 'off'],
        FORCE_CANCELLED: ['强制取消', 'bad'],
        RUNNING: ['运行中', 'info'],
        QUEUED: ['排队中', 'info'],
        PENDING: ['待执行', 'off'],
        INITIALIZING: ['预处理', 'info'],
        MERGING: ['自动合并', 'info'],
        PUSHING: ['推送目标分支', 'info'],
        PREPARING: ['准备工作空间', 'info'],
        EXECUTING: ['执行步骤', 'info'],
        VERIFYING: ['部署后验证', 'info'],
        INTERRUPTED: ['已中断', 'off'],
        SKIPPED: ['已跳过', 'off'],
        ENABLED: ['启用', 'ok'],
        DISABLED: ['禁用', 'off'],
        BUSY: ['忙碌', 'busy'],
        TIMEOUT: ['超时', 'warn'],
        CONFLICT: ['冲突', 'bad']
    };

    function badge(status) {
        const key = String(status === null || status === undefined ? '' : status).toUpperCase();
        const item = BADGE_MAP[key] || [key || '-', ''];
        return '<span class="ob-badge ' + item[1] + '">' + escapeHtml(item[0]) + '</span>';
    }

    function route() {
        return location.hash.replace(/^#\/?/, '');
    }

    function setRoute(path, push) {
        const next = '#/' + String(path || '').replace(/^\/?/, '');
        if (location.hash === next) {
            return;
        }
        const url = location.pathname + location.search + next;
        if (push) {
            history.pushState(null, '', url);
        } else {
            history.replaceState(null, '', url);
        }
    }

    function ensureRoute(defaultPath) {
        if (!location.hash) {
            setRoute(defaultPath || '', false);
        }
    }

    function go(pathWithHash) {
        location.href = pathWithHash;
    }

    function query(name) {
        const queryPart = route().indexOf('?') >= 0 ? route().split('?')[1] : '';
        return new URLSearchParams(queryPart).get(name);
    }

    /** 超管移交资源归属弹窗（PROJECT/ENVIRONMENT/CREDENTIAL/TRIGGER_RULE/TRIGGER_TOKEN）。 */
    async function openOwnershipTransfer(resourceType, resourceId, currentOwnerName, onDone, currentOwnerId) {
        if (!OB.isSuperAdmin()) {
            toast('仅超级管理员可移交归属', true);
            return;
        }
        let users = [];
        try {
            users = await api('/api/users') || [];
        } catch (e) {
            toast(e.message || '加载管理员列表失败', true);
            return;
        }
        const admins = users.filter(function (user) {
            return String(user.role || '').toUpperCase() === 'ADMIN' && user.enabled;
        });
        const current = currentOwnerId === undefined || currentOwnerId === null ? null : String(currentOwnerId);
        const options = ['<option value="0"' + (current === '0' ? ' selected' : '') + '>超管/系统</option>']
            .concat(admins.map(function (admin) {
                const selected = String(admin.id) === current ? ' selected' : '';
                return '<option value="' + admin.id + '"' + selected + '>'
                    + escapeHtml(admin.username) + '（ADMIN）</option>';
            })).join('');
        const box = modal({
            title: '移交归属 - ' + (currentOwnerName || '当前资源'),
            body: '<div class="us-form-field"><label for="obOwnerSelect">目标归属</label>'
                + '<select id="obOwnerSelect">' + options + '</select></div>'
                + '<div id="obOwnerErr" class="us-pwd-err" role="alert"></div>'
                + '<div class="hint">项目移交将级联其触发配置/步骤/清理策略及绑定规则；凭证/环境存在跨归属引用时会被拒绝。</div>',
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认移交', kind: 'primary', onClick: async function () {
                        const select = box.element.querySelector('#obOwnerSelect');
                        const err = box.element.querySelector('#obOwnerErr');
                        try {
                            const result = await api('/api/ownership/transfer', {
                                method: 'PUT',
                                body: JSON.stringify({
                                    resourceType: resourceType,
                                    resourceId: resourceId,
                                    ownerId: Number(select ? select.value : 0)
                                })
                            });
                            box.close();
                            toast('归属已移交至 ' + (result && result.ownerName ? result.ownerName : '目标'));
                            if (typeof onDone === 'function') {
                                onDone(result);
                            }
                        } catch (e) {
                            if (err) {
                                err.textContent = e.message || '移交失败';
                            }
                        }
                    }
                }
            ]
        });
    }

    function roleNames(user) {
        const roles = (user && user.roles) || [];
        return roles.map(function (role) {
            return String(role).replace(/^ROLE_/, '').toUpperCase();
        });
    }

    function isAdminUser(user) {
        const roles = roleNames(user);
        return roles.some(function (role) {
            return role === 'SUPER_ADMIN' || role === 'ADMIN';
        });
    }

    function isSuperAdminUser(user) {
        return roleNames(user).some(function (role) {
            return role === 'SUPER_ADMIN';
        });
    }

    function isAdminPage() {
        const page = document.body ? document.body.getAttribute('data-page') : '';
        return page === 'steps' || page === 'environments' || page === 'credentials'
            || page === 'triggers' || page === 'audit' || page === 'users';
    }

    /** 管理员专属节点带 data-admin-only，普通用户隐藏；超管专属节点带 data-super-admin-only，仅超管可见。 */
    function applyRoleVisibility(user) {
        const admin = isAdminUser(user);
        const superAdmin = isSuperAdminUser(user);
        Array.prototype.forEach.call(document.querySelectorAll('[data-admin-only]'), function (node) {
            node.style.display = admin ? '' : 'none';
        });
        Array.prototype.forEach.call(document.querySelectorAll('[data-super-admin-only]'), function (node) {
            node.style.display = superAdmin ? '' : 'none';
        });
    }

    async function requireLogin() {
        await ensureCsrf();
        if (!cachedUser) {
            cachedUser = await api('/api/auth/me');
        }
        applyRoleVisibility(cachedUser);
        if (isAdminPage() && !isAdminUser(cachedUser)) {
            location.replace('/index.html#/projects');
            throw new Error('无权限访问该页面');
        }
        return cachedUser;
    }

    async function logout() {
        cachedUser = null;
        try {
            await api('/api/auth/logout', { method: 'POST' });
        } catch (e) {
            // ignore
        }
        location.href = '/login.html';
    }

    function returnTo() {
        return sessionStorage.getItem(RETURN_TO_KEY);
    }

    function clearReturnTo() {
        sessionStorage.removeItem(RETURN_TO_KEY);
    }

    const BREADCRUMB_LABELS = {
        projects: '项目',
        project: '项目',
        tasks: '任务',
        task: '任务',
        steps: '步骤',
        environments: '环境',
        credentials: '凭证',
        triggers: '触发',
        'trigger-rules': '触发规则',
        'trigger-history': '触发历史',
        'trigger-tokens': '令牌管理',
        'trigger-webhook': 'Webhook 接入',
        'trigger-openapi': '开放 API',
        audit: '审计日志',
        'audit-logs': '审计日志',
        users: '用户管理',
        settings: '个人设置',
        recycle: '回收站'
    };

    const PAGE_LABELS = {
        'index.html': '项目',
        'tasks.html': '任务',
        'steps.html': '步骤',
        'environments.html': '环境',
        'credentials.html': '凭证',
        'triggers.html': '触发',
        'audit.html': '审计日志',
        'users.html': '用户管理',
        'settings.html': '个人设置'
    };

    function renderBreadcrumb() {
        const box = el('breadcrumb');
        if (!box) {
            return;
        }
        const key = String(route() || '').split(/[/?]/)[0];
        const page = location.pathname.split('/').pop();
        const label = BREADCRUMB_LABELS[key] || PAGE_LABELS[page] || '';
        box.textContent = label ? '首页 / ' + label : '首页';
    }

    /** 保留给仍调用它的旧业务脚本；新外壳无侧栏时为空操作。 */
    function bindSidebar() {
        const toggle = el('sidebarToggle');
        if (!toggle || toggle._obSidebarBound) {
            return;
        }
        toggle._obSidebarBound = true;
        const collapsed = document.body.classList.contains('sidebar-collapsed');
        toggle.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
        toggle.addEventListener('click', function () {
            const isCollapsed = document.body.classList.toggle('sidebar-collapsed');
            toggle.setAttribute('aria-expanded', isCollapsed ? 'false' : 'true');
        });
    }

    /** 外壳绑定：按 body[data-page] 激活 tab、显示用户名、绑定退出。 */
    function bindShell() {
        const body = document.body;
        if (!body) {
            return;
        }
        const page = body.getAttribute('data-page') || '';
        Array.prototype.forEach.call(document.querySelectorAll('[data-nav]'), function (link) {
            if (link.getAttribute('data-nav') === page) {
                link.classList.add('active');
            }
        });
        const logoutLink = el('logoutLink');
        if (logoutLink && !logoutLink._obBound) {
            logoutLink._obBound = true;
            logoutLink.addEventListener('click', function (event) {
                event.preventDefault();
                logout();
            });
        }
        requireLogin().then(function (user) {
            const nameEl = el('obUserName');
            if (nameEl && user) {
                nameEl.textContent = user.username || user.name || '';
            }
        }).catch(function () {
            // 401 已由 api() 回跳登录页；无权限页面由 requireLogin 跳转项目页
        });
    }

    document.addEventListener('DOMContentLoaded', function () {
        if (document.body && document.body.hasAttribute('data-page')) {
            bindShell();
            renderBreadcrumb();
        }
    });

    return {
        getCookie: getCookie,
        ensureCsrf: ensureCsrf,
        api: api,
        loading: loading,
        tableLoading: tableLoading,
        el: el,
        escapeHtml: escapeHtml,
        toast: toast,
        fmtTime: fmtTime,
        fmtDuration: fmtDuration,
        pager: pager,
        modal: modal,
        confirm: confirmModal,
        copyText: copyText,
        copyUrl: copyUrl,
        progress: progressModal,
        highlightLog: highlightLog,
        logLines: logLines,
        badge: badge,
        openLogModal: openLogModal,
        route: route,
        setRoute: setRoute,
        ensureRoute: ensureRoute,
        go: go,
        query: query,
        requireLogin: requireLogin,
        openOwnershipTransfer: openOwnershipTransfer,
        isAdmin: function () { return isAdminUser(cachedUser); },
        isSuperAdmin: function () { return isSuperAdminUser(cachedUser); },
        get user() { return cachedUser; },
        logout: logout,
        returnTo: returnTo,
        clearReturnTo: clearReturnTo,
        bindSidebar: bindSidebar,
        bindShell: bindShell,
        renderBreadcrumb: renderBreadcrumb
    };
})();
