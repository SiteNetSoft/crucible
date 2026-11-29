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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.collections.EconomicMap;

import com.oracle.svm.core.classinitialization.EnsureClassInitializedNode;

import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.cfg.ControlFlowGraph;
import jdk.graal.compiler.nodes.cfg.HIRBlock;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.nodes.util.GraphUtil;
import jdk.graal.compiler.phases.BasePhase;
import jdk.vm.ci.meta.Constant;

/**
 * Removes a class initialization check that another check of the same class already made on
 * every path to it.
 * <p>
 * Inlining puts one check in the caller for each inlined method of a class initialized at run
 * time, so a loop that calls two such methods tests the class twice an iteration. A check that
 * returns normally leaves its class initialized, or being initialized by the current thread, and a
 * second check reached from that normal return finds the same and returns at once. A second check
 * reached from the exception edge of the first is kept: there the initialization failed, and the
 * second check must throw again.
 * <p>
 * Each check also kills all memory, so removing it lets the reads around it be shared, such as the
 * static field the inlined methods load after it.
 */
public final class CrucibleClassInitCheckPhase extends BasePhase<CoreProviders> {

    public static final AtomicLong REMOVED = new AtomicLong();

    @Override
    protected void run(StructuredGraph graph, CoreProviders context) {
        EconomicMap<Constant, List<EnsureClassInitializedNode>> byClass = EconomicMap.create();
        int count = 0;
        for (EnsureClassInitializedNode check : graph.getNodes().filter(EnsureClassInitializedNode.class)) {
            ValueNode hub = GraphUtil.unproxify(check.getHub());
            if (hub instanceof ConstantNode constant) {
                List<EnsureClassInitializedNode> list = byClass.get(constant.getValue());
                if (list == null) {
                    list = new ArrayList<>(2);
                    byClass.put(constant.getValue(), list);
                }
                list.add(check);
                count++;
            }
        }
        if (count < 2 || byClass.size() == count) {
            return;
        }
        ControlFlowGraph cfg = ControlFlowGraph.newBuilder(graph).connectBlocks(true).computeDominators(true).build();
        List<EnsureClassInitializedNode> redundant = new ArrayList<>();
        for (List<EnsureClassInitializedNode> checks : byClass.getValues()) {
            for (EnsureClassInitializedNode check : checks) {
                HIRBlock block = cfg.blockFor(check);
                boolean dominated = false;
                for (EnsureClassInitializedNode other : checks) {
                    /* The block that starts at the other check's normal return must dominate this one. */
                    if (other != check && block != null && cfg.blockFor(other.next()) instanceof HIRBlock normal && normal.dominates(block)) {
                        dominated = true;
                        break;
                    }
                }
                if (dominated) {
                    redundant.add(check);
                }
            }
        }
        for (EnsureClassInitializedNode check : redundant) {
            FrameState state = check.stateAfter();
            check.setStateAfter(null);
            graph.removeSplitPropagate(check, check.next());
            if (state != null) {
                GraphUtil.tryKillUnused(state);
            }
        }
        REMOVED.addAndGet(redundant.size());
    }
}
