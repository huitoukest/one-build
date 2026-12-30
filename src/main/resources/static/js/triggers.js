(function () {
    'use strict';

    const SIZE = 20;
    const SUBTABS = ['triggers', 'trigger-history', 'trigger-tokens', 'trigger-webhook', 'trigger-openapi'];
    const EVENT_TYPES = ['PUSH', 'TAG', 'MR_MERGED', 'CRON', 'SVN_COMMIT'];

    /** 6 段 Cron 预置（服务端默认时区执行）。 */
    const CRON_PRESETS = [
        { label: '每分钟', expression: '0 * * * * *' },
        { label: '每5分钟', expression: '0 */5 * * * *' },
        { label: '每15分钟', expression: '0 */15 * * * *' },
        { label: '每小时整点', expression: '0 0 * * * *' },
        { label: '每日02:00', expression: '0 0 2 * * *' },
        { label: '工作日09:00', expression: '0 0 9 * * 1-5' },
        { label: '每周一09:00', expression: '0 0 9 * * 1' },
        { label: '每月1日09:00', expression: '0 0 9 1 * *' }
    ];

    const RESULT_BADGES = {
        TASK_CREATED: ['已创建任务', 'ok'],
        BUSY_SKIPPED: ['忙碌跳过', 'warn'],
        UNMATCHED: ['未匹配', 'off'],
        SIGNATURE_FAILED: ['验签失败', 'bad'],
        AUTH_FAILED: ['鉴权失败', 'bad'],
        DEDUP_SKIPPED: ['去重跳过', 'off'],
        ERROR: ['异常', 'bad']
    };

    const SOURCE_LABELS = {
        WEBHOOK: 'WEBHOOK',
        CRON: 'CRON',
        OPEN_API: 'OPEN_API',
        MANUAL: 'MANUAL',
        SVN_POLL: 'SVN_POLL'
    };

    const SCOPE_LABELS = {
        GLOBAL: '全局（glo_）',
        PROJECT: '项目（pro_）',
        ENVIRONMENT: '环境（env_）'
    };

    const SNIPPET_LABELS = {
        github: 'GitHub',
        gitlab: 'GitLab',
        gitee: 'Gitee',
        gitea: 'Gitea',
        generic: '通用 HTTP',
        openapi: '开放 API'
    };
    const SNIPPET_KEYS = Object.keys(SNIPPET_LABELS);

    const WEBHOOK_DOCS = {
        github: {
            title: 'GitHub',
            endpoint: '/api/webhooks/github',
            auth: '在 Webhook 的 Secret 字段填入令牌值；服务端验证 X-Hub-Signature-256（sha256=<hex>，HMAC-SHA256 原始请求体，常量时间比较）。GitHub 不支持自定义 Authorization 头。',
            events: '选择 Push events、Create/Delete 不适用；标签事件通过 Push events 的 refs/tags/* 识别；PR merged 通过 Pull requests 事件识别。'
        },
        gitlab: {
            title: 'GitLab',
            endpoint: '/api/webhooks/gitlab',
            auth: '在 Secret token 字段填入令牌值，服务端验证 X-Gitlab-Token（常量时间比较，兼容旧版本）；GitLab ≥ 17.0 支持自定义请求头，也可改用 Authorization: Bearer <token>。推荐 Secret token。',
            events: '选择 Push events、Tag push events 与 Merge request events（仅 merged 动作触发）。'
        },
        gitee: {
            title: 'Gitee',
            endpoint: '/api/webhooks/gitee',
            auth: '密码模式：X-Gitee-Token 填令牌值（常量时间比较）；签名模式：X-Gitee-Timestamp + X-Gitee-Token（HMAC-SHA256，时间戳误差 ±1 小时）。不支持自定义 Authorization 头。',
            events: '选择 Push / Tag push / Pull Request（仅 merged）事件。'
        },
        generic: {
            title: '通用 HTTP',
            endpoint: '/api/webhooks/generic',
            auth: '必须携带 Authorization: Bearer <token>（经典 Bearer 模式）；仅接受 Bearer 头，不接受其他自定义鉴权头或 URL 参数。',
            events: '归一化 JSON 提交 project / environment / event / ref / commit / actor / deliveryId 等字段；支持 push、tag、MR(PR) merged。'
        }
    };

    const state = {
        subtab: 'triggers',
        platform: 'github',
        baseLoaded: false,
        basePromise: null,
        environments: [],
        projects: [],
        rules: { page: 0, keyword: '', environmentId: '', projectId: '', eventType: '', enabled: '' },
        history: { page: 0, ruleId: '', source: '', eventType: '', result: '', keyword: '', from: '', to: '' },
        tokens: { page: 0, keyword: '', scopeType: '', status: '', token: '' },
        rulesCache: [],
        tokensCache: [],
        historyCache: []
    };

    function el(id) {
        return OB.el(id);
    }

    function esc(value) {
        return OB.escapeHtml(value);
    }

    function ownerLabel(item) {
        const owner = item || {};
        if (owner.ownerName) {
            return String(owner.ownerName);
        }
        const id = Number(owner.ownerId);
        return id === 0 || !Number.isFinite(id) ? '超管/系统' : ('#' + owner.ownerId);
    }

    function optionHtml(value, label, selected, emptyLabel) {
        if (value === '' || value === null || value === undefined) {
            return '<option value="">' + esc(emptyLabel || '全部') + '</option>';
        }
        return '<option value="' + esc(value) + '"' + (String(selected) === String(value) ? ' selected' : '') + '>'
            + esc(label) + '</option>';
    }

    function selectOptions(list, selected, emptyLabel) {
        return '<option value="">' + esc(emptyLabel || '不绑定') + '</option>'
            + (list || []).map(function (item) {
                return optionHtml(item.id, item.name, selected, '');
            }).join('');
    }

    function resultBadge(result) {
        const item = RESULT_BADGES[String(result || '')] || [result || '-', 'off'];
        return '<span class="ob-badge ' + item[1] + '">' + esc(item[0]) + '</span>';
    }

    function scopeBadge(scopeType, tokenPrefix) {
        const prefix = String(tokenPrefix || '').toLowerCase();
        const type = String(scopeType || (prefix.indexOf('glo') === 0 ? 'GLOBAL'
            : (prefix.indexOf('pro') === 0 ? 'PROJECT' : (prefix.indexOf('env') === 0 ? 'ENVIRONMENT' : ''))));
        let label = type || '-';
        let cls = 'info';
        if (type === 'GLOBAL') {
            label = '全局';
            cls = 'info';
        } else if (type === 'PROJECT') {
            label = '项目';
            cls = 'ok';
        } else if (type === 'ENVIRONMENT') {
            label = '环境';
            cls = 'warn';
        }
        return '<span class="ob-badge ' + cls + '">' + esc(label) + '</span>';
    }

    function tokenStatusBadge(status) {
        const key = String(status || 'ACTIVE');
        if (key === 'ACTIVE') {
            return '<span class="ob-badge ok">启用</span>';
        }
        if (key === 'EXPIRED') {
            return '<span class="ob-badge warn">已过期</span>';
        }
        return '<span class="ob-badge off">已吊销</span>';
    }

    function maskedToken(item) {
        const prefix = item.tokenPrefix || (String(item.scopeType || 'GLOBAL') === 'PROJECT' ? 'pro_'
            : (String(item.scopeType || 'GLOBAL') === 'ENVIRONMENT' ? 'env_' : 'glo_'));
        return item.tokenMasked || (prefix + '***************');
    }

    function taskLink(taskId, label) {
        if (taskId === null || taskId === undefined || taskId === '') {
            return '<span class="hint">—</span>';
        }
        const id = String(taskId);
        return '<a href="tasks.html#/task/' + encodeURIComponent(id) + '">' + esc(label || id) + '</a>';
    }

    function loadBaseData() {
        if (state.baseLoaded) {
            return Promise.resolve();
        }
        if (!state.basePromise) {
            state.basePromise = Promise.all([
                OB.api('/api/environments'),
                OB.api('/api/projects?page=0&size=500')
            ]).then(function (results) {
                state.environments = results[0] || [];
                state.projects = (results[1] && results[1].items) || [];
                state.baseLoaded = true;
                fillBaseSelects();
            }).catch(function (e) {
                state.basePromise = null;
                OB.toast(e.message || '基础数据加载失败', true);
                state.environments = [];
                state.projects = [];
                fillBaseSelects();
            });
        }
        return state.basePromise;
    }

    function fillBaseSelects() {
        const envOptions = state.environments.map(function (e) {
            return optionHtml(e.id, e.name, '', '');
        }).join('');
        const projectOptions = state.projects.map(function (p) {
            return optionHtml(p.id, p.name, '', '');
        }).join('');
        const trgEnv = el('trgEnvFilter');
        const trgProject = el('trgProjectFilter');
        const tkScope = el('tkScopeFilter');
        if (trgEnv) {
            trgEnv.innerHTML = '<option value="">全部环境</option>' + envOptions;
            trgEnv.value = state.rules.environmentId;
        }
        if (trgProject) {
            trgProject.innerHTML = '<option value="">全部项目</option>' + projectOptions;
            trgProject.value = state.rules.projectId;
        }
        if (tkScope) {
            tkScope.value = state.tokens.scopeType;
        }
    }

    /* ---------------- 触发规则 ---------------- */

    function readRuleInputs() {
        state.rules.keyword = el('trgKeyword').value.trim();
        state.rules.environmentId = el('trgEnvFilter').value;
        state.rules.projectId = el('trgProjectFilter').value;
        state.rules.eventType = el('trgEventFilter').value;
        state.rules.enabled = el('trgEnabledFilter').value;
        state.rules.page = 0;
    }

    function writeRuleInputs() {
        el('trgKeyword').value = state.rules.keyword;
        el('trgEnvFilter').value = state.rules.environmentId;
        el('trgProjectFilter').value = state.rules.projectId;
        el('trgEventFilter').value = state.rules.eventType;
        el('trgEnabledFilter').value = state.rules.enabled;
    }

    function ruleFilterText(rule) {
        if (rule.filterText) {
            return rule.filterText;
        }
        const parts = [];
        if (rule.cronExpression) { parts.push(rule.cronExpression); }
        if (rule.branchFilter) { parts.push('branch: ' + rule.branchFilter); }
        if (rule.tagFilter) { parts.push('tag: ' + rule.tagFilter); }
        if (rule.mrSourceFilter) { parts.push('src: ' + rule.mrSourceFilter); }
        if (rule.mrTargetFilter) { parts.push('target: ' + rule.mrTargetFilter); }
        if (rule.pathFilter) { parts.push('path: ' + rule.pathFilter); }
        return parts.join(' · ');
    }

    function lastTriggerHtml(last) {
        if (!last) {
            return '<span class="hint">—</span>';
        }
        return '<div class="trg-last-time">' + esc(OB.fmtTime(last.createdAt)) + '</div>'
            + '<div>' + resultBadge(last.result)
            + (last.taskId ? ' ' + taskLink(last.taskId, '#' + last.taskId) : '') + '</div>';
    }

    function renderRules(items) {
        state.rulesCache = items || [];
        const body = el('trgRulesBody');
        if (!state.rulesCache.length) {
            body.innerHTML = '<tr><td colspan="10" class="hint">暂无触发规则</td></tr>';
        } else {
            body.innerHTML = state.rulesCache.map(function (rule) {
                const id = String(rule.id || '');
                const sources = Array.isArray(rule.sourceBranches) && rule.sourceBranches.length
                    ? rule.sourceBranches.join(', ')
                    : (rule.sourceBranchesText || '—');
                return '<tr>'
                    + '<td><div class="trg-name">' + esc(rule.name) + '</div>'
                    + '<div class="trg-id mono">' + esc(id) + ' '
                    + '<button type="button" class="trg-mini-btn" data-copy-id="' + esc(id) + '">复制</button></div></td>'
                    + '<td>' + esc(rule.environmentName || ('#' + rule.environmentId)) + '</td>'
                    + '<td>' + (rule.projectId
                        ? esc(rule.projectName || ('#' + rule.projectId)) : '<span class="hint">—</span>') + '</td>'
                    + '<td class="trg-owner">' + esc(ownerLabel(rule))
                    + (OB.isSuperAdmin()
                        ? ' <button type="button" class="trg-mini-btn" data-transfer="' + esc(id) + '">移交</button>' : '')
                    + '</td>'
                    + '<td class="trg-sources">' + esc(sources) + '</td>'
                    + '<td><span class="ob-badge info">' + esc(rule.eventType || '-') + '</span></td>'
                    + '<td class="trg-filter-text mono">' + esc(ruleFilterText(rule) || '—') + '</td>'
                    + '<td>' + (rule.enabled ? OB.badge('ENABLED') : OB.badge('DISABLED')) + '</td>'
                    + '<td>' + lastTriggerHtml(rule.lastTrigger) + '</td>'
                    + '<td><div class="trg-actions">'
                    + '<button type="button" data-edit="' + esc(id) + '">编辑</button>'
                    + '<button type="button" data-run="' + esc(id) + '">立即执行</button>'
                    + '<button type="button" data-toggle="' + esc(id) + '">'
                    + (rule.enabled ? '禁用' : '启用') + '</button>'
                    + '<button type="button" data-delete="' + esc(id) + '" class="trg-danger">删除</button>'
                    + '</div></td>'
                    + '</tr>';
            }).join('');
        }
        Array.prototype.forEach.call(body.querySelectorAll('[data-copy-id]'), function (btn) {
            btn.addEventListener('click', function () {
                OB.copyText(btn.getAttribute('data-copy-id'));
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-edit]'), function (btn) {
            btn.addEventListener('click', function () {
                const rule = findById(state.rulesCache, btn.getAttribute('data-edit'));
                if (rule) { openRuleModal(rule); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-run]'), function (btn) {
            btn.addEventListener('click', function () {
                const rule = findById(state.rulesCache, btn.getAttribute('data-run'));
                if (rule) { runRule(rule); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-toggle]'), function (btn) {
            btn.addEventListener('click', function () {
                const rule = findById(state.rulesCache, btn.getAttribute('data-toggle'));
                if (rule) { toggleRule(rule); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-delete]'), function (btn) {
            btn.addEventListener('click', function () {
                const rule = findById(state.rulesCache, btn.getAttribute('data-delete'));
                if (rule) { deleteRule(rule); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-transfer]'), function (btn) {
            btn.addEventListener('click', function () {
                const rule = findById(state.rulesCache, btn.getAttribute('data-transfer'));
                // 雪花 ID 超过 2^53，按字符串传递以避免精度丢失
                if (rule) {
                    OB.openOwnershipTransfer('TRIGGER_RULE', String(rule.id), rule.ownerName, loadRules, rule.ownerId);
                }
            });
        });
    }

    function findById(list, id) {
        return (list || []).find(function (item) {
            return String(item.id) === String(id);
        });
    }

    async function loadRules() {
        const body = el('trgRulesBody');
        body.innerHTML = OB.tableLoading(10, '正在加载触发规则…');
        el('trgRulesPager').innerHTML = '';
        const filter = state.rules;
        const params = new URLSearchParams({
            keyword: filter.keyword,
            environmentId: filter.environmentId,
            projectId: filter.projectId,
            eventType: filter.eventType,
            enabled: filter.enabled,
            page: String(filter.page),
            size: String(SIZE)
        });
        try {
            const data = await OB.api('/api/trigger-rules?' + params.toString());
            state.rules.page = data.page || 0;
            renderRules(data.items || []);
            OB.pager(el('trgRulesPager'), {
                page: state.rules.page + 1,
                total: data.total || 0,
                size: SIZE,
                onChange: function (page) {
                    state.rules.page = Math.max(0, page - 1);
                    loadRules();
                }
            });
        } catch (e) {
            state.rulesCache = [];
            body.innerHTML = '<tr><td colspan="10" class="hint error">加载失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    function parseBranches(raw) {
        return String(raw || '').split(/[,，\s]+/).map(function (s) { return s.trim(); })
            .filter(Boolean).filter(function (v, i, arr) { return arr.indexOf(v) === i; });
    }

    function cronFieldHtml(rule) {
        const presets = CRON_PRESETS.map(function (p) {
            return '<button type="button" class="trg-preset-btn" data-cron="'
                + esc(p.expression) + '">' + esc(p.label) + '</button>';
        }).join('');
        return '<div class="trg-field"><label for="trgFCron">Cron 表达式（6 段，必填）<span class="trg-req">*</span></label>'
            + '<div class="trg-inline">'
            + '<input id="trgFCron" type="text" autocomplete="off" maxlength="128" '
            + 'value="' + esc(rule.cronExpression || '') + '" placeholder="0 0 9 * * 1-5">'
            + '<button type="button" id="trgFCronPreviewBtn">校验并预览</button></div>'
            + '<div class="trg-presets">' + presets + '</div>'
            + '<div id="trgFCronPreview" class="trg-cron-preview hint">按服务端默认时区计算下次 3 次执行时间</div>'
            + '</div>';
    }

    function dynamicFilterHtml(eventType, rule) {
        rule = rule || {};
        if (eventType === 'PUSH') {
            return '<div class="trg-field">'
                + '<label for="trgFBranchFilter" id="trgFBranchFilterLabel">分支过滤（必填）<span class="trg-req">*</span></label>'
                + '<input id="trgFBranchFilter" type="text" autocomplete="off" maxlength="256" '
                + 'value="' + esc(rule.branchFilter || '') + '" placeholder="例如 feature/*" '
                + 'aria-describedby="trgFBranchFilterHint">'
                + '<div id="trgFBranchFilterHint" class="hint">未填写来源分支集合时必须填写分支过滤。</div>'
                + '</div>';
        }
        if (eventType === 'TAG') {
            return '<div class="trg-field"><label for="trgFTagFilter">标签过滤（必填）<span class="trg-req">*</span></label>'
                + '<input id="trgFTagFilter" type="text" autocomplete="off" maxlength="256" '
                + 'value="' + esc(rule.tagFilter || '') + '" placeholder="例如 v*"></div>';
        }
        if (eventType === 'MR_MERGED') {
            return '<div class="trg-grid2">'
                + '<div class="trg-field"><label for="trgFMrSourceFilter">来源分支过滤（至少填一项）</label>'
                + '<input id="trgFMrSourceFilter" type="text" autocomplete="off" maxlength="256" '
                + 'value="' + esc(rule.mrSourceFilter || '') + '" placeholder="例如 feature/*"></div>'
                + '<div class="trg-field"><label for="trgFMrTargetFilter">目标分支过滤（至少填一项）</label>'
                + '<input id="trgFMrTargetFilter" type="text" autocomplete="off" maxlength="256" '
                + 'value="' + esc(rule.mrTargetFilter || '') + '" placeholder="例如 main"></div>'
                + '</div>';
        }
        if (eventType === 'SVN_COMMIT') {
            return '<div class="trg-field">'
                + '<label for="trgFPathFilter" id="trgFPathFilterLabel">路径过滤（来源路径集合为空时必填）'
                + '<span class="trg-req" id="trgFPathFilterReq" style="display:none">*</span></label>'
                + '<input id="trgFPathFilter" type="text" autocomplete="off" maxlength="256" '
                + 'value="' + esc(rule.pathFilter || '') + '" placeholder="例如 *.md 或 /branches/a1/docs/*" '
                + 'aria-describedby="trgFPathFilterHint">'
                + '<div id="trgFPathFilterHint" class="hint">通配：* 任意串、? 单字符；匹配 SVN 仓库根相对变更路径（如 /branches/a1/README.md）。'
                + '来源路径集合非空时可留空（按来源路径前缀匹配）；为空时必须填写。</div>'
                + '</div>';
        }
        if (eventType === 'CRON') {
            return cronFieldHtml(rule);
        }
        return '<div class="hint">请先选择事件类型</div>';
    }

    function syncSvnPathFilterHint(root) {
        const label = root.querySelector('#trgFPathFilterLabel');
        const req = root.querySelector('#trgFPathFilterReq');
        const hint = root.querySelector('#trgFPathFilterHint');
        if (!label || !hint) {
            return;
        }
        const sourceInput = root.querySelector('#trgFSourceBranches');
        const hasSources = parseBranches(sourceInput ? sourceInput.value : '').length > 0;
        if (req) {
            req.style.display = hasSources ? 'none' : '';
        }
        if (hasSources) {
            const err = root.querySelector('#trgFError');
            if (err && err.textContent.includes('未填写来源路径集合时必须填写路径过滤')) {
                err.textContent = '';
            }
        }
        label.childNodes[0].nodeValue = '路径过滤（' + (hasSources ? '可选' : '必填') + '）';
        hint.textContent = hasSources
            ? '已填写来源路径集合，可留空；留空时按来源路径匹配变更路径（等于来源路径或位于其下）。通配：* 任意串、? 单字符。'
            : '未填写来源路径集合时必须填写路径过滤（通配 * 任意串、? 单字符）；匹配 SVN 仓库根相对变更路径（如 /branches/a1/README.md）。';
    }

    function syncPushBranchHint(root) {
        const label = root.querySelector('#trgFBranchFilterLabel');
        const hint = root.querySelector('#trgFBranchFilterHint');
        if (!label || !hint) {
            return;
        }
        const sourceInput = root.querySelector('#trgFSourceBranches');
        const hasSources = parseBranches(sourceInput ? sourceInput.value : '').length > 0;
        label.innerHTML = '分支过滤（' + (hasSources ? '可选' : '必填') + '）'
            + (hasSources ? '' : '<span class="trg-req">*</span>');
        hint.textContent = hasSources
            ? '已填写来源分支集合，可留空；留空时按来源分支集合匹配。'
            : '未填写来源分支集合时必须填写分支过滤。';
        if (hasSources) {
            const err = root.querySelector('#trgFError');
            if (err) {
                err.textContent = '';
            }
        }
    }

    async function previewCron(box, expression) {
        const value = String(expression || '').trim();
        if (!value) {
            box.textContent = '请输入 Cron 表达式';
            box.className = 'trg-cron-preview hint error';
            return;
        }
        box.textContent = '正在校验并预览…';
        box.className = 'trg-cron-preview hint';
        try {
            const data = await OB.api('/api/trigger-rules/cron-preview', {
                method: 'POST',
                body: JSON.stringify({ expression: value })
            });
            const next = Array.isArray(data.next) ? data.next : [];
            box.textContent = '校验通过 · 时区 ' + (data.timezone || '服务端默认时区')
                + ' · 下次执行：' + (next.length ? next.join(' / ') : '无');
            box.className = 'trg-cron-preview hint success';
        } catch (e) {
            box.textContent = '表达式无效：' + (e.message || '校验失败');
            box.className = 'trg-cron-preview hint error';
        }
    }

    function openRuleModal(rule) {
        const isEdit = !!rule;
        const r = rule || { eventType: 'PUSH', enabled: true };
        const envOptions = state.environments.map(function (item) {
            return optionHtml(item.id, item.name, r.environmentId, '');
        }).join('');
        const projectOptions = state.projects.map(function (item) {
            return optionHtml(item.id, item.name, r.projectId, '');
        }).join('');
        const sourceText = Array.isArray(r.sourceBranches)
            ? r.sourceBranches.join(', ')
            : (r.sourceBranchesText || '');
        const radios = EVENT_TYPES.map(function (type) {
            return '<label class="trg-radio"><input type="radio" name="trgFEventType" value="' + type + '"'
                + (r.eventType === type ? ' checked' : '') + '> ' + type + '</label>';
        }).join('');

        const body = '<div class="trg-grid2">'
            + '<div class="trg-field"><label for="trgFName">规则名称（必填，≤128）<span class="trg-req">*</span></label>'
            + '<input id="trgFName" type="text" autocomplete="off" maxlength="128" value="' + esc(r.name || '') + '"></div>'
            + '<div class="trg-field"><label for="trgFEnv">环境（必选）<span class="trg-req">*</span></label>'
            + '<select id="trgFEnv" class="form-select"><option value="">请选择环境</option>' + envOptions + '</select></div>'
            + '</div>'
            + '<div class="trg-grid2">'
            + '<div class="trg-field"><label for="trgFProject">项目（可选，与来源分支/路径至少选一项）</label>'
            + '<select id="trgFProject" class="form-select"><option value="">不绑定项目（仅来源分支/路径）</option>'
            + projectOptions + '</select></div>'
            + '<div class="trg-field"><label for="trgFSourceBranches">来源分支 / 路径集合（与项目至少选一项）</label>'
            + '<input id="trgFSourceBranches" list="trgBranchOptions" type="text" autocomplete="off" '
            + 'value="' + esc(sourceText) + '" placeholder="Git：feature/a, feature/b；SVN：/branches/a1, /branches/a2">'
            + '<datalist id="trgBranchOptions"></datalist>'
            + '<div id="trgFBranchHint" class="hint">选择项目后自动加载可选分支/路径，仍支持手动输入（逗号分隔）。</div></div>'
            + '</div>'
            + '<div class="trg-field"><span class="trg-label">事件类型（单选）<span class="trg-req">*</span></span>'
            + '<div class="trg-radios">' + radios + '</div></div>'
            + '<div id="trgFDynamic" class="trg-dynamic">' + dynamicFilterHtml(r.eventType, r) + '</div>'
            + '<label class="trg-check"><input id="trgFEnabled" type="checkbox"'
            + (r.enabled === false ? '' : ' checked') + '> 启用该规则</label>'
            + '<div id="trgFError" class="hint error" role="alert"></div>';

        const box = OB.modal({
            title: isEdit ? '编辑触发规则 - ' + r.name : '新增触发规则',
            size: 'lg',
            body: body,
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '保存', kind: 'primary', onClick: async function () {
                        await submitRule(box, isEdit ? String(r.id) : null);
                    }
                }
            ]
        });

        const root = box.element;

        function currentEventType() {
            const checked = root.querySelector('input[name="trgFEventType"]:checked');
            return checked ? checked.value : '';
        }

        function bindDynamic() {
            const dynamic = root.querySelector('#trgFDynamic');
            dynamic.innerHTML = dynamicFilterHtml(currentEventType(), r);
            syncPushBranchHint(root);
            syncSvnPathFilterHint(root);
            const pathFilterInput = dynamic.querySelector('#trgFPathFilter');
            if (pathFilterInput) {
                pathFilterInput.addEventListener('input', function () {
                    const err = root.querySelector('#trgFError');
                    if (err && pathFilterInput.value.trim()) {
                        err.textContent = '';
                    }
                });
            }
            if (currentEventType() === 'CRON') {
                const cronInput = root.querySelector('#trgFCron');
                const previewBox = root.querySelector('#trgFCronPreview');
                let timer = null;
                cronInput.addEventListener('input', function () {
                    clearTimeout(timer);
                    timer = setTimeout(function () {
                        previewCron(previewBox, cronInput.value);
                    }, 400);
                });
                root.querySelector('#trgFCronPreviewBtn').addEventListener('click', function () {
                    previewCron(previewBox, cronInput.value);
                });
                Array.prototype.forEach.call(dynamic.querySelectorAll('[data-cron]'), function (btn) {
                    btn.addEventListener('click', function () {
                        cronInput.value = btn.getAttribute('data-cron');
                        previewCron(previewBox, cronInput.value);
                    });
                });
                if (cronInput.value.trim()) {
                    previewCron(previewBox, cronInput.value);
                }
            }
        }

        Array.prototype.forEach.call(root.querySelectorAll('input[name="trgFEventType"]'), function (input) {
            input.addEventListener('change', bindDynamic);
        });

        const sourceInput = root.querySelector('#trgFSourceBranches');
        if (sourceInput) {
            sourceInput.addEventListener('input', function () {
                syncPushBranchHint(root);
                syncSvnPathFilterHint(root);
            });
        }
        syncPushBranchHint(root);
        syncSvnPathFilterHint(root);

        const projectSelect = root.querySelector('#trgFProject');
        projectSelect.addEventListener('change', function () {
            loadBranchSuggestions(projectSelect.value, root);
        });
        if (projectSelect.value) {
            loadBranchSuggestions(projectSelect.value, root);
        }
    }

    async function loadBranchSuggestions(projectId, root) {
        const list = root.querySelector('#trgBranchOptions');
        const hint = root.querySelector('#trgFBranchHint');
        if (!list) { return; }
        if (!projectId) {
            list.innerHTML = '';
            if (hint) { hint.textContent = '选择项目后自动加载可选分支/路径，仍支持手动输入。'; }
            return;
        }
        if (hint) { hint.textContent = '正在加载项目分支/路径…'; }
        try {
            const data = await OB.api('/api/projects/' + encodeURIComponent(projectId)
                + '/branches?page=0&size=200');
            const items = (data && data.items) || [];
            list.innerHTML = items.map(function (item) {
                const name = typeof item === 'string' ? item : (item.name || item.branch || '');
                return '<option value="' + esc(name) + '"></option>';
            }).join('');
            if (hint) {
                hint.textContent = items.length
                    ? '已加载 ' + items.length + ' 个可选分支/路径，也可手动输入多个（逗号分隔）。'
                    : '暂无可加载分支/路径，仍支持手动输入。';
            }
        } catch (e) {
            list.innerHTML = '';
            if (hint) { hint.textContent = '分支/路径建议加载失败，仍支持手动输入。'; }
        }
    }

    function formValue(root, id) {
        const node = root.querySelector('#' + id);
        return node ? String(node.value || '').trim() : '';
    }

    async function submitRule(box, id) {
        const root = box.element;
        const err = root.querySelector('#trgFError');
        const name = formValue(root, 'trgFName');
        const environmentId = formValue(root, 'trgFEnv');
        const projectId = formValue(root, 'trgFProject');
        const sourceBranches = parseBranches(formValue(root, 'trgFSourceBranches'));
        const checked = root.querySelector('input[name="trgFEventType"]:checked');
        const eventType = checked ? checked.value : '';
        const enabledCb = root.querySelector('#trgFEnabled');
        const enabled = enabledCb ? enabledCb.checked : true;

        function fail(message) {
            if (err) { err.textContent = message; }
            OB.toast(message, true);
        }
        if (err) { err.textContent = ''; }

        if (!name || name.length > 128) {
            fail('请输入规则名称（不超过 128 字符）');
            return;
        }
        if (!environmentId) {
            fail('环境为必选项');
            return;
        }
        if (!projectId && !sourceBranches.length) {
            fail('项目与来源分支/路径集合至少选择一项');
            return;
        }
        if (!eventType) {
            fail('请选择事件类型');
            return;
        }
        const body = {
            name: name,
            environmentId: environmentId,
            projectId: projectId || null,
            sourceBranches: sourceBranches,
            eventType: eventType,
            branchFilter: '',
            tagFilter: '',
            mrSourceFilter: '',
            mrTargetFilter: '',
            pathFilter: '',
            cronExpression: '',
            enabled: enabled
        };
        if (eventType === 'PUSH') {
            body.branchFilter = formValue(root, 'trgFBranchFilter');
            if (!body.branchFilter && !sourceBranches.length) {
                fail('PUSH 事件未填写来源分支集合时必须填写分支过滤');
                return;
            }
        } else if (eventType === 'TAG') {
            body.tagFilter = formValue(root, 'trgFTagFilter');
            if (!body.tagFilter) { fail('TAG 事件必须填写标签过滤'); return; }
        } else if (eventType === 'MR_MERGED') {
            body.mrSourceFilter = formValue(root, 'trgFMrSourceFilter');
            body.mrTargetFilter = formValue(root, 'trgFMrTargetFilter');
            if (!body.mrSourceFilter && !body.mrTargetFilter) {
                fail('MR_MERGED 事件至少填写来源或目标分支过滤');
                return;
            }
        } else if (eventType === 'SVN_COMMIT') {
            body.pathFilter = formValue(root, 'trgFPathFilter');
            if (!body.pathFilter && !sourceBranches.length) {
                fail('SVN_COMMIT 事件未填写来源路径集合时必须填写路径过滤');
                return;
            }
        } else if (eventType === 'CRON') {
            body.cronExpression = formValue(root, 'trgFCron');
            if (!body.cronExpression) { fail('CRON 事件必须填写 6 段表达式'); return; }
            if (!projectId) { fail('CRON 定时规则必须绑定项目'); return; }
            if (body.cronExpression.split(/\s+/).length !== 6) {
                fail('Cron 表达式必须为 6 段');
                return;
            }
        }
        try {
            await OB.api(id ? '/api/trigger-rules/' + encodeURIComponent(id) : '/api/trigger-rules', {
                method: id ? 'PUT' : 'POST',
                body: JSON.stringify(body)
            });
            box.close();
            OB.toast(id ? '规则已更新' : '规则已创建');
            await loadRules();
        } catch (e) {
            fail(e.message || '保存失败');
        }
    }

    async function runRule(rule) {
        if (!rule.projectId) {
            OB.toast('未绑定项目的规则不支持立即执行', true);
            return;
        }
        try {
            const data = await OB.api('/api/trigger-rules/' + encodeURIComponent(rule.id) + '/run', {
                method: 'POST'
            });
            if (data && data.result === 'BUSY_SKIPPED') {
                OB.toast('项目忙碌，已跳过并记录触发历史', true);
            } else if (data && (data.taskId || data.historyId)) {
                OB.toast('已触发' + (data.taskId ? '，任务 #' + data.taskId : ''));
            } else {
                OB.toast('已执行触发规则');
            }
            await loadRules();
        } catch (e) {
            OB.toast(e.message || '立即执行失败', true);
        }
    }

    async function toggleRule(rule) {
        const enabled = !rule.enabled;
        try {
            await OB.api('/api/trigger-rules/' + encodeURIComponent(rule.id) + '/enabled', {
                method: 'PUT',
                body: JSON.stringify({ enabled: enabled })
            });
            OB.toast(enabled ? '规则已启用' : '规则已禁用');
            await loadRules();
        } catch (e) {
            OB.toast(e.message || '状态更新失败', true);
        }
    }

    async function deleteRule(rule) {
        if (!(await OB.confirm('确认删除触发规则「' + rule.name + '」？', '删除触发规则'))) {
            return;
        }
        try {
            await OB.api('/api/trigger-rules/' + encodeURIComponent(rule.id), { method: 'DELETE' });
            OB.toast('规则已删除');
            await loadRules();
        } catch (e) {
            OB.toast(e.message || '删除失败', true);
        }
    }

    /* ---------------- 触发历史 ---------------- */

    function readHistoryInputs() {
        const h = state.history;
        h.source = el('hiSource').value;
        h.eventType = el('hiEventType').value;
        h.result = el('hiResult').value;
        h.keyword = el('hiKeyword').value.trim();
        h.from = el('hiFrom').value.trim();
        h.to = el('hiTo').value.trim();
        h.page = 0;
    }

    function writeHistoryInputs() {
        const h = state.history;
        el('hiSource').value = h.source;
        el('hiEventType').value = h.eventType;
        el('hiResult').value = h.result;
        el('hiKeyword').value = h.keyword;
        el('hiFrom').value = h.from;
        el('hiTo').value = h.to;
    }

    function renderHistoryStats(items, total) {
        const counts = {};
        (items || []).forEach(function (item) {
            const key = String(item.result || 'ERROR');
            counts[key] = (counts[key] || 0) + 1;
        });
        const parts = Object.keys(RESULT_BADGES).filter(function (key) {
            return counts[key];
        }).map(function (key) {
            return RESULT_BADGES[key][0] + ' ' + counts[key];
        });
        el('trgHistoryStats').textContent = '共 ' + (total || 0) + ' 条 · 本页结果统计：'
            + (parts.length ? parts.join(' / ') : '无');
    }

    function renderHistory(items, total) {
        state.historyCache = items || [];
        renderHistoryStats(state.historyCache, total);
        const body = el('trgHistoryBody');
        if (!state.historyCache.length) {
            body.innerHTML = '<tr><td colspan="7" class="hint">暂无触发历史</td></tr>';
        } else {
            body.innerHTML = state.historyCache.map(function (item) {
                const id = String(item.id || '');
                const summary = item.eventSummary || (item.errorMsg ? '错误：' + item.errorMsg : '—');
                return '<tr>'
                    + '<td class="trg-time">' + esc(OB.fmtTime(item.createdAt))
                    + '<div class="hint">' + esc(SOURCE_LABELS[item.source] || item.source || '-') + '</div></td>'
                    + '<td><div>' + esc(item.ruleName || '—') + '</div>'
                    + '<div class="trg-id mono">' + esc(item.ruleId === null || item.ruleId === undefined ? '-' : item.ruleId)
                    + '</div></td>'
                    + '<td><span class="ob-badge info">' + esc(item.eventType || '-') + '</span></td>'
                    + '<td class="trg-summary">' + esc(summary)
                    + (item.errorMsg && item.eventSummary
                        ? '<div class="hint error">' + esc(item.errorMsg) + '</div>' : '') + '</td>'
                    + '<td>' + resultBadge(item.result) + '</td>'
                    + '<td class="mono">' + taskLink(item.taskId) + '</td>'
                    + '<td>' + (item.taskId ? taskLink(item.taskId, '查看任务') : '<span class="hint">—</span>') + '</td>'
                    + '</tr>';
            }).join('');
        }
    }

    async function loadHistory() {
        const body = el('trgHistoryBody');
        body.innerHTML = OB.tableLoading(7, '正在加载触发历史…');
        el('trgHistoryPager').innerHTML = '';
        el('trgHistoryStats').textContent = '结果统计加载中…';
        const h = state.history;
        const params = new URLSearchParams({
            ruleId: h.ruleId,
            source: h.source,
            eventType: h.eventType,
            result: h.result,
            keyword: h.keyword,
            from: h.from,
            to: h.to,
            page: String(h.page),
            size: String(SIZE)
        });
        try {
            const data = await OB.api('/api/trigger-histories?' + params.toString());
            h.page = data.page || 0;
            renderHistory(data.items || [], data.total || 0);
            OB.pager(el('trgHistoryPager'), {
                page: h.page + 1,
                total: data.total || 0,
                size: SIZE,
                onChange: function (page) {
                    h.page = Math.max(0, page - 1);
                    loadHistory();
                }
            });
        } catch (e) {
            state.historyCache = [];
            el('trgHistoryStats').textContent = '结果统计加载失败';
            body.innerHTML = '<tr><td colspan="7" class="hint error">加载失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    /* ---------------- 令牌管理 ---------------- */

    function readTokenInputs() {
        const t = state.tokens;
        t.scopeType = el('tkScopeFilter').value;
        t.status = el('tkStatusFilter').value;
        t.keyword = el('tkKeyword').value.trim();
        t.token = el('tkTokenValue').value.trim();
        t.page = 0;
    }

    function writeTokenInputs() {
        const t = state.tokens;
        el('tkScopeFilter').value = t.scopeType;
        el('tkStatusFilter').value = t.status;
        el('tkKeyword').value = t.keyword;
        el('tkTokenValue').value = t.token;
    }

    /** 令牌精确搜索仅走 POST body，不写入 URL 查询串。 */
    async function loadTokens() {
        const body = el('trgTokensBody');
        body.innerHTML = OB.tableLoading(9, '正在加载令牌…');
        el('trgTokensPager').innerHTML = '';
        const t = state.tokens;
        try {
            const data = await OB.api('/api/trigger-tokens/search', {
                method: 'POST',
                body: JSON.stringify({
                    keyword: t.keyword,
                    scopeType: t.scopeType,
                    status: t.status,
                    token: t.token,
                    page: t.page,
                    size: SIZE
                })
            });
            t.page = data.page || 0;
            renderTokens(data.items || []);
            OB.pager(el('trgTokensPager'), {
                page: t.page + 1,
                total: data.total || 0,
                size: SIZE,
                onChange: function (page) {
                    t.page = Math.max(0, page - 1);
                    loadTokens();
                }
            });
        } catch (e) {
            state.tokensCache = [];
            body.innerHTML = '<tr><td colspan="9" class="hint error">加载失败：'
                + esc(e.message) + '</td></tr>';
        }
    }

    function renderTokens(items) {
        state.tokensCache = items || [];
        const body = el('trgTokensBody');
        if (!state.tokensCache.length) {
            body.innerHTML = '<tr><td colspan="9" class="hint">暂无令牌</td></tr>';
        } else {
            body.innerHTML = state.tokensCache.map(function (item) {
                const id = String(item.id || '');
                return '<tr>'
                    + '<td><div>' + esc(item.name) + '</div><div class="trg-id mono">' + esc(id) + '</div></td>'
                    + '<td>' + scopeBadge(item.scopeType, item.tokenPrefix) + '</td>'
                    + '<td>' + esc(item.scopeLabel || '—') + '</td>'
                    + '<td><code class="trg-mask mono">' + esc(maskedToken(item)) + '</code></td>'
                    + '<td>' + (item.expiresAt ? esc(OB.fmtTime(item.expiresAt)) : '<span class="hint">永不过期</span>') + '</td>'
                    + '<td>' + tokenStatusBadge(item.status) + '</td>'
                    + '<td><div>' + esc(item.createdBy || '-') + '</div>'
                    + '<div class="hint">' + esc(OB.fmtTime(item.createdAt)) + '</div></td>'
                    + '<td class="trg-owner">' + esc(ownerLabel(item))
                    + (OB.isSuperAdmin()
                        ? ' <button type="button" class="trg-mini-btn" data-transfer-token="' + esc(id) + '">移交</button>' : '')
                    + '</td>'
                    + '<td><div class="trg-actions">'
                    + '<button type="button" data-view="' + esc(id) + '">查看</button>'
                    + '<button type="button" data-copy="' + esc(id) + '">复制</button>'
                    + '<button type="button" data-copy-as="' + esc(id) + '">复制为</button>'
                    + '<button type="button" data-revoke="' + esc(id) + '">吊销</button>'
                    + '<button type="button" data-delete="' + esc(id) + '" class="trg-danger">删除</button>'
                    + '</div></td>'
                    + '</tr>';
            }).join('');
        }
        Array.prototype.forEach.call(body.querySelectorAll('[data-view]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-view'));
                if (item) { showTokenPlaintext(item); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-copy]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-copy'));
                if (item) { copyTokenPlaintext(item); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-copy-as]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-copy-as'));
                if (item) { openTokenSnippetsModal(item); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-revoke]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-revoke'));
                if (item) { revokeToken(item); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-delete]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-delete'));
                if (item) { deleteToken(item); }
            });
        });
        Array.prototype.forEach.call(body.querySelectorAll('[data-transfer-token]'), function (btn) {
            btn.addEventListener('click', function () {
                const item = findById(state.tokensCache, btn.getAttribute('data-transfer-token'));
                // 雪花 ID 超过 2^53，按字符串传递以避免精度丢失
                if (item) {
                    OB.openOwnershipTransfer('TRIGGER_TOKEN', String(item.id), item.ownerName, loadTokens, item.ownerId);
                }
            });
        });
    }

    async function fetchPlaintext(id) {
        const data = await OB.api('/api/trigger-tokens/' + encodeURIComponent(id) + '/plaintext');
        return String(data.token || '');
    }

    /** 管理员可多次查看明文，无额外确认；响应 Cache-Control: no-store。 */
    async function showTokenPlaintext(item) {
        try {
            const token = await fetchPlaintext(item.id);
            const body = '<div class="trg-token-plain">'
                + '<div class="hint">名称：' + esc(item.name) + ' · 可随时再次点击「查看」获取</div>'
                + '<code id="trgPlainToken" class="trg-code trg-token-code mono">' + esc(token) + '</code>'
                + '<div class="trg-plain-actions"><button type="button" id="trgPlainCopy" class="btn ob-btn primary">复制令牌</button></div>'
                + '</div>';
            const box = OB.modal({
                title: '查看令牌明文',
                size: 'sm',
                body: body,
                actions: [{ label: '关闭', onClick: function () { box.close(); } }]
            });
            const copyBtn = box.element.querySelector('#trgPlainCopy');
            if (copyBtn) {
                copyBtn.addEventListener('click', function () {
                    OB.copyText(token);
                });
            }
        } catch (e) {
            OB.toast(e.message || '查看失败', true);
        }
    }

    async function copyTokenPlaintext(item) {
        try {
            const token = await fetchPlaintext(item.id);
            await OB.copyText(token);
        } catch (e) {
            OB.toast(e.message || '复制失败', true);
        }
    }

    /**
     * 「复制为 curl」弹窗：打开时预取各平台命令，点击按钮立即复制预取文本（不在页面展示明文）。
     */
    function openTokenSnippetsModal(item) {
        const body = '<div class="trg-snippets">'
            + '<div class="hint">点击即复制对应平台的 curl 命令（Linux 换行，含 \\ 续行）；'
            + '命令中包含令牌明文，仅写入剪贴板，不在页面展示。</div>'
            + '<div id="tkSnippetStatus" class="trg-snippet-status hint" role="status" aria-live="polite">'
            + OB.loading('正在生成 curl 命令…') + '</div>'
            + '<div class="trg-snippet-grid">'
            + '<button type="button" class="trg-snippet-btn" data-snippet="github" disabled>'
            + '<span class="trg-snippet-name">GitHub</span>'
            + '<span class="trg-snippet-desc">X-Hub-Signature-256 + push 示例</span></button>'
            + '<button type="button" class="trg-snippet-btn" data-snippet="gitlab" disabled>'
            + '<span class="trg-snippet-name">GitLab</span>'
            + '<span class="trg-snippet-desc">X-Gitlab-Token + push 示例</span></button>'
            + '<button type="button" class="trg-snippet-btn" data-snippet="gitee" disabled>'
            + '<span class="trg-snippet-name">Gitee</span>'
            + '<span class="trg-snippet-desc">X-Gitee-Token + push 示例</span></button>'
            + '<button type="button" class="trg-snippet-btn" data-snippet="gitea" disabled>'
            + '<span class="trg-snippet-name">Gitea</span>'
            + '<span class="trg-snippet-desc">X-Gitea-Signature + push 示例</span></button>'
            + '<button type="button" class="trg-snippet-btn" data-snippet="generic" disabled>'
            + '<span class="trg-snippet-name">通用 HTTP</span>'
            + '<span class="trg-snippet-desc">Bearer + 归一化 JSON</span></button>'
            + '<button type="button" class="trg-snippet-btn" data-snippet="openapi" disabled>'
            + '<span class="trg-snippet-name">开放 API</span>'
            + '<span class="trg-snippet-desc">Bearer + ruleId 示例</span></button>'
            + '</div>'
            + '<div class="trg-snippets-actions">'
            + '<button type="button" id="tkSnippetRetry" class="trg-preset-btn" style="display:none">重新加载</button>'
            + '</div>'
            + '</div>';
        const box = OB.modal({
            title: '复制为 curl',
            body: body,
            actions: [{ label: '关闭', onClick: function () { box.close(); } }]
        });
        const root = box.element;
        const status = root.querySelector('#tkSnippetStatus');
        const retryBtn = root.querySelector('#tkSnippetRetry');
        const buttons = Array.prototype.slice.call(root.querySelectorAll('[data-snippet]'));
        let snippets = null;

        function syncButtons() {
            buttons.forEach(function (btn) {
                const key = btn.getAttribute('data-snippet');
                btn.disabled = !(snippets && typeof snippets[key] === 'string' && snippets[key]);
            });
        }

        async function loadSnippets() {
            snippets = null;
            syncButtons();
            if (status) {
                status.className = 'trg-snippet-status hint';
                status.innerHTML = OB.loading('正在生成 curl 命令…');
            }
            if (retryBtn) {
                retryBtn.style.display = 'none';
            }
            try {
                const data = await OB.api('/api/trigger-tokens/' + encodeURIComponent(item.id)
                    + '/snippets?origin=' + encodeURIComponent(location.origin));
                snippets = data || {};
                syncButtons();
                const ready = SNIPPET_KEYS.filter(function (key) {
                    return typeof snippets[key] === 'string' && snippets[key];
                }).length;
                if (status) {
                    status.className = 'trg-snippet-status hint success';
                    status.textContent = '已生成 ' + ready + ' 个平台的 curl 命令，点击下方平台按钮即可复制。';
                }
            } catch (e) {
                snippets = null;
                syncButtons();
                if (status) {
                    status.className = 'trg-snippet-status hint error';
                    status.textContent = 'curl 命令加载失败：' + (e.message || '请稍后重试');
                }
                if (retryBtn) {
                    retryBtn.style.display = '';
                }
            }
        }

        buttons.forEach(function (btn) {
            btn.addEventListener('click', function () {
                const key = btn.getAttribute('data-snippet');
                const text = snippets && snippets[key];
                if (!text) {
                    OB.toast('该平台的 curl 命令尚未就绪', true);
                    return;
                }
                OB.copyText(text).then(function () {
                    OB.toast('已复制 ' + (SNIPPET_LABELS[key] || key) + ' curl 命令');
                });
            });
        });
        if (retryBtn) {
            retryBtn.addEventListener('click', loadSnippets);
        }
        loadSnippets();
    }

    async function revokeToken(item) {
        if (!(await OB.confirm('确认吊销令牌「' + item.name + '」？吊销后立即失效。', '吊销令牌'))) {
            return;
        }
        try {
            await OB.api('/api/trigger-tokens/' + encodeURIComponent(item.id) + '/revoke', {
                method: 'POST'
            });
            OB.toast('令牌已吊销');
            await loadTokens();
        } catch (e) {
            OB.toast(e.message || '吊销失败', true);
        }
    }

    async function deleteToken(item) {
        if (!(await OB.confirm('确认删除令牌「' + item.name + '」？该操作不可恢复。', '删除令牌'))) {
            return;
        }
        try {
            await OB.api('/api/trigger-tokens/' + encodeURIComponent(item.id), { method: 'DELETE' });
            OB.toast('令牌已删除');
            await loadTokens();
        } catch (e) {
            OB.toast(e.message || '删除失败', true);
        }
    }

    /** 过期时间文本格式规范化：接受 yyyy-MM-dd HH:mm[:ss]，非法/不存在日期返回 null。 */
    function normalizeExpiresAt(raw) {
        const match = String(raw || '').trim()
            .match(/^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?$/);
        if (!match) {
            return null;
        }
        const year = Number(match[1]);
        const month = Number(match[2]);
        const day = Number(match[3]);
        const hour = Number(match[4]);
        const minute = Number(match[5]);
        const second = match[6] ? Number(match[6]) : 0;
        if (year < 1970 || year > 9999 || month < 1 || month > 12 || day < 1 || day > 31
            || hour > 23 || minute > 59 || second > 59) {
            return null;
        }
        const date = new Date(year, month - 1, day, hour, minute, second);
        if (date.getFullYear() !== year || date.getMonth() !== month - 1 || date.getDate() !== day
            || date.getHours() !== hour || date.getMinutes() !== minute || date.getSeconds() !== second) {
            return null;
        }
        const secondText = second < 10 ? '0' + second : String(second);
        return match[1] + '-' + match[2] + '-' + match[3] + ' '
            + match[4] + ':' + match[5] + ':' + secondText;
    }

    function collectSelectedEnvIds(root) {
        const list = root.querySelector('#tkFEnvList');
        if (!list) {
            return [];
        }
        return Array.prototype.map.call(list.querySelectorAll('input[data-env-pick]:checked'), function (cb) {
            return Number(cb.value);
        }).filter(function (id) {
            return Number.isFinite(id) && id > 0;
        });
    }

    function openTokenModal() {
        const body = '<div class="trg-field"><label for="tkFName">名称（必填，≤128）<span class="trg-req">*</span></label>'
            + '<input id="tkFName" type="text" autocomplete="off" maxlength="128" placeholder="例如 CI 触发令牌"></div>'
            + '<div class="trg-grid2">'
            + '<div class="trg-field"><label for="tkFScope">作用域<span class="trg-req">*</span></label>'
            + '<select id="tkFScope" class="form-select">'
            + '<option value="GLOBAL">GLOBAL（全局，glo_）</option>'
            + '<option value="PROJECT">PROJECT（项目，pro_）</option>'
            + '<option value="ENVIRONMENT">ENVIRONMENT（环境，env_）</option>'
            + '</select></div>'
            + '<div class="trg-field" id="tkFScopeTargetWrap" style="display:none">'
            + '<label for="tkFScopeTarget" id="tkFScopeTargetLabel">绑定对象<span class="trg-req">*</span></label>'
            + '<select id="tkFScopeTarget" class="form-select"></select></div>'
            + '</div>'
            + '<div class="trg-field" id="tkFEnvScopeWrap" style="display:none">'
            + '<div class="trg-env-pick-head">'
            + '<span class="trg-label" id="tkFEnvScopeTitle">限定环境（可选，不选表示该项目所有环境可用）</span>'
            + '<span class="trg-env-pick-actions">'
            + '<span id="tkFEnvCount" class="hint">未选择（全部环境可用）</span>'
            + '<button type="button" id="tkFEnvClear" class="trg-link-btn" disabled>清空已选</button>'
            + '</span></div>'
            + '<div class="trg-env-picks" id="tkFEnvList" role="group" aria-labelledby="tkFEnvScopeTitle"></div>'
            + '<div class="hint">仅 PROJECT 令牌可限定环境；选中的环境才可使用该令牌，不选表示该项目下所有环境可用。</div>'
            + '</div>'
            + '<div class="trg-field"><label for="tkFExpiresAt">过期时间（可选，留空 = 永不过期）</label>'
            + '<div class="trg-inline">'
            + '<input id="tkFExpiresAt" type="text" autocomplete="off" maxlength="19" spellcheck="false" '
            + 'placeholder="yyyy-MM-dd HH:mm:ss" aria-describedby="tkFExpiresHint">'
            + '<button type="button" id="tkFExpiresNever" class="trg-preset-btn">永不过期</button>'
            + '</div>'
            + '<div id="tkFExpiresHint" class="hint">格式 yyyy-MM-dd HH:mm:ss（例如 2026-12-31 23:59:59）；'
            + '留空或点击「永不过期」表示不过期。</div>'
            + '</div>'
            + '<div class="hint">令牌格式：glo_ / pro_ / env_ + 15 位随机字符，创建成功后返回明文，'
            + '可通过「查看」多次查看、复制，或点击「复制为」生成各平台 curl 命令。</div>'
            + '<div id="tkFError" class="hint error trg-error" role="alert"></div>';

        const box = OB.modal({
            title: '新增令牌',
            body: body,
            actions: [
                { label: '取消', onClick: function () { box.close(); } },
                {
                    label: '创建', kind: 'primary', onClick: async function () {
                        await submitToken(box);
                    }
                }
            ]
        });
        const root = box.element;
        const scopeSelect = root.querySelector('#tkFScope');
        const targetWrap = root.querySelector('#tkFScopeTargetWrap');
        const targetLabel = root.querySelector('#tkFScopeTargetLabel');
        const targetSelect = root.querySelector('#tkFScopeTarget');
        const envWrap = root.querySelector('#tkFEnvScopeWrap');
        const envList = root.querySelector('#tkFEnvList');
        const envCount = root.querySelector('#tkFEnvCount');
        const envClear = root.querySelector('#tkFEnvClear');
        const expiresInput = root.querySelector('#tkFExpiresAt');
        const expiresNever = root.querySelector('#tkFExpiresNever');

        function updateEnvState() {
            const ids = collectSelectedEnvIds(root);
            Array.prototype.forEach.call(envList.querySelectorAll('.trg-env-option'), function (option) {
                const cb = option.querySelector('input[data-env-pick]');
                option.classList.toggle('checked', !!(cb && cb.checked));
            });
            if (envCount) {
                envCount.textContent = ids.length ? ('已选 ' + ids.length + ' 个') : '未选择（全部环境可用）';
            }
            if (envClear) {
                envClear.disabled = ids.length === 0;
            }
        }

        function renderEnvPicks() {
            const list = state.environments || [];
            if (!list.length) {
                envList.innerHTML = '<span class="trg-env-empty">暂无可选环境（不选表示该项目下所有环境可用）。</span>';
            } else {
                envList.innerHTML = list.map(function (env) {
                    return '<label class="trg-env-option">'
                        + '<input type="checkbox" data-env-pick value="' + esc(env.id) + '">'
                        + '<span>' + esc(env.name) + '</span></label>';
                }).join('');
            }
            updateEnvState();
        }

        envList.addEventListener('change', updateEnvState);
        if (envClear) {
            envClear.addEventListener('click', function () {
                Array.prototype.forEach.call(envList.querySelectorAll('input[data-env-pick]'), function (cb) {
                    cb.checked = false;
                });
                updateEnvState();
            });
        }
        if (expiresNever && expiresInput) {
            expiresNever.addEventListener('click', function () {
                expiresInput.value = '';
                expiresInput.focus();
            });
        }

        function syncScope() {
            const scope = scopeSelect.value;
            const isProject = scope === 'PROJECT';
            envWrap.style.display = isProject ? '' : 'none';
            if (scope === 'GLOBAL') {
                targetWrap.style.display = 'none';
                targetSelect.innerHTML = '';
                return;
            }
            targetWrap.style.display = '';
            const list = isProject ? state.projects : state.environments;
            targetLabel.innerHTML = (isProject ? '绑定项目' : '绑定环境') + '<span class="trg-req">*</span>';
            targetSelect.innerHTML = selectOptions(list, '', '请选择' + (isProject ? '项目' : '环境'));
            if (isProject) {
                renderEnvPicks();
            }
        }
        scopeSelect.addEventListener('change', syncScope);
        syncScope();
        if (!state.baseLoaded) {
            loadBaseData().then(function () {
                if (document.body.contains(root)) {
                    syncScope();
                }
            });
        }
    }

    async function submitToken(box) {
        const root = box.element;
        const err = root.querySelector('#tkFError');
        const name = formValue(root, 'tkFName');
        const scopeType = formValue(root, 'tkFScope');
        const scopeId = scopeType === 'GLOBAL' ? null : formValue(root, 'tkFScopeTarget');
        const expiresRaw = formValue(root, 'tkFExpiresAt');
        function fail(message) {
            if (err) { err.textContent = message; }
            OB.toast(message, true);
        }
        if (err) { err.textContent = ''; }
        if (!name || name.length > 128) { fail('请输入令牌名称（不超过 128 字符）'); return; }
        if (scopeType !== 'GLOBAL' && !scopeId) {
            fail('请选择绑定' + (scopeType === 'PROJECT' ? '项目' : '环境'));
            return;
        }
        let expiresAt = null;
        if (expiresRaw) {
            expiresAt = normalizeExpiresAt(expiresRaw);
            if (!expiresAt) {
                fail('过期时间格式应为 yyyy-MM-dd HH:mm:ss（例如 2026-12-31 23:59:59）');
                return;
            }
            if (new Date(expiresAt.replace(' ', 'T')).getTime() <= Date.now()) {
                fail('过期时间必须晚于当前时间');
                return;
            }
        }
        const payload = {
            name: name,
            scopeType: scopeType,
            scopeId: scopeId,
            expiresAt: expiresAt
        };
        if (scopeType === 'PROJECT') {
            payload.environmentIds = collectSelectedEnvIds(root);
        }
        try {
            const data = await OB.api('/api/trigger-tokens', {
                method: 'POST',
                body: JSON.stringify(payload)
            });
            box.close();
            await loadTokens();
            showCreatedToken(data, name);
        } catch (e) {
            fail(e.message || '创建失败');
        }
    }

    /** 创建成功响应含 token 明文；提供复制，并说明可由「查看」再次获取。 */
    function showCreatedToken(data, name) {
        const token = data && data.token ? String(data.token) : '';
        const body = '<div class="trg-token-plain">'
            + '<div class="hint">令牌「' + esc(name) + '」已创建，可随时点击列表「查看」再次获取明文。</div>'
            + '<code id="trgCreatedToken" class="trg-code trg-token-code mono">' + esc(token) + '</code>'
            + '<div class="trg-plain-actions"><button type="button" id="trgCreatedCopy" class="btn ob-btn primary">复制令牌</button></div>'
            + '</div>';
        const box = OB.modal({
            title: '令牌已创建',
            size: 'sm',
            body: body,
            actions: [{ label: '关闭', onClick: function () { box.close(); } }]
        });
        const copyBtn = box.element.querySelector('#trgCreatedCopy');
        if (copyBtn) {
            copyBtn.addEventListener('click', function () {
                OB.copyText(token);
            });
        }
    }

    /* ---------------- 静态说明页 ---------------- */

    function renderWebhookDoc() {
        const doc = WEBHOOK_DOCS[state.platform] || WEBHOOK_DOCS.github;
        el('trgWebhookUrl').textContent = location.origin + doc.endpoint;
        el('trgPlatformBody').innerHTML = '<div class="trg-doc-item"><h4>' + esc(doc.title) + ' 鉴权方式</h4>'
            + '<p>' + esc(doc.auth) + '</p>'
            + '<h4>事件配置</h4><p>' + esc(doc.events) + '</p></div>';
        const svnUrl = el('trgSvnHookUrl');
        if (svnUrl) {
            svnUrl.textContent = location.origin + '/api/webhooks/svn';
        }
        const tpl = el('trgSvnHookTemplate');
        if (tpl) {
            tpl.textContent = '#!/bin/sh\n'
                + 'REPOS="$1"\n'
                + 'REV="$2"\n'
                + 'TOKEN="<触发令牌>"\n'
                + 'curl -sS --max-time 10 -o /dev/null -X POST \\\n'
                + '  "' + location.origin + '/api/webhooks/svn" \\\n'
                + '  -H "Authorization: Bearer $TOKEN" \\\n'
                + '  -H "Content-Type: application/json" \\\n'
                + '  -d "{\\"projectId\\":<项目ID>,\\"repository\\":\\"$REPOS\\",\\"revision\\":${REV}}" \\\n'
                + '  || true';
        }
    }

    function setOpenApiUrl() {
        el('trgOpenApiUrl').textContent = location.origin + '/api/open/trigger';
    }

    /* ---------------- 子 tab 与事件绑定 ---------------- */

    function applySubtab() {
        Array.prototype.forEach.call(document.querySelectorAll('.trg-subtab'), function (btn) {
            btn.classList.toggle('active', btn.getAttribute('data-subtab') === state.subtab);
        });
        Array.prototype.forEach.call(document.querySelectorAll('.trg-section'), function (sec) {
            sec.style.display = sec.getAttribute('data-section') === state.subtab ? '' : 'none';
        });
        OB.renderBreadcrumb();
        if (state.subtab === 'triggers') {
            loadBaseData().then(loadRules);
        } else if (state.subtab === 'trigger-history') {
            loadHistory();
        } else if (state.subtab === 'trigger-tokens') {
            loadBaseData().then(loadTokens);
        } else if (state.subtab === 'trigger-webhook') {
            renderWebhookDoc();
        } else if (state.subtab === 'trigger-openapi') {
            setOpenApiUrl();
        }
    }

    function readRoute() {
        const raw = OB.route() || 'triggers';
        const key = String(raw).split(/[/?]/)[0];
        state.subtab = SUBTABS.indexOf(key) >= 0 ? key : 'triggers';
        const index = raw.indexOf('?');
        const params = new URLSearchParams(index >= 0 ? raw.slice(index + 1) : '');
        state.history.ruleId = params.get('ruleId') || '';
        writeHistoryInputs();
        applySubtab();
    }

    function switchSubtab(key) {
        if (SUBTABS.indexOf(key) < 0) { return; }
        state.subtab = key;
        const next = OB.route();
        if (next !== key) {
            OB.setRoute(key, true);
        }
        applySubtab();
    }

    function bindEvents() {
        Array.prototype.forEach.call(document.querySelectorAll('.trg-subtab'), function (btn) {
            btn.addEventListener('click', function () {
                switchSubtab(btn.getAttribute('data-subtab'));
            });
        });

        el('trgRuleNew').addEventListener('click', function () { openRuleModal(null); });
        el('trgSearch').addEventListener('click', function () {
            readRuleInputs();
            loadRules();
        });
        el('trgReset').addEventListener('click', function () {
            state.rules = { page: 0, keyword: '', environmentId: '', projectId: '', eventType: '', enabled: '' };
            writeRuleInputs();
            loadRules();
        });
        ['trgKeyword', 'trgEnvFilter', 'trgProjectFilter', 'trgEventFilter', 'trgEnabledFilter'].forEach(function (id) {
            el(id).addEventListener('keydown', function (event) {
                if (event.key === 'Enter') {
                    readRuleInputs();
                    loadRules();
                }
            });
        });

        el('hiSearch').addEventListener('click', function () {
            readHistoryInputs();
            loadHistory();
        });
        el('hiReset').addEventListener('click', function () {
            state.history.ruleId = '';
            state.history = { page: 0, ruleId: '', source: '', eventType: '', result: '', keyword: '', from: '', to: '' };
            writeHistoryInputs();
            loadHistory();
        });
        ['hiKeyword', 'hiFrom', 'hiTo'].forEach(function (id) {
            el(id).addEventListener('keydown', function (event) {
                if (event.key === 'Enter') {
                    readHistoryInputs();
                    loadHistory();
                }
            });
        });

        el('trgTokenNew').addEventListener('click', openTokenModal);
        el('tkSearch').addEventListener('click', function () {
            readTokenInputs();
            loadTokens();
        });
        el('tkReset').addEventListener('click', function () {
            state.tokens = { page: 0, keyword: '', scopeType: '', status: '', token: '' };
            writeTokenInputs();
            loadTokens();
        });
        ['tkKeyword', 'tkTokenValue'].forEach(function (id) {
            el(id).addEventListener('keydown', function (event) {
                if (event.key === 'Enter') {
                    readTokenInputs();
                    loadTokens();
                }
            });
        });

        Array.prototype.forEach.call(document.querySelectorAll('#trgPlatformTabs button[data-platform]'), function (btn) {
            btn.addEventListener('click', function () {
                state.platform = btn.getAttribute('data-platform');
                Array.prototype.forEach.call(document.querySelectorAll('#trgPlatformTabs button'), function (b) {
                    b.classList.toggle('active', b === btn);
                });
                renderWebhookDoc();
            });
        });
        el('trgWebhookCopy').addEventListener('click', function () {
            OB.copyText(el('trgWebhookUrl').textContent);
        });
        const svnHookCopy = el('trgSvnHookUrlCopy');
        if (svnHookCopy) {
            svnHookCopy.addEventListener('click', function () {
                OB.copyText(el('trgSvnHookUrl').textContent);
            });
        }
        el('trgOpenApiCopy').addEventListener('click', function () {
            OB.copyText(el('trgOpenApiUrl').textContent);
        });
        el('trgBearerCopy').addEventListener('click', function () {
            OB.copyText('Authorization: Bearer <token>');
        });

        window.addEventListener('hashchange', function () {
            OB.renderBreadcrumb();
            readRoute();
        });
    }

    async function init() {
        try {
            await OB.requireLogin();
        } catch (e) {
            return;
        }
        OB.bindSidebar();
        bindEvents();
        OB.ensureRoute('triggers');
        readRoute();
    }

    init();
})();
