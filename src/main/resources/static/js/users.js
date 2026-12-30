(function () {
    'use strict';

    const MIN_PASSWORD_LENGTH = 8;
    let usersCache = [];

    function el(id) {
        return OB.el(id);
    }

    function setUserError(message) {
        const box = el('usUserMsg');
        if (box) {
            box.textContent = message || '';
        }
    }

    function roleLabel(role) {
        const name = String(role || '').toUpperCase();
        if (name === 'SUPER_ADMIN') {
            return 'SUPER_ADMIN（超级管理员）';
        }
        if (name === 'ADMIN') {
            return 'ADMIN（普通管理员）';
        }
        return name === 'USER' ? 'USER（普通用户）' : name;
    }

    function ownerLabel(user) {
        if (user.ownerName) {
            return user.ownerName;
        }
        return Number(user.ownerId) === 0 ? '超管/系统' : ('管理员 #' + user.ownerId);
    }

    function canManageRow(user) {
        if (user.role === 'SUPER_ADMIN') {
            return false;
        }
        if (OB.isSuperAdmin()) {
            return true;
        }
        // 服务端已按 owner_id 过滤：普通管理员只会收到归属本人的 USER
        return user.role === 'USER';
    }

    function renderOwnerOptions() {
        const select = el('usNewOwner');
        if (!select) {
            return;
        }
        const current = select.value || '0';
        const admins = usersCache.filter(function (item) {
            return String(item.role || '').toUpperCase() === 'ADMIN' && item.enabled;
        });
        select.innerHTML = ['<option value="0">超管/系统</option>'].concat(admins.map(function (admin) {
            return '<option value="' + admin.id + '">' + OB.escapeHtml(admin.username) + '（ADMIN）</option>';
        })).join('');
        if (current && Array.prototype.some.call(select.options, function (opt) {
            return opt.value === current;
        })) {
            select.value = current;
        }
    }

    function renderUsers(users) {
        usersCache = users || [];
        renderOwnerOptions();
        const body = el('usUserBody');
        if (!usersCache.length) {
            body.innerHTML = '<tr><td colspan="6" class="hint">暂无用户</td></tr>';
            return;
        }
        body.innerHTML = usersCache.map(function (user) {
            const role = String(user.role || '').toUpperCase();
            const status = user.enabled ? OB.badge('ENABLED') : OB.badge('DISABLED');
            let actions;
            if (role === 'SUPER_ADMIN') {
                actions = '<span class="hint">超管账号由启动配置管理（不可改密/禁用/降级）</span>';
            } else if (!canManageRow(user)) {
                actions = '<span class="hint">无权限管理</span>';
            } else {
                actions = '<button type="button" data-reset="' + user.id + '">重置密码</button>'
                    + ' <button type="button" data-toggle="' + user.id + '">'
                    + (user.enabled ? '禁用' : '启用') + '</button>';
                if (OB.isSuperAdmin()) {
                    actions += ' <button type="button" data-role="' + user.id + '">调整角色</button>';
                    if (role === 'USER') {
                        actions += ' <button type="button" data-owner="' + user.id + '">归属</button>';
                    }
                }
            }
            return '<tr><td>' + OB.escapeHtml(user.username) + '</td>'
                + '<td>' + OB.escapeHtml(roleLabel(role)) + '</td>'
                + '<td>' + OB.escapeHtml(ownerLabel(user)) + '</td>'
                + '<td>' + status + '</td>'
                + '<td>' + OB.fmtTime(user.createdAt) + '</td>'
                + '<td><div class="us-user-actions">' + actions + '</div></td></tr>';
        }).join('');
        bindRowActions(body);
    }

    function bindRowActions(body) {
        function findUser(attr) {
            return function (button) {
                const id = button.getAttribute(attr);
                return usersCache.find(function (item) {
                    return String(item.id) === String(id);
                });
            };
        }
        Array.prototype.forEach.call(body.querySelectorAll('button[data-reset]'), function (button) {
            button.addEventListener('click', function () {
                const user = findUser('data-reset')(button);
                if (user) {
                    openResetPasswordModal(user);
                }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('button[data-toggle]'), function (button) {
            button.addEventListener('click', function () {
                const user = findUser('data-toggle')(button);
                if (user) {
                    toggleUser(user);
                }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('button[data-role]'), function (button) {
            button.addEventListener('click', function () {
                const user = findUser('data-role')(button);
                if (user) {
                    openRoleModal(user);
                }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('button[data-owner]'), function (button) {
            button.addEventListener('click', function () {
                const user = findUser('data-owner')(button);
                if (user) {
                    openOwnerModal(user);
                }
            });
        });
    }

    async function loadUsers() {
        el('usUserBody').innerHTML = OB.tableLoading(6, '正在加载用户列表…');
        try {
            const users = await OB.api('/api/users') || [];
            renderUsers(users);
        } catch (e) {
            el('usUserBody').innerHTML = '<tr><td colspan="6" class="hint error">'
                + OB.escapeHtml(e.message || '加载失败') + '</td></tr>';
        }
    }

    async function addUser() {
        setUserError('');
        const username = el('usNewUsername').value.trim();
        const password = el('usNewPassword').value;
        if (!username) {
            setUserError('请输入用户名');
            return;
        }
        if (!password || password.length < MIN_PASSWORD_LENGTH) {
            setUserError('初始密码长度不能少于 8 位');
            return;
        }
        const payload = { username: username, password: password };
        if (OB.isSuperAdmin() && el('usNewRole')) {
            payload.role = el('usNewRole').value;
            if (payload.role === 'USER' && el('usNewOwner')) {
                payload.ownerId = Number(el('usNewOwner').value || '0');
            }
        }
        try {
            await OB.api('/api/users', {
                method: 'POST',
                body: JSON.stringify(payload)
            });
            el('usNewUsername').value = '';
            el('usNewPassword').value = '';
            OB.toast('用户已添加');
            await loadUsers();
        } catch (e) {
            setUserError(e.message || '添加失败');
        }
    }

    function openResetPasswordModal(user) {
        const box = OB.modal({
            title: '重置密码 - ' + user.username,
            body: '<div class="us-form-field"><label for="usResetPwd">新密码（至少 8 位）</label>'
                + '<input id="usResetPwd" type="password" autocomplete="new-password"></div>'
                + '<div id="usResetErr" class="us-pwd-err" role="alert"></div>',
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认重置', kind: 'primary', onClick: async function () {
                        const input = box.element.querySelector('#usResetPwd');
                        const err = box.element.querySelector('#usResetErr');
                        const newPassword = input ? input.value : '';
                        if (!newPassword || newPassword.length < MIN_PASSWORD_LENGTH) {
                            if (err) {
                                err.textContent = '新密码长度不能少于 8 位';
                            }
                            return;
                        }
                        try {
                            await OB.api('/api/users/' + user.id + '/password', {
                                method: 'PUT',
                                body: JSON.stringify({ newPassword: newPassword })
                            });
                            box.close();
                            OB.toast('密码已重置，该用户需重新登录');
                        } catch (e) {
                            if (err) {
                                err.textContent = e.message || '重置失败';
                            }
                        }
                    }
                }
            ]
        });
    }

    function openRoleModal(user) {
        const current = String(user.role || 'USER').toUpperCase() === 'ADMIN' ? 'ADMIN' : 'USER';
        const box = OB.modal({
            title: '调整角色 - ' + user.username,
            body: '<div class="us-form-field"><label for="usRoleSelect">角色</label>'
                + '<select id="usRoleSelect">'
                + '<option value="USER"' + (current === 'USER' ? ' selected' : '') + '>USER（普通用户）</option>'
                + '<option value="ADMIN"' + (current === 'ADMIN' ? ' selected' : '') + '>ADMIN（普通管理员）</option>'
                + '</select></div>'
                + '<div id="usRoleErr" class="us-pwd-err" role="alert"></div>',
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认调整', kind: 'primary', onClick: async function () {
                        const select = box.element.querySelector('#usRoleSelect');
                        const err = box.element.querySelector('#usRoleErr');
                        const role = select ? select.value : 'USER';
                        try {
                            await OB.api('/api/users/' + user.id + '/role', {
                                method: 'PUT',
                                body: JSON.stringify({ role: role })
                            });
                            box.close();
                            OB.toast('角色已调整，该用户需重新登录');
                            await loadUsers();
                        } catch (e) {
                            if (err) {
                                err.textContent = e.message || '调整失败';
                            }
                        }
                    }
                }
            ]
        });
    }

    function openOwnerModal(user) {
        const admins = usersCache.filter(function (item) {
            return String(item.role || '').toUpperCase() === 'ADMIN' && item.enabled;
        });
        const current = String(user.ownerId === undefined ? 0 : user.ownerId);
        let options = '<option value="0"' + (current === '0' ? ' selected' : '') + '>超管/系统</option>';
        options += admins.map(function (admin) {
            return '<option value="' + admin.id + '"' + (String(admin.id) === current ? ' selected' : '')
                + '>' + OB.escapeHtml(admin.username) + '（ADMIN）</option>';
        }).join('');
        const box = OB.modal({
            title: '分配归属 - ' + user.username,
            body: '<div class="us-form-field"><label for="usOwnerSelect">归属普通管理员</label>'
                + '<select id="usOwnerSelect">' + options + '</select></div>'
                + '<div id="usOwnerErr" class="us-pwd-err" role="alert"></div>',
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认分配', kind: 'primary', onClick: async function () {
                        const select = box.element.querySelector('#usOwnerSelect');
                        const err = box.element.querySelector('#usOwnerErr');
                        const ownerId = Number(select ? select.value : 0);
                        try {
                            await OB.api('/api/users/' + user.id + '/owner', {
                                method: 'PUT',
                                body: JSON.stringify({ ownerId: ownerId })
                            });
                            box.close();
                            OB.toast('归属已更新');
                            await loadUsers();
                        } catch (e) {
                            if (err) {
                                err.textContent = e.message || '分配失败';
                            }
                        }
                    }
                }
            ]
        });
    }

    async function toggleUser(user) {
        const target = !user.enabled;
        if (!target && !(await OB.confirm('确认禁用用户 ' + user.username
            + '？禁用后该用户现有会话立即失效。', '禁用用户'))) {
            return;
        }
        try {
            await OB.api('/api/users/' + user.id, {
                method: 'PUT',
                body: JSON.stringify({ enabled: target })
            });
            OB.toast(target ? '用户已启用' : '用户已禁用');
            await loadUsers();
        } catch (e) {
            OB.toast(e.message, true);
        }
    }

    function bindEvents() {
        el('usAddUser').addEventListener('click', addUser);
        ['usNewUsername', 'usNewPassword'].forEach(function (id) {
            el(id).addEventListener('input', function () {
                if (el('usUserMsg').textContent) {
                    setUserError('');
                }
            });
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
        const roleField = el('usNewRoleField');
        const ownerField = el('usNewOwnerField');
        if (!OB.isSuperAdmin()) {
            if (roleField) {
                roleField.style.display = 'none';
            }
            if (ownerField) {
                ownerField.style.display = 'none';
            }
            el('usAddTitle').textContent = '添加本人归属的普通用户';
        }
        if (OB.isAdmin()) {
            await loadUsers();
        }
        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
        });
        OB.ensureRoute('users');
    }

    init();
})();
