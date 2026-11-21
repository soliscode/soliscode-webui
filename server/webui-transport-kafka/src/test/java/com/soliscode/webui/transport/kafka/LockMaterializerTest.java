/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deterministic election state machine (issue #44) — Kafka-free. Every case drives the SAME record
 * sequence a bootstrap replay or a live tail would, using each record's (offset, LogAppendTime) as the
 * logical clock, so the tests pin that replay reproduces live decisions exactly.
 */
class LockMaterializerTest {

    private static final long TTL = 1_000L;
    private static final String S = "src";

    private static LockClaim acquire(final String member) {
        return new LockClaim(member, LockClaim.Kind.ACQUIRE, 0L);
    }

    private static LockClaim renew(final String member, final long acqOffset) {
        return new LockClaim(member, LockClaim.Kind.RENEW, acqOffset);
    }

    private static LockClaim release(final String member, final long acqOffset) {
        return new LockClaim(member, LockClaim.Kind.RELEASE, acqOffset);
    }

    @Test
    void firstAcquireWinsAndEpochIsAcquisitionOffsetPlusOne() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);

        final LockMaterializer.Tenure held = m.holderIfLive(S, 1_500L);
        assertEquals("A", held.holder());
        assertEquals(0L, held.acqOffset());
        assertEquals(1L, held.acqOffset() + 1L, "epoch = acqOffset + 1");
    }

    @Test
    void renewKeepsTheEpochAndRefreshesLiveness() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, renew("A", 0L), 5L, 1_800L); // still within TTL of 1000

        // Without the renewal A would be dead by now (2_400 - 1_000 >= TTL); with it, lastTs advanced to 1_800.
        final LockMaterializer.Tenure held = m.holderIfLive(S, 2_400L);
        assertEquals("A", held.holder());
        assertEquals(0L, held.acqOffset(), "epoch unchanged across renewal");
    }

    @Test
    void aLosingAcquireAgainstALiveHolderIsIgnoredAndReplayReproducesIt() {
        // A holds; B bids while A is live → ignored. A bootstrap replay of the SAME log (fresh materializer)
        // must reach the identical decision using the records' own timestamps — NOT wall-clock now (which is
        // the bug the LogAppendTime logical clock fixes: at bootstrap everything looks long-expired).
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, acquire("B"), 1L, 1_200L); // 1_200 - 1_000 < TTL → A still live → B ignored

        assertEquals("A", m.holderIfLive(S, 1_500L).holder(), "B cannot steal A's live lease");
        assertEquals(0L, m.holderIfLive(S, 1_500L).acqOffset(), "still A's tenure (epoch 1)");
    }

    @Test
    void aStandbyTakesOverAfterExpiryAndTheEpochAdvances() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, acquire("B"), 7L, 2_000L); // 2_000 - 1_000 >= TTL → A expired → B acquires

        final LockMaterializer.Tenure held = m.holderIfLive(S, 2_500L);
        assertEquals("B", held.holder());
        assertEquals(7L, held.acqOffset(), "new tenure at B's offset → epoch 8 > A's epoch 1");
    }

    @Test
    void midTenureBootstrapRecoversTheOriginalEpochFromARenewal() {
        // The acquisition aged out of the retention window; the first retained record is a renewal carrying
        // the tenure's acqOffset. A fresh materializer must adopt it with the ORIGINAL epoch (acqOffset + 1).
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, renew("A", 42L), 100L, 5_000L); // acqOffset 42 < offset 100 → adopt

        final LockMaterializer.Tenure held = m.holderIfLive(S, 5_500L);
        assertEquals("A", held.holder());
        assertEquals(42L, held.acqOffset(), "recovered the original acquisition offset, not the renewal's");
    }

    @Test
    void aRenewalWithAnOutOfRangeAcqOffsetIsNotAdopted() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, renew("A", 100L), 10L, 5_000L); // acqOffset 100 >= offset 10 → malformed → ignored
        assertNull(m.holderIfLive(S, 5_000L), "a future/self acqOffset must not seed a tenure");

        m.apply(S, renew("B", -1L), 11L, 5_000L); // negative acqOffset → ignored
        assertNull(m.holderIfLive(S, 5_000L));
    }

    @Test
    void aStaleRenewalCannotResurrectAnOlderTenureBelowTheHighestEpoch() {
        // A holds (epoch 1); after TTL B takes over at a higher offset (epoch 11). Later, once B has also
        // expired, a stale A renews with its OLD acqOffset — adopting it would regress the epoch 11 → 1.
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, acquire("B"), 10L, 3_000L); // A expired → B, epoch 11
        m.apply(S, renew("A", 0L), 20L, 6_000L); // B expired, but A(0) < maxAcqOffset(10) → NOT adopted

        assertNull(m.holderIfLive(S, 6_000L), "the stale lower-epoch renewal was rejected, not adopted");
        m.apply(S, acquire("C"), 21L, 6_001L); // a fresh acquire still advances
        assertEquals(21L, m.holderIfLive(S, 6_100L).acqOffset(), "the epoch only ever advances");
    }

    @Test
    void aStaleRenewalAfterAReleaseCannotRegressTheEpoch() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 5L, 1_000L);   // A, epoch 6, maxAcqOffset 5
        m.apply(S, release("A", 5L), 6L, 1_100L); // free (maxAcqOffset stays 5)
        m.apply(S, renew("B", 3L), 7L, 1_200L);   // stale B(3) < maxAcqOffset(5) → ignored (would be epoch 4)
        assertNull(m.holderIfLive(S, 1_200L), "a release does not reopen the epoch to a lower stale tenure");
    }

    @Test
    void aDuplicateRenewalOfAReleasedTenureIsNotResurrected() {
        // A late/duplicate renewal of the SAME tenure that was just released (a == maxAcqOffset) must not
        // revive it — the strict adopt guard requires a genuinely higher epoch, so A must re-ACQUIRE.
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 5L, 1_000L);
        m.apply(S, release("A", 5L), 6L, 1_100L);
        m.apply(S, renew("A", 5L), 7L, 1_200L); // a(5) == maxAcqOffset(5) → not adopted
        assertNull(m.holderIfLive(S, 1_200L), "a released tenure is not resurrected by a duplicate renewal");
    }

    /**
     * A renewal refreshes only the live holder's OWN tenure: another member's, the holder's with another
     * acquisition offset, and the holder's after its lease has expired are all ignored, so none of them
     * extends the lease. Mutation: drop any one guard of the refresh → that renewal keeps A alive at 2_400.
     */
    @Test
    void onlyTheLiveHoldersRenewalOfItsOwnTenureRefreshesIt() {
        for (final LockClaim stray : new LockClaim[] {renew("B", 0L), renew("A", 3L)}) {
            final LockMaterializer m = new LockMaterializer(TTL);
            m.apply(S, acquire("A"), 0L, 1_000L);
            m.apply(S, stray, 5L, 1_800L);
            assertEquals("A", m.holderIfLive(S, 1_900L).holder(), "a stray renewal does not unseat the holder");
            assertNull(m.holderIfLive(S, 2_400L), stray + " extended the lease");
        }
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, renew("A", 0L), 5L, 2_100L);   // past the TTL: the tenure has expired
        assertNull(m.holderIfLive(S, 2_200L), "an expired tenure is not revived by its own late renewal");
    }

    /** A release frees the lease only when it names the holder's CURRENT tenure. */
    @Test
    void aReleaseNamingAnotherTenureOfTheHolderIsIgnored() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, release("A", 4L), 1L, 1_100L);
        assertEquals("A", m.holderIfLive(S, 1_200L).holder(), "a release of another tenure freed the lease");
        m.apply(S, release("A", 0L), 2L, 1_300L);
        assertNull(m.holderIfLive(S, 1_400L), "precondition: the holder's own release frees it");
    }

    @Test
    void aBackwardAppendTimestampIsClampedSoItCannotShortenTheTenure() {
        // A backward broker append-time (clock step / leader change) must not shrink lastTs and let a bid
        // wrongly see the holder as expired.
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, renew("A", 0L), 1L, 500L);   // backward → clamped to 1_000, lastTs stays 1_000
        m.apply(S, acquire("B"), 2L, 1_999L);   // logical 1_999; A live iff clamp held (1_999-1_000 < TTL)

        assertEquals("A", m.holderIfLive(S, 1_999L).holder(),
                "the clamp kept A's tenure fresh, so B's bid is ignored");
    }

    @Test
    void onlyTheHolderCanReleaseAndThenAStandbyAcquiresImmediately() {
        final LockMaterializer m = new LockMaterializer(TTL);
        m.apply(S, acquire("A"), 0L, 1_000L);
        m.apply(S, release("B", 0L), 1L, 1_100L); // not the holder → ignored
        assertEquals("A", m.holderIfLive(S, 1_200L).holder());

        m.apply(S, release("A", 0L), 2L, 1_200L); // holder releases → free
        assertNull(m.holderIfLive(S, 1_300L));

        m.apply(S, acquire("B"), 3L, 1_300L); // free (well within TTL) → B acquires at once
        assertEquals("B", m.holderIfLive(S, 1_400L).holder());
    }

    @Test
    void replayOfALogPrefixEqualsLiveTailingOfIt() {
        // Feed the same records to two materializers; the "replay" one is fed as one bootstrap batch.
        final LockMaterializer live = new LockMaterializer(TTL);
        final LockMaterializer replay = new LockMaterializer(TTL);
        final Object[][] log = {
            {acquire("A"), 0L, 1_000L},
            {acquire("B"), 1L, 1_100L},   // ignored (A live)
            {renew("A", 0L), 2L, 1_800L},
            {acquire("C"), 3L, 3_000L},   // A expired → C takes over (epoch 4)
            {renew("C", 3L), 4L, 3_500L},
        };
        for (final Object[] r : log) {
            live.apply(S, (LockClaim) r[0], (long) r[1], (long) r[2]);
        }
        for (final Object[] r : log) {
            replay.apply(S, (LockClaim) r[0], (long) r[1], (long) r[2]);
        }
        final LockMaterializer.Tenure a = live.holderIfLive(S, 3_600L);
        final LockMaterializer.Tenure b = replay.holderIfLive(S, 3_600L);
        assertEquals("C", a.holder());
        assertEquals(a.holder(), b.holder(), "replay reproduces the live holder");
        assertEquals(a.acqOffset(), b.acqOffset(), "replay reproduces the epoch");
    }

    @Test
    void aKeylessRecordOrAMalformedClaimElectsNothingButAdvancesTheReadBack() {
        final LockMaterializer m = new LockMaterializer(TTL);
        assertFalse(m.awaitProcessed(0L, 1L), "nothing folded yet");
        m.skip(0L); // a record with no key
        assertTrue(m.awaitProcessed(0L, 1L), "a keyless record still advances the watermark");
        m.apply(S, null, 1L, 1_000L); // a keyed record whose value does not decode
        assertTrue(m.awaitProcessed(1L, 1L), "a malformed claim still advances the watermark");
        assertNull(m.holderIfLive(S, 1_000L), "neither elects anyone");
    }
}
