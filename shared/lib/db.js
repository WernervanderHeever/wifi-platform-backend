'use strict';

const { Pool } = require('pg');
const config = require('./config');

let pool;

function getPool() {
  if (!pool) {
    pool = new Pool({
      ...config.db,
      idleTimeoutMillis: 30_000,
      connectionTimeoutMillis: 5_000,
    });
    // An idle client erroring (e.g. Postgres restart) must not crash the process.
    pool.on('error', (err) => {
      process.emitWarning(`Postgres pool error: ${err.message}`);
    });
  }
  return pool;
}

function query(text, params) {
  return getPool().query(text, params);
}

/** Run fn(client) inside a transaction; rolls back on any thrown error. */
async function withTransaction(fn) {
  const client = await getPool().connect();
  try {
    await client.query('BEGIN');
    const result = await fn(client);
    await client.query('COMMIT');
    return result;
  } catch (err) {
    await client.query('ROLLBACK').catch(() => {});
    throw err;
  } finally {
    client.release();
  }
}

async function close() {
  if (pool) {
    await pool.end();
    pool = undefined;
  }
}

module.exports = { query, withTransaction, getPool, close };
