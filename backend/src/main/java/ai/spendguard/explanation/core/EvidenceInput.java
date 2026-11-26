package ai.spendguard.explanation.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Persisted assessment rows of exactly one revision (09 section 3.1), already read; the builder does no I/O. Null sections are "not available". */
public record EvidenceInput(Expense expense, int revisionNo, int clarificationRounds, Policy policy, Duplicate duplicate, Ml ml) {

    public record Expense(BigDecimal amount, String currency, int minorUnits, String category, LocalDate transactionDate, String country,
                          String employeeRole, String merchant, String description) {}

    public record Policy(String status, boolean incomplete, List<String> reasons, String versionLabel, List<Rule> rules) {}

    /** {@code name} is tenant-authored (untrusted); {@code scope} is a server phrase. */
    public record Rule(String category, String name, String scope, BigDecimal limit, String limitCurrency, int limitMinorUnits, String outcome) {}

    public record Duplicate(String status, List<Match> matches) {}

    public record Match(LocalDate transactionDate, BigDecimal amount, String currency, int minorUnits, Instant submittedAt, String matchType) {}

    public record Ml(String status, String errorCode, BigDecimal score, BigDecimal threshold, String riskLevel, String modelVersion,
                     List<String> qualifiers, List<Signal> signals) {}

    public record Signal(String group, JsonNode observations, String inference) {}
}
