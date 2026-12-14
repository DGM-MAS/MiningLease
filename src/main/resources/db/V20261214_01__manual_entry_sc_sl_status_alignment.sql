-- Manual surface collection / stock lifting entries used to land on statuses that no other
-- flow recognises ('SC PERMIT APPROVED', 'STOCK LIFTING APPROVED'), so temporary closure,
-- immediate suspension and termination rejected them as "not active". New entries now use
-- the regular flows' active statuses; bring existing manual rows (and their masters) in line.

UPDATE mas_db.surface_collection_permit
SET status = 'PERMIT_ISSUED'
WHERE is_manual_entry = 'TRUE'
  AND status = 'SC PERMIT APPROVED';

UPDATE mas_db.stock_lifting_application
SET status = 'APPROVED'
WHERE is_manual_entry = 'TRUE'
  AND status = 'STOCK LIFTING APPROVED';

UPDATE mas_db.t_application_master
SET current_status = 'PERMIT_ISSUED'
WHERE service_code = 'SURFACE_COLLECTION_PERMIT'
  AND current_status = 'SC PERMIT APPROVED';

UPDATE mas_db.t_application_master
SET current_status = 'APPROVED'
WHERE service_code = 'STOCK_LIFTING'
  AND current_status = 'STOCK LIFTING APPROVED';
