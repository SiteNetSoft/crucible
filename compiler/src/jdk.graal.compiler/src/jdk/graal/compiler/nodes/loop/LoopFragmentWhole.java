/*
 * Copyright (c) 2012, 2021, Oracle and/or its affiliates. All rights reserved.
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
package jdk.graal.compiler.nodes.loop;

import java.util.ArrayList;
import java.util.List;

import jdk.graal.compiler.core.common.cfg.CFGLoop;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.graph.Graph;
import jdk.graal.compiler.graph.Graph.DuplicationReplacement;
import jdk.graal.compiler.graph.Node;
import jdk.graal.compiler.graph.NodeBitMap;
import jdk.graal.compiler.nodes.AbstractEndNode;
import jdk.graal.compiler.nodes.AbstractMergeNode;
import jdk.graal.compiler.nodes.EndNode;
import jdk.graal.compiler.nodes.FixedNode;
import jdk.graal.compiler.nodes.FrameState;
import jdk.graal.compiler.nodes.LoopBeginNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.cfg.HIRBlock;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;

public class LoopFragmentWhole extends LoopFragment {

    public LoopFragmentWhole(Loop loop) {
        super(loop);
    }

    public LoopFragmentWhole(LoopFragmentWhole original) {
        super(null, original);
    }

    @Override
    public LoopFragmentWhole duplicate() {
        LoopFragmentWhole loopFragmentWhole = new LoopFragmentWhole(this);
        loopFragmentWhole.reify();
        return loopFragmentWhole;
    }

    private void reify() {
        assert this.isDuplicate();

        patchNodes(null);

        mergeEarlyExits();
    }

    @Override
    public NodeBitMap nodes() {
        if (nodes == null) {
            CFGLoop<HIRBlock> loop = loop().getCFGLoop();
            NodeBitMap loopNodes = graph().createNodeBitMap();
            List<HIRBlock> blocks = loop.getBlocks();
            if (DefaultLoopPolicies.Options.PartialUnrollSinkBranches.getValue(graph().getOptions())) {
                /*
                 * Once frame states are at the deoptimization points, the branches of the loop that
                 * go into a sink are outside its blocks; a copy of the loop has to carry them along
                 * with its own values, so they count as the loop's here.
                 */
                List<HIRBlock> sinkBranches = LoopFragment.sinkBranchBlocks(loop);
                if (sinkBranches != null && !sinkBranches.isEmpty()) {
                    blocks = new ArrayList<>(loop.getBlocks());
                    blocks.addAll(sinkBranches);
                }
            }
            LoopFragment.computeNodes(loopNodes, graph(), loop(), LoopFragment.toHirBlocks(blocks), LoopFragment.toHirBlocks(loop.getLoopExits()));
            if (blocks != loop.getBlocks() && graph().getDebug().isLogEnabled(DebugContext.VERBOSE_LEVEL)) {
                for (Node n : loopNodes) {
                    if (n instanceof FrameState || n instanceof ForeignCallNode || n instanceof AbstractMergeNode || n instanceof AbstractEndNode) {
                        graph().getDebug().log(DebugContext.VERBOSE_LEVEL, "whole nodes of %s with sink branches: %s inputs %s usages %s", loop().loopBegin(), n, n.inputs().snapshot(), n.usages().snapshot());
                    }
                }
            }
            nodes = loopNodes;
        }
        return nodes;
    }

    @Override
    protected ValueNode prim(ValueNode b) {
        return getDuplicatedNode(b);
    }

    @Override
    protected DuplicationReplacement getDuplicationReplacement() {
        final FixedNode entry = loop().entryPoint();
        final Graph graph = this.graph();
        return new DuplicationReplacement() {

            private EndNode endNode;

            @Override
            public Node replacement(Node o) {
                if (o == entry) {
                    if (endNode == null) {
                        endNode = graph.add(new EndNode());
                    }
                    return endNode;
                }
                return o;
            }
        };
    }

    public FixedNode entryPoint() {
        if (isDuplicate()) {
            LoopBeginNode newLoopBegin = getDuplicatedNode(original().loop().loopBegin());
            return newLoopBegin.forwardEnd();
        }
        return loop().entryPoint();
    }

    @Override
    protected void beforeDuplication() {
        // nothing to do
    }

    @Override
    public void insertBefore(Loop loop) {
        // nothing to do
    }
}
