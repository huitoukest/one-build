(function () {
    'use strict';

    const PAGE_SIZE = 20;
    const STATUS_CHIPS = [
        ['all', '全部'], ['none', '未执行'], ['success', '成功'], ['failed', '失败']
    ];
    // 统一步骤类别筛选（替代旧 SCRIPT/HTTP/JENKINS 类型筛选）
    const TYPE_CHIPS = [
        ['all', '全部', false], ['1', '预处理', false], ['2', '自动处理', false],
        ['3', '自定义步骤', false], ['4', '结束前步骤', false]
    ];
    const FAILED_STATUSES = ['FAILED', 'TIMEOUT', 'CONFLICT', 'INTERRUPTED'];
    const CATEGORY_LABELS = {1: '预处理', 2: '自动处理', 3: '自定义步骤', 4: '结束前步骤'};
    const CATEGORY_CLASS = {1: 'pre', 2: 'auto', 3: 'custom', 4: 'post'};
    const BUILTIN_LABELS = {
        AUTO_CHECK_OR_PULL: 'AUTO1', AUTO_MERGE_LOCAL: 'AUTO2', AUTO_PUSH_REMOTE: 'AUTO3'
    };

    function categoryLabel(row) {
        return row.categoryLabel || CATEGORY_LABELS[row.stepCategory] || ('类别 ' + row.stepCategory);
    }

    function categoryBadge(row) {
        const cls = CATEGORY_CLASS[row.stepCategory] || 'custom';
        return '<span class="cat-badge cat-' + cls + '">' + esc(categoryLabel(row)) + '</span>';
    }

    function builtinTag(row) {
        if (!row.builtinKey) {
            return '';
        }
        const label = BUILTIN_LABELS[row.builtinKey] || '内置';
        return '<span class="builtin-tag" title="' + esc(row.description || '系统内置自动步骤') + '">'
            + '内置 · ' + label + '</span>';
    }

    function isVerifyStep(row) {
        return !!row && (row.mode === 'VERIFY_HTTP' || !!(row.verify && row.verify.url));
    }

    function verifyTag(row) {
        return isVerifyStep(row) ? '<span class="verify-tag">验证</span>' : '';
    }

    function verifySummary(row) {
        const v = (row && row.verify) || {};
        const parts = [v.url || ''];
        if (v.expectedStatus !== null && v.expectedStatus !== undefined) {
            parts.push('期望 ' + v.expectedStatus);
        }
        if (v.expectedContent) {
            parts.push('包含「' + v.expectedContent + '」');
        }
        return parts.filter(Boolean).join(' · ');
    }

    function verifyHeaderLines(headers) {
        return (headers || []).map(function (h) {
            return '  ' + (h.key || '') + ': ' + (h.value || '') + (h.secret ? '（敏感）' : '');
        }).join('\n');
    }

    function verifyDescription(row) {
        const v = (row && row.verify) || {};
        return [
            '# ' + (row.name || '') + '（部署后验证）',
            'URL：' + (v.url || '-'),
            '请求方法：' + (v.method || 'GET'),
            '期望状态码：' + (v.expectedStatus === null || v.expectedStatus === undefined ? 200 : v.expectedStatus),
            '期望响应内容：' + (v.expectedContent || '（空，仅校验状态码）'),
            '开始前延迟：' + (v.delaySeconds === null || v.delaySeconds === undefined ? 0 : v.delaySeconds) + 's',
            '总超时：' + (v.timeoutSeconds === null || v.timeoutSeconds === undefined ? 60 : v.timeoutSeconds) + 's',
            '重试间隔：' + (v.intervalSeconds === null || v.intervalSeconds === undefined ? 2 : v.intervalSeconds) + 's',
            '单次请求超时：' + (v.requestTimeoutSeconds === null
                || v.requestTimeoutSeconds === undefined ? 5 : v.requestTimeoutSeconds) + 's',
            '自定义请求头：' + ((v.headers && v.headers.length) ? '\n' + verifyHeaderLines(v.headers) : '无')
        ].join('\n');
    }

    const state = {
        projects: [],
        environments: [],
        projectKeyword: '',
        projectId: null,
        envFilter: 'all',          // 'all' 或 environmentId
        statusFilter: 'all',
        typeFilter: 'all',
        configList: [],
        config: null,
        configId: null,
        rows: [],                  // 统一步骤视图行（含内置，附加 configId/environmentId/environmentName/_key）
        visibleRows: [],
        execMap: {},               // '${environmentId}:${stepIndex}' -> 最近任务步骤状态
        personalEnv: {},
        envDefault: {},
        envKey: '',
        detail: null,
        detailIndex: null,
        selectedKey: null,
        tree: { available: false, path: '', parent: null, root: '', entries: [] },
        page: 1
    };

    const $ = function (id) { return OB.el(id); };
    const esc = function (v) { return OB.escapeHtml(v); };

    /* ---------- 启动与路由 ---------- */

    async function init() {
        try {
            await OB.requireLogin();
        } catch (e) {
            return;
        }
        OB.bindSidebar();
        OB.renderBreadcrumb();
        bindStaticEvents();
        await loadBaseData();
        await route();
        window.addEventListener('hashchange', route);
    }

    async function loadBaseData() {
        try {
            const page = await OB.api('/api/projects?page=0&size=500');
            state.projects = page.items || [];
            state.environments = await OB.api('/api/environments') || [];
        } catch (e) {
            OB.toast(e.message, true);
            state.projects = [];
            state.environments = [];
        }
        renderProjectChips();
        renderEnvChips();
    }

    function resolveProject(value) {
        if (value === null || value === undefined || value === '') {
            return null;
        }
        const text = String(value);
        if (/^\d+$/.test(text)) {
            return Number(text);
        }
        const found = state.projects.find(function (p) {
            return p.name === text;
        });
        return found ? found.id : null;
    }

    function resolveEnv(value) {
        if (value === null || value === undefined || value === '') {
            return null;
        }
        const text = String(value);
        if (/^\d+$/.test(text)) {
            return Number(text);
        }
        const found = state.environments.find(function (e) {
            return e.envKey === text || e.name === text;
        });
        return found ? found.id : null;
    }

    function parseRoute(raw) {
        const qPos = raw.indexOf('?');
        const path = qPos >= 0 ? raw.slice(0, qPos) : raw;
        const parts = path.split('/').filter(function (p) { return p; });
        let projectId = parts[1] && /^\d+$/.test(parts[1]) ? Number(parts[1]) : null;
        if (projectId === null) {
            projectId = resolveProject(OB.query('projectId'));
        }
        let env = 'all';
        if (parts[2] && /^\d+$/.test(parts[2])) {
            env = Number(parts[2]);
        } else {
            env = resolveEnv(OB.query('env')) || 'all';
        }
        const stepIndex = parts[3] && /^\d+$/.test(parts[3]) ? Number(parts[3]) : null;
        return { projectId: projectId, env: env, stepIndex: stepIndex };
    }

    async function route() {
        OB.renderBreadcrumb();
        const raw = OB.route() || 'steps';
        OB.ensureRoute('steps');
        const parsed = parseRoute(raw);
        const projectChanged = state.projectId !== parsed.projectId;
        const envChanged = state.envFilter !== parsed.env;

        state.projectId = parsed.projectId;
        state.envFilter = parsed.env;
        state.detailIndex = parsed.stepIndex;

        if (projectChanged || envChanged) {
            state.page = 1;
            state.selectedKey = null;
            renderProjectChips();
            renderEnvChips();
        }

        if (!state.projectId) {
            clearSteps();
            showList();
            return;
        }
        if (projectChanged || envChanged || !state.rows.length) {
            await loadRows();
        }
        if (parsed.stepIndex !== null) {
            const row = state.rows.find(function (r) { return r.stepIndex === parsed.stepIndex; });
            if (row) {
                await showDetail(row);
                return;
            }
        }
        showList();
        renderRows();
    }

    function setRouteFor(projectId, env, stepIndex) {
        let path = 'steps/' + projectId;
        if (env !== null && env !== 'all') {
            path += '/' + env;
        }
        if (stepIndex !== null && stepIndex !== undefined) {
            path += '/' + stepIndex;
        }
        OB.setRoute(path, true);
        route();
    }

    /* ---------- 数据加载 ---------- */

    async function loadRows() {
        clearSteps();
        const stepBody = $('stepBody');
        if (stepBody) {
            stepBody.innerHTML = OB.tableLoading(9, '正在加载步骤…');
        }
        $('stepsPager').innerHTML = '';
        try {
            if (state.envFilter === 'all') {
                state.configList = await OB.api('/api/trigger-configs/list?projectId=' + state.projectId) || [];
                const collected = [];
                for (const cfg of state.configList) {
                    const data = await OB.api('/api/trigger-configs?projectId=' + state.projectId
                        + '&environmentId=' + cfg.environmentId);
                    (data.steps || []).forEach(function (step) {
                        collected.push(decorate(step, cfg.id, cfg.environmentId,
                            cfg.environmentName, cfg.environmentKey));
                    });
                }
                state.config = null;
                state.configId = null;
                state.rows = collected;
            } else {
                const data = await OB.api('/api/trigger-configs?projectId=' + state.projectId
                    + '&environmentId=' + state.envFilter);
                state.config = data.config || null;
                state.configId = state.config ? state.config.id : null;
                const env = state.environments.find(function (e) { return e.id === state.envFilter; });
                state.rows = (data.steps || []).map(function (step) {
                    return decorate(step, state.configId, state.envFilter,
                        env ? env.name : '', env ? env.envKey : '');
                });
                await loadEnvResolution();
            }
            // 与后端 (stepCategory, sortValue, id) 排序键一致；stepIndex 即统一 0 基序号
            state.rows.sort(function (a, b) {
                return (a.stepCategory || 3) - (b.stepCategory || 3)
                    || (a.sortValue || 0) - (b.sortValue || 0)
                    || a.stepIndex - b.stepIndex;
            });
            await loadExecStatus();
        } catch (e) {
            state.config = null;
            state.configId = null;
            state.rows = [];
            OB.toast(e.message, true);
        }
        renderConfigMsg();
    }

    function decorate(step, configId, environmentId, environmentName, envKey) {
        const row = Object.assign({}, step);
        row.configId = configId;
        row.environmentId = environmentId;
        row.environmentName = environmentName;
        row.envKey = envKey;
        row._key = configId + ':' + step.stepIndex;
        return row;
    }

    async function loadExecStatus() {
        state.execMap = {};
        const envIds = state.envFilter === 'all'
            ? Array.from(new Set(state.rows.map(function (r) { return r.environmentId; })))
            : [state.envFilter];
        for (const envId of envIds) {
            try {
                const page = await OB.api('/api/tasks?projectId=' + state.projectId
                    + '&environmentId=' + envId + '&size=1');
                const task = page.items && page.items[0];
                if (!task) {
                    continue;
                }
                const detail = await OB.api('/api/tasks/' + task.id);
                (detail.steps || []).forEach(function (s) {
                    // 任务步骤以 configStepIndex 对应配置步骤（统一 0 基序号）
                    const configIndex = s.configStepIndex === null || s.configStepIndex === undefined
                        ? s.stepIndex : s.configStepIndex;
                    state.execMap[envId + ':' + configIndex] = s.status;
                });
            } catch (e) {
                // 最近任务读取失败时按「未执行」处理
            }
        }
    }

    async function loadEnvResolution() {
        const env = state.environments.find(function (e) { return e.id === state.envFilter; });
        state.envKey = env ? (env.envKey || '') : '';
        state.envDefault = parseEnvText(env ? env.envJson : '');
        state.personalEnv = {};
        try {
            const data = await OB.api('/api/environments/' + state.envFilter + '/personal-env');
            state.personalEnv = (data && data.env) || {};
        } catch (e) {
            state.personalEnv = {};
        }
    }

    function parseEnvText(raw) {
        const result = {};
        if (!raw) {
            return result;
        }
        if (typeof raw === 'object') {
            return raw;
        }
        try {
            const parsed = JSON.parse(raw);
            if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                return parsed;
            }
        } catch (e) {
            // 非法 JSON 时按 KEY=VALUE 文本解析
        }
        String(raw).split(/[\n,]/).forEach(function (line) {
            const idx = line.indexOf('=');
            if (idx > 0) {
                result[line.slice(0, idx).trim()] = line.slice(idx + 1).trim();
            }
        });
        return result;
    }

    function keysText(map) {
        const keys = Object.keys(map || {});
        return keys.length ? keys.join(', ') : '（暂未配置）';
    }

    function clearSteps() {
        state.rows = [];
        state.visibleRows = [];
        state.execMap = {};
        state.detail = null;
        state.tree = { available: false, path: '', parent: null, root: '', entries: [] };
    }

    /* ---------- 筛选条渲染 ---------- */

    function renderProjectChips() {
        const box = $('projectChips');
        const current = $('currentProject');
        const keyword = (state.projectKeyword || '').trim().toLowerCase();
        const list = state.projects.filter(function (p) {
            return !keyword || String(p.name).toLowerCase().indexOf(keyword) >= 0;
        }).slice(0, 30);
        box.innerHTML = list.length
            ? list.map(function (p) {
                const active = p.id === state.projectId ? ' active' : '';
                const off = p.enabled === false ? '<span class="chip-sub">已禁用</span>' : '';
                return '<button type="button" class="chip' + active + '" data-project="' + p.id + '">'
                    + esc(p.name) + off + '</button>';
            }).join('')
            : '<span class="hint">无匹配项目</span>';
        Array.from(box.querySelectorAll('[data-project]')).forEach(function (chip) {
            chip.addEventListener('click', function () {
                const id = Number(chip.getAttribute('data-project'));
                setRouteFor(id, 'all', null);
            });
        });
        if (state.projectId) {
            const p = state.projects.find(function (x) { return x.id === state.projectId; });
            current.className = 'current-project';
            current.textContent = '当前项目：' + (p ? p.name : state.projectId) + '（已选）';
        } else {
            current.className = 'current-project empty';
            current.textContent = '未选择项目：请先从上方选择项目，否则无法新增步骤';
        }
    }

    function renderEnvChips() {
        const box = $('envChips');
        const allActive = state.envFilter === 'all' ? ' active' : '';
        const html = ['<button type="button" class="chip' + allActive + '" data-env="all">全部</button>'];
        state.environments.forEach(function (e) {
            const active = state.envFilter === e.id ? ' active' : '';
            const disabled = e.enabled === false ? ' disabled' : '';
            const sub = e.enabled === false ? '<span class="chip-sub">停用</span>' : '';
            html.push('<button type="button" class="chip' + active + disabled
                + '" data-env="' + e.id + '"' + (e.enabled === false ? ' title="环境已停用"' : '')
                + '>' + esc(e.name) + sub + '</button>');
        });
        box.innerHTML = html.join('');
        Array.from(box.querySelectorAll('[data-env]')).forEach(function (chip) {
            if (chip.classList.contains('disabled')) {
                return;
            }
            chip.addEventListener('click', function () {
                const value = chip.getAttribute('data-env');
                const env = value === 'all' ? 'all' : Number(value);
                if (!state.projectId) {
                    OB.toast('请先选择项目', true);
                    return;
                }
                setRouteFor(state.projectId, env, null);
            });
        });
        updateNewStepButton();
    }

    function renderStatusChips() {
        const box = $('statusChips');
        box.innerHTML = STATUS_CHIPS.map(function (item) {
            const active = state.statusFilter === item[0] ? ' active' : '';
            return '<button type="button" class="chip' + active + '" data-status="' + item[0] + '">'
                + item[1] + '</button>';
        }).join('');
        Array.from(box.querySelectorAll('[data-status]')).forEach(function (chip) {
            chip.addEventListener('click', function () {
                state.statusFilter = chip.getAttribute('data-status');
                state.page = 1;
                renderStatusChips();
                renderRows();
            });
        });
    }

    function renderTypeChips() {
        const box = $('typeChips');
        box.innerHTML = TYPE_CHIPS.map(function (item) {
            const cls = 'chip' + (state.typeFilter === item[0] ? ' active' : '') + (item[2] ? ' disabled' : '');
            const title = item[2] ? ' title="该类别不可手动选择"' : '';
            return '<button type="button" class="' + cls + '" data-type="' + item[0] + '"' + title + '>'
                + item[1] + '</button>';
        }).join('');
        Array.from(box.querySelectorAll('[data-type]')).forEach(function (chip) {
            if (chip.classList.contains('disabled')) {
                return;
            }
            chip.addEventListener('click', function () {
                state.typeFilter = chip.getAttribute('data-type');
                state.page = 1;
                renderTypeChips();
                renderRows();
            });
        });
    }

    function updateNewStepButton() {
        const canAdd = !!state.projectId && state.envFilter !== 'all';
        $('stepNew').disabled = !canAdd;
        $('stepNewHint').textContent = canAdd ? '' : '未选项目或环境时不可新增步骤';
    }

    function renderConfigMsg() {
        const msg = $('configMsg');
        if (!state.projectId) {
            msg.textContent = '';
        } else if (state.envFilter === 'all') {
            msg.textContent = '环境=全部：聚合显示各环境的步骤配置';
        } else {
            msg.textContent = state.configId
                ? '配置已存在，可直接编辑步骤'
                : '尚未创建配置，新增步骤时会自动创建';
        }
    }

    /* ---------- 列表渲染 ---------- */

    function execStatusOf(row) {
        const raw = state.execMap[row.environmentId + ':' + row.stepIndex];
        if (!raw) {
            return 'none';
        }
        if (raw === 'SUCCESS') {
            return 'success';
        }
        if (FAILED_STATUSES.indexOf(raw) >= 0) {
            return 'failed';
        }
        return 'none';
    }

    function filteredRows() {
        return state.rows.filter(function (row) {
            if (state.statusFilter !== 'all' && execStatusOf(row) !== state.statusFilter) {
                return false;
            }
            if (state.typeFilter !== 'all' && String(row.stepCategory || 3) !== state.typeFilter) {
                return false;
            }
            return true;
        });
    }

    function renderRows() {
        const body = $('stepBody');
        updateNewStepButton();
        renderConfigMsg();
        if (!state.projectId) {
            body.innerHTML = '<tr><td colspan="9" class="hint">请选择项目与环境后加载</td></tr>';
            $('stepsPager').innerHTML = '';
            return;
        }
        const rows = filteredRows();
        state.visibleRows = rows;
        if (!rows.length) {
            body.innerHTML = '<tr><td colspan="9" class="hint">暂无步骤（可调整筛选条件或新增步骤）</td></tr>';
            $('stepsPager').innerHTML = '';
            return;
        }
        const pages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
        if (state.page > pages) {
            state.page = pages;
        }
        const slice = rows.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
        body.innerHTML = slice.map(function (row) {
            const index = row.stepIndex;
            const envTag = state.envFilter === 'all'
                ? '<span class="env-tag">' + esc(row.environmentName || '') + '</span>' : '';
            const selected = state.selectedKey === row._key ? ' selected' : '';
            const exec = execStatusOf(row);
            const execText = exec === 'success' ? ' · 成功' : (exec === 'failed' ? ' · 失败' : '');
            const builtin = !!(row.systemManaged || row.builtinKey);
            const enabledText = builtin
                ? ((row.effectiveEnabled === false)
                    ? (row.builtinKey === 'AUTO_PUSH_REMOTE' ? '由项目自动推送开关控制（关闭）' : '否（系统）')
                    : (row.builtinKey === 'AUTO_PUSH_REMOTE' ? '由项目自动推送开关控制（开启）' : '是（系统）'))
                : (row.enabled === false ? '否' : '是');
            const verify = isVerifyStep(row);
            const summary = verify ? verifySummary(row)
                : (builtin ? (row.description || '系统内置自动步骤') : (row.command || ''));
            const actions = builtin
                ? '<button type="button" data-detail="' + esc(row._key) + '">详情</button>'
                : '<button type="button" data-detail="' + esc(row._key) + '">详情</button>'
                    + '<button type="button" data-edit="' + esc(row._key) + '">编辑</button>'
                    + '<button type="button" data-cmd="' + esc(row._key) + '">查看命令</button>';
            const timeout = verify
                ? ((row.verify && row.verify.timeoutSeconds) || row.timeoutSeconds || 60)
                : (row.timeoutSeconds || 0);
            return '<tr' + selected + '>'
                + '<td class="col-category">' + categoryBadge(row) + builtinTag(row) + verifyTag(row) + '</td>'
                + '<td class="col-sort">' + (row.sortValue || 0) + '</td>'
                + '<td class="col-index">' + index + '</td>'
                + '<td class="step-name">' + esc(row.name || '') + envTag
                + '<span class="env-tag">' + esc(execText) + '</span></td>'
                + '<td class="col-type">' + esc(verify ? 'VERIFY_HTTP' : (row.stepType || 'SCRIPT')) + '</td>'
                + '<td><span class="mono command-cell" data-command="' + esc(row._key) + '">'
                + esc(summary) + '</span></td>'
                + '<td class="col-timeout">' + esc(timeout) + 's</td>'
                + '<td class="col-enabled">' + esc(enabledText) + '</td>'
                + '<td class="col-actions"><div class="row-actions">' + actions + '</div></td></tr>';
        }).join('');
        OB.pager($('stepsPager'), {
            page: state.page, total: rows.length, size: PAGE_SIZE,
            onChange: function (page) {
                state.page = page;
                renderRows();
            }
        });
    }

    function findByKey(key) {
        return state.rows.find(function (r) { return r._key === key; }) || null;
    }

    function showList() {
        $('stepsList').style.display = '';
        $('stepsDetail').style.display = 'none';
        state.detail = null;
    }

    /* ---------- 详情视图 ---------- */

    async function showDetail(row) {
        state.detail = row;
        state.selectedKey = row._key;
        $('stepsList').style.display = 'none';
        $('stepsDetail').style.display = '';
        const project = state.projects.find(function (p) { return p.id === state.projectId; });
        const builtin = !!(row.systemManaged || row.builtinKey);
        $('detailTitle').textContent = '步骤详情 — ' + (project ? project.name : '')
            + ' / ' + (row.environmentName || '') + ' / ' + (row.name || '')
            + '（序号 ' + row.stepIndex + '，0 基）';
        const verify = isVerifyStep(row);
        $('detailCommand').textContent = builtin
            ? ('# ' + (row.name || '') + '\n' + (row.description || '系统内置自动步骤')
                + '\n内置键：' + row.builtinKey + '\n（系统内置步骤无自定义命令）')
            : (verify ? verifyDescription(row)
                : ('# ' + (row.name || '') + '\n' + (row.command || '')
                    + '\n工作目录：' + (row.workdir || '.')));
        const effective = row.effectiveEnabled === false ? '否' : '是';
        const enableText = builtin && row.builtinKey === 'AUTO_PUSH_REMOTE'
            ? '由项目自动推送开关控制：' + effective
            : (builtin ? effective + '（系统）' : (row.enabled === false ? '否' : '是'));
        const metaRows = [
            ['类别', categoryLabel(row)],
            ['内置信息', builtin ? (row.builtinKey + ' · ' + (row.description || '系统内置')) : '用户步骤'],
            ['排序值（0–1000）', String(row.sortValue || 0)],
            ['统一序号（0 基）', String(row.stepIndex)],
            ['添加人', row.createdBy || '-'],
            ['添加时间', OB.fmtTime(row.createdAt)],
            ['更新人', row.updatedBy || '-'],
            ['更新时间', OB.fmtTime(row.updatedAt)],
            ['环境', row.environmentName || '-'],
            ['步骤模式', verify ? '部署后验证（VERIFY_HTTP）' : '普通脚本（SCRIPT）'],
            ['动作类型', row.stepType || 'SCRIPT'],
            ['超时', ((row.verify && row.verify.timeoutSeconds) || row.timeoutSeconds || 0) + 's'],
            ['启用（有效）', enableText]
        ];
        if (verify) {
            const v = row.verify || {};
            metaRows.push(['验证 URL', v.url || '-']);
            metaRows.push(['请求方法 / 期望状态码', (v.method || 'GET') + ' / '
                + (v.expectedStatus === null || v.expectedStatus === undefined ? 200 : v.expectedStatus)]);
            metaRows.push(['期望响应内容', v.expectedContent || '（空，仅校验状态码）']);
            metaRows.push(['延迟 / 总超时 / 间隔 / 单次超时',
                (v.delaySeconds === null || v.delaySeconds === undefined ? 0 : v.delaySeconds) + 's / '
                + (v.timeoutSeconds === null || v.timeoutSeconds === undefined ? 60 : v.timeoutSeconds) + 's / '
                + (v.intervalSeconds === null || v.intervalSeconds === undefined ? 2 : v.intervalSeconds) + 's / '
                + (v.requestTimeoutSeconds === null || v.requestTimeoutSeconds === undefined
                    ? 5 : v.requestTimeoutSeconds) + 's']);
            metaRows.push(['自定义请求头', (v.headers && v.headers.length)
                ? v.headers.map(function (h) {
                    return (h.key || '') + '=' + (h.value || '') + (h.secret ? '（敏感）' : '');
                }).join('；') : '无']);
        }
        $('detailMeta').innerHTML = metaRows.map(function (kv) {
            return '<div class="k">' + esc(kv[0]) + '</div><div>' + esc(kv[1]) + '</div>';
        }).join('');
        // 内置步骤仅允许调整排序值：禁用编辑/启停/删除/单步测试/上移下移
        ['detailEdit', 'detailToggle', 'detailDelete', 'detailTest', 'detailMoveUp', 'detailMoveDown']
            .forEach(function (id) {
                const button = $(id);
                button.disabled = builtin;
                button.title = builtin ? '系统内置自动步骤仅允许调整排序值' : '';
            });
        $('detailToggle').textContent = row.enabled === false ? '启用' : '停用';
        $('detailSortValue').value = row.sortValue || 0;
        $('detailMsg').textContent = builtin ? '系统内置自动步骤仅允许调整排序值（保持 AUTO1≤AUTO2≤AUTO3）' : '';
        renderEnvResolution();
        await loadTree('');
        renderRows();
    }

    function envResolutionHtml() {
        const layers = [
            ['OS 环境', '操作系统基础环境变量（最低优先级）', ''],
            ['env={' + (state.envKey || 'key') + '}', '当前环境 key 作为注入变量', ''],
            ['环境默认', '来自环境配置的默认变量', keysText(state.envDefault)],
            ['个人（该环境）', '当前用户 + 当前环境的个人变量', keysText(state.personalEnv)],
            ['OB_*', '系统注入：OB_PROJECT / OB_ENV / OB_TASK_ID / …（可被步骤同名变量覆盖）', ''],
            ['OB_STEP_*', '前序步骤结果注入（统一 0 基执行序号，含预处理与内置步骤）：OB_STEP_0_OUTPUT / OB_STEP_0_STATUS / …', ''],
            ['步骤自定义', '步骤 env 变量（最高优先级）', '']
        ];
        return '<div>示例 ${API_BASE} 解析顺序（后者覆盖前者；步骤自定义最高）：</div>'
            + '<ol>' + layers.map(function (layer, i) {
                return '<li>' + (i + 1) + '. <b>' + esc(layer[0]) + '</b> — '
                    + esc(layer[1])
                    + (layer[2] ? '<div class="env-meta env-keys">' + esc(layer[2]) + '</div>' : '')
                    + '</li>';
            }).join('') + '</ol>'
            + '<div class="env-meta">个人环境变量一行一个配置；步骤引用优先级：'
            + '个人（该环境）> 环境默认 > 操作系统默认。OB_STEP_i / #{steps[i]} 的 i 为统一 0 基执行序号（含预处理与内置步骤）。</div>';
    }

    function renderEnvResolution() {
        $('envResolveList').innerHTML = envResolutionHtml();
    }

    /* ---------- 目录树 ---------- */

    async function loadTree(path) {
        if (!state.projectId) {
            state.tree = { available: false, path: '', parent: null, root: '', entries: [] };
            renderTree();
            return;
        }
        try {
            const query = path ? '?path=' + encodeURIComponent(path) : '';
            state.tree = await OB.api('/api/projects/' + state.projectId + '/workspace-tree' + query);
        } catch (e) {
            state.tree = {
                available: false, path: path || '', parent: null, root: '',
                entries: [], reason: e.message
            };
        }
        renderTree();
    }

    function renderTree() {
        const list = $('treeList');
        const breadcrumb = $('treeBreadcrumb');
        const message = $('treeMsg');
        const tree = state.tree || {};
        if (!tree.available) {
            list.innerHTML = '';
            breadcrumb.textContent = '';
            message.textContent = tree.reason || '工作空间尚未初始化，请先执行一次部署';
            return;
        }
        const segments = (tree.path || '').split('/').filter(function (s) { return s; });
        let current = '';
        const crumbs = ['<a href="#" data-tree-path="">工作空间</a>'].concat(segments.map(function (seg) {
            current = current ? current + '/' + seg : seg;
            return '<a href="#" data-tree-path="' + esc(current) + '">' + esc(seg) + '</a>';
        }));
        breadcrumb.innerHTML = crumbs.join(' / ');
        Array.from(breadcrumb.querySelectorAll('[data-tree-path]')).forEach(function (link) {
            link.addEventListener('click', function (event) {
                event.preventDefault();
                loadTree(link.getAttribute('data-tree-path'));
            });
        });
        if (!tree.entries || !tree.entries.length) {
            list.innerHTML = '<li class="hint">空目录</li>';
        } else {
            list.innerHTML = tree.entries.map(function (entry) {
                const cls = entry.type === 'DIR' ? 'dir' : 'file';
                const icon = entry.type === 'DIR' ? '📁' : '📄';
                return '<li class="' + cls + '" data-tree-entry="' + esc(entry.path)
                    + '" data-tree-type="' + esc(entry.type) + '">'
                    + icon + ' ' + esc(entry.name) + '</li>';
            }).join('');
            Array.from(list.querySelectorAll('[data-tree-entry]')).forEach(function (item) {
                item.addEventListener('click', function () {
                    const path = item.getAttribute('data-tree-entry');
                    if (item.getAttribute('data-tree-type') === 'DIR') {
                        loadTree(path);
                    } else {
                        OB.copyText(path);
                    }
                });
            });
        }
        message.textContent = '相对路径：' + (tree.path || '.') + '（点击文件复制相对路径）';
    }

    function absolutePath() {
        if (!state.tree.available || !state.tree.root) {
            OB.toast('工作空间尚未初始化', true);
            return null;
        }
        const relative = (state.tree.path || '').replace(/\//g, '\\');
        const root = state.tree.root.replace(/[\\/]+$/, '');
        return relative ? root + '\\' + relative : root;
    }

    function useTreeAsWorkdir() {
        if (!state.tree.available) {
            OB.toast('工作空间尚未初始化，请先执行一次部署', true);
            return;
        }
        const workdir = state.tree.path || '.';
        if (state.detail) {
            const modal = openStepModal(state.detail.stepIndex);
            if (modal) {
                const field = modal.element.querySelector('[data-field="workdir"]');
                if (field) {
                    field.value = workdir;
                }
            }
        } else {
            OB.copyText(workdir);
        }
    }

    /* ---------- 命令弹窗 ---------- */

    function openCommandModal(row) {
        if (!row) {
            OB.toast('请先选择步骤（点击命令摘要或详情）', true);
            return;
        }
        const lines = String(row.command || '').split('\n');
        const body = '<div class="step-modal-code">'
            + lines.map(function (line) { return OB.escapeHtml(line); }).join('\n')
            + '</div>'
            + '<div class="step-modal-hint" style="margin-top:10px">'
            + '示例：前序步骤输出经 #{steps[i].output/exitCode/status/name} 与 OB_STEP_{i}_* 读取；'
            + 'i 为统一 0 基执行序号（含预处理与内置步骤，破坏性变更）；'
            + '预算：单变量 8000 字符、总量 24KB；表达式错误直接失败。'
            + '</div>'
            + '<div class="step-modal-rules">'
            + '类别阶段优先 1→2→3→4；排序值 0–1000、缺省 0、同值按创建顺序。URL 深链 #/steps/{projectId}/{environmentId}/{stepIndex}。<br>'
            + '忙碌项目置灰禁止操作；内置步骤仅可调排序值（AUTO1≤AUTO2≤AUTO3），AUTO3 由项目 autoPush 开关控制。'
            + '</div>'
            + '<div class="env-resolve" style="margin-top:10px">' + envResolutionHtml() + '</div>';
        const modal = OB.modal({
            title: '命令详情 · 步骤 #' + row.stepIndex + '（等宽文本，可滚动）',
            size: 'lg',
            body: body,
            actions: [{ label: '关闭', onClick: function () { modal.close(); } }]
        });
    }

    /* ---------- 新增/编辑弹窗 ---------- */

    function treeEntryHtml(entry) {
        return '<div class="tree-item" data-tree-path="' + esc(entry.path)
            + '" data-tree-type="' + esc(entry.type) + '">'
            + (entry.type === 'DIR' ? '📁' : '📄') + ' ' + esc(entry.name)
            + '<span class="copy-path" data-copy-path="' + esc(entry.path) + '">复制路径</span></div>';
    }

    function bindTreeCopy(root) {
        Array.from(root.querySelectorAll('[data-copy-path]')).forEach(function (item) {
            item.addEventListener('click', function (event) {
                event.stopPropagation();
                OB.copyText(item.getAttribute('data-copy-path'));
            });
        });
    }

    function fillModalTree(modal) {
        if (!modal || !modal.element) {
            return;
        }
        const box = modal.element.querySelector('.step-modal-tree');
        if (!box) {
            return;
        }
        const tree = state.tree || {};
        const entries = tree.entries || [];
        const path = tree.path || '';
        let html = '';
        if (path) {
            html += '<div class="tree-item tree-up" data-tree-up="1">⬆ 返回上一级'
                + '<span class="tree-current-path">/' + esc(path) + '</span></div>';
        }
        html += entries.length
            ? entries.map(treeEntryHtml).join('')
            : '<span class="step-modal-hint">'
                + (tree.available ? '空目录'
                    : (tree.reason || '工作空间暂无目录项（先执行一次部署后刷新）'))
                + '</span>';
        box.innerHTML = html;
        bindTreeCopy(box);
        const up = box.querySelector('[data-tree-up]');
        if (up) {
            up.addEventListener('click', function () {
                loadTree(tree.parent || '').then(function () { fillModalTree(modal); });
            });
        }
        Array.from(box.querySelectorAll('.tree-item[data-tree-path]')).forEach(function (item) {
            item.addEventListener('click', function () {
                const type = item.getAttribute('data-tree-type');
                const target = item.getAttribute('data-tree-path');
                if (type === 'DIR') {
                    // 文件夹点击进入下一层；复制路径由右侧按钮单独处理
                    loadTree(target).then(function () { fillModalTree(modal); });
                } else {
                    OB.copyText(target);
                }
            });
        });
    }

    function openStepModal(stepIndex) {
        if (!state.projectId || state.envFilter === 'all') {
            OB.toast('请先选择项目与环境', true);
            return null;
        }
        const editing = stepIndex !== null && stepIndex !== undefined;
        const row = editing ? state.rows.find(function (r) { return r.stepIndex === stepIndex; }) : null;
        if (editing && !row) {
            OB.toast('步骤不存在', true);
            return null;
        }
        const builtin = editing && !!(row.systemManaged || row.builtinKey);
        // 前端便利建议值：同类别用户步骤当前最大排序值 + 1（无则 0），仅预填、不改变服务端契约
        const suggestedSort = function () {
            let max = -1;
            state.rows.forEach(function (r) {
                if (!r.builtinKey && String(r.stepCategory || 3) === '3') {
                    max = Math.max(max, r.sortValue || 0);
                }
            });
            return Math.min(1000, max + 1);
        };
        const sortValue = builtin ? (row.sortValue || 0)
            : (editing ? (row.sortValue || 0) : suggestedSort());
        const treeEntries = (state.tree && state.tree.entries) || [];
        const treeHtml = treeEntries.length
            ? treeEntries.map(treeEntryHtml).join('')
            : OB.loading('正在加载目录…');
        let body;
        if (builtin) {
            // 内置步骤：只读信息 + 仅可调排序值
            body = '<div class="step-form-grid">'
                + '<label class="step-form-full"><span class="form-label">内置信息</span>'
                + '<div class="form-control-plaintext">' + esc(row.name || '') + ' · '
                + esc(row.builtinKey) + ' · ' + esc(row.description || '系统内置自动步骤') + '</div></label>'
                + '<label><span class="form-label">类别</span>'
                + '<input class="form-control" value="' + esc(categoryLabel(row)) + '" disabled></label>'
                + '<label><span class="form-label">动作类型</span>'
                + '<input class="form-control" value="AUTO（系统内置）" disabled></label>'
                + '<label><span class="form-label">排序值（0–1000，整数）</span>'
                + '<input data-field="sort" class="form-control" type="number" min="0" max="1000" step="1" value="'
                + sortValue + '"></label>'
                + '<label><span class="form-label">有效启用</span>'
                + '<input class="form-control" value="' + (row.effectiveEnabled === false ? '关闭' : '开启') + '" disabled></label>'
                + '</div>'
                + '<div class="step-modal-rules">'
                + '内置自动步骤仅允许调整排序值（0–1000），须保持 AUTO1≤AUTO2≤AUTO3；'
                + '不可删除/启停/改动作/改名/单步测试。AUTO3 由项目 autoPush 开关控制，仅远程生效。'
                + '目录树根目录按项目类型：FILE_PATH 为源路径（触发前切目标分支 + reset --hard + clean -fd，清理不删源路径）。'
                + '</div>'
                + '<div class="step-modal-error" data-role="error"></div>';
        } else {
            const category = editing ? (row.stepCategory || 3) : 3;
            const verify = editing && isVerifyStep(row);
            const v = (row && row.verify) || {};
            const initialMode = verify ? 'VERIFY_HTTP' : 'SCRIPT';
            const workdirLabel = category === 1 ? '工作目录（相对初始化目录）' : '工作目录（相对工作空间根）';
            body = '<div class="step-form-grid">'
                + '<label><span class="form-label required">步骤名</span>'
                + '<input data-field="name" class="form-control" value="' + esc(row ? row.name : '') + '" placeholder="如：编译 / 部署后验证"></label>'
                + '<label><span class="form-label">类别</span><select data-field="category" class="form-select">'
                + [['1', '预处理（原 INIT）'], ['3', '自定义步骤'], ['4', '结束前步骤']].map(function (item) {
                    const sel = String(category) === item[0] ? ' selected' : '';
                    return '<option value="' + item[0] + '"' + sel + '>' + item[1] + '</option>';
                }).join('') + '</select></label>'
                + '<label><span class="form-label">排序值（0–1000，整数）</span>'
                + '<input data-field="sort" class="form-control" type="number" min="0" max="1000" step="1" value="'
                + sortValue + '"></label>'
                + '<label><span class="form-label">动作类型</span>'
                + '<input class="form-control" value="SCRIPT（普通脚本 / 部署后验证）" disabled></label>'
                + '<label class="step-form-full"><span class="form-label">步骤模式（仅类别 3/4 可选部署后验证）</span>'
                + '<div class="st-mode-switch">'
                + '<button type="button" data-mode-btn="SCRIPT" class="st-mode-btn'
                + (initialMode === 'SCRIPT' ? ' active' : '') + '">普通脚本步骤（SCRIPT）</button>'
                + '<button type="button" data-mode-btn="VERIFY_HTTP" class="st-mode-btn'
                + (initialMode === 'VERIFY_HTTP' ? ' active' : '') + '">部署后验证步骤（HTTP VERIFY）</button>'
                + '<span class="step-modal-hint" data-role="mode-hint"></span>'
                + '</div></label>'
                + '</div>'
                + '<div class="step-form-grid" data-role="script-fields">'
                + '<label><span class="form-label">单步超时(秒，默认 600)</span>'
                + '<input data-field="timeout" class="form-control" type="number" min="1" value="'
                + (row ? (row.timeoutSeconds || 600) : 600) + '"></label>'
                + '<label class="step-form-full"><span class="form-label required">命令</span>'
                + '<textarea data-field="command" class="step-command-input form-control" placeholder="mvn -q -DskipTests package">'
                + esc(verify ? '' : (row ? row.command : '')) + '</textarea></label>'
                + '<details class="step-form-full"><summary>高级（' + workdirLabel + ' / Shell / 轮询 / 步骤变量）</summary>'
                + '<div class="step-form-grid" style="margin-top:10px">'
                + '<label><span class="form-label">' + workdirLabel + '</span>'
                + '<input data-field="workdir" class="form-control" value="' + esc(row ? (row.workdir || '.') : '.') + '"></label>'
                + '<label><span class="form-label">Shell</span><select data-field="shell" class="form-select">'
                + ['auto', 'bash', 'sh', 'cmd', 'powershell'].map(function (sh) {
                    const sel = (row && row.shell === sh) || (!row && sh === 'auto') ? ' selected' : '';
                    return '<option value="' + sh + '"' + sel + '>' + sh + '</option>';
                }).join('') + '</select></label>'
                + '<label><span class="form-label">轮询间隔(秒，SCRIPT 不适用)</span>'
                + '<input data-field="poll" class="form-control" type="number" min="0" value="'
                + (row ? (row.pollIntervalSeconds || 0) : 0) + '"></label>'
                + '<label class="step-form-full"><span class="form-label">步骤变量（每行 KEY=VALUE，值支持 SpEL）</span>'
                + '<textarea data-field="env" class="form-control" placeholder="API_BASE=http://example.com">'
                + esc(envText(row ? row.env : null)) + '</textarea></label>'
                + '</div></details>'
                + '<div class="step-form-full"><span class="form-label">工作空间目录树（点击复制相对路径）</span>'
                + '<div class="step-modal-tree">' + treeHtml + '</div>'
                + '<div class="step-modal-hint">远程根为 &lt;workspaceRoot&gt;/&lt;项目ID&gt;_&lt;清洗后名称&gt;（默认 /home/one-build，根可配）；'
                + 'FILE_PATH 为源路径（不 fetch、触发前 reset --hard / clean -fd，清理不删源路径）。点击行右侧「复制路径」复制相对路径。</div></div>'
                + '</div>'
                + '<div class="step-form-grid" data-role="verify-fields">'
                + '<label class="step-form-full"><span class="form-label required">验证地址 URL（http/https）</span>'
                + '<input data-field="verifyUrl" class="form-control" value="' + esc(v.url || '') + '"'
                + ' placeholder="http(s)://host/health"></label>'
                + '<label><span class="form-label">请求方法</span>'
                + '<select data-field="verifyMethod" class="form-select" disabled><option value="GET" selected>GET</option></select></label>'
                + '<label><span class="form-label">单次请求超时(秒)</span>'
                + '<input data-field="verifyRequestTimeout" class="form-control" type="number" min="1" max="600" value="'
                + (v.requestTimeoutSeconds === null || v.requestTimeoutSeconds === undefined ? 5 : v.requestTimeoutSeconds) + '"></label>'
                + '<label><span class="form-label">期望状态码</span>'
                + '<input data-field="verifyStatus" class="form-control" type="number" min="100" max="599" value="'
                + (v.expectedStatus === null || v.expectedStatus === undefined ? 200 : v.expectedStatus) + '"></label>'
                + '<label><span class="form-label">期望响应内容（可空，固定字符串包含匹配）</span>'
                + '<input data-field="verifyContent" class="form-control" value="' + esc(v.expectedContent || '') + '" placeholder="如：OK"></label>'
                + '<label><span class="form-label">开始前延迟(秒)</span>'
                + '<input data-field="verifyDelay" class="form-control" type="number" min="0" max="3600" value="'
                + (v.delaySeconds === null || v.delaySeconds === undefined ? 0 : v.delaySeconds) + '"></label>'
                + '<label><span class="form-label">总超时(秒，默认 60)</span>'
                + '<input data-field="verifyTimeout" class="form-control" type="number" min="1" max="3600" value="'
                + (v.timeoutSeconds === null || v.timeoutSeconds === undefined ? 60 : v.timeoutSeconds) + '"></label>'
                + '<label><span class="form-label">重试间隔(秒，默认 2)</span>'
                + '<input data-field="verifyInterval" class="form-control" type="number" min="0" max="3600" value="'
                + (v.intervalSeconds === null || v.intervalSeconds === undefined ? 2 : v.intervalSeconds) + '"></label>'
                + '<div class="step-form-full st-headers-block">'
                + '<div class="st-headers-head"><span class="form-label">自定义请求头 Key / Value（可增删；敏感值保存后回显脱敏）</span>'
                + '<button type="button" data-add-header class="btn ob-btn">＋ 添加请求头</button></div>'
                + '<div class="st-header-cols"><span>Key</span><span>Value</span><span>敏感</span><span>操作</span></div>'
                + '<div data-role="headers"></div>'
                + '</div>'
                + '</div>'
                + '<div class="st-modal-foot">'
                + '<label class="st-enabled-field"><input data-field="enabled" type="checkbox"'
                + (row && row.enabled === false ? '' : ' checked') + '> 启用</label>'
                + '<div class="st-modal-test"><button type="button" data-role="test-step" class="btn ob-btn">'
                + (initialMode === 'VERIFY_HTTP' ? '测试验证' : '单步测试') + '</button>'
                + '<span class="hint" data-role="test-result"></span></div>'
                + '</div>'
                + '<div class="step-modal-rules">'
                + '验证步骤计入统一步骤序号，按「开始前延迟 → 总超时内按间隔循环 GET」执行；'
                + '请求头敏感值加密保存并回显脱敏，编辑留空表示不修改。'
                + '</div>'
                + '<div class="step-modal-error" data-role="error"></div>';
            body += headerRowsHtml();
        }
        const actions = [
            {
                label: '确定', kind: 'primary',
                onClick: function () { saveStepFromModal(modal, stepIndex); }
            },
            { label: '取消', onClick: function () { modal.close(); } }
        ];
        const modal = OB.modal({
            title: (editing ? '编辑步骤 · ' : '新增步骤 · ') + projectName() + ' / ' + envName(),
            size: 'lg', body: body, actions: actions
        });
        if (!builtin) {
            bindStepModal(modal, stepIndex, state.rows.find(function (r) { return r.stepIndex === stepIndex; }) || null);
        }
        bindTreeCopy(modal.element);
        // 从列表直接点“新增步骤”时 state.tree 可能尚未加载，打开后主动拉取并回填
        loadTree('').then(function () { fillModalTree(modal); });
        return modal;
    }

    function headerRowHtml(header) {
        const h = header || {};
        const secret = !!h.secret;
        const masked = secret && h.value === '••••';
        return '<div class="st-header-row" data-header-row>'
            + '<input data-header="key" class="form-control" value="' + esc(h.key || '') + '" placeholder="X-Env">'
            + '<input data-header="value" class="form-control" value="' + esc(masked ? '' : (h.value || '')) + '"'
            + (masked ? ' placeholder="••••（敏感值，留空不改）"' : ' placeholder="Value"')
            + (masked ? ' data-secret-existing="1"' : '') + '>'
            + '<label class="st-header-secret"><input data-header="secret" type="checkbox"'
            + (secret ? ' checked' : '') + '>敏感</label>'
            + '<button type="button" data-remove-header class="btn ob-btn">删除</button>'
            + '</div>';
    }

    /** 请求头行模板放在弹窗 body 尾部，绑定时按已有 headers 克隆填充。 */
    function headerRowsHtml() {
        return '<div data-role="header-tpl" style="display:none">' + headerRowHtml({}) + '</div>';
    }

    function collectHeaders(root) {
        const rows = Array.from(root.querySelectorAll('[data-header-row]'));
        return rows.map(function (row) {
            return {
                key: (row.querySelector('[data-header="key"]').value || '').trim(),
                value: (row.querySelector('[data-header="value"]').value || '').trim(),
                secret: !!row.querySelector('[data-header="secret"]').checked
            };
        }).filter(function (h) { return h.key || h.value; });
    }

    function bindStepModal(modal, stepIndex, row) {
        const root = modal.element;
        const headersBox = root.querySelector('[data-role="headers"]');
        const tpl = root.querySelector('[data-role="header-tpl"]');
        const scriptFields = root.querySelector('[data-role="script-fields"]');
        const verifyFields = root.querySelector('[data-role="verify-fields"]');
        const categorySelect = root.querySelector('[data-field="category"]');
        const modeHint = root.querySelector('[data-role="mode-hint"]');
        const testBtn = root.querySelector('[data-role="test-step"]');
        const testResult = root.querySelector('[data-role="test-result"]');
        const modeButtons = Array.from(root.querySelectorAll('[data-mode-btn]'));
        const verifyBtn = root.querySelector('[data-mode-btn="VERIFY_HTTP"]');

        function addHeader(header) {
            if (!tpl || !headersBox) {
                return;
            }
            const node = tpl.firstElementChild.cloneNode(true);
            if (header) {
                const secret = !!header.secret;
                const masked = secret && header.value === '••••';
                node.querySelector('[data-header="key"]').value = header.key || '';
                node.querySelector('[data-header="value"]').value = masked ? '' : (header.value || '');
                if (masked) {
                    node.querySelector('[data-header="value"]').placeholder = '••••（敏感值，留空不改）';
                    node.querySelector('[data-header="value"]').setAttribute('data-secret-existing', '1');
                }
                node.querySelector('[data-header="secret"]').checked = secret;
            }
            headersBox.appendChild(node);
        }

        const existingHeaders = (row && row.verify && row.verify.headers) || [];
        existingHeaders.forEach(addHeader);
        if (!existingHeaders.length) {
            addHeader({});
        }
        if (tpl) {
            tpl.remove();
        }

        function applyMode(mode) {
            const category = Number(categorySelect ? categorySelect.value : 3);
            const verifyDisabled = category === 1;
            if (verifyDisabled && mode === 'VERIFY_HTTP') {
                mode = 'SCRIPT';
            }
            modeButtons.forEach(function (btn) {
                btn.classList.toggle('active', btn.getAttribute('data-mode-btn') === mode);
            });
            if (verifyBtn) {
                verifyBtn.disabled = verifyDisabled;
                verifyBtn.title = verifyDisabled ? '预处理步骤仅支持普通脚本模式' : '';
            }
            if (scriptFields) { scriptFields.style.display = mode === 'SCRIPT' ? '' : 'none'; }
            if (verifyFields) { verifyFields.style.display = mode === 'VERIFY_HTTP' ? '' : 'none'; }
            if (modeHint) {
                modeHint.textContent = verifyDisabled
                    ? '预处理步骤保持普通脚本模式'
                    : (mode === 'VERIFY_HTTP'
                        ? '验证步骤作为普通计划步骤执行，计入 stepTotal/stepCurrent'
                        : '脚本退出码 0 成功，非 0 立即失败');
            }
            if (testBtn) {
                testBtn.textContent = mode === 'VERIFY_HTTP' ? '测试验证' : '单步测试';
            }
        }

        modeButtons.forEach(function (btn) {
            btn.addEventListener('click', function () {
                applyMode(btn.getAttribute('data-mode-btn'));
            });
        });
        if (categorySelect) {
            categorySelect.addEventListener('change', function () {
                const active = root.querySelector('[data-mode-btn].active');
                applyMode(active ? active.getAttribute('data-mode-btn') : 'SCRIPT');
            });
        }
        if (headersBox) {
            headersBox.addEventListener('click', function (event) {
                const remove = event.target.closest('[data-remove-header]');
                if (remove) {
                    const rowEl = remove.closest('[data-header-row]');
                    if (rowEl) {
                        rowEl.remove();
                    }
                }
            });
        }
        const addBtn = root.querySelector('[data-add-header]');
        if (addBtn) {
            addBtn.addEventListener('click', function () { addHeader({}); });
        }
        if (testBtn) {
            testBtn.addEventListener('click', async function () {
                if (testResult) { testResult.textContent = '测试中…'; }
                if (stepIndex === null || !state.configId) {
                    if (testResult) { testResult.textContent = '请先保存步骤后再测试'; }
                    return;
                }
                try {
                    const result = await OB.api('/api/trigger-configs/' + state.configId
                        + '/steps/' + stepIndex + '/test', { method: 'POST' });
                    if (result.statusCode !== undefined) {
                        if (testResult) {
                            testResult.textContent = '结果：' + (result.success ? '成功' : '失败')
                                + ' · HTTP 状态码=' + (result.statusCode === null
                                    || result.statusCode === undefined ? '-' : result.statusCode)
                                + ' · 耗时=' + (result.elapsedMs === null
                                    || result.elapsedMs === undefined ? '-' : result.elapsedMs) + 'ms'
                                + (result.message ? ' · ' + result.message : '')
                                + (result.excerpt ? ' · 摘要=' + String(result.excerpt).slice(0, 120) : '');
                        }
                    } else if (testResult) {
                        testResult.textContent = '结果：' + (result.success ? '成功' : '失败')
                            + ' · 退出码=' + result.exitCode
                            + ' · 摘要=' + (result.excerpt || '').slice(0, 120);
                    }
                } catch (e) {
                    if (testResult) { testResult.textContent = e.message; }
                }
            });
        }
        const active = root.querySelector('[data-mode-btn].active');
        applyMode(active ? active.getAttribute('data-mode-btn') : 'SCRIPT');
    }

    function projectName() {
        const p = state.projects.find(function (x) { return x.id === state.projectId; });
        return p ? p.name : String(state.projectId);
    }

    function envName() {
        const e = state.environments.find(function (x) { return x.id === state.envFilter; });
        return e ? e.name : String(state.envFilter);
    }

    function envText(env) {
        if (!env) {
            return '';
        }
        return Object.keys(env).map(function (k) { return k + '=' + env[k]; }).join('\n');
    }

    function parseEnv(text) {
        const result = {};
        (text || '').split('\n').forEach(function (line) {
            const idx = line.indexOf('=');
            if (idx > 0) {
                result[line.slice(0, idx).trim()] = line.slice(idx + 1).trim();
            }
        });
        return result;
    }

    async function ensureConfig() {
        if (state.configId) {
            return state.configId;
        }
        const created = await OB.api('/api/trigger-configs', {
            method: 'POST',
            body: JSON.stringify({
                projectId: state.projectId,
                environmentId: state.envFilter,
                overallTimeoutSeconds: 3600,
                enabled: true
            })
        });
        state.configId = created.id;
        return created.id;
    }

    async function saveStepFromModal(modal, stepIndex) {
        const errorBox = modal.element.querySelector('[data-role="error"]');
        const value = function (field) {
            const el = modal.element.querySelector('[data-field="' + field + '"]');
            return el ? el.value : '';
        };
        const sortNumber = Number(value('sort'));
        if (!Number.isInteger(sortNumber) || sortNumber < 0 || sortNumber > 1000) {
            const message = '排序值必须为 0-1000 的整数';
            if (errorBox) {
                errorBox.textContent = message;
            }
            OB.toast(message, true);
            return;
        }
        const editingRow = stepIndex === null ? null
            : state.rows.find(function (r) { return r.stepIndex === stepIndex; });
        const isBuiltin = !!(editingRow && (editingRow.systemManaged || editingRow.builtinKey));
        let payload;
        if (isBuiltin) {
            // 内置自动步骤：后端仅接受 sortValue（其余字段必须缺省）
            payload = { sortValue: sortNumber };
        } else {
            const enabledEl = modal.element.querySelector('[data-field="enabled"]');
            const activeModeBtn = modal.element.querySelector('[data-mode-btn].active');
            const mode = activeModeBtn ? activeModeBtn.getAttribute('data-mode-btn') : 'SCRIPT';
            const category = Number(value('category')) || 3;
            payload = {
                name: value('name').trim() || 'step',
                stepCategory: category,
                sortValue: sortNumber,
                stepType: 'SCRIPT'
            };
            if (stepIndex === null || !enabledEl || enabledEl.checked) {
                payload.enabled = true;
            } else {
                payload.enabled = false;
            }
            if (mode === 'VERIFY_HTTP') {
                const url = value('verifyUrl').trim();
                const headersBox = modal.element.querySelector('[data-role="headers"]');
                const expectedStatus = Number(value('verifyStatus'));
                const delaySeconds = Number(value('verifyDelay'));
                const timeoutSeconds = Number(value('verifyTimeout'));
                const intervalSeconds = Number(value('verifyInterval'));
                const requestTimeoutSeconds = Number(value('verifyRequestTimeout'));
                let validation = '';
                if (category === 1) {
                    validation = '仅类别 3/4 可选部署后验证模式';
                } else if (!/^https?:\/\//i.test(url) || url.length > 2048) {
                    validation = '验证地址必须为 http 或 https 地址且不超过 2048 字符';
                } else if (!Number.isInteger(expectedStatus) || expectedStatus < 100 || expectedStatus > 599) {
                    validation = '期望状态码必须为 100-599';
                } else if (!Number.isInteger(delaySeconds) || delaySeconds < 0 || delaySeconds > 3600) {
                    validation = '开始前延迟必须为 0-3600 秒';
                } else if (!Number.isInteger(timeoutSeconds) || timeoutSeconds < 1 || timeoutSeconds > 3600) {
                    validation = '总超时必须为 1-3600 秒';
                } else if (!Number.isInteger(intervalSeconds) || intervalSeconds < 0 || intervalSeconds > 3600) {
                    validation = '重试间隔必须为 0-3600 秒';
                } else if (!Number.isInteger(requestTimeoutSeconds)
                    || requestTimeoutSeconds < 1 || requestTimeoutSeconds > 600) {
                    validation = '单次请求超时必须为 1-600 秒';
                }
                if (validation) {
                    if (errorBox) { errorBox.textContent = validation; }
                    OB.toast(validation, true);
                    return;
                }
                payload.mode = 'VERIFY_HTTP';
                payload.verify = {
                    url: url,
                    method: 'GET',
                    expectedStatus: expectedStatus,
                    expectedContent: value('verifyContent'),
                    delaySeconds: delaySeconds,
                    timeoutSeconds: timeoutSeconds,
                    intervalSeconds: intervalSeconds,
                    requestTimeoutSeconds: requestTimeoutSeconds,
                    headers: headersBox ? collectHeaders(headersBox) : []
                };
            } else {
                payload.mode = 'SCRIPT';
                payload.command = value('command');
                payload.shell = value('shell') || 'auto';
                payload.workdir = value('workdir').trim() || '.';
                payload.env = parseEnv(value('env'));
                payload.timeoutSeconds = Number(value('timeout')) || 600;
                payload.pollIntervalSeconds = Number(value('poll')) || 0;
            }
        }
        try {
            if (!state.projectId || state.envFilter === 'all') {
                throw new Error('请先选择项目与环境');
            }
            const configId = await ensureConfig();
            if (stepIndex !== null) {
                await OB.api('/api/trigger-configs/' + configId + '/steps/' + stepIndex, {
                    method: 'PUT', body: JSON.stringify(payload)
                });
                OB.toast(isBuiltin ? '内置步骤排序值已更新' : '已保存步骤');
            } else {
                // 新步骤直接以 stepCategory + sortValue 创建，由服务端重算统一序号
                await OB.api('/api/trigger-configs/' + configId + '/steps', {
                    method: 'POST', body: JSON.stringify(payload)
                });
                OB.toast('已新增步骤');
            }
            modal.close();
            await loadRows();
            if (state.detailIndex !== null) {
                const row = state.rows.find(function (r) { return r.stepIndex === state.detailIndex; });
                if (row) {
                    await showDetail(row);
                } else {
                    showList();
                }
            } else {
                renderRows();
            }
        } catch (e) {
            if (errorBox) {
                errorBox.textContent = e.message;
            }
            OB.toast(e.message, true);
        }
    }

    /** 重新按 id 定位当前 stepIndex（每次 PUT 后服务端会重算统一序号）。 */
    async function findStepIndexById(configId, id) {
        const steps = await OB.api('/api/trigger-configs/' + configId + '/steps');
        const found = steps.find(function (s) { return s.id === id; });
        return found ? found.stepIndex : null;
    }

    /* ---------- 步骤操作 ---------- */

    async function refreshAfterAction() {
        await loadRows();
        if (state.detailIndex !== null) {
            const row = state.rows.find(function (r) { return r.stepIndex === state.detailIndex; });
            if (row) {
                await showDetail(row);
            } else {
                showList();
                renderRows();
            }
        } else {
            renderRows();
        }
    }

    /** 内置自动步骤不可删除/启停/单步测试（后端亦有 400 兜底）。 */
    function requireUserStep(row) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return false;
        }
        if (row.systemManaged || row.builtinKey) {
            OB.toast('内置自动步骤仅允许调整排序值', true);
            return false;
        }
        return true;
    }

    async function toggleStep(row) {
        if (!requireUserStep(row)) {
            return;
        }
        const target = row.enabled === false;
        const text = target ? '确认启用步骤「' + (row.name || '') + '」？' : '确认停用步骤「' + (row.name || '') + '」？';
        if (!(await OB.confirm(text, '启停确认'))) {
            return;
        }
        try {
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + row.stepIndex, {
                method: 'PUT', body: JSON.stringify({ enabled: target })
            });
            OB.toast(target ? '已启用' : '已停用');
            await refreshAfterAction();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function deleteStep(row) {
        if (!requireUserStep(row)) {
            return;
        }
        if (!(await OB.confirm('确认删除步骤「' + (row.name || '') + '」？删除后不可恢复。', '删除步骤'))) {
            return;
        }
        try {
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + row.stepIndex, {
                method: 'DELETE'
            });
            OB.toast('已删除步骤');
            state.detailIndex = null;
            showList();
            await loadRows();
            renderRows();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function testStep(row) {
        if (!requireUserStep(row)) {
            return;
        }
        const msg = $('detailMsg');
        msg.textContent = '测试中…';
        try {
            // 类别 1 在初始化目录、3/4 按项目类型执行；内置类型 2 后端返回 400
            const result = await OB.api('/api/trigger-configs/' + row.configId + '/steps/'
                + row.stepIndex + '/test', { method: 'POST' });
            if (isVerifyStep(row) || result.statusCode !== undefined) {
                msg.textContent = '结果：' + (result.success ? '成功' : '失败')
                    + ' · HTTP 状态码=' + (result.statusCode === null || result.statusCode === undefined
                        ? '-' : result.statusCode)
                    + ' · 耗时=' + (result.elapsedMs === null || result.elapsedMs === undefined
                        ? '-' : result.elapsedMs) + 'ms'
                    + ' · 摘要=' + (result.excerpt || '').slice(0, 200)
                    + (result.message ? ' · ' + result.message : '');
            } else {
                msg.textContent = '结果：' + (result.success ? '成功' : '失败')
                    + ' · 退出码=' + result.exitCode + ' · 摘要=' + (result.excerpt || '').slice(0, 200);
            }
        } catch (e) {
            msg.textContent = e.message;
        }
    }

    /** 同类别内上移/下移：通过 PUT sortValue 与相邻步骤交换实现。 */
    async function moveStep(row, delta) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        const sameCategory = state.rows.filter(function (r) {
            return (r.stepCategory || 3) === (row.stepCategory || 3);
        }).sort(function (a, b) {
            return (a.sortValue || 0) - (b.sortValue || 0) || a.stepIndex - b.stepIndex;
        });
        const position = sameCategory.findIndex(function (r) { return r.id === row.id; });
        const neighbor = sameCategory[position + delta];
        if (position < 0 || !neighbor) {
            return;
        }
        if ((row.sortValue || 0) === (neighbor.sortValue || 0)) {
            OB.toast('相邻步骤排序值相同，请直接调整排序值', true);
            return;
        }
        try {
            const oldMoved = row.sortValue || 0;
            const oldNeighbor = neighbor.sortValue || 0;
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + row.stepIndex, {
                method: 'PUT', body: JSON.stringify({ sortValue: oldNeighbor })
            });
            const neighborIndex = await findStepIndexById(row.configId, neighbor.id);
            if (neighborIndex === null || neighborIndex === undefined) {
                throw new Error('相邻步骤不存在');
            }
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + neighborIndex, {
                method: 'PUT', body: JSON.stringify({ sortValue: oldMoved })
            });
            OB.toast('顺序已更新');
            await refreshAfterAction();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    /** 直接设置排序值（0–1000），由服务端重算统一 0 基序号。 */
    async function setSortValue(row, sortValue) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        const n = Number(sortValue);
        if (!Number.isInteger(n) || n < 0 || n > 1000) {
            OB.toast('排序值必须为 0-1000 的整数', true);
            return;
        }
        try {
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + row.stepIndex, {
                method: 'PUT', body: JSON.stringify({ sortValue: n })
            });
            OB.toast('排序值已更新');
            await refreshAfterAction();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    /* 复制配置到目标环境 */
    function pickEnvironment(currentEnvId) {
        return state.environments.filter(function (e) {
            return e.id !== currentEnvId && e.enabled !== false;
        });
    }

    function copyTargetEnv(row) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        const targets = pickEnvironment(row.environmentId);
        if (!targets.length) {
            OB.toast('没有可复制到的目标环境', true);
            return;
        }
        const body = '<div class="step-modal-hint">将当前配置及其步骤复制到目标环境；目标已存在同名配置时复制失败。</div>'
            + '<label style="margin-top:10px"><span class="form-label">目标环境</span>'
            + '<select data-field="target" class="form-select">'
            + targets.map(function (e) {
                return '<option value="' + e.id + '">' + esc(e.name) + '（' + esc(e.envKey || '') + '）</option>';
            }).join('') + '</select></label>'
            + '<div class="step-modal-error" data-role="copy-error"></div>';
        const modal = OB.modal({
            title: '复制配置到目标环境', size: 'sm', body: body,
            actions: [
                { label: '确定', kind: 'primary', onClick: function () { doCopy(modal, row); } },
                { label: '取消', onClick: function () { modal.close(); } }
            ]
        });
    }

    async function doCopy(modal, row) {
        const select = modal.element.querySelector('[data-field="target"]');
        const targetId = select ? Number(select.value) : null;
        const errorBox = modal.element.querySelector('[data-role="copy-error"]');
        if (!targetId) {
            if (errorBox) {
                errorBox.textContent = '请选择目标环境';
            }
            return;
        }
        try {
            await OB.api('/api/trigger-configs/' + row.configId + '/copy', {
                method: 'POST', body: JSON.stringify({ targetEnvironmentId: targetId })
            });
            OB.toast('复制配置成功');
            modal.close();
        } catch (e) {
            if (errorBox) {
                errorBox.textContent = '复制失败：' + (e.message || '目标配置已存在或配置不可读');
            }
            OB.toast('复制配置失败：' + e.message, true);
        }
    }

    /* ---------- 事件绑定 ---------- */

    function bindStaticEvents() {
        $('projectSearch').addEventListener('input', function () {
            state.projectKeyword = $('projectSearch').value;
            renderProjectChips();
        });
        $('refreshProjects').addEventListener('click', loadBaseData);
        $('stepNew').addEventListener('click', function () {
            openStepModal(null);
        });
        $('viewCommand').addEventListener('click', function () {
            const row = state.selectedKey ? findByKey(state.selectedKey) : (state.visibleRows[0] || null);
            openCommandModal(row);
        });
        $('detailBack').addEventListener('click', function () {
            setRouteFor(state.projectId, state.envFilter, null);
        });
        $('copyStepUrl').addEventListener('click', function () {
            OB.copyUrl(location.hash || '#/steps');
        });
        $('treeUp').addEventListener('click', function () {
            loadTree(state.tree.parent === null ? '' : state.tree.parent);
        });
        $('treeRefresh').addEventListener('click', function () {
            loadTree(state.tree.path || '');
        });
        $('copyRelPath').addEventListener('click', function () {
            OB.copyText(state.tree.path || '.');
        });
        $('copyAbsPath').addEventListener('click', function () {
            const path = absolutePath();
            if (path) {
                OB.copyText(path);
            }
        });
        $('useWorkdir').addEventListener('click', useTreeAsWorkdir);
        $('detailEdit').addEventListener('click', function () {
            if (state.detail) {
                openStepModal(state.detail.stepIndex);
            }
        });
        $('detailToggle').addEventListener('click', function () {
            if (state.detail) {
                toggleStep(state.detail);
            }
        });
        $('detailDelete').addEventListener('click', function () {
            if (state.detail) {
                deleteStep(state.detail);
            }
        });
        $('detailTest').addEventListener('click', function () {
            if (state.detail) {
                testStep(state.detail);
            }
        });
        $('detailMoveUp').addEventListener('click', function () {
            if (state.detail) {
                moveStep(state.detail, -1);
            }
        });
        $('detailMoveDown').addEventListener('click', function () {
            if (state.detail) {
                moveStep(state.detail, 1);
            }
        });
        $('detailViewCommand').addEventListener('click', function () {
            openCommandModal(state.detail);
        });
        $('detailCopyConfig').addEventListener('click', function () {
            copyTargetEnv(state.detail);
        });
        $('detailSortSave').addEventListener('click', function () {
            if (state.detail) {
                setSortValue(state.detail, Number($('detailSortValue').value) || 0);
            }
        });

        const body = $('stepBody');
        body.addEventListener('click', function (event) {
            const command = event.target.closest('[data-command]');
            if (command) {
                const row = findByKey(command.getAttribute('data-command'));
                if (row) {
                    state.selectedKey = row._key;
                    openCommandModal(row);
                }
                return;
            }
            const detail = event.target.closest('[data-detail]');
            if (detail) {
                const row = findByKey(detail.getAttribute('data-detail'));
                if (row) {
                    setRouteFor(state.projectId, row.environmentId, row.stepIndex);
                }
                return;
            }
            const edit = event.target.closest('[data-edit]');
            if (edit) {
                const row = findByKey(edit.getAttribute('data-edit'));
                if (row) {
                    openStepModal(row.stepIndex);
                }
            }
        });

        renderStatusChips();
        renderTypeChips();
    }

    init();
})();
