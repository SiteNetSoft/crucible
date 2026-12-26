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

import com.oracle.graal.pointsto.BigBang;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.svm.core.UninterruptibleAnnotationUtils;
import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.core.graal.nodes.LoweredDeadEndNode;
import com.oracle.svm.hosted.code.FactoryMethodSupport;
import com.oracle.svm.hosted.code.SubstrateCompilationDirectives;
import com.oracle.svm.hosted.pgo.profiles.PGOProfilesLookup;

import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.nodes.AbstractBeginNode;
import jdk.graal.compiler.nodes.AbstractMergeNode;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.EndNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.Invoke;
import jdk.graal.compiler.nodes.InvokeNode;
import jdk.graal.compiler.nodes.InvokeWithExceptionNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.ValuePhiNode;
import jdk.graal.compiler.nodes.java.MethodCallTargetNode;
import jdk.graal.compiler.nodes.java.NewInstanceNode;
import jdk.graal.compiler.nodes.util.GraphUtil;
import jdk.vm.ci.meta.JavaKind;

/**
 * Hands {@code throw new X(arguments)} in a method the recording never ran to a factory method
 * that allocates, constructs and throws, one per constructor and shared by every site in the
 * image.
 *
 * Built in place, a thrown exception costs its allocation, the stores of the constructor the
 * parser already inlined, the call that fills the stack trace, the message store and the throw,
 * some seventy bytes a site, and the methods that were never entered are full of such sites: the
 * guard of a stream that is closed, the argument that is out of range. Oracle GraalVM's images
 * spend fifteen bytes there, a call with the arguments, and hold a few hundred such factories a
 * program; our never-called code was 1.2 to 1.3 times theirs method for method with the bodies
 * the same instruction for instruction and only the throw paths differing.
 *
 * The rewrite is done on the graph right after parsing, so the analysis sees the factory as the
 * callee and builds its graph. The pattern is an allocation whose only uses are the constructor
 * call and the unwind that follows it directly, in a method that may allocate (not
 * uninterruptible), that is not itself a factory, and that no deoptimization or runtime
 * compilation depends on. The allocation then leaves the frame states as a null constant: the
 * object did not exist before the factory was called.
 */
public final class CrucibleThrowFactoryPhase {

    /** Throw sites that now call a factory. */
    public static final AtomicLong THROW_SITES_TO_FACTORIES = new AtomicLong();

    /** Methods with at least one such site. */
    public static final AtomicLong METHODS_WITH_THROW_FACTORIES = new AtomicLong();

    private CrucibleThrowFactoryPhase() {
    }

    public static void apply(BigBang bb, AnalysisMethod method, StructuredGraph graph) {
        if (!CrucibleOptions.CrucibleColdThrowFactories.getValue() || !(PGOProfilesLookup.singletonOrNull() instanceof CrucibleProfilesLookup profiles)) {
            return;
        }
        if (FactoryMethodSupport.isFactoryMethod(method) || UninterruptibleAnnotationUtils.isUninterruptible(method) ||
                        SubstrateCompilationDirectives.isRuntimeCompiledMethod(method) || SubstrateCompilationDirectives.isDeoptTarget(method)) {
            return;
        }
        if (!profiles.neverRan(method)) {
            return;
        }
        int rewritten = 0;
        for (UnwindNode unwind : graph.getNodes().filter(UnwindNode.class).snapshot()) {
            rewritten += rewrite(bb, graph, unwind);
        }
        if (rewritten > 0) {
            THROW_SITES_TO_FACTORIES.addAndGet(rewritten);
            METHODS_WITH_THROW_FACTORIES.incrementAndGet();
        }
    }

    /**
     * The parser gives a method one unwind: with a single throw and no other exception edge it
     * follows the constructor call directly, otherwise every path that ends in a throw or in an
     * exception edge runs into one merge whose phi is the exception thrown.
     */
    private static int rewrite(BigBang bb, StructuredGraph graph, UnwindNode unwind) {
        ValueNode exception = unwind.exception();
        if (exception instanceof NewInstanceNode allocation) {
            return rewriteSite(bb, graph, allocation, unwind, unwind) ? 1 : 0;
        }
        int rewritten = 0;
        if (exception instanceof ValuePhiNode phi && unwind.predecessor() instanceof AbstractMergeNode merge && phi.merge() == merge) {
            for (EndNode end : merge.forwardEnds().snapshot()) {
                if (!phi.isAlive()) {
                    break; /* the last end took the merge with it */
                }
                if (phi.valueAt(end) instanceof NewInstanceNode allocation && rewriteSite(bb, graph, allocation, end, phi)) {
                    rewritten++;
                }
            }
        }
        return rewritten;
    }

    /**
     * @param tail the unwind itself, or the end that carries this path into the merge before it
     * @param exceptionUser the unwind, or the merge's phi
     */
    private static boolean rewriteSite(BigBang bb, StructuredGraph graph, NewInstanceNode allocation, FixedNode tail, Node exceptionUser) {
        Node predecessor = tail.predecessor();
        Invoke invoke;
        if (predecessor instanceof InvokeNode direct) {
            invoke = direct;
        } else if (predecessor instanceof AbstractBeginNode begin && begin.predecessor() instanceof InvokeWithExceptionNode withException && withException.next() == begin) {
            invoke = withException;
        } else {
            return false;
        }
        if (!(invoke.callTarget() instanceof MethodCallTargetNode target) || target.invokeKind() != InvokeKind.Special ||
                        !(target.targetMethod() instanceof AnalysisMethod constructor) || !constructor.isConstructor() ||
                        target.arguments().isEmpty() || target.arguments().get(0) != allocation || !constructor.getDeclaringClass().equals(allocation.instanceClass())) {
            return false;
        }
        for (int i = 1; i < target.arguments().size(); i++) {
            if (target.arguments().get(i) == allocation) {
                return false;
            }
        }
        for (Node usage : allocation.usages()) {
            if (usage != target && usage != exceptionUser && !(usage instanceof FrameState)) {
                return false;
            }
        }
        AnalysisMethod factory = FactoryMethodSupport.singleton().lookup(bb.getMetaAccess(), constructor, true);
        ValueNode[] arguments = new ValueNode[target.arguments().size() - 1];
        for (int i = 0; i < arguments.length; i++) {
            arguments[i] = target.arguments().get(i + 1);
        }
        MethodCallTargetNode factoryTarget = graph.add(new MethodCallTargetNode(InvokeKind.Static, factory, arguments, StampPair.createSingle(StampFactory.forVoid()), null));
        target.replaceAtUsagesAndDelete(factoryTarget);
        LoweredDeadEndNode deadEnd = graph.add(new LoweredDeadEndNode());
        tail.replaceAtPredecessor(deadEnd);
        if (tail instanceof UnwindNode) {
            tail.safeDelete();
        } else {
            /* Takes the end out of the merge and its value out of the phi; the last end takes the merge and the unwind with it. */
            GraphUtil.killCFG(tail);
        }
        allocation.replaceAtUsages(ConstantNode.defaultForKind(JavaKind.Object, graph));
        graph.removeFixed(allocation);
        return true;
    }
}
