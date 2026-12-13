// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Acquired;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Held;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import static java.util.Objects.requireNonNull;
import static org.quaia.core.InboundCredentialCheck.sameSecret;

/**
 * One sync per scope: the scope locks in the metadata collection, which only a live lock's holder token renews or releases. Qdrant has
 * no conditional write, so the caller serializes concurrent acquisitions of one scope, and a lock outlives the longest run.
 */
public final class SyncLockStore {
    private static final Logger LOG = LoggerFactory.getLogger(SyncLockStore.class);
    private static final String LOCK_KIND = "sync-lock";
    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom TOKEN_SOURCE = new SecureRandom();
    private static final double MILLIS_PER_SECOND = 1000.0;
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final ScopedRecords locks;
    private final double ttlSeconds;
    private final double startAllowanceSeconds;
    private final InstantSource clock;

    /** A store whose locks live for the TTL unless renewed, and whose unconfirmed locks hold for the start allowance only. */
    public SyncLockStore(@NotNull MetadataRecords records, @NotNull Duration ttl, @NotNull Duration startAllowance) {
        this(records, ttl, startAllowance, InstantSource.system());
    }

    SyncLockStore(@NotNull MetadataRecords records, @NotNull Duration ttl, @NotNull Duration startAllowance, @NotNull InstantSource clock) {
        this.locks = new ScopedRecords(records, LOCK_KIND);
        this.ttlSeconds = ttl.toMillis() / MILLIS_PER_SECOND;
        this.startAllowanceSeconds = startAllowance.toMillis() / MILLIS_PER_SECOND;
        this.clock = clock;
    }

    /** Acquires the scope's lock with a new holder token unless a live lock holds it; an expired or unconfirmed one is taken over. */
    public @NotNull LockState acquire(@NotNull SyncScope scope) {
        var existing = read(scope);
        double now = now();
        if (existing.isPresent() && !isTakeable(existing.get(), now)) {
            return new Held(existing.get());
        }
        existing.ifPresent(stale -> LOG.info("Taking over the stale sync lock of {} ({}).", scope, stale));
        var lock = new LockRecord(newToken(), now, now + ttlSeconds, false);
        write(scope, lock);
        return new Acquired(lock);
    }

    private boolean isTakeable(LockRecord lock, double now) {
        if (lock.expiresAt() <= now) {
            return true;
        }
        return !lock.started() && now - lock.acquiredAt() >= startAllowanceSeconds;
    }

    /** Whether a live lock holds the scope, one that {@link #acquire} would not take over. */
    public boolean isLocked(@NotNull SyncScope scope) {
        return read(scope).filter(lock -> !isTakeable(lock, now())).isPresent();
    }

    /** Whether the token still holds the scope's lock. */
    public boolean isHolder(@NotNull SyncScope scope, @NotNull String token) {
        return read(scope).filter(lock -> holds(lock, token)).isPresent();
    }

    /** Confirms the run of the token's holder and renews the lock for a whole lifetime from now; false when the token lost the lock. */
    public boolean markStarted(@NotNull SyncScope scope, @NotNull String token) {
        var lock = read(scope).filter(stored -> holds(stored, token));
        lock.ifPresent(held -> write(scope, held.startedUntil(now() + ttlSeconds)));
        return lock.isPresent();
    }

    /** Deletes the scope's lock while the token still holds it; false when the token lost the lock. */
    public boolean release(@NotNull SyncScope scope, @NotNull String token) {
        if (!isHolder(scope, token)) {
            return false;
        }
        locks.delete(locks.recordId(scope));
        return true;
    }

    /**
     * Holds the scope's lock for one run: a run started with a token confirms it, a run without one acquires the lock; the returned
     * lock is released when it is closed.
     *
     * @throws LockLostException      if the token no longer holds the lock
     * @throws SyncLockHeldException if a run without a token finds the scope locked
     */
    public @NotNull HeldLock holdForRun(@NotNull SyncScope scope, @Nullable String lockToken) {
        if (lockToken != null && !lockToken.isEmpty()) {
            if (!markStarted(scope, lockToken)) {
                LOG.warn("Runner no longer holds the lock for {}; aborting without writes.", scope);
                throw new LockLostException("Lock for scope %s was taken over before the run started.".formatted(scope));
            }
            return new HeldLock(this, scope, lockToken);
        }
        return switch (acquire(scope)) {
            case Acquired(var lock) -> new HeldLock(this, scope, requireNonNull(lock.holderToken()));
            case Held _ -> throw new SyncLockHeldException("Another sync already holds the lock for %s.".formatted(scope));
        };
    }

    /** The scope's stored lock, if there is one. */
    public @NotNull Optional<LockRecord> read(@NotNull SyncScope scope) {
        return locks.read(locks.recordId(scope), LockRecord.class);
    }

    private void write(SyncScope scope, LockRecord lock) {
        locks.write(locks.recordId(scope), scope, Map.of(), lock);
    }

    private static boolean holds(LockRecord lock, String token) {
        return lock.holderToken() != null && sameSecret(lock.holderToken(), token);
    }

    private double now() {
        Instant now = clock.instant();
        return now.getEpochSecond() + now.getNano() / NANOS_PER_SECOND;
    }

    private static String newToken() {
        var bytes = new byte[TOKEN_BYTES];
        TOKEN_SOURCE.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The scope lock one run holds, verified before each of the run's writes and released on every exit from it. */
    public static final class HeldLock implements AutoCloseable {

        private final SyncLockStore store;
        private final SyncScope scope;
        private final String token;

        HeldLock(@NotNull SyncLockStore store, @NotNull SyncScope scope, @NotNull String token) {
            this.store = store;
            this.scope = scope;
            this.token = token;
        }

        public @NotNull String token() {
            return token;
        }

        public @NotNull SyncScope scope() {
            return scope;
        }

        /**
         * Makes sure the run still holds the lock before it writes.
         *
         * @throws LockLostException if another request took the lock over
         */
        public void verifyHolder() {
            if (!store.isHolder(scope, token)) {
                throw new LockLostException("Lock for scope %s was taken over; this run stops without further writes.".formatted(scope));
            }
        }

        /** Releases the lock unless it was taken over, which is only logged. */
        @Override
        public void close() {
            if (!store.release(scope, token)) {
                LOG.warn("Lock for {} was not released by this runner; it was taken over.", scope);
            }
        }

        @Override
        public @NotNull String toString() {
            return "HeldLock[%s]".formatted(scope);
        }
    }

    /** The run no longer holds its scope lock, because another request took it over, so the run stops without further writes. */
    public static final class LockLostException extends RuntimeException {

        LockLostException(@NotNull String message) {
            super(message);
        }
    }

    /**
     * The stored lock of a scope, with its times in epoch seconds; a field missing from a stored record reads as no token, zero or false.
     *
     * @param holderToken the secret token of the run or the request that holds the lock
     * @param acquiredAt  when the lock was acquired
     * @param expiresAt   when the lock expires unless its holder renews it
     * @param started     whether a run has confirmed the lock
     */
    public record LockRecord(@Nullable String holderToken, double acquiredAt, double expiresAt, boolean started) {

        @NotNull LockRecord startedUntil(double expiresAt) {
            return new LockRecord(holderToken, acquiredAt, expiresAt, true);
        }

        @Override
        public @NotNull String toString() {
            return "LockRecord[acquiredAt=%s, expiresAt=%s, started=%s]".formatted(acquiredAt, expiresAt, started);
        }
    }

    /** The outcome of one attempt to acquire a scope lock. */
    public sealed interface LockState {

        /** The lock was acquired and is now this record. */
        record Acquired(@NotNull LockRecord lock) implements LockState {
        }

        /** A live lock holds the scope, so it was not acquired. */
        record Held(@NotNull LockRecord liveLock) implements LockState {
        }
    }

    /** Another sync already holds the scope's lock, so a run that brought no token of its own does not start. */
    public static final class SyncLockHeldException extends RuntimeException {

        SyncLockHeldException(@NotNull String message) {
            super(message);
        }
    }
}
