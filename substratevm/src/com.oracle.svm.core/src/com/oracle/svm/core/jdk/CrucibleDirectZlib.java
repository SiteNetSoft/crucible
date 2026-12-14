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
package com.oracle.svm.core.jdk;

import java.util.function.BooleanSupplier;
import java.util.zip.DataFormatException;

import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.config.ObjectLayoutCompilerSupport;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.core.crucible.CrucibleOptions;
import com.oracle.svm.shared.Uninterruptible;

import jdk.graal.compiler.api.replacements.Fold;
import jdk.vm.ci.meta.JavaKind;

/**
 * The JDK's {@code Inflater}, {@code Deflater}, {@code CRC32} and {@code Adler32} reach zlib
 * through JNI: each native call enters and leaves the isolate, and takes and releases a critical
 * section on every array it touches, which pins the array and queues the pin for the next
 * collection. zlib itself is linked into the image. A stream read or written a byte at a time
 * ({@code InflaterInputStream.read()} as {@code DataInputStream} does over a
 * {@code GZIPInputStream}, {@code DeflaterOutputStream.write(int)} as {@code DataOutputStream}
 * does over a {@code GZIPOutputStream}, {@code CheckedInputStream.read()}) makes one such call per
 * byte, and the transitions and pins are then most of the program's time: in Apache Tika's
 * start-up, which reads its encoding detector's tables that way, more than half.
 * <p>
 * With {@link CrucibleOptions#CrucibleDirectZlib}, the natives call zlib directly on the arrays'
 * memory. The call makes no transition, so no safepoint and no collection can happen while zlib
 * holds the raw addresses, and nothing needs pinning. The results are decoded as the JDK's
 * {@code Inflater.c} and {@code Deflater.c} decode them; the Java side is untouched. The compiler
 * already inlines {@code CRC32.update(int)}, and at {@code -march=x86-64-v3} or higher
 * {@code Adler32}'s array calls, so those stay as they are.
 */
public final class CrucibleDirectZlib {
    /* The pieces of zlib's z_stream the JDK sets and reads, at their LP64 offsets. */
    static final int NEXT_IN = 0;
    static final int AVAIL_IN = 8;
    static final int NEXT_OUT = 24;
    static final int AVAIL_OUT = 32;
    static final int MSG = 48;

    static final int Z_PARTIAL_FLUSH = 1;
    static final int Z_OK = 0;
    static final int Z_STREAM_END = 1;
    static final int Z_NEED_DICT = 2;
    static final int Z_DATA_ERROR = -3;
    static final int Z_MEM_ERROR = -4;
    static final int Z_BUF_ERROR = -5;

    private CrucibleDirectZlib() {
    }

    /**
     * Inflates from the input to the output, each either a Java array at an offset or a direct
     * buffer's address, as {@code Inflater.c}'s {@code doInflate} does.
     */
    @Uninterruptible(reason = "Raw addresses of Java arrays are handed to C; no collection may move them before the call returns.")
    static int inflate(Pointer strm, byte[] inArray, int inOff, long inAddress, int inLen, byte[] outArray, int outOff, long outAddress, int outLen) {
        strm.writeWord(NEXT_IN, address(inArray, inOff, inAddress));
        strm.writeInt(AVAIL_IN, inLen);
        strm.writeWord(NEXT_OUT, address(outArray, outOff, outAddress));
        strm.writeInt(AVAIL_OUT, outLen);
        int ret = ZlibLibrary.inflate(strm, Z_PARTIAL_FLUSH);
        clearAddresses(strm);
        return ret;
    }

    /**
     * Deflates from the input to the output, or applies new parameters, as {@code Deflater.c}'s
     * {@code doDeflate} does: {@code params} is {@code 1 | strategy << 1 | level << 3} when the
     * caller changed the level or strategy, else 0.
     */
    @Uninterruptible(reason = "Raw addresses of Java arrays are handed to C; no collection may move them before the call returns.")
    static int deflate(Pointer strm, byte[] inArray, int inOff, long inAddress, int inLen, byte[] outArray, int outOff, long outAddress, int outLen, int flush, int params) {
        strm.writeWord(NEXT_IN, address(inArray, inOff, inAddress));
        strm.writeInt(AVAIL_IN, inLen);
        strm.writeWord(NEXT_OUT, address(outArray, outOff, outAddress));
        strm.writeInt(AVAIL_OUT, outLen);
        int ret;
        if ((params & 1) != 0) {
            ret = ZlibLibrary.deflateParams(strm, params >> 3, (params >> 1) & 3);
        } else {
            ret = ZlibLibrary.deflate(strm, flush);
        }
        clearAddresses(strm);
        return ret;
    }

    @Uninterruptible(reason = "Raw address of a Java array is handed to C; no collection may move it before the call returns.")
    static int crc32(int crc, byte[] array, int off, long address, int len) {
        return (int) ZlibLibrary.crc32(Word.unsigned(crc & 0xFFFF_FFFFL), address(array, off, address), len).rawValue();
    }

    @Uninterruptible(reason = "Raw address of a Java array is handed to C; no collection may move it before the call returns.")
    static int adler32(int adler, byte[] array, int off, long address, int len) {
        return (int) ZlibLibrary.adler32(Word.unsigned(adler & 0xFFFF_FFFFL), address(array, off, address), len).rawValue();
    }

    /** One byte, from the stack, as {@code Adler32.c}'s {@code update} does. */
    static int adler32(int adler, int b) {
        CCharPointer buf = StackValue.get(CCharPointer.class);
        buf.write((byte) b);
        return (int) ZlibLibrary.adler32(Word.unsigned(adler & 0xFFFF_FFFFL), buf, 1).rawValue();
    }

    /** Leave no address of Java memory behind: the arrays move with the next collection. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static void clearAddresses(Pointer strm) {
        strm.writeWord(NEXT_IN, Word.nullPointer());
        strm.writeWord(NEXT_OUT, Word.nullPointer());
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static Pointer address(byte[] array, int index, long rawAddress) {
        if (array == null) {
            return Word.pointer(rawAddress);
        }
        return Word.objectToUntrackedPointer(array).add(byteArrayBaseOffset() + index);
    }

    @Fold
    static int byteArrayBaseOffset() {
        return ObjectLayoutCompilerSupport.getArrayBaseOffset(ObjectLayout.singleton(), JavaKind.Byte);
    }

    static String message(Pointer strm) {
        CCharPointer msg = strm.readWord(MSG);
        return msg.isNull() ? null : CTypeConversion.toJavaString(msg);
    }

    static int inputUsed(Pointer strm, int inputLen) {
        return inputLen - strm.readInt(AVAIL_IN);
    }

    static int outputUsed(Pointer strm, int outputLen) {
        return outputLen - strm.readInt(AVAIL_OUT);
    }

    /** The JDK's packed result: input used, output used, finished, and need-dictionary or set-params. */
    static long result(int inputUsed, int outputUsed, boolean finished, boolean topBit) {
        return (inputUsed & 0x7fff_ffffL) | ((outputUsed & 0x7fff_ffffL) << 31) | (finished ? 1L << 62 : 0) | (topBit ? 1L << 63 : 0);
    }

    /** What {@code Inflater.c}'s {@code checkInflateStatus} does, with the same packed result and the same exceptions. */
    static long inflateResult(Target_java_util_zip_Inflater_Direct inflater, Pointer strm, int ret, int inputLen, int outputLen) throws DataFormatException {
        switch (ret) {
            case Z_STREAM_END:
                return result(inputUsed(strm, inputLen), outputUsed(strm, outputLen), true, false);
            case Z_OK:
                return result(inputUsed(strm, inputLen), outputUsed(strm, outputLen), false, false);
            case Z_NEED_DICT:
                return result(inputUsed(strm, inputLen), 0, false, true);
            case Z_BUF_ERROR:
                return 0;
            case Z_DATA_ERROR:
                inflater.inputConsumed = inputUsed(strm, inputLen);
                inflater.outputConsumed = outputUsed(strm, outputLen);
                throw new DataFormatException(message(strm));
            case Z_MEM_ERROR:
                throw new OutOfMemoryError();
            default:
                throw new InternalError(message(strm));
        }
    }

    /** What {@code Deflater.c}'s {@code checkDeflateStatus} does. */
    static long deflateResult(Pointer strm, int ret, int inputLen, int outputLen, int params) {
        boolean setParams = (params & 1) != 0;
        boolean finished = false;
        if (setParams) {
            switch (ret) {
                case Z_OK:
                    setParams = false;
                    break;
                case Z_BUF_ERROR:
                    break;
                default:
                    throw new InternalError(message(strm));
            }
        } else {
            switch (ret) {
                case Z_STREAM_END:
                    finished = true;
                    break;
                case Z_OK:
                case Z_BUF_ERROR:
                    break;
                default:
                    throw new InternalError(message(strm));
            }
        }
        return result(inputUsed(strm, inputLen), outputUsed(strm, outputLen), finished, setParams);
    }
}

final class CrucibleDirectZlibEnabled implements BooleanSupplier {
    @Override
    public boolean getAsBoolean() {
        return CrucibleOptions.CrucibleDirectZlib.getValue();
    }
}

/** zlib's exported functions, as the JDK's own static libzip links them. */
final class ZlibLibrary {
    private ZlibLibrary() {
    }

    @CFunction(value = "inflate", transition = Transition.NO_TRANSITION)
    static native int inflate(Pointer strm, int flush);

    @CFunction(value = "deflate", transition = Transition.NO_TRANSITION)
    static native int deflate(Pointer strm, int flush);

    @CFunction(value = "deflateParams", transition = Transition.NO_TRANSITION)
    static native int deflateParams(Pointer strm, int level, int strategy);

    @CFunction(value = "crc32", transition = Transition.NO_TRANSITION)
    static native UnsignedWord crc32(UnsignedWord crc, PointerBase buf, int len);

    @CFunction(value = "adler32", transition = Transition.NO_TRANSITION)
    static native UnsignedWord adler32(UnsignedWord adler, PointerBase buf, int len);
}

@TargetClass(value = java.util.zip.Inflater.class, onlyWith = CrucibleDirectZlibEnabled.class)
final class Target_java_util_zip_Inflater_Direct {
    @Alias int inputConsumed;
    @Alias int outputConsumed;

    @Substitute
    private long inflateBytesBytes(long addr, byte[] inputArray, int inputOff, int inputLen, byte[] outputArray, int outputOff, int outputLen) throws DataFormatException {
        Pointer strm = Word.pointer(addr);
        return CrucibleDirectZlib.inflateResult(this, strm, CrucibleDirectZlib.inflate(strm, inputArray, inputOff, 0, inputLen, outputArray, outputOff, 0, outputLen), inputLen, outputLen);
    }

    @Substitute
    private long inflateBytesBuffer(long addr, byte[] inputArray, int inputOff, int inputLen, long outputAddress, int outputLen) throws DataFormatException {
        Pointer strm = Word.pointer(addr);
        return CrucibleDirectZlib.inflateResult(this, strm, CrucibleDirectZlib.inflate(strm, inputArray, inputOff, 0, inputLen, null, 0, outputAddress, outputLen), inputLen, outputLen);
    }

    @Substitute
    private long inflateBufferBytes(long addr, long inputAddress, int inputLen, byte[] outputArray, int outputOff, int outputLen) throws DataFormatException {
        Pointer strm = Word.pointer(addr);
        return CrucibleDirectZlib.inflateResult(this, strm, CrucibleDirectZlib.inflate(strm, null, 0, inputAddress, inputLen, outputArray, outputOff, 0, outputLen), inputLen, outputLen);
    }

    @Substitute
    private long inflateBufferBuffer(long addr, long inputAddress, int inputLen, long outputAddress, int outputLen) throws DataFormatException {
        Pointer strm = Word.pointer(addr);
        return CrucibleDirectZlib.inflateResult(this, strm, CrucibleDirectZlib.inflate(strm, null, 0, inputAddress, inputLen, null, 0, outputAddress, outputLen), inputLen, outputLen);
    }
}

@TargetClass(value = java.util.zip.Deflater.class, onlyWith = CrucibleDirectZlibEnabled.class)
final class Target_java_util_zip_Deflater_Direct {
    @Substitute
    private long deflateBytesBytes(long addr, byte[] inputArray, int inputOff, int inputLen, byte[] outputArray, int outputOff, int outputLen, int flush, int params) {
        Pointer strm = Word.pointer(addr);
        int ret = CrucibleDirectZlib.deflate(strm, inputArray, inputOff, 0, inputLen, outputArray, outputOff, 0, outputLen, flush, params);
        return CrucibleDirectZlib.deflateResult(strm, ret, inputLen, outputLen, params);
    }

    @Substitute
    private long deflateBytesBuffer(long addr, byte[] inputArray, int inputOff, int inputLen, long outputAddress, int outputLen, int flush, int params) {
        Pointer strm = Word.pointer(addr);
        int ret = CrucibleDirectZlib.deflate(strm, inputArray, inputOff, 0, inputLen, null, 0, outputAddress, outputLen, flush, params);
        return CrucibleDirectZlib.deflateResult(strm, ret, inputLen, outputLen, params);
    }

    @Substitute
    private long deflateBufferBytes(long addr, long inputAddress, int inputLen, byte[] outputArray, int outputOff, int outputLen, int flush, int params) {
        Pointer strm = Word.pointer(addr);
        int ret = CrucibleDirectZlib.deflate(strm, null, 0, inputAddress, inputLen, outputArray, outputOff, 0, outputLen, flush, params);
        return CrucibleDirectZlib.deflateResult(strm, ret, inputLen, outputLen, params);
    }

    @Substitute
    private long deflateBufferBuffer(long addr, long inputAddress, int inputLen, long outputAddress, int outputLen, int flush, int params) {
        Pointer strm = Word.pointer(addr);
        int ret = CrucibleDirectZlib.deflate(strm, null, 0, inputAddress, inputLen, null, 0, outputAddress, outputLen, flush, params);
        return CrucibleDirectZlib.deflateResult(strm, ret, inputLen, outputLen, params);
    }
}

@TargetClass(value = java.util.zip.CRC32.class, onlyWith = CrucibleDirectZlibEnabled.class)
final class Target_java_util_zip_CRC32_Direct {
    @Substitute
    private static int updateBytes0(int crc, byte[] b, int off, int len) {
        return CrucibleDirectZlib.crc32(crc, b, off, 0, len);
    }

    @Substitute
    private static int updateByteBuffer0(int crc, long addr, int off, int len) {
        return CrucibleDirectZlib.crc32(crc, null, 0, addr + off, len);
    }
}

@TargetClass(value = java.util.zip.Adler32.class, onlyWith = CrucibleDirectZlibEnabled.class)
final class Target_java_util_zip_Adler32_Direct {
    @Substitute
    private static int update(int adler, int b) {
        return CrucibleDirectZlib.adler32(adler, b);
    }

    @Substitute
    private static int updateBytes(int adler, byte[] b, int off, int len) {
        return CrucibleDirectZlib.adler32(adler, b, off, 0, len);
    }

    @Substitute
    private static int updateByteBuffer(int adler, long addr, int off, int len) {
        return CrucibleDirectZlib.adler32(adler, null, 0, addr + off, len);
    }
}
