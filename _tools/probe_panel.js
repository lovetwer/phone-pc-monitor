(function(){
  var m = document.getElementById('musicp'); if (m) m.style.display = 'none';
  var g = document.getElementById('gamep'); if (g) g.style.display = 'none';
  var s = document.getElementById('stage');
  var r = s.getBoundingClientRect();
  var out = { stage: [r.left, r.top, r.width, r.height] };
  ['.bezel', '.rail-bar', '.s.gauge', '.discwrap'].forEach(function(sel, i) {
    var e = document.querySelector(sel);
    if (e) { var b = e.getBoundingClientRect(); out['sel' + i] = [b.left, b.top, b.width, b.height, getComputedStyle(e).boxShadow]; }
  });
  return out;
})()
