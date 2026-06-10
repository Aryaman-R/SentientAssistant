// ── PULSE panel (insights dashboard) + alarms ───────
// Renders GET /api/insights into #panel-insights and gives the sleep panel a
// working alarm list (GET/POST/DELETE /api/alarms + the ALARM_FIRED command).
// Classic script, loaded after app.js; extends app.js via the house
// wrap-and-delegate pattern (see executeCommand wrapper in app.js).

// ── PULSE rendering ─────────────────────────────────

let insightsLoading = false;

function insightsEsc(s) {
    return typeof escapeHtml === 'function' ? escapeHtml(String(s)) :
        String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function insightsSpark(values, width, height, color) {
    const max = Math.max(1, ...values);
    const bw = width / values.length;
    const bars = values.map((v, i) => {
        const h = Math.max(1, Math.round((v / max) * (height - 2)));
        return `<rect x="${(i * bw + 1).toFixed(1)}" y="${height - h}" width="${Math.max(1, bw - 2).toFixed(1)}" height="${h}" rx="1" fill="${color}"/>`;
    }).join('');
    return `<svg class="pulse-spark" viewBox="0 0 ${width} ${height}" preserveAspectRatio="none">${bars}</svg>`;
}

function insightsDelta(deltas, metric) {
    const d = (deltas || []).find(x => x.metric === metric);
    if (!d || d.pct === undefined || d.pct === null) return '';
    const up = d.pct >= 0;
    const cls = up ? 'pulse-delta-up' : 'pulse-delta-down';
    return `<span class="pulse-delta ${cls}">${up ? '▲' : '▼'} ${Math.abs(Math.round(d.pct))}%</span>`;
}

function insightsCard(title, bodyHtml, extraClass) {
    return `<div class="pulse-card ${extraClass || ''}">
        <div class="pulse-card-title">${insightsEsc(title)}</div>
        <div class="pulse-card-body">${bodyHtml}</div>
    </div>`;
}

async function refreshInsights() {
    const content = document.getElementById('insightsContent');
    if (!content || insightsLoading) return;
    insightsLoading = true;
    try {
        const [insRes, egressRes] = await Promise.all([
            fetch('/api/insights?days=7'),
            fetch('/api/egress?logLimit=1').catch(() => null),
        ]);
        if (!insRes.ok) throw new Error('HTTP ' + insRes.status);
        const d = await insRes.json();
        const egress = egressRes && egressRes.ok ? await egressRes.json() : null;
        renderInsights(content, d, egress);
    } catch (e) {
        content.innerHTML = `<div class="memory-empty">PULSE needs a master running the latest build · ${insightsEsc(e.message)}</div>`;
    } finally {
        insightsLoading = false;
    }
}

function renderInsights(content, d, egress) {
    const days = d.days || [];
    const sum = (key) => days.reduce((a, x) => a + (x[key] || 0), 0);
    const chatTotal = sum('chatTurns');
    const voiceTotal = sum('voiceTurns');
    const cmdTotal = sum('commands');

    const glance = `
        <div class="pulse-stats">
            <div class="pulse-stat"><span class="pulse-num">${chatTotal}</span><span class="pulse-lbl">chats</span>${insightsDelta(d.deltas, 'chatTurns')}</div>
            <div class="pulse-stat"><span class="pulse-num">${voiceTotal}</span><span class="pulse-lbl">voice</span>${insightsDelta(d.deltas, 'voiceTurns')}</div>
            <div class="pulse-stat"><span class="pulse-num">${cmdTotal}</span><span class="pulse-lbl">commands</span>${insightsDelta(d.deltas, 'commands')}</div>
            <div class="pulse-stat"><span class="pulse-num">${d.streakDays || 0}</span><span class="pulse-lbl">day streak</span></div>
        </div>`;

    const activity = `
        ${insightsSpark(days.map(x => x.chatTurns || 0), 280, 48, 'var(--accent-green)')}
        <div class="pulse-axis">${days.map(x => `<span>${insightsEsc((x.date || '').slice(5))}</span>`).join('')}</div>`;

    const hours = d.hourHistogram || new Array(24).fill(0);
    const clock = `
        ${insightsSpark(hours, 280, 40, 'var(--accent-blue)')}
        <div class="pulse-axis"><span>00</span><span>06</span><span>12</span><span>18</span><span>23</span></div>`;

    const models = (d.models || []).slice(0, 5);
    const modelMax = Math.max(1, ...models.map(m => m.count));
    const engineRows = models.length === 0 ? '<div class="pulse-dim">No model activity yet</div>' :
        models.map(m => `
            <div class="pulse-bar-row">
                <span class="pulse-bar-label" title="${insightsEsc(m.model)}">${insightsEsc(String(m.model).split('/').pop())}</span>
                <span class="pulse-bar-track"><span class="pulse-bar-fill" style="width:${Math.round(m.count / modelMax * 100)}%"></span></span>
                <span class="pulse-bar-count">${m.count}</span>
            </div>`).join('');

    const cmds = (d.topCommands || []).slice(0, 6);
    const cmdRows = cmds.length === 0 ? '<div class="pulse-dim">No commands this week</div>' :
        cmds.map(c => `<div class="pulse-kv"><span>${insightsEsc(c.action)}</span><span>${c.count}</span></div>`).join('');

    const kg = d.kg || {};
    const facts = (kg.topFacts || []).slice(0, 4);
    const knowledge = `
        <div class="pulse-kv"><span>facts learned this week</span><span>${kg.addedInWindow ?? 0}</span></div>
        <div class="pulse-kv"><span>total facts</span><span>${kg.total ?? 0}</span></div>
        <div class="pulse-kv"><span>memories added</span><span>${(d.memory && d.memory.addedInWindow) ?? 0}</span></div>
        ${facts.map(f => `<div class="pulse-fact">· ${insightsEsc(f)}</div>`).join('')}`;

    const cards = d.cards || {};
    const learn = `
        <div class="pulse-kv"><span>cards due today</span><span>${cards.dueToday ?? 0}</span></div>
        <div class="pulse-kv"><span>reviewed this week</span><span>${cards.reviewedInWindow ?? 0}</span></div>
        <div class="pulse-kv"><span>total cards</span><span>${cards.total ?? 0}</span></div>`;

    let privacy = '<div class="pulse-dim">Egress data unavailable</div>';
    if (egress && egress.destinations) {
        const dests = egress.destinations
            .filter(x => !x.isLocal && (x.bytesOut > 0 || x.blocked > 0))
            .sort((a, b) => b.bytesOut - a.bytesOut).slice(0, 5);
        const fmt = (n) => n > 1048576 ? (n / 1048576).toFixed(1) + ' MB' : n > 1024 ? (n / 1024).toFixed(1) + ' KB' : n + ' B';
        privacy = (egress.panicMode ? '<div class="pulse-panic">PANIC MODE ACTIVE — all egress blocked</div>' : '') +
            (dests.length === 0 ? '<div class="pulse-dim">Nothing has left this device</div>' :
                dests.map(x => `<div class="pulse-kv"><span>${insightsEsc(x.label || x.id)}</span><span>${fmt(x.bytesOut)} out${x.blocked ? ` · <em>${x.blocked} blocked</em>` : ''}</span></div>`).join(''));
    }

    content.innerHTML = `
        <div class="pulse-grid">
            ${insightsCard('WEEK AT A GLANCE', glance, 'pulse-wide')}
            ${insightsCard('CHAT ACTIVITY · 7 DAYS', activity)}
            ${insightsCard('BUSIEST HOURS', clock)}
            ${insightsCard('ENGINE MIX', engineRows)}
            ${insightsCard('TOP COMMANDS', cmdRows)}
            ${insightsCard('KNOWLEDGE', knowledge)}
            ${insightsCard('LEARNING', learn)}
            ${insightsCard('PRIVACY · DATA OUT', privacy)}
        </div>
        <div class="pulse-footer">computed ${new Date(d.generatedAt || Date.now()).toLocaleTimeString()} · refreshes on open</div>`;
}

// ── Alarms (sleep panel) ────────────────────────────

async function refreshAlarms() {
    const list = document.getElementById('alarmList');
    if (!list) return;
    try {
        const res = await fetch('/api/alarms');
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const data = await res.json();
        const alarms = (data.alarms || []).slice().sort();
        list.innerHTML = alarms.length === 0
            ? '<div class="alarm-empty">No alarms set</div>'
            : alarms.map(t => `
                <div class="alarm-row">
                    <span class="alarm-time">${insightsEsc(t)}</span>
                    <button class="remove-btn alarm-del" data-time="${insightsEsc(t)}" title="Delete alarm">✕</button>
                </div>`).join('');
        list.querySelectorAll('.alarm-del').forEach(btn => btn.addEventListener('click', async () => {
            await fetch('/api/alarms/' + encodeURIComponent(btn.dataset.time), { method: 'DELETE' });
            toast(`Alarm ${btn.dataset.time} deleted`);
            refreshAlarms();
        }));
    } catch (e) {
        list.innerHTML = '<div class="alarm-empty">Alarms need the latest master build</div>';
    }
}

async function addAlarmFromInput() {
    const input = document.getElementById('alarmTimeInput');
    if (!input || !input.value) return;
    const res = await fetch('/api/alarms', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ time: input.value })
    });
    if (res.ok) {
        toast(`Alarm set for ${input.value}`, { type: 'success' });
        input.value = '';
        refreshAlarms();
    } else {
        toast('Could not set alarm', { type: 'error' });
    }
}

const alarmAddBtn = document.getElementById('alarmAddBtn');
if (alarmAddBtn) alarmAddBtn.addEventListener('click', addAlarmFromInput);
const alarmTimeInput = document.getElementById('alarmTimeInput');
if (alarmTimeInput) alarmTimeInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') addAlarmFromInput();
});

// ── Alarm ring ──────────────────────────────────────

let alarmRingCtx = null;
let alarmRingTimer = null;

function ringAlarm(timeLabel) {
    stopAlarmRing();
    try {
        alarmRingCtx = new (window.AudioContext || window.webkitAudioContext)();
        let beepCount = 0;
        const beep = () => {
            if (!alarmRingCtx || beepCount++ > 90) { stopAlarmRing(); return; }   // ~60s max
            const osc = alarmRingCtx.createOscillator();
            const gain = alarmRingCtx.createGain();
            osc.type = 'square';
            osc.frequency.value = beepCount % 2 ? 880 : 660;
            gain.gain.setValueAtTime(0.12, alarmRingCtx.currentTime);
            gain.gain.exponentialRampToValueAtTime(0.001, alarmRingCtx.currentTime + 0.4);
            osc.connect(gain).connect(alarmRingCtx.destination);
            osc.start();
            osc.stop(alarmRingCtx.currentTime + 0.45);
        };
        beep();
        alarmRingTimer = setInterval(beep, 650);
    } catch (e) { /* no audio permission — toast still shows */ }

    toast(`⏰ ALARM — ${timeLabel}`, {
        type: 'warn', timeout: 0,
        action: { label: 'DISMISS', fn: stopAlarmRing }
    });
    if ('Notification' in window && Notification.permission === 'granted') {
        try { new Notification('Sentient alarm', { body: `It's ${timeLabel}`, icon: '/icon-192.png' }); } catch (e) { }
    }
}

function stopAlarmRing() {
    if (alarmRingTimer) { clearInterval(alarmRingTimer); alarmRingTimer = null; }
    if (alarmRingCtx) { try { alarmRingCtx.close(); } catch (e) { } alarmRingCtx = null; }
}

// ── Hook into app.js (wrap-and-delegate, house pattern) ──

const insightsOriginalExecuteCommand = executeCommand;
executeCommand = function (action, param) {
    switch (action) {
        case 'ALARM_FIRED':
            ringAlarm(param || '');
            return;
        case 'ALARM_SET':
        case 'ALARM_DELETED':
            if (window.activePanels && window.activePanels.has('sleep')) refreshAlarms();
            return;
        default:
            return insightsOriginalExecuteCommand(action, param);
    }
};

// Notification permission is requested on first sleep-panel open (never on boot).
let alarmNotifAsked = false;
const insightsOriginalOpenPanel = openPanel;
openPanel = function (name) {
    insightsOriginalOpenPanel(name);
    if (name === 'insights') refreshInsights();
    if (name === 'sleep') {
        refreshAlarms();
        if (!alarmNotifAsked && 'Notification' in window && Notification.permission === 'default') {
            alarmNotifAsked = true;
            Notification.requestPermission().catch(() => { });
        }
    }
};
