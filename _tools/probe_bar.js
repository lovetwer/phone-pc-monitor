(function(){
  var m = document.getElementById('musicp'); if (m) m.style.display = 'none';
  var g = document.getElementById('gamep'); if (g) g.style.display = 'none';
  function info(id) {
    var e = document.getElementById(id);
    if (!e) return null;
    var b = e.getBoundingClientRect(), s = getComputedStyle(e);
    var p = e.parentElement, pb = p.getBoundingClientRect(), ps = getComputedStyle(p);
    return { el: [b.left, b.top, b.width, b.height], elRadius: s.borderRadius,
             elBg: s.backgroundImage.slice(0, 60), elMinW: s.minWidth,
             mask: s.maskImage || s.webkitMaskImage,
             rail: [pb.left, pb.top, pb.width, pb.height], railRadius: ps.borderRadius,
             railBg: ps.backgroundColor, railClass: p.className };
  }
  var out = { cpu: info('cpubar'), gpu: info('gpubar'), swap: info('swapbar') };
  var sw = document.querySelector('.swaprow');
  if (sw) { var bb = sw.getBoundingClientRect(); out.swaprow = [bb.left, bb.top, bb.width, bb.height]; }
  var lab = sw && sw.querySelector('.sub');
  if (lab) { var lb = lab.getBoundingClientRect(); out.swaplab = [lb.left, lb.top, lb.width, lb.height]; }
  var sv = document.getElementById('swapv');
  if (sv) { var vb = sv.getBoundingClientRect(); out.swapv = [vb.left, vb.top, vb.width, vb.height]; }
  return out;
})()
