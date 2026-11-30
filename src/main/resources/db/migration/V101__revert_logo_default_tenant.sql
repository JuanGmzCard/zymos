-- Revierte el logo del tenant 'default' para mostrar el ícono de gota por defecto
UPDATE tenants SET logo_url = '' WHERE subdomain = 'default';
