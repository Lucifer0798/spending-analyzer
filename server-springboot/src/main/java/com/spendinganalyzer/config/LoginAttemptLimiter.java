package com.spendinganalyzer.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Brute-force protection for the one login endpoint this app has. There is exactly one account,
 * so failures are tracked per caller address rather than per username -- someone guessing the
 * shared password gets slowed down without a legitimate owner on a different network ever being
 * affected by it.
 *
 * <p>In-memory and lost on restart, which is the right trade for a single-instance local app: a
 * restart already drops every other piece of session state, and persisting attempt counters
 * would need a table and a cleanup job to solve a problem that already resets itself for free.
 */
@Component
public class LoginAttemptLimiter {

    private final int maxAttempts;
    private final Duration lockoutDuration;
    private final Clock clock;
    private final ConcurrentMap<String, Attempt> attempts = new ConcurrentHashMap<>();

    @Autowired
    public LoginAttemptLimiter(
            @Value("${app.auth.max-attempts:5}") int maxAttempts,
            @Value("${app.auth.lockout-minutes:15}") long lockoutMinutes) {
        this(maxAttempts, Duration.ofMinutes(lockoutMinutes), Clock.systemUTC());
    }

    /** Package-private: lets tests supply a fixed clock instead of waiting out a real lockout. */
    LoginAttemptLimiter(int maxAttempts, Duration lockoutDuration, Clock clock) {
        this.maxAttempts = maxAttempts;
        this.lockoutDuration = lockoutDuration;
        this.clock = clock;
    }

    /** Empty when {@code caller} may attempt to sign in; otherwise, how much longer they are locked out. */
    public Optional<Duration> lockedFor(String caller) {
        return lockedFor(attempts.get(caller), clock.instant());
    }

    private Optional<Duration> lockedFor(Attempt attempt, Instant now) {
        if (attempt == null || attempt.count() < maxAttempts) return Optional.empty();
        Instant unlocksAt = attempt.last().plus(lockoutDuration);
        return now.isBefore(unlocksAt) ? Optional.of(Duration.between(now, unlocksAt)) : Optional.empty();
    }

    /**
     * Starts one attempt by {@code caller}: empty when it may go ahead, and then it counts as a wrong
     * password until {@link #recordSuccess} says otherwise; or how much longer they are locked out.
     *
     * <p>Counted before the password is checked, in one step with the check of the count, because
     * checking a password is slow on purpose: counting afterwards let every guess sent in that time
     * through, however many there were.
     *
     * <p>A refused attempt isn't counted, so probing while locked out does not itself push the unlock
     * time further back. Once the lockout has run out the count starts again from one, rather than
     * needing a success to clear a count that no longer means anything.
     */
    public Optional<Duration> begin(String caller) {
        Instant now = clock.instant();
        AtomicReference<Optional<Duration>> locked = new AtomicReference<>(Optional.empty());
        attempts.compute(caller, (key, existing) -> {
            locked.set(lockedFor(existing, now));
            if (locked.get().isPresent()) return existing;
            boolean startOver = existing == null || existing.count() >= maxAttempts;
            return new Attempt(startOver ? 1 : existing.count() + 1, now);
        });
        return locked.get();
    }

    /** Also doubles as the test-side way to clear a caller's record between cases. */
    public void recordSuccess(String caller) {
        attempts.remove(caller);
    }

    private record Attempt(int count, Instant last) {
    }
}
