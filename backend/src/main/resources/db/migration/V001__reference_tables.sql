SET XACT_ABORT ON;

CREATE TABLE currency (
    code         CHAR(3)       NOT NULL,
    name         NVARCHAR(100) NOT NULL,
    minor_units  TINYINT       NOT NULL,
    is_supported BIT           NOT NULL CONSTRAINT DF_currency_supported DEFAULT 1,
    CONSTRAINT PK_currency PRIMARY KEY (code),
    CONSTRAINT CK_currency_code CHECK (code = UPPER(code) AND code NOT LIKE '%[^A-Z]%'),
    CONSTRAINT CK_currency_minor CHECK (minor_units BETWEEN 0 AND 4)
);

CREATE TABLE country (
    code CHAR(2)       NOT NULL,
    name NVARCHAR(100) NOT NULL,
    CONSTRAINT PK_country PRIMARY KEY (code),
    CONSTRAINT CK_country_code CHECK (code = UPPER(code) AND code NOT LIKE '%[^A-Z]%')
);
