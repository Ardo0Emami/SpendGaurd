-- SpendGuard database bootstrap (idempotent). Run once as sa/sysadmin BEFORE Flyway:
--   sqlcmd -C -S sqlserver -U sa -P "$MSSQL_SA_PASSWORD" -b -i bootstrap.sql \
--          -v DB_NAME=spendguard OWNER_PASSWORD=... APP_PASSWORD=... RO_PASSWORD=...
-- Creates: the database (READ_COMMITTED_SNAPSHOT ON, 04 section 1), the three logins of 04 section 5 and their
-- database users/roles. Tables, grants and the audit_event DENYs come from Flyway (V011), run as spendguard_owner.
-- Passwords come from the caller (env / secrets); nothing secret lives in this file.
SET NOCOUNT ON;
GO

IF DB_ID(N'$(DB_NAME)') IS NULL
    CREATE DATABASE [$(DB_NAME)] COLLATE Latin1_General_100_CI_AS_SC;
GO

-- Mandatory: the concurrency design (revision lock, applocks, outbox claim) assumes RCSI is ON.
ALTER DATABASE [$(DB_NAME)] SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK IMMEDIATE;
GO

IF SUSER_ID(N'spendguard_owner') IS NULL
    CREATE LOGIN spendguard_owner WITH PASSWORD = N'$(OWNER_PASSWORD)', CHECK_POLICY = OFF;
IF SUSER_ID(N'spendguard_app') IS NULL
    CREATE LOGIN spendguard_app WITH PASSWORD = N'$(APP_PASSWORD)', CHECK_POLICY = OFF;
IF SUSER_ID(N'spendguard_readonly') IS NULL
    CREATE LOGIN spendguard_readonly WITH PASSWORD = N'$(RO_PASSWORD)', CHECK_POLICY = OFF;
GO

USE [$(DB_NAME)];
GO

IF DATABASE_PRINCIPAL_ID(N'spendguard_owner') IS NULL CREATE USER spendguard_owner FOR LOGIN spendguard_owner;
IF DATABASE_PRINCIPAL_ID(N'spendguard_app') IS NULL CREATE USER spendguard_app FOR LOGIN spendguard_app;
IF DATABASE_PRINCIPAL_ID(N'spendguard_readonly') IS NULL CREATE USER spendguard_readonly FOR LOGIN spendguard_readonly;
GO

IF DATABASE_PRINCIPAL_ID(N'app_rw') IS NULL CREATE ROLE app_rw;
IF DATABASE_PRINCIPAL_ID(N'app_ro') IS NULL CREATE ROLE app_ro;
GO

ALTER ROLE db_owner ADD MEMBER spendguard_owner;
ALTER ROLE app_rw ADD MEMBER spendguard_app;
ALTER ROLE app_ro ADD MEMBER spendguard_readonly;
GO
