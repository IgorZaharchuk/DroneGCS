cmake_minimum_required(VERSION 3.22.1)
project(dronegcs_yuv_preprocess LANGUAGES CXX)
add_library(dronegcs_yuv_preprocess SHARED yuv_preprocessor.cpp nv21_preprocessor.cpp yolo_score_reducer.cpp)
set_source_files_properties(yolo_score_reducer.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math")
# Keep SIMD arithmetic order explicit; avoid fast-math reassociation/FMA in the parity-sensitive YUV path.
set_source_files_properties(yuv_preprocessor.cpp nv21_preprocessor.cpp PROPERTIES COMPILE_OPTIONS "-fno-fast-math;-ffp-contract=off")
target_compile_features(dronegcs_yuv_preprocess PRIVATE cxx_std_17)
target_compile_options(dronegcs_yuv_preprocess PRIVATE -O3 -ffast-math -fno-exceptions -fno-rtti)
