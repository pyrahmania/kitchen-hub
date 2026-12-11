#!/usr/bin/env python3
"""Serve the dashboard, a read-only Tado snapshot, York weather, and a calendar cache.

The frame reaches this through adb reverse. Tokens stay in token.json (mode 0600).
Nothing here changes a Tado setpoint or a calendar event. calendar.json is a local
cache the page reads. This process does not call Google.
"""
from __future__ import annotations

import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CLIENT_ID = '1bb50063-6b0c-4d11-bd99-387f4a91cc46'
TOKEN_URL = 'https://login.tado.com/oauth2/token'
API = 'https://my.tado.com/api/v2'
ROOT = Path('/home/scott/pf1007l-setup/tado')
TOKEN = ROOT / 'token.json'
CAL = ROOT / 'calendar.json'
DIST = Path('/home/scott/pf1007l-setup/photo-frame-dashboard/dashboard/dist').resolve()
CACHE_S = 180
HOST = '127.0.0.1'
PORT = 4173

TYPES = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.json': 'application/json',
    '.png': 'image/png',
    '.webmanifest': 'application/manifest+json',
    '.svg': 'image/svg+xml',
    '.woff2': 'font/woff2',
}


class LoginRequired(Exception):
    pass


class RateLimit(Exception):
    pass


class ApiError(Exception):
    pass


def save_token(payload, previous=None):
    refresh = payload.get('refresh_token')
    if not refresh and previous:
        refresh = previous.get('refresh_token')
    access = payload.get('access_token')
    if not access or not refresh:
        raise ApiError('token')
    try:
        expires_in = int(payload.get('expires_in') or 600)
    except (TypeError, ValueError):
        expires_in = 600
    data = {
        'access_token': access,
        'refresh_token': refresh,
        'expires_at': int(time.time()) + max(60, expires_in) - 30,
        'token_type': payload.get('token_type') or 'Bearer',
    }
    ROOT.mkdir(mode=0o700, exist_ok=True)
    os.chmod(ROOT, 0o700)
    tmp = TOKEN.with_suffix('.json.tmp')
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, 'w') as handle:
        json.dump(data, handle)
        handle.write('\n')
    os.chmod(tmp, 0o600)
    os.replace(tmp, TOKEN)
    os.chmod(TOKEN, 0o600)


def http_json(url, params=None, bearer=None, timeout=20):
    if params:
        url = url + '?' + urllib.parse.urlencode(params)
    data = b'' if params else None
    req = urllib.request.Request(url, data=data, method='POST' if params else 'GET')
    if bearer:
        req.add_header('Authorization', 'Bearer ' + bearer)
    req.add_header('Accept', 'application/json')
    req.add_header('User-Agent', 'homehq-tado/1')
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            raw = res.read()
            code = res.status
    except urllib.error.HTTPError as err:
        raw = err.read()
        code = err.code
    except (urllib.error.URLError, TimeoutError, OSError) as err:
        raise ApiError(type(err).__name__) from None
    try:
        body = json.loads(raw.decode('utf-8')) if raw else {}
    except (UnicodeDecodeError, ValueError):
        body = {}
    return code, body


def room_from(zone, state):
    if not isinstance(zone, dict) or not isinstance(state, dict):
        return None
    sensors = state.get('sensorDataPoints') or {}
    inside = sensors.get('insideTemperature') or {}
    celsius = inside.get('celsius')
    if isinstance(celsius, bool) or not isinstance(celsius, (int, float)):
        return None
    setting = state.get('setting') or {}
    target = setting.get('temperature') or {}
    target_c = target.get('celsius')
    if isinstance(target_c, bool) or not isinstance(target_c, (int, float)):
        target_c = None
    heat = ((state.get('activityDataPoints') or {}).get('heatingPower') or {}).get('percentage')
    if isinstance(heat, bool) or not isinstance(heat, (int, float)):
        heat = 0
    humidity = (sensors.get('humidity') or {}).get('percentage')
    if isinstance(humidity, bool) or not isinstance(humidity, (int, float)):
        humidity = None
    name = zone.get('name') if isinstance(zone.get('name'), str) else 'Room'
    name = ' '.join(name.split())[:80] or 'Room'
    power = setting.get('power')
    return {
        'name': name,
        'celsius': celsius,
        'set': target_c,
        'power': power if power in ('ON', 'OFF') else 'OFF',
        'heating': heat,
        'humidity': humidity,
    }


class Bridge:
    def __init__(self):
        self.lock = threading.Lock()
        self.token = None
        self.mtime = None
        self.refresh_blocked = False
        self.cache = None
        self.cache_until = 0

    def snapshot(self):
        with self.lock:
            tok = self._load_token()
            if tok is None:
                return {'ok': False, 'reason': 'login', 'rooms': []}
            now = time.time()
            if self.cache and now < self.cache_until:
                return self.cache
            try:
                payload = self._fetch(tok)
            except LoginRequired:
                return {'ok': False, 'reason': 'login', 'rooms': []}
            except (RateLimit, ApiError) as err:
                sys.stderr.write('tado error %s\n' % type(err).__name__)
                if self.cache:
                    stale = dict(self.cache)
                    stale['stale'] = True
                    return stale
                return {'ok': False, 'reason': 'error', 'rooms': []}
            self.cache = payload
            self.cache_until = now + CACHE_S
            return payload

    def _load_token(self):
        try:
            mtime = TOKEN.stat().st_mtime
        except FileNotFoundError:
            self.token = None
            self.mtime = None
            return None
        if self.mtime != mtime:
            try:
                self.token = json.loads(TOKEN.read_text())
            except (OSError, ValueError):
                self.token = None
                self.mtime = mtime
                return None
            self.mtime = mtime
            self.refresh_blocked = False
        tok = self.token if isinstance(self.token, dict) else None
        if not tok or not tok.get('access_token') or not tok.get('refresh_token'):
            return None
        if self.refresh_blocked:
            return None
        return tok

    def _access(self, tok):
        if time.time() < float(tok.get('expires_at') or 0) - 30:
            return tok['access_token']
        return self._refresh(tok)

    def _refresh(self, tok):
        code, body = http_json(TOKEN_URL, {
            'client_id': CLIENT_ID,
            'grant_type': 'refresh_token',
            'refresh_token': tok['refresh_token'],
        })
        if not isinstance(body, dict) or not body.get('access_token'):
            err = body.get('error') if isinstance(body, dict) else ''
            if err in ('invalid_grant', 'invalid_token') or code in (400, 401):
                self.refresh_blocked = True
                raise LoginRequired()
            raise ApiError('refresh')
        save_token(body, previous=tok)
        self.token = json.loads(TOKEN.read_text())
        self.mtime = TOKEN.stat().st_mtime
        self.refresh_blocked = False
        return self.token['access_token']

    def _get(self, path, access):
        code, body = http_json(API + path, bearer=access)
        if code == 401:
            raise LoginRequired()
        if code == 429:
            raise RateLimit()
        if code != 200 or not isinstance(body, (dict, list)):
            raise ApiError('http')
        return body

    def _fetch(self, tok):
        access = self._access(tok)
        try:
            me = self._get('/me', access)
        except LoginRequired:
            access = self._refresh(self.token)
            me = self._get('/me', access)
        homes = me.get('homes') if isinstance(me, dict) else None
        if not isinstance(homes, list) or not homes or not isinstance(homes[0], dict):
            return {'ok': True, 'home': '', 'updated': int(time.time()), 'rooms': []}
        home = homes[0]
        home_id = home.get('id')
        name = home.get('name') if isinstance(home.get('name'), str) else ''
        zones = self._get('/homes/%s/zones' % home_id, access)
        if isinstance(zones, dict):
            zones = zones.get('zones') or []
        if not isinstance(zones, list):
            zones = []
        rooms = []
        for zone in zones:
            if not isinstance(zone, dict) or zone.get('id') is None:
                continue
            try:
                state = self._get('/homes/%s/zones/%s/state' % (home_id, zone['id']), access)
            except LoginRequired:
                access = self._refresh(self.token)
                state = self._get('/homes/%s/zones/%s/state' % (home_id, zone['id']), access)
            room = room_from(zone, state)
            if room:
                rooms.append(room)
        sys.stderr.write('tado rooms %d\n' % len(rooms))
        return {
            'ok': True,
            'home': ' '.join(name.split())[:80],
            'updated': int(time.time()),
            'rooms': rooms,
        }


BRIDGE = Bridge()

# York, England. The first Open-Meteo match for York in GB, not Yorkley or York Town.
YORK_LAT = 53.95763
YORK_LON = -1.08271
YORK_URL = 'https://api.open-meteo.com/v1/forecast'
WEATHER_CACHE_S = 30 * 60


def weather_cond(code, hour):
    try:
        code = int(code)
    except (TypeError, ValueError):
        return 'cloud', 'Unknown'
    if code == 0:
        cond, label = 'sun', 'Clear'
    elif code == 1:
        cond, label = 'partly', 'Mainly clear'
    elif code == 2:
        cond, label = 'partly', 'Partly cloudy'
    elif code == 3:
        cond, label = 'cloud', 'Overcast'
    elif code in (45, 48):
        cond, label = 'cloud', 'Fog'
    elif code in (51, 53, 55, 56, 57):
        cond, label = 'rain', 'Drizzle'
    elif code in (61, 63, 80, 81):
        cond, label = 'rain', 'Rain'
    elif code in (65, 82):
        cond, label = 'rain', 'Heavy rain'
    elif code in (66, 67):
        cond, label = 'rain', 'Freezing rain'
    elif code in (71, 73, 75, 77, 85, 86):
        cond, label = 'cloud', 'Snow'
    elif code in (95, 96, 99):
        cond, label = 'rain', 'Thunder'
    else:
        cond, label = 'cloud', 'Cloudy'
    if cond == 'sun' and (hour >= 22 or hour < 6):
        return 'moon', 'Clear'
    return cond, label


def _hour_label(hour, now_hour):
    if hour == now_hour:
        return 'Now'
    suffix = 'p' if hour >= 12 else 'a'
    h12 = hour % 12 or 12
    return '%d%s' % (h12, suffix)


def _num(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return int(round(value))


def york_from(payload, now):
    if not isinstance(payload, dict):
        raise ApiError('weather')
    current = payload.get('current') if isinstance(payload.get('current'), dict) else {}
    temp = _num(current.get('temperature_2m'))
    if temp is None:
        raise ApiError('weather')
    cond, label = weather_cond(current.get('weather_code'), now.hour)
    daily = payload.get('daily') if isinstance(payload.get('daily'), dict) else {}
    highs = daily.get('temperature_2m_max') if isinstance(daily.get('temperature_2m_max'), list) else []
    lows = daily.get('temperature_2m_min') if isinstance(daily.get('temperature_2m_min'), list) else []
    hourly = payload.get('hourly') if isinstance(payload.get('hourly'), dict) else {}
    times = hourly.get('time') if isinstance(hourly.get('time'), list) else []
    temps = hourly.get('temperature_2m') if isinstance(hourly.get('temperature_2m'), list) else []
    codes = hourly.get('weather_code') if isinstance(hourly.get('weather_code'), list) else []
    pops = hourly.get('precipitation_probability') if isinstance(hourly.get('precipitation_probability'), list) else []
    key = now.strftime('%Y-%m-%dT%H:00')
    start = 0
    for i, stamp in enumerate(times):
        if stamp == key:
            start = i
            break
        if isinstance(stamp, str) and stamp > key:
            start = i
            break
    feels = _num(current.get('apparent_temperature'))
    wind = _num(current.get('wind_speed_10m'))
    hours = []
    for step in (0, 2, 4, 6):
        i = start + step
        if i >= len(times) or i >= len(temps) or i >= len(codes):
            continue
        stamp = times[i]
        hour = now.hour
        if isinstance(stamp, str) and len(stamp) >= 13:
            try:
                hour = int(stamp[11:13])
            except ValueError:
                hour = now.hour
        hcond, _hlabel = weather_cond(codes[i], hour)
        pop = pops[i] if i < len(pops) else 0
        pop_n = _num(pop)
        hours.append({
            'label': 'Now' if step == 0 else '+%dh' % step,
            't': _num(temps[i]),
            'c': hcond,
            'p': pop_n if pop_n is not None else 0,
        })
    rain = hours[0]['p'] if hours else None
    return {
        'ok': True,
        'place': 'York',
        'temp': temp,
        'feels': feels,
        'wind': wind,
        'rain': rain,
        'hi': _num(highs[0]) if highs else None,
        'lo': _num(lows[0]) if lows else None,
        'cond': cond,
        'label': label,
        'hours': hours,
        'updated': int(time.time()),
    }


class YorkWeather:
    def __init__(self):
        self.lock = threading.Lock()
        self.cache = None
        self.cache_until = 0

    def snapshot(self):
        with self.lock:
            now = time.time()
            if self.cache and now < self.cache_until:
                return self.cache
            try:
                payload = self._fetch()
            except ApiError:
                sys.stderr.write('weather error\n')
                if self.cache:
                    stale = dict(self.cache)
                    stale['stale'] = True
                    return stale
                return {'ok': False, 'reason': 'error', 'place': 'York', 'hours': []}
            self.cache = payload
            self.cache_until = now + WEATHER_CACHE_S
            return payload

    def _fetch(self):
        from datetime import datetime
        from zoneinfo import ZoneInfo
        query = urllib.parse.urlencode({
            'latitude': YORK_LAT,
            'longitude': YORK_LON,
            'current': 'temperature_2m,apparent_temperature,weather_code,wind_speed_10m',
            'hourly': 'temperature_2m,precipitation_probability,weather_code',
            'daily': 'temperature_2m_max,temperature_2m_min',
            'timezone': 'Europe/London',
            'forecast_days': 2,
        })
        code, body = http_json(YORK_URL + '?' + query)
        if code != 200:
            raise ApiError('weather')
        london = datetime.now(ZoneInfo('Europe/London'))
        report = york_from(body, london)
        sys.stderr.write('york weather %s\n' % report.get('label'))
        return report


YORK = YorkWeather()


def read_calendar():
    """Return the local cache with only the fields the page draws."""
    try:
        data = json.loads(CAL.read_text(encoding='utf-8'))
    except (OSError, json.JSONDecodeError):
        return {'ok': False, 'updated': None, 'events': []}
    events = []
    if isinstance(data, dict):
        for item in data.get('events') or []:
            if not isinstance(item, dict):
                continue
            eid = str(item.get('id') or '')
            if not eid or any(ch not in 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-' for ch in eid):
                continue
            title = str(item.get('title') or '').strip()
            if not title or '@' in title:
                continue
            start = str(item.get('start') or '')
            end = str(item.get('end') or '')
            if len(start) < 16 or len(end) < 16 or 'T' not in start or 'T' not in end:
                continue
            loc = str(item.get('loc') or '').strip()
            if loc.lower().startswith('http') or '@' in loc:
                loc = ''
            events.append({
                'id': eid[:120],
                'title': title[:180],
                'start': start[:16],
                'end': end[:16],
                'allDay': bool(item.get('allDay')),
                'loc': loc[:120],
                'cal': str(item.get('cal') or '')[:24],
            })
    return {
        'ok': bool(data.get('ok')) if isinstance(data, dict) else False,
        'updated': data.get('updated') if isinstance(data, dict) else None,
        'events': events,
    }


def safe_file(url_path):
    rel = urllib.parse.unquote(url_path or '')
    if rel.startswith('/'):
        rel = rel[1:]
    if rel == '' or rel.endswith('/'):
        rel += 'index.html'
    if '\\' in rel or '\x00' in rel:
        return None
    candidate = (DIST / rel).resolve()
    try:
        candidate.relative_to(DIST)
    except ValueError:
        return None
    if candidate.is_file():
        return candidate
    return None


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        if path == '/api/tado':
            self._json(BRIDGE.snapshot())
            return
        if path == '/api/weather':
            self._json(YORK.snapshot())
            return
        if path == '/api/calendar':
            self._json(read_calendar())
            return
        target = safe_file(path)
        if target is None:
            self.send_error(404)
            return
        raw = target.read_bytes()
        self.send_response(200)
        self.send_header('Content-Type', TYPES.get(target.suffix.lower(), 'application/octet-stream'))
        self.send_header('Content-Length', str(len(raw)))
        if target.name == 'index.html':
            self.send_header('Cache-Control', 'no-store')
        else:
            self.send_header('Cache-Control', 'public, max-age=86400')
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(raw)

    def _json(self, payload):
        raw = json.dumps(payload, separators=(',', ':')).encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(raw)))
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, fmt, *args):
        path = urllib.parse.urlparse(self.path).path
        sys.stderr.write('%s %s\n' % (self.command, path))
        sys.stderr.flush()


def main():
    os.umask(0o077)
    if not (DIST / 'index.html').is_file():
        sys.stderr.write('FAILED missing dashboard build\n')
        return 1
    ROOT.mkdir(mode=0o700, exist_ok=True)
    os.chmod(ROOT, 0o700)
    try:
        httpd = ThreadingHTTPServer((HOST, PORT), Handler)
    except OSError:
        sys.stderr.write('FAILED port %s in use\n' % PORT)
        return 1
    print('LISTENING %s:%s' % (HOST, PORT), flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        return 0
    return 0


if __name__ == '__main__':
    sys.exit(main())
