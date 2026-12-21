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

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.core.crucible.CrucibleProfile;
import com.oracle.svm.core.crucible.CrucibleProfileParser;
import com.oracle.svm.core.crucible.CrucibleProfileRuntime;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.shared.option.HostedOptionValues;
import com.oracle.svm.shared.util.ClassUtil;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.core.graal.GraalConfiguration;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.HostedConfiguration;
import com.oracle.svm.hosted.cai.PrefixTree;
import com.oracle.svm.hosted.code.CodeSectionLayouter;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.graal.pointsto.infrastructure.UniverseMetaAccess;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.hosted.pgo.profiles.PGOProfilesLookup;
import com.oracle.svm.hosted.phases.priorityinline.SubstratePriorityInliningPhase;

import jdk.graal.compiler.duplication.phases.simulation.DuplicationPhase;
import jdk.graal.compiler.loop.phases.LoopPeelingPhase;
import jdk.graal.compiler.loop.phases.LoopUnswitchingPhase;
import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling;
import jdk.graal.compiler.phases.common.IterativeConditionalEliminationPhase;
import jdk.graal.compiler.nodes.loop.DefaultLoopPolicies;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.phases.common.CanonicalizerPhase;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;

/**
 * Applies a profile recorded by an instrumented image. Registering {@link CrucibleProfilesLookup}
 * as the {@link PGOProfilesLookup} singleton is the whole of pass 2: upstream already consumes that
 * singleton from {@code SubstratePriorityInliningPhase} and {@code PGOApplyProfilesPhase}.
 */
@AutomaticallyRegisteredFeature
public final class CrucibleProfileFeature implements InternalFeature {

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return !CrucibleOptions.CrucibleProfile.getValue().isEmpty();
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (CrucibleOptions.CrucibleInstrument.getValue()) {
            throw UserError.abort("-H:+CrucibleInstrument and -H:CrucibleProfile are mutually exclusive: an image either records a profile or consumes one.");
        }
        Path path = Path.of(CrucibleOptions.CrucibleProfile.getValue());
        if (!Files.isReadable(path)) {
            throw UserError.abort("Cannot read the profile given by -H:CrucibleProfile: %s", path);
        }
        CrucibleProfile profile;
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            profile = CrucibleProfileParser.parse(reader);
        } catch (IOException e) {
            throw UserError.abort("Failed to read the profile %s: %s", path, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw UserError.abort("Malformed profile %s: %s", path, e.getMessage());
        }
        String recordedBase = profile.producer().graalBase();
        if (!CrucibleProfileRuntime.GRAAL_BASE.equals(recordedBase)) {
            /* A drifted profile still applies; the positions it misses are reported as misses. */
            LogUtils.warning("Profile " + path + " was recorded against " + recordedBase + ", this toolchain is " + CrucibleProfileRuntime.GRAAL_BASE + ".");
        }
        parsedProfile = profile;
        ImageSingletons.add(PGOProfilesLookup.class, new CrucibleProfilesLookup(profile));
        /*
         * Must win the race with NativeImageGenerator.setDefaultConfiguration, which runs after
         * afterRegistration and keeps whichever hosted configuration was registered first.
         */
        if (!SubstrateOptions.isMaximumOptimizationLevel() && !CrucibleOptions.CrucibleHotMethodsAtFullSettings.getValue()) {
            /*
             * Most of what a profile is worth comes through optimizations the lower levels hold
             * back: measured on the samples, a quarter to a third of the gain at -O3.
             */
            System.out.println("Crucible: building below -O3 with -H:-CrucibleHotMethodsAtFullSettings. A profile then pays a quarter to a third of what it does at -O3.");
        }
        if (!SubstrateOptions.useEconomyCompilerConfig()) {
            GraalConfiguration.setHostedInstanceIfEmpty(new CrucibleGraalConfiguration());
            if (CrucibleOptions.CrucibleHotMethodsAtFullSettings.getValue()) {
                /* Registered here for the same reason: the first hosted configuration wins. */
                HostedConfiguration.setInstanceIfEmpty(new CrucibleHostedConfiguration());
            }
        }
    }

    /**
     * With a profile, the inliner runs its interprocedural escape analysis every round and forces
     * it up to four times where inlining would otherwise stop, instead of every third round and
     * twice. The profile makes the inliner expand deeper, and a callee it then leaves out as over
     * budget can hide an allocation that is dead in the caller: in PMD, Saxon's error reporter
     * builds a 24 KB logger that the next statement replaces, once per XPath evaluation, and the
     * profiled image collected 142 times against the unprofiled image's 66 until the analysis saw
     * it, which took it 3.3 s on eight processors against 5.0 (Oracle GraalVM's profiled image
     * 4.5). The fourteen Renaissance benchmarks with a profile run in 0.989 of the time over two
     * sessions, scrabble and scala-kmeans 12% faster, akka-uct 2 to 8%, finagle-chirper 4 to 6%
     * slower and fj-kmeans 2%; Quarkus and Spring are level; images are 1 to 2% smaller and build
     * in the same time. Without a profile the same settings cost the services 1 to 2% of their
     * throughput and a seventh more build time, so they stay the tree's defaults there. Called
     * where the option values are still being built, because the inliner reads these two options
     * from the global hosted values, not from the per-method options a compilation is given.
     */
    public static void escapeAnalysisEveryRound(EconomicMap<OptionKey<?>, Object> values) {
        if (!(values.get(CrucibleOptions.CrucibleProfile) instanceof String profile) || profile.isEmpty()) {
            return;
        }
        if (!values.containsKey(SubstratePriorityInliningPhase.Options.IPEAFrequency)) {
            SubstratePriorityInliningPhase.Options.IPEAFrequency.update(values, 1);
        }
        if (!values.containsKey(SubstratePriorityInliningPhase.Options.IPEAMaxForce)) {
            SubstratePriorityInliningPhase.Options.IPEAMaxForce.update(values, 4);
        }
    }

    /**
     * Every hosted suite this feature was offered, not just the last: if compilation uses a
     * different instance from the one phases are registered on, that shows up here as more than
     * one suite, or as an inliner present in one and absent in another.
     */
    private final List<Suites> hostedSuites = new CopyOnWriteArrayList<>();

    /*
     * Reachable statically because the inlining provider is handed a function, not an object: the
     * configuration is built before the profile has anywhere to live, and the function is not
     * called until compilation.
     */
    private static volatile CrucibleProfile parsedProfile;
    /** The calling-context tree, built on first use once the hosted universe exists. */
    private static volatile CrucibleCallTree callTree;

    /** Whether the profile applied has sampled stacks, which some settings default to on for. */
    static boolean profileHasSamples() {
        CrucibleProfile profile = parsedProfile;
        return profile != null && !profile.samples().isEmpty();
    }

    static CrucibleCallTree callTree(HostedUniverse universe) {
        if (callTree == null && universe == null) {
            return null;
        }
        cursorFor(universe, null);
        return callTree;
    }

    static PrefixTree.Cursor cursorFor(HostedUniverse universe, HostedMethod compilationRoot) {
        CrucibleCallTree tree = callTree;
        if (tree == null) {
            synchronized (CrucibleProfileFeature.class) {
                tree = callTree;
                if (tree == null && parsedProfile != null) {
                    tree = new CrucibleCallTree(parsedProfile, universe);
                    callTree = tree;
                    System.out.println(tree.summary());
                }
            }
        }
        return tree == null || compilationRoot == null ? null : tree.cursorFor(compilationRoot);
    }

    private boolean fitReported;
    private CrucibleCodeSectionLayouter layouter;

    /**
     * Whether to guard biased calls, which depends on the optimization level unless asked for.
     * <p>
     * Measured on the dispatch-heavy sample: +3.8% at {@code -O2} and -2.5% at {@code -O3}, where
     * the compiler already resolves the call well enough that the guard is only overhead. An
     * explicit setting always wins, so the level is a default and not a restriction.
     */
    private static boolean typeGuardEnabled() {
        if (CrucibleOptions.CrucibleTypeGuard.hasBeenSet(HostedOptionValues.singleton().get())) {
            return CrucibleOptions.CrucibleTypeGuard.getValue();
        }
        return !SubstrateOptions.isMaximumOptimizationLevel();
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        /*
         * Registered before CodeLayoutOptimizationFeature.beforeCompilation, which only installs
         * the community edition's alphabetical layouter when nothing has claimed the slot.
         */
        if (CrucibleOptions.CrucibleCodeLayout.getValue() && PGOProfilesLookup.singletonOrNull() instanceof CrucibleProfilesLookup lookup) {
            layouter = new CrucibleCodeSectionLayouter(lookup, CrucibleOptions.CrucibleCodeLayoutByStartup.getValue());
            ImageSingletons.add(CodeSectionLayouter.class, layouter);
        }
    }

    @Override
    public void registerGraalPhases(Providers providers, Suites suites, boolean hosted, boolean fallback) {
        if (!hosted || fallback) {
            return;
        }
        PGOProfilesLookup lookup = PGOProfilesLookup.singletonOrNull();
        if (lookup == null || !(providers.getMetaAccess() instanceof UniverseMetaAccess metaAccess) || !(metaAccess.getUniverse() instanceof HostedUniverse universe)) {
            return;
        }
        if (lookup instanceof CrucibleProfilesLookup crucible) {
            crucible.indexTypes(universe);
            if (!fitReported) {
                fitReported = true;
                CrucibleProfilesLookup.Fit fit = crucible.fitReport(universe);
                if (fit.stale()) {
                    LogUtils.warning(fit.report());
                } else {
                    System.out.println("Crucible: " + fit.report());
                }
            }
        }
        if (typeGuardEnabled()) {
            /*
             * Prepended before the apply phase below, so it ends up after it: probabilities first,
             * then the guard, and the inliner afterwards turns the resulting direct call into an
             * inlined body.
             */
            suites.getHighTier().prependPhase(new CrucibleTypeGuardPhase(universe, lookup,
                            CrucibleOptions.CrucibleDevirtualizeMinimumBias.getValue(), CrucibleOptions.CrucibleDevirtualizeMaxTargets.getValue()));
        }
        /* Before inlining, so that a root method sees its own recorded probabilities. */
        suites.getHighTier().prependPhase(new CrucibleApplyProfilesPhase(universe, lookup));
        if (CrucibleOptions.CrucibleDevirtualize.getValue()) {
            /* After lowering, which is where an indirect call target node exists to rewrite. */
            suites.getHighTier().appendPhase(new CrucibleDevirtualizationPhase(universe, lookup,
                            CrucibleOptions.CrucibleDevirtualizeMinimumBias.getValue(), CrucibleOptions.CrucibleDevirtualizeMaxTargets.getValue()));
        }
        if (CrucibleOptions.CrucibleContextClones.getValue()) {
            /* After inlining: a call that was inlined already has its caller's view. */
            var inliner = suites.getHighTier().findPhase(SubstratePriorityInliningPhase.class);
            if (inliner != null) {
                inliner.add(new CrucibleContextClonePhase(universe));
            }
        }
        if (CrucibleOptions.CrucibleSinkAfterDuplication.getValue()) {
            var duplication = suites.getHighTier().findPhase(DuplicationPhase.class);
            if (duplication != null) {
                duplication.add(new CrucibleSinkPhase());
            }
        }
        if (CrucibleOptions.CrucibleLoopRangeSplit.getValue()) {
            /*
             * After unswitching, which has by then moved out the checks that do not depend on the
             * induction variable and left this phase the ones that do.
             */
            var unswitching = suites.getHighTier().findPhase(LoopUnswitchingPhase.class);
            if (unswitching != null) {
                unswitching.add(new CrucibleLoopRangeSplitPhase(false));
            }
            /*
             * And again once array accesses have been lowered and their bounds checks are tests
             * this phase can see, after the conditional elimination that removes the ones a
             * first split already made redundant.
             */
            var elimination = suites.getMidTier().findPhase(IterativeConditionalEliminationPhase.class);
            if (elimination != null && CrucibleOptions.CrucibleLoopRangeSplitAfterLowering.getValue()) {
                if (CrucibleOptions.CrucibleLoopRangeSplitUnswitchFirst.getValue()) {
                    elimination.add(new LoopUnswitchingPhase(new DefaultLoopPolicies(), CanonicalizerPhase.create()));
                }
                elimination.add(new CrucibleLoopRangeSplitPhase(true));
            }
        }
        String peeling = CrucibleOptions.CruciblePeeling.getValue();
        if (!"classic".equals(peeling) && !"union".equals(peeling) && !"profiled".equals(peeling)) {
            throw new IllegalArgumentException("-H:CruciblePeeling must be classic, union or profiled, not " + peeling);
        }
        String peelingTrace = CrucibleOptions.CruciblePeelingTrace.getValue();
        String[] peelingSkip = CrucibleOptions.CruciblePeelingSkip.getValue().isEmpty() ? new String[0] : CrucibleOptions.CruciblePeelingSkip.getValue().split(",");
        double peelingHot = CrucibleOptions.CruciblePeelingHotFrequency.getValue();
        if (!"classic".equals(peeling) || !peelingTrace.isEmpty() || peelingSkip.length > 0 || peelingHot > 0) {
            /* The gate in CrucibleOptions left the tier with the old policy; this adds the simulation's choices on top of it. */
            var loopPeeling = suites.getHighTier().findPhase(LoopPeelingPhase.class);
            if (loopPeeling != null) {
                var policies = new CruciblePeelingPolicies(SimulationBasedLoopPeeling.getHighTierPeelingFactors(HostedOptionValues.singleton().get()), !"classic".equals(peeling),
                                "profiled".equals(peeling), CrucibleOptions.CruciblePeelingMinFrequency.getValue(), peelingTrace, peelingSkip, "high", peelingHot);
                loopPeeling.set(new LoopPeelingPhase(policies, CanonicalizerPhase.create()));
            }
            /* The mid tier peels once more, with its own factors. */
            var midPeeling = suites.getMidTier().findPhase(LoopPeelingPhase.class);
            if (midPeeling != null) {
                var policies = new CruciblePeelingPolicies(SimulationBasedLoopPeeling.getMidTierPeelingFactors(HostedOptionValues.singleton().get()), !"classic".equals(peeling),
                                "profiled".equals(peeling), CrucibleOptions.CruciblePeelingMinFrequency.getValue(), peelingTrace, peelingSkip, "mid", peelingHot);
                midPeeling.set(new LoopPeelingPhase(policies, CanonicalizerPhase.create()));
            }
        }
        hostedSuites.add(suites);
    }

    /**
     * Built before the first method is compiled, because which methods are cold depends on the
     * samples, and every compilation has to see the same answer.
     */
    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        callTree(((FeatureImpl.BeforeCompilationAccessImpl) access).getUniverse());
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        CrucibleBranchFeatures.close();
        PGOProfilesLookup lookup = PGOProfilesLookup.singletonOrNull();
        if (lookup instanceof CrucibleProfilesLookup crucible) {
            System.out.println(crucible.applicationSummary());
            if (CrucibleHostedConfiguration.COLD_METHODS_WITHOUT_LOOP_OPTIMIZATIONS.get() > 0) {
                System.out.println("Crucible: " + CrucibleHostedConfiguration.COLD_METHODS_WITHOUT_LOOP_OPTIMIZATIONS.get() + " cold methods compiled without the loop optimizations that copy code.");
            }
            if (!CrucibleHostedConfiguration.COLD_METHODS_FOR_SIZE.isEmpty()) {
                System.out.println("Crucible: " + CrucibleHostedConfiguration.COLD_METHODS_FOR_SIZE.size() + " cold methods compiled with the settings of -Os.");
            }
            if (CrucibleHostedConfiguration.HOT_METHODS_AT_FULL_SETTINGS.get() > 0) {
                System.out.println("Crucible: " + CrucibleHostedConfiguration.HOT_METHODS_AT_FULL_SETTINGS.get() + " hot methods compiled with the inliner settings of -O3.");
            }
            System.out.println("Crucible: calling contexts -- " + CrucibleCallTree.CONTEXT_HITS.get() + " of " + CrucibleCallTree.CONTEXT_LOOKUPS.get() +
                            " inlining paths found in the tree; " + CrucibleCallTree.TARGET_HITS.get() + " of " + CrucibleCallTree.TARGET_LOOKUPS.get() +
                            " calls had their targets in context, " + CrucibleCallTree.TARGET_HITS_SINGLE.get() + " of them a single target.");
            if (CrucibleCallTree.TARGET_COUNTED_FALLBACK.get() > 0) {
                System.out.println("Crucible: " + CrucibleCallTree.TARGET_COUNTED_FALLBACK.get() + " calls in copies answered from the counted receivers along their path.");
            }
            if (CrucibleSinkPhase.VALUES_SUNK.get() > 0) {
                System.out.println("Crucible: " + CrucibleSinkPhase.VALUES_SUNK.get() + " values moved onto the blocks that use them after duplication, " +
                                CrucibleSinkPhase.NODES_COPIED.get() + " nodes copied.");
            }
            System.out.println("Crucible: loop range split considered " + CrucibleLoopRangeSplitPhase.LOOPS_CONSIDERED.get() + " hot counted loops, split " +
                            CrucibleLoopRangeSplitPhase.LOOPS_SPLIT.get() + ", folded " + CrucibleLoopRangeSplitPhase.CHECKS_FOLDED.get() + " checks.");
            if (!"classic".equals(CrucibleOptions.CruciblePeeling.getValue()) || CrucibleOptions.CruciblePeelingHotFrequency.getValue() > 0) {
                System.out.println("Crucible: loop peeling: " + CruciblePeelingPolicies.CLASSIC.get() + " loops on the old policy, " + CruciblePeelingPolicies.SIMULATION.get() +
                                " more by simulation, " + CruciblePeelingPolicies.HELD_BACK.get() + " held back by the profile, " + CruciblePeelingPolicies.HOT_DECLINED.get() +
                                " hot loops left unpeeled.");
            }
            if (CrucibleOptions.CrucibleProfileDiagnostics.getValue()) {
                System.out.println("Crucible: hot counted loops passed over: " + new java.util.TreeMap<>(CrucibleLoopRangeSplitPhase.REJECTED));
                CrucibleLoopRangeSplitPhase.SPLITS.forEach(split -> System.out.println("Crucible: split " + split));
                CrucibleContextClonePhase.copyPaths().forEach(path -> System.out.println("Crucible: copy for " + path));
            }
            if (layouter != null) {
                System.out.println(layouter.summary());
            }
            System.out.println("Crucible: " + CruciblePolicyFactory.HOT_INLINES_ALLOWED.get() + " inlines allowed on profile evidence that the static budget refused, " +
                            CruciblePolicyFactory.HOT_ROOT_INLINES.get() + " more for being in a method the run spent its time in.");
            if (CrucibleHostedConfiguration.MONITOR_SLOTS_LEFT_OUT.get() > 0) {
                System.out.println("Crucible: " + CrucibleHostedConfiguration.MONITOR_SLOTS_LEFT_OUT.get() + " types the run used and never locked are without a monitor slot; " +
                                CrucibleHostedConfiguration.MONITOR_SLOTS_KEPT.get() + " keep it.");
            }
            if (CruciblePolicyFactory.FRESH_ARGUMENT_CALLS.get() > 0) {
                System.out.println("Crucible: " + CruciblePolicyFactory.FRESH_ARGUMENT_CALLS.get() + " call benefits counted more for an argument allocated for the call.");
            }
            if (CruciblePolicyFactory.FRESH_RESULT_CALLS.get() > 0) {
                System.out.println("Crucible: " + CruciblePolicyFactory.FRESH_RESULT_CALLS.get() + " call benefits counted more for a callee that returns an object it allocates.");
            }
            System.out.println("Crucible: cold-method inlining -- " + CruciblePolicyFactory.COLD_INLINES_SUPPRESSED.get() + " decisions changed, " +
                            CruciblePolicyFactory.COLD_EXPANSIONS_REFUSED.get() + " callees never looked into, " +
                            CruciblePolicyFactory.COLD_INLINES_ALREADY_DECLINED.get() + " the inliner declined anyway.");
            System.out.println("Crucible: type guard saw " + CrucibleTypeGuardPhase.SITES_SEEN.get() + " indirect sites, " +
                            CrucibleTypeGuardPhase.SITES_PROFILED.get() + " profiled, " + CrucibleTypeGuardPhase.SITES_GUARDED.get() + " guarded before inlining, " +
                            CrucibleTypeGuardPhase.TARGETS_NOT_REACHABLE.get() + " targets skipped as unreachable.");
            System.out.println("Crucible: " + CrucibleDevirtualizationPhase.SITES_SEEN.get() + " indirect call sites, " +
                            CrucibleDevirtualizationPhase.SITES_UNSUPPORTED.get() + " not guardable, " +
                            CrucibleDevirtualizationPhase.SITES_PROFILED.get() + " with a receiver profile, " +
                            CrucibleDevirtualizationPhase.SITES_DEVIRTUALIZED.get() + " devirtualised.");
            if (CrucibleContextClonePhase.copies() > 0 || CrucibleContextClonePhase.CALLS_IN_CONTEXT.get() > 0) {
                System.out.println("Crucible: " + CrucibleContextClonePhase.CALLS_SEEN.get() + " direct calls left after inlining, " + CrucibleContextClonePhase.CALLS_IN_CONTEXT.get() +
                                " on a sampled path, " + CrucibleContextClonePhase.SAME_AS_ORIGINAL.get() + " hot but no different there, " +
                                CrucibleContextClonePhase.CALLS_REDIRECTED.get() + " pointed at one of " + CrucibleContextClonePhase.copies() +
                                " copies compiled for their caller.");
            }
            System.out.println("Crucible: " + CrucibleApplyProfilesPhase.INDIRECT_TARGETS.get() + " indirect call targets after applying, " +
                            CrucibleApplyProfilesPhase.DYNAMIC_TYPE_PROFILES.get() + " carrying a dynamic type profile (what makes the inliner build an inline cache).");
            System.out.println("Crucible: " + CrucibleApplyProfilesPhase.GRAPHS.get() + " graphs seen by the apply phase, " +
                            CrucibleApplyProfilesPhase.MARKED.get() + " given a global profile, " +
                            CrucibleApplyProfilesPhase.MARKED_HOT.get() + " marked hot.");
            if (CrucibleOptions.CrucibleProfileDiagnostics.getValue()) {
                System.out.println(crucible.diagnostics());
            }
            if (!CrucibleOptions.CrucibleProfileTrace.getValue().isEmpty()) {
                System.out.println(crucible.tracedLookups());
            }
            if (CrucibleOptions.CrucibleProfileDiagnostics.getValue()) {
                System.out.println("Crucible: Optimize=" + com.oracle.svm.core.SubstrateOptions.Optimize.getValue() +
                                " AOTPriorityInline=" + com.oracle.svm.core.SubstrateOptions.AOTPriorityInline.getValue());
                System.out.println("Crucible: " + hostedSuites.size() + " hosted suite(s) offered to features");
                int index = 0;
                for (Suites suite : hostedSuites) {
                    StringBuilder order = new StringBuilder("Crucible: suite #" + index++ + " (identity " +
                                    Integer.toHexString(System.identityHashCode(suite)) + ", high tier " +
                                    Integer.toHexString(System.identityHashCode(suite.getHighTier())) + "):");
                    suite.getHighTier().getPhases().forEach(phase -> order.append("\n  ").append(ClassUtil.getUnqualifiedName(phase.getClass())));
                    System.out.println(order);
                }
            }
        }
    }
}
