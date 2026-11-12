/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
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

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.HostedOptionKey;

import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionType;

@AutomaticallyRegisteredFeature
public class CodeLayoutOptimizationFeature implements InternalFeature {

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (!ImageSingletons.contains(CodeSectionLayouter.class)) {
            ImageSingletons.add(CodeSectionLayouter.class, createCodeSectionLayoutOptimizer());
        }
    }

    public static class Options {
        @Option(help = "How the image's code is laid out: 'name' sorts the methods by name, 'callgraph' lets each method's callees follow it, depth first, " +
                        "so that callers and callees share instruction-cache lines. The LLVM backend lays the code out as compiled.", type = OptionType.Expert)//
        public static final HostedOptionKey<String> CodeLayout = new HostedOptionKey<>("name");
    }

    protected CodeSectionLayouter createCodeSectionLayoutOptimizer() {
        if (SubstrateOptions.useLLVMBackend()) {
            return new DefaultCodeSectionLayouter();
        }
        String layout = Options.CodeLayout.getValue();
        if (layout.equals("callgraph")) {
            return new CallGraphCodeSectionLayouter();
        } else if (layout.equals("name")) {
            return new SortByMethodNameCodeSectionLayouter();
        }
        throw UserError.abort("Unknown code layout '%s': use 'name' or 'callgraph'.", layout);
    }
}
