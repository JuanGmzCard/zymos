package com.alera.service;

import com.alera.exception.LoteNoEncontradoException;
import com.alera.config.TenantContext;
import com.alera.config.TempUtils;
import com.alera.config.UnidadUtils;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import com.alera.dto.InsumoDto;
import com.alera.dto.LoteFormDto;
import com.alera.dto.LoteGuardadoResult;
import com.alera.mapper.LoteMapper;
import com.alera.model.*;
import com.alera.model.enums.TipoIngrediente;
import com.alera.repository.*;
import org.slf4j.Logger;
import org.springframework.security.core.context.SecurityContextHolder;
import org.slf4j.LoggerFactory;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@Transactional
public class TrazabilidadService {

    private static final Logger log = LoggerFactory.getLogger(TrazabilidadService.class);

    private final LoteCervezaRepository loteRepo;
    private final EquipoRepository equipoRepo;
    private final RecetaRepository recetaRepo;
    private final FacturaItemRepository facturaItemRepo;
    private final HistorialLoteRepository historialRepo;
    private final InsumoInventarioService insumoService;
    private final LoteMapper loteMapper;
    private final EntityManager em;
    private final com.alera.repository.TenantRepository tenantRepo;
    private final LecturaFermentacionRepository lecturaRepo;
    private final EmailService emailService;
    private final WhatsAppService whatsAppService;
    private final WebhookService webhookService;
    private final com.alera.repository.CarbSplitRepository carbSplitRepo;

    public TrazabilidadService(LoteCervezaRepository loteRepo,
                                EquipoRepository equipoRepo,
                                RecetaRepository recetaRepo,
                                FacturaItemRepository facturaItemRepo,
                                HistorialLoteRepository historialRepo,
                                InsumoInventarioService insumoService,
                                LoteMapper loteMapper,
                                EntityManager em,
                                com.alera.repository.TenantRepository tenantRepo,
                                LecturaFermentacionRepository lecturaRepo,
                                EmailService emailService,
                                WhatsAppService whatsAppService,
                                WebhookService webhookService,
                                com.alera.repository.CarbSplitRepository carbSplitRepo) {
        this.loteRepo = loteRepo;
        this.equipoRepo = equipoRepo;
        this.recetaRepo = recetaRepo;
        this.facturaItemRepo = facturaItemRepo;
        this.historialRepo = historialRepo;
        this.insumoService = insumoService;
        this.loteMapper = loteMapper;
        this.em = em;
        this.tenantRepo = tenantRepo;
        this.lecturaRepo = lecturaRepo;
        this.emailService = emailService;
        this.whatsAppService = whatsAppService;
        this.webhookService = webhookService;
        this.carbSplitRepo = carbSplitRepo;
    }

    public List<HistorialLote> obtenerHistorial(Long loteId) {
        return historialRepo.findByLoteIdOrderByFechaDesc(loteId);
    }

    @Value("${app.kanban.completados-dias:30}")
    private int kanbanCompletadosDias;

    @Transactional(readOnly = true)
    public List<LoteCerveza> listarParaKanban() {
        return loteRepo.findParaKanban(java.time.LocalDate.now().minusDays(kanbanCompletadosDias));
    }

    @Value("${app.page-size:15}")
    private int pageSize;

    public List<LoteCerveza> listarTodos() {
        return loteRepo.findAllOrderByCreatedAtDesc();
    }

    @Transactional(readOnly = true)
    public List<LoteCerveza> listarFiltrado(String estilo, String fase,
                                             LocalDate desde, LocalDate hasta) {
        String estiloParam = (estilo != null && !estilo.isBlank()) ? estilo.trim() : "";
        String faseParam   = (fase   != null && !fase.isBlank())   ? fase.trim()   : "";
        return loteRepo.findByFiltrosSinPaginar(estiloParam, faseParam, desde, hasta);
    }

    // Fix 5+6: paginación + filtros
    public Page<LoteCerveza> listarPaginado(String estilo, String fase, int page) {
        return listarPaginado(estilo, fase, null, null, page);
    }

    public Page<LoteCerveza> listarPaginado(String estilo, String fase,
                                             java.time.LocalDate desde, java.time.LocalDate hasta,
                                             int page) {
        String estiloParam = (estilo != null && !estilo.isBlank()) ? estilo.trim() : "";
        String faseParam   = (fase   != null && !fase.isBlank())   ? fase.trim()   : "";
        return loteRepo.findByFiltros(estiloParam, faseParam, desde, hasta, PageRequest.of(page, pageSize));
    }

    public LoteCerveza buscarPorId(Long id) {
        return loteRepo.findByIdWithIngredientes(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
    }

    @Transactional(readOnly = true)
    public java.util.Optional<LoteCerveza> buscarPorIdOpcional(Long id) {
        return loteRepo.findById(id);
    }

    @Caching(evict = {
        @CacheEvict(value = "dashboard-stats",      allEntries = true),
        @CacheEvict(value = "dashboard-litros-mes", allEntries = true),
        @CacheEvict(value = "dashboard-estilos",    allEntries = true)
    })
    public LoteGuardadoResult guardar(LoteFormDto dto) {
        verificarLimiteLotes();
        LoteCerveza lote = new LoteCerveza();
        mapearDto(lote, dto);
        lote.setCodigoLote(generarCodigo(dto.getEstilo()));
        lote.setTokenPublico(java.util.UUID.randomUUID().toString());
        agregarIngredientes(lote, dto);
        loteRepo.save(lote);
        if (lote.getDensidadInicial() != null) {
            upsertLecturaAuto(lote, "OG inicial",
                    lote.getFechaElaboracion() != null ? lote.getFechaElaboracion() : LocalDate.now(),
                    lote.getDensidadInicial(), lote.getOgTemperatura());
        }
        historialRepo.save(HistorialLote.of(lote.getId(), lote.getCodigoLote(),
                "CREADO", currentUser(), lote.getEstilo()));
        List<String> advertencias = new ArrayList<>(descontarInventario(lote.getIngredientes(), lote.getCodigoLote()));
        advertencias.addAll(descontarEnvases(lote.getItemsFactura(), lote.getCodigoLote()));
        if (advertencias.isEmpty()) {
            log.info("Lote creado: {} | estilo={} | ingredientes={}",
                    lote.getCodigoLote(), lote.getEstilo(), lote.getIngredientes().size());
        } else {
            log.warn("Lote creado con stock insuficiente: {} | sin stock={}",
                    lote.getCodigoLote(), advertencias);
        }
        return new LoteGuardadoResult(lote, advertencias);
    }

    @Caching(evict = {
        @CacheEvict(value = "dashboard-stats",      allEntries = true),
        @CacheEvict(value = "dashboard-litros-mes", allEntries = true),
        @CacheEvict(value = "dashboard-estilos",    allEntries = true)
    })
    public LoteGuardadoResult actualizar(Long id, LoteFormDto dto) {
        LoteCerveza lote = loteRepo.findByIdWithIngredientes(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
        log.info("Actualizando lote: {}", lote.getCodigoLote());

        // Copia las listas viejas ANTES de limpiarlas para poder comparar luego.
        List<Ingrediente> ingredientesAntes = new ArrayList<>(lote.getIngredientes());
        // Acceder a itemsFactura antes del clear para forzar la lazy-load
        List<LoteItemFactura> envasesAntes = lote.getItemsFactura().stream()
                .filter(lif -> lif.getItem() != null && "ENVASE".equals(lif.getItem().getTipoInsumo()))
                .toList();

        Integer ogAntes = lote.getDensidadInicial();
        Integer fgAntes = lote.getDensidadFinal();
        java.math.BigDecimal ogTempAntes = lote.getOgTemperatura();
        java.math.BigDecimal fgTempAntes = lote.getFgTemperatura();
        lote.getIngredientes().clear();
        mapearDto(lote, dto);
        agregarIngredientes(lote, dto);
        loteRepo.save(lote);
        Integer ogDespues = lote.getDensidadInicial();
        if (ogDespues != null && (!ogDespues.equals(ogAntes)
                || tempCambiada(ogTempAntes, lote.getOgTemperatura()))) {
            LocalDate fechaOg = lote.getFechaElaboracion() != null ? lote.getFechaElaboracion() : LocalDate.now();
            upsertLecturaAuto(lote, "OG inicial", fechaOg, ogDespues, lote.getOgTemperatura());
        }
        Integer fgDespues = lote.getDensidadFinal();
        if (fgDespues != null && (!fgDespues.equals(fgAntes)
                || tempCambiada(fgTempAntes, lote.getFgTemperatura()))) {
            LocalDate fechaFg = lote.getDensidadFinalFecha() != null ? lote.getDensidadFinalFecha() : LocalDate.now();
            upsertLecturaAuto(lote, "FG final", fechaFg, fgDespues, lote.getFgTemperatura());
        }
        historialRepo.save(HistorialLote.of(lote.getId(), lote.getCodigoLote(),
                "EDITADO", currentUser(), null));

        // Solo ajusta inventario si los ingredientes cambiaron efectivamente.
        // Si el usuario editó fechas, notas u otros campos sin tocar ingredientes,
        // no se generan movimientos innecesarios en movimientos_inventario.
        List<String> advertencias = new ArrayList<>();
        if (ingredientesModificados(ingredientesAntes, lote.getIngredientes())) {
            restaurarInventario(ingredientesAntes, lote.getCodigoLote());
            advertencias.addAll(descontarInventario(lote.getIngredientes(), lote.getCodigoLote()));
        }
        List<LoteItemFactura> envasesNuevos = lote.getItemsFactura().stream()
                .filter(lif -> lif.getItem() != null && "ENVASE".equals(lif.getItem().getTipoInsumo()))
                .toList();
        if (!envasesIguales(envasesAntes, envasesNuevos)) {
            restaurarEnvases(envasesAntes, lote.getCodigoLote());
            advertencias.addAll(descontarEnvases(envasesNuevos, lote.getCodigoLote()));
        }

        log.info("Lote actualizado: {}", lote.getCodigoLote());
        return new LoteGuardadoResult(lote, advertencias);
    }

    private boolean ingredientesModificados(List<Ingrediente> antes, List<Ingrediente> despues) {
        if (antes.size() != despues.size()) return true;
        List<String> keysBefore = antes.stream()
                .map(i -> i.getNombre() + "|" + i.getCantidad())
                .sorted()
                .toList();
        List<String> keysAfter = despues.stream()
                .map(i -> i.getNombre() + "|" + i.getCantidad())
                .sorted()
                .toList();
        return !keysBefore.equals(keysAfter);
    }

    @CacheEvict(value = "dashboard-stats", allEntries = true)
    public void moverFase(Long id, String fase) {
        LoteCerveza lote = loteRepo.findById(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
        LocalDate hoy = LocalDate.now();
        switch (fase) {
            case "sinIniciar" -> {
                lote.setFermFechaInicial(null);
                lote.setFermFechaFinal(null);
                lote.setAcondFechaInicial(null);
                lote.setAcondFechaFinal(null);
                lote.setMadurFechaInicial(null);
                lote.setMadurFechaFinal(null);
                lote.setCarbFechaInicial(null);
                lote.setCarbFechaFinal(null);
            }
            case "fermentacion" -> {
                if (lote.getEquipoFermentador() == null)
                    throw new IllegalStateException(
                        "El lote no tiene fermentador asignado. Editá el lote y asigná un fermentador antes de iniciar la fermentación.");
                if (lote.getFermFechaInicial() == null) lote.setFermFechaInicial(hoy);
                lote.setFermFechaFinal(null);
                lote.setAcondFechaInicial(null);
                lote.setAcondFechaFinal(null);
                lote.setMadurFechaInicial(null);
                lote.setMadurFechaFinal(null);
                lote.setCarbFechaInicial(null);
                lote.setCarbFechaFinal(null);
            }
            case "acondicionamiento" -> {
                if (lote.getFermFechaInicial() == null) lote.setFermFechaInicial(hoy);
                if (lote.getFermFechaFinal() == null) lote.setFermFechaFinal(hoy);
                if (lote.getAcondFechaInicial() == null) lote.setAcondFechaInicial(hoy);
                lote.setAcondFechaFinal(null);
                lote.setMadurFechaInicial(null);
                lote.setMadurFechaFinal(null);
                lote.setCarbFechaInicial(null);
                lote.setCarbFechaFinal(null);
            }
            case "maduracion" -> {
                if (lote.getFermFechaInicial() == null) lote.setFermFechaInicial(hoy);
                if (lote.getFermFechaFinal() == null) lote.setFermFechaFinal(hoy);
                if (lote.getAcondFechaInicial() == null) lote.setAcondFechaInicial(hoy);
                if (lote.getAcondFechaFinal() == null) lote.setAcondFechaFinal(hoy);
                if (lote.getMadurFechaInicial() == null) lote.setMadurFechaInicial(hoy);
                lote.setMadurFechaFinal(null);
                lote.setCarbFechaInicial(null);
                lote.setCarbFechaFinal(null);
            }
            case "carbonatacion" -> {
                if (lote.getFermFechaInicial() == null) lote.setFermFechaInicial(hoy);
                if (lote.getFermFechaFinal() == null) lote.setFermFechaFinal(hoy);
                if (lote.getAcondFechaInicial() == null) lote.setAcondFechaInicial(hoy);
                if (lote.getAcondFechaFinal() == null) lote.setAcondFechaFinal(hoy);
                if (lote.getMadurFechaInicial() == null) lote.setMadurFechaInicial(hoy);
                if (lote.getMadurFechaFinal() == null) lote.setMadurFechaFinal(hoy);
                if (lote.getCarbFechaInicial() == null) lote.setCarbFechaInicial(hoy);
                lote.setCarbFechaFinal(null);
            }
            case "completados" -> {
                if (lote.getFermFechaInicial() == null) lote.setFermFechaInicial(hoy);
                if (lote.getFermFechaFinal() == null) lote.setFermFechaFinal(hoy);
                if (lote.getAcondFechaInicial() == null) lote.setAcondFechaInicial(hoy);
                if (lote.getAcondFechaFinal() == null) lote.setAcondFechaFinal(hoy);
                if (lote.getMadurFechaInicial() == null) lote.setMadurFechaInicial(hoy);
                if (lote.getMadurFechaFinal() == null) lote.setMadurFechaFinal(hoy);
                if (lote.getCarbFechaInicial() == null) lote.setCarbFechaInicial(hoy);
                if (lote.getCarbFechaFinal() == null) lote.setCarbFechaFinal(hoy);
            }
            default -> throw new IllegalArgumentException("Fase inválida: " + fase);
        }
        loteRepo.save(lote);
        String eventoFase = switch (fase) {
            case "sinIniciar"       -> "FASE_REINICIADA";
            case "fermentacion"     -> "FERM_INICIADA";
            case "acondicionamiento"-> "ACOND_INICIADA";
            case "maduracion"       -> "MADUR_INICIADA";
            case "carbonatacion"    -> "CARB_INICIADA";
            case "completados"      -> "COMPLETADO";
            default                 -> "EDITADO";
        };
        historialRepo.save(HistorialLote.of(lote.getId(), lote.getCodigoLote(),
                eventoFase, currentUser(), null));
        log.info("Lote {} movido a fase: {}", lote.getCodigoLote(), fase);
        String tenantId = TenantContext.getCurrentTenant();
        tenantRepo.findById(tenantId).ifPresent(tenant ->
                emailService.enviarCambioFaseLote(tenant, lote, eventoFase, currentUser()));
        whatsAppService.notificarCambioFase(tenantId, lote, lote.getFaseActual());
        if (webhookService != null) webhookService.notificarFaseCambiada(tenantId, lote, eventoFase);
    }

    @CacheEvict(value = "dashboard-stats", allEntries = true)
    public void avanzarFase(Long id, String fase, String accion, LocalDate fecha,
                             java.math.BigDecimal temperatura, String tempUnit) {
        LoteCerveza lote = loteRepo.findById(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
        java.math.BigDecimal tempStorage = temperatura != null
                ? TempUtils.toStorage(temperatura, tempUnit) : null;
        switch (fase.toUpperCase()) {
            case "FERM" -> {
                if ("INICIAR".equals(accion)) {
                    if (lote.getEquipoFermentador() == null)
                        throw new IllegalStateException("Asigná un fermentador antes de iniciar la fermentación.");
                    lote.setFermFechaInicial(fecha);
                    if (tempStorage != null) lote.setFermTemperatura(tempStorage);
                } else {
                    lote.setFermFechaFinal(fecha);
                }
            }
            case "ACOND" -> {
                if ("INICIAR".equals(accion)) {
                    lote.setAcondFechaInicial(fecha);
                    if (tempStorage != null) lote.setAcondTemperatura(tempStorage);
                } else {
                    lote.setAcondFechaFinal(fecha);
                }
            }
            case "MADUR" -> {
                if ("INICIAR".equals(accion)) {
                    lote.setMadurFechaInicial(fecha);
                    if (tempStorage != null) lote.setMadurTemperatura(tempStorage);
                } else {
                    lote.setMadurFechaFinal(fecha);
                }
            }
            case "CARB" -> {
                if ("INICIAR".equals(accion)) {
                    lote.setCarbFechaInicial(fecha);
                    if (tempStorage != null) lote.setCarbTemperatura(tempStorage);
                } else {
                    lote.setCarbFechaFinal(fecha);
                }
            }
            default -> throw new IllegalArgumentException("Fase inválida: " + fase);
        }
        loteRepo.save(lote);
        boolean iniciando = "INICIAR".equals(accion);
        String eventoAvance = switch (fase.toUpperCase()) {
            case "FERM"  -> iniciando ? "FERM_INICIADA"  : "FERM_COMPLETADA";
            case "ACOND" -> iniciando ? "ACOND_INICIADA" : "ACOND_COMPLETADA";
            case "MADUR" -> iniciando ? "MADUR_INICIADA" : "MADUR_COMPLETADA";
            case "CARB"  -> iniciando ? "CARB_INICIADA"  : "CARB_COMPLETADA";
            default      -> "EDITADO";
        };
        historialRepo.save(HistorialLote.of(lote.getId(), lote.getCodigoLote(),
                eventoAvance, currentUser(), null));
        log.info("Lote {} fase {} {}", lote.getCodigoLote(), fase, accion);
        String tenantIdAvance = TenantContext.getCurrentTenant();
        tenantRepo.findById(tenantIdAvance).ifPresent(tenant ->
                emailService.enviarCambioFaseLote(tenant, lote, eventoAvance, currentUser()));
        whatsAppService.notificarCambioFase(tenantIdAvance, lote, lote.getFaseActual());
        if (webhookService != null) webhookService.notificarFaseCambiada(tenantIdAvance, lote, eventoAvance);
    }

    @Caching(evict = {
        @CacheEvict(value = "dashboard-stats",      allEntries = true),
        @CacheEvict(value = "dashboard-litros-mes", allEntries = true),
        @CacheEvict(value = "dashboard-estilos",    allEntries = true)
    })
    public void eliminar(Long id) {
        LoteCerveza lote = loteRepo.findByIdWithIngredientes(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
        restaurarInventario(lote.getIngredientes(), lote.getCodigoLote());
        restaurarEnvases(lote.getItemsFactura(), lote.getCodigoLote());
        historialRepo.save(HistorialLote.of(lote.getId(), lote.getCodigoLote(),
                "ARCHIVADO", currentUser(), null));
        lote.setDeletedAt(java.time.LocalDateTime.now());
        loteRepo.save(lote);
        log.info("Lote archivado: {} | inventario restaurado", lote.getCodigoLote());
    }

    private static boolean after(LocalDate a, LocalDate b) {
        return a != null && b != null && a.isAfter(b);
    }

    private void validarOrdenFechas(LoteFormDto dto) {
        if (after(dto.getFechaElaboracion(), dto.getFermFechaInicial()))
            throw new IllegalArgumentException("La fecha de elaboración no puede ser posterior al inicio de la fermentación.");
        if (after(dto.getFermFechaInicial(), dto.getFermFechaFinal()))
            throw new IllegalArgumentException("La fermentación no puede finalizar antes de iniciarse.");
        if (after(dto.getFermFechaFinal(), dto.getAcondFechaInicial()))
            throw new IllegalArgumentException("El acondicionamiento no puede comenzar antes de que finalice la fermentación.");
        if (after(dto.getAcondFechaInicial(), dto.getAcondFechaFinal()))
            throw new IllegalArgumentException("El acondicionamiento no puede finalizar antes de iniciarse.");
        if (after(dto.getAcondFechaFinal(), dto.getMadurFechaInicial()))
            throw new IllegalArgumentException("La maduración no puede comenzar antes de que finalice el acondicionamiento.");
        if (after(dto.getMadurFechaInicial(), dto.getMadurFechaFinal()))
            throw new IllegalArgumentException("La maduración no puede finalizar antes de iniciarse.");
        if (after(dto.getMadurFechaFinal(), dto.getCarbFechaInicial()))
            throw new IllegalArgumentException("La carbonatación no puede comenzar antes de que finalice la maduración.");
        if (after(dto.getCarbFechaInicial(), dto.getCarbFechaFinal()))
            throw new IllegalArgumentException("La carbonatación no puede finalizar antes de iniciarse.");
    }

    private void mapearDto(LoteCerveza lote, LoteFormDto dto) {
        validarOrdenFechas(dto);
        lote.setEstilo(dto.getEstilo());
        lote.setFechaElaboracion(dto.getFechaElaboracion());
        int numCoc = dto.getNumeroElaboraciones() != null ? dto.getNumeroElaboraciones() : 1;
        lote.setNumeroElaboraciones(numCoc);
        lote.setHoraInicioPrimeraElaboracion(dto.getHoraInicioPrimeraElaboracion());
        lote.setHoraFinPrimeraElaboracion(dto.getHoraFinPrimeraElaboracion());
        if (numCoc >= 2) {
            lote.setFechaSegundaElaboracion(dto.getFechaSegundaElaboracion());
            lote.setAguaSegundaElaboracion(dto.getAguaSegundaElaboracion());
            lote.setOgSegundaElaboracion(dto.getOgSegundaElaboracion());
            lote.setOgPrimeraElaboracion(dto.getOgPrimeraElaboracion());
            lote.setVolumenFinalPrimeraElaboracion(dto.getVolumenFinalPrimeraElaboracion());
            lote.setVolumenFinalSegundaElaboracion(dto.getVolumenFinalSegundaElaboracion());
            lote.setOgBrixSegundaElaboracion(dto.getOgBrixSegundaElaboracion());
            lote.setHoraInicioSegundaElaboracion(dto.getHoraInicioSegundaElaboracion());
            lote.setHoraFinSegundaElaboracion(dto.getHoraFinSegundaElaboracion());
        } else {
            lote.setFechaSegundaElaboracion(null);
            lote.setAguaSegundaElaboracion(null);
            lote.setOgSegundaElaboracion(null);
            lote.setOgPrimeraElaboracion(null);
            lote.setVolumenFinalPrimeraElaboracion(null);
            lote.setVolumenFinalSegundaElaboracion(null);
            lote.setOgBrixSegundaElaboracion(null);
            lote.setHoraInicioSegundaElaboracion(null);
            lote.setHoraFinSegundaElaboracion(null);
        }
        if (numCoc >= 3) {
            lote.setFechaTerceraElaboracion(dto.getFechaTerceraElaboracion());
            lote.setAguaTerceraElaboracion(dto.getAguaTerceraElaboracion());
            lote.setOgTerceraElaboracion(dto.getOgTerceraElaboracion());
            lote.setVolumenFinalTerceraElaboracion(dto.getVolumenFinalTerceraElaboracion());
            lote.setOgBrixTerceraElaboracion(dto.getOgBrixTerceraElaboracion());
            lote.setHoraInicioTerceraElaboracion(dto.getHoraInicioTerceraElaboracion());
            lote.setHoraFinTerceraElaboracion(dto.getHoraFinTerceraElaboracion());
        } else {
            lote.setFechaTerceraElaboracion(null);
            lote.setAguaTerceraElaboracion(null);
            lote.setOgTerceraElaboracion(null);
            lote.setVolumenFinalTerceraElaboracion(null);
            lote.setOgBrixTerceraElaboracion(null);
            lote.setHoraInicioTerceraElaboracion(null);
            lote.setHoraFinTerceraElaboracion(null);
        }
        if (numCoc >= 4) {
            lote.setFechaCuartaElaboracion(dto.getFechaCuartaElaboracion());
            lote.setAguaCuartaElaboracion(dto.getAguaCuartaElaboracion());
            lote.setOgCuartaElaboracion(dto.getOgCuartaElaboracion());
            lote.setVolumenFinalCuartaElaboracion(dto.getVolumenFinalCuartaElaboracion());
            lote.setOgBrixCuartaElaboracion(dto.getOgBrixCuartaElaboracion());
            lote.setHoraInicioCuartaElaboracion(dto.getHoraInicioCuartaElaboracion());
            lote.setHoraFinCuartaElaboracion(dto.getHoraFinCuartaElaboracion());
        } else {
            lote.setFechaCuartaElaboracion(null);
            lote.setAguaCuartaElaboracion(null);
            lote.setOgCuartaElaboracion(null);
            lote.setVolumenFinalCuartaElaboracion(null);
            lote.setOgBrixCuartaElaboracion(null);
            lote.setHoraInicioCuartaElaboracion(null);
            lote.setHoraFinCuartaElaboracion(null);
        }
        lote.setAguaUtilizada(dto.getAguaUtilizada());
        lote.setPhAgua(dto.getPhAgua());
        lote.setLitrosFinales(dto.getLitrosFinales());
        lote.setClarificante(dto.getClarificante());
        String unit = getTenantUnit();
        lote.setDensidadInicial(dto.getDensidadInicial());
        lote.setDensidadFinal(dto.getDensidadFinal());
        lote.setDensidadFinalFecha(dto.getDensidadFinalFecha());
        lote.setOgTemperatura(TempUtils.toStorage(dto.getOgTemperatura(), unit));
        lote.setFgTemperatura(TempUtils.toStorage(dto.getFgTemperatura(), unit));
        lote.setOgBrix(dto.getOgBrix());
        lote.setFgBrix(dto.getFgBrix());
        lote.setFermFechaInicial(dto.getFermFechaInicial());
        lote.setFermFechaFinalIdeal(dto.getFermFechaFinalIdeal());
        lote.setFermTemperatura(TempUtils.toStorage(dto.getFermTemperatura(), unit));
        lote.setFermFechaFinal(dto.getFermFechaFinal());
        lote.setNotasFermentacion(dto.getNotasFermentacion());
        lote.setAcondFechaInicial(dto.getAcondFechaInicial());
        lote.setAcondFechaFinalIdeal(dto.getAcondFechaFinalIdeal());
        lote.setAcondTemperatura(TempUtils.toStorage(dto.getAcondTemperatura(), unit));
        lote.setAcondFechaFinal(dto.getAcondFechaFinal());
        lote.setNotasAcondicionamiento(dto.getNotasAcondicionamiento());
        lote.setMadurFechaInicial(dto.getMadurFechaInicial());
        lote.setMadurFechaFinalIdeal(dto.getMadurFechaFinalIdeal());
        lote.setMadurTemperatura(TempUtils.toStorage(dto.getMadurTemperatura(), unit));
        lote.setMadurFechaFinal(dto.getMadurFechaFinal());
        lote.setNotasMaduracion(dto.getNotasMaduracion());
        lote.setCarbFechaInicial(dto.getCarbFechaInicial());
        lote.setCarbFechaFinalIdeal(dto.getCarbFechaFinalIdeal());
        lote.setCarbTemperatura(TempUtils.toStorage(dto.getCarbTemperatura(), unit));
        lote.setCarbFechaFinal(dto.getCarbFechaFinal());
        lote.setCarbValidacion(dto.getCarbValidacion());
        lote.setCarbDestino(dto.getCarbDestino());
        lote.setObservaciones(dto.getObservaciones());
        lote.setNotasCata(dto.getNotasCata());

        lote.getItemsFactura().clear();
        lote.getEscalones().clear();
        lote.getCarbSplits().clear();
        if (lote.getId() != null) {
            em.flush(); // fuerza los DELETE de orphans antes de los INSERT nuevos (solo en actualizar)
        }
        processCarbSplits(lote, dto);
        processEscalones(lote, "ACONDICIONAMIENTO",
                dto.getAcondEscalonTemperaturas(), dto.getAcondEscalonFechasObj(),
                dto.getAcondEscalonFechasReal(),   dto.getAcondEscalonLogrados(),
                dto.getAcondEscalonNotasArr(), unit);
        processEscalones(lote, "MADURACION",
                dto.getMadurEscalonTemperaturas(), dto.getMadurEscalonFechasObj(),
                dto.getMadurEscalonFechasReal(),   dto.getMadurEscalonLogrados(),
                dto.getMadurEscalonNotasArr(), unit);
        List<Long> itemsIds = dto.getItemsIds();
        List<java.math.BigDecimal> itemsCantidades = dto.getItemsCantidades();
        if (itemsIds != null) {
            for (int i = 0; i < itemsIds.size(); i++) {
                Long itemId = itemsIds.get(i);
                java.math.BigDecimal cant = (itemsCantidades != null && i < itemsCantidades.size())
                        ? itemsCantidades.get(i) : null;
                if (itemId == null || cant == null || cant.compareTo(java.math.BigDecimal.ZERO) < 0) continue;
                final java.math.BigDecimal cantFinal = cant;
                facturaItemRepo.findById(itemId).ifPresent(item -> {
                    LoteItemFactura lif = new LoteItemFactura();
                    lif.setLote(lote);
                    lif.setItem(item);
                    lif.setCantidadAsignada(cantFinal);
                    lote.getItemsFactura().add(lif);
                });
            }
        }

        if (dto.getRecetaId() != null) {
            recetaRepo.findById(dto.getRecetaId()).ifPresent(lote::setReceta);
        } else {
            lote.setReceta(null);
        }

        lote.setReceta2(dto.getReceta2Id() != null && numCoc >= 2
                ? recetaRepo.findById(dto.getReceta2Id()).orElse(null)
                : null);

        lote.setReceta3(dto.getReceta3Id() != null && numCoc >= 3
                ? recetaRepo.findById(dto.getReceta3Id()).orElse(null)
                : null);

        lote.setReceta4(dto.getReceta4Id() != null && numCoc >= 4
                ? recetaRepo.findById(dto.getReceta4Id()).orElse(null)
                : null);

        if (dto.getEquipoFermentadorId() != null) {
            equipoRepo.findById(dto.getEquipoFermentadorId()).ifPresent(lote::setEquipoFermentador);
        } else {
            lote.setEquipoFermentador(null);
        }
    }

    private String generarCodigo(String estilo) {
        if (estilo == null || estilo.isBlank()) estilo = "LOT";
        String prefix = estilo.trim().toUpperCase().replaceAll("[^A-Z]", "");
        prefix = prefix.length() >= 3 ? prefix.substring(0, 3) : prefix;
        String tenantId = TenantContext.getCurrentTenant();
        // Native queries no disparan flush automático en Hibernate; forzarlo para ver
        // inserts previos de la misma transacción (ej: dos lotes del mismo estilo seguidos).
        em.flush();
        Integer max = loteRepo.findMaxConsecutivoPorPrefix(prefix, tenantId);
        int siguiente = (max == null ? 0 : max) + 1;
        return String.format("%s-%03d", prefix, siguiente);
    }

    private void agregarIngredientes(LoteCerveza lote, LoteFormDto dto) {
        agregarLista(lote, dto.getMaltas(), TipoIngrediente.MALTA);
        agregarLista(lote, dto.getLupulos(), TipoIngrediente.LUPULO);
        agregarLista(lote, dto.getLevaduras(), TipoIngrediente.LEVADURA);
        agregarLista(lote, dto.getClarificantes(), TipoIngrediente.CLARIFICANTE);
    }

    private void agregarLista(LoteCerveza lote, List<InsumoDto> lista, TipoIngrediente tipo) {
        if (lista == null) return;
        for (InsumoDto dto : lista) {
            if (dto.isEmpty()) continue;
            // DRY: delegado a UnidadUtils centralizado
            String cantNorm = UnidadUtils.normalizarParaAlmacenamiento(dto.getCantidad(), dto.getUnidad());
            Ingrediente ing = new Ingrediente(tipo, dto.getNombre(), cantNorm, lote);
            lote.getIngredientes().add(ing);
        }
    }

    /**
     * Descuenta todos los ingredientes del inventario dentro de la misma transacción
     * que el @Transactional de guardar/actualizar (propagation=REQUIRED por defecto).
     * Si cualquier operación falla, el rollback deshace TODOS los descuentos.
     *
     * @return nombres de ingredientes donde el stock era insuficiente (advertencias, no errores)
     */
    private List<String> descontarInventario(List<Ingrediente> ingredientes) {
        return descontarInventario(ingredientes, null);
    }

    private List<String> descontarInventario(List<Ingrediente> ingredientes, String codigoLote) {
        List<String> insuficientes = new ArrayList<>();
        for (Ingrediente ing : ingredientes) {
            String advertencia = insumoService.descontarIngrediente(ing.getNombre(), ing.getCantidad(), codigoLote);
            if (advertencia != null) {
                insuficientes.add(advertencia);
            }
        }
        return insuficientes;
    }

    private void restaurarInventario(List<Ingrediente> ingredientes) {
        restaurarInventario(ingredientes, null);
    }

    private void restaurarInventario(List<Ingrediente> ingredientes, String codigoLote) {
        for (Ingrediente ing : ingredientes) {
            insumoService.restaurarIngrediente(ing.getNombre(), ing.getCantidad(), codigoLote);
        }
    }

    public LoteFormDto toLoteFormDto(LoteCerveza lote) {
        return loteMapper.toLoteFormDto(lote);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> suggest(String q) {
        if (q == null || q.isBlank() || q.trim().length() < 2) return List.of();
        return loteRepo.search(q.trim(), PageRequest.of(0, 6)).stream()
            .map(l -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id",         l.getId());
                m.put("codigoLote", l.getCodigoLote());
                m.put("estilo",     l.getEstilo() != null ? l.getEstilo() : "");
                m.put("fase",       l.isCompletado() ? "Completado" : l.getFaseActual());
                m.put("completado", l.isCompletado());
                m.put("url",        "/ver/" + l.getId());
                m.put("carbDestino",  l.getCarbDestino()   != null ? l.getCarbDestino()   : "");
                m.put("litrosFinales", l.getLitrosFinales() != null ? l.getLitrosFinales() : "");
                return m;
            }).toList();
    }

    private List<String> descontarEnvases(java.util.Collection<LoteItemFactura> items, String codigoLote) {
        var insuficientes = new ArrayList<String>();
        for (LoteItemFactura lif : items) {
            if (lif.getItem() == null || !"ENVASE".equals(lif.getItem().getTipoInsumo())) continue;
            String nombre   = lif.getItem().getNombre();
            String cantidad = lif.getCantidadAsignada() != null
                    ? lif.getCantidadAsignada().toPlainString() : "0";
            Optional.ofNullable(insumoService.descontarIngrediente(nombre, cantidad, codigoLote))
                    .ifPresent(insuficientes::add);
        }
        return insuficientes;
    }

    private void restaurarEnvases(java.util.Collection<LoteItemFactura> items, String codigoLote) {
        for (LoteItemFactura lif : items) {
            if (lif.getItem() == null || !"ENVASE".equals(lif.getItem().getTipoInsumo())) continue;
            String nombre   = lif.getItem().getNombre();
            String cantidad = lif.getCantidadAsignada() != null
                    ? lif.getCantidadAsignada().toPlainString() : "0";
            insumoService.restaurarIngrediente(nombre, cantidad, codigoLote);
        }
    }

    private boolean envasesIguales(List<LoteItemFactura> antes, List<LoteItemFactura> despues) {
        if (antes.size() != despues.size()) return false;
        var keysBefore = antes.stream()
                .map(l -> l.getItem().getId() + "|" + l.getCantidadAsignada())
                .sorted().toList();
        var keysAfter = despues.stream()
                .map(l -> l.getItem().getId() + "|" + l.getCantidadAsignada())
                .sorted().toList();
        return keysBefore.equals(keysAfter);
    }

    public void actualizarHora(Long id, String campo, String valor) {
        LoteCerveza lote = loteRepo.findById(id)
                .orElseThrow(() -> new LoteNoEncontradoException(id));
        java.time.LocalTime hora = (valor != null && !valor.isBlank())
                ? java.time.LocalTime.parse(valor) : null;
        switch (campo) {
            case "horaInicioPrimeraElaboracion"  -> lote.setHoraInicioPrimeraElaboracion(hora);
            case "horaFinPrimeraElaboracion"     -> lote.setHoraFinPrimeraElaboracion(hora);
            case "horaInicioSegundaElaboracion"  -> lote.setHoraInicioSegundaElaboracion(hora);
            case "horaFinSegundaElaboracion"     -> lote.setHoraFinSegundaElaboracion(hora);
            case "horaInicioTerceraElaboracion"  -> lote.setHoraInicioTerceraElaboracion(hora);
            case "horaFinTerceraElaboracion"     -> lote.setHoraFinTerceraElaboracion(hora);
            case "horaInicioCuartaElaboracion"   -> lote.setHoraInicioCuartaElaboracion(hora);
            case "horaFinCuartaElaboracion"      -> lote.setHoraFinCuartaElaboracion(hora);
            default -> throw new IllegalArgumentException("Campo de hora inválido: " + campo);
        }
        loteRepo.save(lote);
        log.info("Hora actualizada en lote {}: {}={}", id, campo, valor);
    }

    private String currentUser() {
        try {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            return auth != null ? auth.getName() : "sistema";
        } catch (Exception e) {
            return "sistema";
        }
    }

    private String getTenantUnit() {
        return tenantRepo.findById(TenantContext.getCurrentTenant())
                .map(t -> t.getUnidadTemperatura())
                .orElse("C");
    }

    // Crea o actualiza la lectura auto-generada (notas="OG inicial" / "FG final").
    // Usar upsert tanto en guardar() como en actualizar() evita duplicados si el
    // método se llama más de una vez sobre el mismo lote.
    private void upsertLecturaAuto(LoteCerveza lote, String notas,
                                   LocalDate fecha, Integer densidad,
                                   java.math.BigDecimal temperatura) {
        LecturaFermentacion l = lecturaRepo.findFirstByLoteIdAndNotas(lote.getId(), notas)
                .orElseGet(() -> {
                    LecturaFermentacion n = new LecturaFermentacion();
                    n.setLote(lote);
                    n.setNotas(notas);
                    return n;
                });
        l.setFecha(fecha);
        l.setDensidad(densidad);
        l.setTemperatura(temperatura);
        lecturaRepo.save(l);
    }

    /**
     * Estima el costo de producción multiplicando la cantidad de cada ingrediente
     * por el precio unitario configurado en InsumoInventario.
     * Retorna null si ningún ingrediente tiene precio registrado.
     */
    @Transactional(readOnly = true)
    public java.math.BigDecimal calcularCostoEstimado(LoteCerveza lote) {
        List<Ingrediente> ingredientes = lote.getIngredientes();
        if (ingredientes.isEmpty()) return null;
        java.math.BigDecimal total = java.math.BigDecimal.ZERO;
        boolean hayAlguno = false;
        for (Ingrediente ing : ingredientes) {
            Optional<com.alera.model.InsumoInventario> opt =
                    insumoService.buscarPorNombreExacto(ing.getNombre());
            if (opt.isEmpty()) continue;
            com.alera.model.InsumoInventario insumo = opt.get();
            if (insumo.getCostoUnitario() == null) continue;
            java.math.BigDecimal cantidadBase = UnidadUtils.parsearYConvertir(ing.getCantidad());
            java.math.BigDecimal cantidadEnUnidad = toInventoryUnit(cantidadBase, insumo.getUnidad());
            total = total.add(cantidadEnUnidad.multiply(insumo.getCostoUnitario()));
            hayAlguno = true;
        }
        return hayAlguno ? total.setScale(2, java.math.RoundingMode.HALF_UP) : null;
    }

    private static java.math.BigDecimal toInventoryUnit(java.math.BigDecimal baseValue, String unidad) {
        if (baseValue == null || unidad == null) return java.math.BigDecimal.ZERO;
        return switch (unidad.trim()) {
            case "kg", "L" -> baseValue.divide(
                    java.math.BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
            default -> baseValue; // gr, mL, und, gal — pasar directo
        };
    }

    // Comparación de BigDecimal que ignora la escala (20 == 20.00).
    private static boolean tempCambiada(java.math.BigDecimal antes, java.math.BigDecimal despues) {
        if (antes == null && despues == null) return false;
        if (antes == null || despues == null) return true;
        return antes.compareTo(despues) != 0;
    }

    private void verificarLimiteLotes() {
        String tenantId = TenantContext.getCurrentTenant();
        tenantRepo.findById(tenantId).ifPresent(t -> {
            if (t.getMaxLotes() != null && loteRepo.count() >= t.getMaxLotes()) {
                throw new RuntimeException(
                    "Límite de lotes alcanzado para este plan (" + t.getMaxLotes() + " máx.). " +
                    "Contacta al administrador para ampliar tu plan.");
            }
        });
    }

    private void processEscalones(LoteCerveza lote, String fase,
            List<String> temps, List<String> fechasObj, List<String> fechasReal,
            List<String> logrados, List<String> notasArr, String tempUnit) {
        if (temps == null) return;
        for (int i = 0; i < temps.size(); i++) {
            String tempStr = get(temps, i);
            if (tempStr == null || tempStr.isBlank()) continue;
            java.math.BigDecimal tempVal;
            try { tempVal = new java.math.BigDecimal(tempStr); }
            catch (NumberFormatException ex) { continue; }
            EscalonTemperatura e = new EscalonTemperatura();
            e.setLote(lote);
            e.setFase(fase);
            e.setTemperaturaObjetivo(TempUtils.toStorage(tempVal, tempUnit));
            e.setFechaObjetivo(parseDate(get(fechasObj, i)));
            e.setFechaReal(parseDate(get(fechasReal, i)));
            e.setLogrado("true".equals(get(logrados, i)));
            String n = get(notasArr, i);
            e.setNotas(n != null && n.isBlank() ? null : n);
            e.setOrden(i);
            lote.getEscalones().add(e);
        }
    }

    private static String get(List<String> list, int i) {
        return (list != null && i < list.size()) ? list.get(i) : null;
    }

    private void processCarbSplits(LoteCerveza lote, LoteFormDto dto) {
        List<String> metodos = dto.getSplitMetodos();
        if (metodos == null || metodos.isEmpty()) {
            // No hay splits — mantener campos escalares legacy tal como venían en el DTO
            lote.setCarbMetodo(dto.getCarbMetodo());
            lote.setCarbCo2Objetivo(dto.getCarbCo2Objetivo());
            lote.setCarbCo2Real(dto.getCarbCo2Real());
            lote.setCarbAzucarTipo(dto.getCarbAzucarTipo());
            lote.setCarbAzucarGramos(dto.getCarbAzucarGramos());
            lote.setCarbPresionPsi(dto.getCarbPresionPsi());
            lote.setCarbTiempoHoras(dto.getCarbTiempoHoras());
            lote.setCarbTecnica(dto.getCarbTecnica());
            return;
        }
        for (int i = 0; i < metodos.size(); i++) {
            String metodo = get(metodos, i);
            if (metodo == null || metodo.isBlank()) continue;
            com.alera.model.CarbSplit split = new com.alera.model.CarbSplit();
            split.setLote(lote);
            split.setOrden(i);
            split.setMetodo(metodo);
            split.setVolumen(parseBD(get(dto.getSplitVolumenes(), i)));
            split.setAzucarTipo(nullIfBlank(get(dto.getSplitAzucarTipos(), i)));
            split.setAzucarGramos(parseBD(get(dto.getSplitAzucarGramos(), i)));
            split.setPresionPsi(parseBD(get(dto.getSplitPresionPsis(), i)));
            String horasStr = get(dto.getSplitTiempoHoras(), i);
            if (horasStr != null && !horasStr.isBlank()) {
                try { split.setTiempoHoras(Integer.parseInt(horasStr)); } catch (NumberFormatException ignored) {}
            }
            split.setTecnica(nullIfBlank(get(dto.getSplitTecnicas(), i)));
            split.setCo2Objetivo(parseBD(get(dto.getSplitCo2Objetivos(), i)));
            split.setCo2Real(parseBD(get(dto.getSplitCo2Reales(), i)));
            split.setNotas(nullIfBlank(get(dto.getSplitNotas(), i)));
            lote.getCarbSplits().add(split);
        }
        // Actualizar campos escalares legacy con los valores del primer split (backward compat)
        if (!lote.getCarbSplits().isEmpty()) {
            com.alera.model.CarbSplit first = lote.getCarbSplits().get(0);
            lote.setCarbMetodo(first.getMetodo());
            lote.setCarbCo2Objetivo(first.getCo2Objetivo());
            lote.setCarbCo2Real(first.getCo2Real());
            lote.setCarbAzucarTipo(first.getAzucarTipo());
            lote.setCarbAzucarGramos(first.getAzucarGramos());
            lote.setCarbPresionPsi(first.getPresionPsi());
            lote.setCarbTiempoHoras(first.getTiempoHoras());
            lote.setCarbTecnica(first.getTecnica());
        }
    }

    private static java.math.BigDecimal parseBD(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new java.math.BigDecimal(s.replace(',', '.')); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static String nullIfBlank(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> buildCarbSplitInit(LoteCerveza lote) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (!lote.getCarbSplits().isEmpty()) {
            for (com.alera.model.CarbSplit s : lote.getCarbSplits()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("volumen",   s.getVolumen()      != null ? s.getVolumen().toPlainString()      : "");
                m.put("metodo",    s.getMetodo()       != null ? s.getMetodo()                       : "");
                m.put("azucarTipo",   s.getAzucarTipo()  != null ? s.getAzucarTipo()                   : "");
                m.put("azucarGramos", s.getAzucarGramos()!= null ? s.getAzucarGramos().toPlainString() : "");
                m.put("presionPsi",   s.getPresionPsi()  != null ? s.getPresionPsi().toPlainString()   : "");
                m.put("tiempoHoras",  s.getTiempoHoras() != null ? s.getTiempoHoras().toString()       : "");
                m.put("tecnica",      s.getTecnica()     != null ? s.getTecnica()                      : "");
                m.put("co2Objetivo",  s.getCo2Objetivo() != null ? s.getCo2Objetivo().toPlainString()  : "");
                m.put("co2Real",      s.getCo2Real()     != null ? s.getCo2Real().toPlainString()      : "");
                m.put("notas",        s.getNotas()       != null ? s.getNotas()                        : "");
                result.add(m);
            }
        } else if (lote.getCarbMetodo() != null && !lote.getCarbMetodo().isBlank()) {
            // Backward compat — un único split sintetizado desde los campos escalares
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("volumen",   "");
            m.put("metodo",    lote.getCarbMetodo());
            m.put("azucarTipo",   lote.getCarbAzucarTipo()   != null ? lote.getCarbAzucarTipo()                    : "");
            m.put("azucarGramos", lote.getCarbAzucarGramos() != null ? lote.getCarbAzucarGramos().toPlainString()  : "");
            m.put("presionPsi",   lote.getCarbPresionPsi()   != null ? lote.getCarbPresionPsi().toPlainString()    : "");
            m.put("tiempoHoras",  lote.getCarbTiempoHoras()  != null ? lote.getCarbTiempoHoras().toString()        : "");
            m.put("tecnica",      lote.getCarbTecnica()      != null ? lote.getCarbTecnica()                       : "");
            m.put("co2Objetivo",  lote.getCarbCo2Objetivo()  != null ? lote.getCarbCo2Objetivo().toPlainString()   : "");
            m.put("co2Real",      lote.getCarbCo2Real()      != null ? lote.getCarbCo2Real().toPlainString()       : "");
            m.put("notas",        "");
            result.add(m);
        }
        return result;
    }

    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDate.parse(s); } catch (Exception ex) { return null; }
    }

    @Transactional(readOnly = true)
    public com.alera.dto.ComparativaEstiloDto compararConEstilo(LoteCerveza lote) {
        String tenantId = TenantContext.getCurrentTenant();
        List<Object[]> rows = loteRepo.promediosPorEstilo(lote.getEstilo(), lote.getId(), tenantId);
        if (rows.isEmpty() || rows.get(0)[0] == null) {
            return new com.alera.dto.ComparativaEstiloDto(0, null, null, null, null);
        }
        Object[] r = rows.get(0);
        int total = ((Number) r[0]).intValue();
        if (total == 0) return new com.alera.dto.ComparativaEstiloDto(0, null, null, null, null);
        return new com.alera.dto.ComparativaEstiloDto(
                total,
                r[1] != null ? ((Number) r[1]).doubleValue() : null,
                r[2] != null ? ((Number) r[2]).doubleValue() : null,
                r[3] != null ? ((Number) r[3]).doubleValue() : null,
                r[4] != null ? ((Number) r[4]).doubleValue() : null
        );
    }
}
