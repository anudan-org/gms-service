-- Disbursement payment integration (see ../docs/payment-integration/DISBURSEMENT_PAYMENT_INTEGRATION.md)
-- Safe to run more than once.

CREATE TABLE IF NOT EXISTS disbursement_payment_requests (
    id                  BIGSERIAL PRIMARY KEY,
    request_uid         VARCHAR(64)   NOT NULL UNIQUE,
    disbursement_id     BIGINT        NOT NULL REFERENCES disbursements(id),
    granter_id          BIGINT        NOT NULL,
    amount              NUMERIC(18,2) NOT NULL,
    endpoint_url        TEXT          NOT NULL,
    status              VARCHAR(20)   NOT NULL,
    external_reference  VARCHAR(128),
    payment_reference   VARCHAR(128),
    paid_amount         NUMERIC(18,2),
    paid_on             TIMESTAMP,
    failure_reason      TEXT,
    request_payload     TEXT,
    response_payload    TEXT,
    webhook_payload     TEXT,
    attempts            INT           NOT NULL DEFAULT 0,
    initiated_by        BIGINT,
    completed_by        BIGINT,
    created_at          TIMESTAMP     NOT NULL,
    submitted_at        TIMESTAMP,
    completed_at        TIMESTAMP,
    updated_at          TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_dpr_disbursement ON disbursement_payment_requests(disbursement_id);
CREATE INDEX IF NOT EXISTS idx_dpr_status ON disbursement_payment_requests(status);

-- Platform defaults; tenants override them in org_config from Organization Administration.
-- configurable=false keeps them out of the generic Settings panel (they have their own UI).
INSERT INTO app_config (config_name, config_value, description, configurable)
SELECT 'DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED', 'false',
       'Send approved disbursements to an external payment system and record them from its webhook', false
WHERE NOT EXISTS (SELECT 1 FROM app_config WHERE config_name = 'DISBURSEMENT_PAYMENT_INTEGRATION_ENABLED');

INSERT INTO app_config (config_name, config_value, description, configurable)
SELECT 'DISBURSEMENT_PAYMENT_API_URL', '',
       'Endpoint of the external payment system that receives payment requests', false
WHERE NOT EXISTS (SELECT 1 FROM app_config WHERE config_name = 'DISBURSEMENT_PAYMENT_API_URL');

-- Value is a roles.id of the tenant; empty means no user may post payment updates.
INSERT INTO app_config (config_name, config_value, description, configurable)
SELECT 'DISBURSEMENT_PAYMENT_WEBHOOK_ROLE', '',
       'Role a user must hold to post payment status updates to the webhook', false
WHERE NOT EXISTS (SELECT 1 FROM app_config WHERE config_name = 'DISBURSEMENT_PAYMENT_WEBHOOK_ROLE');
