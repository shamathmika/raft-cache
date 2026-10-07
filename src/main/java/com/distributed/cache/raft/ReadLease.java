package com.distributed.cache.raft;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages read lease for fast, safe reads.
 * Leader maintains a lease during which it can serve reads without heartbeat confirmation.
 *
 * The lease starts when the heartbeat round a majority acknowledged was SENT (not
 * when the acks arrived), and lasts less than the minimum election timeout. Followers
 * refuse votes for an election timeout after hearing from the leader, so no other
 * leader can exist while the lease is valid (modulo clock drift, which the gap
 * between lease duration and election timeout absorbs).
 */
public class ReadLease {
    private static final Logger logger = LoggerFactory.getLogger(ReadLease.class);

    private final long durationMs;
    private volatile long leaseExpiresAt = 0;

    public ReadLease(long durationMs) {
        this.durationMs = durationMs;
    }

    /**
     * Extend the lease to sentAtMillis + duration, where sentAtMillis is when the
     * majority-acknowledged heartbeat round was sent.
     */
    public synchronized void renewLease(long sentAtMillis) {
        long newExpiry = sentAtMillis + durationMs;
        if (newExpiry > leaseExpiresAt) {
            leaseExpiresAt = newExpiry;
            logger.trace("Lease renewed until {}", newExpiry);
        }
    }

    /**
     * Checks if the lease is currently valid.
     */
    public boolean isValid() {
        return leaseExpiresAt - System.currentTimeMillis() > 0;
    }

    /**
     * Invalidates the lease immediately.
     * Called when stepping down from leader.
     */
    public synchronized void invalidate() {
        leaseExpiresAt = 0;
        logger.debug("Lease invalidated");
    }

    /**
     * Returns remaining lease time in milliseconds.
     */
    public long getRemainingMs() {
        return Math.max(0, leaseExpiresAt - System.currentTimeMillis());
    }
}
