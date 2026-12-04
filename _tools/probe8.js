(() => {
  const st = document.querySelector('#stage');
  const cs = getComputedStyle(st);
  let fillRule = false, rowsRule = '';
  for (const ss of document.styleSheets) {
    let rs; try { rs = ss.cssRules; } catch (e) { continue; }
    for (const r of rs) {
      if (r.selectorText && /#stage#stage/.test(r.selectorText)) { if (/540px/.test(r.cssText)) fillRule = true; }
      if (r.selectorText && /#stage \.rows/.test(r.selectorText)) rowsRule += r.style.flex + ' | ';
    }
  }
  return { url: location.href, h: cs.height, ready: document.readyState, fillRule, rowsRule,
           scale: window.__stS, stgH: window.STG_H };
})()
