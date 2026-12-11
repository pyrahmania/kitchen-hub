// Home hub: light screen. Clock, York, and room temperatures on the left.
// The right side is the shared schedule. Preset buttons do not change the heating.
(function () {
  'use strict';
  var D = window.DATA, V = { seconds: false, day: true };
  var tado = null, tadoWait = null, york = null, yorkWait = null, calWait = null, calSig = '';

  function deg1(n) {
    var v = Math.round(Number(n) * 10) / 10;
    if (!isFinite(v)) return '–';
    return v.toFixed(1);
  }

  function clockText(n) {
    var h = n.getHours(), m = n.getMinutes();
    var s = (h % 12 || 12) + ':' + (m < 10 ? '0' : '') + m;
    if (V.seconds) {
      var sec = n.getSeconds();
      s += ':' + (sec < 10 ? '0' : '') + sec;
    }
    return s;
  }

  function rooms() {
    return tado && Array.isArray(tado.rooms) ? tado.rooms : [];
  }

  function heatingCount(list) {
    return list.filter(function (r) { return Number(r.heating) > 0; }).length;
  }

  function average(list) {
    if (!list.length) return null;
    var sum = 0;
    for (var i = 0; i < list.length; i++) sum += Number(list[i].celsius);
    return sum / list.length;
  }

  function upcoming() {
    var now = App.now();
    var ads = App.allDayOn(now);
    var timed = D.events.filter(function (e) { return !e.allDay && e.end > now; });
    timed.sort(function (a, b) { return a.start - b.start; });
    return ads.concat(timed).slice(0, 6);
  }

  function holdNote() {
    App.toast('This frame does not change the heating.');
  }

  function syncChrome() {
    var stage = document.getElementById('stage');
    if (!stage) return;
    var on = App.current === 'home';
    stage.classList.toggle('is-hub', on);
    stage.classList.toggle('is-day', on && V.day);
  }

  function paintClock(n) {
    if (!V.el) return;
    var time = V.el.querySelector('.hub-time');
    var am = V.el.querySelector('.hub-ampm');
    var date = V.el.querySelector('.hub-date');
    if (time) time.textContent = clockText(n);
    if (am) am.textContent = App.fmt.ampm(n);
    if (date) date.textContent = App.fmt.dayShort(n) + ', ' + App.fmt.monthShort(n) + ' ' + n.getDate();
  }

  function weatherHtml() {
    if (!york) return '<div class="hub-card hub-note">Checking the forecast.</div>';
    if (!york.ok) return '<div class="hub-card hub-note">York weather did not answer.</div>';
    var bits = [];
    if (york.feels != null) bits.push('Feels ' + york.feels + '°');
    if (york.wind != null) bits.push('Wind ' + york.wind + ' km/h');
    if (york.rain != null) bits.push('Rain ' + york.rain + '%');
    if (york.hi != null && york.lo != null) bits.push('H ' + york.hi + '°  L ' + york.lo + '°');
    var hours = Array.isArray(york.hours) ? york.hours.slice(0, 4) : [];
    return '<div class="hub-card">' +
      '<div class="hub-wx">' + App.icon(york.cond || 'cloud', 54) +
      '<div class="hub-wx-temp">' + (york.temp == null ? '–' : york.temp) + '°</div>' +
      '<div class="hub-wx-copy"><b>' + App.esc(york.label || 'York') + '</b>' +
      '<div class="hub-meta">' + App.esc(bits.join(' · ')) + '</div></div></div></div>' +
      (hours.length ? '<div class="hub-hours">' + hours.map(function (h) {
        return '<div class="hub-hour"><span>' + App.esc(h.label || '') + '</span>' +
          App.icon(h.c || 'cloud', 22) + '<b>' + (h.t == null ? '–' : h.t) + '°</b></div>';
      }).join('') + '</div>' : '') +
      '</div>';
  }

  function thermalHtml() {
    var list = rooms();
    if (!tado) return '<div class="hub-note">Checking Tado.</div>';
    if (!list.length) {
      var say = tado.ok ? 'No room sensors on this Tado home.' : 'Tado did not answer.';
      return '<div class="hub-note">' + say + '</div>';
    }
    var hot = heatingCount(list);
    var avg = average(list);
    var badge = hot
      ? '<div class="hub-badge is-hot">' + hot + (hot === 1 ? ' zone heating' : ' zones heating') + '</div>'
      : '<div class="hub-badge is-ok">All at target</div>';
    var presets = [
      ['home', 'Home'],
      ['boost', 'Boost +2°'],
      ['away', 'Away 16°'],
      ['night', 'Night']
    ];
    return '<div class="hub-avg"><div><div class="num">' + deg1(avg) + '°</div><small>Indoor average</small></div>' + badge + '</div>' +
      '<div class="hub-plan">' + list.map(function (r) {
        var heat = Number(r.heating) > 0;
        return '<div class="hub-zone' + (heat ? ' is-heat' : '') + '"><b>' + App.esc(r.name || 'Room') + '</b><span>' + deg1(r.celsius) + '°</span></div>';
      }).join('') + '</div>' +
      '<div class="hub-presets">' + presets.map(function (p) {
        return '<button class="hub-preset" type="button" data-preset="' + p[0] + '">' + p[1] + '</button>';
      }).join('') + '</div>';
  }

  function whenText(e, now) {
    if (e.allDay) {
      return App.sameDay(e.start, now) ? 'All day' : App.fmt.dayShort(e.start) + ' · All day';
    }
    var day = App.sameDay(e.start, now) ? 'Today' : App.fmt.dayShort(e.start);
    return day + ' · ' + App.fmt.time(e.start);
  }

  function eventsHtml() {
    var now = App.now();
    var list = upcoming();
    if (!list.length) return '<div class="hub-empty">Nothing else scheduled.</div>';
    return list.map(function (e) {
      return '<button class="hub-ev" type="button" data-ev="' + e.id + '">' +
        '<span class="hub-ev-when">' + App.esc(whenText(e, now)) + '</span>' +
        '<span class="hub-ev-title">' + App.esc(e.title) + '</span></button>';
    }).join('');
  }

  function paintClockNow() { paintClock(App.now()); }
  function paintWeather() {
    var el = V.el && V.el.querySelector('.hub-weather');
    if (el) el.innerHTML = weatherHtml();
  }
  function paintThermal() {
    var el = V.el && V.el.querySelector('.hub-thermal');
    if (el) el.innerHTML = thermalHtml();
  }
  function paintEvents() {
    var el = V.el && V.el.querySelector('.hub-events');
    if (el) el.innerHTML = eventsHtml();
  }
  function paint() {
    paintClockNow();
    paintWeather();
    paintThermal();
    paintEvents();
  }

  function scheduleYork(ms) {
    if (yorkWait) clearTimeout(yorkWait);
    yorkWait = setTimeout(loadYork, ms);
  }
  function loadYork() {
    fetch('/api/weather', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (body) {
      york = body && typeof body === 'object' ? body : { ok: false, hours: [] };
      if (!Array.isArray(york.hours)) york.hours = [];
      App.york = york;
      App.emit('york');
      if (V.el && V.el.firstChild) paintWeather();
      scheduleYork(york.ok ? 600000 : 60000);
    }).catch(function () {
      york = { ok: false, reason: 'error', hours: [] };
      App.york = york;
      App.emit('york');
      if (V.el && V.el.firstChild) paintWeather();
      scheduleYork(60000);
    });
  }

  function scheduleTado(ms) {
    if (tadoWait) clearTimeout(tadoWait);
    tadoWait = setTimeout(loadTado, ms);
  }
  function loadTado() {
    fetch('/api/tado', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (body) {
      tado = body && typeof body === 'object' ? body : { ok: false, rooms: [] };
      if (!Array.isArray(tado.rooms)) tado.rooms = [];
      App.tado = tado;
      App.emit('tado');
      if (V.el && V.el.firstChild) paintThermal();
      scheduleTado(tado.ok ? 60000 : 15000);
    }).catch(function () {
      tado = { ok: false, reason: 'error', rooms: [] };
      App.tado = tado;
      App.emit('tado');
      if (V.el && V.el.firstChild) paintThermal();
      scheduleTado(15000);
    });
  }

  function wallDate(value) {
    var m = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/.exec(String(value || ''));
    if (!m) return new Date(NaN);
    return new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], 0);
  }
  function scheduleCal(ms) {
    if (calWait) clearTimeout(calWait);
    calWait = setTimeout(loadCal, ms);
  }
  function loadCal() {
    fetch('/api/calendar', { cache: 'no-store' }).then(function (r) { return r.json(); }).then(function (body) {
      var list = body && Array.isArray(body.events) ? body.events : [];
      var sig = list.map(function (e) { return [e.id, e.title, e.start, e.end, e.allDay ? 1 : 0].join('\t'); }).join('\n');
      if (sig !== calSig) {
        calSig = sig;
        D.events = list.map(function (e) {
          return {
            id: e.id, title: e.title || '', people: [], cal: e.cal || '', loc: e.loc || '',
            allDay: !!e.allDay, start: wallDate(e.start), end: wallDate(e.end)
          };
        }).filter(function (e) { return !isNaN(+e.start) && !isNaN(+e.end); });
        App.calendar = { ok: !!(body && body.ok), count: D.events.length };
        App.emit('data');
        if (App.current === 'calendar') App.rerender();
        else if (V.el && V.el.firstChild && App.current === 'home') paintEvents();
      }
      scheduleCal(body && body.ok ? 300000 : 60000);
    }).catch(function () {
      App.calendar = { ok: false, count: D.events.length };
      scheduleCal(60000);
    });
  }

  function ring(done, total, size) {
    var r = size / 2 - 5, c = 2 * Math.PI * r, f = total ? done / total : 0;
    return '<svg class="ring" width="' + size + '" height="' + size + '" viewBox="0 0 ' + size + ' ' + size + '">' +
      '<circle cx="' + size / 2 + '" cy="' + size / 2 + '" r="' + r + '" class="ring-bg"/>' +
      '<circle cx="' + size / 2 + '" cy="' + size / 2 + '" r="' + r + '" class="ring-fg" stroke-dasharray="' + (c * f) + ' ' + c + '" transform="rotate(-90 ' + size / 2 + ' ' + size / 2 + ')"/></svg>';
  }
  App.ring = ring;

  App.register('home', {
    show: function (el) {
      V.el = el;
      if (!el.firstChild) {
        el.innerHTML = '<div class="hub is-day">' +
          '<section class="hub-left">' +
          '<header class="hub-top"><button class="hub-clock" type="button" data-seconds>' +
          '<div class="hub-time"></div><div class="hub-sub"><span class="hub-ampm"></span><span class="hub-date"></span></div></button>' +
          '<div class="hub-pills"><button class="hub-pill" type="button" data-theme>Night</button>' +
          '<button class="hub-pill" type="button" data-standby>Standby</button></div></header>' +
          '<div class="hub-weather"></div><div class="hub-thermal"></div></section>' +
          '<section class="hub-right"><section class="hub-schedule">' +
          '<header class="hub-head"><span>Coming up</span>' +
          '<button class="hub-pill" type="button" data-go="calendar">Calendar</button></header>' +
          '<div class="hub-events"></div></section></section></div>';
        el.addEventListener('click', function (e) {
          var t;
          if ((t = e.target.closest('[data-seconds]'))) {
            V.seconds = !V.seconds;
            t.classList.toggle('is-seconds', V.seconds);
            paintClockNow();
            return;
          }
          if ((t = e.target.closest('[data-theme]'))) {
            V.day = !V.day;
            var hub = V.el.querySelector('.hub');
            if (hub) hub.classList.toggle('is-day', V.day);
            t.textContent = V.day ? 'Night' : 'Day';
            syncChrome();
            return;
          }
          if (e.target.closest('[data-standby]')) { App.setMode('ambient'); return; }
          if (e.target.closest('[data-preset]')) { holdNote(); return; }
          if ((t = e.target.closest('[data-ev]'))) { App.eventSheet(App.findEvent(t.dataset.ev)); return; }
          if ((t = e.target.closest('[data-go]'))) App.go(t.dataset.go);
        });
      }
      var hub = el.querySelector('.hub');
      if (hub) hub.classList.toggle('is-day', V.day);
      paint();
      syncChrome();
    },
    hide: function () {
      var stage = document.getElementById('stage');
      if (!stage) return;
      stage.classList.remove('is-hub');
      stage.classList.remove('is-day');
    }
  });

  App.on('second', function (n) {
    if (!V.seconds || App.current !== 'home' || !V.el) return;
    var t = V.el.querySelector('.hub-time');
    if (t) t.textContent = clockText(n);
  });
  App.on('minute', function (n) {
    if (!V.el || !V.el.firstChild || App.current !== 'home') return;
    paintClock(n);
    paintEvents();
  });
  App.on('data', function () { if (App.current === 'home' && V.el && V.el.firstChild) paintEvents(); });
  App.on('mode', function (m) { if (m === 'day') syncChrome(); });
  loadTado();
  loadYork();
  loadCal();
})();
