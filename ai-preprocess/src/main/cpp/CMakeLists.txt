cmake_minimum_required(VERSION 3.22.1)
project(dronegcs_yuv_preprocess LANGUAGES CXX)

find_program(GLSLC_EXECUTABLE glslc REQUIRED)
find_package(Python3 REQUIRED COMPONENTS Interpreter)
set(VULKAN_SMOKE_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_smoke.comp)
set(VULKAN_YUV_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_yuv.comp)
set(VULKAN_YUV_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_yuv.comp.spv)
set(VULKAN_YUV_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_yuv_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_YUV_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_YUV_SHADER} -o ${VULKAN_YUV_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_YUV_SPV} ${VULKAN_YUV_HEADER} VulkanYuvShaderSpirv
    DEPENDS ${VULKAN_YUV_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_SMOKE_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_smoke.comp.spv)
set(VULKAN_SMOKE_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_smoke_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_SMOKE_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_SMOKE_SHADER} -o ${VULKAN_SMOKE_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_SMOKE_SPV} ${VULKAN_SMOKE_HEADER}
    DEPENDS ${VULKAN_SMOKE_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
add_custom_target(dronegcs_vulkan_shaders DEPENDS ${VULKAN_SMOKE_HEADER} ${VULKAN_YUV_HEADER})

add_library(dronegcs_yuv_preprocess SHARED yuv_preprocessor.cpp nv21_preprocessor.cpp yolo_score_reducer.cpp vulkan_compute_backend.cpp vulkan_yuv_preprocessor.cpp)
add_dependencies(dronegcs_yuv_preprocess dronegcs_vulkan_shaders)
target_include_directories(dronegcs_yuv_preprocess PRIVATE ${CMAKE_CURRENT_BINARY_DIR})
set_source_files_properties(yolo_score_reducer.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
# Keep SIMD arithmetic order explicit; avoid fast-math reassociation/FMA in the parity-sensitive YUV path.
set_source_files_properties(yuv_preprocessor.cpp nv21_preprocessor.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math;-ffp-contract=off")
target_compile_features(dronegcs_yuv_preprocess PRIVATE cxx_std_20)
target_compile_options(dronegcs_yuv_preprocess PRIVATE -O3 -ffast-math -fno-exceptions -fno-rtti)

find_library(ANDROID_LIB android)
find_library(VULKAN_LIB vulkan)
target_link_libraries(dronegcs_yuv_preprocess PRIVATE ${ANDROID_LIB} ${VULKAN_LIB})

# Optional LiteRT C++ SDK: Test Lab's integrated Vulkan -> FastRPC -> HTP
# qualification. Production Kotlin LiteRT remains unchanged until this path is
# verified on-device.
if(DEFINED LITERT_CC_SDK_DIR AND EXISTS "${LITERT_CC_SDK_DIR}/CMakeLists.txt")
    # LiteRT's C++ SDK consumes Abseil and FlatBuffers CMake packages. Build
    # both for the active Android NDK toolchain, never link host-architecture
    # system packages into the arm64-v8a native library.
    include(FetchContent)
    set(ABSL_PROPAGATE_CXX_STD ON CACHE BOOL "" FORCE)
    FetchContent_Declare(
        abseil
        GIT_REPOSITORY https://github.com/abseil/abseil-cpp.git
        GIT_TAG 20250127.0
        GIT_SHALLOW TRUE
    )
    FetchContent_MakeAvailable(abseil)
    set(absl_DIR "${abseil_BINARY_DIR}" CACHE PATH "" FORCE)

    set(FLATBUFFERS_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(FLATBUFFERS_BUILD_FLATC OFF CACHE BOOL "" FORCE)
    set(FLATBUFFERS_BUILD_GRPCTEST OFF CACHE BOOL "" FORCE)
    FetchContent_Declare(
        flatbuffers
        GIT_REPOSITORY https://github.com/google/flatbuffers.git
        GIT_TAG v25.2.10
        GIT_SHALLOW TRUE
    )
    FetchContent_MakeAvailable(flatbuffers)
    set(FLATBUFFERS_BUILD_FLATLIB ON CACHE BOOL "" FORCE)
    if(TARGET flatbuffers AND NOT TARGET flatbuffers::flatbuffers)
        add_library(flatbuffers::flatbuffers ALIAS flatbuffers)
    endif()

    # The LiteRT SDK expects package-config files. The dependency targets above
    # are already built for this NDK toolchain, so expose those targets through
    # minimal config packages rather than discovering host system libraries.
    set(LITERT_DEPENDENCY_CONFIG_DIR "\${CMAKE_CURRENT_BINARY_DIR}/litert_dependency_configs")
    file(MAKE_DIRECTORY "\${LITERT_DEPENDENCY_CONFIG_DIR}/absl")
    file(MAKE_DIRECTORY "\${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers")
    file(WRITE "\${LITERT_DEPENDENCY_CONFIG_DIR}/absl/abslConfig.cmake"
        "set(absl_FOUND TRUE)\n")
    file(WRITE "\${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers/FlatBuffersConfig.cmake"
        "set(FlatBuffers_FOUND TRUE)\n")
    set(absl_DIR "\${LITERT_DEPENDENCY_CONFIG_DIR}/absl" CACHE PATH "" FORCE)
    set(FlatBuffers_DIR "\${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers" CACHE PATH "" FORCE)

    add_subdirectory("${LITERT_CC_SDK_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/litert_cc_sdk" EXCLUDE_FROM_ALL)
    target_compile_definitions(dronegcs_yuv_preprocess PRIVATE
        DRONEGCS_HAS_LITERT_CPP=1
        LITERT_HAS_FASTRPC_SUPPORT=1
    )
    target_link_libraries(dronegcs_yuv_preprocess PRIVATE litert_cc_api)
else()
    target_compile_definitions(dronegcs_yuv_preprocess PRIVATE DRONEGCS_HAS_LITERT_CPP=0)
endif()
