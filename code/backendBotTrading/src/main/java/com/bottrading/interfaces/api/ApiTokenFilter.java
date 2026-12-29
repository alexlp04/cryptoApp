package com.bottrading.interfaces.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Exige {@code Authorization: Bearer <token>} en toda la API, salvo {@code GET /api/v1/health}
 * (solo dice UP o DOWN, para el HEALTHCHECK de Docker). La API solo existe si se habilita el modo web; entonces el
 * token es obligatorio: sin él la aplicación no arranca en vez de abrir un puerto sin protección.
 *
 * <p>Dos permisos: el token de consulta solo sirve para GET; el de control ({@code CRYPTOAPP_API_CONTROL_TOKEN},
 * opcional) también para lo que cambia estado. Sin token de control no hay forma de operar por la API.
 *
 * <p>shortcut: un token por permiso, compartido, sin caducidad ni límite de intentos; con un token aleatorio de 32+ caracteres
 * y acceso solo por VPN basta. Pasar a un token por dispositivo cuando haya más de una persona.
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ApiTokenFilter extends OncePerRequestFilter {

    static final int MIN_TOKEN_LENGTH = 32;
    static final String HEALTH_PATH = "/api/v1/health";
    private static final String BEARER = "Bearer ";

    private final byte[] token;
    /** null si el control está deshabilitado. */
    private final byte[] controlToken;

    public ApiTokenFilter(@Value("${cryptoapp.api.token:}") String token,
            @Value("${cryptoapp.api.control-token:}") String controlToken) {
        if (token == null || token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalStateException("La API está habilitada pero CRYPTOAPP_API_TOKEN falta o tiene menos de "
                    + MIN_TOKEN_LENGTH + " caracteres. Genera uno: openssl rand -hex 32");
        }
        if (controlToken != null && !controlToken.isEmpty()
                && (controlToken.length() < MIN_TOKEN_LENGTH || controlToken.equals(token))) {
            throw new IllegalStateException("CRYPTOAPP_API_CONTROL_TOKEN debe tener al menos " + MIN_TOKEN_LENGTH
                    + " caracteres y ser distinto de CRYPTOAPP_API_TOKEN");
        }
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.controlToken = controlToken == null || controlToken.isEmpty() ? null
                : controlToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if ("GET".equals(request.getMethod()) && HEALTH_PATH.equals(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        byte[] recibido = header != null && header.startsWith(BEARER)
                ? header.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8) : new byte[0];
        boolean control = controlToken != null && MessageDigest.isEqual(recibido, controlToken);
        if (!control && !MessageDigest.isEqual(recibido, token)) {
            response.setHeader("WWW-Authenticate", "Bearer");
            rechazar(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthorized");
            return;
        }
        if (!control && !"GET".equals(request.getMethod())) {
            rechazar(response, HttpServletResponse.SC_FORBIDDEN, "este token solo permite consultar");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void rechazar(HttpServletResponse response, int status, String error) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":\"" + error + "\"}");
    }
}
