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
package com.oracle.svm.hosted.code;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.code.CompilationResult;
import jdk.vm.ci.code.site.Call;
import jdk.vm.ci.code.site.Infopoint;

/**
 * Lays the code out along the call graph: a method's direct callees follow it, depth first, in the
 * order of their call sites, so that a caller and the callees it reaches share instruction-cache
 * lines and pages instead of sitting wherever their names fall in the alphabet. Methods that no
 * compiled method calls directly, the entry points and the targets of virtual calls, start the
 * walks, in name order; what remains, the members of call cycles reached only through virtual
 * calls, follows in name order. The result depends only on the compilations, so a rebuild lays
 * the code out the same way.
 */
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public class CallGraphCodeSectionLayouter implements CodeSectionLayouter {

    @Override
    public List<HostedMethod> layout(Map<HostedMethod, CompilationResult> compilations) {
        List<HostedMethod> byName = compilations.keySet().stream()
                        .sorted(Comparator.comparing(hm -> hm.format("%H.%n(%P):%R")))
                        .toList();

        Map<HostedMethod, List<HostedMethod>> callees = new HashMap<>(compilations.size());
        Set<HostedMethod> called = new HashSet<>();
        for (HostedMethod method : byName) {
            List<Infopoint> infopoints = new ArrayList<>(compilations.get(method).getInfopoints());
            infopoints.sort(Comparator.comparingInt(ip -> ip.pcOffset));
            Set<HostedMethod> targets = new LinkedHashSet<>();
            for (Infopoint infopoint : infopoints) {
                if (infopoint instanceof Call call && call.direct && call.target instanceof HostedMethod target && target != method && compilations.containsKey(target)) {
                    targets.add(target);
                }
            }
            callees.put(method, List.copyOf(targets));
            called.addAll(targets);
        }

        List<HostedMethod> order = new ArrayList<>(compilations.size());
        Set<HostedMethod> placed = new HashSet<>(compilations.size());
        for (HostedMethod root : byName) {
            if (!called.contains(root)) {
                place(root, callees, placed, order);
            }
        }
        for (HostedMethod method : byName) {
            place(method, callees, placed, order);
        }
        assert order.size() == compilations.size();
        return order;
    }

    /** Places the method and then, depth first, every callee not placed yet. */
    private static void place(HostedMethod start, Map<HostedMethod, List<HostedMethod>> callees, Set<HostedMethod> placed, List<HostedMethod> order) {
        if (!placed.add(start)) {
            return;
        }
        order.add(start);
        Deque<HostedMethod> stack = new ArrayDeque<>();
        pushCallees(start, callees, placed, stack);
        while (!stack.isEmpty()) {
            HostedMethod method = stack.pop();
            if (!placed.add(method)) {
                continue;
            }
            order.add(method);
            pushCallees(method, callees, placed, stack);
        }
    }

    /** Pushes the callees in reverse so that the first call site's target is laid out next. */
    private static void pushCallees(HostedMethod method, Map<HostedMethod, List<HostedMethod>> callees, Set<HostedMethod> placed, Deque<HostedMethod> stack) {
        List<HostedMethod> targets = callees.get(method);
        for (int i = targets.size() - 1; i >= 0; i--) {
            HostedMethod target = targets.get(i);
            if (!placed.contains(target)) {
                stack.push(target);
            }
        }
    }
}
