// ── Toast notifications ─────────────────────────────
// Global, theme-matched feedback. Usage:
//   toast('Saved');                                  info, auto-dismiss
//   toast('Panic mode ON', { type: 'warn' });
//   toast('Build failed', { type: 'error' });
//   toast('Update ready', { type: 'success', timeout: 0,
//          action: { label: 'RELOAD', fn: () => location.reload() } });
// Loaded after app.js as a classic script; exposes window.toast.

const TOAST_MAX_VISIBLE = 4;

const toastContainer = (() => {
    const el = document.createElement('div');
    el.className = 'toast-container';
    el.setAttribute('role', 'status');
    el.setAttribute('aria-live', 'polite');
    document.body.appendChild(el);
    return el;
})();

function toast(text, opts = {}) {
    const type = opts.type || 'info';
    // 0 = sticky (manual dismiss only)
    const timeout = opts.timeout !== undefined ? opts.timeout
        : (type === 'error' ? 6000 : 3500);

    while (toastContainer.children.length >= TOAST_MAX_VISIBLE) {
        toastContainer.firstChild.remove();
    }

    const el = document.createElement('div');
    el.className = `toast toast-${type}`;

    const msg = document.createElement('span');
    msg.className = 'toast-text';
    msg.textContent = text;
    el.appendChild(msg);

    if (opts.action && typeof opts.action.fn === 'function') {
        const btn = document.createElement('button');
        btn.className = 'toast-action';
        btn.textContent = opts.action.label || 'OK';
        btn.addEventListener('click', (e) => {
            e.stopPropagation();
            dismiss();
            opts.action.fn();
        });
        el.appendChild(btn);
    }

    let dismissed = false;
    function dismiss() {
        if (dismissed) return;
        dismissed = true;
        el.classList.add('toast-out');
        setTimeout(() => el.remove(), 220);
    }

    el.addEventListener('click', dismiss);
    toastContainer.appendChild(el);
    if (timeout > 0) setTimeout(dismiss, timeout);
    return dismiss;
}
