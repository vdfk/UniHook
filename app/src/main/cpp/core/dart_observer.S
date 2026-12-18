    .text
    // Reusable ARM64 Dart AOT observer trampoline.
    // X15 is Dart's stack pointer; we preserve X15 and the entire integer + SIMD/FP register file
    // on the native SP before calling UniHookObserveDart(const uint64_t *regs, uint32_t slot).
    // The observer callback MUST be lock-free, allocation-free, and never re-enter Dart/VM/Binder.

    .macro unihook_save_context
    sub sp, sp, #0x320
    stp x0, x1, [sp, #0x00]
    stp x2, x3, [sp, #0x10]
    stp x4, x5, [sp, #0x20]
    stp x6, x7, [sp, #0x30]
    stp x8, x9, [sp, #0x40]
    stp x10, x11, [sp, #0x50]
    stp x12, x13, [sp, #0x60]
    stp x14, x15, [sp, #0x70]
    stp x16, x17, [sp, #0x80]
    stp x18, x19, [sp, #0x90]
    stp x20, x21, [sp, #0xa0]
    stp x22, x23, [sp, #0xb0]
    stp x24, x25, [sp, #0xc0]
    stp x26, x27, [sp, #0xd0]
    stp x28, x29, [sp, #0xe0]
    str x30, [sp, #0xf0]
    mrs x16, nzcv
    str x16, [sp, #0xf8]
    stp q0, q1, [sp, #0x100]
    stp q2, q3, [sp, #0x120]
    stp q4, q5, [sp, #0x140]
    stp q6, q7, [sp, #0x160]
    stp q8, q9, [sp, #0x180]
    stp q10, q11, [sp, #0x1a0]
    stp q12, q13, [sp, #0x1c0]
    stp q14, q15, [sp, #0x1e0]
    stp q16, q17, [sp, #0x200]
    stp q18, q19, [sp, #0x220]
    stp q20, q21, [sp, #0x240]
    stp q22, q23, [sp, #0x260]
    stp q24, q25, [sp, #0x280]
    stp q26, q27, [sp, #0x2a0]
    stp q28, q29, [sp, #0x2c0]
    stp q30, q31, [sp, #0x2e0]
    mrs x16, fpcr
    mrs x17, fpsr
    str x16, [sp, #0x300]
    str x17, [sp, #0x308]
    .endm

    .macro unihook_restore_context
    ldr x16, [sp, #0x300]
    ldr x17, [sp, #0x308]
    msr fpcr, x16
    msr fpsr, x17
    ldp q0, q1, [sp, #0x100]
    ldp q2, q3, [sp, #0x120]
    ldp q4, q5, [sp, #0x140]
    ldp q6, q7, [sp, #0x160]
    ldp q8, q9, [sp, #0x180]
    ldp q10, q11, [sp, #0x1a0]
    ldp q12, q13, [sp, #0x1c0]
    ldp q14, q15, [sp, #0x1e0]
    ldp q16, q17, [sp, #0x200]
    ldp q18, q19, [sp, #0x220]
    ldp q20, q21, [sp, #0x240]
    ldp q22, q23, [sp, #0x260]
    ldp q24, q25, [sp, #0x280]
    ldp q26, q27, [sp, #0x2a0]
    ldp q28, q29, [sp, #0x2c0]
    ldp q30, q31, [sp, #0x2e0]
    ldr x16, [sp, #0xf8]
    msr nzcv, x16
    ldp x0, x1, [sp, #0x00]
    ldp x2, x3, [sp, #0x10]
    ldp x4, x5, [sp, #0x20]
    ldp x6, x7, [sp, #0x30]
    ldp x8, x9, [sp, #0x40]
    ldp x10, x11, [sp, #0x50]
    ldp x12, x13, [sp, #0x60]
    ldp x14, x15, [sp, #0x70]
    ldp x16, x17, [sp, #0x80]
    ldp x18, x19, [sp, #0x90]
    ldp x20, x21, [sp, #0xa0]
    ldp x22, x23, [sp, #0xb0]
    ldp x24, x25, [sp, #0xc0]
    ldp x26, x27, [sp, #0xd0]
    ldp x28, x29, [sp, #0xe0]
    ldr x30, [sp, #0xf0]
    add sp, sp, #0x320
    .endm

    .macro unihook_dart_observer name, index, consumable=0
    .p2align 2
    .global \name
    .hidden \name
    .type \name, %function
\name:
    bti c
    unihook_save_context
    mov x0, sp
    mov x1, #\index
    bl UniHookObserveDart
    .if \consumable
    cbnz w0, .Lconsume\@
    .endif
    unihook_restore_context
    adrp x16, unihook_dart_originals
    add x16, x16, :lo12:unihook_dart_originals
    ldr x16, [x16, #(\index * 8)]
    br x16
    .if \consumable
.Lconsume\@:
    unihook_restore_context
    // Only void Dart closures may be consumed; X22 holds Dart's null object.
    mov x0, x22
    ret
    .endif
    .size \name, .-\name
    .endm

    unihook_dart_observer UniHookDartSlot0, 0, 0
    unihook_dart_observer UniHookDartSlot1, 1, 0
    unihook_dart_observer UniHookDartSlot2, 2, 1
    unihook_dart_observer UniHookDartSlot3, 3, 0
    unihook_dart_observer UniHookDartSlot4, 4, 0
    unihook_dart_observer UniHookDartSlot5, 5, 1
    unihook_dart_observer UniHookDartSlot6, 6, 0

    .section .note.GNU-stack,"",%progbits
