-- V6: The platform's display name. V1 is left as it was, because editing an applied
-- migration changes its checksum and Flyway would then refuse to start on existing databases.

UPDATE public.global_configs SET value = 'Socrates', updated_at = now() WHERE key = 'platform.name';
