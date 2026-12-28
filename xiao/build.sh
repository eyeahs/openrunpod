#!/bin/sh
# OpenRunPod 펌웨어 빌드·테스트·업로드 (arduino-cli)
#
#   ./build.sh            컴파일 → build/out/openrunpod.uf2
#   ./build.sh test       PC에서 펌웨어 로직 테스트 (하드웨어 불필요)
#   ./build.sh uf2        컴파일 후, UF2 드라이브(리셋 버튼 두 번)가 떠 있으면 복사해서 올림
#   ./build.sh upload [포트]   컴파일 후 USB 시리얼로 올림 (포트 생략 시 자동 탐색)
#   ./build.sh monitor [포트]  USB 시리얼 진단 출력 보기
#
# 준비: brew install arduino-cli   (코어는 sketch.yaml 프로필에 고정돼 있어 첫 빌드 때 자동으로 받는다)
set -e
cd "$(dirname "$0")"

SKETCH=openrunpod
OUT=build/out

need_cli() {
  command -v arduino-cli >/dev/null 2>&1 || { echo "arduino-cli가 없습니다: brew install arduino-cli"; exit 1; }
}

# 이 코어의 빌드 단계가 'python' 명령을 부르는데 macOS에는 python3만 있다 → 빌드 폴더에 임시 연결을 만든다
python_shim() {
  command -v python >/dev/null 2>&1 && return
  command -v python3 >/dev/null 2>&1 || { echo "python3가 없습니다"; exit 1; }
  mkdir -p build/.shim
  ln -sf "$(command -v python3)" build/.shim/python
  PATH="$PWD/build/.shim:$PATH"
  export PATH
}

compile() {
  need_cli
  python_shim
  arduino-cli compile --profile xiao --build-path "$OUT" --warnings all "$SKETCH"
  # 이 코어는 XIAO용 UF2를 만들어 주지 않아서 직접 변환한다 (0xADA52840 = nRF52840 부트로더)
  UF2CONV=$(find "$HOME/Library/Arduino15" "$HOME/.arduino15" -path '*Seeeduino*nrf52*' -name uf2conv.py 2>/dev/null | head -1)
  if [ -n "$UF2CONV" ]; then
    python3 "$UF2CONV" -f 0xADA52840 -c -o "$OUT/openrunpod.uf2" "$OUT/$SKETCH.ino.hex" 2>/dev/null | tail -1
  else
    echo "uf2conv.py를 찾지 못해 UF2는 건너뜀 (upload는 가능)"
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
      echo "UF2 드라이브가 없습니다. 포드를 USB로 연결하고 리셋 버튼을 빠르게 두 번 누르면 XIAO-SENSE 드라이브가 뜹니다."
      exit 1
    fi
    cp "$OUT/openrunpod.uf2" "$VOL/" && echo "올림: $VOL (포드가 자동으로 재시작합니다)"
    ;;
  upload)
    compile
    PORT=$(find_port "$2")
    [ -n "$PORT" ] || { echo "포트를 찾지 못했습니다. ./build.sh upload /dev/cu.usbmodemXXXX 처럼 지정하거나 ./build.sh uf2 를 쓰세요."; exit 1; }
    arduino-cli upload --profile xiao --input-dir "$OUT" -p "$PORT" "$SKETCH"
    ;;
  monitor)
    need_cli
    PORT=$(find_port "$2")
    [ -n "$PORT" ] || { echo "포트를 찾지 못했습니다"; exit 1; }
    arduino-cli monitor -p "$PORT" --config baudrate=115200
    ;;
  *)
    sed -n '2,10p' "$0"
    exit 1
    ;;
esac
