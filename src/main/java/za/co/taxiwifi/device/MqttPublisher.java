package za.co.taxiwifi.device;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import za.co.taxiwifi.common.AppProperties;

/**
 * Optional MQTT connection for pushing commands to routers. If MQTT_URL is empty
 * (e.g. local dev without a broker) publishing is a no-op and routers poll GET /commands instead.
 * Accepts mqtt://, mqtts://, tcp:// or ssl:// URLs.
 */
@Component
public class MqttPublisher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(MqttPublisher.class);

    private final MqttClient client;

    public MqttPublisher(AppProperties props) {
        AppProperties.Mqtt cfg = props.mqtt();
        MqttClient c = null;
        if (cfg.url() != null && !cfg.url().isBlank()) {
            String url = cfg.url().replaceFirst("^mqtts://", "ssl://").replaceFirst("^mqtt://", "tcp://");
            try {
                c = new MqttClient(url, "taxiwifi-backend-" + UUID.randomUUID(), new MemoryPersistence());
                MqttConnectOptions options = new MqttConnectOptions();
                options.setAutomaticReconnect(true);
                options.setCleanSession(true);
                options.setConnectionTimeout(5);
                if (cfg.username() != null && !cfg.username().isBlank()) {
                    options.setUserName(cfg.username());
                    options.setPassword(cfg.password() == null ? new char[0] : cfg.password().toCharArray());
                }
                c.connect(options);
                log.info("Connected to MQTT broker at {}", url);
            } catch (MqttException e) {
                // Keep running: routers fall back to polling, and Paho won't retry a failed first connect,
                // so we drop the client and stay in polling mode until restart.
                log.warn("MQTT connect to {} failed ({}); routers must poll for commands", url, e.getMessage());
                c = null;
            }
        } else {
            log.info("MQTT_URL not set; command push disabled, routers must poll");
        }
        this.client = c;
    }

    /** @return true if the message was handed to the broker. */
    public boolean publish(String topic, String json) {
        if (client == null || !client.isConnected()) {
            return false;
        }
        try {
            MqttMessage message = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
            message.setQos(1);
            client.publish(topic, message);
            return true;
        } catch (MqttException e) {
            log.warn("MQTT publish to {} failed: {}", topic, e.getMessage());
            return false;
        }
    }

    @Override
    public void destroy() throws Exception {
        if (client != null && client.isConnected()) {
            client.disconnect();
        }
    }
}
