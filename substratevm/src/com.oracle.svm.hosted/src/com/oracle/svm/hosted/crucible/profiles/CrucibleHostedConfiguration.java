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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.collections.EconomicMap;
import org.graalvm.collections.EconomicSet;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.core.graal.meta.RuntimeConfiguration;
import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.hosted.FeatureHandler;
import com.oracle.svm.hosted.HostedConfiguration;
import com.oracle.svm.hosted.NativeImageGenerator;
import com.oracle.svm.hosted.code.CompileQueue;
import com.oracle.svm.hosted.crucible.instrument.CrucibleProbePolicy;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedType;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.pgo.profiles.PGOProfilesLookup;

import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.loop.phases.AggressivePartialUnrollPhase;
import jdk.graal.compiler.loop.phases.LoopPeelingPhase;
import jdk.graal.compiler.loop.phases.LoopUnswitchingPhase;
import jdk.graal.compiler.loop.phases.SimpleLoopPartialUnrollPhase;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.options.OptionsParser;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.vector.phases.LoopVectorizationPhase;

/**
 * Gives the methods the run spent its time in the inliner settings of the highest optimization
 * level, whatever level the image is built at.
 * <p>
 * Below {@code -O3} the compile queue narrows the inliner's search, turns off its escape
 * analysis, and takes partial unrolling and loop vectorization out of the suites, for every
 * method alike, to keep build time and image size down. That is a fair trade
 * over thirteen thousand methods. It is a poor one for the hundred the program lives in, and a
 * profile says which those are.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public final class CrucibleHostedConfiguration extends HostedConfiguration {

    /** Methods compiled with the full inliner settings at an optimization level that reduces them. */
    public static final AtomicLong HOT_METHODS_AT_FULL_SETTINGS = new AtomicLong();
    /** Cold methods compiled with the loop optimizations that copy code taken out. */
    public static final AtomicLong COLD_METHODS_WITHOUT_LOOP_OPTIMIZATIONS = new AtomicLong();
    /**
     * Cold methods compiled with the settings of {@code -Os}. A set, because a method's options are
     * asked for more than once.
     */
    public static final Set<HostedMethod> COLD_METHODS_FOR_SIZE = ConcurrentHashMap.newKeySet();
    /** Warm methods compiled with the settings of {@code -H:CrucibleWarmMethodOptions}. */
    public static final Set<HostedMethod> WARM_METHODS = ConcurrentHashMap.newKeySet();

    @Override
    public CompileQueue createCompileQueue(DebugContext debug, FeatureHandler featureHandler, HostedUniverse hostedUniverse, RuntimeConfiguration runtimeConfiguration, boolean deoptimizeAll) {
        /* A recording build puts its probes in as each graph leaves parsing. */
        List<CompileQueue.Policy> policies = CrucibleOptions.CrucibleInstrument.getValue() && CrucibleOptions.CrucibleRecordWithProbes.getValue()
                        ? List.of(new CrucibleProbePolicy(hostedUniverse))
                        : Collections.emptyList();
        CrucibleProfilesLookup library = CrucibleStaticProfileFeature.adoptedLibraryProfile();
        if (library != null || CrucibleStaticProfileFeature.isEnabled() || CrucibleStaticProfileFeature.throwPathsEnabled()) {
            /*
             * Without a recording, each graph gets what there is as it leaves parsing: first what was
             * recorded for the library's branches in other programs, then, for the branches that
             * leaves unknown, the sides that go straight to a throw, then what the model predicts.
             */
            List<CompileQueue.Policy> withoutRecording = new ArrayList<>();
            if (library != null) {
                withoutRecording.add(new CrucibleAdoptedProfilePolicy(hostedUniverse, library));
            }
            if (CrucibleStaticProfileFeature.throwPathsEnabled()) {
                withoutRecording.add(new CrucibleThrowPathPolicy(hostedUniverse));
            }
            if (CrucibleStaticProfileFeature.isEnabled()) {
                withoutRecording.add(new CrucibleStaticProfilePolicy(hostedUniverse));
            }
            policies = withoutRecording;
        }
        return new CompileQueue(debug, featureHandler, hostedUniverse, runtimeConfiguration, deoptimizeAll, policies) {
            private volatile Suites fullSuites;

            /**
             * Below the highest level the regular suites come without partial unrolling and loop
             * vectorization. A hot method is compiled with the suites that still have them.
             */
            private volatile Suites coldSuites;

            @Override
            protected Suites createSuitesForRegularCompile(StructuredGraph graph, Suites originalSuites) {
                if (!(graph.method() instanceof HostedMethod method)) {
                    return originalSuites;
                }
                if (CrucibleOptions.CrucibleColdCodeSize.getValue() && CruciblePolicyFactory.isCold(method)) {
                    COLD_METHODS_WITHOUT_LOOP_OPTIMIZATIONS.incrementAndGet();
                    return coldSuites(originalSuites);
                }
                if (SubstrateOptions.isMaximumOptimizationLevel() || !isHot(method)) {
                    return originalSuites;
                }
                Suites suites = fullSuites;
                if (suites == null) {
                    synchronized (this) {
                        suites = fullSuites;
                        if (suites == null) {
                            suites = NativeImageGenerator.createSuites(featureHandler, runtimeConfig, true);
                            fullSuites = suites;
                        }
                    }
                }
                return suites;
            }

            /**
             * Loop optimizations trade size for speed, and in a method the run never reached there
             * is no speed to be had: peeling, unswitching, unrolling and vectorization all copy the
             * loop they work on.
             */
            private Suites coldSuites(Suites originalSuites) {
                Suites suites = coldSuites;
                if (suites == null) {
                    synchronized (this) {
                        suites = coldSuites;
                        if (suites == null) {
                            suites = originalSuites.copy();
                            suites.getHighTier().removeSubTypePhases(LoopPeelingPhase.class);
                            suites.getHighTier().removeSubTypePhases(LoopUnswitchingPhase.class);
                            suites.getHighTier().removeSubTypePhases(CrucibleLoopRangeSplitPhase.class);
                            suites.getMidTier().removeSubTypePhases(CrucibleLoopRangeSplitPhase.class);
                            suites.getHighTier().removeSubTypePhases(AggressivePartialUnrollPhase.class);
                            suites.getMidTier().removeSubTypePhases(SimpleLoopPartialUnrollPhase.class);
                            suites.getMidTier().removeSubTypePhases(LoopVectorizationPhase.class);
                            coldSuites = suites;
                        }
                    }
                }
                return suites;
            }

            @Override
            protected OptionValues getCustomizedOptions(HostedMethod method, DebugContext methodDebug) {
                if (CrucibleOptions.CrucibleColdOptimizeForSize.getValue() && CrucibleOptions.CrucibleColdCodeSize.getValue() && CruciblePolicyFactory.isCold(method)) {
                    COLD_METHODS_FOR_SIZE.add(method);
                    return new OptionValues(super.getCustomizedOptions(method, methodDebug), coldMethodOptions());
                }
                if (!isHot(method)) {
                    OptionValues regular = super.getCustomizedOptions(method, methodDebug);
                    EconomicMap<OptionKey<?>, Object> warm = warmMethodOptions();
                    if (!warm.isEmpty() && CruciblePolicyFactory.isWarm(method)) {
                        WARM_METHODS.add(method);
                        return new OptionValues(regular, warm);
                    }
                    return regular;
                }
                OptionValues options = methodDebug.getOptions();
                if (omitPriorityInliningTuning()) {
                    options = super.getCustomizedOptions(method, methodDebug);
                } else {
                    HOT_METHODS_AT_FULL_SETTINGS.incrementAndGet();
                }
                EconomicMap<OptionKey<?>, Object> extra = hotMethodOptions();
                return extra.isEmpty() ? options : new OptionValues(options, extra);
            }
        };
    }

    private static volatile EconomicMap<OptionKey<?>, Object> coldMethodOptions;

    /**
     * The settings of {@code -Os}, for one method at a time: code size reduction, no code
     * alignment, no loop optimizations or vectorization, no partial escape analysis, and no
     * priority inlining. In a method the run never reached there is no speed to lose.
     */
    private static EconomicMap<OptionKey<?>, Object> coldMethodOptions() {
        EconomicMap<OptionKey<?>, Object> options = coldMethodOptions;
        if (options == null) {
            options = OptionValues.newOptionMap();
            SubstrateOptions.configureOptimizeForCodeSize(options, true, true, true);
            coldMethodOptions = options;
        }
        return options;
    }

    private static volatile EconomicMap<OptionKey<?>, Object> hotMethodOptions;

    /**
     * The priority inliner's limits as Oracle GraalVM's builder sets them for a compilation unit
     * its samples show hot ({@code native-image --expert-options-all}): a larger budget, no
     * penalties for size, and a lower bar for a call's share of the benefit.
     */
    private static final String HOT_INLINING_BUDGET = "BaseTargetSpending=300:CutoffCodeSizePenaltyCoefficient=0:CompilerNodePenaltyCoefficient=0:" +
                    "LargeChildrenCountPenaltyCoefficient=0:SmallRootIrPenaltyCoefficient=0:RelativeBenefitInliningCoefficient=0.0002:" +
                    "TypicalGraphSize=4320:TypicalGraphSizeInvokeBonus=20:ExpansionInertiaBaseValue=550:MaxPolymorphicDispatches=3:" +
                    "MinPolymorphicDispatchProbability=0.09";

    /**
     * Compiler options given on top of everything else to the methods the run spent its time in,
     * from {@code -H:CrucibleHotMethodOptions=Name=value:Name=value}. Many of the compiler's limits
     * are read as each method is compiled, so they can be different for the few methods where a
     * larger budget pays. This is how a setting is tried before it is made a default.
     */
    private static EconomicMap<OptionKey<?>, Object> hotMethodOptions() {
        EconomicMap<OptionKey<?>, Object> parsed = hotMethodOptions;
        if (parsed == null) {
            parsed = OptionValues.newOptionMap();
            String spec = CrucibleOptions.CrucibleHotMethodOptions.getValue();
            boolean hotBudget = CrucibleOptions.CrucibleHotInliningBudget.hasBeenSet() ? CrucibleOptions.CrucibleHotInliningBudget.getValue()
                            : CrucibleProfileFeature.profileHasSamples();
            if (hotBudget) {
                /* First, so that a value given in CrucibleHotMethodOptions as well wins over this one. */
                spec = spec.isEmpty() ? HOT_INLINING_BUDGET : HOT_INLINING_BUDGET + ":" + spec;
            }
            if (!spec.isEmpty()) {
                EconomicMap<String, String> settings = EconomicMap.create();
                for (String setting : spec.split(":")) {
                    OptionsParser.parseOptionSettingTo(setting.trim(), settings);
                }
                OptionsParser.parseOptions(settings, parsed, OptionsParser.getOptionsLoader());
            }
            hotMethodOptions = parsed;
        }
        return parsed;
    }

    private static volatile EconomicMap<OptionKey<?>, Object> warmMethodOptions;

    /** The settings of {@code -H:CrucibleWarmMethodOptions=Name=value:Name=value}, parsed once. */
    private static EconomicMap<OptionKey<?>, Object> warmMethodOptions() {
        EconomicMap<OptionKey<?>, Object> parsed = warmMethodOptions;
        if (parsed == null) {
            parsed = OptionValues.newOptionMap();
            String spec = CrucibleOptions.CrucibleWarmMethodOptions.getValue();
            if (!spec.isEmpty()) {
                EconomicMap<String, String> settings = EconomicMap.create();
                for (String setting : spec.split(":")) {
                    OptionsParser.parseOptionSettingTo(setting.trim(), settings);
                }
                OptionsParser.parseOptions(settings, parsed, OptionsParser.getOptionsLoader());
            }
            warmMethodOptions = parsed;
        }
        return parsed;
    }

    /** Types the recording saw in use and never locked, which are left without a monitor slot. */
    public static final AtomicLong MONITOR_SLOTS_LEFT_OUT = new AtomicLong();
    public static final AtomicLong MONITOR_SLOTS_KEPT = new AtomicLong();

    /**
     * The analysis finds close to every instantiated type possibly locked, so close to every object
     * carries a monitor slot, and few objects are ever locked. An object without the slot is still
     * locked correctly, through the monitor table, only slowly: with no slots at all a program that
     * locks all the time ran three times as long, and the ones that hardly lock 1 to 4% faster.
     * <p>
     * With a recording that says which types the run locked, a type keeps its slot if the run
     * locked an object of it, or if the run never used the type at all, so that what the workload
     * did not reach is no slower than it was. It loses the slot if the run used it and never locked
     * it. {@code -H:-CrucibleAnalysisMonitorSlots} leaves the slot out of every type that does not
     * have to have one, whatever the recording says.
     */
    @Override
    protected void processedSynchronizedTypes(BigBang bb, HostedUniverse hUniverse, EconomicSet<AnalysisType> immutableTypes) {
        if (!CrucibleOptions.CrucibleAnalysisMonitorSlots.getValue()) {
            return;
        }
        if (!CrucibleOptions.CrucibleProfiledMonitorSlots.getValue() || !(PGOProfilesLookup.singletonOrNull() instanceof CrucibleProfilesLookup profiles) || !profiles.knowsLockedTypes()) {
            super.processedSynchronizedTypes(bb, hUniverse, immutableTypes);
            return;
        }
        for (AnalysisType type : bb.getAllSynchronizedTypes()) {
            if (profiles.wasLocked(type.getName()) || !wasUsed(hUniverse.lookup(type), profiles)) {
                MONITOR_SLOTS_KEPT.incrementAndGet();
                maybeSetMonitorField(hUniverse, immutableTypes, type);
            } else {
                MONITOR_SLOTS_LEFT_OUT.incrementAndGet();
            }
        }
    }

    /** Whether the run executed any code the type declares, a constructor included. */
    private static boolean wasUsed(HostedType type, CrucibleProfilesLookup profiles) {
        for (HostedMethod method : type.getAllDeclaredMethods()) {
            if (profiles.ranAnywhere(method)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHot(HostedMethod method) {
        if (CrucibleContextClonePhase.contextOf(method) != null) {
            /* A copy made for a caller exists because the run spent its time there. */
            return true;
        }
        return PGOProfilesLookup.singletonOrNull() instanceof CrucibleProfilesLookup profiles && profiles.workShare(method) >= CrucibleOptions.CrucibleHotRootShare.getValue();
    }
}
