package ai.spendguard.review.internal;

import ai.spendguard.assessment.AssessmentQueryService.DuplicateBrief;
import ai.spendguard.assessment.AssessmentQueryService.PolicyBrief;
import ai.spendguard.assessment.MlAssessmentQuery.MlAssessmentView;
import java.util.ArrayList;
import java.util.List;

/** Doc/07 section 6.1: the five acknowledgement codes and when each is required (computed under the revision lock). */
final class AcknowledgementPolicy {

    static final List<String> CODES = List.of("POLICY_VIOLATION", "ASSESSMENT_INCOMPLETE", "POSSIBLE_DUPLICATE", "ELEVATED_ML_RISK",
            "ASSESSMENT_UNAVAILABLE");

    private AcknowledgementPolicy() {}

    static List<String> required(PolicyBrief policy, DuplicateBrief duplicate, MlAssessmentView ml) {
        List<String> out = new ArrayList<>();
        if (policy != null && policy.overall().equals("VIOLATION")) {
            out.add("POLICY_VIOLATION");
        }
        if (policy == null || policy.overall().equals("NOT_EVALUATED") || policy.incomplete()) {
            out.add("ASSESSMENT_INCOMPLETE");
        }
        if (duplicate != null && duplicate.status().equals("POSSIBLE_DUPLICATE")) {
            out.add("POSSIBLE_DUPLICATE");
        }
        if (ml != null && ml.status().equals("SUCCEEDED") && "ELEVATED".equals(ml.riskLevel())) {
            out.add("ELEVATED_ML_RISK");
        }
        if (ml == null || !ml.status().equals("SUCCEEDED")) {
            out.add("ASSESSMENT_UNAVAILABLE");
        }
        return out;
    }
}
