cmake_minimum_required(VERSION 3.22)
project(haven_zerotier LANGUAGES C CXX)

# Build only the pinned C API, node and lwIP. No upstream Java SDK, port
# mapper, central management client or platform-specific executables.
get_filename_component(zt "${CMAKE_CURRENT_SOURCE_DIR}/../../../.deps/sources" ABSOLUTE)
set(node "${zt}/ext/ZeroTierOne")
set(lwip "${zt}/ext/lwip/src")
set(port "${zt}/ext/lwip-contrib/ports/unix/port")
if(NOT EXISTS "${zt}/.prepared")
    message(FATAL_ERROR "Run bash core/zerotier/fetch-deps.sh before configuring CMake")
endif()
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${zt}/.prepared")
file(GLOB stack "${lwip}/netif/*.c" "${lwip}/api/*.c" "${lwip}/core/*.c"
        "${lwip}/core/ipv4/*.c" "${lwip}/core/ipv6/*.c")
list(REMOVE_ITEM stack "${lwip}/netif/slipif.c")
file(GLOB libzt "${zt}/src/*.cpp" "${node}/node/*.cpp")
add_library(haven_zerotier_jni SHARED zerotier_jni.cpp ${libzt} ${stack}
        "${node}/osdep/OSUtils.cpp" "${port}/sys_arch.c")
set_target_properties(haven_zerotier_jni PROPERTIES CXX_STANDARD 17 CXX_VISIBILITY_PRESET hidden
        C_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)
target_compile_definitions(haven_zerotier_jni PRIVATE ZTS_DISABLE_CENTRAL_API=1
        ZT_SDK=1 OMIT_JSON_SUPPORT=1 _USING_LWIP_DEFINITIONS_=0 LWIP_NETIF_LOOPBACK=1)
target_include_directories(haven_zerotier_jni PRIVATE
        "${zt}/include" "${zt}/src" "${zt}/ext/concurrentqueue"
        "${node}" "${node}/include" "${node}/node" "${node}/osdep"
        "${node}/ext/prometheus-cpp-lite-1.0/core/include"
        "${node}/ext/prometheus-cpp-lite-1.0/simpleapi/include"
        "${lwip}/include" "${port}/include")
if(ANDROID)
    target_link_libraries(haven_zerotier_jni PRIVATE log)
else()
    find_package(JNI REQUIRED)
    target_include_directories(haven_zerotier_jni PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(haven_zerotier_jni PRIVATE pthread)
endif()
