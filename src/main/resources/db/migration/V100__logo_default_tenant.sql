-- Asigna el logo SVG al tenant 'default' si aún no tiene logo configurado
UPDATE tenants
SET logo_url = '/img/logo.svg'
WHERE subdomain = 'default'
  AND (logo_url IS NULL OR logo_url = '');
