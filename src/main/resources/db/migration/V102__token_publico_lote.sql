-- V102: Token público único por lote — para URLs de trazabilidad pública (QR en barriles/etiquetas)
ALTER TABLE lotes_cerveza ADD COLUMN IF NOT EXISTS token_publico VARCHAR(36);

-- Generar UUID para todos los lotes existentes (incluidos los soft-deleted para consistencia)
UPDATE lotes_cerveza SET token_publico = gen_random_uuid()::VARCHAR WHERE token_publico IS NULL;

-- Índice único — no parcial porque el token debe ser único globalmente incluyendo eliminados
CREATE UNIQUE INDEX IF NOT EXISTS ux_lotes_token_publico ON lotes_cerveza(token_publico);
