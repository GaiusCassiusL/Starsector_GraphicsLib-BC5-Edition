cmake_minimum_required(VERSION 3.25)
project(graphicslib_bc5 VERSION 1.0.0 LANGUAGES CXX ISPC)

include(CTest)
find_package(JNI REQUIRED COMPONENTS JVM)
find_package(Threads REQUIRED)

set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
set(CMAKE_ISPC_HEADER_DIRECTORY "ispc_headers")
set(CMAKE_ISPC_INSTRUCTION_SETS
    "avx2-i32x8;sse4-i32x4;sse2-i32x4")

add_library(graphicslib_bc5_ispc OBJECT
    ../third_party/ispc_texcomp/kernel_bc5.ispc)

add_library(graphicslib_bc5_codec OBJECT
    ../third_party/ispc_texcomp/ispc_texcomp.cpp)

add_dependencies(graphicslib_bc5_codec graphicslib_bc5_ispc)

target_include_directories(graphicslib_bc5_codec PRIVATE
    "${CMAKE_CURRENT_BINARY_DIR}/ispc_headers"
    "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ispc_texcomp")

add_library(graphicslib_bc5 SHARED
    graphicslib_bc5_jni.cpp
    $<TARGET_OBJECTS:graphicslib_bc5_ispc>
    $<TARGET_OBJECTS:graphicslib_bc5_codec>)

target_include_directories(graphicslib_bc5 PRIVATE
    ${JNI_INCLUDE_DIRS}
    "${CMAKE_CURRENT_BINARY_DIR}/ispc_headers"
    "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ispc_texcomp")
target_link_libraries(graphicslib_bc5 PRIVATE Threads::Threads)

if(MSVC)
    target_compile_options(graphicslib_bc5_codec PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:/W4;/WX;/permissive->)
    target_compile_options(graphicslib_bc5 PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:/W4;/WX;/permissive-;/Brepro>)
    target_link_options(graphicslib_bc5 PRIVATE /Brepro)
else()
    target_compile_options(graphicslib_bc5_codec PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-Wall;-Wextra;-Wpedantic;-Werror>)
    target_compile_options(graphicslib_bc5 PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-Wall;-Wextra;-Wpedantic;-Werror>)
    target_link_options(graphicslib_bc5 PRIVATE -Wl,--build-id=none)
endif()

set_target_properties(graphicslib_bc5 PROPERTIES
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES)

install(TARGETS graphicslib_bc5
    RUNTIME DESTINATION .
    LIBRARY DESTINATION .)

if(BUILD_TESTING)
    add_executable(graphicslib_bc5_headless_test
        graphicslib_bc5_headless_test.cpp
        $<TARGET_OBJECTS:graphicslib_bc5_ispc>
        $<TARGET_OBJECTS:graphicslib_bc5_codec>)
    target_include_directories(graphicslib_bc5_headless_test PRIVATE
        ${JNI_INCLUDE_DIRS}
        "${CMAKE_CURRENT_BINARY_DIR}/ispc_headers"
        "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ispc_texcomp")
    target_link_libraries(graphicslib_bc5_headless_test PRIVATE Threads::Threads)
    if(MSVC)
        target_compile_options(graphicslib_bc5_headless_test PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:/W4;/WX;/permissive->)
    else()
        target_compile_options(graphicslib_bc5_headless_test PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-Wall;-Wextra;-Wpedantic;-Werror>)
    endif()
    add_test(NAME graphicslib_bc5_headless COMMAND graphicslib_bc5_headless_test)
endif()

option(GRAPHICSLIB_BUILD_BENCHMARKS "Build the non-acceptance native benchmark harness" OFF)
if(GRAPHICSLIB_BUILD_BENCHMARKS)
    add_executable(graphicslib_bc5_benchmark
        graphicslib_bc5_benchmark.cpp
        $<TARGET_OBJECTS:graphicslib_bc5_ispc>
        $<TARGET_OBJECTS:graphicslib_bc5_codec>)
    target_include_directories(graphicslib_bc5_benchmark PRIVATE
        ${JNI_INCLUDE_DIRS}
        "${CMAKE_CURRENT_BINARY_DIR}/ispc_headers"
        "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ispc_texcomp")
    target_link_libraries(graphicslib_bc5_benchmark PRIVATE Threads::Threads)
    if(WIN32)
        target_link_libraries(graphicslib_bc5_benchmark PRIVATE psapi)
    endif()
endif()
