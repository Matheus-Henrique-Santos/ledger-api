-- CNPJ alfanumérico (IN RFB 2.229/2024): 12 posições com letras maiúsculas ou números e 2 dígitos verificadores.
-- CPF e CNPJ só de números continuam valendo; os dígitos são conferidos no domínio (Document).
ALTER TABLE accounts DROP CONSTRAINT accounts_document_check;
ALTER TABLE accounts ADD CONSTRAINT accounts_document_check
    CHECK (document ~ '^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$');
