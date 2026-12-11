#!/usr/bin/env python3
"""One-shot Tado device login.

Prints SIGN_IN with the approval URL, then TOKEN_SAVED, EXPIRED, or DENIED.
The device code and the tokens are never printed.
"""
from __future__ import annotations

import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve  # noqa: E402


def main():
    os.umask(0o077)
    code, body = serve.http_json(
        'https://login.tado.com/oauth2/device_authorize',
        {
            'client_id': serve.CLIENT_ID,
            'scope': 'offline_access',
        },
    )
    if code not in (200, 201) or not isinstance(body, dict) or not body.get('device_code'):
        err = body.get('error') if isinstance(body, dict) else ''
        print('FAILED authorize %s' % (err or code), flush=True)
        return 1
    user_code = body.get('user_code') or ''
    url = body.get('verification_uri_complete') or (
        'https://login.tado.com/oauth2/device?user_code=' + user_code
    )
    if not user_code or 'login.tado.com' not in url:
        print('FAILED authorize url', flush=True)
        return 1
    print('SIGN_IN url=%s code=%s' % (url, user_code), flush=True)
    try:
        expires_in = int(body.get('expires_in') or 300)
        interval = max(5, int(body.get('interval') or 5))
    except (TypeError, ValueError):
        expires_in, interval = 300, 5
    deadline = time.time() + max(30, expires_in) - 2
    device_code = body['device_code']
    while time.time() < deadline:
        time.sleep(interval)
        status, token = serve.http_json(
            serve.TOKEN_URL,
            {
                'client_id': serve.CLIENT_ID,
                'device_code': device_code,
                'grant_type': 'urn:ietf:params:oauth:grant-type:device_code',
            },
        )
        err = token.get('error') if isinstance(token, dict) else ''
        if err == 'authorization_pending':
            continue
        if err == 'slow_down':
            interval += 5
            continue
        if err == 'access_denied':
            print('DENIED', flush=True)
            return 1
        if err == 'expired_token':
            print('EXPIRED', flush=True)
            return 1
        if isinstance(token, dict) and token.get('access_token') and token.get('refresh_token'):
            serve.save_token(token)
            print('TOKEN_SAVED', flush=True)
            return 0
        print('FAILED token %s' % (err or status), flush=True)
        return 1
    print('EXPIRED', flush=True)
    return 1


if __name__ == '__main__':
    sys.exit(main())
