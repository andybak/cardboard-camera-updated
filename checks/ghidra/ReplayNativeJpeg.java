import ghidra.app.emulator.EmulatorHelper;
import ghidra.app.emulator.Emulator;
import ghidra.app.emulator.AdaptedEmulator;
import ghidra.app.script.GhidraScript;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

// Runs the exact stock JPEG entry point with a single ARM thread, using
// host implementations of its libc imports and missing Ghidra ARM operations.
public class ReplayNativeJpeg extends GhidraScript {
    private static final long RETURN = 0x10000000;
    private long heap = 0x20100000;
    private final Map<Long, String> imports = new HashMap<>();
    private EmulatorHelper cpu;
    private long base;
    private long exclusive = -1;

    @Override public void run() throws Exception {
        String[] args = getScriptArgs();
        if (args.length != 5) throw new IllegalArgumentException("Expected ELF path, RGB file, width, height and JPEG path");
        byte[] elf = Files.readAllBytes(Path.of(args[0]));
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(elf));
        if (!hash.equals("1c3bf1faf39b5bab75d4baeed816b50a67e9004e6a159f7afc91834ad7e273c8")) throw new IllegalArgumentException("Expected the original 1.0.0.181206016 ARMv7 libcyclops.so");
        byte[] rgb = Files.readAllBytes(Path.of(args[1]));
        int width = Integer.parseInt(args[2]);
        int height = Integer.parseInt(args[3]);
        if (rgb.length != Math.multiplyExact(Math.multiplyExact(width, height), 3)) {
            throw new IllegalArgumentException("RGB byte count does not match image dimensions");
        }
        cpu = new EmulatorHelper(currentProgram) {
            @Override protected Emulator newEmulator() { return new AdaptedEmulator(this); }
        };
        base = currentProgram.getImageBase().getOffset();
        try {
            cpu.registerCallOtherCallback("DataMemoryBarrier", new ghidra.pcode.emulate.BreakCallBack() {
                @Override public boolean pcodeCallback(ghidra.pcode.pcoderaw.PcodeOpRaw op) { return true; }
            });
            cpu.registerCallOtherCallback("ExclusiveAccess", new ghidra.pcode.emulate.BreakCallBack() {
                @Override public boolean pcodeCallback(ghidra.pcode.pcoderaw.PcodeOpRaw op) {
                    exclusive = cpu.getEmulator().getMemState().getValue(op.getInput(1));
                    return true;
                }
            });
            cpu.registerCallOtherCallback("hasExclusiveAccess", new ghidra.pcode.emulate.BreakCallBack() {
                @Override public boolean pcodeCallback(ghidra.pcode.pcoderaw.PcodeOpRaw op) {
                    var mem = cpu.getEmulator().getMemState();
                    mem.setValue(op.getOutput(), exclusive == mem.getValue(op.getInput(1)) ? 1 : 0);
                    exclusive = -1;
                    return true;
                }
            });
            for (String name : new String[]{"VectorCopyLong", "VectorCopyNarrow", "SatQ", "SignedSatQ", "VectorAdd",
                    "VectorSub", "VectorMultiply", "VectorMultiplyAccumulate", "VectorMultiplySubtract",
                    "VectorMultiplySubtractLong", "VectorDoubleMultiplyHighHalf", "VectorDoubleMultiplyLong",
                    "VectorShiftLongLeft", "VectorShiftLeft", "VectorRoundShiftRight", "VectorRoundShiftRightNarrow",
                    "VectorShiftNarrowRight", "VectorPairwiseAddLong", "VectorPairwiseAddAccumulateLong",
                    "VectorPairwiseAdd", "VectorTranspose", "VectorUnzip"}) {
                cpu.registerCallOtherCallback(name, new ghidra.pcode.emulate.BreakCallBack() {
                    @Override public boolean pcodeCallback(ghidra.pcode.pcoderaw.PcodeOpRaw op) {
                        return vector(name, op);
                    }
                });
            }
            registerImports(elf);
            long pixels = alloc(rgb.length);
            long output = alloc(4);
            long stack = 0x60000000;
            cpu.writeMemory(toAddr(pixels), rgb);
            cpu.writeMemory(toAddr(stack - 0x10000), new byte[0x10020]);
            cpu.writeRegister("r0", pixels);
            cpu.writeRegister("r1", width);
            cpu.writeRegister("r2", height);
            cpu.writeRegister("r3", width * 3L);
            cpu.writeRegister("sp", stack);
            cpu.writeRegister("lr", RETURN | 1);
            cpu.writeMemoryValue(toAddr(stack), 4, output);
            cpu.writeMemoryValue(toAddr(stack + 4), 4, 90);
            cpu.writeMemoryValue(toAddr(stack + 8), 4, 5);
            cpu.writeMemoryValue(toAddr(stack + 12), 4, 0);
            cpu.setBreakpoint(toAddr(RETURN));
            for (long elfAddress : new long[]{0xc7f5c, 0xc7f90, 0xc83c4, 0xc8414, 0xc8424, 0xc846c,
                    0xc84d6, 0xc8596, 0xc8a7c, 0xc8a90, 0xc5fa4, 0xc5fb0, 0xc60a6, 0xc60bc, 0xc6118, 0xc6258}) {
                cpu.setBreakpoint(toAddr(base + elfAddress));
            }
            long next = base + 0xc59d8 + 1;
            int calls = 0;
            while (true) {
                cpu.getEmulator().setExecuteAddress(next & ~1L);
                cpu.setContextRegister(currentProgram.getRegister("TMode"), BigInteger.valueOf(next & 1));
                if (!cpu.run(toAddr(next & ~1L), null, monitor)) {
                    throw new IllegalStateException(cpu.getExecutionAddress() + ": " + cpu.getLastError());
                }
                long stop = cpu.getExecutionAddress().getOffset();
                if (stop == RETURN) break;
                if (patchInstruction(stop - base)) {
                    next = stop + 5;
                    continue;
                }
                String function = imports.get(stop);
                next = register("lr");
                if (function == null || ++calls > 10_000) {
                    throw new IllegalStateException("Unexpected breakpoint at " + cpu.getExecutionAddress());
                }
                long result = call(function, register("r0"), register("r1"), register("r2"));
                cpu.writeRegister("r0", result);
            }
            int length = Math.toIntExact(register("r0"));
            if (length <= 0) throw new IllegalStateException("Original JPEG encoder failed");
            long data = Integer.toUnsignedLong(read(output, 4).getInt());
            Files.write(Path.of(args[4]), cpu.readMemory(toAddr(data), length));
            println("Encoded original JPEG: " + length + " bytes, " + calls + " emulated imports");
        } finally {
            cpu.dispose();
        }
    }

    private boolean patchInstruction(long address) {
        switch ((int)address) {
            case 0xc5fa4 -> convertSignedInt(16);
            case 0xc5fb0, 0xc6258 -> convertSignedInt(17);
            case 0xc60a6, 0xc60bc -> convertSignedInt(18);
            case 0xc6118 -> convertSignedInt(19);
            case 0xc7f5c -> setLane("q12", 0xff80, 16);
            case 0xc8414 -> setLane("q8", 0xff80, 16);
            case 0xc8596 -> setLane("q11", 0xff80, 16);
            case 0xc8a7c -> setLane("q12", 0xff, 8);
            case 0xc8a90 -> setLane("q15", 1, 16);
            case 0xc7f90 -> loadInterleaved(0, register("r1"));
            case 0xc83c4 -> loadInterleaved(26, 24);
            case 0xc8424, 0xc84d6 -> loadInterleaved(address == 0xc8424 ? 4 : 10, register("r12"));
            case 0xc846c -> loadInterleaved(4, 24);
            default -> { return false; }
        }
        return true;
    }

    private void setLane(String register, int value, int bits) {
        var lanes = BigInteger.ZERO;
        for (int index = 0; index < 128 / bits; index++) lanes = lanes.or(packed(value, bits, index));
        cpu.writeRegister(register, lanes);
    }

    private void loadInterleaved(int first, long advance) {
        long address = register("r0");
        byte[] channels = cpu.readMemory(toAddr(address), 24);
        for (int channel = 0; channel < 3; channel++) {
            long lanes = 0;
            for (int index = 0; index < 8; index++) lanes |= (channels[3*index+channel] & 255L) << (8*index);
            cpu.writeRegister("d"+(first+channel), lanes);
        }
        cpu.writeRegister("r0", address+advance);
    }

    private void convertSignedInt(int register) {
        double value = (int) register("s0");
        cpu.writeRegister("d" + register, Double.doubleToRawLongBits(value));
    }

    private boolean vector(String name, ghidra.pcode.pcoderaw.PcodeOpRaw op) {
        var mem = cpu.getEmulator().getMemState();
        int outBits = op.getOutput().getSize() * 8;
        var first = mem.getBigInteger(op.getInput(1), false);
        var old = mem.getBigInteger(op.getOutput(), false);
        String mnemonic = getInstructionAt(cpu.getExecutionAddress()).getMnemonicString();
        var type = java.util.regex.Pattern.compile("([sui]?)(8|16|32|64)$", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(mnemonic);
        if (!type.find()) throw new IllegalStateException("Unknown vector type for " + mnemonic + " / " + name);
        int bits = Integer.parseInt(type.group(2));
        boolean signed = type.group(1).equalsIgnoreCase("s");
        if (name.equals("SatQ") && mnemonic.startsWith("vqmovn")) return true;
        if (name.equals("VectorCopyNarrow") && mnemonic.startsWith("vqmovn")) {
            signed = (cpu.readMemoryByte(cpu.getExecutionAddress().add(2)) & 0x40) == 0;
        }
        int shift = 0;
        var second = BigInteger.ZERO;
        boolean scalar = false;
        switch (name) {
            case "VectorShiftLongLeft", "VectorRoundShiftRight", "VectorRoundShiftRightNarrow", "VectorShiftNarrowRight" ->
                shift = (int) mem.getValue(op.getInput(2));
            case "VectorShiftLeft" -> {
                if (op.getInput(2).isConstant()) shift = (int) mem.getValue(op.getInput(2));
                else second = mem.getBigInteger(op.getInput(2), true);
            }
            case "VectorMultiply", "VectorMultiplyAccumulate", "VectorMultiplySubtract", "VectorMultiplySubtractLong",
                 "VectorDoubleMultiplyHighHalf", "VectorDoubleMultiplyLong", "VectorAdd", "VectorSub", "VectorPairwiseAdd",
                 "VectorUnzip", "VectorTranspose" -> {
                second = mem.getBigInteger(op.getInput(2), false);
                scalar = op.getInput(2).getSize() * 8 <= bits;
            }
        }
        int outLaneBits = switch (name) {
            case "VectorCopyLong", "VectorPairwiseAddLong", "VectorPairwiseAddAccumulateLong", "VectorShiftLongLeft" -> bits * 2;
            case "VectorCopyNarrow", "VectorRoundShiftRightNarrow", "VectorShiftNarrowRight" -> bits / 2;
            case "VectorAdd", "VectorSub", "VectorMultiply", "VectorMultiplyAccumulate", "VectorMultiplySubtractLong" ->
                outBits > op.getInput(1).getSize() * 8 ? bits * 2 : bits;
            default -> bits;
        };
        var out = BigInteger.ZERO;
        var other = BigInteger.ZERO;
        int lanes = outBits / outLaneBits;
        for (int i = 0; i < lanes; i++) {
            long a = lane(first, bits, i, signed);
            long b = lane(second, bits, scalar ? 0 : i, signed);
            long previous = lane(old, outLaneBits, i, signed);
            long value;
            switch (name) {
                case "VectorCopyLong" -> value = a;
                case "VectorCopyNarrow" -> value = mnemonic.startsWith("vqmov") ? saturate(a, outLaneBits, signed) : a;
                case "SatQ", "SignedSatQ" -> value = a;
                case "VectorAdd" -> value = a + b;
                case "VectorSub" -> value = a - b;
                case "VectorMultiply" -> value = a * b;
                case "VectorMultiplyAccumulate" -> value = previous + a * b;
                case "VectorMultiplySubtract", "VectorMultiplySubtractLong" -> value = previous - a * b;
                case "VectorDoubleMultiplyHighHalf", "VectorDoubleMultiplyLong" -> {
                    long as = lane(first, bits, i, true);
                    long bs = lane(second, bits, scalar ? 0 : i, true);
                    value = saturate((as * bs) >> (bits - 1), bits, true);
                }
                case "VectorShiftLongLeft" -> value = a << shift;
                case "VectorShiftLeft" -> {
                    int amount = op.getInput(2).isConstant() ? shift : (byte) lane(second, bits, i, true);
                    value = amount >= bits ? 0 : amount >= 0 ? a << amount : a >> Math.min(-amount, bits);
                }
                case "VectorRoundShiftRight", "VectorRoundShiftRightNarrow" -> value = (a + (1L << (shift - 1))) >> shift;
                case "VectorShiftNarrowRight" -> value = a >> shift;
                case "VectorPairwiseAddLong", "VectorPairwiseAddAccumulateLong" -> value =
                        lane(first, bits, 2*i, signed) + lane(first, bits, 2*i+1, signed)
                            + (name.equals("VectorPairwiseAddAccumulateLong") ? previous : 0);
                case "VectorPairwiseAdd" -> {
                    var source = i < lanes / 2 ? first : second;
                    int from = (i % (lanes / 2)) * 2;
                    value = lane(source, bits, from, signed) + lane(source, bits, from+1, signed);
                }
                case "VectorTranspose" -> {
                    var source = i % 2 == 0 ? old : first;
                    value = lane(source, bits, i & ~1, false);
                    other = other.or(packed(lane(source, bits, (i & ~1) + 1, false), bits, i));
                }
                case "VectorUnzip" -> {
                    var source = i < lanes / 2 ? old : first;
                    int from = (i % (lanes / 2)) * 2;
                    value = lane(source, bits, from, false);
                    other = other.or(packed(lane(source, bits, from + 1, false), bits, i));
                }
                default -> throw new IllegalStateException(name + " " + getInstructionAt(cpu.getExecutionAddress()) + " " + op);
            }
            out = out.or(packed(value, outLaneBits, i));
        }
        mem.setValue(op.getOutput(), out);
        if (name.equals("VectorTranspose") || name.equals("VectorUnzip")) mem.setValue(op.getInput(1), other);
        return true;
    }

    private static long lane(BigInteger value, int bits, int index, boolean signed) {
        var lane = value.shiftRight(bits * index).and(BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE));
        return signed && lane.testBit(bits - 1) ? lane.subtract(BigInteger.ONE.shiftLeft(bits)).longValue() : lane.longValue();
    }

    private static BigInteger packed(long value, int bits, int index) {
        return BigInteger.valueOf(value).and(BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)).shiftLeft(bits * index);
    }

    private static long saturate(long value, int bits, boolean signed) {
        if (bits == 64) return value;
        long bound = 1L << (signed ? bits - 1 : bits);
        return Math.max(signed ? -bound : 0, Math.min(bound-1, value));
    }

    private void registerImports(byte[] elf) {
        ByteBuffer bytes = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN);
        for (int index = 0; index < 252; index++) {
            int info = bytes.getInt(0x19ba0 + index * 8 + 4);
            if ((info & 255) != 22) throw new IllegalArgumentException("Unexpected ELF PLT relocation");
            int name = 0x19ac + bytes.getInt(0x1ec + (info >>> 8) * 16);
            int end = name;
            while (elf[end] != 0) end++;
            long stub = base + 0x1a394 + index * 12;
            imports.put(stub, new String(elf, name, end - name, StandardCharsets.US_ASCII));
            cpu.setBreakpoint(toAddr(stub));
        }
    }

    private long call(String function, long a, long b, long c) {
        return switch (function) {
            case "qsort" -> {
                if (c != 8 || register("r3") != base + 0xc7ea1 || b > 256) {
                    throw new IllegalArgumentException("Unexpected qsort shape");
                }
                var records = read(a, (int)b * 8);
                var entries = new Long[(int)b];
                for (int i = 0; i < b; i++) entries[i] = records.getLong();
                java.util.Arrays.sort(entries, (lhs, rhs) -> Long.compareUnsigned(rhs, lhs));
                records.rewind();
                for (long entry : entries) records.putLong(entry);
                cpu.writeMemory(toAddr(a), records.array());
                yield 0;
            }
            case "malloc" -> alloc(Math.toIntExact(a));
            case "calloc" -> alloc(Math.toIntExact(a * b));
            case "free" -> 0;
            case "memcpy", "memmove", "__aeabi_memcpy", "__aeabi_memcpy4", "__aeabi_memcpy8",
                 "__aeabi_memmove", "__aeabi_memmove4", "__aeabi_memmove8" -> {
                cpu.writeMemory(toAddr(a), cpu.readMemory(toAddr(b), Math.toIntExact(c)));
                yield a;
            }
            case "memset" -> fill(a, c, (byte) b);
            case "__aeabi_memset", "__aeabi_memset4", "__aeabi_memset8" -> fill(a, b, (byte) c);
            case "__aeabi_memclr", "__aeabi_memclr4", "__aeabi_memclr8" -> fill(a, b, (byte) 0);
            default -> throw new IllegalStateException("Unhandled import " + function + " from "
                    + Long.toHexString(register("lr")));
        };
    }

    private long register(String name) {
        return cpu.readRegister(name).longValue() & 0xffffffffL;
    }

    private ByteBuffer read(long address, int bytes) {
        return ByteBuffer.wrap(cpu.readMemory(toAddr(address), bytes)).order(ByteOrder.LITTLE_ENDIAN);
    }

    private long alloc(int size) {
        if (size < 0 || size > 32 * 1024 * 1024) throw new IllegalArgumentException("Bad allocation: " + size);
        long address = heap;
        heap += Math.max(16, (size + 15L) & ~15L);
        fill(address, size, (byte) 0);
        return address;
    }

    private long fill(long address, long size, byte value) {
        if (size == 0) return address;
        var bytes = new byte[Math.toIntExact(size)];
        if (value != 0) java.util.Arrays.fill(bytes, value);
        cpu.writeMemory(toAddr(address), bytes);
        return address;
    }
}
