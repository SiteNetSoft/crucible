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

import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.hosted.code.CompileQueue;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.util.ClassUtil;

import jdk.graal.compiler.nodes.AbstractEndNode;
import jdk.graal.compiler.nodes.AbstractMergeNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FixedWithNextNode;
import jdk.graal.compiler.nodes.IfNode;
import jdk.graal.compiler.nodes.LoopBeginNode;
import jdk.graal.compiler.nodes.LoopExitNode;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.WithExceptionNode;
import jdk.graal.compiler.nodes.java.NewInstanceNode;
import jdk.graal.compiler.nodes.java.NewInstanceWithExceptionNode;
import jdk.graal.compiler.nodes.virtual.CommitAllocationNode;
import jdk.graal.compiler.nodes.virtual.VirtualObjectNode;
import jdk.graal.compiler.phases.tiers.HighTierContext;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Gives the side of a branch that goes straight to a {@code throw}, or makes an exception on its way,
 * a low probability, in a build without a recording.
 * <p>
 * Without a recording, a branch that nothing else gives a probability goes either way equally
 * often. A check that throws when its argument is wrong then counts its error path, often a
 * message built from several strings, as half of what the method does, and the inliner spends its
 * budget there instead of on the calls of the path that runs: in a loop that checks each character
 * of a header, the message's appends were inlined and the character lookups were not. The
 * compiler already takes the exceptions it inserts itself, for a null or an index out of bounds,
 * to be rare; this does the same for the ones the program throws.
 * <p>
 * A side counts when the code from it, followed through calls, allocations and merges but not
 * through another branch, ends in an {@link UnwindNode} or allocates a {@link Throwable}: some code
 * reports an error by returning an exception wrapped in a result rather than throwing it, and that
 * path is as rare. Only branches that have no probability yet are given one, and a branch both of
 * whose sides count is left alone.
 */
public final class CrucibleThrowPathPolicy extends CompileQueue.Policy {

    /** How far a side is followed, in fixed nodes, before it is taken not to throw. */
    private static final int MAX_STEPS = 256;

    private final double probability = CrucibleOptions.CrucibleThrowPathProbability.getValue();
    /**
     * Whether a branch that leaves a loop to throw is given the probability too. Given it, the loop
     * is taken to go round many times, which is what such a loop does.
     */
    private final boolean loopExits = CrucibleOptions.CrucibleThrowPathsLoopExits.getValue();

    public static final AtomicLong GIVEN = new AtomicLong();

    public CrucibleThrowPathPolicy(HostedUniverse universe) {
        super(universe);
    }

    /** Methods whose branches are printed with what the policy decides for them. */
    private final String trace = CrucibleOptions.CrucibleThrowPathsTrace.getValue();

    @Override
    public void beforeEncode(HostedMethod method, StructuredGraph graph, HighTierContext context) {
        boolean tracing = !trace.isEmpty() && method.format("%H.%n").contains(trace);
        for (IfNode branch : graph.getNodes(IfNode.TYPE).snapshot()) {
            if (tracing) {
                System.out.println("CrucibleThrowPaths: " + method.format("%H.%n(%p)") + " " + branch + " source " + branch.getProfileData().getProfileSource() + " p " +
                                branch.getTrueSuccessorProbability() + "; true side " + walkEnd(branch.trueSuccessor()) + "; false side " + walkEnd(branch.falseSuccessor()));
            }
            if (!branch.getProfileData().getProfileSource().isUnknown()) {
                continue;
            }
            if (!loopExits && (branch.trueSuccessor() instanceof LoopExitNode || branch.falseSuccessor() instanceof LoopExitNode)) {
                continue;
            }
            boolean trueThrows = isErrorPath(branch.trueSuccessor());
            boolean falseThrows = isErrorPath(branch.falseSuccessor());
            if (trueThrows == falseThrows) {
                continue;
            }
            branch.setTrueSuccessorProbability(BranchProbabilityData.inferred(trueThrows ? probability : 1 - probability));
            GIVEN.incrementAndGet();
        }
    }

    /**
     * Whether the code from {@code start}, without another branch, ends in a throw or makes an
     * exception.
     */
    static boolean isErrorPath(FixedNode start) {
        FixedNode node = start;
        for (int steps = 0; steps < MAX_STEPS && node != null; steps++) {
            if (node instanceof UnwindNode) {
                return true;
            } else if (node instanceof NewInstanceNode allocation && isThrowable(allocation.instanceClass())) {
                return true;
            } else if (node instanceof NewInstanceWithExceptionNode allocation && isThrowable(allocation.instanceClass())) {
                return true;
            } else if (node instanceof CommitAllocationNode commit && commitsThrowable(commit)) {
                /* Escape analysis has already turned the allocations of the path into one commit. */
                return true;
            } else if (node instanceof WithExceptionNode call) {
                /* A call or an allocation that can throw: the throw is on its normal path. */
                node = call.next();
            } else if (node instanceof AbstractEndNode end) {
                AbstractMergeNode merge = end.merge();
                if (merge instanceof LoopBeginNode) {
                    return false;
                }
                node = merge;
            } else if (node instanceof FixedWithNextNode fixed) {
                node = fixed.next();
            } else {
                /* Another branch, a return, the end of a loop or a deoptimization. */
                return false;
            }
        }
        return false;
    }

    /** Where the walk of {@link #isErrorPath} from {@code start} stops, for the trace. */
    private static String walkEnd(FixedNode start) {
        FixedNode node = start;
        StringBuilder seen = new StringBuilder();
        for (int steps = 0; steps < 60 && node != null; steps++) {
            seen.append(ClassUtil.getUnqualifiedName(node.getClass()));
            if (node instanceof CommitAllocationNode commit) {
                seen.append(commitsThrowable(commit) ? "[throwable]" : "");
            } else if (node instanceof NewInstanceNode allocation) {
                seen.append('[').append(allocation.instanceClass().toJavaName(false)).append(isThrowable(allocation.instanceClass()) ? ", throwable" : "").append(']');
            } else if (node instanceof NewInstanceWithExceptionNode allocation) {
                seen.append('[').append(allocation.instanceClass().toJavaName(false)).append(isThrowable(allocation.instanceClass()) ? ", throwable" : "").append(']');
            }
            seen.append(' ');
            if (node instanceof WithExceptionNode call) {
                node = call.next();
            } else if (node instanceof AbstractEndNode end) {
                node = end.merge() instanceof LoopBeginNode ? null : end.merge();
            } else if (node instanceof FixedWithNextNode fixed) {
                node = fixed.next();
            } else {
                break;
            }
        }
        return seen.toString() + "-> " + isErrorPath(start);
    }

    /**
     * Whether {@code type} is a {@link Throwable}, by name: the types of a graph and the ones a
     * lookup gives need not be of the same universe.
     */
    private static boolean isThrowable(ResolvedJavaType type) {
        for (ResolvedJavaType t = type; t != null; t = t.getSuperclass()) {
            if (THROWABLE.equals(t.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean commitsThrowable(CommitAllocationNode commit) {
        for (VirtualObjectNode object : commit.getVirtualObjects()) {
            if (isThrowable(object.type())) {
                return true;
            }
        }
        return false;
    }

    private static final String THROWABLE = "Ljava/lang/Throwable;";
}
