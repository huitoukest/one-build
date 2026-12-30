(function () {
    'use strict';

    const PAGE_SIZE = 20;
    const AUTH_TYPES = ['TOKEN', 'SSH_KEY', 'USERNAME_PASSWORD'];

    const state = {
        credentials: [],
        page: 1
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    function findCredential(id) {
        return state.credentials.find(function (item) {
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

    function refsHtml(projects) {
        const list = projects || [];
        if (!list.length) {
            return '<span class="hint">未引用</span>';
        }
        return '<div class="cr-refs">' + list.map(function (name) {
            return '<span class="cr-ref">' + esc(name) + '</span>';
        }).join('') + '</div>';
    }

    function renderTable() {
        const body = el('crBody');
        const items = state.credentials;
        const pages = Math.max(1, Math.ceil(items.length / PAGE_SIZE));
        if (state.page > pages) {
            state.page = pages;
        }
        const slice = items.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
        if (!slice.length) {
            body.innerHTML = '<tr><td colspan="6" class="hint">暂无凭证，点击「＋新增凭证」创建。</td></tr>';
        } else {
            body.innerHTML = slice.map(function (item) {
                const id = esc(item.id);
                return '<tr>'
                    + '<td class="cr-type">' + esc(item.authType) + '</td>'
                    + '<td>' + esc(item.name) + '</td>'
                    + '<td class="cr-owner">' + esc(ownerLabel(item))
                    + (OB.isSuperAdmin()
                        ? ' <button type="button" data-act="transfer" data-id="' + id + '">移交</button>' : '')
                    + '</td>'
                    + '<td class="cr-secret">' + esc(item.maskedValue || (item.hasSecret ? '********' : '—')) + '</td>'
                    + '<td>' + refsHtml(item.referenceProjects) + '</td>'
                    + '<td><div class="cr-actions">'
                    + '<button type="button" data-act="edit" data-id="' + id + '">编辑</button>'
                    + '<button type="button" data-act="test" data-id="' + id + '">测试</button>'
                    + '<button type="button" data-act="del" data-id="' + id + '">删除</button>'
                    + '</div></td></tr>';
            }).join('');
        }
        OB.pager(el('crPager'), {
            page: state.page,
            total: items.length,
            size: PAGE_SIZE,
            onChange: function (page) {
                state.page = page;
                renderTable();
            }
        });
    }

    async function loadCredentials() {
        el('crBody').innerHTML = OB.tableLoading(6, '正在加载凭证列表…');
        try {
            state.credentials = await OB.api('/api/credentials') || [];
        } catch (e) {
            el('crBody').innerHTML = '<tr><td colspan="6" class="hint error">'
                + esc(e.message || '凭证列表加载失败') + '</td></tr>';
            OB.toast(e.message || '凭证列表加载失败', true);
            return;
        }
        renderTable();
    }

    function openCredentialForm(item) {
        const isEdit = !!item;
        const authType = item ? item.authType : 'TOKEN';
        const typeControl = isEdit
            ? '<input id="crFType" type="text" value="' + esc(authType) + '" readonly>'
            : '<select id="crFType">' + AUTH_TYPES.map(function (type) {
                return '<option value="' + type + '"' + (type === authType ? ' selected' : '') + '>' + type + '</option>';
            }).join('') + '</select>';
        const showUsername = authType === 'USERNAME_PASSWORD' || authType === 'TOKEN';
        const usernameLabel = authType === 'TOKEN' ? '用户名（可选，默认 oauth2）' : '用户名';
        const usernameRow = '<div class="cr-form-field" id="crUserRow"'
            + (showUsername ? '' : ' style="display:none"') + '>'
            + '<label for="crFUsername">' + usernameLabel + '</label>'
            + '<input id="crFUsername" type="text" value="' + esc(item ? item.username : '') + '"></div>';
        const baseSecretHint = isEdit
            ? '留空表示不修改；已保存的值 AES-GCM 加密存储并脱敏展示。'
            : '值将 AES-GCM 加密存储并脱敏展示。';
        const sshSecretHint = ' SSH_KEY 请粘贴私钥全文（含 BEGIN / END 行；自动兼容常见粘贴格式，点击 ? 查看示例）。';
        const secretHint = baseSecretHint + (authType === 'SSH_KEY' ? sshSecretHint : '');
        const modal = OB.modal({
            title: isEdit ? '弹窗 · 编辑凭证' : '弹窗 · 新增凭证',
            body: '<div class="cr-form-field"><label for="crFType">类型</label>' + typeControl
                + (isEdit ? '<div class="hint">编辑时类型不可改</div>' : '') + '</div>'
                + '<div class="cr-form-field"><label for="crFName">名称</label>'
                + '<input id="crFName" type="text" value="' + esc(item ? item.name : '') + '"></div>'
                + usernameRow
                + '<div class="cr-form-field"><div class="cr-label-row"><label for="crFSecret">值</label>'
                + '<button type="button" id="crKeyHelp" class="cr-help-btn" title="查看标准私钥格式示例"'
                + ' aria-label="查看标准私钥格式示例"'
                + (authType === 'SSH_KEY' ? '' : ' style="display:none"') + '>?</button></div>'
                + '<input id="crFSecret" type="password" autocomplete="new-password" spellcheck="false">'
                + '<div class="hint" id="crFSecretHint">' + secretHint + '</div></div>'
                + '<div id="crFormErr" class="cr-modal-err"></div>',
            actions: [
                { label: '取消', onClick: function () { modal.close(); } },
                { label: '确定', kind: 'primary', onClick: function () {
                    const type = modal.element.querySelector('#crFType').value;
                    const body = {
                        name: modal.element.querySelector('#crFName').value.trim(),
                        authType: type,
                        username: (type === 'USERNAME_PASSWORD' || type === 'TOKEN')
                            ? modal.element.querySelector('#crFUsername').value.trim() : null,
                        secret: modal.element.querySelector('#crFSecret').value
                    };
                    const errBox = modal.element.querySelector('#crFormErr');
                    if (!body.name) {
                        errBox.textContent = '名称不能为空';
                        return;
                    }
                    if (!isEdit && !body.secret) {
                        errBox.textContent = '值不能为空';
                        return;
                    }
                    OB.api('/api/credentials' + (isEdit ? '/' + item.id : ''), {
                        method: isEdit ? 'PUT' : 'POST',
                        body: JSON.stringify(body)
                    }).then(function () {
                        modal.close();
                        OB.toast(isEdit ? '凭证已更新' : '凭证已创建');
                        loadCredentials();
                    }).catch(function (e) {
                        errBox.textContent = e.message || '保存失败';
                    });
                } }
            ]
        });
        const helpBtn = modal.element.querySelector('#crKeyHelp');
        if (helpBtn) {
            helpBtn.addEventListener('click', function () {
                openSshKeyHelp();
            });
        }
        if (!isEdit) {
            modal.element.querySelector('#crFType').addEventListener('change', function (event) {
                const type = event.target.value;
                const needUsername = type === 'USERNAME_PASSWORD' || type === 'TOKEN';
                modal.element.querySelector('#crUserRow').style.display = needUsername ? '' : 'none';
                const sshHelp = modal.element.querySelector('#crKeyHelp');
                if (sshHelp) {
                    sshHelp.style.display = type === 'SSH_KEY' ? '' : 'none';
                }
                const label = modal.element.querySelector('label[for="crFUsername"]');
                if (label) {
                    label.textContent = type === 'TOKEN' ? '用户名（可选，默认 oauth2）' : '用户名';
                }
                modal.element.querySelector('#crFSecretHint').textContent =
                    baseSecretHint + (type === 'SSH_KEY' ? sshSecretHint : '');
            });
        }
    }

    /** SSH 私钥标准格式示例弹窗（含常见可自动转换的粘贴格式说明）。 */
    function openSshKeyHelp() {
        const example = '-----BEGIN OPENSSH PRIVATE KEY-----\n'
            + 'b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtz\n'
            + '（此处为示例正文，请替换为你的私钥内容）\n'
            + '-----END OPENSSH PRIVATE KEY-----';
        const help = OB.modal({
            title: 'SSH 私钥标准格式示例',
            size: 'sm',
            body: '<div class="cr-key-help">'
                + '<p>请粘贴<strong>私钥</strong>全文（不是 .pub 公钥），首尾保留 BEGIN / END 行：</p>'
                + '<pre class="cr-key-example">' + esc(example) + '</pre>'
                + '<p>同样支持 PEM 格式，例如 <code>-----BEGIN RSA PRIVATE KEY-----</code>、'
                + '<code>EC PRIVATE KEY</code>、<code>PRIVATE KEY</code>。</p>'
                + '<ul>'
                + '<li>自动规范化常见粘贴问题：Windows 换行、BOM、缺少末尾换行、多行被折叠为单行、'
                + '字面量 \\n 换行。</li>'
                + '<li>不支持 PuTTY <code>.ppk</code> 或公钥；保存后仅脱敏展示，不显示明文。</li>'
                + '</ul></div>',
            actions: [{ label: '知道了', onClick: function () { help.close(); } }]
        });
    }

    async function testCredential(item) {
        try {
            const result = await OB.api('/api/credentials/' + item.id + '/test', { method: 'POST' });
            const modal = OB.modal({
                title: '凭证测试结果 · ' + item.name,
                body: '<div class="cr-test-result">' + esc(result && result.message ? result.message : '测试完成')
                    + '</div>',
                actions: [{ label: '关闭', onClick: function () { modal.close(); } }]
            });
        } catch (e) {
            OB.toast(e.message || '测试失败', true);
        }
    }

    async function deleteCredential(item) {
        if (!(await OB.confirm('确认删除凭证「' + item.name + '」？被引用时会被拒绝。', '删除凭证'))) {
            return;
        }
        try {
            await OB.api('/api/credentials/' + item.id, { method: 'DELETE' });
            OB.toast('凭证已删除');
            loadCredentials();
        } catch (e) {
            if (e.code === 4004) {
                OB.toast('该凭证被项目或环境引用，禁止删除', true);
            } else {
                OB.toast(e.message || '删除失败', true);
            }
        }
    }

    function bindEvents() {
        el('crNew').addEventListener('click', function () {
            openCredentialForm(null);
        });
        el('crBody').addEventListener('click', function (event) {
            const button = event.target.closest ? event.target.closest('button[data-act]') : null;
            if (!button) {
                return;
            }
            const item = findCredential(button.getAttribute('data-id'));
            if (!item) {
                return;
            }
            const act = button.getAttribute('data-act');
            if (act === 'edit') {
                openCredentialForm(item);
            } else if (act === 'test') {
                testCredential(item);
            } else if (act === 'del') {
                deleteCredential(item);
            } else if (act === 'transfer') {
                OB.openOwnershipTransfer('CREDENTIAL', item.id, item.ownerName, loadCredentials, item.ownerId);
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
        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
        });
        OB.ensureRoute('credentials');
        await loadCredentials();
    }

    init();
})();
