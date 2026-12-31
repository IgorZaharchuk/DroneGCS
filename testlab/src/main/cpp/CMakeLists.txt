cmake_minimum_required(VERSION 3.22.1)
project(dronegcs_testlab_hwc LANGUAGES CXX)

add_library(dronegcs_testlab_hwc SHARED HwcBufferWriter.cpp SurfaceControlVideoWriter.cpp)
target_compile_features(dronegcs_testlab_hwc PRIVATE cxx_std_20)

find_library(android-lib android)
find_library(log-lib log)

target_link_libraries(dronegcs_testlab_hwc PRIVATE ${android-lib} ${log-lib})
