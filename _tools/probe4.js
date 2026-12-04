(() => {
  const S = 2;
  const out = [];
  const walk = (el, depth) => {
    if (depth > 6) return;
    for (const ch of el.children) {
      const b = ch.getBoundingClientRect();
      const c = getComputedStyle(ch);
      const txt = (ch.children.length === 0) ? (ch.textContent || '').trim().slice(0, 24) : '';
      out.push({
        d: depth,
        tag: ch.tagName.toLowerCase(),
        id: ch.id || '',
        cls: (ch.className && ch.className.baseVal !== undefined ? ch.className.baseVal : ch.className) || '',
        r: [+(b.x / S).toFixed(1), +(b.y / S).toFixed(1), +(b.width / S).toFixed(1), +(b.height / S).toFixed(1)],
        fs: c.fontSize, fw: c.fontWeight, col: c.color,
        pad: c.padding, mar: c.margin, disp: c.display,
        t: txt
      });
      walk(ch, depth + 1);
    }
  };
  walk(document.querySelector('#stage'), 0);
  return out;
})()
