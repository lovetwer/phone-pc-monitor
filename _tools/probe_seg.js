(function(){
  var m = document.getElementById('musicp'); if (m) m.style.display = 'none';
  var g = document.getElementById('gamep'); if (g) g.style.display = 'none';
  ['cpubar','gpubar','swapbar'].forEach(function(id){
    var e = document.getElementById(id);
    if (e) { e.style.transition = 'none'; }
  });
  var c = document.getElementById('cpubar'); if (c) c.style.width = '40%';
  var gp = document.getElementById('gpubar'); if (gp) gp.style.width = '5%';
  var out = {};
  ['.rail', '#cpubar', '#gpubar'].forEach(function(sel, i) {
    var e = document.querySelector(sel);
    if (e) { var b = e.getBoundingClientRect(); out['r' + i] = [b.left, b.top, b.width, b.height,
      getComputedStyle(e).borderRadius, getComputedStyle(e).maskImage || getComputedStyle(e).webkitMaskImage]; }
  });
  var sw = document.querySelector('.swaprow');
  if (sw) { var bb = sw.getBoundingClientRect(); out.swap = [bb.left, bb.top, bb.width, bb.height]; }
  return out;
})()
