package ru.carsharing.notifications;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Component
public class SessionSockets implements HandshakeInterceptor, WebSocketHandlerDecoratorFactory {

    private static final Logger LOG = LoggerFactory.getLogger(SessionSockets.class);
    private static final String ATTRIBUTE = SessionSockets.class.getName();

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                   Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servlet && request.getPrincipal() != null) {
            HttpServletRequest incoming = servlet.getServletRequest();
            var httpSession = incoming.getSession(false);
            if (httpSession != null) {
                try {
                    synchronized (httpSession) {
                        if (httpSession.getId().equals(incoming.getRequestedSessionId())) {
                            var binding = (SocketBinding) httpSession.getAttribute(ATTRIBUTE);
                            if (binding == null) {
                                binding = new SocketBinding();
                                httpSession.setAttribute(ATTRIBUTE, binding);
                            }
                            attributes.put(ATTRIBUTE, binding);
                            return true;
                        }
                    }
                } catch (IllegalStateException invalidated) {
                    // The HTTP session expired during the handshake.
                }
            }
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                               Exception failure) {
    }

    @Override
    public WebSocketHandlerDecorator decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
                var binding = (SocketBinding) socket.getAttributes().get(ATTRIBUTE);
                if (binding == null) {
                    socket.close(CloseStatus.POLICY_VIOLATION);
                    return;
                }
                synchronized (binding) {
                    if (!binding.invalidated) {
                        super.afterConnectionEstablished(socket);
                        binding.sockets.add(socket);
                        return;
                    }
                }
                socket.close(CloseStatus.POLICY_VIOLATION);
            }

            @Override
            public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) throws Exception {
                var binding = (SocketBinding) socket.getAttributes().get(ATTRIBUTE);
                if (binding != null) {
                    synchronized (binding) {
                        binding.sockets.remove(socket);
                    }
                }
                super.afterConnectionClosed(socket, status);
            }
        };
    }

    public void revoke(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            synchronized (session) {
                session.removeAttribute(ATTRIBUTE);
            }
        }
    }

    private static final class SocketBinding implements HttpSessionBindingListener {

        private final Set<WebSocketSession> sockets = new HashSet<>();
        private boolean invalidated;

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            List<WebSocketSession> toClose;
            synchronized (this) {
                invalidated = true;
                toClose = List.copyOf(sockets);
                sockets.clear();
            }
            for (WebSocketSession socket : toClose) {
                try {
                    socket.close(CloseStatus.POLICY_VIOLATION);
                } catch (IOException failure) {
                    LOG.warn("Could not close WebSocket session {}", socket.getId(), failure);
                }
            }
        }
    }
}
