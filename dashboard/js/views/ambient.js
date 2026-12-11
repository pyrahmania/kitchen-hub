// Ambient (idle photo frame) and Night (dim red clock) overlays.
(function () {
  'use strict';
  var D = window.DATA, $ = App.$;
  var amb = { show: null }, shiftTimer = null;

  function deg(n) {
    var v = Math.round(Number(n) * 10) / 10;
    if (!isFinite(v)) return '–';
    return Math.abs(v - Math.round(v)) < 0.05 ? String(Math.round(v)) : v.toFixed(1);
  }

  function tadoRooms() {
    var t = App.tado;
    return t && Array.isArray(t.rooms) ? t.rooms : [];
  }

  function ambientRooms(rooms) {
    return '<div class="amb-rooms">' + rooms.map(function (r) {
      var hot = Number(r.heating) > 0;
      return '<div class="amb-room' + (hot ? ' is-heat' : '') + '"><b>' + App.esc(r.name || 'Room') + '</b><span class="num">' + deg(r.celsius) + '°</span>' +
        (hot ? '<small>Heating</small>' : '') + '</div>';
    }).join('') + '</div>';
  }

  function yorkLine(size) {
    var y = App.york;
    if (!y || !y.ok || y.temp == null) return '';
    return '<div class="amb-wx">' + App.icon(y.cond || 'cloud', size) + '<span class="num">' + deg(y.temp) + '°</span><small>York · ' + App.esc(y.label || '') + '</small></div>';
  }

  function ambientInfo() {
    var n = App.now(), next = App.nextEvent();
    var rooms = tadoRooms();
    var york = yorkLine(40);
    var side = (york || '') + (rooms.length ? ambientRooms(rooms) : (york ? '' : '<div class="amb-wx"><span class="num">–°</span><small>York</small></div>'));
    return '<div class="amb-clock"><div class="amb-time num">' + App.fmt.time(n, false) + '</div>' +
      '<div class="amb-date">' + App.fmt.day(n) + ', ' + App.fmt.month(n) + ' ' + n.getDate() + '</div></div>' +
      '<div class="amb-right">' + side +
      (next ? '<div class="amb-next" style="' + App.pstyle(App.evColor(next)) + '"><i></i>' + App.esc(next.title) + ' · ' + App.fmt.time(next.start) + '</div>' : '') +
      '<div class="amb-who">' + D.people.map(function (p) { return App.avatar(p, 34, p.home ? '' : 'avatar--away'); }).join('') + '</div>' +
      '</div>';
  }
  function nightInfo() {
    var n = App.now(), tomorrow = App.addDays(n, n.getHours() < 6 ? 0 : 1);
    var first = App.timedOn(tomorrow)[0], rooms = tadoRooms(), y = App.york;
    var lead = (y && y.ok && y.temp != null)
      ? (App.icon(y.cond || 'cloud', 26) + ' ' + deg(y.temp) + '° York · ')
      : '';
    var roomsHtml = rooms.length ? '<div class="nt-rooms">' + rooms.map(function (r) {
      return '<span><b>' + App.esc(r.name || 'Room') + '</b> ' + deg(r.celsius) + '°</span>';
    }).join('') + '</div>' : '';
    return '<div class="nt-time num">' + App.fmt.time(n, false) + '</div>' +
      '<div class="nt-line">' + lead + (first ? 'First up ' + App.fmt.rel(first.start).toLowerCase() + ': <b>' + App.esc(first.title) + '</b> ' + App.fmt.time(first.start) + (D.people.length && first.people[0] ? ' · ' + App.person(first.people[0]).name : '') : 'Nothing early tomorrow') + '</div>' +
      roomsHtml +
      '<div class="nt-lock">' + App.fmt.day(n) + ', ' + App.fmt.month(n) + ' ' + n.getDate() + '</div>';
  }

  function paint() {
    if (App.mode === 'ambient') $('#ambient .amb-info').innerHTML = ambientInfo();
    if (App.mode === 'night') $('#night .nt-inner').innerHTML = nightInfo();
  }

  // Nudge static content a few px every minute so nothing sits still for hours (image retention)
  function pixelShift() {
    var x = Math.round(Math.random() * 8 - 4), y = Math.round(Math.random() * 8 - 4);
    App.$$('.amb-info, .nt-inner').forEach(function (el) { el.style.transform = 'translate(' + x + 'px,' + y + 'px)'; });
  }

  App.on('ready', function () {
    $('#ambient').innerHTML = '<div class="amb-stage"></div><div class="amb-scrim"></div><div class="amb-info"></div>';
    $('#night').innerHTML = '<div class="nt-inner"></div>';
    amb.show = new App.Slideshow($('#ambient .amb-stage'), { layout: 'cover', captions: false, interval: 14000 });
    $('#ambient').addEventListener('click', function () { App.setMode('day'); App.go('home'); });
    $('#night').addEventListener('click', function () { App.setMode('nightdash'); });
  });

  App.on('mode', function (m) {
    clearInterval(shiftTimer);
    if (m === 'ambient') { amb.show.start(); paint(); shiftTimer = setInterval(pixelShift, 60000); }
    else amb.show.stop();
    if (m === 'night') { paint(); shiftTimer = setInterval(pixelShift, 60000); }
    App.resetIdle();
  });
  App.on('minute', paint);
  App.on('data', paint);
  App.on('tado', paint);
  App.on('york', paint);
})();
