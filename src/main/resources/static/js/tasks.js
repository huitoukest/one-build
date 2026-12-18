(function () {
    'use strict';

    const terminal = ['MERGED', 'SUCCESS', 'FAILED', 'TIMEOUT', 'CONFLICT', 'CANCELLED', 'INTERRUPTED'];
    const RUNNING_STATUSES = ['PENDING', 'INITIALIZING', 'MERGING', 'PUSHING', 'MERGED',
        'PREPARING', 'EXECUTING', 'VERIFYING'];
    const FAILED_STATUSES = ['FAILED', 'TIMEOUT', 'CONFLICT', 'INTERRUPTED'];

    const state = {
        page: 0,
        size: 20,
        total: 0,
        projectId: null,
        result: '',
        type: '',
        keyword: '',
        current: null,
        pollTimer: null,
        liveTimer: null,
        projects: {},
        live: { taskId: null, afterId: null, lines: [] }
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    // status → result 分组（与 TaskService.RESULT_GROUPS 一致）
    function resultGroup(status) {
        const value = String(status || '');
        if (RUNNING_STATUSES.indexOf(value) >= 0) {
            return 'RUNNING';
        }
        if (value === 'SUCCESS') {
            return 'SUCCESS';
        }
        if (FAILED_STATUSES.indexOf(value) >= 0) {
            return 'FAILED';
        }
        if (value === 'CANCELLED') {
            return 'CANCELLED';
        }
        return value;
    }

    function duration(task) {
        if (!task || !task.startedAt) {
            return '-';
        }
        return OB.fmtDuration(task.startedAt, task.finishedAt);
    }

    function stepBadge(status) {
        const map = {
            PENDING: ['待执行', ''],
            RUNNING: ['进行中', 'info'],
            SUCCESS: ['成功', 'ok'],
            FAILED: ['失败', 'bad'],
            SKIPPED: ['已跳过', 'off'],
            CANCELLED: ['已取消', 'off'],
            TIMEOUT: ['超时', 'warn']
        };
        const key = String(status || '');
        const item = map[key] || [key || '-', ''];
        return '<span class="ob-badge ' + item[1] + '">' + esc(item[0]) + '</span>';
    }

    function mergeCardStatus(task) {
        if (task.status === 'INITIALIZING') {
            return 'PENDING';
        }
        if (task.failedStage === 'INIT') {
            return 'SKIPPED';
        }
        if (['PENDING', 'MERGING', 'PUSHING'].indexOf(task.status) >= 0) {
            return 'RUNNING';
        }
        if (task.status === 'CONFLICT' || task.failedStage === 'MERGE') {
            return 'FAILED';
        }
        if (task.status === 'CANCELLED') {
            return 'CANCELLED';
        }
        return 'SUCCESS';
    }

    function showView(id) {
        Array.prototype.forEach.call(document.querySelectorAll('.tk-view'), function (section) {
            section.style.display = section.id === id ? '' : 'none';
        });
    }

    function syncChips() {
        Array.prototype.forEach.call(el('tkResultChips').querySelectorAll('[data-result]'), function (button) {
            button.classList.toggle('active', (button.getAttribute('data-result') || '') === state.result);
        });
        Array.prototype.forEach.call(el('tkTypeChips').querySelectorAll('[data-type]'), function (button) {
            button.classList.toggle('active', (button.getAttribute('data-type') || '') === state.type);
        });
    }

    function currentQuery() {
        const params = new URLSearchParams();
        if (state.projectId !== null && state.projectId !== undefined && state.projectId !== '') {
            params.set('projectId', String(state.projectId));
        }
        if (state.result) {
            params.set('result', state.result);
        }
        if (state.keyword) {
            params.set('keyword', state.keyword);
        }
        if (state.type) {
            params.set('type', state.type);
        }
        params.set('page', String(state.page));
        return params.toString();
    }

    async function loadTasks(page, updateHash) {
        const target = Number(page);
        state.page = Number.isFinite(target) && target > 0 ? target : 0;
        let url = '/api/tasks?page=' + state.page + '&size=' + state.size;
        if (state.projectId) {
            url += '&projectId=' + encodeURIComponent(state.projectId);
        }
        if (state.result) {
            url += '&result=' + encodeURIComponent(state.result);
        }
        if (state.keyword) {
            url += '&keyword=' + encodeURIComponent(state.keyword);
        }
        if (state.type) {
            url += '&type=' + encodeURIComponent(state.type);
        }
        try {
            const result = await OB.api(url);
            state.page = result.page;
            state.total = result.total;
            renderTasks(result.items || []);
            if (updateHash !== false) {
                OB.setRoute('tasks?' + currentQuery());
            }
        } catch (e) {
            el('tkTaskBody').innerHTML = '<tr><td colspan="7" class="hint error">加载失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    function renderTasks(items) {
        const body = el('tkTaskBody');
        if (!items.length) {
            body.innerHTML = '<tr><td colspan="7" class="hint">暂无任务</td></tr>';
        } else {
            body.innerHTML = items.map(function (task) {
                const projectName = state.projects[task.projectId] || ('#' + task.projectId);
                return '<tr data-id="' + esc(task.id) + '">'
                    + '<td class="tk-id">#' + esc(task.id) + '</td>'
                    + '<td>' + esc(projectName) + '</td>'
                    + '<td>' + esc(task.environmentName || '—') + '</td>'
                    + '<td>' + OB.badge(resultGroup(task.status)) + '</td>'
                    + '<td>' + esc(duration(task)) + '</td>'
                    + '<td>' + esc(OB.fmtTime(task.createdAt)) + '</td>'
                    + '<td class="tk-row-actions"><button type="button" data-open="'
                    + esc(task.id) + '">详情</button></td></tr>';
            }).join('');
            Array.prototype.forEach.call(body.querySelectorAll('button[data-open]'), function (button) {
                button.addEventListener('click', function () {
                    openTask(Number(button.getAttribute('data-open')), true);
                });
            });
        }
        OB.pager(el('tkPager'), {
            page: state.page + 1,
            total: state.total,
            size: state.size,
            onChange: function (page) {
                loadTasks(page - 1);
            }
        });
    }

    async function openTask(id, updateHash) {
        if (updateHash) {
            OB.setRoute('task/' + id, true);
        }
        stopPoll();
        showView('tkDetailView');
        state.live = { taskId: id, afterId: null, lines: [] };
        el('tkLiveLog').innerHTML = '';
        el('tkLiveBox').style.display = 'none';
        await refreshTask(id);
        el('tkDetailView').scrollIntoView({ behavior: 'smooth', block: 'start' });
    }

    async function closeDetail() {
        stopPoll();
        showView('tkListView');
        await loadTasks(state.page, false);
        OB.setRoute('tasks?' + currentQuery(), true);
    }

    async function refreshTask(id) {
        try {
            const detail = await OB.api('/api/tasks/' + id);
            state.current = detail.task;
            renderDetail(detail.task, detail.steps || []);
            if (terminal.indexOf(detail.task.status) < 0) {
                state.pollTimer = setTimeout(function () {
                    refreshTask(id);
                }, 1500);
                startLiveLog(id);
            } else {
                stopLiveLog();
                el('tkLiveBox').style.display = 'none';
            }
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    function renderDetail(task, steps) {
        el('tkDetailTitle').textContent = '任务运行详情 #' + task.id;
        el('tkDetailBadge').innerHTML = OB.badge(resultGroup(task.status));
        const rows = [
            ['项目', state.projects[task.projectId] || ('#' + task.projectId)],
            ['类型', task.taskType || '-'],
            ['环境', task.environmentName || '—'],
            ['目标分支', task.autoBranch || '-'],
            ['来源分支', task.sourceBranches || '-'],
            ['操作人', task.createdByName || '系统'],
            ['开始', OB.fmtTime(task.startedAt)],
            ['结束', OB.fmtTime(task.finishedAt)],
            ['耗时', duration(task)]
        ];
        el('tkSummary').innerHTML = rows.map(function (row) {
            return '<div class="tk-kv-item"><span class="tk-k">' + esc(row[0]) + '</span>'
                + '<span class="tk-v">' + esc(String(row[1])) + '</span></div>';
        }).join('');

        const cards = [];
        const initStep = steps.find(function (step) {
            return Number(step.stepIndex) === -1;
        });
        if (initStep) {
            cards.push({
                name: '⓪ 初始化钩子',
                status: initStep.status,
                duration: duration(initStep),
                step: -1
            });
        }
        cards.push({
            name: '① 自动合并',
            status: mergeCardStatus(task),
            duration: duration({ startedAt: task.startedAt, finishedAt: task.mergeFinishedAt || task.finishedAt }),
            step: ''
        });
        steps.forEach(function (step) {
            const index = (step.stepIndex === null || step.stepIndex === undefined) ? -1 : Number(step.stepIndex);
            if (index < 0) {
                return;
            }
            cards.push({
                name: step.name || ('步骤 ' + step.stepIndex),
                status: step.status,
                duration: duration(step),
                step: index
            });
        });
        el('tkSteps').innerHTML = cards.map(function (card) {
            return '<div class="tk-step-card">'
                + '<div class="tk-step-head"><h4>' + esc(card.name) + '</h4>'
                + '<div class="tk-step-meta">' + stepBadge(card.status)
                + '<span class="hint">耗时：' + esc(card.duration) + '</span></div></div>'
                + '<button type="button" class="tk-log-btn" data-log="' + card.step + '">查看日志</button>'
                + '</div>';
        }).join('');
        Array.prototype.forEach.call(el('tkSteps').querySelectorAll('button[data-log]'), function (button) {
            button.addEventListener('click', function () {
                openLogDetail(task.id, button.getAttribute('data-log'));
            });
        });

        const isTerminal = terminal.indexOf(task.status) >= 0;
        el('tkCancelBtn').disabled = isTerminal;
        el('tkCancelHint').textContent = isTerminal ? '任务已结束，不可取消' : '取消将终止当前本地进程';
    }

    /** 原型 01.6 语义：查看日志跳 M3 日志详情页，并带步骤下标定位。 */
    function openLogDetail(taskId, step) {
        const params = new URLSearchParams();
        // 空值表示全部日志（自动合并卡）；数字（含 -1，INIT）作为 step 过滤参数。
        const raw = (step === null || step === undefined || step === '') ? null : Number(step);
        if (raw !== null && Number.isFinite(raw)) {
            params.set('step', String(raw));
        }
        // 标记来源，日志详情页可“返回任务”，而不是只能回项目日志列表。
        params.set('from', 'task');
        location.href = 'index.html#/logs/' + encodeURIComponent(taskId) + '?' + params.toString();
    }

    function startLiveLog(taskId) {
        if (state.liveTimer) {
            return;
        }
        el('tkLiveBox').style.display = '';
        state.liveTimer = setInterval(function () {
            pollLiveLog(taskId);
        }, 3000);
        pollLiveLog(taskId);
    }

    function stopLiveLog() {
        if (state.liveTimer) {
            clearInterval(state.liveTimer);
            state.liveTimer = null;
        }
    }

    async function pollLiveLog(taskId) {
        if (state.live.taskId !== taskId) {
            return;
        }
        let url = '/api/tasks/' + taskId + '/logs?limit=3000';
        if (state.live.afterId !== null && state.live.afterId !== undefined) {
            url += '&afterId=' + state.live.afterId;
        }
        try {
            const logs = await OB.api(url);
            (logs || []).forEach(function (line) {
                if (state.live.afterId !== null
                    && (line.id === null || line.id === undefined || line.id <= state.live.afterId)) {
                    return;
                }
                state.live.lines.push(OB.fmtTime(line.createdAt) + ' [' + (line.level || 'INFO') + '] '
                    + (line.content || ''));
                if (line.id !== null && line.id !== undefined) {
                    state.live.afterId = line.id;
                }
            });
            if (state.live.lines.length > 3000) {
                state.live.lines.splice(0, state.live.lines.length - 3000);
            }
            el('tkLiveLog').innerHTML = OB.logLines(state.live.lines);
        } catch (e) {
            // 运行中日志短暂不可用不打断任务详情轮询
        }
    }

    function stopPoll() {
        if (state.pollTimer) {
            clearTimeout(state.pollTimer);
            state.pollTimer = null;
        }
        stopLiveLog();
    }

    async function cancelTask() {
        if (!state.current) {
            return;
        }
        if (!(await OB.confirm('确认取消任务 #' + state.current.id + '？', '取消任务'))) {
            return;
        }
        try {
            await OB.api('/api/tasks/' + state.current.id + '/cancel', { method: 'POST' });
            OB.toast('已请求取消');
            await refreshTask(state.current.id);
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function route() {
        OB.renderBreadcrumb();
        const hash = OB.route() || 'tasks';
        const match = hash.match(/^task\/(\d+)/);
        if (match) {
            await openTask(Number(match[1]), false);
            return;
        }
        const index = hash.indexOf('?');
        const params = new URLSearchParams(index >= 0 ? hash.substring(index + 1) : '');
        const rawProject = params.get('projectId');
        state.projectId = rawProject || null;
        if (state.projectId && !/^\d+$/.test(String(state.projectId))) {
            const found = Object.keys(state.projects).find(function (key) {
                return state.projects[key] === state.projectId;
            });
            if (found) {
                state.projectId = found;
            } else {
                state.keyword = String(state.projectId);
                state.projectId = null;
            }
        }
        state.result = params.get('result') || '';
        state.type = params.get('type') || '';
        state.keyword = params.get('keyword') || state.keyword;
        el('tkSearch').value = state.keyword;
        syncChips();
        stopPoll();
        showView('tkListView');
        const page = Number(params.get('page') || 0);
        await loadTasks(Number.isFinite(page) ? page : 0, false);
    }

    function bindEvents() {
        el('tkSearch').addEventListener('keydown', function (event) {
            if (event.key === 'Enter') {
                state.keyword = el('tkSearch').value.trim();
                state.page = 0;
                loadTasks(0);
            }
        });
        Array.prototype.forEach.call(el('tkResultChips').querySelectorAll('[data-result]'), function (button) {
            button.addEventListener('click', function () {
                state.result = button.getAttribute('data-result') || '';
                state.page = 0;
                syncChips();
                loadTasks(0);
            });
        });
        Array.prototype.forEach.call(el('tkTypeChips').querySelectorAll('[data-type]'), function (button) {
            button.addEventListener('click', function () {
                state.type = button.getAttribute('data-type') || '';
                state.page = 0;
                syncChips();
                loadTasks(0);
            });
        });
        el('tkCancelBtn').addEventListener('click', cancelTask);
        el('tkCopyUrl').addEventListener('click', function () {
            if (state.current) {
                OB.copyUrl('#/task/' + state.current.id);
            }
        });
        el('tkBack').addEventListener('click', closeDetail);
        window.addEventListener('hashchange', route);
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
        OB.ensureRoute('tasks');
        try {
            const page = await OB.api('/api/projects?page=0&size=500');
            (page.items || []).forEach(function (project) {
                state.projects[project.id] = project.name;
            });
        } catch (e) {
            // 项目名映射失败时列表回退显示 #id
        }
        await route();
    }

    init();
})();
