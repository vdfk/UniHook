cmake_minimum_required(VERSION 3.22)
project(unihook_native LANGUAGES C CXX ASM)

add_library(unihook_xz STATIC
    core/xz/xz_crc32.c
    core/xz/xz_crc64.c
    core/xz/xz_dec_lzma2.c
    core/xz/xz_dec_stream.c
)
target_compile_definitions(unihook_xz PRIVATE XZ_DEC_SINGLE XZ_USE_CRC64)
target_compile_options(unihook_xz PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
set_target_properties(unihook_xz PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(unihook_resolver STATIC
    core/dart_aot.cpp
    core/elf_resolver.cpp
    core/hyos_runtime.cpp
    miuihome/miuihome_resolver.cpp
)
target_compile_features(unihook_resolver PUBLIC cxx_std_17)
target_compile_definitions(unihook_resolver PRIVATE XZ_USE_CRC64)
target_compile_options(unihook_resolver PRIVATE
    -Wall -Wextra -Werror -fvisibility=hidden -fno-exceptions -fno-rtti
    -ffunction-sections -fdata-sections)
set_target_properties(unihook_resolver PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_resolver PUBLIC unihook_xz ${CMAKE_DL_LIBS})

if(NOT ANDROID)
    add_executable(unihook_miuihome_test ../../test/cpp/miuihome_native_test.cpp)
    target_compile_features(unihook_miuihome_test PRIVATE cxx_std_17)
    target_compile_options(unihook_miuihome_test PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(unihook_miuihome_test PRIVATE unihook_resolver m)
    return()
endif()

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "UniHook HYOS native entry requires Android arm64-v8a")
endif()

target_compile_options(unihook_xz PRIVATE -mbranch-protection=standard)
target_compile_options(unihook_resolver PRIVATE -mbranch-protection=standard)

add_library(unihook_native SHARED
    core/dart_observer.S
    core/native_hook_backend.cpp
    miuihome/miuihome_hook.cpp
)
target_compile_features(unihook_native PRIVATE cxx_std_17)
target_compile_options(unihook_native PRIVATE
    -Wall -Wextra -Werror -fvisibility=hidden -fno-exceptions -fno-rtti
    -fno-threadsafe-statics -ffunction-sections -fdata-sections -mbranch-protection=standard)
target_link_options(unihook_native PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    -Wl,--gc-sections -Wl,--no-undefined -Wl,-z,max-page-size=16384 -Wl,-z,relro -Wl,-z,now)
target_link_libraries(unihook_native PRIVATE log dl unihook_resolver)
