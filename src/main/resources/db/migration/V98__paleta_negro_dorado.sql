-- Paleta Negro / Dorado / Gris para tenants default y demo
UPDATE tenants
SET color_navbar       = '#111111',
    color_primary      = '#1C1C1C',
    color_accent       = '#C9A028',
    color_accent_hover = '#E0B840',
    color_cream        = '#F0F0F0',
    color_body_bg      = '#F4F4F4'
WHERE subdomain IN ('default', 'demo');