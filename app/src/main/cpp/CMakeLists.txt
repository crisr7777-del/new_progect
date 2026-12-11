cmake_minimum_required(VERSION 3.22.1)
project(voiceclean C)

set(RN ${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/src)

add_library(voiceclean SHARED
        jni_bridge.c
        voiceclean.c
        ${RN}/denoise.c
        ${RN}/rnn.c
        ${RN}/pitch.c
        ${RN}/kiss_fft.c
        ${RN}/celt_lpc.c
        ${RN}/nnet.c
        ${RN}/nnet_default.c
        ${RN}/parse_lpcnet_weights.c
        ${RN}/rnnoise_data.c
        ${RN}/rnnoise_tables.c)

target_include_directories(voiceclean PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/include
        ${RN})

target_compile_options(voiceclean PRIVATE -O3 -ffast-math -fno-finite-math-only -w)
target_link_libraries(voiceclean m log)
# 16 KB page alignment (required for new apps on Android 15+ devices)
target_link_options(voiceclean PRIVATE "-Wl,-z,max-page-size=16384")
