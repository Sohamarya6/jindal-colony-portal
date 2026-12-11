/* Jindal Colony Portal — Employee and HOD pages (top-band layout, colony.jsp).
   Data comes from the authorized JSON APIs; the role rules are decided by the server (/api/home returns the menu, the quarter
   and only the requests this user may see). Nothing here hides a screen the server would still serve. */
(function () {
  'use strict';
  const P = window.Portal, { CFG, api, esc, toast } = P;
  const $ = (sel, root) => (root || document).querySelector(sel);
  const $$ = (sel, root) => Array.from((root || document).querySelectorAll(sel));
  const screen = $('#cpScreen'), menuEl = $('#cpMenu'), heroH = $('#cpHeroH'), heroP = $('#cpHeroP'), ticket = $('#cpTicket'), burger = $('#cpBurger');
  const LABELS = { home: 'Home', requests: 'My requests', complaints: 'Complaints', news: 'Colony news', profile: 'Profile', queue: 'New requests', decided: 'My decisions' };
  const NEW_NEWS_DAYS = 7;   // a notice counts as "New" for this many days after it was posted
  let H = null, news = [], current = 'home', uid = 0, photoStamp = Date.now();

  // ---------- helpers ----------
  const pad = n => String(n).padStart(2, '0');
  function parseDate(v) {
    if (!v) return null;
    const s = String(v).trim();
    let m = /^(\d{1,2})[\/-](\d{1,2})[\/-](\d{4})/.exec(s);
    if (m) return new Date(+m[3], +m[2] - 1, +m[1]);
    m = /^(\d{4})-(\d{2})-(\d{2})/.exec(s);
    return m ? new Date(+m[1], +m[2] - 1, +m[3]) : null;
  }
  const fmt = v => { const d = parseDate(v); return d ? pad(d.getDate()) + '/' + pad(d.getMonth() + 1) + '/' + d.getFullYear() : (v ? String(v) : ''); };
  const plural = (n, one, many) => n + ' ' + (n === 1 ? one : many);
  const first = name => String(name || '').trim().split(/\s+/)[0] || 'there';
  const ICON = {
    plus: '<svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4v16M4 12h16"/></svg>',
    swap: '<svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 8h13l-3-3M20 16H7l3 3"/></svg>',
    news: '<svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 5h13v14H4z"/><path d="M7 9h7M7 13h7M7 17h4"/></svg>',
    user: '<svg width="24" height="24" viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="8" r="4"/><path d="M4 21c1.5-4 4.5-6 8-6s6.5 2 8 6"/></svg>'
  };

  // ---------- accessible modal ----------
  function overlay(html, onClose) {
    const id = 'cpm-' + (++uid), o = document.createElement('div'), before = document.activeElement;
    o.className = 'cp-overlay open';
    o.innerHTML = '<div class="cp-modal" role="dialog" aria-modal="true" aria-labelledby="' + id + '">' + html.replace('<h3>', '<h3 id="' + id + '">') + '</div>';
    document.body.appendChild(o);
    const box = $('.cp-modal', o);
    const focusables = () => $$('button, input, textarea, a[href], [tabindex]:not([tabindex="-1"])', box).filter(e => !e.disabled && e.offsetParent !== null);
    const close = () => { o.remove(); document.removeEventListener('keydown', key, true); if (before && before.focus) before.focus(); if (onClose) onClose(); };
    function key(e) {
      if (e.key === 'Escape') { e.stopPropagation(); close(); return; }
      if (e.key !== 'Tab') return;
      const f = focusables(); if (!f.length) return;
      const a = f[0], z = f[f.length - 1];
      if (e.shiftKey && document.activeElement === a) { e.preventDefault(); z.focus(); } else if (!e.shiftKey && document.activeElement === z) { e.preventDefault(); a.focus(); }
    }
    document.addEventListener('keydown', key, true);
    o.addEventListener('click', e => { if (e.target === o) close(); });
    if (document.body.classList.contains('cp-look')) {   // HOD view: a close X at the top right of every dialog
      box.insertAdjacentHTML('afterbegin', '<button type="button" class="cp-x" aria-label="Close">&times;</button>');
      $('.cp-x', box).addEventListener('click', close);
    }
    return { el: o, box, close, focusables };
  }

  // ---------- request model: status code -> pill, route, message, timeline ----------
  const FLOW = { accommodation: ['Submitted', 'HOD review', 'HAC', 'Quarter allotted', 'Move in'], shift: ['Raised', 'HOD', 'HAC', 'Allotted', 'Moved'], complaint: ['Raised', 'Accepted', 'Engineer', 'Visit', 'Solved'] };
  const CLOSED = { accommodation: [4, 6, 8, 10, 11], shift: [4, 6, 8, 10, 11], complaint: [3, 23, 28] };
  const isClosed = it => CLOSED[it.kind].includes(Number(it.statusCode));
  const KIND_WORD = { accommodation: 'Request', shift: 'Shifting', complaint: 'Complaint' };

  function pill(it) {
    const s = Number(it.statusCode);
    if (it.kind === 'complaint') return ({ 7: ['wait', 'Pending'], 9: ['wait', 'Engineer assigned'], 3: ['ok', 'Solved'], 23: ['ok', 'Completed'], 28: ['no', 'Rejected'] })[s] || ['closed', it.status || 'Status ' + s];
    return ({ 1: ['wait', 'Waiting for HOD'], 2: ['prog', 'With HAC'], 4: ['no', 'Rejected by HOD'], 5: ['ok', 'Final approved'], 6: ['no', 'Rejected by HAC'], 8: ['ok', 'Alloted'], 10: ['closed', 'Vacated (temporary)'], 11: ['closed', 'Vacated'] })[s] || ['closed', it.status || 'Status ' + s];
  }

  /** Date of the complaint's current status: raised (pending), engineer assigned, or solved / rejected. Blank if not recorded. */
  function statusDate(it) {
    const s = Number(it.statusCode), last = (it.history || []).slice(-1)[0];
    if (s === 7) return fmt(it.requestDate);
    if (s === 9) return fmt(it.assignedDate || (last && (last.date || last.assignedDate)));
    return [3, 23, 28].includes(s) ? fmt(it.decidedDate || it.solvedDate) : '';
  }
  const dated = (label, date) => date ? label + ' · ' + date : label;

  function stopsFor(it) {
    const s = Number(it.statusCode), d = fmt(it.requestDate), hod = H.profile.hodName || 'Your HOD';
    if (it.kind === 'complaint') {
      const hist = it.history || [], last = hist[hist.length - 1], eng = it.engineer || (last && last.engineer) || 'Engineer';
      switch (s) {
        case 7: return [['done', 'here', '', '', ''], [d, 'Admin team', 'Next', 'Not yet', 'Not yet']];
        case 9: return [['done', 'done', 'here', '', ''], [d, fmt(last && last.date) || 'Accepted', eng + '\n' + (fmt(last && last.date) || ''), it.expectedDate ? 'Planned for\n' + fmt(it.expectedDate) : 'Not yet', 'Not yet']];
        case 3: case 23: return [['done', 'done', 'done', 'done', 'done'], [d, fmt(last && last.date) || 'Accepted', eng + '\n' + (fmt(last && last.date) || ''), 'Visited\n' + (fmt(it.decidedDate) || ''), fmt(it.decidedDate) || 'Done']];
        case 28: return [['done', 'bad', '', '', ''], [d, 'Rejected ' + (fmt(it.decidedDate) || ''), 'Closed', 'Closed', 'Closed']];
        default: return [['here', '', '', '', ''], [d, '', '', '', '']];
      }
    }
    const word = it.kind === 'shift' ? 'shift' : 'quarter';
    switch (s) {
      case 1: return [['done', 'here', '', '', ''], [d, hod, 'Next', 'Not yet', 'Not yet']];
      case 2: return [['done', 'done', 'here', '', ''], [d, 'Approved\n' + (fmt(it.decidedDate) || ''), 'Deciding', 'Not yet', 'Not yet']];
      case 4: return [['done', 'bad', '', '', ''], [d, 'Rejected\n' + (fmt(it.decidedDate) || ''), 'Closed', 'Closed', 'Closed']];
      case 5: return [['done', 'done', 'done', 'here', ''], [d, 'Approved\n' + (fmt(it.decidedDate) || ''), 'Approved', 'Awaiting', 'Not yet']];
      case 6: return [['done', 'done', 'bad', '', ''], [d, 'Approved\n' + (fmt(it.decidedDate) || ''), 'Rejected', 'Closed', 'Closed']];
      case 8: return [['done', 'done', 'done', 'done', 'done'], [d, 'Approved\n' + (fmt(it.decidedDate) || ''), 'Approved', (it.flat || 'Alloted') + '\n' + (fmt(it.bookingDate) || ''), 'Done']];
      case 10: case 11: return [['done', 'done', 'done', 'done', 'done'], [d, 'Approved\n' + (fmt(it.decidedDate) || ''), 'Approved', (it.flat || 'Alloted') + '\n' + (fmt(it.bookingDate) || ''), 'Vacated']];
      default: return [['done', 'here', '', '', ''], [d, hod, '', '', '']];
    }
  }

  function sayFor(it) {
    const s = Number(it.statusCode), hod = esc(H.profile.hodName || 'your HOD'), reason = it.decisionReason && it.kind !== 'complaint' ? String(it.decisionReason) : '';
    if (it.kind === 'complaint') {
      const hist = it.history || [], last = hist[hist.length - 1];
      if (s === 7) return ['wait', 'The office has not picked up your complaint yet. You do not need to do anything now.'];
      if (s === 9) return ['wait', '<b>' + esc(it.engineer || (last && last.engineer) || 'An engineer') + '</b> will fix this problem.' + (it.expectedDate ? ' The work should be finished by <b>' + esc(fmt(it.expectedDate)) + '</b>.' : '') + ' You do not need to do anything now.'];
      if (s === 3 || s === 23) return ['ok', 'Your problem is <b>fixed</b>' + (it.decidedDate ? ' (' + esc(fmt(it.decidedDate)) + ')' : '') + '. Nothing more to do.'];
      if (s === 28) return ['no', '<b>Your complaint was not accepted.</b>' + (it.decisionReason ? ' Reason: ' + esc(it.decisionReason) : '') + ' It is now closed.'];
      return ['info', 'Status: ' + esc(it.status || '')];
    }
    const shift = it.kind === 'shift';
    switch (s) {
      case 1: return ['wait', 'Waiting for your HOD <b>' + hod + '</b> to say yes or no. You do not need to do anything now.'];
      case 2: return ['info', 'Your HOD said yes. Now the housing committee (HAC) will decide. You do not need to do anything now.'];
      case 4: return ['no', '<b>Your HOD said no.</b>' + (reason ? ' Reason: ' + esc(reason) + '.' : '') + ' This request is closed.'];
      case 5: return ['ok', 'The housing committee (HAC) said yes. <b>Next, you will be given ' + (shift ? 'a new house' : 'a house') + '.</b>'];
      case 6: return ['no', '<b>The housing committee (HAC) said no.</b> This request is closed.'];
      case 8: return ['ok', (shift ? 'Your new home ' : 'Quarter ') + '<b>' + esc(it.flat || '') + '</b> is allotted in your name.'];
      case 10: case 11: return ['info', 'This quarter has been vacated. This request is closed.'];
      default: return ['info', 'Status: ' + esc(it.status || '')];
    }
  }

  function timelineFor(it) {
    const s = Number(it.statusCode), d = fmt(it.requestDate), hod = H.profile.hodName || 'HOD', when = it.decidedDate ? fmt(it.decidedDate) : 'Date not recorded';
    const L = [];
    if (it.kind === 'complaint') {
      L.push({ t: d, b: 'You raised the complaint', n: it.reason || '' });
      (it.history || []).forEach(h => L.push({ t: fmt(h.date) || 'Date not recorded', b: 'Engineer assigned: ' + (h.engineer || ''), n: 'Assigned by the admin team' }));
      if (s === 3 || s === 23) L.push({ t: fmt(it.decidedDate) || 'Date not recorded', b: 'Marked as solved', n: '' });
      if (it.expectedDate && (s === 9)) L.push({ t: fmt(it.expectedDate), b: 'Work to be completed by', n: '' });
      if (s === 28) L.push({ t: fmt(it.decidedDate) || 'Date not recorded', b: 'Rejected', n: it.decisionReason ? 'Remark: ' + it.decisionReason : '', bad: true });
      return L;
    }
    const noun = it.kind === 'shift' ? 'shift' : 'quarter request';
    L.push({ t: d, b: 'You submitted the ' + noun, n: it.kind === 'shift' ? (it.reason ? 'Reason: ' + it.reason : '') : 'Quarter request' });
    if (s === 4) L.push({ t: when, b: 'Rejected by HOD ' + hod, n: it.decisionReason ? 'Reason: ' + it.decisionReason : '', bad: true });
    if ([2, 5, 6, 8, 10, 11].includes(s)) L.push({ t: when, b: 'Approved by HOD ' + hod, n: 'Sent to HAC' });
    if (s === 5) L.push({ t: 'Date not recorded', b: 'Approved by HAC', n: 'Waiting for allotment' });
    if (s === 6) L.push({ t: 'Date not recorded', b: 'Rejected by HAC', n: '', bad: true });
    if ([8, 10, 11].includes(s)) L.push({ t: fmt(it.bookingDate) || 'Date not recorded', b: (it.kind === 'shift' ? 'New home allotted' : 'Quarter allotted') + (it.flat ? ': ' + it.flat : ''), n: '' });
    if (s === 10 || s === 11) L.push({ t: 'Date not recorded', b: 'Quarter vacated', n: '' });
    return L;
  }

  function lastUpdate(it, tl) {
    const dates = tl.map(x => x.t).filter(x => parseDate(x) && parseDate(x) <= Date.now());   // a planned future date is not an update
    const last = dates[dates.length - 1];
    return isClosed(it) ? 'Closed' + (last ? ' on ' + last : '') : 'Last update: ' + (last || '—');
  }

  function card(it, extraClass) {
    const [pc, word] = pill(it), pl = it.kind === 'complaint' ? dated(word, statusDate(it)) : word, [st, sub] = stopsFor(it), [sc, sh] = sayFor(it), tl = timelineFor(it), labels = FLOW[it.kind], key = 'tl-' + (++uid);
    let idx = st.findIndex(x => x === 'here' || x === 'bad'); if (idx < 0) idx = 4;
    const title = it.kind === 'accommodation' ? 'Quarter request' : it.kind === 'shift' ? 'Move to another home' : (it.reason || 'Complaint');
    const stops = labels.map((l, i) => {
      const cls = st[i] || '', dot = cls === 'done' ? '&#10003;' : cls === 'bad' ? '&#10005;' : String(i + 1);
      return '<div class="cp-stop ' + cls + '"><div class="cp-dot" aria-hidden="true">' + dot + '</div>' + esc(l) + String(sub[i] || '').split('\n').filter(x => x && !['Next', 'Not yet', 'Closed'].includes(x)).map(x => '<small>' + esc(x) + '</small>').join('')
        + (cls === 'here' ? '<span class="cp-here-tag">You are here</span>' : '') + '<span class="sr-only">' + ({ done: ' (done)', here: ' (current step)', bad: ' (rejected)' }[cls] || ' (not reached)') + '</span></div>';
    }).join('');
    return '<article class="cp-card cp-req ' + (extraClass || '') + '"><div class="cp-req-head"><div><div class="cp-req-title">' + esc(title) + '</div>'
      + '<div class="cp-req-meta">' + esc(KIND_WORD[it.kind]) + ' ' + esc(it.code) + ' | ' + (it.kind === 'complaint' ? 'Raised ' : 'Submitted ') + esc(fmt(it.requestDate)) + ' by you</div></div>'
      + '<span class="cp-badge cp-b-' + pc + '"><i aria-hidden="true"></i>' + esc(pl) + '</span></div>'
      + '<div class="cp-say cp-say-' + sc + '"><span>' + sh + '</span></div>'   // the answer first, the tracker second
      + '<div class="cp-route" role="list" aria-label="Progress of ' + esc(it.code) + '"><div class="cp-fill" style="width:' + (idx * 20) + '%"></div>' + stops + '</div>'
      + '<div class="cp-req-foot"><span>' + esc(lastUpdate(it, tl)) + '</span><button type="button" class="cp-toggle" data-toggle aria-expanded="false" aria-controls="' + key + '">See full history</button></div>'
      + '<ol class="cp-timeline" id="' + key + '">' + tl.map(x => '<li' + (x.bad ? ' class="bad"' : '') + '><time>' + esc(x.t) + '</time><div><b>' + esc(x.b) + '</b>' + (x.n ? '<span>' + esc(x.n) + '</span>' : '') + '</div></li>').join('') + '</ol></article>';
  }

  // ---------- header: menu, hero, avatar ----------
  const avatarInner = () => H && H.profile.hasPhoto ? '<img alt="Profile photo" src="' + CFG.ctx + '/api/profile/photo?v=' + photoStamp + '" onerror="this.replaceWith(document.createTextNode(this.dataset.i))" data-i="' + esc((H.profile.name || 'U').trim().charAt(0).toUpperCase() || 'U') + '">' : esc((H ? H.profile.name : CFG.name || 'U').trim().charAt(0).toUpperCase() || 'U');
  function paintAvatars() { $$('[data-avatar]').forEach(a => { a.innerHTML = avatarInner(); }); }

  /** The menu the server sent; a HOD also gets "Complaints" (the team's complaints, read only; the server still decides who sees what). */
  function menuKeys() {
    const m = H.menu.slice();
    if (H.isHod && !m.includes('complaints')) { const i = m.indexOf('requests'); m.splice(i < 0 ? 1 : i + 1, 0, 'complaints'); }
    return m;
  }

  function paintMenu() {
    const waiting = H.hod && H.hod.waiting > 0 ? H.hod.waiting : 0;   // Saffron count badge on "New requests" (drawn by CSS from data-count)
    menuEl.innerHTML = menuKeys().filter(k => k !== 'profile').map(k =>'<button type="button" data-page="' + k + '"' + (k === current ? ' aria-current="page"' : '') + (k === 'queue' && waiting ? ' data-count="' + waiting + '"' : '') + '>' + esc(LABELS[k]) + '</button>').join('');
  }

  function paintHero() {
    const p = H.profile, hod = H.hod, f = first(p.name);
    if (H.isHod) heroP.textContent = hod && hod.waiting > 0 ? 'Your own requests, plus ' + plural(hod.waiting, 'request', 'requests') + ' from your team waiting for your decision.' : 'No requests from your team are waiting for you.';
    else heroP.textContent = H.hasQuarter ? 'Your home, your requests and what happens next, in one place.' : 'Request a quarter and follow every step here. We track each one for you.';
    heroH.textContent = (H.hasQuarter || H.isHod ? 'Hello, ' : 'Welcome, ') + f;
    $('.cp-who-text b').textContent = p.name || CFG.name;
    $('.cp-who-text small').textContent = p.designation || H.role;
    let html;
    if (H.isHod && hod && hod.waiting > 0) {
      const oldest = parseDate(hod.oldest), days = oldest ? Math.max(0, Math.floor((Date.now() - oldest.getTime()) / 864e5)) : null;
      html = '<div class="k">Waiting for you</div><div class="big">' + esc(plural(hod.waiting, 'request', 'requests')) + '</div><div class="row">'
        + (days != null ? '<span>Oldest <b>' + esc(days === 0 ? 'today' : plural(days, 'day', 'days')) + '</b></span>' : '')
        + (hod.approvedMonth != null ? '<span>Approved this month <b>' + hod.approvedMonth + '</b></span>' : '') + '</div>'
        + '<div class="cta"><button type="button" class="cp-btn saffron small" data-go="queue">Review now</button></div>';
    } else if (H.hasQuarter) {
      const q = H.quarter;
      // No buttons here: each action appears once, in the big tiles below.
      html = '<div class="k">My house</div><div class="big">' + esc(q.flat || '—') + '</div><div class="row"><span>This house is <b>in your name</b></span>' + (q.bookingDate ? '<span>since <b>' + esc(fmt(q.bookingDate)) + '</b></span>' : '') + '</div>';
    } else if (H.isHod && !H.canRequestQuarter) {
      html = '<div class="k">Waiting for you</div><div class="big">Nothing waiting</div><div class="row"><span>New requests from your team appear here.</span></div><div class="cta"><button type="button" class="cp-btn saffron small" data-go="queue">Open New requests</button></div>';
    } else {
      html = '<div class="k">Your next step</div><div class="big">Request a quarter</div><div class="row"><span>Goes to <b>' + esc(p.hodName || 'your HOD') + '</b></span></div>'
        + (H.canRequestQuarter ? '<div class="cta"><button type="button" class="cp-btn saffron small" data-act="quarter">Start my request</button></div>' : '');
    }
    ticket.innerHTML = html;
  }

  // ---------- screens ----------
  const sectionH = (h, p, extra) => '<div class="cp-section-h"><div><h2>' + esc(h) + '</h2>' + (p ? '<p>' + esc(p) + '</p>' : '') + '</div>' + (extra || '') + '</div>';
  const emptyCard = text => '<div class="cp-card cp-empty">' + esc(text) + '</div>';
  const newCount = () => news.filter(isNew).length;
  function isNew(n) { const d = parseDate(n.postedDate); return !!d && (Date.now() - d.getTime()) <= NEW_NEWS_DAYS * 864e5; }

  function tile(icon, tone, label, text, attr) {
    return '<button type="button" class="cp-card cp-tile" ' + attr + '><div class="cp-ic ' + tone + '">' + ICON[icon] + '</div><b>' + esc(label) + '</b><span>' + esc(text) + '</span></button>';
  }
  function tiles() {
    // Only actions: News and Profile are already in the menu. Raising requests needs ROLE_USER on the server.
    const t = [];
    if (H.isEmployee && (H.hasQuarter || H.canComplain)) t.push(tile('plus', 'sf', 'Report a problem', 'Water, light or repair in your house', 'data-act="complaint"'));
    if (H.hasQuarter && H.isEmployee) t.push(tile('swap', 'tw', 'Change my house', 'Ask to move to another house', 'data-act="shift"'));
    // Without a house the ticket has the button; it needs a tile only when a HOD's ticket shows waiting requests instead.
    else if (!H.hasQuarter && H.canRequestQuarter && H.isHod && H.hod && H.hod.waiting > 0) t.push(tile('plus', 'sf', 'Request a quarter', 'Start your quarter request', 'data-act="quarter"'));
    return t.length ? sectionH('What do you want to do?') + '<div class="cp-tiles">' + t.join('') + '</div>' : '';
  }

  function renderHome() {
    let html = tiles();   // quick actions sit right under the greeting
    if (!H.hasQuarter && !H.canComplain) {
      // New employee: only the quarter request (the latest one).
      const acc = H.items.find(i => i.kind === 'accommodation');
      html += acc ? card(acc) : emptyCard('You have not requested a quarter yet.');
    } else {
      const open = H.items.filter(i => !isClosed(i)), done = H.items.filter(isClosed);
      html += sectionH('What is happening now');
      html += open.length ? open.map(i => card(i)).join('') : emptyCard('Nothing is pending. All good.');
      if (done.length) html += sectionH('Earlier requests', 'Closed requests, kept as your history') + done.map(i => card(i)).join('');
    }
    screen.innerHTML = html;
  }

  function renderRequests() {
    const rows = H.items.map((it, i) => {
      const [pc, word] = pill(it), pl = it.kind === 'complaint' ? dated(word, statusDate(it)) : word, tone = pc === 'ok' ? 'm-ok' : pc === 'no' ? 'm-no' : pc === 'prog' ? 'm-prog' : '';
      return '<div class="cp-item ' + tone + (isClosed(it) ? ' read' : '') + '"><span class="mark" aria-hidden="true"></span><div><b>' + esc(it.code) + ' | ' + esc(it.kind === 'accommodation' ? 'Quarter request' : it.kind === 'shift' ? 'Move to another home' : (it.reason || 'Complaint')) + '</b>'
        + '<small>' + esc(KIND_WORD[it.kind] === 'Request' ? 'Allotment' : KIND_WORD[it.kind]) + ', ' + (isClosed(it) ? 'raised ' : 'raised ') + esc(fmt(it.requestDate)) + '</small></div>'
        + '<div style="display:flex;gap:10px;align-items:center;flex-wrap:wrap;justify-content:flex-end"><span class="cp-badge small cp-b-' + pc + '"><i aria-hidden="true"></i>' + esc(pl) + '</span><button type="button" class="cp-link-btn" data-view="' + i + '">View</button></div></div>';
    }).join('');
    screen.innerHTML = sectionH('My requests', 'Every complaint, shift and allotment request you have made') + (rows ? '<div class="cp-card cp-list">' + rows + '</div>' : emptyCard('You have not made any requests yet.'));
  }

  function renderNews() {
    const rows = news.map(n => {
      const nw = isNew(n), desc = n.description ? String(n.description).replace(/\s+/g, ' ').slice(0, 160) : '';
      return '<div class="cp-item ' + (nw ? '' : 'read') + '"><span class="mark" aria-hidden="true"></span><div><b>' + esc(n.title) + '</b><small>Posted ' + esc(fmt(n.postedDate) || '—') + (n.publishDate ? ' | Valid till ' + esc(fmt(n.publishDate)) : '') + '</small>'
        + (desc ? '<small>' + esc(desc) + (String(n.description).length > 160 ? '…' : '') + '</small>' : '') + (n.link ? '<small><a href="' + esc(n.link) + '" target="_blank" rel="noopener noreferrer">' + esc(n.link) + '</a></small>' : '') + '</div>'
        + (nw ? '<span class="cp-new-tag">New</span>' : '<span></span>') + '</div>';
    }).join('');
    screen.innerHTML = sectionH('Colony news', 'Notices and updates for all residents') + (rows ? '<div class="cp-card cp-list">' + rows + '</div>' : emptyCard('There are no active notices.'));
  }

  function renderProfile() {
    const p = H.profile, q = H.quarter, na = t => t ? esc(t) : 'Not set';
    screen.innerHTML = sectionH('My profile', 'Keep your contact details up to date', '<button type="button" class="cp-btn saffron small" data-edit-profile>Edit profile</button>')
      + '<div class="cp-card cp-profile"><div><div class="cp-avatar big" data-avatar>' + avatarInner() + '</div><div class="cp-pid"><b>' + esc(p.name || '') + '</b><span>' + esc(p.employeeCode) + (p.designation ? ' | ' + esc(p.designation) : '') + '</span></div></div>'
      + '<div><div class="cp-facts2"><div><span>Mobile</span><b>' + (p.mobile ? esc(p.mobile) : 'Not added') + '</b></div><div><span>Email</span><b>' + (p.email ? esc(p.email) : 'Not added') + '</b></div>'
      + '<div><span>Department</span><b>' + na(p.department) + '</b></div><div><span>Reports to</span><b>' + na(p.hodName) + '</b></div>'
      + '<div><span>Quarter</span><b>' + (q ? esc(q.flat || '') + (q.tower ? ', ' + esc(q.tower) : '') : 'No quarter') + '</b></div><div><span>Joined</span><b>' + na(fmt(p.joined)) + '</b></div></div>'
      + '<p class="cp-hint" style="margin-top:14px">Photo: JPG or PNG, up to 2 MB. Name, employee code and designation are managed by the admin.</p></div></div>';
  }

  function ageOf(v) {
    const d = parseDate(v); if (!d) return { t: 'Waiting', old: false };
    const days = Math.max(0, Math.floor((Date.now() - d.getTime()) / 864e5));
    if (days <= 30) return { t: days === 0 ? 'Waiting since today' : plural(days, 'day', 'days') + ' waiting', old: false };
    const mo = Math.floor(days / 30);
    return { t: 'Over ' + plural(mo, 'month', 'months') + ' waiting', old: true };
  }

  let queueRows = [];
  async function renderQueue() {
    screen.innerHTML = sectionH('Needs your decision', 'New quarter requests from your team. Oldest first.') + emptyCard('Loading…');
    let d;
    try { d = await api('api/accommodation-requests', { params: { view: 'team', status: '1', sort: 'date', dir: 'asc', pageSize: 100 } }); await refreshHome(); }
    catch (e) { screen.innerHTML = '<div class="cp-say cp-say-no" role="alert"><span>' + esc(e.message) + '</span></div>'; return; }
    queueRows = d.rows || [];
    const h = H.hod || {}, log = H.decisionLog;
    const stats = '<div class="cp-stats"><div class="cp-stat s1"><b>' + d.total + '</b><span>Waiting for you</span></div>'
      + (log && h.approvedMonth != null ? '<div class="cp-stat s2"><b>' + h.approvedMonth + '</b><span>Approved this month</span></div><div class="cp-stat s3"><b>' + h.rejectedMonth + '</b><span>Rejected this month</span></div>' : '') + '</div>';
    const cards = queueRows.map((r, i) => {
      const a = ageOf(r.requestDate);
      return '<article class="cp-card cp-qcard"><span class="cp-age' + (a.old ? ' old' : '') + '">' + esc(a.t) + '</span><h3>' + esc(r.employeeName || r.employeeCode) + '</h3>'
        + '<div class="sub">' + esc(r.employeeCode) + (r.designation ? ' | ' + esc(r.designation) : '') + '</div>'
        + '<div class="cp-facts"><div><span>Request</span>' + esc(r.requestCode) + '</div><div><span>Quarter</span>' + esc(r.flat || 'Not chosen') + '</div><div><span>Submitted</span>' + esc(fmt(r.requestDate)) + '</div><div><span>Reason</span>' + esc(String(r.reason || '—').slice(0, 90)) + '</div></div>'
        + '<div class="cp-decide"><button type="button" class="cp-btn approve" data-confirm="approve" data-i="' + i + '">Approve</button><button type="button" class="cp-btn reject" data-confirm="reject" data-i="' + i + '">Reject</button></div></article>';
    }).join('');
    screen.innerHTML = sectionH('Needs your decision', 'New quarter requests from your team. Oldest first.') + stats
      + '<div class="cp-queue" style="margin-top:14px">' + (cards || '') + '</div>' + (cards ? '' : emptyCard('No requests are waiting for your decision.'))
      + '<div class="cp-card cp-help"><span><b>What happens next:</b> an approval moves the request to HAC. A rejection ' + (log ? 'needs a reason, and the employee sees it straight away.' : 'is saved straight away and the employee sees the new status.') + '</span></div>';
    paintHero();
  }

  async function renderDecided() {
    screen.innerHTML = sectionH('My decisions', 'Every approval and rejection you have made') + emptyCard('Loading…');
    let d;
    try { d = await api('api/home/decisions'); } catch (e) { screen.innerHTML = '<div class="cp-say cp-say-no" role="alert"><span>' + esc(e.message) + '</span></div>'; return; }
    if (!d.logReady) { screen.innerHTML = sectionH('My decisions', 'Every approval and rejection you have made') + emptyCard('Your decisions are saved, but the list of past decisions is not switched on for this server yet.'); return; }
    const rows = (d.rows || []).map(r => {
      const ok = r.decision === 'Approved';
      return '<div class="cp-item ' + (ok ? 'm-ok' : 'm-no') + '"><span class="mark" aria-hidden="true"></span><div><b>' + esc(r.requestCode) + ' | ' + esc(r.employeeName || r.employeeCode) + '</b><small>' + (ok ? 'Approved' : 'Rejected') + ' on ' + esc(String(r.decidedDate || '').slice(0, 10))
        + (r.reason ? ', ' + esc(r.reason) : ok ? ', sent to HAC' : '') + (ok ? ' | Now: ' + esc(P.statusLabel(r.status, r.statusCode)) : '') + '</small></div><span class="cp-badge small ' + (ok ? 'cp-b-ok' : 'cp-b-no') + '"><i aria-hidden="true"></i>' + (ok ? 'Approved' : 'Rejected') + '</span></div>';
    }).join('');
    screen.innerHTML = sectionH('My decisions', 'Every approval and rejection you have made') + (rows ? '<div class="cp-card cp-list">' + rows + '</div>' : emptyCard('You have not decided any request yet.'));
  }

  /** The Updates line (latest notices, running without a gap, as on the employee reference screen). Hover pauses it. */
  function paintTicker() {
    const main = $('#cpMain'); if (!main || $('#cpTicker')) return;
    const items = news.slice(0, 5);
    const body = items.length ? items.map(n => '<span>' + esc(n.title) + (n.postedDate ? ' (' + esc(fmt(n.postedDate)) + ')' : '') + '</span>').join('') : '<span>No active notices.</span>';
    const secs = Math.max(18, Math.round((items.length ? items.reduce((s, n) => s + String(n.title || '').length + 14, 0) : 20) * 0.22));
    main.insertAdjacentHTML('afterbegin', '<div class="news-ticker cp-ticker" id="cpTicker"><span class="news-label">Updates</span><div class="ticker-track"><span class="ticker-inner" style="animation-duration:' + secs + 's"><span class="ticker-set">' + body + '</span><span class="ticker-set" aria-hidden="true">' + body + '</span></span></div><button type="button" class="cp-link-btn" data-go="news">View all</button></div>');
  }

  // ---------- HOD: the team's complaints (read only) ----------
  const CMP_PAGE = 10;
  let cmpRows = [], cmpPage = 1, cmpQ = '', cmpSeq = 0, cmpTimer = null;
  // Saffron tint = waiting, Grey tint = in progress, Spring Green tint = solved, solid Burgundy = rejected.
  const cmpTone = it => { const c = Number(it.statusCode), s = String(it.status || ''); return c === 7 ? 'wait' : (c === 3 || c === 23 || /solved|complet/i.test(s)) ? 'ok' : (c === 28 || /reject/i.test(s)) ? 'no' : 'prog'; };
  const CMP_WORDS = { 7: 'Pending', 9: 'Assigned', 3: 'Solved', 23: 'Completed' };
  const cmpLabel = it => CMP_WORDS[Number(it.statusCode)] || P.statusLabel(it.status, it.statusCode) || it.status || '';
  const cmpBadge = it => '<span class="cp-badge small cp-b-' + cmpTone(it) + '"><i aria-hidden="true"></i>' + esc(dated(cmpLabel(it), statusDate(it))) + '</span>';

  function renderTeamComplaints() {
    const canAdd = !!((H.hasQuarter || H.canComplain) && CFG.employee);
    screen.innerHTML = sectionH('Team complaints', 'Complaints raised by the people who report to you. You can look at them; the admin team handles them.',
        '<div class="cp-tools"><label class="cp-search"><span class="sr-only">Search complaints</span><input type="search" data-cq placeholder="Search complaints…" maxlength="80" value="' + esc(cmpQ) + '"></label>'
        + (canAdd ? '<button type="button" class="cp-btn saffron small" data-act="complaint">Add New</button>' : '') + '</div>')
      + '<div class="cp-card cp-tablecard"><div class="cp-tablewrap"><table class="cp-table"><thead><tr><th>Sr. No.</th><th>Complaint ID</th><th>Complaint date</th><th>Complaint by</th><th>Status</th><th>Engineer name</th><th>Contact no.</th><th>Action</th></tr></thead>'
      + '<tbody id="cpCmpRows"><tr><td colspan="8">Loading…</td></tr></tbody></table></div><div class="cp-tfoot"><span id="cpCmpCount"></span><div class="cp-pager" id="cpCmpPager"></div></div></div>';
    loadTeamComplaints();
  }

  async function loadTeamComplaints() {
    const body = $('#cpCmpRows'); if (!body) return;
    const mine = ++cmpSeq;
    let d;
    try { d = await api('api/complaints', { params: { view: 'team', page: cmpPage, pageSize: CMP_PAGE, q: cmpQ, sort: 'date', dir: 'desc' } }); }
    catch (e) { body.innerHTML = '<tr><td colspan="8"><div class="cp-say cp-say-no" role="alert"><span>' + esc(e.message) + '</span></div></td></tr>'; return; }
    if (mine !== cmpSeq || !$('#cpCmpRows')) return;
    cmpRows = d.rows || [];
    const total = Number(d.total) || 0, pages = Math.max(1, Math.ceil(total / CMP_PAGE)), na = '<span class="cp-muted">&mdash;</span>';
    body.innerHTML = cmpRows.length ? cmpRows.map((r, i) => '<tr>'
      + '<td data-label="Sr. No.">' + ((cmpPage - 1) * CMP_PAGE + i + 1) + '</td>'
      + '<td data-label="Complaint ID"><button type="button" class="cp-link-btn" data-cview="' + i + '">' + esc(r.requestCode) + '</button></td>'
      + '<td data-label="Complaint date">' + esc(fmt(r.requestDate)) + '</td>'
      + '<td data-label="Complaint by"><b>' + esc(r.employeeName || r.employeeCode) + '</b><small>' + esc(r.employeeCode) + '</small></td>'
      + '<td data-label="Status">' + cmpBadge(r) + '</td>'
      + '<td data-label="Engineer name">' + (r.engineer ? esc(r.engineer) : na) + '</td>'
      + '<td data-label="Contact no.">' + (r.engineerContact ? esc(r.engineerContact) : na) + '</td>'
      + '<td data-label="Action"><button type="button" class="cp-btn small" data-cview="' + i + '">View</button></td></tr>').join('')
      : '<tr><td colspan="8">' + (cmpQ ? 'No complaint matches "' + esc(cmpQ) + '".' : 'Nobody in your team has raised a complaint yet.') + '</td></tr>';
    $('#cpCmpCount').textContent = total ? 'Showing ' + ((cmpPage - 1) * CMP_PAGE + 1) + '–' + Math.min(total, cmpPage * CMP_PAGE) + ' of ' + total.toLocaleString('en-IN') + ' complaints' : 'No complaints';
    const from = Math.max(1, Math.min(cmpPage - 2, pages - 4)), to = Math.min(pages, from + 4); let pg = '<button type="button" data-cpage="' + (cmpPage - 1) + '" aria-label="Previous page"' + (cmpPage <= 1 ? ' disabled' : '') + '>&lsaquo;</button>';
    for (let n = from; n <= to; n++) pg += '<button type="button" data-cpage="' + n + '"' + (n === cmpPage ? ' class="on" aria-current="page"' : '') + '>' + n + '</button>';
    $('#cpCmpPager').innerHTML = pg + '<button type="button" data-cpage="' + (cmpPage + 1) + '" aria-label="Next page"' + (cmpPage >= pages ? ' disabled' : '') + '>&rsaquo;</button>';
  }

  async function viewTeamComplaint(i) {
    const row = cmpRows[i]; if (!row) return;
    let c;
    try { c = await api('api/complaints/' + row.id); } catch (e) { toast(e.message, true); return; }
    const f = (l, v, full) => '<div' + (full ? ' class="full"' : '') + '><span>' + esc(l) + '</span><b>' + (v == null || v === '' ? '&mdash;' : esc(v)) + '</b></div>';
    const hist = (c.history || []).map(h => '<li><time>' + esc(fmt(h.assignedDate) || 'Date not recorded') + '</time><div><b>Engineer assigned: ' + esc(h.engineer || '') + '</b>' + (h.contact ? '<span>' + esc(h.contact) + '</span>' : '') + '</div></li>').join('');
    const m = overlay('<h3>Complaint ' + esc(c.requestCode) + '</h3><p class="lead">Raised by ' + esc(c.employeeName || c.employeeCode) + ' (' + esc(c.employeeCode) + '). View only.</p>'
      + '<div style="margin:0 0 6px">' + cmpBadge({ ...row, ...c }) + (c.progress ? ' <span class="cp-muted">' + esc(c.progress) + '</span>' : '') + '</div>'
      + '<div class="cp-dgrid">' + f('Complaint date', fmt(c.requestDate)) + f('Priority', c.priority) + f('Category', [c.category, c.subcategory].filter(Boolean).join(' / ')) + f('Flat', [c.flat, c.tower, c.floor].filter(Boolean).join(', '))
      + f('Engineer', c.engineer) + f('Engineer contact', c.engineerContact) + f('Expected completion', fmt(c.expectedDate)) + f('Open for', c.tatDays != null ? c.tatDays + ' d' : '')
      + f('Problem', [c.description, c.additionalDescription].filter(Boolean).join(' | '), true) + (c.comments ? f('Comments', c.comments, true) : '') + '</div>'
      + (hist ? '<ol class="cp-timeline open" style="display:block">' + hist + '</ol>' : '')
      + '<div class="foot"><button type="button" class="cp-btn" data-back>Close</button></div>');
    m.box.style.maxWidth = '640px'; $('[data-back]', m.box).addEventListener('click', m.close); $('[data-back]', m.box).focus();
  }

  // ---------- actions ----------
  function confirmDecision(kind, r) {
    const rej = kind === 'reject', log = H.decisionLog;
    const m = overlay('<h3>' + (rej ? 'Reject this request?' : 'Approve this request?') + '</h3><p class="lead">' + (rej ? 'The employee will see it as rejected' + (log ? ', with your reason.' : '.') : 'The request moves on to HAC for the next decision.') + '</p>'
      + '<p style="margin:0 0 4px"><b>' + esc(r.requestCode) + '</b> | ' + esc(r.employeeName || r.employeeCode) + '</p>'
      + (rej && log ? '<label for="cpReason">Reason (required)</label><textarea id="cpReason" rows="3" maxlength="255" placeholder="Short reason, shown to the employee"></textarea>' : '')
      + '<div class="cp-error" role="alert" data-err></div><div class="foot"><button type="button" class="cp-btn" data-back>Go back</button><button type="button" class="cp-btn ' + (rej ? 'reject' : 'approve') + '" data-ok>' + (rej ? 'Reject' : 'Approve') + '</button></div>');
    $('[data-back]', m.box).addEventListener('click', m.close);
    (rej && log ? $('#cpReason', m.box) : $('[data-ok]', m.box)).focus();
    const ok = $('[data-ok]', m.box);
    ok.addEventListener('click', async () => {
      const reason = rej && log ? $('#cpReason', m.box).value.trim() : '';
      if (rej && log && !reason) { $('[data-err]', m.box).textContent = 'Enter a reason. The employee will see it.'; $('#cpReason', m.box).focus(); return; }
      ok.disabled = true;
      try {
        const res = await api('api/accommodation-requests', { method: 'POST', data: { action: 'decide', id: r.id, decision: kind, reason } });
        m.close(); toast(res.requestCode + (rej ? ' rejected' : ' approved')); renderQueue();
      } catch (e) {
        ok.disabled = false; $('[data-err]', m.box).textContent = e.message;
        if (/already been decided|outside your/i.test(e.message)) { toast(e.message, true); m.close(); renderQueue(); }
      }
    });
  }

  function editProfile() {
    const p = H.profile;
    const m = overlay('<h3>Edit profile</h3><p class="lead">Update your photo and contact details.</p><div class="cp-photo"><div class="cp-avatar" id="cpPrev">' + avatarInner() + '</div><div style="flex:1"><label for="cpPhoto" style="margin-top:0">Profile photo</label>'
      + '<input id="cpPhoto" type="file" accept="image/png,image/jpeg"><div class="cp-hint">JPG or PNG, up to 2 MB</div></div></div>'
      + '<label for="cpMobile">Mobile</label><input id="cpMobile" inputmode="numeric" maxlength="20" placeholder="10-digit number" value="' + esc(p.mobile || '') + '">'
      + '<label for="cpEmail">Email</label><input id="cpEmail" type="email" maxlength="255" placeholder="name@example.com" value="' + esc(p.email || '') + '">'
      + '<div class="cp-error" role="alert" data-err></div><div class="foot"><button type="button" class="cp-btn" data-back>Cancel</button><button type="button" class="cp-btn saffron" data-save>Save changes</button></div>');
    const err = $('[data-err]', m.box), file = $('#cpPhoto', m.box);
    $('[data-back]', m.box).addEventListener('click', m.close);
    $('#cpMobile', m.box).focus();
    file.addEventListener('change', () => {
      const f = file.files && file.files[0]; err.textContent = '';
      if (!f) return;
      if (!/^image\/(png|jpeg)$/.test(f.type)) { err.textContent = 'The photo must be a JPG or PNG image.'; file.value = ''; return; }
      if (f.size > 2 * 1024 * 1024) { err.textContent = 'The photo must be 2 MB or smaller.'; file.value = ''; return; }
      $('#cpPrev', m.box).innerHTML = '<img alt="Photo preview" src="' + URL.createObjectURL(f) + '">';
    });
    const save = $('[data-save]', m.box);
    save.addEventListener('click', async () => {
      const mobile = $('#cpMobile', m.box).value.trim(), email = $('#cpEmail', m.box).value.trim(), f = file.files && file.files[0];
      if (mobile && !/^[0-9+\- ]{6,20}$/.test(mobile)) { err.textContent = 'Enter a valid mobile number.'; return; }
      if (email && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) { err.textContent = 'Enter a valid email address.'; return; }
      if (!mobile && !email && !f) { err.textContent = 'Change a field or choose a photo first.'; return; }
      const form = new FormData(); form.append('mobile', mobile); form.append('email', email); if (f) form.append('photo', f);
      save.disabled = true;
      try { await api('api/profile', { method: 'POST', form }); photoStamp = Date.now(); m.close(); toast('Profile updated'); await refreshHome(); paintAvatars(); show(current === 'profile' ? 'profile' : current, true); }
      catch (e) { save.disabled = false; err.textContent = e.message; }
    });
  }

  // ---------- navigation ----------
  async function refreshHome() { H = await api('api/home'); }
  function render(page) {
    if (page === 'requests') renderRequests(); else if (page === 'complaints') renderTeamComplaints(); else if (page === 'news') renderNews(); else if (page === 'profile') renderProfile();
    else if (page === 'queue') renderQueue(); else if (page === 'decided') renderDecided(); else renderHome();
  }
  function show(page, keepScroll) {
    if (!menuKeys().includes(page)) page = 'home';
    current = page;
    paintMenu(); paintHero(); render(page);
    menuEl.classList.remove('open'); burger.setAttribute('aria-expanded', 'false');
    try { history.replaceState(null, '', '#' + page); } catch (e) { /* ignore */ }
    if (!keepScroll) window.scrollTo(0, 0);
  }

  function reloadAfter() { refreshHome().then(() => show(current, true)).catch(e => toast(e.message, true)); }
  function openForm(name) {
    const forms = window.PortalForms;
    if (!forms) { toast('The request form could not be loaded. Reload the page.', true); return; }
    forms[name](reloadAfter);
  }

  document.addEventListener('click', e => {
    const t = e.target.closest('button, a'); if (!t) return;
    if (t.dataset.page) { show(t.dataset.page); return; }
    if (t.dataset.go) { show(t.dataset.go); return; }
    if (t.hasAttribute('data-edit-profile')) { editProfile(); return; }
    if (t.dataset.act === 'quarter') { openForm('newAccommodation'); return; }
    if (t.dataset.act === 'complaint') { openForm('newComplaint'); return; }
    if (t.dataset.act === 'shift') { openForm('newShift'); return; }
    if (t.hasAttribute('data-toggle')) {
      const tl = document.getElementById(t.getAttribute('aria-controls')), open = tl.classList.toggle('open');
      t.setAttribute('aria-expanded', String(open)); t.textContent = open ? 'Hide history' : 'See full history'; return;
    }
    if (t.dataset.confirm) { confirmDecision(t.dataset.confirm, queueRows[Number(t.dataset.i)]); return; }
    if (t.dataset.cview != null && t.dataset.cview !== '') { viewTeamComplaint(Number(t.dataset.cview)); return; }
    if (t.dataset.cpage) { const n = Number(t.dataset.cpage); if (n >= 1) { cmpPage = n; loadTeamComplaints(); } return; }
    if (t.dataset.view != null && t.dataset.view !== '') {
      const it = H.items[Number(t.dataset.view)]; if (!it) return;
      const m = overlay('<h3>Details of ' + esc(it.code) + '</h3><div class="foot" style="margin:0 0 8px"><button type="button" class="cp-btn small" data-back>Close</button></div>');
      m.box.style.maxWidth = '760px'; m.box.insertAdjacentHTML('beforeend', card(it)); $('.cp-req', m.box).style.margin = '0';
      $('[data-back]', m.box).addEventListener('click', m.close); $('[data-back]', m.box).focus();
    }
  });
  document.addEventListener('input', e => {
    if (!e.target.matches || !e.target.matches('[data-cq]')) return;
    clearTimeout(cmpTimer); cmpTimer = setTimeout(() => { cmpQ = e.target.value.trim(); cmpPage = 1; loadTeamComplaints(); }, 300);
  });
  burger.addEventListener('click', () => { const open = menuEl.classList.toggle('open'); burger.setAttribute('aria-expanded', String(open)); burger.setAttribute('aria-label', open ? 'Close menu' : 'Open menu'); });

  // ---------- start ----------
  (async function init() {
    try {
      await refreshHome();
      document.body.classList.add('cp-look'); if (H.isHod) document.body.classList.add('cp-hod');   // the same look for HOD, employee and new employee: orange pill, hover colour, blurred dialogs, Updates line
      try { news =(await api('api/news', { params: { pageSize: 50 } })).rows || []; } catch (e) { news = []; }
      paintAvatars();
      paintTicker();
      const wanted = (location.hash || '').replace('#', '') || CFG.page;
      show(wanted === 'dashboard' ? 'home' : wanted, true);
    } catch (e) {
      screen.innerHTML = '<div class="cp-say cp-say-no" role="alert"><span>' + esc(e.message) + '</span></div>';
    }
  })();
})();
