package pl.pasha.spurenleser.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
@EnableScheduling
public class RealtimeConfig implements WebSocketConfigurer, WebMvcConfigurer {
    private final Realtime realtime;
    private final AuthService auth;
    private final String[] origins;

    public RealtimeConfig(Realtime realtime, AuthService auth,
            @Value("${WS_ALLOWED_ORIGINS:https://tracker.pmat.pp.ua,http://127.0.0.1:15173,http://localhost:15173}") String origins) {
        this.realtime = realtime;
        this.auth = auth;
        this.origins = origins.split(",");
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(realtime, "/v1/live").setAllowedOrigins(origins);
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(512);
        container.setMaxSessionIdleTimeout(60000L);
        container.setAsyncSendTimeout(5000L);
        return container;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception exception) {
                if (response.getStatus() < 200 || response.getStatus() >= 300 || exception != null) {
                    return;
                }
                String path = request.getRequestURI();
                boolean deviceRequest = path.startsWith("/v1/device/") || path.equals("/v1/telemetry");
                boolean mutation = !"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                        && (path.startsWith("/v1/devices") || path.startsWith("/v1/profiles"));
                if (deviceRequest || mutation) {
                    realtime.changed(auth.changedUser(request));
                    auth.notifyViewers(request, realtime);
                }
            }
        }).addPathPatterns("/v1/**");
    }
}
