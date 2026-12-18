    .text
    // ARM64 Dart AOT trampoline for DBRepositoryManager::isGuest() in com.casio.wac_app.
    // Returns Dart `false` (x22 + 0x30) ONLY when called from the allowlisted watch-management
    // sites (PlusIconButtonWidget onTap closure, NoMyWatchHomeWidget._onTapRegister, and
    // _TabNavigationBarState::initState so MyWatchView renders registered guest watches instead of
    // forcing NoWatchWidget); all other callers fall through untouched to the original isGuest().
    //
    // Register invariants (Dart AOT arm64 compressed-pointers):
    // - x16, x17: scratch (TMP / TMP2)
    // - x22: Dart NULL object (true = x22 + 0x20, false = x22 + 0x30; verified by resolver)
    // - x30 (LR): return PC in libapp.so immediately following `bl DBRepositoryManager::isGuest`
    // - Preserves all Dart callee-saved and argument registers (x1, x15, x22, x26, x27, x28, x29, x30).

    .p2align 2
    .global UniHookCasioWacIsGuestTrampoline
    .hidden UniHookCasioWacIsGuestTrampoline
    .type UniHookCasioWacIsGuestTrampoline, %function
UniHookCasioWacIsGuestTrampoline:
    bti c
    adrp x16, unihook_casiowac_return_addrs
    add x16, x16, :lo12:unihook_casiowac_return_addrs
    ldr x17, [x16, #0]
    cmp x30, x17
    b.eq .Lreturn_false
    ldr x17, [x16, #8]
    cmp x30, x17
    b.eq .Lreturn_false
    ldr x17, [x16, #16]
    cmp x30, x17
    b.eq .Lreturn_false
    adrp x16, unihook_casiowac_is_guest_original
    add x16, x16, :lo12:unihook_casiowac_is_guest_original
    ldr x16, [x16]
    br x16
.Lreturn_false:
    add x0, x22, #0x30
    ret
    .size UniHookCasioWacIsGuestTrampoline, .-UniHookCasioWacIsGuestTrampoline

    // ARM64 Dart AOT trampoline for DeviceExtension.isConnecting(device) in com.casio.wac_app.
    // Prevents a guest-mode NullCastError crash in _WatchInfoDetailConnectStateState::_connectStateLabel
    // when the watch is connected and `user` (from UserRepository.getFromHive()) is NULL:
    //   if (device.isConnecting && watchNumber != null && user!.healthInfoPolicy != null && ...)
    // ONLY when called from that exact verified callsite AND the closure-context `user` field is
    // Dart NULL (w22), returns Dart `false` (x22 + 0x30) so the sports LogImportButtonWidget check
    // is skipped and the connected watch detail UI renders normally.
    // All other callers and all logged-in users (user != NULL) execute the original function.
    .p2align 2
    .global UniHookCasioWacIsConnectingTrampoline
    .hidden UniHookCasioWacIsConnectingTrampoline
    .type UniHookCasioWacIsConnectingTrampoline, %function
UniHookCasioWacIsConnectingTrampoline:
    bti c
    adrp x16, unihook_casiowac_connect_label_ret_addr
    add x16, x16, :lo12:unihook_casiowac_connect_label_ret_addr
    ldr x17, [x16]
    cmp x30, x17
    b.ne .Lis_connecting_orig
    adrp x16, unihook_casiowac_connect_user_field_off
    add x16, x16, :lo12:unihook_casiowac_connect_user_field_off
    ldr x17, [x16]
    add x16, x3, x17
    ldr w16, [x16]
    cmp w16, w22
    b.ne .Lis_connecting_orig
    add x0, x22, #0x30
    ret
.Lis_connecting_orig:
    adrp x16, unihook_casiowac_is_connecting_original
    add x16, x16, :lo12:unihook_casiowac_is_connecting_original
    ldr x16, [x16]
    br x16
    .size UniHookCasioWacIsConnectingTrampoline, .-UniHookCasioWacIsConnectingTrampoline

    .section .note.GNU-stack,"",%progbits
