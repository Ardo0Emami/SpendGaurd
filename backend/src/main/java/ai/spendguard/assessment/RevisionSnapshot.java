package ai.spendguard.assessment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** The frozen revision values the deterministic assessments are computed from (passed by the expense module, Doc/06 section 2). */
public record RevisionSnapshot(UUID tenantId, String tenantTimeZone, UUID expenseId, UUID revisionId, int revisionNo,
                               UUID employeeMembershipId, UUID orgUnitId, String employeeRole, LocalDate transactionDate,
                               String category, String merchantNormalized, BigDecimal amount, String currency, String country) {}
