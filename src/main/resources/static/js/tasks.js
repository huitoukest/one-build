(function () {
    'use strict';

    const terminal = ['MERGED', 'SUCCESS', 'FAILED', 'TIMEOUT', 'CONFLICT', 'CANCELLED', 'INTERRUPTED'];
    const RUNNING_STATUSES = ['QUEUED', 'PENDING', 'INITIALIZING', 'MERGING', 'PUSHING', 'MERGED',
        'PREPARING', 'EXECUTING', 'VERIFYING'];
    const FAILED_STATUSES = ['FAILED', 'TIMEOUT', 'CONFLICT', 'INTERRUPTED'];
    const TRIGGER_SOURCE_LABELS = {
        MANUAL: '手动',
        WEBHOOK: 'Webhook',
        CRON: '定时（Cron）',
        OPEN_API: '开放 API',
        SVN_POLL: 'SVN 修订轮询'
    };

    function isSvnTask(task) {
        return !!task && task.projectRepoType === 'SVN';
    }

    function svnUrlFor(repoUrl, path) {
        const base = String(repoUrl || '').replace(/\/+$/, '');
        const p = String(path || '').trim();
        if (!p || p === '/') {
            return base;
        }
        return base + (p.startsWith('/') ? p : '/' + p);
    }

    function shortenPaths(value) {
        const text = String(value || '');
        return text.length > 120 ? text.slice(0, 120) + '…' : text;
    }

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

    /** 状态徽标：QUEUED 归入运行中筛选，但徽标显示「排队中」。 */
    function statusBadge(status) {
        return OB.badge(status === 'QUEUED' ? 'QUEUED' : resultGroup(status));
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

    const CATEGORY_LABELS = {1: '预处理', 2: '自动处理', 3: '自定义步骤', 4: '结束前步骤'};
    const CATEGORY_CLASS = {1: 'pre', 2: 'auto', 3: 'custom', 4: 'post'};
    const BUILTIN_LABELS = {
        AUTO_CHECK_OR_PULL: 'AUTO1', AUTO_MERGE_LOCAL: 'AUTO2', AUTO_PUSH_REMOTE: 'AUTO3'
    };

    function categoryBadge(step) {
        const label = CATEGORY_LABELS[step.stepCategory] || ('类别 ' + (step.stepCategory || '-'));
        const cls = CATEGORY_CLASS[step.stepCategory] || 'custom';
        return '<span class="tk-cat-badge cat-' + cls + '">' + esc(label) + '</span>';
    }

    function builtinTag(step) {
        if (!step.builtinKey) {
            return '';
        }
        return '<span class="tk-builtin-tag">' + esc(BUILTIN_LABELS[step.builtinKey] || '内置') + '</span>';
    }

    function isVerifyStep(step) {
        return !!step && (step.mode === 'VERIFY_HTTP' || step.verify === true
            || (typeof step.verify === 'object' && step.verify !== null));
    }

    function verifyTag(step) {
        return isVerifyStep(step) ? '<span class="tk-verify-tag">验证</span>' : '';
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
        el('tkTaskBody').innerHTML = OB.tableLoading(7, '正在加载任务列表…');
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
                const conflictBranch = conflictBranchOf(task);
                return '<tr data-id="' + esc(task.id) + '">'
                    + '<td class="tk-id">#' + esc(task.id) + '</td>'
                    + '<td>' + esc(projectName) + '</td>'
                    + '<td>' + esc(task.environmentName || '—') + '</td>'
                    + '<td>' + statusBadge(task.status)
                    + (conflictBranch
                        ? '<div class="tk-conflict-branch">冲突' + (isSvnTask(task) ? '来源路径' : '分支')
                            + '：' + esc(conflictBranch) + '</div>'
                        : '')
                    + '</td>'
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
        el('tkDetailTitle').textContent = '任务运行详情 #' + id;
        el('tkDetailBadge').innerHTML = '';
        el('tkSummary').innerHTML = OB.loading('正在加载任务详情…');
        el('tkSteps').innerHTML = OB.loading('正在加载步骤时间线…');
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

    /** 任务详情触发来源摘要（普通字符串，由 renderDetail 统一 esc 转义）。 */
    function triggerSourceText(task) {
        const source = String(task.triggerSource || '').toUpperCase();
        if (!source) {
            return '';
        }
        const label = TRIGGER_SOURCE_LABELS[source] || source;
        const parts = [label + '（' + source + '）'];
        if (task.triggerRuleName || task.triggerRuleId !== null && task.triggerRuleId !== undefined) {
            parts.push('规则 ' + (task.triggerRuleName || '#' + task.triggerRuleId));
        }
        if (task.triggerEventType) {
            parts.push('事件 ' + task.triggerEventType);
        }
        if (task.triggerRevision !== null && task.triggerRevision !== undefined) {
            parts.push('修订 r' + task.triggerRevision);
        }
        if (task.triggerBranch) {
            parts.push((isSvnTask(task) ? '路径 ' : '分支 ') + task.triggerBranch);
        }
        if (task.triggerTag) { parts.push('Tag ' + task.triggerTag); }
        if (task.triggerCommitSha) { parts.push('commit ' + task.triggerCommitSha); }
        if (task.triggerMrId) { parts.push('MR ' + task.triggerMrId); }
        if (task.triggerActor) { parts.push('触发者 ' + task.triggerActor); }
        if (task.triggerChangedPaths) { parts.push('变更路径 ' + shortenPaths(task.triggerChangedPaths)); }
        return parts.join(' · ');
    }

    function renderDetail(task, steps) {
        el('tkDetailTitle').textContent = '任务运行详情 #' + task.id;
        el('tkDetailBadge').innerHTML = statusBadge(task.status)
            + (task.forceCancelled ? '<span class="ob-badge bad">强制取消</span>' : '');
        const conflictBranch = conflictBranchOf(task);
        const svn = isSvnTask(task);
        const noun = svn ? '路径' : '分支';
        const done = (task.stepCurrent === null || task.stepCurrent === undefined)
            ? steps.filter(function (s) { return s.status === 'SUCCESS'; }).length : task.stepCurrent;
        const total = (task.stepTotal === null || task.stepTotal === undefined) ? steps.length : task.stepTotal;
        const failed = (task.failedStepIndex === null || task.failedStepIndex === undefined)
            ? '-' : task.failedStepIndex;
        const rows = [
            ['项目', state.projects[task.projectId] || ('#' + task.projectId)],
            ['类型', task.taskType || '-'],
            ['环境', task.environmentName || '—'],
            ['目标' + noun, task.autoBranch || '-'],
            ['基准' + noun, task.baseBranch || '-'],
            ['来源' + noun, task.sourceBranches || '-']
        ];
        if (svn && (task.baseRevision !== null && task.baseRevision !== undefined
            || task.targetRevision !== null && task.targetRevision !== undefined)) {
            rows.push(['基准/目标修订', 'r' + (task.baseRevision !== null && task.baseRevision !== undefined
                ? task.baseRevision : '-') + ' → r' + (task.targetRevision !== null
                && task.targetRevision !== undefined ? task.targetRevision : '-')]);
        }
        const triggerText = triggerSourceText(task);
        if (triggerText) {
            rows.push(['触发来源', triggerText]);
        }
        if (task.triggerParams) {
            rows.push(['触发参数', task.triggerParams]);
        }
        if (task.status === 'QUEUED' && task.queuePosition !== null
            && task.queuePosition !== undefined) {
            rows.push(['排队位置', '第 ' + task.queuePosition + ' 位']);
        }
        rows.push(
            ['步骤进度', done + '/' + total + '（失败步骤 ' + failed
                + ' · 失败阶段 ' + (task.failedStage || '-') + '）']
        );
        if (task.forceCancelled) {
            rows.push(['强制取消', '是']);
        }
        if (task.lastVerifyStatus || task.lastVerifyMessage || task.verifyAttempts !== null
            && task.verifyAttempts !== undefined) {
            rows.push(['验证结果', (task.lastVerifyStatus || '-')
                + (task.verifyAttempts !== null && task.verifyAttempts !== undefined
                    ? ' · 尝试 ' + task.verifyAttempts + ' 次' : '')
                + (task.lastVerifyMessage ? ' · ' + task.lastVerifyMessage : '')]);
        }
        if (task.status === 'CONFLICT' || conflictBranch) {
            if (svn) {
                rows.push(['冲突来源路径', conflictBranch || '-']);
            } else {
                rows.push(['冲突分支', conflictBranch || '-']);
            }
        }
        if (svn && task.conflictFiles) {
            rows.push(['冲突文件', task.conflictFiles]);
        }
        if (task.errorMsg) {
            rows.push(['错误信息', task.errorMsg]);
        }
        rows.push(
            ['操作人', task.createdByName || '系统'],
            ['开始', OB.fmtTime(task.startedAt)],
            ['结束', OB.fmtTime(task.finishedAt)],
            ['耗时', duration(task)]
        );
        el('tkSummary').innerHTML = rows.map(function (row) {
            const html = row[1] && row[1].html ? row[1].html : esc(String(row[1]));
            return '<div class="tk-kv-item"><span class="tk-k">' + esc(row[0]) + '</span>'
                + '<span class="tk-v">' + html + '</span></div>';
        }).join('');

        // 响应式步骤方框网格：按统一 0 基 stepIndex 从左到右、从上到下排列
        const sortedSteps = steps.slice().sort(function (a, b) {
            return a.stepIndex - b.stepIndex;
        });
        let conflictBanner = '';
        if (task.status === 'CONFLICT') {
            if (svn) {
                const target = task.autoBranch || '<目标路径>';
                const source = conflictBranch || '<冲突来源路径>';
                const commands = [
                    'svn checkout ' + svnUrlFor(task.projectRepoUrl, target) + ' svn-work',
                    'cd svn-work',
                    'svn merge --accept postpone ' + svnUrlFor(task.projectRepoUrl, source),
                    '# 手动解决冲突后',
                    'svn resolve --accept working <冲突文件>',
                    'svn commit -m "resolve merge conflict for ' + target + '"'
                ].join('\n');
                conflictBanner = '<div class="tk-conflict-banner">合并冲突：冲突来源路径 <b>'
                    + esc(source) + '</b>；目标路径 <span class="mono">'
                    + esc(task.autoBranch || '-') + '</span> 保留冲突前已提交前缀，'
                    + '已回退未提交合并，不提交冲突内容/冲突标记；解决冲突并提交后请在项目页重试'
                    + '<details class="tk-svn-cmds"><summary>SVN 处理命令</summary><pre>'
                    + esc(commands) + '</pre></details></div>';
            } else {
                conflictBanner = '<div class="tk-conflict-banner">合并冲突：冲突分支 <b>'
                    + esc(conflictBranch || '-') + '</b>；目标分支 <span class="mono">'
                    + esc(task.autoBranch || '-') + '</span> 已在本地与远端保留冲突分支之前已合入的版本，'
                    + '停在合并该分支之前</div>';
            }
        }
        const gridHtml = '<div class="tk-step-grid">' + sortedSteps.map(function (step) {
            const status = String(step.status || '');
            let cls = 'tk-step-card';
            if (status === 'FAILED' || status === 'TIMEOUT') {
                cls += ' tk-step-failed';
            } else if (status === 'SKIPPED') {
                cls += ' tk-step-skipped';
            }
            if (task.failedStepIndex === step.stepIndex
                && (status === 'FAILED' || status === 'TIMEOUT')) {
                cls += ' tk-step-current-failed';
            }
            const summary = stepSummary(step);
            return '<div class="' + cls + '">'
                + '<div class="tk-step-card-head">'
                + '<span class="tk-step-idx">#' + esc(step.stepIndex) + '</span>'
                + '<div class="tk-step-tags">' + categoryBadge(step) + builtinTag(step)
                + verifyTag(step) + '</div></div>'
                + '<div class="tk-step-name" title="' + esc(step.name || '') + '">'
                + esc(step.name || ('步骤 ' + step.stepIndex)) + '</div>'
                + '<div class="tk-step-status">' + stepBadge(status)
                + '<span class="tk-step-duration">' + esc(duration(step)) + '</span></div>'
                + (summary ? '<div class="tk-step-summary" title="' + esc(summary) + '">'
                    + esc(summary) + '</div>' : '')
                + '<button type="button" class="tk-log-btn" data-log="'
                + esc(step.stepIndex) + '">查看日志</button>'
                + '</div>';
        }).join('') + '</div>';
        el('tkSteps').innerHTML = conflictBanner
            + '<div class="hint tk-progress-line">步骤 ' + done + '/' + total
            + ' · 失败步骤序号 ' + failed
            + ' · 失败阶段 ' + esc(task.failedStage || '-') + '</div>'
            + gridHtml;
        Array.prototype.forEach.call(el('tkSteps').querySelectorAll('button[data-log]'), function (button) {
            button.addEventListener('click', function () {
                openLogDetail(task.id, button.getAttribute('data-log'));
            });
        });

        const isTerminal = terminal.indexOf(task.status) >= 0;
        const admin = OB.isAdmin();
        const currentUser = OB.user || {};
        const canCancel = admin
            || (!!currentUser.username && currentUser.username === task.createdByName);
        el('tkCancelBtn').disabled = isTerminal || !canCancel;
        el('tkCancelBtn').style.display = canCancel ? '' : 'none';
        el('tkForceCancelBtn').style.display = admin && !isTerminal ? '' : 'none';
        el('tkCancelHint').textContent = isTerminal ? '任务已结束，不可取消'
            : (!canCancel ? '仅任务发起人或管理员可取消'
                : (task.status === 'QUEUED' ? '排队中任务可取消，取消后将从队列移除'
                    : '取消将终止当前本地进程'));
    }

    /** 查看日志跳日志详情页，并带统一 0 基 stepIndex 定位。 */
    function openLogDetail(taskId, step) {
        const params = new URLSearchParams();
        // 空值表示全部日志；数字为统一 0 基 stepIndex 过滤参数（无 -1 约定）。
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

    function forceCancelTask() {
        const task = state.current;
        if (!task || !OB.isAdmin()) {
            return;
        }
        const body = '<div class="tk-danger-box">高风险操作，二次确认：'
            + '立即终止任务当前进程（含子进程），任务将置为「已取消」并标记「强制取消」，'
            + '同时立即释放项目锁；已执行的步骤不会回滚。</div>'
            + '<div class="tk-modal-kv">项目：' + esc(state.projects[task.projectId]
                || ('#' + task.projectId)) + ' · 状态：' + esc(task.status || '-')
            + ' · 当前：' + esc(task.stepCurrent === null || task.stepCurrent === undefined
                ? '-' : task.stepCurrent) + '/' + esc(task.stepTotal === null
                || task.stepTotal === undefined ? '-' : task.stepTotal) + '</div>'
            + '<label class="tk-reason-field"><span class="form-label required">强制取消原因（1-500 字）</span>'
            + '<textarea data-field="reason" class="form-control" maxlength="500"'
            + ' placeholder="请输入强制取消原因"></textarea></label>'
            + '<label class="tk-confirm-check"><input type="checkbox" data-field="confirm">'
            + ' 我已了解风险，确认执行强制取消</label>'
            + '<div class="tk-modal-err" data-role="error"></div>';
        const box = OB.modal({
            title: '强制取消任务 #' + task.id,
            body: body,
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认强制取消', kind: 'danger',
                    onClick: async function () {
                        const reasonEl = box.element.querySelector('[data-field="reason"]');
                        const confirmEl = box.element.querySelector('[data-field="confirm"]');
                        const err = box.element.querySelector('[data-role="error"]');
                        const reason = reasonEl ? reasonEl.value.trim() : '';
                        if (!reason || reason.length > 500) {
                            const message = '请输入 1-500 字的强制取消原因';
                            if (err) { err.textContent = message; }
                            OB.toast(message, true);
                            return;
                        }
                        if (!confirmEl || !confirmEl.checked) {
                            const message = '请勾选风险确认';
                            if (err) { err.textContent = message; }
                            OB.toast(message, true);
                            return;
                        }
                        try {
                            await OB.api('/api/tasks/' + task.id + '/force-cancel', {
                                method: 'POST', body: JSON.stringify({ reason: reason })
                            });
                            box.close();
                            OB.toast('已强制取消任务');
                            await refreshTask(task.id);
                        } catch (e) {
                            if (err) { err.textContent = e.message; }
                            OB.toast(e.message, true);
                        }
                    }
                }
            ]
        });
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
        el('tkForceCancelBtn').addEventListener('click', forceCancelTask);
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
