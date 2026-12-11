/* Jindal Colony Portal — shared client runtime (no framework, no external dependencies). */
(function (global) {
  'use strict';
  const CFG = JSON.parse(document.getElementById('portal-config').textContent);

  const esc = v => String(v == null ? '' : v).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  const show = v => (v == null || ['', 'NaN', 'null', 'undefined'].includes(String(v).trim())) ? '<span class="muted">—</span>' : esc(v);
  const $ = (sel, root) => (root || document).querySelector(sel);
  const $$ = (sel, root) => Array.from((root || document).querySelectorAll(sel));
  const url = path => CFG.ctx + '/' + path.replace(/^\//, '');

  /** JSON API call. Mutations carry the CSRF header required by AuthorizationFilter. */
  async function api(path, options) {
    options = options || {};
    const init = { credentials: 'same-origin', headers: { 'Accept': 'application/json' } };
    let target = url(path);
    if (options.method && options.method !== 'GET') {
      init.method = options.method;
      init.headers['X-Portal-Request'] = '1';
      if (options.form instanceof FormData) {
        init.body = options.form;   // multipart (profile photo): the browser sets the boundary header
      } else {
        init.headers['Content-Type'] = 'application/x-www-form-urlencoded;charset=UTF-8';
        init.body = new URLSearchParams(options.data || {}).toString();
      }
    } else if (options.params) {
      const qs = new URLSearchParams();
      Object.entries(options.params).forEach(([k, v]) => { if (v != null && v !== '') qs.set(k, v); });
      const s = qs.toString();
      if (s) target += (target.includes('?') ? '&' : '?') + s;
    }
    let response;
    try { response = await fetch(target, init); }
    catch (e) { throw new Error('The portal server could not be reached. Check your connection and try again.'); }
    const data = await response.json().catch(() => ({}));
    if (response.status === 401) { window.location.href = url('login.jsp'); throw new Error(data.error || 'Session expired.'); }
    if (!response.ok) throw new Error(data.error || ('Request failed (' + response.status + ').'));
    return data;
  }

  /** Visual tone for a verified common_constant status code. */
  function tone(code) {
    switch (Number(code)) {
      case 1: case 7: return 'pending';
      case 2: case 9: return 'progress';
      case 3: case 5: case 8: case 23: return 'approved';
      case 4: case 6: case 28: return 'rejected';
      default: return 'neutral';
    }
  }
  /** common_constant 6 is stored as "Reject By Admin"; the House Allotment Committee wording of the review action is shown instead. */
  const statusLabel = (label, code) => Number(code) === 6 ? 'Rejected By HAC' : label;
  const badge = (label, code) => '<span class="badge-status tone-' + tone(code) + '">' + esc(statusLabel(label, code) || (code == null ? 'Unknown' : 'Status ' + code)) + '</span>';

  function toast(message, isError) {
    const host = $('#toasts');
    const el = document.createElement('div');
    el.className = 'toast' + (isError ? ' error' : '');
    el.setAttribute('role', isError ? 'alert' : 'status');
    el.innerHTML = '<i class="fas ' + (isError ? 'fa-circle-exclamation' : 'fa-circle-check') + '"></i><span>' + esc(message) + '</span>';
    host.appendChild(el);
    setTimeout(() => el.remove(), isError ? 7000 : 4000);
  }

  /** Native <dialog> modal. Returns {el, body, foot, close}. */
  function modal(opts) {
    const d = document.createElement('dialog');
    d.className = 'modal' + (opts.size === 'sm' ? ' modal-sm' : '');
    d.setAttribute('aria-labelledby', 'm-title-' + Date.now());
    d.innerHTML = '<div class="modal-head"><div><h2 id="' + d.getAttribute('aria-labelledby') + '">' + esc(opts.title) + '</h2>' + (opts.subtitle ? '<p>' + esc(opts.subtitle) + '</p>' : '') + '</div>'
      + '<button type="button" class="icon-btn" data-close aria-label="Close"><i class="fas fa-xmark"></i></button></div>'
      + '<div class="modal-body">' + (opts.body || '') + '</div><div class="modal-foot"></div>';
    const foot = $('.modal-foot', d);
    (opts.buttons || [{ label: 'Close', cls: 'btn-ghost', close: true }]).forEach(b => {
      const btn = document.createElement('button');
      btn.type = b.type || 'button';
      btn.className = 'btn ' + (b.cls || 'btn-ghost');
      btn.innerHTML = (b.icon ? '<i class="fas ' + b.icon + '"></i>' : '') + esc(b.label);
      if (b.form) btn.setAttribute('form', b.form);
      if (b.close) btn.addEventListener('click', () => close());
      if (b.onClick) btn.addEventListener('click', e => b.onClick(e, btn));
      foot.appendChild(btn);
    });
    if (!foot.children.length) foot.remove();
    document.body.appendChild(d);
    const close = () => { if (d.open) d.close(); };
    d.addEventListener('close', () => { d.remove(); if (opts.onClose) opts.onClose(); });
    $('[data-close]', d).addEventListener('click', close);
    d.addEventListener('click', e => { if (e.target === d) close(); });
    d.showModal();
    return { el: d, body: $('.modal-body', d), foot: $('.modal-foot', d), close };
  }

  function confirmAction(message, label, danger) {
    return new Promise(resolve => {
      let answered = false;
      const m = modal({
        title: 'Please confirm', size: 'sm', body: '<p>' + esc(message) + '</p>',
        onClose: () => { if (!answered) resolve(false); },
        buttons: [
          { label: 'Cancel', cls: 'btn-ghost', close: true },
          // danger === 'success' gives the Spring Green approve button; any other truthy value the Burgundy reject button.
          { label: label || 'Confirm', cls: danger === 'success' ? 'btn-success' : danger ? 'btn-danger' : 'btn-primary', onClick: () => { answered = true; resolve(true); m.close(); } }
        ]
      });
    });
  }

  /** Detail section: items = [[label, value, {wide, text, html}]] */
  function section(title, icon, items) {
    const cells = items.filter(Boolean).map(([label, value, o]) => {
      o = o || {};
      const content = o.html != null ? o.html : (o.text ? (value == null || String(value).trim() === '' ? '<span class="muted">—</span>' : esc(value)) : show(value));
      return '<div class="detail-item' + (o.wide ? ' wide' : '') + '"><dt>' + esc(label) + '</dt><dd' + (o.text ? ' class="detail-text"' : '') + '>' + content + '</dd></div>';
    }).join('');
    return '<section class="detail-section"><h3><i class="fas ' + icon + '"></i>' + esc(title) + '</h3><dl class="detail-grid">' + cells + '</dl></section>';
  }

  function documents(docs) {
    if (!docs || !docs.length) return '<p class="muted">No documents were uploaded with this request.</p>';
    return '<div class="doc-list">' + docs.map(d => '<a href="' + esc(url(d.url)) + '" target="_blank" rel="noopener"><i class="fas fa-file-lines"></i><span>' + esc(d.name || 'Document ' + d.id) + '</span></a>').join('') + '</div>';
  }

  /** Builds form fields: {name,label,type,required,options:[{value,label}],value,readonly,full,max,hint,placeholder} */
  function fields(list) {
    return '<div class="form-grid">' + list.map(f => {
      if (f.type === 'section') return '<div class="form-section-title">' + esc(f.label) + '</div>';
      const id = 'f-' + f.name + '-' + Math.random().toString(36).slice(2, 7);
      const req = f.required ? ' required' : '';
      const common = ' id="' + id + '" name="' + esc(f.name) + '"' + req + (f.readonly ? ' readonly' : '') + (f.max ? ' maxlength="' + f.max + '"' : '') + (f.placeholder ? ' placeholder="' + esc(f.placeholder) + '"' : '') + (f.autocomplete ? ' autocomplete="' + f.autocomplete + '"' : '');
      let control;
      if (f.type === 'textarea') control = '<textarea class="input"' + common + '>' + esc(f.value || '') + '</textarea>';
      else if (f.type === 'select') control = '<select class="input"' + common + '><option value="">Select…</option>' + (f.options || []).map(o => '<option value="' + esc(o.value) + '"' + (String(o.value) === String(f.value == null ? '' : f.value) ? ' selected' : '') + '>' + esc(o.label) + '</option>').join('') + '</select>';
      else control = '<input class="input" type="' + (f.type || 'text') + '"' + common + ' value="' + esc(f.value == null ? '' : f.value) + '"' + (f.min != null ? ' min="' + f.min + '"' : '') + (f.maxValue != null ? ' max="' + f.maxValue + '"' : '') + (f.pattern ? ' pattern="' + esc(f.pattern) + '"' : '') + '>';
      return '<div class="field' + (f.full ? ' full' : '') + '"><label for="' + id + '">' + esc(f.label) + (f.required ? ' <span class="req">*</span>' : '') + '</label>' + control + (f.hint ? '<span class="hint">' + esc(f.hint) + '</span>' : '') + '</div>';
    }).join('') + '</div>';
  }

  function formData(form) {
    const out = {};
    new FormData(form).forEach((v, k) => { out[k] = typeof v === 'string' ? v.trim() : v; });
    return out;
  }

  /**
   * Server-paged data table.
   * cfg: {mount, endpoint, columns:[{key,label,sort,render,cls}], tabs:[{label, params}], views, rowClick, searchPlaceholder,
   *       extraParams(), toolbar(html node container), emptyTitle, emptyText, onLoad(data)}
   */
  function DataTable(cfg) {
    const state = { page: 1, pageSize: 10, q: CFG.query && cfg.useQuery ? CFG.query : '', sort: cfg.defaultSort || '', dir: cfg.defaultDir || 'desc', tab: cfg.initialTab || 0, view: '' };
    const root = document.createElement('section');
    root.className = 'panel';
    root.innerHTML = (cfg.title ? '<div class="panel-head"><div><h2>' + esc(cfg.title) + '</h2>' + (cfg.subtitle ? '<p>' + esc(cfg.subtitle) + '</p>' : '') + '</div><div data-head-extra></div></div>' : '')
      + (cfg.tabs ? '<div class="tabs" role="tablist">' + cfg.tabs.map((t, i) => '<button type="button" role="tab" class="tab" data-tab="' + i + '">' + esc(t.label) + '</button>').join('') + '</div>' : '')
      + '<div class="toolbar"><div class="toolbar-left"><label class="records-size"><select class="input" data-size aria-label="Records per page"><option>10</option><option>25</option><option>50</option><option>100</option></select> records per page</label>'
      + '<select class="input" data-view aria-label="Scope" hidden></select><span data-filters></span></div>'
      + '<div class="toolbar-right"><label class="search-box"><i class="fas fa-magnifying-glass"></i><span class="sr-only">Search</span><input class="input" type="search" data-search placeholder="' + esc(cfg.searchPlaceholder || 'Search table…') + '" maxlength="80"></label><span data-actions></span></div></div>'
      + '<div class="table-wrap"><table class="data-table stack"><thead><tr>' + cfg.columns.map(c => '<th' + (c.sort ? ' data-sort="' + c.sort + '"' : '') + '>' + (c.sort ? '<button type="button">' + esc(c.label) + ' <i class="fas fa-sort"></i></button>' : esc(c.label)) + '</th>').join('') + '</tr></thead><tbody></tbody></table></div>'
      + '<div class="pager"><span data-count>Loading…</span><div class="pager-controls"><button type="button" class="icon-btn" data-prev aria-label="Previous page"><i class="fas fa-chevron-left"></i></button><span class="page-num" data-pagenum></span><button type="button" class="icon-btn" data-next aria-label="Next page"><i class="fas fa-chevron-right"></i></button></div></div>';
    cfg.mount.appendChild(root);
    const tbody = $('tbody', root), search = $('[data-search]', root), size = $('[data-size]', root), viewSel = $('[data-view]', root);
    search.value = state.q;
    let total = 0, seq = 0, timer, rows = [];
    const viewLabels = { all: 'All records', team: 'My team (HOD)', mine: 'My records', category: 'My helpdesk categories' };

    function params() {
      const p = { page: state.page, pageSize: state.pageSize, q: state.q, sort: state.sort, dir: state.dir, view: state.view };
      if (cfg.tabs) Object.assign(p, cfg.tabs[state.tab].params || {});
      if (cfg.extraParams) Object.assign(p, cfg.extraParams());
      return p;
    }
    function renderHead() {
      $$('th[data-sort]', root).forEach(th => {
        th.classList.toggle('sorted', th.dataset.sort === state.sort);
        const icon = $('i', th);
        icon.className = 'fas ' + (th.dataset.sort === state.sort ? (state.dir === 'asc' ? 'fa-sort-up' : 'fa-sort-down') : 'fa-sort');
        th.setAttribute('aria-sort', th.dataset.sort === state.sort ? (state.dir === 'asc' ? 'ascending' : 'descending') : 'none');
      });
      $$('[data-tab]', root).forEach(b => { b.classList.toggle('active', Number(b.dataset.tab) === state.tab); b.setAttribute('aria-selected', Number(b.dataset.tab) === state.tab); });
    }
    async function load() {
      const mine = ++seq;
      renderHead();
      tbody.innerHTML = '<tr class="loading-row"><td colspan="' + cfg.columns.length + '"><i class="fas fa-spinner fa-spin"></i> Loading records…</td></tr>';
      try {
        const data = await api(cfg.endpoint, { params: params() });
        if (mine !== seq) return;
        rows = data.rows || [];
        total = Number(data.total) || 0;
        if (data.views && data.views.length > 1 && viewSel.hidden) {
          viewSel.innerHTML = data.views.map(v => '<option value="' + v + '">' + esc(viewLabels[v] || v) + '</option>').join('');
          viewSel.hidden = false;
        }
        if (data.view) { state.view = data.view; viewSel.value = data.view; }
        tbody.innerHTML = rows.length ? rows.map((r, i) => '<tr data-row="' + i + '"' + (cfg.rowClick ? ' class="clickable" tabindex="0"' : '') + '>' + cfg.columns.map(c => '<td data-label="' + esc(c.label) + '"' + (c.cls ? ' class="' + c.cls + '"' : '') + '>' + (c.render ? c.render(r, (state.page - 1) * state.pageSize + i + 1) : show(r[c.key])) + '</td>').join('') + '</tr>').join('')
          : '<tr><td colspan="' + cfg.columns.length + '"><div class="empty-state"><i class="fas fa-inbox"></i><strong>' + esc(state.q ? 'No records match "' + state.q + '"' : (cfg.emptyTitle || 'No records yet')) + '</strong>' + esc(state.q ? 'Try a different employee code, name or ID.' : (cfg.emptyText || '')) + '</div></td></tr>';
        const pages = Math.max(1, Math.ceil(total / state.pageSize));
        const from = total ? (state.page - 1) * state.pageSize + 1 : 0;
        $('[data-count]', root).textContent = total ? 'Showing ' + from + '–' + Math.min(total, state.page * state.pageSize) + ' of ' + total.toLocaleString('en-IN') + ' records' : 'No records';
        $('[data-pagenum]', root).textContent = 'Page ' + state.page + ' of ' + pages;
        $('[data-prev]', root).disabled = state.page <= 1;
        $('[data-next]', root).disabled = state.page >= pages;
        if (cfg.onLoad) cfg.onLoad(data);
      } catch (e) {
        if (mine !== seq) return;
        tbody.innerHTML = '<tr><td colspan="' + cfg.columns.length + '"><div class="empty-state"><i class="fas fa-circle-exclamation"></i><strong>Records could not be loaded</strong>' + esc(e.message) + '</div></td></tr>';
        $('[data-count]', root).textContent = '';
      }
    }
    search.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(() => { state.q = search.value.trim(); state.page = 1; load(); }, 300); });
    size.addEventListener('change', () => { state.pageSize = Number(size.value); state.page = 1; load(); });
    viewSel.addEventListener('change', () => { state.view = viewSel.value; state.page = 1; load(); });
    $('[data-prev]', root).addEventListener('click', () => { if (state.page > 1) { state.page--; load(); } });
    $('[data-next]', root).addEventListener('click', () => { state.page++; load(); });
    $$('th[data-sort] button', root).forEach(b => b.addEventListener('click', () => {
      const key = b.parentElement.dataset.sort;
      state.dir = state.sort === key && state.dir === 'desc' ? 'asc' : 'desc';
      state.sort = key; state.page = 1; load();
    }));
    $$('[data-tab]', root).forEach(b => b.addEventListener('click', () => { state.tab = Number(b.dataset.tab); state.page = 1; load(); }));
    if (cfg.rowClick) {
      tbody.addEventListener('click', e => { if (e.target.closest('button, a, select, input, label')) return; const tr = e.target.closest('tr.clickable'); if (tr) cfg.rowClick(rows[Number(tr.dataset.row)]); });
      tbody.addEventListener('keydown', e => { if (e.key === 'Enter' && !e.target.closest('select, input, button, a')) { const tr = e.target.closest('tr.clickable'); if (tr) cfg.rowClick(rows[Number(tr.dataset.row)]); } });
    }
    tbody.addEventListener('click', e => {
      const btn = e.target.closest('[data-act]');
      if (btn && btn.tagName !== 'SELECT' && cfg.onAction) cfg.onAction(btn.dataset.act, rows[Number(btn.closest('tr').dataset.row)], btn);
    });
    // <select data-act="..."> in a row (e.g. the review Action dropdown) reports its chosen value.
    tbody.addEventListener('change', e => {
      const sel = e.target.closest('select[data-act]');
      if (sel && cfg.onAction) cfg.onAction(sel.dataset.act, rows[Number(sel.closest('tr').dataset.row)], sel);
    });
    load();
    return {
      root, reload: load, rows: () => rows,
      filters: $('[data-filters]', root), actions: $('[data-actions]', root), headExtra: $('[data-head-extra]', root),
      setPage(p) { state.page = p; load(); }, refresh() { state.page = 1; load(); }
    };
  }

  /** Disables a submit button and shows progress while an async action runs. */
  async function busy(button, fn) {
    const original = button.innerHTML;
    button.disabled = true;
    button.innerHTML = '<i class="fas fa-spinner fa-spin"></i> Working…';
    try { return await fn(); } finally { button.disabled = false; button.innerHTML = original; }
  }

  // ---------- shell behaviour ----------
  function initShell() {
    const sidebar = $('#sidebar'), main = $('#mainWrap'), backdrop = $('#backdrop');
    if (!sidebar) return;   // the Employee / HOD top-band layout (colony.jsp) has no sidebar shell
    const mobile = () => window.matchMedia('(max-width: 991px)').matches;
    try { if (!mobile() && localStorage.getItem('portal.sidebar') === 'collapsed') { sidebar.classList.add('collapsed'); main.classList.add('expanded'); } } catch (e) { /* storage unavailable */ }
    $('#sidebarToggle').addEventListener('click', () => {
      if (mobile()) { sidebar.classList.toggle('open'); backdrop.classList.toggle('show'); return; }
      sidebar.classList.toggle('collapsed'); main.classList.toggle('expanded');
      try { localStorage.setItem('portal.sidebar', sidebar.classList.contains('collapsed') ? 'collapsed' : 'open'); } catch (e) { /* ignore */ }
    });
    backdrop.addEventListener('click', () => { sidebar.classList.remove('open'); backdrop.classList.remove('show'); });
    $('#topbarDate').textContent = new Date().toLocaleDateString('en-GB', { weekday: 'long', day: '2-digit', month: 'long', year: 'numeric' });
  }

  global.Portal = { CFG, api, esc, show, $, $$, url, tone, badge, statusLabel, toast, modal, confirmAction, section, documents, fields, formData, DataTable, busy };
  document.addEventListener('DOMContentLoaded', initShell);
})(window);
