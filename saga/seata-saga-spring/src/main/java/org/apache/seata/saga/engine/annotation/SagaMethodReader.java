/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.seata.saga.engine.annotation;

import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.Label;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decode calls on injected services without executing them. Labels are accepted only at
 * statement boundaries. Fold integer counter operations at startup, leaving service results
 * as the only run-time decisions.
 */
final class SagaMethodReader extends MethodVisitor {
    static final int END = -1;
    static final int ROLLBACK = -2;
    private static final int VISITING = -3;
    private static final int MAX_NODES = 256;

    private enum Expected {
        RECEIVER,
        FIELD,
        REQUEST,
        CALL,
        DISCARD,
        BOOLEAN_TEST,
        STORE,
        COUNTER,
        COMPARE
    }

    private static final class Statement {
        final int opcode;
        final int local;
        final int value;
        Call call;
        Label jump;
        int target;
        int postIncrement;
        boolean jumpOnTrue;
        boolean loopTest;
        // Different counter values can select different continuations at the same call site.
        final Map<Map<Integer, Integer>, Integer> visits = new HashMap<>();

        Statement(int opcode, int local, int value) {
            this.opcode = opcode;
            this.local = local;
            this.value = value;
        }

        Statement(int opcode) {
            this(opcode, 0, 0);
        }
    }

    static final class Call {
        final String field;
        final String owner;
        final String method;
        final String descriptor;
        boolean guarded;
        boolean loopTest;
        int next = END;
        int whenFalse = END;

        Call(String field, String owner, String method, String descriptor) {
            this.field = field;
            this.owner = owner;
            this.method = method;
            this.descriptor = descriptor;
        }

        private static Call marker(String method) {
            return new Call("SagaFlow", Type.getInternalName(SagaFlow.class), method, "()V");
        }

        boolean awaitPayment() {
            return Type.getInternalName(SagaFlow.class).equals(owner) && "awaitPayment".equals(method);
        }

        boolean iterationLimit() {
            return Type.getInternalName(SagaFlow.class).equals(owner) && "iterationLimit".equals(method);
        }
    }

    private final Method entry;
    private final int maxIterations;
    private final List<Call> calls = new ArrayList<>();
    private Expected expected = Expected.RECEIVER;
    private String field;
    private int local;
    private int constant;
    private int postIncrement;
    private final List<Statement> statements = new ArrayList<>();
    private final Map<Label, Integer> labels = new IdentityHashMap<>();
    private final Map<Integer, Integer> loopEnds = new HashMap<>();
    private final Map<Integer, Integer> lastUse = new HashMap<>();
    private int work;
    private int nodes;
    private int iterationLimit = END;

    private SagaMethodReader(Method entry) {
        super(Opcodes.ASM7);
        this.entry = entry;
        Saga saga = AnnotatedElementUtils.findMergedAnnotation(entry, Saga.class);
        maxIterations = saga == null ? 0 : saga.maxIterations();
        if (maxIterations < 0) {
            throw unsupported();
        }
    }

    static List<Call> read(Method entry) {
        SagaMethodReader reader = new SagaMethodReader(entry);
        Class<?> type = entry.getDeclaringClass();
        String path = "/" + Type.getInternalName(type) + ".class";
        try (InputStream input = type.getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalArgumentException("Missing class file for " + entry);
            }
            new ClassReader(input)
                    .accept(
                            new ClassVisitor(Opcodes.ASM7) {
                                @Override
                                public MethodVisitor visitMethod(
                                        int access,
                                        String name,
                                        String descriptor,
                                        String signature,
                                        String[] exceptions) {
                                    return entry.getName().equals(name)
                                                    && Type.getMethodDescriptor(entry)
                                                            .equals(descriptor)
                                            ? reader
                                            : null;
                                }
                            },
                            ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Cannot read " + entry, ex);
        }
        return reader.resolve();
    }

    private List<Call> resolve() {
        if (expected != Expected.RECEIVER || statements.isEmpty()) {
            throw unsupported();
        }
        for (int i = 0; i < statements.size(); i++) {
            Statement instruction = statements.get(i);
            if (instruction.local > 0) {
                lastUse.put(instruction.local, i);
            }
            if (instruction.jump == null) {
                continue;
            }
            int target = labels.getOrDefault(instruction.jump, -1);
            if (target < 0 || target >= statements.size()) {
                throw unsupported();
            }
            instruction.target = target;
            if (target <= i) {
                loopEnds.put(target, i);
                // Any counter read in this interval may still be needed on the next trip.
                int end = i;
                lastUse.replaceAll((slot, use) -> use >= target ? end : use);
            }
        }
        loopEnds.forEach(this::markLoopTests);
        if (visit(0, Collections.emptyMap()) < 0) {
            throw unsupported();
        }
        // Reverse postorder puts every successor later in the Builder, including shared tails.
        Collections.reverse(calls);
        for (Call call : calls) {
            call.next = reverse(call.next);
            call.whenFalse = reverse(call.whenFalse);
        }
        return calls;
    }

    private int reverse(int index) {
        return index < 0 ? index : calls.size() - index - 1;
    }

    private void markLoopTests(int first, int last) {
        // A short-circuit exit can be any term of the loop condition (including do/while).
        // A bare return in the body has its own RETURN instruction inside this interval.
        for (int i = first; i <= last; i++) {
            Statement test = statements.get(i);
            if (test.call != null && test.jump != null) {
                int whenFalse = test.jumpOnTrue ? i + 1 : test.target;
                if (whenFalse == last + 1) {
                    test.loopTest = true;
                }
            }
        }
    }

    /**
     * Integer locals have positive slots. Negative slots count visits to loop headers.
     * Snapshots used as memoization keys are immutable, so alternatives remain independent.
     */
    private int visit(int pc, Map<Integer, Integer> locals) {
        while (pc < statements.size()) {
            // Bound both graph size and startup work even for an empty or nonterminating loop.
            if (++work > MAX_NODES * MAX_NODES) {
                throw unsupported();
            }
            Statement statement = statements.get(pc);
            if (statement.opcode == END) {
                return END;
            }
            if (statement.opcode == ROLLBACK) {
                int next = pc + 1;
                while (next < statements.size()
                        && statements.get(next).opcode == Opcodes.GOTO
                        && statements.get(next).target > next) {
                    next = statements.get(next).target;
                }
                if (next >= statements.size() || statements.get(next).opcode != END) {
                    throw unsupported();
                }
                return ROLLBACK;
            }
            int next = pc + 1;
            if (statement.opcode == Opcodes.GOTO) {
                next = statement.target;
            } else if (statement.opcode == Opcodes.ISTORE) {
                locals = with(locals, statement.local, statement.value);
            } else if (statement.call == null) {
                Integer counter = locals.get(statement.local);
                if (counter == null) {
                    throw unsupported();
                }
                if (statement.opcode == Opcodes.IINC) {
                    locals = with(locals, statement.local, counter + statement.value);
                } else {
                    if (statement.postIncrement != 0) {
                        locals = with(locals, statement.local, counter + statement.postIncrement);
                    }
                    if (compare(statement.opcode, counter, statement.value)) {
                        next = statement.target;
                    }
                }
            }
            // A final local comparison can prove that the loop has already finished.
            // Never probe a service condition to find out whether another iteration is needed.
            Integer last = loopEnds.get(pc);
            if (maxIterations > 0 && last != null && (statement.call != null || next != last + 1)) {
                int slot = -1 - pc;
                int iterations = locals.getOrDefault(slot, 0);
                if (iterations == maxIterations) {
                    if (exitsWithLocalComparisons(pc, last, locals)) {
                        pc = last + 1;
                        locals = at(pc, locals);
                        continue;
                    }
                    if (iterationLimit == END) {
                        countNode();
                        iterationLimit = calls.size();
                        calls.add(Call.marker("iterationLimit"));
                    }
                    return iterationLimit;
                }
                locals = with(locals, slot, iterations + 1);
            }
            if (statement.call != null) {
                return expandCall(pc, statement, locals);
            }

            locals = at(next, locals);
            pc = next;
        }
        throw unsupported();
    }

    // javac can split a short-circuit condition into several comparisons. Only follow
    // read-only, forward counter tests that prove an exit before any further action.
    private boolean exitsWithLocalComparisons(int pc, int last, Map<Integer, Integer> locals) {
        while (pc <= last) {
            Statement test = statements.get(pc);
            if (test.opcode < Opcodes.IF_ICMPEQ
                    || test.opcode > Opcodes.IF_ICMPLE
                    || test.postIncrement != 0
                    || test.target <= pc) {
                return false;
            }
            Integer value = locals.get(test.local);
            if (value == null || ++work > MAX_NODES * MAX_NODES) {
                throw unsupported();
            }
            pc = compare(test.opcode, value, test.value) ? test.target : pc + 1;
        }
        return pc == last + 1;
    }

    private void countNode() {
        if (++nodes > MAX_NODES) {
            throw new IllegalArgumentException(
                    "Unsupported @Saga method " + entry + ". Expansion exceeds " + MAX_NODES + " steps");
        }
    }

    private int expandCall(int pc, Statement statement, Map<Integer, Integer> locals) {
        Integer previous = statement.visits.putIfAbsent(locals, VISITING);
        if (previous != null) {
            if (previous == VISITING) {
                throw new IllegalArgumentException(
                        "Unsupported @Saga loop in " + entry + ". Use a bounded counter or declare maxIterations");
            }
            return previous;
        }
        countNode();
        Call source = statement.call;
        Call call = new Call(source.field, source.owner, source.method, source.descriptor);
        if (statement.jump != null) {
            call.guarded = true;
            call.loopTest = statement.loopTest;
            int jump = visit(statement.target, at(statement.target, locals));
            int fallThrough = visit(pc + 1, at(pc + 1, locals));
            call.next = statement.jumpOnTrue ? jump : fallThrough;
            call.whenFalse = statement.jumpOnTrue ? fallThrough : jump;
        } else {
            call.next = visit(pc + 1, at(pc + 1, locals));
        }
        int index = calls.size();
        statement.visits.put(locals, index);
        calls.add(call);
        return index;
    }

    private static Map<Integer, Integer> with(Map<Integer, Integer> locals, int slot, int value) {
        Map<Integer, Integer> updated = new HashMap<>(locals);
        updated.put(slot, value);
        return updated;
    }

    // Drop expired counters so a break and ordinary exit can share one continuation.
    private Map<Integer, Integer> at(int pc, Map<Integer, Integer> locals) {
        Map<Integer, Integer> updated = locals;
        for (int slot : locals.keySet()) {
            boolean expired = slot > 0 ? pc > lastUse.get(slot) : pc < -1 - slot || pc > loopEnds.get(-1 - slot);
            if (expired) {
                if (updated == locals) {
                    updated = new HashMap<>(locals);
                }
                updated.remove(slot);
            }
        }
        return updated;
    }

    private boolean compare(int opcode, int left, int right) {
        switch (opcode) {
            case Opcodes.IF_ICMPEQ:
                return left == right;
            case Opcodes.IF_ICMPNE:
                return left != right;
            case Opcodes.IF_ICMPLT:
                return left < right;
            case Opcodes.IF_ICMPGE:
                return left >= right;
            case Opcodes.IF_ICMPGT:
                return left > right;
            case Opcodes.IF_ICMPLE:
                return left <= right;
            default:
                throw unsupported();
        }
    }

    private IllegalArgumentException unsupported() {
        return new IllegalArgumentException("Unsupported @Saga method " + entry
                + ". Expected direct @SagaStep calls with the original request and bounded control flow"
                + " (statement " + statements.size() + ", expected " + expected + ")");
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
        if (opcode == Opcodes.ISTORE && expected == Expected.STORE && varIndex >= 2) {
            statements.add(new Statement(opcode, varIndex, constant));
            expected = Expected.RECEIVER;
        } else if (opcode == Opcodes.ILOAD && expected == Expected.RECEIVER && varIndex >= 2) {
            local = varIndex;
            expected = Expected.COUNTER;
        } else if (opcode == Opcodes.ALOAD && expected == Expected.RECEIVER && varIndex == 0) {
            expected = Expected.FIELD;
        } else if (opcode == Opcodes.ALOAD && expected == Expected.REQUEST && varIndex == 1) {
            expected = Expected.CALL;
        } else {
            throw unsupported();
        }
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        if (opcode != Opcodes.GETFIELD
                || expected != Expected.FIELD
                || !owner.equals(Type.getInternalName(entry.getDeclaringClass()))) {
            throw unsupported();
        }
        field = name;
        expected = Expected.REQUEST;
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
        if (expected == Expected.RECEIVER
                && opcode == Opcodes.INVOKESTATIC
                && Type.getInternalName(SagaFlow.class).equals(owner)
                && "()V".equals(descriptor)) {
            if ("rollback".equals(name)) {
                statements.add(new Statement(ROLLBACK));
            } else if ("awaitPayment".equals(name)) {
                addCall(Call.marker(name));
            } else {
                throw unsupported();
            }
            return;
        }
        if (expected == Expected.DISCARD && opcode == Opcodes.INVOKEVIRTUAL && "()Z".equals(descriptor)) {
            Call action = statements.get(statements.size() - 1).call;
            if (!Type.getReturnType(action.descriptor).equals(Type.getObjectType(owner))
                    || !(("java/lang/Boolean".equals(owner) && "booleanValue".equals(name))
                            || (Type.getInternalName(PaymentResult.class).equals(owner) && "isPaid".equals(name)))) {
                throw unsupported();
            }
            expected = Expected.BOOLEAN_TEST;
            return;
        }
        if (expected != Expected.CALL || (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE)) {
            throw unsupported();
        }
        addCall(new Call(field, owner, name, descriptor));
        expected = Type.getReturnType(descriptor).equals(Type.VOID_TYPE) ? Expected.RECEIVER : Expected.DISCARD;
    }

    private void addCall(Call call) {
        Statement action = new Statement(Opcodes.INVOKEVIRTUAL);
        action.call = call;
        statements.add(action);
    }

    @Override
    public void visitInsn(int opcode) {
        if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
            constant(opcode - Opcodes.ICONST_0);
        } else if (opcode == Opcodes.POP && expected == Expected.DISCARD) {
            expected = Expected.RECEIVER;
        } else if (opcode == Opcodes.RETURN && expected == Expected.RECEIVER) {
            statements.add(new Statement(END));
        } else {
            throw unsupported();
        }
    }

    private void constant(int value) {
        if (expected == Expected.RECEIVER) {
            expected = Expected.STORE;
        } else if (expected == Expected.COUNTER) {
            expected = Expected.COMPARE;
        } else {
            throw unsupported();
        }
        constant = value;
    }

    @Override
    public void visitJumpInsn(int opcode, Label label) {
        Statement branch;
        if (expected == Expected.RECEIVER && opcode == Opcodes.GOTO) {
            branch = new Statement(opcode);
            statements.add(branch);
        } else if (expected == Expected.COUNTER && opcode >= Opcodes.IFEQ && opcode <= Opcodes.IFLE) {
            branch = new Statement(opcode - Opcodes.IFEQ + Opcodes.IF_ICMPEQ, local, 0);
            statements.add(branch);
        } else if (expected == Expected.COMPARE && opcode >= Opcodes.IF_ICMPEQ && opcode <= Opcodes.IF_ICMPLE) {
            branch = new Statement(opcode, local, constant);
            statements.add(branch);
        } else if ((expected == Expected.DISCARD || expected == Expected.BOOLEAN_TEST)
                && (opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE)) {
            branch = statements.get(statements.size() - 1);
            if (expected == Expected.DISCARD && !Type.BOOLEAN_TYPE.equals(Type.getReturnType(branch.call.descriptor))) {
                throw unsupported();
            }
            branch.jumpOnTrue = opcode == Opcodes.IFNE;
        } else {
            throw unsupported();
        }
        branch.jump = label;
        branch.postIncrement = postIncrement;
        postIncrement = 0;
        expected = Expected.RECEIVER;
    }

    @Override
    public void visitLabel(Label label) {
        if (expected == Expected.RECEIVER) {
            labels.put(label, statements.size());
        }
    }

    @Override
    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
        throw unsupported();
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... args) {
        throw unsupported();
    }

    @Override
    public void visitLdcInsn(Object value) {
        if (!(value instanceof Integer)) {
            throw unsupported();
        }
        constant((Integer) value);
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
        throw unsupported();
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
        if (opcode != Opcodes.BIPUSH && opcode != Opcodes.SIPUSH) {
            throw unsupported();
        }
        constant(operand);
    }

    @Override
    public void visitIincInsn(int varIndex, int increment) {
        if (expected == Expected.COUNTER && varIndex == local && postIncrement == 0) {
            // In while (i++ < n) the comparison sees the old value, both successors see i + 1.
            postIncrement = increment;
        } else if (expected == Expected.RECEIVER && varIndex >= 2) {
            statements.add(new Statement(Opcodes.IINC, varIndex, increment));
        } else {
            throw unsupported();
        }
    }

    @Override
    public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
        throw unsupported();
    }

    @Override
    public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
        throw unsupported();
    }

    @Override
    public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
        throw unsupported();
    }
}
