(() => {
  const out = [];
  for (const ss of document.styleSheets) {
    let rs; try { rs = ss.cssRules; } catch (e) { continue; }
    for (const r of rs) {
      if (!r.selectorText) continue;
      if (/\.hero|\.sat\b|\.rows|\.bezel/.test(r.selectorText)) out.push(r.selectorText + ' { ' + r.style.cssText + ' }');
    }
  }
  return out;
})()
