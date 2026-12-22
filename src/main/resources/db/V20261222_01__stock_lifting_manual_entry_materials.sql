-- Stock lifting manual entry now uses the same storage as the stock lifting permit service:
--  * RP-based goes in stock_lifting_application.reserved_price_based (the permit service's
--    column). V20261221_01 had added a separate is_rp_based column; move any values written
--    there and drop it.
--  * Materials go in t_stock_lifting_material (one row per material), and the comma-joined
--    names in stock_lifting_application.type_of_materials.
-- The permit service normally creates these; IF NOT EXISTS keeps this safe either way.

ALTER TABLE mas_db.stock_lifting_application
    ADD COLUMN IF NOT EXISTS reserved_price_based BOOLEAN;

ALTER TABLE mas_db.stock_lifting_application
    ADD COLUMN IF NOT EXISTS type_of_materials VARCHAR(255);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
               WHERE table_schema = 'mas_db'
                 AND table_name = 'stock_lifting_application'
                 AND column_name = 'is_rp_based') THEN
        UPDATE mas_db.stock_lifting_application
           SET reserved_price_based = is_rp_based
         WHERE is_rp_based IS NOT NULL
           AND reserved_price_based IS NULL;
        ALTER TABLE mas_db.stock_lifting_application DROP COLUMN is_rp_based;
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS mas_db.t_stock_lifting_material (
    id                         BIGSERIAL PRIMARY KEY,
    stock_lifting_id           BIGINT        NOT NULL REFERENCES mas_db.stock_lifting_application (id),
    type_of_material           VARCHAR(255)  NOT NULL,
    requested_quantity         NUMERIC(15, 3),
    quantity                   NUMERIC(15, 3),
    units                      VARCHAR(255)  NOT NULL DEFAULT 'MT',
    quantity_used              NUMERIC(15, 3),
    available_quantity_balance NUMERIC(15, 3)
);
