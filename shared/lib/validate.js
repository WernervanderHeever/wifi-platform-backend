'use strict';

const Joi = require('joi');
const { badRequest } = require('./errors');

/** Validate req[source] against a Joi schema and replace it with the cleaned value. */
function validate(schema, source = 'body') {
  return (req, _res, next) => {
    const { error, value } = schema.validate(req[source], { abortEarly: false, stripUnknown: true });
    if (error) {
      return next(badRequest(error.details.map((d) => d.message).join('; '), 'validation_error'));
    }
    if (source === 'query') {
      // req.query is a getter in newer Express versions; copy values over instead.
      Object.keys(req.query).forEach((k) => delete req.query[k]);
      Object.assign(req.query, value);
    } else {
      req[source] = value;
    }
    return next();
  };
}

// South African mobile numbers, normalised to E.164 (+27XXXXXXXXX).
const saPhone = Joi.string()
  .trim()
  .replace(/[\s-]/g, '')
  .pattern(/^(\+27|27|0)[6-8]\d{8}$/)
  .custom((v) => `+27${v.replace(/^(\+27|27|0)/, '')}`)
  .messages({ 'string.pattern.base': 'phone must be a valid South African mobile number' });

module.exports = { Joi, validate, saPhone };
