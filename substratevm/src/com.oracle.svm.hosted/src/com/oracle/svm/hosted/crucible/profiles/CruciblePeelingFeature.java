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

import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.HostedOptionValues;

import jdk.graal.compiler.loop.phases.LoopPeelingPhase;
import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling;
import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling.LoopPeelingFactors;
import jdk.graal.compiler.phases.common.CanonicalizerPhase;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;

/**
 * Puts {@link CruciblePeelingPolicies} in place of the loop peeling policy of both tiers when any
 * of its options is given, with or without a profile. The gate in {@link CrucibleOptions} leaves
 * the tiers with the policy native images had before 25.6; this adds the simulation's choices on
 * top of it, or hands it the hot loops.
 */
@AutomaticallyRegisteredFeature
public final class CruciblePeelingFeature implements InternalFeature {

    static boolean enabled() {
        return !"classic".equals(CrucibleOptions.CruciblePeeling.getValue()) || CrucibleOptions.CruciblePeelingHotFrequency.getValue() > 0 ||
                        !CrucibleOptions.CruciblePeelingTrace.getValue().isEmpty() || !CrucibleOptions.CruciblePeelingSkip.getValue().isEmpty();
    }

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return enabled();
    }

    @Override
    public void registerGraalPhases(Providers providers, Suites suites, boolean hosted, boolean fallback) {
        if (!hosted || fallback) {
            return;
        }
        String peeling = CrucibleOptions.CruciblePeeling.getValue();
        if (!"classic".equals(peeling) && !"union".equals(peeling) && !"profiled".equals(peeling)) {
            throw new IllegalArgumentException("-H:CruciblePeeling must be classic, union or profiled, not " + peeling);
        }
        String hot = CrucibleOptions.CruciblePeelingHotPolicy.getValue();
        if (!"simulation".equals(hot) && !"none".equals(hot)) {
            throw new IllegalArgumentException("-H:CruciblePeelingHotPolicy must be simulation or none, not " + hot);
        }
        String[] skip = CrucibleOptions.CruciblePeelingSkip.getValue().isEmpty() ? new String[0] : CrucibleOptions.CruciblePeelingSkip.getValue().split(",");
        var highTier = suites.getHighTier().findPhase(LoopPeelingPhase.class);
        if (highTier != null) {
            highTier.set(new LoopPeelingPhase(policies(SimulationBasedLoopPeeling.getHighTierPeelingFactors(HostedOptionValues.singleton().get()), skip, "high"), CanonicalizerPhase.create()));
        }
        /* The mid tier peels once more, with its own factors. */
        var midTier = suites.getMidTier().findPhase(LoopPeelingPhase.class);
        if (midTier != null) {
            midTier.set(new LoopPeelingPhase(policies(SimulationBasedLoopPeeling.getMidTierPeelingFactors(HostedOptionValues.singleton().get()), skip, "mid"), CanonicalizerPhase.create()));
        }
    }

    private static CruciblePeelingPolicies policies(LoopPeelingFactors factors, String[] skip, String tier) {
        String peeling = CrucibleOptions.CruciblePeeling.getValue();
        return new CruciblePeelingPolicies(factors, !"classic".equals(peeling), "profiled".equals(peeling), CrucibleOptions.CruciblePeelingMinFrequency.getValue(),
                        CrucibleOptions.CruciblePeelingTrace.getValue(), skip, tier, CrucibleOptions.CruciblePeelingHotFrequency.getValue(),
                        "none".equals(CrucibleOptions.CruciblePeelingHotPolicy.getValue()));
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        System.out.println("Crucible: loop peeling: " + CruciblePeelingPolicies.CLASSIC.get() + " loops on the old policy, " + CruciblePeelingPolicies.SIMULATION.get() +
                        " more by simulation, " + CruciblePeelingPolicies.HELD_BACK.get() + " held back by the profile, " + CruciblePeelingPolicies.HOT_DECLINED.get() +
                        " hot loops left unpeeled.");
    }
}
