-- =============================================================================
-- Prints the schema of the current database in a form two databases can be
-- diffed on (rebaseline runbook, step 5):
--
--   psql -X -At -d <db>              -f scripts/schema-fingerprint.sql > live.txt
--   psql -X -At -d rebaseline_check  -f scripts/schema-fingerprint.sql > fresh.txt
--   diff live.txt fresh.txt          # must print nothing
--
-- A plain pg_dump diff flags two differences that change nothing:
--   * column order (a column added later by ALTER sits at the end of the table);
--   * how Postgres stores a value list: ARRAY[('A'::character varying)::text, ...]
--     on a database built by the old migrations, (ARRAY['A'::character varying, ...])::text[]
--     on a fresh one, in CHECK constraints and partial-index predicates.
-- This lists every object sorted by name, and in CHECK and index definitions it
-- drops type casts and brackets, so both spellings of the same list match.
-- Column types, NOT NULL and defaults are compared as they are, so a changed
-- type still shows up. The Flyway history tables are left out.
-- =============================================================================

WITH tables AS (
    SELECT c.oid, c.relname
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm')
      AND c.relname NOT LIKE 'flyway_schema_history%'
)
SELECT line FROM (
    SELECT 'extension ' || extname AS line FROM pg_extension WHERE extname <> 'plpgsql'
    UNION ALL
    SELECT 'table ' || t.relname || ' kind=' || c.relkind::text
    FROM tables t JOIN pg_class c ON c.oid = t.oid
    UNION ALL
    SELECT 'column ' || t.relname || '.' || a.attname
           || ' ' || format_type(a.atttypid, a.atttypmod)
           || CASE WHEN a.attnotnull THEN ' not null' ELSE '' END
           || COALESCE(' default ' || pg_get_expr(d.adbin, d.adrelid), '')
    FROM tables t
    JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum > 0 AND NOT a.attisdropped
    LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
    UNION ALL
    SELECT 'constraint ' || t.relname || '.' || con.conname || ' ' || con.contype::text || ' '
           || regexp_replace(regexp_replace(regexp_replace(pg_get_constraintdef(con.oid),
                  '::(character varying|character|text|integer|bigint|smallint|numeric|double precision|real|boolean|date|uuid|jsonb|json|interval|timestamp with time zone|timestamp without time zone|time without time zone)(\(\d+(,\d+)?\))?(\[\])?',
                  '', 'g'), '[()]', '', 'g'), '\s+', ' ', 'g')
    FROM tables t JOIN pg_constraint con ON con.conrelid = t.oid
    UNION ALL
    SELECT 'index ' || t.relname || '.' || i.relname || ' '
           || regexp_replace(regexp_replace(regexp_replace(pg_get_indexdef(i.oid),
                  '::(character varying|character|text|integer|bigint|smallint|numeric|double precision|real|boolean|date|uuid|jsonb|json|interval|timestamp with time zone|timestamp without time zone|time without time zone)(\(\d+(,\d+)?\))?(\[\])?',
                  '', 'g'), '[()]', '', 'g'), '\s+', ' ', 'g')
    FROM tables t JOIN pg_index x ON x.indrelid = t.oid JOIN pg_class i ON i.oid = x.indexrelid
    UNION ALL
    SELECT 'sequence ' || c.relname || ' ' || format_type(s.seqtypid, NULL)
    FROM pg_sequence s JOIN pg_class c ON c.oid = s.seqrelid
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relname NOT LIKE 'flyway_schema_history%'
    UNION ALL
    SELECT 'trigger ' || t.relname || '.' || tg.tgname || ' ' || pg_get_triggerdef(tg.oid)
    FROM tables t JOIN pg_trigger tg ON tg.tgrelid = t.oid AND NOT tg.tgisinternal
    UNION ALL
    SELECT 'function ' || p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')'
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    LEFT JOIN pg_depend dep ON dep.objid = p.oid AND dep.deptype = 'e'
    WHERE n.nspname = 'public' AND dep.objid IS NULL
) s
ORDER BY line;
