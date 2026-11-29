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

import java.util.ListIterator;

import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.hosted.phases.priorityinline.SubstratePriorityInliningPhase;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;

import jdk.graal.compiler.phases.BasePhase;
import jdk.graal.compiler.phases.common.HighTierLoweringPhase;
import jdk.graal.compiler.phases.tiers.HighTierContext;
import jdk.graal.compiler.phases.tiers.Suites;
import jdk.graal.compiler.phases.util.Providers;

/**
 * Installs {@link CrucibleClassInitCheckPhase}, with a profile or without one: after inlining,
 * which puts the repeated checks in, and again before the checks are lowered, after loop peeling
 * has copied the checks of a loop's first iteration in front of it.
 */
@AutomaticallyRegisteredFeature
public final class CrucibleClassInitCheckFeature implements InternalFeature {

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return CrucibleOptions.CrucibleDominatedClassInitChecks.getValue();
    }

    @Override
    public void registerGraalPhases(Providers providers, Suites suites, boolean hosted, boolean fallback) {
        if (!hosted || fallback) {
            return;
        }
        ListIterator<BasePhase<? super HighTierContext>> inliner = suites.getHighTier().findPhase(SubstratePriorityInliningPhase.class);
        if (inliner != null) {
            inliner.add(new CrucibleClassInitCheckPhase());
        }
        ListIterator<BasePhase<? super HighTierContext>> lowering = suites.getHighTier().findPhase(HighTierLoweringPhase.class);
        if (lowering != null) {
            lowering.previous();
            lowering.add(new CrucibleClassInitCheckPhase());
        }
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        System.out.println("Crucible: " + CrucibleClassInitCheckPhase.REMOVED.get() + " class initialization checks removed that another check of the same class already made.");
    }
}
