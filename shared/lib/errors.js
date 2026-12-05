'use strict';

class HttpError extends Error {
  constructor(status, message, code) {
    super(message);
    this.status = status;
    this.code = code || 'error';
  }
}

const badRequest = (msg, code = 'bad_request') => new HttpError(400, msg, code);
const unauthorized = (msg = 'Authentication required', code = 'unauthorized') => new HttpError(401, msg, code);
const forbidden = (msg = 'Not allowed', code = 'forbidden') => new HttpError(403, msg, code);
const notFound = (msg = 'Not found', code = 'not_found') => new HttpError(404, msg, code);
const conflict = (msg, code = 'conflict') => new HttpError(409, msg, code);
const tooMany = (msg = 'Too many requests', code = 'rate_limited') => new HttpError(429, msg, code);

/** Wrap an async route handler so rejected promises reach the error middleware. */
const asyncHandler = (fn) => (req, res, next) => Promise.resolve(fn(req, res, next)).catch(next);

module.exports = { HttpError, badRequest, unauthorized, forbidden, notFound, conflict, tooMany, asyncHandler };
