package ai.spendguard.review.persistence;

import ai.spendguard.shared.db.RevisionLock;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Review decision write path under the revision lock (03 section 7.1, sequence "decide"). Runs inside the caller's
 * transaction. Lock order: revision, ml_assessment, expense, then the insert. The observed ML state is persisted in
 * {@code observed_evidence_json} so the journey shows what the reviewer saw, not what happened later (D1).
 */
@Repository
public class ReviewDecisionRepository {

    public record Decision(UUID id, UUID tenantId, UUID expenseId, UUID revisionId, int revisionNo, String decision,
                           String reason, byte[] expectedRowVersion, UUID policyAssessmentId, UUID duplicateAssessmentId,
                           UUID reviewerMembershipId, LocalDateTime decidedAtUtc) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public ReviewDecisionRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void decide(Decision d) {
        decide(d, () -> { });
    }

    /** {@code afterEvidenceRead} runs after the evidence was read under the lock (test hook for fault-injected pauses). */
    public void decide(Decision d, Runnable afterEvidenceRead) {
        if (!RevisionLock.lock(jdbc, d.tenantId(), d.revisionId())) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The revision was not found.");
        }
        Map<String, Object> observed = new LinkedHashMap<>();
        UUID mlId = jdbc.sql("""
                        SELECT id, status, risk_level FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK)
                        WHERE tenant_id = :t AND revision_id = :r AND is_active = 1
                        """)
                .param("t", d.tenantId()).param("r", d.revisionId())
                .query((rs, n) -> {
                    observed.put("mlAssessmentId", rs.getString("id"));
                    observed.put("mlStatus", rs.getString("status"));
                    observed.put("mlRiskLevel", rs.getString("risk_level"));
                    return UUID.fromString(rs.getString("id"));
                }).optional().orElse(null);
        afterEvidenceRead.run();

        String newStatus = switch (d.decision()) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            case "REQUEST_CLARIFICATION" -> "NEEDS_CLARIFICATION";
            default -> throw new IllegalArgumentException("unknown decision " + d.decision());
        };
        boolean terminal = !newStatus.equals("NEEDS_CLARIFICATION");
        int updated = jdbc.sql("""
                        UPDATE expense SET status = :status, finalized_at = CASE WHEN :terminal = 1 THEN :now ELSE NULL END, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND row_version = :rv AND status = 'SUBMITTED'
                        """)
                .param("status", newStatus).param("terminal", terminal ? 1 : 0).param("now", d.decidedAtUtc())
                .param("t", d.tenantId()).param("id", d.expenseId()).param("rv", d.expectedRowVersion())
                .update();
        if (updated == 0) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The expected version is no longer current.");
        }
        try {
            jdbc.sql("""
                            INSERT INTO review_decision (id, tenant_id, expense_id, revision_id, revision_no, decision, reason,
                                required_signals_json, acknowledged_signals_json, observed_evidence_json, policy_assessment_id,
                                duplicate_assessment_id, ml_assessment_id, reviewer_membership_id, decided_at)
                            VALUES (:id, :t, :expense, :revision, :no, :decision, :reason, '[]', '[]', :observed, :policy,
                                :duplicate, :ml, :reviewer, :now)
                            """)
                    .param("id", d.id()).param("t", d.tenantId()).param("expense", d.expenseId())
                    .param("revision", d.revisionId()).param("no", d.revisionNo()).param("decision", d.decision())
                    .param("reason", d.reason()).param("observed", toJson(observed)).param("policy", d.policyAssessmentId())
                    .param("duplicate", d.duplicateAssessmentId()).param("ml", mlId).param("reviewer", d.reviewerMembershipId())
                    .param("now", d.decidedAtUtc())
                    .update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This revision already has a decision.");
        }
    }

    private String toJson(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
