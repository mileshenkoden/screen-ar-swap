cmake_minimum_required(VERSION 3.22.1)
project(screenar_apriltag C CXX)

set(APRILTAG_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/apriltag")

set(APRILTAG_SOURCES
    ${APRILTAG_DIR}/apriltag.c
    ${APRILTAG_DIR}/apriltag_quad_thresh.c
    ${APRILTAG_DIR}/tag25h9.c
    ${APRILTAG_DIR}/common/g2d.c
    ${APRILTAG_DIR}/common/getopt.c
    ${APRILTAG_DIR}/common/homography.c
    ${APRILTAG_DIR}/common/image_u8.c
    ${APRILTAG_DIR}/common/image_u8_parallel.c
    ${APRILTAG_DIR}/common/image_u8x3.c
    ${APRILTAG_DIR}/common/image_u8x4.c
    ${APRILTAG_DIR}/common/matd.c
    ${APRILTAG_DIR}/common/pam.c
    ${APRILTAG_DIR}/common/pjpeg-idct.c
    ${APRILTAG_DIR}/common/pjpeg.c
    ${APRILTAG_DIR}/common/pnm.c
    ${APRILTAG_DIR}/common/pthreads_cross.c
    ${APRILTAG_DIR}/common/string_util.c
    ${APRILTAG_DIR}/common/svd22.c
    ${APRILTAG_DIR}/common/time_util.c
    ${APRILTAG_DIR}/common/unionfind.c
    ${APRILTAG_DIR}/common/workerpool.c
    ${APRILTAG_DIR}/common/zarray.c
    ${APRILTAG_DIR}/common/zhash.c
    ${APRILTAG_DIR}/common/zmaxheap.c
)

add_library(screenar_apriltag SHARED
    apriltag_jni.cpp
    klt_tracker.cpp
    ${APRILTAG_SOURCES}
)

target_include_directories(screenar_apriltag PRIVATE
    ${APRILTAG_DIR}
    ${APRILTAG_DIR}/common
)

target_compile_options(screenar_apriltag PRIVATE -O3 -ffast-math -Wno-unused-parameter)

find_library(log-lib log)
target_link_libraries(screenar_apriltag ${log-lib} m)
