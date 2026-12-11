-- Single / Double sharing per flat. NULL = treated as Single (one occupant).
ALTER TABLE flat ADD COLUMN occupancy VARCHAR(10) NULL;
-- From the existing notes ("Single", "Double/Sharing", "DOUBLE") and from flats that already hold two allottees.
UPDATE flat SET occupancy = 'Double' WHERE isDeleted = 0 AND (description REGEXP '^double'
  OR flat_pk_id IN (SELECT flat_fk_id FROM (SELECT flat_fk_id FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND COALESCE(is_allocated,0)=0 GROUP BY flat_fk_id HAVING COUNT(*) > 1) z));
UPDATE flat SET occupancy = 'Single' WHERE isDeleted = 0 AND occupancy IS NULL AND description REGEXP '^single';
