(() => {
  const q = s => document.querySelector(s);
  const g = (el, props) => { const c = getComputedStyle(el); const o = {}; props.forEach(p => o[p] = c.getPropertyValue(p)); return o; };
  const P = ['flex','flex-grow','flex-shrink','flex-basis','width','min-width','max-width','overflow','display','justify-content'];
  return {
    hero: g(q('.hero'), P), rows: g(q('.rows'), P), sat: g(q('.sat'), P),
    bezel: g(q('.bezel'), P), spec: g(q('.spec'), P),
    heroBox: q('.hero').getBoundingClientRect().toJSON(),
    rowsBox: q('.rows').getBoundingClientRect().toJSON(),
    satBox: q('.sat').getBoundingClientRect().toJSON(),
    bezelBox: q('.bezel').getBoundingClientRect().toJSON(),
    ggpuBox: q('#ggpu').getBoundingClientRect().toJSON(),
    stageBox: q('#stage').getBoundingClientRect().toJSON(),
    scale: window.__stS
  };
})()
