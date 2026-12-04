// 从运行中的旧网页端抓取 960×540 逻辑坐标下的真实几何与样式
const { chromium } = require('C:/Users/10292/AppData/Roaming/npm/node_modules/@playwright');
const fs = require('fs');

(async () => {
  const b = await chromium.launch();
  const pg = await b.newPage({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });
  await pg.goto('http://127.0.0.1:8123/', { waitUntil: 'networkidle' });
  await pg.waitForTimeout(2500);

  const out = await pg.evaluate(() => {
    const S = 2; // 1920/960
    const r = (el) => {
      if (!el) return null;
      const b = el.getBoundingClientRect();
      return { x: +(b.x / S).toFixed(2), y: +(b.y / S).toFixed(2), w: +(b.width / S).toFixed(2), h: +(b.height / S).toFixed(2) };
    };
    const cs = (el, props) => {
      if (!el) return null;
      const c = getComputedStyle(el); const o = {};
      props.forEach(p => o[p] = c.getPropertyValue(p));
      return o;
    };
    const q = (s) => document.querySelector(s);
    const P = ['font-size','font-weight','color','background-color','border-radius','padding','margin','letter-spacing','line-height','opacity','border','box-shadow','background-image'];
    const d = {};
    d.stageScale = window.__stS; d.stageX = window.__stX; d.stageY = window.__stY;
    d.theme = document.documentElement.getAttribute('data-theme');
    d.bodyClass = document.body.className;

    // ── 面板页 ──
    d.panel = {
      stage: r(q('#stage')), hd: r(q('.hd')), bezel: r(q('.bezel')),
      hero: r(q('.hero')), gcpu: r(q('#gcpu')), spec: r(q('.spec')),
      specS: r(q('.spec .s')), specK: cs(q('.spec .k'), P), specV: cs(q('.spec .v'), P),
      spark: r(q('#gspark')),
      rows: r(q('.rows')), rrow: [1,2,3].map(i => r(q('.rrow:nth-child(' + i + ')'))),
      dual: r(q('.dual')), col: r(q('.dual .col')), vsep: r(q('.vsep')),
      rhd: r(q('.rhd')), rail: r(q('.rail')), cells: r(q('.cells')),
      swaprow: r(q('.swaprow')), gnet: r(q('#gnet')),
      sat: r(q('.sat')), ggpu: r(q('#ggpu')),
      railbar: r(q('.rail-bar')), segCores: r(q('.seg.cores')), segDisks: r(q('.seg.disks')),
      corewrap: r(q('#cores')), core: r(q('.core')), coresub: r(q('#coresub')),
      dkwrap: r(q('#disks')), dk: r(q('.dk')),
      host: cs(q('.host'), P), pill: cs(q('.pill'), P), clock: cs(q('#clock'), P),
      lbl: cs(q('.lbl'), P), val: cs(q('.val'), P),
      netvals: cs(q('.netvals'), P),
      bezelCss: cs(q('.bezel'), P), railbarCss: cs(q('.rail-bar'), P),
      segCss: cs(q('.seg'), P),
      stageCss: cs(q('#stage'), P),
      bodyBg: getComputedStyle(document.body).backgroundColor,
      htmlBg: getComputedStyle(document.documentElement).backgroundColor,
    };
    d.coreCount = document.querySelectorAll('.core').length;
    d.coreCols = (() => { const s = document.querySelector('.core'); return s ? getComputedStyle(s).width : null; })();
    d.cores = [...document.querySelectorAll('.core')].slice(0, 3).map(e => ({
      box: r(e), name: e.querySelector('.cn') ? e.querySelector('.cn').textContent : '',
      cv: e.querySelector('.cv') ? e.querySelector('.cv').textContent : ''
    }));
    d.disks = [...document.querySelectorAll('.dk')].map(e => ({ box: r(e), m: e.querySelector('.m').textContent, n: e.querySelector('.n').textContent }));
    d.cellsN = document.querySelectorAll('#ramcells i').length;
    d.cellBox = r(q('#ramcells i'));

    // ── 音乐页 ──
    const mp = q('#musicp'); const oldDisp = mp.style.display;
    mp.style.display = 'block';
    d.music = {
      root: r(mp), discwrap: r(q('.discwrap')), disc: r(q('.disc')), tonearm: r(q('.tonearm')),
      mright: r(q('.mright')), mtitle: cs(q('.mtitle'), P), martist: cs(q('.martist'), P),
      lyrbox: r(q('.lyrbox')), lyrRow: r(q('.lyr div')),
      mviz: r(q('.mviz')), vz: r(q('.mviz .vz')),
      mctrls: r(q('.mctrls')), btn: r(q('.mctrls button')), play: r(q('.mctrls button.play')),
      small: r(q('.mctrls button.small')), mtime: cs(q('.mtime'), P),
      mprog: r(q('.mprog')),
      bg: getComputedStyle(mp).backgroundImage,
      color: getComputedStyle(mp).color,
    };
    d.vzCount = document.querySelectorAll('.mviz .vz').length;
    d.lyrHtml = q('#lyr') ? q('#lyr').innerHTML.slice(0, 600) : '';
    d.lyrCss = cs(q('#lyr div'), P);
    d.lyrCss2 = cs(q('#lyr .l'), P);

    // ── 游戏页 ──
    const gp = q('#gamep'); gp.style.display = 'block';
    d.game = {
      root: r(gp), hdr: r(q('.gphdr')), tag: cs(q('.gptag'), P), name: cs(q('.gpname'), P),
      clock: cs(q('.gpclock'), P), fpsrow: r(q('.gpfpsrow')), fpsbig: cs(q('.gpfpsbig b'), P),
      meta: r(q('.gpmeta')), mrow: cs(q('.gpmrow'), P), hist: r(q('.gphist')),
      grid: r(q('.gpgrid')), cellBig: r(q('.gpcell.big')), cellSm: r(q('.gpcell.sm')),
      net: r(q('.gpnet')), shade: getComputedStyle(q('.gpshade')).backgroundImage,
    };
    gp.style.display = 'none';
    mp.style.display = oldDisp;

    // ── 待机屏 ──
    const sb = q('#sb'); sb.style.display = 'block';
    d.sb = {
      root: r(sb), wrap: r(q('.sbwrap')), clockBox: r(q('#sbclock')),
      clockCss: cs(q('#sbclock'), P), dateCss: cs(q('.sbdate'), P),
      bg: getComputedStyle(sb).backgroundImage, bgc: getComputedStyle(sb).backgroundColor,
      color: getComputedStyle(sb).color,
    };
    d.sbClockHtml = q('#sbclock') ? q('#sbclock').outerHTML.slice(0, 1500) : '';
    d.sbDateText = q('#sbdate') ? q('#sbdate').textContent : '';
    sb.style.display = 'none';

    // 页面里实际数据
    d.dataSample = (window.LAST || null);
    return d;
  });

  fs.writeFileSync('D:/Project/oldphone-moniter/_tools/geom.json', JSON.stringify(out, null, 1));
  console.log('written', Object.keys(out).length, 'keys');
  await pg.screenshot({ path: 'D:/Project/oldphone-moniter/_tools/ref_panel_1920.png' });
  await b.close();
})();
