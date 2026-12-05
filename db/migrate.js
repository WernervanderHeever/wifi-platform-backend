'use strict';

// Applies every db/migrations/*.sql file that hasn't been applied yet, in order,
// each inside its own transaction. Safe to run on every deploy.

const fs = require('node:fs');
const path = require('node:path');
const db = require('../shared/lib/db');

const MIGRATIONS_DIR = path.join(__dirname, 'migrations');

async function migrate({ log = console } = {}) {
  // Advisory lock so two services starting together don't race each other.
  const client = await db.getPool().connect();
  try {
    await client.query('SELECT pg_advisory_lock(727274)');
    await client.query(`CREATE TABLE IF NOT EXISTS schema_migrations (
      name TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())`);
    const { rows } = await client.query('SELECT name FROM schema_migrations');
    const applied = new Set(rows.map((r) => r.name));
    const files = fs.readdirSync(MIGRATIONS_DIR).filter((f) => f.endsWith('.sql')).sort();

    for (const file of files) {
      if (applied.has(file)) continue;
      const sql = fs.readFileSync(path.join(MIGRATIONS_DIR, file), 'utf8');
      log.info(`applying migration ${file}`);
      await client.query('BEGIN');
      try {
        await client.query(sql);
        await client.query('INSERT INTO schema_migrations (name) VALUES ($1)', [file]);
        await client.query('COMMIT');
      } catch (err) {
        await client.query('ROLLBACK');
        throw new Error(`Migration ${file} failed: ${err.message}`);
      }
    }
  } finally {
    await client.query('SELECT pg_advisory_unlock(727274)').catch(() => {});
    client.release();
  }
}

module.exports = { migrate };

if (require.main === module) {
  migrate()
    .then(() => { console.info('migrations complete'); return db.close(); })
    .catch(async (err) => { console.error(err.message); await db.close(); process.exit(1); });
}
