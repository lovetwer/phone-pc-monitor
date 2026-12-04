(function(){
  var m = document.getElementById('musicp'); if (m) m.style.display = 'none';
  var g = document.getElementById('gamep'); if (g) g.style.display = 'none';
  document.documentElement.setAttribute('data-theme', 'dark');
  var f = document.getElementById('fdisc');
  if (f) {
    f.style.display = 'block';
    f.style.left = (888) + 'px';
    f.style.top = (46) + 'px';
    f.classList.add('hasart');
    var im = document.getElementById('fdimg');
    if (im) im.style.display = 'block';
  }
  var out = { theme: document.documentElement.getAttribute('data-theme') };
  ['.bezel', '.rail-bar'].forEach(function(sel, i) {
    var e = document.querySelector(sel);
    if (e) { var b = e.getBoundingClientRect(); out['sel' + i] = [b.left, b.top, b.width, b.height, getComputedStyle(e).boxShadow]; }
  });
  return out;
})()
