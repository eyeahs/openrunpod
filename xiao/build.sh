#!/bin/sh
# Build, test and flash OpenRunPod firmware with arduino-cli
#
#   ./build.sh                 Compile to build/out/openrunpod.uf2
#   ./build.sh test            Run host tests without hardware
#   ./build.sh uf2             Compile and copy to the UF2 drive after a double reset
#   ./build.sh upload [port]   Compile and upload over USB serial (auto-detect by default)
#   ./build.sh monitor [port]  Show USB serial diagnostics
#
# Install with brew install arduino-cli. The first build downloads the core pinned in sketch.yaml.
set -e
cd "$(dirname "$0")"

SKETCH=openrunpod
OUT=build/out

need_cli() {
  command -v arduino-cli >/dev/null 2>&1 || { echo "Install arduino-cli with brew install arduino-cli."; exit 1; }
}

# The core invokes python. Provide a local shim on macOS systems with only python3.
python_shim() {
  command -v python >/dev/null 2>&1 && return
  command -v python3 >/dev/null 2>&1 || { echo "Python 3 is required."; exit 1; }
  mkdir -p build/.shim
  ln -sf "$(command -v python3)" build/.shim/python
  PATH="$PWD/build/.shim:$PATH"
  export PATH
}

compile() {
  need_cli
  python_shim
  arduino-cli compile --profile xiao --build-path "$OUT" --warnings all "$SKETCH"
  # Convert the HEX file to UF2 for the nRF52840 bootloader (family 0xADA52840).
  UF2CONV=$(find "$HOME/Library/Arduino15" "$HOME/.arduino15" -path '*Seeeduino*nrf52*' -name uf2conv.py 2>/dev/null | head -1)
  if [ -n "$UF2CONV" ]; then
    python3 "$UF2CONV" -f 0xADA52840 -c -o "$OUT/openrunpod.uf2" "$OUT/$SKETCH.ino.hex" 2>/dev/null | tail -1
  else
    echo "Could not find uf2conv.py. Skipping UF2 generation. Serial upload is still available."
  fi
}

find_port() {
  if [ -n "$1" ]; then echo "$1"; return; fi
  arduino-cli board list 2>/dev/null | awk '/usbmodem|ttyACM/ {print $1; exit}'
}

case "${1:-build}" in
  build)
    compile
    ;;
  test)
    mkdir -p build
    c++ -std=c++14 -O1 -Wall -Wextra -Wconversion -Wno-sign-conversion test/host_test.cpp -o build/host_test
    ./build/host_test test/golden_packet.txt test/golden_usb_stream.txt
    ;;
  uf2)
    compile
    VOL=$(ls -d /Volumes/XIAO-* 2>/dev/null | head -1)
    if [ -z "$VOL" ] || [ ! -f "$VOL/INFO_UF2.TXT" ]; then
      echo "Connect the pod over USB and press reset twice quickly to mount the XIAO-SENSE drive."
      exit 1
    fi
    cp "$OUT/openrunpod.uf2" "$VOL/" && echo "Copied firmware to $VOL. The pod will restart automatically."
    ;;
  upload)
    compile
    PORT=$(find_port "$2")
    [ -n "$PORT" ] || { echo "No serial port found. Try ./build.sh upload /dev/cu.usbmodemXXXX or ./build.sh uf2."; exit 1; }
    arduino-cli upload --profile xiao --input-dir "$OUT" -p "$PORT" "$SKETCH"
    ;;
  monitor)
    need_cli
    PORT=$(find_port "$2")
    [ -n "$PORT" ] || { echo "No serial port found."; exit 1; }
    arduino-cli monitor -p "$PORT" --config baudrate=115200
    ;;
  *)
    sed -n '2,10p' "$0"
    exit 1
    ;;
esac
