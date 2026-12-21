-- Stock lifting now records whether the permit is RP-based (eligible for export) or a
-- direct allocation (domestic only), as surface collection already does. Set from the
-- manual-entry "RP Based" field; existing rows stay NULL (not recorded).

ALTER TABLE mas_db.stock_lifting_application
    ADD COLUMN IF NOT EXISTS is_rp_based BOOLEAN;
