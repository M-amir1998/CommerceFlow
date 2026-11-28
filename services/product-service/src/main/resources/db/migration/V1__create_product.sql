-- Product catalog, owned exclusively by product-service.
-- Business rules are enforced in Java and again here, so that a bug or a manual SQL session
-- cannot store an invalid product.

CREATE TABLE product (
    id          UUID         NOT NULL,
    -- COLLATE "C": byte-wise ordering, so a plain B-tree index also serves
    -- prefix searches (sku LIKE 'MUG-%') regardless of the server's locale.
    sku         VARCHAR(40)  COLLATE "C" NOT NULL,
    name        VARCHAR(200) NOT NULL,
    price_minor BIGINT       NOT NULL,
    currency    VARCHAR(3)   NOT NULL,
    status      VARCHAR(16)  NOT NULL,
    version     BIGINT       NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_product PRIMARY KEY (id),
    CONSTRAINT uq_product_sku UNIQUE (sku),
    CONSTRAINT ck_product_sku_format CHECK (sku ~ '^[A-Z0-9][A-Z0-9-]{2,39}$'),
    CONSTRAINT ck_product_name_not_blank CHECK (length(btrim(name)) > 0),
    CONSTRAINT ck_product_price_positive CHECK (price_minor > 0),
    CONSTRAINT ck_product_currency_format CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_product_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT ck_product_version_non_negative CHECK (version >= 0),
    CONSTRAINT ck_product_updated_after_created CHECK (updated_at >= created_at)
);

COMMENT ON TABLE product IS 'Catalog products. Prices are integer minor units (ADR 0003).';
COMMENT ON COLUMN product.version IS 'Optimistic-locking version, incremented on every update.';
