package com.alera.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.session.InvalidSessionStrategy;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
public class ZymosInvalidSessionStrategy implements InvalidSessionStrategy {

    private static final Logger log = LoggerFactory.getLogger(ZymosInvalidSessionStrategy.class);

    @Override
    public void onInvalidSessionDetected(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        // Spring Security enruta MissingCsrfTokenException → InvalidSessionAccessDeniedHandler → esta
        // estrategia cuando el token CSRF falta (sin cookie XSRF-TOKEN). El distinctor clave es:
        //   - CSRF path: la sesión SÍ existe en BD (sessionValid=true) pero falta el token CSRF.
        //   - SessionManagement path: la sesión NO existe en BD (sessionValid=false) → expiración real.
        boolean sessionIsValid = request.isRequestedSessionIdValid();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isAuthenticated = auth != null
                && auth.isAuthenticated()
                && !(auth instanceof AnonymousAuthenticationToken);

        String cp = request.getContextPath() != null ? request.getContextPath() : "";

        if (isAuthenticated && sessionIsValid) {
            // Cookie CSRF ausente con sesión válida: redirigir a la página de origen (Referer)
            // para que el navegador reciba un nuevo token CSRF. Si no hay Referer del mismo
            // origen, redirigir al inicio.
            String target = safeReferer(request, cp);
            log.warn("ZymosInvalidSessionStrategy: CSRF ausente — usuario='{}' method={} uri={} → redirect {}",
                    auth.getName(), request.getMethod(), request.getRequestURI(), target);
            response.sendRedirect(target);
            return;
        }

        if (isAuthenticated && !sessionIsValid) {
            // Session fixation post-login: usuario recién autenticado pero el viejo session ID
            // ya fue invalidado por changeSessionId. El usuario SÍ está autenticado — no
            // redirigir a /login (causaría confusión). Redirigir al home.
            log.warn("ZymosInvalidSessionStrategy: sesión post-auth invalidada (session fixation) para usuario='{}' method={} uri={} → redirect /",
                    auth.getName(), request.getMethod(), request.getRequestURI());
            response.sendRedirect(cp + "/");
            return;
        }

        // Usuario NO autenticado con sesión inválida (expirada o cookie stale de sesión anterior).
        // Crear nueva sesión para que se genere un CSRF token fresco en el próximo GET.
        request.getSession();

        boolean esLoginPage = "/login".equals(request.getServletPath());
        if (esLoginPage) {
            // El usuario está en /login con una sesión caducada pero todavía no intentó
            // iniciar sesión. Redirect silencioso (sin ?expired=true) para que vea el
            // formulario de nuevo sin mensajes que confundan. Elimina el "doble login" UX.
            log.debug("ZymosInvalidSessionStrategy: sesión inválida en /login → redirect silencioso (uri={})",
                    request.getRequestURI());
            response.sendRedirect(cp + "/login");
        } else {
            log.debug("ZymosInvalidSessionStrategy: sesión expirada en '{}' → /login?expired=true",
                    request.getRequestURI());
            response.sendRedirect(cp + "/login?expired=true");
        }
    }

    /**
     * Devuelve el Referer si es del mismo origen (previene open redirect).
     * Ejemplo: Referer=http://localhost:8080/usuarios → /usuarios
     */
    private String safeReferer(HttpServletRequest request, String cp) {
        String referer = request.getHeader("Referer");
        if (referer == null || referer.isBlank()) return cp + "/";

        String scheme = request.getScheme();
        String host   = request.getServerName();
        int    port   = request.getServerPort();
        String origin = scheme + "://" + host;
        if ((scheme.equals("http")  && port != 80) ||
            (scheme.equals("https") && port != 443)) {
            origin += ":" + port;
        }

        if (referer.startsWith(origin + "/") || referer.equals(origin)) {
            return referer;
        }
        return cp + "/";
    }
}
