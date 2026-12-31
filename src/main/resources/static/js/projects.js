(function () {
    'use strict';

    const TERMINAL = ['MERGED', 'SUCCESS', 'FAILED', 'TIMEOUT', 'CONFLICT', 'CANCELLED', 'INTERRUPTED'];
    const PAGE_SIZE = 20;
    const RETENTION_DAYS = 30;
    const LOG_LIMIT = 3000;

    const state = {
        projects: [],
        listPage: 0,
        listTotal: 0,
        listKeyword: '',
        project: null,
        selected: new Set(),
        branches: [],
        branchPage: 0,
        branchTotal: 0,
        branchesLoading: false,
        branchError: '',
        environments: [],
        environmentId: null,
        envSwitching: false,
        busy: false,
        running: false,
        queued: [],
        queuedCount: 0,
        paramsOpen: false,
        currentTaskId: null,
        pollTimer: null,
        progressInfo: null,
        lastSuccess: null,
        lastTask: null,
        selectionTimer: null,
        pendingSelection: null,
        restoring: false,
        recycle: [],
        logsProjectId: null,
        logTask: null,
        logSteps: [],
        logStepFilter: null,
        logFromTask: false,
        logSession: { afterId: null, lines: [] },
        formMode: 'new',
        formId: null,
        formBusy: false,
        formEnabled: true,
        searchTimer: null
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    function time(value) {
        return OB.fmtTime(value);
    }

    /** Date/ISO → ISO 秒精度字符串，供 OB.fmtTime 二次格式化；回收站保留到期用。 */
    function plusDaysIso(value, days) {
        const date = new Date(value);
        if (isNaN(date.getTime())) {
            return '';
        }
        date.setDate(date.getDate() + days);
        const pad = function (n) {
            return String(n).padStart(2, '0');
        };
        return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate())
            + 'T' + pad(date.getHours()) + ':' + pad(date.getMinutes()) + ':' + pad(date.getSeconds());
    }

    function duration(start, end) {
        if (!start) {
            return '-';
        }
        return OB.fmtDuration(start, end);
    }

    function resultGroup(status) {
        const value = String(status || '');
        if (value === 'SUCCESS' || value === 'MERGED') {
            return 'SUCCESS';
        }
        if (value === 'FAILED' || value === 'TIMEOUT' || value === 'CONFLICT' || value === 'INTERRUPTED') {
            return 'FAILED';
        }
        if (value === 'CANCELLED') {
            return 'CANCELLED';
        }
        return 'RUNNING';
    }

    function repoTypeLabel(type) {
        return {
            FILE_PATH: '文件路径',
            GIT_HTTP: 'Git HTTP（HTTPS/HTTP）',
            GIT_SSH: 'Git SSH',
            SVN: 'SVN'
        }[type] || type || '-';
    }

    function ownerLabel(item) {
        const owner = item || {};
        if (owner.ownerName) {
            return String(owner.ownerName);
        }
        const id = Number(owner.ownerId);
        return id === 0 || !Number.isFinite(id) ? '超管/系统' : ('#' + owner.ownerId);
    }

    function isSvnProject(project) {
        return !!project && project.repoType === 'SVN';
    }

    function isSvnTask(task) {
        return !!(task && (task.projectRepoType === 'SVN'
            || (state.project && state.project.repoType === 'SVN')));
    }

    function branchNoun() {
        return isSvnProject(state.project) ? '路径' : '分支';
    }

    function svnUrlFor(repoUrl, path) {
        const base = String(repoUrl || '').replace(/\/+$/, '');
        const p = String(path || '').trim();
        if (!p || p === '/') {
            return base;
        }
        return base + (p.startsWith('/') ? p : '/' + p);
    }

    const STEP_CATEGORY_LABELS = {1: '预处理', 2: '自动处理', 3: '自定义步骤', 4: '结束前步骤'};
    const BUILTIN_STEP_LABELS = {
        AUTO_CHECK_OR_PULL: 'AUTO1', AUTO_MERGE_LOCAL: 'AUTO2', AUTO_PUSH_REMOTE: 'AUTO3'
    };

    function stepCategoryLabel(step) {
        return STEP_CATEGORY_LABELS[step.stepCategory] || ('类别 ' + (step.stepCategory || '-'));
    }

    function isVerifyStep(step) {
        return !!step && (step.mode === 'VERIFY_HTTP' || step.verify === true
            || (typeof step.verify === 'object' && step.verify !== null));
    }

    function verifyTag(step) {
        return isVerifyStep(step) ? '<span class="pj-verify-tag">验证</span>' : '';
    }

    function stepSummary(step) {
        if (isVerifyStep(step)) {
            const parts = [];
            if (step.lastStatusCode !== null && step.lastStatusCode !== undefined) {
                parts.push('HTTP ' + step.lastStatusCode);
            }
            if (step.attempts !== null && step.attempts !== undefined) {
                parts.push('尝试 ' + step.attempts + ' 次');
            }
            if (step.lastBodyExcerpt) {
                parts.push(String(step.lastBodyExcerpt).slice(0, 80));
            }
            return parts.join(' · ') || '部署后验证';
        }
        if (step.exitCode !== null && step.exitCode !== undefined) {
            return '退出码 ' + step.exitCode;
        }
        if (step.resultCode) {
            return String(step.resultCode);
        }
        return '';
    }

    function selectedArray() {
        return Array.from(state.selected).sort();
    }

    /** 仅切视图，不整页刷新；hash 由 OB.route/setRoute 驱动。 */
    function showView(id) {
        Array.prototype.forEach.call(document.querySelectorAll('.pj-view'), function (section) {
            section.style.display = section.id === id ? '' : 'none';
        });
    }

    function nav(path, push) {
        OB.setRoute(path, push !== false);
        route();
    }

    function stopPoll() {
        if (state.pollTimer) {
            clearTimeout(state.pollTimer);
            state.pollTimer = null;
        }
        renderQueueInfo();
    }

    // ---------------------------------------------------------------- 路由

    function route() {
        OB.renderBreadcrumb();
        const currentPath = OB.route();
        if (!OB.isAdmin() && (currentPath === 'recycle' || currentPath === 'projects/new'
            || /^projects\/\d+\/edit$/.test(currentPath))) {
            OB.toast('仅管理员可访问项目配置/回收站', true);
            OB.setRoute('projects', false);
            showView('view-list');
            openListDetail(null);
            return;
        }
        const path = currentPath;
        let match;
        if (path === 'recycle') {
            stopPoll();
            showView('view-recycle');
            loadRecycle();
            return;
        }
        if ((match = path.match(/^logs\/(\d+)(?:\?(.*))?$/))) {
            stopPoll();
            showView('view-logdetail');
            const params = new URLSearchParams(match[2] || '');
            const rawStep = params.get('step');
            const stepIndex = rawStep !== null && /^\d+$/.test(rawStep) ? Number(rawStep) : undefined;
            loadLogDetail(Number(match[1]), stepIndex, params.get('from') === 'task');
            return;
        }
        if (path === 'projects' || path === '') {
            showView('view-list');
            openListDetail(null);
            return;
        }
        if (path === 'projects/new') {
            stopPoll();
            showView('view-form');
            initForm('new', null);
            return;
        }
        if ((match = path.match(/^projects\/(\d+)\/edit$/))) {
            stopPoll();
            showView('view-form');
            initForm('edit', Number(match[1]));
            return;
        }
        if ((match = path.match(/^projects\/(\d+)\/logs$/))) {
            stopPoll();
            showView('view-logs');
            loadLogsList(Number(match[1]));
            return;
        }
        if ((match = path.match(/^projects\/(\d+)$/))) {
            showView('view-list');
            openListDetail(Number(match[1]));
            return;
        }
        OB.setRoute('projects', false);
        showView('view-list');
        openListDetail(null);
    }

    // ------------------------------------------------------- 列表 + 详情

    async function openListDetail(id) {
        await loadProjects();
        if (id) {
            await selectProject(id);
        } else {
            clearSelection();
        }
    }

    async function loadProjects(page) {
        if (typeof page === 'number') {
            state.listPage = page;
        }
        try {
            const data = await OB.api('/api/projects?keyword='
                + encodeURIComponent(state.listKeyword) + '&page=' + state.listPage
                + '&size=' + PAGE_SIZE);
            state.projects = data.items || [];
            state.listTotal = data.total || 0;
            renderProjectList();
            OB.pager(el('pjListPager'), {
                page: state.listPage + 1,
                total: state.listTotal,
                size: PAGE_SIZE,
                onChange: function (next) {
                    loadProjects(next - 1);
                }
            });
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    function renderProjectList() {
        const list = el('pjList');
        if (!state.projects.length) {
            list.innerHTML = '<li class="hint">暂无项目</li>';
            return;
        }
        list.innerHTML = state.projects.map(function (project) {
            const active = state.project && state.project.id === project.id ? ' active' : '';
            const off = project.enabled === false ? ' off' : '';
            const badges = (project.busy ? '<span class="ob-badge busy">忙碌</span>' : '')
                + (project.enabled === false ? '<span class="ob-badge off">已禁用</span>' : '');
            return '<li class="' + (active + off).trim() + '" data-id="' + project.id + '">'
                + '<div class="pj-item-name">' + esc(project.name) + badges + '</div>'
                + '<div class="pj-item-meta">' + esc(project.lastCommitAuthor || '-')
                + ' · ' + esc(time(project.lastActivityAt))
                + ' · 归属 ' + esc(ownerLabel(project)) + '</div></li>';
        }).join('');
        Array.prototype.forEach.call(list.querySelectorAll('li[data-id]'), function (item) {
            item.addEventListener('click', function () {
                const id = Number(item.getAttribute('data-id'));
                if (!state.project || state.project.id !== id) {
                    OB.setRoute('projects/' + id, true);
                }
                selectProject(id);
            });
        });
    }

    function clearSelection() {
        stopPoll();
        clearTimeout(state.selectionTimer);
        state.selectionTimer = null;
        state.pendingSelection = null;
        state.project = null;
        state.selected.clear();
        state.busy = false;
        state.running = false;
        state.queued = [];
        state.queuedCount = 0;
        state.currentTaskId = null;
        state.progressInfo = null;
        state.lastSuccess = null;
        state.lastTask = null;
        resetTriggerParams();
        renderQueueInfo();
        clearConflict();
        el('pjEmpty').style.display = '';
        el('pjDetail').style.display = 'none';
        el('pjAutoBranchStatus').textContent = '';
        renderProjectList();
    }

    async function selectProject(id) {
        stopPoll();
        try {
            state.project = await OB.api('/api/projects/' + id);
        } catch (e) {
            OB.toast(e.message, true);
            return;
        }
        // 切换项目：清空上一项目上下文，不继承选入 / 环境 / 最近成功 / 触发参数
        clearTimeout(state.selectionTimer);
        state.selectionTimer = null;
        state.pendingSelection = null;
        state.selected.clear();
        state.environmentId = null;
        state.queued = [];
        state.queuedCount = 0;
        state.running = false;
        resetTriggerParams();
        renderQueueInfo();
        state.lastSuccess = null;
        state.lastTask = null;
        state.branches = [];
        state.branchTotal = 0;
        state.branchesLoading = true;
        state.branchError = '';
        state.branchPage = 0;
        state.currentTaskId = null;
        state.progressInfo = null;
        state.restoring = true;
        clearConflict();
        el('pjEmpty').style.display = 'none';
        el('pjDetail').style.display = '';
        renderProjectList();
        renderDetail();
        renderSourceChips();
        renderLastSuccess();
        renderBranches();
        renderEnvironments();
        renderTargetBranch();
        updateButtons();
        renderProgress();

        await loadAvailability(id);

        // 部署上下文：当前环境 + 该环境选入 + 最近成功 + 该环境最近一次任务；不再用旧接口自动选入
        let context = null;
        try {
            context = await OB.api('/api/projects/' + id + '/deployment-context');
        } catch (e) {
            // 上下文失败时保留空选入，不回退到旧自动选入
        }
        if (context) {
            if (context.currentEnvironmentId != null) {
                state.environmentId = context.currentEnvironmentId;
            }
            const selection = context.selection || {};
            (selection.sourceBranches || []).forEach(function (name) {
                if (name) {
                    state.selected.add(name);
                }
            });
            state.lastSuccess = context.lastSuccess || null;
            state.lastTask = context.lastTask || null;
        }
        state.restoring = false;
        // 先展示选入/目标分支/上下文（均来自 deployment-context），不等待耗时的远程分支列表
        renderSourceChips();
        renderTargetBranch();
        renderLastSuccess();
        renderDetail();
        updateButtons();

        const branchesPromise = loadBranches(0);
        await loadEnvironments(id);
        renderEnvironments();
        updateButtons();
        const operators = await loadOperators(id, state.environmentId);
        renderOperators(operators);
        await branchesPromise;
        renderTargetBranch();
        renderDetail();
        renderEnvironments();
        renderTaskNotice(state.lastTask);
        updateButtons();
    }

    function renderDetail() {
        const project = state.project;
        if (!project) {
            return;
        }
        el('pjName').textContent = project.name;
        el('pjOwner').textContent = ownerLabel(project);
        const transferBtn = el('pjTransfer');
        if (transferBtn) {
            transferBtn.style.display = OB.isSuperAdmin() ? '' : 'none';
        }
        el('pjStatusBadges').innerHTML = (project.enabled === false
            ? OB.badge('DISABLED') : OB.badge('ENABLED'))
            + (project.busy || state.busy ? OB.badge('BUSY') : '');
        el('pjRepo').textContent = project.repoUrl || '-';
        el('pjRepoType').textContent = repoTypeLabel(project.repoType);
        const autoPush = project.autoPush !== false;
        const svn = isSvnProject(project);
        el('pjAutoPush').textContent = svn
            ? '开启（SVN 不适用：始终提交目标路径）'
            : (project.repoType === 'FILE_PATH'
                ? (autoPush ? '开启（FILE_PATH 不适用：仅本地写回）' : '关闭（FILE_PATH 不适用：仅本地写回）')
                : (autoPush ? '开启' : '关闭（目标仅本地 bare 缓存）'));
        el('pjBase').textContent = project.baseBranch || '-';
        el('pjBaseLabel').textContent = svn ? '基准路径' : '基准分支';
        el('pjAutoBranchLabel').textContent = svn ? '当前目标路径' : '当前目标分支';
        el('pjCopyBranch').textContent = svn ? '复制目标路径' : '复制目标分支';
        el('pjSourceTitleText').textContent = svn ? '来源路径' : '来源分支';
        el('pjBranchTableTitle').textContent = svn ? '来源路径表' : '来源分支表';
        el('pjBranchColName').textContent = svn ? '路径' : '分支';
        el('pjBranchCacheHint').textContent = svn
            ? '路径列表来自服务端缓存，可手动刷新；可点击「路径浏览」浏览 trunk/branches/tags 并选入来源。'
            : '分支列表来自服务端缓存，可手动刷新。';
        const browseBtn = el('pjSvnBrowse');
        if (browseBtn) {
            browseBtn.style.display = svn ? '' : 'none';
        }
        const queuedCount = state.queuedCount || (state.queued || []).length;
        const locked = project.busy || state.busy;
        const running = project.busy || state.running;
        el('pjLock').innerHTML = locked
            ? '<span class="ob-badge busy">' + (running ? '忙碌' : '排队')
                + ' · 任务 #' + esc(state.currentTaskId || '-') + '</span>'
                + (queuedCount > 0 ? ' · 排队 ' + esc(queuedCount) : '')
            : '<span class="ob-badge ok">空闲</span>';
        el('pjUpdated').textContent = time(project.updatedAt || project.lastActivityAt);
        el('pjAuthor').textContent = project.lastCommitAuthor || '-';
        el('pjEnabled').innerHTML = project.enabled === false
            ? OB.badge('DISABLED') : OB.badge('ENABLED');
        el('pjToggle').textContent = project.enabled === false ? '启用' : '禁用';
        renderBranchStatus();
    }

    /** 当前目标分支：按所选环境显示该环境最近一次任务的目标分支；无记录时显示基分支。 */
    function renderTargetBranch() {
        const branch = (state.lastTask && state.lastTask.autoBranch)
            ? state.lastTask.autoBranch
            : (state.project ? state.project.baseBranch : '');
        el('pjAutoBranch').textContent = branch || '-';
        renderBranchStatus();
    }

    /** “当前目标分支”说明：最近一次任务的目标分支；无来源时为基分支，不代表一定是成功部署。 */
    function renderBranchStatus() {
        const box = el('pjAutoBranchStatus');
        if (!box) {
            return;
        }
        const task = state.lastTask;
        if (!task || !task.taskId) {
            box.className = 'pj-branch-note';
            box.textContent = state.project
                ? (isSvnProject(state.project) ? '该环境暂无部署记录（默认基准路径 '
                    : '该环境暂无部署记录（默认基分支 ')
                    + (state.project.baseBranch || (isSvnProject(state.project) ? '/trunk' : 'master')) + '）'
                : '';
            return;
        }
        const status = String(task.status || '').toUpperCase();
        const label = {
            SUCCESS: '部署成功',
            MERGED: '合并完成',
            QUEUED: '排队中',
            VERIFYING: '部署后验证',
            FAILED: '部署失败',
            TIMEOUT: '部署超时',
            CONFLICT: '合并冲突',
            CANCELLED: '任务已取消',
            INTERRUPTED: '任务已中断'
        }[status] || ('任务结束：' + (status || '-'));
        const ok = status === 'SUCCESS' || status === 'MERGED';
        const sources = Array.isArray(task.sourceBranches) ? task.sourceBranches : [];
        box.className = 'pj-branch-note ' + (ok ? 'ok' : 'bad');
        box.textContent = '最近一次 #' + task.taskId + ' · ' + label
            + (sources.length ? '' : (isSvnProject(state.project) ? ' · 基准路径' : ' · 基分支'))
            + (task.environmentName ? ' · ' + task.environmentName : '')
            + '（' + time(task.finishedAt || task.createdAt) + '）'
            + (ok ? '' : '；该' + branchNoun() + '是最近一次任务的'
                + (isSvnProject(state.project) ? '目标路径' : '目标分支') + '，不代表已部署成功');
    }

    /** 切换项目/清空选区时清空触发参数面板、输入与错误，避免跨项目串用。 */
    function resetTriggerParams() {
        state.paramsOpen = false;
        const panel = el('pjParamsPanel');
        const input = el('pjTriggerParams');
        const err = el('pjParamsError');
        const toggle = el('pjParamsToggle');
        if (panel) { panel.hidden = true; }
        if (input) { input.value = ''; }
        if (err) { err.textContent = ''; }
        if (toggle) { toggle.setAttribute('aria-expanded', 'false'); }
    }

    function setParamsError(message) {
        el('pjParamsError').textContent = message || '';
        if (message) {
            OB.toast(message, true);
        }
    }

    function toggleParamsPanel() {
        const panel = el('pjParamsPanel');
        state.paramsOpen = !state.paramsOpen;
        panel.hidden = !state.paramsOpen;
        el('pjParamsToggle').setAttribute('aria-expanded', state.paramsOpen ? 'true' : 'false');
        if (state.paramsOpen) {
            el('pjTriggerParams').focus();
        }
    }

    /** 项目排队列表：每项展示第 N 位、环境、任务号与操作人；无排队时隐藏。 */
    function renderQueueInfo() {
        const box = el('pjQueueInfo');
        if (!box) {
            return;
        }
        const items = Array.isArray(state.queued) ? state.queued : [];
        if (!items.length) {
            box.innerHTML = '';
            box.hidden = true;
            return;
        }
        const rows = items.map(function (item, index) {
            const pos = item.queuePosition !== null && item.queuePosition !== undefined
                ? item.queuePosition : (index + 1);
            const env = item.environmentName || ('环境 #' + (item.environmentId || '-'));
            return '<li><span class="pj-queue-pos">第 ' + esc(pos) + ' 位</span>'
                + '<span>' + esc(env) + '</span>'
                + '<span>任务 #' + esc(item.taskId || '-') + '</span>'
                + '<span>操作人 ' + esc(item.createdByName || '系统') + '</span>'
                + (item.status ? '<span>' + OB.badge(item.status) + '</span>' : '')
                + '</li>';
        }).join('');
        box.innerHTML = '<div class="pj-queue-title">排队队列 · 共 '
            + esc(state.queuedCount || items.length) + ' 个任务</div>'
            + '<ul class="pj-queue-list">' + rows + '</ul>';
        box.hidden = false;
    }

    async function loadAvailability(id) {
        try {
            const info = await OB.api('/api/projects/' + id + '/availability');
            state.running = !!info.busy;
            state.queued = Array.isArray(info.queued) ? info.queued : [];
            state.queuedCount = Number(info.queuedCount) || state.queued.length;
            state.busy = state.running || state.queued.length > 0;
            // 同一任务已在轮询时不要重启，避免终态刷新遇到锁滞后造成回环
            if (info.taskId
                && Number(info.taskId) !== Number(state.currentTaskId)) {
                state.currentTaskId = info.taskId;
                pollTask(info.taskId);
            }
            renderDetail();
            renderQueueInfo();
            updateButtons();
        } catch (e) {
            // 锁状态加载失败时保留当前视图
        }
    }

    async function loadOperators(id, environmentId) {
        try {
            const query = environmentId == null
                ? '' : '?environmentId=' + encodeURIComponent(environmentId);
            return await OB.api('/api/projects/' + id + '/operators' + query);
        } catch (e) {
            return {};
        }
    }

    function renderOperators(info) {
        const people = ((info && info.recentSuccessPeople) || []).join('、') || '-';
        el('pjLastSelector').textContent = '最后选入人：'
            + ((info && info.lastSelector) || '系统');
        el('pjRecentSuccess').textContent = '最近成功人：' + people;
    }

    /** 读取某环境的选入（无记录返回空数组），不写本地状态。 */
    async function loadSelection(projectId, environmentId) {
        try {
            return await OB.api('/api/projects/' + projectId
                + '/selection?environmentId=' + encodeURIComponent(environmentId));
        } catch (e) {
            return { environmentId: environmentId, sourceBranches: [] };
        }
    }

    function renderLastSuccess() {
        const box = el('pjLastSuccessBox');
        const chips = el('pjLastSuccessChips');
        const info = state.lastSuccess;
        const branches = (info && Array.isArray(info.sourceBranches)) ? info.sourceBranches : [];
        if (!branches.length) {
            if (box) { box.style.display = 'none'; }
            chips.innerHTML = '';
            return;
        }
        chips.innerHTML = branches.map(function (name) {
            return '<span class="pj-chip recent">' + esc(name) + '</span>';
        }).join('');
        if (box) { box.style.display = ''; }
    }

    /** 选入变更后 300ms 去抖写入后端；flush 返回可 await 的 Promise。 */
    function scheduleSelectionSave() {
        if (state.restoring || !state.project || state.environmentId == null) {
            return;
        }
        state.pendingSelection = {
            environmentId: state.environmentId,
            sourceBranches: selectedArray()
        };
        clearTimeout(state.selectionTimer);
        state.selectionTimer = setTimeout(function () {
            flushSelection();
        }, 300);
    }

    function flushSelection() {
        clearTimeout(state.selectionTimer);
        state.selectionTimer = null;
        const body = state.pendingSelection;
        state.pendingSelection = null;
        if (!body || !state.project) {
            return Promise.resolve();
        }
        return OB.api('/api/projects/' + state.project.id + '/selection', {
            method: 'PUT',
            body: JSON.stringify(body)
        }).catch(function (e) {
            OB.toast('选入保存失败：' + e.message, true);
        });
    }

    function renderSourceChips() {
        const box = el('pjSourceChips');
        el('pjSourceCount').textContent = String(state.selected.size);
        if (!state.selected.size) {
            if (state.restoring) {
                box.innerHTML = OB.loading('正在加载选入…');
                return;
            }
            const base = state.project
                ? (state.project.baseBranch || (isSvnProject(state.project) ? '/trunk' : 'master'))
                : 'master';
            box.innerHTML = '<span class="hint">未选择来源'
                + (isSvnProject(state.project) ? '路径（默认部署基准路径 ' : '分支（默认部署基分支 ')
                + esc(base) + '）</span>';
            return;
        }
        box.innerHTML = selectedArray().map(function (name) {
            return '<span class="pj-chip">' + esc(name)
                + '<button type="button" data-remove="' + esc(name) + '" aria-label="移除">×</button></span>';
        }).join('');
        Array.prototype.forEach.call(box.querySelectorAll('button[data-remove]'), function (button) {
            button.addEventListener('click', function () {
                state.selected.delete(button.getAttribute('data-remove'));
                renderSourceChips();
                renderBranches();
                updateButtons();
                scheduleSelectionSave();
            });
        });
    }

    async function loadBranches(page, refresh) {
        if (!state.project) {
            return;
        }
        const projectId = state.project.id;
        const previous = state.branches;
        state.branchesLoading = true;
        state.branchError = '';
        renderBranches();
        try {
            const path = '/api/projects/' + projectId
                + (refresh ? '/branches/refresh' : '/branches')
                + '?page=' + page + '&size=' + PAGE_SIZE;
            const data = refresh
                ? await OB.api(path, { method: 'POST' })
                : await OB.api(path);
            if (!state.project || state.project.id !== projectId) {
                return;
            }
            state.branches = data.items || [];
            state.branchTotal = data.total || 0;
            state.branchPage = data.page || 0;
        } catch (e) {
            if (!state.project || state.project.id !== projectId) {
                return;
            }
            if (refresh) {
                // 刷新失败保留旧列表并提示错误，不清空缓存视图
                state.branches = previous;
                OB.toast('刷新' + branchNoun() + '失败：' + (e.message || '保留旧列表'), true);
            } else {
                state.branches = [];
                state.branchError = e.message || (branchNoun() + '列表加载失败');
            }
        } finally {
            if (state.project && state.project.id === projectId) {
                state.branchesLoading = false;
                renderBranches();
            }
        }
    }

    function renderBranches() {
        const body = el('pjBranchBody');
        if (state.branchesLoading) {
            body.innerHTML = isSvnProject(state.project)
                ? OB.tableLoading(4, '正在加载路径列表…')
                : OB.tableLoading(4, '正在加载分支列表…');
            el('pjBranchPager').innerHTML = '';
            return;
        }
        if (state.branchError) {
            body.innerHTML = '<tr><td colspan="4" class="hint error">' + esc(state.branchError) + '</td></tr>';
            el('pjBranchPager').innerHTML = '';
            return;
        }
        if (!state.branches.length) {
            body.innerHTML = '<tr><td colspan="4" class="hint">无' + branchNoun() + '</td></tr>';
            el('pjBranchPager').innerHTML = '';
            return;
        }
        const projectDisabled = !state.project || state.project.enabled === false;
        body.innerHTML = state.branches.map(function (branch) {
            const chosen = state.selected.has(branch.name);
            let action;
            if (state.restoring) {
                action = '<button type="button" disabled>选入</button>';
            } else if (chosen) {
                action = '<button type="button" disabled>已选入</button>';
            } else {
                const overLimit = state.selected.size >= 20;
                const disabled = projectDisabled || state.busy || overLimit;
                action = '<button type="button" data-branch="' + esc(branch.name) + '"'
                    + (disabled ? ' disabled' : '') + '>选入</button>';
            }
            return '<tr><td class="mono">' + esc(branch.name) + '</td>'
                + '<td>' + esc(time(branch.commitTime)) + '</td>'
                + '<td>' + esc(branch.author || '-') + '</td>'
                + '<td>' + action + '</td></tr>';
        }).join('');
        Array.prototype.forEach.call(body.querySelectorAll('button[data-branch]'), function (button) {
            button.addEventListener('click', function () {
                state.selected.add(button.getAttribute('data-branch'));
                renderSourceChips();
                renderBranches();
                updateButtons();
                scheduleSelectionSave();
            });
        });
        OB.pager(el('pjBranchPager'), {
            page: state.branchPage + 1,
            total: state.branchTotal,
            size: PAGE_SIZE,
            onChange: function (next) {
                loadBranches(next - 1);
            }
        });
    }

    async function loadEnvironments(id) {
        try {
            state.environments = await OB.api('/api/projects/' + id + '/deploy-environments');
        } catch (e) {
            state.environments = [];
        }
        if (state.environmentId) {
            const current = state.environments.find(function (item) {
                return item.environmentId === state.environmentId;
            });
            if (!current || !current.selectable || (current.adminOnly && !OB.isAdmin())) {
                state.environmentId = null;
            }
        }
        renderEnvironments();
    }

    function renderEnvironments() {
        const box = el('pjEnvChips');
        if (!state.environments.length) {
            box.innerHTML = '<span class="hint">该项目尚未配置任何环境步骤</span>';
            updateButtons();
            return;
        }
        const admin = OB.isAdmin();
        box.innerHTML = state.environments.map(function (env) {
            // 后端已对普通用户过滤 adminOnly 环境，此处防御性跳过
            if (env.adminOnly && !admin) {
                return '';
            }
            const active = state.environmentId === env.environmentId;
            const disabled = !env.selectable;
            return '<button type="button" class="pj-chip env' + (active ? ' active' : '')
                + (disabled ? ' disabled' : '') + (env.adminOnly ? ' admin-only' : '')
                + '" data-env="' + env.environmentId + '"'
                + (disabled ? ' disabled' : '') + '>' + esc(env.name)
                + (env.adminOnly ? '（仅管理员）' : '')
                + (env.stepCount === 0 ? '（无启用步骤）' : '') + '</button>';
        }).join('');
        Array.prototype.forEach.call(box.querySelectorAll('button[data-env]'), function (button) {
            button.addEventListener('click', async function () {
                if (button.disabled || state.envSwitching || !state.project) {
                    return;
                }
                const target = Number(button.getAttribute('data-env'));
                if (target === state.environmentId) {
                    return;
                }
                state.envSwitching = true;
                try {
                    // 先把旧环境待保存的选入落库，再切换指针
                    await flushSelection();
                    await OB.api('/api/projects/' + state.project.id + '/current-environment', {
                        method: 'PUT',
                        body: JSON.stringify({ environmentId: target })
                    });
                    state.environmentId = target;
                    state.restoring = true;
                    // 先清掉上一环境选入，避免 active 已切换但 chips 仍显示旧环境
                    state.selected.clear();
                    renderSourceChips();
                    renderEnvironments();
                    updateButtons();

                    // 切换环境：加载该环境自己的选入与最近成功，不继承上一环境选入
                    const selection = await loadSelection(state.project.id, target);
                    state.selected.clear();
                    (selection.sourceBranches || []).forEach(function (name) {
                        if (name) {
                            state.selected.add(name);
                        }
                    });
                    // 当前环境已切换：按目标环境显式重取最近成功与最近一次任务（目标分支按环境显示）
                    const context = await OB.api('/api/projects/' + state.project.id
                        + '/deployment-context?environmentId=' + encodeURIComponent(target));
                    state.lastSuccess = context.lastSuccess || null;
                    state.lastTask = context.lastTask || null;
                    renderOperators(await loadOperators(state.project.id, target));
                    state.restoring = false;
                    renderSourceChips();
                    renderTargetBranch();
                    renderLastSuccess();
                    renderBranches();
                    renderTaskNotice(state.lastTask);
                    updateButtons();
                } catch (e) {
                    OB.toast('切换环境失败：' + e.message, true);
                    state.restoring = false;
                    renderSourceChips();
                    renderBranches();
                    updateButtons();
                } finally {
                    state.envSwitching = false;
                }
            });
        });
        if (!state.environmentId) {
            const first = state.environments.find(function (env) {
                return env.selectable && !(env.adminOnly && !admin);
            });
            if (first) {
                state.environmentId = first.environmentId;
                renderEnvironments();
            }
        }
    }

    function updateButtons() {
        const project = state.project;
        const disabledProject = !project || project.enabled === false;
        const selectedEnv = state.environments.find(function (env) {
            return env.environmentId === state.environmentId;
        });
        const envOk = !!selectedEnv && selectedEnv.selectable;
        el('pjDeploy').disabled = !!(state.busy || disabledProject
            || !state.environmentId || !envOk);
        el('pjDelete').disabled = !!state.busy || !project;
        el('pjToggle').disabled = !!state.busy || !project;
        el('pjSteps').disabled = !project;
        el('pjViewLogs').disabled = !project;

        let hint = '';
        if (disabledProject) {
            hint = '项目已禁用，只能查看';
        } else if (state.busy) {
            hint = state.running
                ? '项目存在运行中任务，当前环境将排队'
                : '项目存在排队任务，当前环境将排队';
        } else if (!state.environmentId) {
            hint = '请选择部署环境';
        } else if (!envOk) {
            hint = '该环境没有启用的步骤，无法部署';
        } else if (!state.selected.size) {
            hint = isSvnProject(project)
                ? '未选择来源路径：将直接部署基准路径 ' + ((project && project.baseBranch) || '/trunk')
                : '未选择来源分支：将直接部署基分支 ' + ((project && project.baseBranch) || 'master');
        }
        el('pjDeployHint').textContent = hint;
    }

    // ------------------------------------------------------ 部署 / 进度

    /** 校验可选触发参数：空则不发送；非空必须是 JSON 普通对象（非 null / 数组）。 */
    function parseTriggerParams() {
        const raw = el('pjTriggerParams').value.trim();
        if (!raw) {
            return { ok: true, params: null };
        }
        let parsed;
        try {
            parsed = JSON.parse(raw);
        } catch (e) {
            return { ok: false, message: '触发参数不是合法 JSON：' + (e.message || '格式错误') };
        }
        if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
            return { ok: false, message: '触发参数必须为 JSON 对象（不含分支）' };
        }
        return { ok: true, params: parsed };
    }

    function queueLabel(task) {
        const pos = task && task.queuePosition !== null && task.queuePosition !== undefined
            ? Number(task.queuePosition) : null;
        return Number.isInteger(pos) && pos > 0
            ? '排队中（第 ' + pos + ' 位，等待当前任务完成）'
            : '排队中（等待当前任务完成）';
    }

    async function submitTask() {
        // 来源为空是合法输入：直接部署基分支（master）
        if (!state.project || !state.environmentId) {
            return;
        }
        const parsed = parseTriggerParams();
        if (!parsed.ok) {
            setParamsError(parsed.message);
            return;
        }
        setParamsError('');
        // 部署前强制落库去抖中的选入；触发体仍以当前 selected 为准
        await flushSelection();
        const body = {
            projectId: state.project.id,
            environmentId: state.environmentId,
            sourceBranches: selectedArray()
        };
        if (parsed.params) {
            body.params = parsed.params;
        }
        try {
            const task = await OB.api('/api/trigger-tasks', { method: 'POST', body: JSON.stringify(body) });
            state.busy = true;
            state.running = task.status !== 'QUEUED';
            state.currentTaskId = task.id;
            clearConflict();
            updateButtons();
            if (task.status === 'QUEUED') {
                state.progressInfo = {
                    done: 0, total: 1, label: queueLabel(task),
                    taskId: task.id, terminal: false, queued: true,
                    queuePosition: task.queuePosition
                };
                renderProgress();
            } else {
                openProgress();
            }
            pollTask(task.id);
            loadAvailability(state.project.id);
        } catch (e) {
            if (e.code === 4001 || (e.data && e.data.taskId)) {
                const data = e.data || {};
                OB.toast((e.message || '项目正在部署，请勿重复触发')
                    + (data.taskId ? ' · 任务 #' + data.taskId : ''), true);
                if (data.taskId) {
                    state.busy = true;
                    state.currentTaskId = data.taskId;
                    clearConflict();
                    updateButtons();
                    openProgress();
                    pollTask(data.taskId);
                }
                loadAvailability(state.project.id);
            } else {
                OB.toast(e.message, true);
            }
        }
    }

    /** 新任务：只重置内联进度卡，不再创建进度弹窗。 */
    function openProgress() {
        state.progressInfo = { done: 0, total: 1, label: '准备中…', taskId: state.currentTaskId };
        renderProgress();
    }

    /** 进度标签：排队位置 + 阶段兼容文案 + 统一步骤（含预处理与内置）当前步骤 / 完成。 */
    function progressLabel(task, steps) {
        if (!task) {
            return '准备中…';
        }
        if (task.status === 'QUEUED') {
            return queueLabel(task);
        }
        if (task.status === 'INITIALIZING') {
            return '预处理步骤';
        }
        if (['PENDING', 'MERGING'].indexOf(task.status) >= 0) {
            return '自动合并';
        }
        if (task.status === 'PUSHING') {
            return '推送目标分支';
        }
        if (task.status === 'PREPARING') {
            return '准备工作空间';
        }
        if (task.status === 'VERIFYING') {
            return '部署后验证';
        }
        if (['EXECUTING', 'FAILED', 'TIMEOUT', 'CANCELLED', 'INTERRUPTED'].indexOf(task.status) >= 0) {
            const running = steps.find(function (step) { return step.status === 'RUNNING'; });
            const failed = task.failedStepIndex === null || task.failedStepIndex === undefined
                ? null : steps.find(function (step) { return step.stepIndex === task.failedStepIndex; });
            const current = running || failed;
            if (current) {
                return '步骤 ' + current.stepIndex + '：' + (current.name || '执行中');
            }
            return '执行步骤';
        }
        if (task.status === 'SUCCESS') {
            return '全部步骤成功';
        }
        return '任务结束';
    }

    /** 终态结果文案：保留在进度卡上，不再关闭弹窗。 */
    function terminalLabel(task) {
        const label = {
            SUCCESS: '部署成功',
            MERGED: '合并完成',
            FAILED: '部署失败',
            TIMEOUT: '部署超时',
            CONFLICT: '合并冲突',
            CANCELLED: '任务已取消',
            INTERRUPTED: '任务已中断'
        }[task.status] || ('任务结束：' + task.status);
        if (task.failedStage === 'VERIFY') {
            return label + '（部署后验证失败）';
        }
        if (task.forceCancelled) {
            return label + '（强制取消）';
        }
        return label;
    }

    function updateProgress(task, steps) {
        // 统一步骤计数：stepTotal/stepCurrent 含预处理与内置自动步骤，无需合并卡额外 +1
        const total = (task.stepTotal === null || task.stepTotal === undefined)
            ? steps.length : task.stepTotal;
        const completed = steps.filter(function (step) {
            return step.status === 'SUCCESS';
        }).length;
        const done = (task.stepCurrent === null || task.stepCurrent === undefined)
            ? completed : task.stepCurrent;
        const terminal = TERMINAL.indexOf(task.status) >= 0;
        const queued = task.status === 'QUEUED';
        const label = terminal ? terminalLabel(task) : progressLabel(task, steps);
        state.progressInfo = {
            done: Math.min(done, total), total: total, label: label,
            taskId: task.id, terminal: terminal, queued: queued,
            queuePosition: task.queuePosition
        };
        renderProgress();
    }

    function renderProgress() {
        const card = el('pjProgressCard');
        const info = state.progressInfo;
        if (!info || !state.currentTaskId) {
            card.style.display = 'none';
            return;
        }
        card.style.display = '';
        // QUEUED 是非终态但尚未部署，不显示误导性的「部署中」前缀，直接展示排队位置文案
        el('pjProgressText').textContent = info.queued
            ? info.label
            : (info.terminal ? '结果 ' : '部署中 ')
                + info.done + '/' + info.total + ' · ' + info.label;
        const percent = info.total > 0 ? Math.round(info.done * 100 / info.total) : 0;
        el('pjProgressBar').style.width = Math.max(0, Math.min(100, percent)) + '%';
    }

    function isConflict(task) {
        return !!task && (task.status === 'CONFLICT' || task.failedStage === 'MERGE');
    }

    /** 冲突分支：优先结构化字段，兼容仅含 errorMsg 的旧任务。 */
    function conflictBranchOf(task) {
        if (!task) {
            return '';
        }
        if (task.conflictBranch) {
            return task.conflictBranch;
        }
        const match = /合并冲突[:：]\s*(?:冲突(?:分支|来源路径)\s*)?([^\s]+)/.exec(task.errorMsg || '');
        return match ? match[1] : '';
    }

    function sourceBranchesText(task) {
        const sources = task && task.sourceBranches;
        if (Array.isArray(sources)) {
            return sources.join(', ');
        }
        if (typeof sources === 'string' && sources.trim()) {
            return sources;
        }
        return '-';
    }

    function clearConflict() {
        const box = el('pjConflictBox');
        if (box) {
            box.innerHTML = '';
            box.style.display = 'none';
        }
    }

    /** 冲突/失败内联提示：展示任务、目标分支、冲突分支、来源、处理步骤与可复制命令，不弹窗、不清空选入。 */
    function renderTaskNotice(task) {
        if (!task) {
            return;
        }
        const box = el('pjConflictBox');
        const taskId = (task.id !== null && task.id !== undefined) ? task.id : (task.taskId || '-');
        const conflictBranch = conflictBranchOf(task);
        const svn = isSvnTask(task);
        const noun = svn ? '路径' : '分支';
        const head = '<div class="pj-conflict-meta"><span><b>目标' + noun + '：</b>'
            + esc(task.autoBranch || '-') + '</span>'
            + (conflictBranch
                ? '<span><b>冲突' + (svn ? '来源路径' : '分支') + '：</b><span class="pj-conflict-branch">'
                    + esc(conflictBranch) + '</span></span>'
                : '')
            + (svn && task.conflictFiles
                ? '<span><b>冲突文件：</b>' + esc(task.conflictFiles) + '</span>' : '')
            + (svn && task.baseRevision != null
                ? '<span><b>基准/目标修订：</b>r' + esc(task.baseRevision)
                    + (task.targetRevision != null ? ' → r' + esc(task.targetRevision) : '') + '</span>'
                : '')
            + '<span><b>来源' + noun + '：</b>' + esc(sourceBranchesText(task)) + '</span></div>';
        if (isConflict(task)) {
            const target = task.autoBranch || (svn ? '<目标路径>' : '<目标分支>');
            const source = conflictBranch || (svn ? '<冲突来源路径>' : '<冲突分支>');
            let commands;
            if (svn) {
                const repoUrl = (state.project && state.project.repoUrl) || '<仓库URL>';
                commands = [
                    'svn checkout ' + svnUrlFor(repoUrl, target) + ' svn-work',
                    'cd svn-work',
                    'svn merge --accept postpone ' + svnUrlFor(repoUrl, source),
                    '# 手动解决冲突后',
                    'svn resolve --accept working <冲突文件>',
                    'svn commit -m "resolve merge conflict for ' + target + '"'
                ].join('\n');
            } else {
                commands = [
                    'git fetch origin',
                    'git checkout -B ' + target + ' origin/' + target,
                    'git merge origin/' + source,
                    '# 手动解决冲突后',
                    'git add .',
                    'git commit -m "resolve conflict"',
                    'git push origin ' + target
                ].join('\n');
            }
            const detail = task.errorMsg
                ? '<div class="pj-conflict-detail"><b>冲突信息：</b>' + esc(task.errorMsg) + '</div>'
                : '';
            box.innerHTML = '<div class="pj-conflict-title">合并冲突 · 任务 #' + esc(taskId) + '</div>'
                + head
                + detail
                + '<div><b>处理步骤</b></div>'
                + '<ol class="pj-conflict-steps">'
                + '<li>' + (svn
                    ? '已回退冲突来源的未提交合并：目标路径保留冲突前已合入并提交的前缀，未提交冲突内容与冲突标记。'
                    : '已中止冲突中的合并：目标分支本地与远端保留冲突分支之前已合入的版本，不含冲突标记。') + '</li>'
                + '<li>冲突' + (svn ? '来源路径' : '分支') + '：<b>' + esc(conflictBranch || '-') + '</b>；'
                + (svn ? '按下方命令检出目标路径并合并该来源路径，手动解决冲突后 resolve 并 commit。'
                    : '按下方命令拉取目标分支并合并该分支，解决冲突后提交推送。') + '</li>'
                + '<li>重新点击「部署 / 触发」重试：已合入来源自动跳过（SVN 基于 svn:mergeinfo），已选来源'
                + noun + '保持不变。</li>'
                + '</ol>'
                + '<div class="pj-conflict-warn">' + (svn
                    ? '禁止 --force；解决冲突时保留 svn:mergeinfo，不要使用 --ignore-ancestry。'
                    : '禁止 force push；若遇 denyCurrentBranch，请在源仓库切换分支或调整 receive.denyCurrentBranch。')
                + '</div>'
                + '<details><summary>处理命令</summary><pre>' + esc(commands) + '</pre></details>';
            box.style.display = '';
            return;
        }
        if (['FAILED', 'TIMEOUT', 'CANCELLED', 'INTERRUPTED'].indexOf(task.status) >= 0) {
            box.innerHTML = '<div class="pj-conflict-title">'
                + esc(terminalLabel(task)) + ' · 任务 #' + esc(taskId) + '</div>'
                + head
                + (task.errorMsg ? '<div class="pj-conflict-detail">' + esc(task.errorMsg) + '</div>' : '')
                + '<div>请查看部署日志定位失败步骤；已选来源' + noun + '保持不变，可修正后重试。</div>';
            box.style.display = '';
            return;
        }
        clearConflict();
    }

    function pollTask(taskId) {
        stopPoll();
        async function tick() {
            try {
                const detail = await OB.api('/api/tasks/' + taskId);
                const task = detail.task;
                const steps = detail.steps || [];
                state.running = task.status !== 'QUEUED';
                state.busy = state.running || state.queued.length > 0;
                updateProgress(task, steps);
                renderTaskNotice(task);
                renderDetail();
                updateButtons();
                if (TERMINAL.indexOf(task.status) >= 0) {
                    state.busy = false;
                    state.running = false;
                    if (state.project) {
                        state.project.busy = false;
                    }
                    OB.toast('任务结束：' + (task.status === 'SUCCESS' ? '部署成功' : task.status),
                        task.status !== 'SUCCESS');
                    updateButtons();
                    renderDetail();
                    // 终态刷新项目信息（当前目标分支/锁/时间）、部署上下文与最近成功
                    await refreshProjectInfo();
                    loadProjects();
                    return;
                }
            } catch (e) {
                // 轮询期间网络错误不打断，下轮重试
            }
            state.pollTimer = setTimeout(tick, 1500);
        }
        tick();
    }

    /** 任务结束后刷新项目信息，避免“当前目标分支 / 项目锁 / 最后更新”停留在旧值。 */
    async function refreshProjectInfo() {
        if (!state.project) {
            return;
        }
        const id = state.project.id;
        try {
            state.project = await OB.api('/api/projects/' + id);
        } catch (e) {
            return;
        }
        await loadAvailability(id);
        try {
            // 显式带 environmentId，避免服务端指针分叉时取到别环境的目标分支
            const contextUrl = '/api/projects/' + id + '/deployment-context'
                + (state.environmentId != null
                    ? '?environmentId=' + encodeURIComponent(state.environmentId) : '');
            const context = await OB.api(contextUrl);
            state.lastTask = context.lastTask || null;
            state.lastSuccess = context.lastSuccess || null;
        } catch (e) {
            // 上下文失败时保留现有信息
        }
        renderTargetBranch();
        renderProjectList();
        renderDetail();
        renderEnvironments();
        renderLastSuccess();
        renderTaskNotice(state.lastTask);
        updateButtons();
    }

    // -------------------------------------------------------- 新建 / 编辑

    async function initForm(mode, id) {
        if (!OB.isAdmin()) {
            nav('projects', false);
            return;
        }
        state.formMode = mode;
        state.formId = id || null;
        el('pjFormTitle').textContent = mode === 'new' ? '新建项目' : '编辑项目';
        el('pjFormBreadcrumb').textContent = mode === 'new' ? '项目 / 新建项目' : '项目 / 编辑项目';
        el('pjValidateMsg').textContent = '';

        try {
            const credentials = await OB.api('/api/credentials');
            el('pjFCredential').innerHTML = '<option value="">（不使用凭证）</option>'
                + (credentials || []).map(function (credential) {
                    return '<option value="' + credential.id + '">' + esc(credential.name) + '</option>';
                }).join('');
        } catch (e) {
            el('pjFCredential').innerHTML = '<option value="">（凭证加载失败）</option>';
        }

        if (mode === 'edit') {
            try {
                const project = await OB.api('/api/projects/' + id);
                el('pjFName').value = project.name || '';
                el('pjFRepo').value = project.repoUrl || '';
                el('pjFRepoType').value = project.repoType || 'FILE_PATH';
                el('pjFRepoType').setAttribute('data-last-type', project.repoType || 'FILE_PATH');
                el('pjFBase').value = project.baseBranch
                    || (project.repoType === 'SVN' ? '/trunk' : 'master');
                el('pjFAutoPush').checked = project.repoType === 'SVN' || project.autoPush !== false;
                el('pjFCredential').value = project.credentialId == null
                    ? '' : String(project.credentialId);
                state.formBusy = !!project.busy;
                state.formEnabled = project.enabled !== false;
            } catch (e) {
                OB.toast(e.message, true);
                nav('projects', false);
                return;
            }
        } else {
            el('pjFName').value = '';
            el('pjFRepo').value = '';
            el('pjFRepoType').value = 'FILE_PATH';
            el('pjFRepoType').setAttribute('data-last-type', 'FILE_PATH');
            el('pjFBase').value = 'master';
            el('pjFAutoPush').checked = true;
            el('pjFCredential').value = '';
            state.formBusy = false;
            state.formEnabled = true;
        }
        applyFormState();
    }

    function applyFormState() {
        const lockTarget = state.formBusy || !state.formEnabled;
        ['pjFRepo', 'pjFBase', 'pjFCredential'].forEach(function (id) {
            el(id).disabled = !!lockTarget;
        });
        el('pjFName').disabled = !state.formEnabled;
        el('pjFRepoType').disabled = !state.formEnabled;
        el('pjValidate').disabled = !state.formEnabled || state.formBusy;
        el('pjFormSubmit').disabled = !state.formEnabled;
        const type = el('pjFRepoType').value;
        const filePath = type === 'FILE_PATH';
        const svn = type === 'SVN';
        el('pjFBaseLabel').textContent = svn ? '基准路径' : '基准分支';
        el('pjFBase').placeholder = svn ? '/trunk' : 'master';
        el('pjFAutoPush').disabled = !!lockTarget || filePath || svn;
        if (svn) {
            el('pjFAutoPush').checked = true;
        }
        const pushHint = el('pjFAutoPushHint');
        if (pushHint) {
            pushHint.textContent = svn
                ? 'SVN 不适用自动推送（始终提交目标路径），无需设置。'
                : (filePath
                    ? '文件路径（FILE_PATH）不适用自动推送，仍会本地写回目标分支供准备使用。'
                    : (lockTarget ? '忙碌或禁用时不可修改自动推送开关。'
                        : '默认开启；仅远程项目生效，映射内置 AUTO3。'));
        }
        if (!state.formEnabled) {
            el('pjValidateMsg').textContent = '项目已禁用，只能查看';
        } else if (state.formBusy) {
            el('pjValidateMsg').textContent = '项目忙碌：仓库地址 / 基准' + (svn ? '路径' : '分支') + ' / 凭证不可修改';
        }
    }

    async function validateRepo() {
        const credential = el('pjFCredential').value;
        const body = {
            repoUrl: el('pjFRepo').value.trim(),
            repoType: el('pjFRepoType').value,
            credentialId: credential ? Number(credential) : null
        };
        try {
            const info = await OB.api('/api/projects/validate', {
                method: 'POST',
                body: JSON.stringify(body)
            });
            el('pjValidateMsg').textContent = info.message || '仓库连接成功';
        } catch (e) {
            el('pjValidateMsg').textContent = e.message;
        }
    }

    async function submitForm() {
        if (!state.formEnabled) {
            return;
        }
        const name = el('pjFName').value.trim();
        const repoUrl = el('pjFRepo').value.trim();
        if (!name || !repoUrl) {
            OB.toast('名称与仓库地址不能为空', true);
            return;
        }
        const credential = el('pjFCredential').value;
        const type = el('pjFRepoType').value;
        const svn = type === 'SVN';
        const baseRaw = el('pjFBase').value.trim();
        const baseBranch = baseRaw || (svn ? '/trunk' : 'master');
        if (svn && baseBranch.charAt(0) !== '/') {
            OB.toast('SVN 基准路径需为仓库根相对路径（如 /trunk）', true);
            return;
        }
        const body = {
            name: name,
            repoUrl: repoUrl,
            repoType: type,
            credentialId: credential ? Number(credential) : null,
            baseBranch: baseBranch,
            autoPush: svn ? true : el('pjFAutoPush').checked
        };
        try {
            const saved = state.formMode === 'new'
                ? await OB.api('/api/projects', { method: 'POST', body: JSON.stringify(body) })
                : await OB.api('/api/projects/' + state.formId, { method: 'PUT', body: JSON.stringify(body) });
            OB.toast(state.formMode === 'new' ? '项目已创建' : '项目已保存');
            nav('projects/' + saved.id, false);
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    // ------------------------------------------------------------ 回收站

    async function loadRecycle() {
        el('pjRecycleBody').innerHTML = OB.tableLoading(4, '正在加载回收站…');
        el('pjRecyclePager').innerHTML = '';
        try {
            state.recycle = await OB.api('/api/projects/recycle') || [];
        } catch (e) {
            state.recycle = [];
            el('pjRecycleBody').innerHTML = '<tr><td colspan="4" class="hint error">'
                + esc(e.message || '回收站加载失败') + '</td></tr>';
            OB.toast(e.message, true);
            return;
        }
        renderRecycle(0);
    }

    function renderRecycle(page) {
        const body = el('pjRecycleBody');
        const items = state.recycle;
        if (!items.length) {
            body.innerHTML = '<tr><td colspan="4" class="hint">回收站为空</td></tr>';
            el('pjRecyclePager').innerHTML = '';
            return;
        }
        const from = page * PAGE_SIZE;
        const rows = items.slice(from, from + PAGE_SIZE).map(function (project) {
            const expiry = time(plusDaysIso(project.deletedAt, RETENTION_DAYS));
            return '<tr><td>' + esc(project.name) + '</td>'
                + '<td>' + esc(time(project.deletedAt)) + '</td>'
                + '<td>' + esc(expiry) + '</td>'
                + '<td><button type="button" data-restore="' + project.id + '">恢复</button> '
                + '<button type="button" data-purge="' + project.id + '">彻底删除</button></td></tr>';
        }).join('');
        body.innerHTML = rows;
        Array.prototype.forEach.call(body.querySelectorAll('button[data-restore]'), function (button) {
            button.addEventListener('click', function () {
                restoreProject(Number(button.getAttribute('data-restore')));
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('button[data-purge]'), function (button) {
            button.addEventListener('click', function () {
                purgeProject(Number(button.getAttribute('data-purge')));
            });
        });
        OB.pager(el('pjRecyclePager'), {
            page: page + 1,
            total: items.length,
            size: PAGE_SIZE,
            onChange: renderRecyclePage
        });
    }

    function renderRecyclePage(page) {
        renderRecycle(page - 1);
    }

    async function restoreProject(id) {
        if (!await OB.confirm('恢复该项目及其步骤配置？如同环境已存在活跃配置将恢复失败。', '恢复项目')) {
            return;
        }
        try {
            await OB.api('/api/projects/' + id + '/restore', { method: 'POST' });
            OB.toast('项目已恢复');
            loadRecycle();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function purgeProject(id) {
        if (!await OB.confirm('彻底删除后不可恢复（历史任务与日志保留用于审计），确认继续？', '彻底删除')) {
            return;
        }
        try {
            await OB.api('/api/projects/' + id + '/purge', { method: 'DELETE' });
            OB.toast('项目已彻底删除');
            loadRecycle();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    // ------------------------------------------------------ 部署日志列表

    async function loadLogsList(projectId) {
        state.logsProjectId = projectId;
        el('pjLogListBody').innerHTML = OB.tableLoading(7, '正在加载部署日志…');
        try {
            const project = await OB.api('/api/projects/' + projectId);
            el('pjLogsBreadcrumb').textContent = '项目 / ' + project.name + ' / 部署日志';
            el('pjLogsTitle').textContent = '部署日志（最近 10 次） · ' + project.name;
        } catch (e) {
            el('pjLogsBreadcrumb').textContent = '项目 / 部署日志';
        }
        try {
            const data = await OB.api('/api/tasks?projectId=' + projectId + '&page=0&size=10');
            const items = data.items || [];
            if (!items.length) {
                el('pjLogListBody').innerHTML = '<tr><td colspan="7" class="hint">暂无部署记录</td></tr>';
                return;
            }
            el('pjLogListBody').innerHTML = items.map(function (task) {
                return '<tr><td>#' + esc(task.id) + '</td>'
                    + '<td>' + esc(time(task.createdAt || task.startedAt)) + '</td>'
                    + '<td>' + esc(task.environmentName || '—') + '</td>'
                    + '<td>' + esc(task.createdByName || '—') + '</td>'
                    + '<td>' + OB.badge(resultGroup(task.status)) + '</td>'
                    + '<td>' + esc(duration(task.startedAt, task.finishedAt)) + '</td>'
                    + '<td><button type="button" data-task="' + task.id + '">详情</button></td></tr>';
            }).join('');
            Array.prototype.forEach.call(el('pjLogListBody').querySelectorAll('button[data-task]'),
                function (button) {
                    button.addEventListener('click', function () {
                        nav('logs/' + button.getAttribute('data-task'));
                    });
                });
        } catch (e) {
            el('pjLogListBody').innerHTML = '<tr><td colspan="7" class="error">'
                + esc(e.message) + '</td></tr>';
        }
    }

    // ------------------------------------------------------ 部署日志详情

    async function loadLogDetail(taskId, stepIndex, fromTask) {
        state.logFromTask = !!fromTask;
        el('pjLogBack').textContent = state.logFromTask ? '返回任务' : '返回列表';
        el('pjLogSummary').innerHTML = OB.loading('正在加载日志详情…');
        el('pjStages').innerHTML = '';
        el('pjLogLines').innerHTML = OB.loading('正在加载日志…');
        try {
            const detail = await OB.api('/api/tasks/' + taskId);
            state.logTask = detail.task || {};
            state.logSteps = detail.steps || [];
        } catch (e) {
            OB.toast(e.message, true);
            return;
        }
        const task = state.logTask;
        let projectName = String(task.projectId || '');
        try {
            const project = await OB.api('/api/projects/' + task.projectId);
            projectName = project.name;
        } catch (e) {
            // 项目可能已进回收站，保留 ID 展示
        }
        el('pjLogDetailBreadcrumb').textContent = '项目 / ' + projectName + ' / 部署日志 / #' + task.id;
        el('pjLogDetailTitle').textContent = '部署日志详情 #' + task.id;
        el('pjLogDetailBadge').innerHTML = OB.badge(resultGroup(task.status));
        el('pjLogSummary').innerHTML = '<div class="pj-summary-row">'
            + '<span><b>项目：</b>' + esc(projectName) + '</span>'
            + '<span><b>环境：</b>' + esc(task.environmentName || '—') + '</span>'
            + '<span><b>触发人：</b>' + esc(task.createdByName || '—') + '</span>'
            + '<span><b>开始：</b>' + esc(time(task.startedAt || task.createdAt)) + '</span>'
            + '<span><b>耗时：</b>' + esc(duration(task.startedAt, task.finishedAt)) + '</span>'
            + '<span><b>目标分支：</b>' + esc(task.autoBranch || '—') + '</span>'
            + '<span><b>来源数：</b>' + esc(sourceCount(task)) + '</span>'
            + '</div>';
        renderStages();
        state.logStepFilter = null;
        state.logSession = { afterId: null, lines: [] };
        await loadLogLines(task.id, null, true);
        if (stepIndex !== null && stepIndex !== undefined) {
            const exists = state.logSteps.some(function (step) {
                return Number(step.stepIndex) === stepIndex;
            });
            if (exists) {
                state.logStepFilter = 'step-' + stepIndex;
                renderStages();
                await loadLogLines(task.id, stepIndex, true);
            }
        }
    }

    function sourceCount(task) {
        const sources = task.sourceBranches;
        if (Array.isArray(sources)) {
            return sources.length;
        }
        if (typeof sources === 'string' && sources.trim()) {
            return sources.split(',').length;
        }
        return 0;
    }

    function renderStages() {
        // 步骤方框网格：按统一 0 基 stepIndex 渲染（验证步骤为网格成员，无独立验证卡）
        const cards = state.logSteps.slice().sort(function (a, b) {
            return a.stepIndex - b.stepIndex;
        }).map(function (step) {
            const builtin = step.builtinKey
                ? (' · ' + (BUILTIN_STEP_LABELS[step.builtinKey] || '内置')) : '';
            return {
                key: 'step-' + step.stepIndex,
                stepIndex: step.stepIndex,
                name: step.name || ('步骤 ' + step.stepIndex),
                category: stepCategoryLabel(step) + builtin,
                status: step.status,
                duration: duration(step.startedAt, step.finishedAt),
                summary: stepSummary(step),
                verifyTag: verifyTag(step),
                failed: step.status === 'FAILED' || step.status === 'TIMEOUT',
                skipped: step.status === 'SKIPPED'
            };
        });
        el('pjStages').innerHTML = '<div class="pj-step-grid">' + cards.map(function (card) {
            let cls = 'pj-stage-card';
            if (card.failed) { cls += ' pj-stage-failed'; }
            if (card.skipped) { cls += ' pj-stage-skipped'; }
            if (state.logStepFilter === card.key) { cls += ' active'; }
            return '<div class="' + cls + '" data-stage="' + esc(card.key) + '">'
                + '<div class="pj-stage-head"><span class="pj-stage-idx">#'
                + esc(card.stepIndex) + '</span><span class="pj-stage-cat">'
                + esc(card.category) + '</span>' + card.verifyTag + '</div>'
                + '<h4 title="' + esc(card.name) + '">' + esc(card.name) + '</h4>'
                + '<div class="pj-stage-meta">' + OB.badge(card.status)
                + '<span class="hint">' + esc(card.duration) + '</span></div>'
                + (card.summary ? '<div class="pj-stage-summary" title="' + esc(card.summary)
                    + '">' + esc(card.summary) + '</div>' : '')
                + '<button type="button" data-log="' + esc(card.key) + '">查看日志</button>'
                + '</div>';
        }).join('') + '</div>';
        Array.prototype.forEach.call(el('pjStages').querySelectorAll('button[data-log]'), function (button) {
            button.addEventListener('click', function () {
                const key = button.getAttribute('data-log');
                const card = cards.find(function (item) {
                    return item.key === key;
                });
                state.logStepFilter = key;
                renderStages();
                state.logSession = { afterId: null, lines: [] };
                loadLogLines(state.logTask.id, card ? card.stepIndex : null, false);
            });
        });
    }

    async function loadLogLines(taskId, stepIndex, reset) {
        if (reset) {
            state.logSession = { afterId: null, lines: [] };
        }
        let url = '/api/tasks/' + taskId + '/logs?limit=3000';
        if (state.logSession.afterId !== null) {
            url += '&afterId=' + state.logSession.afterId;
        }
        if (stepIndex !== null && stepIndex !== undefined) {
            url += '&stepIndex=' + stepIndex;
        }
        try {
            const logs = await OB.api(url);
            logs.forEach(function (line) {
                if (state.logSession.afterId !== null
                    && (line.id === null || line.id === undefined || line.id <= state.logSession.afterId)) {
                    return;
                }
                state.logSession.lines.push('[' + time(line.createdAt) + '][' + (line.step || '')
                    + '][' + (line.level || '') + '] ' + (line.content || ''));
                if (line.id !== null && line.id !== undefined) {
                    state.logSession.afterId = line.id;
                }
            });
            if (state.logSession.lines.length > LOG_LIMIT) {
                state.logSession.lines.length = LOG_LIMIT;
            }
            el('pjLogLines').innerHTML = OB.logLines(state.logSession.lines)
                || '<div class="hint">（暂无日志）</div>';
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    // -------------------------------------------------------------- 弹窗

    function deleteProject() {
        const project = state.project;
        if (!project) {
            return;
        }
        if (state.busy || project.busy) {
            OB.toast('忙碌项目禁止删除', true);
            return;
        }
        const body = '<div class="pj-modal-lead">项目名：<b>' + esc(project.name) + '</b></div>'
            + '<div class="pj-modal-warn">删除后进入回收站，保留 ' + RETENTION_DAYS + ' 天</div>'
            + '<div class="pj-modal-info">影响提示：历史任务与日志保留用于审计；'
            + '删除需二次确认；忙碌项目禁止删除。</div>'
            + '<div class="pj-modal-rule">业务规则：回收站保留 '
            + RETENTION_DAYS + ' 天，到期清理项目 / 步骤配置 / 本地仓库。</div>';
        const box = OB.modal({
            title: '删除确认',
            body: body,
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认删除', kind: 'danger', onClick: async function () {
                        try {
                            await OB.api('/api/projects/' + project.id, { method: 'DELETE' });
                            box.close();
                            OB.toast('项目已移入回收站');
                            nav('recycle');
                        } catch (e) {
                            OB.toast(e.message, true);
                        }
                    }
                }
            ]
        });
    }

    function toggleProject() {
        const project = state.project;
        if (!project || state.busy) {
            return;
        }
        const target = project.enabled === false;
        const currentLabel = project.enabled === false ? '禁用' : '启用';
        const targetLabel = target ? '启用' : '禁用';
        const body = '<div class="pj-modal-lead">操作：' + currentLabel + ' → ' + targetLabel
            + '（同一按钮切换）</div>'
            + '<div class="pj-modal-info">当前状态：' + currentLabel + ' → 切换为 ' + targetLabel + '</div>'
            + '<ul class="pj-modal-list">'
            + '<li>禁用后只能查看，禁止选入 / 部署 / 触发。</li>'
            + '<li>级联禁用步骤配置。</li>'
            + '<li>启用仅恢复因项目禁用而禁用的配置，不覆盖手工禁用。</li>'
            + '</ul>'
            + '<div class="pj-modal-rule">业务规则：同一按钮切换。</div>';
        const box = OB.modal({
            title: '禁用 / 启用确认',
            body: body,
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认切换', kind: 'primary', onClick: async function () {
                        try {
                            await OB.api('/api/projects/' + project.id + '/enabled', {
                                method: 'PUT',
                                body: JSON.stringify({ enabled: target })
                            });
                            box.close();
                            OB.toast('项目已' + targetLabel);
                            await selectProject(project.id);
                        } catch (e) {
                            OB.toast(e.message, true);
                        }
                    }
                }
            ]
        });
    }

    function showConflictHelp() {
        const svn = isSvnProject(state.project);
        const body = svn
            ? '<div class="pj-modal-info">冲突原因：来源路径与目标路径存在并行修改，'
                + 'svn merge 检测到内容/属性/树冲突；工具已 revert 本次未提交合并，'
                + '目标路径保留此前已合入并提交的前缀，不提交冲突标记。</div>'
                + '<div class="pj-modal-rule">处理步骤</div>'
                + '<ol class="pj-modal-list">'
                + '<li>冲突来源未提交：目标路径停在冲突前已提交前缀，不含冲突标记。</li>'
                + '<li>检出目标路径，合并冲突来源路径，svn resolve --accept working 后 commit。</li>'
                + '<li>重新触发部署/重试：基于 svn:mergeinfo 自动跳过已合入来源，继续剩余来源。</li>'
                + '</ol>'
                + '<button type="button" id="pjConflictCmd" class="btn ob-btn">查看处理命令</button>'
                + '<div class="pj-modal-rule">业务规则</div>'
                + '<ul class="pj-modal-list">'
                + '<li>不自动解决冲突，不提交冲突内容/冲突标记。</li>'
                + '<li>本地解决并保留 mergeinfo 后重试。</li><li>禁止 --force / 合并使用 --ignore-ancestry。</li>'
                + '</ul>'
                + '<div class="pj-modal-rule">提示</div>'
                + '<div class="pj-modal-warn">解决冲突后请提交到目标路径并保留 svn:mergeinfo，'
                + '再回到本工具重试；不要使用 --force 覆盖远端提交。</div>'
            : '<div class="pj-modal-info">冲突原因：来源分支与目标分支存在并行提交，'
                + '自动合并中止当前冲突分支的合并；目标分支本地与远端保留此前已合入的版本，'
                + '停在冲突分支之前。</div>'
                + '<div class="pj-modal-rule">处理步骤</div>'
                + '<ol class="pj-modal-list">'
                + '<li>安全中止：只中止冲突中的分支合并，成功合入的来源已保留，不含冲突标记。</li>'
                + '<li>拉取目标分支，合并冲突分支并本地解决冲突后提交推送。</li>'
                + '<li>重新触发部署/重试合并：已合入来源自动跳过，继续后续来源。</li>'
                + '</ol>'
                + '<button type="button" id="pjConflictCmd" class="btn ob-btn">查看处理命令</button>'
                + '<div class="pj-modal-rule">业务规则</div>'
                + '<ul class="pj-modal-list">'
                + '<li>冲突分支单独标记，目标分支停在冲突分支之前。</li>'
                + '<li>本地解决后重试。</li><li>禁止 force push。</li>'
                + '</ul>'
                + '<div class="pj-modal-rule">错误排查</div>'
                + '<div class="pj-modal-warn">denyCurrentBranch：目标分支为源仓库当前检出分支时 push 被拒；'
                + '请在源仓库切换分支或调整 receive.denyCurrentBranch。</div>';
        const box = OB.modal({
            title: '冲突帮助',
            body: body,
            actions: [{ label: '返回', onClick: function () { box.close(); } }]
        });
        const cmd = box.element.querySelector('#pjConflictCmd');
        if (cmd) {
            cmd.addEventListener('click', function () {
                OB.openLogModal('冲突处理命令', svn ? [
                    'svn checkout <目标路径URL> svn-work',
                    'cd svn-work',
                    'svn merge --accept postpone <冲突来源路径URL>',
                    '# 手动解决冲突后',
                    'svn resolve --accept working <冲突文件>',
                    'svn commit -m "resolve merge conflict for <目标路径>"'
                ] : [
                    'git fetch origin',
                    'git checkout -B <目标分支> origin/<目标分支>',
                    'git merge origin/<冲突分支>',
                    '# 手动解决冲突后',
                    'git add .',
                    'git commit -m "resolve conflict"',
                    'git push origin <目标分支>'
                ]);
            });
        }
    }

    function showMoreMenu() {
        const project = state.project;
        if (!project) {
            return;
        }
        const svn = isSvnProject(project);
        Array.prototype.forEach.call(document.querySelectorAll('.pj-more-menu'), function (node) {
            node.remove();
        });
        const menu = document.createElement('div');
        menu.className = 'pj-more-menu';
        menu.innerHTML = '<div class="pj-more-title">更多维护 · ' + esc(project.name) + '</div>'
            + '<button type="button" data-act="cleanup-policy">' + (svn ? '路径清理策略' : '分支清理策略') + '</button>'
            + '<button type="button" data-act="refresh-branches">手动刷新' + (svn ? '路径列表' : '分支列表') + '</button>'
            + '<button type="button" data-act="copy-branch">复制目标' + (svn ? '路径' : '分支') + '</button>'
            + (svn ? '<button type="button" data-act="svn-browse">SVN 路径浏览</button>' : '');
        document.body.appendChild(menu);
        const anchor = el('pjMore');
        const rect = anchor ? anchor.getBoundingClientRect() : { right: 200, bottom: 100 };
        const left = Math.max(12, Math.min(rect.right - 220, window.innerWidth - 248));
        menu.style.left = left + 'px';
        menu.style.top = (rect.bottom + 6) + 'px';
        function close() {
            menu.remove();
            document.removeEventListener('click', onOutside);
            document.removeEventListener('keydown', onKey);
        }
        function onOutside(event) {
            if (!menu.contains(event.target) && event.target !== anchor) {
                close();
            }
        }
        function onKey(event) {
            if (event.key === 'Escape') {
                close();
            }
        }
        menu.addEventListener('click', function (event) {
            const button = event.target.closest('[data-act]');
            if (!button) {
                return;
            }
            const act = button.getAttribute('data-act');
            close();
            if (act === 'cleanup-policy') {
                openCleanupPolicyModal();
            } else if (act === 'refresh-branches') {
                loadBranches(state.branchPage, true);
                loadAvailability(project.id);
            } else if (act === 'copy-branch') {
                OB.copyText(el('pjAutoBranch').textContent || '');
            } else if (act === 'svn-browse') {
                openSvnBrowser();
            }
        });
        setTimeout(function () {
            document.addEventListener('click', onOutside);
            document.addEventListener('keydown', onKey);
        }, 0);
    }

    const TIME_BASIS_OPTIONS = [
        ['LAST_COMMIT', '最后提交时间'],
        ['LAST_USED', '最近使用时间'],
        ['LAST_COMMIT_OR_LAST_USED', '最后提交 / 最近使用（较晚者）'],
        ['CREATED_AT', '分支记录创建时间']
    ];
    const TRIGGER_EVENT_OPTIONS = [
        ['DEPLOY_BEFORE', '部署前'],
        ['DEPLOY_AFTER', '部署后'],
        ['TASK_SUCCESS', '任务成功后'],
        ['DAILY', '每日定时'],
        ['MANUAL', '手动触发']
    ];
    const CLEANUP_REASON_LABELS = {
        'expired': '已过期',
        'not-expired': '未过期',
        'protected-base': '受保护（基准分支）',
        'protected-head': '受保护（当前检出）',
        'protected-active': '受保护（运行中任务）',
        'excluded-regex': '排除正则',
        'not-matched': '未匹配包含正则',
        'keep-latest': '保留最近 N 个',
        'missing-record': '缺少使用记录'
    };

    function eventsArray(value) {
        if (Array.isArray(value)) {
            return value.map(function (v) { return String(v || '').trim(); }).filter(Boolean);
        }
        return String(value || '').split(',').map(function (v) { return v.trim(); }).filter(Boolean);
    }

    function cleanupReasonText(reason) {
        const key = String(reason || '');
        return CLEANUP_REASON_LABELS[key] || key || '-';
    }

    function cleanupPolicyPayload(modal) {
        const val = function (field) {
            const node = modal.element.querySelector('[data-field="' + field + '"]');
            return node ? node.value : '';
        };
        const retentionDays = Number(val('retentionDays'));
        const keepLatestCount = Number(val('keepLatestCount'));
        const triggerEvents = Array.from(
            modal.element.querySelectorAll('[data-event]:checked')
        ).map(function (input) { return input.getAttribute('data-event'); });
        if (!Number.isInteger(retentionDays) || retentionDays < 1 || retentionDays > 3650) {
            throw new Error('保留天数必须为 1-3650');
        }
        if (!Number.isInteger(keepLatestCount) || keepLatestCount < 0 || keepLatestCount > 1000) {
            throw new Error('保留最近数量必须为 0-1000');
        }
        if (!triggerEvents.length) {
            throw new Error('请至少选择一个触发事件');
        }
        return {
            enabled: !!modal.element.querySelector('[data-field="enabled"]').checked,
            retentionDays: retentionDays,
            timeBasis: val('timeBasis'),
            includeRegex: val('includeRegex').trim(),
            excludeRegex: val('excludeRegex').trim(),
            triggerEvents: triggerEvents,
            keepLatestCount: keepLatestCount
        };
    }

    async function saveCleanupPolicy(modal) {
        const err = modal.element.querySelector('[data-role="cleanup-error"]');
        try {
            const payload = cleanupPolicyPayload(modal);
            const data = await OB.api('/api/projects/' + state.project.id + '/cleanup-policy', {
                method: 'PUT', body: JSON.stringify(payload)
            });
            if (data) {
                applyCleanupPolicyView(modal, data);
            }
            if (err) { err.textContent = ''; }
            return true;
        } catch (e) {
            if (err) { err.textContent = e.message || '策略保存失败'; }
            OB.toast(e.message, true);
            return false;
        }
    }

    function applyCleanupPolicyView(modal, policy) {
        const effective = modal.element.querySelector('[data-role="effective-regex"]');
        const cron = modal.element.querySelector('[data-role="daily-cron"]');
        if (effective) {
            effective.textContent = policy.effectiveIncludeRegex || policy.includeRegex || '（跟随项目前缀）';
        }
        if (cron) {
            cron.textContent = policy.dailyCron || '-';
        }
    }

    function openCleanupResultModal(result, policyModal) {
        const candidates = result.candidates || [];
        const deletable = candidates.filter(function (c) {
            return c.action === 'DELETE' || c.eligible;
        }).length;
        const deleted = result.deleted || [];
        const failed = result.failed || [];
        const svnProject = isSvnProject(state.project);
        const noun = svnProject ? '目标路径' : '分支';
        const stats = '<div class="pj-cleanup-stats">扫描 ' + esc(result.scanned)
            + ' 个' + noun + ' · 可删除 ' + deletable + ' · 已删除 ' + deleted.length
            + ' · 失败 ' + failed.length + '</div>';
        const rows = candidates.map(function (c) {
            const action = c.action === 'DELETE' ? '<span class="pj-cleanup-del">可删除</span>' : '跳过';
            return '<tr><td class="mono">' + esc(c.branch) + '</td>'
                + '<td>' + esc(time(c.commitTime)) + '</td>'
                + '<td>' + esc(time(c.lastUsedAt)) + '</td>'
                + '<td>' + esc(c.ageDays === null || c.ageDays === undefined
                    ? '-' : c.ageDays) + ' 天</td>'
                + '<td>' + action + '</td>'
                + '<td>' + esc(cleanupReasonText(c.reason)) + '</td></tr>';
        }).join('');
        const table = candidates.length
            ? '<div class="pj-table-wrap"><table class="table pj-table pj-cleanup-table">'
                + '<thead><tr><th>' + noun + '</th><th>最后提交</th><th>最近使用</th><th>年龄</th>'
                + '<th>动作</th><th>原因</th></tr></thead><tbody>' + rows + '</tbody></table></div>'
            : '<div class="hint">无匹配' + (svnProject ? '目标路径' : '分支') + '</div>';
        const failedHtml = failed.length
            ? '<div class="pj-modal-warn">失败：' + failed.map(function (f) {
                return esc(f.branch) + '（' + esc(f.message || '') + '）';
            }).join('；') + '</div>'
            : '';
        const actions = [];
        if (result.dryRun) {
            actions.push({
                label: '确认清理', kind: 'danger',
                onClick: async function () {
                    const cleanupNoun = svnProject ? '目标路径' : '分支';
                    if (!(await OB.confirm('确认立即删除 ' + deletable
                        + ' 个符合条件的' + cleanupNoun + '？此操作不可恢复。', '清理二次确认'))) {
                        return;
                    }
                    try {
                        const executed = await OB.api('/api/projects/' + state.project.id
                            + '/cleanup/run', {
                            method: 'POST', body: JSON.stringify({ dryRun: false })
                        });
                        OB.toast('清理完成：已删除 ' + ((executed.deleted || []).length) + ' 个' + cleanupNoun);
                        if (policyModal) { policyModal.close(); }
                        resultModal.close();
                        openCleanupResultModal(executed, null);
                        loadBranches(state.branchPage, false);
                    } catch (e) {
                        OB.toast(e.message, true);
                    }
                }
            });
        }
        actions.push({ label: '关闭', onClick: function () { resultModal.close(); } });
        const resultModal = OB.modal({
            title: '清理执行预览（' + (result.dryRun ? 'dry-run' : '立即清理') + '）',
            size: 'lg',
            body: stats + table + failedHtml,
            actions: actions
        });
    }

    async function runCleanup(modal, dryRun) {
        if (!(await saveCleanupPolicy(modal))) {
            return;
        }
        if (!dryRun && !(await OB.confirm('确认立即清理？将删除所有过期且受保护规则允许的'
            + (isSvnProject(state.project) ? '目标路径（SVN 提交删除）' : '分支') + '，不可恢复。',
            '清理二次确认'))) {
            return;
        }
        try {
            const result = await OB.api('/api/projects/' + state.project.id + '/cleanup/run', {
                method: 'POST', body: JSON.stringify({ dryRun: dryRun })
            });
            if (!dryRun) {
                OB.toast('清理完成：已删除 ' + ((result.deleted || []).length) + ' 个'
                    + (isSvnProject(state.project) ? '目标路径' : '分支'));
            }
            openCleanupResultModal(result, dryRun ? modal : null);
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function openCleanupPolicyModal() {
        const project = state.project;
        if (!project || !OB.isAdmin()) {
            return;
        }
        let policy;
        try {
            policy = await OB.api('/api/projects/' + project.id + '/cleanup-policy');
        } catch (e) {
            OB.toast(e.message, true);
            return;
        }
        const events = eventsArray(policy.triggerEvents);
        const svn = isSvnProject(project);
        const cleanupNoun = svn ? '目标路径' : '分支';
        const body = '<div class="pj-cleanup-form">'
            + '<label class="pj-cleanup-check"><input type="checkbox" data-field="enabled"'
            + (policy.enabled !== false ? ' checked' : '') + '> 启用自动清理（默认 30 天，无项目级策略时按服务端默认）</label>'
            + '<div class="pj-cleanup-grid">'
            + '<label><span class="form-label">保留天数（1-3650，默认 30）</span>'
            + '<input data-field="retentionDays" class="form-control" type="number" min="1" max="3650" value="'
            + esc(policy.retentionDays === null || policy.retentionDays === undefined
                ? 30 : policy.retentionDays) + '"></label>'
            + '<label><span class="form-label">保留最近数量（0-1000，默认 20）</span>'
            + '<input data-field="keepLatestCount" class="form-control" type="number" min="0" max="1000" value="'
            + esc(policy.keepLatestCount === null || policy.keepLatestCount === undefined
                ? 20 : policy.keepLatestCount) + '"></label>'
            + '<label><span class="form-label">判定基准（时间，默认最后提交或合并记录较晚者）</span>'
            + '<select data-field="timeBasis" class="form-select">'
            + TIME_BASIS_OPTIONS.map(function (item) {
                const sel = policy.timeBasis === item[0] ? ' selected' : '';
                return '<option value="' + item[0] + '"' + sel + '>' + item[1] + '</option>';
            }).join('') + '</select></label>'
            + '<label><span class="form-label">包含正则（空=仅自动' + cleanupNoun + '，跟随自动'
            + (svn ? '目标路径前缀 /branches/auto_merge/' : '分支前缀 auto_merge/') + '）</span>'
            + '<input data-field="includeRegex" class="form-control" value="'
            + esc(policy.includeRegex || '') + '" placeholder="'
            + (svn ? '^/branches/auto_merge/.*' : '^auto_merge/.*') + '"></label>'
            + '<label class="pj-cleanup-full"><span class="form-label">排除正则（deny 优先，可空）</span>'
            + '<input data-field="excludeRegex" class="form-control" value="'
            + esc(policy.excludeRegex || '') + '" placeholder="'
            + (svn ? '^/branches/auto_merge/release/.*' : '^auto_merge/release/.*') + '"></label>'
            + '</div>'
            + '<div class="pj-cleanup-events"><span class="form-label">清理触发事件（可多选，默认每日定时）</span>'
            + '<div class="pj-cleanup-event-list">'
            + TRIGGER_EVENT_OPTIONS.map(function (item) {
                const checked = events.indexOf(item[0]) >= 0 ? ' checked' : '';
                return '<label><input type="checkbox" data-event="' + item[0] + '"' + checked
                    + '> ' + item[1] + '（' + item[0] + '）</label>';
            }).join('') + '</div></div>'
            + '<div class="pj-modal-info">当前生效包含正则：<span class="mono" data-role="effective-regex"></span>'
            + ' · 每日定时：<span class="mono" data-role="daily-cron"></span></div>'
            + '<div data-role="cleanup-error" class="pj-modal-err"></div>'
            + '</div>';
        const modal = OB.modal({
            title: (svn ? '目标路径清理策略' : '分支清理策略') + ' · ' + project.name,
            size: 'lg',
            body: body,
            actions: [
                { label: '取消', onClick: function () { modal.close(); } },
                { label: '保存', kind: 'primary', onClick: async function () {
                    if (await saveCleanupPolicy(modal)) {
                        OB.toast('清理策略已保存');
                    }
                } },
                { label: '预览清理（dry-run）', onClick: function () { runCleanup(modal, true); } },
                { label: '立即清理', kind: 'danger', onClick: function () { runCleanup(modal, false); } }
            ]
        });
        applyCleanupPolicyView(modal, policy || {});
    }

    // -------------------------------------------------------- SVN 路径浏览

    function openSvnBrowser() {
        const project = state.project;
        if (!project || !isSvnProject(project)) {
            return;
        }
        const local = {
            path: '/',
            page: 0,
            size: 20,
            sort: 'name',
            order: 'asc',
            items: [],
            total: 0,
            loading: true,
            error: ''
        };
        const modal = OB.modal({
            title: 'SVN 路径浏览 · ' + project.name,
            size: 'lg',
            body: '<div id="pjSvnBrowser" class="pj-svn-browser"></div>',
            actions: [{ label: '关闭', onClick: function () { modal.close(); } }]
        });
        const host = modal.element.querySelector('#pjSvnBrowser');

        function tryPick(path) {
            const base = project.baseBranch || '/trunk';
            if (path === base) {
                OB.toast('基准路径不能作为来源路径', true);
                return;
            }
            if (path.indexOf('/auto_merge/') >= 0 || /\/auto_merge$/.test(path)) {
                OB.toast('自动目标路径目录不能作为来源路径', true);
                return;
            }
            if (state.selected.has(path)) {
                OB.toast('该路径已选入');
                return;
            }
            if (state.selected.size >= 20) {
                OB.toast('来源路径最多 20 个', true);
                return;
            }
            state.selected.add(path);
            renderSourceChips();
            renderBranches();
            updateButtons();
            scheduleSelectionSave();
            OB.toast('已选入来源路径：' + path);
            render();
        }

        function render() {
            const crumbs = ['<button type="button" class="btn ob-btn" data-svn-go="/">仓库根</button>'];
            let acc = '';
            String(local.path || '/').split('/').filter(Boolean).forEach(function (seg) {
                acc += '/' + seg;
                crumbs.push('<span class="pj-svn-sep">/</span>');
                crumbs.push('<button type="button" class="btn ob-btn" data-svn-go="' + esc(acc) + '">'
                    + esc(seg) + '</button>');
            });
            let body;
            if (local.loading) {
                body = OB.loading('正在加载 SVN 路径…');
            } else if (local.error) {
                body = '<div class="hint error">' + esc(local.error) + '</div>';
            } else if (!local.items.length) {
                body = '<div class="hint">该目录下没有条目</div>';
            } else {
                const rows = local.items.map(function (item) {
                    const isDir = item.kind === 'dir';
                    const base = project.baseBranch || '/trunk';
                    const chosen = state.selected.has(item.path);
                    const isAuto = item.path.indexOf('/auto_merge/') >= 0 || /\/auto_merge$/.test(item.path);
                    const canPick = isDir && item.path !== base && !isAuto;
                    let actions = '';
                    if (isDir) {
                        actions += '<button type="button" class="btn ob-btn" data-svn-go="'
                            + esc(item.path) + '">进入</button>';
                        if (canPick) {
                            actions += ' <button type="button" class="btn ob-btn" data-svn-pick="'
                                + esc(item.path) + '"' + (chosen ? ' disabled' : '') + '>'
                                + (chosen ? '已选入' : '选入来源') + '</button>';
                        }
                    }
                    return '<tr><td class="mono">' + esc(item.path) + '</td>'
                        + '<td>' + (isDir ? '目录' : '文件') + '</td>'
                        + '<td>-r' + esc(item.revision || 0) + '</td>'
                        + '<td>' + esc(item.author || '-') + '</td>'
                        + '<td>' + esc(time(item.commitTime)) + '</td>'
                        + '<td>' + (actions || '-') + '</td></tr>';
                }).join('');
                body = '<div class="pj-table-wrap"><table class="table pj-table">'
                    + '<thead><tr><th>路径</th><th>类型</th><th>修订</th><th>最后提交人</th>'
                    + '<th>最后提交时间</th><th style="width:200px">操作</th></tr></thead>'
                    + '<tbody>' + rows + '</tbody></table></div>';
            }
            const pages = Math.max(1, Math.ceil(local.total / local.size));
            const pager = '<div class="ob-pager pj-pager">'
                + '<button type="button" class="btn ob-btn" data-svn-page="-1"'
                + (local.page <= 0 ? ' disabled' : '') + '>上一页</button>'
                + '<span class="hint">第 ' + (local.page + 1) + ' / ' + pages + ' 页 · 共 ' + local.total + ' 项</span>'
                + '<button type="button" class="btn ob-btn" data-svn-page="1"'
                + (local.page + 1 >= pages ? ' disabled' : '') + '>下一页</button></div>';
            host.innerHTML = '<div class="pj-svn-toolbar">'
                + '<div class="pj-svn-crumbs">' + crumbs.join('') + '</div>'
                + '<div class="pj-svn-quick">'
                + '<button type="button" class="btn ob-btn" data-svn-go="/trunk">/trunk</button>'
                + '<button type="button" class="btn ob-btn" data-svn-go="/branches">/branches</button>'
                + '<button type="button" class="btn ob-btn" data-svn-go="/tags">/tags</button>'
                + '<select id="pjSvnSort" class="form-select">'
                + '<option value="name:asc"' + (local.sort === 'name' && local.order === 'asc' ? ' selected' : '') + '>名称升序</option>'
                + '<option value="name:desc"' + (local.sort === 'name' && local.order === 'desc' ? ' selected' : '') + '>名称降序</option>'
                + '<option value="time:desc"' + (local.sort === 'time' && local.order === 'desc' ? ' selected' : '') + '>最后提交时间新→旧</option>'
                + '<option value="time:asc"' + (local.sort === 'time' && local.order === 'asc' ? ' selected' : '') + '>最后提交时间旧→新</option>'
                + '</select></div></div>'
                + '<div class="hint">基准路径：<span class="mono">' + esc(project.baseBranch || '/trunk')
                + '</span> · 已选来源路径 ' + state.selected.size + '/20（仅目录可选，自动目标目录与基准路径不可选）</div>'
                + body + pager;
            Array.prototype.forEach.call(host.querySelectorAll('[data-svn-go]'), function (btn) {
                btn.addEventListener('click', function () {
                    local.path = btn.getAttribute('data-svn-go') || '/';
                    local.page = 0;
                    load();
                });
            });
            Array.prototype.forEach.call(host.querySelectorAll('[data-svn-pick]'), function (btn) {
                btn.addEventListener('click', function () {
                    tryPick(btn.getAttribute('data-svn-pick'));
                });
            });
            Array.prototype.forEach.call(host.querySelectorAll('[data-svn-page]'), function (btn) {
                btn.addEventListener('click', function () {
                    const dir = Number(btn.getAttribute('data-svn-page'));
                    const next = local.page + dir;
                    if (next < 0 || next >= Math.max(1, Math.ceil(local.total / local.size))) {
                        return;
                    }
                    local.page = next;
                    load();
                });
            });
            const sortSelect = host.querySelector('#pjSvnSort');
            if (sortSelect) {
                sortSelect.addEventListener('change', function () {
                    const parts = sortSelect.value.split(':');
                    local.sort = parts[0];
                    local.order = parts[1];
                    local.page = 0;
                    load();
                });
            }
        }

        async function load() {
            local.loading = true;
            local.error = '';
            render();
            try {
                const data = await OB.api('/api/projects/' + project.id + '/svn-paths?path='
                    + encodeURIComponent(local.path || '/') + '&page=' + local.page
                    + '&size=' + local.size + '&sort=' + encodeURIComponent(local.sort)
                    + '&order=' + encodeURIComponent(local.order));
                local.items = data.items || [];
                local.total = data.total || 0;
                local.page = data.page || 0;
            } catch (e) {
                local.items = [];
                local.total = 0;
                local.error = e.message || 'SVN 路径加载失败';
            } finally {
                local.loading = false;
                render();
            }
        }

        load();
    }

    // -------------------------------------------------------------- 初始化

    function bindEvents() {
        el('pjNewTop').addEventListener('click', function () { nav('projects/new'); });
        el('pjRefreshList').addEventListener('click', function () { loadProjects(); });
        el('pjRecycle').addEventListener('click', function () { nav('recycle'); });
        el('pjSearch').addEventListener('input', function () {
            clearTimeout(state.searchTimer);
            state.searchTimer = setTimeout(function () {
                state.listKeyword = el('pjSearch').value.trim();
                state.listPage = 0;
                loadProjects(0);
            }, 250);
        });
        el('pjSteps').addEventListener('click', function () {
            if (state.project) {
                OB.go('steps.html#/steps/' + state.project.id);
            }
        });
        el('pjViewLogs').addEventListener('click', function () {
            if (state.project) {
                nav('projects/' + state.project.id + '/logs');
            }
        });
        el('pjCopyBranch').addEventListener('click', function () {
            OB.copyText(el('pjAutoBranch').textContent || '');
        });
        el('pjDelete').addEventListener('click', deleteProject);
        el('pjEdit').addEventListener('click', function () {
            if (state.project && !state.busy) {
                nav('projects/' + state.project.id + '/edit');
            }
        });
        el('pjToggle').addEventListener('click', toggleProject);
        el('pjMore').addEventListener('click', showMoreMenu);
        el('pjTransfer').addEventListener('click', async function () {
            const project = state.project;
            if (!project || !OB.isSuperAdmin()) {
                return;
            }
            const id = project.id;
            await OB.openOwnershipTransfer('PROJECT', id, project.ownerName, async function () {
                await loadProjects();
                await selectProject(id);
            }, project.ownerId);
        });
        el('pjConflictHelp').addEventListener('click', showConflictHelp);
        el('pjParamsToggle').addEventListener('click', toggleParamsPanel);
        el('pjParamsClear').addEventListener('click', function () {
            el('pjTriggerParams').value = '';
            setParamsError('');
            el('pjTriggerParams').focus();
        });
        el('pjTriggerParams').addEventListener('input', function () {
            if (el('pjParamsError').textContent) {
                setParamsError('');
            }
        });
        el('pjDeploy').addEventListener('click', submitTask);
        el('pjRefreshBranches').addEventListener('click', function () {
            loadBranches(state.branchPage, true);
            if (state.project) {
                loadAvailability(state.project.id);
            }
        });
        el('pjSvnBrowse').addEventListener('click', openSvnBrowser);
        el('pjProgressCard').addEventListener('click', function () {
            if (state.currentTaskId) {
                nav('logs/' + state.currentTaskId);
            }
        });
        el('pjProgressCard').addEventListener('keydown', function (event) {
            if ((event.key === 'Enter' || event.key === ' ') && state.currentTaskId) {
                event.preventDefault();
                nav('logs/' + state.currentTaskId);
            }
        });

        el('pjValidate').addEventListener('click', validateRepo);
        el('pjFRepoType').addEventListener('change', function () {
            const type = el('pjFRepoType').value;
            const previousType = el('pjFBase').getAttribute('data-last-type') || '';
            if (type === 'SVN') {
                if (!el('pjFBase').value.trim() || el('pjFBase').value.trim() === 'master') {
                    el('pjFBase').value = '/trunk';
                }
                el('pjValidateMsg').textContent = 'SVN 凭证可选：USERNAME_PASSWORD（svn://、http(s)://）或 SSH_KEY（svn+ssh://）；TOKEN 不适用；基准路径默认 /trunk';
            } else if (type === 'GIT_SSH') {
                el('pjValidateMsg').textContent = 'Git SSH 需绑定 SSH_KEY 凭证，地址为 ssh:// 或 user@host:path';
            } else if (type === 'GIT_HTTP') {
                el('pjValidateMsg').textContent = 'Git HTTP 凭证可选：TOKEN（用户名默认 oauth2）/ USERNAME_PASSWORD';
            } else {
                el('pjValidateMsg').textContent = '';
            }
            if (previousType === 'SVN' && type !== 'SVN' && el('pjFBase').value.trim() === '/trunk') {
                el('pjFBase').value = 'master';
            }
            el('pjFBase').setAttribute('data-last-type', type);
            applyFormState();
        });
        el('pjFormSubmit').addEventListener('click', submitForm);
        el('pjFormCancel').addEventListener('click', function () {
            // 编辑取消回到原项目详情；新建取消回列表
            if (state.formMode === 'edit' && state.formId) {
                nav('projects/' + state.formId, false);
            } else {
                nav('projects', false);
            }
        });

        el('pjRecycleBack').addEventListener('click', function () { nav('projects', false); });
        el('pjLogsBack').addEventListener('click', function () {
            nav(state.logsProjectId ? 'projects/' + state.logsProjectId : 'projects', false);
        });
        el('pjLogCopyUrl').addEventListener('click', function () {
            // 保留 step/from=task 等查询参数，复制后可直接还原当前日志视图
            OB.copyUrl(location.hash || ('#/logs/' + state.logTask.id));
        });
        el('pjLogBack').addEventListener('click', function () {
            if (state.logFromTask && state.logTask && state.logTask.id) {
                OB.go('tasks.html#/task/' + state.logTask.id);
                return;
            }
            const projectId = state.logTask.projectId;
            nav(projectId ? 'projects/' + projectId + '/logs' : 'projects', false);
        });
        el('pjLogRefresh').addEventListener('click', function () {
            if (state.logTask) {
                loadLogLines(state.logTask.id, null, false);
            }
        });
    }

    async function init() {
        try {
            await OB.requireLogin();
        } catch (e) {
            return;
        }
        OB.bindSidebar();
        OB.renderBreadcrumb();
        bindEvents();
        window.addEventListener('hashchange', route);
        window.addEventListener('popstate', route);
        OB.ensureRoute('projects');
        route();
    }

    init();
})();
