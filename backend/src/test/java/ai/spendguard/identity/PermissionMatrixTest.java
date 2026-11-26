package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** SEC-AUTHZ-01: the Permission enum is compared cell by cell with the table of Doc/05 section 6.3, so doc and code cannot drift. */
class PermissionMatrixTest {

    private static final Pattern CODE = Pattern.compile("`([A-Z_]+)`");
    private static final Pattern ROW = Pattern.compile("^\\| \\d+[a-z]? \\|.*");
    /** Column order of the table; null stands for PLATFORM_ADMIN. */
    private static final AppRole[] COLUMNS = {null, AppRole.TENANT_ADMIN, AppRole.EMPLOYEE, AppRole.REVIEWER, AppRole.AUDITOR};

    @Test
    void enumMatchesTheDocumentTableExactly() throws Exception {
        List<String> lines = Files.readAllLines(Path.of("../Doc/05-Security-and-Tenancy.md"));
        int start = 0;
        while (!lines.get(start).startsWith("### 6.3")) {
            start++;
        }
        Set<Permission> seen = EnumSet.noneOf(Permission.class);
        for (String line : lines.subList(start, lines.size())) {
            if (line.startsWith("## 7.")) {
                break;
            }
            if (!ROW.matcher(line).matches()) {
                continue;
            }
            String[] cells = line.split("\\|", -1);
            List<String> codes = new ArrayList<>();
            Matcher m = CODE.matcher(cells[2]);
            while (m.find()) {
                if (!m.group(1).startsWith("SELF_")) {
                    codes.add(m.group(1));
                }
            }
            for (int i = 0; i < codes.size(); i++) {
                if (codes.get(i).equals("CREDENTIAL_RESET")) {
                    continue; // removed for tenant admins (D5): no permission exists
                }
                Permission p = Permission.valueOf(codes.get(i));
                seen.add(p);
                for (int c = 0; c < COLUMNS.length; c++) {
                    String[] parts = cells[4 + c].trim().split(" / ");
                    String cell = parts.length == codes.size() ? parts[i] : parts[0];
                    boolean allowed = cell.trim().startsWith("Y");
                    boolean actual = COLUMNS[c] == null ? p.grantedToPlatformAdmin() : p.roles().contains(COLUMNS[c]);
                    assertThat(actual).as("%s / %s", p, COLUMNS[c] == null ? "PLATFORM_ADMIN" : COLUMNS[c]).isEqualTo(allowed);
                }
            }
        }
        assertThat(seen).containsExactlyInAnyOrder(Permission.values());
    }

    @Test
    void selfReviewHelperComparesUserIds() {
        UUID me = UUID.randomUUID();
        assertThatThrownBy(() -> Authorizer.assertNotOwnExpense(me, me)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.SELF_REVIEW_FORBIDDEN));
        Authorizer.assertNotOwnExpense(me, UUID.randomUUID()); // another user's expense: allowed
    }
}
