package ai.spendguard.shared.id;

import java.util.UUID;

/** Application-side id generation (04 section 1): no NEWID() defaults on business tables. */
public interface IdGenerator {
    UUID newId();
}
