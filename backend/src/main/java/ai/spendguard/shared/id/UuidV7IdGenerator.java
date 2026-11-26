package ai.spendguard.shared.id;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * RFC 9562 UUIDv7: 48-bit unix-ms timestamp, version 7, variant 10, 74 random bits.
 * shortcut: not monotonic within one millisecond and standard (not SQL-Server-ordered) layout; 04 section 11 item 2
 * accepts the index fragmentation at MVP volume - revisit if insert rate makes it matter.
 */
@Component
public class UuidV7IdGenerator implements IdGenerator {

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public UuidV7IdGenerator(Clock clock) {
        this.clock = clock;
    }

    @Override
    public UUID newId() {
        long millis = clock.millis();
        long msb = (millis << 16) | 0x7000L | (random.nextLong() & 0x0FFFL);
        long lsb = (random.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }
}
