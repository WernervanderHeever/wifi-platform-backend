package za.co.taxiwifi.geo;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Live vehicle feed for the commuter app.
 *   connect:  ws://host:8080/api/geo/ws
 *   send:     {"type":"subscribe","lat":-33.92,"lng":18.42,"radiusKm":3}
 *   receive:  {"type":"vehicle","data":{...}} whenever a vehicle in range moves
 * Updates arrive through Redis pub/sub, so this works with several app instances.
 */
@Component
public class VehicleFeedHandler extends TextWebSocketHandler implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(VehicleFeedHandler.class);

    record Area(double lat, double lng, double radiusKm) {}

    record Subscriber(WebSocketSession session, Area area) {}

    private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final ObjectMapper json;

    public VehicleFeedHandler(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        // The decorator makes sends thread-safe and drops slow clients instead of blocking everyone.
        var safe = new ConcurrentWebSocketSessionDecorator(session, 5_000, 64 * 1024);
        subscribers.put(session.getId(), new Subscriber(safe, null));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        Subscriber sub = subscribers.get(session.getId());
        if (sub == null) {
            return;
        }
        try {
            JsonNode msg = json.readTree(message.getPayload());
            double lat = msg.path("lat").asDouble(Double.NaN);
            double lng = msg.path("lng").asDouble(Double.NaN);
            double radius = Math.min(Math.max(msg.path("radiusKm").asDouble(3), 0.1), 20);
            if (!"subscribe".equals(msg.path("type").asText()) || Double.isNaN(lat) || Double.isNaN(lng)
                    || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
                send(sub.session(), Map.of("type", "error",
                        "message", "expected {type:\"subscribe\", lat, lng, radiusKm}"));
                return;
            }
            Area area = new Area(lat, lng, radius);
            subscribers.put(session.getId(), new Subscriber(sub.session(), area));
            send(sub.session(), Map.of("type", "subscribed", "area", area));
        } catch (IOException e) {
            send(sub.session(), Map.of("type", "error", "message", "invalid JSON"));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        subscribers.remove(session.getId());
    }

    /** Called by Redis pub/sub for every vehicle update published by any app instance. */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        VehicleUpdate update;
        try {
            update = json.readValue(message.getBody(), VehicleUpdate.class);
        } catch (IOException e) {
            log.warn("Bad vehicle update on Redis channel: {}", e.getMessage());
            return;
        }
        String payload;
        try {
            payload = json.writeValueAsString(Map.of("type", "vehicle", "data", update));
        } catch (IOException e) {
            return;
        }
        for (Subscriber sub : subscribers.values()) {
            Area a = sub.area();
            if (a != null && sub.session().isOpen()
                    && GeoService.haversineKm(a.lat(), a.lng(), update.lat(), update.lng()) <= a.radiusKm()) {
                try {
                    sub.session().sendMessage(new TextMessage(payload));
                } catch (IOException | IllegalStateException e) {
                    subscribers.remove(sub.session().getId());
                }
            }
        }
    }

    private void send(WebSocketSession session, Object body) throws IOException {
        session.sendMessage(new TextMessage(json.writeValueAsString(body)));
    }
}
