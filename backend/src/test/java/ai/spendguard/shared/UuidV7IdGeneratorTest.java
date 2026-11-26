package ai.spendguard.shared;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.id.UuidV7IdGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UuidV7IdGeneratorTest {

    @Test
    void producesVersion7Variant2WithTimestampPrefix() {
        Instant at = Instant.parse("2026-11-25T14:03:11.482Z");
        UUID id = new UuidV7IdGenerator(Clock.fixed(at, ZoneOffset.UTC)).newId();
        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
        assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(at.toEpochMilli());
    }

    @Test
    void idsAreUnique() {
        UuidV7IdGenerator gen = new UuidV7IdGenerator(Clock.systemUTC());
        Set<UUID> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            assertThat(seen.add(gen.newId())).isTrue();
        }
    }
}
