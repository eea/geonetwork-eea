ALTER TABLE ogcapi_facet_config
  ADD COLUMN IF NOT EXISTS hard_bounds_min VARCHAR(50),
  ADD COLUMN IF NOT EXISTS hard_bounds_max VARCHAR(50);

-- EEA / Rename the download link labels
-- * 'Direct download' (public) is unchanged
-- * 'Direct download (Eionet authentication)' -> 'Direct download (Require authentication)'
-- * 'Restricted download (Eionet authentication)' -> 'Restricted download (Require authentication)'
UPDATE metadata
SET data = replace(replace(data,
             'Direct download (Eionet authentication)',
             'Direct download (Require authentication)'),
             'Restricted download (Eionet authentication)',
             'Restricted download (Require authentication)')
WHERE (data LIKE '%Direct download (Eionet authentication)%'
    OR data LIKE '%Restricted download (Eionet authentication)%')
  AND isharvested = 'n';

UPDATE Settings SET value='4.4.14' WHERE name='system/platform/version';
UPDATE Settings SET value='SNAPSHOT' WHERE name='system/platform/subVersion';
