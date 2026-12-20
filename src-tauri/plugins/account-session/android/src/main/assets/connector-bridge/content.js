// Runs on Meta/Muse pages inside the account browser.
// 1) Detects Connect clicks (card, link, SPA) and reports slug+label.
// 2) Answers native status probes from this account's own session:
//    same-origin JSON first, then the rendered connector card.
//    Connected is only reported with explicit evidence, never guessed.
(() => {
  if (window.__maamBridgeHooked) return;
  window.__maamBridgeHooked = true;
  const PROVIDERS = [
    ['google-drive', /google\s*drive/i], ['google-calendar', /google\s*calendar/i],
    ['google-docs', /google\s*docs/i], ['gmail', /gmail|google\s*mail/i],
    ['github', /github/i], ['gitlab', /gitlab/i], ['bitbucket', /bitbucket/i],
    ['microsoft', /microsoft|outlook|onedrive|teams/i], ['notion', /notion/i],
    ['slack', /slack/i], ['discord', /discord/i], ['linkedin', /linkedin/i],
    ['facebook', /facebook/i], ['instagram', /instagram/i], ['spotify', /spotify/i],
    ['dropbox', /dropbox/i], ['zoom', /zoom/i], ['figma', /figma/i],
    ['canva', /canva/i], ['airtable', /airtable/i], ['asana', /asana/i],
    ['todoist', /todoist/i], ['trello', /trello/i], ['evernote', /evernote/i],
    ['box', /\bbox\b/i], ['clickup', /clickup/i], ['monday', /monday/i],
    ['linear', /linear/i], ['miro', /miro/i], ['atlassian', /atlassian|jira|confluence/i],
    ['salesforce', /salesforce/i], ['hubspot', /hubspot/i], ['stripe', /stripe/i],
    ['supabase', /supabase/i], ['vercel', /vercel/i], ['netlify', /netlify/i],
    ['x', /twitter|\bx\b/i], ['apple', /apple/i], ['google', /google/i]
  ];
  const detectSlug = (text) => {
    const v = String(text || '');
    for (const [slug, re] of PROVIDERS) if (re.test(v)) return slug;
    return '';
  };
  const send = (msg) => { try { browser.runtime.sendMessage(msg); } catch (e) {} };
  const labelOf = (el) => String(
    (el.getAttribute && el.getAttribute('aria-label')) || el.innerText ||
    el.textContent || el.value || '').replace(/\s+/g, ' ').trim();

  document.addEventListener('click', (ev) => {
    try {
      const el = ev.target.closest('a,button,[role="button"]');
      if (!el) return;
      const label = labelOf(el);
      const href = el.href || '';
      const isConnect = /connect|hubungkan|connectors\/connect/i.test(label + ' ' + href);
      if (!isConnect) return;
      let cardText = '';
      let node = el;
      for (let i = 0; i < 6 && node; i++) {
        cardText = String(node.innerText || node.textContent || '');
        if (detectSlug(cardText)) break;
        node = node.parentElement;
      }
      const slug = detectSlug(cardText) || detectSlug(label) || detectSlug(href);
      // Never report about:blank/javascript: hrefs: native would hand
      // them to the phone browser as a blank unclickable tab. The
      // slug alone lets native rebuild the real connect URL.
      const url = /^https:\/\//i.test(href) ? href : '';
      send({ type: 'connect-click', slug, label: label.slice(0, 120),
             url, page: location.href });
    } catch (e) {}
  }, true);

  // SPA navigation to a connect route (no full load for native to see).
  const spa = () => {
    if (/\/connectors\/connect\//.test(location.pathname)) {
      send({ type: 'connect-spa', slug: '', label: '', url: location.href,
             page: location.href });
    }
  };
  for (const name of ['pushState', 'replaceState']) {
    const orig = history[name];
    history[name] = function () { const r = orig.apply(this, arguments); spa(); return r; };
  }
  window.addEventListener('popstate', spa);

  // ---- Status probe ----
  const norm = (s) => String(s || '').toLowerCase().replace(/\s+/g, ' ');
  function scanJson(data, slug, terms, depth) {
    if (!data || typeof data !== 'object' || depth > 6) return '';
    if (Array.isArray(data)) {
      for (const item of data) { const r = scanJson(item, slug, terms, depth + 1); if (r) return r; }
      return '';
    }
    const keys = Object.keys(data).map((k) => k.toLowerCase());
    const identity = ['id', 'slug', 'name', 'provider', 'type', 'connector', 'key']
      .map((k) => norm(data[k])).join(' ');
    const named = identity.includes(slug) || terms.some((t) => identity.includes(t));
    if (named) {
      for (const k of keys) {
        const v = data[Object.keys(data)[keys.indexOf(k)]];
        if (k === 'connected' || k === 'is_connected' || k === 'isconnected') {
          return v === true ? 'connected' : 'not_connected';
        }
        if (k === 'status' || k === 'state' || k === 'connection_status') {
          const s = norm(v);
          if (/^(connected|active|linked|authorized|terhubung)$/.test(s)) return 'connected';
          if (/^(not_connected|disconnected|inactive|unlinked|pending)$/.test(s)) return 'not_connected';
        }
      }
    }
    for (const k of Object.keys(data)) {
      const r = scanJson(data[k], slug, terms, depth + 1);
      if (r) return r;
    }
    return '';
  }
  function scanDom(terms) {
    const els = document.querySelectorAll('section,article,li,[class*="card"],[class*="row"]');
    for (const el of els) {
      const text = norm(el.innerText || el.textContent);
      if (!text || text.length > 600) continue;
      if (!terms.some((t) => text.includes(t))) continue;
      if (/\b(disconnect|putuskan|connected|terhubung)\b/.test(text) &&
          !/\breconnect\b/.test(text)) return 'connected';
      if (/\b(connect|hubungkan)\b/.test(text)) return 'not_connected';
    }
    return '';
  }
  browser.runtime.onMessage.addListener(async (req) => {
    if (!req || req.type !== 'probe') return undefined;
    const slug = String(req.slug || '').toLowerCase();
    const terms = (req.terms || []).map(norm).filter((t) => t.length >= 3);
    const result = { type: 'probe-result', requestId: req.requestId,
                     state: 'unknown', source: 'none', evidence: '' };
    try {
      const candidates = new Set(['/api/connectors']);
      for (const e of performance.getEntriesByType('resource')) {
        try {
          const u = new URL(e.name);
          if (u.origin === location.origin && /connector/i.test(u.pathname) &&
              !/connect\/|oauth|callback/i.test(u.pathname)) {
            candidates.add(u.pathname);
          }
        } catch (err) {}
      }
      for (const path of candidates) {
        try {
          const ctl = new AbortController();
          const timer = setTimeout(() => ctl.abort(), 4000);
          const res = await fetch(path, { credentials: 'same-origin', signal: ctl.signal });
          clearTimeout(timer);
          if (!res.ok) continue;
          const data = await res.json().catch(() => null);
          const state = data && scanJson(data, slug, terms, 0);
          if (state) {
            result.state = state; result.source = 'api';
            result.evidence = path + ' HTTP ' + res.status;
            return result;
          }
        } catch (err) {}
      }
      const dom = scanDom(terms);
      if (dom) { result.state = dom; result.source = 'dom'; result.evidence = 'card'; }
    } catch (e) {
      result.evidence = String((e && e.message) || e).slice(0, 80);
    }
    return result;
  });
})();
