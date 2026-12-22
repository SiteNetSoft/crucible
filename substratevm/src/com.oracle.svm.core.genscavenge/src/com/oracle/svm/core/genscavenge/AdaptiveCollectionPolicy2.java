/*
 * Copyright (c) 2021, 2025, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.core.genscavenge;

import static com.oracle.svm.core.genscavenge.AdaptiveCollectionPolicy2Tunables.NUM_OF_GC_SAMPLE;
import static com.oracle.svm.core.genscavenge.GenScavengeGCCause.OnAllocation;

import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.Isolates;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.core.heap.GCCause;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.util.TimeUtils;
import com.oracle.svm.core.util.Timer;
import com.oracle.svm.shared.util.UnsignedUtils;
import com.oracle.svm.shared.util.BasedOnJDKFile;

/**
 * A garbage collection policy that balances throughput and memory footprint (and optionally pause
 * times, which we currently don't consider).
 * <p>
 * Most importantly, it tries to ensure a minimum throughput ({@link #GC_TIME_RATIO}) and a minimum
 * time between collections ({@link #MIN_GC_DISTANCE_SECOND}) by expanding or shrinking eden in
 * {@link #computeDesiredEdenSize}.
 * <p>
 * The policy triggers complete collections when an incremental collection promotes objects beyond
 * the old generation's capacity, or the next incremental collection is predicted to exceed the
 * maximum old generation size, see {@link #shouldCollectCompletely}.
 * <p>
 * The policy increases the tenuring threshold (incremental collections before promoting an object
 * to the old generation) to favor incremental collections when spending most time on complete
 * collections, see {@link #computeTenuringThreshold}. It never decreases the tenuring threshold.
 * <p>
 * Most of this code is based on HotSpot's ParallelGC adaptive size policy. Unless otherwise stated,
 * code in this class has been adapted from HotSpot class {@code PSAdaptiveSizePolicy}. Names have
 * been kept mostly the same for comparability. Initial tweaking focused on {@link #GC_TIME_RATIO}
 * and {@link #MIN_GC_DISTANCE_SECOND}, further ideas are tracked in GR-73130.
 */
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/psAdaptiveSizePolicy.hpp") // actually:jdk-26+25
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/psAdaptiveSizePolicy.cpp") // actually:jdk-26+25
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/psScavenge.cpp") // actually:jdk-26+25#L311-L508
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/psParallelCompact.cpp") // actually:jdk-26+25#L934-L1055
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/psYoungGen.cpp") // actually:jdk-26+25#L325-L423
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/parallelScavengeHeap.cpp") // actually:jdk-26+25#L824-L916
class AdaptiveCollectionPolicy2 extends AdaptiveCollectionPolicy2Base {

    private final AdaptivePaddedAverage avgPromoted = new AdaptivePaddedAverage(ADAPTIVE_SIZE_POLICY_WEIGHT, PROMOTED_PADDING, true);

    private boolean oldSizeExceededInPreviousCollection = false;
    /** Whether the last complete collection kept more than three quarters of what the old generation held. */
    private boolean lastCompleteCollectionKeptMost = false;
    /** Whether the old generation was given capacity instead of a complete collection since the last one. */
    private boolean expandedSinceLastCompleteCollection = false;

    /** What the last complete collection left in the old generation; see {@link #oldGenerationGrewPastItsLive}. */
    private UnsignedWord oldLiveAfterLastCompleteCollection = Word.zero();
    /** The least the old generation holds before {@link SerialGCOptions#SerialGCOldGrowthFactor} asks for a complete collection. */
    private static final long OLD_GROWTH_MIN_BYTES = 16L * 1024 * 1024;
    /** When the last complete collection ended and how long it paused, for {@link #oldGenerationGrewPastItsLive}. */
    private long lastCompleteCollectionEndNanos = 0;
    private long lastCompleteCollectionPauseNanos = 0;
    /**
     * The least the old generation holds before the growth rule asks for a complete collection:
     * starts at {@link #OLD_GROWTH_MIN_BYTES} and is raised when a collection the rule asked for
     * found the old generation mostly live, since the growth was then not garbage.
     */
    private UnsignedWord oldGrowthFloor = Word.unsigned(OLD_GROWTH_MIN_BYTES);
    /** Whether the collection under way was asked for by the growth rule. */
    private boolean oldGrowthCollectionRequested = false;

    /**
     * To facilitate faster growth at start up, supplement the normal growth percentage for the
     * young gen eden and the old gen space for promotion with this value, which decays with
     * increasing collections.
     */
    private int youngGenSizeIncrementSupplement = YOUNG_GENERATION_SIZE_SUPPLEMENT;

    private long majorCount = 0;

    /** The value of {@link SerialGCOptions#SerialGCTenuringThreshold} that asks for {@link #chooseBetweenOneAndZero}. */
    private static final int CHOOSE_BETWEEN_ONE_AND_ZERO = -2;
    /** Share of the survivors promoted at the next collection from which promoting at once pays. */
    private static final double PROMOTE_AT_ONCE_ENTER_SHARE = 0.75;
    /** Share seen by a probe below which survivors get their collection in the survivor space back. */
    private static final double PROMOTE_AT_ONCE_LEAVE_SHARE = 0.5;
    /** Survivors as a share of eden below which there is too little to copy for it to matter. */
    private static final double PROMOTE_AT_ONCE_MIN_SURVIVORS_OF_EDEN = 0.08;
    /** Collections in a row that must speak for promoting at once. */
    private static final int PROMOTE_AT_ONCE_SAMPLES = 2;
    /** Young collections at a threshold of zero before the first probe, and the most between two. */
    private static final int PROMOTE_AT_ONCE_FIRST_PROBE_INTERVAL = 16;
    private static final int PROMOTE_AT_ONCE_LAST_PROBE_INTERVAL = 128;
    /** Probes in a row that must speak against promoting at once before it is given up. */
    private static final int PROMOTE_AT_ONCE_PROBES_TO_LEAVE = 2;
    /** Collections of a probe that may overflow the survivor space before the probe is given up. */
    private static final int PROMOTE_AT_ONCE_OVERFLOWS_IN_PROBE = 3;
    /** What a probe's survivor space is sized for, as a multiple of what collections promoted. */
    private static final double PROMOTE_AT_ONCE_PROBE_HEADROOM = 1.5;
    /** A survivor space, an eden or a promotion smaller than this says nothing. */
    private static final double PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES = 1024 * 1024;

    /** The value of {@link SerialGCOptions#SerialGCTenuringThreshold} that asks for {@link #chooseAmongTwoOneAndZero}. */
    private static final int CHOOSE_AMONG_TWO_ONE_AND_ZERO = -3;
    /** Collections in a row at a threshold of two that must speak for one before two is given up. */
    private static final int REST_AT_ONE_SAMPLES = 2;
    /**
     * Share of the second age promoted at the next collection from which two is given up for one. A
     * program that wants two lets go of nearly all of it (a tenth or less); one that does not keeps
     * half or more, and while it is growing the share it keeps is low for a collection at a time.
     */
    private static final double REST_AT_ONE_SHARE = 0.5;
    /** Young collections before the first look, at a threshold of two from one and of one from zero. */
    private static final int FIRST_LOOK_INTERVAL = 8;
    /** Collections a look may take before it is given up without an answer. */
    private static final int LOOK_COLLECTIONS = 3;

    /** The threshold in use when there is no reason for another: two or one. */
    private int restingThreshold = 2;
    private boolean looking = false;
    private int collectionsInLook = 0;
    private int collectionsSinceLook = 0;
    private int lookInterval = FIRST_LOOK_INTERVAL;
    private int samplesForOne = 0;
    private int samplesForZero = 0;
    private int looksAgainstZero = 0;
    private UnsignedWord firstAgeBytesBefore = Word.zero();
    private UnsignedWord secondAgeBytesBefore = Word.zero();

    private boolean promoteAtOnce = false;
    private boolean probing = false;
    private int samplesInFavor = 0;
    private int collectionsSinceProbe = 0;
    /*
     * Whether a complete collection has run since the last probe while promoting at once, with the
     * parallel young collection. Promoted objects that die in the old generation keep what they
     * point to in the young generation alive until a complete collection, so a probe sees more
     * survive than the program keeps; right after a complete collection it sees what the program
     * keeps. The parallel collection's survivor slack spares a program the overflow that keeps a
     * serial collection from promoting at once in its first collections (fj-kmeans), and it then
     * stays there; on the serial collector, probing after a complete collection costs
     * scala-stm-bench7 15%, so it is not done there, nor in an image whose collections stay serial
     * because it may use one processor only.
     */
    private boolean completeSinceProbe = false;
    private int probeInterval = PROMOTE_AT_ONCE_FIRST_PROBE_INTERVAL;
    private int overflowsInProbe = 0;
    private int probesAgainst = 0;
    private UnsignedWord survivorBytesBefore = Word.zero();

    AdaptiveCollectionPolicy2() {
        super(MAX_GC_PAUSE_MILLIS / 1000.0);
    }

    @Override
    public String getName() {
        return "adaptive2";
    }

    @Override
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/parallelScavengeHeap.cpp") // actually:jdk-26+25#L372-L421
    public boolean shouldCollectCompletely(boolean followingIncrementalCollection, boolean forcedCompleteCollection) { // ParallelScavengeHeap::should_attempt_young_gc
        guaranteeSizeParametersInitialized();

        boolean collectYoungSeparately = shouldCollectYoungGenSeparately(!SerialGCOptions.useCompactingOldGen());
        if (forcedCompleteCollection && !collectYoungSeparately) {
            return true;
        }
        if (!followingIncrementalCollection && collectYoungSeparately) {
            /*
             * With a copying collector, default to always doing an incremental collection first
             * because we expect most of the objects in the young generation to be garbage, and we
             * can reuse their leftover chunks for copying the live objects in the old generation
             * with fewer allocations.
             *
             * With a compacting collector, complete collections are more expensive, but first doing
             * an incremental collection if the young generation makes up a significant part of the
             * heap wasn't found to be beneficial.
             */
            return false;
        }
        if (followingIncrementalCollection && oldSizeExceededInPreviousCollection) {
            /*
             * In the preceding incremental collection, to avoid a promotion failure, we promoted
             * objects to the old generation beyond its current capacity. We might have temporarily
             * exceeded the maximum heap size, but due to the chunked nature of our heap, should
             * currently be within limits.
             *
             * Follow up with a full collection during which we reclaim enough space or expand the
             * old generation. However, when tenuring all objects, we might exceed the old
             * generation's maximum size and potentially later maximum heap size (GR-72932).
             */
            return true;
        }

        if (followingIncrementalCollection && oldGenerationGrewPastItsLive()) {
            return true;
        }

        if (!collectYoungSeparately && followingIncrementalCollection) {
            // Don't override the earlier decision to not do a full GC below (and prolong the pause)
            return false;
        }

        UnsignedWord youngUsed = HeapImpl.getHeapImpl().getYoungGeneration().getChunkBytes();
        UnsignedWord oldUsed = HeapImpl.getHeapImpl().getOldGeneration().getChunkBytes();

        /*
         * If the remaining free space in the old generation is less than what is expected to be
         * needed by the next collection, do a full collection now.
         */
        UnsignedWord averagePromoted = UnsignedUtils.fromDouble(avgPromoted.getPaddedAverage());
        UnsignedWord promotionEstimate = UnsignedUtils.min(averagePromoted, youngUsed);
        /* Full compaction can leave old-gen usage above its maximum size. */
        UnsignedWord maxOldSize = sizes.getMaxOldSize();
        UnsignedWord freeInOldGenWithExpansion = oldUsed.belowThan(maxOldSize) ? maxOldSize.subtract(oldUsed) : Word.zero();
        /*
         * Note that ParallelScavengeHeap also considers if the OS has enough free memory ready to
         * commit and expand old gen for promotions, and if not, does a full GC. This is to avoid
         * inflating minor GC pause times, and as a result, inaccurately resizing the young gen.
         */
        return promotionEstimate.aboveOrEqual(freeInOldGenWithExpansion);
    }

    /**
     * Whether the old generation holds {@link SerialGCOptions#SerialGCOldGrowthFactor} times what the
     * last complete collection kept. Without this rule, promoted garbage is reclaimed only when the
     * old generation reaches its capacity, and -Xms sets that capacity to nearly the whole heap at
     * the start: a service under load then grows to its maximum heap before it collects completely.
     * A program that promotes much would meet the growth soon after every complete collection, so
     * the rule waits until the program has run {@link SerialGCOptions#SerialGCOldGrowthRunToPauseRatio}
     * times the last complete collection's pause, unless {@link SerialGCOptions#SerialGCOldGarbageLimit}
     * says the growth is large enough to reclaim now. A program whose old generation grows with live objects, as a
     * benchmark iteration that builds a structure after the harness's System.gc(), would still meet
     * the growth; a collection the rule asked for that reclaims less than half raises
     * {@link #oldGrowthFloor}, so the rule asks later and later and then not at all.
     */
    private boolean oldGenerationGrewPastItsLive() {
        oldGrowthCollectionRequested = false;
        double factor = SerialGCOptions.SerialGCOldGrowthFactor.getValue();
        if (factor <= 0) {
            return false;
        }
        UnsignedWord oldUsed = HeapImpl.getHeapImpl().getOldGeneration().getChunkBytes();
        UnsignedWord limit = UnsignedUtils.max(UnsignedUtils.fromDouble(UnsignedUtils.toDouble(oldLiveAfterLastCompleteCollection) * factor), oldGrowthFloor);
        if (oldUsed.belowThan(limit)) {
            return false;
        }
        /*
         * The quiet period after a complete collection, as a multiple of its pause, bounds what the
         * rule costs a program that promotes much; after capacity was given instead of a complete
         * collection, the doubling alone asks for the next one, however soon. A garbage limit lets
         * the rule through the quiet period once the growth beyond the live data is that large.
         */
        long ratio = SerialGCOptions.SerialGCOldGrowthRunToPauseRatio.getValue();
        if (!expandedSinceLastCompleteCollection && System.nanoTime() - lastCompleteCollectionEndNanos < ratio * lastCompleteCollectionPauseNanos) {
            int garbageLimitMB = SerialGCOptions.SerialGCOldGarbageLimit.getValue();
            if (garbageLimitMB <= 0 || oldUsed.subtract(oldLiveAfterLastCompleteCollection).belowThan(Word.unsigned(garbageLimitMB).multiply(1024 * 1024))) {
                return false;
            }
        }
        oldGrowthCollectionRequested = true;
        return true;
    }

    /** The threshold {@link SerialGCOptions#SerialGCTenuringThreshold} asks for, else the policy's own. */
    private int requestedTenuringThreshold(int computed) {
        int requested = SerialGCOptions.SerialGCTenuringThreshold.getValue();
        if (requested == CHOOSE_BETWEEN_ONE_AND_ZERO) {
            return Math.min(promoteAtOnce && !probing ? 0 : 1, HeapParameters.getMaxSurvivorSpaces());
        }
        if (requested == CHOOSE_AMONG_TWO_ONE_AND_ZERO) {
            /* A look from zero is made at one, which is all it needs and costs a copy less than two. */
            return Math.min(looking ? (promoteAtOnce ? 1 : 2) : promoteAtOnce ? 0 : restingThreshold, HeapParameters.getMaxSurvivorSpaces());
        }
        if (requested < 0) {
            return computed;
        }
        return Math.min(requested, HeapParameters.getMaxSurvivorSpaces());
    }

    /**
     * Chooses between a threshold of one and of zero from what a young collection at a threshold of
     * one shows. At one, the survivor space holds what survived the collection before and nothing
     * else, and what this collection promoted came out of it, so the two give the share of
     * survivors that a second collection does not free. Where that share is high and the survivors
     * are many, copying them to the survivor space first is work done for nothing, and they are
     * promoted straight from eden until a probe says otherwise. At zero there is nothing to see,
     * so after {@link #PROMOTE_AT_ONCE_FIRST_PROBE_INTERVAL} young collections that promoted
     * something the threshold goes back to one for as long as it takes to get one sample, and
     * every probe that says to stay doubles the time to the next.
     *
     * @return true if the next collection is the first of a probe and needs a survivor space
     */
    private boolean chooseBetweenOneAndZero(boolean survivorOverflow, double survivorsBefore, double edenBefore, double survived, double promoted) {
        if (promoteAtOnce && !probing) {
            if (promoted >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES) {
                collectionsSinceProbe++;
            }
            if (collectionsSinceProbe >= probeInterval || completeSinceProbe) {
                collectionsSinceProbe = 0;
                completeSinceProbe = false;
                overflowsInProbe = 0;
                probing = true;
                return true;
            }
            return false;
        }
        if (survivorOverflow) {
            /*
             * Some of what was promoted came from eden, so there is no telling what share of the
             * survivors it was. The survivor space grows to what overflowed it; if it overflows all
             * the same, what does not fit is promoted at once whatever the threshold.
             */
            if (probing) {
                overflowsInProbe++;
                if (overflowsInProbe >= PROMOTE_AT_ONCE_OVERFLOWS_IN_PROBE) {
                    probing = false;
                }
            }
            return false;
        }
        if (survivorsBefore < PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES || edenBefore < PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES) {
            /* The first collection of a probe, or the one after a complete collection. */
            return false;
        }
        double promotedShare = promoted / survivorsBefore;
        double survivorsOfEden = survived / edenBefore;
        if (probing) {
            probing = false;
            samplesInFavor = 0;
            if (promotedShare >= PROMOTE_AT_ONCE_LEAVE_SHARE) {
                probesAgainst = 0;
                probeInterval = Math.min(2 * probeInterval, PROMOTE_AT_ONCE_LAST_PROBE_INTERVAL);
            } else {
                /* One sample may be the end of a phase: ask again soon before believing it. */
                probesAgainst++;
                probeInterval = PROMOTE_AT_ONCE_FIRST_PROBE_INTERVAL;
                if (probesAgainst >= PROMOTE_AT_ONCE_PROBES_TO_LEAVE) {
                    promoteAtOnce = false;
                }
            }
        } else if (promotedShare >= PROMOTE_AT_ONCE_ENTER_SHARE && survivorsOfEden >= PROMOTE_AT_ONCE_MIN_SURVIVORS_OF_EDEN) {
            samplesInFavor++;
            if (samplesInFavor >= PROMOTE_AT_ONCE_SAMPLES) {
                promoteAtOnce = true;
                probesAgainst = 0;
                probeInterval = PROMOTE_AT_ONCE_FIRST_PROBE_INTERVAL;
                collectionsSinceProbe = 0;
                samplesInFavor = 0;
            }
        } else {
            samplesInFavor = 0;
        }
        return false;
    }

    /**
     * Chooses among a threshold of two, of one and of zero. What survives one young collection may
     * go on living, or be dead by the collection after the next: a program that keeps the last
     * few of what it makes, the boards of a game say, has everything survive twice and next to
     * nothing a third time. At a threshold of one all of that is copied once and then promoted to
     * die in the old generation, which pays for both. At two it dies where it is.
     * <p>
     * At two, the space of the second age holds what has survived two collections, and what a
     * collection promotes comes out of it, so the two give the share of it that survives a third.
     * Where that share is high the second copy is work done for nothing and the threshold comes
     * down to one, and from there to zero as in {@link #chooseBetweenOneAndZero}, on the share of
     * the first age that reaches the second. At one the second age cannot be seen, so at intervals
     * the threshold goes back to two for as long as it takes to see it; at zero it goes back to
     * one, as in {@link #chooseBetweenOneAndZero}, which is all that zero needs to be judged by.
     *
     * @return true if the next collection is the first of a look and needs survivor spaces
     */
    private boolean chooseAmongTwoOneAndZero(int usedThreshold, boolean survivorOverflow, double firstAgeBefore, double secondAgeBefore, double edenBefore, double firstAgeAfter,
                    double secondAgeAfter, double promoted) {
        if (!looking && (promoteAtOnce || restingThreshold == 1)) {
            if (!promoteAtOnce && !survivorOverflow && usedThreshold == 1 && firstAgeBefore >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES && edenBefore >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES) {
                /* At one: the share of the survivors that a second collection does not free. */
                if (promoted / firstAgeBefore >= PROMOTE_AT_ONCE_ENTER_SHARE && firstAgeAfter / edenBefore >= PROMOTE_AT_ONCE_MIN_SURVIVORS_OF_EDEN) {
                    samplesForZero++;
                    if (samplesForZero >= PROMOTE_AT_ONCE_SAMPLES) {
                        promoteAtOnce = true;
                        looksAgainstZero = 0;
                        samplesForZero = 0;
                        collectionsSinceLook = 0;
                        lookInterval = FIRST_LOOK_INTERVAL;
                        return false;
                    }
                } else {
                    samplesForZero = 0;
                }
            }
            if (promoted >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES) {
                collectionsSinceLook++;
            }
            if (collectionsSinceLook >= lookInterval) {
                collectionsSinceLook = 0;
                collectionsInLook = 0;
                looking = true;
                return promoteAtOnce;
            }
            return false;
        }

        if (looking && promoteAtOnce) {
            /*
             * A look from zero, at a threshold of one, as in chooseBetweenOneAndZero: the share of
             * what the first collection put in the survivor space that the second promotes. What
             * the second age would say only matters once zero is given up, and a look at two from
             * zero takes three collections at twice the copying.
             */
            collectionsInLook++;
            if (survivorOverflow) {
                if (collectionsInLook >= PROMOTE_AT_ONCE_OVERFLOWS_IN_PROBE) {
                    looking = false;
                }
                return false;
            }
            if (usedThreshold != 1 || firstAgeBefore < PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES || edenBefore < PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES) {
                /* The first collection of the look, or one after a complete collection. */
                if (collectionsInLook >= LOOK_COLLECTIONS) {
                    looking = false;
                }
                return false;
            }
            looking = false;
            if (promoted / firstAgeBefore >= PROMOTE_AT_ONCE_LEAVE_SHARE) {
                looksAgainstZero = 0;
                lookInterval = Math.min(2 * lookInterval, PROMOTE_AT_ONCE_LAST_PROBE_INTERVAL);
            } else {
                /* One look against it may be the end of a phase: ask again soon before believing it. */
                lookInterval = FIRST_LOOK_INTERVAL;
                looksAgainstZero++;
                if (looksAgainstZero >= PROMOTE_AT_ONCE_PROBES_TO_LEAVE) {
                    /* To one; a look at two from there says whether two is better. */
                    promoteAtOnce = false;
                    looksAgainstZero = 0;
                    restingThreshold = 1;
                    samplesForOne = 0;
                    samplesForZero = 0;
                }
            }
            return false;
        }

        /* A threshold of two was in use, resting at it or looking from one. */
        if (looking) {
            collectionsInLook++;
        }
        boolean haveFirst = !survivorOverflow && firstAgeBefore >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES && edenBefore >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES;
        boolean haveSecond = !survivorOverflow && usedThreshold == 2 && secondAgeBefore >= PROMOTE_AT_ONCE_MIN_SAMPLE_BYTES;
        double firstShare = haveFirst ? secondAgeAfter / firstAgeBefore : 0;
        double secondShare = haveSecond ? promoted / secondAgeBefore : 0;

        if (looking) {
            if (!haveSecond) {
                if (collectionsInLook >= LOOK_COLLECTIONS) {
                    /* Overflowing, or nothing to be seen: no answer, ask again after the usual time. */
                    looking = false;
                }
                return false;
            }
            looking = false;
            /* Resting at one: the look is about the second age only. */
            if (secondShare >= PROMOTE_AT_ONCE_LEAVE_SHARE) {
                lookInterval = Math.min(2 * lookInterval, PROMOTE_AT_ONCE_LAST_PROBE_INTERVAL);
            } else {
                lookInterval = FIRST_LOOK_INTERVAL;
                restingThreshold = 2;
                samplesForOne = 0;
                samplesForZero = 0;
            }
            return false;
        }

        if (!haveSecond) {
            return false;
        }
        if (secondShare >= REST_AT_ONE_SHARE) {
            samplesForOne++;
            if (haveFirst && firstShare >= PROMOTE_AT_ONCE_ENTER_SHARE && firstAgeAfter / edenBefore >= PROMOTE_AT_ONCE_MIN_SURVIVORS_OF_EDEN) {
                samplesForZero++;
            } else {
                samplesForZero = 0;
            }
        } else {
            samplesForOne = 0;
            samplesForZero = 0;
        }
        if (samplesForZero >= PROMOTE_AT_ONCE_SAMPLES || samplesForOne >= REST_AT_ONE_SAMPLES) {
            restingThreshold = 1;
            promoteAtOnce = samplesForZero >= PROMOTE_AT_ONCE_SAMPLES;
            looksAgainstZero = 0;
            samplesForOne = 0;
            samplesForZero = 0;
            collectionsSinceLook = 0;
            lookInterval = FIRST_LOOK_INTERVAL;
        }
        return false;
    }

    /** First part of PSScavenge::invoke and PSParallelCompact::invoke. */
    @Override
    public void onCollectionBegin(boolean completeCollection, long beginNanoTime) {
        tenuringThreshold = requestedTenuringThreshold(tenuringThreshold);
        survivorBytesBefore = HeapImpl.getHeapImpl().getYoungGeneration().getSurvivorChunkBytes();
        if (HeapParameters.getMaxSurvivorSpaces() >= 2) {
            firstAgeBytesBefore = HeapImpl.getHeapImpl().getYoungGeneration().getSurvivorChunkBytes(0);
            secondAgeBytesBefore = HeapImpl.getHeapImpl().getYoungGeneration().getSurvivorChunkBytes(1);
        }
        incrementTotalCollections(completeCollection);
        if (completeCollection) {
            majorCollectionBegin(beginNanoTime);
        } else {
            minorCollectionBegin(beginNanoTime);
        }

        super.onCollectionBegin(completeCollection, beginNanoTime);
    }

    void incrementTotalCollections(boolean full) { // CollectedHeap::increment_total_collections
        if (full) {
            majorCount++;
        } else {
            minorCount++;
        }
    }

    /** Second part of PSScavenge::invoke and PSParallelCompact::invoke. */
    @Override
    public void onCollectionEnd(boolean completeCollection, GCCause cause) {
        GCAccounting acc = GCImpl.getAccounting();
        UnsignedWord oldLive = acc.getOldGenerationAfterChunkBytes();
        if (completeCollection) {
            majorCollectionEnd();
            UnsignedWord oldUsed = UnsignedUtils.max(acc.getOldGenerationBeforeChunkBytes(), acc.getOldGenerationAfterChunkBytes());
            sampleOldGenUsedBytes(oldUsed);
            resizeAfterFullGC(oldLive);
            oldLiveAfterLastCompleteCollection = oldLive;
            lastCompleteCollectionKeptMost = oldLive.multiply(4).aboveThan(acc.getOldGenerationBeforeChunkBytes().multiply(3));
            expandedSinceLastCompleteCollection = false;
            lastCompleteCollectionEndNanos = System.nanoTime();
            lastCompleteCollectionPauseNanos = majorTimer.totalNanos();
            if (oldGrowthCollectionRequested) {
                /* The rule took growth for garbage: if less than half of the old generation went, ask later next time. */
                UnsignedWord oldBefore = acc.getOldGenerationBeforeChunkBytes();
                if (oldLive.multiply(2).aboveThan(oldBefore)) {
                    double factor = Math.max(SerialGCOptions.SerialGCOldGrowthFactor.getValue(), 1.0);
                    oldGrowthFloor = UnsignedUtils.max(oldGrowthFloor, UnsignedUtils.fromDouble(UnsignedUtils.toDouble(oldBefore) * factor));
                }
                oldGrowthCollectionRequested = false;
            }
            if (promoteAtOnce && !probing && ParallelGC.isEnabled() && GCImpl.getGCImpl().getParallelGC().collectsInParallel()) {
                completeSinceProbe = true;
            }
        } else {
            minorCollectionEnd(sizes.getEdenSize());

            /*
             * We technically don't have promotion failures in which case the HotSpot policy doesn't
             * do some of what is below. We can exceed the current capacity of the old generation
             * during a young collection however, and trigger a full collection straight after.
             */
            oldSizeExceededInPreviousCollection = oldLive.aboveThan(sizes.getOldSize());
            if (oldSizeExceededInPreviousCollection && lastCompleteCollectionKeptMost && SerialGCOptions.SerialGCExpandOldForLive.getValue()) {
                /*
                 * The last complete collection kept more than three quarters of the old generation:
                 * the program's live data is growing, and a complete collection now would copy it all
                 * again to reclaim little. The old generation gets the capacity the live data asks
                 * for instead, up to its maximum, and only the young generation is collected; when
                 * the data stops growing, the growth rule or the maximum asks for the complete
                 * collection. A program that built 600,000 records collected completely at every
                 * doubling of them, six times in 3 of its 7 seconds, and once with this.
                 */
                UnsignedWord desired = UnsignedUtils.clamp(alignUp(calculateDesiredOldGenCapacity(oldLive)), minSpaceSize(), sizes.getMaxOldSize());
                if (desired.aboveThan(oldLive)) {
                    sizes.setOldSize(desired);
                    oldSizeExceededInPreviousCollection = false;
                    expandedSinceLastCompleteCollection = true;
                }
            }

            boolean survivorOverflow = acc.hasLastIncrementalCollectionOverflowedSurvivors();
            UnsignedWord survived = HeapImpl.getHeapImpl().getYoungGeneration().getSurvivorChunkBytes();
            UnsignedWord promoted = acc.getLastIncrementalCollectionPromotedChunkBytes();
            updateAverages(survivorOverflow, UnsignedUtils.toDouble(survived), UnsignedUtils.toDouble(promoted));
            sampleOldGenUsedBytes(acc.getOldGenerationAfterChunkBytes());

            UnsignedWord survivorFloor = Word.zero();
            if (SerialGCOptions.SerialGCTenuringThreshold.getValue() == CHOOSE_BETWEEN_ONE_AND_ZERO) {
                UnsignedWord edenBefore = acc.getYoungChunkBytesBefore().subtract(survivorBytesBefore);
                /* The survivor slack of a parallel collection counts as an overflow here, as a serial collection would have had one. */
                boolean beyondCapacity = acc.hasLastIncrementalCollectionExceededSurvivorCapacity();
                boolean probeNext = chooseBetweenOneAndZero(beyondCapacity, UnsignedUtils.toDouble(survivorBytesBefore), UnsignedUtils.toDouble(edenBefore),
                                UnsignedUtils.toDouble(survived), UnsignedUtils.toDouble(promoted));
                if (SubstrateGCOptions.VerboseGC.getValue()) {
                    /* What the choice between one and zero was made from, in kilobytes, and what it is now. */
                    Log.log().string("  Tenuring one or zero: ").string(beyondCapacity ? "overflow " : "").string("survivors ").unsigned(survivorBytesBefore.unsignedDivide(1024)).string(
                                    "K eden ").unsigned(edenBefore.unsignedDivide(1024)).string("K survived ").unsigned(survived.unsignedDivide(1024)).string("K promoted ").unsigned(
                                                    promoted.unsignedDivide(1024)).string("K; ").string(promoteAtOnce ? "zero" : "one").string(probing ? " probing" : "").newline();
                }
                if (probeNext) {
                    /* At zero the survivor space has shrunk; what was promoted is what it must hold. */
                    survivorFloor = UnsignedUtils.fromDouble(PROMOTE_AT_ONCE_PROBE_HEADROOM * promotedBytesEstimate());
                }
            } else if (SerialGCOptions.SerialGCTenuringThreshold.getValue() == CHOOSE_AMONG_TWO_ONE_AND_ZERO && HeapParameters.getMaxSurvivorSpaces() >= 2) {
                YoungGeneration young = HeapImpl.getHeapImpl().getYoungGeneration();
                UnsignedWord edenBefore = acc.getYoungChunkBytesBefore().subtract(survivorBytesBefore);
                int usedThreshold = tenuringThreshold;
                boolean lookNext = chooseAmongTwoOneAndZero(usedThreshold, survivorOverflow, UnsignedUtils.toDouble(firstAgeBytesBefore), UnsignedUtils.toDouble(secondAgeBytesBefore),
                                UnsignedUtils.toDouble(edenBefore), UnsignedUtils.toDouble(young.getSurvivorChunkBytes(0)), UnsignedUtils.toDouble(young.getSurvivorChunkBytes(1)),
                                UnsignedUtils.toDouble(promoted));
                if (SubstrateGCOptions.VerboseGC.getValue()) {
                    /* What the choice was made from, in kilobytes, and what it is now. */
                    Log.log().string("  Tenuring at ").signed(usedThreshold).string(survivorOverflow ? " overflow" : "").string(": eden ").unsigned(edenBefore.unsignedDivide(1024)).string(
                                    "K first ").unsigned(firstAgeBytesBefore.unsignedDivide(1024)).string("K->").unsigned(young.getSurvivorChunkBytes(0).unsignedDivide(1024)).string(
                                                    "K second ").unsigned(secondAgeBytesBefore.unsignedDivide(1024)).string("K->").unsigned(
                                                                    young.getSurvivorChunkBytes(1).unsignedDivide(1024)).string("K promoted ").unsigned(promoted.unsignedDivide(1024)).string(
                                                                                    "K; rest ").signed(restingThreshold).string(promoteAtOnce ? " zero" : "").string(looking ? " looking" : "").string(
                                                                                                    " for-one ").signed(samplesForOne).string(" for-zero ").signed(samplesForZero).newline();
                }
                if (lookNext) {
                    /* At zero the survivor space has shrunk; what was promoted is what it must hold. */
                    survivorFloor = UnsignedUtils.fromDouble(PROMOTE_AT_ONCE_PROBE_HEADROOM * promotedBytesEstimate());
                }
            }
            tenuringThreshold = requestedTenuringThreshold(computeTenuringThreshold(survivorOverflow, tenuringThreshold));

            /*
             * This guard is not in the original HotSpot policy. Native Image explicitly requests
             * young collections, e.g. during runtime-state trimming. Growing Eden cannot reduce
             * their frequency.
             */
            boolean allowEdenGrowth = cause == OnAllocation;
            resizeAfterYoungGC(survivorOverflow, oldLive, UnsignedUtils.max(survived, survivorFloor), allowEdenGrowth);

            decaySupplementalGrowth(minorCount);
        }

        recordGcPauseEndInstant();
    }

    private void resizeAfterFullGC(UnsignedWord oldLive) { // ParallelScavengeHeap::resize_after_full_gc
        resizeOldGenAfterFullGC(oldLive);
        /*
         * We don't resize young-gen after full-gc because eden-size directly affects young-gc
         * frequency (GC_TIME_RATIO), and we don't have enough info to determine its desired size.
         */
    }

    private UnsignedWord calculateDesiredOldGenCapacity(UnsignedWord oldGenLiveSize) { // ParallelScavengeHeap::calculate_desired_old_gen_capacity
        // If min free percent is 100%, the old-gen should always be at its max capacity.
        int minHeapFreeRatio = MIN_HEAP_FREE_RATIO; // (avoids ecj warnings)
        if (minHeapFreeRatio == 100) {
            return sizes.getMaxOldSize();
        }

        // Using recorded data to calculate the new capacity of old-gen to avoid
        // excessive expansion but also keep footprint low

        UnsignedWord promotedEstimate = paddedAveragePromotedInBytes();

        // Should have at least this free room for the next young-gc promotion.
        UnsignedWord freeSize = promotedEstimate;

        UnsignedWord largestLiveSize = UnsignedUtils.max(oldGenLiveSize, UnsignedUtils.fromDouble(peakOldGenUsedEstimate()));
        freeSize = freeSize.add(largestLiveSize.subtract(oldGenLiveSize));

        // Respect free percent
        if (minHeapFreeRatio != 0) {
            UnsignedWord minFree = calculateFreeFromFreeRatioFlag(oldGenLiveSize, minHeapFreeRatio);
            freeSize = UnsignedUtils.max(freeSize, minFree);
        }

        int maxHeapFreeRatio = MAX_HEAP_FREE_RATIO; // (avoids ecj warnings)
        if (maxHeapFreeRatio != 100) {
            UnsignedWord maxFree = calculateFreeFromFreeRatioFlag(oldGenLiveSize, maxHeapFreeRatio);
            freeSize = UnsignedUtils.min(maxFree, freeSize);
        }

        return oldGenLiveSize.add(freeSize);
    }

    private static UnsignedWord calculateFreeFromFreeRatioFlag(UnsignedWord live, int freePercent) { // ParallelScavengeHeap::calculate_free_from_free_ratio_flag
        assert freePercent != 100;
        // We want to calculate how much free memory there can be based on the
        // live size.
        // percent * (free + live) = free
        // =>
        // free = (live * percent) / (1 - percent)
        double percent = freePercent / 100.0;
        return UnsignedUtils.fromDouble(UnsignedUtils.toDouble(live) * percent / (1.0 - percent));
    }

    private void resizeOldGenAfterFullGC(UnsignedWord oldLive) { // ParallelScavengeHeap::resize_old_gen_after_full_gc
        UnsignedWord currentCapacity = sizes.getOldSize();
        UnsignedWord desiredCapacity = calculateDesiredOldGenCapacity(oldLive);

        if (SHRINK_OLD_CAUTIOUSLY) {
            if (desiredCapacity.belowThan(currentCapacity)) {
                // Shrinking
                if (majorCount < ADAPTIVE_SIZE_POLICY_READY_THRESHOLD) {
                    // Not enough data for shrinking
                    return;
                }
            }
        }

        // from PSOldGen::resize
        UnsignedWord newOldSize = UnsignedUtils.clamp(alignUp(desiredCapacity), minSpaceSize(), sizes.getMaxOldSize());
        sizes.setOldSize(newOldSize);
    }

    private void resizeAfterYoungGC(boolean isSurvivorOverflowing, UnsignedWord oldLive, UnsignedWord survived, boolean allowEdenGrowth) { // ParallelScavengeHeap::resize_after_young_gc
        doResizeAfterYoungGC(isSurvivorOverflowing, survived, allowEdenGrowth);

        /*
         * Do not shrink old gen after survivor overflow, to avoid reducing its headroom when survivor
         * space has proved insufficient. Normal tenuring can also push old-gen usage beyond its capacity
         * target. In that case, leave resizing to the following full collection.
         */
        UnsignedWord oldCapacity = sizes.getOldSize();
        boolean tryShrinkOldGen = !isSurvivorOverflowing && !oldSizeExceededInPreviousCollection;
        if (tryShrinkOldGen) {
            // Upper bound for a single step shrink
            UnsignedWord maxShrinkBytes = minSpaceSize();
            UnsignedWord oldGenFreeInBytes = oldCapacity.subtract(oldLive);
            UnsignedWord shrinkBytes = alignDown(computeOldGenShrinkBytes(oldGenFreeInBytes, maxShrinkBytes));
            if (shrinkBytes.notEqual(0)) {
                int minHeapFreeRatio = MIN_HEAP_FREE_RATIO; // (avoids ecj warnings)
                if (minHeapFreeRatio != 0) {
                    UnsignedWord newCapacity = oldCapacity.subtract(shrinkBytes);
                    UnsignedWord newFreeSize = oldGenFreeInBytes.subtract(shrinkBytes);
                    if (UnsignedUtils.toDouble(newFreeSize) / UnsignedUtils.toDouble(newCapacity) * 100 < minHeapFreeRatio) {
                        // Would violate MinHeapFreeRatio
                        return;
                    }
                }

                // from PSOldGen::shrink
                UnsignedWord newOldSize = minSpaceSize(oldCapacity.subtract(shrinkBytes));
                sizes.setOldSize(newOldSize);
            }
        }
    }

    private void doResizeAfterYoungGC(boolean isSurvivorOverflowing, UnsignedWord survived, boolean allowEdenGrowth) { // PSYoungGen::resize_after_young_gc
        computeYoungDesiredSizesAndResize(isSurvivorOverflowing, survived, allowEdenGrowth);
    }

    private void computeYoungDesiredSizesAndResize(boolean isSurvivorOverflowing, UnsignedWord survived, boolean allowEdenGrowth) { // PSYoungGen::compute_desired_sizes
        UnsignedWord currentEdenSize = sizes.getEdenSize();
        UnsignedWord currentSurvivorSize = sizes.getSurvivorSize();

        UnsignedWord edenSize = computeDesiredEdenSize(isSurvivorOverflowing, currentEdenSize);
        if (!allowEdenGrowth) {
            edenSize = UnsignedUtils.min(edenSize, currentEdenSize);
        }
        edenSize = minSpaceSize(alignUp(edenSize));

        UnsignedWord survivorSize = computeDesiredSurvivorSize(currentSurvivorSize);
        survivorSize = minSpaceSize(alignUp(UnsignedUtils.max(survivorSize, survived)));
        // If we don't have survivor spaces, max survivor size is 0:
        survivorSize = UnsignedUtils.min(survivorSize, sizes.getMaxSurvivorSize());

        UnsignedWord newGenSize = edenSize.add(survivorSize.multiply(2));
        final UnsignedWord minGenSize = getMinYoungSpacesSize();
        final UnsignedWord maxGenSize = sizes.getMaxYoungSize();
        if (newGenSize.belowThan(minGenSize)) {
            // Keep survivor and adjust eden to meet min-gen-size
            edenSize = minGenSize.subtract(survivorSize.multiply(2));
        } else if (maxGenSize.belowThan(newGenSize)) {
            // New capacity would exceed max; need to revise these desired sizes.
            // Favor survivor over eden in order to reduce promotion (overflow).
            if (survivorSize.multiply(2).aboveOrEqual(maxGenSize)) {
                // If requested survivor size is too large
                survivorSize = alignDown(maxGenSize.subtract(minSpaceSize()).unsignedDivide(2));
                edenSize = maxGenSize.subtract(survivorSize.multiply(2));
            } else {
                // Respect survivor size and reduce eden
                edenSize = maxGenSize.subtract(survivorSize.multiply(2));
            }
        }

        // PSYoungGen::resize_inner
        sizes.setEdenSize(edenSize);
        sizes.setSurvivorSize(survivorSize);
    }

    private UnsignedWord paddedAveragePromotedInBytes() {
        return UnsignedUtils.fromDouble(avgPromoted.getPaddedAverage());
    }

    /** Should be called at the start of a major collection. */
    private void majorCollectionBegin(long beginNanoTime) {
        majorTimer.reset();
        majorTimer.startAt(beginNanoTime);
        recordGcPauseStartInstant(beginNanoTime);
    }

    /** Should be called at the end of a major collection. */
    private void majorCollectionEnd() {
        majorTimer.stop();
        recordGcDuration(majorTimer.lastStartedNanoTime(), majorTimer.totalNanos());
        double majorPauseInSeconds = TimeUtils.nanosToSecondsDouble(majorTimer.totalNanos());
        trimmedMajorGcTimeSeconds.add(majorPauseInSeconds);
    }

    /**
     * The throughput goal is implemented as _throughput_goal = 1 - (1 / (1 + gc_cost_ratio)).
     *
     * gc_cost_ratio is the ratio application cost / gc cost.
     *
     * For example a gc_cost_ratio of 4 translates into a throughput goal of 0.80.
     */
    private static double calculateThroughputGoal(double gcCostRatio) {
        return 1.0 - (1.0 / (1.0 + gcCostRatio));
    }

    /** {@link #MIN_GC_DISTANCE_SECOND} unless {@link SerialGCOptions#SerialGCMinDistance} says otherwise. */
    private static double minGcDistanceSeconds() {
        int requestedMillis = SerialGCOptions.SerialGCMinDistance.getValue();
        return requestedMillis > 0 ? requestedMillis / 1000.0 : MIN_GC_DISTANCE_SECOND;
    }

    /** {@link #GC_TIME_RATIO} unless {@link SerialGCOptions#SerialGCTimeRatio} says otherwise. */
    private static int gcTimeRatio() {
        int requested = SerialGCOptions.SerialGCTimeRatio.getValue();
        return requested > 0 ? requested : GC_TIME_RATIO;
    }

    /**
     * {@link SerialGCOptions#SerialGCYoungLimit} unless the young generation's size is set. With
     * the time ratio at 19 and no limit, akka-uct's young generation grows to gigabytes and
     * scrabble's to 1.5 GB. A limit on eden alone lets the survivor spaces grow past it.
     */
    @Override
    protected UnsignedWord getYoungSizeLimit(UnsignedWord maxHeap) {
        UnsignedWord limit = super.getYoungSizeLimit(maxHeap);
        int limitMegabytes = SerialGCOptions.SerialGCYoungLimit.getValue();
        if (limitMegabytes <= 0 || getMaxNewSizeOptionValue() > 0L || SerialAndEpsilonGCOptions.MaximumYoungGenerationSizePercent.hasBeenSet()) {
            return limit;
        }
        return UnsignedUtils.min(limit, Word.unsigned(limitMegabytes * 1024L * 1024L));
    }

    private UnsignedWord computeDesiredEdenSize(boolean isSurvivorOverflowing, UnsignedWord curEden) {
        UnsignedWord desired = computeDesiredEdenSize0(isSurvivorOverflowing, curEden);
        if (SubstrateGCOptions.VerboseGC.getValue()) {
            /* Which rule sized eden, and from what, in kilobytes, percent and milliseconds. */
            Log.log().string("  Eden ").unsigned(curEden.unsignedDivide(1024)).string("K->").unsigned(desired.unsignedDivide(1024)).string("K by ").string(edenReason).string(
                            ": mutator ").signed((long) (mutatorTimePercent() * 100)).string("% distance ").signed((long) (gcDistanceSecondsSeq.last() * 1000)).string(
                                            "ms promoted ").signed((long) (promotedBytesEstimate() / 1024)).string("K").newline();
        }
        return desired;
    }

    /** The rule {@link #computeDesiredEdenSize0} last sized eden by, for {@link SubstrateGCOptions#VerboseGC}. */
    private String edenReason = "";

    private UnsignedWord computeDesiredEdenSize0(boolean isSurvivorOverflowing, UnsignedWord curEden) {
        // Guard against divide-by-zero; 0.001ms
        double gcDistance = Math.max(gcDistanceSecondsSeq.last(), 0.000001);
        double minGcDistance = minGcDistanceSeconds();

        int gcTimeRatio = gcTimeRatio();
        double throughputGoal = calculateThroughputGoal(gcTimeRatio);

        if (mutatorTimePercent() < throughputGoal) {
            UnsignedWord newEden;
            double expectedGcDistance = trimmedMinorGcTimeSeconds.last() * gcTimeRatio;
            if (gcDistance >= expectedGcDistance) {
                // The latest sample already satisfies throughput goal; keep the current size
                newEden = curEden;
                edenReason = "throughput, met by the last";
            } else {
                // Using the latest sample to limit the growth in order to avoid overshoot
                newEden = UnsignedUtils.min(
                                UnsignedUtils.fromDouble((expectedGcDistance / gcDistance) * UnsignedUtils.toDouble(curEden)),
                                increaseEden(curEden));
                edenReason = "throughput";
            }
            return newEden;
        }

        if (minorGcTimeEstimate() > gcPauseGoalSec) {
            edenReason = "pause";
            return decreaseEdenForMinorPauseTime(curEden);
        }

        if (gcDistance < minGcDistance) {
            UnsignedWord newEden = UnsignedUtils.min(
                            UnsignedUtils.fromDouble((minGcDistance / gcDistance) * UnsignedUtils.toDouble(curEden)),
                            increaseEden(curEden));
            edenReason = "distance";
            return newEden;
        }

        // If no overflowing and promotion is small, or asked to shrink while promoting
        boolean whilePromoting = SerialGCOptions.SerialGCShrinkWhilePromoting.getValue();
        if (!isSurvivorOverflowing && (whilePromoting || promotedBytesEstimate() < 1024)) {
            UnsignedWord delta = UnsignedUtils.min(
                            edenIncrement(curEden).unsignedDivide(ADAPTIVE_SIZE_DECREMENT_SCALE_FACTOR),
                            curEden.unsignedDivide(2));
            double deltaFactor = UnsignedUtils.toDouble(delta) / UnsignedUtils.toDouble(curEden);

            double gcTimeLowerEstimate = trimmedMinorGcTimeSeconds.davg() - trimmedMinorGcTimeSeconds.dsd();
            // Limit GC frequency so that promoted rate is < 1MB/s
            // promotedBytesEstimate() / (gcDistance + gcTimeLowerEstimate) < 1M/s
            // ==> promotedBytesEstimate() / 1M - gcTimeLowerEstimate < gcDistance
            // While promoting on purpose, the promotion rate is not a reason to keep eden large
            double promotionTarget = whilePromoting ? 0 : promotedBytesEstimate() / (1024 * 1024) - gcTimeLowerEstimate;
            double gcDistanceTarget = Math.max(Math.max(
                            minorGcTimeConservativeEstimate() * gcTimeRatio,
                            promotionTarget),
                            minGcDistance);
            double predictedGcDistance = gcDistance * (1 - deltaFactor) - gcDistanceSecondsSeq.dsd();

            if (predictedGcDistance > gcDistanceTarget) {
                edenReason = "footprint";
                return curEden.subtract(delta);
            }
        }

        edenReason = isSurvivorOverflowing || promotedBytesEstimate() >= 1024 ? "kept, promoting" : "kept";
        return curEden;
    }

    private UnsignedWord computeDesiredSurvivorSize(UnsignedWord currentSurvivorSize) {
        UnsignedWord desiredSurvivorSize = UnsignedUtils.fromDouble(survivedBytesEstimate());
        if (desiredSurvivorSize.aboveOrEqual(currentSurvivorSize)) {
            // Increasing survivor
            return UnsignedUtils.min(desiredSurvivorSize, sizes.getMaxSurvivorSize());
        }
        UnsignedWord delta = currentSurvivorSize.subtract(desiredSurvivorSize);
        return currentSurvivorSize.subtract(delta.unsignedDivide(ADAPTIVE_SIZE_DECREMENT_SCALE_FACTOR));
    }

    private UnsignedWord computeOldGenShrinkBytes(UnsignedWord oldGenFreeBytes, UnsignedWord maxShrinkBytes) {
        final double lookaheadSec = 10 * 60; // 10min

        double freeBytes = UnsignedUtils.toDouble(oldGenFreeBytes);
        double promotionRate = promotionRateBytesPerSecEstimate();

        double minFreeBytes = Math.max(
                        UnsignedUtils.toDouble(paddedAveragePromotedInBytes()),
                        promotionRate * lookaheadSec);

        UnsignedWord shrinkBytes = Word.zero();
        if (freeBytes > minFreeBytes) {
            shrinkBytes = UnsignedUtils.fromDouble((freeBytes - minFreeBytes) / 2);
            shrinkBytes = UnsignedUtils.min(shrinkBytes, maxShrinkBytes);
        }
        return shrinkBytes;
    }

    /** Decays the supplemental growth additive. Called on collection count increments. */
    private void decaySupplementalGrowth(long numMinorGcs) {
        if (numMinorGcs >= ADAPTIVE_SIZE_POLICY_READY_THRESHOLD && numMinorGcs % YOUNG_GENERATION_SIZE_SUPPLEMENT_DECAY == 0) {
            youngGenSizeIncrementSupplement >>= 1;
        }
    }

    private UnsignedWord decreaseEdenForMinorPauseTime(UnsignedWord currentEdenSize) {
        UnsignedWord desiredEdenSize = minorPauseYoungEstimator.decrementWillDecrease()
                        ? currentEdenSize.subtract(edenDecrementAlignedDown(currentEdenSize))
                        : currentEdenSize;
        assert desiredEdenSize.belowOrEqual(currentEdenSize);
        return desiredEdenSize;
    }

    private UnsignedWord increaseEden(UnsignedWord currentEdenSize) {
        UnsignedWord delta = edenIncrementWithSupplementAlignedUp(currentEdenSize);
        UnsignedWord desiredEdenSize = currentEdenSize.add(delta);
        assert desiredEdenSize.aboveOrEqual(currentEdenSize);
        return desiredEdenSize;
    }

    private UnsignedWord edenIncrementWithSupplementAlignedUp(UnsignedWord curEden) {
        UnsignedWord result = edenIncrement(curEden, YOUNG_GENERATION_SIZE_INCREMENT + youngGenSizeIncrementSupplement);
        return alignUp(result);
    }

    private UnsignedWord edenDecrementAlignedDown(UnsignedWord curEden) {
        UnsignedWord edenHeapDelta = edenIncrement(curEden).unsignedDivide(ADAPTIVE_SIZE_DECREMENT_SCALE_FACTOR);
        return alignDown(edenHeapDelta);
    }

    private int computeTenuringThreshold(boolean isSurvivorOverflowing, int currentThreshold) {
        if (!youngGenPolicyIsReady) {
            return currentThreshold;
        }
        if (isSurvivorOverflowing) {
            return currentThreshold;
        }
        boolean incrTenuringThreshold = false;
        double majorCost = majorGcTimeSum();
        double minorCost = minorGcTimeSum();
        if (minorCost > majorCost * thresholdTolerancePercent) {
            // nothing; we prefer young-gc over full-gc
        } else if (majorCost > minorCost * thresholdTolerancePercent) {
            // Major times are too long, so we want less promotion.
            incrTenuringThreshold = true;
        }
        int newThreshold = currentThreshold;
        if (incrTenuringThreshold && newThreshold < HeapParameters.getMaxSurvivorSpaces()) {
            newThreshold++;
        }
        return newThreshold;
    }

    /** Updates averages that are always used (even if adaptive sizing is turned off). */
    private void updateAverages(boolean isSurvivorOverflow, double survived, double promoted) {
        if (!isSurvivorOverflow) {
            survivedBytes.add(survived);
        } else {
            // survived is an underestimate
            survivedBytes.add(survived + promoted);
        }
        avgPromoted.sample(promoted);
        promotedBytes.add(promoted);

        double promotionRate = promoted / (gcDistanceSecondsSeq.last() + trimmedMinorGcTimeSeconds.last());
        promotionRateBytesPerSec.add(promotionRate);
    }
}

/** Constants for policy tunables. */
interface AdaptiveCollectionPolicy2Tunables {

    /**
     * Start out with the same sizes for young and old generation. This leads to less frequent minor
     * collections and tenuring at startup especially with {@link #YOUNG_GENERATION_SIZE_SUPPLEMENT}
     * disabled. (The HotSpot NewRatio default is 2, so 1:2 for young:old)
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/gc_globals.hpp#L553-L557") //
    int INITIAL_NEW_RATIO = 1;

    /*
     *
     * The following are -XX options in HotSpot, refer to their descriptions for details. The values
     * are HotSpot defaults unless labeled otherwise.
     *
     * Don't change these values individually without carefully going over their occurrences in
     * HotSpot source code, there are dependencies between them that are not handled in our code.
     *
     */

    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/gc_globals.hpp#L325-L401") // actually:jdk-26+25#L308-L353
    int ADAPTIVE_SIZE_POLICY_READY_THRESHOLD = 5;
    int ADAPTIVE_SIZE_POLICY_WEIGHT = 10;
    int PROMOTED_PADDING = 3;
    int THRESHOLD_TOLERANCE = 10;
    /**
     * Maximum size increment step percentage. We reduce it from HotSpot's default to avoid growing
     * the heap too eagerly and overshooting.
     */
    int YOUNG_GENERATION_SIZE_INCREMENT = 10; // HotSpot default: 20
    /*
     * Supplement to accelerate heap expansion at startup. We do not use it to avoid growing the
     * heap too eagerly and overshooting.
     */
    int YOUNG_GENERATION_SIZE_SUPPLEMENT = 0; // HotSpot default: 80
    int YOUNG_GENERATION_SIZE_SUPPLEMENT_DECAY = 8;
    double MAX_GC_PAUSE_MILLIS = UnsignedUtils.toDouble(UnsignedUtils.MAX_VALUE.subtract(1));
    /**
     * Target for throughput, which is the ratio of mutator wall-clock time to GC wall-clock time.
     * Eden grows until reaching this ratio. HotSpot's default is 99, so, spending 1% of time in GC.
     *
     * With our single-threaded collector, we cannot expect to always scale with the allocations of
     * a multi-threaded mutator by growing spaces, and often end up with long pause times instead.
     * Therefore we set this to 1, i.e., 50%. Beyond that, we use {@link #MIN_GC_DISTANCE_SECOND} to
     * drive eden size, avoiding collecting too frequently and starving the mutator.
     */
    int GC_TIME_RATIO = 1;
    int ADAPTIVE_SIZE_DECREMENT_SCALE_FACTOR = 4;
    /**
     * The tenuring threshold at startup (HotSpot default: 7). The policy intentionally never
     * reduces the tenuring threshold, so this is also its minimum value.
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/gc_globals.hpp#L576-L581") //
    int INITIAL_TENURING_THRESHOLD = 7;

    /*
     * We don't want to limit our freedom to adjust the heap. (Unless set explicitly, these options
     * are set to these values in ParallelArguments::initialize on HotSpot)
     */
    @BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/parallel/parallelArguments.cpp#L57-L68") //
    int MIN_HEAP_FREE_RATIO = 0; // %
    int MAX_HEAP_FREE_RATIO = 100; // %
    /** On HotSpot, this is the behavior if {@link #MIN_HEAP_FREE_RATIO} is not set explicitly. */
    boolean SHRINK_OLD_CAUTIOUSLY = true;

    /*
     *
     * Constants in class AdaptiveSizePolicy.
     *
     */

    /** [0, 1]; closer to 1 means assigning more weight to most recent samples. */
    double SEQ_DEFAULT_ALPHA_VALUE = 0.75;

    /**
     * Minimal distance between two consecutive GC pauses; shorter distance (more frequent gc) can
     * hinder app throughput. Additionally, too frequent gc means objs haven't got time to die yet,
     * so the number of promoted objs will be high. HotSpot default: 100ms.
     *
     * Beyond the minimum throughput via {@link #GC_TIME_RATIO}, we use distance to set eden size so
     * the mutator can make sufficient progress and to limit overhead from frequent safepoints.
     * Enforcing longer distance generally results in higher memory usage, and when it does not lead
     * to a larger share of dying objects, causes longer pauses with little throughput improvement.
     *
     * 20ms seems to strike a good balance for us.
     */
    double MIN_GC_DISTANCE_SECOND = 0.020;

    int NUM_OF_GC_SAMPLE = 32;
}

/*
 * Code in this class has been adapted from HotSpot class {@code AdaptiveSizePolicy}. Names have
 * been kept mostly the same for comparability.
 */
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/adaptiveSizePolicy.hpp") // actually:jdk-26+25
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/adaptiveSizePolicy.cpp") // actually:jdk-26+25
abstract class AdaptiveCollectionPolicy2Base extends AbstractCollectionPolicy implements AdaptiveCollectionPolicy2Tunables {

    // pause and interval times for collections
    final Timer minorTimer = new Timer("minor/between minor");
    final Timer majorTimer = new Timer("major/between major");

    // To measure wall-clock time between two GCs, i.e. mutator running time, and record them.
    final Timer gcDistanceTimer = new Timer("mutator running time");
    final NumberSeq gcDistanceSecondsSeq = new NumberSeq(SEQ_DEFAULT_ALPHA_VALUE);

    // Recording the last NUM_OF_GC_SAMPLE number of minor/major gc durations
    final TruncatedSeq trimmedMinorGcTimeSeconds = new TruncatedSeq(NUM_OF_GC_SAMPLE, SEQ_DEFAULT_ALPHA_VALUE);
    final TruncatedSeq trimmedMajorGcTimeSeconds = new TruncatedSeq(NUM_OF_GC_SAMPLE, SEQ_DEFAULT_ALPHA_VALUE);

    final GCSampleRingBuffer gcSamples = new GCSampleRingBuffer();

    /** The number of bytes promoted to old-gen after a young-gc. */
    final NumberSeq promotedBytes = new NumberSeq(SEQ_DEFAULT_ALPHA_VALUE);

    /** The number of bytes in to-space after a young-gc. */
    final NumberSeq survivedBytes = new NumberSeq(SEQ_DEFAULT_ALPHA_VALUE);

    /** The rate of promotion to old-gen. */
    final NumberSeq promotionRateBytesPerSec = new NumberSeq(SEQ_DEFAULT_ALPHA_VALUE);

    /** The peak of used bytes in old-gen before/after young/full-gc. */
    final NumberSeq peakOldUsedBytesSeq = new NumberSeq(SEQ_DEFAULT_ALPHA_VALUE);

    /**
     * Variable for estimating the major and minor pause times. These variables represent linear
     * least-squares fits of the data: minor pause time vs. young gen size
     */
    final LinearLeastSquareFit minorPauseYoungEstimator = new LinearLeastSquareFit(ADAPTIVE_SIZE_POLICY_WEIGHT);

    /** Allowed difference between major and minor GC times, used to compute tenuring threshold. */
    final double thresholdTolerancePercent = 1.0 + THRESHOLD_TOLERANCE / 100.0;

    /** Goal for maximum GC pause. */
    final double gcPauseGoalSec;

    /** Flag indicating that the adaptive policy is ready to use. */
    boolean youngGenPolicyIsReady = false;

    long minorCount = 0;

    AdaptiveCollectionPolicy2Base(double gcPauseGoalSec) {
        super(INITIAL_NEW_RATIO, INITIAL_TENURING_THRESHOLD);
        this.gcPauseGoalSec = gcPauseGoalSec;
    }

    double minorGcTimeSum() {
        return trimmedMinorGcTimeSeconds.getSum();
    }

    double majorGcTimeSum() {
        return trimmedMajorGcTimeSeconds.getSum();
    }

    void recordGcDuration(long gcStartNanoTime, long gcDurationNanos) {
        gcSamples.recordSample(gcStartNanoTime, gcDurationNanos);
    }

    /** Percent of GC wall-clock time. */
    double gcTimePercent() {
        long totalTime = gcSamples.trimmedWindowDurationNanos();
        long gcTime = gcSamples.durationSumNanos();
        double gcPercent = (double) gcTime / totalTime;
        assert gcPercent <= 1.0;
        assert gcPercent >= 0;
        return gcPercent;
    }

    UnsignedWord edenIncrement(UnsignedWord curEden, int percentChange) {
        return curEden.multiply(percentChange).unsignedDivide(100);
    }

    UnsignedWord edenIncrement(UnsignedWord curEden) {
        return edenIncrement(curEden, YOUNG_GENERATION_SIZE_INCREMENT);
    }

    void recordGcPauseEndInstant() {
        gcDistanceTimer.reset();
        gcDistanceTimer.start();
    }

    void recordGcPauseStartInstant(long beginNanoTime) {
        if (!gcDistanceTimer.wasStartedAtLeastOnce()) {
            long origin = Isolates.isStartTimeAssigned() ? Isolates.getStartTimeNanos() : beginNanoTime;
            gcDistanceTimer.startAt(origin);
        }
        gcDistanceTimer.stopAt(beginNanoTime);
        gcDistanceSecondsSeq.add(TimeUtils.nanosToSecondsDouble(gcDistanceTimer.totalNanos()));
    }

    double minorGcTimeEstimate() {
        return trimmedMinorGcTimeSeconds.davg() + trimmedMinorGcTimeSeconds.dsd();
    }

    double minorGcTimeConservativeEstimate() {
        double davgPlusDsd = trimmedMinorGcTimeSeconds.davg() + trimmedMinorGcTimeSeconds.dsd();
        double avgPlusSd = trimmedMinorGcTimeSeconds.avg() + trimmedMinorGcTimeSeconds.sd();
        return Math.max(davgPlusDsd, avgPlusSd);
    }

    void sampleOldGenUsedBytes(UnsignedWord usedBytes) {
        peakOldUsedBytesSeq.add(UnsignedUtils.toDouble(usedBytes));
    }

    double peakOldGenUsedEstimate() {
        return peakOldUsedBytesSeq.davg() + peakOldUsedBytesSeq.dsd();
    }

    double promotedBytesEstimate() {
        return promotedBytes.davg() + promotedBytes.dsd();
    }

    double promotionRateBytesPerSecEstimate() {
        return promotionRateBytesPerSec.davg() + promotionRateBytesPerSec.dsd();
    }

    /** Conservative estimate to minimize promotion to old-gen. */
    double survivedBytesEstimate() {
        double avgPlusSd = survivedBytes.avg() + survivedBytes.sd();
        double davgPlusDsd = survivedBytes.davg() + survivedBytes.dsd();
        return Math.max(avgPlusSd, davgPlusDsd);
    }

    /** Percent of mutator wall-clock time. */
    double mutatorTimePercent() {
        return 1.0 - gcTimePercent();
    }

    void minorCollectionBegin(long beginNanoTime) {
        minorTimer.reset();
        minorTimer.startAt(beginNanoTime);
        recordGcPauseStartInstant(beginNanoTime);
    }

    void minorCollectionEnd(UnsignedWord edenCapacityBytes) {
        minorTimer.stop();

        recordGcDuration(minorTimer.lastStartedNanoTime(), minorTimer.totalNanos());

        double minorPauseInSeconds = TimeUtils.nanosToSecondsDouble(minorTimer.totalNanos());
        trimmedMinorGcTimeSeconds.add(minorPauseInSeconds);

        if (!youngGenPolicyIsReady) {
            /*
             * NOTE that the original code uses GCId::current(), which is incremented for both major
             * and minor collections, contrary to what the following comment says.
             */
            // The policy does not have enough data until at least some
            // young collections have been done.
            youngGenPolicyIsReady = (minorCount >= ADAPTIVE_SIZE_POLICY_READY_THRESHOLD);
        }

        double edenSizeInMbytes = UnsignedUtils.toDouble(edenCapacityBytes) / (1024 * 1024);
        double minorPauseInMs = minorPauseInSeconds * 1000;
        minorPauseYoungEstimator.update(edenSizeInMbytes, minorPauseInMs);
    }
}

/**
 * A ring buffer with fixed size to record the most recent samples of GC duration (minor and major)
 * so that we can calculate mutator-wall-clock-time percentage for the given window.
 *
 * We use nanoseconds in longs to avoid issues from floating-point conversion.
 */
@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25-ga/src/hotspot/share/gc/shared/adaptiveSizePolicy.hpp") // actually:jdk-26+25
final class GCSampleRingBuffer {
    private final long[] startInstantsNanos = new long[NUM_OF_GC_SAMPLE];
    private final long[] durationsNanos = new long[NUM_OF_GC_SAMPLE];
    private long durationSumNanos = 0L;
    private int sampleIndex = 0;
    private int numOfSamples = 0;

    long durationSumNanos() {
        return durationSumNanos;
    }

    /** Records a GC duration into the ring buffer. */
    void recordSample(long gcStartNanoTime, long gcDurationNanos) {
        if (numOfSamples < NUM_OF_GC_SAMPLE) {
            numOfSamples++;
        } else {
            assert numOfSamples == NUM_OF_GC_SAMPLE;
            durationSumNanos -= durationsNanos[sampleIndex];
        }
        startInstantsNanos[sampleIndex] = gcStartNanoTime;
        durationsNanos[sampleIndex] = gcDurationNanos;
        durationSumNanos += gcDurationNanos;

        sampleIndex = (sampleIndex + 1) % NUM_OF_GC_SAMPLE;
    }

    /** Returns window length, i.e. time from oldest to now. */
    long trimmedWindowDurationNanos() {
        long currentTimeNanos = System.nanoTime();
        long oldestGcStartInstantNanos;
        if (numOfSamples < NUM_OF_GC_SAMPLE) {
            oldestGcStartInstantNanos = startInstantsNanos[0];
        } else {
            oldestGcStartInstantNanos = startInstantsNanos[sampleIndex];
        }
        return currentTimeNanos - oldestGcStartInstantNanos;
    }
}
