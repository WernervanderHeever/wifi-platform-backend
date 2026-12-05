'use strict';

const Redis = require('ioredis');
const config = require('./config');

let client;

function getRedis() {
  if (!client) {
    client = new Redis(config.redisUrl, {
      maxRetriesPerRequest: 3,
      lazyConnect: false,
    });
    client.on('error', (err) => {
      process.emitWarning(`Redis error: ${err.message}`);
    });
  }
  return client;
}

async function close() {
  if (client) {
    await client.quit().catch(() => client.disconnect());
    client = undefined;
  }
}

module.exports = { getRedis, close };
