#!/usr/bin/env python3
"""Turn a stripped calendar export into calendar.json.

The export is a list of events with display fields only. Keep an event only
when shared is true: both people are on the invite. This refuses to replace
the live cache when the result is empty or contains a private marker.
"""
from __future__ import annotations

import json
import os
import sys
import time
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

LON = ZoneInfo('Europe/London')
OUT = Path('/home/scott/pf1007l-setup/tado/calendar.json')
MIN_EVENTS = 1


def london(raw):
    text = str(raw)
    if 'T' not in text:
        year, month, day = [int(part) for part in text[:10].split('-')]
        return datetime(year, month, day, tzinfo=LON)
    if text.endswith('Z'):
        text = text.replace('Z', '+00:00')
    moment = datetime.fromisoformat(text)
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=LON)
    return moment.astimezone(LON)


def stamp(moment):
    return moment.strftime('%Y-%m-%dT%H:%M')


def clean_id(value):
    text = str(value or '')
    allowed = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-'
    if not text or any(ch not in allowed for ch in text):
        return ''
    return text[:120]


def convert(event):
    if event.get('status') not in (None, '', 'confirmed'):
        return None
    if event.get('shared') is not True:
        return None
    title = str(event.get('title') or event.get('summary') or '').strip()
    if not title or '@' in title or 'premium Training' in title:
        return None
    eid = clean_id(event.get('id') or event.get('event_id'))
    if not eid:
        return None
    start = london(event.get('start') or event.get('start_time'))
    end = london(event.get('end') or event.get('end_time'))
    all_day = bool(event.get('all_day') or event.get('allDay')) or 'T' not in str(event.get('start') or event.get('start_time'))
    if not all_day and (end - start) >= timedelta(hours=18):
        all_day = True
    if all_day:
        start = start.replace(hour=0, minute=0, second=0, microsecond=0)
        if end.hour == 0 and end.minute == 0 and end.second == 0:
            end = end.replace(microsecond=0)
        else:
            end = end.replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)
    loc = str(event.get('loc') or event.get('location') or '').strip()
    if not loc or '@' in loc or loc.lower().startswith('http') or 'meet.google' in loc.lower():
        loc = ''
    cal = str(event.get('cal') or 'Scott')[:24]
    return {
        'id': eid,
        'title': title[:180],
        'start': stamp(start),
        'end': stamp(end),
        'allDay': all_day,
        'loc': loc[:120],
        'cal': cal,
    }


def main():
    source = Path(sys.argv[1])
    data = json.loads(source.read_text(encoding='utf-8'))
    rows = data.get('events') if isinstance(data, dict) else data
    chosen = []
    seen = set()
    for event in rows or []:
        if not isinstance(event, dict):
            continue
        item = convert(event)
        if not item or item['id'] in seen:
            continue
        seen.add(item['id'])
        chosen.append(item)
    chosen.sort(key=lambda item: (item['start'], item['title']))
    if len(chosen) < MIN_EVENTS:
        print('KEEP existing cache; new list has %s events' % len(chosen))
        return 1
    payload = {'ok': True, 'updated': int(time.time()), 'events': chosen}
    raw = json.dumps(payload, ensure_ascii=False, separators=(',', ':'))
    lowered = raw.lower()
    for banned in ('@', 'http', 'gmail', 'webcal', 'meet.google'):
        if banned in lowered:
            print('KEEP existing cache; private marker in output')
            return 1
    tmp = OUT.with_suffix('.json.tmp')
    tmp.write_text(raw + '\n', encoding='utf-8')
    os.chmod(tmp, 0o600)
    tmp.replace(OUT)
    os.chmod(OUT, 0o600)
    print('REPLACED %s events' % len(chosen))
    return 0


if __name__ == '__main__':
    sys.exit(main())
