# SPIKE: native USB monitor-mode probe (devourer + libusb, both built from
# source at pinned submodule commits). Throwaway feasibility code — see
# usbmon/UsbMonitorNative.kt.
cmake_minimum_required(VERSION 3.22.1)
project(whyfiusb C CXX)

# --- libusb 1.0.27 (LGPL-2.1), source list from libusb/android/jni/libusb.mk
set(LIBUSB ${CMAKE_SOURCE_DIR}/libusb)
add_library(usb1 STATIC
        ${LIBUSB}/libusb/core.c
        ${LIBUSB}/libusb/descriptor.c
        ${LIBUSB}/libusb/hotplug.c
        ${LIBUSB}/libusb/io.c
        ${LIBUSB}/libusb/sync.c
        ${LIBUSB}/libusb/strerror.c
        ${LIBUSB}/libusb/os/linux_usbfs.c
        ${LIBUSB}/libusb/os/events_posix.c
        ${LIBUSB}/libusb/os/threads_posix.c
        ${LIBUSB}/libusb/os/linux_netlink.c)
target_include_directories(usb1 PRIVATE ${LIBUSB}/android ${LIBUSB}/libusb/os)
target_include_directories(usb1 PUBLIC ${LIBUSB}/libusb)
target_compile_options(usb1 PRIVATE -pthread)
target_link_libraries(usb1 PUBLIC log)

# --- devourer (GPL-2.0), upstream master (std::jthread via
# -fexperimental-library below). Generation-agnostic core + Jaguar1
# (RTL8812AU / 8811AU / 8821AU) + RTL8814AU. Lists mirror devourer/CMakeLists.txt's
# add_library(devourer ...) core and if(DEVOURER_JAGUAR1) groups; its own
# CMakeLists can't be used directly because it resolves libusb via
# pkg-config, which the NDK build doesn't have.
set(DVR ${CMAKE_SOURCE_DIR}/devourer)

# whyfi: 0bda:0811 belongs in is_rtl8821a_pid(). Linux rtw88 (rtw8821au.c)
# maps it to rtw8821a_hw_spec, and on a real 0bda:0811 stick the 8812
# power-on flow left the chip stuck in CARDEMU (REG_SYS_CLKR=0x30,
# REG_CR=0xEA). Compiled from a patched copy so the submodule stays clean
# and a fresh checkout gets the fix without a manual step.
set(DVR_EEPROM ${DVR}/src/jaguar1/EepromManager.cpp)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${DVR_EEPROM})
file(READ ${DVR_EEPROM} DVR_EEPROM_SRC)
string(FIND "${DVR_EEPROM_SRC}" "  case 0x0BDA0820:\n" DVR_EEPROM_ANCHOR)
if(DVR_EEPROM_ANCHOR EQUAL -1)
    message(FATAL_ERROR "devourer EepromManager.cpp changed: 0bda:0811 anchor not found")
endif()
string(REPLACE "  case 0x0BDA0820:\n" "  case 0x0BDA0811:\n  case 0x0BDA0820:\n"
        DVR_EEPROM_SRC "${DVR_EEPROM_SRC}")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/EepromManager.cpp "${DVR_EEPROM_SRC}")

# whyfi: on 2.4 GHz every signal value read -82 dBm (user's missions,
# 2026-12-20): devourer passes only gain_trsw from the 8812 PHY status, but
# for CCK frames (1/2/5.5/11 Mbps) Realtek takes the power from the CCK AGC
# report (cfosho[0]: LNA and VGA index), and pwdb_all is the OFDM total. The
# patched copy hands both on in fields unused on Jaguar1: ppdu_type (0xff on
# pre-AX chips) = CCK AGC report, evm[2] (rxevm_cd, 0 on 8812/8811) =
# pwdb_all. whyfiusb.cpp's frameRssi() reads them.
set(DVR_PARSER ${DVR}/src/jaguar1/FrameParser.cpp)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${DVR_PARSER})
file(READ ${DVR_PARSER} DVR_PARSER_SRC)
set(DVR_PARSER_ANCHOR "      ret.back().RxAtrib.cfo_tail = driver_data.cfotail[0];\n")
string(FIND "${DVR_PARSER_SRC}" "${DVR_PARSER_ANCHOR}" DVR_PARSER_POS)
if(DVR_PARSER_POS EQUAL -1)
    message(FATAL_ERROR "devourer FrameParser.cpp changed: cfo_tail anchor not found")
endif()
string(REPLACE "${DVR_PARSER_ANCHOR}"
        "${DVR_PARSER_ANCHOR}      ret.back().RxAtrib.ppdu_type = static_cast<uint8_t>(driver_data.cfosho[0]);\n      ret.back().RxAtrib.evm[2] = static_cast<int8_t>(driver_data.pwdb_all);\n"
        DVR_PARSER_SRC "${DVR_PARSER_SRC}")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/FrameParser.cpp "${DVR_PARSER_SRC}")

# --- Kestrel (RTL8852BU/8832BU, Wi-Fi 6) — added for the ZeroCD stick of bench
# report 2026-12-22 (35bc:0108, TX20U Nano, C8852B). Mirrors devourer's own
# CMakeLists (DEVOURER_KESTREL + DEVOURER_KESTREL_8852B groups): the mac_ax
# C++ plane in src/kestrel joins the devourer lib, while Realtek's verbatim
# halbb/halrf G6 C compiles behind the glue as OBJECT libs with warnings
# silenced (vendored verbatim; audit noise, not ours — see devourer docs).
file(GLOB KESTREL_HALBB_C ${DVR}/hal/halbb/g6/vendor/*.c)
file(GLOB _halbb_8852b ${DVR}/hal/halbb/g6/vendor/halbb_8852b/*.c)
list(APPEND KESTREL_HALBB_C ${_halbb_8852b})
add_library(kestrel_halbb OBJECT
        ${KESTREL_HALBB_C}
        ${DVR}/hal/halbb/g6/kestrel_halbb_glue.c
        ${DVR}/hal/halbb/g6/kestrel_halbb_helpers.c)
set_target_properties(kestrel_halbb PROPERTIES C_STANDARD 11 POSITION_INDEPENDENT_CODE ON)
target_include_directories(kestrel_halbb PRIVATE
        ${DVR}/hal/halbb ${DVR}/hal/halbb/g6
        ${DVR}/hal/halbb/g6/vendor
        ${DVR}/hal/halbb/g6/vendor/halbb_8852b ${DVR}/hal/halbb/g6/vendor/halbb_8852c)
target_compile_definitions(kestrel_halbb PRIVATE
        CONFIG_RTL8852B=1 BB_8852B_SUPPORT=1 PLATFOM_IS_LITTLE_ENDIAN=1)
target_compile_options(kestrel_halbb PRIVATE -w -ffunction-sections -fdata-sections)

file(GLOB KESTREL_HALRF_C ${DVR}/hal/halrf/g6/vendor/*.c)
file(GLOB _halrf_8852b ${DVR}/hal/halrf/g6/vendor/halrf_8852b/*.c)
list(APPEND KESTREL_HALRF_C ${_halrf_8852b})
add_library(kestrel_halrf OBJECT
        ${KESTREL_HALRF_C}
        ${DVR}/hal/halrf/g6/kestrel_halrf_glue.c
        ${DVR}/hal/halrf/g6/kestrel_halrf_helpers.c)
set_target_properties(kestrel_halrf PROPERTIES C_STANDARD 11 POSITION_INDEPENDENT_CODE ON)
target_include_directories(kestrel_halrf PRIVATE
        ${DVR}/hal/halrf ${DVR}/hal/halbb ${DVR}/hal/halbb/g6
        ${DVR}/hal/halrf/g6/vendor
        ${DVR}/hal/halrf/g6/vendor/halrf_8852b ${DVR}/hal/halrf/g6/vendor/halrf_8852c
        ${DVR}/hal/halbb/g6/vendor
        ${DVR}/hal/halbb/g6/vendor/halbb_8852b ${DVR}/hal/halbb/g6/vendor/halbb_8852c)
target_compile_definitions(kestrel_halrf PRIVATE
        CONFIG_RTL8852B=1 RF_8852B_SUPPORT=1 PLATFOM_IS_LITTLE_ENDIAN=1 KESTREL_HALRF_PRESENT=1)
target_compile_options(kestrel_halrf PRIVATE -w -ffunction-sections -fdata-sections)

add_library(devourer STATIC
        ${DVR}/src/HalmacCfgParam.cpp
        ${DVR}/src/ParsedRadioPacket.cpp
        ${DVR}/src/Radiotap.c
        ${DVR}/src/RadiotapBuilder.cpp
        ${DVR}/src/RtlAdapter.cpp
        ${DVR}/src/UsbTransport.cpp
        ${DVR}/src/UsbDeviceLock.cpp
        ${DVR}/src/UsbOpen.cpp
        ${DVR}/src/TxMode.cpp
        ${DVR}/src/TxPower.cpp
        ${DVR}/src/LinkHealth.cpp
        ${DVR}/src/chanmig/ChannelScore.cpp
        ${DVR}/src/chanmig/MigGate.cpp
        ${DVR}/src/sensing/SenseWindow.cpp
        ${DVR}/src/SignalStop.cpp
        ${DVR}/src/WiFiDriver.cpp
        ${DVR}/src/LaCapture.cpp
        ${DVR}/src/PhyTableLoader.cpp
        ${DVR}/hal/hal8812a_fw.c
        ${DVR}/hal/hal8821a_fw.c
        ${DVR}/hal/Hal8812PwrSeq.c
        ${DVR}/hal/Hal8821APwrSeq.c
        ${DVR}/hal/Hal8812a_TxPwrTrack.cpp
        ${DVR}/src/jaguar1/RtlJaguarDevice.cpp
        ${DVR}/src/jaguar1/HalModule.cpp
        ${DVR}/src/jaguar1/RadioManagementModule.cpp
        ${CMAKE_CURRENT_BINARY_DIR}/EepromManager.cpp
        ${DVR}/src/jaguar1/FirmwareManager.cpp
        ${DVR}/src/jaguar1/Iqk8812a.cpp
        ${DVR}/src/jaguar1/PhydmWatchdog.cpp
        ${DVR}/src/jaguar1/PowerTracking8812a.cpp
        ${CMAKE_CURRENT_BINARY_DIR}/FrameParser.cpp
        ${DVR}/src/jaguar1/BbDbgportReader.cpp
        ${DVR}/hal/hal8814a_fw.c
        ${DVR}/hal/Hal8814PwrSeq.c
        ${DVR}/hal/phydm/rtl8814a/Hal8814_PhyTables.c
        ${DVR}/src/jaguar1/Iqk8814a.cpp
        ${DVR}/src/kestrel/HalKestrel.cpp
        ${DVR}/src/kestrel/KestrelFw.cpp
        ${DVR}/src/kestrel/KestrelFwSched.cpp
        ${DVR}/src/kestrel/RtlKestrelDevice.cpp
        ${DVR}/hal/hal8852b_fw.c
        $<TARGET_OBJECTS:kestrel_halbb>
        $<TARGET_OBJECTS:kestrel_halrf>)
target_compile_features(devourer PUBLIC cxx_std_20)
# Upstream uses std::jthread/std::stop_token, experimental in NDK 27's libc++:
# -fexperimental-library enables them (and links libc++experimental).
target_compile_options(devourer PUBLIC -fexperimental-library)
target_compile_definitions(devourer PUBLIC DEVOURER_HAVE_JAGUAR1=1 DEVOURER_HAVE_8814=1
        DEVOURER_HAVE_KESTREL=1 DEVOURER_HAVE_KESTREL_8852B=1)
target_include_directories(devourer PUBLIC ${DVR}/hal ${DVR}/hal/phydm/rtl8814a ${DVR}/src)
# Kestrel's C++ side includes the glue headers; the vendored C stays behind them.
target_include_directories(devourer PRIVATE ${DVR}/hal/halbb/g6 ${DVR}/hal/halrf/g6)
# The patched EepromManager.cpp / FrameParser.cpp copies resolve their quoted includes from here.
target_include_directories(devourer PRIVATE ${DVR}/src/jaguar1)
target_link_libraries(devourer PUBLIC usb1 log)

# --- the JNI bridge
add_library(whyfiusb SHARED whyfiusb.cpp)
target_compile_features(whyfiusb PRIVATE cxx_std_20)
target_compile_options(whyfiusb PRIVATE -fno-omit-frame-pointer)
target_link_libraries(whyfiusb devourer usb1 log)
# --gc-sections: the vendored Kestrel C plane is compiled per-function; strip
# what nothing references so the APK carries only what this bridge calls.
target_link_options(whyfiusb PRIVATE -fexperimental-library -Wl,--gc-sections)
