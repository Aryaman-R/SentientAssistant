// ── Command palette + global keyboard shortcuts ─────
// Ctrl/Cmd+K  → fuzzy palette over every action in the app
// Alt+1..0    → toggle panels in sidebar order
// ?           → keyboard-shortcut cheatsheet (outside inputs)
// Loaded after app.js/toasts.js as a classic script; calls app.js globals
// late-bound (resolved at run time), each guarded so a missing feature
// degrades to a toast instead of throwing.

const PALETTE_PANELS = ['home', 'voice', 'study', 'tasks', 'calendar', 'sleep', 'spotify', 'memory', 'agents', 'settings', 'insights'];
const PALETTE_RECENTS_KEY = 'sentient_palette_recent';
const PALETTE_MAX_RESULTS = 12;

let paletteOverlay = null;
let paletteInputEl = null;
let paletteListEl = null;
let paletteHintEl = null;
let paletteSelected = 0;
let paletteResults = [];
let paletteInputAction = null;   // non-null → prompt mode for that action
let paletteAutomations = [];     // fetched lazily per open
let cheatsheetOverlay = null;

function paletteHasPanel(name) {
    return !!document.getElementById('panel-' + name);
}

function paletteCall(fnName, ...args) {
    const fn = window[fnName];
    if (typeof fn === 'function') { fn(...args); return true; }
    toast(`Unavailable: ${fnName}`, { type: 'warn' });
    return false;
}

async function palettePost(path, body, okMsg, errMsg) {
    try {
        const res = await fetch(path, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body || {})
        });
        if (!res.ok) throw new Error('HTTP ' + res.status);
        if (okMsg) toast(okMsg, { type: 'success' });
        return res;
    } catch (e) {
        toast((errMsg || 'Action failed') + ` (${e.message})`, { type: 'error' });
        return null;
    }
}

// Static action registry. cat is the dim right-hand hint.
const PALETTE_ACTIONS = [
    // Panels
    ...PALETTE_PANELS.map(name => ({
        id: 'panel:' + name,
        title: `Go to ${name === 'insights' ? 'PULSE' : name.toUpperCase()}`,
        cat: 'panel',
        keywords: `open panel show ${name}`,
        when: () => paletteHasPanel(name),
        run: () => paletteCall('openPanel', name)
    })),
    {
        id: 'panel:close-all', title: 'Close all panels', cat: 'panel', keywords: 'hide clear workspace',
        run: () => { if (window.activePanels) [...window.activePanels].forEach(p => closePanel(p)); }
    },

    // Chat
    {
        id: 'chat:focus', title: 'Focus chat input', cat: 'chat', keywords: 'type message terminal',
        run: () => { paletteCall('openPanel', 'home'); const i = document.getElementById('chatInput'); if (i) i.focus(); }
    },
    {
        id: 'chat:stop', title: 'Stop AI response', cat: 'chat', keywords: 'interrupt cancel halt',
        run: () => { paletteCall('sendWS', { type: 'stop' }); toast('Response stopped'); }
    },
    {
        id: 'chat:regenerate', title: 'Regenerate last reply', cat: 'chat', keywords: 'retry again redo',
        when: () => typeof window.regenerateLastReply === 'function',
        run: () => paletteCall('regenerateLastReply')
    },

    // Focus timer
    { id: 'timer:start', title: 'Timer: start', cat: 'focus', keywords: 'focus pomodoro play resume', run: () => { paletteCall('openPanel', 'study'); paletteCall('startTimer'); } },
    { id: 'timer:pause', title: 'Timer: pause', cat: 'focus', keywords: 'focus hold', run: () => paletteCall('pauseTimer') },
    { id: 'timer:cancel', title: 'Timer: cancel', cat: 'focus', keywords: 'focus stop reset', run: () => paletteCall('cancelTimer') },
    {
        id: 'timer:set', title: 'Timer: set minutes…', cat: 'focus', keywords: 'focus pomodoro custom length',
        input: {
            placeholder: 'Minutes (e.g. 25) — Enter to set & start',
            run: (v) => {
                const mins = parseInt(v, 10);
                if (!mins || mins < 1 || mins > 600) { toast('Enter 1–600 minutes', { type: 'warn' }); return false; }
                paletteCall('openPanel', 'study');
                paletteCall('setTimerMinutes', mins);
                paletteCall('startTimer');
                toast(`Focus timer: ${mins} min`, { type: 'success' });
            }
        }
    },

    // Tasks & commitments
    {
        id: 'task:add', title: 'Add task…', cat: 'tasks', keywords: 'todo new create',
        input: {
            placeholder: 'Task title — Enter to add',
            run: async (v) => {
                if (!v.trim()) return false;
                const ok = await palettePost('/api/tasks', { title: v.trim() }, `Task added: ${v.trim()}`, 'Could not add task');
                if (ok && window.activePanels && window.activePanels.has('tasks')) paletteCall('refreshTaskLists');
            }
        }
    },
    {
        id: 'commitment:add', title: 'Add commitment…', cat: 'tasks', keywords: 'promise recurring',
        input: {
            placeholder: 'Commitment text — Enter to add',
            run: async (v) => {
                if (!v.trim()) return false;
                await palettePost('/api/commitments', { text: v.trim() }, 'Commitment added', 'Could not add commitment');
            }
        }
    },

    // Spotify
    { id: 'spotify:pause', title: 'Spotify: pause', cat: 'music', keywords: 'music stop playback', run: () => palettePost('/api/spotify/pause', {}, 'Paused', 'Spotify pause failed') },
    { id: 'spotify:resume', title: 'Spotify: resume', cat: 'music', keywords: 'music play continue', run: () => palettePost('/api/spotify/resume', {}, 'Resumed', 'Spotify resume failed') },
    { id: 'spotify:next', title: 'Spotify: next track', cat: 'music', keywords: 'music skip forward', run: () => palettePost('/api/spotify/skip', {}, 'Skipped', 'Spotify skip failed') },
    { id: 'spotify:prev', title: 'Spotify: previous track', cat: 'music', keywords: 'music back', run: () => palettePost('/api/spotify/previous', {}, 'Previous track', 'Spotify failed') },
    {
        id: 'spotify:search', title: 'Spotify: search…', cat: 'music', keywords: 'music find song artist',
        input: {
            placeholder: 'Search Spotify — Enter to search',
            run: (v) => {
                if (!v.trim()) return false;
                paletteCall('openPanel', 'spotify');
                const input = document.getElementById('spotifySearch');
                if (input) { input.value = v.trim(); }
                paletteCall('doSpotifySearch');
            }
        }
    },
    {
        id: 'spotify:aidj', title: 'Spotify: AI DJ from a mood…', cat: 'music', keywords: 'music vibe playlist generate',
        input: {
            placeholder: 'Describe the mood — Enter to let the DJ spin',
            run: async (v) => {
                if (!v.trim()) return false;
                toast('AI DJ is thinking…');
                await palettePost('/api/spotify/ai-dj', { mood: v.trim() }, 'AI DJ queued your mix', 'AI DJ failed');
            }
        }
    },

    // Alarms
    {
        id: 'alarm:set', title: 'Set alarm…', cat: 'alarms', keywords: 'wake clock remind',
        input: {
            placeholder: 'HH:mm (24h) — Enter to set',
            run: async (v) => {
                const m = v.trim().match(/^(\d{1,2}):(\d{2})$/);
                if (!m || +m[1] > 23 || +m[2] > 59) { toast('Use HH:mm, e.g. 07:30', { type: 'warn' }); return false; }
                const t = `${String(+m[1]).padStart(2, '0')}:${m[2]}`;
                const ok = await palettePost('/api/alarms', { time: t }, `Alarm set for ${t}`, 'Could not set alarm');
                if (ok && typeof window.refreshAlarms === 'function') refreshAlarms();
            }
        }
    },

    // Memory & knowledge
    {
        id: 'memory:search', title: 'Search memory…', cat: 'memory', keywords: 'recall find remember bm25',
        input: {
            placeholder: 'Search past conversations & facts',
            run: (v) => {
                paletteCall('openPanel', 'memory');
                const input = document.getElementById('memorySearch');
                if (input) { input.value = v.trim(); input.dispatchEvent(new Event('input')); }
            }
        }
    },
    {
        id: 'memory:add', title: 'Remember a fact…', cat: 'memory', keywords: 'save store note fact',
        input: {
            placeholder: 'Fact to remember — Enter to save',
            run: async (v) => {
                if (!v.trim()) return false;
                await palettePost('/api/memory', { content: v.trim() }, 'Fact remembered', 'Could not save fact');
            }
        }
    },

    // Privacy
    {
        id: 'privacy:panic-on', title: 'Panic mode: ON (block all egress)', cat: 'privacy', keywords: 'firewall lockdown offline block',
        run: () => palettePost('/api/egress/panic', { on: true }, 'PANIC MODE ON — nothing leaves this device', 'Could not enable panic mode')
    },
    {
        id: 'privacy:panic-off', title: 'Panic mode: OFF', cat: 'privacy', keywords: 'firewall unlock restore',
        run: () => palettePost('/api/egress/panic', { on: false }, 'Panic mode off', 'Could not disable panic mode')
    },

    // Engine
    ...['auto', 'groq', 'openclaw', 'local'].map(eng => ({
        id: 'engine:' + eng,
        title: `Chat engine: ${eng === 'auto' ? 'Auto (best available)' : eng}`,
        cat: 'engine', keywords: 'llm model switch provider ai',
        run: () => {
            localStorage.setItem('sentient_engine', eng);
            window.chatEngine = eng;
            const sel = document.getElementById('settingEngine');
            if (sel) sel.value = eng;
            toast(`Engine → ${eng}`, { type: 'success' });
        }
    })),

    // Agents
    {
        id: 'agent:spawn', title: 'Spawn agent…', cat: 'agents', keywords: 'autonomous goal task run',
        input: {
            placeholder: 'Agent goal — Enter to spawn',
            run: async (v) => {
                if (!v.trim()) return false;
                const ok = await palettePost('/api/agents', { goal: v.trim() }, 'Agent spawned', 'Could not spawn agent');
                if (ok) paletteCall('openPanel', 'agents');
            }
        }
    },

    // Flashcards
    {
        id: 'cards:review', title: 'Review due flashcards', cat: 'learn', keywords: 'sm2 spaced repetition study',
        run: () => { paletteCall('openPanel', 'settings'); setTimeout(() => paletteCall('startReview'), 150); }
    },

    // Briefings
    {
        id: 'briefing:preview', title: 'Preview my briefing', cat: 'briefing', keywords: 'morning summary daily',
        run: async () => {
            try {
                const res = await fetch('/api/briefings');
                const data = await res.json();
                const first = (data.briefings || [])[0];
                if (!first) { toast('No briefings configured', { type: 'warn' }); return; }
                await palettePost(`/api/briefings/${first.id}/preview`, {}, `Briefing "${first.name}" sent to chat`, 'Preview failed');
            } catch (e) { toast('Could not load briefings', { type: 'error' }); }
        }
    },

    // Setup / system
    {
        id: 'setup:wizard', title: 'Re-run setup wizard', cat: 'system', keywords: 'onboarding install configure',
        run: () => {
            const btn = document.getElementById('settingsRunWizardBtn');
            if (btn) btn.click(); else toast('Wizard unavailable', { type: 'warn' });
        }
    },
    {
        id: 'app:install', title: 'Install Sentient as an app', cat: 'system', keywords: 'pwa homescreen desktop add',
        when: () => !!window.sentientInstallPrompt,
        run: () => { window.sentientInstallPrompt.prompt(); window.sentientInstallPrompt = null; }
    },
    {
        id: 'help:shortcuts', title: 'Keyboard shortcuts', cat: 'help', keywords: 'keys hotkeys cheatsheet ?',
        run: () => showCheatsheet()
    },
];

// ── Fuzzy matching ──────────────────────────────────

function paletteScore(query, action) {
    const q = query.toLowerCase();
    const hay = (action.title + ' ' + (action.keywords || '')).toLowerCase();
    if (!q) return 1;
    // exact substring beats subsequence
    const idx = hay.indexOf(q);
    if (idx >= 0) return 100 - idx * 0.5 + (idx === 0 || hay[idx - 1] === ' ' ? 20 : 0);
    // subsequence with word-start bonus
    let qi = 0, score = 0, prevHit = -2;
    for (let i = 0; i < hay.length && qi < q.length; i++) {
        if (hay[i] === q[qi]) {
            score += (i === 0 || hay[i - 1] === ' ') ? 8 : (i === prevHit + 1 ? 4 : 1);
            prevHit = i;
            qi++;
        }
    }
    return qi === q.length ? score : -1;
}

function paletteRecents() {
    try { return JSON.parse(localStorage.getItem(PALETTE_RECENTS_KEY) || '[]'); }
    catch (e) { return []; }
}

function paletteRememberUse(id) {
    const r = paletteRecents().filter(x => x !== id);
    r.unshift(id);
    localStorage.setItem(PALETTE_RECENTS_KEY, JSON.stringify(r.slice(0, 8)));
}

function paletteAllActions() {
    const autoActions = paletteAutomations.map(name => ({
        id: 'automation:' + name,
        title: `Run automation: ${name}`,
        cat: 'automation', keywords: 'webhook trigger ' + name,
        run: () => palettePost('/api/automation/trigger', { name }, `Automation "${name}" triggered`, `Automation "${name}" failed`)
    }));
    return [...PALETTE_ACTIONS, ...autoActions].filter(a => !a.when || a.when());
}

function paletteFilter(query) {
    const actions = paletteAllActions();
    if (!query) {
        const recents = paletteRecents();
        actions.sort((a, b) => {
            const ra = recents.indexOf(a.id), rb = recents.indexOf(b.id);
            return (ra === -1 ? 99 : ra) - (rb === -1 ? 99 : rb);
        });
        return actions.slice(0, PALETTE_MAX_RESULTS);
    }
    return actions
        .map(a => ({ a, s: paletteScore(query, a) }))
        .filter(x => x.s >= 0)
        .sort((x, y) => y.s - x.s)
        .slice(0, PALETTE_MAX_RESULTS)
        .map(x => x.a);
}

// ── Overlay ─────────────────────────────────────────

function buildPaletteDom() {
    paletteOverlay = document.createElement('div');
    paletteOverlay.className = 'palette-overlay';
    paletteOverlay.innerHTML = `
        <div class="palette-box" role="dialog" aria-modal="true" aria-label="Command palette">
            <input type="text" class="palette-input" id="paletteInput"
                   placeholder="Type a command…" autocomplete="off" spellcheck="false">
            <div class="palette-list" id="paletteList"></div>
            <div class="palette-hint" id="paletteHint">↑↓ navigate · Enter run · Esc close</div>
        </div>`;
    document.body.appendChild(paletteOverlay);
    paletteInputEl = paletteOverlay.querySelector('#paletteInput');
    paletteListEl = paletteOverlay.querySelector('#paletteList');
    paletteHintEl = paletteOverlay.querySelector('#paletteHint');

    paletteOverlay.addEventListener('mousedown', (e) => {
        if (e.target === paletteOverlay) closePalette();
    });
    paletteInputEl.addEventListener('input', () => {
        if (!paletteInputAction) renderPaletteList(paletteInputEl.value.trim());
    });
    paletteInputEl.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') {
            e.preventDefault();
            if (paletteInputAction) exitInputMode(); else closePalette();
        } else if (paletteInputAction) {
            if (e.key === 'Enter') {
                e.preventDefault();
                runInputAction(paletteInputEl.value);
            }
        } else if (e.key === 'ArrowDown') {
            e.preventDefault(); movePaletteSelection(1);
        } else if (e.key === 'ArrowUp') {
            e.preventDefault(); movePaletteSelection(-1);
        } else if (e.key === 'Enter') {
            e.preventDefault();
            const sel = paletteResults[paletteSelected];
            if (sel) runPaletteAction(sel);
        }
    });
}

function renderPaletteList(query) {
    paletteResults = paletteFilter(query);
    paletteSelected = 0;
    paletteListEl.innerHTML = '';
    if (paletteResults.length === 0) {
        const empty = document.createElement('div');
        empty.className = 'palette-empty';
        empty.textContent = 'No matching commands';
        paletteListEl.appendChild(empty);
        return;
    }
    paletteResults.forEach((a, i) => {
        const row = document.createElement('div');
        row.className = 'palette-row' + (i === 0 ? ' selected' : '');
        const title = document.createElement('span');
        title.className = 'palette-row-title';
        title.textContent = a.title;
        const cat = document.createElement('span');
        cat.className = 'palette-row-cat';
        cat.textContent = a.cat;
        row.appendChild(title);
        row.appendChild(cat);
        row.addEventListener('mouseenter', () => setPaletteSelection(i));
        row.addEventListener('click', () => runPaletteAction(a));
        paletteListEl.appendChild(row);
    });
}

function setPaletteSelection(i) {
    paletteSelected = i;
    [...paletteListEl.children].forEach((el, j) => el.classList.toggle('selected', j === i));
}

function movePaletteSelection(delta) {
    if (paletteResults.length === 0) return;
    const next = (paletteSelected + delta + paletteResults.length) % paletteResults.length;
    setPaletteSelection(next);
    paletteListEl.children[next].scrollIntoView({ block: 'nearest' });
}

function runPaletteAction(action) {
    paletteRememberUse(action.id);
    if (action.input) {
        paletteInputAction = action;
        paletteInputEl.value = '';
        paletteInputEl.placeholder = action.input.placeholder;
        paletteListEl.innerHTML = '';
        paletteHintEl.textContent = 'Enter run · Esc back';
        return;
    }
    closePalette();
    action.run();
}

async function runInputAction(value) {
    const action = paletteInputAction;
    const result = await action.input.run(value);
    if (result === false) return;      // validation failed — stay in prompt mode
    closePalette();
}

function exitInputMode() {
    paletteInputAction = null;
    paletteInputEl.value = '';
    paletteInputEl.placeholder = 'Type a command…';
    paletteHintEl.textContent = '↑↓ navigate · Enter run · Esc close';
    renderPaletteList('');
}

function openPalette() {
    if (!paletteOverlay) buildPaletteDom();
    paletteInputAction = null;
    paletteInputEl.value = '';
    paletteInputEl.placeholder = 'Type a command…';
    paletteHintEl.textContent = '↑↓ navigate · Enter run · Esc close';
    paletteOverlay.classList.add('open');
    renderPaletteList('');
    paletteInputEl.focus();
    // refresh automations inventory in the background
    fetch('/api/automation').then(r => r.json()).then(d => {
        // bare JSON array: [{name, endpoint}]
        paletteAutomations = (Array.isArray(d) ? d : []).map(a => a.name).filter(Boolean);
    }).catch(() => { });
}

function closePalette() {
    if (paletteOverlay) paletteOverlay.classList.remove('open');
}

function isPaletteOpen() {
    return !!(paletteOverlay && paletteOverlay.classList.contains('open'));
}

// ── Cheatsheet ──────────────────────────────────────

function showCheatsheet() {
    if (!cheatsheetOverlay) {
        cheatsheetOverlay = document.createElement('div');
        cheatsheetOverlay.className = 'palette-overlay cheatsheet-overlay';
        const rows = [
            ['Ctrl/⌘ + K', 'Command palette'],
            ['Alt + 1…0', 'Toggle panels (sidebar order)'],
            ['?', 'This cheatsheet'],
            ['Enter', 'Send chat message'],
            ['Esc', 'Close palette / cheatsheet'],
        ];
        cheatsheetOverlay.innerHTML = `
            <div class="palette-box cheatsheet-box" role="dialog" aria-modal="true" aria-label="Keyboard shortcuts">
                <div class="cheatsheet-title">KEYBOARD SHORTCUTS</div>
                ${rows.map(([k, d]) => `<div class="cheatsheet-row"><kbd>${k}</kbd><span>${d}</span></div>`).join('')}
                <div class="palette-hint">Esc to close</div>
            </div>`;
        cheatsheetOverlay.addEventListener('mousedown', (e) => {
            if (e.target === cheatsheetOverlay) cheatsheetOverlay.classList.remove('open');
        });
        document.body.appendChild(cheatsheetOverlay);
    }
    cheatsheetOverlay.classList.add('open');
}

// ── Global shortcuts ────────────────────────────────

function paletteIsTypingTarget(el) {
    if (!el) return false;
    const tag = el.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable;
}

document.addEventListener('keydown', (e) => {
    // Ctrl/Cmd+K works everywhere, including inputs
    if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        if (isPaletteOpen()) closePalette(); else openPalette();
        return;
    }
    if (isPaletteOpen()) return;                 // palette handles its own keys
    if (cheatsheetOverlay && cheatsheetOverlay.classList.contains('open')) {
        if (e.key === 'Escape') cheatsheetOverlay.classList.remove('open');
        return;
    }
    if (paletteIsTypingTarget(e.target)) return; // never hijack typing

    if (e.altKey && !e.ctrlKey && !e.metaKey && /^[0-9]$/.test(e.key)) {
        const idx = e.key === '0' ? 9 : parseInt(e.key, 10) - 1;
        const name = PALETTE_PANELS[idx];
        if (name && paletteHasPanel(name)) {
            e.preventDefault();
            paletteCall('togglePanel', name);
        }
        return;
    }
    if (e.key === '?' && !e.ctrlKey && !e.metaKey && !e.altKey) {
        e.preventDefault();
        showCheatsheet();
    }
});
