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
package com.oracle.svm.core.crucible;

import java.util.List;

import org.graalvm.collections.EconomicMap;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.shared.option.HostedOptionKey;

import jdk.graal.compiler.core.common.GraalOptions;
import jdk.graal.compiler.core.phases.MidTier;
import jdk.graal.compiler.duplication.phases.DeDuplicationPhase;
import jdk.graal.compiler.loop.phases.SimulationBasedLoopPeeling;
import jdk.graal.compiler.nodes.cfg.ControlFlowGraph;
import jdk.graal.compiler.nodes.loop.DefaultLoopPolicies;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionType;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.common.priorityinline.PriorityInliningPhase;

/** Build-time and run-time options of the CrucibleVM profiling pipeline. */
public final class CrucibleOptions {

    @Option(help = "Instrument the image to collect an execution profile that is written at exit.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleInstrument = new HostedOptionKey<>(false) {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, Boolean oldValue, Boolean newValue) {
            if (newValue) {
                /* Profile keys are derived from node source positions, so they must be tracked. */
                GraalOptions.TrackNodeSourcePosition.update(values, true);
            }
        }
    };

    @Option(help = "Path of the profile written by an instrumented image at exit.", type = OptionType.User)//
    public static final RuntimeOptionKey<String> CrucibleProfileOutput = new RuntimeOptionKey<>("crucible-profile.json");

    @Option(help = "Seconds between periodic profile writes in an instrumented image; 0 writes only at exit. " +
                    "A profile is otherwise lost entirely if the process is killed rather than shut down.", type = OptionType.User)//
    public static final RuntimeOptionKey<Integer> CrucibleProfileDumpInterval = new RuntimeOptionKey<>(0);

    @Option(help = "Path of a CrucibleVM profile to apply while building this image. The image is built at -O3 unless an optimization level is asked for.", type = OptionType.User)//
    public static final HostedOptionKey<String> CrucibleProfile = new HostedOptionKey<>("") {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, String oldValue, String newValue) {
            if (newValue != null && !newValue.isEmpty()) {
                /* Profiles are keyed by node source position, so they must be tracked to apply. */
                GraalOptions.TrackNodeSourcePosition.update(values, true);
                /*
                 * The inliner applies the profile of each calling context to the callee graph it
                 * expands, and caches that graph for every other context unless the cache is off,
                 * which the inliner asserts when it applies profiles while expanding. Given
                 * explicitly, the option is left as given, for measuring the cache's effect.
                 */
                if (!values.containsKey(PriorityInliningPhase.Options.UseGraphCache)) {
                    PriorityInliningPhase.Options.UseGraphCache.update(values, false);
                }
                /*
                 * Control flow duplication gives a value computed on a rarely taken path more than
                 * one use, and the schedule then computes it above the branch. With a profile, such
                 * a path can be inlined and fully unrolled first: BranchBench runs 21 times slower.
                 * The sinking pass moves such values back onto the paths that use them.
                 */
                if (!values.containsKey(CrucibleSinkAfterDuplication)) {
                    CrucibleSinkAfterDuplication.update(values, true);
                }
            }
        }
    };

    /**
     * Builds at -O3 when no optimization level is given. With a profile, much of what it is worth is
     * lost below -O3. Without one, the default level keeps a slower inliner (the expansion inertia
     * 800/40 against 550/14) that costs the fourteen Renaissance benchmarks 2.5% and future-genetic
     * 10% against the -O3 image, and what it holds back besides buys nothing: the default level with
     * the -O3 inertia is slower than -O3 and 5% larger, on Quarkus and Spring as on the benchmarks.
     * The -O3 image is 8% larger than the default level's and builds 25% longer; -O2 is still a
     * choice. Whether a level was given cannot be read from the option values, where the builder puts
     * the default before it parses anything, so it is read from the arguments, in either spelling and
     * from wherever they came.
     */
    public static void raiseLevel(EconomicMap<OptionKey<?>, Object> values, List<String> arguments) {
        if (values.get(CrucibleProfile) instanceof String profile && !profile.isEmpty()) {
            alignLoopHeadersAlike(values);
            invertLoopsWithSeveralBackEdges(values);
            copySharedExpressionsOntoRarePaths(values);
        } else {
            trackPositionsForLibraryProfile(values);
        }
        leaveOutNewLoopTransformations(values);
        /*
         * Off unless asked for: upstream's de-duplication (new in 25.5) runs a canonicalization that
         * crashes on a phi with no value for one of its merge's ends, which the phase itself expects
         * and skips (Commons Compress without a profile, TarArchiveOutputStream.stripTo7Bits, with the
         * library's branch probabilities). It is a code-size optimization; -H:+OptDeDuplication turns it on.
         */
        if (!values.containsKey(DeDuplicationPhase.Options.OptDeDuplication)) {
            DeDuplicationPhase.Options.OptDeDuplication.update(values, false);
        }
        String option = "-H:" + SubstrateOptions.Optimize.getName();
        /* Since 25.6 the driver passes its own default when no level was given; that is not a choice. */
        String driverDefault = option + "@driver=";
        for (String argument : arguments) {
            if ((argument.startsWith(option + "=") || argument.startsWith(option + "@")) && !argument.startsWith(driverDefault)) {
                return;
            }
        }
        SubstrateOptions.Optimize.update(values, SubstrateOptions.OptimizationLevel.O3.getOptionSwitch());
    }

    /**
     * Leaves out two loop transformations new to native images in 25.6: loop peeling by simulation
     * and strip mining. Without a profile they made the fourteen Renaissance benchmarks 2.4% slower
     * than with both off (scala-kmeans and scala-doku 6%, five others 3-4%, none more than 1%
     * faster); with one, 1.6% in two sessions (scrabble 11%, akka-uct and fj-kmeans 5%, reactors
     * 4% faster with them), ArrayBench 12%, the Quarkus quickstart 2% and PetClinic's front page
     * 6%. Images are about 3% larger without them. Each option given is left as given.
     */
    private static void leaveOutNewLoopTransformations(EconomicMap<OptionKey<?>, Object> values) {
        for (OptionKey<Boolean> key : List.of(SimulationBasedLoopPeeling.Options.SimulationBasedLoopPeeling, MidTier.Options.StripMineCountedLoops, MidTier.Options.StripMineNonCountedLoops)) {
            if (!values.containsKey(key)) {
                key.update(values, false);
            }
        }
    }

    /**
     * With a profile, aligns every loop header to 32 bytes, as upstream aligns only a header the
     * block before it does not fall into; the others get 16. On processors with the Intel
     * jump-conditional-code erratum the assembler pads any fused compare-and-branch that would cross
     * a 32-byte line, so where a loop's body lands decides whether its hot path carries padding:
     * BenchPGO's loop, entered by fall-through from its peeled first iteration, ran two nops an
     * iteration and 10% slower than Oracle's, and at 32 runs 3% faster than it. The fourteen
     * Renaissance benchmarks, the Quarkus quickstart and PetClinic are level, with the same peak
     * memory and images of the same size. Without a profile the same alignment is a lottery the
     * other way: BenchPGO 4% faster, but BranchBench 2% and PetClinic's front page 1.5-3% slower,
     * from two builds each, and images up to 0.4% larger; so 16 stays. Given explicitly, the option
     * is left as given.
     */
    private static void alignLoopHeadersAlike(EconomicMap<OptionKey<?>, Object> values) {
        if (!values.containsKey(GraalOptions.LoopHeaderAlignment)) {
            GraalOptions.LoopHeaderAlignment.update(values, GraalOptions.IsolatedLoopHeaderAlignment.getValue(new OptionValues(values)));
        }
    }

    /**
     * With a profile, lets loop inversion take a loop with several back edges too, which upstream's
     * policy refuses. Inversion moves a loop's test to its end, so that each iteration runs one jump
     * instead of two; a loop whose body ends in an if-else, as the hot loops of BenchPGO and
     * BranchBench do, has two back edges and was left as it was, where Oracle's binary inverts it.
     * With it BenchPGO runs 5% faster, BranchBench and JsonBench 1-2%, ArrayBench and GameOfLife
     * the same, and the fourteen Renaissance benchmarks are 0.9% faster together (scrabble 2%,
     * scala-stm-bench7 1.5%, none slower beyond its noise), with images of the same size on twelve
     * and within 0.1% on the two others. Without a profile it is not measured, so the policy stays.
     * Given explicitly, the option is left as given.
     */
    private static void invertLoopsWithSeveralBackEdges(EconomicMap<OptionKey<?>, Object> values) {
        if (!values.containsKey(DefaultLoopPolicies.Options.InvertMultiEndLoops)) {
            DefaultLoopPolicies.Options.InvertMultiEndLoops.update(values, true);
        }
    }

    /**
     * With a profile, marks every block that runs at least a tenth as often as the compilation's
     * hottest as frequent, so that the scheduler copies a shared expression out of it onto its rare
     * paths even at a small loss ({@code FrequentBlockSplitLoss}, left at its default). A value
     * computed once in a hot loop and used on several rare paths out of it is live across the whole
     * loop; when a rare path needs its register, the allocator stores the value at its definition,
     * in the loop, every iteration. Copied onto the rare paths it is no longer live across them.
     * BranchBench's loop stored three such values an iteration and runs 9% faster without them
     * (912 million stores become 12 million); ArrayBench, BenchPGO, GameOfLife and JsonBench are
     * level, as are the Quarkus quickstart and PetClinic, and the fourteen Renaissance benchmarks
     * are 0.5% faster together with none slower beyond its noise. The samples' images are the same
     * size, the services' and three of the fourteen 64 KB larger. The copies cost only where they
     * land on a hot path or let the value sink down the loop, which the scheduler's rule refuses.
     * Without a profile the frequencies are estimates and it is not measured, so no block is
     * marked. Given explicitly, the option is left as given.
     */
    private static void copySharedExpressionsOntoRarePaths(EconomicMap<OptionKey<?>, Object> values) {
        if (!values.containsKey(ControlFlowGraph.CFGOptions.FrequentBlockFraction)) {
            ControlFlowGraph.CFGOptions.FrequentBlockFraction.update(values, 0.1D);
        }
    }

    /**
     * The library's profile is keyed by node source position, and an option's own hook turns their
     * tracking on only when the option is given. This does it where the library's profile is used
     * because that is the default, for a build that has no profile of its own and makes none.
     */
    private static void trackPositionsForLibraryProfile(EconomicMap<OptionKey<?>, Object> values) {
        boolean library = values.containsKey(CrucibleLibraryProfile) ? Boolean.TRUE.equals(values.get(CrucibleLibraryProfile)) : CrucibleLibraryProfile.getDefaultValue();
        boolean records = Boolean.TRUE.equals(values.get(CrucibleInstrument));
        if (library && !records && !values.containsKey(GraalOptions.TrackNodeSourcePosition)) {
            GraalOptions.TrackNodeSourcePosition.update(values, true);
        }
    }

    @Option(help = "Print sample context keys that failed to match when applying a CrucibleVM profile.", type = OptionType.Debug)//
    public static final HostedOptionKey<Boolean> CrucibleProfileDiagnostics = new HostedOptionKey<>(false);

    @Option(help = "Report every profile lookup whose context contains this substring, hit or miss.", type = OptionType.Debug)//
    public static final HostedOptionKey<String> CrucibleProfileTrace = new HostedOptionKey<>("");

    @Option(help = "Tell the compiler which methods the profile saw running often. This is the only thing that lets upstream " +
                    "apply receiver-type profiles, and therefore devirtualise. Off by default: devirtualisation without inlining " +
                    "measured as a regression, and nothing else consults the flag.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleMarkHotCallers = new HostedOptionKey<>(false);

    @Option(help = "Share of recorded calls a method needs before it counts as a hot caller.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleHotCallerRatio = new HostedOptionKey<>(0.001);

    @Option(help = "Rewrite an indirect call into a type-guarded direct call when the profile shows a dominant receiver. " +
                    "Off by default: measured as a regression, because the resulting direct call cannot be inlined afterwards " +
                    "and a guard costs more than a well-predicted indirect call saves.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleDevirtualize = new HostedOptionKey<>(false);

    @Option(help = "Share of calls one receiver type must account for before its call site is devirtualised.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleDevirtualizeMinimumBias = new HostedOptionKey<>(0.7);

    @Option(help = "Most guarded targets to emit at a single devirtualised call site.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleDevirtualizeMaxTargets = new HostedOptionKey<>(2);

    @Option(help = "Turn a strongly biased virtual call into a type-guarded direct call before inlining. " +
                    "Left unset it follows the optimization level: on at -O2 and below, off at -O3, where the compiler " +
                    "already handles the dispatch and the guard measured as a 2.5% regression.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleTypeGuard = new HostedOptionKey<>(true);

    @Option(help = "Smallest share of the calls at a site that a receiver type needs for the inliner to test for it and inline its method.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleMinimumReceiverShare = new HostedOptionKey<>(0.01);

    @Option(help = "How many times lower the inliner's threshold is inside the methods the run spent its time in. 1 leaves it alone.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleHotRootInlineBoost = new HostedOptionKey<>(1.0);

    @Option(help = "Share of the recorded work a method needs for the inliner to spend more on it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleHotRootShare = new HostedOptionKey<>(0.01);

    @Option(help = "Share of the sampled time a method and what it calls need for its calls to be resolved context by context.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleHotContextShare = new HostedOptionKey<>(0.01);

    @Option(help = "A method entered at most this often, doing next to none of the recorded work, and under too few of the sampled stacks to have its calls resolved context by context, is compiled as cold.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleColdMaximumCalls = new HostedOptionKey<>(30);

    @Option(help = "In the runtime itself, which starts threads and takes locks as often as the program asks, a method entered more often than this is not cold.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleColdMaximumCallsInRuntime = new HostedOptionKey<>(3);

    @Option(help = "Call the statically linked zlib directly from java.util.zip's Inflater, Deflater, CRC32 and Adler32 on the arrays' memory, instead of through JNI, " +
                    "which enters and leaves the isolate and pins the arrays on every call; a stream read or written a byte at a time pays that per byte.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleDirectZlib = new HostedOptionKey<>(true);

    @Option(help = "Share of the recorded work below which a method entered only a few times counts as cold.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleColdMaximumWorkShare = new HostedOptionKey<>(0.00001);

    @Option(help = "Largest callee, in bytes of bytecode, that a cold method still inlines; 0 inlines only what must be.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleColdInlineMaximumBytecodes = new HostedOptionKey<>(0);

    @Option(help = "In a method the recording never ran, an exception that is built and thrown on the spot is built and thrown by one shared factory method per constructor instead: " +
                    "the allocation, the constructor and the throw leave the method for a single call, as in Oracle GraalVM's images.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleColdThrowFactories = new HostedOptionKey<>(true);

    @Option(help = "A call site the recording reached fewer times than this share of all its calls (the method's entries times the site's frequency in it) " +
                    "inlines only callees up to -H:CrucibleLukewarmInlineMaximumBytecodes: a wrapper entered a few thousand times keeps a call to the worker " +
                    "it shares with the rest of the program. 0 inlines at every site by the budget alone.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleLukewarmSiteShare = new HostedOptionKey<>(0.00001);

    @Option(help = "Largest callee, in bytes of bytecode, that a call site below -H:CrucibleLukewarmSiteShare still inlines.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleLukewarmInlineMaximumBytecodes = new HostedOptionKey<>(30);
    @Option(help = "A call site that accounts for at least this share of its callee's recorded calls inlines the callee whatever the site's own count: " +
                    "a method entered thirty-six times that calls the loop over the whole data set is where that loop belongs, with its closure known. " +
                    "0 asks only -H:CrucibleLukewarmSiteShare.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleLukewarmCalleeShare = new HostedOptionKey<>(0.01);

    @Option(help = "Print every inline refused at a call site the recording seldom reached: the method, the callee and the counts.", type = OptionType.Debug)//
    public static final HostedOptionKey<Boolean> CrucibleLukewarmTrace = new HostedOptionKey<>(false);

    @Option(help = "Below -O3, compile the methods the run spent its time in with the inliner settings of -O3.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleHotMethodsAtFullSettings = new HostedOptionKey<>(true);

    @Option(help = "In a recording image, bump branch counters inline rather than through a call.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleInlineCounters = new HostedOptionKey<>(true);

    @Option(help = "In a recording image, also note the order in which methods were first entered, for -H:+CrucibleCodeLayoutByStartup. Costs a call at every method entry.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleRecordStartupOrder = new HostedOptionKey<>(false);

    @Option(help = "Compile a method again for a caller the sampled stacks show it spending time under, so that what it calls can be resolved " +
                    "for that caller alone. Needs a profile with sampled stacks.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleContextClones = new HostedOptionKey<>(true);

    @Option(help = "Least share of the samples a method must account for under one caller to be compiled again for it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleContextCloneMinimumShare = new HostedOptionKey<>(0.01);

    @Option(help = "Most copies made of methods for their callers.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleContextCloneLimit = new HostedOptionKey<>(200);

    @Option(help = "How much sooner the inliner looks into a call the sampled stacks saw time spent under, in units of its own priorities. " +
                    "Needs a profile with sampled stacks.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleHotBonusWhileExpanding = new HostedOptionKey<>(0);

    @Option(help = "How many times over the benefit of inlining a call counts when the sampled stacks saw all of the time at that call spent under it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleHotBonusWhileInlining = new HostedOptionKey<>(0);

    @Option(help = "Fewest samples under a call for the sampled stacks to be believed about where it goes, in place of the counted receivers.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleMinimumSamplesAtCall = new HostedOptionKey<>(32);

    @Option(help = "In a copy made for one caller, answer a call the sampled stacks say too little about from the counted receivers along the same path, " +
                    "in place of the receivers counted over every path.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleSampledCountedFallback = new HostedOptionKey<>(true);

    @Option(help = "Tell the inliner where a call goes from the sampled stacks in methods compiled for everyone, and not only in copies made for one caller. " +
                    "Samples count time, so a receiver that is called often and returns quickly can be missing from them; outside a copy the counted receivers are complete.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleSampledTargetsOutsideCopies = new HostedOptionKey<>(false);
    @Option(help = "In a recording image, count a receiver type inline when it is the one the site saw last, and call the runtime only for a new one.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleInlineReceiverCounts = new HostedOptionKey<>(true);

    @Option(help = "In a recording image, mark what is to be counted in each method before inlining, so that every copy of a method counts, " +
                    "including the ones the compiler could simplify because of where they were inlined.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleRecordWithProbes = new HostedOptionKey<>(true);

    @Option(help = "In a recording image, count branches in uninterruptible code as well, which is where the garbage collector is. Needs the inline counters.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleRecordUninterruptible = new HostedOptionKey<>(true);

    @Option(help = "Count what instanceof tests the same way, in every copy of a method. The counts are fuller and recording was slower for it " +
                    "on the one benchmark measured, with no gain in the image built from them.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleRecordTestsWithProbes = new HostedOptionKey<>(false);

    @Option(help = "In a recording image, count branches the same way, in every copy of a method. A branch the compiler can decide " +
                    "where the method was inlined is otherwise not counted there, and the profile of that calling context has one side of it only.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleRecordBranchesWithProbes = new HostedOptionKey<>(true);

    @Option(help = "In a recording image, leave a call with several possible receivers a call, so that the receivers can be counted at it. " +
                    "Turned off, the image inlines as an optimized one does and records contexts more like the ones that will be looked up, at the price of those counts.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleRecordKeepsCallsVirtual = new HostedOptionKey<>(true);

    @Option(help = "Fewest observations a recorded calling context needs before its record is used in place of the call site's own.", type = OptionType.Expert)//
    public static final HostedOptionKey<Long> CrucibleContextMinimumCount = new HostedOptionKey<>(1000L);

    @Option(help = "Least share of a call site's observations a recorded calling context needs before its record is used in place of the site's own.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleContextMinimumShare = new HostedOptionKey<>(0.001);

    @Option(help = "Give the methods the run spent its time in, and the copies made of methods for one caller, the priority inliner's larger budget " +
                    "that Oracle GraalVM's builder gives a hot compilation unit. Pays with sampled stacks and copies; without copies it can cost. " +
                    "On by default when the profile has sampled stacks.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleHotInliningBudget = new HostedOptionKey<>(false);

    @Option(help = "How many times a call counts for more in the inliner's eyes when one of its arguments is an object allocated for it, " +
                    "which escape analysis can remove once the callee is inlined. 1 leaves the inliner as it is.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleFreshArgumentBenefit = new HostedOptionKey<>(1.0);

    @Option(help = "How many times a call counts for more in the inliner's eyes when every value its callee returns is an object the callee allocates, " +
                    "which escape analysis can remove once the callee is inlined. 1 leaves the inliner as it is.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleFreshResultBenefit = new HostedOptionKey<>(1.0);

    @Option(help = "Under -H:CrucibleFreshResultBenefit, count a callee for more when any value it returns is an object it allocates, " +
                    "and look sooner into small callees that return an object.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleFreshResultAnyReturn = new HostedOptionKey<>(false);

    @Option(help = "Count a call for more under -H:CrucibleFreshArgumentBenefit only when the object allocated for it is a lambda.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleFreshArgumentLambdasOnly = new HostedOptionKey<>(false);

    @Option(help = "Compiler options for the methods the run spent its time in only, as Name=value:Name=value. For trying a setting out.", type = OptionType.Debug)//
    public static final HostedOptionKey<String> CrucibleHotMethodOptions = new HostedOptionKey<>("");

    @Option(help = "Share of the recorded work that the warm methods add up to at most: the methods that ran but did the least, " +
                    "neither cold nor hot, compiled with -H:CrucibleWarmMethodOptions; 0 leaves every such method at the full settings.", type = OptionType.User)//
    public static final HostedOptionKey<Double> CrucibleWarmMaximumWorkShare = new HostedOptionKey<>(0.01);

    @Option(help = "Compiler options for warm methods only, as Name=value:Name=value. The default gives them the community edition's inlining budget " +
                    "of 450 graph nodes, where every other method of a profiled image gets 3250.", type = OptionType.User)//
    public static final HostedOptionKey<String> CrucibleWarmMethodOptions = new HostedOptionKey<>("TypicalGraphSize=450");

    @Option(help = "Split the iteration range of a hot counted loop so that its middle part runs without the checks " +
                    "the profile saw almost never fail.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleLoopRangeSplit = new HostedOptionKey<>(true);

    @Option(help = "After control flow duplication, copy arithmetic that only rarely run blocks use into each of them, where duplication " +
                    "left it scheduled above the branches. On with a profile unless set; only with -H:+OptDuplication.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleSinkAfterDuplication = new HostedOptionKey<>(false);

    @Option(help = "How lopsided a check inside a loop has to be before the loop's range is split around it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleLoopRangeSplitMinimumBias = new HostedOptionKey<>(0.99);

    @Option(help = "How many lopsided checks a loop needs before splitting its range is worth three copies of it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleLoopRangeSplitMinimumChecks = new HostedOptionKey<>(1);

    @Option(help = "How many iterations per entry the profile has to show before a loop's range is split.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleLoopRangeSplitMinimumFrequency = new HostedOptionKey<>(64.0);

    @Option(help = "Split loop ranges a second time after lowering, around the bounds checks of array accesses.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleLoopRangeSplitAfterLowering = new HostedOptionKey<>(true);

    @Option(help = "Unswitch loops once more after lowering, before splitting their ranges. Lowering is what creates the null check " +
                    "on an array, and until that is moved out of the loop the array's length cannot be read ahead of it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleLoopRangeSplitUnswitchFirst = new HostedOptionKey<>(false);

    @Option(help = "Split the range of loops that can also be left some other way than by running out, by an exception for one.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleLoopRangeSplitManyExits = new HostedOptionKey<>(true);

    @Option(help = "Largest loop, in compiler nodes, whose range is split.", type = OptionType.Expert)//
    public static final HostedOptionKey<Integer> CrucibleLoopRangeSplitMaximumSize = new HostedOptionKey<>(1500);

    @Option(help = "Order the image's code section by how often the profile saw each method run.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleCodeLayout = new HostedOptionKey<>(true);

    @Option(help = "Lay the code section out in the order the profiled run first entered methods, rather than by call count.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleCodeLayoutByStartup = new HostedOptionKey<>(false);

    @Option(help = "Without a profile, lay the code section out in the order the recordings built into the builder first entered the methods of the class library and the frameworks, " +
                    "the other methods after them by name, so that a startup touches fewer pages of code.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleAdoptedStartupLayout = new HostedOptionKey<>(true);

    @Option(help = "Without a profile, give branches the probabilities a model trained on recorded runs of other programs predicts for them.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleStaticProfile = new HostedOptionKey<>(false);

    @Option(help = "Remove a class initialization check that another check of the same class already made on every path to it, after inlining and again before the checks are lowered: " +
                    "a method that touches a class's statics in a hundred statements checks the class once.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleDominatedClassInitChecks = new HostedOptionKey<>(true);

    @Option(help = "Without a profile, take the side of a branch that goes straight to a throw, or makes an exception on its way, to be rarely taken, as the compiler already does for the exceptions it inserts itself. " +
                    "On by default; -H:-CrucibleThrowPaths leaves such branches to the compiler's estimates.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleThrowPaths = new HostedOptionKey<>(true);

    @Option(help = "With CrucibleThrowPaths on, the probability given to the side of a branch that goes straight to a throw.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleThrowPathProbability = new HostedOptionKey<>(1e-4);

    @Option(help = "With CrucibleThrowPaths on, give a branch that leaves a loop to throw its probability too. Off, such a loop keeps the number of iterations the compiler assumes for it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleThrowPathsLoopExits = new HostedOptionKey<>(true);

    @Option(help = "With CrucibleThrowPaths on, print the branches of the methods whose qualified name contains this text, with what the policy decides for each.", type = OptionType.Debug)//
    public static final HostedOptionKey<String> CrucibleThrowPathsTrace = new HostedOptionKey<>("");

    @Option(help = "Without a profile, give the branches of the class library, and of Netty, Vert.x, Quarkus, Jackson, JBoss and Twitter's libraries, the probabilities recorded for them in other programs, " +
                    "from the profile that comes with the builder. On by default; -H:-CrucibleLibraryProfile leaves those branches to the compiler's estimates.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleLibraryProfile = new HostedOptionKey<>(true) {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, Boolean oldValue, Boolean newValue) {
            if (newValue) {
                /* The library's profile is keyed by node source position. */
                GraalOptions.TrackNodeSourcePosition.update(values, true);
            }
        }
    };

    @Option(help = "Without a profile, give the branches of the class library and common frameworks the probabilities recorded for them in other programs, " +
                    "from this file (.json, or .json.gz compressed), which crucible/ml/adopt-profile.py makes, instead of the profile that comes with the builder.", type = OptionType.Expert)//
    public static final HostedOptionKey<String> CrucibleAdoptedProfile = new HostedOptionKey<>("") {
        @Override
        protected void onValueUpdate(EconomicMap<OptionKey<?>, Object> values, String oldValue, String newValue) {
            if (newValue != null && !newValue.isEmpty()) {
                /* The library's profile is keyed by node source position too. */
                GraalOptions.TrackNodeSourcePosition.update(values, true);
            }
        }
    };

    @Option(help = "The least probability -H:+CrucibleStaticProfile gives a side of a branch, and one minus the most.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleStaticProfileMinProbability = new HostedOptionKey<>(0.001);

    @Option(help = "How far from even odds a predicted probability has to be for -H:+CrucibleStaticProfile to give it to a branch; a branch predicted nearer than that keeps its static estimate.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleStaticProfileMinimumBias = new HostedOptionKey<>(0.2);

    @Option(help = "Mark the probabilities -H:+CrucibleStaticProfile predicts as a profile the compiler can rely on.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleStaticProfileTrusted = new HostedOptionKey<>(true);

    @Option(help = "With -H:+CrucibleStaticProfile, predict the branches that leave a loop too. Off, a loop keeps the number of iterations the compiler assumes for it.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleStaticProfileLoopExits = new HostedOptionKey<>(false);

    @Option(help = "How much of a predicted probability's distance from even odds -H:+CrucibleStaticProfile keeps: 1 is the prediction as it is, 0 is even odds.", type = OptionType.Expert)//
    public static final HostedOptionKey<Double> CrucibleStaticProfileConfidence = new HostedOptionKey<>(1.0);

    @Option(help = "A branch model to use with -H:+CrucibleStaticProfile in place of the one built in, as train-branches.py writes it.", type = OptionType.Expert)//
    public static final HostedOptionKey<String> CrucibleBranchModelFile = new HostedOptionKey<>("");

    @Option(help = "Write, for every branch the profile covers, its recorded probability and the features of the branch to this file, as CSV: the data a model of branches is trained on.", type = OptionType.Expert)//
    public static final HostedOptionKey<String> CrucibleBranchFeaturesFile = new HostedOptionKey<>("");

    @Option(help = "Give a monitor slot to every type the analysis finds possibly locked. Off, only the types that must have one get it; the others are locked through the monitor table.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleAnalysisMonitorSlots = new HostedOptionKey<>(true);

    @Option(help = "With a profile that says which types the run locked, leave the monitor slot out of the types the run used and never locked.", type = OptionType.Expert)//
    public static final HostedOptionKey<Boolean> CrucibleProfiledMonitorSlots = new HostedOptionKey<>(true);

    @Option(help = "Do not inline inside methods the profile never saw run, which is what makes a profiled image smaller.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleColdCodeSize = new HostedOptionKey<>(true);

    @Option(help = "Compile the methods the profile never saw run with the settings of -Os, as a build at that level compiles every method.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleColdOptimizeForSize = new HostedOptionKey<>(true);

    @Option(help = "In the methods the profile never saw run, enter and leave monitors through a call instead of the fast path inlined at every exit of a synchronized method.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleColdMonitorCalls = new HostedOptionKey<>(true);
    @Option(help = "Leave out the write barrier of a store whose value is an object of the image heap, which no collection moves or frees.", type = OptionType.User)//
    public static final HostedOptionKey<Boolean> CrucibleBarrierFreeConstantStores = new HostedOptionKey<>(true);

    @Option(help = "Share of all recorded executions a callee must account for before it is inlined even when the " +
                    "static budget refuses. Nothing in the community edition uses profiled call counts to decide inlining.", type = OptionType.User)//
    public static final HostedOptionKey<Double> CrucibleHotInlineShare = new HostedOptionKey<>(0.005);

    @Option(help = "How many inlining frames to record with each profile site. A call inside a stream's machinery goes to one place " +
                    "from each of its callers and to a dozen over all of them, and only the frames above it tell those apart; eight " +
                    "was worth 7 to 10% on the stream-heavy benchmarks for a recording image a fifth larger. 1 records the innermost " +
                    "frame alone; 0 the whole context.", type = OptionType.User)//
    public static final HostedOptionKey<Integer> CrucibleMaxContextDepth = new HostedOptionKey<>(8);

    private CrucibleOptions() {
    }
}
