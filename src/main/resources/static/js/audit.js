(function () {
    'use strict';

    const SIZE = 20;
    const DETAIL_LIMIT = 90;
    const ACTION_STYLES = {
        FORCE_CANCEL: 'au-badge-danger',
        CLEANUP: 'au-badge-warn',
        DELETE: 'au-badge-danger',
        TEST_STEP: 'au-badge-warn'
    };
    const VALID_ACTIONS = ['CREATE', 'UPDATE', 'DELETE', 'TEST_STEP',
        'FORCE_CANCEL', 'CLEANUP', 'TOGGLE', 'RESET_PASSWORD', 'LOGIN'];
    const VALID_TARGET_TYPES = ['PROJECT', 'ENVIRONMENT', 'CREDENTIAL', 'CONFIG', 'STEP',
        'TASK', 'USER', 'BRANCH', 'CLEANUP_POLICY', 'VERIFY_CONFIG',
        'TRIGGER_RULE', 'TOKEN'];

    const state = {
        page: 0,
        action: '',
        targetType: '',
        keyword: '',
        from: '',
        to: '',
        total: 0
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    function ensureOption(select, value, known) {
        if (!value || known.indexOf(value) >= 0) {
            return;
        }
        const option = document.createElement('option');
        option.value = value;
        option.textContent = value;
        select.appendChild(option);
    }

    function syncInputs() {
        ensureOption(el('auAction'), state.action, VALID_ACTIONS);
        ensureOption(el('auTargetType'), state.targetType, VALID_TARGET_TYPES);
        el('auAction').value = state.action;
        el('auTargetType').value = state.targetType;
        el('auKeyword').value = state.keyword;
        el('auFrom').value = state.from;
        el('auTo').value = state.to;
    }

    function readInputs() {
        state.action = el('auAction').value;
        state.targetType = el('auTargetType').value;
        state.keyword = el('auKeyword').value.trim();
        state.from = el('auFrom').value.trim();
        state.to = el('auTo').value.trim();
        state.page = 0;
    }

    function writeRoute() {
        const params = new URLSearchParams();
        if (state.action) { params.set('action', state.action); }
        if (state.targetType) { params.set('targetType', state.targetType); }
        if (state.keyword) { params.set('keyword', state.keyword); }
        if (state.from) { params.set('from', state.from); }
        if (state.to) { params.set('to', state.to); }
        if (state.page > 0) { params.set('page', String(state.page)); }
        const path = 'audit-logs' + (params.toString() ? '?' + params.toString() : '');
        OB.setRoute(path, true);
    }

    function readRoute() {
        const raw = OB.route() || 'audit-logs';
        const index = raw.indexOf('?');
        const params = new URLSearchParams(index >= 0 ? raw.slice(index + 1) : '');
        state.action = params.get('action') || '';
        state.targetType = params.get('targetType') || '';
        state.keyword = params.get('keyword') || '';
        state.from = params.get('from') || '';
        state.to = params.get('to') || '';
        const page = Number(params.get('page') || 0);
        state.page = Number.isFinite(page) && page > 0 ? Math.floor(page) : 0;
        syncInputs();
    }

    function detailHtml(text) {
        const value = text === null || text === undefined ? '' : String(text);
        if (!value) {
            return '<span class="hint">-</span>';
        }
        if (value.length <= DETAIL_LIMIT) {
            return esc(value);
        }
        return '<span class="au-detail-short">' + esc(value.slice(0, DETAIL_LIMIT)) + '…</span>'
            + '<span class="au-detail-full" style="display:none">' + esc(value) + '</span>'
            + '<button type="button" class="au-detail-toggle" data-toggle-detail="1">展开</button>';
    }

    function actionBadge(action) {
        const key = String(action || '');
        const cls = ACTION_STYLES[key] || '';
        return '<span class="ob-badge ' + cls + '">' + esc(key || '-') + '</span>';
    }

    function render(items) {
        const body = el('auBody');
        if (!items.length) {
            body.innerHTML = '<tr><td colspan="7" class="hint">暂无审计日志</td></tr>';
        } else {
            body.innerHTML = items.map(function (item) {
                return '<tr>'
                    + '<td class="au-time">' + esc(OB.fmtTime(item.createdAt)) + '</td>'
                    + '<td>' + esc(item.actor || '-') + '</td>'
                    + '<td>' + actionBadge(item.action) + '</td>'
                    + '<td>' + esc(item.targetType || '-') + '</td>'
                    + '<td class="mono">' + esc(item.targetId === null || item.targetId === undefined
                        ? '-' : item.targetId) + '</td>'
                    + '<td class="au-detail">' + detailHtml(item.detail) + '</td>'
                    + '<td class="mono">' + esc(item.ip || '-') + '</td>'
                    + '</tr>';
            }).join('');
        }
        Array.prototype.forEach.call(body.querySelectorAll('[data-toggle-detail]'), function (button) {
            button.addEventListener('click', function () {
                const row = button.closest('td');
                const short = row.querySelector('.au-detail-short');
                const full = row.querySelector('.au-detail-full');
                if (!short || !full) {
                    return;
                }
                const expanded = full.style.display !== 'none';
                full.style.display = expanded ? 'none' : '';
                short.style.display = expanded ? '' : 'none';
                button.textContent = expanded ? '展开' : '收起';
            });
        });
        OB.pager(el('auPager'), {
            page: state.page + 1,
            total: state.total,
            size: SIZE,
            onChange: function (page) {
                state.page = Math.max(0, page - 1);
                writeRoute();
                load();
            }
        });
    }

    async function load() {
        el('auBody').innerHTML = OB.tableLoading(7, '正在加载审计日志…');
        el('auPager').innerHTML = '';
        const params = new URLSearchParams({
            page: String(state.page),
            size: String(SIZE)
        });
        if (state.action) { params.set('action', state.action); }
        if (state.targetType) { params.set('targetType', state.targetType); }
        if (state.keyword) { params.set('keyword', state.keyword); }
        if (state.from) { params.set('from', state.from); }
        if (state.to) { params.set('to', state.to); }
        try {
            const data = await OB.api('/api/audit-logs?' + params.toString());
            state.total = data.total || 0;
            state.page = data.page || 0;
            render(data.items || []);
        } catch (e) {
            state.total = 0;
            el('auBody').innerHTML = '<tr><td colspan="7" class="hint error">加载失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    function bindEvents() {
        el('auSearch').addEventListener('click', function () {
            readInputs();
            writeRoute();
            load();
        });
        el('auReset').addEventListener('click', function () {
            state.action = '';
            state.targetType = '';
            state.keyword = '';
            state.from = '';
            state.to = '';
            state.page = 0;
            syncInputs();
            writeRoute();
            load();
        });
        ['auKeyword', 'auFrom', 'auTo'].forEach(function (id) {
            el(id).addEventListener('keydown', function (event) {
                if (event.key === 'Enter') {
                    readInputs();
                    writeRoute();
                    load();
                }
            });
        });
        ['auAction', 'auTargetType'].forEach(function (id) {
            el(id).addEventListener('change', function () {
                readInputs();
                writeRoute();
                load();
            });
        });
        window.addEventListener('hashchange', function () {
            readRoute();
            load();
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
        OB.ensureRoute('audit-logs');
        readRoute();
        await load();
    }

    init();
})();
