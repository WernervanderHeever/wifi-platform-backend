'use strict';

const pino = require('pino');
const config = require('./config');

function createLogger(service) {
  return pino({
    name: service,
    level: config.logLevel,
    // Never write secrets or personal data to logs.
    redact: {
      paths: [
        'req.headers.authorization',
        'req.headers["x-device-key"]',
        'req.headers["x-internal-token"]',
        '*.otp',
        '*.password',
        '*.phone',
      ],
      censor: '[redacted]',
    },
  });
}

module.exports = { createLogger };
