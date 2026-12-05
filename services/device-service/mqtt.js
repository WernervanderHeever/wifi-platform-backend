'use strict';

const mqtt = require('mqtt');
const config = require('../../shared/lib/config');

/**
 * Optional MQTT connection. If MQTT_URL is empty (e.g. local dev without a broker),
 * returns a no-op client and routers fall back to polling GET /commands.
 */
function connectMqtt(url, log) {
  if (!url) {
    log.info('MQTT_URL not set; command push disabled, routers must poll');
    return { publish: () => false, close: async () => {} };
  }
  const client = mqtt.connect(url, {
    username: config.optional('MQTT_USERNAME', undefined),
    password: config.optional('MQTT_PASSWORD', undefined),
    reconnectPeriod: 5000,
  });
  client.on('connect', () => log.info('connected to MQTT broker'));
  client.on('error', (err) => log.warn({ err: err.message }, 'MQTT error'));
  return {
    publish(topic, message) {
      if (!client.connected) return false;
      client.publish(topic, JSON.stringify(message), { qos: 1 });
      return true;
    },
    close: () => client.endAsync(),
  };
}

module.exports = { connectMqtt };
