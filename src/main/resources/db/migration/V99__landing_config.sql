-- V99: Tabla de configuración del landing page (editable por SUPERADMIN)
-- Sin tenant_id — es configuración global de la plataforma.
CREATE TABLE landing_config (
    clave       VARCHAR(200) NOT NULL PRIMARY KEY,
    valor       TEXT         NOT NULL,
    updated_at  TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
