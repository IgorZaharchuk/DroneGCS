#pragma once
#include <jni.h>
#include <cstdint>
extern "C" bool dronegcs_preprocess_yuv420(
const uint8_t*,jint,jint,jlong,jint,jint,const uint8_t*,jint,jint,jlong,jint,jint,
const uint8_t*,jint,jint,jlong,jint,jint,jint,jint,jint,float*,jint,jint,float,bool);
