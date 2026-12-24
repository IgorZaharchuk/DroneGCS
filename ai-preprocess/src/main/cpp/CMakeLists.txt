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
set(VULKAN_GMC_CORNER_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_corner_response.comp)
set(VULKAN_GMC_CORNER_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_corner_response.comp.spv)
set(VULKAN_GMC_CORNER_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_corner_response_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_CORNER_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_CORNER_SHADER} -o ${VULKAN_GMC_CORNER_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_CORNER_SPV} ${VULKAN_GMC_CORNER_HEADER} VulkanGmcCornerResponseSpirv
    DEPENDS ${VULKAN_GMC_CORNER_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)

set(VULKAN_GMC_HALF_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_half_gray.comp)
set(VULKAN_GMC_HALF_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_half_gray.comp.spv)
set(VULKAN_GMC_HALF_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_half_gray_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_HALF_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_HALF_SHADER} -o ${VULKAN_GMC_HALF_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_HALF_SPV} ${VULKAN_GMC_HALF_HEADER} VulkanGmcHalfGraySpirv
    DEPENDS ${VULKAN_GMC_HALF_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_GMC_COMPACT_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_corner_compact.comp)
set(VULKAN_GMC_COMPACT_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_corner_compact.comp.spv)
set(VULKAN_GMC_COMPACT_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_corner_compact_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_COMPACT_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_COMPACT_SHADER} -o ${VULKAN_GMC_COMPACT_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_COMPACT_SPV} ${VULKAN_GMC_COMPACT_HEADER} VulkanGmcCornerCompactSpirv
    DEPENDS ${VULKAN_GMC_COMPACT_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_GMC_PYRDOWN_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_pyrdown.comp)
set(VULKAN_GMC_PYRDOWN_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_pyrdown.comp.spv)
set(VULKAN_GMC_PYRDOWN_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_pyrdown_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_PYRDOWN_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_PYRDOWN_SHADER} -o ${VULKAN_GMC_PYRDOWN_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_PYRDOWN_SPV} ${VULKAN_GMC_PYRDOWN_HEADER} VulkanGmcPyrdownSpirv
    DEPENDS ${VULKAN_GMC_PYRDOWN_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_GMC_SCHARR_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_scharr.comp)
set(VULKAN_GMC_SCHARR_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_scharr.comp.spv)
set(VULKAN_GMC_SCHARR_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_scharr_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_SCHARR_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_SCHARR_SHADER} -o ${VULKAN_GMC_SCHARR_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_SCHARR_SPV} ${VULKAN_GMC_SCHARR_HEADER} VulkanGmcScharrSpirv
    DEPENDS ${VULKAN_GMC_SCHARR_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)

set(VULKAN_GMC_SORT_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_candidate_sort.comp)
set(VULKAN_GMC_SORT_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_sort.comp.spv)
set(VULKAN_GMC_SORT_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_sort_spv.h)
add_custom_command(OUTPUT ${VULKAN_GMC_SORT_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_SORT_SHADER} -o ${VULKAN_GMC_SORT_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py ${VULKAN_GMC_SORT_SPV} ${VULKAN_GMC_SORT_HEADER} VulkanGmcCandidateSortSpirv
    DEPENDS ${VULKAN_GMC_SORT_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py VERBATIM)

set(VULKAN_GMC_SORT_LOCAL_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_candidate_sort_local.comp)
set(VULKAN_GMC_SORT_LOCAL_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_sort_local.comp.spv)
set(VULKAN_GMC_SORT_LOCAL_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_sort_local_spv.h)
add_custom_command(OUTPUT ${VULKAN_GMC_SORT_LOCAL_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_SORT_LOCAL_SHADER} -o ${VULKAN_GMC_SORT_LOCAL_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py ${VULKAN_GMC_SORT_LOCAL_SPV} ${VULKAN_GMC_SORT_LOCAL_HEADER} VulkanGmcCandidateSortLocalSpirv
    DEPENDS ${VULKAN_GMC_SORT_LOCAL_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py VERBATIM)
set(VULKAN_GMC_SELECT_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_candidate_select.comp)
set(VULKAN_GMC_SELECT_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_select.comp.spv)
set(VULKAN_GMC_SELECT_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_candidate_select_spv.h)
add_custom_command(OUTPUT ${VULKAN_GMC_SELECT_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_SELECT_SHADER} -o ${VULKAN_GMC_SELECT_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py ${VULKAN_GMC_SELECT_SPV} ${VULKAN_GMC_SELECT_HEADER} VulkanGmcCandidateSelectSpirv
    DEPENDS ${VULKAN_GMC_SELECT_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py VERBATIM)

set(VULKAN_GMC_LK_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_lk.comp)
set(VULKAN_GMC_LK_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk.comp.spv)
set(VULKAN_GMC_LK_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_LK_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_GMC_LK_SHADER} -o ${VULKAN_GMC_LK_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_LK_SPV} ${VULKAN_GMC_LK_HEADER} VulkanGmcLkSpirv
    DEPENDS ${VULKAN_GMC_LK_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_GMC_LK_32_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_32.comp.spv)
set(VULKAN_GMC_LK_32_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_32_spv.h)
add_custom_command(OUTPUT ${VULKAN_GMC_LK_32_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O -DGMC_LK_LOCAL_SIZE=32 ${VULKAN_GMC_LK_SHADER} -o ${VULKAN_GMC_LK_32_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py ${VULKAN_GMC_LK_32_SPV} ${VULKAN_GMC_LK_32_HEADER} VulkanGmcLk32Spirv
    DEPENDS ${VULKAN_GMC_LK_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py VERBATIM)
set(VULKAN_GMC_LK_128_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_128.comp.spv)
set(VULKAN_GMC_LK_128_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_128_spv.h)
add_custom_command(OUTPUT ${VULKAN_GMC_LK_128_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O -DGMC_LK_LOCAL_SIZE=128 ${VULKAN_GMC_LK_SHADER} -o ${VULKAN_GMC_LK_128_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py ${VULKAN_GMC_LK_128_SPV} ${VULKAN_GMC_LK_128_HEADER} VulkanGmcLk128Spirv
    DEPENDS ${VULKAN_GMC_LK_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py VERBATIM)

set(VULKAN_GMC_LK_SUBGROUP_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_gmc_lk_subgroup.comp)
set(VULKAN_GMC_LK_SUBGROUP_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_subgroup.comp.spv)
set(VULKAN_GMC_LK_SUBGROUP_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_gmc_lk_subgroup_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_GMC_LK_SUBGROUP_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.1 -O ${VULKAN_GMC_LK_SUBGROUP_SHADER} -o ${VULKAN_GMC_LK_SUBGROUP_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_GMC_LK_SUBGROUP_SPV} ${VULKAN_GMC_LK_SUBGROUP_HEADER} VulkanGmcLkSubgroupSpirv
    DEPENDS ${VULKAN_GMC_LK_SUBGROUP_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)
set(VULKAN_VIDEO_VERTEX_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_video.vert)
set(VULKAN_VIDEO_VERTEX_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_video.vert.spv)
set(VULKAN_VIDEO_VERTEX_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_video_vertex_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_VIDEO_VERTEX_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_VIDEO_VERTEX_SHADER} -o ${VULKAN_VIDEO_VERTEX_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_VIDEO_VERTEX_SPV} ${VULKAN_VIDEO_VERTEX_HEADER} VulkanVideoVertexSpirv
    DEPENDS ${VULKAN_VIDEO_VERTEX_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)

set(VULKAN_VIDEO_FRAGMENT_SHADER ${CMAKE_CURRENT_SOURCE_DIR}/shaders/vulkan_video.frag)
set(VULKAN_VIDEO_FRAGMENT_SPV ${CMAKE_CURRENT_BINARY_DIR}/vulkan_video.frag.spv)
set(VULKAN_VIDEO_FRAGMENT_HEADER ${CMAKE_CURRENT_BINARY_DIR}/vulkan_video_fragment_spv.h)
add_custom_command(
    OUTPUT ${VULKAN_VIDEO_FRAGMENT_HEADER}
    COMMAND ${GLSLC_EXECUTABLE} --target-env=vulkan1.0 -O ${VULKAN_VIDEO_FRAGMENT_SHADER} -o ${VULKAN_VIDEO_FRAGMENT_SPV}
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
            ${VULKAN_VIDEO_FRAGMENT_SPV} ${VULKAN_VIDEO_FRAGMENT_HEADER} VulkanVideoFragmentSpirv
    DEPENDS ${VULKAN_VIDEO_FRAGMENT_SHADER} ${CMAKE_CURRENT_SOURCE_DIR}/../../../../scripts/embed_spirv.py
    VERBATIM
)

add_custom_target(dronegcs_vulkan_shaders DEPENDS ${VULKAN_SMOKE_HEADER} ${VULKAN_YUV_HEADER} ${VULKAN_GMC_CORNER_HEADER} ${VULKAN_GMC_HALF_HEADER} ${VULKAN_GMC_COMPACT_HEADER} ${VULKAN_GMC_SORT_HEADER} ${VULKAN_GMC_SORT_LOCAL_HEADER} ${VULKAN_GMC_SELECT_HEADER} ${VULKAN_GMC_PYRDOWN_HEADER} ${VULKAN_GMC_SCHARR_HEADER} ${VULKAN_GMC_LK_HEADER} ${VULKAN_GMC_LK_32_HEADER} ${VULKAN_GMC_LK_128_HEADER} ${VULKAN_GMC_LK_SUBGROUP_HEADER} ${VULKAN_VIDEO_VERTEX_HEADER} ${VULKAN_VIDEO_FRAGMENT_HEADER})

add_library(dronegcs_yuv_preprocess SHARED yuv_preprocessor.cpp yolo_score_reducer.cpp vulkan_compute_backend.cpp vulkan_yuv_preprocessor.cpp vulkan_video_presentation_probe.cpp)
add_dependencies(dronegcs_yuv_preprocess dronegcs_vulkan_shaders)
target_include_directories(dronegcs_yuv_preprocess PRIVATE ${CMAKE_CURRENT_BINARY_DIR})
set_source_files_properties(yolo_score_reducer.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
# This source relies on std::isfinite guards; fast-math may legally fold them away.
set_source_files_properties(vulkan_yuv_preprocessor.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
# Keep SIMD arithmetic order explicit; avoid fast-math reassociation/FMA in the parity-sensitive YUV path.
set_source_files_properties(yuv_preprocessor.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math;-ffp-contract=off")
target_compile_features(dronegcs_yuv_preprocess PRIVATE cxx_std_20)
target_compile_options(dronegcs_yuv_preprocess PRIVATE -O3 -ffast-math -fno-exceptions -fno-rtti)

find_library(ANDROID_LIB android)
find_library(VULKAN_LIB vulkan)
target_link_libraries(dronegcs_yuv_preprocess PRIVATE ${ANDROID_LIB} ${VULKAN_LIB})

# LiteRT's prebuilt Android runtime in this qualification setup is arm64-v8a.
# Keep the existing native preprocessing library available for other ABIs,
# but compile/link the LiteRT C++ integration only for the target Fold 7 ABI.
if(ANDROID_ABI STREQUAL "arm64-v8a" AND
   DEFINED LITERT_CC_SDK_DIR AND
   EXISTS "${LITERT_CC_SDK_DIR}/CMakeLists.txt")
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
    set(FLATBUFFERS_BUILD_FLATLIB ON CACHE BOOL "" FORCE)
    FetchContent_Declare(
        flatbuffers
        GIT_REPOSITORY https://github.com/google/flatbuffers.git
        GIT_TAG v25.2.10
        GIT_SHALLOW TRUE
    )
    FetchContent_MakeAvailable(flatbuffers)

    # The LiteRT SDK expects package-config files. The dependency targets above
    # are already built for this NDK toolchain, so expose those targets through
    # minimal config packages rather than discovering host system libraries.
    set(LITERT_DEPENDENCY_CONFIG_DIR "${CMAKE_CURRENT_BINARY_DIR}/litert_dependency_configs")
    file(MAKE_DIRECTORY "${LITERT_DEPENDENCY_CONFIG_DIR}/absl")
    file(MAKE_DIRECTORY "${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers")
    file(WRITE "${LITERT_DEPENDENCY_CONFIG_DIR}/absl/abslConfig.cmake"
        "set(absl_FOUND TRUE)\n")
    file(WRITE "${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers/FlatBuffersConfig.cmake"
        "set(FlatBuffers_FOUND TRUE)\n")
    set(absl_DIR "${LITERT_DEPENDENCY_CONFIG_DIR}/absl" CACHE PATH "" FORCE)
    set(FlatBuffers_DIR "${LITERT_DEPENDENCY_CONFIG_DIR}/FlatBuffers" CACHE PATH "" FORCE)

    add_subdirectory("${LITERT_CC_SDK_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/litert_cc_sdk" EXCLUDE_FROM_ALL)
    target_compile_definitions(dronegcs_yuv_preprocess PRIVATE
        DRONEGCS_HAS_LITERT_CPP=1
    )
    target_link_libraries(dronegcs_yuv_preprocess PRIVATE litert_cc_api)
else()
    target_compile_definitions(dronegcs_yuv_preprocess PRIVATE DRONEGCS_HAS_LITERT_CPP=0)
endif()
