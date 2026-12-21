/*
 * Copyright (c) 2026, CrucibleVM contributors. All rights reserved.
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
package com.oracle.svm.hosted.crucible.profiles;

import java.util.concurrent.atomic.AtomicLong;

import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling;
import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling.LoopPeelingFactors;
import jdk.graal.compiler.nodes.ProfileData.ProfileSource;
import jdk.graal.compiler.nodes.cfg.ControlFlowGraph;
import jdk.graal.compiler.nodes.loop.DefaultLoopPolicies;
import jdk.graal.compiler.nodes.loop.Loop;
import jdk.graal.compiler.nodes.spi.CoreProviders;

/**
 * Peels a loop when the policy native images had before 25.6 says so, and besides when peeling by
 * simulation, new in 25.6, finds something to fold in the first iteration; the simulation's choices
 * can be limited to loops the profile has seen often enough. Peeling by simulation instead of the
 * old policy costs the fourteen Renaissance benchmarks 1.5% with a profile (scrabble 10%,
 * philosophers 8%) and 0.8% without, for 10% on BenchPGO, and its own thresholds do not move the
 * losses: they are what the simulation declines, not what it peels.
 */
public final class CruciblePeelingPolicies extends DefaultLoopPolicies {
    /** Loops peeled on the old policy's word. */
    public static final AtomicLong CLASSIC = new AtomicLong();
    /** Loops the old policy declined and the simulation peeled. */
    public static final AtomicLong SIMULATION = new AtomicLong();
    /** Loops the simulation would have peeled but the profile had not seen often enough. */
    public static final AtomicLong HELD_BACK = new AtomicLong();
    /** Hot loops the old policy would have peeled and the simulation declined. */
    public static final AtomicLong HOT_DECLINED = new AtomicLong();

    private final LoopPeelingFactors factors;
    private final boolean simulate;
    private final boolean profiledOnly;
    private final double minimumFrequency;
    private final String trace;
    private final String[] skip;
    private final String tier;
    private final double hotFrequency;
    private final boolean hotUnpeeled;

    /**
     * @param simulate whether the simulation's choices count besides the old policy's
     * @param trace print every loop the two policies disagree on in a method whose name contains
     *            this, "*" for all, "" for none
     * @param skip method name substrings whose loops are not peeled at all
     * @param hotFrequency from this header frequency on the simulation alone decides, 0 for never
     * @param hotUnpeeled whether a loop that hot is not peeled at all instead
     */
    public CruciblePeelingPolicies(LoopPeelingFactors factors, boolean simulate, boolean profiledOnly, double minimumFrequency, String trace, String[] skip, String tier,
                    double hotFrequency, boolean hotUnpeeled) {
        this.factors = factors;
        this.tier = tier;
        this.hotFrequency = hotFrequency;
        this.hotUnpeeled = hotUnpeeled;
        this.simulate = simulate;
        this.profiledOnly = profiledOnly;
        this.minimumFrequency = minimumFrequency;
        this.trace = trace;
        this.skip = skip;
    }

    @Override
    public boolean shouldPeel(Loop loop, ControlFlowGraph cfg, CoreProviders providers, int peelingIteration) {
        String method = skip.length > 0 || !trace.isEmpty() ? loop.loopBegin().graph().method().format("%H.%n") : null;
        for (String name : skip) {
            if (method.contains(name)) {
                return false;
            }
        }
        boolean classic = super.shouldPeel(loop, cfg, providers, peelingIteration);
        boolean simulation = SimulationBasedLoopPeeling.shouldPeel(factors, loop, cfg, providers, peelingIteration);
        if (classic != simulation && ("*".equals(trace) || !trace.isEmpty() && method.contains(trace))) {
            System.out.printf("Crucible: peeling %s %s loop@%d old=%s sim=%s counted=%s size=%d freq=%.1f iteration=%d%n", tier, method, loop.loopBegin().getId(), classic ? "yes" : "no",
                            simulation ? "yes" : "no", loop.detectCounted() ? "yes" : "no", loop.size(), loop.getCFGLoop().getHeader().getRelativeFrequency(), peelingIteration);
        }
        if (hotFrequency > 0 && loop.getCFGLoop().getHeader().getRelativeFrequency() >= hotFrequency) {
            /*
             * The first iteration of a loop run this often is not worth a copy of the body; the
             * old policy peels nearly every loop (BenchPGO's hot loop: 10% slower), the simulation
             * only one with something to fold.
             */
            boolean peel = simulation && !hotUnpeeled;
            if (classic && !peel) {
                HOT_DECLINED.incrementAndGet();
            }
            if (peel) {
                SIMULATION.incrementAndGet();
            }
            return peel;
        }
        if (classic) {
            CLASSIC.incrementAndGet();
            return true;
        }
        if (!simulate || !simulation) {
            return false;
        }
        if (profiledOnly && (!ProfileSource.isTrusted(loop.localFrequencySource()) || loop.getCFGLoop().getHeader().getRelativeFrequency() < minimumFrequency)) {
            HELD_BACK.incrementAndGet();
            return false;
        }
        SIMULATION.incrementAndGet();
        return true;
    }
}
