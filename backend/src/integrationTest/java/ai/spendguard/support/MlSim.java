package ai.spendguard.support;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Simulates the ML worker for tests: sets the active ml_assessment of a revision to a final state. */
public final class MlSim {

    private final JdbcClient jdbc;

    public MlSim(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID revisionId(String expenseId, int no) {
        return jdbc.sql("SELECT id FROM expense_revision WHERE expense_id = :e AND revision_no = :n")
                .param("e", UUID.fromString(expenseId)).param("n", no).query((rs, i) -> UUID.fromString(rs.getString(1))).single();
    }

    public void succeed(UUID revisionId, String risk) {
        UUID model = UUID.randomUUID();
        String suffix = Long.toHexString(System.nanoTime());
        jdbc.sql("""
                        INSERT INTO model_version (id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold, metadata_json,
                            status, registered_at)
                        VALUES (:id, :v, 'iforest', :sha, 'test://model', '1', 0.5, '{}', 'REGISTERED', SYSUTCDATETIME())
                        """).param("id", model).param("v", "test-model-" + suffix)
                .param("sha", String.format("%64s", suffix).replace(' ', '0')).update();
        int rows = jdbc.sql("""
                        UPDATE ml_assessment SET status = 'SUCCEEDED', model_version_id = :m, score = :s, threshold = 0.5, risk_level = :risk,
                            completed_at = SYSUTCDATETIME()
                        WHERE revision_id = :r AND is_active = 1 AND status = 'PENDING'
                        """).param("m", model).param("s", risk.equals("ELEVATED") ? 0.9 : 0.1).param("risk", risk).param("r", revisionId).update();
        if (rows != 1) {
            throw new IllegalStateException("no PENDING ml_assessment to complete");
        }
    }

    public void fail(UUID revisionId) {
        jdbc.sql("UPDATE ml_assessment SET status = 'FAILED', error_code = 'ML_ERROR', completed_at = SYSUTCDATETIME() WHERE revision_id = :r AND is_active = 1 AND status = 'PENDING'")
                .param("r", revisionId).update();
    }

    public void unavailable(UUID revisionId) {
        jdbc.sql("UPDATE ml_assessment SET status = 'UNAVAILABLE', error_code = 'NO_ACTIVE_MODEL', completed_at = SYSUTCDATETIME() WHERE revision_id = :r AND is_active = 1 AND status = 'PENDING'")
                .param("r", revisionId).update();
    }
}
