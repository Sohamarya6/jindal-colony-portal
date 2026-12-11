/* Jindal Colony Portal — page controllers. Every figure and row comes from the authorized JSON APIs. */
(function () {
  'use strict';
  const P = window.Portal, { CFG, api, esc, show, $, badge, toast, modal, confirmAction, section, documents, fields, formData, DataTable, busy } = P;
  const app = document.getElementById('app');
  const actions = document.getElementById('pageActions');
  const link = (page, extra) => CFG.ctx + '/portal.jsp?page=' + page + (extra || '');
  const person = r => '<div>' + show(r.employeeName) + '</div><div class="muted" style="font-size:12px">' + esc(r.employeeCode || '') + '</div>';
  const reqId = r => '<span class="request-id">' + esc(r.requestCode) + '</span>';
  const statusCell = r => badge(r.status, r.statusCode);
  const viewBtn = (i, label) => '<button type="button" class="btn btn-ghost btn-sm" data-act="view" data-i="' + i + '"><i class="fas fa-eye"></i> ' + (label || 'View') + '</button>';
  const sno = (r, n) => '<span class="muted">' + n + '</span>';
  const panel = html => { const s = document.createElement('section'); s.className = 'panel'; s.innerHTML = html; return s; };
  const button = (label, icon, cls, onClick) => { const b = document.createElement('button'); b.type = 'button'; b.className = 'btn ' + (cls || 'btn-primary'); b.innerHTML = '<i class="fas ' + icon + '"></i> ' + esc(label); b.addEventListener('click', onClick); return b; };
  const failBox = (msg) => '<div class="callout callout-error"><i class="fas fa-circle-exclamation"></i><div>' + esc(msg) + '</div></div>';

  // =====================================================================
  // Request detail views (shared by dashboard, registers and helpdesk)
  // =====================================================================
  // Review actions of the original "Approved/Pending Request" screens. The server returns, per row, only the actions
  // the signed-in user may take for that row's current status; labels are the original option texts and the
  // resulting status label is read from common_constant by the server.
  const REVIEW_EP = { accommodation: 'api/accommodation-requests', shift: 'api/shifting-requests' };
  const reviewSelect = (r, id) => (r.actions && r.actions.length)
    ? '<select class="input action-select" data-act="review"' + (id ? ' id="' + id + '"' : '') + ' aria-label="Action for ' + esc(r.requestCode) + '"><option value="">-- Select --</option>'
      + r.actions.map(a => '<option value="' + a.status + '">' + esc(a.label) + '</option>').join('') + '</select>'
    : '<span class="muted">—</span>';

  /** Action cell of a request row: the review dropdown (when the user may review it now) and an Edit button (Pending By HOD only). */
  const rowActions = (r, noEdit) => {
    const edit = r.canEdit && !noEdit ? '<button type="button" class="btn btn-ghost btn-sm" data-act="edit" aria-label="Edit ' + esc(r.requestCode) + '"><i class="fas fa-pen"></i> Edit</button>' : '';
    return '<div class="row-actions" style="flex-wrap:wrap">' + reviewSelect(r) + edit + '</div>';
  };

  async function applyReview(kind, r, value, sel, after) {
    const a = (r.actions || []).find(x => String(x.status) === String(value));
    if (!a) { if (sel) sel.value = ''; return; }
    const reject = /Rejection|Rejected/.test(a.label);
    // Approve = Spring Green button, Reject = Burgundy button.
    if (!(await confirmAction('Apply "' + a.label + '" to ' + r.requestCode + ' (' + (r.employeeName || r.employeeCode) + ')?'
      + (a.hac ? ' This records the House Allotment Committee decision.' : ''), a.label, reject ? true : 'success'))) { if (sel) sel.value = ''; return; }
    if (sel) sel.disabled = true;
    try {
      const res = await api(REVIEW_EP[kind], { method: 'POST', data: { action: 'review', id: r.id, status: a.status } });
      toast(res.requestCode + ': ' + res.action + ' — status is now "' + res.status + '"');
      // Super Admin: after an approval (HOD or HAC) go straight to the Allotment screen to allot a flat.
      if (!reject && CFG.admin) { setTimeout(() => { location.href = link('allot'); }, 700); return; }
      if (after) after(res);
    } catch (e) {
      toast(e.message, true);
      if (sel) { sel.disabled = false; sel.value = ''; }
    }
  }

  /** Action panel inside a request detail modal (same options as the list row). */
  function reviewPanel(kind, r, m, onChange) {
    r.actions = r.reviewActions || [];
    if (!r.actions.length) return;
    const box = document.createElement('div');
    box.className = 'action-panel';
    box.innerHTML = '<h3>Action</h3><p class="muted">Review actions available to you for this request\'s current status.</p>'
      + '<div class="form-grid"><div class="field"><label for="rvSel-' + r.id + '">Action</label>' + reviewSelect(r, 'rvSel-' + r.id) + '</div></div>';
    m.body.appendChild(box);
    const sel = box.querySelector('select');
    sel.removeAttribute('data-act');
    sel.addEventListener('change', () => applyReview(kind, r, sel.value, sel, () => { m.close(); if (onChange) onChange(); }));
  }

  const todayDmy = () => { const d = new Date(); return String(d.getDate()).padStart(2, '0') + '/' + String(d.getMonth() + 1).padStart(2, '0') + '/' + d.getFullYear(); };

  const isoToDmy = v => { const p = String(v || '').split('-'); return p.length === 3 ? p[2] + '/' + p[1] + '/' + p[0] : ''; };
  const todayIso = () => { const d = new Date(); return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0'); };
  const SHARING = ['Single', 'Double'];
  const ALLOT_LEVELS = [{ key: 'accommodations', label: 'Accommodation Type' }, { key: 'subs', label: 'Sub Accom' }, { key: 'towers', label: 'Tower' }, { key: 'floors', label: 'Floor' }];

  /** Super Admin: "Allot flat" opens Accommodation Type > Sub Accom > Tower > Floor, then the vacant flats of that floor and a booking-date calendar (today or an earlier day). */
  function openAllot(type, r, parent, onChange) {
    let chosen = null, flats = [], allFlats = [];
    const want = SHARING.includes(r.requestedType) ? r.requestedType : 'Single';
    const m = modal({
      title: r.direct ? 'Direct allotment' : 'Allot flat · ' + r.requestCode, subtitle: r.direct ? 'No request needed. Pick the employee, the flat and the booking date (an earlier date is fine).' : (r.employeeName || r.employeeCode) + ' · ' + (r.requestedType || 'requested type not recorded'),
      body: '<div class="form-grid">' + (r.direct ? '<div class="field"><label for="alEmp">Employee code <span class="req">*</span></label><input class="input" id="alEmp" maxlength="40" autocomplete="off" placeholder="e.g. 12000518"></div>' : '') + '<div class="field"><label for="alShare">Give <span class="req">*</span></label><select class="input" id="alShare">' + SHARING.map(v => '<option value="' + v + '"' + (v === want ? ' selected' : '') + '>' + v + ' sharing flat</option>').join('') + '</select><span class="hint">' + (SHARING.includes(r.requestedType) ? 'The employee asked for ' + r.requestedType + '. ' : '') + 'Only flats of this kind are listed.</span></div>' + ALLOT_LEVELS.map((l, i) => '<div class="field"><label for="alL' + i + '">' + esc(l.label) + '</label><select class="input" id="alL' + i + '" disabled><option value="">Select…</option></select></div>').join('')
        + '<div class="field"><label for="alDate">Booking date <span class="req">*</span></label><input class="input" id="alDate" type="date" max="' + todayIso() + '" value="' + todayIso() + '"><span class="hint">Today or an earlier date</span></div></div>'
        + '<div class="table-wrap" style="margin-top:12px"><table class="data-table stack"><thead><tr><th></th><th>Flat</th><th>Area (sq.ft.)</th><th>Year</th><th>Status</th></tr></thead><tbody id="alRows"><tr><td colspan="5" class="muted">Choose Accommodation Type, Sub Accom, Tower and Floor to list the flats.</td></tr></tbody></table></div>',
      buttons: [{ label: 'Cancel', cls: 'btn-ghost', close: true }]
    });
    m.el.classList.add('modal-wide');
    const sels = ALLOT_LEVELS.map((l, i) => m.body.querySelector('#alL' + i)), rowsEl = m.body.querySelector('#alRows');
    const label = i => (sels[i].selectedOptions[0] || {}).textContent || '';
    const clearFrom = i => { for (let k = i; k < sels.length; k++) { sels[k].innerHTML = '<option value="">Select…</option>'; sels[k].disabled = true; } };
    const empty = msg => { chosen = null; flats = []; allFlats = []; rowsEl.innerHTML = '<tr><td colspan="5" class="muted">' + esc(msg) + '</td></tr>'; };
    async function loadLevel(i, parentId) {
      clearFrom(i);
      try {
        const items = await api('api/allotments/hierarchy', { params: { level: ALLOT_LEVELS[i].key, parent: parentId } });
        sels[i].innerHTML = '<option value="">Select…</option>' + items.map(o => '<option value="' + o.id + '">' + esc(o.name) + '</option>').join('');
        sels[i].disabled = !items.length;
        if (items.length === 1) { sels[i].value = String(items[0].id); sels[i].dispatchEvent(new Event('change')); }
      } catch (e) { toast(e.message, true); }
    }
    const shareEl = m.body.querySelector('#alShare');
    function showFlats() {
      chosen = null;
      flats = allFlats.filter(f => f.canAllot && (f.occupancy || 'Single') === shareEl.value);
      rowsEl.innerHTML = flats.length ? flats.map((f, i) => '<tr><td data-label="Select"><input type="radio" name="alPick" value="' + i + '" aria-label="Select ' + esc(f.flat) + '"></td><td data-label="Flat"><b>' + show(f.flat) + '</b></td><td data-label="Area (sq.ft.)">' + show(f.area) + '</td><td data-label="Year">' + show(f.year) + '</td><td data-label="Status"><span class="badge-status tone-vacant">' + esc(f.status === 'Vacant' ? 'Vacant' : f.status) + '</span></td></tr>').join('')
        : '<tr><td colspan="5" class="muted">No ' + esc(shareEl.value) + ' sharing flat is available on this floor.</td></tr>';
    }
    shareEl.addEventListener('change', () => { if (sels[3].value && allFlats.length) showFlats(); else if (sels[3].value) loadFlats(); });
    async function loadFlats() {
      rowsEl.innerHTML = '<tr><td colspan="5" class="muted">Loading flats…</td></tr>'; chosen = null;
      try {
        const d = await api('api/allotments/flats', { params: { floor: sels[3].value } });
        allFlats = d.flats || [];
        showFlats();
      } catch (e) { rowsEl.innerHTML = '<tr><td colspan="5">' + failBox(e.message) + '</td></tr>'; }
    }
    sels.forEach((s, i) => s.addEventListener('change', () => {
      if (i < sels.length - 1) { empty('Choose Accommodation Type, Sub Accom, Tower and Floor to list the flats.'); if (s.value) loadLevel(i + 1, s.value); else clearFrom(i + 1); }
      else if (s.value) loadFlats(); else empty('Choose a floor to list the flats.');
    }));
    rowsEl.addEventListener('change', e => { if (e.target.name === 'alPick') chosen = flats[Number(e.target.value)]; });
    m.foot.append(button('Allot flat', 'fa-key', 'btn-success', async e => {
      const btn = e.currentTarget, iso = m.body.querySelector('#alDate').value;
      if (!chosen) { toast('Select a vacant flat first.', true); return; }
      if (!iso || iso > todayIso()) { toast('Pick the booking date: today or an earlier day.', true); return; }
      const date = isoToDmy(iso), emp = r.direct ? m.body.querySelector('#alEmp').value.trim() : r.employeeCode;
      if (!emp) { toast('Enter the employee code.', true); return; }
      if (!(await confirmAction('Allot ' + chosen.flat + ' (' + [label(3), label(2), label(1)].filter(Boolean).join(', ') + ') to ' + (r.direct ? emp : (r.employeeName || r.employeeCode)) + ' from ' + date + '?' + (r.direct ? '' : ' The request becomes "Alloted".'), 'Allot flat'))) return;
      busy(btn, async () => {
        try {
          const res = await api('api/allotments', { method: 'POST', data: { action: r.direct ? 'direct' : 'book', type, requestId: r.id, employeeCode: emp, flatId: chosen.id, floorId: sels[3].value, towerId: sels[2].value, subAccommodationId: sels[1].value, bookingDate: date, sharing: shareEl.value } });
          toast((res.requestCode || emp) + ' alloted ' + res.flat);
          m.close(); if (parent) parent.close(); if (onChange) onChange();
          if (!r.direct) offerVacate(r.employeeCode, r.employeeName, res.flat, onChange, chosen.id);
        } catch (err) { toast(err.message, true); if (/no longer vacant/i.test(err.message)) loadFlats(); }
      });
    }));
    loadLevel(0, 0);
  }
  /**
   * Edit a Pending By HOD request (HOD of the team or Super Admin). Same fields and limits as the employee request form; the
   * server repeats every check (status = Pending By HOD, scope, duplicate open request) and answers 409 when the status moved on.
   */
  function openEditRequest(kind, r, onChange) {
    const acc = kind === 'accommodation';
    const list = acc ? [
      { name: 'maritalStatus', label: 'Marital status', type: 'select', required: true, value: r.maritalStatus, options: ['Married', 'Single'].concat(r.maritalStatus && !['Married', 'Single'].includes(r.maritalStatus) ? [r.maritalStatus] : []).map(v => ({ value: v, label: v })) },
      { name: 'children', label: 'Number of children', type: 'number', min: 0, maxValue: 99, value: r.children },
      { name: 'mobile', label: 'Contact number', value: r.contactNumber, max: 20, pattern: '[0-9+\\- ]{6,20}' },
      { name: 'employeeJoin', label: 'Joining type', type: 'select', value: r.joiningType, options: [{ value: 'New Joining', label: 'New Joining' }].concat(r.joiningType && r.joiningType !== 'New Joining' ? [{ value: r.joiningType, label: r.joiningType }] : []) },
      { name: 'requestedType', label: 'Accommodation type needed', type: 'select', required: true, value: r.requestedType, options: SHARING.concat(r.requestedType && !SHARING.includes(r.requestedType) ? [r.requestedType] : []).map(v => ({ value: v, label: v })) },
      { name: 'reason', label: 'Reason for request', type: 'textarea', required: true, max: 255, full: true, value: r.reason },
      { name: 'currentAddress', label: 'Current address', type: 'textarea', required: true, max: 255, value: r.currentAddress },
      { name: 'permanentAddress', label: 'Permanent address', type: 'textarea', required: true, max: 255, value: r.permanentAddress },
      { name: 'nearbyAddress', label: 'Nearby property / residential information', max: 255, full: true, value: r.nearbyAddress }
    ] : [
      { name: 'requestedQuarterType', label: 'Requested accommodation / type', required: true, max: 255, value: r.requestedType },
      { name: 'nearbyAddress', label: 'Nearby / preferred location', max: 255, value: r.nearbyAddress },
      { name: 'reason', label: 'Reason for shifting', type: 'textarea', required: true, max: 255, full: true, value: r.reason }
    ];
    const m = modal({ title: 'Edit ' + r.requestCode, subtitle: (r.employeeName || r.employeeCode) + ' · Pending By HOD. Employee profile and HOD are not editable here.',
      body: '<form id="editReqForm" novalidate>' + fields(list) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Save changes', cls: 'btn-primary', icon: 'fa-floppy-disk', type: 'submit', form: 'editReqForm' }] });
    const form = m.body.querySelector('form');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const res = await api(REVIEW_EP[kind], { method: 'POST', data: Object.assign({ action: 'edit', id: r.id }, formData(form)) });
          toast(res.requestCode + ' updated'); m.close(); if (onChange) onChange();
        } catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  /** Allotment of a request as the server allows this user to see it (own request, HOD team, or Super Admin). */
  const allotmentSection = a => a
    ? section('Allotment', 'fa-key', [['Flat', a.flat], ['Sub accommodation', a.subAccommodation], ['Tower', a.tower], ['Floor', a.floor], ['Booking date', a.bookingDate],
        ['Allotment status', a.allotmentStatus || a.requestStatus], a.vacantDate ? ['Vacated on', a.vacantDate] : null])
    : '';

  async function openAccommodation(id, onChange) {
    const m = modal({ title: 'Accommodation request', subtitle: 'Loading…', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading request…</div>' });
    try {
      const r = await api('api/accommodation-requests/' + id);
      m.el.querySelector('.modal-head h2').textContent = 'Accommodation request ' + r.requestCode;
      m.el.querySelector('.modal-head p').textContent = 'Submitted ' + (r.requestDate || 'on an unrecorded date') + ' by ' + (r.employeeName || r.employeeCode);
      let html = '<div class="detail-summary"><span class="big">' + esc(r.requestCode) + '</span>' + badge(r.status, r.statusCode)
        + '<span><span class="muted">Request date</span> <b>' + show(r.requestDate) + '</b></span><span><span class="muted">Allotted flat</span> <b>' + show(r.allottedFlat) + '</b></span></div>';
      html += section('Employee information', 'fa-user', [
        ['Employee name', r.employeeName], ['Employee code', r.employeeCode], ['Email', r.email], ['Department', r.department],
        ['Designation', r.designation], ['Date of joining', r.dateOfJoining], ['Marital status', r.maritalStatus], ['Contact number', r.contactNumber],
        r.children != null ? ['Number of children', r.children] : null]);
      html += section('Accommodation information', 'fa-house', [
        ['Request ID', r.requestCode], ['Request date', r.requestDate], ['Requested accommodation type', r.requestedType], ['Joining type', r.joiningType],
        r.location ? ['Location', r.location] : null, r.requestFor ? ['Requested for', r.requestFor] : null,
        ['Reason for request', r.reason, { wide: true, text: true }],
        r.reasonDetail ? ['Complete description', r.reasonDetail, { wide: true, text: true }] : null,
        ['Current address', r.currentAddress, { wide: true, text: true }], ['Permanent address', r.permanentAddress, { wide: true, text: true }],
        ['Nearby property / residential information', r.nearbyAddress, { wide: true, text: true }]]);
      html += allotmentSection(r.allotment);
      html += '<section class="detail-section"><h3><i class="fas fa-paperclip"></i>Documents</h3>' + documents(r.documents)
        + (r.legacyDocumentPath && !(r.documents || []).length ? '<p class="muted" style="margin-top:6px">A legacy document path is recorded: ' + esc(r.legacyDocumentPath) + '</p>' : '') + '</section>';
      html += section('Declaration & HOD', 'fa-signature', [['HOD name', r.hodName], ['HOD email', r.hodEmail],
        ['Declaration', 'No separate declaration text is stored for this request in the database.', { wide: true, text: true }]]);
      m.body.innerHTML = html;
      reviewPanel('accommodation', r, m, onChange);
      if (r.canEdit) m.foot.prepend(button('Edit request', 'fa-pen', 'btn-ghost', () => { m.close(); openEditRequest('accommodation', r, onChange); }));
      if (r.canAllot) m.foot.append(button('Allot quarter', 'fa-key', 'btn-success', () => openAllot('accommodation', r, m, onChange)));
    } catch (e) { m.body.innerHTML = failBox(e.message); }
  }

  async function openShift(id, onChange) {
    const m = modal({ title: 'Shifting request', subtitle: 'Loading…', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading request…</div>' });
    try {
      const r = await api('api/shifting-requests/' + id);
      m.el.querySelector('.modal-head h2').textContent = 'Shifting request ' + r.requestCode;
      m.el.querySelector('.modal-head p').textContent = 'Submitted ' + (r.requestDate || '') + ' by ' + (r.employeeName || r.employeeCode);
      let html = '<div class="detail-summary"><span class="big">' + esc(r.requestCode) + '</span>' + badge(r.status, r.statusCode) + '<span><span class="muted">Current quarter</span> <b>' + show(r.currentQuarter) + '</b></span></div>';
      html += section('Employee information', 'fa-user', [['Employee name', r.employeeName], ['Employee code', r.employeeCode], ['Email', r.email], ['Department', r.department],
        ['Designation', r.designation], ['Date of joining', r.dateOfJoining], ['Marital status', r.maritalStatus], ['Contact number', r.contactNumber]]);
      html += section('Shifting information', 'fa-right-left', [['Request ID', r.requestCode], ['Request date', r.requestDate], ['Current quarter', r.currentQuarter],
        ['Requested accommodation type', r.requestedType], r.dateOfAllotment ? ['Date of allotment', r.dateOfAllotment] : null, r.yearsInQuarter ? ['Years in current quarter', r.yearsInQuarter] : null,
        ['Reason for shifting', r.reason, { wide: true, text: true }], r.additionalReason ? ['Additional remarks', r.additionalReason, { wide: true, text: true }] : null,
        ['Current address', r.currentAddress, { wide: true, text: true }], r.permanentAddress ? ['Permanent address', r.permanentAddress, { wide: true, text: true }] : null,
        ['Nearby / preferred location', r.nearbyAddress, { wide: true, text: true }]]);
      html += '<section class="detail-section"><h3><i class="fas fa-paperclip"></i>Documents</h3>' + documents(r.documents) + '</section>';
      html += section('HOD', 'fa-signature', [['HOD name', r.hodName], ['HOD email', r.hodEmail]]);
      m.body.innerHTML = html;
      reviewPanel('shift', r, m, onChange);
      if (r.canEdit) m.foot.prepend(button('Edit request', 'fa-pen', 'btn-ghost', () => { m.close(); openEditRequest('shift', r, onChange); }));
      if (r.canAllot) m.foot.append(button('Allot new quarter', 'fa-key', 'btn-success', () => openAllot('shift', r, m, onChange)));
    } catch (e) { m.body.innerHTML = failBox(e.message); }
  }

  /** "Raised / Engineer assigned / Complete by / Solved" dates for the summary strip. */
  function complaintDates(r) {
    const last = (r.history || []).slice(-1)[0];
    const bit = (l, v) => v ? '<span><span class="muted">' + l + '</span> <b>' + esc(v) + '</b></span>' : '';
    return bit('Raised', r.requestDate) + bit('Engineer assigned', last && last.assignedDate) + bit('Complete by', r.expectedDate) + bit(r.statusCode === 28 ? 'Rejected on' : 'Solved on', r.solvedDate);
  }

  /** Resolve: first asks Solve / Next (Next opens the asset change / repair details with attachments), as in the owner's reference screens. */
  function resolveFlow(r, comments, post, done) {
    const ask = modal({ title: 'Alert', size: 'sm', body: '<p class="alert-q">Are you want to go inside press Next otherwise Solve</p><p class="muted">Press <b>Solve</b> if there is no expense against the complaint</p><p class="muted">Press <b>Next</b> if there is an expense against the complaint</p>',
      buttons: [{ label: 'Solve', cls: 'btn-ghost', onClick: (e) => { ask.close(); post({ action: 'resolve', comments }, r.requestCode + ' marked as Solved', e.currentTarget); } },
        { label: 'Next', cls: 'btn-success', onClick: () => { ask.close(); assetDialog(r, comments, done); } }] });
  }

  function assetDialog(r, comments, done) {
    const row = () => '<tr><td><input class="input a-name" maxlength="100" aria-label="Asset name"></td><td><input class="input a-qty" type="number" min="1" step="1" aria-label="Asset quantity"></td><td><input class="input a-amt" type="number" min="0" step="0.01" aria-label="Asset amount"></td><td><input class="input a-tot" readonly aria-label="Total amount"></td><td><button type="button" class="icon-btn a-del" aria-label="Remove row"><i class="fas fa-minus"></i></button></td></tr>';
    const m = modal({ title: 'Asset (Change / Repaired) Information', subtitle: r.requestCode,
      body: '<div class="table-wrap"><table class="table asset-table"><thead><tr><th>Asset name</th><th>Asset quantity</th><th>Asset amount</th><th>Total amount</th><th><button type="button" class="icon-btn" id="aAdd" aria-label="Add row"><i class="fas fa-plus"></i></button></th></tr></thead><tbody>' + row() + '</tbody></table></div>'
        + '<div class="form-grid" style="margin-top:12px"><div class="field"><label>Total Amount</label><input class="input" id="aGrand" readonly value="0.00"></div>'
        + '<div class="field"><label for="aFiles">Attachment <span class="muted">(PDF, JPG, PNG, up to 5 MB each)</span></label><input class="input" type="file" id="aFiles" multiple accept=".pdf,.jpg,.jpeg,.png,application/pdf,image/jpeg,image/png"></div></div>'
        + '<p class="muted" style="margin-top:8px">A completion report (PDF) with these details is created and attached to the complaint when you submit.</p>',
      buttons: [{ label: 'Close', cls: 'btn-ghost', close: true }, { label: 'Submit', cls: 'btn-success', icon: 'fa-check', onClick: (e, btn) => submit(btn) }] });
    const body = m.body.querySelector('tbody');
    const calc = () => { let g = 0; body.querySelectorAll('tr').forEach(tr => { const t = (parseFloat(tr.querySelector('.a-qty').value) || 0) * (parseFloat(tr.querySelector('.a-amt').value) || 0); tr.querySelector('.a-tot').value = t ? t.toFixed(2) : ''; g += t; }); m.body.querySelector('#aGrand').value = g.toFixed(2); };
    m.body.addEventListener('input', calc);
    m.body.querySelector('#aAdd').addEventListener('click', () => { body.insertAdjacentHTML('beforeend', row()); });
    body.addEventListener('click', e => { const d = e.target.closest('.a-del'); if (d && body.children.length > 1) { d.closest('tr').remove(); calc(); } });
    function submit(btn) {
      const fd = new FormData(); fd.append('action', 'resolve'); fd.append('id', r.id); fd.append('comments', comments);
      let n = 0;
      body.querySelectorAll('tr').forEach(tr => {
        const a = [tr.querySelector('.a-name').value.trim(), tr.querySelector('.a-qty').value, tr.querySelector('.a-amt').value];
        if (!a[0] && !a[1] && !a[2]) return;
        fd.append('assetName', a[0]); fd.append('assetQty', a[1]); fd.append('assetAmount', a[2]); n++;
      });
      Array.from(m.body.querySelector('#aFiles').files).forEach(f => fd.append('files', f));
      if (!n && !m.body.querySelector('#aFiles').files.length) { toast('Add at least one asset row or an attachment, or use Solve.', true); return; }
      busy(btn, async () => { try { await api('api/complaints', { method: 'POST', form: fd }); toast(r.requestCode + ' marked as Solved; completion report attached'); m.close(); done(); } catch (err) { toast(err.message, true); } });
    }
  }

  /** View is read-only; { manage: true } adds the assign / progress / resolve actions (separate Manage button). */
  async function openComplaint(id, onChange, opts) {
    const manage = !!(opts && opts.manage);
    const m = modal({ title: 'Complaint', subtitle: 'Loading…', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading complaint…</div>' });
    try {
      const r = await api('api/complaints/' + id);
      m.el.querySelector('.modal-head h2').textContent = 'Complaint ' + r.requestCode;
      m.el.querySelector('.modal-head p').textContent = (r.category || 'Service') + ' · raised ' + (r.requestDate || '') + ' by ' + (r.employeeName || r.employeeCode);
      let html = '<div class="detail-summary"><span class="big">' + esc(r.requestCode) + '</span>' + badge(r.status, r.statusCode)
        + (r.progress ? '<span><span class="muted">Work progress</span> <b>' + esc(r.progress) + '</b></span>' : '')
        + '<span><span class="muted">Priority</span> <b>' + show(r.priority) + '</b></span><span><span class="muted">Engineer</span> <b>' + show(r.engineer) + '</b></span>' + complaintDates(r) + '</div>';
      html += section('Complaint', 'fa-clipboard-list', [['Service category', r.category], ['Service subcategory', r.subcategory], ['Complaint date', r.requestDate],
        ['Priority', r.priority], r.nature ? ['Nature', r.nature] : null, ['Solved date', r.solvedDate],
        r.tatDays == null ? null : ['TAT (turn-around time)', r.tatDays + ' days' + (r.statusCode === 3 ? '' : ' so far (still open)')], r.expectedDate ? ['Expected completion date', r.expectedDate] : null,
        ['Description', r.description, { wide: true, text: true }], r.additionalDescription ? ['Additional description', r.additionalDescription, { wide: true, text: true }] : null,
        r.comments ? ['Comments', r.comments, { wide: true, text: true }] : null]);
      html += section('Employee & quarter', 'fa-house-user', [['Employee name', r.employeeName], ['Employee code', r.employeeCode], ['Email', r.email], ['Contact number', r.contactNumber],
        ['Accommodation', r.accommodation], ['Sub accommodation', r.subAccommodation], ['Tower / block', r.tower], ['Floor', r.floor], ['Room / flat', r.flat]]);
      html += section('Engineer', 'fa-user-gear', [['Assigned engineer', r.engineer], ['Contact', r.engineerContact], ['Email', r.engineerEmail], ['Closed by', r.closedBy], ['Reopened', r.reopenCount]]);
      if ((r.history || []).length) html += '<section class="detail-section"><h3><i class="fas fa-clock-rotate-left"></i>Assignment history</h3><ul class="timeline">' + r.history.map(h => '<li><b>' + show(h.engineer) + '</b> <span class="muted">assigned ' + show(h.assignedDate) + (h.contact ? ' · ' + esc(h.contact) : '') + '</span></li>').join('') + '</ul></section>';
      if ((r.feedback || []).length) html += '<section class="detail-section"><h3><i class="fas fa-star"></i>Employee feedback</h3><ul class="timeline">' + r.feedback.map(f => '<li><b>Rating ' + show(f.rating) + '</b> <span class="muted">' + show(f.createdDate) + '</span><div class="detail-text">' + show(f.comment) + '</div></li>').join('') + '</ul></section>';
      if ((r.notifications || []).length) html += '<section class="detail-section"><h3><i class="fas fa-envelope"></i>E-mail updates</h3><ul class="timeline">' + r.notifications.map(n => '<li><b>' + esc(n.subject) + '</b> <span class="muted">' + show(String(n.sentAt || '').slice(0, 16).replace('T', ' ')) + ' · ' + esc(n.status) + '</span></li>').join('') + '</ul></section>';
      html += '<section class="detail-section"><h3><i class="fas fa-paperclip"></i>Documents</h3>' + documents(r.documents) + '</section>';
      const assigned = !!r.engineerId && r.statusCode !== 7;
      const canManage = !!(r.canAssign || r.canResolve);
      if (manage && canManage) {
        html += '<div class="action-panel"><h3>Service actions</h3><div class="form-grid">'
          + (r.canAssign && !assigned ? '<div class="field"><label for="engSel">Assign engineer</label><select class="input" id="engSel"><option value="">Select engineer…</option>' + (r.engineers || []).map(e => '<option value="' + e.id + '">' + esc(e.name) + (e.designation ? ' — ' + esc(e.designation) : '') + '</option>').join('') + '</select></div>'
            + '<div class="field"><label for="expDate">Complete by (date) <span class="req">*</span></label><input class="input" type="date" id="expDate"></div>' : '')
          + (assigned ? '<div class="field"><label for="attFiles">Attach signed job card / materials <span class="muted">(PDF, JPG, PNG, up to 5 MB each)</span></label><div class="att-row"><input class="input" type="file" id="attFiles" multiple accept=".pdf,.jpg,.jpeg,.png,application/pdf,image/jpeg,image/png"></div></div>' : '')
          + '<div class="field' + (assigned ? '' : ' full') + '"><label for="cmtTxt">Comments <span class="muted">(saved with the resolution or rejection)</span></label><textarea class="input" id="cmtTxt" maxlength="255" rows="2"></textarea></div></div></div>';
      }
      m.body.innerHTML = html;
      m.el.classList.add('modal-complaint');
      const post = async (data, msg, btn) => busy(btn, async () => {
        try { await api('api/complaints', Array.isArray(data) ? { method: 'POST', form: data[0] } : { method: 'POST', data: Object.assign({ id: r.id }, data) }); toast(msg); m.close(); if (onChange) onChange(); }
        catch (e) { toast(e.message, true); }
      });
      const comments = () => (m.body.querySelector('#cmtTxt') || {}).value || '';
      const exp = m.body.querySelector('#expDate'); if (exp) exp.min = new Date().toISOString().slice(0, 10);
      const att = m.body.querySelector('#attFiles');
      if (att) att.addEventListener('change', async () => {
        const files = att.files;
        if (!files.length) return;
        const fd = new FormData(); fd.append('action', 'attach'); fd.append('id', r.id); Array.from(files).forEach(f => fd.append('files', f));
        await busy(att, async () => { try { await api('api/complaints', { method: 'POST', form: fd }); toast('File attached to ' + r.requestCode); m.close(); openComplaint(id, onChange, { manage: true }); } catch (e) { toast(e.message, true); } });
      });
      if (assigned) m.foot.prepend(button('Job card', 'fa-print', 'btn-ghost', () => openJobCard(r.id)));
      if (manage && r.canResolve) m.foot.prepend(button('Reject', 'fa-ban', 'btn-danger', async (e) => {
        const btn = e.currentTarget, why = comments().trim();
        if (!why) { toast('Write the reason for rejecting in Comments first.', true); m.body.querySelector('#cmtTxt').focus(); return; }
        if (await confirmAction('Reject ' + r.requestCode + '? The reason is sent to the employee.', 'Reject', true)) post({ action: 'reject', comments: why }, r.requestCode + ' rejected', btn);
      }));
      if (manage && r.canResolve && assigned) m.foot.prepend(button('Resolve complaint', 'fa-circle-check', 'btn-success', () => resolveFlow(r, comments(), post, () => { m.close(); if (onChange) onChange(); })));
      if (manage && r.canAssign && !assigned) m.foot.prepend(button('Assign engineer', 'fa-user-check', 'btn-primary', e => {
        const v = m.body.querySelector('#engSel').value; if (!v) { toast('Select an engineer first.', true); return; }
        const d = exp.value; if (!d) { toast('Pick the date by which this complaint will be completed.', true); return; }
        post({ action: 'assign', engineerId: v, expectedDate: d }, 'Engineer assigned to ' + r.requestCode + '; work is now In Process', e.currentTarget);
      }));
      if (!manage && canManage) m.foot.prepend(button('Manage complaint', 'fa-pen', 'btn-primary', () => { m.close(); openComplaint(id, onChange, { manage: true }); }));
      if (!manage && r.engineer) m.foot.prepend(button('Job card', 'fa-print', 'btn-ghost', () => openJobCard(r.id)));    } catch (e) { m.body.innerHTML = failBox(e.message); }
  }

  /** Printable job card for the engineer, opened in its own window (the window is opened on the click so pop-up blockers allow it). */
  async function openJobCard(id) {
    const w = window.open('', '_blank');
    if (!w) { toast('Allow pop-ups for this site to print the job card.', true); return; }
    try {
      const r = await api('api/complaints/' + id);
      // Job card laid out as in the owner's reference screenshot (news bar, logo header, Saffron stripe, 3-column grid, work boxes, signatures, dark footer). Colours come from the portal's own tokens.
      const cs = getComputedStyle(document.documentElement), tok = n => cs.getPropertyValue(n).trim();
      const logo = new URL('assets/img/jindal-steel-logo-transparent.png', document.baseURI).href;
      let latest = null; try { latest = ((await api('api/news', { params: { pageSize: 1 } })).rows || [])[0] || null; } catch (e) { /* the bar then shows only its label */ }
      const empty = t => '<span class="nil">&mdash; ' + esc(t) + ' &mdash;</span>';
      const val = (v, t) => (v == null || v === '') ? empty(t || 'Not provided') : esc(v);
      const cell = (l, inner, cls) => '<div class="cell' + (cls ? ' ' + cls : '') + '"><div class="lb">' + esc(l) + '</div>' + inner + '</div>';
      const vl = (v, t) => '<div class="vl">' + val(v, t) + '</div>';
      const join = (a, sep) => a.filter(x => x != null && x !== '').join(sep);
      const details = join([r.description, r.additionalDescription], '\n');
      const css = ':root{' + ['--saffron', '--saffron-t15', '--saffron-t25', '--saffron-dark', '--peach', '--ink', '--grey', '--grey-t25', '--cp-page'].map(n => n + ':' + tok(n)).join(';') + '}'
        + '*{box-sizing:border-box;-webkit-print-color-adjust:exact;print-color-adjust:exact}body{font:15px/1.45 "Source Sans 3","Segoe UI",Arial,sans-serif;color:var(--ink);background:var(--cp-page);margin:0;padding:24px}'
        + '.page{max-width:820px;margin:0 auto}.news{display:flex;align-items:center;gap:12px;background:var(--ink);color:white;border-radius:6px 6px 0 0;padding:8px 20px;font-size:12px;letter-spacing:.06em;text-transform:uppercase}'
        + '.tag{background:var(--saffron);color:var(--ink);border-radius:3px;padding:2px 8px;font-weight:700;font-size:10px;letter-spacing:.1em}.dt{opacity:.7;font-size:11px}.nt{margin-left:auto;opacity:.75}'
        + '.card{background:white;border:1px solid var(--grey-t25);border-top:0;border-radius:0 0 10px 10px;overflow:hidden}'
        + '.hd{display:flex;justify-content:space-between;align-items:center;gap:16px;padding:24px 32px 20px;background:linear-gradient(100deg,white 60%,var(--saffron-t15) 100%)}.hd img{height:48px;width:auto}'
        + '.tt{text-align:right}h1{font:700 28px/1.1 "Playfair Display",Georgia,serif;margin:0}.tt small{display:block;color:var(--grey);font-size:12px;letter-spacing:.07em;text-transform:uppercase;margin-top:5px}'
        + '.bar{height:4px;background:linear-gradient(90deg,var(--saffron),var(--peach))}.g3{display:grid;grid-template-columns:1fr 1fr 1fr}.g2{display:grid;grid-template-columns:1fr 1fr}'
        + '.cell{padding:14px 20px;border-right:1px solid var(--grey-t25);border-bottom:1px solid var(--grey-t25);min-height:60px}.g3>.cell:nth-child(3n),.g2>.cell:nth-child(2n),.g1>.cell{border-right:0}'
        + '.lb{font-size:10px;letter-spacing:.09em;text-transform:uppercase;color:var(--grey);font-weight:700;margin-bottom:4px}.mt{margin-top:8px}.vl{font-size:15px;font-weight:600;overflow-wrap:anywhere}.vl.txt{font-weight:400;white-space:pre-wrap}'
        + '.nil{color:var(--grey);opacity:.7;font-style:italic;font-weight:400}.req{background:var(--saffron-t15)}.rq{display:inline-block;background:var(--saffron-t25);border:1px solid var(--peach);border-radius:4px;padding:2px 10px;font-weight:700;color:var(--saffron-dark);letter-spacing:.04em}.sm{font-size:12px;color:var(--grey);margin-top:6px}'
        + '.tall{min-height:90px}.dot{display:flex;gap:8px;align-items:flex-start}.dotm{display:inline-block;width:8px;height:8px;border-radius:50%;background:var(--saffron);margin-top:7px;flex:0 0 auto}'
        + '.sign{display:grid;grid-template-columns:1fr 1fr}.sign .cell{min-height:90px;border-bottom:0}.sign>.cell:nth-child(2n){border-right:0}.ln{border-top:1.5px dashed var(--grey-t25);width:60%;margin-top:38px}'
        + '.ft{background:var(--ink);color:white;text-align:center;font-size:12px;padding:10px 20px;letter-spacing:.05em}.ft b{color:var(--saffron)}'
        + '.pb{float:right;margin:0 0 12px 12px;padding:6px 14px}@media print{.pb{display:none}body{padding:0;background:white}}';
      w.document.open();
      w.document.write('<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Job card ' + esc(r.requestCode) + '</title>'
        + '<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Playfair+Display:wght@700&family=Source+Sans+3:wght@400;600;700&display=swap"><style>' + css + '</style></head><body>'
        + '<button class="pb" onclick="window.print()">Print</button><div class="page">'
        + '<div class="news"><span class="tag">News Updates</span>' + (latest ? '<span class="dt">' + esc(latest.postedDate || '') + '</span><span class="nt">' + esc(latest.title) + '</span>' : '') + '</div>'
        + '<div class="card"><div class="hd"><img src="' + esc(logo) + '" alt="Jindal Steel"><div class="tt"><h1>Maintenance Job Card</h1><small>Town Maintenance Division</small></div></div><div class="bar"></div>'
        + '<div class="g3">' + cell('Employee name', vl(r.employeeName)) + cell('Employee code', vl(r.employeeCode))
        + cell('Tower', vl(r.tower) + '<div class="lb mt">Floor</div>' + vl(r.floor) + '<div class="lb mt">Flat</div>' + vl(r.flat)) + '</div>'
        + '<div class="g3">' + cell('Engineer name', vl(r.engineer)) + cell('Engineer mobile', vl(r.engineerContact))
        + cell('Request no.', '<div class="vl"><span class="rq">' + esc(r.requestCode) + '</span></div><div class="sm">' + esc(join([r.requestDate ? 'Raised ' + r.requestDate : '', r.priority], ' · ')) + '</div>', 'req') + '</div>'
        + '<div class="g1">' + cell('Nature of maintenance / service request', '<div class="vl txt">' + val(join([r.category, r.subcategory], ' / '), 'Not specified') + '</div>') + '</div>'
        + '<div class="g2">' + cell('Details of work', '<div class="vl txt dot">' + (details ? '<i class="dotm"></i><span>' + esc(details) + '</span>' : empty('Not provided')) + '</div>', 'tall')
        + cell('Remarks / feedback', '<div class="vl txt">' + val(r.comments, 'Pending') + '</div>', 'tall') + '</div>'
        + '<div class="g1">' + cell('Material used', '<div class="vl txt">' + empty('None listed') + '</div>', 'tall') + '</div>'
        + '<div class="sign"><div class="cell"><div class="lb">Sign of technician</div><div class="ln"></div></div><div class="cell"><div class="lb">Sign of requisitioner</div><div class="ln"></div></div></div>'
        + '<div class="ft">Colony Management Portal &nbsp;|&nbsp; <b>Jindal Steel &amp; Power</b> &nbsp;|&nbsp; Town Maintenance Division</div></div></div></body></html>');
      w.document.close(); w.focus(); setTimeout(() => { try { w.print(); } catch (e) { /* user can press Print */ } }, 400);
    } catch (e) { w.close(); toast(e.message, true); }
  }

  /** Accommodation Allotment CSV upload (Super Admin): choose file -> preview (nothing saved) -> confirm. Each row books a VACANT flat to the employee's Final Approved request. */
  function openAllotImport(onChange) {
    const m = modal({ title: 'Upload allotments (CSV)', subtitle: 'Columns: employee_code, flat_name, booking_date (dd/mm/yyyy, empty = today).',
      body: '<div class="callout callout-info"><i class="fas fa-circle-info"></i><div>Use the template. Each row allots the named <b>vacant</b> flat to that employee\'s Final Approved request, with the same checks as the Allot button. Rows with errors are skipped.</div></div>'
        + '<div class="field"><label for="alCsv">CSV file</label><input class="input" type="file" id="alCsv" accept=".csv,text/csv"></div><div id="alCsvOut"></div>',
      buttons: [{ label: 'Close', close: true }] });
    m.el.classList.add('modal-wide');
    const input = m.body.querySelector('#alCsv'), out = m.body.querySelector('#alCsvOut');
    const send = action => { const fd = new FormData(); fd.append('action', action); fd.append('file', input.files[0]); return api('api/allotments', { method: 'POST', form: fd }); };
    const table = rows => '<div class="table-wrap" style="max-height:320px;overflow:auto"><table class="data-table"><thead><tr><th>Row</th><th>Employee</th><th>Flat</th><th>Result</th><th>Detail</th></tr></thead><tbody>'
      + rows.map(x => '<tr><td>' + x.line + '</td><td>' + esc(x.employeeCode) + '</td><td>' + esc(x.flat) + '</td><td>' + esc(x.action) + '</td><td>' + esc(x.message) + '</td></tr>').join('') + '</tbody></table></div>';
    const confirmBtn = button('Confirm and allot', 'fa-check', 'btn-primary', () => busy(confirmBtn, async () => {
      try {
        const r = await send('csv-confirm');
        out.innerHTML = '<div class="callout callout-success"><i class="fas fa-circle-check"></i><div>Allotted ' + r.ok + ', failed ' + r.failed + '.</div></div>' + table(r.rows);
        confirmBtn.hidden = true; input.value = ''; if (onChange) onChange();
      } catch (err) { out.innerHTML = failBox(err.message); }
    }));
    confirmBtn.hidden = true; m.foot.prepend(confirmBtn);
    input.addEventListener('change', async () => {
      confirmBtn.hidden = true; out.innerHTML = '';
      if (!input.files.length) return;
      try {
        const r = await send('csv-preview');
        out.innerHTML = '<p><b>Preview — nothing has been saved yet.</b> ' + r.total + ' rows: <span class="chip">' + r.ok + ' ready to allot</span> <span class="chip">' + r.failed + ' with errors</span></p>' + table(r.rows);
        confirmBtn.hidden = r.ok === 0;
      } catch (err) { out.innerHTML = failBox(err.message); }
    });
  }

  /** Upload CSV / Template / Download CSV for allotments. view() gives 'current', 'vacated' or '' (all); search() the search text. */
  function allotCsvBar(onChange, view, search) {
    const bar = document.createElement('span'); bar.className = 'row-actions'; bar.setAttribute('data-allot-csv', '');
    const dl = (name, label, icon) => { const a = document.createElement('a'); a.className = 'btn btn-ghost btn-sm'; a.innerHTML = '<i class="fas ' + icon + '"></i> ' + label; a.setAttribute('data-dl', name); a.href = CFG.ctx + '/api/allotments/' + name; return a; };
    bar.appendChild(button('Upload CSV', 'fa-upload', 'btn-ghost btn-sm', () => openAllotImport(onChange)));
    bar.appendChild(dl('template', 'Template', 'fa-file-arrow-down'));
    const ex = dl('export', 'Download CSV', 'fa-download');
    ex.addEventListener('click', () => { ex.href = CFG.ctx + '/api/allotments/export?view=' + encodeURIComponent(view ? view() : '') + '&q=' + encodeURIComponent(search ? search() : ''); });
    bar.appendChild(ex);
    return bar;
  }
  /** Super Admin Excel import (type 'accommodation' or 'assets'): Template download + Import Excel. The preview saves nothing; Confirm imports the valid rows and lists the rows that were left out. */
  function importBar(type, onChange) {
    const label = type === 'engineers' ? 'engineers' : type === 'masters' ? 'master list entries' : type === 'assets' ? 'assets' : type === 'structure' ? 'quarters (towers, floors, flats)' : 'accommodation allotments';
    const bar = document.createElement('span'); bar.className = 'row-actions';
    bar.appendChild(button(type === 'structure' ? 'Import quarters' : 'Import Excel', 'fa-file-excel', 'btn-ghost btn-sm', () => openExcelImport(type, label, onChange)));
    const a = document.createElement('a'); a.className = 'btn btn-ghost btn-sm'; a.innerHTML = '<i class="fas fa-file-arrow-down"></i> ' + (type === 'structure' ? 'Quarters template' : 'Excel template');
    a.href = CFG.ctx + '/api/import/template?type=' + type; bar.appendChild(a);
    return bar;
  }

  /** CSV download link for /api/export?type=. */
  function exportLink(type) {
    const a = document.createElement('a'); a.className = 'btn btn-ghost btn-sm'; a.innerHTML = '<i class="fas fa-download"></i> Download CSV';
    a.href = CFG.ctx + '/api/export?type=' + type; return a;
  }

  function openExcelImport(type, label, onChange) {
    const m = modal({ title: 'Import ' + label + ' (Excel)', subtitle: 'Fill the Excel template, then choose the file. You see a preview first; nothing is saved until you confirm.',
      body: '<div class="callout callout-info"><i class="fas fa-circle-info"></i><div>Fill the template from row 2. Rows that are ready are imported; rows with a problem are listed and left out, so you can fix just those and import again. Nothing existing is deleted.</div></div>'
        + '<div class="field"><label for="xlFile">Excel file (.xlsx) or CSV</label><input class="input" type="file" id="xlFile" accept=".xlsx,.csv"></div><div id="xlOut"></div>',
      buttons: [{ label: 'Close', close: true }] });
    m.el.classList.add('modal-wide');
    const input = m.body.querySelector('#xlFile'), out = m.body.querySelector('#xlOut');
    const send = confirm => { const fd = new FormData(); fd.append('file', input.files[0]); return api('api/import/' + type + '?confirm=' + (confirm ? 1 : 0), { method: 'POST', form: fd }); };
    const table = rows => '<div class="table-wrap" style="max-height:320px;overflow:auto"><table class="data-table"><thead><tr><th>Row</th><th>Item</th><th>Result</th><th>Detail</th></tr></thead><tbody>'
      + rows.map(x => '<tr><td>' + x.line + '</td><td>' + esc(x.key) + '</td><td>' + esc(x.action) + '</td><td>' + esc(x.message) + '</td></tr>').join('') + '</tbody></table></div>';
    const confirmBtn = button('Confirm and import', 'fa-check', 'btn-primary', () => busy(confirmBtn, async () => {
      try {
        const r = await send(true);
        if (r.applied) { out.innerHTML = '<div class="callout callout-success"><i class="fas fa-circle-check"></i><div>Imported ' + r.ok + ' rows. Left out: ' + (r.failed + r.skipped) + '.</div></div>' + table(r.rows); confirmBtn.hidden = true; input.value = ''; if (onChange) onChange(); }
        else out.innerHTML = failBox('Nothing was imported: no row is ready.') + table(r.rows);
      } catch (err) { out.innerHTML = failBox(err.message); }
    }));
    confirmBtn.hidden = true; m.foot.prepend(confirmBtn);
    input.addEventListener('change', async () => {
      confirmBtn.hidden = true; out.innerHTML = '';
      if (!input.files.length) return;
      try {
        const r = await send(false);
        out.innerHTML = '<p><b>Preview: nothing has been saved yet.</b> ' + r.total + ' rows: <span class="chip">' + r.ok + ' ready</span> <span class="chip">' + r.skipped + ' skipped</span> <span class="chip">' + r.failed + ' with errors</span></p>' + table(r.rows);
        confirmBtn.hidden = r.ok === 0;
      } catch (err) { out.innerHTML = failBox(err.message); }
    });
  }
  const OPENERS = { accommodation: openAccommodation, shift: openShift, complaints: openComplaint, maintenance: openComplaint };

  // =====================================================================
  // Request registers
  // =====================================================================
  function initialTab(tabs) {
    if (!CFG.status) return 0;
    const i = tabs.findIndex(t => (t.params || {}).status === CFG.status);
    return i < 0 ? 0 : i;
  }

  /** Register tabs. The HOD and Super Admin see every review stage, including both HOD and HAC (House Allotment Committee) outcomes. */
  const requestTabs = () => [{ label: 'All requests', params: {} }, { label: 'Pending By HOD', params: { status: '1' } }, { label: 'Approved By HOD', params: { status: '2' } },
    { label: 'Rejected By HOD', params: { status: '4' } }, { label: 'Approved By HAC (Final Approved)', params: { status: '5' } }, { label: 'Rejected By HAC', params: { status: '6' } },
    { label: 'Alloted', params: { status: '8' } }, { label: 'Vacated', params: { status: '10,11' } }];

  function accommodationPage() {
    const tabs = requestTabs();
    if (CFG.status === '1,2') tabs.splice(1, 0, { label: 'Pending (HOD + Admin)', params: { status: '1,2' } });
    const table = DataTable({
      mount: app, endpoint: 'api/accommodation-requests', tabs, initialTab: initialTab(tabs), useQuery: true, defaultSort: 'id',
      searchPlaceholder: 'Request ID, employee, flat or reason', emptyTitle: 'No accommodation requests in this view',
      columns: [{ label: 'S.No.', render: sno }, { label: 'Request ID', sort: 'id', render: reqId }, { label: 'Employee', sort: 'employee', render: person },
        { label: 'Designation', key: 'designation' }, { label: 'Reason', render: r => '<div class="clip" title="' + esc(r.reason) + '">' + show(r.reason) + '</div>' },
        { label: 'Request date', sort: 'date', key: 'requestDate' }, { label: 'Flat', render: r => '<span style="white-space:nowrap">' + show(r.flat) + '</span>' }, { label: 'Status', sort: 'status', render: statusCell }]
        .concat(CFG.admin || CFG.hod ? [{ label: 'Action', render: r => rowActions(r) }] : [])
        .concat([{ label: 'View', render: () => viewBtn(0) }]),
      rowClick: r => openAccommodation(r.id, () => table.reload()),
      onAction: (a, r, el) => a === 'review' ? applyReview('accommodation', r, el.value, el, () => table.reload())
        : a === 'edit' ? openEditRequest('accommodation', r, () => table.reload()) : openAccommodation(r.id, () => table.reload())
    });
    if (CFG.employee) actions.appendChild(button('New accommodation request', 'fa-plus', 'btn-primary', () => newAccommodation(() => table.refresh())));
    if (CFG.admin) actions.appendChild(button('Raise request for employee', 'fa-user-plus', 'btn-primary', () => pickEmployee(code => newAccommodation(() => table.refresh(), code))));
    if (CFG.open) openAccommodation(CFG.open, () => table.reload());
    if (CFG.action === 'new' && CFG.employee) newAccommodation(() => table.refresh());
  }


  /** Super Admin: choose the employee a request is raised for (search by code or name; identity comes from the server). */
  function pickEmployee(onPick) {
    const m = modal({
      title: 'Raise request for an employee', subtitle: 'Search by employee code or name.', size: 'sm',
      body: '<div class="field"><label for="peSearch">Employee</label><input class="input" id="peSearch" type="search" maxlength="60" placeholder="e.g. 10002089 or a name" autocomplete="off"></div><ul class="pick-list" id="peList" role="listbox"></ul>',
      buttons: [{ label: 'Cancel', cls: 'btn-ghost', close: true }]
    });
    const input = m.body.querySelector('#peSearch'), list = m.body.querySelector('#peList');
    let timer = null;
    const run = async () => {
      const q = input.value.trim();
      if (q.length < 2) { list.innerHTML = '<li class="muted">Type at least 2 characters.</li>'; return; }
      try {
        const d = await api('api/users', { params: { q, pageSize: 15, sort: 'code', dir: 'asc' } });
        list.innerHTML = (d.rows || []).length ? d.rows.map(u => '<li><button type="button" class="pick-item" data-code="' + esc(u.employeeCode) + '"><b>' + esc(u.employeeCode) + '</b> ' + show(u.name)
          + '<span class="muted"> · ' + show(u.department) + '</span></button></li>').join('') : '<li class="muted">No employee matches.</li>';
      } catch (e) { list.innerHTML = '<li>' + failBox(e.message) + '</li>'; }
    };
    input.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(run, 250); });
    list.addEventListener('click', e => { const b = e.target.closest('[data-code]'); if (b) { m.close(); onPick(b.dataset.code); } });
    run();
    input.focus();
  }

  async function newAccommodation(done, forEmployee) {
    let p;
    try { p = await api('api/accommodation-requests/form', { params: forEmployee ? { employee: forEmployee } : {} }); } catch (e) { toast(e.message, true); return; }
    if (p.openRequest) { toast((forEmployee ? 'Employee ' + p.employeeCode + ' already has' : 'You already have') + ' REQ' + p.openRequest.id + ' (' + p.openRequest.status + '). A new request can be raised only after it is rejected or permanently vacated.', true); return; }
    const body = '<form id="accForm" novalidate>' + fields([
      { type: 'section', label: forEmployee ? 'Employee information (from the employee\'s profile)' : 'Employee information (from your profile)' },
      { name: 'x1', label: 'Employee code', value: p.employeeCode, readonly: true }, { name: 'x2', label: 'Employee name', value: p.name, readonly: true },
      { name: 'x3', label: 'Email', value: p.email, readonly: true },
      // A profile without a department / designation lets the person type it (kept on the request only); otherwise it is shown read-only.
      p.department ? { name: 'x4', label: 'Department', value: p.department, readonly: true } : { name: 'department', label: 'Department', max: 255, hint: 'Not on your profile: type it.' },
      p.designation ? { name: 'x5', label: 'Designation', value: p.designation, readonly: true } : { name: 'designation', label: 'Designation', max: 255, hint: 'Not on your profile: type it.' },
      { name: 'x6', label: 'Date of joining', value: p.dateOfJoining, readonly: true },
      { name: 'x7', label: 'HOD', value: p.hodEmail, readonly: true, hint: p.hodEmail ? (forEmployee ? 'The employee\'s HOD reviews this request first.' : 'Your HOD reviews this request first.') : 'No HOD is recorded on the profile; contact a Super Admin.' },
      { type: 'section', label: 'Request details' },
      { name: 'maritalStatus', label: 'Marital status', type: 'select', required: true, value: p.maritalStatus, options: ['Married', 'Single'].map(v => ({ value: v, label: v })).concat(p.maritalStatus && !['Married', 'Single'].includes(p.maritalStatus) ? [{ value: p.maritalStatus, label: p.maritalStatus }] : []) },
      { name: 'children', label: 'Number of children', type: 'number', min: 0, maxValue: 99 },
      { name: 'mobile', label: 'Contact number', value: p.mobile, max: 20, pattern: '[0-9+\\- ]{6,20}' },
      { name: 'employeeJoin', label: 'Joining type', type: 'select', options: [{ value: 'New Joining', label: 'New Joining' }] , hint: 'Value used by existing records.' },
      { name: 'requestedType', label: 'Accommodation type needed', type: 'select', required: true, options: SHARING.map(v => ({ value: v, label: v })), hint: 'Single = one person in the flat. Double = shared by two.' },
      { name: 'reason', label: 'Reason for request', type: 'textarea', required: true, max: 255, full: true },
      { name: 'currentAddress', label: 'Current address', type: 'textarea', required: true, max: 255 },
      { name: 'permanentAddress', label: 'Permanent address', type: 'textarea', required: true, max: 255 },
      { name: 'nearbyAddress', label: 'Nearby property / residential information', max: 255, full: true }
    ]) + '<p class="form-error" data-err></p></form>';
    const m = modal({ title: forEmployee ? 'Accommodation request for ' + (p.name || p.employeeCode) + ' (' + p.employeeCode + ')' : 'New accommodation request',
      subtitle: forEmployee ? 'Raised by the Super Admin on behalf of the employee. Profile and HOD come from the employee record.' : 'Your identity comes from your signed-in account.', body,
      buttons: [{ label: 'Cancel', close: true }, { label: 'Submit request', cls: 'btn-primary', icon: 'fa-paper-plane', type: 'submit', form: 'accForm' }] });
    const form = m.body.querySelector('form');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      const btn = m.foot.querySelector('[type=submit]');
      await busy(btn, async () => {
        try {
          const d = formData(form); Object.keys(d).forEach(k => { if (k.startsWith('x')) delete d[k]; });
          const r = await api('api/accommodation-requests', { method: 'POST', data: Object.assign(forEmployee ? { action: 'submit-for', employeeCode: p.employeeCode } : { action: 'submit' }, d) });
          toast('Request ' + r.requestCode + ' submitted — Pending By HOD'); m.close(); if (done) done();
        } catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  function shiftPage() {
    const tabs = requestTabs();
    if (CFG.status === '1,2') tabs.splice(1, 0, { label: 'Pending (HOD + Admin)', params: { status: '1,2' } });
    const table = DataTable({
      mount: app, endpoint: 'api/shifting-requests', tabs, initialTab: initialTab(tabs), useQuery: true,
      searchPlaceholder: 'Request ID, employee, quarter or reason', emptyTitle: 'No shifting requests in this view',
      columns: [{ label: 'S.No.', render: sno }, { label: 'Request ID', sort: 'id', render: reqId }, { label: 'Employee', sort: 'employee', render: person },
        { label: 'Current quarter', key: 'currentQuarter' }, { label: 'Requested type', key: 'requestedType' },
        { label: 'Reason', render: r => '<div class="clip" title="' + esc(r.reason) + '">' + show(r.reason) + '</div>' },
        { label: 'Request date', sort: 'date', key: 'requestDate' }, { label: 'Status', sort: 'status', render: statusCell }]
        .concat(CFG.admin || CFG.hod ? [{ label: 'Action', render: r => rowActions(r) }] : [])
        .concat([{ label: 'View', render: () => viewBtn(0) }]),
      rowClick: r => openShift(r.id, () => table.reload()),
      onAction: (a, r, el) => a === 'review' ? applyReview('shift', r, el.value, el, () => table.reload())
        : a === 'edit' ? openEditRequest('shift', r, () => table.reload()) : openShift(r.id, () => table.reload())
    });
    if (CFG.employee) actions.appendChild(button('New shifting request', 'fa-plus', 'btn-primary', () => newShift(() => table.refresh())));
    if (CFG.open) openShift(CFG.open, () => table.reload());
  }

  async function newShift(done) {
    let p;
    try { p = await api('api/shifting-requests/form'); } catch (e) { toast(e.message, true); return; }
    const body = '<form id="shiftForm" novalidate>' + fields([
      { type: 'section', label: 'Employee information (from your profile)' },
      { name: 'x1', label: 'Employee code', value: p.employeeCode, readonly: true }, { name: 'x2', label: 'Employee name', value: p.name, readonly: true },
      { name: 'x3', label: 'Department', value: p.department, readonly: true }, { name: 'x4', label: 'Designation', value: p.designation, readonly: true },
      { name: 'x5', label: 'Current quarter', value: p.currentQuarter || 'No active allotment recorded', readonly: true }, { name: 'x6', label: 'HOD email', value: p.hodEmail, readonly: true },
      { type: 'section', label: 'Shifting details' },
      { name: 'requestedQuarterType', label: 'Requested accommodation / type', required: true, max: 255, placeholder: 'e.g. D Type' },
      { name: 'nearbyAddress', label: 'Nearby / preferred location', max: 255 },
      { name: 'reason', label: 'Reason for shifting', type: 'textarea', required: true, max: 255, full: true }
    ]) + '<p class="form-error" data-err></p></form>';
    const m = modal({ title: 'New shifting request', subtitle: 'Your HOD reviews the request first, then Super Admin.', body,
      buttons: [{ label: 'Cancel', close: true }, { label: 'Submit request', cls: 'btn-primary', icon: 'fa-paper-plane', type: 'submit', form: 'shiftForm' }] });
    const form = m.body.querySelector('form');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const d = formData(form);
          const r = await api('api/shifting-requests', { method: 'POST', data: { action: 'submit', requestedQuarterType: d.requestedQuarterType, nearbyAddress: d.nearbyAddress, reason: d.reason } });
          toast('Request ' + r.requestCode + ' submitted — Pending By HOD'); m.close(); if (done) done();
        } catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  function complaintColumns(operator) {
    const cols = [{ label: 'S.No.', render: sno }, { label: 'Complaint ID', sort: 'id', render: reqId }];
    if (!(CFG.employee && !CFG.admin && !CFG.helpdesk && !CFG.hod)) cols.push({ label: 'Employee', sort: 'employee', render: person });
    cols.push({ label: 'Flat', render: r => '<span style="white-space:nowrap">' + show(r.flat) + '</span>' + (r.tower ? '<div class="muted" style="font-size:12px">' + esc(r.tower) + '</div>' : '') },
      { label: 'Category', render: r => show(r.category) + (r.subcategory ? '<div class="muted" style="font-size:12px">' + esc(r.subcategory) + '</div>' : '') },
      { label: 'Description', render: r => '<div class="clip" title="' + esc(r.description) + '">' + show(r.description) + '</div>' },
      { label: 'Date', sort: 'date', key: 'requestDate' },
      { label: 'TAT', sort: 'tat', render: r => r.tatDays == null ? '<span class="muted">—</span>' : '<span style="white-space:nowrap" title="' + (r.statusCode === 3 ? 'Days from raised to solved' : 'Days open so far') + '">' + r.tatDays + ' d' + (r.statusCode === 3 ? '' : ' <span class="muted">open</span>') + '</span>' + (r.expectedDate && r.statusCode !== 3 ? '<div class="muted" style="font-size:12px">due ' + esc(r.expectedDate) + '</div>' : '') });
    if (operator) cols.push({ label: 'Priority', sort: 'priority', key: 'priority' });
    cols.push({ label: 'Engineer', render: r => show(r.engineer) + (r.engineerContact ? '<div class="muted" style="font-size:12px">' + esc(r.engineerContact) + '</div>' : '') },
      { label: 'Status', sort: 'status', render: statusCell }, { label: 'Actions', render: r => '<div class="row-actions">' + viewBtn(0, 'View') + ((operator || CFG.admin || CFG.helpdesk) && r.engineer ? '<button type="button" class="btn btn-ghost btn-sm" data-act="jobcard"><i class="fas fa-print"></i> Job card</button>' : '') + ((operator || CFG.admin || CFG.helpdesk) && (r.statusCode === 7 || r.statusCode === 9) ? '<button type="button" class="btn btn-primary btn-sm" data-act="manage"><i class="fas fa-pen"></i> Manage</button>' : '') + '</div>' });
    return cols;
  }

  async function complaintRegister(operator) {
    const tabs = operator
      ? [{ label: 'Pending', params: { status: '7' } }, { label: 'Engineer assigned', params: { status: '9' } }, { label: 'Solved', params: { status: '3' } }, { label: 'All', params: {} }]
      : [{ label: 'All complaints', params: {} }, { label: 'Pending', params: { status: '7' } }, { label: 'Engineer assigned', params: { status: '9' } }, { label: 'Open (pending + assigned)', params: { status: '7,9' } }, { label: 'Solved', params: { status: '3' } }];
    let category = '';
    const table = DataTable({
      mount: app, endpoint: 'api/complaints', tabs, initialTab: initialTab(tabs), useQuery: true,
      searchPlaceholder: 'Complaint ID, employee, flat, engineer…', emptyTitle: 'No complaints in this view',
      extraParams: () => ({ category }), columns: complaintColumns(operator),
      rowClick: r => openComplaint(r.id, () => table.reload()), onAction: (a, r) => a === 'jobcard' ? openJobCard(r.id) : openComplaint(r.id, () => table.reload(), { manage: a === 'manage' })
    });
    table.root.classList.add('toolbar-stack');
    try {
      // Category tabs (Electrical, Plumbing, Civil, …): one click lists only that service's complaints.
      const lk = await api('api/registers/lookups');
      const chips = document.createElement('div');
      chips.className = 'row-actions'; chips.style.cssText = 'display:flex;flex-wrap:wrap;gap:6px;max-width:100%'; chips.setAttribute('role', 'group'); chips.setAttribute('aria-label', 'Service category');
      [{ id: '', name: 'All categories' }].concat(lk.assetCategories).forEach(cat => {
        const b = document.createElement('button');
        b.type = 'button'; b.dataset.cat = cat.id; b.textContent = cat.name; b.className = 'btn btn-sm ' + (cat.id === '' ? 'btn-primary' : 'btn-ghost');
        b.addEventListener('click', () => { category = String(cat.id); chips.querySelectorAll('button').forEach(x => { x.className = 'btn btn-sm ' + (x === b ? 'btn-primary' : 'btn-ghost'); }); table.refresh(); });
        chips.appendChild(b);
      });
      table.actions.appendChild(chips);   // right side of the toolbar, next to the search box
    } catch (e) { /* category tabs are optional */ }
    if (!operator && CFG.employee) actions.appendChild(button('New complaint', 'fa-plus', 'btn-primary', () => newComplaint(() => table.refresh())));
    if (CFG.open) openComplaint(CFG.open, () => table.reload());
  }

  async function newComplaint(done) {
    let d;
    try { d = await api('api/complaints/form'); } catch (e) { toast(e.message, true); return; }
    const p = d.profile;
    if (!p || !p.flatId) { toast('An active accommodation allotment is required before you can raise a complaint.', true); return; }
    const body = '<form id="cmpForm" novalidate>' + fields([
      { type: 'section', label: 'Your allotted accommodation' },
      { name: 'x1', label: 'Accommodation', value: p.accommodation, readonly: true }, { name: 'x2', label: 'Sub accommodation', value: p.subAccommodation, readonly: true },
      { name: 'x3', label: 'Tower / block', value: p.tower, readonly: true }, { name: 'x4', label: 'Floor', value: p.floor, readonly: true },
      { name: 'x5', label: 'Room / flat', value: p.flatName, readonly: true },
      { type: 'section', label: 'Complaint' },
      { name: 'categoryId', label: 'Service category', type: 'select', required: true, options: d.categories.map(c => ({ value: c.id, label: c.name })) },
      { name: 'subcategoryId', label: 'Service subcategory', type: 'select', required: true, options: [] },
      { name: 'priority', label: 'Priority level', type: 'select', options: d.priorities.map(c => ({ value: c.id, label: c.name })) },
      { name: 'remarks', label: 'Describe the problem', type: 'textarea', required: true, max: 255, full: true, placeholder: 'e.g. Water leakage from kitchen tap point' }
    ]) + '<p class="form-error" data-err></p></form>';
    const m = modal({ title: 'New complaint', subtitle: 'Raised for your currently allotted quarter.', body,
      buttons: [{ label: 'Cancel', close: true }, { label: 'Submit complaint', cls: 'btn-primary', icon: 'fa-paper-plane', type: 'submit', form: 'cmpForm' }] });
    const form = m.body.querySelector('form');
    const sub = form.elements.subcategoryId; sub.disabled = true;
    form.elements.categoryId.addEventListener('change', () => {
      const list = d.subcategories.filter(s => String(s.categoryId) === form.elements.categoryId.value);
      sub.innerHTML = '<option value="">Select…</option>' + list.map(s => '<option value="' + s.id + '">' + esc(s.name) + '</option>').join('');
      sub.disabled = !list.length;
    });
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const f = formData(form);
          const r = await api('api/complaints', { method: 'POST', data: { action: 'submit', categoryId: f.categoryId, subcategoryId: f.subcategoryId, priority: f.priority || '', remarks: f.remarks } });
          toast('Complaint ' + r.requestCode + ' submitted'); m.close(); if (done) done();
        } catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  // =====================================================================
  // Dashboard
  // =====================================================================
  const QUEUES = {
    all: [['Accommodation pending', 'accommodation', '1,2'], ['Final approved', 'accommodation', '5'], ['Shifting pending', 'shift', '1,2'], ['Complaints pending', 'complaints', '7'], ['Engineer assigned', 'complaints', '9'], ['Recently solved', 'complaints', '3']],
    team: [['Accommodation · awaiting my review', 'accommodation', '1'], ['Shifting · awaiting my review', 'shift', '1'], ['Approved by me', 'accommodation', '2'], ['Team complaints', 'complaints', '7,9']],
    category: [['Pending', 'complaints', '7'], ['Engineer assigned', 'complaints', '9'], ['Solved', 'complaints', '3']],
    mine: [['My accommodation requests', 'accommodation', ''], ['My complaints', 'complaints', ''], ['My shifting requests', 'shift', '']]
  };
  const ENDPOINT = { accommodation: 'api/accommodation-requests', shift: 'api/shifting-requests', complaints: 'api/complaints' };
  const QUEUE_COLS = {
    accommodation: [{ label: 'S.No.', render: sno }, { label: 'Request ID', render: reqId }, { label: 'Employee', render: person }, { label: 'Request date', key: 'requestDate' }, { label: 'Flat', render: r => '<span style="white-space:nowrap">' + show(r.flat) + '</span>' }, { label: 'Status', render: statusCell }],
    shift: [{ label: 'S.No.', render: sno }, { label: 'Request ID', render: reqId }, { label: 'Employee', render: person }, { label: 'Current quarter', key: 'currentQuarter' }, { label: 'Request date', key: 'requestDate' }, { label: 'Status', render: statusCell }],
    complaints: [{ label: 'S.No.', render: sno }, { label: 'Complaint ID', render: reqId }, { label: 'Employee', render: person }, { label: 'Flat', render: r => '<span style="white-space:nowrap">' + show(r.flat) + '</span>' }, { label: 'Category', key: 'category' }, { label: 'Engineer', key: 'engineer' }, { label: 'Status', render: statusCell }]
  };

  /** Brand colour of a KPI card, chosen by what the card counts so every role's dashboard uses the same set. */
  function kpiColour(k) {
    const l = String(k.label || '');
    // Same mapping as the status badges: Rejected = Burgundy, Approved/Solved = Spring Green, In progress = Twilight Blue,
    // Pending/Open/Awaiting = Dark Peach; counts that are not a status use Moss (people) or Saffron.
    if (/Rejected/i.test(l)) return 'burgundy';
    if (/Solved|Approved/i.test(l)) return 'spring';
    // Brand Playbook pairings: Saffron + Burgundy, Spring Green + Grey, Saffron + Grey are approved; Spring Green + Moss and Saffron + Dark Peach are to be avoided.
    if (/Engineer Assigned/i.test(l)) return 'saffron';   // owner asked for no blue on the dashboard cards
    if (/Pending|Open|Awaiting/i.test(l)) return 'red';   // plain card; red once clicked
    if (/Users|Members/i.test(l)) return 'grey';
    if (/Engineers/i.test(l)) return 'moss';   // different from Engineer Assigned (Saffron)
    return 'saffron';
  }

  async function dashboardPage(view) {
    app.innerHTML = '<div class="stats-grid">' + '<div class="stat-card skeleton"></div>'.repeat(5) + '</div>';
    let d;
    try { d = await api('api/dashboard', { params: { view } }); } catch (e) { app.innerHTML = failBox(e.message); return; }
    actions.innerHTML = '';
    if (d.views.length > 1) {
      const labels = { all: 'Super Admin', category: 'Helpdesk', team: 'HOD', mine: 'My requests' };
      const sel = document.createElement('select');
      sel.className = 'input'; sel.setAttribute('aria-label', 'Dashboard view');
      sel.innerHTML = d.views.map(v => '<option value="' + v + '"' + (v === d.view ? ' selected' : '') + '>' + labels[v] + ' view</option>').join('');
      sel.addEventListener('change', () => dashboardPage(sel.value));
      actions.appendChild(sel);
    }
    actions.appendChild(button('Refresh', 'fa-rotate-right', 'btn-ghost', () => dashboardPage(d.view)));
    let html = '';
    html += '<div class="stats-grid">' + d.kpis.map(k => '<a class="stat-card kpi-soft card-' + kpiColour(k) + '" href="' + link(k.page, k.status ? '&status=' + k.status : '') + '" title="' + esc(k.hint) + '"><i class="fas ' + k.icon + ' card-icon" aria-hidden="true"></i><div class="card-num">' + Number(k.value).toLocaleString('en-IN') + '</div><div class="card-label">' + esc(k.label) + '</div><div class="card-hint">' + esc(k.hint) + '</div></a>').join('') + '</div>';
    if (d.view === 'team' && (d.kpis[0].value + d.kpis[1].value) > 0) html += '<div class="callout callout-warn"><i class="fas fa-hourglass-half"></i><div><b>' + (d.kpis[0].value + d.kpis[1].value) + ' request(s) are waiting for your HOD decision.</b> Open a request below to approve or reject it.</div></div>';
    if (d.view === 'mine') {
      const a = d.allotment;
      html += '<div class="callout callout-info"><i class="fas fa-house"></i><div>' + (a ? 'Your current allotment: <b>' + esc(a.flat || '—') + '</b>' + (a.tower ? ', ' + esc(a.tower) : '') + (a.subAccommodation ? ' (' + esc(a.subAccommodation) + ')' : '') + (a.bookingDate ? ' · booked ' + esc(a.bookingDate) : '') : 'No active accommodation allotment is recorded for you.') + '</div></div>';
    }
    html += (d.view === 'all' ? '<div><div id="queuePanel"></div>' : '<div class="grid-2"><div id="queuePanel"></div><div>')
      + (d.view === 'all' ? '' : '<section class="panel"><div class="panel-head"><div><h2>Request status overview</h2><p>' + esc({ all: 'All records', team: 'Your team', category: 'Your helpdesk categories', mine: 'Your requests' }[d.view]) + ', grouped by verified status</p></div></div><div class="panel-body">'
      + d.breakdown.map(b => { const total = b.items.reduce((s, i) => s + Number(i.value), 0); return '<div class="module-group"><h3><a href="' + link(b.page) + '">' + esc(b.module) + '</a><span class="muted">' + total.toLocaleString('en-IN') + '</span></h3><div class="queue-bars">' + (b.items.length ? b.items.map(i => '<div><div class="queue-bar-head"><span>' + esc(P.statusLabel(i.label, i.statusCode)) + '</span><b>' + Number(i.value).toLocaleString('en-IN') + '</b></div><div class="bar ' + P.tone(i.statusCode) + '"><span style="width:' + (total ? Math.max(2, i.value / total * 100) : 0) + '%"></span></div></div>').join('') : '<p class="muted">No records.</p>') + '</div></div>'; }).join('')
      + '</div></section>')
      + (d.view === 'all' ? '</div>' : '</div></div>');
    app.innerHTML = html;
    queuePanel(document.getElementById('queuePanel'), d.view);
  }

  function queuePanel(host, view) {
    const queues = QUEUES[view];
    host.innerHTML = '<section class="panel" style="margin-bottom:0"><div class="panel-head"><div><h2>Request queues</h2><p>Open any row to see the full request</p></div></div><div class="tabs" role="tablist">'
      + queues.map((q, i) => '<button type="button" class="tab" role="tab" data-q="' + i + '">' + esc(q[0]) + '</button>').join('') + '</div><div data-mount></div></section>';
    const mount = host.querySelector('[data-mount]');
    function show(i) {
      host.querySelectorAll('[data-q]').forEach(b => { b.classList.toggle('active', Number(b.dataset.q) === i); b.setAttribute('aria-selected', Number(b.dataset.q) === i); });
      mount.innerHTML = '';
      const [, page, status] = queues[i];
      const t = DataTable({
        mount, endpoint: ENDPOINT[page], extraParams: () => ({ status, view }),
        columns: QUEUE_COLS[page].concat(REVIEW_EP[page] && (CFG.admin || CFG.hod) && (view === 'all' || view === 'team') ? [{ label: 'Action', render: r => rowActions(r, true) }] : []),
        searchPlaceholder: 'Search this queue…', emptyTitle: 'Nothing in this queue',
        rowClick: r => OPENERS[page](r.id, () => dashboardPage(view)),
        // After a review action the whole dashboard is reloaded so the KPI counts match the new status.
        onAction: (a, r, el) => { if (a === 'review') applyReview(page, r, el.value, el, () => dashboardPage(view)); else if (a === 'edit') openEditRequest(page, r, () => dashboardPage(view)); }
      });
      t.root.style.boxShadow = 'none'; t.root.style.marginBottom = '0';
      const viewSel = t.root.querySelector('[data-view]'); viewSel.remove();
      const all = document.createElement('a'); all.href = link(page, status ? '&status=' + status : ''); all.className = 'btn btn-ghost btn-sm'; all.textContent = 'Open register';
      t.actions.appendChild(all);
    }
    host.querySelectorAll('[data-q]').forEach(b => b.addEventListener('click', () => show(Number(b.dataset.q))));
    show(0);
  }

  // =====================================================================
  // Directory & master data
  // =====================================================================
  function usersPage() {
    let role = '';
    const table = DataTable({
      mount: app, endpoint: 'api/users', useQuery: true, searchPlaceholder: 'Employee code, name, email, department…', emptyTitle: 'No employees found',
      columns: [{ label: 'S.No.', render: sno }, { label: 'Employee code', sort: 'code', key: 'employeeCode' }, { label: 'Name', sort: 'name', key: 'name' }, { label: 'Email', key: 'email' },
        { label: 'Department', sort: 'department', key: 'department' }, { label: 'Designation', sort: 'designation', key: 'designation' },
        { label: 'Status', render: r => r.userStatus === 1 ? '<span class="badge-status tone-vacant">Deactivated</span>' : '<span class="badge-status tone-approved">Active</span>' },
        { label: 'Roles', render: r => (r.roles || '').split(',').filter(Boolean).map(x => '<span class="chip">' + esc(x.replace('ROLE_', '').replace('_', ' ')) + '</span>').join('') || '<span class="muted">None</span>' },
        { label: 'Actions', render: () => '<div class="row-actions">' + viewBtn(0, CFG.admin ? 'Manage' : 'View')
          + (CFG.admin ? '<button type="button" class="btn btn-ghost btn-sm" data-act="edit"><i class="fas fa-pen"></i> Edit</button>' : '') + '</div>' }],
      rowClick: r => openUser(r.id, () => table.reload()),
      onAction: (a, r) => a === 'edit' ? openEditUser(r.id, () => table.reload()) : openUser(r.id, () => table.reload()),
      extraParams: () => ({ role })
    });
    if (CFG.admin) {
      const sel = document.createElement('select'); sel.className = 'input'; sel.setAttribute('aria-label', 'Role filter');
      sel.innerHTML = '<option value="">All roles</option><option value="USER_ADMIN">Super Admin</option><option value="HOD_APPROVER">HOD Approver</option><option value="HELPDESK">Helpdesk</option><option value="USER">Employee (ROLE_USER)</option>';
      sel.addEventListener('change', () => { role = sel.value; table.refresh(); });
      table.filters.appendChild(sel);
      const q = () => (table.root.querySelector('[data-search]') || {}).value || '';
      const dl = (path, extra) => CFG.ctx + '/api/user-admin/' + path + (extra || '');
      const bar = document.createElement('span'); bar.className = 'row-actions'; bar.style.marginLeft = '8px';
      bar.appendChild(button('Add New', 'fa-user-plus', 'btn-primary btn-sm', () => openAddUser(() => table.reload())));
      bar.appendChild(button('Upload CSV', 'fa-upload', 'btn-ghost btn-sm', () => openImport(() => table.reload())));
      const a1 = document.createElement('a'); a1.className = 'btn btn-ghost btn-sm'; a1.innerHTML = '<i class="fas fa-file-arrow-down"></i> Template'; a1.href = dl('template'); a1.setAttribute('data-dl', 'template'); bar.appendChild(a1);
      const a2 = document.createElement('a'); a2.className = 'btn btn-ghost btn-sm'; a2.innerHTML = '<i class="fas fa-download"></i> Download CSV'; a2.setAttribute('data-dl', 'export'); a2.href = dl('export');
      a2.addEventListener('click', () => { a2.href = dl('export', '?role=' + encodeURIComponent(role) + '&q=' + encodeURIComponent(q())); }); bar.appendChild(a2);
      bar.appendChild(button('Reports', 'fa-clipboard-check', 'btn-ghost btn-sm', () => openUserReports()));
      table.actions.appendChild(bar);
    }
  }

  const ROLE_LABELS = { USER: 'Employee (ROLE_USER)', USER_ADMIN: 'Super Admin (ROLE_SUPERADMIN)', HOD_APPROVER: 'HOD Approver (ROLE_HOD_APPROVER)', HELPDESK: 'Helpdesk (ROLE_HELPDESK)' };
  const ROLE_DB = { USER: 'ROLE_USER', USER_ADMIN: 'ROLE_SUPERADMIN', HOD_APPROVER: 'ROLE_HOD_APPROVER', HELPDESK: 'ROLE_HELPDESK' };

  function profileHtml(u) {
    const a = u.allotment;
    return section('Employee', 'fa-user', [['Employee code', u.employeeCode], ['Name', u.name], ['Email', u.email], ['Department', u.department], ['Designation', u.designation],
        ['Date of joining', u.dateOfJoining], ['Gender', u.gender], ['Marital status', u.maritalStatus], ['Mobile', u.mobile], ['Extension', u.extension],
        ['HOD', u.hodName], ['HOD email', u.hodEmail], ['Portal status', u.userStatus === 1 ? 'Deactivated' : 'Active']])
      + section('Current allotment', 'fa-key', a ? [['Flat', a.flat], ['Tower', a.tower], ['Floor', a.floor], ['Sub accommodation', a.subAccommodation], ['Booking date', a.bookingDate]] : [['Allotment', 'No active allotment is recorded.']])
      + section('Requests on record', 'fa-list-check', [['Accommodation requests', u.requestCounts.accommodation], ['Complaints', u.requestCounts.complaints], ['Shifting requests', u.requestCounts.shifting]])
      + section('Portal roles', 'fa-shield-halved', [['Assigned roles', null, { wide: true, html: (u.roles || '').split(',').filter(Boolean).map(x => '<span class="chip">' + esc(x) + '</span>').join('') || '<span class="muted">No portal role</span>' }]]);
  }

  // ---- Manage User: Add New, full edit, CSV (download / template / upload with preview), read-only reports --------------
  let lookupCache = null;
  async function userLookups() { if (!lookupCache) lookupCache = await api('api/user-admin/lookups'); return lookupCache; }
  const opts = list => list.map(x => ({ value: x, label: x }));
  const ROLE_NAMES = { USER: 'Employee', HOD_APPROVER: 'HOD Approver', HELPDESK: 'Helpdesk' };

  /** The one place a temporary password is shown. It is not stored anywhere readable, so the admin must copy it now. */
  function showCredentials(list, title, onClose) {
    const rows = list.map(c => '<tr><td>' + esc(c.employeeCode) + '</td><td>' + esc(c.loginId) + '</td><td><code>' + esc(c.tempPassword) + '</code></td></tr>').join('');
    const m = modal({ title: title || 'Temporary password', subtitle: 'Shown once. Give it to the employee; it cannot be viewed again.',
      body: '<div class="callout callout-warn"><i class="fas fa-triangle-exclamation"></i><div>Copy or download these now. Employees sign in with their <b>employee code</b> and this password.</div></div>'
        + '<div class="table-wrap"><table class="data-table"><thead><tr><th>Employee code</th><th>Login id</th><th>Temporary password</th></tr></thead><tbody>' + rows + '</tbody></table></div>',
      onClose,
      buttons: [{ label: 'Download CSV', icon: 'fa-download', onClick: () => {
        const csv = 'employee_code,login_id,temporary_password\r\n' + list.map(c => [c.employeeCode, c.loginId, c.tempPassword].map(x => '"' + String(x).replace(/"/g, '""') + '"').join(',')).join('\r\n') + '\r\n';
        const a = document.createElement('a'); a.href = URL.createObjectURL(new Blob(['﻿' + csv], { type: 'text/csv' })); a.download = 'temporary-passwords.csv'; a.click(); setTimeout(() => URL.revokeObjectURL(a.href), 1000);
      } }, { label: 'Done', cls: 'btn-primary', close: true }] });
    return m;
  }

  function userFields(l, u, isNew) {
    u = u || {};
    const list = [];
    if (isNew) list.push({ name: 'employeeCode', label: 'Employee code', required: true, max: 30, pattern: '[A-Za-z0-9._\\-]{2,30}', hint: 'Cannot be changed later.' });
    else list.push({ name: 'x1', label: 'Employee code', value: u.employee_code, readonly: true, hint: 'Cannot be changed.' });
    list.push(
      { name: 'firstName', label: 'First name', required: true, max: 100, value: u.first_name },
      { name: 'lastName', label: 'Last name', required: isNew, max: 100, value: u.last_name },
      { name: 'email', label: 'Email', type: 'email', max: 255, value: u.email, hint: isNew ? 'Becomes the login id when given; otherwise the employee code is the login id.' : 'Leave empty if the employee has none.' },
      { name: 'mobile', label: 'Mobile', required: isNew, max: 20, pattern: '[0-9+\\- ]{6,20}', value: u.mobile, hint: 'Digits, +, - and spaces.' },
      { name: 'phone', label: 'Phone', max: 20, pattern: '[0-9+\\- ]{6,20}', value: u.phone },
      { name: 'extension', label: 'Extension no.', max: 10, value: u.ext_no },
      { name: 'designation', label: 'Designation', type: 'select', required: true, value: u.designation, options: opts(withCurrent(l.designations, u.designation)) },
      { name: 'department', label: 'Department', type: 'select', required: true, value: u.department, options: opts(withCurrent(l.departments, u.department)) },
      { name: 'dateOfJoining', label: 'Date of joining', type: 'date', required: isNew, value: isoDate(u.date_of_joining) },
      { name: 'dateOfGrade', label: 'Date of grade', type: 'date', value: isoDate(u.date_of_grade) },
      { name: 'gender', label: 'Gender', type: 'select', value: u.gender, options: opts(withCurrent(l.genders, u.gender)) },
      { name: 'maritalStatus', label: 'Marital status', type: 'select', value: u.marital_status, options: opts(withCurrent(l.maritalStatuses, u.marital_status)) },
      { name: 'hodLoginId', label: 'HOD e-mail / login id', required: isNew, max: 255, value: u.hod_login_id, hint: 'Must be the login id of an active employee.' });
    if (!isNew) {
      const named = rows => rows.map(x => ({ value: String(x.id), label: x.name }));
      list.push({ name: 'x2', label: 'HOD name', value: u.hod_name, readonly: true, hint: 'Filled in from the HOD login id.' },
        { name: 'companyName', label: 'Company', max: 255, value: companyLabel(l, u.company_id), hint: 'Pick from the list or type any company name.' },
        { name: 'locationId', label: 'Location', type: 'select', value: String(u.location_id || ''), options: named(l.locations || []) });
    }
    return list;
  }
  /** Company box = one text input with the master list as suggestions: choose JSPL or type any name. A stored id shows its name; a stored text shows as typed. */
  const companyLabel = (l, id) => { const s = String(id || ''); const hit = /^\d+$/.test(s) ? (l.companies || []).find(x => String(x.id) === s) : null; return hit ? hit.name : (/^\d+$/.test(s) ? '' : s); };
  const attachCompanyList = (form, l) => {
    const dl = document.createElement('datalist'); dl.id = 'companyList';
    dl.innerHTML = (l.companies || []).map(x => '<option value="' + esc(x.name) + '"></option>').join('');
    form.appendChild(dl); form.elements.companyName.setAttribute('list', 'companyList');
  };
  const withCurrent = (list, cur) => (cur && !list.includes(cur)) ? list.concat([cur]) : list;
  const isoDate = v => { const s = String(v || ''); if (/^\d{4}-\d{2}-\d{2}/.test(s)) return s.slice(0, 10); const m = s.match(/^(\d{2})-(\d{2})-(\d{4})$/); return m ? m[3] + '-' + m[2] + '-' + m[1] : ''; };

  /** Add New employee: the fields of the original "User Registration Form" (two columns), password typed twice or generated, optional photo. */
  async function openAddUser(onChange) {
    let l;
    try { l = await userLookups(); } catch (e) { toast(e.message, true); return; }
    const named = rows => (rows || []).map(x => ({ value: String(x.id), label: x.name }));
    const jspl = (l.companies || []).find(x => /jspl/i.test(x.name));
    const list = [
      { name: 'firstName', label: 'First Name', required: true, max: 100 }, { name: 'lastName', label: 'Last Name', required: true, max: 100 },
      { name: 'email', label: 'E-mail ID', type: 'email', max: 255, hint: 'Becomes the login id when given; otherwise the employee code is the login id.' },
      { name: 'employeeCode', label: 'Employee Code', required: true, max: 30, pattern: '[A-Za-z0-9._\\-]{2,30}', hint: 'Note: this employee code is used as the Login ID when no e-mail is given. It cannot be changed later.' },
      { name: 'password', label: 'Password', type: 'password', max: 72, autocomplete: 'new-password', hint: 'At least 8 characters. Leave both password boxes empty to generate a temporary password.' },
      { name: 'repeatPassword', label: 'Repeat Password', type: 'password', max: 72, autocomplete: 'new-password' },
      { name: 'gender', label: 'Gender', type: 'select', options: opts(l.genders) }, { name: 'maritalStatus', label: 'Marital Status', type: 'select', options: opts(l.maritalStatuses) },
      { name: 'mobile', label: 'Employee Mobile No.', required: true, max: 20, pattern: '[0-9+\\- ]{6,20}', hint: 'Digits, +, - and spaces.' },
      { name: 'phone', label: 'Phone No.', max: 20, pattern: '[0-9+\\- ]{6,20}' }, { name: 'extension', label: 'Ext No.', max: 10 },
      { name: 'hodName', label: 'HOD Name', readonly: true, placeholder: 'Filled in from the HOD E-mail ID' },
      { name: 'hodLoginId', label: 'HOD E-mail ID', required: true, max: 255, hint: 'The login id of an active employee (their e-mail, or employee code).' },
      { name: 'companyName', label: 'Company', required: true, max: 255, value: jspl ? jspl.name : '', hint: 'Pick from the list or type any company name (for people from outside).' },
      { name: 'locationId', label: 'Location', type: 'select', required: true, options: named(l.locations) },
      { name: 'designation', label: 'Designation', type: 'select', required: true, options: opts(l.designations) },
      { name: 'department', label: 'Department', type: 'select', required: true, options: opts(l.departments) },
      { name: 'dateOfJoining', label: 'Date of joining', type: 'date', required: true }, { name: 'dateOfGrade', label: 'Date of Grade (w.e.f)', type: 'date', required: true },
      { name: 'role', label: 'Role', type: 'select', required: true, value: 'USER', options: (l.addRoles || []).map(r => ({ value: r.value, label: r.label })) },
      { name: 'photo', label: 'Profile picture', type: 'file', hint: 'Optional. JPG or PNG, up to 2 MB.' }
    ];
    const m = modal({ title: 'User Registration Form', subtitle: '* Mandatory fields.',
      body: '<form id="addUserForm" novalidate>' + fields(list) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Close', close: true }, { label: 'Submit', cls: 'btn-primary', icon: 'fa-user-plus', type: 'submit', form: 'addUserForm' }] });
    m.el.classList.add('modal-wide');
    const form = m.body.querySelector('form'), err = form.querySelector('[data-err]');
    form.elements.photo.accept = 'image/png,image/jpeg';
    attachCompanyList(form, l);
    form.elements.hodLoginId.addEventListener('blur', async () => {   // HOD Name is read from the HOD's own record
      const v = form.elements.hodLoginId.value.trim(); form.elements.hodName.value = '';
      if (!v) return;
      try { const h = await api('api/user-admin/hod', { params: { login: v } }); form.elements.hodName.value = h.name || ''; if (h.loginId) form.elements.hodLoginId.value = h.loginId; }
      catch (e) { form.elements.hodName.value = ''; err.textContent = e.message; }
    });
    form.addEventListener('submit', async e => {
      e.preventDefault(); err.textContent = '';
      if (!form.checkValidity()) { form.reportValidity(); return; }
      const f = form.elements, file = f.photo.files && f.photo.files[0];
      if (f.password.value !== f.repeatPassword.value) { err.textContent = 'Password and Repeat Password do not match.'; return; }
      if (f.password.value && f.password.value.length < 8) { err.textContent = 'The password must be at least 8 characters.'; return; }
      if (file && (!/^image\/(png|jpeg)$/.test(file.type) || file.size > 2 * 1024 * 1024)) { err.textContent = 'The photo must be a JPG or PNG of 2 MB or less.'; return; }
      const fd = new FormData(form); fd.delete('hodName'); fd.append('action', 'add'); if (!file) fd.delete('photo');
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const r = await api('api/user-admin', { method: 'POST', form: fd });
          m.close(); toast('Employee ' + r.employeeCode + ' added' + (r.passwordSet ? ' with the password you set' : '')); if (onChange) onChange();
          if (r.photoNote) toast(r.photoNote, true);
          if (r.tempPassword) showCredentials([r], 'Employee ' + r.employeeCode + ' added');
        } catch (e2) { err.textContent = e2.message; }
      });
    });
  }
  /** Super Admin: set a new password for one employee (typed twice, or leave empty to generate a temporary one shown once). */
  function openResetPassword(u) {
    const m = modal({ title: 'Reset password: ' + u.employee_code, size: 'sm', subtitle: 'The old password stops working at once.',
      body: '<form id="resetPwForm" novalidate>' + fields([
        { name: 'password', label: 'New password', type: 'password', max: 72, autocomplete: 'new-password', hint: 'At least 8 characters. Leave both boxes empty to generate a temporary password.' },
        { name: 'repeatPassword', label: 'Repeat new password', type: 'password', max: 72, autocomplete: 'new-password' }]) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Reset password', cls: 'btn-primary', icon: 'fa-key', type: 'submit', form: 'resetPwForm' }] });
    const f = m.body.querySelector('form');
    f.addEventListener('submit', async e => {
      e.preventDefault();
      if (f.password.value !== f.repeatPassword.value) { f.querySelector('[data-err]').textContent = 'Password and Repeat Password do not match.'; return; }
      if (f.password.value && f.password.value.length < 8) { f.querySelector('[data-err]').textContent = 'The password must be at least 8 characters.'; return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const r = await api('api/user-admin', { method: 'POST', data: { action: 'reset-password', id: u.id, password: f.password.value, repeatPassword: f.repeatPassword.value } });
          m.close();
          if (r.tempPassword) showCredentials([r], 'New password for ' + r.employeeCode); else toast('Password changed for ' + r.employeeCode);
        } catch (err) { f.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  /** Super Admin: every profile field except employee code / login id / password; status and roles included. */
  async function openEditUser(id, onChange) {
    let u, l;
    try { [u, l] = await Promise.all([api('api/users/edit-data', { params: { id } }), userLookups()]); } catch (e) { toast(e.message, true); return; }
    const have = (u.roles || '').split(',');
    const m = modal({ title: 'Edit employee ' + u.employee_code, subtitle: 'Employee code and login id cannot be changed here. Use Reset password to set a new password.',
      body: '<form id="editUserForm" novalidate>' + fields(userFields(l, u, false).concat([
        { name: 'userStatus', label: 'Status', type: 'select', required: true, value: String(u.user_status), options: [{ value: '0', label: 'Active' }, { value: '1', label: 'Deactivated' }], hint: 'A deactivated employee cannot sign in.' }
      ])) + '<div class="field full"><label>Portal roles <span class="req">*</span></label><div>'
        + Object.keys(ROLE_LABELS).map(k => '<label style="display:inline-flex;gap:6px;align-items:center;margin:4px 16px 4px 0;font-weight:500"><input type="checkbox" data-role="' + k + '"' + (have.includes(ROLE_DB[k]) ? ' checked' : '') + '> ' + esc(ROLE_LABELS[k]) + '</label>').join('')
        + '</div></div><p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Reset password', cls: 'btn-ghost', icon: 'fa-key', onClick: () => openResetPassword(u) }, { label: 'Save changes', cls: 'btn-primary', icon: 'fa-floppy-disk', type: 'submit', form: 'editUserForm' }] });
    const form = m.body.querySelector('form');
    form.elements.userStatus.querySelector('option[value=""]').remove();
    attachCompanyList(form, l);
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try {
          const d = formData(form); delete d.x1; delete d.x2;
          d.roles = Array.from(form.querySelectorAll('[data-role]')).filter(cb => cb.checked).map(cb => cb.dataset.role).join(',');
          await api('api/users', { method: 'POST', data: Object.assign({ action: 'edit', id: u.id }, d) });
          toast('Employee ' + u.employee_code + ' updated'); m.close(); if (onChange) onChange();
        } catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  /** CSV upload: choose file -> preview (nothing is saved) -> confirm (same file is sent again and re-checked). */
  function openImport(onChange) {
    const m = modal({ title: 'Upload employees (CSV)', subtitle: 'Existing employees are matched by employee code. Passwords are never read from the file.',
      body: '<div class="callout callout-info"><i class="fas fa-circle-info"></i><div>Use the template. Blank cells on an existing employee are left unchanged. New employees get a generated temporary password. Rows with errors are skipped.</div></div>'
        + '<div class="field"><label for="csvFile">CSV file</label><input class="input" type="file" id="csvFile" accept=".csv,text/csv"></div><div id="csvOut"></div>',
      buttons: [{ label: 'Close', close: true }] });
    const input = m.body.querySelector('#csvFile'), out = m.body.querySelector('#csvOut');
    const send = action => { const fd = new FormData(); fd.append('action', action); fd.append('file', input.files[0]); return api('api/user-admin', { method: 'POST', form: fd }); };
    const confirmBtn = button('Confirm and apply', 'fa-check', 'btn-primary', () => busy(confirmBtn, async () => {
      try {
        const r = await send('csv-confirm');
        out.innerHTML = '<div class="callout callout-success"><i class="fas fa-circle-check"></i><div>Applied: ' + r.counts.add + ' added, ' + r.counts.update + ' updated, ' + r.counts.unchanged + ' unchanged, ' + r.counts.reject + ' skipped.</div></div>';
        confirmBtn.hidden = true; input.value = ''; if (onChange) onChange();
        if (r.credentials.length) showCredentials(r.credentials, r.credentials.length + ' employees added');
      } catch (err) { out.innerHTML = failBox(err.message); }
    }));
    confirmBtn.hidden = true; m.foot.prepend(confirmBtn);
    input.addEventListener('change', async () => {
      confirmBtn.hidden = true; out.innerHTML = '';
      if (!input.files.length) return;
      try {
        const r = await send('csv-preview');
        const c = r.counts;
        out.innerHTML = '<p><b>Preview — nothing has been saved yet.</b> ' + r.total + ' rows: <span class="chip">' + c.add + ' to add</span> <span class="chip">' + c.update + ' to update</span> <span class="chip">' + c.unchanged + ' unchanged</span> <span class="chip">' + c.reject + ' rejected</span></p>'
          + '<div class="table-wrap" style="max-height:320px;overflow:auto"><table class="data-table"><thead><tr><th>Row</th><th>Employee code</th><th>Result</th><th>Detail</th></tr></thead><tbody>'
          + r.rows.map(x => '<tr><td>' + x.line + '</td><td>' + esc(x.employeeCode) + '</td><td>' + esc(x.action) + '</td><td>' + esc(x.message) + '</td></tr>').join('') + '</tbody></table></div>';
        confirmBtn.hidden = (c.add + c.update) === 0;
      } catch (err) { out.innerHTML = failBox(err.message); }
    });
  }

  /** Read-only reports: duplicate employee codes and the email-fill preview. Nothing here changes data. */
  async function openUserReports() {
    const m = modal({ title: 'Data reports (read-only)', subtitle: 'Nothing on these tabs changes any data.', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading…</div>', buttons: [{ label: 'Close', close: true }] });
    try {
      const [d, e] = await Promise.all([api('api/user-admin/duplicates'), api('api/user-admin/email-preview')]);
      const tbl = (head, rows) => '<div class="table-wrap" style="max-height:260px;overflow:auto"><table class="data-table"><thead><tr>' + head.map(h => '<th>' + h + '</th>').join('') + '</tr></thead><tbody>' + rows + '</tbody></table></div>';
      const sample = list => tbl(['Employee code', 'Login id', 'Current email', 'Would become'], list.map(x => '<tr><td>' + esc(x.employeeCode) + '</td><td>' + esc(x.loginId) + '</td><td>' + esc(x.currentEmail == null ? '(empty)' : x.currentEmail) + '</td><td>' + esc(x.proposedEmail) + '</td></tr>').join(''));
      m.body.innerHTML = '<h3>Email fill preview</h3><p>' + e.totalUsers.toLocaleString() + ' users: <b>' + e.noUsableEmail.toLocaleString() + '</b> have no usable email (' + e.emailNull.toLocaleString() + ' empty, ' + e.emailPlaceholder.toLocaleString() + ' placeholder values). '
        + e.wouldFill.toLocaleString() + ' have a login id that is an email (' + e.nullWithLoginEmail.toLocaleString() + ' empty + ' + e.placeholderWithLoginEmail.toLocaleString() + ' placeholder); ' + e.stillMissingAfterFill.toLocaleString() + ' would still have none.</p>'
        + '<h4>Sample: empty email (20)</h4>' + sample(e.sampleNull) + '<h4>Sample: placeholder email (20)</h4>' + sample(e.samplePlaceholder)
        + '<h3 style="margin-top:20px">Duplicate employee codes</h3><p>' + d.duplicateCodes + ' codes appear on more than one record (' + d.withMoreThanOneActiveRecord + ' with more than one active record). Report only — no record is changed. '
        + '<a href="' + CFG.ctx + '/api/user-admin/duplicates?format=csv">Download CSV</a></p>'
        + tbl(['Employee code', 'Records', 'Active', 'User ids', 'Names'], d.rows.slice(0, 50).map(x => '<tr><td>' + esc(x.employeeCode) + '</td><td>' + x.records + '</td><td>' + x.activeRecords + '</td><td>' + esc(x.ids) + '</td><td>' + esc(x.names) + '</td></tr>').join(''))
        + (d.rows.length > 50 ? '<p class="muted">First 50 shown; the CSV has all ' + d.rows.length + '.</p>' : '');
    } catch (err) { m.body.innerHTML = failBox(err.message); }
  }

  async function openUser(id, onChange) {
    const m = modal({ title: 'Employee', subtitle: 'Loading…', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading…</div>' });
    try {
      const u = await api('api/users/detail', { params: { id } });
      m.el.querySelector('.modal-head h2').textContent = u.name || u.employeeCode;
      m.el.querySelector('.modal-head p').textContent = u.employeeCode + (u.designation ? ' · ' + u.designation : '');
      let html = profileHtml(u);
      if (u.canManage) {
        const roles = (u.roles || '').split(',');
        html += '<div class="action-panel"><h3>Administration</h3><div class="form-grid">'
          + '<div class="field"><label for="emEdit">Email address</label><input class="input" type="email" id="emEdit" maxlength="255" value="' + esc(u.email || '') + '"></div>'
          + '<div class="field"><label>&nbsp;</label><button type="button" class="btn btn-primary" id="emSave"><i class="fas fa-floppy-disk"></i> Save email</button></div>'
          + '<div class="field full"><label>Portal roles</label><div>' + Object.keys(ROLE_LABELS).map(k => '<label style="display:inline-flex;gap:6px;align-items:center;margin:4px 16px 4px 0;font-weight:500"><input type="checkbox" data-role="' + k + '"' + (roles.includes(ROLE_DB[k]) ? ' checked' : '') + '> ' + esc(ROLE_LABELS[k]) + '</label>').join('') + '</div><span class="hint">Changes apply immediately; the employee\'s access is re-checked on every request.</span></div></div></div>';
      }
      m.body.innerHTML = html;
      if (u.canManage) {
        m.foot.prepend(button('Edit employee', 'fa-pen', 'btn-ghost', () => { m.close(); openEditUser(u.id, onChange); }));
        m.body.querySelector('#emSave').addEventListener('click', e => busy(e.currentTarget, async () => {
          try { await api('api/users', { method: 'POST', data: { action: 'update-email', id: u.id, email: m.body.querySelector('#emEdit').value } }); toast('Email updated for ' + u.employeeCode); if (onChange) onChange(); }
          catch (err) { toast(err.message, true); }
        }));
        m.body.querySelectorAll('[data-role]').forEach(cb => cb.addEventListener('change', async () => {
          const assign = cb.checked;
          if (!(await confirmAction((assign ? 'Assign ' : 'Revoke ') + ROLE_LABELS[cb.dataset.role] + (assign ? ' to ' : ' from ') + u.employeeCode + '?', assign ? 'Assign role' : 'Revoke role', !assign))) { cb.checked = !assign; return; }
          try { await api('api/users', { method: 'POST', data: { action: assign ? 'assign-role' : 'revoke-role', id: u.id, role: cb.dataset.role } }); toast('Role ' + (assign ? 'assigned' : 'revoked')); if (onChange) onChange(); }
          catch (err) { cb.checked = !assign; toast(err.message, true); }
        }));
      }
    } catch (e) { m.body.innerHTML = failBox(e.message); }
  }

  async function profilePage() {
    try {
      const u = await api('api/users/me');
      const initial = esc((u.name || u.employeeCode || 'U').charAt(0).toUpperCase());
      app.innerHTML = '<section class="panel"><div class="profile-hero"><div class="avatar" id="meAvatar">' + initial + '</div><div style="flex:1"><h2>' + show(u.name) + '</h2><div class="muted">' + esc(u.employeeCode) + (u.designation ? ' · ' + esc(u.designation) : '') + (u.department ? ' · ' + esc(u.department) : '') + '</div></div>'
        + '<div class="row-actions" style="flex-wrap:wrap">' + (CFG.admin
          ? '<button type="button" class="btn btn-primary" id="editAll"><i class="fas fa-pen"></i> Edit my profile</button><button type="button" class="btn btn-ghost" id="editMe"><i class="fas fa-camera"></i> Photo, mobile, email</button>'
          : '<button type="button" class="btn btn-primary" id="editMe"><i class="fas fa-pen"></i> Edit my profile</button>') + '</div></div></section><section class="panel"><div class="panel-body">' + profileHtml(u) + '</div></section>'
        + '<div class="callout callout-info"><i class="fas fa-circle-info"></i><div>' + (CFG.admin ? 'As Super Admin you can edit all your details; you cannot deactivate yourself or remove your own Super Admin role.' : 'You can change your photo, mobile and email. Name, designation and employee code are changed by a Super Admin in Manage User.') + '</div></div>';
      let hasPhoto = false;   // ask first, so a user without a photo does not trigger a 404 request
      try { const h = await api('api/home'); hasPhoto = !!(h && h.profile && h.profile.hasPhoto); } catch (e) { /* no photo shown */ }
      if (hasPhoto) app.querySelector('#meAvatar').innerHTML = '<img alt="" src="' + CFG.ctx + '/api/profile/photo?v=' + Date.now() + '" style="width:100%;height:100%;border-radius:50%;object-fit:cover" onerror="this.replaceWith(document.createTextNode(\'' + initial + '\'))">';
      app.querySelector('#editMe').addEventListener('click', () => openEditMyProfile(u, () => { paintSidebarAvatar(); profilePage(); }));
      const all = app.querySelector('#editAll'); if (all) all.addEventListener('click', () => openEditUser(u.id, profilePage));
    } catch (e) { app.innerHTML = failBox(e.message); }
  }

  /** News Updates ticker at the top of every Super Admin / Helpdesk page (latest notices, scrolling; "View all" opens Colony news). */
  async function paintNewsTicker() {
    const host = document.getElementById('newsTicker'); if (!host) return;
    let items = [];
    try { items = (await api('api/news', { params: { pageSize: 5 } })).rows || []; } catch (e) { /* the ticker then says there are no notices */ }
    const news = items.length ? items.map(n => '<span>' + esc(n.title) + (n.postedDate ? ' (' + esc(n.postedDate) + ')' : '') + '</span>').join('') : '<span>No active notices.</span>';
    // The line runs without a gap: the notices are written twice and the strip slides by exactly one copy; the speed follows the text length.
    const chars = items.length ? items.reduce((s, n) => s + String(n.title || '').length + 14, 0) : 20, secs = Math.max(18, Math.round(chars * 0.22));
    host.innerHTML = '<div class="news-ticker"><span class="news-label"><i class="fas fa-bullhorn"></i> News Updates</span><div class="ticker-track"><span class="ticker-inner" style="animation-duration:' + secs + 's"><span class="ticker-set">' + news + '</span><span class="ticker-set" aria-hidden="true">' + news + '</span></span></div><a href="' + link('news') + '" style="font-size:12px;white-space:nowrap">View all</a></div>';
  }
  /** Shows the signed-in user's photo in the sidebar avatar (instead of the initial) when a photo exists. */
  async function paintSidebarAvatar() {
    const av = document.querySelector('.sidebar-profile .avatar'); if (!av) return;
    try {
      const h = await api('api/home');
      if (h && h.profile && h.profile.hasPhoto) { const img = new Image(); img.alt = ''; img.src = CFG.ctx + '/api/profile/photo?v=' + Date.now(); img.onload = () => { av.textContent = ''; av.appendChild(img); }; }
    } catch (e) { /* keep the initial */ }
  }

  /** Any signed-in user: change own photo, mobile and email (same endpoint as the employee "Edit profile"). */
  function openEditMyProfile(u, done) {
    const m = modal({ title: 'Edit my profile', subtitle: 'Photo, mobile and email. Name and designation are changed by a Super Admin.', size: 'sm',
      body: '<form id="meForm" novalidate>' + fields([
        { name: 'mobile', label: 'Mobile', max: 20, pattern: '[0-9+\\- ]{6,20}', value: u.mobile, full: true, hint: 'Digits, +, - and spaces.' },
        { name: 'email', label: 'Email', type: 'email', max: 255, value: u.email, full: true },
        { name: 'photo', label: 'Photo', type: 'file', full: true, hint: 'JPG or PNG, up to 2 MB. Leave empty to keep the current photo.' }
      ]) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Save changes', cls: 'btn-primary', icon: 'fa-floppy-disk', type: 'submit', form: 'meForm' }] });
    const form = m.body.querySelector('form'); form.elements.photo.accept = 'image/png,image/jpeg';
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      const file = form.elements.photo.files && form.elements.photo.files[0];
      if (file && (!/^image\/(png|jpeg)$/.test(file.type) || file.size > 2 * 1024 * 1024)) { form.querySelector('[data-err]').textContent = 'The photo must be a JPG or PNG of 2 MB or less.'; return; }
      const fd = new FormData(); fd.append('mobile', form.elements.mobile.value.trim()); fd.append('email', form.elements.email.value.trim()); if (file) fd.append('photo', file);
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try { await api('api/profile', { method: 'POST', form: fd }); toast('Profile updated'); m.close(); if (done) done(); }
        catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  /** Client-side table for the small engineer list (API caps at 100 active records). */
  async function engineersPage() {
    let rows = [], canManage = false, page = 1, q = '';
    const size = 10;
    app.innerHTML = '';
    const s = panel('<div class="toolbar"><div class="toolbar-left"><span class="muted" data-note></span></div><div class="toolbar-right"><label class="search-box"><i class="fas fa-magnifying-glass"></i><input class="input" type="search" placeholder="Search engineers…" data-search></label></div></div>'
      + '<div class="table-wrap"><table class="data-table stack"><thead><tr><th>S.No.</th><th>Name</th><th>Department</th><th>Designation</th><th>Location</th><th>Email</th><th>Contact</th><th>Company</th><th data-actcol hidden>Actions</th></tr></thead><tbody></tbody></table></div>'
      + '<div class="pager"><span data-count></span><div class="pager-controls"><button class="icon-btn" data-prev aria-label="Previous page"><i class="fas fa-chevron-left"></i></button><span class="page-num" data-pn></span><button class="icon-btn" data-next aria-label="Next page"><i class="fas fa-chevron-right"></i></button></div></div>');
    app.appendChild(s);
    const tbody = s.querySelector('tbody');
    const filtered = () => rows.filter(r => !q || Object.values(r).some(v => String(v || '').toLowerCase().includes(q)));
    function render() {
      const list = filtered(), pages = Math.max(1, Math.ceil(list.length / size)); page = Math.min(page, pages);
      const view = list.slice((page - 1) * size, page * size);
      tbody.innerHTML = view.length ? view.map((r, i) => '<tr><td data-label="S.No.">' + ((page - 1) * size + i + 1) + '</td><td data-label="Name"><b>' + show(r.name) + '</b></td><td data-label="Department">' + show(r.department) + '</td><td data-label="Designation">' + show(r.designation) + '</td><td data-label="Location">' + show(r.location) + '</td><td data-label="Email">' + show(r.email) + '</td><td data-label="Contact">' + show(r.contact) + '</td><td data-label="Company">' + show(r.company) + '</td>'
        + (canManage ? '<td data-label="Actions"><div class="row-actions"><button class="btn btn-ghost btn-sm" data-edit="' + esc(r.engineerId) + '"><i class="fas fa-pen"></i> Edit</button><button class="btn btn-danger btn-sm" data-off="' + esc(r.engineerId) + '"><i class="fas fa-user-slash"></i> Deactivate</button></div></td>' : '') + '</tr>').join('')
        : '<tr><td colspan="9"><div class="empty-state"><i class="fas fa-inbox"></i><strong>No engineers match</strong></div></td></tr>';
      s.querySelector('[data-count]').textContent = list.length + ' engineer' + (list.length === 1 ? '' : 's');
      s.querySelector('[data-pn]').textContent = 'Page ' + page + ' of ' + pages;
      s.querySelector('[data-prev]').disabled = page <= 1; s.querySelector('[data-next]').disabled = page >= pages;
      tbody.querySelectorAll('[data-edit]').forEach(b => b.onclick = () => form(rows.find(r => String(r.engineerId) === b.dataset.edit)));
      tbody.querySelectorAll('[data-off]').forEach(b => b.onclick = async () => {
        const r = rows.find(x => String(x.engineerId) === b.dataset.off);
        if (!(await confirmAction('Deactivate ' + r.name + '? The record is hidden but not deleted; existing complaint history keeps the engineer.', 'Deactivate', true))) return;
        try { await api('api/engineers', { method: 'POST', data: { action: 'deactivate', id: r.engineerId } }); toast(r.name + ' deactivated'); load(); } catch (e) { toast(e.message, true); }
      });
    }
    function form(r) {
      const m = modal({ title: r ? 'Edit engineer' : 'Add engineer', size: 'sm', body: '<form id="engForm" novalidate>' + fields([
        { name: 'name', label: 'Name', required: true, max: 255, value: r && r.name, full: true }, { name: 'department', label: 'Department', max: 255, value: r && r.department },
        { name: 'designation', label: 'Designation', max: 255, value: r && r.designation }, { name: 'location', label: 'Location', max: 255, value: r && r.location },
        { name: 'company', label: 'Company', max: 255, value: r && r.company }, { name: 'email', label: 'Email', type: 'email', max: 255, value: r && r.email },
        { name: 'contact', label: 'Contact', max: 45, value: r && r.contact }]) + '<p class="form-error" data-err></p></form>',
        buttons: [{ label: 'Cancel', close: true }, { label: r ? 'Save changes' : 'Add engineer', cls: 'btn-primary', type: 'submit', form: 'engForm', icon: 'fa-floppy-disk' }] });
      const f = m.body.querySelector('form');
      f.addEventListener('submit', async e => {
        e.preventDefault(); if (!f.checkValidity()) { f.reportValidity(); return; }
        await busy(m.foot.querySelector('[type=submit]'), async () => {
          try { const data = formData(f); data.action = r ? 'edit' : 'add'; if (r) data.id = r.engineerId; await api('api/engineers', { method: 'POST', data }); toast(r ? 'Engineer updated' : 'Engineer added'); m.close(); load(); }
          catch (err) { f.querySelector('[data-err]').textContent = err.message; }
        });
      });
    }
    async function load() {
      tbody.innerHTML = '<tr class="loading-row"><td colspan="9"><i class="fas fa-spinner fa-spin"></i> Loading engineers…</td></tr>';
      try {
        const d = await api('api/engineers'); rows = d.rows || []; canManage = d.canManage === true;
        s.querySelector('[data-actcol]').hidden = !canManage;
        s.querySelector('[data-note]').textContent = canManage ? 'Active engineers. Deactivated records stay in complaint history.' : 'Active engineers (read-only for your role).';
        if (canManage && !actions.children.length) {
          actions.appendChild(button('Add engineer', 'fa-plus', 'btn-primary', () => form(null)));
          actions.appendChild(exportLink('engineers'));
          if (CFG.admin) actions.appendChild(importBar('engineers', () => load()));
        }
        render();
      } catch (e) { tbody.innerHTML = '<tr><td colspan="9">' + failBox(e.message) + '</td></tr>'; }
    }
    s.querySelector('[data-search]').addEventListener('input', e => { q = e.target.value.trim().toLowerCase(); page = 1; render(); });
    s.querySelector('[data-prev]').onclick = () => { page--; render(); }; s.querySelector('[data-next]').onclick = () => { page++; render(); };
    load();
  }

  async function newsPage() {
    let page = 1;
    async function load() {
      app.innerHTML = '<section class="panel"><div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading notices…</div></section>';
      try {
        const d = await api('api/news', { params: { page, pageSize: 10 } });
        actions.innerHTML = '';
        if (d.canManage) actions.appendChild(button('Publish notice', 'fa-plus', 'btn-primary', () => edit(null)));
        app.innerHTML = '';
        if (!d.rows.length) { app.appendChild(panel('<div class="empty-state"><i class="fas fa-bullhorn"></i><strong>No active notices</strong>' + (d.canManage ? 'Publish a notice to show it on every dashboard.' : '') + '</div>')); return; }
        d.rows.forEach(n => {
          const s = panel('<div class="panel-head"><div><h2>' + esc(n.title) + '</h2><p>Posted ' + show(n.postedDate) + (n.publishDate ? ' · publish date ' + esc(n.publishDate) : '') + '</p></div>'
            + (d.canManage ? '<div class="row-actions"><button class="btn btn-ghost btn-sm" data-e><i class="fas fa-pen"></i> Edit</button><button class="btn btn-danger btn-sm" data-a><i class="fas fa-box-archive"></i> Archive</button></div>' : '') + '</div>'
            + '<div class="panel-body"><p class="detail-text" style="max-width:80ch">' + show(n.description) + '</p>' + (n.link ? '<p style="margin-top:10px"><a href="' + esc(n.link) + '" target="_blank" rel="noopener noreferrer"><i class="fas fa-link"></i> ' + esc(n.link) + '</a></p>' : '') + '</div>');
          if (d.canManage) {
            s.querySelector('[data-e]').onclick = () => edit(n);
            s.querySelector('[data-a]').onclick = async () => {
              if (!(await confirmAction('Archive "' + n.title + '"? It will no longer appear on dashboards.', 'Archive', true))) return;
              try { await api('api/news', { method: 'POST', data: { action: 'archive', id: n.id } }); toast('Notice archived'); load(); } catch (e) { toast(e.message, true); }
            };
          }
          app.appendChild(s);
        });
        const pages = Math.max(1, Math.ceil(d.total / 10));
        if (pages > 1) { const pg = panel('<div class="pager"><span>Page ' + page + ' of ' + pages + '</span><div class="pager-controls"><button class="icon-btn" data-p ' + (page <= 1 ? 'disabled' : '') + '><i class="fas fa-chevron-left"></i></button><button class="icon-btn" data-n ' + (page >= pages ? 'disabled' : '') + '><i class="fas fa-chevron-right"></i></button></div></div>'); pg.querySelector('[data-p]').onclick = () => { page--; load(); }; pg.querySelector('[data-n]').onclick = () => { page++; load(); }; app.appendChild(pg); }
      } catch (e) { app.innerHTML = failBox(e.message); }
    }
    function toIso(v) { const m = /^(\d{2})-(\d{2})-(\d{4})$/.exec(v || ''); return m ? m[3] + '-' + m[2] + '-' + m[1] : ''; }
    function edit(n) {
      const m = modal({ title: n ? 'Edit notice' : 'Publish notice', body: '<form id="newsForm" novalidate>' + fields([
        { name: 'title', label: 'Title', required: true, max: 255, value: n && n.title, full: true },
        { name: 'description', label: 'Notice text', type: 'textarea', required: true, max: 5000, value: n && n.description, full: true },
        { name: 'link', label: 'Link (optional)', type: 'url', max: 255, value: n && n.link, placeholder: 'https://' },
        { name: 'publishDate', label: 'Publish date (optional)', type: 'date', value: n ? toIso(n.publishDate) : '' }]) + '<p class="form-error" data-err></p></form>',
        buttons: [{ label: 'Cancel', close: true }, { label: n ? 'Save notice' : 'Publish notice', cls: 'btn-primary', type: 'submit', form: 'newsForm', icon: 'fa-bullhorn' }] });
      const f = m.body.querySelector('form');
      f.addEventListener('submit', async e => {
        e.preventDefault(); if (!f.checkValidity()) { f.reportValidity(); return; }
        await busy(m.foot.querySelector('[type=submit]'), async () => {
          try { const data = formData(f); data.action = n ? 'edit' : 'add'; if (n) data.id = n.id; await api('api/news', { method: 'POST', data }); toast(n ? 'Notice saved' : 'Notice published'); m.close(); load(); }
          catch (err) { f.querySelector('[data-err]').textContent = err.message; }
        });
      });
    }
    load();
  }

  /** Super Admin: add an asset (unique code, name, category; description and unit type optional). */
  function openAddAsset(categories, onChange) {
    const m = modal({ title: 'Add asset', size: 'sm', subtitle: 'The asset code must be new.',
      body: '<form id="addAssetForm" novalidate>' + fields([
        { name: 'code', label: 'Asset code', required: true, max: 60, pattern: '[A-Za-z0-9._\\- /]{1,60}', full: true },
        { name: 'name', label: 'Asset name', required: true, max: 255, full: true },
        { name: 'categoryId', label: 'Category', type: 'select', required: true, full: true, options: categories.map(c => ({ value: String(c.id), label: c.name })) },
        { name: 'description', label: 'Description', type: 'textarea', max: 255, full: true },
        { name: 'unitType', label: 'Unit type', max: 255, full: true }
      ]) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Add asset', cls: 'btn-primary', icon: 'fa-plus', type: 'submit', form: 'addAssetForm' }] });
    const form = m.body.querySelector('form');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try { const r = await api('api/registers/asset', { method: 'POST', data: Object.assign({ action: 'add' }, formData(form)) }); toast('Asset ' + r.code + ' added'); m.close(); if (onChange) onChange(); }
        catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }
  /** Super Admin: correct an asset's name, description and unit type. The asset code and the flat mappings are not touched. */
  function openEditAsset(a, onChange) {
    const m = modal({ title: 'Edit asset ' + (a.code || a.id), size: 'sm', subtitle: 'The asset code cannot be changed.',
      body: '<form id="editAssetForm" novalidate>' + fields([
        { name: 'name', label: 'Asset name', required: true, max: 255, value: a.name, full: true },
        { name: 'description', label: 'Description', type: 'textarea', max: 255, value: a.description, full: true },
        { name: 'unitType', label: 'Unit type', max: 255, value: a.unitType, full: true }
      ]) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Save changes', cls: 'btn-primary', icon: 'fa-floppy-disk', type: 'submit', form: 'editAssetForm' }] });
    const form = m.body.querySelector('form');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        try { await api('api/registers/asset', { method: 'POST', data: Object.assign({ id: a.id }, formData(form)) }); toast('Asset updated'); m.close(); if (onChange) onChange(); }
        catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  function assetsPage() {
    let category = '';
    const table = DataTable({
      mount: app, endpoint: 'api/registers/assets', searchPlaceholder: 'Asset name, code or description', emptyTitle: 'No assets found', extraParams: () => ({ category }),
      columns: [{ label: 'S.No.', render: sno }, { label: 'Asset code', sort: 'code', key: 'code' }, { label: 'Asset name', sort: 'name', key: 'name' }, { label: 'Category', key: 'category' },
        { label: 'Unit type', key: 'unitType' }, { label: 'Description', render: r => '<div class="clip" title="' + esc(r.description) + '">' + show(r.description) + '</div>' },
        { label: 'Installed in flats', render: r => show(r.flats) }, { label: 'Total quantity', render: r => show(r.installedQuantity) }]
        .concat(CFG.admin ? [{ label: 'Actions', render: () => '<button type="button" class="btn btn-ghost btn-sm" data-act="edit"><i class="fas fa-pen"></i> Edit</button>' }] : []),
      onAction: (a, r) => { if (a === 'edit') openEditAsset(r, () => table.reload()); }
    });
    api('api/registers/lookups').then(lk => {
      const sel = document.createElement('select'); sel.className = 'input'; sel.setAttribute('aria-label', 'Asset category');
      sel.innerHTML = '<option value="">All categories</option>' + lk.assetCategories.map(c => '<option value="' + c.id + '">' + esc(c.name) + '</option>').join('');
      sel.addEventListener('change', () => { category = sel.value; table.refresh(); }); table.filters.appendChild(sel);
      if (CFG.admin) table.actions.appendChild(importBar('assets', () => table.reload()));
      if (CFG.admin) table.actions.appendChild(button('Add asset', 'fa-plus', 'btn-primary btn-sm', () => openAddAsset(lk.assetCategories || [], () => table.reload())));
    }).catch(() => {});
  }

  function allotmentPage() {
    const tabs = [{ label: 'Currently allotted', params: { allocated: '1' } }, { label: 'Vacated', params: { allocated: '0' } }, { label: 'All allotments', params: {} }];
    const columns = [{ label: 'S.No.', render: sno }, { label: 'Allotment ID', render: r => '<span class="request-id">ALT' + esc(r.id) + '</span>' }, { label: 'Employee', sort: 'employee', render: person },
      { label: 'Department', key: 'department' }, { label: 'Flat', render: r => '<span style="white-space:nowrap">' + show(r.flat) + '</span>' }, { label: 'Tower', key: 'tower' }, { label: 'Floor', key: 'floor' }, { label: 'Sub accommodation', key: 'subAccommodation' },
      { label: 'Booking date', sort: 'date', key: 'bookingDate' }, { label: 'Vacant date', key: 'vacantDate' },
      { label: 'Allotment', render: r => r.allocated === 1 ? '<span class="badge-status tone-approved">Current</span>' : '<span class="badge-status tone-vacant">Vacated</span>' }];
    if (CFG.admin) columns.push({ label: 'Action', render: r => r.allocated === 1 ? '<button type="button" class="btn btn-ghost btn-sm" data-act="vacate"><i class="fas fa-door-open"></i> Vacate</button>' : '' });
    const table = DataTable({
      mount: app, endpoint: 'api/registers/allotments', tabs, searchPlaceholder: 'Employee, flat or tower', emptyTitle: 'No allotment records',
      emptyText: 'Allotment records appear here once a quarter is booked.', columns,
      onAction: (act, r) => { if (act === 'vacate') openVacate(r, () => table.reload()); }
    });
    // Upload CSV / Template / Download CSV live here (moved from Complaints and Maintenance).
    table.actions.appendChild(allotCsvBar(() => table.reload(),
      () => { const act = table.root.querySelector('[data-tab].active'), pr = act ? (tabs[Number(act.dataset.tab)].params || {}) : {}; return pr.allocated === '1' ? 'current' : pr.allocated === '0' ? 'vacated' : ''; },
      () => (table.root.querySelector('[data-search]') || {}).value || ''));
  }

  /**
   * Super Admin "Allotment" screen (original accommodation.jsp): Accommodation Type → Sub Accom → Tower → Floor on the
   * left, the flats of the chosen floor on the right with Allot (vacant) / Vacate (occupied). Book and Vacate reuse
   * /api/allotments (the same server rules as everywhere else).
   */
  function allotScreenPage() {
    app.innerHTML = '<div class="stats-grid allot-summary" id="allotSummary" aria-live="polite"></div>'
      + '<section class="panel allot-waiting"><div class="panel-head"><div><h2>Approved requests waiting for allotment</h2><p id="waitHint">Loading…</p></div>'
      + '<label class="search-box"><i class="fas fa-magnifying-glass"></i><span class="sr-only">Search</span><input class="input" id="waitSearch" type="search" maxlength="60" placeholder="Employee code, name or REQ number"></label><button type="button" class="btn btn-success" id="directAllot"><i class="fas fa-key"></i> Direct allotment</button><span id="waitCsv"></span></div>'
      + '<div class="table-wrap"><table class="data-table stack"><thead><tr><th>S.No.</th><th>Request</th><th>Employee</th><th>Type</th><th>Quarter wanted</th><th>Request date</th><th>Approved by</th><th>Action</th></tr></thead>'
      + '<tbody id="waitRows"><tr><td colspan="8" class="muted">Loading…</td></tr></tbody></table></div></section>'
      + '<div id="vacatePanel" class="allot-vacate"></div>'
      ;

    // Full-width list: requests Final Approved by HAC that still wait for a flat. "Allot flat" opens the vacant-quarter picker for that person.
    let waiting = [], waitTimer = null;
    const waitRows = app.querySelector('#waitRows'), waitSearch = app.querySelector('#waitSearch'), waitHint = app.querySelector('#waitHint');
    async function loadWaiting() {
      try {
        const d = await api('api/allotments/candidates', { params: { q: waitSearch.value.trim() } });
        waiting = d.rows || [];
        waitHint.textContent = waiting.length ? waiting.length + (waiting.length === 1 ? ' person is' : ' people are') + ' approved by HAC and waiting for a flat. Click "Allot flat" to give a quarter.' : 'Nobody is waiting for a flat.';
        waitRows.innerHTML = waiting.length ? waiting.map((w, i) => '<tr><td data-label="S.No.">' + (i + 1) + '</td><td data-label="Request"><span class="request-id">' + esc(w.requestCode) + '</span></td>'
          + '<td data-label="Employee"><b>' + show(w.employeeName) + '</b><div class="muted" style="font-size:12px">' + esc(w.employeeCode) + '</div></td>'
          + '<td data-label="Type">' + (w.type === 'shift' ? 'Shifting' : 'Accommodation') + '</td><td data-label="Quarter wanted">' + show(w.requestedType) + '</td><td data-label="Request date">' + show(w.requestDate) + '</td>'
          + '<td data-label="Approved by"><span class="badge-status tone-approved">HAC (Final Approved)</span></td>'
          + '<td data-label="Action"><button type="button" class="btn btn-success" data-allot-wait="' + i + '"><i class="fas fa-key"></i> Allot flat</button></td></tr>').join('')
          : '<tr><td colspan="8"><div class="empty-state"><i class="fas fa-check"></i><strong>Nothing waiting</strong>Requests appear here once the HAC gives Final Approval.</div></td></tr>';
      } catch (e) { waitRows.innerHTML = '<tr><td colspan="8">' + failBox(e.message) + '</td></tr>'; }
    }
    waitRows.addEventListener('click', e => {
      const b = e.target.closest('[data-allot-wait]'); if (!b) return;
      const w = waiting[Number(b.dataset.allotWait)];
      openAllot(w.type, w, null, () => { vacTable.reload(); refreshAll(); });
    });
    waitSearch.addEventListener('input', () => { clearTimeout(waitTimer); waitTimer = setTimeout(loadWaiting, 300); });
    app.querySelector('#directAllot').addEventListener('click', () => openAllot('accommodation', { direct: true }, null, () => { vacTable.reload(); refreshAll(); }));
    app.querySelector('#waitCsv').appendChild(allotCsvBar(() => { vacTable.reload(); refreshAll(); }, () => 'current', () => ''));   // Upload CSV / Template / Download CSV (same as Accommodation Allotment)

    // Quarters allotted now, with Vacate (Temporary / Permanent) right here, so Accommodation Allotment is only needed for history.
    const refreshAll = () => { loadWaiting(); loadSummary(); };
    const vacTable = DataTable({
      mount: app.querySelector('#vacatePanel'), endpoint: 'api/registers/allotments', title: 'Allotted quarters: vacate', subtitle: 'Currently allotted quarters. Use Vacate (Temporary or Permanent) here; Accommodation Allotment keeps the history.',
      extraParams: () => ({ allocated: '1' }), searchPlaceholder: 'Employee, flat or tower', emptyTitle: 'No quarter is allotted', emptyText: 'Allotted quarters appear here.',
      columns: [{ label: 'S.No.', render: sno }, { label: 'Employee', sort: 'employee', render: person }, { label: 'Flat', render: r => '<b style="white-space:nowrap">' + show(r.flat) + '</b>' }, { label: 'Tower', key: 'tower' }, { label: 'Floor', key: 'floor' },
        { label: 'Sub accommodation', key: 'subAccommodation' }, { label: 'Booking date', sort: 'date', key: 'bookingDate' },
        { label: 'Action', render: () => '<button type="button" class="btn btn-danger btn-sm" data-act="vacate"><i class="fas fa-door-open"></i> Vacate</button>' }],
      onAction: (act, r) => { if (act === 'vacate') openVacate(r, () => { vacTable.reload(); refreshAll(); }); }
    });

    // Total / Vacant (remaining) / Vacated (moved out) for the whole colony; refreshed after every allot or vacate.
    async function loadSummary() {
      const box = app.querySelector('#allotSummary');
      try {
        const s = await api('api/allotments/summary'), card = (kind, cls, icon, label, value, hint, tip) => '<button type="button" class="stat-card card-' + cls + '" data-list="' + kind + '" title="' + esc((tip || '') + ' Click to see the list.') + '"><i class="fas ' + icon + ' card-icon" aria-hidden="true"></i><div class="card-num">' + Number(value).toLocaleString('en-IN') + '</div><div class="card-label">' + esc(label) + '</div><div class="card-hint">' + esc(hint) + ' · view list</div></button>';
        box.innerHTML = card('total', 'grey', 'fa-building', 'Total flats', s.total, s.occupied.toLocaleString('en-IN') + ' occupied', 'All quarters (flats) in the colony.')
          + card('vacant', 'spring', 'fa-door-open', 'Vacant (remaining)', s.vacant, 'Empty quarters', 'Quarters (flats) that are empty now: no allotment in force.')
          + card('closed', 'twilight', 'fa-clock-rotate-left', 'Allotment closed (history)', s.vacated, 'Past allotment records', 'Allotment records closed in the past (history); one quarter can have several. This is not a count of quarters.');
      } catch (e) { box.innerHTML = failBox(e.message); }
    }

    // The three summary boxes open their full list: all flats, vacant flats, or closed allotment history.
    app.querySelector('#allotSummary').addEventListener('click', e => { const b = e.target.closest('[data-list]'); if (b) openAllotList(b.dataset.list); });
    function openAllotList(kind) {
      const titles = { total: 'All flats', vacant: 'Vacant flats (remaining)', closed: 'Allotment closed (history)' };
      const m = modal({ title: titles[kind], subtitle: kind === 'closed' ? 'Past allotment records.' : 'Click a flat to see its details and occupant.', body: '', buttons: [{ label: 'Close', cls: 'btn-ghost', close: true }] });
      m.el.classList.add('modal-wide');
      const dlUrl = { total: 'api/registers/flats-export', vacant: 'api/registers/flats-export?free=1', closed: 'api/allotments/export?view=vacated' }[kind];
      const dl = document.createElement('a'); dl.className = 'btn btn-primary'; dl.setAttribute('data-dl-list', kind); dl.href = CFG.ctx + '/' + dlUrl; dl.innerHTML = '<i class="fas fa-download"></i> Download CSV';
      m.foot.prepend(dl);
      if (kind === 'closed') {
        DataTable({ mount: m.body, endpoint: 'api/registers/allotments', extraParams: () => ({ allocated: '0' }), searchPlaceholder: 'Employee, flat or tower', emptyTitle: 'No closed allotments',
          columns: [{ label: 'S.No.', render: sno }, { label: 'Employee', sort: 'employee', render: person }, { label: 'Flat', render: r => show(r.flat) }, { label: 'Tower', key: 'tower' }, { label: 'Floor', key: 'floor' },
            { label: 'Booking date', sort: 'date', key: 'bookingDate' }, { label: 'Vacant date', key: 'vacantDate' }] });
      } else {
        DataTable({ mount: m.body, endpoint: 'api/registers/flats', defaultSort: 'name', defaultDir: 'asc', extraParams: () => (kind === 'vacant' ? { free: '1' } : {}), searchPlaceholder: 'Flat, tower, occupant…', emptyTitle: 'No flats found',
          columns: [{ label: 'S.No.', render: sno }, { label: 'Flat', sort: 'name', render: r => '<b>' + show(r.flat) + '</b>' }, { label: 'Sub accommodation', key: 'subAccommodation' }, { label: 'Tower', sort: 'tower', key: 'tower' }, { label: 'Floor', key: 'floor' },
            { label: 'Occupancy', render: r => r.booked === 1 ? '<span class="badge-status tone-approved">Booked</span>' : '<span class="badge-status tone-vacant">Vacant</span>' },
            { label: 'Current occupant', render: r => r.occupants && r.occupants.includes('; ') ? esc(r.occupants) : r.occupantCode ? show(r.occupantName) + '<div class="muted" style="font-size:12px">' + esc(r.occupantCode) + '</div>' : show(null) }],
          rowClick: r => openFlat(r.id) });
      }
    }

    loadSummary();
    loadWaiting();
  }

  /**
   * Shown right after a quarter is allotted: lists the employee's OTHER quarters that are still allotted (for example the old quarter of a
   * shifting request) with a Vacate button each (Temporary / Permanent + date), so no trip to Accommodation Allotment is needed.
   */
  async function offerVacate(employeeCode, employeeName, newFlat, onChange, flatId) {
    let rows = [], summary = '';
    if (flatId) {
      try {
        const f = await api('api/registers/flat', { params: { id: flatId } });
        summary = section('Allotment', 'fa-key', [['Flat no.', f.flat], ['Allotment date', f.bookingDate], ['Allotted person', (f.occupantName || employeeName || '') + ' (' + (f.occupantCode || employeeCode) + ')'], ['Tower / floor', [f.tower, f.floor].filter(Boolean).join(' · ')]])
          + '<section class="detail-section"><h3><i class="fas fa-boxes-stacked"></i>Assets in this flat</h3>' + (f.assets.length ? '<div class="flat-tags">' + f.assets.map(a => '<span class="flat-tag">' + esc(a.asset || a.code) + (Number(a.quantity) > 1 ? ' × ' + esc(a.quantity) : '') + '</span>').join('') + '</div>' : '<p class="muted">No assets are mapped to this flat.</p>') + '</section>';
      } catch (e) { /* the allotment is already saved; the summary is optional */ }
    }
    try {
      const d = await api('api/registers/allotments', { params: { allocated: '1', q: employeeCode, pageSize: 20 } });
      rows = (d.rows || []).filter(r => String(r.employeeCode) === String(employeeCode) && r.flat !== newFlat);
    } catch (e) { /* shown as "nothing to vacate" */ }
    const m = modal({ title: 'Quarter allotted. Vacate a quarter?', subtitle: (employeeName || employeeCode) + ' · new quarter ' + (newFlat || ''), size: summary ? undefined : 'sm',
      body: summary + (rows.length ? '<p class="muted" style="margin-bottom:10px">Other quarters still allotted to this employee. Choose Vacate to release one as Temporary or Permanent.</p><ul class="pick-list" id="ovList">'
          + rows.map((r, i) => '<li><div class="pick-item" style="display:flex;gap:12px;align-items:center;justify-content:space-between"><span><b>' + show(r.flat) + '</b><div class="muted" style="font-size:12px">' + [r.floor, r.tower, r.subAccommodation].filter(Boolean).map(esc).join(', ') + (r.bookingDate ? ' · since ' + esc(r.bookingDate) : '') + '</div></span>'
          + '<button type="button" class="btn btn-danger btn-sm" data-ov="' + i + '"><i class="fas fa-door-open"></i> Vacate</button></div></li>').join('') + '</ul>'
        : '<p class="muted">No other quarter is allotted to this employee, so there is nothing to vacate. The new allotment is shown in Accommodation Allotment.</p>'),
      buttons: [{ label: 'Close', cls: 'btn-ghost', close: true }] });
    m.body.addEventListener('click', e => {
      const b = e.target.closest('[data-ov]'); if (!b) return;
      openVacate(rows[Number(b.dataset.ov)], () => { m.close(); if (onChange) onChange(); });
    });
  }

  /** Super Admin: release an allotment (original vacantFlat): Temporary → request status 10, Permanent → 11. */
  function openVacate(r, onChange) {
    const m = modal({
      title: 'Vacate quarter · ALT' + r.id, subtitle: (r.employeeName || r.employeeCode) + ' · ' + [r.flat, r.floor, r.tower, r.subAccommodation].filter(Boolean).join(', '), size: 'sm',
      body: '<div class="form-grid"><div class="field full"><label for="vcType">Vacate type <span class="req">*</span></label><select class="input" id="vcType"><option value="">Select…</option><option value="10">Temporary — request becomes "Vacant"</option><option value="11">Permanent — request becomes "Permanent Vacant"</option></select></div>'
        + '<div class="field full"><label for="vcDate">Vacate date <span class="req">*</span></label><input class="input" id="vcDate" maxlength="10" value="' + todayDmy() + '"><span class="hint">dd/mm/yyyy</span></div></div>'
        + '<p class="muted" style="margin-top:8px">The allotment is closed with this date and the flat is released for booking.</p>',
      buttons: [{ label: 'Cancel', cls: 'btn-ghost', close: true }]
    });
    m.foot.append(button('Vacate quarter', 'fa-door-open', 'btn-danger', async e => {
      const btn = e.currentTarget, status = m.body.querySelector('#vcType').value, date = m.body.querySelector('#vcDate').value.trim();
      if (!status) { toast('Choose Temporary or Permanent.', true); return; }
      if (!/^\d{2}\/\d{2}\/\d{4}$/.test(date)) { toast('Enter the vacate date as dd/mm/yyyy.', true); return; }
      if (!(await confirmAction('Vacate ' + (r.flat || 'this quarter') + ' for ' + (r.employeeName || r.employeeCode) + ' on ' + date + '?', 'Vacate', true))) return;
      busy(btn, async () => {
        try {
          const res = await api('api/allotments', { method: 'POST', data: { action: 'vacate', allotmentId: r.id, status, vacantDate: date } });
          toast((res.requestCode || 'Quarter') + ' is now ' + res.status + (res.flatReleased ? '; flat released' : '; flat kept booked (another current allotment exists)'));
          m.close(); if (onChange) onChange();
        } catch (err) { toast(err.message, true); }
      });
    }));
  }

  /** Manage Accommodation: one row per quarter; a click opens it in place with photo, occupant, area, year, assets and actions. Data: api/registers/flats (list) and api/registers/flat (one quarter). */
  function flatsPage() {
    const st = { page: 1, size: 10, q: '', booked: '', sub: '' };
    let total = 0, openId = null, seq = 0, timer;
    app.insertAdjacentHTML('beforeend', '<div class="callout callout-info"><i class="fas fa-building"></i><div id="flatSummary">Loading inventory summary…</div></div>'
      + '<section class="panel flat-panel"><div class="toolbar"><div class="toolbar-left"><div class="flat-pills" role="group" aria-label="Occupancy">'
      + [['', 'All quarters'], ['1', 'Occupied'], ['0', 'Vacant']].map((p, i) => '<button type="button" class="flat-pill' + (i === 0 ? ' active' : '') + '" data-booked="' + p[0] + '" aria-pressed="' + (i === 0) + '">' + p[1] + '</button>').join('')
      + '</div><span data-sub></span></div><div class="toolbar-right"><label class="search-box"><i class="fas fa-magnifying-glass"></i><span class="sr-only">Search</span><input class="input" type="search" data-q placeholder="Flat, tower, occupant…" maxlength="80"></label></div></div>'
      + '<div class="flat-head" aria-hidden="true"><div>Flat</div><div>Area (sq.ft.)</div><div>Year</div><div>Status</div><div>Allocated to</div><div></div></div><div id="flatRows" class="flat-rows"></div>'
      + '<div class="flat-foot"><span data-count></span><span><button type="button" class="btn btn-ghost btn-sm" data-prev>Previous</button> <button type="button" class="btn btn-ghost btn-sm" data-next>Next</button></span></div></section>');
    const root = app.querySelector('.flat-panel'), rowsEl = root.querySelector('#flatRows');
    if (CFG.admin) { const tb = root.querySelector('.toolbar-right'); tb.prepend(importBar('accommodation', () => load())); tb.prepend(importBar('structure', () => load())); }
    const rowHtml = r => '<div class="flat-card ' + (r.booked === 1 ? 'is-occupied' : 'is-vacant') + (openId === String(r.id) ? ' open' : '') + '" data-id="' + r.id + '">'
      + '<button type="button" class="flat-row" aria-expanded="' + (openId === String(r.id)) + '"><span class="flat-id"><span class="flat-ic"><i class="fas ' + (r.booked === 1 ? 'fa-house-chimney' : 'fa-key') + '"></i></span><span><b>' + show(r.flat) + '</b><small>' + esc([r.tower, r.floor].filter(Boolean).join(' · ')) + '</small></span></span>'
      + '<span>' + (r.builtUpArea ? esc(r.builtUpArea) + ' <small>sq.ft.</small>' : show(null)) + '</span><span>' + show(r.yearOfConstruction) + '</span>'
      + '<span>' + (r.booked === 1 ? '<span class="badge-status tone-approved">Occupied</span>' : '<span class="badge-status tone-vacant">Vacant</span>') + '</span>'
      + '<span>' + (r.occupants && r.occupants.includes('; ') ? esc(r.occupants) : r.occupantCode ? '<b>' + esc(r.occupantCode) + '</b> ' + esc(r.occupantName || '') : '<span class="muted">—</span>') + '</span><i class="fas fa-chevron-down flat-chev" aria-hidden="true"></i></button>'
      + '<div class="flat-detail"' + (openId === String(r.id) ? '' : ' hidden') + '></div></div>';

    async function fillDetail(card) {
      const box = card.querySelector('.flat-detail'), id = card.dataset.id; box.hidden = false;
      box.innerHTML = '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i> Loading…</div>';
      try {
        const f = await api('api/registers/flat', { params: { id } });
        if (openId !== id) return;
        const cur = (f.history || []).find(h => h.allocated === 1);
        const meta = [['Flat no.', f.flat], ['Allotment date', f.bookingDate], ['Allotted person', f.occupantName], ['Employee ID', f.occupantCode], ['Area', f.builtUpArea ? f.builtUpArea + ' sq.ft.' : null], ['Year', f.yearOfConstruction], ['Rent (₹)', f.rent], ['Open complaints', f.openComplaints]];
        box.innerHTML = '<div class="flat-body"><div class="flat-photo">' + (f.hasPhoto ? '<img alt="Photo of ' + esc(f.flat) + '" src="' + esc(P.url('api/registers/flat-photo?id=' + f.id)) + '">' : '<i class="fas fa-camera" aria-hidden="true"></i><span>No photo yet</span>') + '</div>'
          + '<div class="flat-info"><div class="flat-meta">' + meta.map(m => '<div><div class="lb">' + esc(m[0]) + '</div><div class="vl">' + show(m[1]) + '</div></div>').join('') + '</div>'
          + '<div class="flat-assets-h"><i class="fas fa-boxes-stacked" aria-hidden="true"></i> Assets <span class="count">' + f.assets.length + '</span></div>'
          + '<div class="flat-tags">' + (f.assets.length ? f.assets.map(a => '<span class="flat-tag" title="' + esc([a.category, a.code].filter(Boolean).join(' · ')) + '">' + esc(a.asset || a.code) + (Number(a.quantity) > 1 ? ' × ' + esc(a.quantity) : '') + '</span>').join('') : '<span class="muted">No assets are mapped to this quarter.</span>') + '</div></div>'
          + '<div class="flat-actions" data-actions></div></div>';
        const acts = box.querySelector('[data-actions]');
        acts.append(button('Edit quarter / photo', 'fa-pen', 'btn-ghost', () => openEditFlat(f.id, () => load())));
        acts.append(button('Full details', 'fa-eye', 'btn-ghost', () => openFlat(f.id)));
        if (cur) acts.append(button('Mark vacant', 'fa-door-open', 'btn-danger', () => openVacate({ id: cur.id, employeeName: cur.employeeName, employeeCode: cur.employeeCode, flat: f.flat, floor: f.floor, tower: f.tower, subAccommodation: f.subAccommodation }, () => load())));
        else acts.append(button('Allot on Allotment Screen', 'fa-key', 'btn-accent', () => { window.location.href = link('allot'); }));
        acts.append(button('Close', 'fa-xmark', 'btn-ghost', () => toggle(card)));
      } catch (e) { box.innerHTML = failBox(e.message); }
    }
    function toggle(card) {
      const wasOpen = card.classList.contains('open');
      rowsEl.querySelectorAll('.flat-card.open').forEach(c => { c.classList.remove('open'); c.querySelector('.flat-row').setAttribute('aria-expanded', 'false'); c.querySelector('.flat-detail').hidden = true; });
      if (wasOpen) { openId = null; return; }
      openId = card.dataset.id; card.classList.add('open'); card.querySelector('.flat-row').setAttribute('aria-expanded', 'true');
      card.style.scrollMarginTop = '80px';   // keep the opened quarter under the sticky top bar, so its details are visible without scrolling
      card.scrollIntoView({ behavior: 'smooth', block: 'start' });
      fillDetail(card).then(() => { if (openId === card.dataset.id) card.scrollIntoView({ behavior: 'smooth', block: 'start' }); });
    }
    async function load() {
      const mine = ++seq;
      rowsEl.innerHTML = '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i> Loading quarters…</div>';
      try {
        const d = await api('api/registers/flats', { params: { page: st.page, pageSize: st.size, q: st.q, booked: st.booked, subAccommodation: st.sub, sort: 'name', dir: 'asc' } });
        if (mine !== seq) return;
        const rows = d.rows || []; total = Number(d.total) || 0;
        rowsEl.innerHTML = rows.length ? rows.map(rowHtml).join('') : '<div class="empty-state"><i class="fas fa-inbox"></i><strong>No quarters found</strong></div>';
        const pages = Math.max(1, Math.ceil(total / st.size));
        root.querySelector('[data-count]').textContent = total ? 'Showing ' + ((st.page - 1) * st.size + 1) + '–' + Math.min(total, st.page * st.size) + ' of ' + total.toLocaleString('en-IN') + ' quarters' : 'No quarters';
        root.querySelector('[data-prev]').disabled = st.page <= 1; root.querySelector('[data-next]').disabled = st.page >= pages;
        const s = d.summary, el = document.getElementById('flatSummary');
        if (s && el) el.textContent = Number(s.total).toLocaleString('en-IN') + ' quarters · ' + Number(s.booked).toLocaleString('en-IN') + ' occupied · ' + Number(s.vacant).toLocaleString('en-IN') + ' vacant (flat.isBooked)';
        const open = rowsEl.querySelector('.flat-card.open'); if (open) fillDetail(open); else openId = null;
      } catch (e) { rowsEl.innerHTML = failBox(e.message); }
    }
    rowsEl.addEventListener('click', e => { const row = e.target.closest('.flat-row'); if (row) toggle(row.closest('.flat-card')); });
    root.querySelectorAll('[data-booked]').forEach(b => b.addEventListener('click', () => {
      root.querySelectorAll('[data-booked]').forEach(x => { x.classList.toggle('active', x === b); x.setAttribute('aria-pressed', String(x === b)); });
      st.booked = b.dataset.booked; st.page = 1; openId = null; load();
    }));
    root.querySelector('[data-q]').addEventListener('input', e => { clearTimeout(timer); timer = setTimeout(() => { st.q = e.target.value.trim(); st.page = 1; openId = null; load(); }, 300); });
    root.querySelector('[data-prev]').addEventListener('click', () => { if (st.page > 1) { st.page--; openId = null; load(); } });
    root.querySelector('[data-next]').addEventListener('click', () => { if (st.page * st.size < total) { st.page++; openId = null; load(); } });
    api('api/registers/lookups').then(lk => {
      const sel = document.createElement('select'); sel.className = 'input'; sel.setAttribute('aria-label', 'Sub accommodation');
      sel.innerHTML = '<option value="">All sub accommodations</option>' + lk.subAccommodations.map(c => '<option value="' + c.id + '">' + esc(c.name) + '</option>').join('');
      sel.addEventListener('change', () => { st.sub = sel.value; st.page = 1; openId = null; load(); }); root.querySelector('[data-sub]').appendChild(sel);
    }).catch(() => {});
    load();
  }


  /** Super Admin: correct the descriptive columns of a quarter. Name, hierarchy, booking flag and allotments are not touched. */
  async function openEditFlat(id, onChange) {
    let f;
    try { f = await api('api/registers/flat', { params: { id } }); } catch (e) { toast(e.message, true); return; }
    const m = modal({ title: 'Edit quarter ' + (f.flat || id), subtitle: 'Name, tower, floor and allotments are managed on the Allotment screen.',
      body: '<form id="editFlatForm" novalidate>' + fields([
        { name: 'description', label: 'Description', max: 255, value: f.description, full: true },
        { name: 'occupancy', label: 'Occupancy', type: 'select', value: f.occupancy, options: [{ value: 'Single', label: 'Single (1 person)' }, { value: 'Double', label: 'Double sharing (2 people)' }], hint: 'Double sharing lets two employees be allotted this quarter.' },
        { name: 'rent', label: 'Rent (₹)', max: 12, pattern: '\\d{1,9}(\\.\\d{1,2})?', value: f.rent, hint: 'Number, e.g. 1500' },
        { name: 'builtUpArea', label: 'Built-up area (sq.ft.)', max: 30, pattern: '\\d{1,7}(\\.\\d{1,2})?', value: f.builtUpArea },
        { name: 'yearOfConstruction', label: 'Year of construction', max: 4, pattern: '(19|20)\\d{2}', value: f.yearOfConstruction, hint: 'Four digits, e.g. 2004' },
        { name: 'civilIncharge', label: 'Civil in-charge', max: 255, value: f.civilIncharge },
        { name: 'constructionDone', label: 'Construction done', max: 100, value: f.constructionDone },
        { name: 'lastPainted', label: 'Last painted date', type: 'date', value: String(f.lastPainted || '').slice(0, 10), hint: 'Not in the future.' },
        { name: 'photo', label: 'Photo', type: 'file', full: true, hint: 'JPG or PNG, up to 2 MB. Leave empty to keep the current photo.' }
      ]) + '<p class="form-error" data-err></p></form>',
      buttons: [{ label: 'Cancel', close: true }, { label: 'Save changes', cls: 'btn-primary', icon: 'fa-floppy-disk', type: 'submit', form: 'editFlatForm' }] });
    const form = m.body.querySelector('form');
    form.elements.photo.accept = 'image/png,image/jpeg';
    if (f.hasPhoto) form.elements.photo.closest('.field').insertAdjacentHTML('beforeend', '<img class="flat-avatar" alt="Current photo" style="width:72px;height:72px;margin-top:6px" src="' + esc(P.url('api/registers/flat-photo?id=' + f.id)) + '">');
    form.addEventListener('submit', async e => {
      e.preventDefault();
      if (!form.checkValidity()) { form.reportValidity(); return; }
      await busy(m.foot.querySelector('[type=submit]'), async () => {
        const fd = new FormData(form); fd.append('id', f.id);
        try { await api('api/registers/flat', { method: 'POST', form: fd }); toast('Quarter ' + f.flat + ' updated'); m.close(); if (onChange) onChange(); }
        catch (err) { form.querySelector('[data-err]').textContent = err.message; }
      });
    });
  }

  async function openFlat(id) {
    const m = modal({ title: 'Quarter', subtitle: 'Loading…', body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Loading…</div>' });
    try {
      const f = await api('api/registers/flat', { params: { id } });
      m.el.querySelector('.modal-head h2').textContent = 'Quarter ' + (f.flat || id);
      m.el.querySelector('.modal-head p').textContent = [f.subAccommodation, f.tower, f.floor].filter(Boolean).join(' · ');
      m.body.innerHTML = '<div class="detail-summary"><span class="big">' + show(f.flat) + '</span>' + (f.booked === 1 ? '<span class="badge-status tone-approved">Booked</span>' : '<span class="badge-status tone-vacant">Vacant</span>') + '<span><span class="muted">Open complaints</span> <b>' + f.openComplaints + '</b></span></div>'
        + section('Quarter', 'fa-building', [['Description', f.description], ['Occupancy', f.occupancy === 'Double' ? 'Double sharing (2 people)' : f.occupancy === 'Single' ? 'Single (1 person)' : null], ['Sub accommodation', f.subAccommodation], ['Tower', f.tower], ['Floor', f.floor], ['Rent (₹)', f.rent], ['Built-up area', f.builtUpArea],
          ['Year of construction', f.yearOfConstruction], ['Civil in-charge', f.civilIncharge], ['Last painted', f.lastPainted]])
        + section('Current occupant', 'fa-user', [['All occupants', f.occupants && f.occupants.includes('; ') ? f.occupants : null], ['Employee', f.occupantName], ['Employee code', f.occupantCode], ['Email', f.occupantEmail], ['Booking date', f.bookingDate]])
        + '<section class="detail-section"><h3><i class="fas fa-clock-rotate-left"></i>Allotment history</h3>' + (f.history.length ? '<div class="table-wrap"><table class="data-table"><thead><tr><th>Employee</th><th>Booked</th><th>Vacated</th><th>Allocation</th></tr></thead><tbody>' + f.history.map(h => '<tr><td>' + person(h) + '</td><td>' + show(h.bookingDate) + '</td><td>' + show(h.vacantDate) + '</td><td>' + (h.allocated === 1 ? 'Allocated' : 'Not allocated') + '</td></tr>').join('') + '</tbody></table></div>' : '<p class="muted">No allotment history.</p>') + '</section>'
        + '<section class="detail-section"><h3><i class="fas fa-boxes-stacked"></i>Assets in this quarter</h3>' + (f.assets.length ? '<div class="table-wrap"><table class="data-table"><thead><tr><th>Asset</th><th>Code</th><th>Category</th><th>Qty</th></tr></thead><tbody>' + f.assets.map(a => '<tr><td>' + show(a.asset) + '</td><td>' + show(a.code) + '</td><td>' + show(a.category) + '</td><td>' + show(a.quantity) + '</td></tr>').join('') + '</tbody></table></div>' : '<p class="muted">No assets are mapped to this quarter.</p>') + '</section>';
    } catch (e) { m.body.innerHTML = failBox(e.message); }
  }

  // =====================================================================
  // Reports
  // =====================================================================
  async function reportsPage() {
    app.innerHTML = '<section class="panel"><div class="toolbar"><div class="toolbar-left"><label class="records-size">From <input class="input" type="date" data-from></label><label class="records-size">To <input class="input" type="date" data-to></label><button class="btn btn-primary" data-apply><i class="fas fa-filter"></i> Apply</button></div>'
      + '<div class="toolbar-right" data-exports></div></div></section><div data-out><div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Building reports…</div></div>';
    const out = app.querySelector('[data-out]'), from = app.querySelector('[data-from]'), to = app.querySelector('[data-to]');
    const exports = [['complaints', 'Complaints CSV']].concat(CFG.admin ? [['accommodation', 'Accommodation CSV'], ['shift', 'Shifting CSV'], ['allotments', 'Allotments CSV']] : []);
    app.querySelector('[data-exports]').innerHTML = exports.map(e => '<a class="btn btn-ghost btn-sm" data-export="' + e[0] + '" href="#"><i class="fas fa-file-csv"></i> ' + e[1] + '</a>').join('');
    app.querySelectorAll('[data-export]').forEach(a => a.addEventListener('click', ev => { ev.preventDefault(); window.location.href = P.url('api/reports/export?type=' + a.dataset.export + (from.value ? '&from=' + from.value : '') + (to.value ? '&to=' + to.value : '')); }));
    const table = (cols, rows) => rows.length ? '<div class="table-wrap"><table class="data-table"><thead><tr>' + cols.map(c => '<th>' + esc(c[0]) + '</th>').join('') + '</tr></thead><tbody>' + rows.map(r => '<tr>' + cols.map(c => '<td>' + show(r[c[1]]) + '</td>').join('') + '</tr>').join('') + '</tbody></table></div>' : '<div class="empty-state"><i class="fas fa-inbox"></i><strong>No data for this period</strong></div>';
    const bars = rows => { const total = rows.reduce((s, r) => s + Number(r.value), 0); return rows.length ? '<div class="queue-bars">' + rows.map(r => '<div><div class="queue-bar-head"><span>' + esc(P.statusLabel(r.label, r.statusCode)) + '</span><b>' + Number(r.value).toLocaleString('en-IN') + '</b></div><div class="bar ' + P.tone(r.statusCode) + '"><span style="width:' + (total ? Math.max(2, r.value / total * 100) : 0) + '%"></span></div></div>').join('') + '</div>' : '<p class="muted">No data for this period.</p>'; };
    async function load() {
      out.innerHTML = '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Building reports…</div>';
      try {
        const d = await api('api/reports/summary', { params: { from: from.value, to: to.value } });
        const max = Math.max(1, ...d.complaintsByMonth.map(m => Number(m.raised)));
        let html = '<div class="grid-even"><section class="panel"><div class="panel-head"><div><h2>Complaints raised vs solved</h2><p>Last 12 months' + (d.view === 'category' ? ', your categories' : '') + '</p></div><div class="legend"><span style="--c:var(--burgundy-t50)">Open (pending)</span><span style="--c:var(--spring)">Solved</span></div></div><div class="panel-body"><div class="mini-chart">'
          + (d.complaintsByMonth.length ? d.complaintsByMonth.map(m => '<div class="col" title="' + esc(m.month) + ': ' + m.raised + ' raised, ' + m.solved + ' solved"><div class="stack" style="height:' + (m.raised / max * 100) + '%"><div class="seg-solved" style="flex:' + m.solved + '"></div><div class="seg-raised" style="flex:' + (m.raised - m.solved) + '"></div></div><small>' + esc(m.month.slice(5)) + '/' + esc(m.month.slice(2, 4)) + '</small></div>').join('') : '<p class="muted">No complaints in the last 12 months.</p>')
          + '</div></div></section><section class="panel"><div class="panel-head"><h2>Complaints by category</h2></div>' + table([['Category', 'category'], ['Total', 'total'], ['Pending', 'pending'], ['Engineer assigned', 'assigned'], ['Solved', 'solved']], d.complaintsByCategory) + '</section></div>';
        html += '<section class="panel"><div class="panel-head"><div><h2>Engineer workload</h2><p>Open = complaints in status "Assign Engineer"</p></div></div>' + table([['Engineer', 'engineer'], ['Open', 'open'], ['Solved', 'solved'], ['Total handled', 'total']], d.engineerWorkload) + '</section>';
        if (d.accommodationByStatus) {
          html += '<div class="grid-even"><section class="panel"><div class="panel-head"><h2>Accommodation requests by status</h2></div><div class="panel-body">' + bars(d.accommodationByStatus) + '</div></section>'
            + '<section class="panel"><div class="panel-head"><h2>Shifting requests by status</h2></div><div class="panel-body">' + bars(d.shiftByStatus) + '</div></section></div>'
            + '<section class="panel"><div class="panel-head"><div><h2>Occupancy by sub accommodation</h2><p>From flat.isBooked; not filtered by date</p></div></div>' + table([['Sub accommodation', 'subAccommodation'], ['Quarters', 'flats'], ['Booked', 'booked'], ['Vacant', 'vacant']], d.occupancy) + '</section>';
        }
        out.innerHTML = html;
      } catch (e) { out.innerHTML = failBox(e.message); }
    }
    app.querySelector('[data-apply]').addEventListener('click', load);
    load();
  }

  // =====================================================================
  // Helpdesk lookup
  // =====================================================================
  /** Search results (requests, employees, quarters) as HTML, and the click handlers for them; shared by the Helpdesk page and the top-bar search. */
  function searchHtml(d) {
        let html = '<section class="panel search-results"><div class="panel-head"><h2>Requests</h2><span class="muted">' + d.requests.length + ' found</span></div>'
          + (d.requests.length ? '<ul class="result-list">' + d.requests.map(r => '<li><div><a href="#" data-open="' + r.page + ':' + r.id + '"><b>' + esc(r.requestCode) + '</b></a> · ' + esc(r.type) + '<div class="muted" style="font-size:12px">' + show(r.employeeName) + ' (' + esc(r.employeeCode) + ') · ' + show(r.requestDate) + '</div></div>' + badge(r.status) + '</li>').join('') + '</ul>' : '<div class="empty-state">No matching requests in your scope.</div>') + '</section>';
        if (d.employees) html += '<section class="panel search-results"><div class="panel-head"><h2>Employees</h2><span class="muted">' + d.employees.length + ' found</span></div>' + (d.employees.length ? '<ul class="result-list">' + d.employees.map(u => '<li><div><a href="#" data-user="' + u.id + '"><b>' + show(u.name) + '</b></a> <span class="muted">' + esc(u.employeeCode) + '</span><div class="muted" style="font-size:12px">' + show(u.email) + ' · ' + show(u.department) + '</div></div></li>').join('') + '</ul>' : '<div class="empty-state">No matching employees.</div>') + '</section>';
        if (d.flats) html += '<section class="panel search-results"><div class="panel-head"><h2>Quarters</h2><span class="muted">' + d.flats.length + ' found</span></div>' + (d.flats.length ? '<ul class="result-list">' + d.flats.map(f => '<li><div><a href="#" data-flat="' + f.id + '"><b>' + esc(f.flat) + '</b></a><div class="muted" style="font-size:12px">' + (f.occupantCode ? 'Occupied by ' + show(f.occupantName) + ' (' + esc(f.occupantCode) + ')' : 'No current occupant') + '</div></div>' + (f.booked === 1 ? '<span class="badge-status tone-approved">Booked</span>' : '<span class="badge-status tone-vacant">Vacant</span>') + '</li>').join('') + '</ul>' : '<div class="empty-state">No matching quarters.</div>') + '</section>';
        return html;
  }
  function wireSearch(results) {
        results.querySelectorAll('[data-open]').forEach(a => a.addEventListener('click', e => { e.preventDefault(); const [pg, id] = a.dataset.open.split(':'); OPENERS[pg](id); }));
        results.querySelectorAll('[data-user]').forEach(a => a.addEventListener('click', e => { e.preventDefault(); openUser(a.dataset.user); }));
        results.querySelectorAll('[data-flat]').forEach(a => a.addEventListener('click', e => { e.preventDefault(); openFlat(a.dataset.flat); }));
  }
  /** Top-bar search: results open in a dialog on the current page, so nobody is taken away from the dashboard. */
  function openSearch(q) {
    const m = modal({ title: 'Search results', subtitle: q, body: '<div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Searching…</div>' });
    m.el.classList.add('modal-search');
    api('api/search', { params: { q } }).then(d => { m.body.innerHTML = searchHtml(d); wireSearch(m.body); })
      .catch(e => { m.body.innerHTML = failBox(e.message); });
  }
  function helpdeskPage() {
    app.innerHTML = '<section class="panel"><form class="toolbar" data-form><div class="toolbar-left" style="flex:1"><label class="search-box" style="flex:1"><i class="fas fa-magnifying-glass"></i><span class="sr-only">Search</span><input class="input" style="width:100%" type="search" name="q" minlength="2" maxlength="80" required placeholder="Employee code or name, REQ / CMP / SFTREQ number, or flat name" value="' + esc(CFG.query) + '"></label></div><div class="toolbar-right"><button class="btn btn-primary" type="submit"><i class="fas fa-magnifying-glass"></i> Search</button></div></form>'
      + '<div class="panel-body" style="padding-top:0"><p class="muted">Results respect your access: you only see requests, employees and quarters your role is allowed to view.</p></div></section><div data-results></div>';
    const results = app.querySelector('[data-results]');
    async function run(q) {
      results.innerHTML = '<section class="panel"><div class="empty-state"><i class="fas fa-spinner fa-spin"></i>Searching…</div></section>';
      try {
        const d = await api('api/search', { params: { q } });
        results.innerHTML = searchHtml(d); wireSearch(results);
      } catch (e) { results.innerHTML = failBox(e.message); }
    }
    app.querySelector('[data-form]').addEventListener('submit', e => { e.preventDefault(); const q = e.target.q.value.trim(); history.replaceState(null, '', link('helpdesk', '&q=' + encodeURIComponent(q))); document.getElementById('globalSearch').value = q; run(q); });
    if (CFG.query && CFG.query.length >= 2) run(CFG.query);
    else results.innerHTML = '<section class="panel"><div class="empty-state"><i class="fas fa-headset"></i><strong>Look something up</strong>Search by employee code, name, request number (e.g. REQ2445, CMP19349) or flat name.</div></section>';
  }

  /** Super Admin: department / designation / company / location master lists (add, rename, archive). */
  async function mastersPage() {
    const TYPES = [['department', 'Departments'], ['designation', 'Designations'], ['company', 'Companies'], ['location', 'Locations']];
    let type = 'department', rows = [], hasDesc = false, q = '';
    app.innerHTML = '';
    const s = panel('<div class="toolbar"><div class="toolbar-left" data-tabs></div><div class="toolbar-right"><label class="search-box"><i class="fas fa-magnifying-glass"></i><input class="input" type="search" placeholder="Search…" data-search></label></div></div>'
      + '<div class="table-wrap"><table class="data-table stack"><thead><tr><th>S.No.</th><th>Name</th><th data-desc>Description</th><th>Actions</th></tr></thead><tbody></tbody></table></div>'
      + '<div class="pager"><span data-count></span></div>');
    app.appendChild(s);
    const tbody = s.querySelector('tbody'), tabs = s.querySelector('[data-tabs]');
    tabs.innerHTML = TYPES.map(t => '<button type="button" class="btn btn-sm ' + (t[0] === type ? 'btn-primary' : 'btn-ghost') + '" data-t="' + t[0] + '">' + t[1] + '</button>').join(' ');
    tabs.querySelectorAll('[data-t]').forEach(b => b.onclick = () => { type = b.dataset.t; q = ''; s.querySelector('[data-search]').value = ''; tabs.querySelectorAll('[data-t]').forEach(x => x.className = 'btn btn-sm ' + (x === b ? 'btn-primary' : 'btn-ghost')); load(); });
    const label = () => TYPES.find(t => t[0] === type)[1].replace(/ies$/, 'y').replace(/s$/, '');
    function render() {
      const list = rows.filter(r => !q || (String(r.name || '') + ' ' + String(r.description || '')).toLowerCase().includes(q));
      s.querySelector('[data-desc]').hidden = !hasDesc;
      tbody.innerHTML = list.length ? list.map((r, i) => '<tr><td data-label="S.No.">' + (i + 1) + '</td><td data-label="Name"><b>' + show(r.name) + '</b></td>' + (hasDesc ? '<td data-label="Description">' + show(r.description) + '</td>' : '')
        + '<td data-label="Actions"><div class="row-actions"><button class="btn btn-ghost btn-sm" data-edit="' + esc(r.id) + '"><i class="fas fa-pen"></i> Edit</button><button class="btn btn-danger btn-sm" data-off="' + esc(r.id) + '"><i class="fas fa-box-archive"></i> Archive</button></div></td></tr>').join('')
        : '<tr><td colspan="4"><div class="empty-state"><i class="fas fa-inbox"></i><strong>Nothing found</strong></div></td></tr>';
      s.querySelector('[data-count]').textContent = list.length + ' record' + (list.length === 1 ? '' : 's');
      tbody.querySelectorAll('[data-edit]').forEach(b => b.onclick = () => form(rows.find(r => String(r.id) === b.dataset.edit)));
      tbody.querySelectorAll('[data-off]').forEach(b => b.onclick = async () => {
        const r = rows.find(x => String(x.id) === b.dataset.off);
        if (!(await confirmAction('Archive "' + r.name + '"? It will no longer be offered in the forms; users who already carry it keep it.', 'Archive', true))) return;
        try { await api('api/masters', { method: 'POST', data: { type, action: 'archive', id: r.id } }); toast('Archived'); load(); } catch (e) { toast(e.message, true); }
      });
    }
    function form(r) {
      const list = [{ name: 'name', label: 'Name', required: true, max: 255, value: r && r.name, full: true }];
      if (hasDesc) list.push({ name: 'description', label: 'Description', max: 255, value: r && r.description, full: true });
      const m = modal({ title: (r ? 'Edit ' : 'Add ') + label().toLowerCase(), size: 'sm', body: '<form id="mstForm" novalidate>' + fields(list) + '<p class="form-error" data-err></p></form>',
        buttons: [{ label: 'Cancel', close: true }, { label: r ? 'Save changes' : 'Add', cls: 'btn-primary', type: 'submit', form: 'mstForm', icon: 'fa-floppy-disk' }] });
      const f = m.body.querySelector('form');
      f.addEventListener('submit', async e => {
        e.preventDefault(); if (!f.checkValidity()) { f.reportValidity(); return; }
        await busy(m.foot.querySelector('[type=submit]'), async () => {
          try {
            const data = formData(f); data.type = type; data.action = r ? 'edit' : 'add'; if (r) data.id = r.id;
            const res = await api('api/masters', { method: 'POST', data });
            toast(r ? 'Saved' + (res.usersUpdated ? ' (' + res.usersUpdated + ' users updated)' : '') : 'Added'); m.close(); load();
          } catch (err) { f.querySelector('[data-err]').textContent = err.message; }
        });
      });
    }
    async function load() {
      tbody.innerHTML = '<tr class="loading-row"><td colspan="4"><i class="fas fa-spinner fa-spin"></i> Loading…</td></tr>';
      try { const d = await api('api/masters', { params: { type } }); rows = d.rows || []; hasDesc = d.hasDescription === true; render(); }
      catch (e) { tbody.innerHTML = '<tr><td colspan="4">' + failBox(e.message) + '</td></tr>'; }
    }
    actions.appendChild(button('Add new', 'fa-plus', 'btn-primary', () => form(null)));
    const ex = exportLink('departments');
    ex.addEventListener('click', () => { ex.href = CFG.ctx + '/api/export?type=' + { department: 'departments', designation: 'designations', company: 'companies', location: 'locations' }[type]; });
    actions.appendChild(ex); actions.appendChild(importBar('masters', () => load()));
    s.querySelector('[data-search]').addEventListener('input', e => { q = e.target.value.trim().toLowerCase(); render(); });
    load();
  }

  /** Super Admin: who may open the quarter section (table quarter_access). Empty list = everyone. */
  async function quarterAccessPage() {
    let page = 1, q = '', d = null;
    app.innerHTML = '';
    const s = panel('<div class="callout" data-status style="margin-bottom:12px"><i class="fas fa-circle-info"></i><div></div></div>'
      + '<div class="toolbar"><div class="toolbar-left"><label class="search-box"><i class="fas fa-magnifying-glass"></i><input class="input" type="search" placeholder="Search code or name…" data-search></label></div></div>'
      + '<div class="table-wrap"><table class="data-table stack"><thead><tr><th>Employee code</th><th>Name</th><th>Quarter allotted</th><th>Added</th><th>Actions</th></tr></thead><tbody></tbody></table></div>'
      + '<div class="pager"><span data-count></span><span><button class="btn btn-ghost btn-sm" data-prev>Previous</button> <button class="btn btn-ghost btn-sm" data-next>Next</button></span></div>');
    app.appendChild(s);
    const tbody = s.querySelector('tbody');
    async function load() {
      tbody.innerHTML = '<tr class="loading-row"><td colspan="5"><i class="fas fa-spinner fa-spin"></i> Loading…</td></tr>';
      try {
        d = await api('api/quarter-access', { params: { q, page } });
        const rows = d.rows || [];
        s.querySelector('[data-status] div').innerHTML = d.listed > 0
          ? '<b>Restricted.</b> Only the ' + Number(d.listed).toLocaleString('en-IN') + ' employees in this list (and Super Admins) can open the quarter section.'
          : '<b>Not restricted.</b> The list is empty, so every employee can open the quarter section.';
        tbody.innerHTML = rows.length ? rows.map(r => '<tr><td data-label="Employee code"><b>' + esc(r.code) + '</b></td><td data-label="Name">'
          + (Number(r.isUser) === 1 ? show(r.name) : '<span class="muted">No portal account yet</span>') + '</td><td data-label="Quarter allotted">' + (r.quarter ? '<b>' + esc(r.quarter) + '</b>' : '<span class="muted">None</span>') + '</td><td data-label="Added">' + show(r.added) + '</td>'
          + '<td data-label="Actions"><button class="btn btn-danger btn-sm" data-rm="' + esc(r.code) + '"><i class="fas fa-user-minus"></i> Remove</button></td></tr>').join('')
          : '<tr><td colspan="5"><div class="empty-state"><i class="fas fa-inbox"></i><strong>Nothing found</strong></div></td></tr>';
        s.querySelector('[data-count]').textContent = Number(d.total).toLocaleString('en-IN') + ' employee' + (d.total === 1 ? '' : 's') + ' · page ' + d.page;
        s.querySelector('[data-prev]').disabled = d.page <= 1;
        s.querySelector('[data-next]').disabled = d.page * d.pageSize >= d.total;
        tbody.querySelectorAll('[data-rm]').forEach(b => b.onclick = async () => {
          if (!(await confirmAction('Remove ' + b.dataset.rm + ' from the quarter list? They will no longer be able to open the quarter section.', 'Remove', true))) return;
          try { await api('api/quarter-access', { method: 'POST', data: { action: 'remove', code: b.dataset.rm } }); toast('Removed'); load(); } catch (e) { toast(e.message, true); }
        });
      } catch (e) { tbody.innerHTML = '<tr><td colspan="5">' + failBox(e.message) + '</td></tr>'; }
    }
    function codesForm(replace) {
      const m = modal({ title: replace ? 'Replace the whole list' : 'Add employees', size: 'sm',
        body: '<form id="qaForm" novalidate>' + fields([{ name: 'codes', label: 'Employee codes', type: 'textarea', required: true, full: true,
          hint: replace ? 'Paste the full list (one per line, or a column copied from Excel). Everyone not in it loses access.' : 'Paste codes, one per line (a column copied from Excel works) or separated by commas.' }])
          + '<p class="form-error" data-err></p></form>',
        buttons: [{ label: 'Cancel', close: true }, { label: replace ? 'Replace list' : 'Add', cls: 'btn-primary', type: 'submit', form: 'qaForm', icon: 'fa-floppy-disk' }] });
      const f = m.body.querySelector('form');
      f.elements.codes.rows = 10;
      f.addEventListener('submit', async e => {
        e.preventDefault();
        if (!f.checkValidity()) { f.reportValidity(); return; }
        if (replace && !(await confirmAction('Replace the whole quarter list with these codes? Anyone not in it will lose access.', 'Replace', true))) return;
        await busy(m.foot.querySelector('[type=submit]'), async () => {
          try {
            const res = await api('api/quarter-access', { method: 'POST', data: { action: replace ? 'replace' : 'add', codes: f.elements.codes.value } });
            toast((replace ? 'List replaced: ' + res.listed + ' employees' : res.added + ' added' + (res.alreadyListed ? ', ' + res.alreadyListed + ' already listed' : ''))
              + (res.notUsers && res.notUsers.length ? '. No portal account yet: ' + res.notUsers.join(', ') : ''));
            m.close(); page = 1; load();
          } catch (err) { f.querySelector('[data-err]').textContent = err.message; }
        });
      });
    }
    actions.appendChild(button('Add employees', 'fa-user-plus', 'btn-primary', () => codesForm(false)));
    actions.appendChild(button('Replace whole list', 'fa-arrows-rotate', 'btn-ghost', () => codesForm(true)));
    const dl = exportLink('departments');
    dl.addEventListener('click', () => { dl.href = CFG.ctx + '/api/quarter-access?format=csv' + (q ? '&q=' + encodeURIComponent(q) : ''); });
    actions.appendChild(dl);
    s.querySelector('[data-search]').addEventListener('input', e => { q = e.target.value.trim(); page = 1; load(); });
    s.querySelector('[data-prev]').onclick = () => { page--; load(); };
    s.querySelector('[data-next]').onclick = () => { page++; load(); };
    load();
  }

  // =====================================================================
  const ROUTES = {
    quarteraccess: quarterAccessPage,
    masters: mastersPage,
    dashboard: () => dashboardPage(''), accommodation: accommodationPage, shift: shiftPage, complaints: () => complaintRegister(false),
    maintenance: () => complaintRegister(true), users: usersPage, engineers: engineersPage, news: newsPage, assets: assetsPage,
    allotment: allotmentPage, allot: allotScreenPage, flats: flatsPage, reports: reportsPage, helpdesk: helpdeskPage, profile: profilePage
  };
  // The Employee / HOD top-band layout (colony.js) has no #app: it reuses these existing request forms instead of the page routes.
  window.PortalForms = { newAccommodation, newShift, newComplaint };
  document.addEventListener('DOMContentLoaded', () => {
    if (!app) return;
    paintSidebarAvatar();
    paintNewsTicker();
    const bar = document.querySelector('.topbar .search-bar');
    if (bar) bar.addEventListener('submit', e => { const q = (bar.q.value || '').trim(); if (CFG.page === 'helpdesk' && !CFG.admin) return; e.preventDefault(); if (q.length >= 2) openSearch(q); });
    app.innerHTML = '';
    (ROUTES[CFG.page] || ROUTES.dashboard)();
  });
})();
