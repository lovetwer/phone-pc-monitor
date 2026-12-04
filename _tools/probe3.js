(() => {
  applyTheme(true);
  const q = s => document.querySelector(s);
  const g = (el, pseudo, props) => { const c = getComputedStyle(el, pseudo || null); const o = {}; props.forEach(p => o[p] = c.getPropertyValue(p)); return o; };
  return {
    darkBody: getComputedStyle(document.body).backgroundImage,
    lightBody: (applyTheme(false), getComputedStyle(document.body).backgroundImage),
    dotLight: g(document.body, '::before', ['background-image','background-size','mask-image','opacity']),
    hdLight: g(q('.hd'), null, ['border-bottom','height']),
    hdDark: (applyTheme(true), g(q('.hd'), null, ['border-bottom','height'])),
    dotDark: g(document.body, '::before', ['background-image','background-size','mask-image']),
    markLight: (applyTheme(false), g(q('.mark'), null, ['background','width','height'])),
    alertLight: (() => { const a = q('#alert'); const old = a.className; a.className = 'on'; const r = g(a, null, ['background-image','color','height','border-radius','left','right','top','font']); a.className = old; return r; })(),
  };
})()
