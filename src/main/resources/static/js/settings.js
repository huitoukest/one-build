(function () {
    'use strict';

    const MIN_PASSWORD_LENGTH = 8;
    const DEFAULT_SESSION_MINUTES = 8 * 60;
    let usersCache = [];

    function el(id) {
        return OB.el(id);
    }

    function roleLabel(roles) {
        const list = roles || [];
        if (!list.length) {
            return '—';
        }
        const names = list.map(function (role) {
            return String(role).replace(/^ROLE_/, '');
        });
        return names.map(function (name) {
            if (name === 'ADMIN') {
                return 'ADMIN（管理员）';
            }
            return name === 'USER' ? 'USER（普通用户）' : name;
        }).join('、');
    }

    function setUserError(message) {
        const box = el('stUserMsg');
        if (box) {
            box.textContent = message || '';
        }
    }

    function renderUsers(users) {
        usersCache = users || [];
        const body = el('stUserBody');
        if (!usersCache.length) {
            body.innerHTML = '<tr><td colspan="5" class="hint">暂无用户</td></tr>';
            return;
        }
        body.innerHTML = usersCache.map(function (user) {
            const isAdminRole = String(user.role || '').toUpperCase() === 'ADMIN';
            const status = user.enabled ? OB.badge('ENABLED') : OB.badge('DISABLED');
            const actions = isAdminRole
                ? '<span class="hint">管理员账号请在左侧修改密码</span>'
                : '<button type="button" data-reset="' + user.id + '">重置密码</button>'
                    + ' <button type="button" data-toggle="' + user.id + '">'
                    + (user.enabled ? '禁用' : '启用') + '</button>';
            return '<tr><td>' + OB.escapeHtml(user.username) + '</td>'
                + '<td>' + OB.escapeHtml(isAdminRole ? 'ADMIN（管理员）' : 'USER（普通用户）') + '</td>'
                + '<td>' + status + '</td>'
                + '<td>' + OB.fmtTime(user.createdAt) + '</td>'
                + '<td><div class="st-user-actions">' + actions + '</div></td></tr>';
        }).join('');
        Array.prototype.forEach.call(body.querySelectorAll('button[data-reset]'), function (button) {
            button.addEventListener('click', function () {
                const user = usersCache.find(function (item) {
                    return String(item.id) === button.getAttribute('data-reset');
                });
                if (user) {
                    openResetPasswordModal(user);
                }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('button[data-toggle]'), function (button) {
            button.addEventListener('click', function () {
                const user = usersCache.find(function (item) {
                    return String(item.id) === button.getAttribute('data-toggle');
                });
                if (user) {
                    toggleUser(user);
                }
            });
        });
    }

    async function loadUsers() {
        el('stUserBody').innerHTML = OB.tableLoading(5, '正在加载用户列表…');
        try {
            const users = await OB.api('/api/users') || [];
            renderUsers(users);
        } catch (e) {
            el('stUserBody').innerHTML = '<tr><td colspan="5" class="hint error">'
                + OB.escapeHtml(e.message || '加载失败') + '</td></tr>';
        }
    }

    async function addUser() {
        setUserError('');
        const username = el('stNewUsername').value.trim();
        const password = el('stNewPassword').value;
        if (!username) {
            setUserError('请输入用户名');
            return;
        }
        if (!password || password.length < MIN_PASSWORD_LENGTH) {
            setUserError('初始密码长度不能少于 8 位');
            return;
        }
        try {
            await OB.api('/api/users', {
                method: 'POST',
                body: JSON.stringify({ username: username, password: password })
            });
            el('stNewUsername').value = '';
            el('stNewPassword').value = '';
            OB.toast('用户已添加');
            await loadUsers();
        } catch (e) {
            setUserError(e.message || '添加失败');
        }
    }

    function openResetPasswordModal(user) {
        const box = OB.modal({
            title: '重置密码 - ' + user.username,
            body: '<div class="st-form-field"><label for="stResetPwd">新密码（至少 8 位）</label>'
                + '<input id="stResetPwd" type="password" autocomplete="new-password"></div>'
                + '<div id="stResetErr" class="st-pwd-err" role="alert"></div>',
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '确认重置', kind: 'primary', onClick: async function () {
                        const input = box.element.querySelector('#stResetPwd');
                        const err = box.element.querySelector('#stResetErr');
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

    function fillAccount(user) {
        el('stUsername').textContent = user.username || user.name || '—';
        el('stRole').textContent = roleLabel(user.roles);
        const minutes = Number(user.sessionTimeoutMinutes);
        const hours = (isFinite(minutes) && minutes > 0 ? minutes : DEFAULT_SESSION_MINUTES) / 60;
        const hoursText = Number.isInteger(hours) ? String(hours) : hours.toFixed(2);
        el('stSession').textContent = '超时 ' + hoursText + ' 小时';
    }

    function setError(message) {
        el('stPwdErr').textContent = message || '';
    }

    async function changePassword() {
        const oldPassword = el('stOld').value;
        const newPassword = el('stNew').value;
        const confirm = el('stConfirm').value;
        setError('');
        if (!oldPassword) {
            setError('请输入原密码');
            return;
        }
        if (!newPassword || newPassword.length < MIN_PASSWORD_LENGTH) {
            setError('新密码长度不能少于 8 位');
            return;
        }
        if (newPassword !== confirm) {
            setError('新密码与确认密码不一致');
            return;
        }
        try {
            await OB.api('/api/auth/password', {
                method: 'POST',
                body: JSON.stringify({ oldPassword: oldPassword, newPassword: newPassword })
            });
            OB.clearReturnTo();
            OB.toast('密码已修改，请重新登录');
            location.href = '/login.html';
        } catch (e) {
            if (e.code === 4011 || e.code === 401) {
                setError('原密码错误，请重新输入');
            } else {
                setError(e.message || '修改失败，请重试');
            }
        }
    }

    function bindEvents() {
        el('stSavePwd').addEventListener('click', changePassword);
        el('stAddUser').addEventListener('click', addUser);
        el('stLogout').addEventListener('click', function () {
            OB.logout();
        });
        [el('stNew'), el('stConfirm')].forEach(function (input) {
            input.addEventListener('input', function () {
                if (el('stPwdErr').textContent) {
                    setError('');
                }
            });
        });
        ['stNewUsername', 'stNewPassword'].forEach(function (id) {
            el(id).addEventListener('input', function () {
                if (el('stUserMsg').textContent) {
                    setUserError('');
                }
            });
        });
    }

    async function init() {
        let user;
        try {
            user = await OB.requireLogin();
        } catch (e) {
            return;
        }
        fillAccount(user || {});
        OB.bindSidebar();
        OB.renderBreadcrumb();
        bindEvents();
        if (OB.isAdmin()) {
            el('stUsersPanel').style.display = '';
            await loadUsers();
        }
        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
        });
        OB.ensureRoute('settings');
    }

    init();
})();
