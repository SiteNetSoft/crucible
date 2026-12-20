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

    private final LoopPeelingFactors factors;
    private final boolean profiledOnly;
    private final double minimumFrequency;

    public CruciblePeelingPolicies(LoopPeelingFactors factors, boolean profiledOnly, double minimumFrequency) {
        this.factors = factors;
        this.profiledOnly = profiledOnly;
        this.minimumFrequency = minimumFrequency;
    }

    @Override
    public boolean shouldPeel(Loop loop, ControlFlowGraph cfg, CoreProviders providers, int peelingIteration) {
        if (super.shouldPeel(loop, cfg, providers, peelingIteration)) {
            CLASSIC.incrementAndGet();
            return true;
        }
        if (!SimulationBasedLoopPeeling.shouldPeel(factors, loop, cfg, providers, peelingIteration)) {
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
