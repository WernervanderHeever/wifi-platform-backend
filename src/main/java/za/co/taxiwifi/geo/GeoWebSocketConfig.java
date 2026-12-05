package za.co.taxiwifi.geo;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class GeoWebSocketConfig implements WebSocketConfigurer {

    private final VehicleFeedHandler feed;

    public GeoWebSocketConfig(VehicleFeedHandler feed) {
        this.feed = feed;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // Native mobile apps send no Origin header; restrict origins here if you add a web client.
        registry.addHandler(feed, "/api/geo/ws").setAllowedOriginPatterns("*");
    }

    @Bean
    RedisMessageListenerContainer vehicleUpdatesListener(RedisConnectionFactory factory) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(feed, new ChannelTopic(GeoService.UPDATES_CHANNEL));
        return container;
    }
}
