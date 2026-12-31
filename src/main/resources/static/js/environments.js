(function () {
    'use strict';

    const PAGE_SIZE = 20;
    // 环境 key 允许字母/数字/点/下划线/中划线（与 EnvironmentService.KEY_PATTERN 一致，最长 64）
    const ENV_KEY_PATTERN = /^[A-Za-z0-9._-]{1,64}$/;
    // 变量 key 遵循 PersonalEnvService.KEY_PATTERN
    const VAR_KEY_PATTERN = /^[A-Za-z_][A-Za-z0-9_]*$/;

    const state = {
        environments: [],
        page: 1,
        personalEnvId: null,
        personalEnv: {}
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    function findEnv(id) {
        return state.environments.find(function (item) {
            return item.id === Number(id);
        });
    }

    function ownerLabel(item) {
        const owner = item || {};
        if (owner.ownerName) {
            return String(owner.ownerName);
        }
        const id = Number(owner.ownerId);
        return id === 0 || !Number.isFinite(id) ? '超管/系统' : ('#' + owner.ownerId);
    }

    /** envJson 既可能是 JSON 对象字符串，也可能是 "K=V, K2=V2" 文本。 */
    function parseEnv(value) {
        const map = {};
        if (!value) {
            return map;
        }
        if (typeof value === 'object') {
            Object.keys(value).forEach(function (key) {
                map[key] = String(value[key] === null || value[key] === undefined ? '' : value[key]);
            });
            return map;
        }
        const text = String(value).trim();
        if (text.charAt(0) === '{') {
            try {
                const parsed = JSON.parse(text);
                Object.keys(parsed).forEach(function (key) {
                    map[key] = String(parsed[key] === null || parsed[key] === undefined ? '' : parsed[key]);
                });
                return map;
            } catch (e) {
                return map;
            }
        }
        text.split(/[,\n]/).forEach(function (part) {
            const seg = part.trim();
            if (!seg) {
                return;
            }
            const pos = seg.indexOf('=');
            if (pos > 0) {
                map[seg.slice(0, pos).trim()] = seg.slice(pos + 1).trim();
            }
        });
        return map;
    }

    function envText(map) {
        return Object.keys(map || {}).map(function (key) {
            return key + '=' + map[key];
        }).join(', ') || '—';
    }

    function envLines(map) {
        return Object.keys(map || {}).map(function (key) {
            return key + '=' + map[key];
        }).join('\n');
    }

    function parseLines(text) {
        const map = {};
        String(text || '').split(/\r?\n/).forEach(function (line) {
            const seg = line.trim();
            if (!seg) {
                return;
            }
            const pos = seg.indexOf('=');
            if (pos > 0) {
                map[seg.slice(0, pos).trim()] = seg.slice(pos + 1).trim();
            }
        });
        return map;
    }

    function buildBody(item, form) {
        const body = {
            name: form.name,
            envKey: form.envKey,
            description: form.description,
            env: form.env,
            enabled: item ? item.enabled !== false : true,
            adminOnly: !!form.adminOnly,
            sortNo: item ? item.sortNo : state.environments.length + 1
        };
        if (item) {
            body.targetHost = item.targetHost || null;
            body.targetPort = item.targetPort || null;
            body.targetUser = item.targetUser || null;
            body.targetCredentialId = item.targetCredentialId || null;
            body.knownHostsPolicy = item.knownHostsPolicy || null;
        }
        return body;
    }

    function renderTable() {
        const body = el('evBody');
        const items = state.environments;
        const pages = Math.max(1, Math.ceil(items.length / PAGE_SIZE));
        if (state.page > pages) {
            state.page = pages;
        }
        const slice = items.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
        if (!slice.length) {
            body.innerHTML = '<tr><td colspan="7" class="hint">暂无环境，点击「＋新增环境」创建。</td></tr>';
        } else {
            body.innerHTML = slice.map(function (item) {
                const id = esc(item.id);
                const enabled = item.enabled !== false;
                return '<tr>'
                    + '<td class="ev-key">' + esc(item.envKey) + '</td>'
                    + '<td>' + esc(item.name)
                    + (item.adminOnly === true
                        ? ' <span class="ob-badge warn ev-admin-only">仅管理员</span>' : '')
                    + '</td>'
                    + '<td class="ev-owner">' + esc(ownerLabel(item))
                    + (OB.isSuperAdmin()
                        ? ' <button type="button" data-act="transfer" data-id="' + id + '">移交</button>' : '')
                    + '</td>'
                    + '<td class="ev-desc">' + esc(item.description || '—') + '</td>'
                    + '<td class="ev-vars">' + esc(envText(parseEnv(item.envJson))) + '</td>'
                    + '<td>' + OB.badge(enabled ? 'ENABLED' : 'DISABLED') + '</td>'
                    + '<td><div class="ev-actions">'
                    + '<button type="button" data-act="edit" data-id="' + id + '">编辑</button>'
                    + '<button type="button" data-act="toggle" data-id="' + id + '">'
                    + (enabled ? '停用' : '启用') + '</button>'
                    + '<button type="button" data-act="del" data-id="' + id + '">删除</button>'
                    + '</div></td></tr>';
            }).join('');
        }
        OB.pager(el('evPager'), {
            page: state.page,
            total: items.length,
            size: PAGE_SIZE,
            onChange: function (page) {
                state.page = page;
                renderTable();
            }
        });
    }

    async function loadEnvironments() {
        el('evBody').innerHTML = OB.tableLoading(7, '正在加载环境列表…');
        try {
            state.environments = await OB.api('/api/environments') || [];
        } catch (e) {
            el('evBody').innerHTML = '<tr><td colspan="7" class="hint error">'
                + esc(e.message || '环境列表加载失败') + '</td></tr>';
            OB.toast(e.message || '环境列表加载失败', true);
            return;
        }
        renderTable();
        fillPersonalSelect();
        if (state.personalEnvId && !findEnv(state.personalEnvId)) {
            state.personalEnvId = null;
            state.personalEnv = {};
            renderTargetValues(null);
        }
        applyRemoteDeferUi();
    }

    /** 无环境可选时「配置环境变量」置灰（远程/依赖 UI 延迟绑定）。 */
    function applyRemoteDeferUi() {
        const button = el('evPersonalConfig');
        const select = el('evPersonalSelect');
        if (button && select) {
            button.disabled = !select.value || state.environments.length === 0;
        }
    }

    function fillPersonalSelect() {
        const select = el('evPersonalSelect');
        if (!select) {
            return;
        }
        const current = state.personalEnvId;
        select.innerHTML = '<option value="">请选择环境</option>' + state.environments.map(function (item) {
            return '<option value="' + esc(item.id) + '">' + esc(item.key || item.envKey || item.name) + '</option>';
        }).join('');
        if (current && findEnv(current)) {
            select.value = String(current);
        } else {
            select.value = '';
        }
    }

    /** 渲染当前环境的个人变量列表（key = value 展示）。 */
    function renderTargetValues(data) {
        const box = el('evPersonalList');
        if (!box) {
            return;
        }
        const env = (data && data.env) || {};
        state.personalEnv = env;
        const keys = Object.keys(env);
        if (!keys.length) {
            box.className = 'ev-personal-list hint';
            box.textContent = state.personalEnvId ? '该环境暂无个人变量，点击「配置环境变量」新增。' : '请先选择环境';
            return;
        }
        box.className = 'ev-personal-list';
        box.innerHTML = keys.map(function (key) {
            return '<span class="ev-personal-item"><span class="ev-pk">' + esc(key) + '</span>= '
                + esc(env[key]) + '</span>';
        }).join('');
    }

    async function loadPersonalEnv(environmentId) {
        state.personalEnvId = environmentId;
        if (!environmentId) {
            renderTargetValues(null);
            return;
        }
        const box = el('evPersonalList');
        if (box) {
            box.className = 'ev-personal-list hint';
            box.innerHTML = OB.loading('正在加载个人变量…');
        }
        try {
            const data = await OB.api('/api/environments/' + environmentId + '/personal-env');
            if (state.personalEnvId !== environmentId) {
                return;
            }
            renderTargetValues(data);
        } catch (e) {
            OB.toast(e.message || '个人变量加载失败', true);
        }
    }

    /** 选择目标环境弹窗（R1 能力 pickEnvironment / copyTargetEnv 保留）。 */
    function pickEnvironment(title, environments) {
        return new Promise(function (resolve) {
            const options = (environments || []).map(function (item) {
                return '<option value="' + esc(item.id) + '">' + esc(item.envKey || item.name) + '</option>';
            }).join('');
            const modal = OB.modal({
                title: title || '选择环境',
                body: '<label><span>环境</span><select id="copyTargetEnv" class="ev-pick-select">'
                    + options + '</select></label>',
                actions: [
                    { label: '取消', onClick: function () { modal.close(); resolve(null); } },
                    { label: '确定', kind: 'primary', onClick: function () {
                        const value = modal.element.querySelector('#copyTargetEnv').value;
                        modal.close();
                        resolve(value ? Number(value) : null);
                    } }
                ]
            });
        });
    }

    function openEnvForm(item) {
        const isEdit = !!item;
        const map = isEdit ? parseEnv(item.envJson) : {};
        const modal = OB.modal({
            title: isEdit ? '弹窗 · 编辑环境' : '弹窗 · 新增环境',
            body: '<div class="ev-form-field"><label for="evFKey">key</label>'
                + '<input id="evFKey" type="text" value="' + esc(item ? item.envKey : '') + '"'
                + (isEdit ? ' readonly' : '') + '>'
                + '<div class="hint">' + (isEdit ? '环境被引用后 key 不可修改' : '全局唯一，形如 env-dev') + '</div></div>'
                + '<div class="ev-form-field"><label for="evFName">名称</label>'
                + '<input id="evFName" type="text" value="' + esc(item ? item.name : '') + '"></div>'
                + '<div class="ev-form-field ev-admin-only-field">'
                + '<label for="evAdminOnly"><input id="evAdminOnly" type="checkbox"'
                + (isEdit && item.adminOnly === true ? ' checked' : '') + '>仅管理员可见/可部署</label>'
                + '<div class="hint">勾选后普通用户不可见、不可部署（如生产环境）；'
                + '超管全量可见可管，普通管理员仅可见/可管理归属本人的环境。</div></div>'
                + '<div class="ev-form-field"><label for="evFDesc">说明</label>'
                + '<input id="evFDesc" type="text" value="' + esc(item ? item.description : '') + '"></div>'
                + '<div class="ev-form-field"><label for="evFVars">默认变量（每行 KEY=VALUE）</label>'
                + '<textarea id="evFVars">' + esc(envLines(map)) + '</textarea>'
                + '<div class="hint">例如 OB_ENV=dev、LOG_LEVEL=info；保存后写入环境默认变量。</div></div>'
                + '<div id="evFormErr" class="ev-modal-err"></div>',
            actions: [
                { label: '取消', onClick: function () { modal.close(); } },
                { label: '确定', kind: 'primary', onClick: function () {
                    const form = {
                        name: modal.element.querySelector('#evFName').value.trim(),
                        envKey: modal.element.querySelector('#evFKey').value.trim(),
                        description: modal.element.querySelector('#evFDesc').value.trim(),
                        env: parseLines(modal.element.querySelector('#evFVars').value),
                        adminOnly: modal.element.querySelector('#evAdminOnly').checked
                    };
                    const errBox = modal.element.querySelector('#evFormErr');
                    if (!form.name || !form.envKey) {
                        errBox.textContent = 'key 与名称不能为空';
                        return;
                    }
                    if (!ENV_KEY_PATTERN.test(form.envKey)) {
                        errBox.textContent = 'key 仅支持字母、数字、点、下划线、中划线，且不超过 64 字符';
                        return;
                    }
                    const badKey = Object.keys(form.env).find(function (key) {
                        return !VAR_KEY_PATTERN.test(key);
                    });
                    if (badKey) {
                        errBox.textContent = '默认变量 key 非法：' + badKey;
                        return;
                    }
                    OB.api('/api/environments' + (isEdit ? '/' + item.id : ''), {
                        method: isEdit ? 'PUT' : 'POST',
                        body: JSON.stringify(buildBody(item, form))
                    }).then(function () {
                        modal.close();
                        OB.toast(isEdit ? '环境已更新' : '环境已创建');
                        loadEnvironments();
                    }).catch(function (e) {
                        errBox.textContent = e.message || '保存失败';
                    });
                } }
            ]
        });
    }

    async function toggleEnv(item) {
        const target = item.enabled === false ? '启用' : '停用';
        if (!(await OB.confirm('确认' + target + '环境「' + item.name + '」？', '启停确认'))) {
            return;
        }
        try {
            await OB.api('/api/environments/' + item.id, {
                method: 'PUT',
                body: JSON.stringify({
                    name: item.name,
                    envKey: item.envKey,
                    description: item.description,
                    env: parseEnv(item.envJson),
                    enabled: item.enabled === false,
                    adminOnly: item.adminOnly === true,
                    sortNo: item.sortNo,
                    targetHost: item.targetHost || null,
                    targetPort: item.targetPort || null,
                    targetUser: item.targetUser || null,
                    targetCredentialId: item.targetCredentialId || null,
                    knownHostsPolicy: item.knownHostsPolicy || null
                })
            });
            OB.toast('环境已' + target);
            loadEnvironments();
        } catch (e) {
            OB.toast(e.message || '操作失败', true);
        }
    }

    async function deleteEnv(item) {
        if (!(await OB.confirm('确认删除环境「' + item.name + '」？被引用时会被拒绝。', '删除环境'))) {
            return;
        }
        try {
            await OB.api('/api/environments/' + item.id, { method: 'DELETE' });
            OB.toast('环境已删除');
            if (state.personalEnvId === item.id) {
                state.personalEnvId = null;
                state.personalEnv = {};
                renderTargetValues(null);
            }
            loadEnvironments();
        } catch (e) {
            if (e.code === 4009 || e.code === 4004) {
                OB.toast('该环境被项目或步骤引用，禁止删除', true);
            } else {
                OB.toast(e.message || '删除失败', true);
            }
        }
    }

    function rowHtml(key, value) {
        return '<tr class="ev-env-row">'
            + '<td><input type="text" class="ev-row-key" value="' + esc(key) + '"></td>'
            + '<td><input type="text" class="ev-row-val" value="' + esc(value) + '"></td>'
            + '<td><button type="button" data-act="del-row">删除</button></td></tr>';
    }

    function openPersonalEnvModal() {
        const env = state.personalEnv || {};
        const rows = Object.keys(env).map(function (key) {
            return rowHtml(key, env[key]);
        }).join('');
        const modal = OB.modal({
            title: '弹窗 · 配置环境变量（本工程）',
            size: 'lg',
            body: '<div class="hint" style="margin-bottom:10px">一行一个变量（KEY = VALUE）；按当前所选环境保存。</div>'
                + '<table class="ev-env-rows"><thead><tr><th>KEY</th><th>VALUE</th><th style="width:80px">操作</th></tr></thead>'
                + '<tbody id="evEnvRows">' + (rows || rowHtml('', '')) + '</tbody></table>'
                + '<div class="ev-row-tools"><button type="button" id="evAddRow">新增一行</button></div>'
                + '<div class="ev-rules" style="margin-top:8px;color:var(--ob-muted);font-size:var(--fs-sm)">'
                + '个人环境变量支持一行一个配置；步骤引用优先级：个人（该环境） > 环境默认 > 操作系统默认。</div>'
                + '<div id="evEnvErr" class="ev-modal-err"></div>',
            actions: [
                { label: '取消', onClick: function () { modal.close(); } },
                { label: '确定', kind: 'primary', onClick: function () {
                    const result = {};
                    const errBox = modal.element.querySelector('#evEnvErr');
                    Array.prototype.forEach.call(modal.element.querySelectorAll('.ev-env-row'), function (row) {
                        const key = row.querySelector('.ev-row-key').value.trim();
                        const value = row.querySelector('.ev-row-val').value;
                        if (!key) {
                            return;
                        }
                        if (!VAR_KEY_PATTERN.test(key)) {
                            errBox.textContent = 'KEY 非法：' + key;
                            return;
                        }
                        result[key] = value;
                    });
                    if (errBox.textContent) {
                        return;
                    }
                    OB.api('/api/environments/' + state.personalEnvId + '/personal-env', {
                        method: 'PUT',
                        body: JSON.stringify({ env: result })
                    }).then(function (data) {
                        modal.close();
                        OB.toast('个人环境变量已保存');
                        renderTargetValues(data);
                    }).catch(function (e) {
                        errBox.textContent = e.message || '保存失败';
                    });
                } }
            ]
        });
        modal.element.querySelector('#evAddRow').addEventListener('click', function () {
            const tbody = modal.element.querySelector('#evEnvRows');
            tbody.insertAdjacentHTML('beforeend', rowHtml('', ''));
        });
        modal.element.querySelector('#evEnvRows').addEventListener('click', function (event) {
            const button = event.target.closest ? event.target.closest('[data-act="del-row"]') : null;
            if (button) {
                const row = button.closest('.ev-env-row');
                if (row) {
                    row.remove();
                }
            }
        });
    }

    function bindEvents() {
        el('evNew').addEventListener('click', function () {
            openEnvForm(null);
        });
        el('evBody').addEventListener('click', function (event) {
            const button = event.target.closest ? event.target.closest('button[data-act]') : null;
            if (!button) {
                return;
            }
            const item = findEnv(button.getAttribute('data-id'));
            if (!item) {
                return;
            }
            const act = button.getAttribute('data-act');
            if (act === 'edit') {
                openEnvForm(item);
            } else if (act === 'toggle') {
                toggleEnv(item);
            } else if (act === 'del') {
                deleteEnv(item);
            } else if (act === 'transfer') {
                OB.openOwnershipTransfer('ENVIRONMENT', item.id, item.ownerName, loadEnvironments, item.ownerId);
            }
        });
        el('evPersonalSelect').addEventListener('change', function (event) {
            const value = event.target.value;
            loadPersonalEnv(value ? Number(value) : null).then(applyRemoteDeferUi);
        });
        el('evPersonalConfig').addEventListener('click', async function () {
            let id = Number(el('evPersonalSelect').value) || null;
            if (!id) {
                id = await pickEnvironment('选择要配置的环境', state.environments);
                if (!id) {
                    return;
                }
                el('evPersonalSelect').value = String(id);
                await loadPersonalEnv(id);
                applyRemoteDeferUi();
            }
            openPersonalEnvModal();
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
        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
        });
        OB.ensureRoute('environments');
        await loadEnvironments();
    }

    init();
})();
