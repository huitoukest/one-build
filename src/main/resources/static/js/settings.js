(function () {
    'use strict';

    const MIN_PASSWORD_LENGTH = 8;
    const DEFAULT_SESSION_MINUTES = 8 * 60;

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
            if (name === 'SUPER_ADMIN') {
                return 'SUPER_ADMIN（超级管理员）';
            }
            if (name === 'ADMIN') {
                return 'ADMIN（普通管理员）';
            }
            return name === 'USER' ? 'USER（普通用户）' : name;
        }).join('、');
    }

    function fillAccount(user) {
        el('stUsername').textContent = user.username || user.name || '—';
        el('stRole').textContent = roleLabel(user.roles);
        const superAdmin = OB.isSuperAdmin();
        const pwdSection = el('stPwdSection');
        const pwdHint = el('stSuperAdminPwdHint');
        if (pwdSection && pwdHint) {
            pwdSection.style.display = superAdmin ? 'none' : '';
            pwdHint.style.display = superAdmin ? '' : 'none';
        }
        const minutes = Number(user.sessionTimeoutMinutes);
        const hours = (isFinite(minutes) && minutes > 0 ? minutes : DEFAULT_SESSION_MINUTES) / 60;
        const hoursText = Number.isInteger(hours) ? String(hours) : hours.toFixed(2);
        el('stSession').textContent = '超时 ' + hoursText + ' 小时';
    }

    function setError(message) {
        el('stPwdErr').textContent = message || '';
    }

    async function changePassword() {
        if (OB.isSuperAdmin()) {
            setError('超级管理员密码仅来自配置文件启动配置，不可在此修改');
            return;
        }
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
        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
        });
        OB.ensureRoute('settings');
    }

    init();
})();
