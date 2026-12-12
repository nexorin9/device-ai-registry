/* ============================================================
 * 设备 AI 算法登记与变更追踪 - 浏览器一屏交互
 * - EventSource 订阅 /api/events/stream (SSE)
 * - 3 tab 切换 (diff / confirm / lineage)，纯前端无刷新
 * - diff 卡片渲染 prev vs new 参数表 diff
 * - confirm 卡片两按钮互斥（设备科 / 信息科）
 * - lineage SVG 渲染 nodes+edges
 * - 8 状态 chip 色彩由 style.css 集中管理
 * ========================================================== */

(function () {
    'use strict';

    // ----------------------------------------------------------
    // 全局状态
    // ----------------------------------------------------------
    /** 已确认的设备科 / 信息科 状态：{ eventId: {device: bool, it: bool} } */
    var confirmState = {};
    /** 客户端最近一次收到的 seq，用于断连重连 Last-Event-ID */
    var lastSeq = null;
    /** 事件总数（含已 registered / dlq / 当前 awaiting 等） */
    var totalEventsSeen = 0;
    /** 已渲染的 diff 卡片事件 ID 集合，防止重复 */
    var renderedDiffEvents = {};
    /** 已渲染的 confirm 卡片事件 ID 集合 */
    var renderedConfirmEvents = {};
    /** 当前激活的 tab id */
    var activeTab = 'diff';

    // ----------------------------------------------------------
    // 工具函数
    // ----------------------------------------------------------
    function $(id) { return document.getElementById(id); }

    function escapeHtml(s) {
        if (s === null || s === undefined) return '';
        return String(s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    /**
     * 把两个对象按 key 对齐，返回逐行 diff 数据
     * 缺失 key 标 "（新增）" 或 "（删除）"，变更标 "changed"
     */
    function diffParams(prevObj, newObj) {
        prevObj = prevObj || {};
        newObj = newObj || {};
        var keys = {};
        Object.keys(prevObj).forEach(function (k) { keys[k] = true; });
        Object.keys(newObj).forEach(function (k) { keys[k] = true; });
        var rows = Object.keys(keys).sort().map(function (k) {
            var p = prevObj[k];
            var n = newObj[k];
            var state;
            if (p === undefined) state = 'added';
            else if (n === undefined) state = 'removed';
            else if (String(p) === String(n)) state = 'unchanged';
            else state = 'changed';
            return { key: k, prev: p, next: n, state: state };
        });
        return rows;
    }

    function renderDiffRows(rows) {
        if (rows.length === 0) {
            return '<tr><td colspan="3" style="text-align:center;color:#9ca3af;">无参数</td></tr>';
        }
        return rows.map(function (r) {
            var oldCls = r.state === 'changed' ? 'changed-old' : 'unchanged';
            var newCls = r.state === 'changed' ? 'changed-new'
                       : r.state === 'added' ? 'changed-new' : 'unchanged';
            var oldText = r.prev === undefined ? '（新增）' : escapeHtml(r.prev);
            var newText = r.next === undefined ? '（删除）' : escapeHtml(r.next);
            return '<tr>'
                 + '<th>' + escapeHtml(r.key) + '</th>'
                 + '<td class="' + oldCls + '">' + oldText + '</td>'
                 + '<td class="' + newCls + '">' + newText + '</td>'
                 + '</tr>';
        }).join('');
    }

    function formatTs(iso) {
        if (!iso) return '-';
        try {
            var d = new Date(iso);
            if (isNaN(d.getTime())) return iso;
            return d.toLocaleString('zh-CN', { hour12: false });
        } catch (e) { return iso; }
    }

    // ----------------------------------------------------------
    // 会话 cookie 管理 —— 与后端 ConfirmController.SESSION_COOKIE 保持一致
    // 后端 /api/events/{id}/confirm 校验 cookie + body.sessionId 双向一致
    // （CSRF + 防同 session 跨人重放）；浏览器需保证二者同源
    // ----------------------------------------------------------
    var SESSION_COOKIE_NAME = 'device_registry_session';

    function getCookie(name) {
        var prefix = name + '=';
        var parts = (document.cookie || '').split(';');
        for (var i = 0; i < parts.length; i++) {
            var c = parts[i].replace(/^\s+/, '');
            if (c.indexOf(prefix) === 0) {
                return decodeURIComponent(c.substring(prefix.length));
            }
        }
        return null;
    }

    function setCookie(name, value, maxAgeSec) {
        var parts = [name + '=' + encodeURIComponent(value), 'path=/', 'SameSite=Lax'];
        if (maxAgeSec) parts.push('max-age=' + maxAgeSec);
        document.cookie = parts.join('; ');
    }

    /**
     * 取或建会话 ID：
     * - 已有 cookie：原值返回（避免双 tab 互相踢人）
     * - 无 cookie：生成新 ID，path=/ 写回浏览器（8 小时有效）
     * - 该值必须同时写进 fetch body.sessionId 才能过 ConfirmController 双向校验
     */
    function ensureSessionId() {
        var existing = getCookie(SESSION_COOKIE_NAME);
        if (existing && existing.length >= 8 && existing.indexOf('sid-') === 0) {
            return existing;
        }
        var sid;
        if (typeof crypto !== 'undefined' && crypto.randomUUID) {
            sid = 'sid-' + crypto.randomUUID();
        } else {
            sid = 'sid-' + Date.now() + '-' + Math.random().toString(36).slice(2, 10);
        }
        setCookie(SESSION_COOKIE_NAME, sid, 8 * 3600);
        return sid;
    }

    // 启动时即落 cookie，便于未点确认按钮前已能展示（调试可见 document.cookie）
    ensureSessionId();

    // ----------------------------------------------------------
    // SSE 连接管理
    // ----------------------------------------------------------
    var evtSource = null;

    function connectSSE() {
        if (evtSource) { try { evtSource.close(); } catch (e) {} }
        var url = '/api/events/stream';
        if (lastSeq !== null) {
            // EventSource 原生支持 lastEventId，但手工构造更可控
            url = '/api/events/stream';
        }
        try {
            // EventSource 自动带 Last-Event-ID 头；服务端从 ring buffer 重放
            evtSource = new EventSource(url);
        } catch (e) {
            console.error('EventSource 构造失败', e);
            setSseStatus(false);
            setTimeout(connectSSE, 3000);
            return;
        }
        evtSource.addEventListener('open', function () {
            setSseStatus(true);
        });
        evtSource.addEventListener('error', function () {
            // EventSource 自动重连；这里只更新状态
            setSseStatus(false);
        });
        evtSource.addEventListener('pipeline-state', function (msg) {
            try {
                var data = JSON.parse(msg.data);
                if (data.seq) lastSeq = String(data.seq);
                handlePipelineEvent(data);
            } catch (e) {
                console.warn('解析 SSE data 失败', e, msg.data);
            }
        });
    }

    function setSseStatus(connected) {
        var el = $('sseStatus');
        if (!el) return;
        if (connected) {
            el.textContent = 'SSE 已连接';
            el.className = 'sse-status connected';
        } else {
            el.textContent = 'SSE 断开 · 自动重连中';
            el.className = 'sse-status disconnected';
        }
    }

    // ----------------------------------------------------------
    // pipeline 事件处理
    // ----------------------------------------------------------
    function handlePipelineEvent(ev) {
        if (!ev || !ev.event_id) return;
        // 重放时 lastSeq 由 EventSource 头回填，避免重复渲染
        if (renderedDiffEvents[ev.event_id] && renderedDiffEvents[ev.event_id].seq >= (ev.seq || 0)) {
            return;
        }
        totalEventsSeen++;
        $('eventCount').textContent = String(totalEventsSeen);

        // 拉取事件详情（prev / new / diff 解释），由后端 /api/events/{id} 提供
        fetchEventDetail(ev.event_id, function (detail) {
            renderDiffCard(ev, detail);
            // 状态变更时同步更新 confirm 卡片
            if (ev.status === 'awaiting_two_man') {
                renderConfirmCard(ev, detail, { device: false, it: false });
            } else if (ev.status === 'registered' || ev.status === 'dlq') {
                removeConfirmCard(ev.event_id);
            } else if (renderedConfirmEvents[ev.event_id]) {
                updateConfirmCardStatus(ev);
            }
        });
    }

    /**
     * 拉取单个事件详情。
     * 后端若未提供 GET /api/events/{id} 端点（项目当前未实现），则降级到仅显示 chip
     */
    function fetchEventDetail(eventId, cb) {
        fetch('/api/events/' + encodeURIComponent(eventId), {
            method: 'GET',
            credentials: 'include',
            headers: { 'Accept': 'application/json' }
        }).then(function (resp) {
            if (!resp.ok) {
                // 降级：用最少字段渲染卡片
                cb({
                    event_id: eventId,
                    change_type: '-',
                    prev_version_params: {},
                    new_version_params: {},
                    diff_explanation: null
                });
                return null;
            }
            return resp.json();
        }).then(function (j) {
            if (j) cb(j);
        }).catch(function () {
            cb({
                event_id: eventId,
                change_type: '-',
                prev_version_params: {},
                new_version_params: {},
                diff_explanation: null
            });
        });
    }

    // ----------------------------------------------------------
    // Diff 卡片渲染
    // ----------------------------------------------------------
    function renderDiffCard(ev, detail) {
        var list = $('diffList');
        var empty = $('diffEmpty');
        if (empty && empty.parentNode === list) list.removeChild(empty);

        var prev = detail.prev_version_params || {};
        var next = detail.new_version_params || {};
        var rows = diffParams(prev, next);
        var diff = detail.diff_explanation;

        var aiSection = '';
        if (diff) {
            var fallback = diff.fallback ? '<span class="ai-fallback-flag">降级</span>' : '';
            aiSection = '<div class="diff-section-title">ModelGateway 解释</div>'
                      + '<div class="ai-explain">'
                      +   '<div class="field-row"><span class="field-label">why：</span>' + escapeHtml(diff.why || '（无）') + '</div>'
                      +   '<div class="field-row"><span class="field-label">improvement：</span>' + escapeHtml(diff.improvement || '（无）') + '</div>'
                      +   '<div class="field-row"><span class="field-label">suspicious_score：</span>' + escapeHtml(diff.suspicious_score == null ? '-' : String(diff.suspicious_score)) + ' '
                      +     fallback + '</div>'
                      + '</div>';
        }

        var html = ''
            + '<div class="diff-card" id="diffcard-' + escapeHtml(ev.event_id) + '">'
            +   '<div class="diff-header">'
            +     '<div class="diff-meta">'
            +       '<strong>' + escapeHtml(ev.algorithm_id || '-') + '</strong>'
            +       ' · 设备 <strong>' + escapeHtml(ev.device_master_key || '-') + '</strong>'
            +       ' · change_type <strong>' + escapeHtml(detail.change_type || '-') + '</strong>'
            +     '</div>'
            +     '<span class="chip chip-' + escapeHtml(ev.status || 'queued') + '">'
            +       escapeHtml(ev.status || 'queued') + '</span>'
            +   '</div>'
            +   '<div style="font-size:12px;color:#6b7280;margin-bottom:6px;">'
            +     'event_id: <code>' + escapeHtml(ev.event_id) + '</code>'
            +     ' · worker: <code>' + escapeHtml(ev.worker || '-') + '</code>'
            +     ' · occurred_at: ' + formatTs(ev.occurred_at)
            +   '</div>'
            +   '<div class="diff-section-title">参数对比（prev → new）</div>'
            +   '<table class="diff-table"><thead><tr><th>字段</th><th>prev</th><th>new</th></tr></thead><tbody>'
            +     renderDiffRows(rows)
            +   '</tbody></table>'
            +   aiSection
            + '</div>';

        var existing = $('diffcard-' + ev.event_id);
        if (existing) {
            existing.outerHTML = html;
        } else {
            list.insertAdjacentHTML('afterbegin', html);
        }
        renderedDiffEvents[ev.event_id] = { seq: ev.seq || 0, status: ev.status };
    }

    function updateDiffCardChipOnly(ev) {
        var card = $('diffcard-' + ev.event_id);
        if (!card) return;
        var chip = card.querySelector('.chip');
        if (chip) {
            chip.className = 'chip chip-' + ev.status;
            chip.textContent = ev.status;
        }
    }

    // ----------------------------------------------------------
    // Confirm 卡片渲染
    // ----------------------------------------------------------
    function renderConfirmCard(ev, detail, progress) {
        var list = $('confirmList');
        var empty = $('confirmEmpty');
        if (empty && empty.parentNode === list) list.removeChild(empty);

        confirmState[ev.event_id] = progress || { device: false, it: false };
        renderedConfirmEvents[ev.event_id] = true;

        var card = renderConfirmCardInner(ev, detail, confirmState[ev.event_id]);
        var existing = $('confirmcard-' + ev.event_id);
        if (existing) {
            existing.outerHTML = card;
        } else {
            list.insertAdjacentHTML('afterbegin', card);
        }
    }

    function renderConfirmCardInner(ev, detail, prog) {
        var deviceCls = prog.device ? 'btn-device clicked' : 'btn-device';
        var itCls = prog.it ? 'btn-it clicked' : 'btn-it';
        var deviceDisabled = prog.device ? 'disabled' : '';
        var itDisabled = prog.it ? 'disabled' : '';
        return ''
            + '<div class="confirm-card" id="confirmcard-' + escapeHtml(ev.event_id) + '">'
            +   '<div class="confirm-header">'
            +     '<div>'
            +       '<strong>' + escapeHtml(ev.algorithm_id || '-') + '</strong>'
            +       ' · ' + escapeHtml(ev.device_master_key || '-')
            +       '<div class="confirm-event-id">event_id: ' + escapeHtml(ev.event_id) + '</div>'
            +     '</div>'
            +     '<span class="chip chip-' + escapeHtml(ev.status || 'queued') + '">'
            +       escapeHtml(ev.status || 'queued') + '</span>'
            +   '</div>'
            +   '<div class="confirm-progress">'
            +     '进度：设备科 ' + (prog.device ? '✓' : '○') + ' / 信息科 ' + (prog.it ? '✓' : '○')
            +   '</div>'
            +   '<div class="confirm-buttons">'
            +     '<button class="' + deviceCls + '" data-event-id="' + escapeHtml(ev.event_id)
            +       '" data-role="device_engineer" ' + deviceDisabled + '>设备科确认</button>'
            +     '<button class="' + itCls + '" data-event-id="' + escapeHtml(ev.event_id)
            +       '" data-role="it_engineer" ' + itDisabled + '>信息科确认</button>'
            +   '</div>'
            + '</div>';
    }

    function updateConfirmCardStatus(ev) {
        var card = $('confirmcard-' + ev.event_id);
        if (!card) return;
        var chip = card.querySelector('.chip');
        if (chip) {
            chip.className = 'chip chip-' + ev.status;
            chip.textContent = ev.status;
        }
    }

    function removeConfirmCard(eventId) {
        var card = $('confirmcard-' + eventId);
        if (card) card.parentNode.removeChild(card);
        delete renderedConfirmEvents[eventId];
        delete confirmState[eventId];
        // 若 confirmList 空了，恢复 empty-state
        var list = $('confirmList');
        if (list && list.children.length === 0) {
            list.innerHTML = '<div class="empty-state" id="confirmEmpty">'
                + '暂无待确认事件。事件完成 transformer 链后会进入本标签，等待设备科 + 信息科各点一次确认按钮放行。</div>';
        }
    }

    // ----------------------------------------------------------
    // 双门禁按钮点击
    // ----------------------------------------------------------
    document.addEventListener('click', function (e) {
        var btn = e.target;
        if (!(btn && btn.classList && (btn.classList.contains('btn-device') || btn.classList.contains('btn-it')))) {
            return;
        }
        var eventId = btn.getAttribute('data-event-id');
        var role = btn.getAttribute('data-role');
        if (!eventId || !role) return;
        if (btn.disabled) return; // 防双击

        // session_id 双向绑定：cookie 与 body 同值，过 ConfirmController 校验
        var sessionId = ensureSessionId();
        var operatorId = role === 'device_engineer' ? 'device-001' : 'it-001';

        // 乐观禁用：点过的按钮立刻置灰，避免双击 / 重复提交
        btn.disabled = true;
        btn.textContent = role === 'device_engineer' ? '设备科：已提交…' : '信息科：已提交…';

        fetch('/api/events/' + encodeURIComponent(eventId) + '/confirm', {
            method: 'POST',
            credentials: 'include', // 自动带 device_registry_session cookie
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                operator_id: operatorId,
                operator_role: role,
                session_id: sessionId // 与 cookie 同值
            })
        }).then(function (resp) {
            if (!resp.ok) {
                alert('确认失败：HTTP ' + resp.status + '（可能 cookie 失效或同角色重复点击）');
                btn.disabled = false;
                btn.textContent = role === 'device_engineer' ? '设备科确认' : '信息科确认';
                return null;
            }
            return resp.json();
        }).then(function (j) {
            if (!j) return;
            // 1) 乐观更新本地状态；SSE 推送的下一个 pipeline-state 事件会再覆盖
            if (!confirmState[eventId]) confirmState[eventId] = { device: false, it: false };
            if (role === 'device_engineer') confirmState[eventId].device = true;
            if (role === 'it_engineer') confirmState[eventId].it = true;
            // 2) 优先用服务端返回的 status（更准），缺省时按 outcome 推
            var newStatus = j.status;
            if (!newStatus) {
                newStatus = (j.outcome === 'REGISTERED') ? 'registered' : 'awaiting_two_man';
            }
            // 3) 重渲染 confirm 卡片（按钮互斥 + chip 状态）
            var ev = { event_id: eventId, status: newStatus,
                       algorithm_id: j.algorithm_id, device_master_key: j.device_master_key };
            fetchEventDetail(eventId, function (detail) {
                renderConfirmCard(ev, detail, confirmState[eventId]);
                // 4) 同步刷新 diff 卡片的 chip（同一事件可能在两 tab 都渲染过）
                var diffCard = $('diffcard-' + eventId);
                if (diffCard) {
                    var chip = diffCard.querySelector('.chip');
                    if (chip) {
                        chip.className = 'chip chip-' + newStatus;
                        chip.textContent = newStatus;
                    }
                }
            });
        }).catch(function (err) {
            alert('确认失败：' + err.message);
            btn.disabled = false;
            btn.textContent = role === 'device_engineer' ? '设备科确认' : '信息科确认';
        });
    });

    // ----------------------------------------------------------
    // Tab 切换
    // ----------------------------------------------------------
    function switchTab(tabId) {
        activeTab = tabId;
        document.querySelectorAll('.tab-btn').forEach(function (b) {
            b.classList.toggle('active', b.getAttribute('data-tab') === tabId);
        });
        document.querySelectorAll('.tab-pane').forEach(function (p) {
            p.classList.toggle('active', p.id === 'pane-' + tabId);
        });
    }

    document.querySelectorAll('.tab-btn').forEach(function (btn) {
        btn.addEventListener('click', function () {
            switchTab(btn.getAttribute('data-tab'));
        });
    });

    // ----------------------------------------------------------
    // Lineage tab —— 推 /api/trace/run + 渲染 SVG
    // ----------------------------------------------------------

    /**
     * 判定节点是否被 ModelGateway.classifyAiReconstruct 标记。
     * 兼容三种来源字段名（按 spec 优先 ai_reconstruct）：
     *   - n.ai_reconstruct            —— ModelGateway 输出的布尔（首选）
     *   - n.ai_reconstruct_flag       —— 旧版命名兼容
     *   - n.classifier === 'ai_reconstruct' —— 边分类器 / 节点分类器共用
     */
    function isAiReconstruct(n) {
        if (!n) return false;
        if (n.ai_reconstruct === true) return true;
        if (n.ai_reconstruct_flag === true) return true;
        if (n.classifier === 'ai_reconstruct') return true;
        if (n.tags && n.tags.indexOf('ai_reconstruct') >= 0) return true;
        return false;
    }

    function renderLineageSvg(graph) {
        var container = $('lineageSvgContainer');
        if (!graph || !graph.nodes || graph.nodes.length === 0) {
            container.innerHTML = ''
                + '<svg width="100%" height="360" viewBox="0 0 800 360">'
                +   '<text x="400" y="180" text-anchor="middle" class="legend" fill="#9ca3af">'
                +     '无数据：算法未登记或时间窗内无相关检查/报告</text></svg>'
                + '<div class="lineage-legend">'
                +   '黄色节点 = ModelGateway.classifyAiReconstruct = true（反 AI 投毒标记）</div>';
            return;
        }
        // 简单网格布局：每行 3 个节点
        var nodes = graph.nodes;
        var edges = graph.edges || [];
        var w = 220, h = 96, gapX = 40, gapY = 60;
        var cols = Math.min(3, nodes.length);
        var svgW = cols * (w + gapX) + gapX;
        var svgH = Math.ceil(nodes.length / cols) * (h + gapY) + gapY;
        var nodeIndex = {};
        var highlightCount = 0;
        nodes.forEach(function (n, i) {
            nodeIndex[n.id] = i;
            n._x = gapX + (i % cols) * (w + gapX);
            n._y = gapY + Math.floor(i / cols) * (h + gapY);
        });
        var nodeSvg = nodes.map(function (n) {
            var highlight = isAiReconstruct(n);
            if (highlight) highlightCount++;
            var badge = highlight
                ? '<g class="badge">'
                +   '<rect x="148" y="6" width="64" height="18" rx="9" fill="#fbbf24" stroke="#b45309" stroke-width="1"/>'
                +   '<text x="180" y="19" text-anchor="middle" fill="#78350f" font-size="11" font-weight="600">'
                +     'ModelGateway</text>'
                + '</g>'
                : '';
            var reason = n.ai_reconstruct_reason || n.reason || '';
            return '<g class="node' + (highlight ? ' highlight' : '') + '" transform="translate('
                 + n._x + ',' + n._y + ')" data-node-id="' + escapeHtml(n.id) + '">'
                 + '<rect width="' + w + '" height="' + h + '" rx="6"></rect>'
                 + badge
                 + '<text x="12" y="22">' + escapeHtml(n.label || n.id) + '</text>'
                 + '<text x="12" y="44" fill="#6b7280">type: ' + escapeHtml(n.type || '-') + '</text>'
                 + '<text x="12" y="62" fill="#6b7280">id: ' + escapeHtml(n.id) + '</text>'
                 + (highlight && reason
                    ? '<text x="12" y="82" fill="#b45309" font-size="10">' + escapeHtml(reason) + '</text>'
                    : '')
                 + '</g>';
        }).join('');
        var edgeSvg = edges.map(function (e) {
            var from = nodes[nodeIndex[e.from]];
            var to = nodes[nodeIndex[e.to]];
            if (!from || !to) return '';
            var x1 = from._x + w;
            var y1 = from._y + h / 2;
            var x2 = to._x;
            var y2 = to._y + h / 2;
            var cls = (e.classifier === 'ai_reconstruct') ? 'edge highlight' : 'edge';
            var title = (e.classifier === 'ai_reconstruct')
                ? ' <title>ModelGateway.classifyAiReconstruct = true</title>'
                : '';
            return '<path class="' + cls + '" d="M' + x1 + ',' + y1 + ' C' + (x1 + 40) + ',' + y1
                 + ' ' + (x2 - 40) + ',' + y2 + ' ' + x2 + ',' + y2 + '"></path>' + title;
        }).join('');
        var legend = ''
            + '<div class="lineage-legend">'
            +   '<span class="legend-swatch legend-swatch-node"></span>'
            +   '黄色节点 = ModelGateway.classifyAiReconstruct = true（反 AI 投毒标记）'
            +   ' &nbsp;·&nbsp; 共 ' + highlightCount + ' / ' + nodes.length + ' 个节点被标记'
            + '</div>';
        container.innerHTML = '<svg width="' + svgW + '" height="' + svgH + '" viewBox="0 0 '
                            + svgW + ' ' + svgH + '">'
                            + edgeSvg + nodeSvg + '</svg>' + legend;
    }

    $('lineageRunBtn').addEventListener('click', function () {
        var btn = $('lineageRunBtn');
        var eventId = $('lineageEventId').value.trim();
        var since = $('lineageSince').value;
        var until = $('lineageUntil').value;
        if (!eventId) { alert('请输入事件 ID'); return; }
        btn.disabled = true;
        btn.textContent = '推 trace 中…';
        fetch('/api/trace/run', {
            method: 'POST',
            credentials: 'include',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                event_id: eventId,
                since: since || null,
                until: until || null
            })
        }).then(function (resp) {
            btn.disabled = false;
            btn.textContent = '推 trace / 跑血缘';
            if (!resp.ok) {
                alert('trace 启动失败：HTTP ' + resp.status);
                return null;
            }
            return resp.json();
        }).then(function (j) {
            if (!j) return;
            // 同步拉一次最新 graph 显示（异步 SSE 推送 trace_done 也会再刷新）
            if (j.graph) renderLineageSvg(j.graph);
        }).catch(function (err) {
            btn.disabled = false;
            btn.textContent = '推 trace / 跑血缘';
            alert('trace 启动失败：' + err.message);
        });
    });

    // 监听 trace_done 事件（SSE 推送），刷新血缘图
    function handleTraceEvent(payload) {
        if (activeTab !== 'lineage') return;
        if (payload && payload.graph) renderLineageSvg(payload.graph);
    }

    // 在原 SSE handler 上挂一个 trace_done 监听
    function attachTraceHandler() {
        if (!evtSource) { setTimeout(attachTraceHandler, 200); return; }
        evtSource.addEventListener('trace_done', function (msg) {
            try { handleTraceEvent(JSON.parse(msg.data)); }
            catch (e) { console.warn('trace_done 解析失败', e); }
        });
    }

    // ----------------------------------------------------------
    // 初始化
    // ----------------------------------------------------------
    document.addEventListener('DOMContentLoaded', function () {
        connectSSE();
        attachTraceHandler();
    });

    // 直接同步执行一次（页面 DOMContentLoaded 已发生）
    if (document.readyState === 'loading') {
        // DOMContentLoaded 监听已在上面注册
    } else {
        connectSSE();
        attachTraceHandler();
    }

})();
