-- The rollback of attestations-membership.sql on grit_kalandra: puts grit.attestations' `member
-- BOOLEAN` back for `membership`, true where it was `full`, and drops grit.authors and grit.links,
-- which read the column, for the older jar's start to recreate, so that a jar whose realms attest
-- no program serves the database again. Run it with serve stopped, before that jar's serve starts
-- on the database.
--
-- It holds no COMMIT: run as it is, it prints what it would change and rolls back as psql
-- disconnects; with COMMIT after it, it keeps what it printed.
--
--   psql -q -v ON_ERROR_STOP=1 -d grit_kalandra -f - < attestations-membership-reverse.sql            (dry run)
--   psql -q -v ON_ERROR_STOP=1 -d grit_kalandra -f - -c COMMIT < attestations-membership-reverse.sql  (the run)
--
-- It counts 1 under `grit.attestations membership dropped` while `membership` is there, and under
-- `grit.attestations automated forgotten` each attestation of a program, which becomes not a
-- member: the older jar knows no program. No attestation is deleted. A second run changes nothing.
BEGIN;
SET LOCAL client_min_messages = warning;

CREATE TEMP TABLE attestations_membership_reverse (what TEXT PRIMARY KEY, n BIGINT NOT NULL) ON COMMIT DROP;

INSERT INTO attestations_membership_reverse
SELECT 'grit.attestations membership dropped', count(*)
  FROM information_schema.columns
 WHERE table_schema = 'grit' AND table_name = 'attestations' AND column_name = 'membership';

-- Read through the row's JSON, so that it reads no column that may not be there.
INSERT INTO attestations_membership_reverse
SELECT 'grit.attestations automated forgotten', count(*)
  FROM grit.attestations a
 WHERE to_jsonb(a) ->> 'membership' = 'automated';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'grit' AND table_name = 'attestations'
                  AND column_name = 'membership') THEN
        DROP VIEW IF EXISTS grit.authors;
        DROP VIEW IF EXISTS grit.links;
        ALTER TABLE grit.attestations ADD COLUMN member BOOLEAN;
        UPDATE grit.attestations SET member = membership = 'full';
        ALTER TABLE grit.attestations
            ALTER COLUMN member SET NOT NULL,
            DROP COLUMN membership;
    END IF;
END $$;

SELECT what, n FROM attestations_membership_reverse ORDER BY what;
