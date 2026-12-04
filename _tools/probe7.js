(() => {
  const st = document.querySelector('#stage');
  if (!st) return { err: 'no #stage', ready: document.readyState, title: document.title,
                    bodyLen: document.body ? document.body.innerHTML.length : -1 };
  const S = 2;
  const out = [];
  const walk = (el, depth) => {
    if (depth > 4) return;
    for (const ch of el.children) {
      const b = ch.getBoundingClientRect();
      out.push({ d: depth, tag: ch.tagName.toLowerCase(), id: ch.id || '',
        cls: (ch.className && ch.className.baseVal !== undefined ? ch.className.baseVal : ch.className) || '',
        r: [+(b.x / S).toFixed(1), +(b.y / S).toFixed(1), +(b.width / S).toFixed(1), +(b.height / S).toFixed(1)] });
      walk(ch, depth + 1);
    }
  };
  walk(st, 0);
  return { scale: window.__stS, n: out.length, items: out };
})()
