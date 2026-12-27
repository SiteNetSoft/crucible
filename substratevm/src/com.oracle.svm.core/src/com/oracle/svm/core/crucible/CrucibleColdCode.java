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

import java.util.function.Predicate;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import jdk.vm.ci.meta.ResolvedJavaMethod;

/**
 * Which methods the profile says are cold, for the lowerings in the core that choose between a
 * fast path inlined into the method and a call. The profile and the rule live in the hosted
 * project; it sets the test here once it has read the profile. Without a profile nothing is cold.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class CrucibleColdCode {

    private static volatile Predicate<ResolvedJavaMethod> test = method -> false;

    private CrucibleColdCode() {
    }

    public static void setTest(Predicate<ResolvedJavaMethod> coldTest) {
        test = coldTest;
    }

    /** Whether the profile says the run never or hardly reached this method. */
    public static boolean isCold(ResolvedJavaMethod method) {
        return method != null && test.test(method);
    }
}
