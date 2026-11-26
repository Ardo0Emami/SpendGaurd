package ai.spendguard.expense.internal;

import ai.spendguard.assessment.MerchantNormalizer;
import ai.spendguard.expense.internal.RevisionRepo.Fields;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Field rules of Doc/07 T1-T3: drafts are checked for type/format/reference only, submission for completeness too (AC-04.2). */
@Component
class ExpenseValidator {

    record MoneyIn(String amount, String currency) {}

    record Input(String transactionDate, String category, String merchant, MoneyIn amount, String country, String description,
                 String receiptRef) {}

    private static final Pattern AMOUNT = Pattern.compile("-?\\d{1,15}(\\.\\d{1,4})?");
    private static final Pattern CCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern COUNTRY = Pattern.compile("[A-Z]{2}");

    private final JdbcClient jdbc;
    private final CurrencyCatalog currencies;

    ExpenseValidator(JdbcClient jdbc, CurrencyCatalog currencies) {
        this.jdbc = jdbc;
        this.currencies = currencies;
    }

    /** Parses request strings into typed fields; format problems are collected into {@code errors}. */
    Fields parse(Input in, List<FieldError> errors) {
        LocalDate date = null;
        if (in.transactionDate() != null) {
            try {
                date = LocalDate.parse(in.transactionDate());
            } catch (DateTimeParseException e) {
                errors.add(new FieldError("transactionDate", "INVALID_DATE", "Not a valid ISO-8601 calendar date (YYYY-MM-DD)."));
            }
        }
        BigDecimal amount = null;
        String currency = null;
        if (in.amount() != null) {
            currency = in.amount().currency();
            if (in.amount().amount() != null) {
                if (AMOUNT.matcher(in.amount().amount()).matches()) {
                    amount = new BigDecimal(in.amount().amount());
                } else {
                    errors.add(new FieldError("amount.amount", "INVALID_FORMAT", "The amount must be a decimal string with at most 4 fraction digits."));
                }
            }
        }
        String merchant = in.merchant();
        if (merchant != null && merchant.length() > 200) {
            errors.add(new FieldError("merchant", "TOO_LONG", "The merchant is limited to 200 characters."));
        }
        if (in.description() != null && in.description().length() > 2000) {
            errors.add(new FieldError("description", "TOO_LONG", "The description is limited to 2000 characters."));
        }
        if (in.receiptRef() != null && in.receiptRef().length() > 500) {
            errors.add(new FieldError("receiptRef", "TOO_LONG", "The receipt reference is limited to 500 characters."));
        }
        String norm = merchant == null ? null : MerchantNormalizer.normalize(merchant).orElse(null);
        return new Fields(date, in.category(), merchant, norm, amount, currency, in.country(), in.description(), in.receiptRef());
    }

    /** Semantic checks; {@code submit} additionally requires every field and a transaction date not after {@code today}. */
    void check(UUID tenantId, Fields f, boolean submit, LocalDate today, List<FieldError> errors) {
        if (submit) {
            require(f.date() != null, "transactionDate", errors);
            require(f.category() != null, "category", errors);
            require(f.merchant() != null && !f.merchant().isBlank(), "merchant", errors);
            require(f.amount() != null, "amount.amount", errors);
            require(f.currency() != null, "amount.currency", errors);
            require(f.country() != null, "country", errors);
            require(f.description() != null && !f.description().isBlank(), "description", errors);
            if (f.merchant() != null && !f.merchant().isBlank() && f.merchantNorm() == null) {
                errors.add(new FieldError("merchant", "INVALID_FORMAT", "The merchant must contain visible characters (max 400 after normalization)."));
            }
        }
        if (f.date() != null && f.date().isAfter(today)) {
            if (submit) {
                errors.add(new FieldError("transactionDate", "DATE_IN_FUTURE", "Transaction date cannot be after " + today + " (tenant local date)."));
            }
        }
        if (f.category() != null && jdbc.sql("SELECT COUNT(*) FROM expense_category WHERE tenant_id = :t AND code = :c AND is_active = 1")
                .param("t", tenantId).param("c", f.category()).query(Integer.class).single() == 0) {
            errors.add(new FieldError("category", "UNKNOWN_REFERENCE", "The category is not defined (or not active) in this tenant."));
        }
        if (f.country() != null && (!COUNTRY.matcher(f.country()).matches()
                || jdbc.sql("SELECT COUNT(*) FROM country WHERE code = :c").param("c", f.country()).query(Integer.class).single() == 0)) {
            errors.add(new FieldError("country", "UNKNOWN_REFERENCE", "The country must be an ISO 3166-1 alpha-2 code."));
        }
        var cur = f.currency() == null ? null : (CCY.matcher(f.currency()).matches() ? currencies.find(f.currency()).orElse(null) : null);
        if (f.currency() != null && (cur == null || !cur.supported())) {
            errors.add(new FieldError("amount.currency", "UNSUPPORTED_CURRENCY", "The currency is not supported."));
        }
        if (f.amount() != null) {
            if (f.amount().signum() <= 0) {
                errors.add(new FieldError("amount.amount", "NOT_POSITIVE", "The amount must be greater than zero."));
            } else if (cur != null && f.amount().stripTrailingZeros().scale() > cur.minorUnits()) {
                errors.add(new FieldError("amount.amount", "INVALID_SCALE", f.currency() + " allows at most " + cur.minorUnits() + " decimal places."));
            }
        }
    }

    private static void require(boolean ok, String field, List<FieldError> errors) {
        if (!ok) {
            errors.add(new FieldError(field, "REQUIRED", "This field is required."));
        }
    }

    /** Parse + check for a draft write; throws 422 VALIDATION_FAILED with every error. */
    Fields forDraft(UUID tenantId, Input in, LocalDate today) {
        List<FieldError> errors = new ArrayList<>();
        Fields f = parse(in, errors);
        check(tenantId, f, false, today, errors);
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        return f;
    }
}
