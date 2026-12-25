#!/bin/sh
set -eu

android_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
native_dir="$android_dir/app/src/main/cpp"
driver_dir="$native_dir/devourer"
check_dir=$(mktemp -d)
trap 'rm -f "$check_dir/FrameParser.cpp" "$check_dir/selftest.o" "$check_dir/parser.o" "$check_dir/selftest"; rmdir "$check_dir"' EXIT

cmake -DDVR_PARSER="$driver_dir/src/jaguar1/FrameParser.cpp" \
    -DDVR_PARSER_OUTPUT="$check_dir/FrameParser.cpp" \
    -P "$native_dir/PatchJaguarRssi.cmake"
c++ -std=c++20 -Wall -Wextra -Werror \
    -I "$driver_dir/src" -I "$driver_dir/src/jaguar1" -I "$driver_dir/hal" \
    -c "$native_dir/MonitorRssiSelftest.cpp" -o "$check_dir/selftest.o"
# Keep the vendored parser's pre-existing warnings out of our strict test
# compilation; its behavior is still exercised by the executable below.
c++ -std=c++20 -w \
    -I "$driver_dir/src" -I "$driver_dir/src/jaguar1" -I "$driver_dir/hal" \
    -c "$check_dir/FrameParser.cpp" -o "$check_dir/parser.o"
c++ "$check_dir/selftest.o" "$check_dir/parser.o" -o "$check_dir/selftest"
"$check_dir/selftest"
