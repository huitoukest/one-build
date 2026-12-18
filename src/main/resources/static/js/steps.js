(function () {
    'use strict';

    const PAGE_SIZE = 20;
    const STATUS_CHIPS = [
        ['all', '全部'], ['none', '未执行'], ['success', '成功'], ['failed', '失败']
    ];
    const TYPE_CHIPS = [
        ['all', '全部', false], ['SCRIPT', 'SCRIPT', false],
        ['HTTP', 'HTTP（Sprint3）', true], ['JENKINS', 'JENKINS（Sprint3）', true]
    ];
    const FAILED_STATUSES = ['FAILED', 'TIMEOUT', 'CONFLICT', 'INTERRUPTED'];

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
        init: null,                // 当前项目+环境的初始化钩子视图
        rows: [],                  // 步骤视图行（附加 configId/environmentId/environmentName/_key）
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
            state.rows.sort(function (a, b) { return a.stepIndex - b.stepIndex; });
            await loadExecStatus();
        } catch (e) {
            state.config = null;
            state.configId = null;
            state.rows = [];
            OB.toast(e.message, true);
        }
        renderConfigMsg();
        await loadInit();
    }

    async function loadInit() {
        state.init = null;
        if (state.configId) {
            try {
                const data = await OB.api('/api/trigger-configs/' + state.configId + '/init');
                state.init = data.init || null;
            } catch (e) {
                state.init = null;
            }
        }
        renderInit();
    }

    function renderInit() {
        const canEdit = !!state.configId;
        $('initSave').disabled = !canEdit;
        $('initDelete').disabled = !canEdit || !state.init;
        const msg = $('initMsg');
        if (!state.projectId || state.envFilter === 'all') {
            msg.textContent = '请选择项目与具体环境后再配置初始化钩子';
        } else if (!state.configId) {
            msg.textContent = '请先新增步骤创建触发配置，再配置初始化钩子';
        } else {
            msg.textContent = state.init
                ? '初始化钩子已配置，先于合并与全部步骤执行' : '尚未配置初始化钩子，保存后先于合并执行';
        }
        const init = state.init || {};
        $('initEnabled').checked = init.enabled === undefined ? true : !!init.enabled;
        $('initName').value = init.name || '初始化';
        $('initCommand').value = init.command || '';
        $('initShell').value = init.shell || 'auto';
        $('initWorkdir').value = init.workdir || '.';
        $('initTimeout').value = init.timeoutSeconds || 300;
        $('initEnv').value = envText(init.env || {});
    }

    async function saveInit() {
        if (!state.configId) {
            OB.toast('请先新增步骤创建触发配置', true);
            return;
        }
        const payload = {
            name: $('initName').value.trim() || '初始化',
            command: $('initCommand').value,
            shell: $('initShell').value || 'auto',
            workdir: $('initWorkdir').value.trim() || '.',
            env: parseEnv($('initEnv').value),
            timeoutSeconds: Number($('initTimeout').value) || 300,
            enabled: $('initEnabled').checked
        };
        try {
            state.init = await OB.api('/api/trigger-configs/' + state.configId + '/init', {
                method: 'PUT', body: JSON.stringify(payload)
            });
            renderInit();
            OB.toast('初始化钩子已保存');
        } catch (e) {
            OB.toast('保存失败：' + e.message, true);
        }
    }

    async function deleteInit() {
        if (!state.configId) {
            return;
        }
        if (!await OB.confirm('确认删除初始化钩子？删除后触发任务将不再执行。')) {
            return;
        }
        try {
            await OB.api('/api/trigger-configs/' + state.configId + '/init', { method: 'DELETE' });
            state.init = null;
            renderInit();
            OB.toast('初始化钩子已删除');
        } catch (e) {
            OB.toast('删除失败：' + e.message, true);
        }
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
                    state.execMap[envId + ':' + s.stepIndex] = s.status;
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
            const title = item[2] ? ' title="HTTP/JENKINS 步骤在 Sprint3 开放"' : '';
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
            if (state.typeFilter !== 'all' && (row.stepType || 'SCRIPT') !== state.typeFilter) {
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
            body.innerHTML = '<tr><td colspan="8" class="hint">请选择项目与环境后加载</td></tr>';
            $('stepsPager').innerHTML = '';
            return;
        }
        const rows = filteredRows();
        state.visibleRows = rows;
        if (!rows.length) {
            body.innerHTML = '<tr><td colspan="8" class="hint">暂无步骤（可调整筛选条件或新增步骤）</td></tr>';
            $('stepsPager').innerHTML = '';
            return;
        }
        const pages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
        if (state.page > pages) {
            state.page = pages;
        }
        const slice = rows.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
        body.innerHTML = slice.map(function (row) {
            const index = state.rows.indexOf(row);
            const envTag = state.envFilter === 'all'
                ? '<span class="env-tag">' + esc(row.environmentName || '') + '</span>' : '';
            const selected = state.selectedKey === row._key ? ' selected' : '';
            const exec = execStatusOf(row);
            const execText = exec === 'success' ? ' · 成功' : (exec === 'failed' ? ' · 失败' : '');
            return '<tr' + selected + '>'
                + '<td class="col-order">' + (index + 1) + '</td>'
                + '<td class="col-index">' + index + '</td>'
                + '<td class="step-name">' + esc(row.name || '') + envTag
                + '<span class="env-tag">' + esc(execText) + '</span></td>'
                + '<td class="col-type">' + esc(row.stepType || 'SCRIPT') + '</td>'
                + '<td><span class="mono command-cell" data-command="' + esc(row._key) + '">'
                + esc(row.command || '') + '</span></td>'
                + '<td class="col-timeout">' + (row.timeoutSeconds || 0) + 's</td>'
                + '<td class="col-enabled">' + (row.enabled === false ? '否' : '是') + '</td>'
                + '<td class="col-actions"><div class="row-actions">'
                + '<button type="button" data-detail="' + esc(row._key) + '">详情</button>'
                + '<button type="button" data-edit="' + esc(row._key) + '">编辑</button>'
                + '<button type="button" data-cmd="' + esc(row._key) + '">查看命令</button>'
                + '</div></td></tr>';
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
        $('detailTitle').textContent = '步骤详情 — ' + (project ? project.name : '')
            + ' / ' + (row.environmentName || '') + ' / ' + (row.name || '')
            + '（序号 ' + row.stepIndex + '，0 基）';
        $('detailCommand').textContent = '# ' + (row.name || '')
            + '\n' + (row.command || '')
            + '\n工作目录：' + (row.workdir || '.');
        $('detailMeta').innerHTML = [
            ['添加人', row.createdBy || '-'],
            ['添加时间', OB.fmtTime(row.createdAt)],
            ['环境', row.environmentName || '-'],
            ['类型', row.stepType || 'SCRIPT'],
            ['超时', (row.timeoutSeconds || 0) + 's'],
            ['启用', row.enabled === false ? '否' : '是']
        ].map(function (kv) {
            return '<div class="k">' + esc(kv[0]) + '</div><div>' + esc(kv[1]) + '</div>';
        }).join('');
        $('detailToggle').textContent = row.enabled === false ? '启用' : '停用';
        $('detailSortValue').value = row.stepIndex + 1;
        $('detailMsg').textContent = '';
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
            ['OB_STEP_*', '前序步骤结果注入：OB_STEP_0_OUTPUT / OB_STEP_0_STATUS / …', ''],
            ['步骤自定义', '步骤 env 变量（最高优先级）', '']
        ];
        return '<div>示例 ${API_BASE} 解析顺序（后者覆盖前者；步骤自定义最高）：</div>'
            + '<ol>' + layers.map(function (layer, i) {
                return '<li>' + (i + 1) + '. <b>' + esc(layer[0]) + '</b> — '
                    + esc(layer[1])
                    + (layer[2] ? '<div class="env-meta env-keys">' + esc(layer[2]) + '</div>' : '')
                    + '</li>';
            }).join('') + '</ol>'
            + '<div class="env-meta">15. 个人环境变量支持一行一个配置；步骤引用优先级：'
            + '个人（该环境）> 环境默认 > 操作系统默认 — 04-环境 / 04.3 / 03.1 / 03.2</div>';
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
            + '预算：单变量 8000 字符、总量 24KB；表达式错误直接失败。'
            + '</div>'
            + '<div class="step-modal-rules">'
            + '12. URL hash 深链：#/steps/{projectId}/{environmentId}/{stepIndex}，登录后回跳 — 全页<br>'
            + '3. 忙碌项目置灰禁止操作；被运行中或历史任务引用的资源禁止删除 — 01-项目 / 04-环境 / 05-凭证'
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
        const sortValue = editing ? (row.stepIndex + 1) : (state.rows.length + 1);
        const treeEntries = (state.tree && state.tree.entries) || [];
        const treeHtml = treeEntries.length
            ? treeEntries.map(treeEntryHtml).join('')
            : '<span class="step-modal-hint">加载中…</span>';
        const body = '<div class="step-form-grid">'
            + '<label><span class="form-label required">步骤名</span>'
            + '<input data-field="name" class="form-control" value="' + esc(row ? row.name : '') + '" placeholder="如：编译 / 执行"></label>'
            + '<label><span class="form-label">类型</span><select data-field="type" class="form-select">'
            + '<option value="SCRIPT" selected>SCRIPT</option>'
            + '<option value="HTTP" disabled>HTTP（Sprint3）</option>'
            + '<option value="JENKINS" disabled>JENKINS（Sprint3）</option></select></label>'
            + '<label class="step-form-full"><span class="form-label required">命令</span>'
            + '<textarea data-field="command" class="step-command-input form-control" placeholder="mvn -q -DskipTests package">'
            + esc(row ? row.command : '') + '</textarea></label>'
            + '<label><span class="form-label">单步超时(秒)</span>'
            + '<input data-field="timeout" class="form-control" type="number" min="1" value="'
            + (row ? (row.timeoutSeconds || 600) : 600) + '"></label>'
            + '<label><span class="form-label">排序值（≥1，升序）</span>'
            + '<input data-field="sort" class="form-control" type="number" min="1" value="' + sortValue + '"></label>'
            + '<details class="step-form-full"><summary>高级（工作目录 / Shell / 轮询 / 步骤变量）</summary>'
            + '<div class="step-form-grid" style="margin-top:10px">'
            + '<label><span class="form-label">工作目录（相对工作空间）</span>'
            + '<input data-field="workdir" class="form-control" value="' + esc(row ? (row.workdir || '.') : '.') + '"></label>'
            + '<label><span class="form-label">Shell</span><select data-field="shell" class="form-select">'
            + ['auto', 'bash', 'sh', 'cmd', 'powershell'].map(function (sh) {
                const sel = (row && row.shell === sh) || (!row && sh === 'auto') ? ' selected' : '';
                return '<option value="' + sh + '"' + sel + '>' + sh + '</option>';
            }).join('') + '</select></label>'
            + '<label><span class="form-label">轮询间隔(秒)</span>'
            + '<input data-field="poll" class="form-control" type="number" min="0" value="'
            + (row ? (row.pollIntervalSeconds || 0) : 2) + '"></label>'
            + '<label class="step-form-full"><span class="form-label">步骤变量（每行 KEY=VALUE，值支持 SpEL）</span>'
            + '<textarea data-field="env" class="form-control" placeholder="API_BASE=http://example.com">'
            + esc(envText(row ? row.env : null)) + '</textarea></label>'
            + '</div></details>'
            + '<div class="step-form-full"><span class="form-label">工作空间目录树（点击复制相对路径）</span>'
            + '<div class="step-modal-tree">' + treeHtml + '</div>'
            + '<div class="step-modal-hint">路径以工程根目录为起点；点击行右侧「复制路径」复制相对路径。</div></div>'
            + '</div>'
            + '<div class="step-modal-rules">'
            + '18. 步骤排序值为 ≥1 的 int，默认按排序值升序排列；序号从 0 开始；新增按排序值插入后 reorder — 03-步骤 / 03.3 / 全页<br>'
            + '15. 步骤变量优先级：个人（该环境）> 环境默认 > 操作系统默认；步骤自定义最高 — 03.1 / 03.2'
            + '</div>'
            + '<div class="step-modal-error" data-role="error"></div>';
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
        bindTreeCopy(modal.element);
        // 从列表直接点“新增步骤”时 state.tree 可能尚未加载，打开后主动拉取并回填
        loadTree('').then(function () { fillModalTree(modal); });
        return modal;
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
        const name = value('name').trim() || 'step';
        const sortValue = Math.max(1, Number(value('sort')) || 1);
        const payload = {
            name: name,
            stepType: 'SCRIPT',
            command: value('command'),
            shell: value('shell') || 'auto',
            workdir: value('workdir').trim() || '.',
            env: parseEnv(value('env')),
            timeoutSeconds: Number(value('timeout')) || 600,
            pollIntervalSeconds: Number(value('poll')) || 0,
            enabled: stepIndex === null ? true : undefined
        };
        if (payload.enabled === undefined) {
            delete payload.enabled;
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
                OB.toast('已保存步骤');
            } else {
                const created = await OB.api('/api/trigger-configs/' + configId + '/steps', {
                    method: 'POST', body: JSON.stringify(payload)
                });
                await reorderAfterInsert(configId, created.id, sortValue);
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

    async function fetchStepIds(configId) {
        const steps = await OB.api('/api/trigger-configs/' + configId + '/steps');
        return steps.map(function (s) { return s.id; });
    }

    async function reorderAfterInsert(configId, newId, sortValue) {
        const ids = await fetchStepIds(configId);
        const others = ids.filter(function (id) { return id !== newId; });
        const position = Math.max(0, Math.min(others.length, sortValue - 1));
        others.splice(position, 0, newId);
        await OB.api('/api/trigger-configs/' + configId + '/steps/order', {
            method: 'PUT', body: JSON.stringify({ stepIds: others })
        });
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

    async function toggleStep(row) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        const target = row.enabled === false;
        const text = target ? '确认启用步骤「' + (row.name || '') + '」？' : '确认停用步骤「' + (row.name || '') + '」？';
        if (!(await OB.confirm(text, '启停确认'))) {
            return;
        }
        try {
            const payload = {
                name: row.name, stepType: row.stepType || 'SCRIPT', command: row.command || '',
                shell: row.shell || 'auto', workdir: row.workdir || '.', env: row.env || {},
                timeoutSeconds: row.timeoutSeconds || 600,
                pollIntervalSeconds: row.pollIntervalSeconds || 0, enabled: target
            };
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/' + row.stepIndex, {
                method: 'PUT', body: JSON.stringify(payload)
            });
            OB.toast(target ? '已启用' : '已停用');
            await refreshAfterAction();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function deleteStep(row) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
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
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        const msg = $('detailMsg');
        msg.textContent = '测试中…';
        try {
            const result = await OB.api('/api/trigger-configs/' + row.configId + '/steps/'
                + row.stepIndex + '/test', { method: 'POST' });
            msg.textContent = '结果：' + (result.success ? '成功' : '失败')
                + ' · 退出码=' + result.exitCode + ' · 摘要=' + (result.excerpt || '').slice(0, 200);
        } catch (e) {
            msg.textContent = e.message;
        }
    }

    async function moveStep(row, delta) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        try {
            const ids = await fetchStepIds(row.configId);
            const position = ids.indexOf(row.id);
            const target = position + delta;
            if (position < 0 || target < 0 || target >= ids.length) {
                return;
            }
            const temp = ids[position];
            ids[position] = ids[target];
            ids[target] = temp;
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/order', {
                method: 'PUT', body: JSON.stringify({ stepIds: ids })
            });
            OB.toast('顺序已更新');
            await refreshAfterAction();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    async function setSortValue(row, sortValue) {
        if (!row || !row.configId) {
            OB.toast('请先保存配置', true);
            return;
        }
        try {
            const ids = await fetchStepIds(row.configId);
            const others = ids.filter(function (id) { return id !== row.id; });
            const position = Math.max(0, Math.min(others.length, sortValue - 1));
            others.splice(position, 0, row.id);
            await OB.api('/api/trigger-configs/' + row.configId + '/steps/order', {
                method: 'PUT', body: JSON.stringify({ stepIds: others })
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
        $('initSave').addEventListener('click', saveInit);
        $('initDelete').addEventListener('click', deleteInit);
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
                setSortValue(state.detail, Number($('detailSortValue').value) || 1);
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
