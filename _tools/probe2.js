(() => {
  const q = (s) => document.querySelector(s);
  const P = ['background-color','color','border','box-shadow','background-image','border-radius'];
  const cs = (el) => { if (!el) return null; const c = getComputedStyle(el); const o = {}; P.forEach(p => o[p] = c.getPropertyValue(p)); return o; };
  const out = {};
  applyTheme(false);
  out.light = {
    bezel: cs(q('.bezel')), railbar: cs(q('.rail-bar')), rail: cs(q('.rail')),
    lbl: cs(q('.lbl')), val: cs(q('.val')), host: cs(q('.host')), pill: cs(q('.pill')),
    up: cs(q('.up')), clock: cs(q('#clock')), vsep: cs(q('.vsep')),
    cell: cs(q('#ramcells i')), segHd: cs(q('.seghd')),
    pageBg: getComputedStyle(document.body).backgroundImage,
    pageBgC: getComputedStyle(document.body).backgroundColor,
    htmlBg: getComputedStyle(document.documentElement).backgroundImage,
    stageBg: getComputedStyle(q('#stage')).backgroundImage,
    netwin: cs(q('#gnet')),
    ramcellOn: cs(q('#ramcells i.on')),
  };
  out.tvals = TVALS;
  out.lvLight = LV_LIGHT; out.lvDark = LV_DARK; out.glow = GLOW;
  out.bodyBefore = (() => { const c = getComputedStyle(document.body, '::before'); return { bg: c.backgroundImage, bc: c.backgroundColor, content: c.content }; })();
  out.htmlAfter = (() => { const c = getComputedStyle(document.documentElement, '::before'); return { bg: c.backgroundImage, bc: c.backgroundColor, content: c.content }; })();
  applyTheme(true);
  out.dark = { bezel: cs(q('.bezel')), railbar: cs(q('.rail-bar')), rail: cs(q('.rail')), lbl: cs(q('.lbl')), val: cs(q('.val')) };
  // 报警条
  out.alert = cs(q('#alert'));
  out.alertCssText = (() => { const a = []; for (const ss of document.styleSheets) { let rs; try { rs = ss.cssRules; } catch (e) { continue; } for (const r of rs) if (r.selectorText && /#alert/.test(r.selectorText)) a.push(r.cssText.slice(0, 260)); } return a.slice(0, 8); })();
  // 页面底色来源
  out.pageRules = (() => { const a = []; for (const ss of document.styleSheets) { let rs; try { rs = ss.cssRules; } catch (e) { continue; } for (const r of rs) if (r.selectorText && /^(html|body|body::before|html::before|#stage)\b/.test(r.selectorText)) a.push(r.cssText.slice(0, 300)); } return a.slice(0, 12); })();
  return out;
})()
