'use strict';

const config = require('./config');

/**
 * Fire a request to another internal service. Used for best-effort side effects
 * (e.g. telling the notification service something happened). Never throws.
 */
async function callInternal(baseUrl, path, body, log) {
  if (!baseUrl) return null;
  try {
    const res = await fetch(new URL(path, baseUrl), {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'x-internal-token': config.internalToken },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(3000),
    });
    if (!res.ok) log?.warn({ status: res.status, path }, 'internal call failed');
    return res.ok ? res.json().catch(() => null) : null;
  } catch (err) {
    log?.warn({ err: err.message, path }, 'internal call error');
    return null;
  }
}

module.exports = { callInternal };
