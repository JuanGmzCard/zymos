package com.alera.controller;

import com.alera.config.BrandingProperties;
import com.alera.config.TenantContext;
import com.alera.model.LoteCerveza;
import com.alera.model.Tenant;
import com.alera.repository.LoteCervezaRepository;
import com.alera.repository.TenantRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;

@Controller
@RequestMapping("/pub")
public class PublicLoteController {

    private final LoteCervezaRepository loteRepo;
    private final TenantRepository tenantRepo;
    private final BrandingProperties defaultBranding;

    public PublicLoteController(LoteCervezaRepository loteRepo,
                                 TenantRepository tenantRepo,
                                 BrandingProperties defaultBranding) {
        this.loteRepo = loteRepo;
        this.tenantRepo = tenantRepo;
        this.defaultBranding = defaultBranding;
    }

    @GetMapping("/lote/{token}")
    public String verPublico(@PathVariable String token, Model model) {
        LoteCerveza lote = loteRepo.findByTokenPublico(token).orElse(null);
        if (lote == null) {
            model.addAttribute("errorMsg", "El lote no fue encontrado o el QR es inválido.");
            return "pub/lote-no-encontrado";
        }

        String tenantId = lote.getTenantId();

        // Setear TenantContext para que Hibernate pueda lazy-load ingredientes y receta
        if (tenantId != null) {
            TenantContext.setCurrentTenant(tenantId);
        }

        try {
            Tenant tenant = tenantId != null
                    ? tenantRepo.findBySubdomainAndActiveTrue(tenantId).orElse(null)
                    : null;

            // Forzar eager-load de ingredientes dentro del contexto de tenant correcto
            lote.getIngredientes().size();
            if (lote.getReceta() != null) {
                try {
                    lote.getReceta().getNombre(); // dispara proxy; falla si la receta fue soft-deleted
                } catch (jakarta.persistence.EntityNotFoundException ex) {
                    // Receta eliminada (soft-delete) — mostrar el lote sin receta en la ficha pública
                    lote.setReceta(null);
                }
            }

            Double abv = null;
            if (lote.getDensidadInicial() != null && lote.getDensidadFinal() != null) {
                abv = (lote.getDensidadInicial() - lote.getDensidadFinal()) * 0.13125;
            }

            model.addAttribute("lote", lote);
            model.addAttribute("tenant", tenant);
            model.addAttribute("abv", abv);
            model.addAttribute("defaultBranding", defaultBranding);
            return "pub/lote";
        } finally {
            TenantContext.clear();
        }
    }
}
