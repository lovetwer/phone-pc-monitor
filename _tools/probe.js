(() => {
  const S = 2;
  const q = (s) => document.querySelector(s);
  const r = (el) => { if (!el) return null; const b = el.getBoundingClientRect(); return [+(b.x / S).toFixed(2), +(b.y / S).toFixed(2), +(b.width / S).toFixed(2), +(b.height / S).toFixed(2)]; };
  const P = ['font-size','font-weight','color','background-color','border-radius','padding','margin','letter-spacing','line-height','opacity','border','box-shadow','background-image','font-family'];
  const cs = (el, props) => { if (!el) return null; const c = getComputedStyle(el); const o = {}; (props || P).forEach(p => o[p] = c.getPropertyValue(p)); return o; };
  const d = {};

  d.stageScale = window.__stS; d.stageX = window.__stX; d.stageY = window.__stY;
  d.theme = document.documentElement.getAttribute('data-theme');
  d.bodyClass = document.body.className;
  d.vw = innerWidth; d.vh = innerHeight;

  d.panel = {
    stage: r(q('#stage')), stageCss: cs(q('#stage'), ['padding','background-image','background-color','box-shadow','border-radius','width','height']),
    hd: r(q('.hd')), hdCss: cs(q('.hd'), ['padding','margin','flex']),
    bezel: r(q('.bezel')), bezelCss: cs(q('.bezel'), ['padding','margin','background-color','border-radius','box-shadow','border','display','flex-direction']),
    hero: r(q('.hero')), heroCss: cs(q('.hero'), ['padding','display','flex-direction','align-items']),
    gcpu: r(q('#gcpu')), spec: r(q('.spec')), specCss: cs(q('.spec'), ['margin','display','flex-direction','width']),
    specS: r(q('.spec .s')), specK: cs(q('.spec .k')), specV: cs(q('.spec .v')),
    spark: r(q('#gspark')),
    rows: r(q('.rows')), rowsCss: cs(q('.rows'), ['display','flex-direction']),
    rrow: [1,2,3].map(i => r(q('.rrow:nth-child(' + i + ')'))),
    rrowCss: cs(q('.rrow'), ['padding','display','flex-direction','border-bottom']),
    dual: r(q('.dual')), dualCss: cs(q('.dual'), ['display','flex-direction']),
    col: r(q('.dual .col')), vsep: r(q('.vsep')), vsepCss: cs(q('.vsep'), ['background-color','width','margin']),
    rhd: r(q('.rhd')), rhdCss: cs(q('.rhd'), ['margin','display','align-items','justify-content']),
    rail: r(q('.rail')), railCss: cs(q('.rail'), ['background-color','border-radius','height','overflow']),
    railI: cs(q('.rail > i'), ['background-image','background-color','border-radius']),
    cells: r(q('.cells')), cellsCss: cs(q('.cells'), ['display','height','align-items']),
    cell: r(q('#ramcells i')), cellCss: cs(q('#ramcells i'), ['width','height','border-radius','margin','background-color']),
    swaprow: r(q('.swaprow')),
    gnet: r(q('#gnet')),
    sat: r(q('.sat')), ggpu: r(q('#ggpu')), satCss: cs(q('.sat'), ['display','align-items','justify-content','padding']),
    railbar: r(q('.rail-bar')), railbarCss: cs(q('.rail-bar'), ['padding','display','background-color','border-radius','box-shadow','border']),
    segCores: r(q('.seg.cores')), segDisks: r(q('.seg.disks')), segCss: cs(q('.seg'), ['padding','display','flex-direction']),
    segHd: r(q('.seghd')), segHdCss: cs(q('.seghd'), ['height','margin','display','align-items','justify-content']),
    corewrap: r(q('#cores')), corewrapCss: cs(q('#cores'), ['display','flex-wrap','height']),
    core: r(q('.core')), coreCss: cs(q('.core'), ['height','width','display','align-items','margin']),
    dkwrap: r(q('#disks')), dk: r(q('.dk')), dkCss: cs(q('.dk'), ['height','display','align-items','margin']),
    host: cs(q('.host')), pill: cs(q('.pill')), pillDot: cs(q('.pill .dot')), up: cs(q('.up')), clock: cs(q('#clock')),
    mark: r(q('.mark')), markCss: cs(q('.mark'), ['background-color','width','height','border-radius']),
    lbl: cs(q('.lbl')), val: cs(q('.val')), netvals: cs(q('.netvals')),
    bodyBg: getComputedStyle(document.body).backgroundColor,
    htmlBg: getComputedStyle(document.documentElement).backgroundColor,
    bodyCss: cs(document.body, ['background-color','color','font-family','font-size','padding','margin']),
    icoCss: cs(q('.ico'), ['width','height','margin','stroke','fill']),
  };
  d.coreCount = document.querySelectorAll('.core').length;
  d.cores = [...document.querySelectorAll('.core')].slice(0, 4).map(e => ({
    box: r(e), name: (e.querySelector('.cn') || {}).textContent, cv: (e.querySelector('.cv') || {}).textContent
  }));
  d.coreGridStyle = (q('#cores') || {}).getAttribute ? q('#cores').getAttribute('style') : null;
  d.disks = [...document.querySelectorAll('.dk')].map(e => ({ box: r(e), m: e.querySelector('.m').textContent, n: e.querySelector('.n').textContent }));
  d.cellsN = document.querySelectorAll('#ramcells i').length;
  d.stageHtml0 = (q('.core') || {}).outerHTML;

  // 音乐页
  const mp = q('#musicp'); const od = mp.style.display; mp.style.display = 'block';
  d.music = {
    root: r(mp), rootCss: cs(mp, ['background-image','color','padding']),
    discwrap: r(q('.discwrap')), disc: r(q('.disc')), discCss: cs(q('.disc'), ['box-shadow','border-radius','background-image','background-color']),
    tonearm: r(q('.tonearm')),
    mright: r(q('.mright')), mtitle: cs(q('.mtitle')), martist: cs(q('.martist')),
    lyrbox: r(q('.lyrbox')), lyrRow: r(q('.lyr div')),
    mviz: r(q('.mviz')), vz: r(q('.mviz .vz')),
    mctrls: r(q('.mctrls')), btn: r(q('.mctrls button')), btnCss: cs(q('.mctrls button'), ['width','height','margin','border-radius','background-color','border']),
    play: r(q('.mctrls button.play')), playCss: cs(q('.mctrls button.play'), ['width','height','background-color','box-shadow']),
    small: r(q('.mctrls button.small')), mtime: cs(q('.mtime')), mtimeBox: r(q('#mcur')),
    miclv: r(q('#miclv')), mprog: r(q('.mprog')), mprogCss: cs(q('.mprog'), ['background-color','height','border-radius']),
  };
  d.vzCount = document.querySelectorAll('.mviz .vz').length;
  d.lyrHtml = q('#lyr').innerHTML.slice(0, 900);
  d.lyrCss = cs(q('#lyr div'));
  d.mtitleText = q('#mtitle').textContent;

  // 游戏页
  const gp = q('#gamep'); gp.style.display = 'block';
  d.game = {
    root: r(gp), rootCss: cs(gp, ['background-image','color']),
    wall: r(q('.gpwall')), hdr: r(q('.gphdr')),
    tag: cs(q('.gptag')), tagBox: r(q('.gptag')), name: cs(q('.gpname')), clock: cs(q('.gpclock')),
    fpsrow: r(q('.gpfpsrow')), fpsbig: cs(q('.gpfpsbig b')), fpsI: cs(q('.gpfpsbig i')),
    meta: r(q('.gpmeta')), mrow: cs(q('.gpmrow')), mrowB: cs(q('.gpmrow b')),
    hist: r(q('.gphist')),
    grid: r(q('.gpgrid')), cellBig: r(q('.gpcell.big')), cellSm: r(q('.gpcell.sm')),
    cellBigCss: cs(q('.gpcell.big'), ['padding','border-radius','background-color','border','height','width','margin']),
    cellSmCss: cs(q('.gpcell.sm'), ['padding','height','width','margin']),
    net: r(q('.gpnet')), netCss: cs(q('.gpnet')),
    shade: getComputedStyle(q('.gpshade')).backgroundImage,
    labCss: cs(q('.gplab')), bigBCss: cs(q('.gpcell.big b')), smBCss: cs(q('.gpcell.sm b')),
  };
  gp.style.display = 'none'; mp.style.display = od;

  // 待机屏
  const sb = q('#sb'); sb.style.display = 'block';
  d.sb = {
    root: r(sb), rootCss: cs(sb, ['background-image','background-color','color']),
    wrap: r(q('.sbwrap')), wrapCss: cs(q('.sbwrap'), ['display','align-items','justify-content','flex-direction']),
    clockBox: r(q('#sbclock')), clockCss: cs(q('#sbclock'), ['font-size','color','letter-spacing','font-family']),
    dateCss: cs(q('.sbdate'), ['font-size','color','letter-spacing','margin']),
    dateBox: r(q('.sbdate')), dateText: q('#sbdate').textContent,
    clockHtml: q('#sbclock').outerHTML.slice(0, 1600),
  };
  sb.style.display = 'none';

  d.sbCss = null;
  // 待机屏的 CSS 规则（翻转卡片尺寸）
  const sbRules = [];
  for (const ss of document.styleSheets) {
    let rules; try { rules = ss.cssRules; } catch (e) { continue; }
    for (const ru of rules) if (ru.selectorText && /#sb|\.sbd|\.sbf/.test(ru.selectorText)) sbRules.push(ru.cssText.slice(0, 300));
  }
  d.sbRules = sbRules.slice(0, 40);
  return d;
})()
