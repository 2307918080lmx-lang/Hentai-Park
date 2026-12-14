(function inspectConfirmation(conf, target, submitted) {
  try {
    if (window !== window.top || location.protocol !== 'https:' ||
        location.origin !== new URL(target).origin || document.contentType !== 'text/html') return 'ERROR';
    if (document.readyState && document.readyState !== 'complete') return 'LOADING';
    const sameOrigin = address => {
      const url = new URL(address, document.baseURI);
      return url.origin === location.origin && !url.username && !url.password;
    };
    const safeHref = raw => {
      if (!raw) return true;
      const trimmed = String(raw).trim();
      if (/^javascript:\s*(?:void\s*\(\s*0\s*\)|[A-Za-z_$][\w$]*\s*\(\s*\)\s*;?)\s*$/i.test(trimmed)) return true;
      return sameOrigin(trimmed);
    };
    const isVisible = el => {
      if (!el || el.closest('[hidden]') || el.style.display === 'none') return false;
      const view = el.ownerDocument && el.ownerDocument.defaultView;
      if (view && typeof view.getComputedStyle === 'function') {
        const style = view.getComputedStyle(el);
        if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return false;
      }
      if (typeof el.getClientRects === 'function' && view) {
        const rects = el.getClientRects();
        if (rects && rects.length === 0) return false;
      }
      return true;
    };
    const validSubmit = (form, button, allowDisabled = false) => {
      if (!button || (!allowDisabled && button.disabled) || button.form !== form || !sameOrigin(form.action)) return false;
      return !button.hasAttribute('formaction') || sameOrigin(button.formAction);
    };
    const auto = conf.auto || {};
    const norm = s => String(s || '').replace(/\s+/g, ' ').trim();
    const qOne = (root, sel) => {
      if (!sel) return null;
      try {
        const list = [...root.querySelectorAll(sel)];
        if (list.length === 1) return list[0];
        const visible = list.filter(isVisible);
        return visible.length === 1 ? visible[0] : null;
      } catch (_) { return null; }
    };
    const gateNodes = conf.selector ? [...document.querySelectorAll(conf.selector)] : [];
    const gate = gateNodes.length > 0 ? gateNodes[0] : null;
    const ready = conf.readySelector ? document.querySelector(conf.readySelector) : null;
    const hidden = gate && ready && gateNodes.every(el => !isVisible(el));
    if (hidden || (!gate && (!conf.readySelector || ready))) {
      const marker = window.__parkConfirmationDocument ||= Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-');
      return 'READY:' + marker;
    }
    if (!gate) return 'NO_GATE';
    if (submitted || window.__parkConfirmationSubmitted) return 'WAITING';

    const quest = auto.questionnaire;
    if (quest && quest.rowSelector) {
      let rows = [];
      try { rows = [...document.querySelectorAll(quest.rowSelector)].filter(isVisible); } catch (_) { return 'NOT_MATCHED'; }
      if (rows.length > 0) {
        const form = rows[0].closest('form');
        if (!form || !rows.every(r => r.closest('form') === form)) return 'NOT_MATCHED';
        const submitBtn = qOne(form, quest.submitSelector);
        if (!validSubmit(form, submitBtn)) return 'NOT_MATCHED';
        const answers = Array.isArray(quest.answers) ? quest.answers : [];
        const planned = [];
        for (const row of rows) {
          const inputs = [...row.querySelectorAll('input[type="radio"],input[type="checkbox"]')].filter(inp => !inp.disabled && isVisible(inp));
          if (!inputs.length) return 'NOT_MATCHED';
          const candidateTexts = new Set();
          try {
            const range = document.createRange();
            range.setStart(row, 0);
            range.setEndBefore(inputs[0]);
            const beforeFirst = norm(range.toString());
            if (beforeFirst) candidateTexts.add(beforeFirst);
          } catch (_) {}
          row.querySelectorAll('*').forEach(el => {
            if (!el.closest('label') && !el.querySelector('input,select')) {
              const t = norm(el.textContent);
              if (t) candidateTexts.add(t);
            }
          });
          let rowMinusLabels = '';
          row.childNodes.forEach(n => {
            if (n.nodeType === 3) rowMinusLabels += ' ' + n.textContent;
            else if (n.nodeType === 1 && !n.matches('label,select,input,button')) rowMinusLabels += ' ' + n.textContent;
          });
          const stripped = norm(rowMinusLabels);
          if (stripped) candidateTexts.add(stripped);
          const matched = answers.filter(a => {
            const q = norm(a && a.question);
            return q && (candidateTexts.has(q) || norm(row.textContent).startsWith(q));
          });
          if (matched.length !== 1) return 'NOT_MATCHED';
          const targetAns = norm(matched[0].answer);
          const options = inputs.filter(inp => {
            const lbl = inp.closest('label') || (inp.id ? row.querySelector('label[for="' + CSS.escape(inp.id) + '"]') : null);
            const candidates = [];
            if (lbl) candidates.push(norm(lbl.textContent));
            if (inp.nextSibling && inp.nextSibling.textContent) candidates.push(norm(inp.nextSibling.textContent));
            if (!lbl && !(inp.nextSibling && norm(inp.nextSibling.textContent)) && inp.parentElement) {
              candidates.push(norm(inp.parentElement.textContent));
            }
            return candidates.some(text => text === targetAns);
          });
          if (options.length !== 1) return 'NOT_MATCHED';
          planned.push(options[0]);
        }
        planned.forEach(opt => { if (!opt.checked) opt.click(); });
        window.__parkConfirmationSubmitted = true;
        submitBtn.click();
        return 'SUBMITTED';
      }
    }

    if (auto.birthDate) {
      const bd = auto.birthDate;
      const setField = (el, val) => {
        if (el.tagName === 'SELECT') {
          const num = String(Number(val));
          const opt = [...el.options].find(o => o.value === val || o.value === num || norm(o.text) === val || norm(o.text) === num);
          if (!opt) return false;
          el.value = opt.value;
        } else {
          el.value = val;
        }
        el.dispatchEvent(new Event('input', {bubbles: true}));
        el.dispatchEvent(new Event('change', {bubbles: true}));
        return true;
      };
      const dateEl = qOne(document, bd.dateSelector);
      const yearEl = qOne(document, bd.yearSelector);
      const monthEl = qOne(document, bd.monthSelector);
      const dayEl = qOne(document, bd.daySelector);
      const btn = qOne(document, auto.clickSelector);
      const fields = dateEl ? [dateEl] : (yearEl && monthEl && dayEl ? [yearEl, monthEl, dayEl] : null);
      if (!fields || !btn) return 'NOT_MATCHED';
      const form = fields[0].closest('form');
      if (!form || !validSubmit(form, btn, !!auto.checkSelector) || !fields.every(f => f.form === form && !f.disabled)) return 'NOT_MATCHED';
      const chk = auto.checkSelector ? qOne(document, auto.checkSelector) : null;
      if (auto.checkSelector && (!chk || chk.form !== form || chk.type !== 'checkbox' || chk.disabled)) return 'NOT_MATCHED';
      const allowedSet = new Set([...fields, ...(chk ? [chk] : []), btn]);
      const unexpected = [...form.elements].some(el =>
        !allowedSet.has(el) && el.matches('input,select,textarea') && el.type !== 'hidden' && el.type !== 'submit' && el.type !== 'button'
      );
      if (unexpected) return 'NOT_MATCHED';
      if (dateEl ? !setField(dateEl, '1999-12-31') : !(setField(yearEl, '1999') && setField(monthEl, '12') && setField(dayEl, '31'))) return 'NOT_MATCHED';
      if (chk && !chk.checked) chk.click();
      if (btn.disabled) return 'NOT_MATCHED';
      window.__parkConfirmationSubmitted = true;
      btn.click();
      return 'SUBMITTED';
    }

    if (auto.clickSelector) {
      let btn = qOne(document, auto.clickSelector);
      if (!btn) return 'NOT_MATCHED';
      if (btn.form && !validSubmit(btn.form, btn, !!auto.checkSelector)) return 'NOT_MATCHED';
      if (btn.href && !safeHref(btn.getAttribute ? btn.getAttribute('href') : btn.href)) return 'NOT_MATCHED';
      if (auto.checkSelector) {
        const chk = qOne(document, auto.checkSelector);
        if (!chk || chk.disabled || chk.type !== 'checkbox') return 'NOT_MATCHED';
        if (btn.form && chk.form && chk.form !== btn.form) return 'NOT_MATCHED';
        if (!chk.checked) chk.click();
        btn = qOne(document, auto.clickSelector) || btn;
      }
      if (!btn || btn.disabled || (btn.form && !validSubmit(btn.form, btn))) return 'NOT_MATCHED';
      window.__parkConfirmationSubmitted = true;
      btn.click();
      return 'SUBMITTED';
    }
    return 'NOT_MATCHED';
  } catch (_) {
    return 'ERROR';
  }
})
