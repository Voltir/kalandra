-- grit's attestations-membership.sql as a data file (ops/data.tsv): replaces grit.attestations'
-- `member BOOLEAN` with `membership TEXT`, `full` where it was true and `none` where it was false,
-- for the build whose realms attest a program they installed. grit.links reads the column and
-- grit.authors reads grit.links, so both views are dropped, and the new serve's start recreates
-- them. Its statements are grit's core/dbos/it/resources/attestations-membership.sql's, at the
-- commit the jar is built against, which ops/edge-proof.sh checks; around them, only its counts.
--
-- It holds no COMMIT: run as it is, it prints what it would change and rolls back as psql
-- disconnects; with COMMIT after it, it keeps what it printed.
--
--   psql -q -v ON_ERROR_STOP=1 -d grit_kalandra -f - < attestations-membership.sql            (dry run)
--   psql -q -v ON_ERROR_STOP=1 -d grit_kalandra -f - -c COMMIT < attestations-membership.sql  (the run)
--
-- It counts 1 under `grit.attestations membership added` while `member` is there, and 0 once it is
-- gone. No attestation is deleted, and `grit.attestations deleted` counts 0. A second run changes
-- nothing.
BEGIN;
SET LOCAL client_min_messages = warning;

CREATE TEMP TABLE attestations_membership (what TEXT PRIMARY KEY, n BIGINT NOT NULL) ON COMMIT DROP;

INSERT INTO attestations_membership
SELECT 'grit.attestations membership added', count(*)
  FROM information_schema.columns
 WHERE table_schema = 'grit' AND table_name = 'attestations' AND column_name = 'member';

INSERT INTO attestations_membership SELECT 'grit.attestations before', count(*) FROM grit.attestations;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'grit' AND table_name = 'attestations'
                  AND column_name = 'member') THEN
        DROP VIEW IF EXISTS grit.authors;
        DROP VIEW IF EXISTS grit.links;
        ALTER TABLE grit.attestations ADD COLUMN membership TEXT;
        UPDATE grit.attestations SET membership = CASE WHEN member THEN 'full' ELSE 'none' END;
        ALTER TABLE grit.attestations
            ALTER COLUMN membership SET NOT NULL,
            ADD CONSTRAINT attestations_membership_check
                CHECK (membership IN ('full', 'automated', 'none')),
            DROP COLUMN member;
    END IF;
END $$;

INSERT INTO attestations_membership
SELECT 'grit.attestations deleted', (SELECT n FROM attestations_membership WHERE what = 'grit.attestations before') - count(*)
  FROM grit.attestations;
DELETE FROM attestations_membership WHERE what = 'grit.attestations before';

SELECT what, n FROM attestations_membership ORDER BY what;
