# Shared by the Android build and the host RSSI regression check. Test the
# same parser copy that is compiled into the APK, including our CCK bridge.
if(NOT DEFINED DVR_PARSER OR NOT DEFINED DVR_PARSER_OUTPUT)
    message(FATAL_ERROR "DVR_PARSER and DVR_PARSER_OUTPUT are required")
endif()
file(READ "${DVR_PARSER}" DVR_PARSER_SRC)
set(DVR_PARSER_ANCHOR "      ret.back().RxAtrib.cfo_tail = driver_data.cfotail[0];\n")
string(FIND "${DVR_PARSER_SRC}" "${DVR_PARSER_ANCHOR}" DVR_PARSER_POS)
if(DVR_PARSER_POS EQUAL -1)
    message(FATAL_ERROR "devourer FrameParser.cpp changed: cfo_tail anchor not found")
endif()
string(REPLACE "${DVR_PARSER_ANCHOR}"
        "${DVR_PARSER_ANCHOR}      ret.back().RxAtrib.ppdu_type = static_cast<uint8_t>(driver_data.cfosho[0]);\n      ret.back().RxAtrib.evm[2] = static_cast<int8_t>(driver_data.pwdb_all);\n"
        DVR_PARSER_SRC "${DVR_PARSER_SRC}")
file(WRITE "${DVR_PARSER_OUTPUT}" "${DVR_PARSER_SRC}")
