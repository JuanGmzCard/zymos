package com.alera.config;

import com.alera.model.Tenant;
import com.alera.model.enums.PlanNivel;
import com.alera.repository.TenantRepository;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;

public class TenantFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(TenantFilter.class);
    public static final String TENANT_ATTR = "currentTenant";

    // Rutas que requieren Plan Cocción o superior
    private static final String[] RUTAS_COCCION = {
        "/bpm", "/facturas", "/clientes", "/ventas", "/barriles", "/ordenes", "/reportes", "/tareas"
    };

    // Rutas que requieren Plan Fermentación
    private static final String[] RUTAS_FERMENTACION = {
        "/admin/roles", "/admin/migracion"
    };

    private final TenantRepository tenantRepo;
    private final String defaultSubdomain;
    private final String baseDomain;
    private final int diasGracia;

    // Cache con TTL — expira automáticamente; evictCache/evictAll para invalidación manual
    private final Cache<String, Tenant> cache;

    public TenantFilter(TenantRepository tenantRepo, String defaultSubdomain, String baseDomain, long ttlMinutes, int diasGracia) {
        this.tenantRepo = tenantRepo;
        this.defaultSubdomain = defaultSubdomain;
        this.baseDomain = baseDomain != null ? baseDomain.trim().toLowerCase() : "";
        this.diasGracia = diasGracia;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(ttlMinutes, TimeUnit.MINUTES)
                .maximumSize(200)
                .build();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/css/") || path.startsWith("/js/")
            || path.startsWith("/img/") || path.startsWith("/webjars/")
            || path.startsWith("/favicon") || path.equals("/error") || path.startsWith("/error/")
            // Recursos PWA estáticos — sin tenant
            || path.equals("/sw.js") || path.equals("/offline.html")
            // Rutas de checkout y pago — sin tenant (sistema global)
            || path.startsWith("/checkout/") || path.startsWith("/webhook/")
            // Trazabilidad pública (QR en barriles/etiquetas) — el controller resuelve su propio tenant
            || path.startsWith("/pub/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        boolean isApexDomain = !baseDomain.isBlank()
                && request.getServerName().split(":")[0].equalsIgnoreCase(baseDomain);

        String subdomain = isApexDomain ? defaultSubdomain : extractSubdomain(request.getServerName());
        Tenant tenant = resolveTenant(subdomain);

        if (tenant == null) {
            log.warn("Tenant '{}' no encontrado — usando respuesta 503", subdomain);
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Tenant no encontrado");
            return;
        }

        request.setAttribute(TENANT_ATTR, tenant);
        TenantContext.setCurrentTenant(tenant.getSubdomain());
        try {
            String path = request.getRequestURI();

            // Dominio raíz (zymos.cloud sin subdominio): redirigir al landing
            if (isApexDomain && !esRutaApex(path)) {
                response.sendRedirect("/landing");
                return;
            }

            if (planBloqueado(tenant) && !esRutaPermitidaConPlanVencido(path)) {
                response.sendRedirect("/plan-vencido");
                return;
            }

            PlanNivel nivelRequerido = nivelRequeridoPara(path);
            if (nivelRequerido != null && !tenant.tieneAccesoNivel(nivelRequerido)) {
                log.debug("Acceso denegado por plan: tenant={} nivel={} ruta={}", subdomain, tenant.getPlanNivel(), path);
                response.sendRedirect("/plan-upgrade?requiere=" + nivelRequerido.name());
                return;
            }

            // El tenant demo no puede acceder a páginas de administración cross-tenant
            if ("demo".equals(tenant.getSubdomain()) && path.startsWith("/admin/migracion")) {
                log.debug("Acceso bloqueado para tenant demo: {}", path);
                response.sendRedirect("/");
                return;
            }

            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

    /** Retorna el PlanNivel mínimo requerido para la ruta, o null si no hay restricción. */
    private PlanNivel nivelRequeridoPara(String path) {
        for (String prefix : RUTAS_FERMENTACION) {
            if (path.startsWith(prefix)) return PlanNivel.FERMENTACION;
        }
        for (String prefix : RUTAS_COCCION) {
            if (path.startsWith(prefix)) return PlanNivel.COCCION;
        }
        return null;
    }

    /** true si el plan venció hace más de {@code diasGracia} días. */
    private boolean planBloqueado(Tenant tenant) {
        return tenant.getPlanFin() != null
                && tenant.getPlanFin().plusDays(diasGracia).isBefore(LocalDate.now());
    }

    private boolean esRutaPermitidaConPlanVencido(String path) {
        return path.equals("/plan-vencido") || path.equals("/planes") || path.equals("/landing")
                || path.equals("/calculadoras") || path.equals("/demo") || path.equals("/plan-upgrade")
                || path.equals("/logout") || path.startsWith("/login")
                || path.equals("/manifest.webmanifest") || path.equals("/offline.html");
    }

    /** Rutas permitidas directamente desde el dominio raíz (sin redirigir al landing). */
    private boolean esRutaApex(String path) {
        return path.equals("/landing") || path.equals("/calculadoras") || path.startsWith("/planes")
                || path.startsWith("/checkout") || path.startsWith("/webhook")
                || path.startsWith("/login") || path.equals("/logout")
                || path.startsWith("/actuator") || path.equals("/manifest.webmanifest")
                || path.equals("/offline.html") || path.equals("/sw.js")
                || path.startsWith("/css/") || path.startsWith("/js/")
                || path.startsWith("/img/") || path.startsWith("/docs/");
    }

    private Tenant resolveTenant(String subdomain) {
        Tenant t = cache.get(subdomain,
                s -> tenantRepo.findBySubdomainAndActiveTrue(s).orElse(null));
        if (t != null) return t;
        if (!subdomain.equals(defaultSubdomain)) {
            t = cache.get(defaultSubdomain,
                    s -> tenantRepo.findBySubdomainAndActiveTrue(s).orElse(null));
        }
        return t;
    }

    public void evictCache(String subdomain) {
        cache.invalidate(subdomain);
    }

    public void evictAll() {
        cache.invalidateAll();
    }

    private String extractSubdomain(String host) {
        if (host == null) return defaultSubdomain;
        // Quitar puerto si existe: "cerveceria1.app.com:8080" → "cerveceria1.app.com"
        host = host.split(":")[0];
        if (host.equals("localhost") || host.equals("127.0.0.1") || !host.contains(".")) {
            return defaultSubdomain;
        }
        return host.split("\\.")[0];
    }
}
