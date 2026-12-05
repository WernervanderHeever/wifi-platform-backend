'use strict';

// Billing: commuters buy data bundles through Paystack (ZAR).
// Prices live on the server; the client only says WHICH bundle, never how much to pay.

const crypto = require('node:crypto');
const config = require('../../shared/lib/config');
const db = require('../../shared/lib/db');
const { createService } = require('../../shared/lib/service');
const { Joi, validate } = require('../../shared/lib/validate');
const { requireUser } = require('../../shared/lib/auth');
const { asyncHandler, unauthorized, HttpError } = require('../../shared/lib/errors');

const PAYSTACK_SECRET = config.optional('PAYSTACK_SECRET_KEY', '');
const PAYSTACK_BASE = config.optional('PAYSTACK_BASE_URL', 'https://api.paystack.co');
const PAYSTACK_CALLBACK_URL = config.optional('PAYSTACK_CALLBACK_URL', '');

const MB = 1024 * 1024;
const BUNDLES = {
  '100MB': { bytes: 100 * MB, amountCents: 500 },     // R5
  '500MB': { bytes: 500 * MB, amountCents: 2000 },    // R20
  '1GB': { bytes: 1024 * MB, amountCents: 3500 },     // R35
};

const svc = createService('billing-service', { rawBody: true });
const { app, log } = svc;

app.get('/bundles', (_req, res) => {
  res.json({
    currency: 'ZAR',
    bundles: Object.entries(BUNDLES).map(([id, b]) => ({ id, bytes: b.bytes, amountCents: b.amountCents })),
  });
});

app.post(
  '/bundles/purchase',
  requireUser(),
  validate(Joi.object({
    bundleId: Joi.string().valid(...Object.keys(BUNDLES)).required(),
    email: Joi.string().email().required(), // Paystack requires an email for the receipt
  })),
  asyncHandler(async (req, res) => {
    const bundle = BUNDLES[req.body.bundleId];
    const reference = `twf_${crypto.randomUUID().replace(/-/g, '')}`;
    await db.query(
      `INSERT INTO transactions (user_id, reference, kind, amount_cents, metadata)
       VALUES ($1, $2, 'data_bundle', $3, $4)`,
      [req.user.id, reference, bundle.amountCents, { bundleId: req.body.bundleId, bytes: bundle.bytes }],
    );

    if (!PAYSTACK_SECRET) {
      if (config.isProd) throw new HttpError(503, 'Payments are not configured', 'payments_unavailable');
      log.warn('PAYSTACK_SECRET_KEY not set; returning a fake checkout URL (development only)');
      return res.status(201).json({ reference, authorizationUrl: null, devMode: true });
    }

    const failProvider = async (detail) => {
      log.error(detail, 'paystack initialize failed');
      await db.query(`UPDATE transactions SET status = 'failed' WHERE reference = $1`, [reference]);
      throw new HttpError(502, 'Payment provider error', 'payment_provider_error');
    };

    let psRes;
    try {
      psRes = await fetch(`${PAYSTACK_BASE}/transaction/initialize`, {
      method: 'POST',
      headers: { authorization: `Bearer ${PAYSTACK_SECRET}`, 'content-type': 'application/json' },
      body: JSON.stringify({
        email: req.body.email,
        amount: bundle.amountCents, // Paystack uses the smallest unit (cents)
        currency: 'ZAR',
        reference,
        ...(PAYSTACK_CALLBACK_URL && { callback_url: PAYSTACK_CALLBACK_URL }),
        metadata: { userId: req.user.id, bundleId: req.body.bundleId },
      }),
        signal: AbortSignal.timeout(10_000),
      });
    } catch (err) {
      // Network failure or timeout reaching Paystack.
      return failProvider({ err: err.message });
    }
    const body = await psRes.json().catch(() => ({}));
    if (!psRes.ok || !body.status) return failProvider({ status: psRes.status, message: body.message });
    return res.status(201).json({ reference, authorizationUrl: body.data.authorization_url });
  }),
);

/**
 * Credit a successful payment exactly once. Safe to call repeatedly with the same reference
 * (Paystack retries webhooks), because only a 'pending' row can move to 'success'.
 */
async function settleTransaction(reference, paidAmountCents, currency) {
  return db.withTransaction(async (client) => {
    const { rows } = await client.query(
      `SELECT * FROM transactions WHERE reference = $1 FOR UPDATE`,
      [reference],
    );
    const tx = rows[0];
    if (!tx) return { status: 'unknown_reference' };
    if (tx.status !== 'pending') return { status: 'already_processed' };
    if (Number(paidAmountCents) !== Number(tx.amount_cents) || currency !== tx.currency) {
      await client.query(
        `UPDATE transactions SET status = 'failed', metadata = metadata || $2 WHERE id = $1`,
        [tx.id, { failure: 'amount_mismatch', paidAmountCents, currency }],
      );
      return { status: 'amount_mismatch' };
    }
    await client.query(`UPDATE transactions SET status = 'success', settled_at = now() WHERE id = $1`, [tx.id]);
    await client.query(
      `INSERT INTO user_data_credits (user_id, bytes_balance) VALUES ($1, $2)
       ON CONFLICT (user_id) DO UPDATE SET bytes_balance = user_data_credits.bytes_balance + $2, updated_at = now()`,
      [tx.user_id, tx.metadata.bytes],
    );
    return { status: 'credited' };
  });
}

app.post(
  '/webhooks/paystack',
  asyncHandler(async (req, res) => {
    const signature = req.headers['x-paystack-signature'];
    if (!PAYSTACK_SECRET || !signature || !req.rawBody) throw unauthorized('Bad signature', 'bad_signature');
    const expected = crypto.createHmac('sha512', PAYSTACK_SECRET).update(req.rawBody).digest('hex');
    const a = Buffer.from(expected);
    const b = Buffer.from(String(signature));
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) throw unauthorized('Bad signature', 'bad_signature');

    const { event, data } = req.body;
    if (event === 'charge.success' && data?.reference) {
      const result = await settleTransaction(data.reference, data.amount, data.currency);
      log.info({ reference: data.reference, result: result.status }, 'paystack charge.success');
    }
    // Always 200 for a valid signature so Paystack stops retrying.
    res.sendStatus(200);
  }),
);

app.get(
  '/me/balance',
  requireUser(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query('SELECT bytes_balance FROM user_data_credits WHERE user_id = $1', [req.user.id]);
    res.json({ bytesBalance: Number(rows[0]?.bytes_balance ?? 0) });
  }),
);

app.get(
  '/me/transactions',
  requireUser(),
  asyncHandler(async (req, res) => {
    const { rows } = await db.query(
      `SELECT reference, kind, amount_cents, currency, status, created_at, settled_at
       FROM transactions WHERE user_id = $1 ORDER BY created_at DESC LIMIT 50`,
      [req.user.id],
    );
    res.json({ transactions: rows });
  }),
);

module.exports = svc;
module.exports.settleTransaction = settleTransaction;
if (require.main === module) svc.start();
