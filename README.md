# PF1007L kitchen hub

Light kitchen screen for an AEEZO PF1007L photo frame. It shows a clock in Europe/London, York weather, Tado room temperatures, and the next shared calendar events.

The page started from [wesbos/photo-frame-dashboard](https://github.com/wesbos/photo-frame-dashboard) (MIT). This repo is the kitchen hub on top of that app.

## What is here

- `dashboard/` is the page. `npm run build` from that directory writes `dist/`.
- `dashboard/kiosk/` is the Home HQ app. `HubData` answers `/api/tado`, `/api/weather`, and `/api/calendar` inside the frame at `http://127.0.0.1:8765/`. The temperature buttons do not change a setpoint.
- `bridge/` is the laptop copy of that same read-only data. `login.py` writes a Tado `token.json`. `calendar_sync.py` writes `calendar.json` from an export whose events are already marked shared. `serve.py` only reads those files.

The scripts in `bridge/` use the paths on this machine under `/home/scott/pf1007l-setup/`.

## Left out on purpose

Tado tokens, the household calendar file, the WebView package, the launcher, the JDK, and the Android SDK are not in this repo. Keep `token.json` and `calendar.json` on the machine that uses them, mode `0600`.
