-- Manual entries for a promoter who had no applicant account yet were saved with no applicant
-- user id: the account is created only after the entry is committed, and nothing linked it
-- back. The lease/permit, its t_application_master row and its site_master row were left NULL,
-- so the promoter could not see the entry or the site. The code now links new entries; this
-- links the existing ones to accounts that exist now.
--
-- Account resolution matches ManualMiningEntryServiceImpl.resolveApplicantUserId:
--   company (or a company registration no.) -> t_citizens.company_registration_number
--   licensed (or a licence no.)             -> t_citizens.license_no (business licence first)
--   otherwise                               -> t_citizens.cid
--   then, if nothing matched, t_citizens.username = that number (as the code does)
-- surface_collection_permit keeps only the CID, so those match on CID alone.
-- Only NULL values are filled. Safe to re-run.

DROP TABLE IF EXISTS manual_entry_links;

CREATE TEMP TABLE manual_entry_links AS
WITH lease_like AS (
    SELECT 'MINING_LEASE' AS lease_type, application_number AS app_no, applicant_type,
           applicant_cid, license_no, business_license_no, company_registration_no
      FROM mas_db.t_mining_lease_application WHERE is_manual_entry = 'TRUE'
    UNION ALL
    SELECT 'QUARRY_LEASE', application_number, applicant_type,
           applicant_cid, license_no, business_license_no, company_registration_no
      FROM mas_db.t_quarry_lease_application WHERE is_manual_entry = 'TRUE'
    UNION ALL
    SELECT 'STOCK_LIFTING', application_no, applicant_type,
           applicant_cid, license_no, business_license_no, company_registration_no
      FROM mas_db.stock_lifting_application WHERE is_manual_entry = 'TRUE'
    UNION ALL
    SELECT 'SURFACE_COLLECTION', application_no, NULL,
           applicant_cid, NULL, NULL, NULL
      FROM mas_db.surface_collection_permit WHERE is_manual_entry = 'TRUE'
),
-- identifiers trimmed; '' when empty or a placeholder such as '-' or 'N/A' (as in the code)
cleaned AS (
    SELECT lease_type, app_no, applicant_type,
           CASE WHEN trim(coalesce(applicant_cid, '')) ~* '^(-+|n/?a|nil|none|null)$' THEN '' ELSE trim(coalesce(applicant_cid, '')) END AS applicant_cid,
           CASE WHEN trim(coalesce(license_no, '')) ~* '^(-+|n/?a|nil|none|null)$' THEN '' ELSE trim(coalesce(license_no, '')) END AS license_no,
           CASE WHEN trim(coalesce(business_license_no, '')) ~* '^(-+|n/?a|nil|none|null)$' THEN '' ELSE trim(coalesce(business_license_no, '')) END AS business_license_no,
           CASE WHEN trim(coalesce(company_registration_no, '')) ~* '^(-+|n/?a|nil|none|null)$' THEN '' ELSE trim(coalesce(company_registration_no, '')) END AS company_registration_no
      FROM lease_like
),
keyed AS (
    SELECT lease_type, app_no,
           CASE
               WHEN lower(trim(coalesce(applicant_type, ''))) = 'company'
                    OR nullif(trim(company_registration_no), '') IS NOT NULL
                   THEN 'CRN'
               WHEN lower(trim(coalesce(applicant_type, ''))) = 'licensed'
                    OR coalesce(nullif(trim(business_license_no), ''), nullif(trim(license_no), '')) IS NOT NULL
                   THEN 'LICENSE'
               ELSE 'CID'
           END AS key_type,
           trim(coalesce(company_registration_no, '')) AS crn,
           coalesce(nullif(trim(business_license_no), ''), nullif(trim(license_no), '')) AS licence,
           nullif(trim(applicant_cid), '') AS cid
      FROM cleaned
)
SELECT k.lease_type, k.app_no,
       COALESCE(
           CASE k.key_type
               WHEN 'CRN'     THEN (SELECT c.id FROM mas_db.t_citizens c WHERE c.company_registration_number = k.crn ORDER BY c.id LIMIT 1)
               WHEN 'LICENSE' THEN (SELECT c.id FROM mas_db.t_citizens c WHERE c.license_no = k.licence ORDER BY c.id LIMIT 1)
               ELSE                (SELECT c.id FROM mas_db.t_citizens c WHERE c.cid = k.cid ORDER BY c.id LIMIT 1)
           END,
           -- same fallback as the code: the number may be someone's login under another type
           (SELECT c.id FROM mas_db.t_citizens c
             WHERE c.username = COALESCE(nullif(k.crn, ''), k.licence, k.cid) ORDER BY c.id LIMIT 1)
       ) AS user_id
  FROM keyed k;

DELETE FROM manual_entry_links WHERE user_id IS NULL;

UPDATE mas_db.t_mining_lease_application a
   SET applicant_user_id = l.user_id
  FROM manual_entry_links l
 WHERE l.lease_type = 'MINING_LEASE' AND a.application_number = l.app_no AND a.applicant_user_id IS NULL;

UPDATE mas_db.t_quarry_lease_application a
   SET applicant_user_id = l.user_id
  FROM manual_entry_links l
 WHERE l.lease_type = 'QUARRY_LEASE' AND a.application_number = l.app_no AND a.applicant_user_id IS NULL;

UPDATE mas_db.surface_collection_permit p
   SET created_by = l.user_id
  FROM manual_entry_links l
 WHERE l.lease_type = 'SURFACE_COLLECTION' AND p.application_no = l.app_no AND p.created_by IS NULL;

UPDATE mas_db.stock_lifting_application p
   SET created_by = l.user_id
  FROM manual_entry_links l
 WHERE l.lease_type = 'STOCK_LIFTING' AND p.application_no = l.app_no AND p.created_by IS NULL;

UPDATE mas_db.t_application_master m
   SET applicant_id = l.user_id
  FROM manual_entry_links l
 WHERE m.application_number = l.app_no AND m.applicant_id IS NULL;

UPDATE mas_db.site_master s
   SET applicant_user_id = l.user_id
  FROM manual_entry_links l
 WHERE s.lease_type = l.lease_type AND s.lease_application_number = l.app_no AND s.applicant_user_id IS NULL;

DROP TABLE manual_entry_links;
